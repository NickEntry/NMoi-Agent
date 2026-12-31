package com.nmoi.agent.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * 自动重试的编排（D648）：两种模式 + 三张清单 + 两个开关。
 *
 * 存成一份 JSON 交给 core（`retry_policy` 那一层读），界面这边只做解析与展示。
 */
internal object RetrySpec {
    /** 时刻编排最长 48 小时。 */
    const val MAX_MS: Long = 48L * 3600L * 1000L

    val DEFAULT_CODES = listOf(408, 409, 425, 429, 500, 502, 503, 504)
    val DEFAULT_STOP_CODES = listOf(400, 401, 403, 404, 413, 422)
    val DEFAULT_KEYWORDS = listOf(
        "rate limit", "overloaded", "temporarily unavailable", "try again", "timeout",
        "timed out", "connection reset", "服务繁忙", "限流", "超时",
    )
    val DEFAULT_STOP_KEYWORDS = listOf(
        "quota", "insufficient", "billing", "credit", "payment", "invalid api key",
        "unauthorized", "余额", "额度", "欠费",
    )

    /** 缺什么补什么：老版本存下来的那份只有 `enabled`。 */
    fun withDefaults(spec: JSONObject, enabled: Boolean): JSONObject {
        val out = JSONObject(spec.toString())
        out.put("enabled", enabled)
        if (!out.has("mode")) out.put("mode", "interval")
        if (!out.has("on_network")) out.put("on_network", true)
        if (!out.has("moments_ms")) out.put("moments_ms", JSONArray())
        if (!out.has("max_retries")) out.put("max_retries", 3)
        if (!out.has("first_min_ms")) out.put("first_min_ms", 1000)
        if (!out.has("first_max_ms")) out.put("first_max_ms", 2000)
        if (!out.has("formula")) out.put("formula", "*2")
        if (!out.has("max_delay_ms")) out.put("max_delay_ms", 8000)
        if (!out.has("jitter_pct")) out.put("jitter_pct", 0)
        if (!out.has("codes")) out.put("codes", JSONArray(DEFAULT_CODES))
        if (!out.has("stop_codes")) out.put("stop_codes", JSONArray(DEFAULT_STOP_CODES))
        if (!out.has("keywords")) out.put("keywords", JSONArray(DEFAULT_KEYWORDS))
        if (!out.has("stop_keywords")) out.put("stop_keywords", JSONArray(DEFAULT_STOP_KEYWORDS))
        return out
    }

    /**
     * 一个时刻：`15:20.533`（分:秒.毫秒）、`20:10:10`（时:分:秒）、`30`（秒）。
     *
     * 返回 `(毫秒, 错误)`：解析成功时错误为 null。
     */
    fun parseMoment(raw: String): Pair<Long?, String?> {
        val text = raw.trim().removeSuffix("s").removeSuffix("S")
        if (text.isEmpty()) return null to "写一个时刻，例如 15:20.533"
        val parts = text.split(":")
        if (parts.size > 3) return null to "最多三段：时:分:秒.毫秒"
        val hours = if (parts.size == 3) parts[0].toDoubleOrNull() else 0.0
        val minutes = if (parts.size >= 2) parts[parts.size - 2].toDoubleOrNull() else 0.0
        val seconds = parts.last().toDoubleOrNull()
        if (hours == null || minutes == null || seconds == null) {
            return null to "看不懂这个时刻：$raw"
        }
        val ms = ((hours * 60 + minutes) * 60 + seconds) * 1000
        if (ms < 0) return null to "时刻不能是负数"
        if (ms > MAX_MS) return null to "最长 48 小时"
        return Math.round(ms) to null
    }

    /** 只留算式符号、数字与 `x`：其他字符一律剔掉。 */
    fun cleanFormula(raw: String): String = raw.filter { c ->
        c.isDigit() || c == 'x' || c == 'X' || c == '+' || c == '-' || c == '*' || c == '/' ||
            c == '(' || c == ')' || c == '.' || c == ' ' || c == '×' || c == '÷'
    }.take(40)

    /** 算式成不成立：空串不算，语法错不算（调用方回落到首次延迟）。 */
    fun formulaValid(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        return evalFormula(text, 1000.0) != null
    }

    /** 算式求值：`x` 是上一次延迟，支持 `+ - * / ( )`。开头就是运算符时前面补 `x`。 */
    fun evalFormula(raw: String, x: Double): Double? {
        var src = raw.trim()
        if (src.isEmpty()) return null
        if (src[0] == '*' || src[0] == '/' || src[0] == '+' || src[0] == '-') src = "x$src"
        val tokens = ArrayList<String>()
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c.isWhitespace() -> i += 1
                c.isDigit() || c == '.' -> {
                    val start = i
                    while (i < src.length && (src[i].isDigit() || src[i] == '.')) i += 1
                    tokens.add(src.substring(start, i))
                }
                c == 'x' || c == 'X' -> { tokens.add("x"); i += 1 }
                c == '+' || c == '-' || c == '*' || c == '/' || c == '(' || c == ')' -> {
                    tokens.add(c.toString()); i += 1
                }
                c == '×' -> { tokens.add("*"); i += 1 }
                c == '÷' -> { tokens.add("/"); i += 1 }
                else -> return null
            }
        }
        if (tokens.isEmpty()) return null
        val parser = FormulaParser(tokens, x)
        val value = parser.expr() ?: return null
        if (parser.pos != tokens.size) return null
        if (value.isNaN() || value.isInfinite()) return null
        return value.coerceAtLeast(0.0)
    }

    /** 毫秒 → 给人看的时刻：不足一分钟写 `15s`，否则 `分:秒.毫秒` / `时:分:秒.毫秒`。 */
    fun formatMoment(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val milli = ms % 1000
        val frac = if (milli > 0) "." + milli.toString().padStart(3, '0') else ""
        return when {
            h > 0 -> "$h:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}$frac"
            m > 0 -> "$m:${s.toString().padStart(2, '0')}$frac"
            else -> "$s$frac" + "s"
        }
    }
}


/** 算式的递归下降解析（`+ - * / ( )` 与 `x`）。 */
private class FormulaParser(private val tokens: List<String>, private val x: Double) {
    var pos: Int = 0

    fun expr(): Double? {
        var value = term() ?: return null
        while (pos < tokens.size && (tokens[pos] == "+" || tokens[pos] == "-")) {
            val op = tokens[pos]
            pos += 1
            val rhs = term() ?: return null
            value = if (op == "+") value + rhs else value - rhs
        }
        return value
    }

    private fun term(): Double? {
        var value = factor() ?: return null
        while (pos < tokens.size && (tokens[pos] == "*" || tokens[pos] == "/")) {
            val op = tokens[pos]
            pos += 1
            val rhs = factor() ?: return null
            if (op == "/" && rhs == 0.0) return null
            value = if (op == "*") value * rhs else value / rhs
        }
        return value
    }

    private fun factor(): Double? {
        if (pos >= tokens.size) return null
        val token = tokens[pos]
        return when {
            token == "(" -> {
                pos += 1
                val value = expr() ?: return null
                if (pos >= tokens.size || tokens[pos] != ")") return null
                pos += 1
                value
            }
            token == "-" -> {
                pos += 1
                val value = factor() ?: return null
                -value
            }
            token == "+" -> {
                pos += 1
                factor()
            }
            token == "x" -> {
                pos += 1
                x
            }
            token.toDoubleOrNull() != null -> {
                pos += 1
                token.toDouble()
            }
            else -> null
        }
    }
}
