package com.nmoi.agent.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 上下文那个安全阀报了什么（D90）。
 *
 * 为什么是结构、不是一句拼好的话：自动压缩（D326）要按 `trigger` 判"到绝对线了没有"，
 * 拿中文串去 `contains("absolute")` 是拿正则猜状态——跟多 Key 那次把 401 压成自然语言同一个毛病。
 */
internal data class CompressionSignal(val trigger: String, val action: String) {
    fun line(): String = "压缩信号 $trigger（$action）"
}

/** 一轮跑完之后，界面该知道的几件事（不做成"模型原文"，那是库里的活）。 */
internal data class TurnOutcome(
    val assistant: String?,
    val rounds: Int,
    val toolCalls: Int,
    val cancelled: Boolean,
    val finished: Boolean,
    /** 上下文到了绝对线（D90）提前停手：与"到了轮数上限"是两回事，文案要分开。 */
    val truncated: Boolean = false,
    /**
     * 轮数用尽（D541）：给过收尾那一轮，模型还是只给工具调用。
     *
     * 托管模式要按它判"能不能继续"——把它当成"说完了"会永远停不下来。
     * 默认 `max_rounds = 0`（不限制）时它不会出现。
     */
    val exhausted: Boolean = false,
    /** 这一轮真的动过 To-Do 清单没有（D541）：托管模式靠它判"有没有推进"。 */
    val todoTouched: Boolean = false,
    /** 模型这一轮请求停掉托管没有（D541）：`Watch action=stop`。 */
    val watchStop: Boolean = false,
    /** 这一轮真实烧掉的 token（D542）：无限托管的上限靠它累计。`0` = 端点没回。 */
    val tokens: Long = 0,
    /**
     * 这一轮带出来的托管令牌（D543）。空串 = 这一轮不是托管发的。
     *
     * 同一会话可能前后两轮都在托管里（用户在 `AfterTurn` 跑完之前又点了一次），
     * 收尾时靠它认出"我该清的是不是我的那一枚"。
     */
    val watchToken: String = "",
    val compression: CompressionSignal?,
    /** 连接中途断了（D327）：残文已经落库并标成没说完，界面要说的不是"到了绝对线"。 */
    val cut: String? = null,
    /** 这一轮模型真的改了几块消息内容（D177 / 0.14y）。`edits` 已经落库，消息区重读即可。 */
    val editedBlocks: Int,
    /** 想改但没写进去的块数（被锁定、内容没变、库拒绝）。有就一定要说。 */
    val failedEdits: Int,
    /** 这一轮预设注入了什么（给请求日志，不上界面）。 */
    val presetsLine: String,
    /** 超窗时撤回的那一份（D336 / D342）：一条工具输出，或者清单里几张图。 */
    val shrunk: ShrunkRow? = null,
    /** 这一轮落库后的锚点消息 id（`turn_regen` 的 `target`）：停止后问「留哪一版」要用它。 */
    val anchor: String? = null,
    /**
     * 这一轮改过的文件（D372）。**按路径 A–Z，core 已经排好**——这里不再排一次。
     *
     * 空列表 = 这一轮没改文件（只读工具、或命令没写东西）。界面那时不画变更卡片。
     */
    val changes: List<ChangeRow> = emptyList(),
) {
    /** 提示行那一句。用户要能一眼看出"它到底跑完了没有"。 */
    fun describe(): String {
        val length = assistant?.length ?: 0
        // 改了消息这件事必须出现在提示行：用户看到的是"某条旧消息变了"，
        // 不给一句话，那变化看着像自己眼花（铁律①的下一半：改完要能看出改掉了）。
        val edited = when {
            editedBlocks <= 0 -> ""
            else -> "，改了 $editedBlocks 处消息内容"
        }
        val failed = if (failedEdits > 0) "，$failedEdits 处没写进去（原因在日志）" else ""
        // 撤回过就必须说：用户看到的是"回答变短了"，而真正发生的是"有一段被换成了提醒"。
        val shrunkLine = shrunk?.let { row ->
            when (row.kind) {
                "context_image" -> "已把 ${row.name} 移出这一轮（${row.kb()} KB），要看再让模型调一次「查看媒体」"
                else -> buildString {
                    append("已撤回一条工具输出（${row.kb()} KB，约 ${row.tokens} token）")
                    row.path?.let { append("，原文在 $it") }
                    if (row.path == null) append("，没有留副本")
                }
            }
        }
        val text = when {
            // 停止（D252）：正文为空时**这一版没有落库**，措辞要说清，别让人以为存了个空壳。
            cancelled && length == 0 ->
                "已停止：这一轮没有正文，没有落版本（旧的那一版留着）"
            cancelled -> "已停止（这一轮留下的正文长度 $length$edited$failed）"
            // 断流（D327）：残文已经落库、标着没说完，所以要说的是"接着写"而不是"重来"。
            // 放在 `truncated` 前面：断流也会置 `truncated`，但那是"没说完"的老判据，
            // 界面上这句话得按真正的原因说。
            cut != null -> "连接断了（$cut）：已收到 $length 字，可以续话$edited$failed"
            // 这句以前写「轮数用尽，模型没收尾」——像在报错，其实是我自己设的上限。
            // 现在上限可调（D244），文案也要写清"这是上限、不是模型坏了"。
            // 两种"没做完"要分开说（D245）：到了上下文绝对线，还是（用户自己设的）轮数上限。
            truncated -> "上下文到了绝对线，这一轮提前停手（已存 $length 字$edited$failed）"
            !finished -> "到了工具轮数上限，模型还没收尾（已存 $length 字$edited$failed；" +
                "上限在 应用设置 → 工具轮数 里调，填 0 就是不限制）"
            else -> buildString {
                append("模型回了 $length 字")
                if (rounds > 1) append("，$rounds 轮")
                if (toolCalls > 0) append("，${toolCalls} 次工具调用")
                append(edited)
                append(failed)
                compression?.let { append("；${it.line()}") }
            }
        }
        return if (shrunkLine == null) text else "$text；$shrunkLine"
    }
}

