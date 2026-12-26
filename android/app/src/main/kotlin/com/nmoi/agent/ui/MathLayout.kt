package com.nmoi.agent.ui

/**
 * 公式布局（D569 阶段 4）：`MathNode` + 字号 → 每个节点的宽、基线、子节点位置。
 *
 * 纯函数、不碰 Compose。坐标约定：`y` 从盒子的**顶边**往下量，`ascent` 是顶边到基线的距离。
 * 这一层只用近似字宽（系统字体度量要到真机才量得准），但比例、基线、上下标缩放都在这里定死。
 */
internal data class MathBox(
    val width: Float,
    val ascent: Float,
    val descent: Float,
    val content: MathContent,
) {
    val height: Float get() = ascent + descent
}

internal data class MathPlaced(val box: MathBox, val x: Float, val y: Float)

internal sealed class MathContent {
    data class Glyph(val text: String, val italic: Boolean, val size: Float) : MathContent()
    data class Row(val items: List<MathPlaced>) : MathContent()
    data class Frac(
        val numerator: MathBox,
        val denominator: MathBox,
        val barY: Float,
        val barThickness: Float,
        val gap: Float,
    ) : MathContent()
    data class Sqrt(
        val index: MathBox?,
        val body: MathBox,
        val hookWidth: Float,
        val bodyTop: Float,
    ) : MathContent()
    data class Script(
        val base: MathBox,
        val sup: MathBox?,
        val sub: MathBox?,
        val supX: Float,
        val supY: Float,
        val subX: Float,
        val subY: Float,
    ) : MathContent()
    data class Delimited(
        val left: MathBox,
        val right: MathBox,
        val body: MathBox,
        val bodyX: Float,
        val bodyY: Float,
    ) : MathContent()

    /** 矩阵 / 分段（D609）：格子已经按盒子坐标摆好。 */
    data class Matrix(val cells: List<List<MathPlaced>>) : MathContent()

    /** 重音（D609）：字在 `bodyX`/`bodyY`，重音画在它上面。 */
    data class Accent(
        val kind: String,
        val body: MathBox,
        val bodyX: Float,
        val bodyY: Float,
        val accentWidth: Float,
        val accentHeight: Float,
        val accentSize: Float,
    ) : MathContent()

    /** 极限的下标（D609）：`under` 排在 `base` 正下方。 */
    data class Under(
        val base: MathBox,
        val under: MathBox,
        val baseX: Float,
        val baseY: Float,
        val underX: Float,
        val underY: Float,
    ) : MathContent()
}

internal const val MATH_SCRIPT_SCALE = 0.7f
internal const val MATH_INDEX_SCALE = 0.6f
private const val MATH_FRAC_GAP = 0.15f
private const val MATH_AXIS = 0.25f

