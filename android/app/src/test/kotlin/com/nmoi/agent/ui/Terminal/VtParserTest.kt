package com.nmoi.agent.ui.Terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VT 解析器与网格（D478）。
 *
 * 这一层错起来**不报错**：屏幕上少一个字、颜色不对、`vim` 退出后一片残留。
 * 所以每条判据都按"输入字节 → 网格上第几行第几列是什么"来写，
 * 不写"大概画对了"。
 */
class VtParserTest {

    private fun terminal(cols: Int = 20, rows: Int = 5): VtTerminal = VtTerminal(cols, rows)

    private fun VtTerminal.row(index: Int): String = TerminalView.lineText(
        TerminalView.window(screen, scrollback = 0, rows = screen.rows)[index],
        cols,
    )

    /** `CSI ? 2004 h/l`：程序要求粘贴要包起来（D488）。 */
    @Test
    fun `括号粘贴模式跟着程序开关`() {
        val t = terminal()
        assertFalse(t.bracketedPaste)
        t.feed("\u001b[?2004h")
        assertTrue(t.bracketedPaste)
        t.feed("\u001b[?2004l")
        assertFalse(t.bracketedPaste)
    }

    /** 别的私有模式不该顺手把 `?2004` 一起改掉（`vim` 会连着发好几条）。 */
    @Test
    fun `别的模式开关不影响括号粘贴`() {
        val t = terminal()
        t.feed("\u001b[?2004h")
        t.feed("\u001b[?25l")
        assertTrue(t.bracketedPaste)
        assertFalse(t.screen.cursorVisible)
    }

    @Test
    fun `普通字符落在光标处，光标跟着走`() {
        val t = terminal()
        t.feed("abc")
        assertEquals("abc", t.row(0))
        assertEquals(0, t.screen.cursorRow)
        assertEquals(3, t.screen.cursorCol)
    }

    @Test
    fun `回车与换行分开算`() {
        val t = terminal()
        t.feed("ab\r\ncd")
        assertEquals("ab", t.row(0))
        assertEquals("cd", t.row(1))
        // 只换行不回车：接着上一列往下走。
        t.feed("\r\n\r\nX")
        assertEquals(3, t.screen.cursorRow)
    }

    @Test
    fun `光标绝对定位是 1 起算`() {
        val t = terminal()
        t.feed("\u001b[3;5Hx")
        assertEquals(2, t.screen.cursorRow)
        assertEquals("    x", t.row(2))
    }

    @Test
    fun `光标相对移动`() {
        val t = terminal()
        t.feed("\u001b[3;3H")
        t.feed("\u001b[2A")  // 上 2
        assertEquals(0, t.screen.cursorRow)
        t.feed("\u001b[1B")  // 下 1
        assertEquals(1, t.screen.cursorRow)
        t.feed("\u001b[4C")  // 右 4
        assertEquals(6, t.screen.cursorCol)
        t.feed("\u001b[2D")  // 左 2
        assertEquals(4, t.screen.cursorCol)
        t.feed("\u001b[G")   // 行首（0 当默认值 1）
        assertEquals(0, t.screen.cursorCol)
    }

    @Test
    fun `清行三种模式`() {
        val t = terminal()
        t.feed("abcdefghij")
        t.feed("\u001b[1;5H")
        t.feed("\u001b[0K")          // 光标到行尾
        assertEquals("abcd", t.row(0))

        t.feed("efghij")
        t.feed("\u001b[1;5H")
        t.feed("\u001b[1K")          // 行首到光标（含光标那一格）
        assertEquals("     fghij", t.row(0))

        t.feed("\u001b[2K")          // 整行
        assertEquals("", t.row(0))
    }

    @Test
    fun `清屏不移动光标，清屏后还能接着写`() {
        val t = terminal()
        t.feed("first\r\nsecond")
        t.feed("\u001b[2J\u001b[H")
        assertEquals("", t.row(0))
        t.feed("new")
        assertEquals("new", t.row(0))
    }

