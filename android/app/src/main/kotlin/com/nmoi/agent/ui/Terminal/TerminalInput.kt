package com.nmoi.agent.ui.Terminal

/**
 * 键盘输入怎么变成字节（D478）。
 *
 * 这一份不碰 Android、不碰 Compose：它只是"前后两段文本 → 该发什么"。
 * 单独抽出来是因为它错起来**不报错**——表现是"打一个字屏幕上出现两个"，
 * 或者"拼音打完了 shell 里多出一串字母"。
 */
internal object TerminalInput {

    /**
     * 前后两段文本的差。
     *
     * `BasicTextField` 给的是"改完之后整段"，不是"这次敲了什么"。整段写进 PTY
     * 会把已经发过的字符再发一遍。判据是**公共前缀之后新增的那一段**：
     * 输入法一次 commit 可能给好几个字（"你好"），那几个都要发出去。
     *
     * 变短（退格）返回空：退格由底栏那颗 ⌫ 发 `\x7f`，不走这里。
     */
    fun diff(before: String, after: String): String {
        if (after == before) return ""
        if (after.length <= before.length) return ""
        var index = 0
        val limit = minOf(before.length, after.length)
        while (index < limit && before[index] == after[index]) index++
        return after.substring(index)
    }

    /**
     * 输入法给的一段文本 → 要写进 PTY 的字节。
     *
     * 两件事：
     * 1. `\n` 换成 `\r`——输入法的换行键给的是 `\n`，而终端的回车是 `\r`
     *    （`\n` 在 PTY 里只换行不回行首，表现是"斜着一路往右下方走"）；
     * 2. 按 UTF-8 出字节。中文与 emoji 在这里走的是多字节，不需要额外处理。
     */
    fun bytesFor(text: String): ByteArray = text.replace("\n", "\r").toByteArray(Charsets.UTF_8)

    /** `ESC[200~`（粘贴开始）。 */
    private val PASTE_OPEN = byteArrayOf(0x1B, 0x5B, 0x32, 0x30, 0x30, 0x7E)

    /** `ESC[201~`（粘贴结束）。 */
    private val PASTE_CLOSE = byteArrayOf(0x1B, 0x5B, 0x32, 0x30, 0x31, 0x7E)

    /**
     * 粘贴进终端要送的字节（D488）。
     *
     * 两件事一起做：
     *
     * 1. `\n` → `\r`：输入法与剪贴板给的都是 `\n`，而终端的回车是 `\r`。
     *    裸 `\n` 在 PTY 里只换行不回行首，表现是"斜着一路往右下走"。
     * 2. **程序要求 `?2004` 时**，整段外面包一层 `ESC[200~` … `ESC[201~`。
     *    不包的话，粘一段多行文本进 `vim`，自动缩进会把每一行越推越右——
     *    那是 `vim` 把每个 `\r` 当成"用户敲了回车"，于是按缩进规则补空格。
     *
     * 包里那一段**不做 `\n` → `\r` 之外的任何改写**：路径里的空格、引号、
     * `~` 都是原样的。粘贴不等于执行，执行是用户按回车那一下。
     */
    fun pasteBytes(text: String, bracketed: Boolean): ByteArray {
        val body = bytesFor(text)
        if (!bracketed) return body
        val out = ByteArray(PASTE_OPEN.size + body.size + PASTE_CLOSE.size)
        PASTE_OPEN.copyInto(out, 0)
        body.copyInto(out, PASTE_OPEN.size)
        PASTE_CLOSE.copyInto(out, PASTE_OPEN.size + body.size)
        return out
    }
}
