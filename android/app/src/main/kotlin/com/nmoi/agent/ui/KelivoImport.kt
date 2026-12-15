package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 从 Kelivo 的备份导入：**供应商 / 助手 / 世界书 / 会话**（D481）。
 *
 * # 只这四样
 *
 * 用户 2026-11-30 定的范围：供应商与助手只取**类型 / 端点 / key / 模型**；
 * 详细参数（思考强度、温度、上下文条数）一律不带——「kelivo 本身这块的数据不够可靠」。
 * 模型的模态与能力不抄它的，导入时拿我们自己的快照过一遍。世界书整册搬。
 * 会话搬标题 + 消息 + 角色。其余一概不做。
 *
 * # 分工
 *
 * - **读**在 Rust（`crates/storage/src/kelivo_import.rs`）：它认得它的表与 JSON 键，
 *   产出一份 `KelivoPlan`。那部分只读，一个字节都不写。
 * - **写**在这里：key 要走 `Vault`（Android Keystore），供应商/助手/世界书/会话
 *   各有自己的写入点。在 Rust 里另写一套写入点等于同一个东西两份存法。
 *
 * # 法律约束
 *
 * Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。所以只按**文件格式**读，
 * 不复制它的代码。
 */
internal object KelivoImport {

    /** 解包 + 读计划之后、等用户确认的那一份。 */
    internal class Prepared(
        val zip: File,
        val staging: File,
        val plan: Plan,
    )

    /** `KelivoPlan` 的界面侧形状。字段与 Rust 那边一一对应。 */
    internal class Plan(
        val providers: List<PlanProvider>,
        val assistants: List<PlanAssistant>,
        val books: List<PlanBook>,
        val conversations: List<PlanConversation>,
        val skipped: List<String>,
        val blockers: List<String>,
    ) {
        val messageCount: Int get() = conversations.sumOf { it.messages.size }
    }

    internal class PlanProvider(
        val sourceId: String,
        val name: String,
        val kind: String,
        val baseUrl: String,
        val apiKey: String,
        val models: List<PlanModel>,
        val enabled: Boolean,
    )

    internal class PlanModel(val id: String, val name: String, val kind: String)

    internal class PlanAssistant(
        val sourceId: String,
        val name: String,
        val avatar: String,
        val providerSourceId: String,
        val modelId: String,
        val systemPrompt: String,
    )

    internal class PlanBook(
        val sourceId: String,
        val name: String,
        val description: String,
        val enabled: Boolean,
        val entries: List<PlanEntry>,
    )

    internal class PlanEntry(
        val name: String,
        val enabled: Boolean,
        val priority: Int,
        val position: String,
        val content: String,
        val injectDepth: Int,
        val role: String,
        val keywords: List<String>,
        val useRegex: Boolean,
        val caseSensitive: Boolean,
        val scanDepth: Int,
        val constantActive: Boolean,
        val sticky: Int,
        val cooldown: Int,
        val delay: Int,
    )

    internal class PlanConversation(
        val title: String,
        val createdAt: Long,
        val updatedAt: Long,
        val pinned: Boolean,
        val assistantSourceId: String,
        val messages: List<PlanMessage>,
    )

    internal class PlanMessage(
        val role: String,
        val createdAt: Long,
        val text: String,
        val reasoning: String,
        val attachments: List<PlanAttachment> = emptyList(),
    )

    /**
     * 一条消息上的一个附件（D490）。
     *
     * [root] 是它那边受管目录的名字（`images` / `upload` / …），[relative] 是那一层
     * 之下的相对路径。包里同名条目就在 `zip` 的这个位置——**不拼宿主路径**，
     * 拼法只有一处（[extractAttachment]）。
     */
    internal class PlanAttachment(
        val kind: String,
        val root: String,
        val relative: String,
        val bytes: Long,
        val name: String,
    )

