package com.nmoi.agent.ui

/**
 * 生成任务在界面上那一份状态（D601，GitHub issue #3 的第二步）。
 *
 * 这些字段原来散在 ChatScreen 的 Compose 状态里，`TurnEvent` 回来时一处一处地赋值。
 * 散着写有两个毛病：一是「事件属于哪个会话」的过滤只靠一行 `if`，写漏了就是
 * 「A 跑完把 B 的按钮点亮」；二是这段状态迁移没有任何单测能跑（要起 Compose）。
 *
 * 收进这个纯数据类之后，[ChatTurn.onEvent] 和 [ChatTurn.watchdogTick] 都是纯函数，
 * 单测在 JVM 上跑（`ChatTurnTest`）。ChatScreen 只负责把结果写回 Compose 状态。
 */
internal data class ChatTurnState(
    val busy: Boolean = false,
    val settling: Boolean = false,
    val pending: PendingSend? = null,
    val live: LiveReply? = null,
    val notice: String? = null,
    /** 这一拍要不要让消息区重读一次库。 */
    val reload: Boolean = false,
    /** 非 null = 把这句话还回输入框（失败且没存进库）。 */
    val restoreDraft: String? = null,
    /** 失败且没存进库时，随这一条发的图 / 文件也还回去（D624）。 */
    val restoreImages: List<PendingImage> = emptyList(),
    val restoreFiles: List<PendingFile> = emptyList(),
)

/**
 * 生成任务的状态迁移（纯函数）。
 *
 * 「任务归 TurnRunner（进程级），页面只订阅事件」这条已经由 `TurnRunner` 落了；
 * 这里管的是**订阅到之后，界面状态怎么变**。
 */
internal object ChatTurn {

    /** 连续几拍「原生说没在跑」才收（D249）：刚点发送那一小段 native 还没登记。 */
    const val STUCK_TICKS = 3

    /**
     * 收到一条 [TurnEvent]。
     *
     * 事件带 `sessionId`：**不是正在看的那个会话就原样返回**——这正是以前
     * 「跑完 A 却把 B 的按钮点亮」那类错。`streaming` 是助手是否开着逐字输出
     * （收尾那句解释要用）；`queued` 是这个会话队列里还剩几条；`now` 是给
     * 「发送中…」那条乐观气泡的时间戳（纯函数不读墙上时钟）。
     */
    fun onEvent(
        state: ChatTurnState,
        watching: String,
        event: TurnEvent,
        streaming: Boolean,
        queued: Int,
        now: Long,
    ): ChatTurnState {
        if (event.sessionId != watching) return state
        return when (event) {
            is TurnEvent.Started -> state.copy(
                pending = PendingSend(
                    session = event.sessionId,
                    text = event.text,
                    at = now,
                    imageCount = event.imageCount,
                ),
                // 空壳先立起来：正文与思考各自从零开始长。
                live = LiveReply(round = 0, running = true),
                settling = false,
                busy = true,
                restoreDraft = null,
            )

            is TurnEvent.Finished -> {
                // **不立刻清**：库里那份还没读回来，先清会让气泡闪一下。
                val streamed = state.live?.sawDelta == true
                // 一个字都没逐字长出来：说清是哪一种原因（D242）。
                val why = when {
                    streamed -> ""
                    !streaming -> "（助手的「逐字输出」关着：去助手设置里打开）"
                    else -> "（这一轮没收到任何增量：端点可能不支持流式，已退回非流式一次性返回）"
                }
                val notice = buildString {
                    append(event.message)
                    append(why)
                    if (queued > 0) append("（队列还有 $queued 条）")
                }
                state.copy(
                    live = state.live?.copy(running = false),
                    settling = true,
                    busy = false,
                    reload = true,
                    notice = notice,
                    restoreDraft = null,
                )
            }

            is TurnEvent.Failed -> {
                // 断在中途：已经收到的部分**留在屏幕上**，但不假装它落库了。
                val cut = state.live?.let { reply ->
                    if (reply.text.isBlank() && reply.reasoning.isBlank()) null
                    else reply.copy(running = false, cut = true)
                }
                state.copy(
                    live = cut,
                    settling = false,
                    pending = null,
                    busy = false,
                    reload = true,
                    // 没存进去就把字还回输入框：宁可让他看到重复的一句，也不要静默丢字。
                    restoreDraft = if (event.textSaved) null else event.text,
                    restoreImages = if (event.textSaved) emptyList() else event.images,
                    restoreFiles = if (event.textSaved) emptyList() else event.files,
                    notice = event.message,
                )
            }
        }
    }

    /**
     * watchdog 一拍（D249）：返回新的「连续没在跑」拍数。
     *
     * 原生说在跑就清零；说没在跑就加一。到 [STUCK_TICKS] 拍，调用方就该
     * 把状态收干净（`clearStuckTurn`）。
     */
    fun watchdogTick(idle: Int, nativeRunning: Boolean): Int =
        if (nativeRunning) 0 else idle + 1

    /**
     * 原生说这一轮其实已经结束（D249 / D610）：把界面状态收干净。
     *
     * watchdog 与「重进页面对账」共用这一份——两处各写一遍，迟早一边忘了清
     * `pending` 或 `live`。`notice` 由调用方给（见 [missedNotice]）。
     */
    fun onStuck(state: ChatTurnState, notice: String): ChatTurnState = state.copy(
        busy = false,
        settling = false,
        pending = null,
        live = null,
        reload = true,
        notice = notice,
        restoreDraft = null,
    )

    /**
     * 补领到的结果说成一句话（watchdog / 重进页面共用）。
     *
     * `event` 是 `TurnRunner.takeRecent(sid)` 的返回值：页面不在的时候那一轮
     * 结束了，结果留在进程里，这里取出来说一句；没留下就用 `fallback`。
     */
    fun missedNotice(event: TurnEvent?, fallback: String): String = when (event) {
        is TurnEvent.Finished -> event.message
        is TurnEvent.Failed -> event.message
        else -> fallback
    }
}
