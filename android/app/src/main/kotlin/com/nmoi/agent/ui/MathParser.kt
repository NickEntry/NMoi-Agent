package com.nmoi.agent.ui

/**
 * LaTeX 子集的语法树（D569 阶段 4）。
 *
 * 这一层是纯函数、不碰 Compose：解析 → 布局 → 绘制三层分开，解析与布局能在 JVM 单测里钉死。
 * 认不出的命令原样保留（`Unknown`），不丢字、不把整条公式变成错误。
 */
internal sealed class MathNode {
    data class Row(val children: List<MathNode>) : MathNode()
    data class Frac(val numerator: MathNode, val denominator: MathNode) : MathNode()
    data class Sqrt(val index: MathNode?, val body: MathNode) : MathNode()
    data class Script(val base: MathNode, val sup: MathNode?, val sub: MathNode?) : MathNode()
    data class Symbol(val text: String, val upright: Boolean = false) : MathNode()
    data class Text(val text: String) : MathNode()
    data class Delimited(val left: String, val right: String, val body: MathNode) : MathNode()
    /** 矩阵 / 分段函数（D609 阶段 6）：`rows` 是行，每行是格子；`cases` 用左花括号、无右括号。 */
    data class Matrix(val rows: List<List<MathNode>>, val left: String, val right: String) : MathNode()
    /** 重音（D609）：`hat` / `bar` / `vec` / `tilde` / `dot` / `ddot` / `overline`。 */
    data class Accent(val kind: String, val body: MathNode) : MathNode()
    /** 极限的下标（D609）：`\lim_{x\to 0}` 的下标排在正下方，不是右下标。 */
    data class Under(val base: MathNode, val under: MathNode) : MathNode()
    data class Unknown(val raw: String) : MathNode()
}

internal fun parseMath(source: String): MathNode = MathParser(source).parse()

private val MATH_SYMBOLS: Map<String, String> = mapOf(
    "alpha" to "α",
    "beta" to "β",
    "gamma" to "γ",
    "delta" to "δ",
    "epsilon" to "ε",
    "varepsilon" to "ε",
    "zeta" to "ζ",
    "eta" to "η",
    "theta" to "θ",
    "iota" to "ι",
    "kappa" to "κ",
    "lambda" to "λ",
    "mu" to "μ",
    "nu" to "ν",
    "xi" to "ξ",
    "omicron" to "ο",
    "pi" to "π",
    "rho" to "ρ",
    "sigma" to "σ",
    "tau" to "τ",
    "upsilon" to "υ",
    "phi" to "φ",
    "varphi" to "φ",
    "chi" to "χ",
    "psi" to "ψ",
    "omega" to "ω",
    "Gamma" to "Γ",
    "Delta" to "Δ",
    "Theta" to "Θ",
    "Lambda" to "Λ",
    "Xi" to "Ξ",
    "Pi" to "Π",
    "Sigma" to "Σ",
    "Phi" to "Φ",
    "Psi" to "Ψ",
    "Omega" to "Ω",
    "times" to "×",
    "div" to "÷",
    "pm" to "±",
    "mp" to "∓",
    "cdot" to "·",
    "leq" to "≤",
    "le" to "≤",
    "geq" to "≥",
    "ge" to "≥",
    "neq" to "≠",
    "ne" to "≠",
    "approx" to "≈",
    "equiv" to "≡",
    "infty" to "∞",
    "sum" to "∑",
    "prod" to "∏",
    "int" to "∫",
    "to" to "→",
    "rightarrow" to "→",
    "leftarrow" to "←",
    "in" to "∈",
    "subset" to "⊂",
    "cup" to "∪",
    "cap" to "∩",
    "forall" to "∀",
    "exists" to "∃",
    "partial" to "∂",
    "nabla" to "∇",
    "ldots" to "…",
    "dots" to "…",
    "cdots" to "⋯",
)

private class MathParser(private val source: String) {
    private var pos = 0

    fun parse(): MathNode = parseSequence(stopAtRight = false)

