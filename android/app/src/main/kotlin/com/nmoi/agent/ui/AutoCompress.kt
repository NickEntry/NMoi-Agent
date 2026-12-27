package com.nmoi.agent.ui

import android.content.Context

/**
 * 一轮结束之后的**自动压缩**（D541）。
 *
 * 从 `ChatScreen` 那个 `LaunchedEffect(turnDone)` 里抽出来：它原本是"界面看到
 * 轮次变了就压"，而托管模式要求"压完才继续"。挂在界面上的话，离开聊天页
 * （去设置、编辑消息）这一条就不会跑了，而 `TurnRunner` 那条链还在跑——
 * 于是托管在"没有压缩"的前提下继续，下一轮立刻撞线。
 *
 * 判据与原来一致，一个字没改：
 *
 * - 没开自动压缩 → 不压；
 * - 没到绝对线 → 不压；
 * - 到线了但没配「压缩」角色、也没有可用的模型 → **不压，但要说清**（返回 [CompressResult.Failed]）。
 */
internal object AutoCompress {

    /** 上一次压过之后要重新"上膛"：同一条线不该连着压两次。 */
    private val armed = mutableMapOf<String, Boolean>()

    /**
     * 压完了的通知（D541 / D543），**按会话**。
     *
     * 界面订阅它：压过之后库里变了，消息区要重读。用 `StateFlow` 而不是回调，
     * 因为压缩跑在 `TurnRunner` 的协程上，而界面可能刚刚才回来（那时回调已经错过了）。
     *
     * 为什么按会话分：多会话并发时 A 压完会让 B 的页面也 `reloadKey += 1`——
     * 不致命（只是多读一次库），但那是白干的活，而且"为什么它自己重读了"查起来很费。
     */
    private val epochs = mutableMapOf<String, kotlinx.coroutines.flow.MutableStateFlow<Int>>()

    fun epochOf(sessionId: String): kotlinx.coroutines.flow.StateFlow<Int> =
        epochs.getOrPut(sessionId) { kotlinx.coroutines.flow.MutableStateFlow(0) }

    private fun bump(sessionId: String) {
        val flow = epochs.getOrPut(sessionId) { kotlinx.coroutines.flow.MutableStateFlow(0) }
        flow.value = flow.value + 1
    }

    /**
     * 跑一遍。
     *
     * 占用从**已提交的会话**现算（`ContextMeter.measure`，D631）：界面那份缓存
     * 400ms 防抖、切会话会被收掉、离开聊天页没人算——轮末读到 null 就漏压，
     * 读到的旧数也会让判据停在上一轮。算法仍在 `ContextMeter` 里，这里不另算一遍。
     */
    suspend fun maybeRun(
        context: Context,
        databasePath: String,
        sessionId: String,
    ): CompressResult {
        if (!AppSettings.autoCompress(context)) return CompressResult.NotNeeded
        val measured = ContextMeter.measure(context, databasePath, sessionId)
        if (measured == null) {
            NLog.w("Watch", "自动压缩：占用读不出来，这次不判")
            return CompressResult.NotNeeded
        }
        val percent = measured.percent ?: return CompressResult.NotNeeded
        val absolute = (AppSettings.absoluteLine(context) * 100).toInt()
        if (percent < absolute) {
            // 回到线下面了：重新上膛，下次到线才压。
            armed[sessionId] = true
            return CompressResult.NotNeeded
        }
        if (armed[sessionId] != true) return CompressResult.NotNeeded
        armed[sessionId] = false

        val role = RoleRunner.target(context, databasePath, ModelRole.Compress)
        val assistant = AssistantRepository.current(databasePath).getOrNull()
        val provider = role?.first
            ?: assistant?.providerId?.let { ProviderRepository.load(databasePath, it).getOrNull() }
        val modelId = role?.second ?: assistant?.modelId.orEmpty()
        if (provider == null || modelId.isBlank()) {
            NLog.w("Watch", "到了绝对线，但没有可用的模型写摘要（模型 → 压缩 里指定一个）")
            return CompressResult.Failed
        }
        return CompressRunner.run(context, databasePath, sessionId, provider, modelId).fold(
            onSuccess = { done ->
                NLog.i(
                    "Watch",
                    "自动压缩：移走 ${done.optInt("archived")} 条 · 摘要 ${done.optInt("summary_chars")} 字",
                )
                bump(sessionId)
                CompressResult.Done
            },
            onFailure = { failure ->
                NLog.w("Watch", "自动压缩没成：${failure.message}")
                CompressResult.Failed
            },
        )
    }

    /** 会话被删 / 手动压过之后复位，别让"上膛"状态跨到下一次。 */
    fun forget(sessionId: String) {
        armed.remove(sessionId)
    }
}
