package com.nmoi.agent.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 一个助手（D161）。**"用哪一套端点 + 哪个模型"归助手，不归供应商。**
 *
 * 供应商页只当目录：有哪些端点、有哪些模型、参数怎么设。
 * 谁来决定"这次用哪个"——是助手。聊天页顶部那个模型条改的就是它。
 */
internal data class AssistantEntry(
    val id: String = AssistantRepository.DEFAULT_ID,
    val name: String = "默认助手",
    val providerId: String = "",
    val modelId: String = "",
    /** 覆盖模型上的默认参数；`null` = 用模型自己那份。 */
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    /** 思考强度（D162）：`auto` / `off` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max` / `ultra`。 */
    val thinking: String = "auto",
    /**
     * 速度档位（D402）：`""`（跟随默认）/ `flex` / `standard` / `priority` / `ultrafast` / `fast`。
     *
     * 与 [thinking] 是两根轴。空 = 一个字段都不注（老行为不变）。
     */
    val speed: String = "",
    val subAgent: SubAgentSpec = SubAgentSpec(),
    /** 逐字输出。关掉之后正文不边写边画，收尾一次出现。 */
    val stream: Boolean = true,
    /**
     * 这个助手用哪个工作区（D234）。空/认不出 = 默认那个（`files/workspace`）。
     *
     * 工具根与容器里的 `/workspace` 都跟着它走；会话自己的 `/chat` 与它无关。
     */
    val workspaceId: String = WorkspaceRepository.DEFAULT_ID,
    /**
     * 这个助手用哪几册世界书。
     *
     * **默认空集 = 一册都不带**（用户 2026-11-10 定，跟角色那边同一条规矩）。
     * 以前没设置过按"全部启用册都生效"，那条规矩在 2026-11-10 作废——
     * 一个人装了很多册时，"默认全带"等于每轮都在塞他没勾过的东西。
     * 老数据没有这个字段，读出来就是空集：世界书从此要自己勾。
     */
    val lorebooks: List<String> = emptyList(),
    /**
     * 这个助手自己的系统提示词（D435）。
     *
     * 拼法只有一处（`TurnRepository`）：全局那段 → 这一段，然后按站位字符串填。
     * 空串 = 这一层不加东西（老行为一字不变）。
     */
    val system: String = "",
    /**
     * 作者注释与示例消息（D547）。
     *
     * 挂在**助手**上而不是全局：它跟着角色与场景走。全局一份的话，换个角色就忘了改，
     * 而那一段话会一直跟着每个对话（core 的 `annotations.rs` 头注释里写的是同一条理由）。
     *
     * 存成一段 JSON 字符串（`settings(assistant, <id>)` 里的 `annotations` 字段），
     * 形状见 [Annotations]。空 = 没配，`TurnRepository` 那时一个字都不发。
     */
    val annotations: Annotations = Annotations(),
    /**
     * 预设对话信息（D640）：新会话开头插入的 user / assistant 几条。
     * 不进消息表；每轮请求都带；窗口不够时先丢它。
     */
    val presetMessages: List<PresetMessage> = emptyList(),
) {
    val isRunnable: Boolean get() = providerId.isNotBlank() && modelId.isNotBlank()
}

/**
 * 这个助手能不能被主 AGENT 当子 AGENT 调用（D176）。
 *
 * `callId` 是主 AGENT 手里唯一的钥匙（跨助手唯一），`description` 是"什么时候该用它"。
 * `session`：`new`（每次新建）/ `reuse`（沿用该助手最近一条会话）/ `conversation:<id>`（钉死一条）。
 */
