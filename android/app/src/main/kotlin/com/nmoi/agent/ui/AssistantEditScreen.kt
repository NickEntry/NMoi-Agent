package com.nmoi.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 一个助手的**编辑页**（D174 / D176）。列表页点铅笔推到这里，是一整页而不是弹窗。
 *
 * 为什么不是弹窗：这个助手能改的东西有四块（名字 / 模型说明 / 子 AGENT / 删除），
 * 而且子 AGENT 打开之后还要填三项。塞进一张浮在列表上的小卡片，屏幕一大半是空的，
 * 手指还得去够；更糟的是**弹窗那种东西天生像"临时操作"**，而这里改的是长期配置。
 *
 * 页面里只有一处不归这里管：**换模型**。主路径是聊天页顶部那个模型条——
 * 改的正是"当前助手"那一份。两个地方各放一套模型选择器，迟早给出不一样的答案。
 */
@Composable
internal fun AssistantEditScreen(
    databasePath: String,
    assistantId: String,
    onBack: () -> Unit,
    /** 存好了 / 删掉了：外层要重读抽屉与列表。 */
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entry by remember(assistantId) { mutableStateOf<AssistantEntry?>(null) }
    var isCurrent by remember(assistantId) { mutableStateOf(false) }
    var conversations by remember(assistantId) { mutableStateOf<Long?>(null) }

    var name by remember(assistantId) { mutableStateOf("") }
    var subEnabled by remember(assistantId) { mutableStateOf(false) }
    var streamOn by remember(assistantId) { mutableStateOf(true) }
    // 工作区（D234）：工具根 + 容器里的 /workspace。空/认不出 = 默认那个。
    var workspaceId by remember(assistantId) { mutableStateOf(WorkspaceRepository.DEFAULT_ID) }
    var workspaceSheet by remember(assistantId) { mutableStateOf(false) }
    var subId by remember(assistantId) { mutableStateOf("") }
    var subDescription by remember(assistantId) { mutableStateOf("") }
    var subSession by remember(assistantId) { mutableStateOf("new") }
    // 指定模型（0.15x）：两个都要读写，否则改别的字段再保存就把它清空了。
    var subProviderId by remember(assistantId) { mutableStateOf("") }
    var subModelId by remember(assistantId) { mutableStateOf("") }

    var thinking by remember(assistantId) { mutableStateOf("auto") }
    /** 速度档位（D402）：空 = 跟随默认。与思考强度是两根轴。 */
    var speed by remember(assistantId) { mutableStateOf("") }
    /** 这个助手用哪几册世界书（D314 起默认空集：一册都不带）。 */
    var books by remember(assistantId) { mutableStateOf(listOf<String>()) }
    /**
     * 这个助手自己的系统提示词（D435）。
     *
     * 三层里的最后一层（全局 → 这一段），发请求前与全局那段拼起来。空 = 这一层不加东西。
     */
    var systemPrompt by remember(assistantId) { mutableStateOf("") }
    /**
     * 作者注释与示例消息（D547）。整份一起存，所以这里是一个对象不是几个散字段：
     * 它们总是同时进出请求，拆开之后"改了一半崩掉"会留下一个只配了一半的状态。
     */
    var annotations by remember(assistantId) { mutableStateOf(Annotations()) }
    var presetMessages by remember(assistantId) { mutableStateOf(emptyList<PresetMessage>()) }
    var temperature by remember(assistantId) { mutableStateOf("") }
    var maxOutput by remember(assistantId) { mutableStateOf("") }
    /** 读完了没有：没读完不许自动落库，否则空表单会盖掉库里那一份。 */
    var loadedOnce by remember(assistantId) { mutableStateOf(false) }
    /** 已经在删了：这之后的自动保存一律不做，否则会把刚删掉的助手又写回去。 */
    var gone by remember(assistantId) { mutableStateOf(false) }
    val saveLock = remember(assistantId) { Mutex() }

    var notice by remember(assistantId) { mutableStateOf<String?>(null) }
    var noticeIsError by remember(assistantId) { mutableStateOf(false) }
    var busy by remember(assistantId) { mutableStateOf(false) }
    var confirmDelete by remember(assistantId) { mutableStateOf(false) }
    // 模型选择面板（0.15x 后半）：只在「被调用时」那一格用。
    // 这个助手**自己**的模型仍然只在聊天页顶部换——同一件事摆两处，迟早给出两个答案。
    var modelSheet by remember(assistantId) { mutableStateOf(false) }
    /**
     * 供应商 id → 名字。这一页以前写的是 `供应商 id / 模型 id`，
     * 真机上那一行是 `p1x9abcd / relay-c/...` —— 用户看不出是哪一家（2026-10-31 报的）。
     */
    var providerNames by remember(assistantId) { mutableStateOf<Map<String, String>>(emptyMap()) }

    // 面板要的 (供应商, 模型) 清单。读失败给空表：面板自己会说"还没有可用的模型"，
    // 总好过摆一份看着有、点了没反应的列表。
    val choices by produceState(
        initialValue = emptyList<Pair<ProviderEntry, ProviderModel>>(),
        assistantId,
    ) {
        value = withContext(Dispatchers.IO) {
            AssistantRepository.choices(databasePath).getOrElse { emptyList() }
        }
    }
    // 先出名字（S4 剩处 / D650），容量异步补：这一页只用 id 与名字，不数文件。
    val workspaces by produceState(initialValue = emptyList<Workspace>(), assistantId) {
        value = withContext(Dispatchers.IO) { WorkspaceRepository.listRefs(context) }
    }
    val availableBooks by produceState(initialValue = emptyList<BookRow>(), assistantId) {
        value = withContext(Dispatchers.IO) {
            LorebookStore.bookRows(LorebookStore.library(context))
        }
    }
    LaunchedEffect(assistantId) {
        providerNames = withContext(Dispatchers.IO) {
            ProviderRepository.list(databasePath).getOrNull()
                ?.rows
                ?.associate { it.id to it.name.ifBlank { it.id } }
                .orEmpty()
        }
    }

    LaunchedEffect(assistantId) {
        val (loaded, page, count) = withContext(Dispatchers.IO) {
            Triple(
                AssistantRepository.load(databasePath, assistantId).getOrNull(),
                AssistantRepository.list(databasePath).getOrNull(),
                ConversationRepository.countOf(databasePath, assistantId),
            )
        }
        if (loaded == null) {
            notice = "读不到这个助手（${assistantId}）"
            noticeIsError = true
            // 读不到也是一屏内容（有话说、有返回），别让窗口一直等到超时。
            PageReady.notifyReadyAfterFrame()
            return@LaunchedEffect
        }
        entry = loaded
        isCurrent = page?.activeId == assistantId
        conversations = count
        // 首次进来才把表单灌上：之后用户改到一半，重进不该把他的话冲掉。
        name = loaded.name
        subEnabled = loaded.subAgent.enabled
        streamOn = loaded.stream
        workspaceId = loaded.workspaceId
        subId = loaded.subAgent.callId
        subDescription = loaded.subAgent.description
        subSession = loaded.subAgent.session
        subProviderId = loaded.subAgent.providerId
        subModelId = loaded.subAgent.modelId
        // 思考强度优先读**模型那一格**（D435），没有才用助手行上那份老数据。
        thinking = ModelPrefs.resolveThinking(
            context,
            loaded.providerId,
            loaded.modelId,
            loaded.thinking,
        )
        speed = loaded.speed
        books = loaded.lorebooks
        systemPrompt = loaded.system
        annotations = loaded.annotations
        presetMessages = loaded.presetMessages
        temperature = numberText(loaded.temperature) ?: ""
        maxOutput = loaded.maxTokens?.toString().orEmpty()
        loadedOnce = true
        // 读完了说一声（D349）：编辑页的"正在读…"不该在切换瞬间被看见。
        PageReady.notifyReadyAfterFrame()
    }

    /** 把表单拼成一份配置（不落库）。**只在这里拼**：两处各拼一次就会长出两套规矩。 */
    fun compose(base: AssistantEntry): AssistantEntry = base.copy(
        name = name.trim().ifEmpty { base.name },
        stream = streamOn,
        workspaceId = workspaceId,
        thinking = thinking,
        speed = speed,
        lorebooks = books,
        system = systemPrompt,
        annotations = annotations,
        presetMessages = presetMessages,
        temperature = temperature.trim().toDoubleOrNull()?.takeIf { it >= 0.0 },
        maxTokens = maxOutput.trim().toIntOrNull()?.takeIf { it > 0 },
        subAgent = SubAgentSpec(
            enabled = subEnabled,
            callId = subId.trim(),
            description = subDescription.trim(),
            session = subSession,
            // 只填了一半按没填处理（`hasOwnModel` 也这么判）：别生成一个"指定了但用不上"的状态。
            providerId = if (subProviderId.isNotBlank() && subModelId.isNotBlank()) {
                subProviderId.trim()
            } else {
                ""
            },
            modelId = if (subProviderId.isNotBlank() && subModelId.isNotBlank()) {
                subModelId.trim()
            } else {
                ""
            },
        ),
    )

    /**
     * 落库：校验在前、写入在后，失败只说话、不改 `entry`。
     *
     * 整页走这一条路——改了停手 300 ms 落一次，所以这页没有「保存」按钮。
     * 快照在锁里现拼（S2）：排队等锁期间用户又改的字不会被旧快照盖掉；
     * 与 `entry` 相同就不写（只打开不编辑 = 写入 0 次）。
     */
    suspend fun commit(): Boolean {
        if (gone) return false
        return saveLock.withLock {
            if (gone) return@withLock false
            val base = entry ?: return@withLock false
            val next = compose(base)
            if (next == base) return@withLock true
            val problems = withContext(Dispatchers.IO) {
                AssistantRepository.validateSubAgents(databasePath, next)
            }.getOrElse { error ->
                notice = "校验失败：${error.message}"
                noticeIsError = true
                return@withLock false
            }
            if (problems.isNotEmpty()) {
                notice = problems.joinToString("\n")
                noticeIsError = true
                return@withLock false
            }
            withContext(Dispatchers.IO) { AssistantRepository.save(databasePath, next) }.fold(
                onSuccess = {
                    entry = next
                    notice = null
                    noticeIsError = false
                    onChanged()
                    true
                },
                onFailure = {
                    notice = "保存失败：${it.message}"
                    noticeIsError = true
                    false
                },
            )
        }
    }

    LaunchedEffect(
        name, streamOn, workspaceId, thinking, speed, books, systemPrompt, annotations,
        presetMessages, temperature, maxOutput,
        subEnabled, subId, subDescription, subSession, subProviderId, subModelId, loadedOnce,
    ) {
        val base = entry ?: return@LaunchedEffect
        if (!loadedOnce) return@LaunchedEffect
        if (compose(base) == base) return@LaunchedEffect
        delay(300)
        commit()
    }

    var leaving by remember(assistantId) { mutableStateOf(false) }
    /** 返回 / 系统返回都走这一条（S2）：先把没落下的那一份写完，写成功才退。 */
    fun requestLeave() {
        if (leaving) return
        val base = entry
        if (!loadedOnce || gone || base == null || compose(base) == base) {
            onBack()
            return
        }
        leaving = true
        scope.launch {
            val ok = commit()
            leaving = false
            if (ok) onBack()
        }
    }

    // 返回键（D314）：先收确认卡，再离开。
    BackHandler {
        if (confirmDelete) confirmDelete = false else requestLeave()
    }

    val ownModel = choices.firstOrNull {
        it.first.id == entry?.providerId && it.second.id == entry?.modelId
    }?.second
    /** 思考强度写在哪一格（D435）：显示用，「哪个模型的那一档」。空 = 还没选模型。 */
    val ownModelTarget = ownModel?.let { model ->
        val provider = choices.firstOrNull {
            it.first.id == entry?.providerId && it.second.id == entry?.modelId
        }?.first
        val providerName = provider?.name?.ifBlank { provider.id } ?: entry?.providerId.orEmpty()
        "${providerName.ifBlank { "供应商" }} / ${model.displayName}"
    }
    val ownLevels = THINKING_LEVELS.filter { (wire, _) ->
        when {
            wire == "auto" -> true
            wire == "off" -> ownModel?.allowDisable != false
            ownModel == null -> true
            ownModel.efforts.isEmpty() -> true
            else -> wire in ownModel.efforts
        }
    }
    val thinkingUnsupported = thinking.isNotEmpty() && ownLevels.none { (wire, _) -> wire == thinking }

    // 「被调用时用哪个模型」这一格要显示的东西。三态：没指定 / 指定了且在 / 指定了但已经不在了。
    // 第三种必须单独写：显示一个"看着正常"的名字，等真调用时才发现对不上，是最难查的一种。
    val specifiedModel = subProviderId.isNotBlank() && subModelId.isNotBlank()
    val chosenModel = choices.firstOrNull {
        it.first.id == subProviderId && it.second.id == subModelId
    }
    val modelChoiceLabel = when {
        !specifiedModel -> "用这个助手自己的模型"
        chosenModel != null ->
            "${chosenModel.first.name.ifBlank { chosenModel.first.id }} / ${chosenModel.second.displayName}"

        else -> "$subProviderId / $subModelId"
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = { requestLeave() })
                Text(
                    text = "助手",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerHighest,
                                    CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = name.take(1).ifBlank { "助" },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                text = if (isCurrent) "当前助手" else "不是当前助手",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Text(
                                text = entry?.let {
                                    if (it.isRunnable) {
                                        "${providerNames[it.providerId] ?: it.providerId} / ${it.modelId}"
                                    } else {
                                        "还没选模型（在聊天页顶部换）"
                                    }
                                } ?: "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }

                    Label("名字")
                    Input(
                        value = name,
                        hint = "显示名，随时可改",
                        onChange = { name = it.take(24) },
                    )
                }

                // —— 思考强度（D314 / D435）——
                //
                // 它**跟着模型走**（用户 2026-11-26）：换模型就是换一格，不再从助手身上搬过去。
                // 这一页仍然能改——改的是"这个模型的"那一格，所以标题下面写清是哪个模型。
                Card {
                    Text(
                        text = "思考强度",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = ownModelTarget?.let { "跟着模型走：$it" }
                            ?: "先选模型：还没选的时候这一档不生效",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    LevelSlider(
                        labels = ownLevels.map { shortLevelName(it.first) },
                        index = ownLevels.indexOfFirst { it.first == thinking }.coerceAtLeast(0),
                        onPick = { at ->
                            ownLevels.getOrNull(at)?.let { (wire, _) ->
                                thinking = wire
                                // 当场写进模型那一格：这一页没有「保存」按钮，
                                // 停在内存里的话，退出去再回来就变回旧档。
                                ModelPrefs.setThinking(
                                    context,
                                    entry?.providerId.orEmpty(),
                                    entry?.modelId.orEmpty(),
                                    wire,
                                )
                            }
                        },
                    )
                    // 速度（D402）：与聊天页那一份是同一个字段，档位按这个助手的模型现算。
                    val speedChoices = SpeedLevels.forModel(
                        choices.firstOrNull { it.first.id == entry?.providerId }?.first?.kind.orEmpty(),
                        entry?.modelId.orEmpty(),
                    )
                    if (speedChoices.isNotEmpty()) {
                        Text(
                            text = "速度档位",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                        Text(
                            text = SpeedLevels.label(speedChoices.first()) + " → " +
                                SpeedLevels.label(speedChoices.last()) +
                                "（空 = 跟随默认）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        LevelSlider(
                            labels = listOf("auto") + speedChoices.map { it.en },
                            index = SpeedLevels.parse(speed)?.let { speedChoices.indexOf(it) + 1 } ?: 0,
                            onPick = { at ->
                                speed = if (at <= 0) "" else speedChoices.getOrNull(at - 1)?.wire.orEmpty()
                            },
                        )
                    }
                    if (thinkingUnsupported) {
                        Text(
                            text = "现在是「${thinkingShort(thinking)}」，这个模型不支持",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }

                // —— 世界书（D314）——
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "世界书",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            // 内置册永远算一册：它不由勾选决定（2026-11-26）。
                            text = "${LorebookStore.activeCount(availableBooks, books)}" +
                                "/${availableBooks.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LorebookBookList(
                        rows = availableBooks,
                        active = books.toSet(),
                        onToggle = { id, on ->
                            books = if (on) books + id else books - id
                        },
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                // —— 系统提示词（D435）——
                //
                // 三层里的最后一层：发请求时 `全局那段 → 这一段` 拼起来（拼法只有
                // `TurnRepository` 那一处）。框右上角两颗按钮：放大、从文件导入。
                Card {
                    Text(
                        text = "系统提示词",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "只对这个助手生效；排在「所有角色」那段之后，所以它压得过那段。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                    )
                    AssistantPromptField(
                        value = systemPrompt,
                        onChange = { systemPrompt = it },
                    )
                    Text(
                        text = "变量：" + PromptVars.ASSISTANT_VARS.joinToString(" "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        text = PromptVars.VOLATILE_ASSISTANT_VARS.joinToString(" ") +
                            " 每轮都在变，会打掉提示词缓存。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                // —— 作者注释与示例消息（D547）——
                //
                // 这两样在世界书里有四个位置（`AN_TOP` / `AN_BOTTOM` / `EXAMPLE_TOP` /
                // `EXAMPLE_BOTTOM`），从前一律落到「系统提示之后」并标一句"本应用还没有"。
                // core 那边（`annotations.rs`）与 FFI 早就完整，缺的一直是这一块界面。
                AnnotationsCard(
                    value = annotations,
                    onChange = { annotations = it },
                )

                // —— 预设对话信息（D640）——
                // 新会话开头插入的几条：不是聊天记录，不进版本与编辑范围；窗口不够时先丢它。
                PresetMessagesCard(
                    value = presetMessages,
                    onChange = { presetMessages = it },
                )

                // —— 采样（D314）——
                Card {
                    Label("温度")
                    Input(
                        value = temperature,
                        hint = "留空 = 用模型自己那份",
                        onChange = { text ->
                            temperature = text.filter { it.isDigit() || it == '.' }.take(6)
                        },
                    )
                    Label("最大输出")
                    Input(
                        value = maxOutput,
                        hint = "留空 = 用模型自己那份",
                        onChange = { text -> maxOutput = text.filter { it.isDigit() }.take(7) },
                    )
                }

                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "逐字输出",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (streamOn) {
                                    "正文边写边画；思考块的字数实时变"
                                } else {
                                    "关着：等这一轮跑完，正文一次出现"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chip(
                            label = if (streamOn) "开" else "关",
                            primary = streamOn,
                            enabled = !busy,
                        ) { streamOn = !streamOn }
                    }
                }

                // —— 工作区（D234）——
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "工作区",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .weight(1f)
                                .clickable(enabled = !busy) { workspaceSheet = true },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = workspaces.firstOrNull { it.id == workspaceId }?.name
                                        ?: "共享工作区",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = ActionIcons.ChevronDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 6.dp).size(14.dp),
                                )
                            }
                        }
                    }
                }

                // —— 子 AGENT（D176）——
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "可作为子 AGENT 被调用",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (subEnabled) {
                                    "主 AGENT 会在它的提示词里看到这个 ID 与描述"
                                } else {
                                    "关着：主 AGENT 的名单里没有它，也调不到"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chip(
                            label = if (subEnabled) "开" else "关",
                            primary = subEnabled,
                            enabled = !busy,
                        ) { subEnabled = !subEnabled }
                    }

                    if (subEnabled) {
                        Label("调用 ID")
                        Input(
                            value = subId,
                            hint = "小写字母 / 数字 / 下划线，例如 test_agent",
                            onChange = { subId = it.take(32) },
                        )
                        Label("描述")
                        Input(
                            value = subDescription,
                            hint = "写什么时候该用它，例如：改文案时交给它",
                            onChange = { subDescription = it.take(200) },
                        )
                        Label("会话")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Chip(
                                label = "每次新建",
                                primary = subSession == "new",
                                enabled = !busy,
                            ) { subSession = "new" }
                            Spacer(Modifier.width(8.dp))
                            Chip(
                                label = "复用最近",
                                primary = subSession == "reuse",
                                enabled = !busy,
                            ) { subSession = "reuse" }
                        }
                        // —— 被调用时用哪个模型（0.15x 后半）——
                        //
                        // 空 = 跟着这个助手自己的模型走；指定了就**钉死**，
                        // 免得用户切一下主助手，子 AGENT 的口味跟着变。
                        Label("被调用时用哪个模型")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(enabled = !busy) { modelSheet = true },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = modelChoiceLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (specifiedModel) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(
                                        imageVector = ActionIcons.ChevronDown,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .padding(start = 6.dp)
                                            .size(14.dp),
                                    )
                                }
                            }
                            // 🚫 只在"已经指定了"时出现：没指定时它是个没有意义的按钮
                            // （点了也没东西可清），这类"看着能点、点完什么都没发生"正是要避开的。
                            if (specifiedModel) {
                                IconActionButton(
                                    image = ActionIcons.Ban,
                                    description = "清除指定模型",
                                    onClick = {
                                        subProviderId = ""
                                        subModelId = ""
                                    },
                                )
                            }
                        }
                        Text(
                            text = if (specifiedModel && chosenModel == null) {
                                "指定的这个模型已经不在供应商列表里了：要么重新选一个，要么清掉。"
                            } else {
                                "清掉就跟着这个助手的模型走；指定之后，子 AGENT 那一轮钉在这个模型上。"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (specifiedModel && chosenModel == null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }

                // —— 删除 ——
                Card {
                    val count = conversations
                    val countable = count != null && count >= 0
                    if (assistantId == AssistantRepository.DEFAULT_ID) {
                        Text(
                            text = "默认助手不能删：库里那些第一次启动时就归在它下面的会话，删了就没有家。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (!confirmDelete) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "删除这个助手",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.clickable(enabled = !busy) {
                                    when {
                                        !countable -> {
                                            notice = "数不清这个助手有多少会话，先别删"
                                            noticeIsError = true
                                        }
                                        count > 0 -> confirmDelete = true
                                        else -> {
                                            busy = true
                                            gone = true
                                            scope.launch {
                                                val cleared = withContext(Dispatchers.IO) {
                                                    if (isCurrent) {
                                                        AssistantRepository.setActive(
                                                            databasePath,
                                                            AssistantRepository.DEFAULT_ID,
                                                        )
                                                    } else {
                                                        Result.success(Unit)
                                                    }
                                                }
                                                if (cleared.isFailure) {
                                                    busy = false
                                                    gone = false
                                                    notice = "切回默认助手失败：${cleared.exceptionOrNull()?.message}"
                                                    noticeIsError = true
                                                    return@launch
                                                }
                                                withContext(Dispatchers.IO) {
                                                    AssistantRepository.delete(databasePath, assistantId)
                                                }.fold(
                                                    onSuccess = {
                                                        busy = false
                                                        onChanged()
                                                        onBack()
                                                    },
                                                    onFailure = {
                                                        busy = false
                                                        gone = false
                                                        notice = "删除失败：${it.message}"
                                                        noticeIsError = true
                                                    },
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = when {
                                    count == null -> "正在数会话…"
                                    !countable -> "数不清，暂时不能删"
                                    count == 0L -> "没有会话，可以直接删"
                                    else -> "$count 个会话，删之前要选怎么办"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isCurrent) {
                            Text(
                                text = "这是当前助手：删掉之后当前会回到「默认助手」。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    } else {
                        Text(
                            text = "「${name}」底下还有 $count 个会话。删掉助手之后它们去哪？",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "**不会**连会话一起删：要么先挪走，要么在这里选「一起移到默认助手」。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            Chip(label = "一起移到默认助手", primary = true, enabled = !busy) {
                                busy = true
                                gone = true
                                scope.launch {
                                    val moved = withContext(Dispatchers.IO) {
                                        moveAllThenDelete(databasePath, assistantId)
                                    }
                                    busy = false
                                    moved.fold(
                                        onSuccess = {
                                            onChanged()
                                            onBack()
                                        },
                                        onFailure = {
                                            busy = false
                                            gone = false
                                            notice = "删除失败：${it.message}"
                                            noticeIsError = true
                                        },
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Chip(label = "取消", enabled = !busy) { confirmDelete = false }
                        }
                    }
                }

                notice?.let { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (noticeIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }

        // 面板挂在 `Surface` 这一层，**不是**塞进上面那个 Column 里。
        // `Surface` 的内容本身就是一个 Box（M3 的实现），所以这里只写一个 if，
        // 它就盖在整页之上；塞进 Column 的话 `fillMaxSize` 只能拿到"剩下那点高度"，
        // 遮罩会变成只盖住下半屏（ui-taste 2026-10-27 那条反复踩过）。
        if (modelSheet) {
            ModelPickerSheet(
                databasePath = databasePath,
                title = "被调用时用哪个模型",
                choices = choices.map { (provider, model) -> ModelChoice(provider, model) },
                selected = if (specifiedModel) ModelFavorites.key(subProviderId, subModelId) else null,
                emptyHint = "还没有可用的模型：先去 设置 → 模型与提示词 → 模型服务 里填一套端点与模型",
                onPick = { choice ->
                    subProviderId = choice.provider.id
                    subModelId = choice.model.id
                    modelSheet = false
                    notice = "已选 ${choice.model.displayName}"
                    noticeIsError = false
                },
                onNotice = {
                    notice = it
                    noticeIsError = false
                },
                onDismiss = { modelSheet = false },
            )
        }

        if (workspaceSheet) {
            MenuSheet(
                title = "工作区",
                items = workspaces.map { workspace ->
                    SheetItem(
                        label = if (workspace.isDefault) "${workspace.name}（默认）" else workspace.name,
                        icon = ActionIcons.Folder,
                        trailing = if (workspace.id == workspaceId) ActionIcons.Check else null,
                        onClick = { workspaceId = workspace.id },
                    )
                },
                onHint = { text ->
                    notice = text
                    noticeIsError = false
                },
                onDismiss = { workspaceSheet = false },
            )
        }
    }
}

/**
 * 把这个助手底下的会话**全部移到 default**，再删助手。
 *
 * 顺序不能反：先删助手再移会话，中间那一刻库里有一批指向不存在助手的会话——
 * 那正是"界面上哪儿都看不见的数据"（铁律 ②）。所以先移、确认移完了，才删。
 */
private suspend fun moveAllThenDelete(
    databasePath: String,
    assistantId: String,
): Result<Unit> = withContext(Dispatchers.IO) {
    val page = ConversationRepository.load(databasePath, assistantId, limit = 200)
    if (page.source != RowSource.Native) {
        // 占位数据里的会话 id 是假的：照它去移动，等于把真会话留在原地就删助手。
        return@withContext Result.failure(
            NmoiFfiException("storage_unavailable", "读不到库（${page.note ?: "未知原因"}），先别删"),
        )
    }
    if (page.rows.size >= 200) {
        // 一页装不下就先不删：留下助手比留下"看不见的会话"安全。
        return@withContext Result.failure(
            NmoiFfiException("too_many", "这个助手有 200 条以上会话，先手动移走一部分再删"),
        )
    }
    for (row in page.rows) {
        ConversationRepository.move(databasePath, row.id, AssistantRepository.DEFAULT_ID)
            .onFailure { return@withContext Result.failure(it) }
    }
    AssistantRepository.setActive(databasePath, AssistantRepository.DEFAULT_ID)
    AssistantRepository.delete(databasePath, assistantId)
}

@Composable
private fun Card(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) { content() }
    }
}

/** 卡片里的小节标签：比正文小一档、用次要色，视觉上是一句"下面是这一类"。 */
@Composable
private fun Label(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

/** 一行输入框。空值时把提示写在框里（当占位符用），有值就不占地方。 */
@Composable
private fun Input(
    value: String,
    hint: String,
    onChange: (String) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
            if (value.isBlank()) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Chip(
    label: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = when {
            !enabled -> MaterialTheme.colorScheme.surfaceContainer
            primary -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                primary -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

/** 0.7 写成 "0.7"，1.0 写成 "1"：直接 toString 会把 1.0 灌进输入框。 */
private fun numberText(value: Double?): String? = when {
    value == null -> null
    value == value.toLong().toDouble() -> value.toLong().toString()
    else -> value.toString()
}

/**
 * 作者注释与示例消息（D547）。**助手页与会话级覆盖面板共用这一张**（D554）。
 *
 * 两处共用而不是各写一张：形状、判据、那三颗位置胶囊的置灰规则都该一模一样，
 * 抄一份的结局一定是两边慢慢分叉，而分叉之后用户看到的是"同一个东西两处说法不同"。
 * 差别只在外面那层标题与"跟随 / 覆盖 / 关掉"那一行——那属于调用方。
 *
 * 注意：这张卡用的 `Card` / `Label` / `Input` 是本文件的 private 组件，
 * 所以它不能挪到别的文件去（挪过去就得把那三个也一起搬）。共用只到"调用"这一层。
 *
 * # 为什么两样放在同一张卡里
 *
 * 它们在世界书里各占两个位置、注入时总是一起算（core 的 `Annotations` 就是一个结构体）。
 * 分成两张卡会让"只配了一半"看起来像两件事都做了，而请求里那半截照样不生效。
 *
 * # 为什么作者注释没有开关
 *
 * 清空内容就是关掉——与 core 同一个判断（`AuthorNote::is_set` 看的是 trim 之后非空）。
 * 多一个开关就多一个"关着但内容还在"的状态，而那种状态在请求里到底进不进，
 * 用户只能靠猜。
 *
 * # 位置那三颗
 *
 * `depth` 优先于 `at_top`（ST 的语义，core 的 `anchor()` 照抄）。两个都设了的时候
 * 用户以为选的是顶部、实际按深度插——所以**设了深度就把那两颗置灰并说一句**，
 * 而不是让它们看起来还能点。
 */
@Composable
private fun PresetMessagesCard(
    value: List<PresetMessage>,
    onChange: (List<PresetMessage>) -> Unit,
) {
    Card {
        Text(
            text = "预设对话信息",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "新会话开头插入的几条：不是聊天记录（不进版本与编辑），窗口不够时先丢它。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
        )
        value.forEachIndexed { index, item ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Chip(
                    label = if (item.role == "assistant") "助手" else "用户",
                    primary = true,
                ) {
                    val next = if (item.role == "assistant") "user" else "assistant"
                    onChange(value.toMutableList().also { it[index] = item.copy(role = next) })
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "第 ${index + 1} 条",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "删除",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .clickable { onChange(value.toMutableList().also { it.removeAt(index) }) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            AssistantPromptField(
                value = item.text,
                onChange = { text ->
                    onChange(value.toMutableList().also { it[index] = item.copy(text = text) })
                },
            )
            Spacer(Modifier.height(8.dp))
        }
        Chip(label = "添加一条", primary = false) {
            onChange(value + PresetMessage("user", ""))
        }
    }
}

@Composable
internal fun AnnotationsCard(
    value: Annotations,
    onChange: (Annotations) -> Unit,
) {
    Card {
        Text(
            text = "作者注释",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "一段跟着角色走的旁白。清空内容就是关掉。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
        )
        AssistantPromptField(
            value = value.note.content,
            onChange = { text -> onChange(value.copy(note = value.note.copy(content = text))) },
        )

        val note = value.note
        Label("插在哪儿")
        Row {
            Chip(
                label = "系统提示之后",
                primary = note.depth == null && note.atTop,
                enabled = note.depth == null,
            ) {
                onChange(value.copy(note = note.copy(atTop = true)))
            }
            Spacer(Modifier.width(6.dp))
            Chip(
                label = "最后面",
                primary = note.depth == null && !note.atTop,
                enabled = note.depth == null,
            ) {
                onChange(value.copy(note = note.copy(atTop = false)))
            }
        }

        Label("从末尾数第几条之前（留空 = 不按深度插）")
        Input(
            value = note.depth?.let { (it + 1).toString() }.orEmpty(),
            hint = "例如 4",
            onChange = { text ->
                val digits = text.filter { it.isDigit() }.take(3)
                // 界面上一基、core 里零基：用户说"第 4 条之前"，`depth` 是 3。
                val depth = digits.toIntOrNull()?.takeIf { it >= 1 }?.minus(1)
                onChange(value.copy(note = note.copy(depth = depth)))
            },
        )
        if (note.depth != null) {
            Text(
                text = "设了深度就按深度插，上面那两颗不生效。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        Label("重复")
        Row {
            Chip(label = "只插一次", primary = note.every == 0) {
                onChange(value.copy(note = note.copy(every = 0)))
            }
            Spacer(Modifier.width(6.dp))
            for (count in listOf(2, 4, 8)) {
                Chip(label = "每 $count 条", primary = note.every == count) {
                    onChange(value.copy(note = note.copy(every = count)))
                }
                Spacer(Modifier.width(6.dp))
            }
        }

        Label("伪装成")
        Row {
            for ((wire, label) in listOf("SYSTEM" to "系统", "USER" to "用户", "ASSISTANT" to "助手")) {
                Chip(label = label, primary = note.role == wire) {
                    onChange(value.copy(note = note.copy(role = wire)))
                }
                Spacer(Modifier.width(6.dp))
            }
        }
        Text(
            text = "「用户」是最常见的：大多数作者注释是\"以用户口吻塞进去的一段设定\"。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )

        // —— 示例消息 ——
        Label("示例消息")
        Text(
            text = "一串「用户 → 助手」的示范对话。**不会进聊天记录**，只在组装请求时插进去。" +
                "顺序就是这里从上到下的顺序。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        value.examples.forEachIndexed { index, line ->
            ExampleRow(
                index = index,
                line = line,
                canUp = index > 0,
                canDown = index < value.examples.size - 1,
                onText = { text ->
                    onChange(
                        value.copy(
                            examples = value.examples.mapIndexed { at, row ->
                                if (at == index) row.copy(text = text) else row
                            },
                        ),
                    )
                },
                onFlip = {
                    onChange(
                        value.copy(
                            examples = value.examples.mapIndexed { at, row ->
                                if (at == index) row.copy(fromUser = !row.fromUser) else row
                            },
                        ),
                    )
                },
                onUp = {
                    onChange(value.copy(examples = value.examples.swapped(index, index - 1)))
                },
                onDown = {
                    onChange(value.copy(examples = value.examples.swapped(index, index + 1)))
                },
                onRemove = {
                    onChange(
                        value.copy(
                            examples = value.examples.filterIndexed { at, _ -> at != index },
                        ),
                    )
                },
            )
        }
        Row(modifier = Modifier.padding(top = 6.dp)) {
            Chip(label = "＋ 加一条", primary = false) {
                // 新的一条默认是「用户」：一对对话从用户开口开始，比从助手开口自然。
                onChange(value.copy(examples = value.examples + ExampleLine(fromUser = true)))
            }
        }
    }
}

/** 交换两条示例消息。越界的索引原样返回——调用点已经按 `canUp` / `canDown` 挡过。 */
private fun List<ExampleLine>.swapped(from: Int, to: Int): List<ExampleLine> {
    if (from !in indices || to !in indices) return this
    val out = toMutableList()
    val hold = out[from]
    out[from] = out[to]
    out[to] = hold
    return out
}

/**
 * 一条示例消息。
 *
 * 左右两个动作（↑ ↓）与一个删除：这三样是"排顺序"的全部操作。
 * 那个「用户 / 助手」的胶囊点一下翻面——它比下拉省一次点击，而这条只有两种取值。
 */
@Composable
private fun ExampleRow(
    index: Int,
    line: ExampleLine,
    canUp: Boolean,
    canDown: Boolean,
    onText: (String) -> Unit,
    onFlip: () -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(modifier = Modifier.padding(bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${index + 1}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(18.dp),
            )
            Chip(label = line.sideLabel, primary = line.fromUser, onClick = onFlip)
            Spacer(Modifier.weight(1f))
            IconActionButton(
                image = ActionIcons.ChevronUp,
                description = "往上一条",
                compact = true,
                enabled = canUp,
                onClick = onUp,
            )
            IconActionButton(
                image = ActionIcons.ChevronDown,
                description = "往下一条",
                compact = true,
                enabled = canDown,
                onClick = onDown,
            )
            IconActionButton(
                image = ActionIcons.Close,
                description = "删掉这一条",
                compact = true,
                onClick = onRemove,
            )
        }
        Input(
            value = line.text,
            hint = if (line.fromUser) "用户会说的话" else "助手会怎么答",
            onChange = onText,
        )
    }
}
