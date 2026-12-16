package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject

/**
 * 补工具描述（D577）：手动触发、隔离请求。
 *
 * # 用哪个模型
 *
 * **复用「摘要」这个角色**。补描述和写索引是同一类活：都是旁路的一次性文本生成、
 * 都不进会话历史、都用 `complete()` 而不是 `chat()`。给它们各配一个模型选择页
 * 只会让用户多填一次，而绝大多数人会用同一个。
 *
 * 真要分开，加一行 `ModelRole` 枚举就够——这一层只从 `RoleRunner.target` 取，
 * 不关心那个角色叫什么。
 *
 * # 为什么是隔离请求
 *
 * 用户 2026-12-15：「补描述过程的上下文不会落到实际聊天中」。
 * 这一层只发一次请求：不建消息、不进历史、不占预算，
 * 写回的只有那些块的 `note` 字段。
 *
 * # 从哪补到哪
 *
 * 从最新的工具调用往回补，一直补到上下文断点为止（core 里算）。
 * 已经有描述的不动（用户可能手改过）。
 */
internal object NoteFiller {

    /**
     * 补一批。
     *
     * 返回一句给用户看的话（"补了 5 条，还剩 12 条"）——只说"完成了"的话，
     * 用户没法判断它是补完了一批还是只补了一条。
     *
     * `state` 是这一条会话**生效**的那一档：禁用时不生成（调用方已经灰掉按钮，
     * 这里再挡一次——界面挡住的是常见情况，这一层挡的是"某条新路径忘了判"）。
     */
    suspend fun fill(
        context: Context,
        databasePath: String,
        sessionId: String,
        state: String,
    ): Result<String> = runCatching {
        if (!generatesNote(state)) {
            return@runCatching "当前是禁用，没有生成描述"
        }
        val (provider, model) = RoleRunner.target(context, databasePath, ModelRole.Summary)
            ?: error("没有可用的模型：先去「模型角色 → 摘要」选一个")
        val key = if (provider.multiKey) {
            KeyPool.pick(context, provider.id)?.value
        } else {
            Vault.load(context, provider.id)
        }
        val target = JSONObject()
            .put(
                "provider",
                JSONObject()
                    .put("id", provider.id)
                    .put("kind", provider.kind)
                    .put("base_url", provider.baseUrl.trim())
                    .also { row -> if (!key.isNullOrBlank()) row.put("api_key", key) },
            )
            .put("model", model)
            // 描述用哪种语言。眼下只有中文，将来换一个词就换一种——提示词里那一句
            // 就是接口（`note::scaffold`）。
            .put("language", "中文")

        val outcome = withStorageHandle(databasePath) { handle ->
            NmoiFfi.notesFill(
                JSONObject()
                    .put("storage", handle)
                    .put("session", sessionId)
                    .put("note", target),
            )
        }.getOrElse { error("补描述失败：${it.message}") }

        val filled = outcome.optJSONArray("filled")?.length() ?: 0
        val remaining = outcome.optInt("remaining", 0)
        val considered = outcome.optInt("considered", 0)
        when {
            // 一条都没有：可能本来就没有待补的，也可能模型没给出能用的行。
            considered == 0 -> "没有要补的：所有工具块都已经有描述"
            filled == 0 -> "这次一条都没补上（模型没给出能用的行），还剩 $remaining 条"
            remaining > 0 -> "补了 $filled 条，还剩 $remaining 条"
            else -> "补了 $filled 条，全部补完了"
        }
    }

    /**
     * 改一条工具块的描述（界面手动编辑走这里）。`note` 空串 = 清空。
     *
     * 与补描述分开是因为它们**触发方式不同**：补描述是"让模型写"，
     * 这个是"用户自己写"。混成一个接口的话，用户改完一个错字就会
     * 连带触发一次模型请求。
     */
    suspend fun set(
        databasePath: String,
        sessionId: String,
        messageId: String,
        part: String,
        note: String,
    ): Result<Boolean> = runCatching {
        val outcome = withStorageHandle(databasePath) { handle ->
            NmoiFfi.noteSet(
                JSONObject()
                    .put("storage", handle)
                    .put("session", sessionId)
                    .put("message", messageId)
                    .put("part", part)
                    .put("note", note),
            )
        }.getOrElse { error("没存上：${it.message}") }
        outcome.optBoolean("changed", false)
    }
}
