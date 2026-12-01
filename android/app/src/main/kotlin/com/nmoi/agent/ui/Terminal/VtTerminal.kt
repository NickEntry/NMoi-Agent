package com.nmoi.agent.ui.Terminal

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 一屏终端 = 网格 + 解析器 + 一段可重放的历史（D478）。
 *
 * # 为什么 resize 要重放
 *
 * 网格是按列存的。40 列重排成 60 列不是"把每行接长一点"——换行位置、宽字符落在哪、
 * 光标停在哪，全都跟当时有多少列有关。真要算对，只能拿原始字节按新宽度再走一遍。
 *
 * 所以这一层留一段**原始字节**（上限 [REPLAY_LIMIT]），resize 时从空白网格重放。
 * 代价是内存里多一份最多 1 MiB 的字节；收益是旋转屏幕之后画面是对的，而不是错位的。
 *
 * # 一把锁，两个线程
 *
 * **写**在 IO 线程上（读循环 `feed`），**读**在主线程上（画布每一帧）。两个线程
 * 同时碰 `chars` 数组，不加锁的后果不是崩，是"偶发的一行花掉"——最难查的一种。
 *
 * 所以对外的方法都走同一把锁：`feed` / `resize` / `rebuild` / `reset` 是写，
 * [snapshot] 是读。读的那一侧拿的是一份**浅拷贝的视图**（行数组还是指回网格的），
 * 所以画的时候必须**在锁里**——见 [withSnapshot]。
 *
 * 不选"双缓冲 + 每帧拷一份"：一帧 24 行 × 4 个数组 = 96 次分配，60 帧就是一秒
 * 近 6000 次，GC 一抖滚动就掉帧。锁只在毫秒级持有，代价小得多。
 */
internal class VtTerminal(cols: Int, rows: Int) {

    private val lock = ReentrantLock()

    var screen: VtScreen = VtScreen(cols, rows)
        private set

    /** 解析器要回给 PTY 的字节（`CSI 6n` 等）。取走之后要清空。 */
    private val outbox = ArrayList<ByteArray>()

    var parser: VtParser = VtParser(screen, responder = { outbox.add(it) })
        private set

    /** 重放用的原始字节。 */
    private val ring = ArrayDeque<ByteArray>()
    private var ringBytes = 0

    /** 头部被砍过（重放不完整）。 */
    var truncated = false
        private set

    /** 每次整屏重建都 +1。界面据此决定"要不要整块重画"。 */
    var generation = 0
        private set

    /** 收到过多少个字节（诊断用）。 */
    var received = 0L
        private set

    val cols: Int get() = lock.withLock { screen.cols }
    val rows: Int get() = lock.withLock { screen.rows }

    fun feed(bytes: ByteArray, length: Int = bytes.size) {
        if (length <= 0) return
        lock.withLock {
            parser.feed(bytes, length)
            received += length
            val copy = bytes.copyOf(length)
            ring.addLast(copy)
            ringBytes += length
            while (ringBytes > REPLAY_LIMIT && ring.isNotEmpty()) {
                ringBytes -= ring.removeFirst().size
                truncated = true
            }
        }
    }

    /** 测试与"喂一段已知文本"用。真机上来的永远是字节。 */
    fun feed(text: String) = feed(text.toByteArray(Charsets.UTF_8))

    /**
     * 换成新的行列数。**同尺寸直接返回**（旋转两次回到原样时不必重放）。
     *
     * 重放顺序：清空 → 重新喂一遍留着的字节。光标、滚动区、备用屏全都跟着重建，
     * 因为它们都是"字节走出来的结果"，不是可以单独搬过去的状态。
     */
    fun resize(cols: Int, rows: Int) {
        lock.withLock {
            if (cols == screen.cols && rows == screen.rows) return
            replace(cols, rows)
        }
    }

    /** 丢掉一切、按留着的字节重建一遍（缓冲丢字节时用）。 */
    fun rebuild() {
        lock.withLock { replace(screen.cols, screen.rows) }
    }

    private fun replace(toCols: Int, toRows: Int) {
        val next = VtScreen(toCols, toRows)
        // 重放时**不回话**：`CSI 6n` 的应答在第一次就已经发过了，重放再发一遍
        // 会让 shell 收到两个光标报告（`vim` 会据此挪两次）。
        val replay = VtParser(next, responder = null)
        for (chunk in ring) replay.feed(chunk)
        screen = next
        parser = VtParser(next, responder = { outbox.add(it) })
        generation++
    }

    /** 丢掉一切（`清屏` 菜单用）。字节也丢，否则下一次 resize 会把清掉的东西又重放出来。 */
    fun reset() {
        lock.withLock {
            val cols = screen.cols
            val rows = screen.rows
            ring.clear()
            ringBytes = 0
            truncated = false
            screen = VtScreen(cols, rows)
            parser = VtParser(screen, responder = { outbox.add(it) })
            generation++
        }
    }

    fun takeOutbox(): List<ByteArray> = lock.withLock {
        if (outbox.isEmpty()) return emptyList()
        val out = outbox.toList()
        outbox.clear()
        out
    }

    /**
     * 程序有没有要求"粘贴要包起来"（`CSI ? 2004 h`，D488）。
     *
     * 读的是**这一屏**的状态：`vim` 退出（`?1049 l`）之后这个位要跟着回去，
     * 而退出时重放会把整屏按当时的字节重建一遍，位自然回到 false。
     */
    val bracketedPaste: Boolean get() = lock.withLock { screen.bracketedPaste }

    /** 当前屏幕（不含历史）拼成一段文本，`复制` 用。 */
    fun screenText(): String = lock.withLock {
        val builder = StringBuilder()
        for (row in 0 until screen.rows) {
            val line = StringBuilder()
            for (col in 0 until screen.cols) {
                when (val char = screen.charAt(row, col)) {
                    null -> line.append(' ')
                    // 续格：被左边那个宽字符吃掉了，不占位置。
                    "" -> Unit
                    else -> line.append(char)
                }
            }
            builder.append(line.toString().trimEnd())
            if (row < screen.rows - 1) builder.append('\n')
        }
        builder.toString().trimEnd('\n')
    }

    /**
     * 在锁里看一帧。
     *
     * 回调拿到的 [VtScreen] 与 [TerminalView.window] 的行数组**直接指回网格**，
     * 所以只能在锁里用——出了这个块，IO 线程随时会改它们。
     */
    fun <T> withFrame(scrollback: Int, block: (VtScreen, List<ViewRow>) -> T): T = lock.withLock {
        val current = screen
        block(current, TerminalView.window(current, scrollback, current.rows))
    }

    /** 历史有多少行（往上翻的上限）。 */
    fun historySize(): Int = lock.withLock { screen.history.size }

    companion object {
        /**
         * 留多少字节给重放。
         *
         * 1 MiB 大约是一屏全屏程序重画 500 次。再大意义不大：真超过了，
         * 说明这一屏已经滚出去很远，而那时候用户看的是当前屏，不是历史。
         */
        const val REPLAY_LIMIT = 1024 * 1024
    }
}
