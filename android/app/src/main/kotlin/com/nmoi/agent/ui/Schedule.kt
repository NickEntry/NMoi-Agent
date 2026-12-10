package com.nmoi.agent.ui

/**
 * 定时任务（D545）：到点让模型自己发一句话。
 *
 * # 它和托管的区别
 *
 * 托管（D541）是"一轮跑完之后接着发"，链挂在**正在跑**的那一轮上。
 * 定时任务是"没有人跑的时候，到点叫起来发一句"，它自己造那一轮。
 *
 * 两者都会烧钱，但风险形状不同：
 *
 * - 托管的风险是**停不下来**（所以有"没推进就暂停"那道闸）；
 * - 定时任务的风险是**不知道它开了**——手机放兜里，它每小时发一次。
 *
 * 所以这一层的判据全部围绕"该不该发"，而且每一条都能用单测钉住。
 *
 * # 三种 target
 *
 * ```text
 * new            每次都开一条新会话（标题带时间）。适合"每天早上一份简报"
 * latest         发给最近一条会话；**一条都没有就跳过**，不替用户建
 * latest_or_new  发给最近一条；没有就开一条新的
 * ```
 *
 * 为什么 `latest` 不自动退化成 `new`：那两种用法差别很大。"继续上次那条"
 * 一旦悄悄变成"开一条新的"，用户第二天打开会看到一串孤立的会话，而且
 * 每一条都只有半截上下文——比不发更糟。要那个行为就选 `latest_or_new`。
 */
internal object Schedule {

    enum class Target(val wire: String, val label: String) {
        New("new", "每次新开一条"),
        Latest("latest", "只发给最近一条"),
        LatestOrNew("latest_or_new", "最近一条，没有就新开"),
        ;

        companion object {
            fun parse(wire: String): Target? = entries.firstOrNull { it.wire == wire }
        }
    }

    /**
     * 一条定时任务。
     *
     * `id` 只在这台设备上有意义（用来改、用来删、用来对账）。
     * 时间用"分钟"存，不用 cron：这个界面上只做得了"每 N 小时"与"每天几点"两种，
     * 而 cron 一旦开放出去，用户能写出来的东西这个调度器都跑不了。
     */
    data class Job(
        val id: String,
        /** 发给谁看：界面上那一行要认得出是哪一条。 */
        val label: String,
        /** 每次发出去的那句话。 */
        val prompt: String,
        val target: Target,
        /** 助手 id。空串 = 用当前助手（每次发的时候现读）。 */
        val assistantId: String,
        /**
         * 间隔（分钟）。`0` = 按 [atMinuteOfDay] 每天一次。
         *
         * 下限是 [MIN_INTERVAL_MINUTES]：比它更短的话，用户以为"每小时"，
         * 实际因为系统省电策略变成"每几小时"，落差太大。
         */
        val intervalMinutes: Int,
        /** 每天几点（0–1439）。只在 [intervalMinutes] == 0 时有意义。 */
        val atMinuteOfDay: Int,
        /** 开没开。关着的不调度，但配置留着。 */
        val enabled: Boolean,
        /** 下一次该跑的时刻（毫秒）。`0` = 还没算过，开了之后现算。 */
        val nextAt: Long = 0,
        /** 上一次真的跑了的时刻。`0` = 从没跑过。 */
        val lastAt: Long = 0,
        /** 上一次的结果，一句话。空 = 从没跑过。 */
        val lastResult: String = "",
        /** 连续失败几次。成功一次就清零。 */
        val failures: Int = 0,
    ) {
        /** 界面上那一行右边写什么：下一次什么时候。 */
        fun nextLabel(): String = if (!enabled) "已关" else clock(nextAt)

        /** 这一条现在能不能跑。`null` = 能。 */
        fun blockedReason(now: Long): String? {
            if (!enabled) return "已关"
            if (prompt.isBlank()) return "还没写要发什么"
            if (intervalMinutes != 0 && intervalMinutes < MIN_INTERVAL_MINUTES) {
                return "间隔太短（最少 $MIN_INTERVAL_MINUTES 分钟）"
            }
            if (intervalMinutes == 0 && atMinuteOfDay !in 0 until MINUTES_PER_DAY) {
                return "时刻不对（0–1439）"
            }
            if (nextAt > now) return "还没到点"
            return null
        }
    }

    const val MINUTES_PER_DAY = 24 * 60

    /**
     * 间隔下限（分钟）。
     *
     * 15 是 Android 自己给后台任务划的那条线（WorkManager 的最小周期也是 15）。
     * 比它更短的话，在省电模式下系统本来就不会按时叫醒，界面上的"每 10 分钟"
     * 就成了一句谎话。
     */
    const val MIN_INTERVAL_MINUTES = 15

    /** 连续失败几次之后自动关掉。`0` = 不自动关。 */
    const val FAILURE_LIMIT = 5

