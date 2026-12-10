package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 托管模式的判据（D541）。
 *
 * 这一层每一条都是"错了就无限循环烧钱"，所以逐条钉：**取消 / 失败 / 断流 / 撞线 /
 * 轮数用尽一律不触发**，而"模型说了要做但没动清单"必须暂停。
 */
class WatchTest {

    private fun outcome(
        finished: Boolean = true,
        cancelled: Boolean = false,
        truncated: Boolean = false,
        cut: String? = null,
        exhausted: Boolean = false,
        todoTouched: Boolean = true,
    ) = TurnOutcome(
        assistant = "…",
        rounds = 1,
        toolCalls = 1,
        cancelled = cancelled,
        finished = finished,
        truncated = truncated,
        exhausted = exhausted,
        todoTouched = todoTouched,
        compression = null,
        cut = cut,
        editedBlocks = 0,
        failedEdits = 0,
        presetsLine = "",
    )

    private fun task(fired: Int = 0, maxFires: Int = 0) = Watch.Session(
        mode = Watch.Mode.Task,
        fired = fired,
        maxFires = maxFires,
    )

    private fun forever(tokenBudget: Long = 0, tokensUsed: Long = 0, fired: Int = 0) =
        Watch.Session(
            mode = Watch.Mode.Forever,
            goal = "不断优化这个项目",
            fired = fired,
            tokenBudget = tokenBudget,
            tokensUsed = tokensUsed,
        )

    @Test
    fun `正常说完且清单没做完就继续`() {
        val decision = Watch.decide(outcome(), task(), pending = 2, todoTouched = true, queued = 0)
        assertTrue(decision is Watch.Decision.Fire)
        assertEquals("还有 2 条未完成", (decision as Watch.Decision.Fire).reason)
    }

    /** 清单空了 = 任务做完了，停掉托管（不是"暂停"）。 */
    @Test
    fun `清单空了就停`() {
        val decision = Watch.decide(outcome(), task(), pending = 0, todoTouched = true, queued = 0)
        assertTrue(decision is Watch.Decision.Stop)
    }

    /**
     * **这一条是防死循环的唯一一道闸**：模型说要做但没动清单 → 暂停，不发。
     *
     * 只看"还有没有未完成"的话，模型每轮说一句"我接着做"就能让程序永远发下去。
     */
    @Test
    fun `这一轮没推进就暂停`() {
        val decision = Watch.decide(outcome(), task(), pending = 3, todoTouched = false, queued = 0)
        assertTrue(decision is Watch.Decision.Pause, message = "没推进不该继续：$decision")
        assertTrue((decision as Watch.Decision.Pause).why.contains("没有推进"))
    }

    /** 用户按停 → 不触发。他按的是"停"，不是"继续"。 */
    @Test
    fun `用户取消不触发`() {
        val decision = Watch.decide(
            outcome(finished = false, cancelled = true),
            task(),
            pending = 3,
            todoTouched = true,
            queued = 0,
        )
        assertTrue(decision is Watch.Decision.Skip)
    }

    @Test
    fun `失败和断流都不触发`() {
        assertTrue(
            Watch.decide(null, task(), pending = 3, todoTouched = true, queued = 0)
                is Watch.Decision.Skip,
        )
        assertTrue(
            Watch.decide(
                outcome(cut = "tls"), task(), pending = 3, todoTouched = true, queued = 0,
            ) is Watch.Decision.Skip,
        )
        assertTrue(
            Watch.decide(
                outcome(finished = false, truncated = true), task(), pending = 3,
                todoTouched = true, queued = 0,
            ) is Watch.Decision.Skip,
        )
    }

    /**
     * 轮数用尽不触发（D541）。
     *
     * 把它当成"说完了"会永远停不下来——那一轮模型本来就不肯收尾，
     * 再给它一轮只会得到同样的一轮。
     */
    @Test
    fun `轮数用尽不触发`() {
        val decision = Watch.decide(
            outcome(finished = false, exhausted = true), task(), pending = 3,
            todoTouched = true, queued = 0,
        )
        assertTrue(decision is Watch.Decision.Skip)
        assertTrue((decision as Watch.Decision.Skip).why.contains("轮数"))
    }

