package com.nmoi.agent.ui.Terminal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 粘贴与输入法的字节换算（D478 / D488）。
 *
 * 这一层错起来**不报错**：粘一段多行文本进 `vim`，每一行被自动缩进再推一次，
 * 看着像"这终端坏了"。所以每条判据都按"进去的字节是什么"写。
 */
class TerminalInputTest {

    private fun text(bytes: ByteArray) = String(bytes, Charsets.UTF_8)

    @Test
    fun `粘贴把换行换成回车`() {
        val out = TerminalInput.pasteBytes("a\nb", bracketed = false)
        assertEquals("a\rb", text(out))
    }

    /** 程序没要 `?2004` 时**不许**加那两个转义序列：`sh` 会把它们当普通字符打出来。 */
    @Test
    fun `没要包起来就不加转义序列`() {
        val out = TerminalInput.pasteBytes("echo hi", bracketed = false)
        assertArrayEquals("echo hi".toByteArray(Charsets.UTF_8), out)
    }

    /** 要了就整段包起来，包里那段只做 LF→CR，别的原样。 */
    @Test
    fun `要了包起来就两头加 200 与 201`() {
        val out = TerminalInput.pasteBytes("a\nb", bracketed = true)
        val expected = "\u001b[200~a\rb\u001b[201~".toByteArray(Charsets.UTF_8)
        assertArrayEquals(expected, out)
    }

    /** 空文本也要包：`vim` 收到一对空包比收到一个孤零零的开始符好。 */
    @Test
    fun `空文本包起来是空的`() {
        val out = TerminalInput.pasteBytes("", bracketed = true)
        assertEquals("\u001b[200~\u001b[201~", text(out))
    }

    /** 中文与 emoji 按 UTF-8 走多字节，不被拆开。 */
    @Test
    fun `中文与 emoji 原样过去`() {
        val out = TerminalInput.pasteBytes("你好🙂", bracketed = false)
        assertEquals("你好🙂", text(out))
        assertTrue(out.size > 6)
    }
}