/** 撤回记录（D336 / D342）：`kind` 是 `tool_output` 或 `context_image`。 */
internal data class ShrunkRow(
    val kind: String,
    val bytes: Long,
    val tokens: Int,
    val path: String?,
    val name: String,
) {
    fun kb(): String = ((bytes / 1024.0 * 10).toInt() / 10.0).toString()
}

/**
 * 发请求那一条路（D157：`turn_run` 接进 UI）。
 *
 * 三件事按顺序排好，缺一样就别发：
 *
 * 1. **用哪一套**——现读库里的"当前供应商"（[ProviderRepository.active]），
 *    不用界面上那份快照。设置页刚改完就发，发的必须是改过的。
 * 2. **带哪把钥匙**——[Vault] 现解一次。解不开就照发（本地端点常常不要钥匙），
 *    真被 401 打回来时错误会带着状态码，那时候才知道是钥匙的问题。
 * 3. **落库**——不用我们写：`run_session_turn` 第一步就把用户那句话存进去，
 *    再发请求。所以**失败时用户的话可能已经进库了**，这一点必须回给界面
 *    （[wasRequestSaved]），否则要么丢字，要么重复发两条一样的话。
 */
/**
 * 这个会话欠着什么（D323）。
 *
 * 两样分开存：摘要是"下次请求会先补"的东西，消息生成是"这一条还没说完"。
 * 它们清掉的方式不一样（前者做完就没，后者要续话），所以不能合成一个数。
 * **都不进上下文**：界面上看得见，模型那边一个字没有。
 */
internal data class Interrupts(
    val summaries: Int = 0,
    val incomplete: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = summaries == 0 && incomplete.isEmpty()
}


/**
 * 这一轮要进上下文的技能块（D444）：**只有 name + description**。
 *
 * 全文不进上下文——模型知道有这么个技能，需要时自己去读 `SKILL.md`（D80 的约定）。
 * 拼法在 core（`nmoi_skills_block_json`）：那几句措辞必须与 `context_block` 同一份，
 * 界面另拼一遍迟早两边不一样。
 *
 * 读不出来就给 null（不发这一段），并把原因写进日志：技能是可选的，
 * 它坏了不该让整轮发不出去。
 */
internal suspend fun skillsBlock(context: android.content.Context): String? {
    val root = java.io.File(context.filesDir, "skills")
    if (!root.isDirectory) return null
    val useAll = ToolingRepository.skillsUseAll(context)
    val picked = ToolingRepository.skillsPicked(context).toList()
    if (!useAll && picked.isEmpty()) return null
    // 描述截断（D554）：0 = 不截断，是默认档。这个数只有界面知道（SharedPreferences），
    // core 收的是一个数，不认识 Android 的偏好存法。
    return NmoiFfi.skillsBlock(
        root = root.absolutePath,
        useAll = useAll,
        names = picked,
        descriptionChars = AppSettings.skillDescriptionChars(context),
    )
        .onFailure { NLog.w("Skills", "技能块拼不出来：${it.message}") }
        .getOrNull()
        ?.text("text")
        ?.takeIf { it.isNotBlank() }
}

/**
 * 这一轮的模型该用哪份词表（D492）。`null` = 没有条目命中，core 退回 tiktoken 那一级。
 *
 * 匹配规则在 [TokenizerProfiles.pick]（纯逻辑、有单测），这里只做两件事：
 * 把条目按顺序喂进去、把命中的那一份换成**绝对路径**。
 *
 * 文件不在也算没命中：索引里记着 `bytes > 0`，但用户可能从文件管理器里删了它。
 * 那种情况下退回**随包带的 1017 词表**（D496），不该让这一轮发不出去。
 * 只有连那份都读不出来（assets 没打进来 / 拷不出来）才返回 null，退回 tiktoken。
 */
internal data class TokenizerChoice(
    /** 绝对路径。`null` = 这一轮没有可用的词表，core 退回 tiktoken（L1）。 */
    val path: String?,
    /** 上面那份是**随包带的兜底词表**（D496）：绝对线判定要给它留一点余量。 */
    val builtin: Boolean,
) {
    companion object {
        val NONE = TokenizerChoice(null, false)
    }
}

internal suspend fun tokenizerChoice(context: Context, modelId: String): TokenizerChoice {
    val pick = TokenizerProfiles.pick(modelId, TokenizerProfileStore.load(context))
    if (pick is TokenizerPick.Profile) {
        val file = TokenizerProfileStore.file(context, pick.profile.id)
        if (file.isFile && file.length() > 0L) {
            return TokenizerChoice(file.absolutePath, builtin = false)
        }
        // 索引里还记着，文件被用户从文件管理器删掉了：往后落到兜底。
        NLog.w("Token", "「${pick.profile.name}」的词表文件不在了：退回内置词表")
    }
    val builtin = BuiltinTokenizer.ensure(context) ?: return TokenizerChoice.NONE
    return TokenizerChoice(builtin.absolutePath, builtin = true)
}

internal object TurnRepository {
    suspend fun send(
        context: Context,
        databasePath: String,
        sessionId: String,
        text: String,
        /** 图片（D208）：`[{mime,data}]`，core 会把它们挂在这一轮新落的那条用户消息上。 */
        images: List<PendingImage> = emptyList(),
        /** 文件（D337）：`[{name,mime,data}]`，core 落盘到会话 `chat/`，正文一个字不加。 */
        files: List<PendingFile> = emptyList(),
        /** 托管令牌（D543）：这一轮是托管发的时候带上，原样随结果回传。空 = 用户发的。 */
        watchToken: String = "",
        /**
         * 这一轮是**程序替用户发的**（D546）：托管或定时任务。
         *
         * 与 [watchToken] 分开：那个是崩溃对账用的令牌（只有托管那一支有），
         * 这个是来源标记——定时任务也要置它，而它没有令牌。
         * 置了之后那条用户消息落 `source = watch`，界面上有左侧竖线。
         */
        programmatic: Boolean = false,
        /**
         * 这次发送的请求 id（D632）：core 落用户消息时记下来，失败之后按它查
         * "这一轮那句话落库没有"。空 = 不记（界面那条路都会给）。
         */
        requestId: String = "",
    ): Result<TurnOutcome> = runTurn(
        context = context,
        databasePath = databasePath,
        sessionId = sessionId,
        decorate = { config ->
            config.put("user_text", text)
            if (watchToken.isNotEmpty()) config.put("watch_token", watchToken)
            if (programmatic) config.put("programmatic_user", true)
            if (requestId.isNotEmpty()) config.put("request_id", requestId)
            if (images.isNotEmpty()) {
                val array = org.json.JSONArray()
                for (image in images) {
                    array.put(
                        org.json.JSONObject()
                            .put("mime", image.mime)
                            .put("data", image.data),
                    )
                }
                config.put("images", array)
            }
            if (files.isNotEmpty()) {
                val array = org.json.JSONArray()
                for (file in files) {
                    array.put(
                        org.json.JSONObject()
                            .put("name", file.name)
                            .put("mime", file.mime)
                            .put("data", file.data),
                    )
                }
                config.put("files", array)
            }
        },
        invoke = { config -> NmoiFfi.turnRun(config) },
        parse = { envelope -> parse(envelope) },
    )