    /** 队列里有用户消息：先发那些，托管等下一轮再判。 */
    @Test
    fun `队列非空时让位给用户`() {
        val decision = Watch.decide(outcome(), task(), pending = 3, todoTouched = true, queued = 2)
        assertTrue(decision is Watch.Decision.Skip)
        assertTrue((decision as Watch.Decision.Skip).why.contains("用户消息"))
    }

    @Test
    fun `触发次数到顶就暂停`() {
        val decision = Watch.decide(
            outcome(), task(fired = 8, maxFires = 8), pending = 3, todoTouched = true, queued = 0,
        )
        assertTrue(decision is Watch.Decision.Pause)
        assertTrue((decision as Watch.Decision.Pause).why.contains("触发次数"))
    }

    /** 无限托管不看清单，但**看 token 预算**（用户 2026-12-10 要求）。 */
    @Test
    fun `无限托管按 token 预算停`() {
        val ok = Watch.decide(
            outcome(), forever(tokenBudget = 1_000, tokensUsed = 400),
            pending = 0, todoTouched = false, queued = 0,
        )
        assertTrue(ok is Watch.Decision.Fire, message = "无限托管不看清单也不看推进：$ok")

        val spent = Watch.decide(
            outcome(), forever(tokenBudget = 1_000, tokensUsed = 1_000),
            pending = 0, todoTouched = false, queued = 0,
        )
        assertTrue(spent is Watch.Decision.Pause)
        assertTrue((spent as Watch.Decision.Pause).why.contains("token"))
    }

    /** 没开托管：什么都不做，也不该报"暂停"。 */
    @Test
    fun `没开托管就什么都不做`() {
        val decision = Watch.decide(outcome(), null, pending = 3, todoTouched = true, queued = 0)
        assertTrue(decision is Watch.Decision.Skip)
    }

    @Test
    fun `任务托管的提醒消息带清单与叫停方式`() {
        val text = Watch.message(
            Watch.Mode.Task,
            goal = "",
            pending = "- [doing] 补齐 BodySheet 参数\n- [open] 补 V258 判据",
        )
        assertTrue(text.startsWith("To-Do 未完成"), message = text)
        assertTrue(text.contains("当前是托管状态，自动触发提醒继续任务"), message = text)
        assertTrue(text.contains("补齐 BodySheet 参数"), message = text)
        assertTrue(text.contains("Watch"), message = "要说清怎么停：$text")
    }

    @Test
    fun `无限托管的提醒消息带 Goal`() {
        val text = Watch.message(Watch.Mode.Forever, "不断优化完善这个项目", pending = "")
        assertTrue(text.contains("不断优化完善这个项目"), message = text)
        assertTrue(text.contains("推进"), message = "要提醒它每轮都要推进：$text")
    }

    @Test
    fun `队列里多条合并成一条并带分隔符`() {
        val merged = Watch.mergeQueued(listOf("先别改这个", "把 build.md 更新一下"))
        assertTrue(merged.contains("2 条消息"), merged)
        assertTrue(merged.contains(Watch.SEPARATOR), merged)
        assertTrue(merged.contains("以最后一条为准"), message = "要告诉它哪条算数：$merged")
        assertTrue(merged.contains("先别改这个"), merged)
    }

    /** 只有一条时原样发：加分隔符与"以最后一条为准"只是噪音。 */
    @Test
    fun `一条就不加壳`() {
        assertEquals("就这一句", Watch.mergeQueued(listOf("就这一句")))
        assertEquals("", Watch.mergeQueued(emptyList()))
    }

    @Test
    fun `认不出的模式读成没开`() {
        assertEquals(Watch.Mode.Task, Watch.Mode.parse("task"))
        assertEquals(Watch.Mode.Forever, Watch.Mode.parse("forever"))
        assertEquals(null, Watch.Mode.parse("无限"))
    }
}
