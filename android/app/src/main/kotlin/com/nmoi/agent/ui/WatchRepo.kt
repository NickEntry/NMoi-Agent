package com.nmoi.agent.ui

/**
 * 托管状态的存储（D541）：`settings(conversation, watch/<会话 id>)`。
 *
 * 存在 `settings` 而不是新表，理由与 todo 一样：它是"一条会话的一份状态"，
 * 不参与分页、不进上下文、不需要按 `seq` 排序；而 `settings` 已经有版本号、
 * 修复记录、导入导出。
 *
 * # 为什么按会话
 *
 * 用户 2026-12-10 定的：「托管模式应该是按会话手动触发托管，分会话的」。
 * 所以 A 会话开着托管，B 会话一轮跑完不该被 A 的状态带动。
 */
internal object WatchRepo {

    private fun key(sessionId: String) = "watch/$sessionId"

    /** 读出来。没有就是 `null`（= 没开过）。 */
    suspend fun load(databasePath: String, sessionId: String): Watch.Session? =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsGet(handle, SettingsScope.Conversation, key(sessionId)).map { envelope ->
                val doc = envelope.optJSONObject("doc") ?: return@map null
                parse(doc)
            }
        }.getOrNull()

    /**
     * 开一次托管。
     *
     * `goal` 只对无限托管有意义；任务托管忽略它（它的目标在清单里）。
     */
    suspend fun start(
        databasePath: String,
        sessionId: String,
        mode: Watch.Mode,
        goal: String = "",
        maxFires: Int = 0,
        tokenBudget: Long = 0,
    ): Boolean = save(
        databasePath,
        sessionId,
        Watch.Session(
            mode = mode,
            goal = goal.trim(),
            fired = 0,
            maxFires = maxFires,
            tokenBudget = tokenBudget,
            tokensUsed = 0,
            lastReason = "",
            pausedWhy = "",
            pausedKind = Watch.PausedKind.None,
            inFlight = "",
        ),
    )

    /** 关掉（用户手动关 / 模型调了 stop）。整份文档删掉，不留半截状态。 */
    suspend fun stop(databasePath: String, sessionId: String): Boolean =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Conversation, key(sessionId)).map { }
        }.isSuccess

    /**
     * 暂停：记下为什么，但**不删**文档。
     *
     * 与 [stop] 的区别：`stop` 是"结束了"，`pause` 是"停了、原因在这儿"——
     * 界面要能把那句原因摆出来，用户才知道该不该再开。
     */
    suspend fun pause(
        databasePath: String,
        sessionId: String,
        why: String,
        kind: Watch.PausedKind = Watch.PausedKind.Blocked,
    ): Boolean {
        val current = load(databasePath, sessionId) ?: return false
        return save(databasePath, sessionId, current.copy(pausedWhy = why, pausedKind = kind))
    }

    /**
     * 从暂停里恢复（D542）：清掉暂停原因，`fired` **不清**。
     *
     * 为什么不清 `fired`：那个数管的是保险丝。用户点一次「继续」就把它归零，
     * 等于那道闸可以被无限绕过——而它存在的理由正是"别让它自己一直转"。
     * 真要重来一遍，那是「终止」再「开」的事。
     */
    suspend fun resume(databasePath: String, sessionId: String): Watch.Session? {
        val current = load(databasePath, sessionId) ?: return null
        val next = current.copy(pausedWhy = "", pausedKind = Watch.PausedKind.None)
        return if (save(databasePath, sessionId, next)) next else null
    }

    /**
     * 标记"托管正在发一轮"（D542），返回**这一轮的令牌**。
     *
     * **必须在真的发出去之前写进盘**：进程在那一轮中途被杀的话，盘上这个标记
     * 就是下次启动唯一能知道"上一轮没走完"的证据。
     *
     * 令牌由调用方生成并保管（见 [Watch.Session.inFlight] 那段注释）：
     * 同一会话可能有两轮前后脚都在托管里，布尔值分不出是谁的标记。
     */
    suspend fun markInFlight(
        databasePath: String,
        sessionId: String,
        token: String,
    ): Boolean {
        val current = load(databasePath, sessionId) ?: return false
        return save(databasePath, sessionId, current.copy(inFlight = token))
    }

    /**
     * 收尾时清标记（D542）：**只清自己那一轮的**。
     *
     * 传进来的 `token` 与盘上那个不一样，说明这一格已经被下一轮接手了——
     * 那时候什么都不做才对（清了它，下一轮崩了就看不出来）。
     */
    suspend fun clearInFlight(
        databasePath: String,
        sessionId: String,
        token: String,
    ): Boolean {
        val current = load(databasePath, sessionId) ?: return false
        if (current.inFlight != token) {
            NLog.i("Watch", "in-flight 已经换人了（${current.inFlight}），这一轮不清")
            return true
        }
        return save(databasePath, sessionId, current.copy(inFlight = ""))
    }

    /**
     * 启动时对账（D542）：盘上留着 `in_flight = true` 的托管，说明上一轮没走完。
     *
     * 标成暂停而不是直接停：那一轮可能是"端点卡住"、"程序被系统杀了"、"崩溃"——
     * 三种都不该由程序替用户决定"就这么算了"。他要的是看到一句
     * 「该会话托管任务暂停，请选择」然后自己点终止或继续。
     */
    suspend fun reconcileInFlight(databasePath: String, sessionId: String): Watch.Session? {
        val current = load(databasePath, sessionId) ?: return null
        if (current.inFlight.isEmpty()) return current
        val next = current.copy(
            inFlight = "",
            pausedWhy = "上一轮没有正常结束（程序退出或崩溃）",
            pausedKind = Watch.PausedKind.Blocked,
        )
        return if (save(databasePath, sessionId, next)) next else current
    }

    /** 触发了一次之后把这一轮烧掉的 token 累加进去（D542）。 */
    suspend fun spend(
        databasePath: String,
        sessionId: String,
        tokens: Long,
    ): Watch.Session? {
        if (tokens <= 0) return load(databasePath, sessionId)
        val current = load(databasePath, sessionId) ?: return null
        val next = current.copy(tokensUsed = current.tokensUsed + tokens)
        return if (save(databasePath, sessionId, next)) next else null
    }

    /** 触发了一次：`fired` +1，记下理由，清掉上一次的暂停原因。 */
    suspend fun recordFire(databasePath: String, sessionId: String, reason: String): Boolean {
        val current = load(databasePath, sessionId) ?: return false
        return save(
            databasePath,
            sessionId,
            current.copy(fired = current.fired + 1, lastReason = reason, pausedWhy = ""),
        )
    }

    /** 累加这一轮烧掉的 token（无限托管的预算靠它）。 */
    suspend fun addTokens(databasePath: String, sessionId: String, tokens: Long): Boolean {
        if (tokens <= 0) return false
        val current = load(databasePath, sessionId) ?: return false
        return save(
            databasePath,
            sessionId,
            current.copy(tokensUsed = current.tokensUsed + tokens),
        )
    }

    private suspend fun save(
        databasePath: String,
        sessionId: String,
        session: Watch.Session,
    ): Boolean = withStorageHandle(databasePath) { handle ->
        val doc = org.json.JSONObject()
            .put("mode", session.mode.wire)
            .put("goal", session.goal)
            .put("fired", session.fired)
            .put("max_fires", session.maxFires)
            .put("token_budget", session.tokenBudget)
            .put("tokens_used", session.tokensUsed)
            .put("last_reason", session.lastReason)
            .put("paused_why", session.pausedWhy)
            .put("paused_kind", session.pausedKind.wire)
            .put("in_flight", session.inFlight)
        NmoiFfi.settingsPut(handle, SettingsScope.Conversation, key(sessionId), doc).map { }
    }.isSuccess

    /**
     * 把一份文档读成 [Watch.Session]。
     *
     * **认不出的 `mode` 当成没开**：那一格是这一整套的入口，读错了就该停下，
     * 而不是猜一个模式继续烧钱。
     */
    internal fun parse(doc: org.json.JSONObject): Watch.Session? {
        val mode = Watch.Mode.parse(doc.optString("mode", "")) ?: return null
        return Watch.Session(
            mode = mode,
            goal = doc.optString("goal", ""),
            fired = doc.optInt("fired", 0),
            maxFires = doc.optInt("max_fires", 0),
            tokenBudget = doc.optLong("token_budget", 0),
            tokensUsed = doc.optLong("tokens_used", 0),
            lastReason = doc.optString("last_reason", ""),
            pausedWhy = doc.optString("paused_why", ""),
            pausedKind = Watch.PausedKind.parse(doc.optString("paused_kind", "")),
            inFlight = doc.optString("in_flight", ""),
        )
    }
}

