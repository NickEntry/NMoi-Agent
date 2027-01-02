package com.nmoi.agent.ui

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/** 一轮在后台跑出来的三件事。界面只在自己正看着那个会话时才反应。 */
internal sealed interface TurnEvent {
    val sessionId: String

    data class Started(
        override val sessionId: String,
        val text: String,
        /** 随这一条一起发的图（还没从库里读回来，界面只能给数量）。 */
        val imageCount: Int = 0,
    ) : TurnEvent

    data class Finished(
        override val sessionId: String,
        val message: String,
        /** 队列里还有下一句 → 自动接着发（正常结束才有这一条）。 */
        val continued: Boolean,
    ) : TurnEvent

    data class Failed(
        override val sessionId: String,
        val text: String,
        /** 用户那句话有没有进库（进了就别把草稿还回去了）。 */
        val textSaved: Boolean,
        val message: String,
        /** 随这一条发的图（D624）：没存进去就跟正文一起还回输入框，别吞掉。 */
        val images: List<PendingImage> = emptyList(),
        val files: List<PendingFile> = emptyList(),
    ) : TurnEvent
}

/**
 * 进程级的"正在跑的那一轮"（用户 2026-10-31 要的多会话并发 + 发送队列）。
 *
 * 为什么不能再挂在 `ChatScreen` 的 `rememberCoroutineScope()` 上：
 *
 * - 离开聊天页（去设置、编辑消息）→ 组合销毁 → 协程取消。JNI 那条阻塞调用还在跑、
 *   还会把结果写进库，但**收尾那几行不执行**：`GeneratingTracker` 留着"在跑"，
 *   下次进来对账就只能说"上一轮没收尾，已接管"。真机就是这么撞上的。
 * - 页面只有一个：A 会话跑完时写的是"当前这个会话"的 `busy=false`，
 *   而那时页面可能正显示 B——于是 B 的按钮被点亮，一点就吃 `busy`。
 *
 * 所以：**job 归这里，页面只订阅事件**。事件里带 `sessionId`，页面按"自己现在显示的是谁"
 * 过滤——这样就没有"写到别人身上"这回事了。
 *
 * 并发：不同会话可以同时跑（原生那边按会话登记、每轮自己开一条存储连接）。
 * 这里**不设全局上限**：替用户决定"第三个会话不许发"比让他自己看到限流更糟；
 * 撞到上游 429 是上游的事，会以 `Failed` 的形式落到那个会话的提示行上。
 */