internal fun layoutMath(node: MathNode, fontSize: Float): MathBox =
    when (node) {
        is MathNode.Row -> layoutRow(node.children, fontSize)
        is MathNode.Frac -> {
            val numerator = layoutMath(node.numerator, fontSize)
            val denominator = layoutMath(node.denominator, fontSize)
            val gap = MATH_FRAC_GAP * fontSize
            val axis = MATH_AXIS * fontSize
            val thickness = maxOf(1f, 0.05f * fontSize)
            val padX = 0.15f * fontSize
            val width = maxOf(numerator.width, denominator.width) + padX * 2
            val ascent = axis + gap + numerator.height
            val descent = maxOf(0.2f * fontSize, gap + denominator.height - axis)
            MathBox(
                width = width,
                ascent = ascent,
                descent = descent,
                content = MathContent.Frac(
                    numerator = numerator,
                    denominator = denominator,
                    barY = ascent - axis,
                    barThickness = thickness,
                    gap = gap,
                ),
            )
        }
        is MathNode.Sqrt -> {
            val body = layoutMath(node.body, fontSize)
            val index = node.index?.let { layoutMath(it, fontSize * MATH_INDEX_SCALE) }
            val hookWidth = 0.6f * fontSize
            val bodyTop = 0.18f * fontSize
            MathBox(
                width = hookWidth + body.width + 0.1f * fontSize,
                ascent = bodyTop + body.ascent,
                descent = body.descent + 0.05f * fontSize,
                content = MathContent.Sqrt(
                    index = index,
                    body = body,
                    hookWidth = hookWidth,
                    bodyTop = bodyTop,
                ),
            )
        }
        is MathNode.Script -> {
            val base = layoutMath(node.base, fontSize)
            val sup = node.sup?.let { layoutMath(it, fontSize * MATH_SCRIPT_SCALE) }
            val sub = node.sub?.let { layoutMath(it, fontSize * MATH_SCRIPT_SCALE) }
            val gap = 0.05f * fontSize
            val supX = base.width + gap
            val subX = base.width + gap
            val supShift = 0.4f * fontSize
            val subShift = 0.15f * fontSize
            val ascent = maxOf(base.ascent, supShift + (sup?.ascent ?: 0f))
            val descent = maxOf(base.descent, subShift + (sub?.descent ?: 0f))
            val width = base.width + maxOf(sup?.width ?: 0f, sub?.width ?: 0f) + gap
            MathBox(
                width = width,
                ascent = ascent,
                descent = descent,
                content = MathContent.Script(
                    base = base,
                    sup = sup,
                    sub = sub,
                    supX = supX,
                    supY = ascent - supShift - (sup?.ascent ?: 0f),
                    subX = subX,
                    subY = ascent + subShift - (sub?.ascent ?: 0f),
                ),
            )
        }
        is MathNode.Delimited -> {
            val body = layoutMath(node.body, fontSize)
            val extra = maxOf(0f, 1.2f * fontSize - body.height)
            val sideWidth = 0.4f * fontSize
            val sideAscent = body.ascent + extra / 2f
            val sideDescent = body.descent + extra / 2f
            val left = glyphBox(node.left.ifEmpty { " " }, sideWidth, sideAscent, sideDescent, fontSize, italic = false)
            val right = glyphBox(node.right.ifEmpty { " " }, sideWidth, sideAscent, sideDescent, fontSize, italic = false)
            MathBox(
                width = left.width + body.width + right.width,
                ascent = sideAscent,
                descent = sideDescent,
                content = MathContent.Delimited(
                    left = left,
                    right = right,
                    body = body,
                    bodyX = left.width,
                    bodyY = sideAscent - body.ascent,
                ),
            )
        }
        is MathNode.Matrix -> {
            val cells = node.rows.map { row -> row.map { layoutMath(it, fontSize) } }
            val cols = cells.maxOfOrNull { it.size } ?: 0
            val colWidths = FloatArray(cols) { c ->
                cells.maxOfOrNull { row -> row.getOrNull(c)?.width ?: 0f } ?: 0f
            }
            val colGap = 0.6f * fontSize
            val rowGap = 0.3f * fontSize
            val colOffsets = FloatArray(cols)
            var x = 0f
            for (c in 0 until cols) {
                colOffsets[c] = x
                x += colWidths[c] + colGap
            }
            val bodyWidth = if (cols > 0) x - colGap else 0f
            val rowCount = cells.size
            val rowAscent = FloatArray(rowCount) { r ->
                cells[r].maxOfOrNull { it.ascent } ?: (0.75f * fontSize)
            }
            val rowDescent = FloatArray(rowCount) { r ->
                cells[r].maxOfOrNull { it.descent } ?: (0.2f * fontSize)
            }
            var cursor = 0f
            val placed = mutableListOf<List<MathPlaced>>()
            for (r in 0 until rowCount) {
                val baseline = cursor + rowAscent[r]
                val rowPlaced = mutableListOf<MathPlaced>()
                cells[r].forEachIndexed { c, cell ->
                    val colWidth = colWidths.getOrElse(c) { cell.width }
                    val cx = colOffsets.getOrElse(c) { 0f } + (colWidth - cell.width) / 2f
                    rowPlaced += MathPlaced(cell, cx, baseline - cell.ascent)
                }
                placed += rowPlaced
                cursor = baseline + rowDescent[r] + rowGap
            }
            val bodyHeight = if (rowCount > 0) cursor - rowGap else 0f
            val bodyAscent = rowAscent.firstOrNull() ?: (0.75f * fontSize)
            val body = MathBox(
                width = bodyWidth,
                ascent = bodyAscent,
                descent = bodyHeight - bodyAscent,
                content = MathContent.Matrix(placed),
            )
            if (node.left.isEmpty() && node.right.isEmpty()) {
                body
            } else {
                val extra = maxOf(0f, 1.2f * fontSize - body.height)
                val sideWidth = 0.4f * fontSize
                val sideAscent = body.ascent + extra / 2f
                val sideDescent = body.descent + extra / 2f
                val leftWidth = if (node.left.isEmpty()) 0f else sideWidth
                val rightWidth = if (node.right.isEmpty()) 0f else sideWidth
                val left = glyphBox(node.left.ifEmpty { " " }, leftWidth, sideAscent, sideDescent, fontSize, italic = false)
                val right = glyphBox(node.right.ifEmpty { " " }, rightWidth, sideAscent, sideDescent, fontSize, italic = false)
                MathBox(
                    width = left.width + body.width + right.width,
                    ascent = sideAscent,
                    descent = sideDescent,
                    content = MathContent.Delimited(
                        left = left,
                        right = right,
                        body = body,
                        bodyX = left.width,
                        bodyY = sideAscent - body.ascent,
                    ),
                )
            }
        }
        is MathNode.Accent -> {
            val body = layoutMath(node.body, fontSize)
            val accentSize = 0.6f * fontSize
            val glyph = accentGlyphOf(node.kind)
            val accentWidth = maxOf(body.width, measureGlyph(glyph, accentSize))
            val accentHeight = 0.45f * fontSize
            MathBox(
                width = accentWidth,
                ascent = body.ascent + accentHeight,
                descent = body.descent,
                content = MathContent.Accent(
                    kind = node.kind,
                    body = body,
                    bodyX = (accentWidth - body.width) / 2f,
                    bodyY = accentHeight,
                    accentWidth = accentWidth,
                    accentHeight = accentHeight,
                    accentSize = accentSize,
                ),
            )
        }
        is MathNode.Under -> {
            val base = layoutMath(node.base, fontSize)
            val under = layoutMath(node.under, fontSize * MATH_SCRIPT_SCALE)
            val gap = 0.1f * fontSize
            val width = maxOf(base.width, under.width)
            MathBox(
                width = width,
                ascent = base.ascent,
                descent = base.descent + gap + under.height,
                content = MathContent.Under(
                    base = base,
                    under = under,
                    baseX = (width - base.width) / 2f,
                    baseY = 0f,
                    underX = (width - under.width) / 2f,
                    underY = base.ascent + base.descent + gap,
                ),
            )
        }
        is MathNode.Symbol -> {
            val width = measureGlyph(node.text, fontSize)
            val ascent = 0.75f * fontSize
            val descent = 0.2f * fontSize
            MathBox(
                width = width,
                ascent = ascent,
                descent = descent,
                content = MathContent.Glyph(node.text, italic = !node.upright, size = fontSize),
            )
        }
        is MathNode.Text -> {
            val width = measureText(node.text, fontSize)
            MathBox(
                width = width,
                ascent = 0.8f * fontSize,
                descent = 0.25f * fontSize,
                content = MathContent.Glyph(node.text, italic = false, size = fontSize),
            )
        }
        is MathNode.Unknown -> {
            val width = measureText(node.raw, fontSize)
            MathBox(
                width = width,
                ascent = 0.75f * fontSize,
                descent = 0.2f * fontSize,
                content = MathContent.Glyph(node.raw, italic = false, size = fontSize),
            )
        }
    }

