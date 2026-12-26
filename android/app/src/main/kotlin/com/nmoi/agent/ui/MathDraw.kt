package com.nmoi.agent.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb

/**
 * 公式绘制（D569 阶段 4）：把 [MathBox] 画到 `DrawScope` 上。
 *
 * 根号与 `\left( \right)` 是自己画的（系统字体没有可用的伸缩部件）；
 * 其余字形交给 `Paint.drawText`，斜体只对变量生效，`\text{}` 与数字保持正体。
 */
internal fun DrawScope.drawMath(box: MathBox, left: Float, top: Float, color: Color) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    drawMathBox(drawContext.canvas.nativeCanvas, box, left, top, paint, color.toArgb())
}

private fun drawMathBox(
    canvas: Canvas,
    box: MathBox,
    left: Float,
    top: Float,
    paint: Paint,
    color: Int,
) {
    when (val content = box.content) {
        is MathContent.Glyph -> {
            paint.style = Paint.Style.FILL
            paint.textSize = content.size
            paint.typeface = if (content.italic) {
                Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            } else {
                Typeface.DEFAULT
            }
            paint.color = color
            canvas.drawText(content.text, left, top + box.ascent, paint)
        }

        is MathContent.Row -> content.items.forEach { item ->
            drawMathBox(canvas, item.box, left + item.x, top + item.y, paint, color)
        }

        is MathContent.Frac -> {
            val num = content.numerator
            val den = content.denominator
            val numX = left + (box.width - num.width) / 2f
            val numTop = top + content.barY - content.gap - num.height
            drawMathBox(canvas, num, numX, numTop, paint, color)
            val denX = left + (box.width - den.width) / 2f
            val denTop = top + content.barY + content.gap
            drawMathBox(canvas, den, denX, denTop, paint, color)
            paint.style = Paint.Style.FILL
            paint.color = color
            val pad = 0.1f * content.gap
            canvas.drawRect(
                left + pad,
                top + content.barY - content.barThickness / 2f,
                left + box.width - pad,
                top + content.barY + content.barThickness / 2f,
                paint,
            )
        }

        is MathContent.Sqrt -> {
            content.index?.let { index ->
                drawMathBox(canvas, index, left, top, paint, color)
            }
            drawMathBox(canvas, content.body, left + content.hookWidth, top + content.bodyTop, paint, color)
            val hook = content.hookWidth
            val height = box.height
            val path = Path()
            path.moveTo(left, top + height * 0.55f)
            path.lineTo(left + hook * 0.35f, top + height * 0.45f)
            path.lineTo(left + hook * 0.6f, top + height * 0.9f)
            path.lineTo(left + hook, top)
            path.lineTo(left + box.width, top)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = maxOf(1f, 0.05f * content.body.ascent)
            paint.color = color
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }

        is MathContent.Script -> {
            val baseTop = top + box.ascent - content.base.ascent
            drawMathBox(canvas, content.base, left, baseTop, paint, color)
            content.sup?.let { sup ->
                drawMathBox(canvas, sup, left + content.supX, top + content.supY, paint, color)
            }
            content.sub?.let { sub ->
                drawMathBox(canvas, sub, left + content.subX, top + content.subY, paint, color)
            }
        }

        is MathContent.Delimited -> {
            drawStretched(canvas, content.left, left, top, box.height, paint, color)
            drawMathBox(canvas, content.body, left + content.bodyX, top + content.bodyY, paint, color)
            drawStretched(
                canvas,
                content.right,
                left + box.width - content.right.width,
                top,
                box.height,
                paint,
                color,
            )
        }

        is MathContent.Matrix -> content.cells.forEach { row ->
            row.forEach { cell ->
                drawMathBox(canvas, cell.box, left + cell.x, top + cell.y, paint, color)
            }
        }

        is MathContent.Accent -> {
            drawMathBox(canvas, content.body, left + content.bodyX, top + content.bodyY, paint, color)
            val accentTop = top + content.accentHeight * 0.5f
            if (content.kind == "bar" || content.kind == "overline") {
                paint.style = Paint.Style.FILL
                paint.color = color
                val thickness = maxOf(1f, 0.05f * content.accentSize)
                val pad = (box.width - content.accentWidth) / 2f
                canvas.drawRect(
                    left + pad + content.bodyX,
                    accentTop - thickness / 2f,
                    left + pad + content.bodyX + content.body.width,
                    accentTop + thickness / 2f,
                    paint,
                )
            } else {
                val glyph = accentGlyphOf(content.kind)
                paint.style = Paint.Style.FILL
                paint.textSize = content.accentSize
                paint.typeface = Typeface.DEFAULT
                paint.color = color
                val measured = paint.measureText(glyph)
                canvas.drawText(glyph, left + (box.width - measured) / 2f, accentTop + content.accentSize * 0.35f, paint)
            }
        }

        is MathContent.Under -> {
            drawMathBox(canvas, content.base, left + content.baseX, top + content.baseY, paint, color)
            drawMathBox(canvas, content.under, left + content.underX, top + content.underY, paint, color)
        }
    }
}

/** 括号随内容高度纵向拉伸：系统字体没有伸缩部件，只能按比例缩放字形。 */
private fun drawStretched(
    canvas: Canvas,
    box: MathBox,
    left: Float,
    top: Float,
    height: Float,
    paint: Paint,
    color: Int,
) {
    val glyph = box.content as? MathContent.Glyph
    if (glyph == null) {
        drawMathBox(canvas, box, left, top, paint, color)
        return
    }
    if (glyph.text.isBlank()) return
    paint.style = Paint.Style.FILL
    paint.textSize = glyph.size
    paint.typeface = Typeface.DEFAULT
    paint.color = color
    canvas.save()
    val natural = glyph.size * 1.2f
    canvas.translate(left, top)
    canvas.scale(1f, height / natural)
    canvas.drawText(glyph.text, 0f, glyph.size, paint)
    canvas.restore()
}
