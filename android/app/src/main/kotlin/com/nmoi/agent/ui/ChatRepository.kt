package com.nmoi.agent.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 消息区这一屏的数据从哪来——跟列表页同一套口径，界面上要直说。 */
internal data class ChatSnapshot(
    val page: ChatPage?,
    val source: RowSource,
    /** 退回空态的原因，或者"读到了但是空的"这类说明。 */
    val note: String?,
)

/**
 * 会话内容的数据源。
 *
 * 形状与 [ConversationRepository] 一样：**自己开库、自己关**，任何异常都不往 UI 冒，
 * 失败就说清原因。区别只有一个——这里必须带 `sessionId`：库里的单元是按会话取的。
 *
 * 分页是 D355 / D365 / D367 那三刀：`loadPage` 往前翻（游标 `nextBefore`）、
 * `loadAfter` 往下或从头翻（游标 `nextAfter`），一页 [PAGE_SIZE] 个单元。
 * `truncated` = 上面还有更早的，`hasNewer` = 下面还有更新的。
 * `load` 是"取最后 `limit` 个"的老入口，给消息编辑页、会话信息这类**要整段**的地方用。
 * 翻过的页进 [PageCache]（最多五页），库里一动 `forgetPages()` 整份丢掉。
 */
/**
 * 分页缓存（D367）：最多五页 —— **首页、尾页、当前页、它的上一页、它的下一页**。
 *
 * 只缓存"读出来就不会变"的那几页的历史；最新一页会变（发一条消息就不同），
 * 所以 `forget()` 在库里动过的时候整份丢掉（铁律①：动作的源是库里此刻那一份）。
 *
 * 键里带会话：切走再切回来不该读到别人的页。用带访问顺序的 `LinkedHashMap` 做 LRU，
 * 满五页就丢最久没被碰过的那一页。
 */
private object PageCache {
    private const val MAX = 5
    private data class Entry(val generation: Int, val snapshot: ChatSnapshot)

    // D624：读页、预载、清缓存分属不同协程，访问顺序的 LinkedHashMap 连 get 都会改内部链表。
    private val lock = Any()
    private var generation = 0
    private val entries = object : LinkedHashMap<String, Entry>(8, 0.75f, true) {}

    fun generation(): Int = synchronized(lock) { generation }

    fun get(key: String): ChatSnapshot? = synchronized(lock) {
        entries[key]?.takeIf { it.generation == generation }?.snapshot
    }

    /** 只有这一份结果是在**这个代数**里查出来的才收（清过缓存的旧结果不许写回去）。 */
    fun put(key: String, snapshot: ChatSnapshot, generation: Int) {
        synchronized(lock) {
            if (generation != this.generation) return
            entries[key] = Entry(generation, snapshot)
            while (entries.size > MAX) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
        }
    }

