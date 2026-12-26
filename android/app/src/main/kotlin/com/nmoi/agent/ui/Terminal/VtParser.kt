package com.nmoi.agent.ui.Terminal

/**
 * VT 解析器（D478）：把 PTY 吐出来的字节流翻译成网格上的动作。
 *
 * # 为什么在 Kotlin 这一侧
 *
 * `crates/core/src/pty.rs` 只负责把字节搬出来，一个字节都不解释。解释放在这一侧，
 * 因为"一屏"是视图的事：同一个字节流，窗口宽一点要重排、要能往回翻、要能选中复制。
 * 放 core 里等于让 Rust 知道字号。
 *
 * # 增量
 *
 * 传进来的块**必然会在任意位置被切开**：一个 `\x1b[38;5;1` 可能这一块只有前半截，
 * 一个 UTF-8 中文字可能被切成两个字节分在两块里。所以这里所有的状态都留在字段上，
 * `feed` 可以被调用任意多次，每次喂任意长度。
 *
 * # 不做什么（第一版）
 *
 * - 鼠标上报：手机上没鼠标，触摸选词我们自己实现；
 * - DEC 六线框字符集：`opencode` 这类用 Unicode 制表符，不走这个；
 * - `OSC 52` 剪贴板：远端能把内容塞进你的剪贴板，先不做。
 */
