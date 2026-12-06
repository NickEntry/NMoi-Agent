package com.nmoi.agent.ui.theme

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题色的算术（D516）。
 *
 * 这一条最该测的是**看不清**：色值算错不会崩、也不会编译报错，只会"字压在底色上糊成一片"。
 * 所以主色与容器色上的字，逐档 × 深浅两套各验一次对比度（WCAG 正文线 4.5）。
 *
 * 另一样容易被改坏的是**默认那一档**：它必须是现在这四个字面值。
 * 如果哪天有人"顺手统一一下"，界面就会在没人要求的情况下换一套蓝。
 */
class AccentTest {

    private val presets = Accent.entries.filter { it != Accent.Default }

    @Test
    fun 默认那一档就是现在在用的四个值() {
        val dark = Accent.Default.roles(dark = true)
        assertEquals(0xFF8AB4F8.toInt(), dark.primary)
        assertEquals(0xFF101014.toInt(), dark.onPrimary)
        assertEquals(0xFF2A3A55.toInt(), dark.container)
        assertEquals(0xFFD7E3FF.toInt(), dark.onContainer)

        val light = Accent.Default.roles(dark = false)
        assertEquals(0xFF2F5BD0.toInt(), light.primary)
        assertEquals(0xFFFFFFFF.toInt(), light.onPrimary)
        assertEquals(0xFFD8E2FF.toInt(), light.container)
        assertEquals(0xFF001945.toInt(), light.onContainer)
    }

    @Test
    fun 认不出的档位当默认() {
        assertEquals(Accent.Default, Accent.of(null))
        assertEquals(Accent.Default, Accent.of(""))
        assertEquals(Accent.Default, Accent.of("nope"))
        assertEquals(Accent.Teal, Accent.of("teal"))
    }

    @Test
    fun 同一档在深色下比浅色亮() {
        for (accent in presets) {
            val dark = AccentMath.relativeLuminance(accent.roles(dark = true).primary)
            val light = AccentMath.relativeLuminance(accent.roles(dark = false).primary)
            assertTrue("${accent.label}：深色那一档应该更亮", dark > light)
        }
    }

    @Test
    fun 主色上的字够清楚() {
        for (accent in Accent.entries) {
            for (dark in listOf(true, false)) {
                val roles = accent.roles(dark)
                val ratio = AccentMath.contrastRatio(roles.primary, roles.onPrimary)
                assertTrue(
                    "${accent.label}（深色=$dark）主色上的字只有 %.2f:1".format(ratio),
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun 容器色上的字也够清楚() {
        for (accent in Accent.entries) {
            for (dark in listOf(true, false)) {
                val roles = accent.roles(dark)
                val ratio = AccentMath.contrastRatio(roles.container, roles.onContainer)
                assertTrue(
                    "${accent.label}（深色=$dark）容器色上的字只有 %.2f:1".format(ratio),
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun 六档不会配出同一个色() {
        val primaries = presets.map { it.roles(dark = true).primary }
        assertEquals(primaries.size, primaries.toSet().size)
    }

    @Test
    fun 换明度不改色相() {
        for (accent in presets) {
            for (lightness in listOf(0.42f, 0.72f)) {
                val target = AccentMath.withLightness(accent.seed, lightness)
                val seedHue = AccentMath.toHsl(accent.seed).first
                val targetHue = AccentMath.toHsl(target).first
                val gap = abs(seedHue - targetHue).let { minOf(it, 360f - it) }
                assertTrue("${accent.label}：色相漂了 ${gap}°", gap <= 4f)
                val actual = AccentMath.toHsl(target).third
                assertEquals(lightness.toDouble(), actual.toDouble(), 0.02)
            }
        }
    }

    @Test
    fun 明度推到两头就是黑白() {
        assertEquals(AccentMath.BLACK, AccentMath.withLightness(0xFF14B8A6.toInt(), 0f))
        assertEquals(AccentMath.WHITE, AccentMath.withLightness(0xFF14B8A6.toInt(), 1f))
    }

    @Test
    fun 对比度的两个端点() {
        assertEquals(21.0, AccentMath.contrastRatio(AccentMath.BLACK, AccentMath.WHITE), 0.001)
        assertEquals(1.0, AccentMath.contrastRatio(AccentMath.BLACK, AccentMath.BLACK), 0.001)
    }

    @Test
    fun 黑底写白字白底写黑字() {
        assertEquals(AccentMath.WHITE, AccentMath.readableOn(AccentMath.BLACK))
        assertEquals(AccentMath.BLACK, AccentMath.readableOn(AccentMath.WHITE))
    }

    @Test
    fun 混色的两个端点与中点() {
        val black = AccentMath.BLACK
        val white = AccentMath.WHITE
        assertEquals(black, AccentMath.mix(black, white, 0f))
        assertEquals(white, AccentMath.mix(black, white, 1f))
        // 黑白中点：三通道各自 127/128，绝不会越界成负值或 >255
        val middle = AccentMath.mix(black, white, 0.5f)
        assertEquals(127, (middle shr 16) and 0xFF)
        assertEquals(127, (middle shr 8) and 0xFF)
        assertEquals(127, middle and 0xFF)
    }

    @Test
    fun 混色不越界() {
        val a = 0xFF00FF00.toInt()
        val b = 0xFFFF00FF.toInt()
        assertEquals(a, AccentMath.mix(a, b, -5f))
        assertEquals(b, AccentMath.mix(a, b, 5f))
    }

    @Test
    fun 十六进制的写法() {
        assertEquals("#8AB4F8", AccentMath.hexOf(0xFF8AB4F8.toInt()))
        assertEquals("#000000", AccentMath.hexOf(AccentMath.BLACK))
    }

    @Test
    fun 色相换算来回一趟不漂() {
        for (hue in listOf(0f, 38f, 142f, 174f, 258f, 350f)) {
            val rgb = AccentMath.fromHsl(hue, 0.85f, 0.5f)
            val back = AccentMath.toHsl(rgb).first
            val gap = abs(back - hue).let { minOf(it, 360f - it) }
            assertTrue("色相 $hue 转回来成了 $back", gap <= 3f)
            assertNotEquals(0, rgb)
        }
    }
}