    /** 一次导入的落地结果。 */
    internal class Done(
        val providers: Int,
        val assistants: Int,
        val books: Int,
        val entries: Int,
        val conversations: Int,
        val messages: Int,
        val pinned: Int,
        /** 落进去的附件个数（D490）。 */
        val attachments: Int,
        val skipped: List<String>,
        val warnings: List<String>,
    )

    // ------------------------------------------------------------------ 读

    /**
     * 解包 + 读计划。
     *
     * 只解**那个库**：整包可能是几个 GB（它的图片与文件原样带），
     * 而我们这一版也不搬附件。
     */
    fun prepare(context: Context, uri: android.net.Uri): Prepared {
        if (!NativeBridge.loaded) error("原生层没加载，导入不了")
        val stamp = System.currentTimeMillis()
        val zip = File(context.cacheDir, "nmoi-import-$stamp.zip")
        // 体积上限（D567 / 审查 R-05）：以前是 `input.copyTo(output)`，一个高压缩比
        // 或者超大的包就能把 cacheDir 写满。上限为 0 = 不限制（默认）。
        val limit = AppSettings.importLimitBytes(context)
        context.contentResolver.openInputStream(uri)?.use { input ->
            copyToFileWithLimit(input, zip, limit)
        } ?: error("打不开选中的文件")

        val staging = File(context.cacheDir, "nmoi-import-$stamp").apply { mkdirs() }
        val entries = runCatching {
            ZipFile(zip).use { archive ->
                archive.entries().asSequence().filter { !it.isDirectory }
                    .map { it.name to it.size }.toList()
            }
        }.getOrElse { error("这不是一个 zip 包：${it.message}") }

        val dbEntry = entries.firstOrNull {
            it.first.endsWith(".db", ignoreCase = true) ||
                it.first.endsWith(".sqlite", ignoreCase = true)
        }
        if (dbEntry == null) {
            val hive = entries.any { it.first.endsWith("chats.json", ignoreCase = true) }
            return Prepared(
                zip = zip,
                staging = staging,
                plan = Plan(
                    providers = emptyList(),
                    assistants = emptyList(),
                    books = emptyList(),
                    conversations = emptyList(),
                    skipped = emptyList(),
                    blockers = listOf(
                        if (hive) {
                            "这份备份是旧版 Kelivo 的（Hive / chats.json）。" +
                                "请先在 Kelivo 里升到新版、重新导一份备份再来。"
                        } else {
                            "这个包里找不到数据库文件（.db / .sqlite）。找到的条目：" +
                                entries.take(8).joinToString("、") { it.first }
                        },
                    ),
                ),
            )
        }

        val db = File(staging, "kelivo.db")
        ZipFile(zip).use { archive ->
            val entry = archive.getEntry(dbEntry.first) ?: error("包里找不到 ${dbEntry.first}")
            // 解压出来那一份也要限（D567）：`ZipEntry.size` 是包自己声明的，
            // 不可信——按**实际写出**的字节数算。
            archive.getInputStream(entry).use { input ->
                copyToFileWithLimit(input, db, limit)
            }
        }

        val envelope = JSONObject(
            NativeBridge.storageKelivoPlanJson(JSONObject().put("db", db.absolutePath).toString()),
        )
        if (!envelope.ok()) error("读不了这份库：${envelope.errorText()}")
        return Prepared(zip = zip, staging = staging, plan = decodePlan(envelope))
    }

