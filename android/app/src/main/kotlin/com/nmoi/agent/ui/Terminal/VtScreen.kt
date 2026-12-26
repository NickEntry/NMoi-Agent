package com.nmoi.agent.ui.Terminal

/**
 * 一格文字的属性位（D478）。
 *
 * 存成位掩码而不是一堆布尔：一屏 40×24 = 960 格，每格三个布尔就是 2880 个字段，
 * 而它每 16 ms 可能整屏换一遍。位掩码是一个 Int。
 */
internal object CellAttr {
    /** "用主题的颜色"，不是某个具体色值。深色主题下同一个格子要跟着变。 */
    const val DEFAULT: Int = Int.MIN_VALUE

    const val BOLD = 1
    const val DIM = 2
    const val ITALIC = 4
    const val UNDERLINE = 8
    const val INVERSE = 16
    const val HIDDEN = 32
    const val STRIKE = 64
}

/** xterm 那套调色板。解析器只认序号，色值在这里落成 ARGB。 */
internal object Palette {
    private val basic = intArrayOf(
        0xFF000000.toInt(), 0xFFCD0000.toInt(), 0xFF00CD00.toInt(), 0xFFCDCD00.toInt(),
        0xFF0000EE.toInt(), 0xFFCD00CD.toInt(), 0xFF00CDCD.toInt(), 0xFFE5E5E5.toInt(),
        0xFF7F7F7F.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt(),
        0xFF5C5CFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFFFF.toInt(),
    )

    /**
     * 256 色表的第 [index] 项。
     *
     * 三段：0–15 是 ANSI 那十六个；16–231 是 6×6×6 的立方（每档 0 或 55+40n）；
     * 232–255 是 24 级灰。越界按最近的端点算——宁可颜色差一点，也不要抛出去把整屏打掉。
     */
    fun xterm256(index: Int): Int {
        if (index < 0) return basic[0]
        if (index < 16) return basic[index]
        if (index < 232) {
            val n = index - 16
            val r = n / 36
            val g = (n % 36) / 6
            val b = n % 6
            return argb(level(r), level(g), level(b))
        }
        val gray = 8 + (index.coerceAtMost(255) - 232) * 10
        return argb(gray, gray, gray)
    }

    private fun level(value: Int): Int = if (value == 0) 0 else 55 + value * 40

    fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}

/** 滚出屏幕的一行。数组长度等于当时的列数——重建之后所有行都是新列数。 */
internal class HistoryRow(
    val chars: Array<String?>,
    val fg: IntArray,
    val bg: IntArray,
    val flags: IntArray,
)

/**
 * 一块终端网格（D478）。
 *
 * # `chars` 里三种值，别混
 *
 * - `null`：空格子（没写过东西）。
 * - 空串 `""`：**续格**——这一格被左边那个宽字符吃掉了。
 * - 其余：那个字符本身（可能是一个代理对，所以是 `String` 不是 `Char`）。
 *
 * 空串当续格标记是必须的：`null` 既表示"空格子"又当续格用的时候，
 * `chars[i] == null && chars[i-1] != null` 既可能是"续格"，也可能是"刚写了一个字、
 * 右边还没写"——按前者处理就会把刚写的字清成空格（写 `abc` 得到 `  c`）。
 *
 * # 为什么解析器不直接管光标
 *
 * 光标、滚动区、备用屏都是"这一屏的状态"，不是"这一段字节的状态"。
 * 放进解析器的话，重建（resize 重放）就没地方放初始值了。
 */
internal class VtScreen(val cols: Int, val rows: Int) {

    var chars: Array<String?> = arrayOfNulls(cols * rows)
        private set
    var fg: IntArray = IntArray(cols * rows) { CellAttr.DEFAULT }
        private set
    var bg: IntArray = IntArray(cols * rows) { CellAttr.DEFAULT }
        private set
    var flags: IntArray = IntArray(cols * rows)
        private set

    var cursorRow = 0
    var cursorCol = 0
    var cursorVisible = true
    var scrollTop = 0
    var scrollBottom = rows - 1
    var autowrap = true
    var insertMode = false
    var appCursorKeys = false
    var originMode = false
    var newlineMode = false

    /**
     * `CSI ? 2004 h`：程序要求"粘贴要包起来"（D488）。
     *
     * `vim` / `zsh` 收到 `ESC[200~ … ESC[201~` 之后会把中间那一段**当文本插入**，
     * 不逐字解释——不包的话，粘一段多行文本进去，`vim` 的自动缩进会把每一行
     * 越推越右。所以这个位要跟着程序的请求走，不能由我们决定。
     */
    var bracketedPaste = false

