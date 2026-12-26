package com.nmoi.agent.ui.Terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 屏幕窗口与输入差分（D478）。
 *
 * 两处都是"错了不报错"的地方：窗口算错的表现是"往上翻时最后一行跳一下"，
 * 差分算错的表现是"打一个字屏幕上出现两个"。
 */
class TerminalViewTest {

    private var cols = 6

    private fun terminal(cols: Int = 6, rows: Int = 3): VtTerminal {
        this.cols = cols
        return VtTerminal(cols, rows)
    }

    private fun ViewRow.text(): String = TerminalView.lineText(this, cols)

    @Test
    fun `贴着底部时窗口就是当前屏`() {
        val t = terminal()
        t.feed("a\r\nb\r\nc")
        val rows = TerminalView.window(t.screen, scrollback = 0, rows = 3)
        assertEquals(3, rows.size)
        assertEquals("a", rows[0].text())
        assertEquals("b", rows[1].text())
        assertEquals("c", rows[2].text())
        assertTrue(rows.none { it.history })
    }

    @Test
    fun `往上翻一行时最上面那行换成历史`() {
        val t = terminal()
        t.feed("1\r\n2\r\n3\r\n4")
        // 3 行屏写 4 行：1 进了历史。
        assertEquals(1, t.screen.history.size)
        val rows = TerminalView.window(t.screen, scrollback = 1, rows = 3)
        assertEquals("1", rows[0].text())
        assertEquals("2", rows[1].text())
        assertEquals("3", rows[2].text())
        assertTrue(rows[0].history)
        assertTrue(!rows[1].history)
    }

    @Test
    fun `翻到底时窗口顶端是最旧的一行`() {
        val t = terminal()
        t.feed("1\r\n2\r\n3\r\n4\r\n5")
        val max = TerminalView.maxScrollback(t.screen)
        assertEquals(2, max)
        val rows = TerminalView.window(t.screen, scrollback = max, rows = 3)
        assertEquals("1", rows[0].text())
        assertEquals("2", rows[1].text())
        assertEquals("3", rows[2].text())
    }

    @Test
    fun `翻过头不会崩，也不会给出空窗口`() {
        val t = terminal()
        t.feed("x")
        val rows = TerminalView.window(t.screen, scrollback = 99, rows = 3)
        assertEquals(3, rows.size)
        assertEquals("x", rows[0].text())
    }

    @Test
    fun `历史不足一屏时上面补空行，不重复显示当前屏`() {
        val t = terminal()
        t.feed("only")
        val rows = TerminalView.window(t.screen, scrollback = 0, rows = 3)
        assertEquals("only", rows[0].text())
        assertEquals("", rows[1].text())
        assertEquals("", rows[2].text())
    }

    @Test
    fun `行文本里宽字符的续格不占位置`() {
        val t = terminal(cols = 10, rows = 2)
        t.feed("中a")
        val rows = TerminalView.window(t.screen, scrollback = 0, rows = 2)
        assertEquals("中a", rows[0].text())
    }

    @Test
    fun `空格的格子要保留，行尾的空格要去掉`() {
        val t = terminal(cols = 10, rows = 2)
        t.feed("a b   ")
        val rows = TerminalView.window(t.screen, scrollback = 0, rows = 2)
        assertEquals("a b", rows[0].text())
    }

    @Test
    fun `输入差分只取新增的那一段`() {
        assertEquals("a", TerminalInput.diff("", "a"))
        assertEquals("b", TerminalInput.diff("a", "ab"))
        // 输入法一次 commit 给两个字：两个都要发。
        assertEquals("你好", TerminalInput.diff("", "你好"))
        // 没变、变短（退格）：都不发。
        assertEquals("", TerminalInput.diff("ab", "ab"))
        assertEquals("", TerminalInput.diff("ab", "a"))
    }

    @Test
    fun `差分认不出中段插入时退化成整段`() {
        // `BasicTextField` 只在末尾追加（我们的用法），但万一中段插入：
        // 取公共前缀之后的部分——宁可多发几个字，也不能一个都不发。
        assertEquals("Xb", TerminalInput.diff("ab", "aXb"))
    }

    @Test
    fun `输入法给的换行要换成回车`() {
        assertEquals("\r", String(TerminalInput.bytesFor("\n"), Charsets.UTF_8))
        assertEquals("a\rb", String(TerminalInput.bytesFor("a\nb"), Charsets.UTF_8))
        // 中文按 UTF-8 出字节（一个字符三个字节）。
        assertEquals(3, TerminalInput.bytesFor("中").size)
    }
}