    /**
     * 算下一次该跑的时刻。
     *
     * 两种模式各一条：
     *
     * - 间隔制：`from + interval`，但**不早于** `now + 1 分钟`——
     *   手机睡了两小时再醒来，`from + interval` 已经是很久以前，照它算会立刻再跑一次，
     *   连着补跑好几次。用户要的是"每小时一次"，不是"醒来之后补三次"。
     * - 每日制：下一个"那一天的 HH:mm"。**当天那个时刻还没到就是今天**，
     *   过了就是明天——不能简单加 24 小时，夏令时与手动改时区都会错一小时。
     *
     * `now` 显式传进来而不是在里面读时钟：这个函数是本文件里唯一算时间的地方，
     * 读一次系统时钟就变成不可测的了（而"算错一次"的代价是它半夜乱发）。
     *
     * @param from 这一次该跑的基准（通常是"刚跑完的那一刻"，或者"刚打开的那一刻"）
     * @param now 现在的时刻
     */
    fun nextRun(
        job: Job,
        from: Long,
        now: Long,
        zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): Long {
        if (job.intervalMinutes > 0) {
            val step = job.intervalMinutes.toLong() * 60_000L
            val base = if (from > 0) from else now
            // 已经错过的那些**不补**：只返回一个点，不是一串。
            //
            // 下界是 `now` 而不是 `now + 1 分钟`：下界是"现在"时，判据 `nextAt > now`
            // 在到点那一刻正好成立（不挡），下一拍照常发一次；再往后 `from` 变成现在，
            // 下一个点自然推到 `now + interval`。加一分钟反而会把"到点"推成"一分钟后再到点"，
            // 每一拍都差那一下。
            return maxOf(base + step, now)
        }
        return nextDaily(if (from > 0) from else now, job.atMinuteOfDay, zone)
    }

    /**
     * 下一个"那一天的 HH:mm"，按给定时区算。
     *
     * `from` 是基准时刻：今天那个点还没到就返回今天，到了或过了返回明天。
     */
    fun nextDaily(
        from: Long,
        minuteOfDay: Int,
        zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): Long {
        val safe = minuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val calendar = java.util.Calendar.getInstance(zone).apply {
            timeInMillis = from
            set(java.util.Calendar.HOUR_OF_DAY, safe / 60)
            set(java.util.Calendar.MINUTE, safe % 60)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        // 今天那个点已经过了（或者正好是现在）→ 明天。**加一天用 Calendar 加**，
        // 不是加 86400000：夏令时那天是 23 或 25 小时。
        if (calendar.timeInMillis <= from) {
            calendar.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }

    /**
     * 这一拍要不要真的发。`null` = 发。
     *
     * 四条闸，缺一不可（与托管那四条是同一个思路：宁可少发一次，不可多发一次）：
     *
     * ```text
     * ① 这一条自己能不能跑（开没开、写没写、时刻对不对）
     * ② 目标会话**正在托管** → 跳过。托管已经在自动发了，再插一条就是两条并行
     * ③ 目标会话**正在跑** → 跳过。这一轮还没完，插进去会撞同一个上下文
     * ④ 那个会话的发送队列非空 → 跳过。用户排的话优先
     * ```
     *
     * ②③④ 都只是"这一次跳过"，**不暂停、不失败**——下一拍照常判。
     * 这跟托管不一样：托管跳过等于白开，定时任务跳过只是晚一次。
     */
    fun skipReason(
        job: Job,
        now: Long,
        targetSession: String?,
        watchRunning: Boolean,
        turnRunning: Boolean,
        queued: Int,
    ): String? {
        job.blockedReason(now)?.let { return it }
        if (job.target == Target.Latest && targetSession == null) {
            return "没有可发的会话（这一条只发给最近一条）"
        }
        if (watchRunning) return "目标会话正在托管，让给它"
        if (turnRunning) return "目标会话正在跑，等它收尾"
        if (queued > 0) return "那个会话的队列还有 $queued 条，用户的话优先"
        return null
    }

    /** `HH:mm`。给界面与日志用；时区取本地。 */
    fun clock(at: Long): String {
        if (at <= 0) return "—"
        val calendar = java.util.Calendar.getInstance().apply { timeInMillis = at }
        val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val minute = calendar.get(java.util.Calendar.MINUTE).toString().padStart(2, '0')
        return "$hour:$minute"
    }

    /** 间隔写成给人看的一句。 */
    fun intervalLabel(minutes: Int): String = when {
        minutes <= 0 -> "每天一次"
        minutes % 60 == 0 -> "每 ${minutes / 60} 小时"
        else -> "每 $minutes 分钟"
    }

    /**
     * `HH:mm` → 0–1439。认不出返回 `null`。
     *
     * **不兜底**：写成 `8` 却发在 8 分是很坏的事——用户看不出哪里错了，
     * 只会觉得"它不按我说的来"。宁可让那一格标红、保存按钮灰着。
     *
     * 中文冒号也认：输入法打出来的是全角，用户不该为这个再改一遍。
     */
    fun parseClock(text: String): Int? {
        val parts = text.trim().split(":", "：")
        if (parts.size != 2) return null
        val hour = parts[0].trim().toIntOrNull() ?: return null
        val minute = parts[1].trim().toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    /** 每天几点写成 `HH:mm`（输入是 0–1439）。 */
    fun minuteLabel(minuteOfDay: Int): String {
        val safe = minuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        return "${(safe / 60).toString().padStart(2, '0')}:${(safe % 60).toString().padStart(2, '0')}"
    }
}