internal class VtParser(
    private val screen: VtScreen,
    /** 要回给 PTY 的字节（`CSI 6n` 的光标报告、`CSI c` 的设备属性）。null = 不回。 */
    private val responder: ((ByteArray) -> Unit)? = null,
) {

    private enum class State { GROUND, ESC, ESC_INTERMEDIATE, CSI, OSC, STRING }

    private var state = State.GROUND

    // ---- 序列累积 ----
    private val params = IntArray(16)
    private var paramCount = 0
    private var paramValue = 0
    private var paramStarted = false
    private var privateMark = ' '
    private var intermediate = ' '
    private var escPending = false
    private val osc = StringBuilder()

    // ---- UTF-8 增量 ----
    private val utf8 = ByteArray(4)
    private var utf8Len = 0
    private var utf8Need = 0

    /** 解析器见过的东西里，有多少字节是它不认识的（给诊断用）。 */
    var unknownSequences = 0
        private set

    fun feed(bytes: ByteArray, length: Int = bytes.size) {
        for (index in 0 until length) {
            step(bytes[index].toInt() and 0xFF)
        }
    }

    fun feed(text: String) = feed(text.toByteArray(Charsets.UTF_8))

    private fun step(byte: Int) {
        when (state) {
            State.GROUND -> ground(byte)
            State.ESC -> escape(byte)
            State.ESC_INTERMEDIATE -> escapeIntermediate(byte)
            State.CSI -> csi(byte)
            State.OSC -> oscByte(byte)
            State.STRING -> stringByte(byte)
        }
    }

    // ---- GROUND --------------------------------------------------------

    private fun ground(byte: Int) {
        if (utf8Need > 0) {
            // 正在拼一个多字节字符：这一块可能只给了前两个字节。
            if (byte and 0xC0 == 0x80) {
                utf8[utf8Len++] = byte.toByte()
                if (utf8Len == utf8Need) {
                    emitUtf8()
                }
                return
            }
            // 断了：把残缺的那一半当替换字符交出去，再按这一字节重新开始。
            emitReplacement()
        }
        when {
            byte == 0x1B -> {
                state = State.ESC
            }

            byte == 0x0D -> screen.carriageReturn()
            byte == 0x0A || byte == 0x0B || byte == 0x0C -> screen.lineFeed()
            byte == 0x08 -> screen.backspace()
            byte == 0x09 -> screen.tab()
            byte == 0x07 -> Unit
            byte == 0x7F -> Unit
            byte < 0x20 -> Unit
            byte < 0x80 -> {
                val char = byte.toChar().toString()
                lastText = char
                lastWidth = 1
                screen.put(char, 1)
            }

            byte in 0xC2..0xDF -> startUtf8(byte, 2)
            byte in 0xE0..0xEF -> startUtf8(byte, 3)
            byte in 0xF0..0xF4 -> startUtf8(byte, 4)
            else -> emitReplacement()
        }
    }

    private fun startUtf8(byte: Int, need: Int) {
        utf8[0] = byte.toByte()
        utf8Len = 1
        utf8Need = need
    }

    private fun emitUtf8() {
        val text = String(utf8, 0, utf8Len, Charsets.UTF_8)
        utf8Len = 0
        utf8Need = 0
        if (text.isEmpty()) return
        val codePoint = text.codePointAt(0)
        val width = VtWidth.of(codePoint)
        lastText = text
        lastWidth = width
        screen.put(text, width)
    }

    private fun emitReplacement() {
        utf8Len = 0
        utf8Need = 0
        screen.put("\uFFFD", 1)
    }

    // ---- ESC -----------------------------------------------------------

    private fun escape(byte: Int) {
        when (byte) {
            '['.code -> beginCsi()
            ']'.code -> {
                state = State.OSC
                osc.setLength(0)
            }

            'P'.code, '^'.code, '_'.code -> state = State.STRING
            '('.code, ')'.code, '*'.code, '+'.code -> {
                // 字符集选择：`ESC ( B` 是 ASCII，`ESC ( 0` 是制表线。后面跟的那个字节吃掉。
                state = State.ESC_INTERMEDIATE
                intermediate = ' '
            }

            '7'.code -> screen.saveCursor()
            '8'.code -> screen.restoreCursor()
            'D'.code -> screen.lineFeed()
            'E'.code -> {
                screen.carriageReturn()
                screen.lineFeed()
            }

            'M'.code -> screen.reverseIndex()
            'H'.code -> screen.setTabStop()
            'c'.code -> screen.reset()
            '='.code, '>'.code -> Unit
            '\\'.code -> state = State.GROUND
            else -> {
                unknownSequences++
                state = State.GROUND
            }
        }
        if (state == State.ESC) state = State.GROUND
    }

    private fun escapeIntermediate(byte: Int) {
        intermediate = byte.toChar()
        state = State.GROUND
    }

    // ---- CSI -----------------------------------------------------------

    private fun beginCsi() {
        state = State.CSI
        paramCount = 0
        paramValue = 0
        paramStarted = false
        privateMark = ' '
        intermediate = ' '
    }

    private fun csi(byte: Int) {
        when {
            byte in '0'.code..'9'.code -> {
                paramValue = (paramValue * 10 + (byte - '0'.code)).coerceAtMost(65535)
                paramStarted = true
            }

            byte == ';'.code -> pushParam()
            byte == '?'.code || byte == '>'.code || byte == '!'.code || byte == '='.code -> {
                if (paramCount == 0 && !paramStarted) privateMark = byte.toChar()
            }

            byte in 0x20..0x2F -> intermediate = byte.toChar()
            byte in 0x40..0x7E -> {
                if (paramStarted) pushParam()
                dispatchCsi(byte.toChar())
                state = State.GROUND
            }

            byte == 0x1B -> {
                // 序列被打断：丢掉，从头开始认下一段。
                state = State.ESC
            }

            else -> state = State.GROUND
        }
    }

    private fun pushParam() {
        if (paramCount < params.size) params[paramCount] = paramValue
        paramCount++
        paramValue = 0
        paramStarted = false
    }

    /**
     * 第 [index] 个参数；没给、或者给了 0，都用 [fallback]。
     *
     * 这是 CSI 的规矩：`CSI H` 与 `CSI 0;0H` 是同一件事（左上角）。
     * 但 `CSI J` / `CSI K` 的 0 是**有意义的**（光标到屏尾），所以那两个走 [rawParam]。
     */
    private fun param(index: Int, fallback: Int): Int {
        if (index >= paramCount) return fallback
        val value = rawParam(index)
        return if (value == 0) fallback else value
    }

    private fun rawParam(index: Int): Int =
        if (index < paramCount && index < params.size) params[index] else 0

    private fun hasParam(index: Int): Boolean = index < paramCount

    private fun dispatchCsi(final: Char) {
        when (final) {
            'A' -> screen.moveTo(screen.cursorRow - param(0, 1), screen.cursorCol)
            'B' -> screen.moveTo(screen.cursorRow + param(0, 1), screen.cursorCol)
            'C' -> screen.moveTo(screen.cursorRow, screen.cursorCol + param(0, 1))
            'D' -> screen.moveTo(screen.cursorRow, screen.cursorCol - param(0, 1))
            'E' -> screen.moveTo(screen.cursorRow + param(0, 1), 0)
            'F' -> screen.moveTo(screen.cursorRow - param(0, 1), 0)
            'G', '`' -> screen.moveTo(screen.cursorRow, param(0, 1) - 1)
            'd' -> screen.moveTo(param(0, 1) - 1, screen.cursorCol)
            'H', 'f' -> {
                val row = param(0, 1) - 1
                val col = param(1, 1) - 1
                if (screen.originMode) {
                    screen.moveTo(
                        (screen.scrollTop + row).coerceAtMost(screen.scrollBottom),
                        col,
                    )
                } else {
                    screen.moveTo(row, col)
                }
            }

            'J' -> screen.eraseDisplay(if (hasParam(0)) rawParam(0) else 0)
            'K' -> screen.eraseLine(if (hasParam(0)) rawParam(0) else 0)
            'X' -> screen.eraseChars(param(0, 1))
            '@' -> screen.insertChars(param(0, 1))
            'P' -> screen.deleteChars(param(0, 1))
            'L' -> screen.insertLines(param(0, 1))
            'M' -> screen.deleteLines(param(0, 1))
            'S' -> screen.scrollUp(param(0, 1))
            'T' -> screen.scrollDown(param(0, 1))
            'r' -> screen.setScrollRegion(param(0, 1), param(1, screen.rows))
            's' -> screen.saveCursor()
            'u' -> screen.restoreCursor()
            'g' -> screen.clearTabStops(rawParam(0) == 3)
            'I' -> screen.tab(forward = true, count = param(0, 1))
            'Z' -> screen.tab(forward = false, count = param(0, 1))
            'm' -> sgr()
            'h' -> setMode(true)
            'l' -> setMode(false)
            'n' -> report()
            'c' -> if (privateMark == '>') Unit else respond("\u001b[?1;2c")
            'b' -> repeat(param(0, 1).coerceIn(1, 4096)) { screen.put(lastText, lastWidth) }
            't' -> Unit
            else -> unknownSequences++
        }
    }

    /** 上一个放出去的字符（REP `CSI n b` 要重复它）。 */
    private var lastText: String = " "
    private var lastWidth: Int = 1

    private fun setMode(on: Boolean) {
        if (privateMark != '?') {
            // 非私有的 h/l（插入模式等）：只认 4（插入模式）。
            if (rawParam(0) == 4) screen.insertMode = on
            return
        }
        var index = 0
        while (index < paramCount.coerceAtLeast(1)) {
            when (rawParam(index)) {
                1 -> screen.appCursorKeys = on
                6 -> {
                    screen.originMode = on
                    screen.moveTo(0, 0)
                }

                7 -> screen.autowrap = on
                25 -> screen.cursorVisible = on
                47, 1047, 1049 -> screen.setAltScreen(on)
                // 粘贴要包起来（D488）：`vim` / `zsh` 认这个，不认的话多行粘贴
                // 会被自动缩进打乱。
                2004 -> screen.bracketedPaste = on
                else -> Unit
            }
            index++
        }
    }

    private fun report() {
        when (rawParam(0)) {
            5 -> respond("\u001b[0n")
            6 -> respond("\u001b[${screen.cursorRow + 1};${screen.cursorCol + 1}R")
            else -> Unit
        }
    }

    private fun respond(text: String) {
        responder?.invoke(text.toByteArray(Charsets.ISO_8859_1))
    }

    // ---- SGR -----------------------------------------------------------

    private fun sgr() {
        if (paramCount == 0) {
            resetPen()
            return
        }
        var index = 0
        while (index < paramCount) {
            val code = rawParam(index)
            when {
                code == 0 -> resetPen()
                code == 1 -> screen.penFlags = screen.penFlags or CellAttr.BOLD
                code == 2 -> screen.penFlags = screen.penFlags or CellAttr.DIM
                code == 3 -> screen.penFlags = screen.penFlags or CellAttr.ITALIC
                code == 4 -> screen.penFlags = screen.penFlags or CellAttr.UNDERLINE
                code == 5 || code == 6 -> Unit
                code == 7 -> screen.penFlags = screen.penFlags or CellAttr.INVERSE
                code == 8 -> screen.penFlags = screen.penFlags or CellAttr.HIDDEN
                code == 9 -> screen.penFlags = screen.penFlags or CellAttr.STRIKE
                code == 21 || code == 22 -> screen.penFlags = screen.penFlags and CellAttr.BOLD.inv() and CellAttr.DIM.inv()
                code == 23 -> screen.penFlags = screen.penFlags and CellAttr.ITALIC.inv()
                code == 24 -> screen.penFlags = screen.penFlags and CellAttr.UNDERLINE.inv()
                code == 25 -> Unit
                code == 27 -> screen.penFlags = screen.penFlags and CellAttr.INVERSE.inv()
                code == 28 -> screen.penFlags = screen.penFlags and CellAttr.HIDDEN.inv()
                code == 29 -> screen.penFlags = screen.penFlags and CellAttr.STRIKE.inv()
                code in 30..37 -> screen.penFg = Palette.xterm256(code - 30)
                code == 38 -> index = extendedColor(index, foreground = true)
                code == 39 -> screen.penFg = CellAttr.DEFAULT
                code in 40..47 -> screen.penBg = Palette.xterm256(code - 40)
                code == 48 -> index = extendedColor(index, foreground = false)
                code == 49 -> screen.penBg = CellAttr.DEFAULT
                code in 90..97 -> screen.penFg = Palette.xterm256(code - 90 + 8)
                code in 100..107 -> screen.penBg = Palette.xterm256(code - 100 + 8)
                else -> Unit
            }
            index++
        }
    }

    /**
     * `38;5;n` / `38;2;r;g;b`。返回**下一个要看的参数下标**。
     *
     * 认不出来时返回 `index + 1`：整段跳过，不要因为一个色号把后面的 SGR 全吃掉
     * （那会让整行文字丢掉粗体、下划线，看着像"颜色变了"其实属性全丢了）。
     */
    private fun extendedColor(index: Int, foreground: Boolean): Int {
        val kind = if (index + 1 < paramCount) rawParam(index + 1) else -1
        return when (kind) {
            5 -> {
                val n = if (index + 2 < paramCount) rawParam(index + 2) else 0
                setPen(Palette.xterm256(n), foreground)
                index + 2
            }

            2 -> {
                if (index + 4 < paramCount) {
                    setPen(
                        Palette.argb(rawParam(index + 2), rawParam(index + 3), rawParam(index + 4)),
                        foreground,
                    )
                    index + 4
                } else {
                    index + 1
                }
            }

            else -> index
        }
    }

    private fun setPen(color: Int, foreground: Boolean) {
        if (foreground) screen.penFg = color else screen.penBg = color
    }

    private fun resetPen() {
        screen.penFg = CellAttr.DEFAULT
        screen.penBg = CellAttr.DEFAULT
        screen.penFlags = 0
    }

    // ---- OSC / DCS -----------------------------------------------------

    private fun oscByte(byte: Int) {
        when (byte) {
            0x07 -> {
                state = State.GROUND
                osc.setLength(0)
            }

            0x1B -> {
                escPending = true
                state = State.STRING
            }

            else -> if (osc.length < 4096) osc.append(byte.toChar())
        }
    }

    /**
     * `ESC P`（DCS）/ `ESC ]`（OSC）的载荷：一直吃到 `ESC \` 或者 BEL。
     *
     * 这里**必须真吃到终止符**：提前退出的话，载荷会被当成正文写到屏幕上
     * （`OSC 0;标题` 里的标题就变成了一行字）。
     */
    private fun stringByte(byte: Int) {
        if (escPending) {
            escPending = false
            if (byte == '\\'.code) {
                state = State.GROUND
                osc.setLength(0)
            }
            return
        }
        when (byte) {
            0x1B -> escPending = true
            0x07 -> {
                state = State.GROUND
                osc.setLength(0)
            }

            else -> Unit
        }
    }
}
