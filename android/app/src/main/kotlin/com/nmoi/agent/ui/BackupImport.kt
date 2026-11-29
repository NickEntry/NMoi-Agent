package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 备份的**导入**（D464 / D471）。
 *
 * # 一份清单，两个方向
 *
 * 用户勾了哪几项导出，导回来就该收哪几项。所以 [BackupContent.Selection] 同时决定
 * 导出什么与导入什么——两处各写一份的话，迟早不一致，而那时用户会以为是文件坏了。
 *
 * # 数据库要等下一次冷启动才换
 *
 * 7z 解开之后 `nmoi.db` 落在缓存里，**不能就地覆盖**正在用的那一份：
 * 库是 WAL 模式，`-wal` / `-shm` 还挂着，覆盖主文件之后那两个旁路文件描述的是
 * 另一份库的页——读出来是错乱数据，而界面上只会表现为"会话乱了"。
 *
 * 所以走两段：这里把库落成 `nmoi.db.restore-pending`，下一次冷启动、**在任何
 * 读库之前**由 [applyPendingDatabase] 换进去（删主文件与两个旁路 → rename）。
 * 换的时候还没有人打开库，那是最干净的一刻。
 *
 * # 其余文件就地覆盖
 *
 * 技能、世界书、草稿、会话附件、工作区那些不是"一个数据库"，按条目逐条写回
 * `filesDir`，同名覆盖、不同名保留。**保留**是有意的：导入是"把这些东西带回来"，
 * 不是"把别的东西删掉"。要清空是另一件事，那一页在存储管理里。
 */
internal object BackupImport {

    /** 包里那份说明文件的名字（与 [BackupExport.MANIFEST] 同一个）。 */
    private const val MANIFEST = BackupExport.MANIFEST

    /** 当前应用能读的最高格式版本。 */
    private const val FORMAT = 1

    /** 等下一次冷启动换进去的那一份库。 */
    private const val PENDING_DB = "nmoi.db.restore-pending"

    /** 换库时旧库先挪到这里；新库确认能开之后才删（见 [confirmRestoredDatabase]）。 */
    private const val PREVIOUS_DB = "nmoi.db.restore-previous"

    /**
     * 冷启动时把待换的库换进去。返回一句给日志/界面用的话；没有待换的返回 null。
     *
     * **必须在任何读库之前调**：`MainActivity.onCreate` 里紧挨着 `StorageGate.ensure`。
     * 幂等——第二遍跑时 pending 已经不在了，什么都不做。
     */
    fun applyPendingDatabase(filesDir: File): String? {
        val pending = File(filesDir, PENDING_DB)
        if (!pending.isFile) return null
        val target = File(filesDir, "nmoi.db")
        val previous = File(filesDir, PREVIOUS_DB)
        // 顺序不能反：**先把旧库挪开，再把新库换上，最后才删旁路**。
        //
        // 反过来写（先删库再 rename）看起来更"干净"，但 rename 一旦失败——目标被占着、
        // 权限不对——用户就没有库了，而他什么都没做错。
        // 按这个顺序，任何一步失败都只会停在"旧库还在原处"或"旧库在 .restore-previous"。
        //
        // 旧库**不直接删**，先改名留着：导入的那一份可能是坏的（用户从别处捡来的包），
        // 真坏了还能换回去。它在下一次确认新库能开之后才删（[confirmRestoredDatabase]）。
        val hadOld = target.isFile
        if (hadOld) {
            runCatching { previous.delete() }
            if (!runCatching { target.renameTo(previous) }.getOrDefault(false)) {
                return "旧库挪不开（${target.absolutePath}），这次不换，下次启动再试"
            }
        }
        val moved = runCatching { pending.renameTo(target) }.getOrDefault(false)
        if (!moved) {
            // 换不进去：把旧库放回原位，pending 留着下次再试——**不要**删它，
            // 那是用户刚导入的那一份，删掉等于把导入悄悄取消。
            if (hadOld) runCatching { previous.renameTo(target) }
            return "导入的数据库换不进去（${target.absolutePath}），下次启动再试"
        }
        // 新库已经就位，旧库的两个旁路必须清掉：它们描述的是**另一份库**的页，
        // 留着会让新库读到旧页。这一步失败也不要紧（SQLite 会按 header 判废），
        // 所以不因为它把整次换库算失败。
        for (suffix in listOf("-wal", "-shm")) {
            runCatching { File(filesDir, "nmoi.db$suffix").delete() }
        }
        return "已换入导入的数据库（${target.length()} 字节）" +
            if (hadOld) "；旧库留在 ${previous.name}" else ""
    }

