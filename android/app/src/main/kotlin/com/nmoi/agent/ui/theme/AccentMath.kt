package com.nmoi.agent.ui.theme

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 配色的算术（D516）：明度、混色、WCAG 对比度、以及"这个底上该写字还是写黑"。
 *
 * 一律收 **Int ARGB**、不用 `Color`、也不用 `android.graphics.Color`：
 * 后两者在 JVM 单测里要么是桩（一调就 `Stub!`）、要么要拉一整套图形类；
 * 而这一份正是最该被测的——算错了不会崩，只会"字看不清"。
 * 同一个理由见 `SystemBarColors.kt`。
 *
 * 对比度按 WCAG 2.x 的算法（相对亮度带 gamma 反推），不是简单平均亮度：
 * 平均亮度会把深蓝判成"够深"，于是白字压上去糊成一片。
 */
internal object AccentMath {

    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()

    /** WCAG 的相对亮度（0 = 黑，1 = 白）。 */
    fun relativeLuminance(argb: Int): Double {
        fun channel(value: Int): Double {
            val c = value.coerceIn(0, 255) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val r = channel((argb shr 16) and 0xFF)
        val g = channel((argb shr 8) and 0xFF)
        val b = channel(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** 两色的对比度，1.0（一样）到 21.0（黑白）。正文要 4.5，大字与控件边界要 3.0。 */
    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val high = max(la, lb)
        val low = min(la, lb)
        return (high + 0.05) / (low + 0.05)
    }

    /** 这个底色上该写什么色的字：黑与白里对比度更高的那个。 */
    fun readableOn(background: Int): Int =
        if (contrastRatio(background, WHITE) >= contrastRatio(background, BLACK)) WHITE else BLACK

    /** 按比例混两色（`t = 0` 取 [a]，`t = 1` 取 [b]）。 */
    fun mix(a: Int, b: Int, t: Float): Int {
        val ratio = t.coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * ratio).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /**
     * 换明度、不动色相与饱和度。
     *
     * 自定义主色只靠这一个算子：同一个"青"，深色主题要亮的那一档（字压在上面才看得见），
     * 浅色主题要暗的那一档。换一套色相就够，不该连色相都跟着漂。
     */
    fun withLightness(argb: Int, lightness: Float): Int {
        val (hue, saturation, _) = toHsl(argb)
        return fromHsl(hue, saturation, lightness.coerceIn(0f, 1f))
    }

    /** RGB → HSL。色相 0–360，饱和度与明度 0–1。 */
    fun toHsl(argb: Int): Triple<Float, Float, Float> {
        val r = ((argb shr 16) and 0xFF) / 255f
        val g = ((argb shr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val lightness = (maxC + minC) / 2f
        val delta = maxC - minC
        if (delta <= 0f) return Triple(0f, 0f, lightness)
        val saturation = if (lightness > 0.5f) {
            delta / (2f - maxC - minC)
        } else {
            delta / (maxC + minC)
        }
        val hue = when (maxC) {
            r -> 60f * (((g - b) / delta) % 6f)
            g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }
        return Triple((hue + 360f) % 360f, saturation.coerceIn(0f, 1f), lightness)
    }

    /** HSL → RGB。 */
    fun fromHsl(hue: Float, saturation: Float, lightness: Float): Int {
        val h = ((hue % 360f) + 360f) % 360f
        val s = saturation.coerceIn(0f, 1f)
        val l = lightness.coerceIn(0f, 1f)
        val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = l - c / 2f
        val (r1, g1, b1) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun channel(value: Float): Int = ((value + m) * 255f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (channel(r1) shl 16) or (channel(g1) shl 8) or channel(b1)
    }

    /** `#RRGGBB`，给日志与验证用（界面上不发 hex，用户看的是色块）。 */
    fun hexOf(argb: Int): String =
        "#%02X%02X%02X".format((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
}