package com.nmoi.agent.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 闹钟响了（D545）：把到点的那几条跑一遍，然后把下一个闹钟挂上。
 *
 * # 为什么要 `goAsync()`
 *
 * `onReceive` 一返回，系统就认为这次广播处理完了，进程随时可以被收掉。
 * 而这里要做的事（读库、建会话、发请求）要好几百毫秒到几十秒。
 * `goAsync()` 拿一段前台时间（最长 10 秒），期间进程不会被当成空闲收掉——
 * 但**10 秒之后照样会被收**，所以真正的发送走 `TurnRunner`（进程级协程），
 * 这里只负责"把它踢起来"就结束。
 *
 * # 为什么这里不 `await` 结果
 *
 * 发一轮要几十秒，等它等于把这个广播拖死。`ScheduleRunner.run` 只做到
 * "`TurnRunner.start` 返回 true"就写结果，之后的正文由 `TurnRunner` 自己的
 * 协程跑完——那条路本来就设计成"离开页面也能跑完"（见 `TurnRunner` 的注释）。
 */
internal class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TICK) return
        val app = context.applicationContext
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                tick(app, System.currentTimeMillis())
            } catch (failure: Throwable) {
                // 广播里抛出去没人接，只会让这一拍静默消失。记一条，下一拍照常。
                NLog.w("Schedule", "这一拍出错：${failure.message}")
            } finally {
                // 不管这一拍成没成，都要把下一个闹钟挂上——否则整条链就断了。
                runCatching { ScheduleAlarms.resync(app) }
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TICK = "com.nmoi.agent.SCHEDULE_TICK"

        /**
         * 跑一遍所有到点的任务。
         *
         * **一条一条串行**，不并发：两条任务可能指着同一个会话，
         * 同时发会撞上"这个会话已经在跑"。串行的话第二条会走"正在跑 → 跳过"那道闸，
         * 结果落在那一行上，用户看得见。
         *
         * 抽成 `suspend` 的 companion 函数是为了能在别处直接调（比如界面上的"现在就跑一次"），
         * 不必再伪造一个 Intent。
         */
        suspend fun tick(context: Context, now: Long): Int {
            val jobs = ScheduleStore.load(context)
            val due = jobs.filter { it.enabled && it.nextAt > 0 && it.nextAt <= now }
            if (due.isEmpty()) {
                NLog.i("Schedule", "这一拍没有到点的任务")
                return 0
            }
            var fired = 0
            for (job in due) {
                // 每条都重新读一次存储：上一条跑完会改盘上的东西（下一次时间、失败计数），
                // 用开头那一份快照写回去会把上一条的结果盖掉。
                val current = ScheduleStore.load(context).firstOrNull { it.id == job.id } ?: continue
                if (!current.enabled || current.nextAt > now) continue
                val result = ScheduleRunner.run(context, current, now)
                if (result is ScheduleRunner.Result.Sent) fired += 1
                NLog.i(
                    "Schedule",
                    "「${current.label}」" + when (result) {
                        is ScheduleRunner.Result.Sent -> "已发（${result.title}）"
                        is ScheduleRunner.Result.Skipped -> "跳过：${result.why}"
                        is ScheduleRunner.Result.Failed -> "失败：${result.why}"
                    },
                )
            }
            return fired
        }
    }
}
