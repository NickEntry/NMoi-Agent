package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LaTeX 子集解析（D569 阶段 4）。判据是节点形状，不是像素。
 */
class MathParserTest {

    private fun sym(text: String, upright: Boolean = false) = MathNode.Symbol(text, upright)

    @Test
    fun script_parses_sup_and_sub() {
        assertEquals(
            MathNode.Script(sym("x"), sup = sym("2", upright = true), sub = null),
            parseMath("x^2"),
        )
        assertEquals(
            MathNode.Script(sym("x"), sup = sym("2", upright = true), sub = sym("i")),
            parseMath("x_i^2"),
        )
        assertEquals(
            MathNode.Script(sym("x"), sup = sym("2", upright = true), sub = sym("i")),
            parseMath("x^2_i"),
        )
    }

    @Test
    fun frac_parses_numerator_and_denominator() {
        assertEquals(
            MathNode.Frac(sym("a"), sym("b")),
            parseMath("\\frac{a}{b}"),
        )
        assertEquals(
            MathNode.Frac(sym("1", upright = true), sym("2", upright = true)),
            parseMath("\\dfrac{1}{2}"),
        )
    }

    @Test
    fun sqrt_parses_optional_index() {
        assertEquals(
            MathNode.Sqrt(index = null, body = sym("x")),
            parseMath("\\sqrt{x}"),
        )
        assertEquals(
            MathNode.Sqrt(index = sym("3", upright = true), body = sym("x")),
            parseMath("\\sqrt[3]{x}"),
        )
    }

    @Test
    fun greek_and_common_symbols_map_to_unicode() {
        val node = parseMath("\\alpha + \\beta")
        assertTrue(node is MathNode.Row)
        val children = (node as MathNode.Row).children
        assertEquals(sym("α"), children[0])
        assertEquals(sym("+", upright = true), children[1])
        assertEquals(sym("β"), children[2])

        val symbols = parseMath("\\times \\div \\pm \\cdot \\leq \\geq \\neq \\approx \\infty \\sum \\prod \\int")
        val texts = (symbols as MathNode.Row).children.map { (it as MathNode.Symbol).text }
        assertEquals(listOf("×", "÷", "±", "·", "≤", "≥", "≠", "≈", "∞", "∑", "∏", "∫"), texts)
    }

    @Test
    fun left_right_becomes_delimited() {
        val node = parseMath("\\left( x + 1 \\right)")
        assertTrue(node is MathNode.Delimited)
        val delimited = node as MathNode.Delimited
        assertEquals("(", delimited.left)
        assertEquals(")", delimited.right)
        assertTrue(delimited.body is MathNode.Row)
    }

    @Test
    fun text_keeps_its_content_verbatim() {
        assertEquals(MathNode.Text("中文 + 空格"), parseMath("\\text{中文 + 空格}"))
    }

    @Test
    fun unknown_commands_are_kept_raw() {
        assertEquals(MathNode.Unknown("\\foo"), parseMath("\\foo"))
    }

    @Test
    fun sum_with_limits_parses_as_script_of_symbol() {
        val node = parseMath("\\sum_{i=1}^{n}")
        assertTrue(node is MathNode.Script)
        val script = node as MathNode.Script
        assertEquals(sym("∑"), script.base)
        assertTrue(script.sup != null)
        assertTrue(script.sub != null)
    }

    @Test
    fun empty_source_is_an_empty_row() {
        assertEquals(MathNode.Row(emptyList()), parseMath(""))
    }

    // ---------------------------------------------------------------------
    // 阶段 6（D609）：矩阵、分段、重音、极限
    // ---------------------------------------------------------------------

    @Test
    fun pmatrix_parses_rows_and_cells() {
        val node = parseMath("""\begin{pmatrix} a & b \\ c & d \end{pmatrix}""")
        assertTrue(node is MathNode.Matrix)
        val matrix = node as MathNode.Matrix
        assertEquals("(", matrix.left)
        assertEquals(")", matrix.right)
        assertEquals(2, matrix.rows.size)
        assertEquals(listOf(sym("a"), sym("b")), matrix.rows[0])
        assertEquals(listOf(sym("c"), sym("d")), matrix.rows[1])
    }

    @Test
    fun cases_has_a_left_brace_and_no_right_delimiter() {
        val node = parseMath("""\begin{cases} x & x>0 \\ -x & x<0 \end{cases}""")
        val matrix = node as MathNode.Matrix
        assertEquals("{", matrix.left)
        assertEquals("", matrix.right)
        assertEquals(2, matrix.rows.size)
        assertEquals(2, matrix.rows[0].size)
    }

    @Test
    fun accents_wrap_their_body() {
        assertEquals(MathNode.Accent("hat", sym("x")), parseMath("""\hat{x}"""))
        assertEquals(MathNode.Accent("overline", sym("A")), parseMath("""\overline{A}"""))
        assertEquals(MathNode.Accent("vec", sym("v")), parseMath("""\vec{v}"""))
    }

    @Test
    fun limit_operators_put_their_subscript_below() {
        val node = parseMath("""\lim_{x \to 0}""")
        assertTrue(node is MathNode.Under)
        val under = node as MathNode.Under
        assertEquals(sym("lim", upright = true), under.base)
        assertTrue(under.under is MathNode.Row)

        // 普通函数名仍是正体符号，下标跟在右边（不是正下方）。
        assertEquals(sym("log", upright = true), parseMath("""\log"""))
        val script = parseMath("""\log_2""") as MathNode.Script
        assertEquals(sym("log", upright = true), script.base)
        assertEquals(sym("2", upright = true), script.sub)
    }
}