internal data class SubAgentSpec(
    val enabled: Boolean = false,
    val callId: String = "",
    val description: String = "",
    val session: String = "new",
    /**
     * 被调用时**锁定**用哪个模型（用户 2026-10-31 提）。
     *
     * 空 = 用这个助手自己的模型。填了就是"调用时锁定"：子 AGENT 那一轮不允许
     * 再读当前助手的模型——否则用户切一下主助手，子 AGENT 的口味就跟着变了。
     */
    val providerId: String = "",
    val modelId: String = "",
) {
    val isUsable: Boolean get() = enabled && callId.isNotBlank() && description.isNotBlank()

    /** 指定了模型没有。两个都得填才算指定——只填一半按没填处理，别猜。 */
    val hasOwnModel: Boolean get() = providerId.isNotBlank() && modelId.isNotBlank()
}

/** 当前助手 + 全部助手（D174）。当前那个排最前，其余按名字。 */
internal data class AssistantList(
    val activeId: String,
    val rows: List<AssistantEntry>,
)

/**
 * 助手配置（`settings(assistant, <id>)`，D161 / D174）。
 *
 * **一套配置一个 key**，与供应商（`settings(provider, <id>)`）同形；
 * "当前是哪个助手"存 `settings(assistant, "active")`——和 `settings(provider, "active")`
 * 是同一个做法，理由也一样：它是数据的一部分（决定新会话归谁），不是某台机器上的开关，
 * 换台设备打开应当还是同一个助手。
 *
 * `default` 这个 id 是**定死的**：v9 迁移把老会话全归到它，老配置也写在它下面，
 * 所以永远不能改名、不能删。
 */
internal object AssistantRepository {
    const val DEFAULT_ID = "default"

    /** 当前助手的指针。列助手时要跳过它——它是一份"指针文档"，不是一个助手。 */
    private const val ACTIVE_KEY = "active"

    /** 我们自己生成的 id 一定匹配这个；库里读出来的别的形状一律不认。 */
    private val ID_PATTERN = Regex("[A-Za-z0-9_-]{1,40}")

    /** `a` + 36 进制时间戳：与供应商的 `p…` 同形，一眼能看出是哪个 scope 的 id。 */
    fun newId(): String = "a" + System.currentTimeMillis().toString(36)

    /**
     * 保证 `default` 那份配置在库里（D176），顺带列一遍助手——**一次开库**做完（D359）。
     *
     * 为什么要有默认助手：用户口径是"第一次启动时自带的那一个"，之后启动看当前切到哪个。
     * 它不能只是"列表为空时临时合成的一条"——v9 迁移把老会话都归到 `default`，
     * 如果 `default` 没有文档、列表里就不出现它，那些会话在界面上就没有家（铁律 ②）。
     *
     * 为什么合成一次：两步各开一次库就是两次 `open`（本机量到一次 530 ms 上下），
     * 而它们之间没有任何"关一下再看"的必要——同一条连接上先后两次调用就是同一件事。
     */
    suspend fun ensureDefaultThenList(databasePath: String): Result<AssistantList> =
        withStorageHandle(databasePath) { handle ->
            ensureDefaultOn(handle)
            listOn(handle)
        }

    /** 已经有文档就不动（用户改了名字/模型不能被这次补写冲掉）。 */
    private suspend fun ensureDefaultOn(handle: Long) {
        val state = NmoiFfi.settingsGet(handle, SettingsScope.Assistant, DEFAULT_ID)
            .getOrNull()
            ?.optString("state", "")
        if (state == "ready") return
        val doc = JSONObject()
            .put("name", "默认助手")
            .put("provider_id", "")
            .put("model_id", "")
            .put("thinking", "auto")
        NmoiFfi.settingsPut(handle, SettingsScope.Assistant, DEFAULT_ID, doc)
            .onSuccess { NLog.i("Assistant", "首次启动：写入默认助手") }
            .onFailure { NLog.w("Assistant", "写默认助手失败：${it.message}") }
    }

    /** 全部助手 + 当前那个（D174）。列表为空时给一份默认助手（老版本没有文档）。 */
    suspend fun list(databasePath: String): Result<AssistantList> =
        withStorageHandle(databasePath) { handle -> listOn(handle) }