    var altScreen = false
        private set

    /** 当前画笔（SGR 的状态）。解析器改它，写入格子时照抄。 */
    var penFg = CellAttr.DEFAULT
    var penBg = CellAttr.DEFAULT
    var penFlags = 0

    /** 在最后一列写下一个字之后置上：**下一个**字才换行，这一个还留在本行末。 */
    var pendingWrap = false
        private set

    /** 滚出屏幕的行，最旧的在前面。 */
    val history = ArrayDeque<HistoryRow>()
    var historyLimit = 2000

    private var savedRow = 0
    private var savedCol = 0
    private var savedPenFg = CellAttr.DEFAULT
    private var savedPenBg = CellAttr.DEFAULT
    private var savedPenFlags = 0

    private var mainChars: Array<String?>? = null
    private var mainFg: IntArray? = null
    private var mainBg: IntArray? = null
    private var mainFlags: IntArray? = null
    private var mainRow = 0
    private var mainCol = 0

    /** 制表位。默认每八列一个；`ESC H` 加一个，`CSI 3 g` 全清。 */
    private val tabs = BooleanArray(cols) { it % 8 == 0 }

    fun charAt(row: Int, col: Int): String? = chars[row * cols + col]

    /** 这一格是不是宽字符的续格（被左边吃掉的那一格）。 */
    fun isContinuation(row: Int, col: Int): Boolean {
        val text = chars[row * cols + col]
        return text != null && text.isEmpty()
    }

    fun fgAt(row: Int, col: Int): Int = fg[row * cols + col]

    fun bgAt(row: Int, col: Int): Int = bg[row * cols + col]

    fun flagsAt(row: Int, col: Int): Int = flags[row * cols + col]

    fun clearAll() {
        chars.fill(null)
        fg.fill(CellAttr.DEFAULT)
        bg.fill(CellAttr.DEFAULT)
        flags.fill(0)
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        scrollTop = 0
        scrollBottom = rows - 1
    }

    /** `ESC c`：整份回到出厂状态，连历史一起丢。 */
    fun reset() {
        clearAll()
        history.clear()
        penFg = CellAttr.DEFAULT
        penBg = CellAttr.DEFAULT
        penFlags = 0
        autowrap = true
        insertMode = false
        originMode = false
        newlineMode = false
        appCursorKeys = false
        cursorVisible = true
        bracketedPaste = false
        altScreen = false
        mainChars = null
    }

    // ---- 写入 ----------------------------------------------------------

    /**
     * 放一个字符。
     *
     * [width] 是显示宽度：1 普通、2 宽字符、0 组合符号（贴到前一个格子上）。
     */
    fun put(text: String, width: Int) {
        if (width == 0) {
            combine(text)
            return
        }
        if (pendingWrap) {
            cursorCol = 0
            lineFeed()
            pendingWrap = false
        }
        if (width == 2 && cursorCol >= cols - 1) {
            // 宽字符只剩一列放不下：先换行。xterm 也是这么做的，
            // 硬塞会把右边那半截留在下一行开头，看着像错位。
            cursorCol = 0
            lineFeed()
        }
        if (insertMode) shiftRight(cursorRow, cursorCol, width)
        val index = cursorRow * cols + cursorCol
        // 覆盖到一个宽字符的**续格**：左边那个字的一半要一起清掉，
        // 否则屏幕上会是"半个字 + 新字"。
        if (isContinuation(cursorRow, cursorCol)) {
            chars[index - 1] = null
            flags[index - 1] = 0
        }
        // 覆盖到一个宽字符的**左半**：它占的续格也要清掉。
        if (cursorCol + 1 < cols && chars[index] != null && isContinuation(cursorRow, cursorCol + 1)) {
            chars[index + 1] = null
            flags[index + 1] = 0
        }
        chars[index] = text
        fg[index] = penFg
        bg[index] = penBg
        flags[index] = penFlags
        if (width == 2 && cursorCol + 1 < cols) {
            // 续格是空串，不是 null（null 是"空格子"）。
            chars[index + 1] = ""
            fg[index + 1] = penFg
            bg[index + 1] = penBg
            flags[index + 1] = penFlags
        }
        if (cursorCol + width >= cols) {
            cursorCol = (cols - width).coerceAtLeast(0)
            pendingWrap = autowrap
        } else {
            cursorCol += width
        }
    }

