package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 定时任务的存储（D545）：`SharedPreferences` 里一份 JSON 数组。
 *
 * # 为什么是 prefs 不是库里的 `settings` 表
 *
 * 与 `AppSettings` 同一条理由：这是"装在这台手机上的偏好"。
 * 定时任务绑的是**这台设备的闹钟与省电策略**——把一份每小时发消息的配置
 * 跟着库导出到另一台手机上，那边一恢复就开始发，用户完全没预期过这件事。
 *
 * 代价要说清：**换设备要重配**。这一条写在界面上（那一页底部有一句）。
 *
 * # 为什么整份读写
 *
 * 条数是个位到十几个，没有"只改一条"的必要；而分字段存会让
 * "改了一半崩掉"留下一条半截的任务。整份 JSON 一次 `apply()`，
 * 要么全有要么全无。
 */
internal object ScheduleStore {
    private const val FILE = "nmoi_schedules"
    private const val KEY_JOBS = "jobs"

    /**
     * 所有写入都从这一把锁里过（B3）：界面的开关、跑完的回执、启动时重排
     * 都会"读整份 → 改 → 写整份"，不串起来就会互相盖掉。
     */
    private val lock = Any()

    fun load(context: Context): List<Schedule.Job> {
        val raw = prefs(context).getString(KEY_JOBS, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching { parse(JSONArray(raw)) }.getOrElse { failure ->
            // 读坏了给空表——**这是有意的**（类型 7）。代价：界面上会显示"还没有定时任务"，
            // 而真实情况是"这一份坏了"。为什么可以这样：这一份是本地偏好，
            // 用户重配一次的成本是一分钟；而把它显示成"读失败"会让一整页看起来是坏的，
            // 连"新建一条"都不敢点。
            NLog.w("Schedule", "定时任务读不出来：${failure.message}")
            emptyList()
        }
    }

    /** 整份写回。**先读再改再写**由调用方负责（见 [save] 的注释）。 */
    fun save(context: Context, jobs: List<Schedule.Job>): Boolean {
        val array = JSONArray()
        for (job in jobs) array.put(encode(job))
        return prefs(context).edit().putString(KEY_JOBS, array.toString()).commit()
    }

    /**
     * 改一条（同 id 就替换，没有就加到末尾），返回改完的整份。
     *
     * 为什么不让调用方自己拼：三个调用点（开关、跑完记结果、界面保存）都要
     * "读整份再写整份"，各写一遍就会出现"某一处忘了读、直接写自己手上那份"——
     * 那一下会把别处刚改的东西盖掉。
     */
    fun upsert(context: Context, job: Schedule.Job): List<Schedule.Job> =
        mutate(context) { jobs ->
            val index = jobs.indexOfFirst { it.id == job.id }
            if (index >= 0) {
                jobs.toMutableList().also { it[index] = job }
            } else {
                jobs + job
            }
        } ?: load(context)

    /** 同 [upsert]，但要告诉调用方**写进去了没有**——失败不能显示「已保存」。 */
    fun upsertChecked(context: Context, job: Schedule.Job): Boolean =
        mutate(context) { jobs ->
            val index = jobs.indexOfFirst { it.id == job.id }
            if (index >= 0) {
                jobs.toMutableList().also { it[index] = job }
            } else {
                jobs + job
            }
        } != null

    /**
     * 运行回执（B3）：只改**还在、还开着、下一次时间仍是领取时那一版**的任务。
     *
     * 任务跑完的时候用户可能已经把它删了、关了、或者改了周期——用旧对象 upsert
     * 会把它写回来。这里三条都不成立时什么都不写，返回 `false`。
     */
    fun recordRun(
        context: Context,
        job: Schedule.Job,
        claimedNextAt: Long,
        change: (Schedule.Job) -> Schedule.Job,
    ): Boolean {
        var wrote = false
        mutate(context) { jobs ->
            val index = jobs.indexOfFirst { it.id == job.id }
            if (index < 0) return@mutate jobs
            val current = jobs[index]
            if (!current.enabled || current.nextAt != claimedNextAt) return@mutate jobs
            wrote = true
            jobs.toMutableList().also { it[index] = change(current) }
        }
        return wrote
    }

    fun remove(context: Context, id: String): List<Schedule.Job> =
        mutate(context) { jobs -> jobs.filterNot { it.id == id } } ?: load(context)

    fun removeChecked(context: Context, id: String): Boolean =
        mutate(context) { jobs -> jobs.filterNot { it.id == id } } != null

    /** 整份重排（开机重挂）：同样走那把锁，返回写进去的那一份。 */
    fun retimeAll(
        context: Context,
        change: (Schedule.Job) -> Schedule.Job,
    ): List<Schedule.Job> = mutate(context) { jobs -> jobs.map(change) } ?: load(context)

    /**
     * 真正的读改写：锁里读最新一份、改、写；写失败时返回 `null`（调用方不该说"已保存"）。
     *
     * 单进程互斥解决不了跨进程（`ScheduleReceiver` 在同一个进程里，但闹钟可能把
     * 另一个进程叫起来），所以回执那条路另外还按 `nextAt` 核对了一遍。
     */
    private fun mutate(
        context: Context,
        change: (List<Schedule.Job>) -> List<Schedule.Job>,
    ): List<Schedule.Job>? = synchronized(lock) {
        val after = change(load(context))
        if (save(context, after)) after else null
    }

    /** 新建一条（`enabled = false`，让用户先看清再开）。 */
    fun add(context: Context, job: Schedule.Job): List<Schedule.Job> = upsert(context, job)

    // ---- 编码 ----

    private fun encode(job: Schedule.Job): JSONObject = JSONObject()
        .put("id", job.id)
        .put("label", job.label)
        .put("prompt", job.prompt)
        .put("target", job.target.wire)
        .put("assistant", job.assistantId)
        .put("interval", job.intervalMinutes)
        .put("at", job.atMinuteOfDay)
        .put("enabled", job.enabled)
        .put("next_at", job.nextAt)
        .put("last_at", job.lastAt)
        .put("last_result", job.lastResult)
        .put("failures", job.failures)

    /**
     * 解一条。缺字段用默认值，**认不出的 target 整条跳过**——
     * 退回 `LatestOrNew` 的话，一条本意是"只发给最近一条"的任务会开始自己建会话，
     * 而那种错用户很久之后才会发现（列表里多了一串）。
     *
     * `internal` 而不是 private：单测要用它钉住上面那条。
     */
    internal fun parse(array: JSONArray): List<Schedule.Job> {
        val out = mutableListOf<Schedule.Job>()
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.optString("id", "").trim()
            if (id.isEmpty()) continue
            val target = Schedule.Target.parse(row.optString("target", "")) ?: continue
            out += Schedule.Job(
                id = id,
                label = row.optString("label", ""),
                prompt = row.optString("prompt", ""),
                target = target,
                assistantId = row.optString("assistant", ""),
                intervalMinutes = row.optInt("interval", 0),
                atMinuteOfDay = row.optInt("at", 8 * 60),
                enabled = row.optBoolean("enabled", false),
                nextAt = row.optLong("next_at", 0L),
                lastAt = row.optLong("last_at", 0L),
                lastResult = row.optString("last_result", ""),
                failures = row.optInt("failures", 0),
            )
        }
        return out
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
