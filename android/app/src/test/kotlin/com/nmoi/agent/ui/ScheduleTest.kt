package com.nmoi.agent.ui

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 定时任务的判据（D545）。
 *
 * 这一层每一条都是"错了就半夜乱发消息、花用户的钱"，所以逐条钉：
 *
 * - 间隔制**不补跑**（睡醒之后只跑一次，不是补三次）；
 * - 每日制按本地时区算，跨天用 Calendar 加而不是加 24 小时；
 * - 四道闸（自己能不能跑 / 目标在托管 / 目标在跑 / 队列非空）各一条；
 * - `latest` 没有会话时**跳过**，不退化成新开。
 */
class ScheduleTest {

    private fun job(
        target: Schedule.Target = Schedule.Target.LatestOrNew,
        intervalMinutes: Int = 60,
        atMinuteOfDay: Int = 8 * 60,
        enabled: Boolean = true,
        prompt: String = "写一份简报",
        nextAt: Long = 0,
    ) = Schedule.Job(
        id = "s1",
        label = "每天简报",
        prompt = prompt,
        target = target,
        assistantId = "",
        intervalMinutes = intervalMinutes,
        atMinuteOfDay = atMinuteOfDay,
        enabled = enabled,
        nextAt = nextAt,
    )

    private fun utc(): TimeZone = TimeZone.getTimeZone("UTC")

    /** 2026-12-11 07:30:00 UTC。 */
    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(utc()).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis

    // ---- 间隔制 ----

    @Test
    fun interval_adds_one_step_from_the_last_run() {
        val now = at(2026, 12, 11, 7, 30)
        val from = now - 60 * 60_000L
        val next = Schedule.nextRun(job(intervalMinutes = 60), from = from, now = now, zone = utc())
        assertEquals(now, next)
    }

    @Test
    fun interval_from_a_fresh_run_pushes_a_full_step() {
        // 刚跑完（from == now）→ 下一次是一个完整间隔之后。
        val now = at(2026, 12, 11, 7, 30)
        val next = Schedule.nextRun(job(intervalMinutes = 60), from = now, now = now, zone = utc())
        assertEquals(now + 60 * 60_000L, next)
    }

    @Test
    fun interval_does_not_catch_up_after_the_phone_slept() {
        // 基准是三小时前，间隔一小时：正常算出来的点已经过了两次。
        // 用户要的是"每小时一次"，不是"醒来之后补三次"。
        val now = at(2026, 12, 11, 7, 30)
        val from = now - 3 * 60 * 60_000L
        val next = Schedule.nextRun(job(intervalMinutes = 60), from = from, now = now, zone = utc())
        // 只给一个点，而且就是现在这一拍——**不是**补跑三次，也不是推到一小时之后
        // （推过去等于"睡醒之后这一次也漏了"）。
        assertEquals(now, next)
    }

    @Test
    fun interval_never_schedules_in_the_past() {
        val now = at(2026, 12, 11, 7, 30)
        val next = Schedule.nextRun(job(intervalMinutes = 15), from = 0, now = now, zone = utc())
        assertTrue("必须不早于现在：$next", next >= now)
    }

    // ---- 每日制 ----

    @Test
    fun daily_before_the_time_lands_today() {
        val now = at(2026, 12, 11, 7, 30)
        val next = Schedule.nextRun(job(intervalMinutes = 0, atMinuteOfDay = 8 * 60), 0, now, utc())
        assertEquals(at(2026, 12, 11, 8, 0), next)
    }

    @Test
    fun daily_after_the_time_lands_tomorrow() {
        val now = at(2026, 12, 11, 9, 0)
        val next = Schedule.nextRun(job(intervalMinutes = 0, atMinuteOfDay = 8 * 60), 0, now, utc())
        assertEquals(at(2026, 12, 12, 8, 0), next)
    }

    @Test
    fun daily_exactly_at_the_time_moves_to_tomorrow() {
        // 正好等于那个点：今天这一次就是"刚跑完"，下一次是明天。
        // 写成 `>=` 的话它会永远停在今天，每拍都判"该跑了"。
        val now = at(2026, 12, 11, 8, 0)
        val next = Schedule.nextRun(job(intervalMinutes = 0, atMinuteOfDay = 8 * 60), 0, now, utc())
        assertEquals(at(2026, 12, 12, 8, 0), next)
    }

    @Test
    fun daily_crosses_month_end() {
        val now = at(2026, 12, 31, 23, 0)
        val next = Schedule.nextDaily(now, 22 * 60, utc())
        assertEquals(at(2027, 1, 1, 22, 0), next)
    }

