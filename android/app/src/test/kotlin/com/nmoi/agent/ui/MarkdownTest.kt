package com.nmoi.agent.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown 解析与行内样式（D569 阶段 0）。
 *
 * 这一层钉住的是两件真 bug：`$x$` / `$$x$$` 认不出，以及行内嵌套会错
 * （`**a *b* c**` 里的 `*b*` 被当普通字符）。
 */
class MarkdownTest {

    private fun inline(text: String) = inlineMarkdown(text, Color.Black, Color.Blue)

    private fun hasMonospace(text: String): Boolean =
        inline(text).spanStyles.any { it.item.fontFamily == FontFamily.Monospace }

    @Test
    fun single_char_math_is_recognized() {
        val styled = inline("\$x\$")
        assertEquals("\$x\$", styled.text)
        assertTrue("单字符公式要认：${styled.text}", hasMonospace("\$x\$"))
    }

    @Test
    fun display_math_is_recognized() {
        val styled = inline("\$\$x\$\$")
        assertEquals("\$\$x\$\$", styled.text)
        assertTrue("显示公式要认：${styled.text}", hasMonospace("\$\$x\$\$"))
    }

    @Test
    fun math_inside_a_sentence_is_recognized() {
        assertTrue(hasMonospace("a \$x\$ b"))
    }

