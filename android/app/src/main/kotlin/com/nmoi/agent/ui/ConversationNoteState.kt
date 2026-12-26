package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 工具描述的三态（D577）。
 *
 * | 状态 | 界面显示 | 发不发给模型 | 一键补描述会生成吗 |
 * |---|---|---|---|
 * | [Off] 禁用 | ✅（已有的） | ❌ | ❌ |
 * | [Private] 仅自己可见 | ✅ | ❌ | ✅ |
 * | [On] 启用 | ✅ | ✅ | ✅ |
 *
 * # 为什么"禁用"还要显示
 *
 * 用户 2026-12-15：「都显示吧，但是禁用的时候不会生成 note」。
 * 也就是说禁用的是**生成与发送**，不是"把这个字段藏起来"——
 * 已经写好的描述照样看得见，只是不再有新的、也不再发给模型。
 *
 * # 为什么"仅自己可见"与"启用"分开
 *
 * 两者的界面表现完全一样，差别只在请求：后者把描述带给模型。
 * 用户的原话是「有些 API 端点响应是不包含思考字段的（但是实际上模型思考是开启的），
 * 所以我想在这些里面启用，这样的话 AI 看之前的工具描述能知道自己在干什么」——
 * 所以"发给模型"这件事要能单独开，不能跟"显示"绑在一起。
 *
 * # 存储
 *
 * 与上下文管理档位同一套：全局默认在 prefs，会话覆盖在 `settings` 的
 * `conversation` scope（key `note_state/<会话 id>`）。
 */
internal enum class NoteState(val wire: String, val label: String) {
    /** 禁用：不发、也不生成新的。已有的仍显示。 */
    Off("off", "禁用"),

    /** 仅自己可见：只在界面上显示。 */
    Private("private", "仅自己可见"),

    /** 启用：发给模型，也生成。 */
    On("on", "启用");

    companion object {
        const val DEFAULT_WIRE = "private"

        fun of(raw: String?): NoteState =
            entries.firstOrNull { it.wire == raw } ?: Private
    }
}

/** 会话自己的那一档工具描述三态。`null` = 跟随全局。 */
internal object ConversationNoteState {

    private const val PREFIX = "note_state"

    fun key(sessionId: String): String = "$PREFIX/$sessionId"

    /** 读这一条会话的三态。读不出来当跟随（用全局默认）。 */
    suspend fun load(databasePath: String, sessionId: String): String? {
        if (sessionId.isBlank()) return null
        return withStorageHandle(databasePath) { handle ->
            Result.success(loadOn(handle, sessionId))
        }.getOrDefault(null)
    }

    /** 同上，复用已经开着的句柄（组请求那一处本来就在 `withStorageHandle` 里）。 */
    suspend fun loadOn(handle: Long, sessionId: String): String? {
        if (sessionId.isBlank()) return null
        return NmoiFfi.settingsGet(handle, SettingsScope.Conversation, key(sessionId))
            .onFailure { NLog.w("NoteState", "读会话工具描述状态失败：${it.message}") }
            .map { envelope -> stateOf(envelope) }
            .getOrDefault(null)
    }

    suspend fun save(databasePath: String, sessionId: String, state: String): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsPut(
                handle,
                SettingsScope.Conversation,
                key(sessionId),
                JSONObject().put("state", state),
            ).onSuccess {
                NLog.i("NoteState", "会话 $sessionId 的工具描述：$state")
            }.map { }
        }
    }

    /** 回到跟随：整份文档删掉。 */
    suspend fun clear(databasePath: String, sessionId: String): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Conversation, key(sessionId)).map { }
        }
    }
}

/** 从 `settings_get` 的回执里判"这一条会话有没有自己那一档"。 */
internal fun stateOf(envelope: JSONObject?): String? {
    val doc = envelope?.takeIf { it.optString("state", "") == "ready" }?.optJSONObject("doc")
        ?: return null
    return doc.optString("state").takeIf { it.isNotEmpty() }
}

/** 这一条会话**实际**用哪一档：会话覆盖优先，否则全局默认。 */
internal fun effectiveNoteState(own: String?, fallback: String): String =
    own?.takeIf { it.isNotEmpty() } ?: fallback

/**
 * 这一档要不要**发给模型**（`tool_notes`）。
 *
 * 只有"启用"是 `true`。禁用与仅自己可见都是 `false`——它们对请求的影响相同，
 * 区别只在生成那一侧（禁用不生成）。
 */
internal fun sendsNoteToModel(state: String): Boolean = NoteState.of(state) == NoteState.On

/** 这一档要不要**生成**新描述（一键补描述会不会动）。 */
internal fun generatesNote(state: String): Boolean = NoteState.of(state) != NoteState.Off