    /** 库动过：换代 + 清空。旧的那几页即使晚一步被写进来，也读不到了。 */
    fun forget() {
        synchronized(lock) {
            generation += 1
            entries.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun key(session: String, version: String, what: String): String = "$session|v$version|$what"
}

internal object ChatRepository {
    /**
     * 每个会话的数据版本（S8）：写成功时 +1，读/预取/发布的缓存键都带它。
     *
     * 为什么要有：以前清缓存是另一条 `LaunchedEffect(reloadKey)`，读页的 `produceState`
     * 可能先一步命中旧缓存、随后缓存被清掉却不再重读——屏幕就停在旧页上。
     * 版本在写成功那一刻先加，读的键跟着变，旧页自然命中不到。
     */
    private val versions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun dataVersion(sessionId: String): Long = versions[sessionId] ?: 0L

    /** 库里动过（新消息 / 改版本）：版本 +1 并清掉整份页缓存（铁律①）。 */
    fun bumpVersion(sessionId: String) {
        versions.merge(sessionId, 1L) { old, _ -> old + 1 }
        PageCache.forget()
    }

    suspend fun load(databasePath: String, sessionId: String, limit: Long = 80L): ChatSnapshot =
        withContext(Dispatchers.IO) {
            try {
                loadInner(databasePath, sessionId, limit)
            } catch (failure: Throwable) {
                empty("读会话时出错：${failure.javaClass.simpleName}: ${failure.message}")
            }
        }

    /**
     * 一页多少单元（D355 → D366 放大到 200）。
     *
     * 40 是"一屏多一点"的下限，用户 2026-11-21 的反馈是对的：别的客户端窗口大得多，滑起来
     * 不该那么快撞到边。放大到 200（= FFI 那边的硬上限）之后，一页能翻十几屏。
     *
     * 成本是量的出来的：本机合成库（16 MB / 5120 消息）读 800 个单元 216 ms，线性算 200 个
     * 是 50 ms 上下；手机慢一些，但**这条读在 IO 线程上**，挡不住帧，只影响"内容出现的早晚"。
     * 真机上以 `Start 消息首页` 那一行为准。
     */
    const val PAGE_SIZE = 200L

    /**
     * 读**一页**单元（D355）：`before = null` 是最新一页，否则是 `nextBefore` 那个游标。
     *
     * 与 [load] 的区别只有一处：库那边不再"整条会话读进来再裁"，只取这一段。
     * 800 条消息的会话原来一次 219 ms（桌面），手机上更慢，而首屏要画的只有一屏。
     */
    suspend fun loadPage(
        databasePath: String,
        sessionId: String,
        before: Long? = null,
        limit: Long = PAGE_SIZE,
        version: String = dataVersion(sessionId).toString(),
    ): ChatSnapshot = withContext(Dispatchers.IO) {
        try {
            loadPageInner(databasePath, sessionId, before, limit, version)
        } catch (failure: Throwable) {
            empty("读会话时出错：${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    /**
     * 读**一页**单元，但是往**下**（D365）：`after = null` 就是从头读一页。
     *
     * 位置键的"真正最上方"用它：一次查询就到头，不逐页往上翻（那是 N 次 open）。
     * 迷你地图点某一条也走它——`after` 给"那一条之前那个 seq"就是从那条开始的一页。
     */
    suspend fun loadAfter(
        databasePath: String,
        sessionId: String,
        after: Long? = null,
        limit: Long = PAGE_SIZE,
        version: String = dataVersion(sessionId).toString(),
    ): ChatSnapshot = withContext(Dispatchers.IO) {
        try {
            // 先查缓存再开库（D624）：以前是先开句柄、命中缓存直接 return，句柄就漏了。
            val cacheKey = PageCache.key(sessionId, version, after?.let { "after:$it" } ?: "head")
            PageCache.get(cacheKey)?.let { return@withContext it }
            if (!NativeBridge.loaded) {
                return@withContext empty("原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）")
            }
            val generation = PageCache.generation()
            val handle = openOrExplain(databasePath) ?: return@withContext empty(lastOpenIssue)
            try {
                val envelope = JSONObject(
                    NativeBridge.loadUnitsAfterJson(handle, sessionId, after ?: 0L, limit),
                )
                if (!envelope.ok()) {
                    empty("读消息失败：${envelope.errorText()}")
                } else {
                    val page = parseUnits(envelope)
                    NLog.i(
                        "Chat",
                        "会话 $sessionId 读到 ${page.units.size}/${page.total} 个单元" +
                            (if (after == null) "（从头一页）" else "（往下翻，游标 $after）"),
                    )
                    val snapshot = ChatSnapshot(
                        page = page,
                        source = RowSource.Native,
                        note = if (page.isEmpty) "这个会话还一条消息都没有" else null,
                    )
                    if (!page.isEmpty) PageCache.put(cacheKey, snapshot, generation)
                    snapshot
                }
            } finally {
                runCatching { NativeBridge.closeStorageJson(handle) }
            }
        } catch (failure: Throwable) {
            empty("读会话时出错：${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    /**
     * 慢速预载"当前页的那一圈"（D367）：**首页、尾页、上一页、下一页**。
     *
     * 用户 2026-11-21：「可以做好首页、尾页、当前页和相邻两页，这五页的预载」——当前页本来就
     * 在手上，所以这里补的是另外四页。补上之后：⇈ / ⇊ / 往上贴到边 / 点迷你地图，都是"按下就到"。
     *
     * 不做的两件事：
     * - **不抢首屏**：先等 600 ms，让第一帧和滚动都落定；
     * - **不一次全读**：一页一页来，每页之间再等 150 ms，磁盘上只排一项。
     * 失败不当错误：预载只是提前量，真用到了会再读一次。
     */
    suspend fun prefetchAround(
        databasePath: String,
        sessionId: String,
        page: ChatPage?,
        version: String = dataVersion(sessionId).toString(),
    ) {
        if (page == null || page.isEmpty) return
        delay(600)
        // 只补"确实还有那一头"的：`truncated` = 上面还有更早的，`hasNewer` = 下面还有更新的。
        // 一头都没有（整条会话就在这一页里）就什么都不补——预载一页空的不如不预载。
        val plan = buildList {
            if (page.truncated) {
                page.nextBefore?.let { add("home" to it) }
                add("head" to null)
            }
            if (page.hasNewer) {
                page.nextAfter?.let { add("next" to it) }
                add("tail" to null)
            }
        }
        for ((what, cursor) in plan) {
            delay(150)
            val cacheKey = when (what) {
                "head" -> PageCache.key(sessionId, version, "head")
                "tail" -> PageCache.key(sessionId, version, "tail")
                "home" -> PageCache.key(sessionId, version, "before:$cursor")
                else -> PageCache.key(sessionId, version, "after:$cursor")
            }
            if (PageCache.get(cacheKey) != null) continue
            val started = System.nanoTime()
            when (what) {
                "head" -> loadAfter(databasePath, sessionId, after = null, version = version)
                "tail" -> loadPage(databasePath, sessionId, before = null, version = version)
                "home" -> loadPage(databasePath, sessionId, before = cursor, version = version)
                else -> loadAfter(databasePath, sessionId, after = cursor, version = version)
            }
            val cost = (System.nanoTime() - started) / 1_000_000
            val ok = PageCache.get(cacheKey) != null
            NLog.i(
                "Chat",
                "预载 $what " + (if (ok) "好了（${cost}ms，缓存 ${PageCache.size()} 页）" else "没成（${cost}ms）"),
            )
        }
    }

    /**
     * 某条消息所在的整轮（S1 剩处 / D650）：按最后一条用户消息切，不翻页、不读整条。
     *
     * `found=false` 表示「这条消息不在这个会话里（可能被删了）」；库读不了走 `Result.failure`。
     * `anchor` 是目标所在单元 id（界面用来区分「已删除」与「范围错误」）。
     */
    suspend fun loadTurnAround(
        databasePath: String,
        sessionId: String,
        messageId: String,
    ): Result<TurnAround> = withContext(Dispatchers.IO) {
        try {
            if (!NativeBridge.loaded) {
                return@withContext Result.failure(
                    NmoiFfiException(
                        "not_loaded",
                        "原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）",
                    ),
                )
            }
            val handle = openOrExplain(databasePath)
                ?: return@withContext Result.failure(NmoiFfiException("storage", lastOpenIssue))
            try {
                val envelope = JSONObject(
                    NativeBridge.loadTurnAroundJson(handle, sessionId, messageId),
                )
                if (!envelope.ok()) {
                    Result.failure(
                        NmoiFfiException(envelope.errorKind(), "读整轮失败：${envelope.errorText()}"),
                    )
                } else if (!envelope.optBoolean("found", false)) {
                    Result.success(TurnAround(page = null, anchor = null, found = false))
                } else {
                    Result.success(
                        TurnAround(
                            page = parseUnits(envelope),
                            anchor = envelope.optString("anchor", "").ifEmpty { null },
                            found = true,
                        ),
                    )
                }
            } finally {
                runCatching { NativeBridge.closeStorageJson(handle) }
            }
        } catch (failure: Throwable) {
            Result.failure(
                NmoiFfiException(
                    "native_call",
                    "读整轮时出错：${failure.javaClass.simpleName}: ${failure.message}",
                ),
            )
        }
    }

    /** 会话信息计数（S1 剩处 / D650）：单元总数 + 各角色消息数，全表 GROUP BY。 */
    data class RoleCounts(
        val units: Int,
        val messages: Int,
        val user: Int,
        val assistant: Int,
        val tool: Int,
        val system: Int,
    )

    suspend fun roleCounts(databasePath: String, sessionId: String): Result<RoleCounts> =
        withHandle(databasePath) { handle ->
            NmoiFfi.roleCounts(handle, sessionId).map { envelope ->
                val roles = envelope.optJSONObject("roles") ?: JSONObject()
                RoleCounts(
                    units = envelope.optInt("units", 0),
                    messages = envelope.optInt("messages", 0),
                    user = roles.optInt("user", 0),
                    assistant = roles.optInt("assistant", 0),
                    tool = roles.optInt("tool", 0),
                    system = roles.optInt("system", 0),
                )
            }
        }

    /** 整轮读回来的东西：`found=false` 表示那条消息不在这个会话里。 */
    data class TurnAround(val page: ChatPage?, val anchor: String?, val found: Boolean)

    /** 库里动过（新消息 / 改版本）：版本 +1，五页缓存整份丢掉（铁律①）。 */
    fun forgetPages(sessionId: String? = null) {
        if (sessionId != null) {
            bumpVersion(sessionId)
        } else {
            PageCache.forget()
        }
    }

    /** 迷你地图的一行（D365）：`preview` 是写入时算好的那 24 个字，不带正文。 */
    data class PreviewRow(
        val unit: String,
        val role: String,
        val at: Long,
        val preview: String,
        /**
         * 这一单元第一个消息的 seq。
         *
         * 点一行要跳到那里，而翻页游标是 seq（`loadAfter(after = seq)`），
         * 不是 `unit`。少这一格，面板就只能"看见但点不动"。
         */
        val seq: Long,
    )

    /** 整条会话的迷你地图（D365）：几千条也只有几十 KB。 */
    suspend fun previews(databasePath: String, sessionId: String): List<PreviewRow> {
        return try {
        if (!NativeBridge.loaded) return emptyList()
        val handle = openOrExplain(databasePath) ?: return emptyList()
        try {
            val envelope = JSONObject(NativeBridge.unitPreviewsJson(handle, sessionId))
            if (!envelope.ok()) {
                NLog.w("Chat", "迷你地图读不出来：${envelope.errorText()}")
                emptyList()
            } else {
                val items = envelope.optJSONArray("items") ?: JSONArray()
                buildList {
                    for (index in 0 until items.length()) {
                        val row = items.optJSONObject(index) ?: continue
                        val unit = row.optString("unit", "").trim()
                        if (unit.isEmpty()) continue
                        add(
                            PreviewRow(
                                unit = unit,
                                role = row.optString("role", ""),
                                at = row.optLong("at", 0L),
                                preview = row.optString("preview", ""),
                                seq = row.optLong("seq", 0L),
                            ),
                        )
                    }
                }
            }
        } finally {
            runCatching { NativeBridge.closeStorageJson(handle) }
        }
    } catch (failure: Throwable) {
        NLog.w("Chat", "迷你地图出错：${failure.javaClass.simpleName}: ${failure.message}")
        emptyList()
    }
    }

    private fun loadPageInner(
        databasePath: String,
        sessionId: String,
        before: Long?,
        limit: Long,
        version: String,
    ): ChatSnapshot {
        val cacheKey = PageCache.key(sessionId, version, before?.let { "before:$it" } ?: "tail")
        PageCache.get(cacheKey)?.let { return it }
        if (!NativeBridge.loaded) return empty("原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）")
        val generation = PageCache.generation()
        val handle = openOrExplain(databasePath) ?: return empty(lastOpenIssue)
        return try {
            val envelope = JSONObject(
                NativeBridge.loadUnitsPageJson(handle, sessionId, before ?: 0L, limit),
            )
            if (!envelope.ok()) return empty("读消息失败：${envelope.errorText()}")
            val page = parseUnits(envelope)
            NLog.i(
                "Chat",
                "会话 $sessionId 读到 ${page.units.size}/${page.total} 个单元" +
                    (if (before == null) "（首屏）" else "（往上翻，游标 $before）"),
            )
            val snapshot = ChatSnapshot(
                page = page,
                source = RowSource.Native,
                note = if (page.isEmpty) "这个会话还一条消息都没有" else null,
            )
            if (!page.isEmpty) PageCache.put(cacheKey, snapshot, generation)
            snapshot
        } catch (failure: UnsatisfiedLinkError) {
            empty("原生层已加载，但 JNI 符号对不上（logcat 搜 No implementation found）")
        } catch (failure: Throwable) {
            empty("读消息时原生层报错：${failure.message}")
        } finally {
            runCatching { NativeBridge.closeStorageJson(handle) }
        }
    }

    /** 开库；开不了就把原因写进 `lastOpenIssue` 并返回 null（三条失败路各说各的）。 */
    private var lastOpenIssue: String = ""

    private fun openOrExplain(databasePath: String): Long? {
        val opened = try {
            StorageGate.open(databasePath)
        } catch (failure: UnsatisfiedLinkError) {
            lastOpenIssue = "原生层已加载，但 JNI 符号对不上（logcat 搜 No implementation found）"
            return null
        } catch (failure: Throwable) {
            lastOpenIssue = "打开库时原生层报错：${failure.message}"
            return null
        }
        if (!opened.ok()) {
            lastOpenIssue = "打开库失败：${opened.errorText()}"
            return null
        }
        val state = opened.optString("state", "")
        if (state != "ready") {
            lastOpenIssue =
                "库没通过校验（state=$state，issues=${opened.optInt("issues", 0)}），没有句柄可用"
            return null
        }
        return opened.optLong("handle", 0L)
    }

    /**
     * 存一条消息（不发模型）。**这是接入 `turn_run` 之前唯一的写入口**——
     * 没有它，消息区在真机上永远造不出内容来验。
     *
     * 失败把 `NmoiFfiException` 原样带出去：`kind` 能分清是"没加载"还是"库没过校验"。
     */
    suspend fun append(databasePath: String, sessionId: String, role: String, text: String): Result<Unit> {
        if (!NativeBridge.loaded) {
            return Result.failure(NmoiFfiException("not_loaded", "原生层没加载"))
        }
        val opened = runCatching { StorageGate.open(databasePath) }
            .getOrElse { return Result.failure(NmoiFfiException("native_call", "打开库时报错：${it.message}")) }
        if (!opened.ok()) {
            return Result.failure(NmoiFfiException(opened.errorKind(), "打开库失败：${opened.errorText()}"))
        }
        val state = opened.optString("state", "")
        if (state != "ready") {
            return Result.failure(
                NmoiFfiException("blocked", "库没通过校验（state=$state），没有句柄可用"),
            )
        }
        val handle = opened.optLong("handle", 0L)
        return try {
            NmoiFfi.appendText(handle, sessionId, role, text).map { }
        } finally {
            runCatching { NativeBridge.closeStorageJson(handle) }
        }
    }

    /**
     * 一条消息的版本实况：总共几版、当前第几版、这一版被编辑过没有、显示哪一组。
     *
     * 为什么单独给一条而不是读列表里的字段：面板曾经用「列表快照 + 点开时的那个对象」，
     * 结果是**面板显示的和动作使用的不是同一份数据**——看着 2/2，编辑却落到 1/2（2026-10-26 报）。
     * 面板要动谁，就自己来问一次库。
     */
    data class VersionInfo(
        val count: Int,
        val active: Int,
        val edited: Boolean,
        val view: String,
        /** 当前版、当前视图**该显示的正文**（库现算的那份）。编辑预填只用它。 */
        val shown: String,
    )

    suspend fun versions(databasePath: String, messageId: String): Result<VersionInfo> =
        withHandle(databasePath) { handle ->
            NmoiFfi.versions(handle, messageId).map { envelope ->
                val active = envelope.optInt("active", 0)
                val rows = envelope.optJSONArray("versions") ?: JSONArray()
                var edited = false
                var view = "raw"
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    if (row.optInt("no", 0) == active) {
                        edited = row.optBoolean("edited", false)
                        view = row.optString("view", "raw")
                    }
                }
                VersionInfo(
                    count = envelope.optInt("count", 0),
                    active = active,
                    edited = edited,
                    view = view,
                    shown = envelope.optString("shown", ""),
                )
            }
        }

    /**
     * 当前**看得见的那一份正文**（D153：所见即所得）。
     *
     * 有版本时取 `versions()` 里现算的 `shown`（= 屏幕上显示的那一组，含他自己改过的字）；
     * 没有版本时退回消息正文。复制新版本、编辑预填都以它为准，**不用列表快照**——
     * 快照滞后一拍，用户看到的就是"我明明改了，它复制的还是旧的"。
     */
    suspend fun shownText(databasePath: String, messageId: String, fallback: String): String {
        val fresh = versions(databasePath, messageId).getOrNull() ?: return fallback
        return fresh.shown.takeIf { it.isNotEmpty() } ?: fallback
    }

    /**
     * 记一版新正文（D137）。**现在只有"更多 → 复制为新版本"这个临时探针会调它**；
     * `turn_run` 接上之后，重新生成走同一条路。
     */
    suspend fun saveVersion(databasePath: String, messageId: String, text: String): Result<Unit> =
        withHandle(databasePath) { handle ->
            NmoiFfi.saveVersion(handle, messageId, text)
                .onSuccess { envelope ->
                    NLog.i(
                        "Version",
                        "save ok: id=$messageId version=${envelope.optInt("version_no")} " +
                            "count=${envelope.optInt("count")}",
                    )
                }
                .onFailure { NLog.w("Version", "save 失败：${it.message}") }
                .map { }
        }

    /** 切到某一版的某一组正文，返回切换后应当显示的正文。 */
    suspend fun switchVersion(
        databasePath: String,
        messageId: String,
        versionNo: Long,
        view: String,
    ): Result<String> = withHandle(databasePath) { handle ->
        NmoiFfi.switchVersion(handle, messageId, versionNo, view)
            .onSuccess { envelope ->
                NLog.i(
                    "Version",
                    "switch ok: no=$versionNo view=$view -> 实际 ${envelope.optString("view")} " +
                        "长度=${envelope.optString("content").length}",
                )
            }
            .onFailure { NLog.w("Version", "switch 失败：no=$versionNo view=$view ${it.message}") }
            .map { envelope -> envelope.optString("content", "") }
    }

    /** 写入"编辑后"正文并切到它（UI 的「编辑」走这一条）。 */
    suspend fun editVersion(
        databasePath: String,
        messageId: String,
        versionNo: Long,
        text: String,
    ): Result<String> = withHandle(databasePath) { handle ->
        NmoiFfi.editVersion(handle, messageId, versionNo, text)
            .onSuccess { NLog.i("Version", "edit ok: no=$versionNo 新长度=${text.length}") }
            .onFailure { NLog.w("Version", "edit 失败：no=$versionNo ${it.message}") }
            .map { envelope -> envelope.optString("content", "") }
    }

    /**
     * 把某一版标成"被工具改过"（D148）：`n/n` 变蓝/红。
     *
     * 跟 [editVersion] 的区别：那条是用户手改，不改变颜色。
     * 界面上暂时没有入口（2026-11-26 删掉了验颜色的临时探针）；
     * 改消息内容走 [applyTurnEdits]。
     */
    suspend fun toolEditVersion(
        databasePath: String,
        messageId: String,
        versionNo: Long,
        text: String,
    ): Result<String> = withHandle(databasePath) { handle ->
        NmoiFfi.toolEditVersion(handle, messageId, versionNo, text)
            .onSuccess { NLog.i("Version", "tool edit ok: no=$versionNo 新长度=${text.length}") }
            .onFailure { NLog.w("Version", "tool edit 失败：no=$versionNo ${it.message}") }
            .map { envelope -> envelope.optString("content", "") }
    }

    /**
     * 改一条消息的**某一块**（D177 的手动编辑器走这条）。
     *
     * `block` 只认三种：`output` / `thinking` / `tool:<index>`（与 FFI 同一套词）。
     * 落库走 `apply_block_edit` → `save_message_edit`，与 `edits` 审计表在同一个事务里，
     * 所以不会出现"改了但没记账"的半截状态。
     */
    suspend fun applyBlock(
        databasePath: String,
        messageId: String,
        block: String,
        content: String,
    ): Result<JSONObject> = withHandle(databasePath) { handle ->
        NmoiFfi.applyBlockEdit(handle, messageId, block, content)
            .onSuccess { NLog.i("Edit", "块级编辑 ok: block=$block 长度=${content.length}") }
            .onFailure { NLog.w("Edit", "块级编辑失败：block=$block ${it.message}") }
    }

    /**
     * 一次改几块（0.15f）：整批一个事务，所以"改了三块、坏了一块"不会留下半截。
     *
     * `ops` 的每一项是 `{"action":"set|delete","block":"output|thinking|tool|tool_result",
     * "index":N,"content":"…"}`。
     */
    suspend fun applyUnitEdits(
        databasePath: String,
        messageId: String,
        ops: org.json.JSONArray,
    ): Result<JSONObject> = withHandle(databasePath) { handle ->
        val spec = JSONObject().put("message_id", messageId).put("ops", ops)
        NmoiFfi.applyUnitEdits(handle, spec)
            .onSuccess { NLog.i("Edit", "单元编辑 ok：${ops.length()} 项") }
            .onFailure { NLog.w("Edit", "单元编辑失败：${it.message}") }
    }

    /**
     * **一次编辑横跨几条消息**（2026-11-26）：界面上「编辑整条消息」走这条。
     *
     * `edits` 的每一项是 `{"message_id":"<具体 id>","ops":[…]}`，`ops` 与 [applyUnitEdits]
     * 同一套词。为什么不是循环调 [applyUnitEdits]：那会变成 N 个事务，
     * 第 2 条失败时第 1 条已经落库了——界面上看到的是"改了一半"。
     * 一个事务里几条一起写，才谈得上"要么全改、要么全不改"。
     */
    suspend fun applyTurnEdits(
        databasePath: String,
        edits: org.json.JSONArray,
        removals: List<String> = emptyList(),
        keepOldVersion: Boolean = false,
    ): Result<JSONObject> = withHandle(databasePath) { handle ->
        val spec = JSONObject().put("edits", edits)
        if (removals.isNotEmpty()) {
            val array = JSONArray()
            removals.forEach { array.put(it) }
            spec.put("removals", array).put("keep_old_version", keepOldVersion)
        }
        NmoiFfi.applyUnitEdits(handle, spec)
            .onSuccess {
                NLog.i(
                    "Edit",
                    "整轮编辑 ok：${edits.length()} 条消息，摘附件 ${it.optInt("detached", 0)}",
                )
            }
            .onFailure { NLog.w("Edit", "整轮编辑失败：${it.message}") }
    }

    /** 「已读」（D648）：删掉这条消息上的报错块。 */
    suspend fun dismissError(databasePath: String, messageId: String): Result<Boolean> =
        withHandle(databasePath) { handle ->
            NmoiFfi.dismissError(handle, messageId).map { it.optBoolean("dismissed", false) }
        }

    /**
     * 删掉这条消息本身（连正文带版本，D152）。
     *
     * 跟 [deleteVersion] 分开：那个删的是"一版"，这个删的是"一条消息"。
     * 工具往返单元会被 storage 拒（那要整单元删），`kind=storage` 带原因。
     */
    suspend fun deleteMessage(databasePath: String, messageId: String): Result<Int> =
        withHandle(databasePath) { handle ->
            NmoiFfi.deleteMessage(handle, messageId)
                .onSuccess { envelope ->
                    NLog.i(
                        "Version",
                        "delete message ok: id=$messageId removed=${envelope.optInt("removed")}",
                    )
                }
                .onFailure { NLog.w("Version", "delete message 失败：id=$messageId ${it.message}") }
                // `removed` > 1 说明这条消息带着工具往返（整单元一起删了）。
                .map { envelope -> envelope.optInt("removed", 1) }
        }

    /**
     * 删一版；`versionNo` 从 1 起（删整条消息走 [deleteMessage]）。
     *
     * 返回**删完之后的版数**：界面要能说"剩 1 版了"，否则用户看不出这次点击到底做了什么
     * （2026-10-26 报：删除所有版本之后不知道删没删掉）。
     */
    suspend fun deleteVersion(
        databasePath: String,
        messageId: String,
        versionNo: Long,
    ): Result<Int> = withHandle(databasePath) { handle ->
        NmoiFfi.deleteVersion(handle, messageId, versionNo)
            .onSuccess { envelope ->
                NLog.i(
                    "Version",
                    "delete ok: 请求=$versionNo -> count=${envelope.optInt("count")} " +
                        "active=${envelope.optInt("active")}",
                )
            }
            .onFailure { NLog.w("Version", "delete 失败：请求=$versionNo ${it.message}") }
            .map { envelope -> envelope.optInt("count", 0) }
    }

    /**
     * 删掉那条压缩线（D324）：压缩**只画线、不删原文**，所以删线就等于还原。
     *
     * 返回 `true` = 线真的没了；`false` = 本来就不在（重开一次页面又点了一下，不算失败）。
     * 删完之后整段历史重新进请求——那一步由调用方重读一次列表来体现，这里不替它猜。
     */
    suspend fun deleteDivider(databasePath: String, dividerId: String): Result<Boolean> =
        withHandle(databasePath) { handle ->
            NmoiFfi.deleteDivider(handle, dividerId)
                .onSuccess { envelope ->
                    NLog.i("Compress", "还原：线 $dividerId -> deleted=${envelope.optBoolean("deleted")}")
                }
                .onFailure { NLog.w("Compress", "还原失败：线 $dividerId ${it.message}") }
                .map { envelope -> envelope.optBoolean("deleted", false) }
        }

    /**
     * 开库 → 跑一段 → 关库。
     *
     * 实现搬到 [withStorageHandle]（D156）：模型服务那页也要同一套 open/close，
     * 两处各抄一遍的话迟早有一处漏 `finally`，然后句柄泄漏到"库被锁住"。
     */
    private suspend fun <T> withHandle(
        databasePath: String,
        block: suspend (Long) -> Result<T>,
    ): Result<T> = withStorageHandle(databasePath, block)

    private fun loadInner(databasePath: String, sessionId: String, limit: Long): ChatSnapshot {
        if (!NativeBridge.loaded) {
            return empty("原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）")
        }

        val opened = try {
            StorageGate.open(databasePath)
        } catch (failure: UnsatisfiedLinkError) {
            return empty("原生层已加载，但 JNI 符号对不上（logcat 搜 No implementation found）")
        } catch (failure: Throwable) {
            return empty("打开库时原生层报错：${failure.message}")
        }
        if (!opened.ok()) return empty("打开库失败：${opened.errorText()}")

        val state = opened.optString("state", "")
        if (state != "ready") {
            return empty("库没通过校验（state=$state，issues=${opened.optInt("issues", 0)}），没有句柄可用")
        }

        val handle = opened.optLong("handle", 0L)
        return try {
            val envelope = JSONObject(NativeBridge.loadUnitsJson(handle, sessionId, limit))
            if (!envelope.ok()) return empty("读消息失败：${envelope.errorText()}")
            val page = parseUnits(envelope)
            // 带版本的条数：若列表里的 `n/n` 一直不出现，就看这个数——
            // 它是 0 说明 `load_units` 的 JSON 没把版本字段带到 Kotlin 这一层。
            val withVersion = page.units.sumOf { unit -> unit.messages.count { it.versionCount > 0 } }
            NLog.i(
                "Chat",
                "会话 $sessionId 读到 ${page.units.size}/${page.total} 个单元（带版本 $withVersion 条）",
            )
            ChatSnapshot(
                page = page,
                source = RowSource.Native,
                note = if (page.isEmpty) "这个会话还一条消息都没有" else null,
            )
        } catch (failure: UnsatisfiedLinkError) {
            empty("原生层已加载，但 JNI 符号对不上（logcat 搜 No implementation found）")
        } catch (failure: Throwable) {
            empty("读消息时原生层报错：${failure.message}")
        } finally {
            runCatching { NativeBridge.closeStorageJson(handle) }
        }
    }

    private fun empty(note: String): ChatSnapshot {
        NLog.w("Chat", "消息区没有数据：$note")
        return ChatSnapshot(page = null, source = RowSource.Placeholder, note = note)
    }
}
