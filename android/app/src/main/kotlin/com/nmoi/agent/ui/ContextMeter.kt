package com.nmoi.agent.ui

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 上下文占用的**唯一一份数**（D453）。
 *
 * # 为什么要有这一层
 *
 * 以前顶栏那个百分比是"这一页消息的 `tokens` 之和 ÷ 窗口"，面板里那九行是另一趟 FFI
 * 现算的——两处各算一遍，数字当然不一样（顶栏 0%、面板 12.4k）。用户 2026-11-29：
 *
 * > 「新会话也应该有这个预估」
 * > 「在所有类型的上下文检测和计算之前不要把结果摆上去，可以显示"计算中"」
 *
 * 所以现在只有一条路：`nmoi_context_breakdown_json` 算一次，顶栏、面板、以后那个
 * 浮窗都读这一份。
 *
 * # 什么时候算（D461）
 *
 * 以前是"每 3 秒无条件重算"。那在新会话里是纯浪费：历史 0 条、草稿没变、
 * 世界书没变——算出来每次都一样，但每 3 秒还是读一遍盘 + 走一次 FFI。
 * 用户停在新会话页不动，手机就一直在温着耗电。
 *
 * 现在由**输入指纹**决定：[`ContextMeter.ask`] 带一个指纹（会话 + 草稿 + 附件数 +
 * 世界书 + 技能 + 重读计数），指纹没变就不重算。
 *
 * # 只进不出是另一条（D462）
 *
 * 三个 map 按 `key` 存，而 key 含会话 + 模型 + 窗口：切会话、换模型都会生新 key。
 * 以前旧的永远不删，用得越久堆得越多。现在 [`ContextMeter.keep`] 在每次
 * `ChatScreen` 组合时收一次口，只留当前这一份。
 */
internal object ContextMeter {

    internal data class Usage(
        val total: Long,
        /** 0 = 不知道窗口（模型没填、设置里也没有默认值）。 */
        val window: Long,
        /** `l1` = 本地词表 + 校准；`l0` = 字符近似。 */
        val level: String,
        val rows: List<ContextRow>,
        val remaining: Long?,
    ) {
        val percent: Int? get() = if (window <= 0L) null else ((total * 100.0) / window).toInt()
    }

    private val usage = mutableStateMapOf<String, Usage>()
    private val busy = mutableStateMapOf<String, Boolean>()
    private val failure = mutableStateMapOf<String, String>()

    /** 每个 key 上一次算的时候用的指纹。指纹一样就不再算。 */
    private val fingerprint = mutableStateMapOf<String, String>()

    /** 串行化：两条路同时想重算（定时 + 草稿）时，后到的等前一条算完，不并发两份 FFI。 */
    private val lock = Mutex()

    /** 每个 key 第几次算（S7）：晚到的旧结果不能盖掉新指纹那一份。 */
    private val generation = mutableMapOf<String, Int>()

    /**
     * 一份数属于谁：会话（新会话是 `new`）+ 模型 + 窗口。
     *
     * 三者任一变了，旧数就不再代表此刻——必须重新算，而不是把旧数继续摆着。
     */
    fun key(sessionId: String?, providerId: String, modelId: String, window: Long): String =
        "${sessionId ?: "new"}|$providerId/$modelId|$window"

    fun read(key: String): Usage? = usage[key]

    fun computing(key: String): Boolean = busy[key] == true

    fun problem(key: String): String? = failure[key]

    /** 界面这一格现在该写什么：有数写数，没数写「计算中」。 */
    fun label(key: String): String {
        val current = usage[key]
        if (current == null) return "计算中"
        return current.percent?.let { "$it%" } ?: "—"
    }

    /**
     * 只留 [key] 这一份，其余全丢（D462）。
     *
     * 在 `ChatScreen` 的组合里调一次：那时 `key` 已经是"当前会话 + 当前模型"，
     * 别的 key 都是走过去留下的。不清的话它们永远留在内存里，而它们已经没用了。
     *
     * 只删**不是当前**的：当前那一份正在被顶栏与面板读，删了会闪一下「计算中」。
     */
    fun keep(key: String) {
        val stale = (usage.keys + busy.keys + failure.keys + fingerprint.keys + generation.keys)
            .filter { it != key }
            .toSet()
        stale.forEach {
            usage.remove(it)
            busy.remove(it)
            failure.remove(it)
            fingerprint.remove(it)
            generation.remove(it)
        }
    }

    /** 关掉会话时丢掉它那一份：下次进来重新算，不拿旧的当新的。 */
    fun forget(key: String) {
        usage.remove(key)
        failure.remove(key)
        busy.remove(key)
        fingerprint.remove(key)
        generation.remove(key)
    }

