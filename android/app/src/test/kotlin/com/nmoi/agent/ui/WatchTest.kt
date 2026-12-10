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
        assertTrue("没推进不该继续：$decision", decision is Watch.Decision.Pause)
        assertTrue((decision as Watch.Decision.Pause).why.contains("没有推进"))
    }

    /**
     * 用户按停 → **停掉托管**，不是暂停（D542）。
     *
     * 他按的是"停"，不是"帮我停一下、之后再说"。所以不给「继续」——
     * 要恢复他自己再开。
     */
    @Test
    fun `用户取消是停掉而不是暂停`() {
        val decision = Watch.decide(
            outcome(finished = false, cancelled = true),
            task(),
            pending = 3,
            todoTouched = true,
            queued = 0,
        )
        assertTrue("该停掉：$decision", decision is Watch.Decision.Stop)
    }

    /**
     * 失败 / 断流 / 撞线 → **标成暂停**（D542）。
     *
     * 从前这几种是 `Skip`（什么都不做），于是托管挂在 `armed` 上、界面上看不出
     * 它还在不在跑。标成暂停之后用户会看到"该会话托管任务暂停，请选择"，
     * 而「继续」是按当前模型重来——端点卡住时换一个继续，这正是他要的。
     */
    @Test
    fun `意外中断标成暂停而不是跳过`() {
        for ((name, result) in listOf(
            "失败" to Watch.decide(null, task(), pending = 3, todoTouched = true, queued = 0),
            "断流" to Watch.decide(
                outcome(cut = "tls"), task(), pending = 3, todoTouched = true, queued = 0,
            ),
            "撞线" to Watch.decide(
                outcome(finished = false, truncated = true), task(), pending = 3,
                todoTouched = true, queued = 0,
            ),
            "没说完" to Watch.decide(
                outcome(finished = false), task(), pending = 3, todoTouched = true, queued = 0,
            ),
        )) {
            assertTrue("$name 该暂停：$result", result is Watch.Decision.Pause)
            assertEquals(
                name,
                Watch.PausedKind.Blocked,
                (result as Watch.Decision.Pause).kind,
            )
        }
    }

    /**
     * 轮数用尽不触发（D541）。
     *
     * 把它当成"说完了"会永远停不下来——那一轮模型本来就不肯收尾，
     * 再给它一轮只会得到同样的一轮。
     */
    @Test
    fun `轮数用尽标成暂停`() {
        val decision = Watch.decide(
            outcome(finished = false, exhausted = true), task(), pending = 3,
            todoTouched = true, queued = 0,
        )
        assertTrue("该暂停：$decision", decision is Watch.Decision.Pause)
        val paused = decision as Watch.Decision.Pause
        assertTrue(paused.why, paused.why.contains("轮数"))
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
        assertTrue("该暂停：$decision", decision is Watch.Decision.Pause)
        val paused = decision as Watch.Decision.Pause
        assertTrue(paused.why, paused.why.contains("触发次数"))
        assertEquals(Watch.PausedKind.Budget, paused.kind)
    }

    /** 无限托管不看清单，但**看 token 预算**（用户 2026-12-10 要求）。 */
    @Test
    fun `无限托管按 token 预算停`() {
        val ok = Watch.decide(
            outcome(), forever(tokenBudget = 1_000, tokensUsed = 400),
            pending = 0, todoTouched = false, queued = 0,
        )
        assertTrue("无限托管不看清单也不看推进：$ok", ok is Watch.Decision.Fire)

        val spent = Watch.decide(
            outcome(), forever(tokenBudget = 1_000, tokensUsed = 1_000),
            pending = 0, todoTouched = false, queued = 0,
        )
        assertTrue("该暂停：$spent", spent is Watch.Decision.Pause)
        val paused = spent as Watch.Decision.Pause
        assertTrue(paused.why, paused.why.contains("token"))
        assertEquals(Watch.PausedKind.Budget, paused.kind)
    }

    /** 没开托管：什么都不做，也不该报"暂停"。 */
    @Test
    fun `没开托管就什么都不做`() {
        val decision = Watch.decide(outcome(), null, pending = 3, todoTouched = true, queued = 0)
        assertTrue(decision is Watch.Decision.Skip)
    }

    /**
     * 暂停类别（D542）：界面按它决定给哪几个按钮。
     *
     * `Done` 不给「继续」——那等于问用户"要不要把一件已经做完的事再做一遍"。
     */
    @Test
    fun `暂停类别决定界面给哪几个按钮`() {
        val done = Watch.decide(outcome(), task(), pending = 0, todoTouched = true, queued = 0)
        assertTrue("该停：$done", done is Watch.Decision.Stop)

        val blocked = Watch.decide(null, task(), pending = 3, todoTouched = true, queued = 0)
        assertEquals(Watch.PausedKind.Blocked, (blocked as Watch.Decision.Pause).kind)

        val budget = Watch.decide(
            outcome(), task(fired = 3, maxFires = 3), pending = 3, todoTouched = true, queued = 0,
        )
        assertEquals(Watch.PausedKind.Budget, (budget as Watch.Decision.Pause).kind)
    }

    /**
     * **多会话**（D543）：两个会话各自开托管，判据只看自己的那份。
     *
     * 这一条钉的是"没有任何跨会话的共享状态"——`decide` 是纯函数，
     * 传谁的 `session` 就只答谁的事。
     */
    @Test
    fun `两个会话的托管互不影响`() {
        val a = Watch.decide(outcome(), task(), pending = 2, todoTouched = true, queued = 0)
        val b = Watch.decide(outcome(), task(), pending = 0, todoTouched = true, queued = 0)
        assertTrue("A 该继续：$a", a is Watch.Decision.Fire)
        assertTrue("B 该停：$b", b is Watch.Decision.Stop)

        // A 那一轮失败了，B 不该受影响
        val aFailed = Watch.decide(null, task(), pending = 2, todoTouched = false, queued = 0)
        assertEquals(Watch.PausedKind.Blocked, (aFailed as Watch.Decision.Pause).kind)
        val bAgain = Watch.decide(outcome(), task(), pending = 1, todoTouched = true, queued = 0)
        assertTrue("B 该继续：$bAgain", bAgain is Watch.Decision.Fire)
    }

    /**
     * 队列那一位由调用方传（D543）：`AfterTurn` 已经 `takeAll` 走了，
     * 在里面重新 `count` 必然是 0，那道"用户优先"的闸就形同虚设。
     *
     * 这一条测的是"传进来多少就按多少判"——传 1 就必须让位。
     */
    @Test
    fun `队列非空时托管让位`() {
        val decision = Watch.decide(outcome(), task(), pending = 3, todoTouched = true, queued = 1)
        assertTrue("该让位：$decision", decision is Watch.Decision.Skip)
    }

    /** `paused` 只看那一句在不在：空串 = 还在跑。 */
    @Test
    fun `paused 由 pausedWhy 决定`() {
        assertTrue(task().paused.not())
        assertTrue(task().copy(pausedWhy = "卡住了").paused)
    }

    /**
     * token 上限 `0` = **真无限**（D542）：用户要"可以真无限，也可以设上限"。
     *
     * 这一条要钉住的是"不填就真的不限制"——写成"0 等于立刻到顶"的话，
     * 用户留空会得到一轮都不跑。
     */
    @Test
    fun `token 上限为零表示真无限`() {
        val decision = Watch.decide(
            outcome(), forever(tokenBudget = 0, tokensUsed = 9_999_999),
            pending = 0, todoTouched = false, queued = 0,
        )
        assertTrue("该继续：$decision", decision is Watch.Decision.Fire)
    }

    @Test
    fun `任务托管的提醒消息带清单与叫停方式`() {
        val text = Watch.message(
            Watch.Mode.Task,
            goal = "",
            pending = "- [doing] 补齐 BodySheet 参数\n- [open] 补 V258 判据",
        )
        assertTrue(text, text.startsWith("To-Do 未完成"))
        assertTrue(text, text.contains("当前是托管状态，自动触发提醒继续任务"))
        assertTrue(text, text.contains("补齐 BodySheet 参数"))
        assertTrue("要说清怎么停：$text", text.contains("Watch"))
    }

    @Test
    fun `无限托管的提醒消息带 Goal`() {
        val text = Watch.message(Watch.Mode.Forever, "不断优化完善这个项目", pending = "")
        assertTrue(text, text.contains("不断优化完善这个项目"))
        assertTrue("要提醒它每轮都要推进：$text", text.contains("推进"))
    }

    @Test
    fun `队列里多条合并成一条并带分隔符`() {
        val merged = Watch.mergeQueued(listOf("先别改这个", "把 build.md 更新一下"))
        assertTrue(merged, merged.contains("2 条消息"))
        assertTrue(merged, merged.contains(Watch.SEPARATOR))
        assertTrue("要告诉它哪条算数：$merged", merged.contains("以最后一条为准"))
        assertTrue(merged, merged.contains("先别改这个"))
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