    // ---- 闸 ----

    @Test
    fun disabled_job_says_why() {
        val now = at(2026, 12, 11, 9, 0)
        assertEquals("已关", job(enabled = false).blockedReason(now))
    }

    @Test
    fun blank_prompt_says_why() {
        val now = at(2026, 12, 11, 9, 0)
        assertEquals("还没写要发什么", job(prompt = "  ").blockedReason(now))
    }

    @Test
    fun interval_below_the_floor_says_why() {
        val now = at(2026, 12, 11, 9, 0)
        assertEquals(
            "间隔太短（最少 15 分钟）",
            job(intervalMinutes = 5).blockedReason(now),
        )
    }

    @Test
    fun latest_without_a_session_is_skipped_not_upgraded() {
        // `latest` 悄悄退化成"新开一条"会让用户第二天看到一串孤立会话。
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(target = Schedule.Target.Latest),
            now = now,
            targetSession = null,
            watchRunning = false,
            turnRunning = false,
            queued = 0,
        )
        assertNotNull(reason)
        assertTrue(reason!!.contains("没有可发的会话"))
    }

    @Test
    fun latest_or_new_without_a_session_is_fine() {
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(target = Schedule.Target.LatestOrNew),
            now = now,
            targetSession = null,
            watchRunning = false,
            turnRunning = false,
            queued = 0,
        )
        assertNull(reason)
    }

    @Test
    fun watch_wins() {
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(),
            now = now,
            targetSession = "cv1",
            watchRunning = true,
            turnRunning = false,
            queued = 0,
        )
        assertTrue(reason!!.contains("托管"))
    }

    @Test
    fun running_turn_wins() {
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(),
            now = now,
            targetSession = "cv1",
            watchRunning = false,
            turnRunning = true,
            queued = 0,
        )
        assertTrue(reason!!.contains("正在跑"))
    }

    @Test
    fun queued_user_messages_win() {
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(),
            now = now,
            targetSession = "cv1",
            watchRunning = false,
            turnRunning = false,
            queued = 2,
        )
        assertTrue(reason!!.contains("队列"))
    }

    @Test
    fun all_clear_means_fire() {
        val now = at(2026, 12, 11, 9, 0)
        val reason = Schedule.skipReason(
            job = job(),
            now = now,
            targetSession = "cv1",
            watchRunning = false,
            turnRunning = false,
            queued = 0,
        )
        assertNull(reason)
    }

    // ---- 文案 ----

    @Test
    fun interval_label_reads_naturally() {
        assertEquals("每天一次", Schedule.intervalLabel(0))
        assertEquals("每 1 小时", Schedule.intervalLabel(60))
        assertEquals("每 3 小时", Schedule.intervalLabel(180))
        assertEquals("每 45 分钟", Schedule.intervalLabel(45))
    }

    @Test
    fun minute_label_is_two_digits() {
        assertEquals("08:05", Schedule.minuteLabel(8 * 60 + 5))
        assertEquals("00:00", Schedule.minuteLabel(0))
        assertEquals("23:59", Schedule.minuteLabel(23 * 60 + 59))
    }

    // ---- 输入解析 ----

    @Test
    fun clock_parses_hh_mm() {
        assertEquals(8 * 60, Schedule.parseClock("08:00"))
        assertEquals(21 * 60 + 30, Schedule.parseClock("21:30"))
        assertEquals(0, Schedule.parseClock("00:00"))
        assertEquals(23 * 60 + 59, Schedule.parseClock("23:59"))
    }

    @Test
    fun clock_accepts_a_full_width_colon() {
        // 中文输入法打出来的是全角冒号，用户不该为这个再改一遍。
        assertEquals(8 * 60, Schedule.parseClock("08：00"))
    }

    @Test
    fun clock_refuses_what_it_cannot_read() {
        // **不兜底**：写成 "8" 却当成 8:00 发出去，用户看不出哪里错了。
        assertNull(Schedule.parseClock("8"))
        assertNull(Schedule.parseClock("8:"))
        assertNull(Schedule.parseClock("24:00"))
        assertNull(Schedule.parseClock("08:60"))
        assertNull(Schedule.parseClock("-1:00"))
        assertNull(Schedule.parseClock(""))
        assertNull(Schedule.parseClock("早上八点"))
    }

    @Test
    fun clock_round_trips_through_minute_label() {
        for (minute in listOf(0, 5, 8 * 60, 12 * 60 + 34, 23 * 60 + 59)) {
            assertEquals(minute, Schedule.parseClock(Schedule.minuteLabel(minute)))
        }
    }
}
