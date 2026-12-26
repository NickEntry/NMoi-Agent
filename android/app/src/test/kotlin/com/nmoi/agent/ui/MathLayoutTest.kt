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

    // ---------------------------------------------------------------------
    // 阶段 6（D609）：矩阵、分段、重音、极限
    // ---------------------------------------------------------------------

    @Test
    fun pmatrix_is_wrapped_in_delimiters_and_holds_every_cell() {
        val box = layoutMath(parseMath("""\begin{pmatrix} a & b \\ c & d \end{pmatrix}"""), 20f)
        val delimited = box.content as MathContent.Delimited
        assertTrue("左括号要有宽度", delimited.left.width > 0f)
        assertTrue("右括号要有宽度", delimited.right.width > 0f)
        val matrix = delimited.body.content as MathContent.Matrix
        assertEquals(2, matrix.cells.size)
        assertEquals(2, matrix.cells[0].size)
        assertTrue("两行要比一行高", delimited.body.height > 20f)
        assertEquals(delimited.bodyX + delimited.body.width + delimited.right.width, box.width, 0.01f)
    }

    @Test
    fun cases_has_a_left_brace_only() {
        val box = layoutMath(parseMath("""\begin{cases} x & x>0 \\ -x & x<0 \end{cases}"""), 20f)
        val delimited = box.content as MathContent.Delimited
        assertTrue(delimited.left.width > 0f)
        assertEquals(0f, delimited.right.width, 0.001f)
    }

    @Test
    fun accent_adds_room_above_the_body() {
        val body = layoutMath(parseMath("x"), 20f)
        val box = layoutMath(parseMath("""\hat{x}"""), 20f)
        val accent = box.content as MathContent.Accent
        assertEquals("hat", accent.kind)
        assertTrue("重音要占在正文上面", box.ascent > body.ascent)
        assertEquals(body.descent, box.descent, 0.01f)
    }

    @Test
    fun limit_subscript_sits_below_the_base() {
        val box = layoutMath(parseMath("""\lim_{x \to 0}"""), 20f)
        val under = box.content as MathContent.Under
        assertTrue("下标要在基线下面", under.underY > under.base.ascent)
        assertTrue("总高度要容得下下标", box.height > under.base.height)
    }
}
