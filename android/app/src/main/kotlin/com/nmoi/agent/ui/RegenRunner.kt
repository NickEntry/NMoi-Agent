package com.nmoi.agent.ui

import android.content.Context
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 进程级的「重试 / 续话」（D651）。
 *
 * 为什么不能再用 `ChatScreen` 的 `rememberCoroutineScope()`：旋转销毁 Activity → 页面 scope
 * 取消 → `finally` 把 `GeneratingTracker` 标成 false、`busy` 归零；而原生 `turn_regen`
 * 的阻塞 JNI 还在跑、还会把结果写进库。回到那个会话时对账读到"没在跑"，
 * 用户看到的就是「老会话自动停止了」。
 *
 * 与 [TurnRunner] 同一个形状：job 归这里，页面只订阅事件；结束后结果留在 `recent`，
 * 页面回来时补领一次（旋转 / 去设置转一圈都不丢）。
 */
internal object RegenRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Running(val job: Job, val token: Any)

    private val jobs = mutableMapOf<String, Running>()

    /** 正在跑的一次重试/续话：旋转后新页面靠它把 `regenTarget` / `liveState` 立回来。 */
    data class Active(
        val sessionId: String,
        val target: String?,
        val inPlace: Boolean,
        val append: Boolean,
        val before: String,
    )

    sealed interface Event {
        val sessionId: String

        data class Started(
            override val sessionId: String,
            val target: String?,
            val inPlace: Boolean,
            val append: Boolean,
            val before: String,
        ) : Event

        data class Done(
            override val sessionId: String,
            val append: Boolean,
            val target: String?,
            val cancelled: Boolean,
            val anchor: String?,
            /** 成功时给提示行的那一句（`outcome.describe()`）。 */
            val describe: String,
            val assistantLength: Int,
            /** 失败原因；`null` = 成功（含被用户停止）。 */
            val failure: String?,
            /** 失败时的残文（进程级轮询攒下来的，页面不在时也有）。 */
            val partial: String,
            val partialReasoning: String,
        ) : Event
    }

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32)
    val events: SharedFlow<Event> = _events

    private val recent = mutableMapOf<String, Event>()
    private val active = mutableMapOf<String, Active>()

    fun isRunning(sessionId: String): Boolean = synchronized(jobs) { jobs.containsKey(sessionId) }

    fun activeFor(sessionId: String): Active? = synchronized(active) { active[sessionId] }

    fun takeRecent(sessionId: String): Event? = synchronized(recent) { recent.remove(sessionId) }

    /**
     * 开一次重试 / 续话。同一会话已经在跑（重试或普通发送）就返回 false。
     *
     * `context` 立刻换成 `applicationContext`：这一轮活得比 Activity 长。
     */
    fun start(
        context: Context,
        databasePath: String,
        sessionId: String,
        upTo: String,
        target: String?,
        append: Boolean,
        regenScope: String?,
        before: String,
        stream: Boolean,
    ): Boolean {
        val appContext = context.applicationContext
        val info = Active(
            sessionId = sessionId,
            target = target,
            inPlace = regenScope == AppSettings.REGEN_OLD_IN_PLACE,
            append = append,
            before = before,
        )
        synchronized(jobs) {
            if (jobs.containsKey(sessionId)) return false
            if (TurnRunner.isRunning(sessionId)) return false
            val token = Any()
            synchronized(active) { active[sessionId] = info }
            GeneratingTracker.mark(sessionId, true)
            val job = scope.launch {
                run(
                    context = appContext,
                    databasePath = databasePath,
                    sessionId = sessionId,
                    upTo = upTo,
                    target = target,
                    append = append,
                    regenScope = regenScope,
                    info = info,
                    stream = stream,
                    owner = token,
                )
            }
            jobs[sessionId] = Running(job, token)
        }
        return true
    }

    private suspend fun run(
        context: Context,
        databasePath: String,
        sessionId: String,
        upTo: String,
        target: String?,
        append: Boolean,
        regenScope: String?,
        info: Active,
        stream: Boolean,
        owner: Any,
    ) {
        _events.emit(Event.Started(sessionId, target, info.inPlace, append, info.before))
        val live = AtomicReference(
            LiveReply(
                round = 0,
                running = true,
                text = info.before,
                prefix = info.before,
                regen = true,
                append = append,
            ),
        )
        // 残文自己攒一份：失败时页面可能已经不在（旋转 / 去了别的页），
        // 而 `turn_busy` 在收尾那一刻就清空了，事后读不回来。
        val poller = scope.launch {
            var poll = LivePoll()
            while (isActive) {
                delay(250)
                val envelope = runCatching { NmoiFfi.turnBusySince(sessionId, 0) }
                    .getOrNull()
                    ?.getOrNull()
                    ?: continue
                val snapshot = BusySnapshot(
                    running = envelope.optBoolean("running", false),
                    round = envelope.optInt("round", 0),
                    textLen = envelope.optInt("text_len", 0),
                    reasoningLen = envelope.optInt("reasoning_len", 0),
                    text = envelope.optString("text", ""),
                    reasoning = envelope.optString("reasoning", ""),
                )
                when (val step = advanceLive(live.get(), poll, snapshot)) {
                    is LiveStep.Update -> {
                        live.set(step.reply)
                        poll = step.poll
                    }

                    is LiveStep.Stop -> {
                        live.set(step.reply)
                        break
                    }
                }
            }
        }
        val allowNewVersion = AppSettings.allowNewVersion(context)
        val result = runCatching {
            TurnRepository.regen(
                context = context,
                databasePath = databasePath,
                sessionId = sessionId,
                upTo = upTo,
                target = target,
                // **永远先留着两版**（D273）：停止时要问「留哪一版」。
                allowNewVersion = true,
                append = append,
                regenScope = regenScope,
                stream = stream,
            )
        }.getOrElse { Result.failure(it) }
        poller.cancel()
        val partial = live.get().text
        val partialReasoning = live.get().reasoning
        val outcome = result.getOrNull()
        if (outcome != null) {
            val anchor = outcome.anchor ?: target
            // 成功 + 设置是「覆盖」：把上一版删掉（D273 把覆盖从 core 挪到这儿）。
            // 在进程级这里做，页面不在时也照样收尾干净。
            if (!outcome.cancelled && !allowNewVersion && anchor != null) {
                val versions = ChatRepository.versions(databasePath, anchor).getOrNull()
                val previous = ((versions?.active ?: 1) - 1).toLong()
                if (previous >= 1L) {
                    ChatRepository.deleteVersion(databasePath, anchor, previous)
                }
            }
            val event = Event.Done(
                sessionId = sessionId,
                append = append,
                target = target,
                cancelled = outcome.cancelled,
                anchor = anchor,
                describe = outcome.describe(),
                assistantLength = outcome.assistant?.length ?: 0,
                failure = null,
                partial = "",
                partialReasoning = "",
            )
            remember(event)
            _events.emit(event)
            finish(sessionId, owner)
            return
        }
        val event = Event.Done(
            sessionId = sessionId,
            append = append,
            target = target,
            cancelled = false,
            anchor = null,
            describe = "",
            assistantLength = 0,
            failure = result.exceptionOrNull()?.message ?: "原因不明",
            partial = partial,
            partialReasoning = partialReasoning,
        )
        remember(event)
        _events.emit(event)
        finish(sessionId, owner)
    }

    private fun remember(event: Event) {
        synchronized(recent) { recent[event.sessionId] = event }
    }

    private fun finish(sessionId: String, owner: Any) {
        synchronized(jobs) {
            if (jobs[sessionId]?.token !== owner) return
            jobs.remove(sessionId)
            synchronized(active) { active.remove(sessionId) }
            GeneratingTracker.mark(sessionId, false)
        }
    }
}
