package com.nmoi.agent.ui

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * 带总量上限的复制（D567 / 审查 R-05）。
 *
 * # 为什么要有它
 *
 * 三条导入 / 下载路径以前都是一句 `input.copyTo(output)`：
 * Kelivo 导入把选中的 zip 原样复制进 `cacheDir`、附件解包对单条目无上限、
 * 声库下载流式写盘无上限。一个高压缩比的包或者一个不报长度的下载就能把分区写满。
 *
 * 三处各写一遍上限检查的结局一定是三份不一样的判据（一处按字节、一处按 MB、
 * 一处忘了乘 1024）。所以收成这一个函数，三处都调它。
 *
 * # `limit` 的语义
 *
 * `limit <= 0` = **不限制**（`AppSettings.importLimitMb` 的默认就是 0）。
 * 这与 `AppSettings.maxRounds` / `skillDescriptionChars` 是同一套约定：
 * 0 永远是"不设闸"，不是"一个字节都不许"。
 *
 * # 超限时做什么
 *
 * **抛 `ImportTooLarge`，并把已经写出去的那份删掉。**
 *
 * 不静默截断：截断出来的备份是"看起来导入成功、实际少了一半"，
 * 那种东西比失败更坏——用户会以为自己的数据在。
 *
 * 删除是必要的：写到一半的临时文件留在 `cacheDir` 里，用户下次导入又会叠一份。
 */
internal class ImportTooLarge(
    val limitBytes: Long,
    /** 已经写了多少（超限那一刻的计数，比 limit 大）。 */
    val writtenBytes: Long,
) : Exception(
    "这个文件超过设定的上限（${sizeLabel(limitBytes)}，已读到 ${sizeLabel(writtenBytes)}）：" +
        "去 设置 → 生成 → 导入体积上限 调大，或者换一个小一点的包",
)

/**
 * 把字节数说成人话。`1.5 MB` / `820 KB`。
 *
 * 名字不叫 `mb`：`EnvirScreen` 与 `VoiceScreen` 里各有一个私有的 `mb(bytes)`，
 * 而 Kotlin 的同包顶层函数与私有函数会撞成 "Conflicting overloads"
 * （`private` 只限制可见性，不参与重载解析的区分）。
 */
internal fun sizeLabel(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/**
 * 把 [input] 复制到 [output]，最多 [limit] 字节。
 *
 * @param limit `<= 0` = 不限制。
 * @param onProgress 每 512 KB 报一次（`(已写, 上限)`）。上限为 0 时第二个参数是 0，
 *   调用方据此显示"不知道总量"。
 * @return 写了多少字节。
 * @throws ImportTooLarge 超过上限。**调用方负责删掉写了一半的东西**——
 *   这一层不知道 `output` 背后是一个文件还是一个流，删不动。
 */
internal fun copyWithLimit(
    input: InputStream,
    output: OutputStream,
    limit: Long,
    onProgress: ((Long, Long) -> Unit)? = null,
): Long {
    val buffer = ByteArray(64 * 1024)
    var done = 0L
    var last = 0L
    while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        done += read
        // **先判再写**：写完再判的话，超限那一刻已经把那一块写进盘了。
        if (limit > 0 && done > limit) {
            throw ImportTooLarge(limitBytes = limit, writtenBytes = done)
        }
        output.write(buffer, 0, read)
        if (onProgress != null && (done - last > 512 * 1024)) {
            last = done
            onProgress(done, limit.coerceAtLeast(0))
        }
    }
    output.flush()
    onProgress?.invoke(done, limit.coerceAtLeast(0))
    return done
}

/**
 * 同上，但直接落文件，并且**失败时把写了一半的文件删掉**。
 *
 * 这是绝大多数调用点要的形状：`copyTo(File)` 之后如果超限，
 * 盘上留一个半截文件只会让下一次导入叠一份。
 */
internal fun copyToFileWithLimit(
    input: InputStream,
    target: File,
    limit: Long,
    onProgress: ((Long, Long) -> Unit)? = null,
): Long = try {
    target.outputStream().use { output ->
        copyWithLimit(input, output, limit, onProgress)
    }
} catch (error: ImportTooLarge) {
    // 删掉半截文件再往上抛：这一层知道 target 是文件，所以能删。
    runCatching { target.delete() }
    throw error
}
