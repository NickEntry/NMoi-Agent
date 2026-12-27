package com.nmoi.agent.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 最小 Markdown 渲染器。**自己写的，不引库**（理由在 D131）：
 * 一个 Compose 的 Markdown 库要跟着 BOM 走，而我们只用到会话里真实出现的那几样。
 *
 * 覆盖（够 Agent 回答用）：
 * - 块：`#` 标题（1–6 级）、围栏代码块 ``` ```、无序 / 有序列表、引用 `>`、分隔线 `---`、段落
 * - 行内：`**粗**`、`*斜*`/`_斜_`、`~~删除线~~`、`` `行内代码` ``、`[文字](链接)`（只上色，不跳）
 *
 * **不做**（写清楚，免得被当成"该有效果却没有"）：
 * - 表格、脚注、HTML、图片 —— 原样显示文字；
 * - 链接不跳转（还没有"链接该在应用内开还是丢给浏览器"的决定）。
 *
 * 块级容器可以嵌套（列表里的代码块、引用里的列表），嵌套上限 8 层（D569 阶段 2）。
 *
 * 行内样式可以嵌套（`**粗里有 *斜***`），公式 `$…$` / `$$…$$` 按等宽原样显示，
 * 排版引擎是单独一层（D131 / D569）。
 */
internal enum class MdKind { Paragraph, Heading, Code, Bullet, Numbered, Quote, Rule, Table }

/** 表格列宽估算最多量多少行（D629）：超长的表只量前这么多行。 */
private const val TABLE_MEASURE_ROWS = 24

internal enum class MdAlign { None, Left, Center, Right }

internal data class MdTable(
    val header: List<String>,
    val aligns: List<MdAlign>,
    val rows: List<List<String>>,
    /** 原始 Markdown（复制 / 导出用）。 */
    val raw: String,
)

internal data class MdBlock(
    val kind: MdKind,
    val text: String,
    /** 标题级别 1–6；有序列表的序号；其余为 0。 */
    val level: Int = 0,
    /** 围栏代码块的语言标记（可能为空）。 */
    val lang: String = "",
    /** 容器块（列表项 / 引用）的子块；叶子块为空。 */
    val children: List<MdBlock> = emptyList(),
    /** 表格块（D582）；其余块为 null。 */
    val table: MdTable? = null,
    /** 任务列表（D607）：`true` = 已勾，`false` = 没勾，`null` = 不是任务项。 */
    val checked: Boolean? = null,
)

private const val MAX_BLOCK_DEPTH = 8

private val HeadingRegex = Regex("^ {0,3}(#{1,6})\\s+(.*)$")
private val BulletRegex = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val NumberedRegex = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
private val RuleRegex = Regex("^\\s{0,3}([-*_])\\s*(\\1\\s*){2,}$")
private val TaskRegex = Regex("^\\[([ xX])\\]\\s+(.*)$")

/**
 * 切块（D569 阶段 2）：递归下降。容器块（列表项 / 引用）各自持有子块，
 * 所以"列表里的代码块""引用里的列表"不再被拆成同级块。
 *
 * 嵌套深度上限 8 层，超了就把余下的内容当段落——病态输入不该把递归撑爆。
 */
internal fun parseMarkdown(source: String): List<MdBlock> =
    parseBlocks(source.replace("\r\n", "\n").split("\n"), 0)