    /** 一条消息上的附件。缺字段就跳过那一条，不猜。 */
    private fun decodeAttachments(message: JSONObject): List<PlanAttachment> {
        val array = message.optJSONArray("attachments") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val root = row.optString("root")
                val relative = row.optString("relative")
                if (root.isEmpty() || relative.isEmpty()) continue
                add(
                    PlanAttachment(
                        kind = row.optString("kind").ifEmpty { "file" },
                        root = root,
                        relative = relative,
                        bytes = row.optLong("bytes", 0L),
                        name = row.optString("name").ifEmpty { relative.substringAfterLast('/') },
                    ),
                )
            }
        }
    }

    private fun decodePlan(root: JSONObject): Plan {
        fun list(key: String): JSONArray = root.optJSONArray(key) ?: JSONArray()
        fun strings(key: String): List<String> = buildList {
            val array = list(key)
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }

        val providers = buildList {
            val array = list("providers")
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val models = buildList {
                    val list = row.optJSONArray("models") ?: JSONArray()
                    for (m in 0 until list.length()) {
                        val model = list.optJSONObject(m) ?: continue
                        add(
                            PlanModel(
                                id = model.optString("id"),
                                name = model.optString("name"),
                                kind = model.optString("kind"),
                            ),
                        )
                    }
                }
                add(
                    PlanProvider(
                        sourceId = row.optString("source_id"),
                        name = row.optString("name"),
                        kind = row.optString("kind"),
                        baseUrl = row.optString("base_url"),
                        apiKey = row.optString("api_key"),
                        models = models,
                        enabled = row.optBoolean("enabled", true),
                    ),
                )
            }
        }

        val assistants = buildList {
            val array = list("assistants")
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                add(
                    PlanAssistant(
                        sourceId = row.optString("source_id"),
                        name = row.optString("name"),
                        avatar = row.optString("avatar"),
                        providerSourceId = row.optString("provider_source_id"),
                        modelId = row.optString("model_id"),
                        systemPrompt = row.optString("system_prompt"),
                    ),
                )
            }
        }

        val books = buildList {
            val array = list("books")
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val entries = buildList {
                    val list = row.optJSONArray("entries") ?: JSONArray()
                    for (e in 0 until list.length()) {
                        val entry = list.optJSONObject(e) ?: continue
                        val keywords = buildList {
                            val words = entry.optJSONArray("keywords") ?: JSONArray()
                            for (w in 0 until words.length()) {
                                words.optString(w, "").takeIf { it.isNotBlank() }?.let { add(it) }
                            }
                        }
                        add(
                            PlanEntry(
                                name = entry.optString("name"),
                                enabled = entry.optBoolean("enabled", true),
                                priority = entry.optInt("priority", 0),
                                position = entry.optString("position"),
                                content = entry.optString("content"),
                                injectDepth = entry.optInt("inject_depth", 4),
                                role = entry.optString("role"),
                                keywords = keywords,
                                useRegex = entry.optBoolean("use_regex", false),
                                caseSensitive = entry.optBoolean("case_sensitive", false),
                                scanDepth = entry.optInt("scan_depth", 4),
                                constantActive = entry.optBoolean("constant_active", false),
                                sticky = entry.optInt("sticky", 0),
                                cooldown = entry.optInt("cooldown", 0),
                                delay = entry.optInt("delay", 0),
                            ),
                        )
                    }
                }
                add(
                    PlanBook(
                        sourceId = row.optString("source_id"),
                        name = row.optString("name"),
                        description = row.optString("description"),
                        enabled = row.optBoolean("enabled", true),
                        entries = entries,
                    ),
                )
            }
        }

        val conversations = buildList {
            val array = list("conversations")
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val messages = buildList {
                    val list = row.optJSONArray("messages") ?: JSONArray()
                    for (m in 0 until list.length()) {
                        val message = list.optJSONObject(m) ?: continue
                        add(
                            PlanMessage(
                                role = message.optString("role"),
                                createdAt = message.optLong("created_at", 0L),
                                text = message.optString("text"),
                                reasoning = message.optString("reasoning"),
                                attachments = decodeAttachments(message),
                            ),
                        )
                    }
                }
                add(
                    PlanConversation(
                        title = row.optString("title"),
                        createdAt = row.optLong("created_at", 0L),
                        updatedAt = row.optLong("updated_at", 0L),
                        pinned = row.optBoolean("pinned", false),
                        assistantSourceId = row.optString("assistant_source_id"),
                        messages = messages,
                    ),
                )
            }
        }

        return Plan(
            providers = providers,
            assistants = assistants,
            books = books,
            conversations = conversations,
            skipped = strings("skipped"),
            blockers = strings("blockers"),
        )
    }

    // ------------------------------------------------------------------ 写

    /**
     * 真正写库。
     *
     * 顺序是硬的：**供应商 → 助手 → 世界书 → 会话**。助手要引用供应商的新 id，
     * 会话要引用助手的新 id；反过来写只能先写一份"待补"的占位，而那等于中间态落盘。
     */
    fun commit(context: Context, prepared: Prepared): Done {
        val plan = prepared.plan
        if (plan.blockers.isNotEmpty()) error(plan.blockers.joinToString("；"))
        val databasePath = File(context.filesDir, "nmoi.db").absolutePath
        val warnings = mutableListOf<String>()

        // ---- 1. 供应商 ----
        val providerIds = mutableMapOf<String, String>()
        var providersWritten = 0
        // 先把每一份都编好，再**一次开库全写**（D483）。逐条 `save` 每条都开一次库，
        // 十几份配置就是十几次——而它们本来可以在同一个句柄上连着写。
        val providerEntries = plan.providers.map { provider ->
            val id = ProviderRepository.newId()
            // 模型：模态与能力**不抄它的**，留空让资源更新页按我们的快照补。
            // `kind` 认它给的（chat / embedding / image），认不出按 chat。
            val models = provider.models.map { model ->
                ProviderModel(
                    id = model.id,
                    name = model.name,
                    kind = ModelKinds.normalize(model.kind.ifBlank { ModelKinds.CHAT }),
                )
            }
            Triple(
                provider,
                id,
                ProviderEntry(
                    id = id,
                    name = provider.name.ifBlank { provider.sourceId },
                    kind = wireKind(provider.kind),
                    baseUrl = provider.baseUrl.trim(),
                    models = models,
                    activeModel = models.firstOrNull()?.id.orEmpty(),
                ),
            )
        }
        runBlockingIo {
            val saved = ProviderRepository.saveMany(databasePath, providerEntries.map { it.third })
                .getOrElse { error ->
                    warnings.add("供应商整批没写进去：${error.message}")
                    emptyList()
                }
            val ok = saved.toSet()
            for ((provider, id, entry) in providerEntries) {
                if (entry.id !in ok) {
                    warnings.add("供应商「${entry.name}」没写进去")
                    continue
                }
                // key 进 Vault。空 key 是允许的（本地端点可以不带）。
                if (provider.apiKey.isNotBlank()) {
                    Vault.save(context, id, provider.apiKey).onFailure {
                        warnings.add("供应商「${entry.name}」的密钥没存上：${it.message}")
                    }
                }
                providerIds[provider.sourceId] = id
                providersWritten += 1
            }
            // 顺序：按导入的顺序排（`saveOrder` 整份覆盖）。
            if (providerIds.isNotEmpty()) {
                ProviderRepository.saveOrder(databasePath, providerIds.values.toList())
            }
        }

        // ---- 2. 助手 ----
        val assistantIds = mutableMapOf<String, String>()
        var assistantsWritten = 0
        runBlockingIo {
            val existing = AssistantRepository.list(databasePath).getOrNull()
            val taken = existing?.rows?.map { it.name }.orEmpty().toMutableSet()
            val planned = plan.assistants.map { assistant ->
                val id = AssistantRepository.newId()
                // 名字撞了就加后缀：两个「默认助手」并排出现，用户分不清哪个是哪个。
                var name = assistant.name.ifBlank { "来自 Kelivo 的助手" }
                var suffix = 2
                while (!taken.add(name)) {
                    name = "${assistant.name} ($suffix)"
                    suffix += 1
                }
                Triple(
                    assistant,
                    id,
                    AssistantEntry(
                        id = id,
                        name = name,
                        providerId = providerIds[assistant.providerSourceId].orEmpty(),
                        modelId = assistant.modelId,
                        system = assistant.systemPrompt,
                    ),
                )
            }
            // 一次开库全写（D483），理由同供应商那一批。
            val saved = AssistantRepository.saveMany(databasePath, planned.map { it.third })
                .getOrElse { error ->
                    warnings.add("助手整批没写进去：${error.message}")
                    emptyList()
                }
            val ok = saved.toSet()
            for ((assistant, id, entry) in planned) {
                if (entry.id !in ok) {
                    warnings.add("助手「${entry.name}」没写进去")
                    continue
                }
                assistantIds[assistant.sourceId] = id
                assistantsWritten += 1
            }
        }

        // ---- 3. 世界书 ----
        var entriesWritten = 0
        var booksWritten = 0
        if (plan.books.isNotEmpty()) {
            val root = LorebookStore.library(context)
            val books = LorebookStore.books(root)
            val takenIds = buildSet {
                for (index in 0 until books.length()) {
                    books.optJSONObject(index)?.optString("id")?.let { add(it) }
                }
            }.toMutableSet()
            for (book in plan.books) {
                var id = "k-" + book.sourceId.filter { it.isLetterOrDigit() }.take(24)
                if (id == "k-") id = "k-${System.currentTimeMillis().toString(36)}"
                var suffix = 2
                while (!takenIds.add(id)) {
                    id = "k-${book.sourceId.filter { it.isLetterOrDigit() }.take(20)}-$suffix"
                    suffix += 1
                }
                val entries = JSONArray()
                for (entry in book.entries) {
                    entries.put(
                        JSONObject()
                            .put("id", "e${entries.length() + 1}")
                            .put("name", entry.name)
                            .put("enabled", entry.enabled)
                            .put("priority", entry.priority)
                            .put("position", entry.position)
                            .put("content", entry.content)
                            .put("injectDepth", entry.injectDepth)
                            .put("role", entry.role)
                            .put("keywords", JSONArray(entry.keywords))
                            .put("useRegex", entry.useRegex)
                            .put("caseSensitive", entry.caseSensitive)
                            .put("scanDepth", entry.scanDepth)
                            .put("constantActive", entry.constantActive)
                            .put("sticky", entry.sticky)
                            .put("cooldown", entry.cooldown)
                            .put("delay", entry.delay),
                    )
                }
                books.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", book.name.ifBlank { "来自 Kelivo 的世界书" })
                        .put("description", book.description)
                        .put("enabled", book.enabled)
                        .put("entries", entries),
                )
                booksWritten += 1
                entriesWritten += entries.length()
            }
            LorebookStore.save(context, root).onFailure {
                error("世界书写不进去：${it.message}")
            }
        }

        // ---- 4. 会话（批量，D483）----
        //
        // **一次开库、一个事务**。上一版是每个会话开一次库建会话、每条消息再开一次库
        // 追加（一次开库本机约 530 ms）——82 个会话、1100 条消息就是一千多次开关库，
        // 那就是用户说的"导入太慢"。
        //
        // 这一条还有一个副作用是对的：要么全进来，要么一条都没进来。
        var conversationsWritten = 0
        var messagesWritten = 0
        var pinnedWritten = 0
        var attachmentsWritten = 0
        if (plan.conversations.isNotEmpty()) {
            val fallbackAssistant = assistantIds.values.firstOrNull()
                ?: runBlockingIoValue {
                    AssistantRepository.list(databasePath).getOrNull()
                        ?.rows?.firstOrNull()?.id
                }
                ?: AssistantRepository.DEFAULT_ID
            val batch = JSONArray()
            // 附件要**先解到暂存目录**再把路径交给原生层（D490）：
            // 原生层只认宿主路径，zip 里的条目名它看不到。
            //
            // 解到哪：`staging/att/<序号>`，序号是全局递增的，与条目名无关——
            // 它那边一个 asset 可以被多条消息引用，同名条目重复解一次是浪费，
            // 但**按消息解**能让"这一条没解出来"只影响这一条。
            val attachmentRoot = File(prepared.staging, "att").apply { mkdirs() }
            var attachmentSeq = 0
            for (conversation in plan.conversations) {
                val messages = JSONArray()
                for (message in conversation.messages) {
                    // 三样都空才算空消息：只带附件、不带字的那条（很常见）
                    // 如果在这里被跳过，图就没有地方挂了。
                    if (
                        message.text.isBlank() &&
                        message.reasoning.isBlank() &&
                        message.attachments.isEmpty()
                    ) {
                        continue
                    }
                    val attached = JSONArray()
                    for (attachment in message.attachments) {
                        attachmentSeq += 1
                        val host = AttachmentStage.extract(
                            prepared.zip,
                            attachmentRoot,
                            attachment.root,
                            attachment.relative,
                            attachmentSeq,
                            // 单条目上限与包本身同一个数（D567）。
                            AppSettings.importLimitBytes(context),
                        )
                        if (host == null) {
                            warnings.add(
                                "附件「${attachment.name}」没搬：包里找不到 " +
                                    "${attachment.root}/${attachment.relative}",
                            )
                            continue
                        }
                        attached.put(
                            JSONObject()
                                .put("kind", attachment.kind)
                                .put("name", attachment.name)
                                .put("source", host.absolutePath),
                        )
                    }
                    messages.put(
                        JSONObject()
                            .put("role", normalizeRole(message.role))
                            .put("text", message.text)
                            .put("reasoning", message.reasoning)
                            .put("created_at", message.createdAt)
                            .put("attachments", attached),
                    )
                }
                if (messages.length() == 0) continue
                batch.put(
                    JSONObject()
                        .put("title", conversation.title.ifBlank { "来自 Kelivo 的会话" })
                        .put(
                            "assistant_id",
                            assistantIds[conversation.assistantSourceId] ?: fallbackAssistant,
                        )
                        .put("pinned", conversation.pinned)
                        .put("created_at", conversation.createdAt)
                        .put("messages", messages),
                )
            }
            if (batch.length() > 0) {
                runBlockingIo {
                    importBatch(databasePath, batch.toString()).fold(
                        onSuccess = { envelope ->
                            conversationsWritten = envelope.optInt("conversations", 0)
                            messagesWritten = envelope.optInt("messages", 0)
                            attachmentsWritten = envelope.optInt("attachments", 0)
                            // 原生层跳过的附件（缺文件、太大、格式认不出）也要报出来：
                            // "图少了"和"图打不开"在用户眼里是两件事。
                            val skippedAttachments = envelope.optJSONArray("skipped_attachments")
                            if (skippedAttachments != null) {
                                for (index in 0 until skippedAttachments.length()) {
                                    skippedAttachments.optString(index, "")
                                        .takeIf { it.isNotEmpty() }
                                        ?.let { warnings.add("附件没搬：$it") }
                                }
                            }
                            // 置顶不在 `conversations` 表里，是 settings 里那份文档。
                            // 拿回来跟已有的合并，一次写入。
                            val pinned = buildList {
                                val array = envelope.optJSONArray("pinned") ?: JSONArray()
                                for (index in 0 until array.length()) {
                                    array.optString(index, "")
                                        .takeIf { it.isNotEmpty() }?.let { add(it) }
                                }
                            }
                            if (pinned.isNotEmpty()) {
                                val existing = ConversationRepository.pinned(databasePath)
                                    .getOrNull().orEmpty()
                                val merged = (existing + pinned).distinct()
                                ConversationRepository.setPinned(databasePath, merged)
                                    .onSuccess { pinnedWritten = pinned.size }
                                    .onFailure {
                                        warnings.add("置顶没写进去：${it.message}")
                                    }
                            }
                        },
                        onFailure = { error ->
                            // 整批回滚：不会留下"会话建了、消息只写了一半"。
                            warnings.add("会话整批没导进去（已回滚）：${error.message}")
                        },
                    )
                }
            }
        }

        cleanup(prepared)
        return Done(
            providers = providersWritten,
            assistants = assistantsWritten,
            books = booksWritten,
            entries = entriesWritten,
            conversations = conversationsWritten,
            messages = messagesWritten,
            pinned = pinnedWritten,
            attachments = attachmentsWritten,
            skipped = plan.skipped,
            warnings = warnings,
        )
    }

    /**
     * 它的 `providerType` → 我们的 `kind` wire 值。
     *
     * 它的三种是 `openai` / `google` / `claude`；我们是四种（多一个 Responses）。
     * `openai` 默认按**兼容**走：它那边 `useResponseApi` 是一个可选开关，
     * 而那属于"详细参数"——按用户的口径不带。真要用 Responses 的用户
     * 在我们这边改一下类型就行，比猜错了好。
     */
    private fun wireKind(raw: String): String = when (raw.trim().lowercase()) {
        "google", "gemini" -> ProviderKinds.WIRE_GEMINI
        "claude", "anthropic" -> ProviderKinds.WIRE_ANTHROPIC
        else -> ProviderKinds.WIRE_OPENAI
    }

    private fun normalizeRole(raw: String): String = when (raw.trim().lowercase()) {
        "assistant", "ai", "bot", "model" -> "assistant"
        "system", "developer" -> "system"
        "tool", "function" -> "tool"
        else -> "user"
    }

    /**
     * 一次开库、一个事务写完一批会话。
     *
     * 不走 `ConversationRepository.create` + `ChatRepository.append`：那两个每次都
     * 开库、每次一个事务，加起来是一千多次开关库。这一条直接落到
     * `nmoi_storage_import_conversations_json`。
     */
    private suspend fun importBatch(databasePath: String, spec: String): Result<JSONObject> {
        if (!NativeBridge.loaded) {
            return Result.failure(NmoiFfiException("not_loaded", "原生层没加载"))
        }
        StorageGate.ensure(databasePath)
        val opened = runCatching { StorageGate.open(databasePath) }.getOrElse {
            return Result.failure(NmoiFfiException("native_call", "打开库时报错：${it.message}"))
        }
        if (!opened.ok()) {
            return Result.failure(
                NmoiFfiException(opened.errorKind(), "打开库失败：${opened.errorText()}"),
            )
        }
        if (opened.optString("state", "") != "ready") {
            return Result.failure(
                NmoiFfiException("blocked", "库没通过校验（state=${opened.optString("state")}）"),
            )
        }
        val handle = opened.optLong("handle", 0L)
        return try {
            val envelope = JSONObject(NativeBridge.importConversationsJson(handle, spec))
            if (envelope.ok()) {
                Result.success(envelope)
            } else {
                Result.failure(NmoiFfiException(envelope.errorKind(), envelope.errorText()))
            }
        } finally {
            runCatching { NativeBridge.closeStorageJson(handle) }
        }
    }

    /** `suspend` 的一段要拿一个值回来时用。 */
    private fun <T> runBlockingIoValue(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking { block() }

    /** 这些写入点都是 `suspend`，而导入是一段顺序流程，包一层省得到处 `launch`。 */
    private fun runBlockingIo(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }

    /** 删掉这次导入的中间产物（包里是聊天记录的明文）。 */
    fun cleanup(prepared: Prepared) {
        runCatching { prepared.staging.deleteRecursively() }
        runCatching { prepared.zip.delete() }
    }

    /** 结果话术：四类分开报，加一句"没搬什么"。 */
    fun describe(done: Done): String {
        val parts = mutableListOf<String>()
        if (done.providers > 0) parts.add("${done.providers} 个供应商")
        if (done.assistants > 0) parts.add("${done.assistants} 个助手")
        if (done.books > 0) parts.add("${done.books} 册世界书（${done.entries} 条）")
        if (done.conversations > 0) {
            parts.add(
                "${done.conversations} 个会话（${done.messages} 条消息" +
                    if (done.attachments > 0) "、${done.attachments} 个附件）" else "）",
            )
        }
        val head = if (parts.isEmpty()) "什么都没导进来" else "已导入：" + parts.joinToString("、")
        return if (done.warnings.isEmpty()) {
            head
        } else {
            head + "。有 ${done.warnings.size} 处没成功：" + done.warnings.take(3).joinToString("；")
        }
    }
}
