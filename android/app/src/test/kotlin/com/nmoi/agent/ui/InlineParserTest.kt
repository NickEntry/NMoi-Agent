package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行内词法树（D569 阶段 1）。
 *
 * 判据是节点形状，不是像素：转义、嵌套、代码/公式原样、价格不算公式。
 */
class InlineParserTest {

    private fun text(value: String) = InlineNode.Text(value)

    @Test
    fun plain_text_stays_one_node() {
        assertEquals(listOf(text("普通文字")), parseInline("普通文字"))
    }

    @Test
    fun bold_italic_strike_and_code() {
        assertEquals(
            listOf(InlineNode.Bold(listOf(text("粗")))),
            parseInline("**粗**"),
        )
        assertEquals(
            listOf(InlineNode.Italic(listOf(text("斜")))),
            parseInline("*斜*"),
        )
        assertEquals(
            listOf(InlineNode.Strike(listOf(text("删")))),
            parseInline("~~删~~"),
        )
        assertEquals(
            listOf(InlineNode.Code("**原样**")),
            parseInline("`**原样**`"),
        )
    }

    @Test
    fun bold_and_italic_nest_both_ways() {
        assertEquals(
            listOf(
                InlineNode.Bold(
                    listOf(
                        text("a "),
                        InlineNode.Italic(listOf(text("b"))),
                        text(" c"),
                    ),
                ),
            ),
            parseInline("**a *b* c**"),
        )
        assertEquals(
            listOf(
                InlineNode.Italic(
                    listOf(
                        text("a "),
                        InlineNode.Bold(listOf(text("b"))),
                        text(" c"),
                    ),
                ),
            ),
            parseInline("*a **b** c*"),
        )
        assertEquals(
            listOf(InlineNode.Bold(listOf(InlineNode.Italic(listOf(text("a")))))),
            parseInline("***a***"),
        )
    }

    @Test
    fun backslash_escapes_markers() {
        assertEquals(listOf(text("*不是斜体*")), parseInline("\\*不是斜体\\*"))
        assertEquals(listOf(text("\$x\$")), parseInline("\\\$x\\\$"))
        assertEquals(listOf(text("\\")), parseInline("\\\\"))
    }

    @Test
    fun code_keeps_everything_verbatim() {
        assertEquals(
            listOf(InlineNode.Code("*a* \$x\$ _b_")),
            parseInline("`*a* \$x\$ _b_`"),
        )
    }

    @Test
    fun math_single_and_display() {
        assertEquals(
            listOf(InlineNode.Math("x", display = false)),
            parseInline("\$x\$"),
        )
        assertEquals(
            listOf(InlineNode.Math("x", display = true)),
            parseInline("\$\$x\$\$"),
        )
        assertEquals(
            listOf(text("a "), InlineNode.Math("x", display = false), text(" b")),
            parseInline("a \$x\$ b"),
        )
    }

    @Test
    fun prices_and_unclosed_dollar_stay_text() {
        assertEquals(listOf(text("\$5 和 \$6")), parseInline("\$5 和 \$6"))
        assertEquals(listOf(text("\$x")), parseInline("\$x"))
        assertEquals(listOf(text("\$x\$1")), parseInline("\$x\$1"))
    }

    @Test
    fun underscore_inside_words_is_not_italic() {
        assertEquals(listOf(text("snake_case_name")), parseInline("snake_case_name"))
        assertEquals(listOf(text("a_b_c")), parseInline("a_b_c"))
        assertEquals(
            listOf(text("a "), InlineNode.Italic(listOf(text("b"))), text(" c")),
            parseInline("a _b_ c"),
        )
    }

    @Test
    fun link_keeps_label_nodes_and_url() {
        assertEquals(
            listOf(
                InlineNode.Link(
                    label = listOf(text("文字")),
                    url = "https://example.com",
                ),
            ),
            parseInline("[文字](https://example.com)"),
        )
        assertEquals(
            listOf(
                InlineNode.Link(
                    label = listOf(InlineNode.Bold(listOf(text("粗")))),
                    url = "https://example.com",
                ),
            ),
            parseInline("[**粗**](https://example.com)"),
        )
    }

    @Test
    fun unclosed_markers_stay_text() {
        assertEquals(listOf(text("**半截")), parseInline("**半截"))
        assertEquals(listOf(text("`半截")), parseInline("`半截"))
        assertTrue(parseInline("~~半截").single() is InlineNode.Text)
    }
}