    @Test
    fun `SGR 基本色与 256 色与真彩`() {
        val t = terminal()
        t.feed("\u001b[31mR")
        assertEquals(Palette.xterm256(1), t.screen.fgAt(0, 0))

        t.feed("\u001b[0m\u001b[38;5;196mX")
        assertEquals(Palette.xterm256(196), t.screen.fgAt(0, 1))

        t.feed("\u001b[0m\u001b[38;2;10;20;30mY")
        assertEquals(Palette.argb(10, 20, 30), t.screen.fgAt(0, 2))

        // 重置之后回到"用主题色"。
        t.feed("\u001b[0mZ")
        assertEquals(CellAttr.DEFAULT, t.screen.fgAt(0, 3))
    }

    @Test
    fun `SGR 属性位可以叠也可以关`() {
        val t = terminal()
        t.feed("\u001b[1;4;7mA")
        val flags = t.screen.flagsAt(0, 0)
        assertTrue(flags and CellAttr.BOLD != 0)
        assertTrue(flags and CellAttr.UNDERLINE != 0)
        assertTrue(flags and CellAttr.INVERSE != 0)

        t.feed("\u001b[22;24;27mB")
        val cleared = t.screen.flagsAt(0, 1)
        assertEquals(0, cleared and CellAttr.BOLD)
        assertEquals(0, cleared and CellAttr.UNDERLINE)
        assertEquals(0, cleared and CellAttr.INVERSE)
    }

    @Test
    fun `扩展色缺参数时只跳过这一段，后面的属性还在`() {
        val t = terminal()
        // 38 后面没有 5/2：这一段认不出来，但 1（粗体）必须照样生效。
        t.feed("\u001b[38;1mA")
        assertTrue(t.screen.flagsAt(0, 0) and CellAttr.BOLD != 0)
    }

    @Test
    fun `自动换行：写到最后一列不立刻换，再写一个才换`() {
        val t = terminal(cols = 5, rows = 3)
        t.feed("abcde")
        assertEquals(0, t.screen.cursorRow)
        assertEquals(4, t.screen.cursorCol)
        assertEquals("abcde", t.row(0))
        t.feed("f")
        assertEquals(1, t.screen.cursorRow)
        assertEquals("f", t.row(1))
    }

    @Test
    fun `关掉自动换行之后不换行，原地覆盖`() {
        val t = terminal(cols = 5, rows = 3)
        t.feed("\u001b[?7l")
        t.feed("abcdefg")
        assertEquals(0, t.screen.cursorRow)
        assertEquals("abcdg", t.row(0))
    }

    @Test
    fun `宽字符占两格，第二格是续格`() {
        val t = terminal(cols = 10)
        t.feed("中文")
        assertEquals("中", t.screen.charAt(0, 0))
        assertTrue(t.screen.isContinuation(0, 1))
        assertEquals("文", t.screen.charAt(0, 2))
        assertTrue(t.screen.isContinuation(0, 3))
        assertEquals(4, t.screen.cursorCol)
    }

    @Test
    fun `宽字符在最后一列放不下就先换行`() {
        val t = terminal(cols = 4, rows = 3)
        t.feed("abc中")
        assertEquals("abc", t.row(0))
        assertEquals("中", t.row(1))
    }

    @Test
    fun `覆盖宽字符的一半时另一半要清掉`() {
        val t = terminal(cols = 10)
        t.feed("中")
        t.feed("\u001b[1;2Hx")   // 落在"中"的右半格上：左半要一起清掉
        assertEquals(" x", t.row(0))

        t.feed("\u001b[2J\u001b[1;1H中")
        t.feed("\u001b[1;1Hy")   // 落在"中"的左半格上：右半的续格要一起清掉
        assertEquals("y", t.screen.charAt(0, 0))
        assertNull(t.screen.charAt(0, 1))
        assertEquals("y", t.row(0))
    }

