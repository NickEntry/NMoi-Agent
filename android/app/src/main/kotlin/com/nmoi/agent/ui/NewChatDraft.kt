package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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

    private fun file(context: Context, bucket: String): File =
        File(context.filesDir, "draft-$bucket.json")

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
    fun load(context: Context, bucket: String = NEW): Snapshot {
        val target = file(context, bucket)
        if (!target.isFile) return Snapshot()
        return runCatching {
            val root = JSONObject(target.readText())
            Snapshot(
                text = root.optString("text", ""),
                images = readImages(root.optJSONArray("images")),
                files = readFiles(root.optJSONArray("files")),
            )
        }.onFailure {
            NLog.w("Draft", "草稿读不出来（$bucket，按空处理）：${it.message}")
        }.getOrDefault(Snapshot())
    }

    /**
     * 写一份。空草稿 = 删文件。
     *
     * 写临时文件再改名：写到一半被杀留下的是一个能读的旧草稿，不是半截 JSON。
     */
    fun save(context: Context, bucket: String = NEW, snapshot: Snapshot) {
        val target = file(context, bucket)
        if (snapshot.isEmpty) {
            if (target.exists()) target.delete()
            return
        }
        runCatching {
            val root = JSONObject()
                .put("text", snapshot.text)
                .put("images", writeImages(snapshot.images))
                .put("files", writeFiles(snapshot.files))
            val temp = File(context.filesDir, "draft-$bucket.json.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(target)) {
                target.delete()
                temp.renameTo(target)
            }
        }.onFailure {
            NLog.w("Draft", "草稿写不进去（$bucket）：${it.message}")
        }
    }

    /** 发出第一句之后调用：那份草稿已经有主了。 */
    fun clear(context: Context, bucket: String = NEW) {
        val target = file(context, bucket)
        if (target.exists()) target.delete()
    }

    private fun writeImages(images: List<PendingImage>): JSONArray {
        val array = JSONArray()
        images.forEach { image ->
            array.put(
                JSONObject()
                    .put("mime", image.mime)
                    .put("data", image.data)
                    .put("bytes", image.bytes),
            )
        }
        return array
    }

    private fun writeFiles(files: List<PendingFile>): JSONArray {
        val array = JSONArray()
        files.forEach { file ->
            array.put(
                JSONObject()
                    .put("name", file.name)
                    .put("mime", file.mime)
                    .put("bytes", file.bytes)
                    .put("data", file.data),
            )
        }
        return array
    }

    private fun readImages(array: JSONArray?): List<PendingImage> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val data = row.optString("data")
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

    private fun readFiles(array: JSONArray?): List<PendingFile> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val name = row.optString("name")
                val data = row.optString("data")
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
}