    private fun parseSequence(stopAtRight: Boolean): MathNode {
        val items = mutableListOf<MathNode>()
        while (pos < source.length) {
            skipSpaces()
            if (pos >= source.length) break
            if (source[pos] == '}') break
            if (stopAtRight && source.startsWith("\\right", pos)) break
            val atom = parseAtom()
            items += attachScripts(atom)
        }
        return when (items.size) {
            0 -> MathNode.Row(emptyList())
            1 -> items[0]
            else -> MathNode.Row(items)
        }
    }

    private fun attachScripts(base: MathNode): MathNode {
        var sup: MathNode? = null
        var sub: MathNode? = null
        while (true) {
            val save = pos
            skipSpaces()
            if (pos >= source.length) {
                pos = save
                break
            }
            val ch = source[pos]
            if (ch == '^' && sup == null) {
                pos += 1
                sup = parseArgument()
            } else if (ch == '_' && sub == null) {
                pos += 1
                sub = parseArgument()
            } else {
                pos = save
                break
            }
        }
        return if (sup == null && sub == null) base else MathNode.Script(base, sup, sub)
    }

    private fun parseArgument(): MathNode {
        skipSpaces()
        if (pos >= source.length) return MathNode.Row(emptyList())
        if (source[pos] == '{') {
            pos += 1
            val body = parseSequence(stopAtRight = false)
            if (pos < source.length && source[pos] == '}') pos += 1
            return body
        }
        return parseAtom()
    }

    private fun parseAtom(): MathNode {
        skipSpaces()
        if (pos >= source.length) return MathNode.Row(emptyList())
        val ch = source[pos]
        when {
            ch == '{' -> {
                pos += 1
                val body = parseSequence(stopAtRight = false)
                if (pos < source.length && source[pos] == '}') pos += 1
                return body
            }
            ch == '\\' -> return parseCommand()
            ch.isDigit() -> {
                val start = pos
                while (pos < source.length && (source[pos].isDigit() || (source[pos] == '.' && pos + 1 < source.length && source[pos + 1].isDigit()))) {
                    pos += 1
                }
                return MathNode.Symbol(source.substring(start, pos), upright = true)
            }
            ch.isLetter() -> {
                pos += 1
                return MathNode.Symbol(ch.toString(), upright = false)
            }
            ch == '^' || ch == '_' -> {
                pos += 1
                return MathNode.Symbol(ch.toString(), upright = true)
            }
            else -> {
                pos += 1
                return MathNode.Symbol(ch.toString(), upright = true)
            }
        }
    }

    private fun parseCommand(): MathNode {
        val name = readCommand()
        return when (name) {
            "frac", "dfrac", "tfrac" -> {
                val numerator = parseArgument()
                val denominator = parseArgument()
                MathNode.Frac(numerator, denominator)
            }
            "sqrt" -> {
                skipSpaces()
                val index = if (pos < source.length && source[pos] == '[') {
                    pos += 1
                    val start = pos
                    var depth = 0
                    while (pos < source.length) {
                        val c = source[pos]
                        if (c == '{') depth += 1
                        if (c == '}') depth -= 1
                        if (c == ']' && depth <= 0) break
                        pos += 1
                    }
                    val raw = source.substring(start, pos)
                    if (pos < source.length && source[pos] == ']') pos += 1
                    parseMath(raw)
                } else {
                    null
                }
                val body = parseArgument()
                MathNode.Sqrt(index, body)
            }
            "text" -> {
                skipSpaces()
                if (pos < source.length && source[pos] == '{') {
                    pos += 1
                    val start = pos
                    var depth = 0
                    while (pos < source.length) {
                        val c = source[pos]
                        if (c == '{') depth += 1
                        if (c == '}') {
                            if (depth == 0) break
                            depth -= 1
                        }
                        pos += 1
                    }
                    val raw = source.substring(start, pos)
                    if (pos < source.length && source[pos] == '}') pos += 1
                    MathNode.Text(raw)
                } else {
                    MathNode.Text("")
                }
            }
            "left" -> {
                val left = readDelimiter()
                val body = parseSequence(stopAtRight = true)
                var right = ""
                if (source.startsWith("\\right", pos)) {
                    pos += "\\right".length
                    right = readDelimiter()
                }
                MathNode.Delimited(left, right, body)
            }
            "right" -> {
                val raw = "\\right" + readDelimiter()
                MathNode.Unknown(raw)
            }
            "hat", "bar", "vec", "tilde", "dot", "ddot", "overline" -> {
                val body = parseArgument()
                MathNode.Accent(name, body)
            }
            "lim", "max", "min", "sup", "inf" -> {
                val base = MathNode.Symbol(name, upright = true)
                skipSpaces()
                if (pos < source.length && source[pos] == '_') {
                    pos += 1
                    MathNode.Under(base, parseArgument())
                } else {
                    base
                }
            }
            "log", "ln", "sin", "cos", "tan", "exp" -> MathNode.Symbol(name, upright = true)
            "begin" -> parseEnvironment()
            "quad", "qquad", ",", ";", ":", "!", " " -> MathNode.Symbol(" ", upright = true)
            "{" -> MathNode.Symbol("{", upright = true)
            "}" -> MathNode.Symbol("}", upright = true)
            "|" -> MathNode.Symbol("‖", upright = true)
            "%" -> MathNode.Symbol("%", upright = true)
            "$" -> MathNode.Symbol("$", upright = true)
            "#" -> MathNode.Symbol("#", upright = true)
            "&" -> MathNode.Symbol("&", upright = true)
            "_" -> MathNode.Symbol("_", upright = true)
            "" -> MathNode.Unknown("\\")
            else -> {
                val mapped = MATH_SYMBOLS[name]
                if (mapped != null) {
                    MathNode.Symbol(mapped, upright = false)
                } else {
                    MathNode.Unknown("\\$name")
                }
            }
        }
    }