private fun parseBlocks(lines: List<String>, depth: Int): List<MdBlock> {
    if (depth >= MAX_BLOCK_DEPTH) {
        val joined = lines.joinToString("\n").trim()
        return if (joined.isEmpty()) emptyList() else listOf(MdBlock(MdKind.Paragraph, joined))
    }

    val blocks = mutableListOf<MdBlock>()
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

        // 表格（D582）：本行有 `|`，下一行是合法的分隔行（列数对得上）。
        if (line.contains('|') && index + 1 < lines.size) {
            val headerCells = splitTableRow(line)
            val delimiter = tableDelimiterCells(lines[index + 1])
            if (delimiter != null && delimiter.size == headerCells.size) {
                flushParagraph()
                val aligns = List(headerCells.size) { at ->
                    val cell = delimiter.getOrNull(at).orEmpty()
                    when {
                        cell.startsWith(":") && cell.endsWith(":") -> MdAlign.Center
                        cell.startsWith(":") -> MdAlign.Left
                        cell.endsWith(":") -> MdAlign.Right
                        else -> MdAlign.None
                    }
                }
                val rawLines = mutableListOf(line, lines[index + 1])
                index += 2
                val rows = mutableListOf<List<String>>()
                while (index < lines.size) {
                    val next = lines[index]
                    val t = next.trimStart()
                    if (next.isBlank() || !next.contains('|')) break
                    if (t.startsWith("```") || t.startsWith(">") || HeadingRegex.matches(next) || RuleRegex.matches(next)) break
                    val cells = splitTableRow(next)
                    rows += List(headerCells.size) { at -> cells.getOrNull(at)?.trim().orEmpty() }
                    rawLines.add(next)
                    index += 1
                }
                val raw = rawLines.joinToString("\n")
                blocks += MdBlock(
                    kind = MdKind.Table,
                    text = raw,
                    table = MdTable(
                        header = headerCells,
                        aligns = aligns,
                        rows = rows,
                        raw = raw,
                    ),
                )
                continue
            }
        }

        if (trimmed.startsWith(">")) {
            flushParagraph()
            val inner = mutableListOf<String>()
            while (index < lines.size) {
                val t = lines[index].trimStart()
                if (t.startsWith(">")) {
                    var rest = t.substring(1)
                    if (rest.startsWith(" ")) rest = rest.substring(1)
                    inner.add(rest)
                    index += 1
                } else if (
                    lines[index].isBlank() &&
                    index + 1 < lines.size &&
                    lines[index + 1].trimStart().startsWith(">")
                ) {
                    inner.add("")
                    index += 1
                } else {
                    break
                }
            }
            blocks += MdBlock(
                kind = MdKind.Quote,
                text = "",
                children = parseBlocks(inner, depth + 1),
            )
            continue
        }

        val numbered = NumberedRegex.find(line)
        val bullet = if (numbered == null) BulletRegex.find(line) else null
        if (numbered != null || bullet != null) {
            flushParagraph()
            val indent = if (bullet != null) {
                bullet.groupValues[1].length
            } else {
                numbered!!.groupValues[1].length
            }
            val kind = if (bullet != null) MdKind.Bullet else MdKind.Numbered
            val rawText = if (bullet != null) {
                bullet.groupValues[2].trim()
            } else {
                numbered!!.groupValues[3].trim()
            }
            // 任务列表（D607 阶段 5）：`- [ ] 待办` / `- [x] 做完`。
            var checked: Boolean? = null
            var text = rawText
            if (bullet != null) {
                val task = TaskRegex.find(rawText)
                if (task != null) {
                    checked = task.groupValues[1] != " "
                    text = task.groupValues[2].trim()
                }
            }
            val level = if (numbered != null) numbered.groupValues[2].toIntOrNull() ?: 1 else 0
            index += 1

            val cont = mutableListOf<String>()
            while (index < lines.size) {
                val next = lines[index]
                if (next.isBlank()) {
                    var probe = index + 1
                    while (probe < lines.size && lines[probe].isBlank()) probe++
                    if (probe < lines.size && indentOf(lines[probe]) > indent) {
                        cont.add("")
                        index += 1
                        continue
                    }
                    break
                }
                if (indentOf(next) > indent) {
                    cont.add(next)
                    index += 1
                } else {
                    break
                }
            }
            val children = if (cont.isEmpty()) {
                emptyList()
            } else {
                parseBlocks(dedent(cont), depth + 1)
            }
            blocks += MdBlock(kind, text, level = level, children = children, checked = checked)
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

/** 表格的一行 → 单元格（处理 `\|` 转义与行内代码里的 `|`）。 */
private fun splitTableRow(line: String): List<String> {
    var text = line.trim()
    if (text.startsWith("|")) text = text.substring(1)
    if (text.endsWith("|") && !text.endsWith("\\|")) text = text.substring(0, text.length - 1)
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var inCode = false
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch == '\\' && i + 1 < text.length && text[i + 1] == '|') {
            current.append('|')
            i += 2
            continue
        }
        if (ch == '`') {
            inCode = !inCode
            current.append(ch)
            i += 1
            continue
        }
        if (ch == '|' && !inCode) {
            cells.add(current.toString().trim())
            current.setLength(0)
            i += 1
            continue
        }
        current.append(ch)
        i += 1
    }
    cells.add(current.toString().trim())
    return cells
}

