package com.nmoi.agent.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * 消息区的数据模型：**照 `nmoi_storage_load_units_json` 的形状一对一映射**，不加解释。
 *
 * 两条刻意的界限：
 * - `kind` / `source` 是 core 的稳定词（`turn`、`tool_pair`、`model_thinking`、
 *   `tool_call`、`tool_result`、`broken_block` …），Kotlin 侧只照词渲染，
 *   **不在这里再发明"什么算思考"**——两套判断迟早会分叉。
 * - 不做富文本解析：`content` 原样显示。等接上 Markdown 渲染再说，别现在猜格式。
 */
internal data class ChatMessage(
    val id: String,
    val seq: Long,
    val role: String,
    val source: String,
    val content: String,
    val tokens: Long,
    val createdAt: Long,
    val incomplete: Boolean,
    val locked: Boolean,
    val toolCalls: Int,
    /** 版本（D137）：总共几版。<= 1 时界面不显示切换控件。 */
    val versionCount: Int = 0,
    /** 当前第几版（1 起）。 */
    val versionActive: Int = 0,
    /** 当前这一版显示的是哪一组：`raw` / `edited`。 */
    val versionView: String = "raw",
    /** 这一版被工具/编辑改过没有——决定那个 `n/n` 的颜色（白 / 蓝 / 红）。 */
    val versionEdited: Boolean = false,
    /**
     * 思考块（D158）。**以前只存不显示**：`reasoning` 列一直在库里，
     * `load_units` 不带出来，界面上就永远看不见——"存了但看不见"正是他反感的那种。
     */
    val reasoning: String? = null,
    /** 这条消息声明的工具调用（名字 + 参数原文）。增强编辑要能在界面上指出改的是哪一块。 */
    val toolArgs: List<ToolCallArg> = emptyList(),
    /**
     * 图片附件（D208）：**只有元数据**（id / mime / 大小），字节按需再取。
     * 一次列 80 条消息时把几十 MB base64 拖过来，滚动会直接卡死。
     */
    val images: List<ChatImage> = emptyList(),
    /** 文件附件（D337）：芯片上写名字与大小，内容按需由模型读。 */
    val files: List<ChatFile> = emptyList(),
    /**
     * 这一轮改过的文件（D372）。**只在整轮的最后一条上有**，其余是空列表。
     *
     * 从 `messages.changes_json`（v21）读回来；空 = 这一轮没改文件，
     * 界面那时不画变更卡片。
     */
    val changes: List<ChangeRow> = emptyList(),
    /** 报错块（D648）。`null` = 这条消息没有报错。 */
    val error: ChatErrorBlock? = null,
    /**
     * 端点报回来的用量（D442）。**只有整轮最后那条助手消息有**。
     *
     * `null` 有两种情况，界面上都要写 `unknown tokens`（不能拿预估值顶上）：
     * 端点没回 usage、或者这一条不是"正常请求结束的那条"。
     */
    val usage: UsageRow? = null,
    /**
     * 这一条是不是**这一轮的最后一条**（D442）。
     *
     * 与 [usage] 合起来才分得清三种情况：不是最后一条 → 不显示；
     * 是最后一条且有用量 → 数字；是最后一条但没用量 → `unknown tokens`。
     */
    val turnEnd: Boolean = false,
) {
    val isThinking: Boolean get() = source == "model_thinking"
    val isToolCall: Boolean get() = source == "tool_call"
    val isToolResult: Boolean get() = source == "tool_result"
    val isBrokenBlock: Boolean get() = source == "broken_block"
    val isUser: Boolean get() = role == "user"

    /**
     * 这一条是**程序替用户说的**（D546）：托管或定时任务发的那一句。
     *
     * 角色仍然是 `user`（模型该把它当指令读），只有来源不同。
     * 界面上靠它画左侧竖线——用户翻回去要能看出哪句不是自己打的。
     */
    val isProgrammatic: Boolean get() = source == "watch"

    /**
     * 这一条能不能当「重试」的目标（0.15h）。
     *
     * 用户消息可以（重发这一句）；助手那边只有**正文**可以——
     * 思考块 / 工具调用 / 工具结果都是"一轮里的零件"，单独重试它们没有意义，
     * 而且会把新版本落到一条不该有版本的记录上。
     */
    val canRetry: Boolean
        get() = isUser || (!isThinking && !isBrokenBlock)
}