    @Test
    fun prices_are_not_math() {
        val styled = inline("\$5 和 \$6")
        assertEquals("\$5 和 \$6", styled.text)
        assertFalse("价格不该被当成公式", styled.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test
    fun bold_can_contain_italic() {
        val styled = inline("**a *b* c**")
        assertEquals("a b c", styled.text)
        val bold = styled.spanStyles.firstOrNull { it.item.fontWeight == FontWeight.Bold }
        val italic = styled.spanStyles.firstOrNull { it.item.fontStyle == FontStyle.Italic }
        assertTrue("外层粗体要在", bold != null)
        assertTrue("内层斜体要在", italic != null)
        assertTrue("斜体要落在粗体里面", italic!!.start >= bold!!.start && italic.end <= bold.end)
    }

    @Test
    fun italic_can_contain_bold() {
        val styled = inline("*a **b** c*")
        assertEquals("a b c", styled.text)
        assertTrue(styled.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(styled.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun code_does_not_parse_markers_inside() {
        val styled = inline("`**x**`")
        assertEquals("**x**", styled.text)
        assertTrue(styled.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
        assertFalse("代码里不该解析粗体", styled.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
    }

    @Test
    fun strikethrough_still_works() {
        val styled = inline("~~删掉~~")
        assertEquals("删掉", styled.text)
        assertTrue(styled.spanStyles.any { it.item.textDecoration != null })
    }

    @Test
    fun blocks_split_headings_lists_and_code() {
        val blocks = parseMarkdown(
            "# 标题\n\n- 一项\n\n```kt\nval a = 1\n```\n\n> 引用\n\n---\n\n正文",
        )
        assertEquals(
            listOf(
                MdKind.Heading,
                MdKind.Bullet,
                MdKind.Code,
                MdKind.Quote,
                MdKind.Rule,
                MdKind.Paragraph,
            ),
            blocks.map { it.kind },
        )
        assertEquals(1, blocks[0].level)
        assertEquals("kt", blocks[2].lang)
        assertEquals("val a = 1", blocks[2].text)
    }

    // ---------------------------------------------------------------------
    // 阶段 2：块级可嵌套
    // ---------------------------------------------------------------------

    @Test
    fun a_list_item_can_hold_a_code_block() {
        val blocks = parseMarkdown("- 一项\n  ```kt\n  val a = 1\n  ```")
        assertEquals(1, blocks.size)
        val item = blocks.single()
        assertEquals(MdKind.Bullet, item.kind)
        assertEquals("一项", item.text)
        val code = item.children.single()
        assertEquals(MdKind.Code, code.kind)
        assertEquals("kt", code.lang)
        assertEquals("val a = 1", code.text)
    }

    @Test
    fun a_quote_can_hold_a_list() {
        val blocks = parseMarkdown("> - 一\n> - 二")
        assertEquals(1, blocks.size)
        val quote = blocks.single()
        assertEquals(MdKind.Quote, quote.kind)
        assertEquals(listOf(MdKind.Bullet, MdKind.Bullet), quote.children.map { it.kind })
        assertEquals(listOf("一", "二"), quote.children.map { it.text })
    }

    @Test
    fun two_level_quote_nests() {
        val blocks = parseMarkdown("> > 内容")
        val outer = blocks.single()
        assertEquals(MdKind.Quote, outer.kind)
        val inner = outer.children.single()
        assertEquals(MdKind.Quote, inner.kind)
        assertEquals("内容", inner.children.single().text)
    }

    @Test
    fun nested_lists_keep_their_children() {
        val blocks = parseMarkdown("- a\n  - b\n    - c")
        val first = blocks.single()
        assertEquals("a", first.text)
        val second = first.children.single()
        assertEquals("b", second.text)
        val third = second.children.single()
        assertEquals("c", third.text)
        assertTrue(third.children.isEmpty())
    }

    @Test
    fun ten_levels_of_nesting_do_not_crash() {
        val source = "> ".repeat(10) + "深层"
        val blocks = parseMarkdown(source)
        assertEquals(1, blocks.size)
        assertEquals(MdKind.Quote, blocks.single().kind)
        // 超过 8 层之后余下的内容被当成段落，不再继续展开。
        var depth = 0
        var current: MdBlock = blocks.single()
        while (current.children.isNotEmpty()) {
            current = current.children.single()
            depth += 1
        }
        assertEquals(MdKind.Paragraph, current.kind)
        assertTrue("深度应当被封顶：$depth", depth <= 8)
    }

    // ---------------------------------------------------------------------
    // 阶段 3：表格
    // ---------------------------------------------------------------------

    @Test
    fun a_gfm_table_parses_header_aligns_and_rows() {
        val source = """
            | 名字 | 数量 | 备注 | 默认 |
            | :--- | ---: | :---: | --- |
            | 甲 | 3 | 好 | x |
            | 乙 | 12 | 一般 | y |
        """.trimIndent()
        val blocks = parseMarkdown(source)
        val block = blocks.single()
        assertEquals(MdKind.Table, block.kind)
        val table = block.table!!
        assertEquals(listOf("名字", "数量", "备注", "默认"), table.header)
        assertEquals(
            listOf(MdAlign.Left, MdAlign.Right, MdAlign.Center, MdAlign.None),
            table.aligns,
        )
        assertEquals(listOf(listOf("甲", "3", "好", "x"), listOf("乙", "12", "一般", "y")), table.rows)
        assertTrue(table.raw.contains("| 名字 | 数量 | 备注 | 默认 |"))
    }

    @Test
    fun ragged_rows_are_normalized_to_the_header_width() {
        val source = """
            | a | b | c |
            | --- | --- | --- |
            | 1 | 2 |
            | 1 | 2 | 3 | 4 |
        """.trimIndent()
        val table = parseMarkdown(source).single().table!!
        assertEquals(listOf("1", "2", ""), table.rows[0])
        assertEquals(listOf("1", "2", "3"), table.rows[1])
    }

    @Test
    fun escaped_pipes_stay_in_one_cell() {
        val source = """
            | 项 | 说明 |
            | --- | --- |
            | a \| b | 含竖线 |
        """.trimIndent()
        val table = parseMarkdown(source).single().table!!
        assertEquals(listOf("a | b", "含竖线"), table.rows.single())
    }

    @Test
    fun a_table_stops_at_a_blank_line() {
        val source = """
            | a | b |
            | --- | --- |
            | 1 | 2 |

            后面的段落
        """.trimIndent()
        val blocks = parseMarkdown(source)
        assertEquals(listOf(MdKind.Table, MdKind.Paragraph), blocks.map { it.kind })
        assertEquals(1, blocks[0].table!!.rows.size)
        assertEquals("后面的段落", blocks[1].text)
    }

    @Test
    fun pipe_text_without_a_delimiter_stays_a_paragraph() {
        val blocks = parseMarkdown("a | b\n不是分隔行")
        assertEquals(1, blocks.size)
        assertEquals(MdKind.Paragraph, blocks.single().kind)
    }
}