internal object TurnRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 一次运行的身份（D624）：接力时 `release` 摘掉旧的、`start` 挂上新的，旧的收尾不许删新的。 */
    private class Running(val job: Job, val token: Any)

    private val jobs = mutableMapOf<String, Running>()

    private val _events = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<TurnEvent> = _events

    /**
     * 每个会话**最后一轮的结果**（D242）。
     *
     * 为什么要有：事件是发给"正看着这个会话的那一页"的。用户去设置里转一圈，
     * 那一轮在这期间跑完/失败，事件就没人收——回来时只剩一句"已接管"，
     * 他既看不到回答也看不到失败原因。所以结果在进程里留一份，页面回来时补领。
     *
     * 只留最后一个，`take` 之后清掉：这是"补领"，不是历史。
     */
    private val recent = mutableMapOf<String, TurnEvent>()

    fun takeRecent(sessionId: String): TurnEvent? = synchronized(recent) { recent.remove(sessionId) }

    /** 哪些会话正在跑。抽屉里那几个点点、发送键的形态都订阅它。 */
    val running = MutableStateFlow<Set<String>>(emptySet())

    fun isRunning(sessionId: String): Boolean = sessionId in running.value

    /**
     * 开一轮。已经在跑就返回 false（调用方该做的是"排队"，不是再发一次）。
     *
     * 跑完之后：正常结束 → 自动取队首接着发；非正常结束 → 把这个会话的队列**阻塞**，
     * 等用户自己处理（重排 / 删掉 / 手动发送）。
     */
    fun start(
        context: Context,
        databasePath: String,
        sessionId: String,
        text: String,
        /** 这一轮带的图片（D208）：跟着用户那条消息一起落库。 */
        images: List<PendingImage> = emptyList(),
        /** 这一轮带的文件（D337）：落会话 `chat/`，正文一个字不加。 */
        files: List<PendingFile> = emptyList(),
        /** 托管令牌（D543）：这一轮是托管发的时候带上，空串 = 用户发的。 */
        watchToken: String = "",
        /**
         * 这一轮是**程序替用户发的**（D546）：托管或定时任务。
         *
         * 与 [watchToken] 分开：定时任务没有令牌，但它同样是程序发的。
         * 置了之后那条用户消息落 `source = watch`，界面画左侧竖线。
         */
        programmatic: Boolean = false,
    ): Boolean {
        synchronized(jobs) {
            if (jobs.containsKey(sessionId)) return false
            val token = Any()
            // 这一轮活得比 Activity 长：拿着 Activity 的 context 跑完一整轮，
            // 旋转之后就是一处泄漏（D651）。
            val appContext = context.applicationContext
            val job = scope.launch {
                run(
                    appContext, databasePath, sessionId, text, images, files, watchToken,
                    programmatic, token,
                )
            }
            jobs[sessionId] = Running(job, token)
            mark(sessionId, true)
        }
        return true
    }

    /**
     * 托管模式发的那一条（D541）。
     *
     * 与 [start] 的区别只有一处：它**不是用户说的话**，所以带 `programmatic = true`
     * （D546）——那条用户消息落 `source = watch`，界面画灰底、左侧竖线。
     */
    fun startWatch(
        context: Context,
        databasePath: String,
        sessionId: String,
        text: String,
        token: String,
    ): Boolean = start(
        context,
        databasePath,
        sessionId,
        text,
        watchToken = token,
        // 托管发的那一句是程序替用户说的（D546）：落 `source = watch`。
        programmatic = true,
    )

    /** 停止：只是置取消标志，收尾仍走 `run` 那条路（这样状态不会半截）。 */
    fun cancel(sessionId: String) {
        scope.launch { TurnRepository.cancel(sessionId) }
    }

    private suspend fun run(
        context: Context,
        databasePath: String,
        sessionId: String,
        text: String,
        images: List<PendingImage> = emptyList(),
        files: List<PendingFile> = emptyList(),
        watchToken: String = "",
        programmatic: Boolean = false,
        owner: Any = Any(),
    ) {
        _events.emit(TurnEvent.Started(sessionId, text, images.size))
        // 这一次发送的请求 id（D632）：失败之后按它查"这一轮那句话落库没有"。
        // 每轮新生成一个——同一句话发第二遍也能分清是哪一次的。
        val requestId = java.util.UUID.randomUUID().toString()
        val result = runCatching {
            TurnRepository.send(
                context = context,
                databasePath = databasePath,
                sessionId = sessionId,
                text = text,
                images = images,
                files = files,
                watchToken = watchToken,
                programmatic = programmatic,
                requestId = requestId,
            )
        }
            .getOrElse { Result.failure(it) }
        val outcome = result.getOrNull()
        // "正常结束" = 有结果且不是被停掉的。`cancelled=true` 也走下面那条（阻塞队列）：
        // 用户按下停止是**有意的中断**，自动接着往下发等于把他的"停"当成"继续"。
        if (outcome != null && !outcome.cancelled) {
            remember(TurnEvent.Finished(sessionId, outcome.describe(), continued = false))
            _events.emit(TurnEvent.Finished(sessionId, outcome.describe(), continued = false))
            // **先跑 `AfterTurn`，再 `finish`**（D543）。
            //
            // 反过来的话，`AfterTurn` 里那条 `startWatch` 会在 `jobs` 已经空掉的时候
            // 检查"这个会话在不在跑"——必然通过，于是同一个会话的两轮能同时跑起来。
            // 而 `finish` 只是"从在跑集合里摘掉 + 通知界面"，晚几百毫秒没有代价；
            // 真正要提前放行的是**下一轮要发**那一下，那件事由 `AfterTurn` 自己在
            // 发之前做（见 `AfterTurn.after` 里的 `TurnRunner.release`）。
            try {
                AfterTurn.after(context, databasePath, sessionId, outcome)
            } finally {
                finish(sessionId, owner)
            }
            return
        }
        // 到这儿都是"非正常"：失败，或者被用户停掉。
        SendQueue.block(sessionId, true)
        // 队列里那几条**照旧落成用户消息，但不发请求**（用户 2026-12-10 定）。
        //
        // 理由：那些话是他已经打出来的，丢了比不发更坏；而自动发出去等于替他决定
        // "失败也接着花他的钱"。所以走"仅保存为用户消息"那条路——他自己看得到、
        // 自己决定什么时候发。
        drainQueueAsDrafts(context, databasePath, sessionId)
        // 被停掉的那一轮**不用**再查"字存了没有"：用户已经看到它发出去了（D588）。
        // 失败那一轮按请求 id 查（D632）：正文比不了——同一句话发第二遍会误判。
        val saved = if (outcome != null) true else withRunCatchingFalse {
            TurnRepository.wasRequestSaved(databasePath, requestId)
        }
        val message = when {
            outcome != null -> "已停止（队列停在原地，处理完再发送）"
            else -> buildString {
                append("请求失败：")
                append(result.exceptionOrNull()?.message ?: "原因不明")
                append(if (saved) "（你这句话已经存进库里了）" else "（这句话没存进去）")
                append("。队列已暂停")
            }
        }
        val failed = TurnEvent.Failed(sessionId, text, saved, message, images, files)
        remember(failed)
        _events.emit(failed)
        // 失败那条也要先让 `AfterTurn` 判一次托管（它会把意外中断标成暂停，D542），
        // 判完再摘在跑标记——理由同上。
        try {
            AfterTurn.after(context, databasePath, sessionId, null)
        } finally {
            finish(sessionId, owner)
        }
    }

    /**
     * 放行"这个会话可以开始下一轮了"（D543）。
     *
     * 由 `AfterTurn` 在**真的发下一轮之前**调：那时这一轮已经收尾（结果落了库、
     * 事件发出去了），但 `finish` 还没跑——因为 `AfterTurn` 整条链（含压缩）
     * 可能要几十秒，而"这个会话在跑"不该挂那么久。
     *
     * 只摘在跑标记，不碰别的东西：`jobs` 里那一项由 `finish` 收尾时删。
     */
    fun release(sessionId: String) {
        synchronized(jobs) {
            jobs.remove(sessionId)
            mark(sessionId, false)
        }
    }

    /**
     * 非正常结束之后，把队列里那几条**落成用户消息，但不发请求**（D541）。
     *
     * 用户 2026-12-10 定：「如果对话因为错误或者因为什么而终止，这个时候队列里面的消息
     * 也是全部发出去，但是这个时候不触发请求，跟那个（仅保存为用户消息）一样」。
     *
     * 合并成一条存：它们是"一轮里连发的几句"，分成几条消息会让下一轮的
     * 上下文看起来像"用户连说了三句话"，而它们本来是一次改主意。
     */
    private suspend fun drainQueueAsDrafts(
        context: Context,
        databasePath: String,
        sessionId: String,
    ) {
        val queued = SendQueue.takeAll(sessionId)
        if (queued.isEmpty()) return
        val merged = Watch.mergeQueued(queued.map { it.text })
        ChatRepository.append(databasePath, sessionId, "user", merged).fold(
            onSuccess = {
                NLog.i("Turn", "队列里 ${queued.size} 条已存为用户消息（没发请求）")
            },
            onFailure = { failure ->
                // 存不进去就原样还回队列：那些字是用户打的，不能丢。
                SendQueue.restore(sessionId, queued)
                NLog.w("Turn", "队列那几条存不进去：${failure.message}")
            },
        )
    }

    private fun remember(event: TurnEvent) {
        synchronized(recent) { recent[event.sessionId] = event }
    }

    private fun finish(sessionId: String, owner: Any) {
        synchronized(jobs) {
            // 只摘**自己**那一项（D624）：接力时 `AfterTurn` 已经挂上了新的一轮，
            // 旧的那一轮收尾不能把新的那个从在跑集合里删掉。
            if (jobs[sessionId]?.token !== owner) return
            jobs.remove(sessionId)
            mark(sessionId, false)
        }
    }

    private fun mark(sessionId: String, on: Boolean) {
        GeneratingTracker.mark(sessionId, on)
        running.value = if (on) running.value + sessionId else running.value - sessionId
    }

    private inline fun withRunCatchingFalse(block: () -> Boolean): Boolean =
        runCatching { block() }.getOrDefault(false)
}