/**
 * 托管模式的触发（D541）。
 *
 * 判据全在 [Watch.decide] 里（纯逻辑、有单测）；这里只负责**取数据、发消息、记账**。
 * 分开的理由：那几条判据错了的代价是无限循环烧钱，必须能一条条钉住，
 * 而"读库 + 发请求"这一半钉不住。
 */
internal object WatchRunner {

    /**
     * 判一次要不要继续。
     *
     * @param queued 队列里还有几条用户消息。**由调用方传**（D543）——
     *   `AfterTurn` 的第一步已经把队列 `takeAll` 走了，在这里重新 `count` 必然是 0，
     *   那道"用户优先"的闸就形同虚设。传 0 表示"队列确实是空的"。
     */
    suspend fun maybeContinue(
        context: android.content.Context,
        databasePath: String,
        sessionId: String,
        outcome: TurnOutcome?,
        queued: Int,
    ) {
        var session = WatchRepo.load(databasePath, sessionId) ?: return
        // 先记账（D542）：这一轮烧掉的 token 要进累计，否则"到多少就停"永远不会触发。
        // 放在判据之前——这一轮的钱已经花了，不管下一轮继不继续。
        session = WatchRepo.spend(databasePath, sessionId, outcome?.tokens ?: 0) ?: session
        val todo = TodoRepo.load(databasePath, sessionId)
        val pending = todo.count { it.state != "done" }
        val decision = Watch.decide(
            outcome = outcome,
            session = session,
            pending = pending,
            todoTouched = outcome?.todoTouched == true,
            queued = queued,
        )
        when (decision) {
            is Watch.Decision.Skip -> NLog.i("Watch", "不继续：${decision.why}")
            is Watch.Decision.Stop -> {
                WatchRepo.stop(databasePath, sessionId)
                NLog.i("Watch", "托管结束：${decision.why}")
            }
            is Watch.Decision.Pause -> {
                WatchRepo.pause(databasePath, sessionId, decision.why, decision.kind)
                NLog.w("Watch", "托管暂停（${decision.kind.wire}）：${decision.why}")
            }
            is Watch.Decision.Fire -> {
                val body = Watch.message(
                    mode = session.mode,
                    goal = session.goal,
                    pending = todo.filter { it.state != "done" }
                        .joinToString("\n") { "- [${it.state}] ${it.text}" },
                )
                // 令牌（D543）：同一会话前后两轮各自清各自的标记。用毫秒 + 会话
                // 拼一个够用的值——它只在**这条会话的这一份文档**里比较，
                // 不需要全局唯一。
                val token = "${System.currentTimeMillis()}-${session.fired}"
                // **先落盘再发**（D542）：进程在那一轮中途被杀的话，盘上这个标记
                // 是下次启动唯一能知道"上一轮没走完"的证据。
                WatchRepo.markInFlight(databasePath, sessionId, token)
                // 放行"这个会话可以开始下一轮"（D543）：这一条链整个跑在
                // `jobs[sessionId]` 里面，不放行的话 `start` 会看到"还在跑"而拒掉。
                TurnRunner.release(sessionId)
                if (TurnRunner.startWatch(context, databasePath, sessionId, body, token)) {
                    WatchRepo.recordFire(databasePath, sessionId, decision.reason)
                    NLog.i("Watch", "托管继续（${decision.reason}）")
                } else {
                    // 真的发不出去（比如用户手快，那一轮已经在跑了）：把标记撤回来，
                    // 否则下次启动会把它当成"崩了"。
                    WatchRepo.clearInFlight(databasePath, sessionId, token)
                    NLog.w("Watch", "该继续，但这个会话已经有一轮在跑，跳过")
                }
            }
        }
    }
}
