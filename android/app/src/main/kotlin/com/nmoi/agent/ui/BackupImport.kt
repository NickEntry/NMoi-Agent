package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * 备份的**导入**（D464）。
 *
 * # 为什么导入要跟导出用同一份清单
 *
 * 用户勾了哪几项导出，导回来就该收哪几项。做成两份的话，他勾了十项导出、
 * 导入时又得勾一遍，而且两份迟早不一致——那时候他会以为是文件坏了。
 *
 * # 现在的形状
 *
 * 备份包是 7z，而 7z 的解压这里还没有（`nmoi_core::sevenz` 只有写）。
 * 所以这一层先做**能做的部分**：读包里的 `backup.json` 校验格式与内容清单，
 * 把"这份包是什么、能不能收、会收哪几项"摆给用户看。
 *
 * 真正落盘要等解压那一条（见 `notes/decisions.md` D466 的未做项）。
 * 这不是"先糊一个能跑的"——**校验与预览本身就有用**：用户能先确认包里是不是
 * 他要的那一份，再决定要不要解。
 */
internal object BackupImport {

    /** 打开一个备份包，读它的说明与清单。 */
    suspend fun inspect(context: Context, source: File): Result<Inspection> = runCatching {
        val manifest = readManifest(source) ?: error("这个文件里没有 backup.json，不是本应用的备份包")
        val format = manifest.optInt("format", 0)
        if (format <= 0) error("备份包的格式字段读不出来")
        if (format > FORMAT) {
            error("这份备份是更新版本的应用打的（格式 $format），当前只认到 $FORMAT")
        }
        val content = manifest.optJSONObject("content")
        val kinds = buildSet {
            val array = content?.optJSONArray("on") ?: org.json.JSONArray()
            for (index in 0 until array.length()) {
                BackupContent.Kind.of(array.optString(index))?.let { add(it) }
            }
        }
        val excluded = buildSet {
            val array = content?.optJSONArray("workspace_exclude") ?: org.json.JSONArray()
            for (index in 0 until array.length()) {
                val id = array.optString(index)
                if (id.isNotBlank()) add(id)
            }
        }
        Inspection(
            format = format,
            createdAt = manifest.optLong("created_at", 0L),
            kinds = kinds,
            workspaceExclude = excluded,
            bytes = source.length(),
        )
    }

    /** 当前应用能读的最高格式版本。 */
    private const val FORMAT = 1

    internal data class Inspection(
        val format: Int,
        val createdAt: Long,
        val kinds: Set<BackupContent.Kind>,
        val workspaceExclude: Set<String>,
        val bytes: Long,
    ) {
        /** 包里没有、但当前选择里有开着的项：这些导不回来。 */
        fun missing(selection: BackupContent.Selection): List<BackupContent.Kind> =
            BackupContent.Kind.entries.filter { selection.has(it) && it !in kinds }
    }

    /**
     * 从 7z 里读一份 `backup.json`。
     *
     * # 为什么用 `ZipFile` 读 7z
     *
     * 不行——7z 不是 zip。这里先只处理**未压缩**的情况是不对的（7z 默认会压）。
     *
     * 所以这一版**不读 7z**：它读的是"导出的中间形态"，即解压后的目录里那份
     * `backup.json`。真正从 7z 读要等 `nmoi_core::sevenz` 长出读的那一半。
     *
     * 这个函数留着并在下面直接说明，是为了让"现在能做什么、不能做什么"写在代码里，
     * 而不是留给下一个人去猜。
     */
    private fun readManifest(source: File): JSONObject? {
        // 目录形态（解压之后）：直接读。
        if (source.isDirectory) {
            val file = File(source, BackupExport.MANIFEST)
            if (!file.isFile) return null
            return runCatching { JSONObject(file.readText()) }.getOrNull()
        }
        // `.zip` 形态：备份包里如果只有 `backup.json` 一项，能从 zip 读。
        // （7z 读不了，见上面的说明。）
        if (source.name.endsWith(".zip", ignoreCase = true)) {
            return runCatching {
                ZipFile(source).use { zip ->
                    val entry: ZipEntry? = zip.getEntry(BackupExport.MANIFEST)
                    if (entry == null) {
                        null
                    } else {
                        JSONObject(zip.getInputStream(entry).bufferedReader().readText())
                    }
                }
            }.getOrNull()
        }
        return null
    }
}