    /** `\begin{env} … \end{env}`（D609）：按 `\\` 切行、按 `&` 切格，逐格递归解析。 */
    private fun parseEnvironment(): MathNode {
        skipSpaces()
        if (pos >= source.length || source[pos] != '{') return MathNode.Unknown("\\begin")
        pos += 1
        val start = pos
        while (pos < source.length && source[pos] != '}') pos += 1
        val env = source.substring(start, pos).trim()
        if (pos < source.length) pos += 1
        val endMarker = "\\end{$env}"
        val end = source.indexOf(endMarker, pos)
        val body = if (end >= 0) source.substring(pos, end) else source.substring(pos)
        pos = if (end >= 0) end + endMarker.length else source.length
        val rows = splitTopLevel(body, "\\\\").map { row ->
            splitTopLevel(row, "&").map { cell -> parseMath(cell.trim()) }
        }
        val (left, right) = when (env) {
            "pmatrix" -> "(" to ")"
            "bmatrix" -> "[" to "]"
            "Bmatrix" -> "{" to "}"
            "vmatrix" -> "|" to "|"
            "Vmatrix" -> "‖" to "‖"
            "cases" -> "{" to ""
            else -> "" to ""
        }
        return MathNode.Matrix(rows, left, right)
    }

    /** 按 sep 切，但不切花括号里面（`\text{a & b}` 不该被拆开）。 */
    private fun splitTopLevel(body: String, sep: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (depth == 0 && body.startsWith(sep, i)) {
                out.add(cur.toString())
                cur.setLength(0)
                i += sep.length
                continue
            }
            if (c == '{') depth += 1
            if (c == '}') depth -= 1
            cur.append(c)
            i += 1
        }
        out.add(cur.toString())
        return out
    }

    private fun readCommand(): String {
        pos += 1
        if (pos >= source.length) return ""
        if (!source[pos].isLetter()) {
            val c = source[pos]
            pos += 1
            return c.toString()
        }
        val start = pos
        while (pos < source.length && source[pos].isLetter()) pos += 1
        return source.substring(start, pos)
    }

    private fun readDelimiter(): String {
        skipSpaces()
        if (pos >= source.length) return ""
        val ch = source[pos]
        if (ch == '\\') {
            pos += 1
            if (pos >= source.length) return ""
            val c = source[pos]
            pos += 1
            return when (c) {
                '{' -> "{"
                '}' -> "}"
                '|' -> "‖"
                else -> c.toString()
            }
        }
        pos += 1
        return if (ch == '.') "" else ch.toString()
    }

    private fun skipSpaces() {
        while (pos < source.length && source[pos].isWhitespace()) pos += 1
    }
}
