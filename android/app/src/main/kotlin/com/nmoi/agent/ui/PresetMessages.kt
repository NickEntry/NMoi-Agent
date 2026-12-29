package com.nmoi.agent.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * 预设对话信息（D640）：新会话开头插入的 user / assistant 几条。
 *
 * 语义由用户 2026-11-26 定死：
 * - 不落 `messages` 表（不是聊天记录，不进版本、不进编辑范围）；
 * - 每轮请求都带（在上下文最前面）；
 * - 优先级最低：窗口不够时先丢它；
 * - 只有 user / assistant 两种角色（system 由系统提示词负责）。
 */
internal data class PresetMessage(val role: String, val text: String)

internal fun parsePresetMessages(raw: String?): List<PresetMessage> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    val out = ArrayList<PresetMessage>()
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: continue
        val role = if (row.optString("role") == "assistant") "assistant" else "user"
        val text = row.optString("text").trim()
        if (text.isEmpty()) continue
        out += PresetMessage(role, text)
    }
    return out
}

internal fun presetMessagesJson(list: List<PresetMessage>): String {
    val array = JSONArray()
    for (item in list) {
        val text = item.text.trim()
        if (text.isEmpty()) continue
        array.put(JSONObject().put("role", item.role).put("text", text))
    }
    return array.toString()
}