    @Test
    fun `UTF-8 被切在两块之间也能拼回来`() {
        val t = terminal()
        val bytes = "中文".toByteArray(Charsets.UTF_8)
        // 一个字一个字地喂，模拟 PTY 把一次输出切碎。
        for (byte in bytes) t.feed(byteArrayOf(byte))
        assertEquals("中", t.screen.charAt(0, 0))
        assertEquals("文", t.screen.charAt(0, 2))
    }

    @Test
    fun `转义序列被切在两块之间也能认出来`() {
        val t = terminal()
        t.feed("\u001b[3")
        t.feed("1mX")
        assertEquals(Palette.xterm256(1), t.screen.fgAt(0, 0))
        assertEquals("X", t.screen.charAt(0, 0))
    }

    @Test
    fun `半截 UTF-8 之后接一个普通字节：坏的那半截变替换字符`() {
        val t = terminal()
        t.feed(byteArrayOf(0xE4.toByte(), 0xB8.toByte()))  // "中" 的前两个字节
        t.feed("a".toByteArray())
        assertEquals("\uFFFD", t.screen.charAt(0, 0))
        assertEquals("a", t.screen.charAt(0, 1))
    }

    @Test
    fun `备用屏：切进去再切回来，主屏原样回来`() {
        val t = terminal(cols = 10, rows = 3)
        t.feed("主屏内容")
        t.feed("\u001b[?1049h")
        t.feed("\u001b[2J\u001b[Hvim 画面")
        assertEquals("vim 画面", t.row(0))
        t.feed("\u001b[?1049l")
        assertEquals("主屏内容", t.row(0))
        assertFalse(t.screen.altScreen)
    }

    @Test
    fun `光标显隐跟着问号模式走`() {
        val t = terminal()
        assertTrue(t.screen.cursorVisible)
        t.feed("\u001b[?25l")
        assertFalse(t.screen.cursorVisible)
        t.feed("\u001b[?25h")
        assertTrue(t.screen.cursorVisible)
    }

    @Test
    fun `应用光标键模式`() {
        val t = terminal()
        t.feed("\u001b[?1h")
        assertTrue(t.screen.appCursorKeys)
        t.feed("\u001b[?1l")
        assertFalse(t.screen.appCursorKeys)
    }

    @Test
    fun `滚出屏幕的行进历史，翻回去还在`() {
        val t = terminal(cols = 10, rows = 3)
        t.feed("1\r\n2\r\n3\r\n4\r\n5")
        // 3 行屏，写 5 行：前两行进历史。
        assertEquals(2, t.screen.history.size)
        assertEquals("1", t.screen.history[0].chars.joinToString("") { it ?: "" })
        assertEquals("2", t.screen.history[1].chars.joinToString("") { it ?: "" })
        assertEquals("3", t.row(0))
    }

    @Test
    fun `历史有上限，最旧的先丢`() {
        val t = terminal(cols = 4, rows = 2)
        t.screen.historyLimit = 3
        t.feed("1\r\n2\r\n3\r\n4\r\n5\r\n6")
        // 6 行写进 2 行屏：滚 4 次，历史里是 1..4，上限 3 把最旧的丢掉 → 2,3,4。
        assertEquals(3, t.screen.history.size)
        assertEquals("2", t.screen.history[0].chars.joinToString("") { it ?: "" })
    }

    @Test
    fun `滚动区：区域外的不动`() {
        val t = terminal(cols = 6, rows = 5)
        t.feed("a\r\nb\r\nc\r\nd\r\ne")
        t.feed("\u001b[2;4r")        // 滚动区 = 第 2..4 行
        t.feed("\u001b[4;1H")        // 光标到滚动区底
        t.feed("\n")                 // 触发一次滚动
        assertEquals("a", t.row(0))
        assertEquals("c", t.row(1))
        assertEquals("d", t.row(2))
        assertEquals("", t.row(3))
        assertEquals("e", t.row(4))
    }

