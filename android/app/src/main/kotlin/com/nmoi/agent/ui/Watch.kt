package com.nmoi.agent.ui

/**
 * 托管模式（D541）：一轮正常结束之后要不要自动再发一条。
 *
 * 这一层是**纯逻辑**，不碰库、不碰网络、不碰 Compose——因为它的判据里有几条是
 * "错了就无限循环烧钱"的，必须能一条条用单测钉住。
 *
 * # 两种托管
 *
 * - **任务托管**（[Mode.Task]）：To-Do 还有没做完的，就发一条"继续"。
 *   做完（清单清空）就停。
 * - **无限托管**（[Mode.Forever]）：无条件继续，直到用户停、模型调 `Watch stop`、
 *   或者 token 用量到顶（[Budget]）。
 *
 * # 触发判据（缺一不可）
 *
 * ```text
 * ① 这一轮**正常结束**：finished == true
 *    取消（用户按停）      → 不触发
 *    失败（走重试那套）    → 不触发
 *    断流 / 撞绝对线       → 不触发
 *    轮数用尽 exhausted    → 不触发（那个模型不肯收尾，再发一轮只会更糟）
 * ② 这一轮之后 todo.revision 涨过（**只对任务托管**）
 *    没涨 = 模型说了话但没干活 → 暂停，不发
 * ③ 连续触发次数 < 上限（保险丝）
 * ④ token 用量 < 上限（无限托管必填）
 * ```
 *
 * 第 ② 条是这一整套里唯一能防住死循环的东西。只看"还有没有未完成"的话，
 * 模型只要每轮说一句"我接着做"就能让程序永远发下去，而每轮都烧钱。
 */
internal object Watch {

    enum class Mode(val wire: String) {
        /** 按 To-Do 走：还有没做完的就继续。 */
        Task("task"),

        /** 无条件继续，直到有人叫停。 */
        Forever("forever"),
        ;