/**
 * 一次工具调用（D158 / D258）：参数与结果在**同一块**里。
 *
 * 以前结果在另一条 `role=tool` 的消息上，按 `call_id` 配对；折行之后结果就是
 * 这一块的 `output`，界面上那一行也只读这一份——不再有两处各拿一份的情况。
 */
internal data class ToolCallArg(
    val callId: String,
    val part: String,
    val name: String,
    val arguments: String,
    val output: String,
    val status: String,
    /**
     * 这一块在做什么的一句话描述（D577）。空串 = 还没写过。
     *
     * 三态在**读的时候**决定怎么用：禁用与"仅自己可见"都显示；
     * 启用额外把它带进请求（那是 `TurnRepository` 那一侧的事）。
     */
    val note: String = "",
)

/**
 * 读一个字符串字段。
 *
 * **JSON 的 null 会被 `optString` 变成字面量 `"null"`**（Android 的 org.json 走
 * `JSON.toString(NULL)`，结果就是这四个字母）。界面上真的会把它显示出来——
 * 思考块里那个 `null` 就是这么来的，不是模型说的。所以字符串字段一律走这里。
 */
internal fun JSONObject.text(key: String, fallback: String = ""): String {
    if (isNull(key)) return fallback
    val raw = optString(key, fallback)
    return if (raw == "null") fallback else raw
}

private fun parseImages(array: JSONArray?): List<ChatImage> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.text("id")
            if (id.isEmpty()) continue
            add(
                ChatImage(
                    id = id,
                    mime = row.text("mime", "image/jpeg"),
                    size = row.optLong("size", 0L),
                ),
            )
        }
    }
}

private fun parseFiles(array: JSONArray?): List<ChatFile> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.text("id")
            if (id.isEmpty()) continue
            add(
                ChatFile(
                    id = id,
                    name = row.text("name").ifBlank { "文件" },
                    mime = row.text("mime"),
                    size = row.optLong("size", 0L),
                ),
            )
        }
    }
}

private fun parseToolArgs(array: JSONArray?): List<ToolCallArg> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            add(
                ToolCallArg(
                    callId = row.text("call_id"),
                    part = row.text("part"),
                    name = row.text("name"),
                    arguments = row.text("arguments"),
                    output = row.text("output"),
                    status = row.text("status", "ok"),
                    note = row.text("note"),
                ),
            )
        }
    }
}

/** 一张附在消息上的图片（D208）：元数据随消息来，字节用 `id` 单独取。 */
internal data class ChatImage(
    val id: String,
    val mime: String,
    val size: Long,
)

/** 一份附在消息上的文件（D337）：只给名字 / 类型 / 大小，内容在会话 `chat/` 里。 */
internal data class ChatFile(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
)

/** 断块（P4.1 / D67）的声明行：由 core 给，不由 UI 拼 `ID+块类+原因`。 */internal data class BrokenBlock(
    val id: String,
    val kind: String,
    val reason: String,
    val declaration: String,
)

/** 报错块（D648）：挂在助手消息末尾，不进上下文，点「已读」就删。 */
internal data class ChatErrorBlock(
    val id: String,
    val code: String,
    val text: String,
    val at: Long,
)

internal data class ChatUnit(
    val id: String,
    val kind: String,
    val closed: Boolean,
    val createdAt: Long,
    val messages: List<ChatMessage>,
    val broken: BrokenBlock?,
    /**
     * 这一条在压缩线上（D324）：仍然在库里、仍然能编辑，只是**不进请求**了。
     *
     * 界面必须标出来——"已经压走的东西还在列表里"如果不说，用户会以为模型还看得见它。
     */
    val compacted: Boolean = false,
) {
    val isToolPair: Boolean get() = kind == "tool_pair"
}

