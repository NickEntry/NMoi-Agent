package com.nmoi.agent.ui.Terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp

/**
 * 终端画布（D478）：一格一格画。
 *
 * # 为什么不用 `Text`
 *
 * 三件事 `Text` 做不到：**背景色铺满整行到右边界**（`vim` 的状态行、`ls --color` 的反显）、
 * **光标块**、**一格里两种颜色**。而这些正是"看着像个终端"的全部。
 *
 * # 为什么要缓存每个字的排版结果
 *
 * 一屏 40×24 = 960 格，60 帧就是一秒 5.7 万次排版。`TextMeasurer.measure` 每次都走
 * 一遍 shaping，那个开销在手机上直接把帧率打下来。所以按"字 + 影响排版的属性"缓存
 * `TextLayoutResult`，画的时候只换颜色。缓存上限 512 条。
 *
 * # 绘制为什么在锁里
 *
 * 网格在 IO 线程上被写（读循环），这一帧在主线程上读。不加锁的表现不是崩，
 * 是"偶发的一行花掉"——最难查的一种。锁只在这一块绘制里持有。
 *
 * # 行列数什么时候报
 *
 * 尺寸变化要告诉 PTY（`TIOCSWINSZ`），否则 `vim` 按 80×24 画、右边被切掉一条。
 * 但**不能在 draw 里报**：那会在绘制阶段改状态。所以先量尺寸进状态，再用
 * `LaunchedEffect` 报一次；同尺寸不重复报（一次布局会连着跑好几帧）。
 */
@Composable
internal fun TerminalCanvas(
    terminal: VtTerminal,
    /**
     * 重画信号。**传 lambda 不传值**：值会在页面的组合作用域里被读，终端每 16 ms
     * 来一段输出就整页重组一次（标题、会话胶囊、状态行全都白跑）。lambda 在 draw
     * 作用域里读，快照只会让这一块重画。
     */
    revision: () -> Int,
    scrollback: Int,
    cursorVisible: Boolean,
    modifier: Modifier = Modifier,
    onTap: () -> Unit = {},
    onLongPress: () -> Unit = {},
    /** 手指上下拖：正数 = 看更早的内容（往历史里走）。 */
    onScroll: (Int) -> Unit = {},
    onGrid: (Int, Int) -> Unit = { _, _ -> },
) {
    val measurer = rememberTextMeasurer(cacheSize = 512)
    val cache = remember { GlyphCache() }
    val colors = TerminalColors(
        background = MaterialTheme.colorScheme.surfaceContainerLowest,
        text = MaterialTheme.colorScheme.onSurface,
        cursor = MaterialTheme.colorScheme.primary,
        cursorText = MaterialTheme.colorScheme.surfaceContainerLowest,
    )

    // 11sp：1080p 手机上约 40 列，与 Termux 的默认观感接近。
    val style = remember {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 14.sp,
        )
    }
    // 一格的宽高：量一个 `M`。量错的表现是"整屏右边越走越偏"。
    val metrics = remember(measurer, style) {
        val probe = measurer.measure("M", style, constraints = Constraints())
        probe.size.width.toFloat().coerceAtLeast(1f) to
            probe.size.height.toFloat().coerceAtLeast(1f)
    }
    val cellWidth = metrics.first
    val cellHeight = metrics.second

    var box by remember { mutableStateOf(IntSize.Zero) }
    val grid = remember(box, cellWidth, cellHeight) {
        if (box.width <= 0 || box.height <= 0) {
            0 to 0
        } else {
            TerminalSessions.gridSize(
                box.width.toFloat(),
                box.height.toFloat(),
                cellWidth,
                cellHeight,
            )
        }
    }
    var reported by remember { mutableStateOf(0 to 0) }
    // `onGrid` 里会改状态（会话的行列数），所以在 effect 里调，不在组合里调。
    // 判据用 `reported`：同尺寸不重复发，否则一次布局会连着打好几次 `SIGWINCH`。
    LaunchedEffect(grid) {
        if (grid.first > 0 && grid.second > 0 && grid != reported) {
            reported = grid
            onGrid(grid.first, grid.second)
        }
    }

    Canvas(
        modifier = modifier
            .onSizeChanged { box = it }
            // 手指上下拖 = 翻历史（D487）。与 tap / longPress 分开两个 `pointerInput`：
            // 合在一个块里，`detectTapGestures` 会把按下那一帧消费掉，拖动手势就永远
            // 等不到 `touchSlop`——表现是"能点、但拖不动"。
            //
            // 方向：手指往下拖（delta > 0）看**更早**的内容，与滚动的直觉一致。
            // 画布本身没有横滑，所以这里不会和别的手势抢。
            .pointerInput(cellHeight) {
                val carry = FloatArray(1)
                detectVerticalDragGestures(
                    onDragStart = { carry[0] = 0f },
                    onDragEnd = { carry[0] = 0f },
                    onDragCancel = { carry[0] = 0f },
                ) { change, delta ->
                    change.consume()
                    carry[0] += delta
                    val rows = (carry[0] / cellHeight).toInt()
                    if (rows != 0) {
                        // 余数留着：一行的距离要拖满一行才翻，翻完不丢零头——
                        // 丢了的话慢拖会"卡住不动"，快拖会"多翻好几行"。
                        carry[0] -= rows * cellHeight
                        onScroll(rows)
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onTap() }, onLongPress = { onLongPress() })
            },
    ) {
        drawRect(colors.background)
        // 读这一帧与画这一帧在同一把锁里：出了锁，IO 线程随时会改行数组。
        terminal.withFrame(scrollback) { screen, view ->
            drawRows(
                screen = screen,
                view = view,
                cellWidth = cellWidth,
                cellHeight = cellHeight,
                colors = colors,
                scrollback = scrollback,
                cursorVisible = cursorVisible,
                cache = cache,
                measurer = measurer,
                style = style,
            )
        }
        // 读一下重画信号：值不参与绘制，作用是让这一块在字节到达时重绘。
        revision()
    }
}

