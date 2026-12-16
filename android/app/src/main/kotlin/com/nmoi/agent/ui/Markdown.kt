package com.nmoi.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 最小 Markdown 渲染器。**自己写的，不引库**（理由在 D131）：
 * 一个 Compose 的 Markdown 库要跟着 BOM 走，而我们只用到会话里真实出现的那几样。
 *
 * 覆盖（够 Agent 回答用）：
 * - 块：`#` 标题（1–6 级）、围栏代码块 ``` ```、无序 / 有序列表、引用 `>`、分隔线 `---`、段落
 * - 行内：`**粗**`、`*斜*`/`_斜_`、`~~删除线~~`、`` `行内代码` ``、`[文字](链接)`（只上色，不跳）
 *
 * **不做**（写清楚，免得被当成"该有效果却没有"）：
 * - 表格、脚注、HTML、嵌套列表、引用里的引用、图片 —— 原样显示文字；
 * - 链接不跳转（还没有"链接该在应用内开还是丢给浏览器"的决定）。
 *
 * 行内样式可以嵌套（`**粗里有 *斜***`），公式 `$…$` / `$$…$$` 按等宽原样显示，
 * 排版引擎是单独一层（D131 / D569）。
 */
internal enum class MdKind { Paragraph, Heading, Code, Bullet, Numbered, Quote, Rule }

internal data class MdBlock(
    val kind: MdKind,
    val text: String,
    /** 标题级别 1–6；有序列表的序号；其余为 0。 */
    val level: Int = 0,
    /** 围栏代码块的语言标记（可能为空）。 */
    val lang: String = "",
)

private val HeadingRegex = Regex("^(#{1,6})\\s+(.*)$")
private val BulletRegex = Regex("^\\s{0,3}[-*+]\\s+(.*)$")
private val NumberedRegex = Regex("^\\s{0,3}(\\d{1,3})[.)]\\s+(.*)$")
private val RuleRegex = Regex("^\\s{0,3}([-*_])\\s*(\\1\\s*){2,}$")

/**
 * 切块。按行扫，不递归——递归在"引用里有列表、列表里有代码块"时会失控，
 * 而那种嵌套在本项目的真实对话里很少见。
 */
internal fun parseMarkdown(source: String): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val lines = source.replace("\r\n", "\n").split("\n")
    var index = 0
    val paragraph = StringBuilder()

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += MdBlock(MdKind.Paragraph, paragraph.toString().trim())
            paragraph.setLength(0)
        }
    }

    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trimStart()

        // 围栏代码块：连同语言标记一起收到块里，渲染时用等宽字体原样显示。
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val lang = trimmed.removePrefix("```").trim()
            val body = StringBuilder()
            index += 1
            while (index < lines.size && !lines[index].trimStart().startsWith("```")) {
                body.append(lines[index]).append('\n')
                index += 1
            }
            // 跳过结尾那行 ```（没有结尾也能渲染：宁可显示完整内容，不要吞掉）
            if (index < lines.size) index += 1
            blocks += MdBlock(MdKind.Code, body.toString().trimEnd('\n'), lang = lang)
            continue
        }

        if (line.isBlank()) {
            flushParagraph()
            index += 1
            continue
        }

        val heading = HeadingRegex.find(line)
        if (heading != null) {
            flushParagraph()
            blocks += MdBlock(
                kind = MdKind.Heading,
                text = heading.groupValues[2].trim(),
                level = heading.groupValues[1].length,
            )
            index += 1
            continue
        }

        if (RuleRegex.matches(line)) {
            flushParagraph()
            blocks += MdBlock(MdKind.Rule, "")
            index += 1
            continue
        }

        val numbered = NumberedRegex.find(line)
        if (numbered != null) {
            flushParagraph()
            blocks += MdBlock(
                kind = MdKind.Numbered,
                text = numbered.groupValues[2].trim(),
                level = numbered.groupValues[1].toIntOrNull() ?: 1,
            )
            index += 1
            continue
        }

        val bullet = BulletRegex.find(line)
        if (bullet != null) {
            flushParagraph()
            blocks += MdBlock(MdKind.Bullet, bullet.groupValues[1].trim())
            index += 1
            continue
        }

        if (trimmed.startsWith(">")) {
            flushParagraph()
            blocks += MdBlock(MdKind.Quote, trimmed.removePrefix(">").trim())
            index += 1
            continue
        }

        // 普通行：并进当前段落。保留换行（聊天里常常是"一句话一行"，合成一行反而难读）。
        if (paragraph.isNotEmpty()) paragraph.append('\n')
        paragraph.append(line.trimEnd())
        index += 1
    }
    flushParagraph()
    return blocks
}