        companion object {
            fun parse(wire: String): Mode? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** 托管的运行状态。 */
    enum class State(val wire: String) {
        Off("off"),

        /** 开着、下一轮正常结束时会触发。 */
        Armed("armed"),

        /**
         * 开过，但停了：模型说了 stop、没推进、触发次数用完、或者 token 到顶。
         *
         * 与 [Off] 的区别：`Off` 是用户没开过；`Paused` 是"开过、因为某个原因停了"——
         * 界面要能说清是哪个原因，用户才知道该不该再开。
         */
        Paused("paused"),
        ;

        companion object {
            fun parse(wire: String): State? = entries.firstOrNull { it.wire == wire }
        }
    }

    /**
     * 一次托管会话的配置与计数。
     *
     * 存在 `settings(conversation, watch)` 里——**会话级**，与会话同生共死。
     */
    data class Session(
        val mode: Mode,
        /** 无限托管的目标。会注入在系统提示词之前（[State] 之外唯一要进上下文的东西）。 */
        val goal: String = "",
        /** 已经自动触发了几次。 */
        val fired: Int = 0,
        /** 连续触发次数的上限（保险丝）。`0` = 不限制。 */
        val maxFires: Int = 0,
        /** 无限托管的 token 上限（这一次托管累计）。`0` = 不限制。 */
        val tokenBudget: Long = 0,
        /** 已经烧掉多少（按每轮 `usage` 累加）。 */
        val tokensUsed: Long = 0,
        /** 上一次触发的理由（界面上要能说清"为什么又继续了"）。 */
        val lastReason: String = "",
        /** 停下来时的那一句（给用户看）。空 = 还在跑。 */
        val pausedWhy: String = "",
    ) {
        val isForever: Boolean get() = mode == Mode.Forever

        /** 这一次托管还能不能继续。`null` = 能。 */
        fun exhausted(): String? {
            if (maxFires > 0 && fired >= maxFires) {
                return "触发次数到顶（$fired/$maxFires）"
            }
            if (isForever && tokenBudget > 0 && tokensUsed >= tokenBudget) {
                return "token 用量到顶（$tokensUsed/$tokenBudget）"
            }
            return null
        }
    }

    /**
     * 一轮跑完之后，要不要再发一条。**判据全在这里，别在界面里再写一遍。**
     *
     * @param outcome 这一轮的结果（正常结束 / 取消 / 失败 / 断流 / 轮数用尽）
     * @param session 当前托管配置；`null` = 没开
     * @param pending 清单里还有几条没做完
     * @param todoTouched 这一轮真的动过清单没有
     * @param queued 队列里还有几条用户消息（**用户的事优先**）
     */
    fun decide(
        outcome: TurnOutcome?,
        session: Session?,
        pending: Int,
        todoTouched: Boolean,
        queued: Int,
    ): Decision {
        if (session == null) return Decision.Skip("没开托管")
        // ① 正常结束才算。这一条把取消、失败、断流、撞线、轮数用尽全挡在外面。
        if (outcome == null) return Decision.Skip("这一轮没跑完（失败或没结果）")
        if (outcome.cancelled) return Decision.Skip("用户按了停止")
        if (outcome.cut != null) return Decision.Skip("连接断了（等重试）")
        if (outcome.truncated) return Decision.Skip("撞了绝对线（先压缩）")
        if (outcome.exhausted) return Decision.Skip("轮数用尽：这个模型不肯收尾")
        if (!outcome.finished) return Decision.Skip("这一轮没正常说完")
        // 用户插的话优先：先把他那几条发出去，托管等下一轮再判。
        if (queued > 0) return Decision.Skip("队列里有用户消息，先发那些")
        // 保险丝
        session.exhausted()?.let { return Decision.Pause(it) }

        if (session.isForever) {
            return Decision.Fire(session, reason = "无限托管")
        }
        // ② 任务托管：清单空 = 做完了。
        if (pending == 0) return Decision.Stop("To-Do 全部完成")
        // ③ 这一轮没推进 → 暂停。**这一条是防死循环的唯一一道闸。**
        if (!todoTouched) {
            return Decision.Pause(
                "上一轮没有推进任何一条 To-Do（它说要做，但没动清单）",
            )
        }
        return Decision.Fire(session, reason = "还有 $pending 条未完成")
    }

    /** `decide` 的结论。 */
    sealed interface Decision {
        /** 不发，什么都不变。`why` 只进日志。 */
        data class Skip(val why: String) : Decision

        /** 发一条"继续"，并把 `fired` +1。 */
        data class Fire(val session: Session, val reason: String) : Decision

        /** 停掉托管（任务完成，或者模型说了 stop）。 */
        data class Stop(val why: String) : Decision

        /** 暂停（没推进 / 到顶），等用户决定。 */
        data class Pause(val why: String) : Decision
    }

    /**
     * 托管那条消息的正文（D541）。
     *
     * 两种模式分开写，因为"该说什么"完全不同：任务托管要列清单（模型手里没有它），
     * 无限托管要提 Goal（它得知道自己为什么还在跑）。
     */
    fun message(mode: Mode, goal: String, pending: String): String = when (mode) {
        Mode.Task -> buildString {
            append("To-Do 未完成\n")
            append("当前是托管状态，自动触发提醒继续任务\n\n")
            if (pending.isNotBlank()) {
                append(pending)
                append("\n\n")
            }
            append("接着做。做完之后把每一条标成 done，然后调 `Watch` action=stop。")
            append("如果卡住了（缺权限、缺信息、要我拍板），也调 `Watch` action=stop，")
            append("并在正文里说清卡在哪。")
        }

        Mode.Forever -> buildString {
            append("托管状态 · 继续\n")
            if (goal.isNotBlank()) {
                append("Goal：")
                append(goal)
                append('\n')
            }
            append('\n')
            if (pending.isNotBlank()) {
                append(pending)
                append("\n\n")
            }
            append("接着做。每一轮都要**推进一点**，别写\"我打算…\"就结束。")
            append("阶段做完了就用 `Todo` 记下新的下一步，保持清单是最新的。")
            append("目标达成、或者卡住了，调 `Watch` action=stop 并说清原因。")
        }
    }

    /**
     * 队列里那几条用户消息合并成一条（D541）。
     *
     * 为什么合并：一轮结束到下一轮开始之间，用户可能连发好几条。逐条发会让模型
     * 把每一句当成一次独立的指令，而它们本来是"改主意"——后一条推翻前一条。
     * 合并成一条、用醒目分隔符隔开、并在开头说清"这是几件不同的事"，
     * 模型才知道该按最后那条为准。
     */
    fun mergeQueued(items: List<String>): String {
        if (items.isEmpty()) return ""
        if (items.size == 1) return items[0]
        return buildString {
            append("用户在你这一轮进行中发来了 ")
            append(items.size)
            append(" 条消息，以下每条之间用 ")
            append(SEPARATOR)
            append(" 分隔。**以最后一条为准**，前面的可能已经被推翻。\n")
            for (item in items) {
                append('\n')
                append(SEPARATOR)
                append('\n')
                append(item.trim())
            }
        }
    }

    /** 队列合并的分隔符。够独特，不会与正文撞车。 */
    const val SEPARATOR = "---um---"
}