    /**
     * 重试 / 续话（0.15h / D185）：**前缀重发**，不新增用户消息。
     *
     * `upTo` = 发出去的最后一条消息（含），`target` = 结果落成哪条助手消息的新版本。
     * 两个都由界面按"段"算好再传（段首 = 最后一个分界线之后）：core 那条路只认 id，
     * 替它猜的后果是"重试把别的段也发了"或者"新版本落在一条不相干的消息上"。
     */
    suspend fun regen(
        context: Context,
        databasePath: String,
        sessionId: String,
        upTo: String,
        target: String?,
        allowNewVersion: Boolean,
        /**
         * 续话（D193）：落库的正文接在 `target` 现在的正文后面；`false` = 重试（整段换掉）。
         *
         * `target` 为空时这一项没有意义（落的是新消息），所以只在有 target 时才发出去。
         */
        append: Boolean = false,
        /**
         * 这一轮走 SSE（D227）：增量进 native 的 partial 表，界面轮询 `turn_busy`
         * 把正文**就地**画在目标消息上。默认开——重试与发送用同一条路，
         * 不再有"发送逐字长、重试只能干等"这种两套行为。
         */
        stream: Boolean = true,
        /**
         * 重试落在哪儿（D284）：`in_place` = 只换 `target` 这一条，后面的消息不动；
         * 空 = 整轮替换（跟以前一样）。只有重试"不是最新"的那条时才会传 `in_place`。
         */
        regenScope: String? = null,
    ): Result<TurnOutcome> = runTurn(
        context = context,
        databasePath = databasePath,
        sessionId = sessionId,
        decorate = { config ->
            config.put("up_to", upTo).put("allow_new_version", allowNewVersion)
            config.put("stream", stream)
            if (append) config.put("append", true)
            regenScope?.let { config.put("regen_scope", it) }
            target?.let { config.put("target", it) }
        },
        invoke = { config -> NmoiFfi.turnRegen(config) },
        parse = { envelope -> parseRegen(envelope) },
    )

