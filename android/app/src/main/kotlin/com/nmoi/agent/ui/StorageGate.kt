package com.nmoi.agent.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 开库闸（D452）：库没通过结构级校验时**先把话说清楚，再进去**。
 *
 * # 为什么要有这一层
 *
 * 以前 `state=blocked` 只会让每一次读库各自失败一次，界面上表现为"会话列表空了""发不出去"，
 * 而原因（库里哪一处坏了）根本没露出来。更糟的是那些失败发生在**各个仓库各自 open 的时候**，
 * 谁先谁后不确定，于是"错"先到、说明后到。
 *
 * 所以这里只有一件事：进程起来之后**尽早**把库开一次、把报告收下，界面按它决定
 * 是直接进正常界面，还是先摆那一屏问题。
 *
 * # 三条边界
 *
 * - **不自动修**：这一层只报告与放行。修是用户在那一屏上按的另一个按钮（走 `repairBlock`）。
 * - **只查一次**：`ensure` 用一把锁，第一次跑完就定了；之后每次调用都是直接返回，
 *   不会"每次读库都重扫一遍"（那会把启动拖成秒级）。
 * - **失败往"没做"那边倒**：拿不到报告（原生层没加载、开库报 IO 错）时**不放行盲目继续**，
 *   也不拦，只是把 `phase` 记成 [Phase.Failed]，正常那几条路照旧各自报自己的错。
 */
internal object StorageGate {

    enum class Phase {
        /** 还没查完。界面在这一态什么都不该摆（列表是空的，不是"没有会话"）。 */
        Checking,

        /** 库干净（或者用户已经选了继续）。 */
        Ready,

        /** 结构级有问题，等用户选：修复 / 继续。 */
        Blocked,

        /** 查不动（原生层没加载、库文件 IO 错）。错误由各个仓库照旧报。 */
        Failed,
    }

    var phase by mutableStateOf(Phase.Checking)
        private set

    /** `Blocked` 时的逐条问题：界面要能一条一条指出来，而不是只说"3 处"。 */
    var issues by mutableStateOf<List<IssueRow>>(emptyList())
        private set

    /** `Failed` 时的原因（一句话）。 */
    var message by mutableStateOf("")
        private set

    /**
     * 用户选了「继续」：**不修，直接进**。
     *
     * 之后这一进程里所有开库都走 `openStorageForcedJson`——否则每一处读库都会再撞一次
     * blocked，而那时用户已经做过决定了。
     *
     * # 不落盘，是故意的（D463）
     *
     * 用户 2026-11-29 定：「有错误的话每次启动都要报，不要考虑拦，这是有必要的安全设计」。
     *
     * 所以「继续」只对**这一次运行**有效。下次冷启动会重新检查、重新把问题摆出来。
     *
     * 两个区别要说清，它们经常被混成一件：
     * - **报**：每次启动都必须做。库坏着这件事不该被记住之后就消失。
     * - **拦**：只在用户还没做决定时拦。点过「继续」就能进去，不会把人锁在外面。
     *
     * 所以「每次都要看一遍」和「每次都被挡住」不是一回事。这里要的是前者。
     */
    var forced by mutableStateOf(false)
        private set

    /**
     * 放行 / 修好之后的版本号。
     *
     * 界面上的列表都是 `produceState(key=…)`：闸没放行时它们各自失败过一次，
     * 结果是"空列表 + 一句错"。用户选了继续或修完之后要重读一遍，靠这个数变一次。
     * 不用"每个页面自己记得刷新"——那种做法迟早漏一处，而漏掉的那一页看起来像"库是空的"。
     */
    var epoch by mutableStateOf(0)
        private set

    private val lock = Mutex()
    private var checked = false

    /** 开库（正常那一条，必要时按 [forced] 换 forced）。仓库层只认这一个入口。 */
    fun open(databasePath: String): JSONObject {
        val text = if (forced) {
            NativeBridge.openStorageForcedJson(databasePath)
        } else {
            NativeBridge.openStorageJson(databasePath)
        }
        val envelope = JSONObject(text)
        // 走到这里还是 blocked，说明闸没来得及跑（或者被绕开了）。
        // 顺手把报告收下来，让那一屏照样能出来——不静默。
        if (envelope.ok() && envelope.optString("state") == "blocked") {
            adopt(envelope)
        }
        return envelope
    }

    /**
     * 查一次。第一次真的查，之后直接返回。
     *
     * 调用点有两处：`MainActivity.onCreate`（越早越好，抢在任何仓库之前）
     * 与 `withStorageHandle`（兜底：万一别处先跑起来）。
     */
    suspend fun ensure(databasePath: String) = lock.withLock {
        if (checked) return@withLock
        checked = true
        if (!NativeBridge.loaded) {
            phase = Phase.Failed
            message = "原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）"
            return@withLock
        }
        val envelope = withContext(Dispatchers.IO) {
            runCatching { JSONObject(NativeBridge.openStorageJson(databasePath)) }
        }.getOrElse { failure ->
            phase = Phase.Failed
            message = "打开库时报错：${failure.message}"
            return@withLock
        }
        if (!envelope.ok()) {
            phase = Phase.Failed
            message = "打开库失败：${envelope.errorText()}"
            return@withLock
        }
        val state = envelope.optString("state", "")
        if (state == "ready") {
            // 这一句只为了"证明库能开"：句柄不留，立刻还回去。
            val handle = envelope.optLong("handle", 0L)
            if (handle != 0L) runCatching { NativeBridge.closeStorageJson(handle) }
            phase = Phase.Ready
            return@withLock
        }
        adopt(envelope)
    }

    /** 把 blocked 信封里的报告收成界面能画的那一份。 */
    private fun adopt(envelope: JSONObject) {
        val report = envelope.optJSONObject("report")
        issues = parseIssues(report?.optJSONArray("issues"))
        phase = Phase.Blocked
    }

    /**
     * 「继续」：不修，直接加载正常界面。
     *
     * 之后这一进程里所有开库都走 forced——**数据一个字节都不动**，
     * 所以那一屏上必须写清"结构级问题放过去之后，读写可能给出错乱结果"。
     */
    fun accept() {
        forced = true
        phase = Phase.Ready
        epoch += 1
    }

    /** 修复流程收尾：提示底层重读一遍（与 [accept] 同一个理由）。 */
    fun settle() {
        epoch += 1
    }

    /**
     * 修完再来一次：把闸重新摆回 `Checking`，让下一次 `ensure` 真的重查。
     *
     * 修好的判据只有一个——**重查之后是 ready**，不是"修复接口没报错"。
     */
    fun recheck() {
        checked = false
        phase = Phase.Checking
        issues = emptyList()
        message = ""
        // 修过之后不能还带着「用户点过继续」那个状态：那次继续针对的是**修之前**的库。
        // 不清的话，重查之后如果还是 blocked，`open()` 会悄悄走 forced——
        // 等于用户没点过继续却已经被放行了一次。
        forced = false
    }
}
