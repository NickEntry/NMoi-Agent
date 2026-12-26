package com.nmoi.agent.ui.Terminal

/**
 * 画面上的一行（D478）。
 *
 * [chars] / [fg] / [bg] / [flags] 加 [base] 才是"这一行的第 col 格"。
 *
 * 为什么不直接拷一份出来：一帧要画 24 行，每行拷四个数组就是 96 次分配，
 * 60 帧就是一秒近 6000 次——GC 一抖，滚动就掉帧。当前屏的行直接指回网格的数组，
 * 只有历史行是它自己那一份（历史本来就不在网格里）。
 *
 * [blank] 是"补在窗口里的空行"：它没有数组，读哪一格都是"没有字、默认色"。
 * 用一个布尔代替四个长度 0 的数组，省的是每帧都要分配的那一份。
 */
internal class ViewRow(
    val chars: Array<String?>,
    val fg: IntArray,
    val bg: IntArray,
    val flags: IntArray,
    val base: Int,
    /** 这一行是不是滚出屏幕的历史。历史行不画光标。 */
    val history: Boolean,
    val blank: Boolean = false,
) {
    fun charAt(col: Int): String? = if (blank) null else chars[base + col]

    fun fgAt(col: Int): Int = if (blank) CellAttr.DEFAULT else fg[base + col]

    fun bgAt(col: Int): Int = if (blank) CellAttr.DEFAULT else bg[base + col]

    fun flagsAt(col: Int): Int = if (blank) 0 else flags[base + col]
}

/**
 * 把"当前屏 + 历史"折成要画的若干行（D478）。
 *
 * 单独抽出来是因为"往上翻"这件事有两个边界很容易写错：翻到底时窗口的**下沿**
 * 要对齐屏幕最后一行，翻到顶时**上沿**要对齐最旧的一行；而历史不足一屏时
 * 中间那一段既不是历史也不是当前屏的末尾。这些都不需要 Compose 才能测。
 */
internal object TerminalView {

    /** 最多能往上翻多少行。 */
    fun maxScrollback(screen: VtScreen): Int = screen.history.size

    /**
     * 取 [rows] 行。`scrollback = 0` 是"贴着底部"（正常状态）。
     *
     * 返回值长度**一定是** [rows]：不足的部分用空行补齐。让画布去判断"这一行不存在"
     * 会让光标与选中那些坐标多一套分支。
     */
    fun window(screen: VtScreen, scrollback: Int, rows: Int): List<ViewRow> {
        val cols = screen.cols
        val history = screen.history
        val offset = scrollback.coerceIn(0, history.size)
        val out = ArrayList<ViewRow>(rows)
        // 窗口**下沿**对齐"当前屏最后一行 + 翻上去的行数"。
        // 用 `total - offset - rows` 而不是 `total - screen.rows - offset`：
        // 画布报上来的行数与网格还没对上时（resize 差一帧），前者显示的是底部
        // 那几行——那正是用户正在看的位置；后者会显示顶部，看起来像"跳了一下"。
        val total = history.size + screen.rows
        val start = (total - offset - rows).coerceAtLeast(0)
        for (index in 0 until rows) {
            val at = start + index
            when {
                at < history.size -> {
                    val row = history[at]
                    out += ViewRow(row.chars, row.fg, row.bg, row.flags, base = 0, history = true)
                }

                at - history.size < screen.rows -> {
                    val row = at - history.size
                    out += ViewRow(
                        chars = screen.chars,
                        fg = screen.fg,
                        bg = screen.bg,
                        flags = screen.flags,
                        base = row * cols,
                        history = false,
                    )
                }

                else -> out += blank()
            }
        }
        return out
    }

    private val emptyChars = arrayOfNulls<String>(0)
    private val emptyInts = IntArray(0)

    private fun blank(): ViewRow = ViewRow(
        chars = emptyChars,
        fg = emptyInts,
        bg = emptyInts,
        flags = emptyInts,
        base = 0,
        history = true,
        blank = true,
    )

    /** 这一行拼成文本（复制用）。宽字符的续格跳过。 */
    fun lineText(row: ViewRow, cols: Int): String {
        val builder = StringBuilder()
        for (col in 0 until cols) {
            when (val char = row.charAt(col)) {
                // 空格子：真的一格空白。
                null -> builder.append(' ')
                // 续格：被左边那个宽字符吃掉了，不占位置。
                "" -> Unit
                else -> builder.append(char)
            }
        }
        return builder.toString().trimEnd()
    }
}