    /**
     * 新库确认能开之后，删掉留着的那份旧库。由 `MainActivity` 在开库闸放行之后调。
     *
     * 没放行（`Blocked` / `Failed`）就**不调**：那时候旧库是唯一能回去的那一份。
     */
    fun confirmRestoredDatabase(filesDir: File) {
        runCatching { File(filesDir, PREVIOUS_DB).delete() }
    }

    /** 有一份旧库留着（上一次导入换库之后还没确认过）。 */
    fun hasPreviousDatabase(context: Context): Boolean =
        File(context.filesDir, PREVIOUS_DB).isFile

    /** 有没有等着换的库。界面据此说"重启后生效"。 */
    fun hasPendingDatabase(context: Context): Boolean =
        File(context.filesDir, PENDING_DB).isFile

    /** 打开一个备份包，读它的说明与清单。不解压正文。 */
    suspend fun inspect(context: Context, source: File): Result<Inspection> = runCatching {
        if (!NativeBridge.loaded) error("原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）")
        val manifest = readManifest(source)
            ?: error("这个文件里没有 $MANIFEST，不是本应用的备份包")
        val format = manifest.optInt("format", 0)
        if (format <= 0) error("备份包的格式字段读不出来")
        if (format > FORMAT) {
            error("这份备份是更新版本的应用打的（格式 $format），当前只认到 $FORMAT")
        }
        val content = manifest.optJSONObject("content")
        val kinds = buildSet {
            val array = content?.optJSONArray("on") ?: JSONArray()
            for (index in 0 until array.length()) {
                BackupContent.Kind.of(array.optString(index))?.let { add(it) }
            }
        }
        val excluded = buildSet {
            val array = content?.optJSONArray("workspace_exclude") ?: JSONArray()
            for (index in 0 until array.length()) {
                val id = array.optString(index)
                if (id.isNotBlank()) add(id)
            }
        }
        // 条目清单：只数"能落到盘上的文件"，目录不算。有了它才能在按下去之前说清
        // "会收 312 个文件、48 MB"，而不是解完再发现。
        val entries = listEntries(source)
        Inspection(
            format = format,
            createdAt = manifest.optLong("created_at", 0L),
            kinds = kinds,
            workspaceExclude = excluded,
            bytes = source.length(),
            fileCount = entries.count { !it.isDir },
            unpackedBytes = entries.filter { !it.isDir }.sumOf { it.size },
        )
    }

    internal data class Inspection(
        val format: Int,
        val createdAt: Long,
        val kinds: Set<BackupContent.Kind>,
        val workspaceExclude: Set<String>,
        val bytes: Long,
        val fileCount: Int,
        val unpackedBytes: Long,
    ) {
        /** 包里没有、但当前选择里有开着的项：这些导不回来。 */
        fun missing(selection: BackupContent.Selection): List<BackupContent.Kind> =
            BackupContent.Kind.entries.filter { selection.has(it) && it !in kinds }
    }

    /** 包里的一条（只要名字、是不是目录、多大）。 */
    internal data class Entry(val name: String, val isDir: Boolean, val size: Long)

