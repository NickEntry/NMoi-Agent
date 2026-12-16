package com.nmoi.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 阶段 4 接入前的一次性探针（D569 §4.3）。
 *
 * 同一条文字里放三组公式，分别用两条路排：
 * - A：`TextMeasurer.measure(placeholders = …)` + Canvas 画文字与公式；
 * - B：`BasicText` + `inlineContent`（真 Text，可选中）。
 *
 * 真机看一眼就能决定接入走哪条：公式是否在行内、基线与中文对不对齐、行高会不会被撑坏。
 */
@Composable
internal fun MathProbeScreen(onBack: () -> Unit) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 26.sp)
    val color = MaterialTheme.colorScheme.onSurface
    val fontSizePx = with(density) { 15.sp.toPx() }
    val sample = "设 \$x^2 + y^2 = r^2\$ 是圆的方程，其中 \$x\$ 为横坐标。" +
        "面积 \$S = \\frac{1}{2} a b\$，根号 \$\\sqrt{x^2 + 1}\$，" +
        "括号 \$\\left( \\frac{a}{b} \\right)\$，求和 \$\\sum_{i=1}^{n} i\$。"

    val placeholderResult = remember(sample, style, density, measurer) {
        val builder = AnnotatedString.Builder()
        val placeholders = mutableListOf<AnnotatedString.Range<Placeholder>>()
        val boxes = mutableListOf<MathBox>()

        fun append(nodes: List<InlineNode>) {
            for (node in nodes) {
                when (node) {
                    is InlineNode.Text -> builder.append(node.text)
                    is InlineNode.Bold -> append(node.children)
                    is InlineNode.Italic -> append(node.children)
                    is InlineNode.Strike -> append(node.children)
                    is InlineNode.Code -> builder.append(node.text)
                    is InlineNode.Link -> append(node.label)
                    is InlineNode.Math -> {
                        val box = layoutMath(parseMath(node.source), fontSizePx)
                        val start = builder.length
                        val fence = if (node.display) "$$" else "$"
                        builder.append(fence)
                        builder.append(node.source)
                        builder.append(fence)
                        val end = builder.length
                        placeholders += AnnotatedString.Range(
                            Placeholder(
                                width = pxToSp(density, box.width),
                                height = pxToSp(density, box.height),
                                placeholderVerticalAlign = PlaceholderVerticalAlign.AboveBaseline,
                            ),
                            start,
                            end,
                        )
                        boxes += box
                    }
                }
            }
        }

        append(parseInline(sample))
        val annotated = builder.toAnnotatedString()
        val layout = measurer.measure(annotated, style, placeholders = placeholders)
        Triple(annotated, boxes, layout)
    }

    val inlineResult = remember(sample, density) {
        val builder = AnnotatedString.Builder()
        val boxes = mutableMapOf<String, MathBox>()

        fun append(nodes: List<InlineNode>) {
            for (node in nodes) {
                when (node) {
                    is InlineNode.Text -> builder.append(node.text)
                    is InlineNode.Bold -> append(node.children)
                    is InlineNode.Italic -> append(node.children)
                    is InlineNode.Strike -> append(node.children)
                    is InlineNode.Code -> builder.append(node.text)
                    is InlineNode.Link -> append(node.label)
                    is InlineNode.Math -> {
                        val box = layoutMath(parseMath(node.source), fontSizePx)
                        val id = "math${boxes.size}"
                        boxes[id] = box
                        val fence = if (node.display) "$$" else "$"
                        builder.appendInlineContent(id, "$fence${node.source}$fence")
                    }
                }
            }
        }

        append(parseInline(sample))
        Pair(builder.toAnnotatedString(), boxes)
    }

    val inlineContent = inlineResult.second.mapValues { (_, box) ->
        InlineTextContent(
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
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "公式排版探针",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "A · TextMeasurer.measure(placeholders)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((placeholderResult.third.size.height / density.density).dp),
                ) {
                    drawText(placeholderResult.third, color = color)
                    placeholderResult.second.forEachIndexed { index, box ->
                        val rect = placeholderResult.third.getBoundingBox(index)
                        drawMath(box, rect.left, rect.top + box.descent, color)
                    }
                }
                Text(
                    text = "B · BasicText + inlineContent（可选中）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                SelectionContainer {
                    BasicText(
                        text = inlineResult.first,
                        style = style.copy(color = color),
                        inlineContent = inlineContent,
                    )
                }
            }
        }
    }
}

private fun pxToSp(d: Density, px: Float): androidx.compose.ui.unit.TextUnit =
    (px / (d.density * d.fontScale)).sp
