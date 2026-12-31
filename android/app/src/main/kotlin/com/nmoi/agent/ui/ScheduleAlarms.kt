package com.nmoi.agent.ui

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 闹钟（D545）：把"下一次该跑"交给系统的 `AlarmManager`。
 *
 * # 为什么不用 WorkManager
 *
 * 它会连带 Room、Startup、`androidx.lifecycle`——这个包每一字节都在意，而这一件事
 * 只需要"到点叫醒我"。`AlarmManager` 是系统自带的，一行依赖都不加。
 *
 * 代价要说清：`AlarmManager` **不保证准时**。省电模式（Doze）里系统会把闹钟
 * 推后到下一个维护窗口，可能晚几十分钟。这一点写在界面上（那一页底部有一句），
 * 不藏在代码里——用户以为"8:00 一定发"，实际 8:40 才发，那是两件事。
 *
 * # 为什么用 `setExactAndAllowWhileIdle` 又不用
 *
 * - `setExactAndAllowWhileIdle` 在 Doze 里也能叫醒，但**每个应用有次数上限**
 *   （每 9 分钟最多一次）。定时任务最短 15 分钟，正好在额度内。
 * - 不用 `setAlarmClock`：那是闹钟应用的东西，会亮屏、会响铃。这个功能不该那样。
 * - 12 以下没有 `setExactAndAllowWhileIdle` 的严格语义差异，照同一个 API 调即可
 *   （26 起就有，本项目 minSdk 26）。
 *
 * # 为什么一个闹钟管所有任务
 *
 * 每条任务各挂一个闹钟的话，十几条任务就是十几个 `PendingIntent`，
 * 而且"哪一条先到"要靠系统排序。这里只挂**最早的那一个**：响的时候把所有
 * 到点的都跑一遍，然后重新挂。少一次"某条任务的时间算错了但没人发现"。
 */
internal object ScheduleAlarms {

    /** 一个闹钟管所有任务。`requestCode` 固定，重挂会覆盖旧的。 */
    private const val REQUEST = 5450

    /**
     * 按当前存储重挂。**任何改动之后都要调一次**（开、关、改、删、跑完）。
     *
     * 幂等：先取消再挂，连着调几次没有副作用。
     */
    fun resync(context: Context, now: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        val manager = app.getSystemService(AlarmManager::class.java) ?: return
        val pending = intentOf(app)
        // 先撤掉旧的：不撤的话"关掉最后一条任务"之后那个闹钟还会响一次。
        runCatching { manager.cancel(pending) }

        val next = ScheduleStore.load(app)
            .filter { it.enabled }
            .mapNotNull { job -> job.nextAt.takeIf { it > 0 }?.let { it to job } }
            .minByOrNull { it.first }
            ?: return

        val at = next.first
        // 已经过期的（比如刚开机、闹钟丢了）：设成"一秒之后"，让它马上补一次。
        // **不补一串**：`Schedule.nextRun` 只给一个点，跑完重新算。
        val trigger = maxOf(at, now + 1_000L)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pending)
            } else {
                manager.setExact(AlarmManager.RTC_WAKEUP, trigger, pending)
            }
            NLog.i("Schedule", "下一个闹钟在 ${Schedule.clock(trigger)}（${(trigger - now) / 60_000} 分钟后）")
        }.onFailure { failure ->
            // 没有精确闹钟权限（Android 12+ 的 SCHEDULE_EXACT_ALARM）时会抛。
            // 退回不精确的那一种：会晚，但不会不发。
            NLog.w("Schedule", "精确闹钟挂不上（${failure.message}），退回不精确的")
            runCatching { manager.set(AlarmManager.RTC_WAKEUP, trigger, pending) }
        }
    }

    /** 取消全部（用户把最后一条任务删掉时）。 */
    fun cancel(context: Context) {
        val manager = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(intentOf(context.applicationContext)) }
    }

    /**
     * 下一次响是什么时候（给界面显示"下一次 HH:mm"）。
     *
     * 不查 `AlarmManager`（它不提供"读回已挂的闹钟"这种查询），
     * 直接按存储里那几条算：这与挂上去的是同一个来源，两处不会对不上。
     */
    fun nextAt(context: Context): Long =
        ScheduleStore.load(context)
            .filter { it.enabled }
            .map { it.nextAt }
            .filter { it > 0 }
            .minOrNull() ?: 0

    private fun intentOf(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST,
        Intent(context, ScheduleReceiver::class.java).setAction(ScheduleReceiver.ACTION_TICK),
        // IMMUTABLE 是必须的（Android 12+ 不给可变性就得声明）；
        // UPDATE_CURRENT 让重挂时拿到的是同一个 intent。
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 距离下一次还有多久，给人看的一句。 */
    fun nextLabel(context: Context): String {
        val at = nextAt(context)
        if (at <= 0) return "没有排着的任务"
        val delta = at - System.currentTimeMillis()
        if (delta <= 0) return "下一次：马上"
        val minutes = delta / 60_000L
        return when {
            minutes < 60 -> "下一次：${Schedule.clock(at)}（${minutes} 分钟后）"
            minutes < 24 * 60 -> "下一次：${Schedule.clock(at)}（${minutes / 60} 小时后）"
            else -> "下一次：${Schedule.clock(at)}"
        }
    }

    /** 开机之后重挂（`AlarmManager` 的闹钟不过重启）。 */
    fun afterBoot(context: Context) {
        // 睡过一段时间的任务不该被"补一串"：把每条的 nextAt 推到"从现在往后"。
        // 走存储的串行入口（B3）：这一刻界面或闹钟可能正在写同一份。
        val now = System.currentTimeMillis()
        val jobs = ScheduleStore.retimeAll(context) { job ->
            if (!job.enabled) return@retimeAll job
            val stale = job.nextAt <= 0 || job.nextAt < now - 60 * 60_000L
            if (stale) job.copy(nextAt = Schedule.nextRun(job, from = 0, now = now)) else job
        }
        resync(context, now)
        NLog.i("Schedule", "开机重挂：${jobs.count { it.enabled }} 条任务")
    }

    /** 进程起来时调一次（`MainActivity` 或 Application）。 */
    fun ensureScheduled(context: Context) {
        // 只读一次盘，别在这里判"该不该"——判据在 `Schedule` 里。
        if (ScheduleStore.load(context).none { it.enabled }) {
            cancel(context)
            return
        }
        resync(context)
    }
}
