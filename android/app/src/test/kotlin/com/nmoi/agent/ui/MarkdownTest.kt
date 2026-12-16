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
}
