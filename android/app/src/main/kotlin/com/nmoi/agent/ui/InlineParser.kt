package com.nmoi.agent.ui

/**
 * 行内 Markdown 的词法树（D569 阶段 1）。
 *
 * 这一层是纯函数、不碰 Compose：`MarkdownBody` 只负责把节点映射成 `AnnotatedString`。
 * 规则与渲染分开之后，转义 / 嵌套 / 公式判据都能在 JVM 单测里钉死。
 */
internal sealed class InlineNode {
    data class Text(val text: String) : InlineNode()
    data class Bold(val children: List<InlineNode>) : InlineNode()
    data class Italic(val children: List<InlineNode>) : InlineNode()
    data class Strike(val children: List<InlineNode>) : InlineNode()
    data class Code(val text: String) : InlineNode()
    data class Link(val label: List<InlineNode>, val url: String) : InlineNode()
    /** 图片（D607 阶段 5）：先只做占位，不下载、不渲染图。 */
    data class Image(val alt: String, val url: String) : InlineNode()
    /** `source` 不含两侧定界符；`display` = `$$…$$`。 */
    data class Math(val source: String, val display: Boolean) : InlineNode()
}

/** 嵌套上限：病态输入不该把递归撑爆（D569 §5 第 8 条）。 */
private const val MAX_INLINE_DEPTH = 16

/**
 * 把一段行内文本切成节点。
 *
 * 优先级（从左往右，谁先碰到谁先认）：
 * 1. `\` 转义（后面是标点才转义，`\n` 这种原样）；
 * 2. 行内代码 `` `…` ``：里面**不做任何解析**；
 * 3. 显示公式 `$$…$$`，再行内公式 `$…$`：收尾 `$` 前不能是空白、后不能紧跟数字；
 * 4. `***…***`、`**…**`、`~~…~~`、`*…*` / `_…_`；
 * 5. `[文字](链接)`；
 * 6. 其余按普通字符攒成 [InlineNode.Text]。
 *
 * 认不出的标记（半截 `**`、未闭合的 `$`）原样当文字——流式生成时半截公式不该变形。
 */
internal fun parseInline(text: String, depth: Int = 0): List<InlineNode> {
    if (text.isEmpty()) return emptyList()
    if (depth >= MAX_INLINE_DEPTH) return listOf(InlineNode.Text(text))

    val out = mutableListOf<InlineNode>()
    val buffer = StringBuilder()

    fun flush() {
        if (buffer.isNotEmpty()) {
            out.add(InlineNode.Text(buffer.toString()))
            buffer.setLength(0)
        }
    }

    var i = 0
    while (i < text.length) {
        val ch = text[i]

        if (ch == '\\' && i + 1 < text.length && isEscapable(text[i + 1])) {
            buffer.append(text[i + 1])
            i += 2
            continue
        }

        if (ch == '`') {
            val end = findClosing(text, i + 1, "`")
            if (end > i + 1) {
                flush()
                out.add(InlineNode.Code(text.substring(i + 1, end)))
                i = end + 1
                continue
            }
            buffer.append(ch)
            i += 1
            continue
        }

        if (ch == '$') {
            if (i + 1 < text.length && text[i + 1] == '$') {
                val end = findClosing(text, i + 2, "$$")
                if (end > i + 2) {
                    flush()
                    out.add(InlineNode.Math(text.substring(i + 2, end), display = true))
                    i = end + 2
                    continue
                }
            }
            if (i + 1 < text.length && !text[i + 1].isWhitespace()) {
                val end = findDollarClose(text, i + 1)
                if (end > i + 1) {
                    flush()
                    out.add(InlineNode.Math(text.substring(i + 1, end), display = false))
                    i = end + 1
                    continue
                }
            }
            buffer.append(ch)
            i += 1
            continue
        }

        if (ch == '*' && i + 2 < text.length && text[i + 1] == '*' && text[i + 2] == '*') {
            val end = findClosing(text, i + 3, "***")
            if (end > i + 3) {
                flush()
                out.add(
                    InlineNode.Bold(
                        listOf(InlineNode.Italic(parseInline(text.substring(i + 3, end), depth + 1))),
                    ),
                )
                i = end + 3
                continue
            }
        }

        if (ch == '*' && i + 1 < text.length && text[i + 1] == '*') {
            val end = findClosing(text, i + 2, "**")
            if (end > i + 2) {
                flush()
                out.add(InlineNode.Bold(parseInline(text.substring(i + 2, end), depth + 1)))
                i = end + 2
                continue
            }
        }

        if (ch == '~' && i + 1 < text.length && text[i + 1] == '~') {
            val end = findClosing(text, i + 2, "~~")
            if (end > i + 2) {
                flush()
                out.add(InlineNode.Strike(parseInline(text.substring(i + 2, end), depth + 1)))
                i = end + 2
                continue
            }
        }

        if (ch == '*' || ch == '_') {
            val canOpen = ch == '*' || i == 0 || !text[i - 1].isLetterOrDigit()
            if (canOpen) {
                val end = findSingleMarker(text, i + 1, ch)
                if (end > i + 1) {
                    val canClose = ch == '*' || end + 1 >= text.length || !text[end + 1].isLetterOrDigit()
                    if (canClose) {
                        flush()
                        out.add(InlineNode.Italic(parseInline(text.substring(i + 1, end), depth + 1)))
                        i = end + 1
                        continue
                    }
                }
            }
        }

        // 图片（D607 阶段 5）：`![alt](url)` 先认成占位节点，不下载。
        if (ch == '!' && i + 1 < text.length && text[i + 1] == '[') {
            val altEnd = text.indexOf("](", i + 2)
            if (altEnd > i + 1) {
                val urlEnd = text.indexOf(')', altEnd + 2)
                if (urlEnd >= altEnd + 2) {
                    flush()
                    out.add(
                        InlineNode.Image(
                            alt = text.substring(i + 2, altEnd),
                            url = text.substring(altEnd + 2, urlEnd),
                        ),
                    )
                    i = urlEnd + 1
                    continue
                }
            }
        }

        if (ch == '[') {
            val labelEnd = text.indexOf("](", i)
            if (labelEnd > i) {
                val urlEnd = text.indexOf(')', labelEnd + 2)
                if (urlEnd >= labelEnd + 2) {
                    flush()
                    out.add(
                        InlineNode.Link(
                            label = parseInline(text.substring(i + 1, labelEnd), depth + 1),
                            url = text.substring(labelEnd + 2, urlEnd),
                        ),
                    )
                    i = urlEnd + 1
                    continue
                }
            }
        }

        buffer.append(ch)
        i += 1
    }
    flush()
    return out
}