/** 重音用哪个字形（D609）：`bar` / `overline` 在绘制层画横线，这里给占位。 */
internal fun accentGlyphOf(kind: String): String = when (kind) {
    "hat" -> "^"
    "vec" -> "→"
    "tilde" -> "~"
    "dot" -> "·"
    "ddot" -> "··"
    else -> "‾"
}

private fun layoutRow(children: List<MathNode>, fontSize: Float): MathBox {
    if (children.isEmpty()) {
        return MathBox(0f, 0.75f * fontSize, 0.2f * fontSize, MathContent.Row(emptyList()))
    }
    val boxes = children.map { layoutMath(it, fontSize) }
    val ascent = boxes.maxOf { it.ascent }
    val descent = boxes.maxOf { it.descent }
    var x = 0f
    val placed = boxes.map { box ->
        val at = MathPlaced(box, x, ascent - box.ascent)
        x += box.width
        at
    }
    return MathBox(x, ascent, descent, MathContent.Row(placed))
}

private fun glyphBox(
    text: String,
    width: Float,
    ascent: Float,
    descent: Float,
    fontSize: Float,
    italic: Boolean,
): MathBox = MathBox(
    width = width,
    ascent = ascent,
    descent = descent,
    content = MathContent.Glyph(text, italic, fontSize),
)

private fun measureGlyph(text: String, fontSize: Float): Float {
    if (text == " ") return 0.3f * fontSize
    var width = 0f
    for (ch in text) {
        width += when {
            ch.isDigit() -> 0.55f
            ch.isLetter() -> 0.58f
            ch == '.' || ch == ',' -> 0.28f
            ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == '|' -> 0.35f
            ch == '+' || ch == '-' || ch == '=' || ch == '<' || ch == '>' -> 0.65f
            ch.code > 0x2E80 -> 1.0f
            else -> 0.6f
        }
    }
    return width * fontSize
}

private fun measureText(text: String, fontSize: Float): Float {
    var width = 0f
    for (ch in text) {
        width += if (ch.code > 0x2E80) 1.0f else 0.55f
    }
    return width * fontSize
}