/** 分隔行（`|---|:---:|`）→ 每格原文；不是分隔行回 null。 */
private fun tableDelimiterCells(line: String): List<String>? {
    if (!line.contains('-')) return null
    val cells = splitTableRow(line)
    if (cells.isEmpty()) return null
    val ok = cells.all { cell ->
        val trimmed = cell.trim()
        trimmed.isNotEmpty() && trimmed.all { it == '-' || it == ':' } && trimmed.contains('-')
    }
    return if (ok) cells else null
}

private fun indentOf(line: String): Int {
    var count = 0
    for (ch in line) {
        when (ch) {
            ' ' -> count += 1
            '\t' -> count += 4
            else -> return count
        }
    }
    return count
}

/** 去掉续行共有的那一段缩进，子块才能按顶层语法重新认。 */
private fun dedent(lines: List<String>): List<String> {
    val min = lines.filter { it.isNotBlank() }.minOfOrNull { indentOf(it) } ?: 0
    return lines.map { line ->
        if (line.isBlank()) {
            ""
        } else {
            var at = 0
            var cut = 0
            while (at < line.length && cut < min && (line[at] == ' ' || line[at] == '\t')) {
                cut += if (line[at] == '\t') 4 else 1
                at += 1
            }
            line.substring(at)
        }
    }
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
            is InlineNode.Image -> withStyle(SpanStyle(background = codeBackground)) {
                append(imagePlaceholder(node.alt))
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
internal fun MarkdownBody(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    val blocks = remember(text) { parseMarkdown(text) }
    MarkdownBlocksView(blocks = blocks, modifier = modifier, color = color)
}

/**
 * 画一份**已经解析好**的块（D629）：长消息按块拆成多段之后，每一段只拿自己那几块。
 * 与 [MarkdownBody] 只差解析这一步。
 */
@Composable
internal fun MarkdownBlocksView(
    blocks: List<MdBlock>,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    val codeBackground = MaterialTheme.colorScheme.surfaceContainer
    // 行内代码的底色**要淡得多**：块级代码是一整块面，行内只是一两个词。
    // 用同一个色会变成"荧光笔划在字上"，一换行就是两截色块（2026-10-27 真机看着像鬼画符）。
    val inlineCodeBackground = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
    val linkColor = MaterialTheme.colorScheme.primary
    val inlineColor = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else color

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MarkdownBlocks(
            blocks = blocks,
            codeBackground = codeBackground,
            inlineCodeBackground = inlineCodeBackground,
            linkColor = linkColor,
            inlineColor = inlineColor,
        )
    }
}

/**
 * 流式正文用（D625）：解析在后台线程做，主线程只画。
 *
 * 与 [MarkdownBody] 的区别只有一处：`remember(text) { parseMarkdown(text) }` 是在组合里
 * 同步跑的——流式时每个 token 换一次 text，整篇重解析一次。这里用 `produceState`，
 * 解析扔到 `Dispatchers.Default`；新 text 到来时旧的那份还留在屏幕上，不闪空白。
 */
@Composable
internal fun StreamingMarkdownBody(
    text: String,
    modifier: Modifier = Modifier,
) {
    val blocks by produceState<List<MdBlock>?>(initialValue = null, text) {
        value = withContext(Dispatchers.Default) { parseMarkdown(text) }
    }
    val codeBackground = MaterialTheme.colorScheme.surfaceContainer
    val inlineCodeBackground = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
    val linkColor = MaterialTheme.colorScheme.primary
    val inlineColor = MaterialTheme.colorScheme.onSurface
    val current = blocks
    if (current == null) {
        // 第一帧还没解析完：先按纯文本画（不闪空白）。
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = inlineColor,
            modifier = modifier,
        )
    } else {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MarkdownBlocks(
                blocks = current,
                codeBackground = codeBackground,
                inlineCodeBackground = inlineCodeBackground,
                linkColor = linkColor,
                inlineColor = inlineColor,
            )
        }
    }
}

