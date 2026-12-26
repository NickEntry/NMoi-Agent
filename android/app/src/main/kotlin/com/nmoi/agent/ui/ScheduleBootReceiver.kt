package com.nmoi.agent.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机之后把闹钟重挂一次（D545）。
 *
 * `AlarmManager` 挂的闹钟**不过重启**：手机一关一开，所有 `PendingIntent` 都没了，
 * 而存储里那几条任务还写着"开着"。用户看到的就是"明明开着，但再也不发了"——
 * 而且他不会想到是重启导致的。
 *
 * # 为什么这里只做一件事
 *
 * 只重挂，**不补跑**。开机那一刻补跑一串"昨天该发的"，用户会莫名其妙收到五条消息。
 * 补不补由 `ScheduleAlarms.afterBoot` 定：它把过期的推到"从现在往后"，
 * 然后挂最早的那一个。
 *
 * # 为什么 `onReceive` 里可以直接干活
 *
 * 这里只读一次 prefs、挂一个闹钟，几十毫秒的事，不用 `goAsync`。
 * 真发消息那条路（`ScheduleReceiver`）才需要。
 */
internal class ScheduleBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        runCatching { ScheduleAlarms.afterBoot(app) }
            .onFailure { NLog.w("Schedule", "开机重挂失败：${it.message}") }
    }
}