    @Test
    fun `插入与删除行只在滚动区内`() {
        val t = terminal(cols = 6, rows = 4)
        t.feed("a\r\nb\r\nc\r\nd")
        t.feed("\u001b[2;1H\u001b[L")
        assertEquals("a", t.row(0))
        assertEquals("", t.row(1))
        assertEquals("b", t.row(2))
        assertEquals("c", t.row(3))

        t.feed("\u001b[2;1H\u001b[M")
        assertEquals("a", t.row(0))
        assertEquals("b", t.row(1))
        assertEquals("c", t.row(2))
    }

    @Test
    fun `插入与删除字符`() {
        val t = terminal(cols = 8)
        t.feed("abcdef")
        t.feed("\u001b[1;3H\u001b[2@")
        assertEquals("ab  cdef", t.row(0))
        t.feed("\u001b[1;3H\u001b[2P")
        assertEquals("abcdef", t.row(0))
    }

    @Test
    fun `制表位每八列一个，可以清`() {
        val t = terminal(cols = 30)
        t.feed("\tX")
        assertEquals("        X", t.row(0))
        assertEquals(9, t.screen.cursorCol)
    }

    @Test
    fun `清掉全部制表位之后跳到最后一行`() {
        val t = terminal(cols = 10)
        t.feed("\u001b[3g")
        t.feed("\tX")
        assertEquals("         X", t.row(0))
    }

    @Test
    fun `resize 按新宽度重放，换行位置跟着变`() {
        val t = terminal(cols = 5, rows = 4)
        t.feed("abcdef")
        assertEquals("abcde", t.row(0))
        assertEquals("f", t.row(1))

        t.resize(10, 4)
        assertEquals("abcdef", t.row(0))
        assertEquals("", t.row(1))
    }

    @Test
    fun `同尺寸 resize 不动画面`() {
        val t = terminal(cols = 6, rows = 3)
        t.feed("hello")
        val before = t.generation
        t.resize(6, 3)
        assertEquals(before, t.generation)
        assertEquals("hello", t.row(0))
    }

    @Test
    fun `不认识的控制序列不吞掉后面的正文`() {
        val t = terminal()
        t.feed("\u001b[?1000h")   // 鼠标上报：不认，但只能丢掉它自己
        t.feed("abc")
        assertEquals("abc", t.row(0))
        t.feed("\u001b]0;标题\u0007")  // OSC 标题
        t.feed("d")
        assertEquals("abcd", t.row(0))
    }

    @Test
    fun `光标报告回给 PTY`() {
        val t = terminal(cols = 10, rows = 4)
        t.feed("\u001b[2;3H")
        t.feed("\u001b[6n")
        val out = t.takeOutbox()
        assertEquals(1, out.size)
        assertEquals("\u001b[2;3R", String(out[0], Charsets.ISO_8859_1))
        // 取走之后要清空，否则每一拍都会重发一遍。
        assertTrue(t.takeOutbox().isEmpty())
    }

    @Test
    fun `复制屏幕文本时宽字符的续格不占位置`() {
        val t = terminal(cols = 10, rows = 2)
        t.feed("中a")
        assertEquals("中a\n", t.screenText() + "\n")
    }

    @Test
    fun `Reset 之后历史也清掉`() {
        val t = terminal(cols = 4, rows = 2)
        t.feed("1\r\n2\r\n3")
        assertTrue(t.screen.history.isNotEmpty())
        t.feed("\u001bc")
        assertTrue(t.screen.history.isEmpty())
        assertEquals("", t.row(0))
    }

    @Test
    fun `宽度表：中文与 emoji 占两格，组合符号不占`() {
        assertEquals(2, VtWidth.of(0x4E2D))
        assertEquals(2, VtWidth.of(0x1F600))
        assertEquals(1, VtWidth.of('a'.code))
        assertEquals(0, VtWidth.of(0x0301))
        assertEquals(2, VtWidth.of("中".codePointAt(0)))
    }
}