@Composable
private fun MarkdownBlocks(
    blocks: List<MdBlock>,
    codeBackground: Color,
    inlineCodeBackground: Color,
    linkColor: Color,
    inlineColor: Color,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            MarkdownBlock(
                block = block,
                codeBackground = codeBackground,
                inlineCodeBackground = inlineCodeBackground,
                linkColor = linkColor,
                inlineColor = inlineColor,
            )
        }
    }
}

@Composable
private fun MarkdownBlock(
    block: MdBlock,
    codeBackground: Color,
    inlineCodeBackground: Color,
    linkColor: Color,
    inlineColor: Color,
) {
    when (block.kind) {
        MdKind.Rule -> HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            thickness = 1.dp,
            modifier = Modifier.padding(vertical = 4.dp),
        )

        MdKind.Code -> CodeBlockView(
            block = block,
            codeBackground = codeBackground,
        )

        MdKind.Table -> block.table?.let { table ->
            TableBlockView(
                table = table,
                inlineCodeBackground = inlineCodeBackground,
                linkColor = linkColor,
            )
        }

        MdKind.Heading -> MarkdownRichText(
            text = block.text,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = when (block.level) {
                    1 -> 20.sp
                    2 -> 18.sp
                    3 -> 16.sp
                    else -> 15.sp
                },
                lineHeight = 26.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = inlineColor,
            inlineCodeBackground = inlineCodeBackground,
            linkColor = linkColor,
            modifier = Modifier.padding(top = 2.dp),
        )

        MdKind.Bullet -> Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = when (block.checked) {
                    true -> "☑"
                    false -> "☐"
                    null -> "•"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(14.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                if (block.text.isNotEmpty()) {
                    MarkdownRichText(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = inlineColor,
                        inlineCodeBackground = inlineCodeBackground,
                        linkColor = linkColor,
                    )
                }
                if (block.children.isNotEmpty()) {
                    Box(modifier = Modifier.padding(top = 4.dp)) {
                        MarkdownBlocks(
                            blocks = block.children,
                            codeBackground = codeBackground,
                            inlineCodeBackground = inlineCodeBackground,
                            linkColor = linkColor,
                            inlineColor = inlineColor,
                        )
                    }
                }
            }
        }

        MdKind.Numbered -> Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "${block.level}.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                if (block.text.isNotEmpty()) {
                    MarkdownRichText(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = inlineColor,
                        inlineCodeBackground = inlineCodeBackground,
                        linkColor = linkColor,
                    )
                }
                if (block.children.isNotEmpty()) {
                    Box(modifier = Modifier.padding(top = 4.dp)) {
                        MarkdownBlocks(
                            blocks = block.children,
                            codeBackground = codeBackground,
                            inlineCodeBackground = inlineCodeBackground,
                            linkColor = linkColor,
                            inlineColor = inlineColor,
                        )
                    }
                }
            }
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
            Column(modifier = Modifier.padding(start = 10.dp)) {
                if (block.text.isNotBlank()) {
                    MarkdownRichText(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        inlineCodeBackground = inlineCodeBackground,
                        linkColor = linkColor,
                    )
                }
                if (block.children.isNotEmpty()) {
                    MarkdownBlocks(
                        blocks = block.children,
                        codeBackground = codeBackground,
                        inlineCodeBackground = inlineCodeBackground,
                        linkColor = linkColor,
                        inlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        MdKind.Paragraph -> {
            if (block.text.isNotEmpty()) {
                MarkdownRichText(
                    text = block.text,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = inlineColor,
                    inlineCodeBackground = inlineCodeBackground,
                    linkColor = linkColor,
                )
            }
            if (block.children.isNotEmpty()) {
                MarkdownBlocks(
                    blocks = block.children,
                    codeBackground = codeBackground,
                    inlineCodeBackground = inlineCodeBackground,
                    linkColor = linkColor,
                    inlineColor = inlineColor,
                )
            }
        }
    }
}

@Composable
private fun CodeBlockView(
    block: MdBlock,
    codeBackground: Color,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    val export = rememberFileExport { notice = it }
    val fenced = buildString {
        append("```")
        append(block.lang)
        append('\n')
        append(block.text)
        append("\n```\n")
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = codeBackground,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (block.lang.isNotEmpty()) {
                    Text(
                        text = block.lang,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Box(modifier = Modifier.weight(1f))
                }
                BlockActionButton(ActionIcons.Copy, "复制代码") {
                    copyMarkdownText(context, "代码", block.text)
                    notice = "已复制代码"
                }
                BlockActionButton(ActionIcons.Download, "导出代码为 md 文件") {
                    scope.launch {
                        runCatching {
                            writeExportFile(
                                context,
                                "code-${System.currentTimeMillis()}.md",
                                fenced.toByteArray(),
                            )
                        }.fold(
                            onSuccess = { export(it) },
                            onFailure = { notice = "导出失败：${it.message}" },
                        )
                    }
                }
            }
            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
    }
}

@Composable
private fun TableBlockView(
    table: MdTable,
    inlineCodeBackground: Color,
    linkColor: Color,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var notice by remember { mutableStateOf<String?>(null) }
    val export = rememberFileExport { notice = it }
    val measurer = rememberTextMeasurer()
    val cellStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp)
    val headerStyle = cellStyle.copy(fontWeight = FontWeight.SemiBold)
    val maxCellPx = with(density) { 220.dp.roundToPx() }
    val padPx = with(density) { 16.dp.roundToPx() }

    val headerCells = remember(table, headerStyle, inlineCodeBackground, linkColor, density) {
        table.header.map { richInlineOf(it, headerStyle, inlineCodeBackground, linkColor, density) }
    }
    val rowCells = remember(table, cellStyle, inlineCodeBackground, linkColor, density) {
        table.rows.map { row ->
            row.map { richInlineOf(it, cellStyle, inlineCodeBackground, linkColor, density) }
        }
    }
    val widthsPx = remember(table, cellStyle, headerStyle, maxCellPx, padPx) {
        val cols = table.header.size.coerceAtLeast(1)
        val widths = IntArray(cols) { with(density) { 48.dp.roundToPx() } }
        fun consider(cells: List<RichInline>, style: TextStyle) {
            cells.forEachIndexed { i, cell ->
                if (i >= cols) return@forEachIndexed
                // 这一列已经顶到上限了：再量也宽不了（D629）。
                if (widths[i] >= maxCellPx) return@forEachIndexed
                val measured = measurer.measure(
                    cell.text,
                    style,
                    placeholders = cell.placeholders,
                    constraints = Constraints(maxWidth = (maxCellPx - padPx).coerceAtLeast(1)),
                )
                val width = (measured.size.width + padPx).coerceAtMost(maxCellPx)
                if (width > widths[i]) widths[i] = width
            }
        }
        consider(headerCells, headerStyle)
        // 大表只量前 TABLE_MEASURE_ROWS 行：200×8 全量量是 1600 次，滑到这里就掉帧（D629）。
        rowCells.take(TABLE_MEASURE_ROWS).forEach { consider(it, cellStyle) }
        widths
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BlockActionButton(ActionIcons.Copy, "复制表格原始 Markdown") {
                copyMarkdownText(context, "表格", table.raw)
                notice = "已复制表格"
            }
            BlockActionButton(ActionIcons.Image, "把表格截图导出") {
                scope.launch {
                    runCatching {
                        val bitmap = renderTableBitmap(
                            table = table,
                            background = colors.background.toArgb(),
                            card = colors.surfaceContainer.toArgb(),
                            ink = colors.onSurface.toArgb(),
                            dim = colors.onSurfaceVariant.toArgb(),
                            line = colors.outlineVariant.toArgb(),
                            density = density.density,
                        )
                        val bytes = ByteArrayOutputStream().use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            out.toByteArray()
                        }
                        writeExportFile(context, "table-${System.currentTimeMillis()}.png", bytes)
                    }.fold(
                        onSuccess = { export(it) },
                        onFailure = { notice = "截图失败：${it.message}" },
                    )
                }
            }
            BlockActionButton(ActionIcons.Download, "导出表格为 md 文件") {
                scope.launch {
                    runCatching {
                        writeExportFile(
                            context,
                            "table-${System.currentTimeMillis()}.md",
                            table.raw.toByteArray(),
                        )
                    }.fold(
                        onSuccess = { export(it) },
                        onFailure = { notice = "导出失败：${it.message}" },
                    )
                }
            }
        }
        notice?.let { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            SelectionContainer {
                Column(
                    modifier = Modifier.border(
                        1.dp,
                        colors.outlineVariant,
                        RoundedCornerShape(8.dp),
                    ),
                ) {
                    TableRowView(
                        cells = headerCells,
                        aligns = table.aligns,
                        widthsPx = widthsPx,
                        style = headerStyle,
                        colors = colors,
                        isHeader = true,
                    )
                    table.rows.forEachIndexed { rowIndex, _ ->
                        HorizontalDivider(
                            color = colors.outlineVariant.copy(alpha = 0.6f),
                            thickness = 1.dp,
                        )
                        TableRowView(
                            cells = rowCells[rowIndex],
                            aligns = table.aligns,
                            widthsPx = widthsPx,
                            style = cellStyle,
                            colors = colors,
                            isHeader = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TableRowView(
    cells: List<RichInline>,
    aligns: List<MdAlign>,
    widthsPx: IntArray,
    style: TextStyle,
    colors: ColorScheme,
    isHeader: Boolean,
) {
    val density = LocalDensity.current
    Row(
        modifier = Modifier
            .height(IntrinsicSize.Min)
            .background(if (isHeader) colors.surfaceContainer else Color.Transparent),
    ) {
        cells.forEachIndexed { index, cell ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(colors.outlineVariant.copy(alpha = 0.6f)),
                )
            }
            val width = with(density) {
                widthsPx.getOrElse(index) { widthsPx.lastOrNull() ?: 0 }.toDp()
            }
            Text(
                text = cell.text,
                style = style,
                color = colors.onSurface,
                textAlign = when (aligns.getOrElse(index) { MdAlign.None }) {
                    MdAlign.Center -> TextAlign.Center
                    MdAlign.Right -> TextAlign.End
                    else -> TextAlign.Start
                },
                inlineContent = richInlineContent(cell.boxes, colors.onSurface),
                modifier = Modifier
                    .width(width)
                    .padding(horizontal = 8.dp, vertical = 7.dp),
            )
        }
    }
}
