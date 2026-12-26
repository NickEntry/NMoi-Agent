package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * **新会话**草稿（D450）。用户 2026-11-26：
 *
 * > 「在有草稿的情况下切换到其他会话后又点新会话的话，会把草稿加载上
 * > （当然草稿保存不只有文本，还有附件什么的）」
 *
 * 所以新会话的草稿要比 `DraftStore` 多存两样：**待发图片**与**待发文件**。
 *
 * # 为什么与 `DraftStore` 分开
 *
 * `DraftStore` 存的是"每个会话的输入框文字"，键是会话 id，落 `SharedPreferences`。
 * 它轻、纯文本、随时可丢。新会话草稿多了附件字节（base64 能到几 MB），
 * 混进去会让 `DraftStore.all()` 每次打开抽屉都要把几 MB 读进内存。
 *
 * 所以这一层单独一个文件：`files/new-draft.json`。
 *
 * # 什么时候清
 *
 * **发出第一句时**清。那一句话落了库、有了会话 id，这份草稿就没有主人了——
 * 留着它会在下一次点「新会话」时把刚发出去的东西又摆回输入框。
 *
 * # 什么时候写
 *
 * 与 `DraftStore` 同一个节拍（停手 100 ms）。但**只有真用过才写**：
 * 空文本 + 没有附件 = 删文件，不留一个空壳。
 *
 * # 附件单独落盘（D598）
 *
 * 以前 attachments 的 base64 直接写在 `draft-<bucket>.json` 里：文字每变一次
 * （停手 100 ms 就写一次），几 MB 的附件也跟着重写一遍。现在附件字节按内容哈希
 * 落到 `draft-att-<sha256>`，JSON 里只留 `ref` 与元数据：文字变化只重写那一小份
 * JSON，同内容的附件第二次 `save` 直接跳过（文件已经在）。
 * 老格式（JSON 里带 `data`）照旧能读；`clear` 会连没人引用的附件文件一起清掉。
 */
internal object NewChatDraft {

    /**
     * 桶名（D542）。
     *
     * 从前只有一份 `new-draft.json`——**新会话**的草稿。已有会话的待发附件在进程被杀
     * 时会整个丢掉（文字有 `DraftStore` 兜着，附件没有）。现在按会话分文件：
     * 新会话用 [NEW] 那个桶，其余用会话 id。
     *
     * 文件名里不带会话 id 以外的字符：会话 id 是 uuid，本来就安全。
     */
    const val NEW = "__new__"

    /** 附件字节的文件名前缀（D598）：`draft-att-<sha256>`。 */
    private const val ATT_PREFIX = "draft-att-"

    private fun file(root: File, bucket: String): File = File(root, "draft-$bucket.json")

    private fun attachment(root: File, ref: String): File = File(root, "$ATT_PREFIX$ref")

    /** 一份新会话草稿。 */
    data class Snapshot(
        val text: String = "",
        val images: List<PendingImage> = emptyList(),
        val files: List<PendingFile> = emptyList(),
    ) {
        /** 有没有东西值得存。空草稿不写文件。 */
        val isEmpty: Boolean get() = text.isBlank() && images.isEmpty() && files.isEmpty()

        /** 界面上那一句「草稿 · 2 个附件」。 */
        fun summary(): String = when {
            text.isBlank() && images.isEmpty() && files.isEmpty() -> ""
            images.isEmpty() && files.isEmpty() -> text.take(24)
            else -> {
                val count = images.size + files.size
                if (text.isBlank()) "$count 个附件" else "${text.take(16)} · $count 个附件"
            }
        }
    }

    /**
     * 读一份。**读不出来给空**，并把原因写进日志：
     * 草稿坏了不该让聊天页打不开——它本来就是"还没打算留下的东西"。
     */
    @Synchronized
    fun load(context: Context, bucket: String = NEW): Snapshot = loadFrom(context.filesDir, bucket)

    /** 与 [load] 同一件事，根目录由调用方给（单测用临时目录）。 */
    @Synchronized
    internal fun loadFrom(root: File, bucket: String): Snapshot {
        val target = file(root, bucket)
        if (!target.isFile) return Snapshot()
        return runCatching {
            val parsed = JSONObject(target.readText())
            Snapshot(
                text = parsed.optString("text", ""),
                images = readImages(root, parsed.optJSONArray("images")),
                files = readFiles(root, parsed.optJSONArray("files")),
            )
        }.onFailure {
            NLog.w("Draft", "草稿读不出来（$bucket，按空处理）：${it.message}")
        }.getOrDefault(Snapshot())
    }

    /**
     * 写一份。空草稿 = 删文件。
     *
     * 写临时文件再改名：写到一半被杀留下的是一个能读的旧草稿，不是半截 JSON。
     * 附件字节按内容哈希单独落盘（D598）：文件已在就不重写，文字变化只改 JSON。
     */
    @Synchronized
    fun save(context: Context, bucket: String = NEW, snapshot: Snapshot) {
        saveTo(context.filesDir, bucket, snapshot)
    }

