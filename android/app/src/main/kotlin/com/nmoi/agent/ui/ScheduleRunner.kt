package com.nmoi.agent.ui

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 到点之后真的把那一轮发出去（D545）。
 *
 * # 为什么单独一层
 *
 * `Schedule` 是纯判据（能不能发、下一次什么时候），这一层是"真的发"——
 * 它碰库、碰网络、碰 `TurnRunner`，所以它**没有单测**，只有真机能验。
 * 分开放是为了让判据那一半能钉住；混在一起的话，测一个时间计算要先把库和网络都架起来。
 *
 * # 它跑在哪
 *
 * `ScheduleReceiver` 收到闹钟 → `goAsync()` 拿一段前台时间 → 调这里。
 * 不能直接在这里起协程就返回：广播一返回，进程随时会被收掉。
 *
 * # 失败怎么记
 *
 * 每一次结果都写回那一条（`lastAt` / `lastResult` / `failures`）。
 * 连续失败到 [Schedule.FAILURE_LIMIT] 次**自动关掉**，并把原因写在那一行上——
 * 一条每小时失败一次的任务如果一直开着，用户只会看到电池掉得快。
 */
internal object ScheduleRunner {

    /** 一次触发的结果。 */
    sealed interface Result {
        /** 发了。`session` 是落到哪条会话（新建的会是新 id）。 */
        data class Sent(val session: String, val title: String) : Result

        /** 跳过了，`why` 是给人看的一句。跳过**不算失败**。 */
        data class Skipped(val why: String) : Result

        /** 失败了。 */
        data class Failed(val why: String) : Result
    }

    private fun databasePath(context: Context) =
        File(context.filesDir, "nmoi.db").absolutePath

    /**
     * 跑一条。返回值同时写回存储（调用方不用再管）。
     *
     * 顺序不能换：**先判能不能发 → 再挑会话 → 最后发**。
     * 反过来的话，"挑会话"会把一条新会话建出来，然后才发现在托管里——
     * 界面上就多了一条空的、只有标题的会话。
     */
    suspend fun run(context: Context, job: Schedule.Job, now: Long = System.currentTimeMillis()): Result {
        val db = databasePath(context)

        // 目标会话：`latest` / `latest_or_new` 要先找"最近一条"。
        // 这里查的是**当前助手**的列表——定时任务用哪个助手发，就按那个助手的列表找，
        // 否则会出现"发给另一个助手最近那条会话"这种事。
        val assistantId = job.assistantId.ifBlank {
            AssistantRepository.current(db).getOrNull()?.id.orEmpty()
        }
        if (assistantId.isBlank()) {
            return record(context, job, now, Result.Failed("没有当前助手"))
        }
        val latest = if (job.target == Schedule.Target.New) {
            null
        } else {
            ConversationRepository.load(db, assistantId, limit = 1).rows.firstOrNull()
        }
        val targetSession = latest?.id?.takeIf { it.isNotBlank() }

        // 四道闸（判据在 `Schedule.skipReason`，这里只负责把当下的状态喂进去）。
        val running = targetSession?.let { TurnRunner.isRunning(it) } ?: false
        val queued = targetSession?.let { SendQueue.count(it) } ?: 0
        // 托管状态要读盘：`WatchRepo.load` 是一次 FFI。目标会话为 `null` 时没有可读的。
        val watchRunning = targetSession?.let { sid ->
            WatchRepo.load(db, sid)?.let { it.pausedWhy.isBlank() } ?: false
        } ?: false
        val skip = Schedule.skipReason(
            job = job,
            now = now,
            targetSession = targetSession,
            watchRunning = watchRunning,
            turnRunning = running,
            queued = queued,
        )
        if (skip != null) {
            // 跳过时**只推下一次**，不动 lastAt / failures——
            // 它没有被执行过，"上次跑"那一行不该变。
            val next = Schedule.nextRun(job, from = 0, now = now)
            ScheduleStore.recordRun(context, job, job.nextAt) {
                it.copy(nextAt = next, lastResult = "跳过：$skip")
            }
            return Result.Skipped(skip)
        }

        // 会话：`new` 每次都建；其余用找到的那条，找不到就建（只有 `latest_or_new` 会走到）。
        val session = targetSession ?: run {
            val title = titleOf(job, now)
            val created = ConversationRepository.create(db, title, assistantId)
            val id = created.getOrNull()
            if (id == null) {
                return record(
                    context,
                    job,
                    now,
                    Result.Failed("建会话失败：${created.exceptionOrNull()?.message ?: "原因不明"}"),
                )
            }
            id
        }

        // 真的发。走 `TurnRunner` 而不是直接 `TurnRepository.send`：
        // 这条路会发 `Started` / `Finished` 事件，聊天页开着的话能当场看到它在动；
        // 而且"同一会话不并发"那道闸是 `TurnRunner` 管的，绕过去就没人管了。
        val started = TurnRunner.start(
            context,
            db,
            session,
            job.prompt,
            // 定时任务发的那一句也是程序替用户说的（D546）：落 `source = watch`，
            // 界面上有左侧竖线。用户第二天翻回去要能看出哪句不是自己打的。
            programmatic = true,
        )
        if (!started) {
            return record(context, job, now, Result.Failed("那个会话刚被别的路径占住了，这次没发"))
        }
        val title = latest?.title?.takeIf { targetSession != null } ?: titleOf(job, now)
        return record(context, job, now, Result.Sent(session, title))
    }

    /** 新会话的标题：`定时 · 12-11 08:00`。带时间是因为用户第二天要看得出是哪一次。 */
    private fun titleOf(job: Schedule.Job, now: Long): String {
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
        val name = job.label.ifBlank { "定时任务" }
        return "$name · $stamp"
    }

    /**
     * 把结果写回那一条，并把下一次排上。
     *
     * 成功一次就把 `failures` 清零——否则"偶尔失败一次、下次成功"的任务
     * 攒够五次也会被自动关掉。
     */
    private fun record(
        context: Context,
        job: Schedule.Job,
        now: Long,
        result: Result,
    ): Result {
        val next = Schedule.nextRun(job, from = now, now = now)
        ScheduleStore.recordRun(context, job, job.nextAt) { current ->
            val failures = when (result) {
                is Result.Failed -> current.failures + 1
                else -> 0
            }
            val autoOff = result is Result.Failed &&
                Schedule.FAILURE_LIMIT > 0 &&
                failures >= Schedule.FAILURE_LIMIT
            val text = when (result) {
                is Result.Sent -> "已发给「${result.title}」"
                is Result.Skipped -> "跳过：${result.why}"
                is Result.Failed -> "失败：${result.why}"
            }
            current.copy(
                // 跳过的**不算跑过**：`lastAt` 只在真的发出去时更新。
                lastAt = if (result is Result.Sent) now else current.lastAt,
                lastResult = if (autoOff) "$text（连续 $failures 次失败，已自动关掉）" else text,
                failures = failures,
                nextAt = if (autoOff) 0 else next,
                enabled = if (autoOff) false else current.enabled,
            )
        }
        return result
    }
}
