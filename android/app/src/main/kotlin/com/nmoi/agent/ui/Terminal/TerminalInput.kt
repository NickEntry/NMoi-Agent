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
}