    /** 与 [save] 同一件事，根目录由调用方给（单测用临时目录）。 */
    @Synchronized
    internal fun saveTo(root: File, bucket: String, snapshot: Snapshot) {
        val target = file(root, bucket)
        if (snapshot.isEmpty) {
            if (target.exists()) target.delete()
            // 空草稿等于这一桶没有东西了：没人引用的附件文件跟着清掉。
            sweepAttachments(root)
            return
        }
        runCatching {
            val parsed = JSONObject()
                .put("text", snapshot.text)
                .put("images", writeImages(root, snapshot.images))
                .put("files", writeFiles(root, snapshot.files))
            val temp = File(root, "draft-$bucket.json.tmp")
            temp.writeText(parsed.toString())
            replace(temp, target)
        }.onFailure {
            NLog.w("Draft", "草稿写不进去（$bucket）：${it.message}")
        }
    }

    /** 发出第一句之后调用：那份草稿已经有主了。 */
    @Synchronized
    fun clear(context: Context, bucket: String = NEW) {
        clearIn(context.filesDir, bucket)
    }

    /** 与 [clear] 同一件事，根目录由调用方给（单测用临时目录）。 */
    @Synchronized
    internal fun clearIn(root: File, bucket: String) {
        val target = file(root, bucket)
        if (target.exists()) target.delete()
        sweepAttachments(root)
    }

    private fun writeImages(root: File, images: List<PendingImage>): JSONArray {
        val array = JSONArray()
        images.forEach { image ->
            array.put(
                JSONObject()
                    .put("mime", image.mime)
                    .put("bytes", image.bytes)
                    .put("ref", stash(root, image.data)),
            )
        }
        return array
    }

    private fun writeFiles(root: File, files: List<PendingFile>): JSONArray {
        val array = JSONArray()
        files.forEach { file ->
            array.put(
                JSONObject()
                    .put("name", file.name)
                    .put("mime", file.mime)
                    .put("bytes", file.bytes)
                    .put("ref", stash(root, file.data)),
            )
        }
        return array
    }

    /** 把一份 base64 字节按内容哈希存成文件；已在就不写。返回那个哈希。 */
    private fun stash(root: File, data: String): String {
        val ref = refOf(data)
        val target = attachment(root, ref)
        if (target.isFile && target.length() > 0) return ref
        val temp = File(root, "$ATT_PREFIX$ref.tmp")
        temp.writeText(data)
        replace(temp, target)
        return ref
    }

    private fun refOf(data: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(hex[value ushr 4])
                append(hex[value and 0x0F])
            }
        }
    }

    private fun replace(temp: File, target: File) {
        if (temp.renameTo(target)) return
        target.delete()
        if (!temp.renameTo(target)) {
            temp.delete()
            throw java.io.IOException("写不进去：${target.name}")
        }
    }

    /** 一条附件的字节：新格式读 `ref` 指的文件，老格式读内联的 `data`。 */
    private fun dataOf(root: File, row: JSONObject): String {
        val inline = row.optString("data")
        if (inline.isNotEmpty()) return inline
        val ref = row.optString("ref")
        if (ref.isEmpty()) return ""
        val file = attachment(root, ref)
        if (!file.isFile) return ""
        return runCatching { file.readText() }.getOrDefault("")
    }

    private fun readImages(root: File, array: JSONArray?): List<PendingImage> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val data = dataOf(root, row)
                if (data.isEmpty()) continue
                add(
                    PendingImage(
                        mime = row.optString("mime", "image/jpeg"),
                        data = data,
                        bytes = row.optInt("bytes", 0),
                    ),
                )
            }
        }
    }

    private fun readFiles(root: File, array: JSONArray?): List<PendingFile> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val name = row.optString("name")
                val data = dataOf(root, row)
                if (name.isEmpty() || data.isEmpty()) continue
                add(
                    PendingFile(
                        name = name,
                        mime = row.optString("mime", "application/octet-stream"),
                        bytes = row.optLong("bytes", 0L),
                        data = data,
                    ),
                )
            }
        }
    }

    /**
     * 清掉没有任何草稿引用的附件文件（D598）。
     *
     * 只删 `draft-att-*` 且不在任何 `draft-*.json` 的 `ref` 里那些——包括
     * 覆盖导入时 `DraftBackup.clear` 留了附件没留文字的草稿（它的 JSON 里还有 ref，会留着）。
     */
    private fun sweepAttachments(root: File) {
        val files = root.listFiles() ?: return
        val keep = HashSet<String>()
        for (file in files) {
            val name = file.name
            if (!file.isFile) continue
            if (!name.startsWith("draft-") || !name.endsWith(".json")) continue
            val parsed = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            for (key in arrayOf("images", "files")) {
                val array = parsed.optJSONArray(key) ?: continue
                for (index in 0 until array.length()) {
                    val ref = array.optJSONObject(index)?.optString("ref") ?: continue
                    if (ref.isNotEmpty()) keep.add(ref)
                }
            }
        }
        for (file in files) {
            val name = file.name
            if (!file.isFile) continue
            if (!name.startsWith(ATT_PREFIX) || name.endsWith(".tmp")) continue
            if (name.removePrefix(ATT_PREFIX) !in keep) runCatching { file.delete() }
        }
    }
}
