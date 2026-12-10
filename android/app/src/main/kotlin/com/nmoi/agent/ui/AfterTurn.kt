package com.nmoi.agent.ui

import android.content.Context

/**
 * 一轮结束之后的**唯一**一条链（D541 / D543）。
 *
 * # 为什么要有这一层
 *
 * 从前这三件事是三个各自独立的 `LaunchedEffect`，各自看 `turnDone` / `busy` 的变化：
 *
 * ```text
 * TurnRunner.run 收尾 → 取队首续发
 * ChatScreen LaunchedEffect(turnDone) → 判断要不要自动压缩 → 异步压
 * （还没有托管）
 * ```
 *
 * 再加一个托管监听就会乱：压缩还在跑（几十秒），托管已经按"这一轮结束了"发下一条，
 * 而那一条正好撞在绝对线上。用户看到的是"刚压完又撞线"。
 *
 * 所以收成一条**串行**的链：
 *
 * ```text
 * ① 队列：有用户消息 → 合并发出去（用户的事优先，托管等下一轮再判）
 * ② 压缩：到绝对线 → 压完再往下走
 * ③ 托管：该触发就发一条"继续"
 * ```
 *
 * # 多会话（D543）
 *
 * 这条链是**按会话各跑一条**的（`TurnRunner` 本来就是每会话一个 job），所以 A 的压缩
 * 和 B 的托管互不影响。三处细节是这一轮补的：
 *
 * 1. **发下一轮之前先 `release`**：不然 `TurnRunner.start` 会看到"这个会话还在跑"
 *    而拒掉——因为这条链整条跑在 `jobs[sessionId]` 里面。
 * 2. **队列情况作为参数传下去**，不在第三步重新查：第一步 `takeAll` 已经把队列清空了，
 *    再查必然是 0，那道"用户优先"的闸就形同虚设。
 * 3. **托管那一轮的令牌带在手上**：同一会话的前后两轮各自清各自的标记，
 *    否则先结束的那一轮会把后一轮的标记清掉。
 *
 * # 谁来调
 *
 * `TurnRunner.run` 在一轮收尾时调一次（[after]），**在 `finish` 之前**。
 * 它是进程级的，所以离开聊天页之后这一条链照样跑得完——那是 `TurnRunner`
 * 存在的理由，别把这条链搬回页面里。
 */
internal object AfterTurn {

    /**
     * 一轮跑完之后走一遍。
     *
     * @param outcome 这一轮的结果；`null` = 失败（没结果）
     * @param meterKey 界面算好的那份占用数据的键（`ContextMeter.key(...)`）。空 = 界面没给。
     */
    suspend fun after(
        context: Context,
        databasePath: String,
        sessionId: String,
        outcome: TurnOutcome?,
        meterKey: String = "",
    ) {
        // 托管那一轮跑完了（D542）：清掉 in-flight 标记。**这一步要在所有早返回之前**——
        // 否则失败那一轮会把标记留在盘上，下次启动会把它当成"又崩了一次"。
        //
        // 令牌取的是**这一轮带出来的**那一枚（`outcome.watchToken`）：同一会话前后两轮
        // 各自清各自的，先结束的那一轮不会把后一轮的标记清掉（D543）。
        val token = outcome?.watchToken.orEmpty()
        if (token.isNotEmpty()) {
            WatchRepo.clearInFlight(databasePath, sessionId, token)
        }

        // ① 队列：用户插的话优先。发出去之后**这一轮就到此为止**——
        // 托管要等那一轮跑完再看，否则会出现"用户刚改方向，程序又插一条继续"。
        val queued = SendQueue.takeAll(sessionId)
        if (queued.isNotEmpty()) {
            // 用户按停的那一轮不自动发队列：他按的是"停"，自动接着发等于把他的停当继续。
            if (outcome?.cancelled == true) {
                SendQueue.restore(sessionId, queued)
                WatchRunner.maybeContinue(context, databasePath, sessionId, outcome, queued = 0)
                return
            }
            val merged = Watch.mergeQueued(queued.map { it.text })
            SendQueue.block(sessionId, false)
            TurnRunner.release(sessionId)
            // 队列里的东西**不丢**：发不出去就原样还回去。
            if (!TurnRunner.start(context, databasePath, sessionId, merged)) {
                SendQueue.restore(sessionId, queued)
            }
            return
        }

        // 非正常结束（失败 / 取消 / 断流 / 撞线 / 轮数用尽）：压缩跳过，
        // 但**托管要判**——它会把这几类标成"暂停"（取消除外，那是用户的意思）。
        if (outcome == null || !outcome.finished || outcome.cancelled ||
            outcome.truncated || outcome.cut != null || outcome.exhausted
        ) {
            WatchRunner.maybeContinue(context, databasePath, sessionId, outcome, queued = 0)
            return
        }

        // ② 压缩：到绝对线就压一次，压完再往下。
        //
        // 为什么必须在这里等它：托管那条消息是"再来一轮"，而撞线时再来一轮
        // 只会立刻又撞。压缩是**继续的前提**，不是可选的优化。
        val compressed = if (meterKey.isEmpty()) {
            CompressResult.NotNeeded
        } else {
            AutoCompress.maybeRun(context, databasePath, sessionId, meterKey)
        }
        if (compressed == CompressResult.Failed) {
            // 压缩没成：不继续。继续只会撞同一个墙，而且会连着撞。
            WatchRepo.pause(
                databasePath,
                sessionId,
                "自动压缩没成，托管先停",
                Watch.PausedKind.Blocked,
            )
            return
        }

        // ③ 托管。模型这一轮说过 stop 就先关掉，再判要不要继续——
        // 顺序不能反：反了会先发一条"继续"，然后才把托管关掉。
        if (outcome.watchStop) {
            WatchRepo.stop(databasePath, sessionId)
            NLog.i("Watch", "模型请求停止托管")
            return
        }
        WatchRunner.maybeContinue(context, databasePath, sessionId, outcome, queued = 0)
    }
}

/** 自动压缩那一步的结果。 */
internal enum class CompressResult {
    /** 不需要压（没到线，或者没开自动压缩）。 */
    NotNeeded,

    /** 压了，成功。 */
    Done,

    /** 需要压但没成（没有可用模型 / 压缩失败）。 */
    Failed,
}
