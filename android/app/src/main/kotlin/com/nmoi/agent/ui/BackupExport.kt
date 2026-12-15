package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份的**打包**（D464）。
 *
 * # 为什么不是一个 7z 装完
 *
 * `nmoi.db` 不能直接拷：它在 WAL 模式下有 `-wal` / `-shm` 两个旁路文件，
 * 拷的时候如果正好在写，拷出来的是一份**看起来完整、其实缺了最后几条事务**的库。
 * SQLite 的 Online Backup API 才能给出一致快照（`crates/storage/src/backup.rs`，
 * 写完还会在副本上跑 `integrity_check` + `foreign_key_check`）。
 *
 * 所以流程是两步：
 *
 * 1. 数据库走备份 API → 落一份 `nmoi.db` 到临时目录。
 * 2. 其余文件按清单原样收 → 连同那份 `nmoi.db` 一起打进 7z。
 *
 * 这样包里是一份**能直接用的库**加一堆原样文件，解包即恢复，不需要额外解析。
 *
 * # 清单写进包里
 *
 * 包里带一份 `backup.json`：版本、时间、这份备份收了哪几项、被排除的工作区。
 * 导入时要靠它判断"这份包是什么"，而不是靠猜文件名。
 */
internal object BackupExport {

    /** 包里那份说明文件的名字。 */
    const val MANIFEST = "backup.json"

    /** 包格式版本。改结构时加一，导入侧据此拒绝不认识的版本。 */
    private const val FORMAT = 1

    /**
     * 打一份备份到 `dest`（一个 7z 路径）。
     *
     * 中间目录落在 `cacheDir`：那里是唯一不需要权限、又保证可写的地方。
     * 无论成败都清掉——里面是全部聊天记录与密钥，留着就是一份明文副本。
     */
    suspend fun run(
        context: Context,
        dest: File,
        selection: BackupContent.Selection,
        onProgress: (String) -> Unit = {},
    ): Result<BackupExport.Report> = runCatching {
        if (!NativeBridge.loaded) error("原生层没加载")
        val databasePath = File(context.filesDir, "nmoi.db").absolutePath
        val stage = File(context.cacheDir, "nmoi-backup-stage-${System.currentTimeMillis()}")
        try {
            stage.mkdirs()
            if (!stage.isDirectory) error("建不出临时目录：${stage.absolutePath}")

            // 1. 数据库：走备份 API，不拷文件。
            if (selection.has(BackupContent.Kind.Chat)) {
                onProgress("正在备份数据库…")
                val report = withStorageHandle(databasePath) { handle ->
                    NmoiFfi.backup(handle, File(stage, "nmoi.db").absolutePath)
                }.getOrElse { error("备份数据库失败：${it.message}") }
                if (!report.optBoolean("verified", false)) {
                    val first = report.optJSONArray("problems")?.optString(0).orEmpty()
                    error("数据库副本没通过校验，整份备份没有发布" + if (first.isEmpty()) "" else "：$first")
                }
            }

            // 2. 其余文件：按清单原样收，保持相对路径。
            onProgress("正在收集文件…")
            val entries = JSONArray()
            var collected = 0
            for (rel in BackupContent.collect(context, selection)) {
                // 数据库已经由上面那一趟处理过了，别再收一次（会把一致性快照覆盖掉）。
                if (rel == "nmoi.db") continue
                val source = File(context.filesDir, rel)
                // 不跟随链接：`copyTo` 会读链接目标的内容，那正是"导出时把外部文件装进包"的路子。
                if (!isRegularFileNoFollow(source)) continue
                val target = File(stage, rel)
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
                collected += 1
            }

            // 3. 清单。
            File(stage, MANIFEST).writeText(
                JSONObject()
                    .put("format", FORMAT)
                    .put("created_at", System.currentTimeMillis())
                    .put("app", "NMoi")
                    .put("content", selection.toJson())
                    .toString(2),
            )

            // 4. 打包。
            onProgress("正在打包…")
            val spec = JSONObject()
                .put("dest", dest.absolutePath)
                .put(
                    "entries",
                    JSONArray().also { array ->
                        // staging 是我们自己刚建的，理论上不会有链接；但"理论上"不是判据——
                        // 预置一个链接就能让打包把根外的东西装进去（审查第 1 条）。
                        walkFilesNoFollow(stage)
                            .sortedBy { it.absolutePath }
                            .forEach { file ->
                                val name = file.absolutePath
                                    .removePrefix(stage.absolutePath)
                                    .trimStart('/')
                                array.put(
                                    JSONObject()
                                        .put("name", name)
                                        .put("path", file.absolutePath),
                                )
                            }
                    },
                )
            // 直接调 `NativeBridge`：`NmoiFfi` 里没有 sevenz 那一条封装，
            // 而 `StorageDetailScreen` 的导出也是这么调的——两处保持一致，
            // 免得一边封了另一边没封，下次改接口要记得改两处。
            val envelope = JSONObject(NativeBridge.sevenzWriteJson(spec.toString()))
            if (!envelope.ok()) error("打包失败：${envelope.errorText()}")

            Report(
                bytes = dest.length(),
                entries = collected,
                verified = true,
                kinds = selection.on.size,
            )
        } finally {
            // 里面是聊天记录与密钥：删迟一步就是一份明文副本留在缓存里。
            runCatching { deleteTreeNoFollow(stage) }
        }
    }

    internal data class Report(
        val bytes: Long,
        val entries: Int,
        val verified: Boolean,
        val kinds: Int,
    )

    /** 建议的文件名：`nmoi-备份-20261129-1430.7z`。 */
    fun suggestedName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "nmoi-备份-$stamp.7z"
    }
}