/** 画布用到的四个颜色。抽出来是为了让绘制函数不必知道主题。 */
private class TerminalColors(
    val background: Color,
    val text: Color,
    val cursor: Color,
    val cursorText: Color,
)

private fun DrawScope.drawRows(
    screen: VtScreen,
    view: List<ViewRow>,
    cellWidth: Float,
    cellHeight: Float,
    colors: TerminalColors,
    scrollback: Int,
    cursorVisible: Boolean,
    cache: GlyphCache,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    val cols = screen.cols
    val rows = screen.rows
    if (cols <= 0 || rows <= 0) return

    for (row in 0 until rows) {
        val line = view[row]
        val y = row * cellHeight
        // 底色先整行铺：一段一段画会让相邻同色块之间留出亚像素缝。
        var col = 0
        while (col < cols) {
            val bg = effectiveBg(line, col, colors.text)
            if (bg == null) {
                col++
                continue
            }
            var end = col
            while (end < cols && effectiveBg(line, end, colors.text) == bg) end++
            drawRect(
                color = bg,
                topLeft = Offset(col * cellWidth, y),
                size = Size((end - col) * cellWidth, cellHeight),
            )
            col = end
        }

        for (cell in 0 until cols) {
            val char = line.charAt(cell) ?: continue
            // 空串是宽字符的续格，空格是不用画的空白：两个都不画。
            if (char.isEmpty() || char == " ") continue
            val flags = line.flagsAt(cell)
            if (flags and CellAttr.HIDDEN != 0) continue
            val fg = foregroundOf(line, cell, colors)
            val layout = cache.layout(measurer, char, flags, style)
            drawText(
                textLayoutResult = layout,
                color = fg,
                topLeft = Offset(cell * cellWidth, y),
            )
        }
    }

    // 光标只在"贴着底部"时画：往上翻历史时画一个块会让人以为那是当前输入位置。
    if (cursorVisible && scrollback == 0 && screen.cursorVisible) {
        val row = screen.cursorRow
        val col = screen.cursorCol
        if (row in 0 until rows && col in 0 until cols) {
            drawRect(
                color = colors.cursor,
                topLeft = Offset(col * cellWidth, row * cellHeight),
                size = Size(cellWidth, cellHeight),
            )
            val char = screen.charAt(row, col)
            if (char != null && char != " " && char.isNotEmpty()) {
                val flags = screen.flagsAt(row, col)
                val layout = cache.layout(measurer, char, flags, style)
                drawText(
                    textLayoutResult = layout,
                    color = colors.cursorText,
                    topLeft = Offset(col * cellWidth, row * cellHeight),
                )
            }
        }
    }
}