internal data class ChatPage(
    val sessionId: String,
    val units: List<ChatUnit>,
    /** 库里的总数：`units.size < total` 时就还有更早的没读（首屏只取最后 N 个）。 */
    val total: Int,
    val truncated: Boolean,
    /** 这一页下面还有更新的（D365）：位置键往下翻、迷你地图判断"到没到底"看它。 */
    val hasNewer: Boolean = false,
    /** 往下翻的游标（这一页最新那个单元的 seq）；`null` = 没有下一页。 */
    val nextAfter: Long? = null,
    /** 往上翻的游标（这一页最老那个单元的 seq）；`null` = 上面没有了。 */
    val nextBefore: Long? = null,
    /** 线上那段的摘要正文（D324）。没压过、或取不回来时是 null——不假装还在。 */
    val summary: String? = null,
    /** 生效的那条线的 id。删它 = 还原（原文一条都没删）。 */
    val dividerId: String? = null,
    /** 线上有几个单元：界面写"已移走 N 条"直接用它，不自己数。 */
    val covered: Int = 0,
    /** 摘要本身占多少 token：它每轮都发，算占用率时必须加进去（否则压完还显示满格）。 */
    val summaryTokens: Int = 0,
    /**
     * **全部**分界线（D445）：`compression` 是压缩线，`user` 是「清空上下文」那条。
     *
     * 以前只解析了 `divider`（生效的那一条，且只可能是压缩线），于是插了用户分界线之后
     * 库里有、界面上什么都没有——铁律 ② 踩线（用户 2026-11-29：「清空上下文看不到标记」）。
     */
    val dividers: List<ChatDivider> = emptyList(),
) {
    val isEmpty: Boolean get() = units.isEmpty()

    /** 压过没有：判据只有"有没有生效的线"，不看 `covered` 之类的派生值。 */
    val compacted: Boolean get() = dividerId != null
}

internal fun parseUnits(envelope: JSONObject): ChatPage {
    val items = envelope.optJSONArray("items") ?: JSONArray()
    val units = buildList {
        for (index in 0 until items.length()) {
            val unit = items.optJSONObject(index) ?: continue
            add(
                ChatUnit(
                    id = unit.text("id"),
                    kind = unit.text("kind", "turn"),
                    closed = unit.optBoolean("closed", true),
                    createdAt = unit.optLong("created_at", 0L),
                    messages = parseMessages(unit.optJSONArray("messages")),
                    broken = unit.optJSONObject("broken")?.let { block ->
                        BrokenBlock(
                            id = block.text("id"),
                            kind = block.text("kind"),
                            reason = block.text("reason"),
                            declaration = block.text("declaration", "这一段当时断了"),
                        )
                    },
                    compacted = unit.optBoolean("compacted", false),
                ),
            )
        }
    }
    val divider = envelope.optJSONObject("divider")
    return ChatPage(
        sessionId = envelope.text("session"),
        units = units,
        total = envelope.optInt("units_total", units.size),
        truncated = envelope.optBoolean("truncated", false),
        hasNewer = envelope.optBoolean("has_newer", false),
        nextAfter = envelope.optLong("next_after", 0L).takeIf { it > 0L },
        nextBefore = envelope.optLong("next_before", 0L).takeIf { it > 0L },
        // `has("summary")` 才算问过：原生那边给 null 是"取不到"，不是"空摘要"。
        summary = if (envelope.has("summary") && !envelope.isNull("summary")) {
            envelope.optString("summary", "")
        } else {
            null
        },
        dividerId = divider?.text("id"),
        covered = divider?.optInt("covered", 0) ?: 0,
        summaryTokens = divider?.optInt("summary_tokens", 0) ?: 0,
        dividers = parseDividers(envelope.optJSONArray("dividers")),
    )
}