    private fun combine(text: String) {
        val col = if (cursorCol > 0) cursorCol - 1 else 0
        val index = cursorRow * cols + col
        val base = chars[index] ?: " "
        chars[index] = base + text
    }

    fun carriageReturn() {
        cursorCol = 0
        pendingWrap = false
    }

    fun lineFeed() {
        pendingWrap = false
        if (newlineMode) cursorCol = 0
        if (cursorRow == scrollBottom) {
            scrollUp(1)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    fun reverseIndex() {
        pendingWrap = false
        if (cursorRow == scrollTop) scrollDown(1) else if (cursorRow > 0) cursorRow--
    }

    fun backspace() {
        pendingWrap = false
        if (cursorCol > 0) cursorCol--
    }

    fun tab(forward: Boolean = true, count: Int = 1) {
        pendingWrap = false
        repeat(count) {
            if (forward) {
                var next = cursorCol + 1
                while (next < cols - 1 && !tabs[next]) next++
                cursorCol = next.coerceAtMost(cols - 1)
            } else {
                var prev = cursorCol - 1
                while (prev > 0 && !tabs[prev]) prev--
                cursorCol = prev.coerceAtLeast(0)
            }
        }
    }

    fun setTabStop() {
        if (cursorCol in tabs.indices) tabs[cursorCol] = true
    }

    fun clearTabStops(all: Boolean) {
        if (all) {
            tabs.fill(false)
        } else if (cursorCol in tabs.indices) {
            tabs[cursorCol] = false
        }
    }

    // ---- 滚动 ----------------------------------------------------------

    /**
     * 把滚动区往上推 [count] 行。
     *
     * 只有"滚动区顶着屏幕最上面"时才把推出去的行收进历史——否则那些行还在屏幕上，
     * 收两份就成了同一行出现两次（翻回去会看到重复）。
     */
    fun scrollUp(count: Int) {
        val top = scrollTop.coerceIn(0, rows - 1)
        val bottom = scrollBottom.coerceIn(top, rows - 1)
        repeat(count.coerceAtMost(bottom - top + 1)) {
            if (top == 0 && !altScreen) pushHistory(top)
            for (row in top until bottom) copyRow(row + 1, row)
            blankRow(bottom)
        }
    }

    fun scrollDown(count: Int) {
        val top = scrollTop.coerceIn(0, rows - 1)
        val bottom = scrollBottom.coerceIn(top, rows - 1)
        repeat(count.coerceAtMost(bottom - top + 1)) {
            for (row in bottom downTo top + 1) copyRow(row - 1, row)
            blankRow(top)
        }
    }

    private fun pushHistory(row: Int) {
        val base = row * cols
        history.addLast(
            HistoryRow(
                chars = chars.copyOfRange(base, base + cols),
                fg = fg.copyOfRange(base, base + cols),
                bg = bg.copyOfRange(base, base + cols),
                flags = flags.copyOfRange(base, base + cols),
            ),
        )
        while (history.size > historyLimit) history.removeFirst()
    }

    private fun copyRow(from: Int, to: Int) {
        val src = from * cols
        val dst = to * cols
        System.arraycopy(chars, src, chars, dst, cols)
        System.arraycopy(fg, src, fg, dst, cols)
        System.arraycopy(bg, src, bg, dst, cols)
        System.arraycopy(flags, src, flags, dst, cols)
    }

    private fun blankRow(row: Int) {
        val base = row * cols
        for (col in 0 until cols) {
            chars[base + col] = null
            fg[base + col] = CellAttr.DEFAULT
            bg[base + col] = penBg
            flags[base + col] = 0
        }
    }

    // ---- 擦除与插删 ----------------------------------------------------

    /** `CSI K`：0 光标到行尾、1 行首到光标、2 整行。 */
    fun eraseLine(mode: Int) {
        val from = when (mode) {
            0 -> cursorCol
            1 -> 0
            else -> 0
        }
        val to = when (mode) {
            0 -> cols - 1
            1 -> cursorCol
            else -> cols - 1
        }
        blankCells(cursorRow, from, to)
        pendingWrap = false
    }

    /** `CSI J`：0 光标到屏尾、1 屏首到光标、2 整屏、3 整屏 + 历史。 */
    fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                blankCells(cursorRow, cursorCol, cols - 1)
                for (row in cursorRow + 1 until rows) blankRow(row)
            }

            1 -> {
                for (row in 0 until cursorRow) blankRow(row)
                blankCells(cursorRow, 0, cursorCol)
            }

            else -> {
                for (row in 0 until rows) blankRow(row)
                if (mode == 3) history.clear()
            }
        }
        pendingWrap = false
    }

    private fun blankCells(row: Int, from: Int, to: Int) {
        val base = row * cols
        for (col in from.coerceAtLeast(0)..to.coerceAtMost(cols - 1)) {
            chars[base + col] = null
            fg[base + col] = CellAttr.DEFAULT
            bg[base + col] = penBg
            flags[base + col] = 0
        }
    }

    fun eraseChars(count: Int) {
        blankCells(cursorRow, cursorCol, cursorCol + count.coerceAtLeast(1) - 1)
    }

    fun insertChars(count: Int) {
        val n = count.coerceAtLeast(1)
        shiftRight(cursorRow, cursorCol, n)
        blankCells(cursorRow, cursorCol, cursorCol + n - 1)
    }

    fun deleteChars(count: Int) {
        val n = count.coerceAtLeast(1)
        val base = cursorRow * cols
        for (col in cursorCol until cols) {
            val from = col + n
            chars[base + col] = if (from < cols) chars[base + from] else null
            fg[base + col] = if (from < cols) fg[base + from] else CellAttr.DEFAULT
            bg[base + col] = if (from < cols) bg[base + from] else penBg
            flags[base + col] = if (from < cols) flags[base + from] else 0
        }
    }

    fun insertLines(count: Int) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return
        val top = cursorRow
        val bottom = scrollBottom
        val n = count.coerceAtLeast(1).coerceAtMost(bottom - top + 1)
        for (row in bottom downTo top + n) copyRow(row - n, row)
        for (row in top until top + n) blankRow(row)
        cursorCol = 0
    }

    fun deleteLines(count: Int) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return
        val top = cursorRow
        val bottom = scrollBottom
        val n = count.coerceAtLeast(1).coerceAtMost(bottom - top + 1)
        for (row in top..bottom - n) copyRow(row + n, row)
        for (row in bottom - n + 1..bottom) blankRow(row)
        cursorCol = 0
    }

    private fun shiftRight(row: Int, from: Int, count: Int) {
        val base = row * cols
        for (col in cols - 1 downTo from) {
            val src = col - count
            if (src >= from) {
                chars[base + col] = chars[base + src]
                fg[base + col] = fg[base + src]
                bg[base + col] = bg[base + src]
                flags[base + col] = flags[base + src]
            } else {
                chars[base + col] = null
                fg[base + col] = CellAttr.DEFAULT
                bg[base + col] = penBg
                flags[base + col] = 0
            }
        }
    }

    // ---- 光标与区域 ----------------------------------------------------

    fun moveTo(row: Int, col: Int) {
        cursorRow = row.coerceIn(0, rows - 1)
        cursorCol = col.coerceIn(0, cols - 1)
        pendingWrap = false
    }

    fun setScrollRegion(top: Int, bottom: Int) {
        val t = (top - 1).coerceIn(0, rows - 1)
        val b = (bottom - 1).coerceIn(0, rows - 1)
        if (t < b) {
            scrollTop = t
            scrollBottom = b
        } else {
            scrollTop = 0
            scrollBottom = rows - 1
        }
        moveTo(if (originMode) scrollTop else 0, 0)
    }

    fun saveCursor() {
        savedRow = cursorRow
        savedCol = cursorCol
        savedPenFg = penFg
        savedPenBg = penBg
        savedPenFlags = penFlags
    }

    fun restoreCursor() {
        moveTo(savedRow, savedCol)
        penFg = savedPenFg
        penBg = savedPenBg
        penFlags = savedPenFlags
    }

    /**
     * `CSI ? 1049 h/l`：切到备用屏 / 切回来。
     *
     * 这是 `vim`、`less` 的命根子。不认它，退出 `vim` 之后满屏都是它画的残留，
     * 因为它的每一屏都写在了主屏的历史里。
     */
    fun setAltScreen(on: Boolean) {
        if (on == altScreen) return
        if (on) {
            mainChars = chars.copyOf()
            mainFg = fg.copyOf()
            mainBg = bg.copyOf()
            mainFlags = flags.copyOf()
            mainRow = cursorRow
            mainCol = cursorCol
            altScreen = true
            clearAll()
        } else {
            val savedChars = mainChars
            if (savedChars != null) {
                chars = savedChars
                fg = mainFg ?: fg
                bg = mainBg ?: bg
                flags = mainFlags ?: flags
                cursorRow = mainRow
                cursorCol = mainCol
            }
            altScreen = false
            mainChars = null
            mainFg = null
            mainBg = null
            mainFlags = null
            pendingWrap = false
        }
    }
}