    private suspend fun listOn(handle: Long): Result<AssistantList> =
        run {
            NmoiFfi.settingsList(handle, SettingsScope.Assistant)
                .onFailure { NLog.w("Assistant", "列助手失败：${it.message}") }
                .map { envelope ->
                    val items = envelope.optJSONArray("items") ?: org.json.JSONArray()
                    val rows = buildList {
                        for (index in 0 until items.length()) {
                            val item = items.optJSONObject(index) ?: continue
                            val key = item.optString("key", "")
                            if (key == ACTIVE_KEY) continue
                            if (!ID_PATTERN.matches(key)) {
                                NLog.w("Assistant", "跳过形状不对的 key：$key")
                                continue
                            }
                            add(parse(key, item.optJSONObject("doc")))
                        }
                    }
                    // 一份都没有 = 老版本（只有供应商配置）。给一行默认助手，
                    // 但**不写库**：读不该有副作用，等用户真的存一次才有那条记录。
                    val all = rows.ifEmpty { listOf(AssistantEntry()) }
                    val active = activeIdOf(handle).getOrNull()
                        ?: all.firstOrNull { it.id == DEFAULT_ID }?.id
                        ?: all.first().id
                    AssistantList(
                        activeId = active,
                        // **保持存储顺序**（0.15e）：以前按"当前那个排最前 + 名字"排，
                        // 于是切一下助手，列表就自己跳一次位——用户会以为列表在乱动。
                        // 现在顺序 = 建出来的顺序（settings 里插入的先后），
                        // 只有新建才会往后加；改名与切换都不影响。
                        rows = all,
                    )
                }
        }

    /** 当前助手（D174）。界面上看到的和发出去的是同一份——那条路只此一条。 */
    suspend fun active(databasePath: String): Result<AssistantEntry> =
        list(databasePath).mapCatching { page ->
            val chosen = page.rows.firstOrNull { it.id == page.activeId } ?: page.rows.first()
            if (chosen.isRunnable) {
                chosen
            } else {
                // 兜底：从供应商目录里推一份（老版本只有供应商配置，或助手还没挑过模型）。
                derive(chosen, databasePath)
            }
        }

    /** 兼容旧调用点：`current` 就是"当前助手"，语义与 [active] 一致。 */
    suspend fun current(databasePath: String): Result<AssistantEntry> = active(databasePath)

