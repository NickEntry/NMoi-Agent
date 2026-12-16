package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 公式布局（D569 阶段 4）：比例、基线、分数高度、上下标缩放。
 */
class MathLayoutTest {

    private fun glyphSize(box: MathBox): Float? =
        (box.content as? MathContent.Glyph)?.size

    @Test
    fun fraction_height_is_numerator_plus_denominator_plus_air() {
        val box = layoutMath(parseMath("\\frac{a}{b}"), 20f)
        val frac = box.content as MathContent.Frac
        val expected = frac.numerator.height + frac.denominator.height + frac.gap * 2
        assertEquals(expected, box.height, 0.01f)
        assertTrue("分数要比单个字高", box.height > 20f)
    }

    @Test
    fun scripts_shrink_to_seventy_percent() {
        val box = layoutMath(parseMath("x^2"), 20f)
        val script = box.content as MathContent.Script
        assertEquals(20f, glyphSize(script.base)!!, 0.01f)
        assertEquals(20f * MATH_SCRIPT_SCALE, glyphSize(script.sup!!)!!, 0.01f)
        assertTrue("上标要在基线之上", script.supY < box.ascent)
    }

    @Test
    fun sqrt_is_wider_and_taller_than_its_body() {
        val body = layoutMath(parseMath("x+1"), 20f)
        val box = layoutMath(parseMath("\\sqrt{x+1}"), 20f)
        assertTrue(box.width > body.width)
        assertTrue(box.height > body.height)
    }

    @Test
    fun delimited_wraps_body_and_keeps_its_baseline() {
        val body = layoutMath(parseMath("x"), 20f)
        val box = layoutMath(parseMath("\\left( x \\right)"), 20f)
        val delimited = box.content as MathContent.Delimited
        assertTrue(box.width > body.width)
        assertEquals(box.ascent, delimited.bodyY + body.ascent, 0.01f)
        assertEquals(delimited.bodyX + body.width + delimited.right.width, box.width, 0.01f)
    }

    @Test
    fun row_width_is_the_sum_of_children() {
        val box = layoutMath(parseMath("a+b"), 20f)
        val row = box.content as MathContent.Row
        val sum = row.items.sumOf { it.box.width.toDouble() }.toFloat()
        assertEquals(sum, box.width, 0.01f)
    }

    @Test
    fun unknown_command_is_laid_out_as_text() {
        val box = layoutMath(parseMath("\\foo"), 20f)
        assertTrue(box.width > 0f)
        val glyph = box.content as MathContent.Glyph
        assertEquals("\\foo", glyph.text)
    }
}