/**
 * 行内样式：把 [parseInline] 的节点树映射成 `AnnotatedString`（D569 阶段 1）。
 *
 * 解析在 `InlineParser.kt`（纯函数、可单测），这里只管样式。
 */
internal fun inlineMarkdown(text: String, codeBackground: Color, linkColor: Color): AnnotatedString =
    buildAnnotatedString { appendNodes(parseInline(text), codeBackground, linkColor) }

private fun AnnotatedString.Builder.appendNodes(
    nodes: List<InlineNode>,
    codeBackground: Color,
    linkColor: Color,
) {
    for (node in nodes) {
        when (node) {
            is InlineNode.Text -> append(node.text)
            is InlineNode.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendNodes(node.children, codeBackground, linkColor)
            }
            is InlineNode.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendNodes(node.children, codeBackground, linkColor)
            }
            is InlineNode.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendNodes(node.children, codeBackground, linkColor)
            }
            is InlineNode.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                ),
            ) {
                append(node.text)
            }
            is InlineNode.Math -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                ),
            ) {
                val fence = if (node.display) "$$" else "$"
                append(fence)
                append(node.source)
                append(fence)
            }
            is InlineNode.Link -> withStyle(SpanStyle(color = linkColor)) {
                appendNodes(node.label, codeBackground, linkColor)
            }
        }
    }
}

/**
 * 渲染一段 Markdown。助手消息的正文、之后用户消息（如果也想渲染）都走这里。
 *
 * 每个块之间 6dp；代码块和引用有自己的容器，别让它们和正文黏在一起。
 */
@Composable
internal fun MarkdownBody(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    val codeBackground = MaterialTheme.colorScheme.surfaceContainer
    // 行内代码的底色**要淡得多**：块级代码是一整块面，行内只是一两个词。
    // 用同一个色会变成"荧光笔划在字上"，一换行就是两截色块（2026-10-27 真机看着像鬼画符）。
    val inlineCodeBackground = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
    val linkColor = MaterialTheme.colorScheme.primary
    val inlineColor = MaterialTheme.colorScheme.onSurface

    // 行内样式（粗 / 斜 / 行内代码 / 链接）要跑一遍正则。以前是**每次重组现算**：
    // 一条长消息在流式生成里每秒被重建几十次，滚动时每进一屏也算一次（D354）。
    // 现在跟 `text` 和两个颜色一起缓存；块结构变了自然换键，颜色跟主题走。
    val rendered = remember(text, inlineCodeBackground, linkColor) {
        blocks.map { block ->
            block to if (block.kind == MdKind.Code || block.kind == MdKind.Rule) {
                null
            } else {
                inlineMarkdown(block.text, inlineCodeBackground, linkColor)
            }
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rendered.forEach { (block, inline) ->
            // 代码块 / 分隔线不走行内样式，其余取缓存好的那一份。
            val styled = inline ?: AnnotatedString(block.text)
            when (block.kind) {
                MdKind.Rule -> HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    thickness = 1.dp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )

                MdKind.Code -> Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = codeBackground,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                        if (block.lang.isNotEmpty()) {
                            Text(
                                text = block.lang,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }
                        Text(
                            text = block.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                MdKind.Heading -> Text(
                    text = styled,
                    style = MaterialTheme.typography.bodyMedium,
                    fontSize = when (block.level) {
                        1 -> 20.sp
                        2 -> 18.sp
                        3 -> 16.sp
                        else -> 15.sp
                    },
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = inlineColor,
                    modifier = Modifier.padding(top = 2.dp),
                )

                MdKind.Bullet -> Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(14.dp),
                    )
                    Text(
                        text = styled,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = inlineColor,
                        modifier = Modifier.weight(1f),
                    )
                }

                MdKind.Numbered -> Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "${block.level}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(22.dp),
                    )
                    Text(
                        text = styled,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = inlineColor,
                        modifier = Modifier.weight(1f),
                    )
                }

                MdKind.Quote -> Row(
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(2.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    Text(
                        text = styled,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }

                MdKind.Paragraph -> Text(
                    text = styled,
                    style = MaterialTheme.typography.bodyMedium,
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    color = inlineColor,
                )
            }
        }
    }
}