    /**
     * 一轮请求的公共部分：现读助手 / 供应商 / 模型、带钥匙、绑工作区、拼配置、调 FFI、收尾。
     *
     * **为什么抽出来**：`turn_run` 与 `turn_regen` 要的是同一份配置（core 那边就是同一个
     * `parse_config`）。两份各拼一遍，迟早一边加了 `thinking`、另一边忘了——那种错不报错，
     * 只会让"重试"发出去的东西和"发送"不一样。
     *
     * `parse` 由调用方给：两条 FFI 的返回形状不同（`turn_json` 带 `report`/`edits`/`presets`，
     * `regen` 是平的 `{text, rounds, target, appended}`），在这里统一解释就等于把两份口径揉成一份。
     */
    private suspend fun runTurn(
        context: Context,
        databasePath: String,
        sessionId: String,
        /** 往基础配置上补这一轮特有的字段。 */
        decorate: (JSONObject) -> Unit,
        invoke: suspend (JSONObject) -> Result<JSONObject>,
        parse: (JSONObject) -> TurnOutcome,
    ): Result<TurnOutcome> = withContext(Dispatchers.IO) {
        // 用哪一套由**助手**决定（D161）：供应商页只是目录，不再有"当前"。
        val assistant = AssistantRepository.current(databasePath)
            .getOrElse { return@withContext Result.failure(it) }
        if (!assistant.isRunnable) {
            return@withContext Result.failure(
                NmoiFfiException(
                    "no_model",
                    "还没选模型：聊天页顶部的模型条里挑一个（供应商先要在设置里配好）",
                ),
            )
        }
        val provider = ProviderRepository.load(databasePath, assistant.providerId)
            .getOrElse { return@withContext Result.failure(it) }
        // **不回退**（用户 2026-11-01 定的）：助手指着的那个模型不在了，就报错。
        //
        // 以前这里是 `?: provider.model`，也就是"悄悄换成本供应商的第一个模型"——
        // 用户看到的是"未选择模型"，发出去的却是别人的请求；那种错花的是他的钱，
        // 而且他没有任何办法发现。宁可发不出去。
        val model = provider.models.firstOrNull { it.id == assistant.modelId }
        if (model == null) {
            return@withContext Result.failure(
                NmoiFfiException("no_model", "未选择模型，无法发送消息"),
            )
        }
        val temperature = assistant.temperature ?: model.temperature
        val maxTokens = assistant.maxTokens ?: model.maxTokens
        // 子 AGENT（D645）：启用中的那几个随这一轮下发；空的就不发（FFI 那边没有名单 = 不开）。
        val subAgents = AssistantRepository.turnSubAgents(context, databasePath)

        // 统一出口（D644）：端点解析 + 模型自定义 > 端点自定义 > 供应商级。
        // 挑出来的池 key `id` 留着——401/403 回来时要标的就是这一把（D315）。
        val wire = ProviderWire.of(context, provider, model.id)
        if (wire == null) {
            return@withContext Result.failure(
                NmoiFfiException(
                    "no_endpoint",
                    "模型「${model.id}」没有可用的端点：这个供应商开着多端点，但没有端点能接它",
                ),
            )
        }
        val key = wire.apiKey
        // 只记"有没有"，不记内容也不记长度：长度也是信息。
        NLog.i(
            "Turn",
            "会话 $sessionId 发往 ${provider.id}（${wire.kind}）模型 ${model.id} 带钥匙=${key != null}",
        )

        // 工作区：先建目录再绑。绑不上不是这一轮的致命错误——文件工具与命令不可用而已，
        // 聊天本身还能继续（所以只记一条日志，不中断）。
        //
        // 工具根是**助手绑的那个工作区**（D234）：用户建的、可复用、天生共享。
        // 会话自己的东西（附件、工具产物）在 `sessions/<id>/chat`，容器里是 `/chat`，
        // 由 `envir` 那段单独绑进去——它不是工具根。
        // 会话可以覆盖助手绑的那个（D271）：`null` = 跟助手。
        // 读不到（库还没建）就退回助手那一份——聊天不该因为一个工作区读不出来就发不出去。
        val override = if (sessionId.isNotBlank()) {
            ConversationRepository.workspaceOf(databasePath, sessionId)
        } else {
            null
        }
        val bound = WorkspaceRepository.resolveRef(context, override ?: assistant.workspaceId)
        val workspace = ToolingRepository.open(context, bound.dir)
        if (workspace.isFailure) {
            NLog.w("Turn", "工作区绑不上：${workspace.exceptionOrNull()?.message}")
        }
        val nativeShell = ToolingRepository.nativeShell(context) && workspace.isSuccess
        // 安全页那三样一次读定：分开读会在中途被改出两套答案（D331 的老坑）。
        val guard = SecurityRepository.guard(context)
        try {
            withStorageHandle(databasePath) { handle ->
                // 隔离环境（D172）：**装好了 + 开关开着**才把坐标交给 core。
                // 只给一半（开关开着但没装）会让模型看到一个"声明了但一调就失败"的工具，
                // 所以这里两个条件都满足才发，界面上也照这个口径显示。
                // 自检没过同样不发：容器起不来的话，每一条命令都只会带一句看不懂的错回来。
                val envir = if (ToolingRepository.envirShell(context)) {
                    EnvirRepository.installed(context)
                        ?.takeIf { it.health != EnvirRepository.Health.NeedsRepair }
                } else {
                    null
                }
                val config = JSONObject()
                    .put("storage", handle)
                    .put("session", sessionId)
                    .put(
                        "provider",
                        ProviderWire.providerJson(provider.id, wire),
                    )
                    .put("model", model.id)
                    .also { row -> if (subAgents.length() > 0) row.put("sub_agents", subAgents) }
                    // 词表（D492）：用户导入的 `tokenizer.json` 里，按条目顺序第一个命中的那份。
                    //
                    // 匹配在界面做，core 只收**一个绝对路径**——两边各判一次规则迟早不一致，
                    // 而"用错了词表"不报错，只是所有数字悄悄偏一截。
                    //
                    // 没命中就落到随包带的 1017 那份（D496），并带一位 `tokenizer_builtin`；
                    // 连那份都读不出来才不发字段，core 退回 tiktoken（L1），数字照常有、级别低一档。
                    .also { row ->
                        val choice = tokenizerChoice(context, model.id)
                        choice.path?.let { path -> row.put("tokenizer", path) }
                        // 一句"这是兜底那份"（D496）：core 靠它决定绝对线要不要多留余量。
                        if (choice.builtin) row.put("tokenizer_builtin", true)
                    }
                    // 工作区句柄 0 = 没绑（FFI 那边 `optional_u64(...).filter(|id| *id != 0)` 会忽略它）。
                    .put("workspace", workspace.getOrNull() ?: 0L)
                    .put("native_shell", nativeShell)
                    // 跨会话只读（D295）：默认关；关着时 `Session-Files` 不声明。
                    .put("cross_session", ToolingRepository.crossSession(context))
                    // 安全页那三样（D329 / 0.17g）：一次读进来，四个值同源。
                    // 关掉询问 = 能力开关一开就全放行；自建的名字命中也先问一句。
                    .put("shell_ask", guard.ask)
                    .put("shell_blacklist", guard.blacklist)
                    .put("shell_off_groups", org.json.JSONArray(guard.offGroups))
                    .put("shell_extra", org.json.JSONArray(guard.extra))
                    // 面板上关掉的工具（0.17e）：core 只负责"不声明"。
                    // 工作区那一级（D394）在这里并进来：两级取**并集**，任何一级关掉就不声明。
                    // 取并集而不是取交集，是因为"关掉"在两级里的语义相同——都是"别声明它"；
                    // 交集会让"工作区关了、会话开着"变成开着，那是"再放一道"，与设计相反。
                    .put(
                        "tools_off",
                        org.json.JSONArray(
                            (ToolingRepository.toolsOff(context) +
                                ToolingRepository.workspaceToolsOff(context, bound.id)).distinct(),
                        ),
                    )
                    // MCP（D506）：启用且探到过工具的服务器，连清单一起递进去。
                    // core 只接、不连——声明时连一次会让"声明出去了、其实连不上"变成常态。
                    .also { row ->
                        val mcp = McpRepository.turnJson(context)
                        // 网络搜索（D521）：它是**内置通道**，不在 mcp.json 里，
                        // 但递进 core 的形状与一台 MCP 服务器完全一样（id `web`），
                        // 所以模型看到的是 `mcp__web__<对面工具>`，落库也走同一条工具块的路。
                        SearchRepository.turnSpec(context)?.let { mcp.put(it) }
                        if (mcp.length() > 0) row.put("mcp", mcp)
                    }
                    // 语音现状（0.17c）：`Voice-Caps` 只读这一段。没配就不发——
                    // core 那边"没这一段"= 不声明这个工具。
                    .also { row -> VoiceRepository.turnJson(context)?.let { row.put("voice", it) } }
                    // 唱歌开关（D637）：`Speak` 的 `sing` 那一支要它，默认关。
                    .put("sing", ToolingRepository.sing(context))
                    // 代码托管凭据（D549）：`[{forge, token, allow_write}]`。
                    // 没配就不发——core 那边空表等于"两个工具都回'还没配'"。
                    //
                    // 这一份明文只活到 FFI 收走为止：core 立刻包进 `SecretHandle`。
                    .also { row -> ForgeRepository.turnArray(context)?.let { row.put("forge", it) } }
                    // 思考强度：**跟着模型走**（D435）。模型那一格优先，老数据退回助手行上那一份。
                    .put(
                        "thinking",
                        ModelPrefs.resolveThinking(
                            context,
                            assistant.providerId,
                            assistant.modelId,
                            assistant.thinking,
                        ),
                    )
                    // 速度（D402）：空 = 一个字段都不注。写进去的 wire 值由 FFI 按端口再判一次。
                    .put("speed", assistant.speed)
                    // 结构化工具声明（D537）：模型编辑页「工具」那一格。
                    //
                    // 三态原样递过去：`null`（没数据）**不发字段**，core 按老路发 `tools`。
                    // 只有用户明确填了"不支持"，core 才把工具说明渲染进提示词、不发 `tools`。
                    // 这里把 `null` 也塞进去的话，等于替用户回答了一次他还没回答的问题。
                    .also { row -> model.tools?.let { row.put("supports_tools", it) } }
                    // 供应商侧内置工具（D552）：三态里只有"明确允许"才发。
                    // `null`（不知道）与 `false` 都不发——替用户开一个会花钱的搜索，
                    // 与替他关掉一样，都是替他回答了他没回答的问题。
                    .also { row -> if (model.builtinTools == true) row.put("builtin_tools", true) }
                    // 远程图片链接（D552）：只有明确允许才发。
                    // 关着时 core 那边 MCP 返回的图片链接不进上下文——这一位就是那个开关。
                    .also { row -> if (model.sendRemoteImages == true) row.put("remote_images", true) }
                    .also { row ->
                        envir?.let {
                            // **顺序**（D549）：先把网关起好，再拼 envir。
                            //
                            // 反过来的话，`EnvirConfig.json` 里写的 `gitconfig` 会带着
                            // **上一次**那个端口（或者干脆没有），而容器里 git 一连就失败。
                            // 网关起不来不是致命错误：容器照跑，只是里面的 git 用不了托管平台。
                            if (ForgeRepository.turnArray(context) != null) {
                                runCatching { ForgeRepository.startGateway(context) }
                            }
                            row.put("envir", EnvirConfig.json(context, it, sessionId))
                        }
                    }
                    // 预设（0.14t / D178）：原文从包里读，用户改过的那份由 core 从库里读。
                    // 过滤按"这一轮真的声明了哪些工具"算，**由 core 算**——
                    // 界面这边只负责把原文递进去。
                    // 流式（0.15n）：开着，界面才能"边收边画"。
                    // FFI 那边不认识这个字段就当没开——二进制与界面版本错开时不会炸。
                    .put("stream", assistant.stream)
                    .put("presets", PresetRepository.assetsText(context))
                    .put("now_ms", System.currentTimeMillis())
                    // 失败自动重试（D513）：默认关；开着时 core 按出厂那张表等一会儿再发。
                    .put("retry", AppSettings.retrySpec(context))
                    // 工具轮数上限（D244）：安全阀，不是产品决定。用户在应用设置里能调。
                    .put("max_rounds", AppSettings.maxRounds(context))
                    // 上下文媒体上限（D248 / D526）：四类各算各的——图 20、视频 / 音频各 4。
                    .put("image_limit", AppSettings.imageLimit(context))
                    .put("video_limit", AppSettings.videoLimit(context))
                    .put("audio_limit", AppSettings.audioLimit(context))
                    .put("image_mode", AppSettings.imageMode(context))
                    .put("image_temp_limit", AppSettings.imageTempLimit(context))
                    .put("media_total_mb", AppSettings.mediaTotalMb(context))
                    .put("block_unrelated_sessions", AppSettings.blockUnrelatedSessions(context))
                    .also { row ->
                        maxTokens?.let { row.put("max_tokens", it) }
                        temperature?.let { row.put("temperature", it) }
                    }
                    .also { row ->
                        // 模型编辑页（D201 第四片）那三样真的接进请求：
                        // 自定义 Header / 自定义 Body / 推理方言与档位。
                        //
                        // 空值一律不发：FFI 那边把"没这个字段"当"用默认"，
                        // 发一个空数组/空串反而要它多判一次（两份规矩，迟早不一致）。
                        val keptHeaders = model.headers.filter { it.name.isNotBlank() }
                        if (keptHeaders.isNotEmpty()) {
                            row.put(
                                "headers",
                                JSONArray().apply {
                                    keptHeaders.forEach { header ->
                                        put(
                                            JSONObject()
                                                .put("name", header.name.trim())
                                                .put("value", header.value),
                                        )
                                    }
                                },
                            )
                        }
                        // 自定义 Body：按行填的 key → JSON 值，在这里拼成一个对象再发。
                        // FFI 那边收的仍是**字符串**（它自己解析、自己拦保留键），
                        // 所以这里只负责把字面量拼对；填坏的行在保存时已经拦过了。
                        val bodyRows = model.bodyFields.filter { it.name.isNotBlank() }
                        if (bodyRows.isNotEmpty()) {
                            val body = JSONObject()
                            bodyRows.forEach { field ->
                                val parsed = runCatching {
                                    org.json.JSONTokener(field.value).nextValue()
                                }.getOrNull()
                                if (parsed != null) body.put(field.name.trim(), parsed)
                            }
                            if (body.length() > 0) row.put("body", body.toString())
                        }
                        if (model.reasoningDialect.isNotBlank()) {
                            row.put("thinking_field", model.reasoningDialect)
                        }
                        // 按档位的整段 JSON（D540）：原文递进去，core 那边解析并校验。
                        //
                        // 界面**不**在这里解析一遍：那是第二个"我以为它是什么意思"，
                        // 而两处对不上时，用户看到的是"填了没生效"。
                        if (model.thinkingTiers.isNotEmpty()) {
                            val tiers = JSONObject()
                            model.thinkingTiers.forEach { (key, body) -> tiers.put(key, body) }
                            row.put("thinking_tiers", tiers)
                        }
                        if (model.efforts.isNotEmpty()) {
                            row.put("thinking_efforts", JSONArray(model.efforts))
                        }
                        model.allowDisable?.let { row.put("thinking_allow_disable", it) }
                        if (model.defaultEffort.isNotBlank()) {
                            row.put("thinking_default", model.defaultEffort)
                        }
                        // 回传加密思维链（D592）：默认开；关掉之后签名一个都不发。
                        row.put("replay_encrypted", model.replayEncryptedReasoning)
                        // 发送历史思考（D593）：默认开，关掉之后历史思考在发送前清掉。
                        row.put("send_history_reasoning", model.sendHistoryReasoning)
                    }
                    .also { row ->
                        // 压缩判据（D90）：窗口来自**这个模型**填的 `contextWindow`。
                        //
                        // 以前这一条从来没传过——core 那边 `config.budget` 一直是 `None`，
                        // 于是"压缩判据"一次都没评估过，用户填的窗口也就等于没填。
                        // 没填 = 不评估：宁可不压，也不要按一个猜出来的数去压。
                        //
                        // 模型没填窗口就按「应用设置」里的默认值算（用户 2026-10-31 定的）：
                        // 不填也得有判据，否则"压缩"这件事在界面上永远不发生。
                        val window = (model.contextWindow ?: AppSettings.defaultContextWindow(context))
                            .coerceAtLeast(1)
                        row.put(
                            "budget",
                            JSONObject()
                                .put("window", window.toLong())
                                .put(
                                    "reserve_output",
                                    AppSettings.reserveOutput(context)
                                        .takeIf { it > 0 }
                                        ?: reserveOutput(maxTokens, window),
                                )
                                // 两条线（D274）：用户在 应用设置 → 压缩 里能改。
                                .put("suggest", AppSettings.suggestLine(context))
                                .put("absolute", AppSettings.absoluteLine(context)),
                        )
                    }

                // 系统提示词（D435 / D444）：全局那段 → 这个助手自己的那段 → **技能块**。
                // 空着一律不发——发一个空 system，有的上游会把它当成"清空系统提示"。
                //
                // 技能块排最后：它讲的是"有哪些能力可用"，属于能力说明，
                // 排在用户的设定之后读起来才顺；而它随时会因为勾选变化，
                // 放在前面会打掉更多前缀缓存。
                .also { row ->
                    val skills = skillsBlock(context)
                    PromptVars.compose(
                        null,
                        AppSettings.globalSystem(context),
                        PromptVars.compose(assistant.system, skills, null),
                    )?.let { text ->
                        row.put(
                            "system",
                            PromptVars.fillAssistant(text, context, assistant.name, assistant.modelId),
                        )
                    }
                }
                // 世界书（D280）：整份 JSON 递进去，core 那边按关键词激活、按位置注入。
                // 没导入就不发这个字段——省一次解析，也省得 core 判空串。
                .also { row ->
                    val text = LorebookStore.text(context)
                    if (text.isNotBlank()) {
                        // 真正生效的是**助手身上那一份**（2026-11-08 三层语义）：
                        // 册级开关只管"显示在＋里"，用户勾过的那几册才参与注入。
                        // 空集 = 一册都不带（2026-11-10 起，没有"没设置过就全带"那一档）。
                        val filtered = LorebookStore.filterBy(LorebookStore.parse(text), assistant.lorebooks)
                        row.put("lorebook", filtered.toString())
                    }
                }
                // 作者注释与示例消息（D547 / D554）：整段 JSON 递进去，core 那边决定插在哪儿。
                //
                // 三态（D554）：会话**没有**自己那一份 → 用助手那份（跟随）；
                // 会话有 → 用会话那份（覆盖，别的会话不受影响）；会话有但内容空 →
                // **一个字都不发**（关掉，不是退回助手）。判据只有两样：有没有那个 key、
                // 文档里内容空不空（`effectiveAnnotations` 一处实现）。
                //
                // 为什么是整段而不是拆成几个字段：core 的 `Annotations` 是一个结构体，
                // 拆开发等于把"这两样总是一起算"这件事在协议层抹掉，而调用点会有一半
                // 传默认值。没配就一个字都不发——core 那边 `None` 与"空内容"是同一个意思，
                // 但少发一次解析、也少一个能填错的字段。
                .also { row ->
                    val source = ConversationAnnotations.loadOn(handle, sessionId)
                    effectiveAnnotations(source, assistant.annotations)?.let { chosen ->
                        row.put("annotations", chosen.toJson())
                    }
                }
                // 预设对话信息（D640）：助手身上那一份，没配就不发。
                .also { row ->
                    if (assistant.presetMessages.isNotEmpty()) {
                        row.put("preset_messages", presetMessagesJson(assistant.presetMessages))
                    }
                }
                // 发送时间后缀（D642）：只改发出去的那一份，库里的正文不动。
                .also { row ->
                    if (AppSettings.appendSendTime(context)) {
                        val now = java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        row.put("user_time_suffix", "\n\n[发送时间：$now]")
                    }
                }
                // 索引摘要（D322）：降级过的块要写一行索引，走「摘要」这个角色指定的模型。
                // 没指定就不发这一块——那时标记只是一行标记，原文照样在 /archive 里（D317）。
                .also { row -> summaryJson(context, databasePath)?.let { row.put("summary", it) } }
                // 上下文管理档位（D576）：会话覆盖优先，否则全局默认。
                // 判据只有一处（`effectiveContextMode`）——两处各判一次就会出现
                // "面板写模式三、发出去是模式一"。
                .put(
                    "context_mode",
                    effectiveContextMode(
                        ConversationContextMode.loadOn(handle, sessionId),
                        AppSettings.contextMode(context),
                    ),
                )
                // 工具描述（D577）：只有"启用"才把这个开关打开。
                // 禁用与"仅自己可见"都是 false——两者对请求的影响相同。
                .put(
                    "tool_notes",
                    sendsNoteToModel(
                        effectiveNoteState(
                            ConversationNoteState.loadOn(handle, sessionId),
                            AppSettings.noteState(context),
                        ),
                    ),
                )
                .put(
                    "router",
                    JSONObject()
                        .put("small", AppSettings.routerValue(context, "context.router.small", AppSettings.DEFAULT_ROUTER_SMALL))
                        .put("large", AppSettings.routerValue(context, "context.router.large", AppSettings.DEFAULT_ROUTER_LARGE))
                        .put("huge", AppSettings.routerValue(context, "context.router.huge", AppSettings.DEFAULT_ROUTER_HUGE))
                        .put("head", AppSettings.routerValue(context, "context.router.head", AppSettings.DEFAULT_ROUTER_HEAD))
                        .put("tail", AppSettings.routerValue(context, "context.router.tail", AppSettings.DEFAULT_ROUTER_TAIL)),
                )

                // 这一轮特有的字段（`user_text` / `up_to` + `target`…）在基础配置之后加。
                decorate(config)

                invoke(config)
                    .map { envelope -> parse(envelope) }
                    .onSuccess { outcome ->
                        NLog.i(
                            "Turn",
                            "完成：rounds=${outcome.rounds} tool=${outcome.toolCalls} " +
                                "finished=${outcome.finished} cancelled=${outcome.cancelled} " +
                                "长度=${outcome.assistant?.length ?: 0}",
                        )
                        // 预设（0.14t）：注入了哪几条、版本多少——用户要这个位置。
                        // 一条都没注入也要说（"没注入"与"注入了但没显示"是两件事）。
                        NLog.i("Preset", outcome.presetsLine)
                    }
                    .onFailure { error ->
                        NLog.w("Turn", "失败：kind=${(error as? NmoiFfiException)?.kind} ${error.message}")
                        // 401/403 = 这把钥匙不行（D315）：标上，下一轮换一把。
                        val refused = (error as? NmoiFfiException)?.status?.takeIf { it == 401 || it == 403 }
                        if (refused != null) {
                            val scope = wire.poolScope
                            val keyId = wire.poolKeyId
                            if (scope != null && keyId != null) {
                                KeyPool.markError(context, scope, keyId)
                            }
                        }
                    }
            }
        } finally {
            workspace.getOrNull()?.let { ToolingRepository.close(it) }
        }
    }

