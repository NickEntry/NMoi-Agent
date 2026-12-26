package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 生成任务的状态迁移（D601，issue #3 第二步）。
 *
 * 这一组钉的是「事件回来之后界面怎么变」：别的会话的事件不许动状态、
 * Started 立空壳、Finished 收尾并说清没流式的原因、Failed 留残文并还原草稿、
 * watchdog 连续三拍才收。
 */
class ChatTurnTest {

    private fun state(
        busy: Boolean = false,
        live: LiveReply? = null,
        pending: PendingSend? = null,
    ) = ChatTurnState(busy = busy, live = live, pending = pending)

    @Test
    fun `别的会话的事件不改状态`() {
        val before = state(busy = true, live = LiveReply(running = true))
        val after = ChatTurn.onEvent(
            state = before,
            watching = "B",
            event = TurnEvent.Finished(sessionId = "A", message = "A 跑完了", continued = false),
            streaming = true,
            queued = 0,
            now = 100,
        )
        assertEquals("B 的页面不该被 A 的事件改动", before, after)
        assertFalse(after.reload)
        assertNull(after.restoreDraft)
    }

    @Test
    fun `Started 立起空壳并记下乐观气泡`() {
        val before = state(busy = false, live = LiveReply(text = "旧的", running = false))
        val after = ChatTurn.onEvent(
            state = before,
            watching = "S1",
            event = TurnEvent.Started(sessionId = "S1", text = "这句话", imageCount = 2),
            streaming = true,
            queued = 0,
            now = 12345,
        )
        assertTrue(after.busy)
        assertFalse(after.settling)
        assertEquals(LiveReply(round = 0, running = true), after.live)
        val pending = after.pending!!
        assertEquals("S1", pending.session)
        assertEquals("这句话", pending.text)
        assertEquals(12345L, pending.at)
        assertEquals(2, pending.imageCount)
        assertNull(after.restoreDraft)
    }

    @Test
    fun `Finished 收尾且流式正常时不加解释`() {
        val before = state(
            busy = true,
            live = LiveReply(text = "答", running = true, sawDelta = true),
            pending = PendingSend("S1", "问", 1),
        )
        val after = ChatTurn.onEvent(
            state = before,
            watching = "S1",
            event = TurnEvent.Finished(sessionId = "S1", message = "完成", continued = false),
            streaming = true,
            queued = 0,
            now = 2,
        )
        assertFalse(after.busy)
        assertTrue(after.settling)
        assertTrue(after.reload)
        assertEquals(false, after.live!!.running)
        assertEquals("完成", after.notice)
    }

    @Test
    fun `Finished 收尾说清没流式的原因和队列条数`() {
        val noDelta = state(busy = true, live = LiveReply(text = "答", running = true, sawDelta = false))
        val off = ChatTurn.onEvent(
            state = noDelta,
            watching = "S1",
            event = TurnEvent.Finished("S1", "完成", continued = true),
            streaming = false,
            queued = 2,
            now = 2,
        )
        assertTrue(off.notice!!.contains("逐字输出"))
        assertTrue(off.notice!!.contains("队列还有 2 条"))

        val on = ChatTurn.onEvent(
            state = noDelta,
            watching = "S1",
            event = TurnEvent.Finished("S1", "完成", continued = true),
            streaming = true,
            queued = 1,
            now = 2,
        )
        assertTrue(on.notice!!.contains("没收到任何增量"))
        assertTrue(on.notice!!.contains("队列还有 1 条"))
    }

    @Test
    fun `Failed 留着残文并标断`() {
        val before = state(
            busy = true,
            live = LiveReply(text = "写到一半", running = true),
            pending = PendingSend("S1", "问", 1),
        )
        val after = ChatTurn.onEvent(
            state = before,
            watching = "S1",
            event = TurnEvent.Failed("S1", "问", textSaved = false, message = "断流了"),
            streaming = true,
            queued = 0,
            now = 2,
        )
        assertFalse(after.busy)
        assertFalse(after.settling)
        assertNull(after.pending)
        assertTrue(after.reload)
        assertEquals("写到一半", after.live!!.text)
        assertTrue(after.live!!.cut)
        assertFalse(after.live!!.running)
        assertEquals("断流了", after.notice)
        assertEquals("问", after.restoreDraft)
    }

    @Test
    fun `Failed 时字已经存进库就不还回输入框`() {
        val before = state(busy = true, live = LiveReply(text = "答", running = true))
        val after = ChatTurn.onEvent(
            state = before,
            watching = "S1",
            event = TurnEvent.Failed("S1", "问", textSaved = true, message = "失败"),
            streaming = true,
            queued = 0,
            now = 2,
        )
        assertNull(after.restoreDraft)
    }

    @Test
    fun `Failed 时一个字都没收到就把空壳收掉`() {
        val before = state(busy = true, live = LiveReply(running = true))
        val after = ChatTurn.onEvent(
            state = before,
            watching = "S1",
            event = TurnEvent.Failed("S1", "问", textSaved = true, message = "失败"),
            streaming = true,
            queued = 0,
            now = 2,
        )
        assertNull(after.live)
    }

    @Test
    fun `onStuck 把状态收干净并要求重读`() {
        val before = ChatTurnState(
            busy = true,
            settling = true,
            pending = PendingSend("S1", "问", 1),
            live = LiveReply(text = "半截", running = true),
            notice = "旧的",
        )
        val after = ChatTurn.onStuck(before, "那一轮结束了")
        assertFalse(after.busy)
        assertFalse(after.settling)
        assertNull(after.pending)
        assertNull(after.live)
        assertTrue(after.reload)
        assertEquals("那一轮结束了", after.notice)
    }

    @Test
    fun `missedNotice 优先用补领到的结果`() {
        assertEquals(
            "跑完了",
            ChatTurn.missedNotice(TurnEvent.Finished("S1", "跑完了", continued = false), "兜底"),
        )
        assertEquals(
            "失败了",
            ChatTurn.missedNotice(TurnEvent.Failed("S1", "问", textSaved = true, "失败了"), "兜底"),
        )
        assertEquals("兜底", ChatTurn.missedNotice(null, "兜底"))
        // Started 不是收尾，别把「开始」当结果说。
        assertEquals("兜底", ChatTurn.missedNotice(TurnEvent.Started("S1", "问"), "兜底"))
    }

    @Test
    fun `watchdog 连续三拍没在跑才收`() {
        var idle = 0
        idle = ChatTurn.watchdogTick(idle, nativeRunning = false)
        assertEquals(1, idle)
        idle = ChatTurn.watchdogTick(idle, nativeRunning = false)
        assertEquals(2, idle)
        assertTrue("两拍还不该收", idle < ChatTurn.STUCK_TICKS)
        idle = ChatTurn.watchdogTick(idle, nativeRunning = false)
        assertTrue(idle >= ChatTurn.STUCK_TICKS)
        // 中间说在跑一次就清零：刚点发送那一小段 native 还没登记。
        assertEquals(0, ChatTurn.watchdogTick(idle, nativeRunning = true))
    }
}