/**
 * 每格的排版结果缓存（D478）。
 *
 * 键是"字 + 影响排版的属性"。颜色不进键：`drawText` 的 `color` 参数可以覆盖，
 * 同一个字在两种颜色下排出来是一样的。
 */
internal class GlyphCache(private val limit: Int = 512) {

    private val entries = object : LinkedHashMap<String, TextLayoutResult>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, TextLayoutResult>?,
        ): Boolean = size > limit
    }

    fun layout(
        measurer: TextMeasurer,
        text: String,
        flags: Int,
        base: TextStyle,
    ): TextLayoutResult {
        val key = text + "|" +
            (flags and (CellAttr.BOLD or CellAttr.ITALIC or CellAttr.UNDERLINE or CellAttr.STRIKE))
        entries[key]?.let { return it }
        val style = base.copy(
            fontWeight = if (flags and CellAttr.BOLD != 0) FontWeight.Bold else FontWeight.Normal,
            fontStyle = if (flags and CellAttr.ITALIC != 0) FontStyle.Italic else FontStyle.Normal,
            textDecoration = when {
                flags and CellAttr.UNDERLINE != 0 && flags and CellAttr.STRIKE != 0 ->
                    TextDecoration.combine(
                        listOf(TextDecoration.Underline, TextDecoration.LineThrough),
                    )

                flags and CellAttr.UNDERLINE != 0 -> TextDecoration.Underline
                flags and CellAttr.STRIKE != 0 -> TextDecoration.LineThrough
                else -> null
            },
        )
        val result = measurer.measure(text, style, constraints = Constraints())
        entries[key] = result
        return result
    }
}

/**
 * 这一格实际要铺的底色。`null` = 用画布底色（省一次 `drawRect`）。
 *
 * 反显格（`CSI 7 m`）的"底"是它自己的前景色——`ls --color` 的选中行、
 * `vim` 的当前行都是这么来的。只把字换个颜色是画不出反显的。
 */
private fun effectiveBg(line: ViewRow, col: Int, text: Color): Color? {
    val flags = line.flagsAt(col)
    if (flags and CellAttr.INVERSE != 0) {
        return if (line.fgAt(col) == CellAttr.DEFAULT) text else Color(line.fgAt(col))
    }
    val raw = line.bgAt(col)
    if (raw == CellAttr.DEFAULT) return null
    return if (flags and CellAttr.DIM != 0) Color(raw).copy(alpha = 0.55f) else Color(raw)
}

/**
 * 这一格的字用什么色。
 *
 * 反显格的字用它的底色（没给就用画布底色）——不然就是"黑底黑字"，等于看不见。
 */
private fun foregroundOf(line: ViewRow, col: Int, colors: TerminalColors): Color {
    val flags = line.flagsAt(col)
    if (flags and CellAttr.INVERSE != 0) {
        return if (line.bgAt(col) == CellAttr.DEFAULT) colors.background else Color(line.bgAt(col))
    }
    val raw = line.fgAt(col)
    val base = if (raw == CellAttr.DEFAULT) colors.text else Color(raw)
    return if (flags and CellAttr.DIM != 0) base.copy(alpha = 0.55f) else base
}