    /**
     * 这个会话欠着什么（D323）：`summaries` = 索引待补几条，`incomplete` = 没说完的消息 id。
     *
     * 读不出来就当"没有"：标记是提醒，不该因为它读失败就挡住发消息。
     */
    suspend fun interrupts(databasePath: String, sessionId: String): Interrupts =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.storageInterrupts(handle, sessionId).map { envelope ->
                val ids = ArrayList<String>()
                envelope.optJSONArray("incomplete")?.let { array ->
                    for (index in 0 until array.length()) {
                        array.optString(index).takeIf { it.isNotBlank() }?.let { ids.add(it) }
                    }
                }
                Interrupts(summaries = envelope.optInt("summaries", 0), incomplete = ids)
            }
        }.getOrElse { Interrupts() }

    /**
     * 索引摘要那一段配置（D322）。
     *
     * 「摘要」这个角色指定了模型才发：没指定 = 这一轮不写索引。抄的是
     * `RoleRunner.complete` 那套（多 Key 从池里挑、单 Key 读那一个文件、思考档位跟着角色走），
     * 只是这次请求由 core 自己发，所以配置得界面上先拼好递下去。
     *
     * 全局系统提示词（D318）也带上：它管的是"所有角色"，摘要是一个角色。
     */
    private suspend fun summaryJson(context: Context, databasePath: String): JSONObject? {
        val (provider, model) = RoleRunner.target(context, databasePath, ModelRole.Summary)
            ?: return null
        val wire = ProviderWire.of(context, provider, model) ?: return null
        return JSONObject()
            .put("provider", ProviderWire.providerJson(provider.id, wire))
            .put("model", model)
            .also { row ->
                val thinking = AppSettings.roleThinking(context, ModelRole.Summary.key)
                if (thinking.isNotBlank()) row.put("thinking", thinking)
            }
            .also { row ->
                // 三层拼在一处（D328）：脚手架在 core 里（不许动，`parse_lines` 靠那个格式），
                // 这里给的是"全局那段 + 摘要自己那段"。拼完再填站位字符串。
                val composed = PromptVars.compose(
                    null,
                    AppSettings.globalSystem(context),
                    AppSettings.roleSystem(context, ModelRole.Summary.key),
                )
                composed?.let { text ->
                    row.put("system", PromptVars.fill(text, PromptVars.values(context, ModelRole.Summary)))
                }
            }
    }

    /**
     * 给输出留多少位置：优先用模型填的最大输出，没有就按窗口的四分之一，夹在 1024–8192。
     *
     * 压太狠（留太多）会让上下文剩不下多少；留太少则模型可能写一半被截断。
     * 这个区间是"能正常答完一段话"的经验值。
     */
    private fun reserveOutput(maxTokens: Int?, window: Int): Long {
        val base = maxTokens ?: (window / 4)
        return base.coerceIn(1024, 8192).toLong()
    }

    /** 点"停止"。没在跑不算失败：`cancelled:false` 只说明它已经收尾了。 */
    suspend fun cancel(sessionId: String): Result<Boolean> =
        NmoiFfi.turnCancel(sessionId).map { envelope -> envelope.optBoolean("cancelled", false) }

    /**
     * 这一轮失败之后：这次发送的那条用户消息到底进库没有？（D632）
     *
     * 判据是**请求 id**（core 落用户消息时记的 `turn_requests` 那张表），不是正文：
     * 同一句话发第二遍、或者上一轮恰好也是这句时，正文比得上但这一轮其实没落库，
     * 界面就不会把字还回输入框——那句话就这么没了。
     *
     * 读不出来就保守当成"没存"——宁可让用户看到重复的一句话，也不要让他以为存了其实丢了。
     */
    suspend fun wasRequestSaved(databasePath: String, requestId: String): Boolean {
        if (requestId.isBlank()) return false
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.requestSaved(handle, requestId)
                .map { envelope -> envelope.optBoolean("saved", false) }
        }.getOrDefault(false)
    }

    /**
     * `turn_regen` 的信封是平的：`{text, reasoning, target, appended, rounds, tool_calls, finished}`。
     *
     * 和 `turn_json` 的形状不一样（那个包着 `report` / `assistant` / `edits` / `presets`），
     * 所以不能共用 [parse]——硬套会得到"回了 0 字、0 轮"这种一声不响的错。
     */
    private fun parseRegen(envelope: JSONObject): TurnOutcome {
        val landed = envelope.text("target")
        val appended = envelope.text("appended")
        NLog.i(
            "Turn",
            "前缀重发完成：rounds=${envelope.optInt("rounds", 0)} " +
                "落版本=${landed.ifEmpty { "没给 target" }} 新增=${appended.ifEmpty { "无" }}",
        )
        return TurnOutcome(
            assistant = envelope.text("text").takeIf { it.isNotEmpty() },
            rounds = envelope.optInt("rounds", 0),
            toolCalls = envelope.optInt("tool_calls", 0),
            anchor = landed.ifEmpty { null },
            // 这两个字段以前没读：`finished=false` 一律被读成"到了轮数上限"，
            // 于是"用户点了停止"也会报成"到了上限"（2026-11-04 真机就是这么报的）。
            cancelled = envelope.optBoolean("cancelled", false),
            finished = envelope.optBoolean("finished", true),
            truncated = envelope.optBoolean("truncated", false),
            // 轮数用尽（D541）：与"取消"、"断流"分开读，托管模式要按它判能不能继续。
            exhausted = envelope.optBoolean("exhausted", false),
            todoTouched = envelope.optBoolean("todo_touched", false),
            watchStop = envelope.optBoolean("watch_stop", false),
            watchToken = envelope.text("watch_token"),
            tokens = envelope.optJSONObject("usage")?.optLong("total", 0) ?: 0,
            // 断流那一版（D327）：`cut` 只在断流时非空，别的收尾原因不借这个字段。
            cut = envelope.text("cut").takeIf { it.isNotEmpty() },
            shrunk = envelope.optJSONObject("shrunk")?.let { row ->
                ShrunkRow(
                    kind = row.optString("kind", "tool_output"),
                    bytes = row.optLong("bytes", 0),
                    tokens = row.optInt("tokens", 0),
                    path = row.text("path").takeIf { it.isNotEmpty() },
                    name = row.optString("name", ""),
                )
            },
            compression = null,
            editedBlocks = 0,
            failedEdits = 0,
            presetsLine = "",
        )
    }

    private fun parse(envelope: JSONObject): TurnOutcome {
        val report = envelope.optJSONObject("report")
        val assistant = envelope.optJSONObject("assistant")?.text("content")
        // 模型改消息（D177 / 0.14y）：`edits` 是这一轮收尾时真落库的那几块。
        // 成功与失败分开数——"模型说改好了"和"库里真的变了"是两件事。
        val edits = envelope.optJSONArray("edits")
        val edited = (0 until (edits?.length() ?: 0))
            .mapNotNull { edits?.optJSONObject(it) }
            .filter { it.optBoolean("ok", false) }
        val failed = (0 until (edits?.length() ?: 0))
            .mapNotNull { edits?.optJSONObject(it) }
            .filterNot { it.optBoolean("ok", false) }
        if (edited.isNotEmpty() || failed.isNotEmpty()) {
            NLog.i(
                "Turn",
                "改了消息：${edited.size} 块成功（${edited.joinToString { it.optString("block") }}），" +
                    "${failed.size} 块没写成",
            )
            failed.forEach { NLog.w("Turn", "没写成：${it.optString("block")} —— ${it.optString("message")}") }
        }
        // 预设注入报告（0.14t）：`{"chars":n,"injected":[{"preset","entry","version"}]}`。
        val presets = envelope.optJSONObject("presets")
        val injected = presets?.optJSONArray("injected")
        val presetsLine = buildString {
            val count = injected?.length() ?: 0
            if (count == 0) {
                append("这一轮没有注入预设（工具都没开到、或者预设全被停用）")
            } else {
                append("注入 $count 条预设（${presets?.optInt("chars", 0) ?: 0} 字）：")
                append(
                    (0 until count).mapNotNull { injected?.optJSONObject(it) }
                        .joinToString("，") { row ->
                            val preset = row.optString("preset", "?")
                            val entry = row.optString("entry", "?")
                            val version = row.optInt("version", 0)
                            "$preset/$entry@v$version"
                        },
                )
            }
        }
        return TurnOutcome(
            assistant = assistant?.takeIf { it.isNotEmpty() },
            rounds = report?.optInt("rounds", 0) ?: 0,
            toolCalls = report?.optJSONArray("tool_calls")?.length() ?: 0,
            cancelled = report?.optBoolean("cancelled", false) ?: false,
            finished = report?.optBoolean("finished", true) ?: true,
            truncated = report?.optBoolean("truncated", false) ?: false,
            exhausted = report?.optBoolean("exhausted", false) ?: false,
            todoTouched = envelope.optBoolean("todo_touched", false),
            watchStop = envelope.optBoolean("watch_stop", false),
            watchToken = envelope.text("watch_token"),
            tokens = envelope.optJSONObject("usage")?.optLong("total", 0) ?: 0,
            cut = report?.text("cut")?.takeIf { it.isNotEmpty() },
            compression = envelope.optJSONObject("compression")?.let { signal ->
                val trigger = signal.optJSONObject("trigger")?.optString("kind", "") ?: ""
                val action = signal.optString("action", "")
                when (trigger) {
                    "none", "" -> null
                    else -> CompressionSignal(trigger, action)
                }
            },
            editedBlocks = edited.size,
            failedEdits = failed.size,
            presetsLine = presetsLine,
            changes = readChanges(report?.optJSONArray("changes")),
        )
    }

    /**
     * 把 `report.changes` 读成界面用的行。
     *
     * `exists` 在这里**不判**：那一轮跑完到用户点开之间文件可能已经没了，
     * 而判它要碰文件系统——放在点开那一刻（`ChangeList.onTap` 的调用方）更准，
     * 也不会让每一条记录都多一次 stat。
     */
    private fun readChanges(array: JSONArray?): List<ChangeRow> {
        if (array == null) return emptyList()
        val rows = ArrayList<ChangeRow>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val path = row.text("path")
            if (path.isEmpty()) continue
            rows += ChangeRow(
                path = path,
                created = row.optString("kind", "") == "created",
                added = row.optInt("added", 0),
                removed = row.optInt("removed", 0),
                diff = row.text("diff").takeIf { it.isNotEmpty() },
            )
        }
        return rows
    }
}
