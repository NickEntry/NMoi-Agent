package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 上下文管理档位（D576）：模型对上下文的**编辑权**到哪一档。
 *
 * 与 D554 的作者注释同一个形状：**全局默认 + 会话覆盖**。
 *
 * | 库里 | 这一条会话用什么 |
 * |---|---|
 * | 没有这个 key | 全局默认（[AppSettings.contextMode]） |
 * | 有这个 key | 这一条自己的那一档——别的会话一条都不受影响 |
 *
 * **没有第三态**（不像作者注释那样有"关掉"）：档位本身就是四选一，
 * "关掉"就是模式一。再叠一层"关掉"只会让"模式一"与"关掉"分不清。
 *
 * # 为什么放在 `conversation` 这个 scope
 *
 * 与 `ConversationAnnotations` 同一条理由：它是"一条会话的一份设置"，
 * 走 `settings` 就自带版本号、修复记录、导入导出，不必为它加列、加一次迁移。
 *
 * # 为什么默认是模式一
 *
 * 用户 2026-12-15：「F1 的情况下它的上下文管理跟普通 AI 客户端一样什么也不做」。
 * 一个没选过档位的会话，行为必须与普通客户端完全一致——不路由、不归档、
 * 不给编辑工具。这是"默认不动用户的东西"那条老规矩。
 */
internal object ConversationContextMode {

    /** `context_mode/<会话 id>`。前缀与 `annotations/<会话 id>` 同形。 */
    private const val PREFIX = "context_mode"

    fun key(sessionId: String): String = "$PREFIX/$sessionId"

    /**
     * 读这一条会话的档位。**读不出来当跟随**（用全局默认）。
     *
     * 两种读不出来：库里没有（`missing`）、文档坏了被重置（`reset`）。
     * 两种都退回全局默认——那是最接近"用户什么都没说"的结果。
     */
    suspend fun load(databasePath: String, sessionId: String): String? {
        if (sessionId.isBlank()) return null
        return withStorageHandle(databasePath) { handle ->
            Result.success(loadOn(handle, sessionId))
        }.getOrDefault(null)
    }

    /** 同上，但复用已经开着的句柄（组请求那一处本来就在 `withStorageHandle` 里）。 */
    suspend fun loadOn(handle: Long, sessionId: String): String? {
        if (sessionId.isBlank()) return null
        return NmoiFfi.settingsGet(handle, SettingsScope.Conversation, key(sessionId))
            .onFailure { NLog.w("ContextMode", "读会话档位失败：${it.message}") }
            .map { envelope -> modeOf(envelope) }
            .getOrDefault(null)
    }

    /** 写这一条会话的档位。 */
    suspend fun save(databasePath: String, sessionId: String, mode: String): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsPut(
                handle,
                SettingsScope.Conversation,
                key(sessionId),
                JSONObject().put("mode", mode),
            ).onSuccess {
                NLog.i("ContextMode", "会话 $sessionId 的上下文档位：$mode")
            }.map { }
        }
    }

    /** 回到跟随：整份文档删掉，不留"空的但存在"那种半截状态。 */
    suspend fun clear(databasePath: String, sessionId: String): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Conversation, key(sessionId)).map { }
        }
    }
}

/**
 * 从 `settings_get` 的回执里判"这一条会话有没有自己那一档"。
 *
 * 只认 `state == "ready"` 且有 `doc.mode`：读坏了（`reset`）当没有——
 * 那与"用户没设过"是同一件事，退回全局默认。
 */
internal fun modeOf(envelope: JSONObject?): String? {
    val doc = envelope?.takeIf { it.optString("state", "") == "ready" }?.optJSONObject("doc")
        ?: return null
    return doc.optString("mode").takeIf { it.isNotEmpty() }
}

/**
 * 这一条会话**实际**用哪一档：会话覆盖优先，否则全局默认。
 *
 * 一处实现：组请求那一处与界面显示都要调它。两处各判一次，
 * 就会出现"面板写模式三、发出去是模式一"。
 */
internal fun effectiveContextMode(own: String?, fallback: String): String =
    own?.takeIf { it.isNotEmpty() } ?: fallback
