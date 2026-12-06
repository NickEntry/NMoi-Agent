package com.nmoi.agent.ui

import java.security.MessageDigest

/**
 * 「我」这一份身份的规矩（D515）：名字怎么规整、头像文件叫什么、缩到多大、哪些该扫掉。
 *
 * 这一半**不碰 Android**：名字的空白与长度、哈希、文件名、缩放算式、目录里哪些是头像文件。
 * 碰位图与 `File` 的那一半在 `AvatarStore`，碰偏好的在 `UserProfile`；分开是因为
 * 这里能被 JVM 单测打到——本地编不了 Kotlin，只有 CI 那两分钟的 `kotlin` job 会告诉我。
 *
 * # 为什么头像按内容哈希命名
 *
 * 同一张图选两次只该落一份；换头像之后旧的那份按名字就能认出来（不需要额外一张表）。
 * 名字取哈希前 16 位（64 bit）：一个人一辈子换不了 2^32 张头像，撞不上。
 *
 * # 为什么两样都不进库
 *
 * 名字与头像是"这台设备上的我长什么样"，跟会话无关，也不该跟着库导出跑到别人机器上——
 * 那是别人的脸。名字与文件名都记在偏好里（`nmoi_user/name`、`nmoi_user/avatar`）。
 */
internal object ProfileRules {

    /** 没设过、或者清空之后的名字。 */
    const val NAME_DEFAULT = "我"

    /** 名字最多几个字。抬头那一行本来就窄，再长也只是一串省略号。 */
    const val NAME_MAX = 12

    /** 存下来的长边上限（px）。256 够 3 倍屏上 40dp 的圆标，放大到 72dp 也不糊。 */
    const val MAX_EDGE = 256

    /** 收进来的原图上限。与聊天里发图同一条线（8 MB），不另立一个数。 */
    const val MAX_SOURCE_BYTES = 8 * 1024 * 1024

    const val EXT_PNG = "png"
    const val EXT_JPEG = "jpg"

    /** 文件名里那一段哈希有多少个字符（每字符 4 bit）。 */
    const val KEY_CHARS = 16

    private const val HEX = "0123456789abcdef"

    /**
     * 我们自己起的名字长这样：16 个十六进制 + `.jpg` / `.png`。
     *
     * 扫旧头像时只认这一种形状——目录里将来要是多了别的东西（用户手动放的、别的功能放的），
     * 不认识的**一律不动**。删错文件比留几个孤儿文件贵得多。
     */
    private val OUR_NAME = Regex("^[0-9a-f]{$KEY_CHARS}\\.(jpg|png)$")

    /**
     * 名字的规整：首尾空白去掉、中间连续空白并成一个、最多 [NAME_MAX] 个字、空则 [NAME_DEFAULT]。
     *
     * 「清空 = 回到默认」是有意的：界面上没有"没有名字"这一档——分享出去的 Markdown
     * 总得有个称呼，而那一条从前写死的是"我"。
     */
    fun cleanName(text: String): String {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        return clean.take(NAME_MAX).trim().ifBlank { NAME_DEFAULT }
    }

    /** 内容哈希：同一个字节序列永远同一个名字，这是"选两次只落一份"的全部依据。 */
    fun keyOf(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(KEY_CHARS)
        for (index in 0 until KEY_CHARS / 2) {
            val value = digest[index].toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    /** `<哈希前16位>.<ext>`。 */
    fun fileName(key: String, ext: String): String = "${key.take(KEY_CHARS)}.$ext"

    /**
     * PNG 进 → PNG 出，其余 JPEG。
     *
     * 与发图那条规矩相同（`ImageCompress`）：PNG 可能有透明，转 JPEG 会变黑底，
     * 圆标里那一圈黑边就是这么来的。认不出的 mime 当 JPEG——头像最后总得有个格式。
     */
    fun extOf(mime: String?): String =
        if (mime?.equals("image/png", ignoreCase = true) == true) EXT_PNG else EXT_JPEG

    /** 等比缩进 `edge × edge` 的框里；只缩不放（小图原样，别为了凑满糊一遍）。 */
    fun scaleTo(width: Int, height: Int, edge: Int = MAX_EDGE): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        val long = maxOf(width, height)
        if (long <= edge) return width to height
        val scale = edge.toFloat() / long
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    fun isOurs(name: String): Boolean = OUR_NAME.matches(name)

    /** 目录里该扫掉的那些：是我们的名字，但不是现在用的这一份。`keep = null` 时全扫。 */
    fun orphans(names: List<String>, keep: String?): List<String> =
        names.filter { it != keep && isOurs(it) }
}