private fun isEscapable(ch: Char): Boolean = !ch.isLetterOrDigit() && !ch.isWhitespace()

/** 节点树 → 纯文本（截图 / 导出用；去掉标记，公式保留定界符）。 */
internal fun plainInline(text: String): String = plainNodes(parseInline(text))

private fun plainNodes(nodes: List<InlineNode>): String = buildString {
    for (node in nodes) {
        when (node) {
            is InlineNode.Text -> append(node.text)
            is InlineNode.Bold -> append(plainNodes(node.children))
            is InlineNode.Italic -> append(plainNodes(node.children))
            is InlineNode.Strike -> append(plainNodes(node.children))
            is InlineNode.Code -> append(node.text)
            is InlineNode.Math -> {
                val fence = if (node.display) "$$" else "$"
                append(fence)
                append(node.source)
                append(fence)
            }
            is InlineNode.Link -> append(plainNodes(node.label))
            is InlineNode.Image -> append(imagePlaceholder(node.alt))
        }
    }
}

/** 找多字符收尾；遇到 `\` 跳过下一个字符，转义过的标记不算收尾。 */
private fun findClosing(text: String, from: Int, marker: String): Int {
    var at = from
    while (at <= text.length - marker.length) {
        if (text[at] == '\\') {
            at += 2
            continue
        }
        if (text.startsWith(marker, at)) return at
        at += 1
    }
    return -1
}

/** 单个 `*` / `_` 的收尾：跳过 `**` 里的那两下，否则 `*a **b** c*` 会切错。 */
private fun findSingleMarker(text: String, from: Int, marker: Char): Int {
    var at = from
    while (at < text.length) {
        if (text[at] == '\\') {
            at += 2
            continue
        }
        if (text[at] == marker) {
            val paired = (at + 1 < text.length && text[at + 1] == marker) ||
                (at > 0 && text[at - 1] == marker)
            if (!paired) return at
            at += 2
            continue
        }
        at += 1
    }
    return -1
}

/**
 * 单个 `$` 的收尾：收尾 `$` 前面不能是空白、后面不能紧跟数字。
 * 挡掉 `$5 和 $6` 这种价格，同时不挡 `$x$` / `a $x$ b`。
 */
private fun findDollarClose(text: String, from: Int): Int {
    var at = text.indexOf('$', from)
    while (at >= 0) {
        if (at > 0 && text[at - 1] == '\\') {
            at = text.indexOf('$', at + 1)
            continue
        }
        val after = at + 1
        val beforeOk = at > from && !text[at - 1].isWhitespace()
        val afterOk = after >= text.length || !text[after].isDigit()
        if (beforeOk && afterOk) return at
        at = text.indexOf('$', at + 1)
    }
    return -1
}

/** 图片占位那一句（D607）：alt 空就只写「图片」。渲染与纯文本共用同一句。 */
internal fun imagePlaceholder(alt: String): String =
    if (alt.isBlank()) "[图片]" else "[图片：$alt]"