/**
 * 一条分界线。
 *
 * `afterSeq` 是"线插在哪条消息之后"——界面据此把它画在两个单元**之间**，
 * 而不是像以前那样只画在列表顶上（顶上那一条回答的是"压过没有"，不是"线在哪"）。
 */
internal data class ChatDivider(
    val id: String,
    val afterSeq: Long,
    /** `user` = 清空上下文；`compression` = 压缩线（那条另有摘要与还原）。 */
    val kind: String,
    /** 线上有几个单元：画在线上那一行要写"上面 N 条不进请求"。 */
    val covered: Int,
)

private fun parseDividers(array: JSONArray?): List<ChatDivider> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.optString("id")
            if (id.isEmpty()) continue
            add(
                ChatDivider(
                    id = id,
                    afterSeq = row.optLong("after_seq", 0L),
                    kind = row.optString("kind", "user"),
                    covered = row.optInt("covered", 0),
                ),
            )
        }
    }
}

/** 端点报回来的一次用量（D442）。`null` 在 [ChatMessage.usage] 上表示"没拿到"。 */
internal data class UsageRow(
    val prompt: Long,
    val completion: Long,
    val cached: Long,
)

/** 读 `usage` 那一段。**只认 prompt 非零/非空**：补 0 会把 unknown 变成 0。 */
private fun parseUsage(row: JSONObject?): UsageRow? {
    if (row == null || row.isNull("prompt")) return null
    return UsageRow(
        prompt = row.optLong("prompt", 0L),
        completion = row.optLong("completion", 0L),
        cached = row.optLong("cached", 0L),
    )
}

private fun parseMessages(array: JSONArray?): List<ChatMessage> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val message = array.optJSONObject(index) ?: continue
            add(
                ChatMessage(
                    id = message.text("id"),
                    seq = message.optLong("seq", 0L),
                    role = message.text("role", "assistant"),
                    source = message.text("source", "history"),
                    content = message.text("content"),
                    tokens = message.optLong("tokens", 0L),
                    createdAt = message.optLong("created_at", 0L),
                    incomplete = message.optBoolean("incomplete", false),
                    locked = message.optBoolean("locked", false),
                    toolCalls = message.optInt("tool_calls", 0),
                    versionCount = message.optInt("version_count", 0),
                    versionActive = message.optInt("version_active", 0),
                    versionView = message.text("version_view", "raw"),
                    versionEdited = message.optBoolean("version_edited", false),
                    reasoning = message.text("reasoning").ifBlank { null },
                    toolArgs = parseToolArgs(message.optJSONArray("tool_call_args")),
                    images = parseImages(message.optJSONArray("images")),
                    files = parseFiles(message.optJSONArray("files")),
                    changes = parseChanges(message.optJSONArray("changes")),
                    error = message.optJSONObject("error")?.let { row ->
                        ChatErrorBlock(
                            id = row.text("id"),
                            code = row.text("code", "unknown"),
                            text = row.text("text"),
                            at = row.optLong("at", 0L),
                        )
                    },
                    usage = parseUsage(message.optJSONObject("usage")),
                    turnEnd = message.optBoolean("turn_end", false),
                ),
            )
        }
    }
}

/**
 * 读 `messages.changes`（D372）。
 *
 * 与 `TurnRepository.readChanges` 是**同一个形状**，但两处都要有：
 * 一个是"这一轮刚跑完"的回包，一个是"重开会话从库里读"。合并成一个函数会让
 * 其中一个多一次类型转换，而这段只有十几行。
 */
internal fun parseChanges(array: JSONArray?): List<ChangeRow> {
    if (array == null) return emptyList()
    val rows = ArrayList<ChangeRow>(array.length())
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: continue
        val path = row.optString("path", "")
        if (path.isEmpty()) continue
        rows += ChangeRow(
            path = path,
            created = row.optString("kind", "") == "created",
            added = row.optInt("added", 0),
            removed = row.optInt("removed", 0),
            diff = row.optString("diff", "").takeIf { it.isNotEmpty() },
        )
    }
    return rows
}