    suspend fun load(databasePath: String, id: String): Result<AssistantEntry> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsGet(handle, SettingsScope.Assistant, id)
                .onFailure { NLog.w("Assistant", "读助手 $id 失败：${it.message}") }
                .map { envelope ->
                    val doc = envelope.optJSONObject("doc")
                    if (envelope.optString("state", "") == "ready" && doc != null) {
                        parse(id, doc)
                    } else {
                        AssistantEntry(id = id, name = if (id == DEFAULT_ID) "默认助手" else id)
                    }
                }
        }

    /** 换当前助手（D174）。写的是指针，不动任何一个助手自己的配置。 */
    suspend fun setActive(databasePath: String, id: String): Result<Unit> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsPut(handle, SettingsScope.Assistant, ACTIVE_KEY, JSONObject().put("id", id))
                .onSuccess { NLog.i("Assistant", "当前助手 = $id") }
                .onFailure { NLog.w("Assistant", "切助手失败：${it.message}") }
                .map { }
        }

    /**
     * 一次开库写完一批助手（D483）。
     *
     * 与 `ProviderRepository.saveMany` 同一个理由：`save` 每条都开一次库，
     * 导入时那是十几、几十次开关库。返回成功写进去的那几个 id。
     */
    suspend fun saveMany(databasePath: String, entries: List<AssistantEntry>): Result<List<String>> =
        withStorageHandle(databasePath) { handle ->
            val written = mutableListOf<String>()
            for (entry in entries) {
                val put = NmoiFfi.settingsPut(handle, SettingsScope.Assistant, entry.id, encodeDoc(entry))
                if (put.isSuccess) written.add(entry.id)
            }
            Result.success(written)
        }

    /** 把一份助手编成设置文档。`save` 与 `saveMany` 共用这一份形状。 */
    fun encodeDoc(entry: AssistantEntry): JSONObject = JSONObject()
        .put("name", entry.name.trim().ifEmpty { entry.id })
        .put("provider_id", entry.providerId)
        .put("model_id", entry.modelId)
        .put("thinking", entry.thinking)
        .put("speed", entry.speed)
        .put(
            "sub_agent",
            JSONObject()
                .put("enabled", entry.subAgent.enabled)
                .put("id", entry.subAgent.callId.trim())
                .put("description", entry.subAgent.description.trim())
                .put("session", entry.subAgent.session)
                // 指定模型（0.15x）：空串 = 没指定，读的时候按"用助手自己的"处理。
                .put("provider_id", entry.subAgent.providerId.trim())
                .put("model_id", entry.subAgent.modelId.trim()),
        )
        .put("stream", entry.stream)
        .put("workspace_id", entry.workspaceId.ifBlank { WorkspaceRepository.DEFAULT_ID })
        .put("lorebooks", org.json.JSONArray(entry.lorebooks))
        .put("system", entry.system)
        // 作者注释与示例消息（D547）：只在真配了的时候写。
        // 空着也写一份 `{"note":{…},"examples":{…}}` 的话，导出/备份里会多出一堆
        // "有这一段但其实什么都没配"的文档，而那种东西只能靠人眼分辨。
        .also { row ->
            if (entry.annotations.isSet) {
                row.put("annotations", entry.annotations.toJson())
            }
        }
        .also { row ->
            if (entry.presetMessages.isNotEmpty()) {
                row.put("preset_messages", presetMessagesJson(entry.presetMessages))
            }
        }
        .also { row ->
            entry.temperature?.let { row.put("temperature", it) }
            entry.maxTokens?.let { row.put("max_tokens", it) }
        }

    suspend fun save(databasePath: String, entry: AssistantEntry): Result<Unit> =
        withStorageHandle(databasePath) { handle ->
            val doc = encodeDoc(entry)
            NmoiFfi.settingsPut(handle, SettingsScope.Assistant, entry.id, doc)
                .onSuccess {
                    NLog.i(
                        "Assistant",
                        "保存助手 ${entry.id}：模型 ${entry.providerId}/${entry.modelId} · 思考=${entry.thinking}",
                    )
                }
                .onFailure { NLog.w("Assistant", "保存助手配置失败：${it.message}") }
                .map { }
        }

    /**
     * 删一个助手（D174）。**库里还有它的会话就不许删**——调用方必须先用
     * [ConversationRepository.countOf] 问过，并且按用户的选择把会话移走。
     *
     * `default` 永远不删：v9 迁移把老会话都归在它下面，而"迁移目标不存在"这种库
     * 谁都读不回来。
     */
    suspend fun delete(databasePath: String, id: String): Result<Unit> {
        if (id == DEFAULT_ID) {
            return Result.failure(NmoiFfiException("bad_argument", "默认助手不能删"))
        }
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Assistant, id)
                .onSuccess { NLog.i("Assistant", "已删助手 $id") }
                .onFailure { NLog.w("Assistant", "删助手失败：${it.message}") }
                .map { }
        }
    }

    /**
     * 保存前的查重（D176）：把所有**打开了开关**的助手交给 core 的 `vars::validate`。
     *
     * 为什么让 core 判而不是在 Kotlin 里写一遍正则：`id` 的唯一性是主 AGENT 调用的前提，
     * 而这条规则在"发请求时"也要用（`turn_run` 的解析）。两处各写一遍，迟早给出两个答案。
     *
     * 返回的是人话（每条已经点名了 id 与撞上的助手），界面直接显示。
     */
    suspend fun validateSubAgents(
        databasePath: String,
        /** 还没落库的那一份：用它替换库里同 id 的那条（新建时就是追加）。 */
        candidate: AssistantEntry? = null,
    ): Result<List<String>> =
        list(databasePath).mapCatching { page ->
            val rows = if (candidate == null) {
                page.rows
            } else if (page.rows.any { it.id == candidate.id }) {
                page.rows.map { if (it.id == candidate.id) candidate else it }
            } else {
                page.rows + candidate
            }
            val pending = rows.filter { it.subAgent.enabled }
            if (pending.isEmpty()) return@mapCatching emptyList()
            val doc = org.json.JSONArray().apply {
                pending.forEach { entry ->
                    put(
                        JSONObject()
                            .put("owner", entry.id)
                            .put("id", entry.subAgent.callId)
                            .put("description", entry.subAgent.description),
                    )
                }
            }
            NmoiFfi.validateVars(doc.toString()).getOrThrow().let { envelope ->
                val problems = envelope.optJSONArray("problems") ?: org.json.JSONArray()
                buildList {
                    for (index in 0 until problems.length()) {
                        val item = problems.optJSONObject(index) ?: continue
                        add(item.optString("message", "名单有问题"))
                    }
                }
            }
        }

    /**
     * 这一轮可调用的子助手（D645）：启用中、填全了的那几个。
     *
     * 每一条：`{id, description, session}`；锁了模型的再带 `provider`（含 key）与 `model`——
     * 那一段由 [ProviderWire] 算（多端点 / 模型级覆盖 / 端点级 KEY 都跟着走），
     * 不然子助手会绕过用户配的那些覆盖。
     */
    suspend fun turnSubAgents(context: Context, databasePath: String): org.json.JSONArray =
        withContext(Dispatchers.IO) {
            val rows = list(databasePath).getOrNull()?.rows.orEmpty()
            val out = org.json.JSONArray()
            for (entry in rows) {
                val spec = entry.subAgent
                if (!spec.isUsable) continue
                val row = JSONObject()
                    .put("id", spec.callId)
                    .put("description", spec.description)
                    .put("session", spec.session)
                if (spec.hasOwnModel) {
                    val provider = ProviderRepository.load(databasePath, spec.providerId).getOrNull()
                    val wire = provider?.let { ProviderWire.of(context, it, spec.modelId) }
                    if (wire != null) {
                        row.put("provider", ProviderWire.providerJson(spec.providerId, wire))
                        row.put("model", spec.modelId)
                    }
                }
                out.put(row)
            }
            out
        }

    /** 聊天页/助手页那个选择器要的：所有 (供应商, 模型) 组合，**只放聊天型**。 */
    suspend fun choices(databasePath: String): Result<List<Pair<ProviderEntry, ProviderModel>>> =
        ProviderRepository.list(databasePath).map { page ->
            // **关掉的供应商不进选择器**（D483）：关掉它就是为了让选模型那一屏短一点。
            // 但它还在列表里、还能改、还能删——"不出现"只针对选择器。
            page.rows.filter { it.enabled }.flatMap { provider ->
                // 嵌入 / 图像模型出现在聊天页的选择器里，点下去只会得到一轮 400（D191）。
                // 类型在模型页里填，供应商的模型列表上也写着它是什么型。
                provider.models.filter { it.isChat }.map { model -> provider to model }
            }
        }

    /**
     * 读当前指针。**读不出来不算错**：老库里没有那份文档，那就是"还没选过"，
     * 由 [list] 的兜底决定当前是 `default`。
     */
    private suspend fun activeIdOf(handle: Long): Result<String> =
        NmoiFfi.settingsGet(handle, SettingsScope.Assistant, ACTIVE_KEY).mapCatching { envelope ->
            val doc = envelope.optJSONObject("doc")
            val id = doc?.optString("id", "").orEmpty()
            if (envelope.optString("state", "") == "ready" && ID_PATTERN.matches(id)) {
                id
            } else {
                throw NmoiFfiException("missing", "还没选过当前助手")
            }
        }

    /** 从供应商目录里推一份可跑的配置（不写库）。挑不着就原样返回，界面会提示"还没选模型"。 */
    private suspend fun derive(entry: AssistantEntry, databasePath: String): AssistantEntry {
        val page = ProviderRepository.list(databasePath).getOrNull() ?: return entry
        val usable = page.rows.filter { it.enabled }
        val provider = page.activeId?.let { id -> usable.firstOrNull { it.id == id } }
            ?: usable.firstOrNull { it.id == "default" }
            ?: usable.singleOrNull()
            ?: return entry
        val model = provider.models.firstOrNull { it.isChat } ?: return entry
        return entry.copy(
            providerId = provider.id,
            modelId = model.id,
            temperature = entry.temperature ?: model.temperature,
            maxTokens = entry.maxTokens ?: model.maxTokens,
        )
    }

    private fun parse(id: String, doc: JSONObject?): AssistantEntry {
        val safe = doc ?: JSONObject()
        return AssistantEntry(
            id = id,
            name = safe.optString("name", if (id == DEFAULT_ID) "默认助手" else id)
                .ifBlank { if (id == DEFAULT_ID) "默认助手" else id },
            providerId = safe.optString("provider_id", ""),
            modelId = safe.optString("model_id", ""),
            temperature = if (safe.has("temperature")) {
                safe.optDouble("temperature", Double.NaN).takeIf { !it.isNaN() }
            } else {
                null
            },
            maxTokens = safe.optInt("max_tokens", 0).takeIf { it > 0 },
            thinking = safe.optString("thinking", "auto").ifBlank { "auto" },
            speed = safe.optString("speed", "").trim().lowercase(),
            subAgent = parseSubAgent(safe.optJSONObject("sub_agent")),
            stream = safe.optBoolean("stream", true),
            workspaceId = safe.optString("workspace_id", WorkspaceRepository.DEFAULT_ID)
                .ifBlank { WorkspaceRepository.DEFAULT_ID },
            lorebooks = safe.optJSONArray("lorebooks")?.let { array ->
                buildList {
                    for (index in 0 until array.length()) {
                        array.optString(index).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }.orEmpty(),
            system = safe.optString("system", ""),
            annotations = parseAnnotations(safe.optString("annotations", "")),
            presetMessages = parsePresetMessages(safe.optString("preset_messages", "")),
        )
    }

    private fun parseSubAgent(doc: JSONObject?): SubAgentSpec {
        val safe = doc ?: return SubAgentSpec()
        val mode = safe.optString("session", "new").ifBlank { "new" }
        return SubAgentSpec(
            enabled = safe.optBoolean("enabled", false),
            callId = safe.optString("id", "").trim(),
            description = safe.optString("description", "").trim(),
            // 认不出的会话策略按 `new` 处理：那是唯一"不会意外复用别人历史"的一种。
            session = mode.takeIf { it == "new" || it == "reuse" || it.startsWith("conversation:") }
                ?: "new",
            providerId = safe.optString("provider_id", "").trim(),
            modelId = safe.optString("model_id", "").trim(),
        )
    }
}

/**
 * 这个助手**被当作子 AGENT 调用**时该用哪个模型。
 *
 * 唯一读取点：`sub_agent` 工具接上之后直接调这里，不要在别处再写一遍
 * "有指定就用指定、否则用自己"——两处判断早晚会分叉。
 */
internal fun AssistantEntry.calledModel(): Pair<String, String> =
    if (subAgent.hasOwnModel) {
        subAgent.providerId to subAgent.modelId
    } else {
        providerId to modelId
    }

/** 把 (供应商, 模型) 拼成一行字：`本机中转 / glm-5.2`。 */
internal fun Pair<ProviderEntry, ProviderModel>.label(): String =
    "${first.name.ifBlank { first.id }} / ${second.id}"

/** 读当前助手的配置（给 `TurnRepository` 用，跑在 IO 上）。 */
internal suspend fun readCurrentAssistant(databasePath: String): AssistantEntry =
    withContext(Dispatchers.IO) {
        AssistantRepository.active(databasePath).getOrThrow()
    }
