package com.nmoi.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

/**
 * 带公式的正文（D587）：行内 Markdown 照旧解析，`$…$` / `$$…$$` 改成
 * `BasicText` 的 `inlineContent` 占位，里面用 `MathLayout` + `drawMath` 画。
 *
 * 为什么选 inlineContent 而不是 `TextMeasurer.measure(placeholders)`：
 * 探针（D586）真机上 B 路基线、行高、选中都正常；A 路要自己画文字，选区会丢。
 */
@Composable
internal fun MarkdownRichText(
    text: String,
    style: TextStyle,
    color: Color,
    inlineCodeBackground: Color,
    linkColor: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
) {
    val density = LocalDensity.current
    val fontSize = if (style.fontSize.isSpecified) style.fontSize else 15.sp
    val fontSizePx = with(density) { fontSize.toPx() }
    val built = remember(text, style, inlineCodeBackground, linkColor, density) {
        val builder = AnnotatedString.Builder()
        val boxes = mutableListOf<MathBox>()
        builder.appendRichNodes(parseInline(text), inlineCodeBackground, linkColor, fontSizePx, boxes)
        builder.toAnnotatedString() to boxes
    }
    val inlineContent = built.second.mapIndexed { index, box ->
        "math$index" to InlineTextContent(
            Placeholder(
                width = pxToSp(density, box.width),
                height = pxToSp(density, box.height),
                placeholderVerticalAlign = PlaceholderVerticalAlign.AboveBaseline,
            ),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawMath(box, 0f, box.descent, color)
            }
        }
    }.toMap()
    BasicText(
        text = built.first,
        modifier = modifier,
        style = style.copy(
            color = color,
            fontSize = fontSize,
            textAlign = textAlign ?: style.textAlign,
        ),
        inlineContent = inlineContent,
    )
}

private fun AnnotatedString.Builder.appendRichNodes(
    nodes: List<InlineNode>,
    codeBackground: Color,
    linkColor: Color,
    fontSizePx: Float,
    boxes: MutableList<MathBox>,
) {
    for (node in nodes) {
        when (node) {
            is InlineNode.Text -> append(node.text)
            is InlineNode.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendRichNodes(node.children, codeBackground, linkColor, fontSizePx, boxes)
            }
            is InlineNode.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendRichNodes(node.children, codeBackground, linkColor, fontSizePx, boxes)
            }
            is InlineNode.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendRichNodes(node.children, codeBackground, linkColor, fontSizePx, boxes)
            }
            is InlineNode.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                ),
            ) {
                append(node.text)
            }
            is InlineNode.Link -> withStyle(SpanStyle(color = linkColor)) {
                appendRichNodes(node.label, codeBackground, linkColor, fontSizePx, boxes)
            }
            is InlineNode.Math -> {
                val box = layoutMath(parseMath(node.source), fontSizePx)
                val id = "math${boxes.size}"
                boxes += box
                val fence = if (node.display) "$$" else "$"
                appendInlineContent(id, "$fence${node.source}$fence")
            }
        }
    }
}

internal fun pxToSp(density: Density, px: Float): TextUnit =
    (px / (density.density * density.fontScale)).sp