    /**
     * 真正落盘：把包里**当前选择要的**那几项写回 `filesDir`。
     *
     * `source` 可以是 `.7z`，也可以是已经解开的目录（用户手动解过、或者我们自己的
     * 中间形态）。两种都走同一条落盘路径——不然"从 7z 导入"与"从目录导入"
     * 会各自长出一套规则，而规则分叉只会在换机那天暴露。
     */
    suspend fun restore(
        context: Context,
        source: File,
        selection: BackupContent.Selection,
        onProgress: (String) -> Unit = {},
    ): Result<Report> = runCatching {
        if (!NativeBridge.loaded) error("原生层没加载")
        val manifest = readManifest(source)
            ?: error("这个文件里没有 $MANIFEST，不是本应用的备份包")
        val format = manifest.optInt("format", 0)
        if (format <= 0) error("备份包的格式字段读不出来")
        if (format > FORMAT) error("这份备份是更新版本的应用打的（格式 $format）")

        val filesDir = context.filesDir
        val staging = File(context.cacheDir, "nmoi-restore-${System.currentTimeMillis()}")
        try {
            // 目录形态直接用；7z 形态先解到缓存。
            val root = if (source.isDirectory) {
                source
            } else {
                onProgress("正在解开备份包…")
                staging.mkdirs()
                if (!staging.isDirectory) error("建不出临时目录：${staging.absolutePath}")
                extract(source, staging)
                staging
            }

            onProgress("正在写回…")
            var written = 0
            var skipped = 0
            var bytes = 0L
            val touched = mutableSetOf<BackupContent.Kind>()
            val unknown = mutableListOf<String>()
            var pendingDb = false

            root.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = file.absolutePath
                    .removePrefix(root.absolutePath)
                    .trimStart('/')
                if (rel == MANIFEST) return@forEach
                val kind = BackupContent.kindOf(rel)
                if (kind == null) {
                    // 认不出的路径**不静默跳过**：包里多出来的东西要说出来，
                    // 否则"导入完了少了一个目录"没人知道是从哪儿少的。
                    if (unknown.size < 20) unknown.add(rel)
                    skipped += 1
                    return@forEach
                }
                if (!selection.has(kind)) {
                    skipped += 1
                    return@forEach
                }
                if (kind == BackupContent.Kind.Workspace) {
                    val id = BackupContent.workspaceIdOf(rel)
                    if (id != null && id in selection.workspaceExclude) {
                        skipped += 1
                        return@forEach
                    }
                }
                if (rel == "nmoi.db") {
                    // 库不能就地覆盖，见文件头。落成 pending，冷启动换。
                    val pending = File(filesDir, PENDING_DB)
                    if (pending.exists()) pending.delete()
                    file.copyTo(pending, overwrite = true)
                    pendingDb = true
                    bytes += file.length()
                    touched.add(kind)
                    return@forEach
                }
                if (rel == "nmoi.db-wal" || rel == "nmoi.db-shm") {
                    // 我们自己的包不含这两个（`filesOf(Chat)` 只有 `nmoi.db`，库走备份 API）。
                    // 手改过的包里可能有——**绝不能写进正在用的库旁边**：
                    // 那两个文件描述的是别的库的页，写下去等于当场把当前库搅坏。
                    skipped += 1
                    return@forEach
                }
                val target = File(filesDir, rel)
                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
                written += 1
                bytes += file.length()
                touched.add(kind)
            }

            Report(
                kinds = touched,
                files = written,
                skipped = skipped,
                bytes = bytes,
                databasePending = pendingDb,
                unknown = unknown,
            )
        } finally {
            // 里面是聊天记录与密钥的明文副本，删迟一步就留在了缓存里。
            runCatching { staging.deleteRecursively() }
        }
    }

    internal data class Report(
        val kinds: Set<BackupContent.Kind>,
        val files: Int,
        val skipped: Int,
        val bytes: Long,
        /** 库落在 pending 上，要重启才生效。 */
        val databasePending: Boolean,
        /** 包里认不出的路径（最多留 20 条，够说明问题）。 */
        val unknown: List<String>,
    )

    // ------------------------------------------------------------ 读包

    /** 包里的条目清单。7z 走原生层；目录形态直接走文件系统。 */
    private fun listEntries(source: File): List<Entry> {
        if (source.isDirectory) {
            return source.walkTopDown()
                .filter { it.isFile }
                .map { file ->
                    Entry(
                        name = file.absolutePath
                            .removePrefix(source.absolutePath)
                            .trimStart('/'),
                        isDir = false,
                        size = file.length(),
                    )
                }
                .toList()
        }
        val spec = JSONObject().put("src", source.absolutePath).toString()
        val envelope = JSONObject(NativeBridge.sevenzListJson(spec))
        if (!envelope.ok()) error("读不了这个包：${envelope.errorText()}")
        val array = envelope.optJSONArray("entries") ?: JSONArray()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name")
                if (name.isEmpty()) continue
                add(
                    Entry(
                        name = name,
                        isDir = item.optBoolean("is_dir", false),
                        size = item.optLong("size", 0L),
                    ),
                )
            }
        }
    }

    /** 解到 `dest`。名字里的 `..` 与绝对路径由 core 拒绝，这一层不重判。 */
    private fun extract(source: File, dest: File) {
        val spec = JSONObject()
            .put("src", source.absolutePath)
            .put("dest", dest.absolutePath)
            .toString()
        val envelope = JSONObject(NativeBridge.sevenzExtractJson(spec))
        if (!envelope.ok()) error("解包失败：${envelope.errorText()}")
    }

    /** 只读包里那份 `backup.json`（不解压整包）。 */
    private fun readManifest(source: File): JSONObject? {
        if (source.isDirectory) {
            val file = File(source, MANIFEST)
            if (!file.isFile) return null
            return runCatching { JSONObject(file.readText()) }.getOrNull()
        }
        val spec = JSONObject()
            .put("src", source.absolutePath)
            .put("entry", MANIFEST)
            .toString()
        val envelope = JSONObject(NativeBridge.sevenzReadJson(spec))
        if (!envelope.ok()) return null
        return runCatching { JSONObject(envelope.optString("text")) }.getOrNull()
    }
}