    /**
     * 算一次（指纹没变就什么都不做）。
     *
     * 返回是否真的算了——调用方据此决定要不要记日志/打点。
     *
     * `sessionId` 传 `null` = 还没落库的新会话：历史那几行是 0，但系统提示词 / 工具 /
     * 世界书 / 技能 / 草稿照算——**那不是 0**，也正是用户要的"新会话也有预估"。
     */
    suspend fun ask(
        key: String,
        stamp: String,
        databasePath: String,
        sessionId: String?,
        extra: JSONObject,
        window: Long,
    ): Boolean {
        // 锁只护状态，不跨 IO（S7）：被取消时 `finally` 里把 busy 收掉，
        // 计算结果按代次接收，晚到的旧结果不能盖掉新指纹。
        val mine = lock.withLock {
            if (fingerprint[key] == stamp) return false
            busy[key] = true
            val next = (generation[key] ?: 0) + 1
            generation[key] = next
            next
        }
        val result = try {
            withContext(Dispatchers.IO) {
                runCatching {
                    withStorageHandle(databasePath) { handle ->
                        NmoiFfi.contextBreakdown(handle, sessionId.orEmpty(), extra)
                    }.getOrThrow()
                }
            }
        } catch (failure: Throwable) {
            lock.withLock {
                if (generation[key] == mine) busy[key] = false
            }
            throw failure
        }
        lock.withLock {
            if (generation[key] != mine) return true
            result.fold(
                onSuccess = { envelope ->
                    usage[key] = parseUsage(envelope)
                    failure.remove(key)
                    fingerprint[key] = stamp
                },
                onFailure = { error ->
                    // 有旧数就留着旧数（只把原因写到旁边），没旧数才显示"算不出来"。
                    // **不记指纹**：失败不该被当成"算过了"，下一次还要试。
                    failure[key] = error.message ?: "算不出来"
                },
            )
            busy[key] = false
        }
        return true
    }

    /** 把 `nmoi_context_breakdown_json` 的结果读成一份 [Usage]。 */
    private fun parseUsage(envelope: JSONObject): Usage = Usage(
        total = envelope.optLong("total", 0L),
        window = if (envelope.isNull("window")) 0L else envelope.optLong("window", 0L),
        level = envelope.optString("level", "l0"),
        rows = parseContextRows(envelope),
        remaining = if (envelope.isNull("remaining")) null else envelope.optLong("remaining", 0L),
    )

    /**
     * 从**已提交的会话**现算一份占用（D631）。
     *
     * 自动压缩的判据不能读界面上那份缓存：它 400ms 防抖、切会话会被 [keep] 收掉、
     * 离开聊天页就没人算——轮末那一刻读到的可能是 null，也可能是上一轮的数。
     * 这里自己走一趟 `nmoi_context_breakdown_json`：会话历史从库里读，
     * 系统提示词 / 世界书 / 技能 / 词表按**此刻已保存的配置**拼，草稿不算（它还没进会话）。
     *
     * 结果不写进 [usage]：这是一次性判据，不是要摆到屏幕上的那一份。
     */
    suspend fun measure(
        context: Context,
        databasePath: String,
        sessionId: String,
    ): Usage? {
        val assistant = AssistantRepository.current(databasePath).getOrNull()
        val provider = assistant?.providerId?.let { ProviderRepository.load(databasePath, it).getOrNull() }
        val model = provider?.models?.firstOrNull { it.id == assistant?.modelId }
        val modelId = assistant?.modelId.orEmpty()
        val window = (model?.contextWindow ?: AppSettings.defaultContextWindow(context))
            .toLong()
            .coerceAtLeast(1L)
        val extra = withContext(Dispatchers.IO) {
            runCatching {
                val books = assistant?.lorebooks.orEmpty()
                val lorebook = LorebookStore.text(context).let { text ->
                    if (text.isBlank()) {
                        ""
                    } else {
                        LorebookStore.filterBy(LorebookStore.parse(text), books).toString()
                    }
                }
                val tokenizer = if (modelId.isNotBlank()) tokenizerChoice(context, modelId) else null
                buildExtra(
                    context = context,
                    draft = "",
                    imageCount = 0,
                    window = window,
                    lorebookJson = lorebook,
                    skillsBlock = skillsBlock(context).orEmpty(),
                    assistantSystem = assistant?.system,
                    tokenizerPath = tokenizer?.path,
                    tokenizerBuiltin = tokenizer?.builtin == true,
                )
            }.getOrDefault(JSONObject())
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                withStorageHandle(databasePath) { handle ->
                    NmoiFfi.contextBreakdown(handle, sessionId, extra)
                }.getOrThrow()
            }
        }
        return result.getOrNull()?.let { parseUsage(it) }
    }
}
