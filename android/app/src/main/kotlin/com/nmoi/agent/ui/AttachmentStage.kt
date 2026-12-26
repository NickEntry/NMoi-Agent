package com.nmoi.agent.ui

import java.io.File
import java.util.zip.ZipFile

/**
 * 从备份包里把一条附件解到暂存目录（D490）。
 *
 * # 为什么单独一份
 *
 * 它只碰 `File` 与 `ZipFile`，不碰 Android、不碰库——所以能在 JVM 单测里直接跑。
 * 混在 [KelivoImport] 里就只能靠真机验，而"路径拼错"这种事的表现是
 * **每张图都没搬**，看起来却像"这份包本来就没有附件"。
 *
 * # 拼法只有这一处
 *
 * 计划里给的是 `root` + `relative`（从它那边 `kelivo-file:///images/<名>` 拆出来的两段），
 * zip 条目名就是 `root/relative`。原生层只认宿主绝对路径，它看不到 zip，
 * 所以必须在这里落成文件再交过去。
 *
 * # 逃逸挡两次
 *
 * `relative` 已经在 Rust 那侧挡过一遍（`..`、`.`、空段一律拒）。这里是**另一处**拼路径，
 * 所以再挡一次：条目名的每一段都不许是 `..` / `.` / 空，解出来的文件也必须仍在
 * `attachmentRoot` 之下。两处都挡不是重复，是哪一处被改坏都还有另一处。
 */
internal object AttachmentStage {

    /**
     * 解一条附件，返回宿主路径。
     *
     * 找不到条目、条目是目录、路径不合法——一律返回 `null`。调用方把 `null`
     * 写成一条警告（"包里找不到 images/x.png"），而不是静默少一张图。
     */
    fun extract(
        zip: File,
        attachmentRoot: File,
        root: String,
        relative: String,
        seq: Int,
        /**
         * 单条目最多多少字节（D567）。`<= 0` = 不限制。
         *
         * 由调用方从设置里读（这一层不碰 `Context`，测试要能直接调）：
         * 读设置是"这台手机上的偏好"，不是解包这件事的一部分。
         */
        limitBytes: Long = 0L,
    ): File? {
        val entryName = "$root/$relative"
        // 条目名里不许有 `..` 段：zip 的条目名可以任意，读的人得自己挡。
        if (entryName.split('/').any { it == ".." || it == "." || it.isEmpty() }) return null
        val target = File(attachmentRoot, seq.toString())
        val canonicalRoot = attachmentRoot.canonicalFile
        if (!target.canonicalFile.path.startsWith(canonicalRoot.path + File.separator)) return null
        return runCatching {
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry(entryName) ?: return null
                if (entry.isDirectory) return null
                target.parentFile?.mkdirs()
                // 体积上限（D567 / 审查 R-05）：一个高压缩比的条目能把分区写满，
                // 而 `ZipEntry.size` 是包自己声明的、不可信——按实际写出的字节算。
                archive.getInputStream(entry).use { input ->
                    copyToFileWithLimit(input, target, limitBytes)
                }
                target
            }
        }.getOrNull()
    }
}
