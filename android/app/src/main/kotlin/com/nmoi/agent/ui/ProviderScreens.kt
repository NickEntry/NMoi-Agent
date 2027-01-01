package com.nmoi.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 模型服务：列表 → 编辑（配置 / 模型两张）→ 保存（D157）。
 *
 * 形状上是照别的客户端那套"供应商列表 + 供应商详情"来的，但**不做**它们那些按钮：
 *
 * - **没有「当前 / 设为当前」**（D161）：「用哪一套」归助手，供应商页只是目录。
 *   这里只有一个"默认模型"标记——新建助手时拿它当初始值。
 * - 没有「获取账户余额」「网络代理」「多 Key 模式」「自定义 Header」：这些在本项目里
 *   一条代码都没有读它们。要做也是先把那条路接上，再放控件。
 * - 没有「API 路径」：路径由 `kind` 决定（`crates/core/src/transport.rs`），
 *   让用户填一个不生效的路径比不填更坏。
 * - 模型只有四样"真会被读"的东西：**类型**（`chat` / `embedding` / `image`，只决定它出现在哪类
 *   选择器里）、上下文窗口（压缩判据与占用百分比）、最大输出、温度（后两项随请求发出去）。
 *   **没有**「定价 / 输入输出模态 / 能力位 / 推理方言」：这些字段现在一条代码都不读，
 *   摆上来就是"存了不生效"（用户最反感的那类，D191）。
 *
 * 密钥**从不回显**：只显示打码尾巴，输入框永远从空开始，留空就是不换。
 */
@Composable
internal fun ProviderListScreen(
    onBack: () -> Unit,
    onCreate: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    val databasePath = remember { ProviderRepository.databasePath(context) }
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<ProviderList?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }

    // 多选（D483）：一个圆角方形图标触发，与模型页那一套同一个手势语言。
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    /**
     * 批量删除的"上膛"（D214 的老规矩）：勾了多条时第一下只是上膛，第二下才真删。
     * 全选 + 删除一次就能清掉十几份配置，不给这一步留缓冲太危险。
     */
    var deleteArmed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { ProviderRepository.list(databasePath) }.fold(
            onSuccess = { page = it },
            onFailure = { notice = "读配置失败：${it.message}" },
        )
        PageReady.notifyReadyAfterFrame()
    }

    val rows = page?.rows.orEmpty()
    val shown = if (query.isBlank()) {
        rows
    } else {
        val needle = query.trim()
        rows.filter {
            it.name.contains(needle, ignoreCase = true) ||
                it.baseUrl.contains(needle, ignoreCase = true) ||
                ProviderKinds.label(it.kind).contains(needle, ignoreCase = true)
        }
    }

    // 退出多选时把选中态一起清掉：留着它，下次进来会看到几个"莫名其妙被勾上"的行。
    fun exitSelection() {
        selecting = false
        selected = emptySet()
        deleteArmed = false
    }

    fun moveRow(from: Int, to: Int) {
        val current = page ?: return
        if (query.isNotBlank()) return
        val list = current.rows.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        page = current.copy(rows = list)
    }

    fun dropRow() {
        val ids = page?.rows?.map { it.id }.orEmpty()
        if (ids.isEmpty() || query.isNotBlank()) return
        scope.launch {
            withContext(Dispatchers.IO) { ProviderRepository.saveOrder(databasePath, ids) }
                .onFailure { notice = "顺序没存上：${it.message}" }
        }
    }

    fun deleteOne(entry: ProviderEntry) {
        scope.launch {
            withContext(Dispatchers.IO) {
                ProviderRepository.delete(context, databasePath, entry.id)
            }.fold(
                onSuccess = {
                    page = page?.let { current ->
                        current.copy(
                            rows = current.rows.filterNot { it.id == entry.id },
                            activeId = current.activeId.takeIf { it != entry.id },
                        )
                    }
                    notice = "删掉了「${entry.name.ifBlank { entry.id }}」"
                },
                onFailure = { notice = "删不掉：${it.message}" },
            )
        }
    }

    fun deleteSelected() {
        val targets = rows.filter { it.id in selected }
        if (targets.isEmpty()) return
        if (targets.size > 1 && !deleteArmed) {
            deleteArmed = true
            notice = "再点一次「确认删除」：会删掉 ${targets.size} 个供应商（密钥一起）"
            return
        }
        scope.launch {
            var done = 0
            var failed = 0
            for (target in targets) {
                withContext(Dispatchers.IO) {
                    ProviderRepository.delete(context, databasePath, target.id)
                }.fold(onSuccess = { done += 1 }, onFailure = { failed += 1 })
            }
            page = page?.let { current ->
                current.copy(
                    rows = current.rows.filterNot { it.id in selected },
                    activeId = current.activeId.takeIf { it !in selected },
                )
            }
            // 删完顺手把顺序里的那几条也去掉，不然 `order` 文档会越攒越长。
            val ids = page?.rows?.map { it.id }.orEmpty()
            withContext(Dispatchers.IO) { ProviderRepository.saveOrder(databasePath, ids) }
            notice = if (failed == 0) {
                "删掉了 $done 个供应商"
            } else {
                "删掉 $done 个，$failed 个没删掉（见日志）"
            }
            exitSelection()
        }
    }

    // 多选模式里按返回：先退多选，不要直接退页（D482 的返回链）。
    BackHandler(enabled = selecting) { exitSelection() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (selecting) {
                // 多选时顶栏换成"已选 N 项 + 全选 / 反选 / 删除 / 退出"，
                // 与模型页那一套完全一致——同一个动作在两页不该有两种形状。
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BackButton(onBack = { exitSelection() })
                    Text(
                        text = "已选 ${selected.size} 项",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f).padding(start = 4.dp),
                    )
                    TextAction(
                        label = "全选",
                        onClick = {
                            deleteArmed = false
                            selected = shown.map { it.id }.toSet()
                        },
                    )
                    TextAction(
                        label = "反选",
                        onClick = {
                            deleteArmed = false
                            selected = shown.filterNot { it.id in selected }.map { it.id }.toSet()
                        },
                    )
                    TextAction(
                        label = if (deleteArmed) "确认删除" else "删除",
                        danger = true,
                        onClick = { deleteSelected() },
                    )
                }
            } else {
                ScreenTopBar(title = "供应商", onBack = onBack) {
                    // 多选入口（D483）：**加号左边**一个圆角方形、里面一个对号。
                    // 为什么不是"长按进多选"：长按已经被拖排序占了（2 秒）。
                    if (rows.size >= 1) {
                        IconActionButton(
                            image = ActionIcons.CheckSquare,
                            description = "多选（可以批量删除）",
                            onClick = {
                                deleteArmed = false
                                selecting = true
                            },
                        )
                    }
                    IconActionButton(
                        image = ActionIcons.Plus,
                        description = "新建供应商",
                        onClick = onCreate,
                    )
                }
            }

            if (rows.isNotEmpty() && !selecting) {
                SearchRow(
                    value = query,
                    onChange = { query = it },
                    placeholder = "搜索供应商或端点",
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                when {
                    // 空着（D358）：宿主有遮板，这一行字只会闪一下。
                    page == null && notice == null -> Unit
                    rows.isEmpty() -> EmptyProviders(onCreate = onCreate)
                    shown.isEmpty() -> Hint("没有匹配「${query.trim()}」的供应商")
                    // 搜索时不能拖（拖完顺序对不上"看得见的那一屏"），也不给左滑：
                    // 那一屏是筛出来的，删掉一条之后剩下的顺序没有意义。
                    query.isNotBlank() -> GroupCard {
                        shown.forEachIndexed { index, entry ->
                            if (index > 0) RowDivider(leading = 52.dp)
                            ProviderRow(
                                entry = entry,
                                active = entry.id == page?.activeId,
                                selecting = selecting,
                                selected = entry.id in selected,
                                onToggleSelect = {
                                    deleteArmed = false
                                    selected = if (entry.id in selected) {
                                        selected - entry.id
                                    } else {
                                        selected + entry.id
                                    }
                                },
                                onClick = { onOpen(entry.id) },
                            )
                        }
                    }
                    else -> GroupCard {
                        ReorderableColumn(
                            keys = shown.map { it.id },
                            // 多选时不许拖：拖与勾是两种手势，混在一起必然误触。
                            enabled = !selecting,
                            onMove = { from, to -> moveRow(from, to) },
                            onDrop = { dropRow() },
                        ) { index, dragging, drag ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(drag)
                                    .then(
                                        if (dragging) {
                                            Modifier
                                                .shadow(6.dp, RoundedCornerShape(12.dp))
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceContainerHigh,
                                                    RoundedCornerShape(12.dp),
                                                )
                                        } else {
                                            Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)
                                        },
                                    ),
                            ) {
                                if (index > 0) RowDivider(leading = 52.dp)
                                val entry = shown[index]
                                // 左滑删除（D483）：多选时不接滑动（想勾却滑开是最烦的一种误触）。
                                SwipeDeleteRow(
                                    resetKey = entry.id,
                                    rowColor = if (entry.enabled) {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    } else {
                                        // 停用的行底色压一档：一眼看出"这一条不参与"。
                                        MaterialTheme.colorScheme.surfaceContainer
                                    },
                                    swipeEnabled = !selecting && !dragging,
                                    onClick = { onOpen(entry.id) },
                                    onDelete = { deleteOne(entry) },
                                    deleteLabel = "删除",
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    ProviderRow(
                                        entry = entry,
                                        active = entry.id == page?.activeId,
                                        selecting = selecting,
                                        selected = entry.id in selected,
                                        onToggleSelect = {
                                            deleteArmed = false
                                            selected = if (entry.id in selected) {
                                                selected - entry.id
                                            } else {
                                                selected + entry.id
                                            }
                                        },
                                        onClick = { onOpen(entry.id) },
                                    )
                                }
                            }
                        }
                    }
                }

                val line = notice
                if (line != null) {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (line.startsWith("删掉") || line.startsWith("再点")) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/**
 * 供应商编辑页。`providerId == null` = 新建。
 *
 * 两张页签共用**一个保存按钮**：字段是表单，改一半就落库会留下"半份配置"。
 * 「用哪一个」不在这里改：那是助手的配置（聊天页顶部那条）。
 */
@Composable
internal fun ProviderEditScreen(
    providerId: String?,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    /**
     * 从模型选择器长按进来时直接打开这个模型（D209）。
     *
     * 只在**读到模型之后**开一次：先用空模型打开会立刻被"重名/空 id"挡住，
     * 用户还以为自己点错了。
     */
    focusModelId: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val databasePath = remember { ProviderRepository.databasePath(context) }
    // 新建时立刻定下 id：保存两次也只会有一份配置（key 稳定）。
    val id = remember(providerId) { providerId ?: ProviderRepository.newId() }

    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(ProviderKinds.DEFAULT) }
    var baseUrl by remember { mutableStateOf("") }
    /** 单端点的自定义 API 路径（D644）。空 = 按类型给默认值。 */
    var apiPath by remember { mutableStateOf("") }
    /** 多端点开关与各端点（D644）。 */
    var multiEndpoint by remember { mutableStateOf(false) }
    var endpoints by remember { mutableStateOf(listOf<EndpointDraft>()) }
    /** 端点自己的单 Key 草稿 / 已存提示 / 池里的把数：键都是端点类型。 */
    var endpointKeyDrafts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var endpointKeyHints by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var endpointPools by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var endpointNotes by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var testingKind by remember { mutableStateOf<String?>(null) }
    /** 多 Key 管理页（D644 起是页内浮层）：null = 没开；值是作用域。 */
    var poolScope by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf(listOf<ProviderModel>()) }
    var activeModel by remember { mutableStateOf("") }
    /** 每个模型每个字段的来源（D201）：只用来在界面上挂徽标，落盘由仓库那边再算一遍。 */
    var sources by remember { mutableStateOf(emptyMap<String, Map<String, FieldSource>>()) }
    var keyDraft by remember { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }
    var keyHint by remember { mutableStateOf<String?>(null) }
    var keyOnDisk by remember { mutableStateOf(false) }
    var multiKey by remember { mutableStateOf(false) }
    /** 启用（D592）：从列表那行的胶囊搬进配置子页开头。 */
    var enabled by remember { mutableStateOf(true) }
    var poolKeys by remember { mutableStateOf(0) }
    var tab by remember { mutableStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var modelDraft by remember { mutableStateOf<ModelDraft?>(null) }
    var resourceOpen by remember { mutableStateOf(false) }
    /**
     * 资源更新页写进来、**还没保存**的那些字段：`模型 → 字段 → 写进去的值`。
     *
     * 它跟着「保存」一起去落库（`ProviderRepository.save` 的 `inferred`）：
     * 值的比对分不清"用户改的"与"快照写的"，所以这条路必须自报家门。
     */
    var pendingInferred by remember { mutableStateOf<Map<String, Map<String, String>>>(emptyMap()) }
    // 从端点读模型清单：只读一次 GET，改配置仍然只由「保存」落库。
    var fetching by remember { mutableStateOf(false) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    /**
     * 拉回来的清单（非 null = 挑选窗口开着）。
     *
     * 为什么不直接并进列表：上游常给几十上百条，全塞进去之后用户还得一条条删。
     * 挑选窗口里按 **id 精确比对**本地已有（用户改过 id 的那条就不会被认成同一条，
     * 删除时也不会误删它）——这是用户 2026-10-31 明确要的口径。
     */
    var remoteIds by remember { mutableStateOf<List<String>?>(null) }
    var remoteNote by remember { mutableStateOf<String?>(null) }
    /**
     * 随包的模型快照（延迟读一次）。
     *
     * 用来**新加模型时自动填参数**（用户 2026-10-31）：加一个 `deepseek-v4-1-flash`，
     * 窗口/输出/能力位/价格就跟着到了，不用再去资源更新页走一趟。
     */
    var snapshot by remember { mutableStateOf<SnapshotIndex?>(null) }
    /** 多选删模型（真机反馈：删除按钮待在每一行里不好看，也不好点）。 */
    var modelSelecting by remember { mutableStateOf(false) }
    var modelSelected by remember { mutableStateOf(setOf<String>()) }
    /**
     * 批量删除的"上膛"（D214）：勾了多条时第一下只是上膛，第二下才真删。
     * 全选 + 删除一次就能清空整份配置，不给这一步留缓冲太危险。
     */
    var modelDeleteArmed by remember { mutableStateOf(false) }
    /** 配置读完了没有：没读完不许自动落库，否则空白表单会盖掉库里那一份。 */
    var formLoaded by remember(providerId) { mutableStateOf(providerId == null) }
    /** 这份配置在库里存在（新建的那份按下「保存」之后也算）：存在之后改一格就落一格。 */
    var autoSaved by remember(providerId) { mutableStateOf(providerId != null) }
    /** 盘上最后写成功的那一份（S2）：只打开不编辑 = 写入 0 次。 */
    var savedEntry by remember(providerId) { mutableStateOf<ProviderEntry?>(null) }
    val writeLock = remember(providerId) { Mutex() }
    val keyLock = remember(providerId) { Mutex() }
    val endpointKeyLock = remember(providerId) { Mutex() }
    var leaving by remember(providerId) { mutableStateOf(false) }

    /** 表单此刻拼成的那一份配置（不落库）。 */
    fun currentEntry(): ProviderEntry {
        val cleaned = models
            .map { it.copy(id = it.id.trim()) }
            .filter { it.id.isNotEmpty() }
            .distinctBy { it.id }
        val cleanedEndpoints = endpoints.map { it.toEndpoint() }
        val chosen = activeModel.takeIf { candidate -> cleaned.any { it.id == candidate } }
            ?: cleaned.firstOrNull()?.id.orEmpty()
        return ProviderEntry(
            id = id,
            name = name.trim(),
            kind = kind,
            baseUrl = baseUrl.trim(),
            apiPath = apiPath.trim(),
            multiEndpoint = multiEndpoint,
            endpoints = cleanedEndpoints,
            models = cleaned,
            activeModel = chosen,
            multiKey = multiKey,
            enabled = enabled,
        )
    }

    /** 校验；null = 通过，否则是给用户看的那一句。 */
    fun validateForm(entry: ProviderEntry): String? {
        val endpointMissing = entry.endpoints.firstOrNull {
            !it.baseUrl.startsWith("http://") && !it.baseUrl.startsWith("https://")
        }
        return when {
            entry.name.isBlank() -> "给它起个名字（列表里认这一栏）"
            entry.multiEndpoint && entry.endpoints.isEmpty() -> "多端点：先在上面勾一个或多个类型"
            entry.multiEndpoint && endpointMissing != null ->
                "${ProviderKinds.label(endpointMissing.kind)} 的 API Base URL 要以 http:// 或 https:// 开头"
            !entry.multiEndpoint && !entry.baseUrl.startsWith("http://") &&
                !entry.baseUrl.startsWith("https://") ->
                "API Base URL 要以 http:// 或 https:// 开头"
            else -> null
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { snapshot = ModelSnapshot.load(context) }
    }

    /**
     * 把一个模型加进这份配置，并**顺手把快照里有的字段填上**。
     *
     * 只有"名字对得上"（Exact / Stripped / DigitsJoined）才自动填；猜出来的匹配
     * 一律只加一个空模型——刚加就把别人的窗口写上去，是最伤信任的那种错。
     * 填进去的值记进 `pendingInferred`，保存时落成「推断」，界面会照实标出来。
     */
    /**
     * 把一个 id 变成一份模型配置（**纯函数**，不改 state）。
     *
     * 抽出来是为了批量添加（D214）：拉模型一次进来几十条，逐条改 state 会触发几十次
     * 重组；批量路径只改一次。
     */
    fun buildModel(rawId: String): Pair<ProviderModel, Map<String, String>>? {
        val id = rawId.trim()
        if (id.isEmpty()) return null
        val bare = ProviderModel(id = id)
        val match = snapshot?.match(id)
        var (model, written) = if (match != null && !match.how.guessed) {
            ResourceUpdate.fill(bare, match.entry)
        } else {
            // 快照里没有这一条：**至少给聊天模型一个默认**（D209）。
            // 未知模型默认「文本 + 图片」（D211）：目录里没有它，谁也不知道它收不收图；
            // 默认能收，至少不会让用户以为"这个模型不能发图"。
            val seeded = bare.copy(
                inputModalities = listOf("text", "image"),
                outputModalities = listOf("text"),
            )
            seeded to mapOf(
                ModelField.INPUT_MODALITIES to ModelField.valueOf(seeded, ModelField.INPUT_MODALITIES),
                ModelField.OUTPUT_MODALITIES to ModelField.valueOf(seeded, ModelField.OUTPUT_MODALITIES),
            )
        }
        // 思考强度（D210）：快照没给就按"全开 + 允许关闭"落下来。
        if (model.efforts.isEmpty()) {
            model = model.copy(efforts = Efforts.LEVELS.map { it.wire })
            written = written + (ModelField.EFFORTS to ModelField.valueOf(model, ModelField.EFFORTS))
        }
        if (model.allowDisable == null) {
            model = model.copy(allowDisable = true)
            written = written + (ModelField.ALLOW_DISABLE to ModelField.valueOf(model, ModelField.ALLOW_DISABLE))
        }
        return model to written
    }

    fun addModel(rawId: String): ProviderModel? {
        val id = rawId.trim()
        if (id.isEmpty()) return null
        models.firstOrNull { it.id == id }?.let { return it }
        val (model, written) = buildModel(id) ?: return null
        if (written.isNotEmpty()) {
            pendingInferred = pendingInferred.toMutableMap().apply { put(id, written) }
        }
        models = models + model
        if (activeModel.isBlank()) activeModel = id
        return model
    }

    /** 批量加（D214）：一次改 state，拉模型"全选"就靠它。 */
    fun addModels(rawIds: List<String>) {
        var next = models
        var writtenAll = pendingInferred
        val added = mutableListOf<ProviderModel>()
        for (rawId in rawIds) {
            val id = rawId.trim()
            if (id.isEmpty() || next.any { it.id == id }) continue
            val (model, written) = buildModel(id) ?: continue
            if (written.isNotEmpty()) {
                writtenAll = writtenAll.toMutableMap().apply { put(id, written) }
            }
            next = next + model
            added += model
        }
        if (added.isEmpty()) return
        models = next
        pendingInferred = writtenAll
        if (activeModel.isBlank()) activeModel = added.first().id
    }

    /** 批量删：与单条删除同一条口径（sources、activeModel、模型设置一起收拾）。 */
    fun removeModels(ids: List<String>) {
        if (ids.isEmpty()) return
        val gone = ids.toSet()
        // 跟着模型走的设置一起清（D435），与单条删除同一条规矩。
        gone.forEach { modelId -> ProviderWire.clearModel(context, id, modelId) }
        models = models.filterNot { it.id in gone }
        sources = sources - gone
        if (activeModel in gone) activeModel = models.firstOrNull()?.id.orEmpty()
    }

    LaunchedEffect(providerId) {
        if (providerId != null) {
            // 读库和 Keystore 都在 IO 上：解密一次要几十毫秒，放主线程就是掉一帧。
            val loaded = withContext(Dispatchers.IO) {
                ProviderRepository.load(databasePath, providerId)
            }
            loaded.fold(
                onSuccess = { entry ->
                    name = entry.name
                    kind = entry.kind
                    baseUrl = entry.baseUrl
                    apiPath = entry.apiPath.ifBlank { ProviderKinds.defaultPath(entry.kind) }
                    multiEndpoint = entry.multiEndpoint
                    endpoints = entry.endpoints.map { endpoint ->
                        EndpointDraft(
                            kind = endpoint.kind,
                            baseUrl = endpoint.baseUrl,
                            apiPath = endpoint.apiPath.ifBlank { ProviderKinds.defaultPath(endpoint.kind) },
                            customKey = endpoint.keyMode != EndpointKeyModes.INHERIT,
                            multiKey = endpoint.keyMode == EndpointKeyModes.MULTI,
                            project = endpoint.project,
                            region = endpoint.region,
                        )
                    }
                    // 端点密钥的已存提示：解密在 IO 上做（一次几十毫秒，主线程会掉帧）。
                    val kinds = entry.endpoints.map { it.kind }
                    scope.launch {
                        val hints = withContext(Dispatchers.IO) {
                            kinds.associateWith { endpointKind ->
                                Vault.loadScope(context, KeyScopes.endpoint(entry.id, endpointKind))
                                    ?.let(::maskSecret)
                                    .orEmpty()
                            }
                        }
                        endpointKeyHints = hints
                    }
                    models = entry.models
                    activeModel = entry.activeModel
                    sources = entry.fieldSources
                    multiKey = entry.multiKey
                    enabled = entry.enabled
                    // 长按进来的那一条：读到就直接开它的编辑页（只开一次）。
                    if (focusModelId != null) {
                        entry.models.firstOrNull { it.id == focusModelId }?.let { model ->
                            modelDraft = ModelDraft(stored = model, model = model)
                        }
                    }
                    formLoaded = true
                    savedEntry = currentEntry()
                },
                onFailure = { notice = "读不到这份配置：${it.message}" },
            )
            keyOnDisk = withContext(Dispatchers.IO) { ProviderRepository.hasKey(context, providerId) }
            poolKeys = withContext(Dispatchers.IO) {
                if (providerId != null) {
                    KeyPool.load(context, KeyScopes.provider(providerId)).keys.size
                } else {
                    0
                }
            }
            keyHint = withContext(Dispatchers.IO) {
                ProviderRepository.keyHint(context, providerId)
            }
            // 读完了说一声（D349）：列表、编辑两页都要报，不然"正在读库…"还是会被看见。
            PageReady.notifyReadyAfterFrame()
        }
    }

    /**
     * 落库（S2）：写入串行、快照在锁里现拼、写完只在表单没变时回填。
     *
     * 以前每次 persist 都各自起协程：旧的那次晚一步成功，会把新的 models / activeModel
     * 盖回去，还会把写盘期间新加的 pendingInferred 清掉。现在一把锁排到底。
     */
    suspend fun persistNow(announce: Boolean, includeKey: Boolean): Boolean = writeLock.withLock {
        val entry = currentEntry()
        val problem = validateForm(entry)
        if (problem != null) {
            if (announce) {
                notice = problem
                saving = false
            }
            return@withLock false
        }
        val inferredAtStart = pendingInferred
        if (announce) saving = true
        try {
            val stored = withContext(Dispatchers.IO) {
                ProviderRepository.save(databasePath, entry, inferredAtStart)
            }
            if (stored.isFailure) {
                notice = "保存失败：${stored.exceptionOrNull()?.message}"
                return@withLock false
            }
            savedEntry = entry
            autoSaved = true
            // 写盘期间又改过：不回填，免得旧快照盖掉新字（下一次防抖会再写一遍）。
            val stillCurrent = currentEntry() == entry
            if (stillCurrent) {
                models = entry.models
                activeModel = entry.activeModel
            }
            // 只摘掉这次写进去的推断；写盘期间新加的留着。
            pendingInferred = pendingInferred.filter { (modelId, fields) ->
                inferredAtStart[modelId] != fields
            }
            // 落盘之后**现读库**：来源标记是仓库比出来的，界面照抄一份算是两份规矩。
            // 自动保存那条路不读：刚写进去的就是这一份，再读一遍只是多一次往返。
            if (announce) {
                withContext(Dispatchers.IO) { ProviderRepository.load(databasePath, id) }
                    .onSuccess { fresh ->
                        if (currentEntry() == entry) {
                            models = fresh.models
                            sources = fresh.fieldSources
                        }
                    }
            }
            if (includeKey && keyDraft.trim().isNotEmpty()) {
                val secret = keyDraft.trim()
                val keyed = withContext(Dispatchers.IO) { Vault.save(context, id, secret) }
                if (keyed.isFailure) {
                    notice = "配置存了，但密钥没存进去：${keyed.exceptionOrNull()?.message}"
                    return@withLock false
                }
                if (keyDraft.trim() == secret) {
                    keyDraft = ""
                    keyVisible = false
                }
                keyOnDisk = true
                keyHint = withContext(Dispatchers.IO) { ProviderRepository.keyHint(context, id) }
            }
            if (announce) notice = "已保存"
            true
        } finally {
            if (announce) saving = false
        }
    }

    fun persist(announce: Boolean = true, includeKey: Boolean = true) {
        scope.launch { persistNow(announce, includeKey) }
    }

    /** 密钥输入框那一份（S2）：与配置同一条规矩——串行写、离开前 flush。 */
    suspend fun flushKey(): Boolean = keyLock.withLock {
        val secret = keyDraft.trim()
        if (secret.isEmpty()) return@withLock true
        withContext(Dispatchers.IO) { Vault.save(context, id, secret) }.fold(
            onSuccess = {
                keyOnDisk = true
                keyHint = withContext(Dispatchers.IO) { ProviderRepository.keyHint(context, id) }
                true
            },
            onFailure = {
                notice = "密钥没存进去：${it.message}"
                false
            },
        )
    }

    /** 端点自己的单 Key（S2）：同上。 */
    suspend fun flushEndpointKeys(): Boolean = endpointKeyLock.withLock {
        val pending = endpointKeyDrafts.filterValues { it.isNotBlank() }
        if (pending.isEmpty()) return@withLock true
        var ok = true
        for ((endpointKind, secret) in pending) {
            val epScope = KeyScopes.endpoint(id, endpointKind)
            withContext(Dispatchers.IO) { Vault.saveScope(context, epScope, secret.trim()) }.fold(
                onSuccess = {
                    if (endpointKeyDrafts[endpointKind] == secret) {
                        endpointKeyDrafts = endpointKeyDrafts - endpointKind
                    }
                    val hint = withContext(Dispatchers.IO) {
                        Vault.loadScope(context, epScope)?.let(::maskSecret)
                    }
                    endpointKeyHints = endpointKeyHints + (endpointKind to hint.orEmpty())
                },
                onFailure = {
                    notice = "${ProviderKinds.label(endpointKind)} 的密钥没存进去：${it.message}"
                    ok = false
                },
            )
        }
        ok
    }

    /** 返回 / 系统返回都走这一条（S2）：先把没落下的配置与密钥写完，写成功才退。 */
    fun requestLeave() {
        if (leaving) return
        if (!formLoaded || (providerId == null && !autoSaved)) {
            onBack()
            return
        }
        val dirty = currentEntry() != savedEntry
        val hasKey = keyDraft.trim().isNotEmpty()
        val hasEndpointKeys = endpointKeyDrafts.values.any { it.isNotBlank() }
        if (!dirty && !hasKey && !hasEndpointKeys) {
            onBack()
            return
        }
        leaving = true
        scope.launch {
            val configOk = if (dirty) persistNow(announce = true, includeKey = false) else true
            val keyOk = if (configOk) flushKey() else false
            val endpointsOk = if (keyOk) flushEndpointKeys() else false
            leaving = false
            if (configOk && keyOk && endpointsOk) onBack()
        }
    }

    // 改一格就落一格（用户 2026-11-10）：这一页只给"新建"留一颗「保存」。
    // 300 ms 跟输入框自动保存同一套；模型编辑页开着的时候不动手，免得两份改动互相盖。
    // 与盘上那份相同就不写（S2：只打开不编辑 = 写入 0 次）。
    LaunchedEffect(
        name,
        kind,
        baseUrl,
        apiPath,
        multiEndpoint,
        endpoints,
        multiKey,
        enabled,
        models,
        activeModel,
        autoSaved,
        formLoaded,
    ) {
        if (!autoSaved || !formLoaded || modelDraft != null) return@LaunchedEffect
        if (currentEntry() == savedEntry) return@LaunchedEffect
        delay(300)
        persistNow(announce = false, includeKey = false)
    }

    // 端点自己的单 Key（D644 / S2）：停手 800 ms 就写进那个端点的 vault 作用域。
    // 与供应商级那条同一个做法：不走 persist（那边不清输入框）。
    LaunchedEffect(endpointKeyDrafts, autoSaved, formLoaded) {
        if (!autoSaved || !formLoaded) return@LaunchedEffect
        if (endpointKeyDrafts.values.none { it.isNotBlank() }) return@LaunchedEffect
        delay(800)
        flushEndpointKeys()
    }

    // 多 Key 管理页关掉之后（或端点变了）：把每个端点池里的把数重新读一遍。
    LaunchedEffect(poolScope, endpoints.map { it.kind }) {
        if (providerId == null) return@LaunchedEffect
        val counts = withContext(Dispatchers.IO) {
            endpoints.associate { endpoint ->
                endpoint.kind to KeyPool.load(context, KeyScopes.endpoint(id, endpoint.kind)).keys.size
            }
        }
        endpointPools = counts
        poolKeys = if (multiKey) {
            withContext(Dispatchers.IO) { KeyPool.load(context, KeyScopes.provider(id)).keys.size }
        } else {
            poolKeys
        }
    }

    // 密钥单独一条：它不走 persist（那边会把输入框清空，打字打到一半会被抹掉）。
    // 停手 800 ms 就写进 vault，写没写进去看下面那行 Hint。
    LaunchedEffect(keyDraft, autoSaved, formLoaded) {
        if (!autoSaved || !formLoaded) return@LaunchedEffect
        if (keyDraft.trim().isEmpty()) return@LaunchedEffect
        delay(800)
        flushKey()
    }

    /**
     * 拉一次模型清单。
     *
     * 密钥用**当前表单里的值**优先（用户可能刚填完还没保存），没有再读磁盘上那把。
     * [merge] = true 是"拉取模型"（并进列表），false 是"测试连接"（只看通不通）。
     */
    fun pull(reason: String, merge: Boolean) {
        if (fetching) return
        val base = baseUrl.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            notice = "先填 API Base URL（要以 http:// 或 https:// 开头）"
            return
        }
        fetching = true
        fetchNote = null
        scope.launch {
            val key = withContext(Dispatchers.IO) {
                if (multiKey) {
                    KeyPool.pick(context, KeyScopes.provider(id))?.value
                } else {
                    keyDraft.trim().ifEmpty { Vault.load(context, id) }
                }
            }
            val fetched = withContext(Dispatchers.IO) {
                ModelCatalog.fetch(base, kind, key)
            }
            fetching = false
            if (!fetched.ok) {
                // **只报一句**：以前红字写"失败：…"、灰字又写"拉模型失败（HTTP 0）"，
                // 两句说的是同一件事，而"HTTP 0"本身就是没信息。
                fetchNote = "拉模型失败：" + (fetched.error ?: "HTTP ${fetched.status}")
                notice = null
                return@launch
            }
            if (!merge) {
                fetchNote = "通了：HTTP ${fetched.status} · ${fetched.ids.size} 个模型 · ${fetched.durationMs} ms"
                notice = null
                return@launch
            }
            if (fetched.ids.isEmpty()) {
                fetchNote = "端点回了 HTTP ${fetched.status}，但清单是空的"
                notice = null
                return@launch
            }
            // 不再"拉回来就全塞进去"（用户 2026-10-31 的要求）：
            // 清单进一个可搜索的挑选窗口，要哪个点哪个。
            remoteIds = fetched.ids
            remoteNote = "拉回 ${fetched.ids.size} 个模型 · ${fetched.durationMs} ms"
            fetchNote = null
            notice = null
            NLog.i("Provider", "${reason}：拉回 ${fetched.ids.size} 个模型，等用户挑")
        }
    }

    /** 多端点里勾 / 取消一个类型（D644）。取消时顺手把这个端点自己的单 Key 与池清掉。 */
    fun toggleEndpoint(wire: String) {
        if (endpoints.any { it.kind == wire }) {
            endpoints = endpoints.filterNot { it.kind == wire }
            endpointKeyDrafts = endpointKeyDrafts - wire
            endpointKeyHints = endpointKeyHints - wire
            endpointPools = endpointPools - wire
            endpointNotes = endpointNotes - wire
            scope.launch {
                withContext(Dispatchers.IO) {
                    val epScope = KeyScopes.endpoint(id, wire)
                    Vault.clearScope(context, epScope)
                    Vault.clearPoolScope(context, epScope)
                }
            }
            notice = "移除了 ${ProviderKinds.label(wire)} 端点（它的单 Key 与池一起清掉了）"
        } else {
            endpoints = endpoints + EndpointDraft(kind = wire)
        }
    }

    /** 某个端点的「测试连接」：用它自己的地址 / 类型 / KEY（D644）。 */
    fun testEndpoint(draft: EndpointDraft) {
        if (testingKind != null) return
        val base = draft.baseUrl.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            notice = "先填 ${ProviderKinds.label(draft.kind)} 的 API Base URL（要以 http:// 或 https:// 开头）"
            return
        }
        testingKind = draft.kind
        scope.launch {
            val key = withContext(Dispatchers.IO) {
                when {
                    !draft.customKey -> if (multiKey) {
                        KeyPool.pick(context, KeyScopes.provider(id))?.value
                    } else {
                        keyDraft.trim().ifEmpty { Vault.load(context, id) }
                    }
                    draft.multiKey -> KeyPool.pick(context, KeyScopes.endpoint(id, draft.kind))?.value
                    else -> endpointKeyDrafts[draft.kind]?.trim()?.takeIf { it.isNotEmpty() }
                        ?: Vault.loadScope(context, KeyScopes.endpoint(id, draft.kind))
                }
            }
            val fetched = withContext(Dispatchers.IO) { ModelCatalog.fetch(base, draft.kind, key) }
            testingKind = null
            val line = if (fetched.ok) {
                "通了：HTTP ${fetched.status} · ${fetched.ids.size} 个模型 · ${fetched.durationMs} ms"
            } else {
                "失败：" + (fetched.error ?: "HTTP ${fetched.status}")
            }
            endpointNotes = endpointNotes + (draft.kind to line)
        }
    }

    // 表单此刻的形状（D644）：模型列表的端点徽标、模型编辑页的端点解析都用它。
    val shape = ProviderEntry(
        id = id,
        name = name,
        kind = kind,
        baseUrl = baseUrl,
        apiPath = apiPath,
        multiEndpoint = multiEndpoint,
        endpoints = endpoints.map { it.toEndpoint() },
        multiKey = multiKey,
    )

    // 系统返回（S2）：浮层自己还没接管的时候，走与顶栏同一个 requestLeave()。
    BackHandler(
        enabled = modelDraft == null && poolScope == null && remoteIds == null &&
            !resourceOpen && !confirmDelete,
    ) { requestLeave() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            ScreenTopBar(
                title = if (providerId == null) "新建供应商" else name.ifBlank { "供应商" },
                onBack = { requestLeave() },
            ) {
                if (providerId != null && tab == 1 && models.isNotEmpty() && !modelSelecting) {
                    IconActionButton(
                        image = ActionIcons.CheckSquare,
                        description = "多选模型（可以批量删除）",
                        onClick = { modelSelecting = true },
                    )
                }
                if (providerId != null) {
                    IconActionButton(
                        image = ActionIcons.Database,
                        description = "资源更新（用随包快照对齐模型字段）",
                        onClick = { resourceOpen = true },
                    )
                    IconActionButton(
                        image = ActionIcons.Close,
                        description = "删除这个供应商",
                        onClick = { confirmDelete = true },
                    )
                }
            }

            Segmented(
                options = listOf("配置", "模型"),
                selected = tab,
                onSelect = { tab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (tab == 0) {
                    // 启用（D592）：配置子页开头。关掉之后这个供应商不出现在模型选择器里。
                    GroupCard(modifier = Modifier.padding(top = 8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "启用",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "关掉之后，这个供应商不出现在模型选择器里",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = enabled,
                                onCheckedChange = { enabled = it },
                            )
                        }
                    }

                    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                        SectionLabel("名称", modifier = Modifier.padding(start = 14.dp, top = 12.dp))
                        ProviderField(
                            value = name,
                            onChange = { name = it },
                            placeholder = "例如：本机中转 / 官方",
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }

                    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "多端点",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "打开后，同一个供应商可以同时配多个端点（各一个 Base URL / API 路径 / KEY），模型按优先级落到对应端点",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = multiEndpoint,
                                onCheckedChange = { multiEndpoint = it },
                            )
                        }
                    }

                    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                        SectionLabel(
                            if (multiEndpoint) "供应商类型（可多选）" else "供应商类型",
                            modifier = Modifier.padding(start = 14.dp, top = 12.dp),
                        )
                        if (multiEndpoint) {
                            MultiKindGrid(
                                selected = endpoints.map { it.kind },
                                onToggle = { wire -> toggleEndpoint(wire) },
                            )
                        } else {
                            KindGrid(
                                selected = kind,
                                onSelect = { next ->
                                    kind = next
                                    apiPath = ProviderKinds.defaultPath(next)
                                },
                            )
                        }
                        Hint(
                            if (multiEndpoint) {
                                "每个选中的类型各配一个 Base URL / API 路径 / KEY；模型按优先级落到对应端点。"
                            } else {
                                "决定请求体长什么样。选错了不会报错，只会回一段读不懂的话。"
                            },
                        )
                    }

                    if (!multiEndpoint) {
                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            SectionLabel("API Base URL", modifier = Modifier.padding(start = 14.dp, top = 12.dp))
                            ProviderField(
                                value = baseUrl,
                                onChange = { baseUrl = it },
                                placeholder = "https://example.com/v1",
                                keyboard = KeyboardType.Uri,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            SectionLabel("API 路径", modifier = Modifier.padding(start = 14.dp, top = 8.dp))
                            ProviderField(
                                value = apiPath,
                                onChange = { apiPath = it },
                                placeholder = ProviderKinds.defaultPath(kind),
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            Hint("带不带 /v1 看供应商怎么说，这里不替你补。路径按类型给默认值，可以手改。")
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextAction(
                                    label = if (fetching) "测着…" else "测试连接",
                                    onClick = { pull("测试连接", merge = false) },
                                )
                            }
                        }
                    } else {
                        endpoints.forEach { endpoint ->
                            EndpointCard(
                                draft = endpoint,
                                keyDraft = endpointKeyDrafts[endpoint.kind].orEmpty(),
                                keyHint = endpointKeyHints[endpoint.kind]?.takeIf { it.isNotBlank() },
                                poolCount = endpointPools[endpoint.kind],
                                note = endpointNotes[endpoint.kind],
                                testing = testingKind == endpoint.kind,
                                onDraft = { next ->
                                    endpoints = endpoints.map { if (it.kind == next.kind) next else it }
                                },
                                onKeyDraft = { text ->
                                    endpointKeyDrafts = endpointKeyDrafts + (endpoint.kind to text)
                                },
                                onTest = { testEndpoint(endpoint) },
                                onOpenPool = { poolScope = KeyScopes.endpoint(id, endpoint.kind) },
                                onRemove = { toggleEndpoint(endpoint.kind) },
                            )
                        }
                        if (endpoints.isEmpty()) {
                            Hint("还没选端点：先在上面勾一个或多个类型。")
                        }
                    }

                    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                        SectionLabel("管理", modifier = Modifier.padding(start = 14.dp, top = 12.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "多Key模式",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            androidx.compose.material3.Switch(
                                checked = multiKey,
                                onCheckedChange = { multiKey = it },
                            )
                        }
                        if (multiKey) {
                            RowDivider(leading = 14.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (providerId == null) {
                                            notice = "先保存这一份，再往里放 key"
                                        } else {
                                            poolScope = KeyScopes.provider(id)
                                        }
                                    }
                                    .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "多Key管理",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = if (poolKeys == 0) "还没放 key" else "$poolKeys 把",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                Text(
                                    text = "›",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Hint(
                            if (multiKey) {
                                "开着的时候，请求按策略从池里挑一把；池里的 key 与下面那个单独的 API Key 是两份数据。"
                            } else {
                                "打开之后，下面那个单独的 API Key 会收起来，改成从一个池里挑。"
                            },
                        )
                    }

                    if (!multiKey) {
                    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SectionLabel("API Key", modifier = Modifier.weight(1f))
                            TextAction(
                                label = if (keyVisible) "隐藏" else "显示",
                                onClick = { keyVisible = !keyVisible },
                            )
                        }
                        ProviderField(
                            value = keyDraft,
                            onChange = { keyDraft = it },
                            placeholder = if (keyHint == null) "填了才存；从不回显" else "留空 = 不换",
                            secret = !keyVisible,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                        Hint(
                            when {
                                keyHint != null -> "已存：$keyHint。要换就在上面重填，留空不动它。"
                                keyOnDisk -> "存过但解不开（换机或清了数据），要重填一次。"
                                // 文案改了（D471）：`vault/` 现在**会**进备份（清单里那一项默认开）。
                                // 但密文用本机 Keystore 里不可导出的主密钥加密，所以换机之后
                                // 解不开——这件事必须在这里说，不然用户以为带过去就能用。
                                else -> "存在 vault/provider-<id>.bin，Keystore 加密。" +
                                    "会进备份，但只有这台机器解得开；换机之后要重填。"
                            },
                        )
                        // 「清空」（D465）：有些端点（本地 relay、免鉴权的自建服务）**没有密钥**。
                        // 「留空 = 不换」那条规矩在这里正好挡住人——空着保存等于什么都没改，
                        // 而用户想要的恰恰是把它去掉。所以给一个显式动作。
                        //
                        // 只在**真的存过**时出现：没存过的时候摆一颗，用户会以为它清的是输入框。
                        if (keyHint != null || keyOnDisk) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Spacer(Modifier.weight(1f))
                                TextAction(
                                    label = "清空已存密钥",
                                    onClick = {
                                        scope.launch {
                                            // 与代理那一处同一个口径：删掉、并把"存过"的标记置假。
                                            // 不置假的话界面还说"已存"，而实际读出来是 null。
                                            withContext(Dispatchers.IO) { Vault.clear(context, id) }
                                            keyDraft = ""
                                            keyOnDisk = false
                                            keyHint = null
                                            notice = "已清空密钥：这个供应商现在不带鉴权头"
                                        }
                                    },
                                )
                            }
                        }
                    }
                    }

                    if (!autoSaved) {
                        PrimaryButton(
                            label = if (saving) "保存中…" else "保存",
                            enabled = !saving,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            onClick = { persist() },
                        )
                    }

                } else {
                    if (modelSelecting) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "已选 ${modelSelected.size} 项",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            // 全选 / 反选（D214）：模型多的供应商一个个点太费事。
                            // 语义按**当前列表**算，和"看到的即选到的"一致。
                            TextAction(
                                label = "全选",
                                onClick = {
                                    modelDeleteArmed = false
                                    modelSelected = models.map { it.id }.toSet()
                                },
                            )
                            TextAction(
                                label = "反选",
                                onClick = {
                                    modelDeleteArmed = false
                                    modelSelected = models
                                        .filterNot { it.id in modelSelected }
                                        .map { it.id }
                                        .toSet()
                                },
                            )
                            TextAction(
                                label = if (modelDeleteArmed) "确认删除" else "删除",
                                danger = true,
                                onClick = {
                                    when {
                                        modelSelected.isEmpty() -> notice = "先勾几个模型"
                                        // 一条不用确认；多条先上膛，再点一次才删。
                                        modelSelected.size > 1 && !modelDeleteArmed -> {
                                            modelDeleteArmed = true
                                            notice = "再点一次「确认删除」：会删掉 ${modelSelected.size} 个模型"
                                        }
                                        else -> {
                                            val count = modelSelected.size
                                            modelSelected.forEach { gone ->
                                                ProviderWire.clearModel(context, id, gone)
                                            }
                                            models = models.filterNot { it.id in modelSelected }
                                            sources = sources - modelSelected
                                            if (activeModel in modelSelected) {
                                                activeModel = models.firstOrNull()?.id.orEmpty()
                                            }
                                            notice = "删掉了 $count 个模型"
                                            modelSelecting = false
                                            modelSelected = emptySet()
                                            modelDeleteArmed = false
                                            persist()
                                        }
                                    }
                                },
                            )
                            IconActionButton(
                                image = ActionIcons.Close,
                                description = "退出多选",
                                onClick = {
                                    modelSelecting = false
                                    modelSelected = emptySet()
                                },
                            )
                        }
                    }

                    GroupCard(modifier = Modifier.padding(top = 8.dp)) {
                        ReorderableColumn(
                            keys = models.map { it.id },
                            enabled = !modelSelecting,
                            // 模型列表用 1 秒：这里一行一个模型、不会有"误触进入编辑"的顾虑，
                            // 供应商列表才需要 2 秒（那一行长按是要拖整份配置）。
                            holdMillis = 1_000L,
                            onMove = { from, to ->
                                if (from != to) {
                                    val list = models.toMutableList()
                                    if (from in list.indices && to in list.indices) {
                                        list.add(to, list.removeAt(from))
                                        models = list
                                    }
                                }
                            },
                            onDrop = { persist() },
                        ) { index, dragging, drag ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(drag)
                                    .then(
                                        if (dragging) {
                                            Modifier
                                                .shadow(6.dp, RoundedCornerShape(12.dp))
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceContainerHigh,
                                                    RoundedCornerShape(12.dp),
                                                )
                                        } else {
                                            Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)
                                        },
                                    ),
                            ) {
                                if (index > 0) RowDivider(leading = 14.dp)
                                val model = models[index]
                                ModelRow(
                                    model = model,
                                    current = model.id == activeModel,
                                    selecting = modelSelecting,
                                    selected = model.id in modelSelected,
                                    endpoint = if (multiEndpoint) {
                                        EndpointResolver.resolve(shape, model.id).endpoint
                                            ?.let { ProviderKinds.label(it.kind) }
                                            ?: "无端点"
                                    } else {
                                        null
                                    },
                                    onSelect = {
                                        if (modelSelecting) {
                                            modelDeleteArmed = false
                                            modelSelected = if (model.id in modelSelected) {
                                                modelSelected - model.id
                                            } else {
                                                modelSelected + model.id
                                            }
                                        } else {
                                            activeModel = model.id
                                        }
                                    },
                                    onToggleSelect = {
                                        modelSelected = if (model.id in modelSelected) {
                                            modelSelected - model.id
                                        } else {
                                            modelSelected + model.id
                                        }
                                    },
                                    onEdit = {
                                        modelDraft = ModelDraft(stored = model, model = model)
                                    },
                                    onDelete = {
                                        models = models.filterNot { it.id == model.id }
                                        sources = sources - model.id
                                        if (activeModel == model.id) {
                                            activeModel = models.firstOrNull()?.id.orEmpty()
                                        }
                                        // 跟着模型走的设置一起清（D435）：留着它，
                                        // 以后同名模型回来会继承一个用户没选过的档位。
                                        ProviderWire.clearModel(context, id, model.id)
                                        notice = "删掉了 ${model.id}"
                                        persist()
                                    },
                                )
                            }
                        }
                        if (models.isNotEmpty()) RowDivider(leading = 14.dp)
                        AddRow(
                            label = "添加模型",
                            onClick = { modelDraft = ModelDraft() },
                        )
                        RowDivider(leading = 14.dp)
                        AddRow(
                            label = if (fetching) "从端点拉取模型…" else "从端点拉取模型",
                            onClick = { pull("拉取模型", merge = true) },
                        )
                    }

                    Hint("点一行 = 把这一行设成这个供应商的**默认模型**；右边的铅笔是改它。真正发请求用哪个，由助手决定。")

                    val pulled = fetchNote
                    if (pulled != null) {
                        Text(
                            text = pulled,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (pulled.startsWith("失败")) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }

                    if (!autoSaved) {
                        PrimaryButton(
                            label = if (saving) "保存中…" else "保存",
                            enabled = !saving,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            onClick = { persist() },
                        )
                    }
                }

                val line = notice
                if (line != null) {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }

    val remote = remoteIds
    if (remote != null) {
        RemoteModelsPage(
            ids = remote,
            note = remoteNote,
            // **按 id 精确比对**（用户 2026-10-31 的口径）：列表里是 name1、本地存的是 name2 时
            // 不算同一条——既不会显示成"已添加"，删除也不会误删用户改过名字的那一行。
            isLocal = { id -> models.any { it.id == id } },
            // 加进来时自动填快照里有的参数（同一个 `buildModel`，两条入口一个行为）。
            // 批量版（D214）：全选 / 反选一次改一次 state，不逐条重组。
            onAdd = { ids -> addModels(ids) },
            onRemove = { ids -> removeModels(ids) },
            onClose = {
                remoteIds = null
                remoteNote = null
                persist()
            },
        )
    }

    if (resourceOpen) {
        ModelResourceScreen(
            models = models,
            sources = sources,
            // 关掉这一页也走同一次保存（跟模型编辑页的 ✓ 一个口径：
            // 「点完了就该落库」，不要让用户再猜一次要不要按「保存」）。
            onClose = {
                resourceOpen = false
                persist()
            },
            onDelete = { ids ->
                models = models.filterNot { it.id in ids }
                sources = sources - ids
                if (activeModel in ids) activeModel = models.firstOrNull()?.id.orEmpty()
            },
            onApply = { updated, inferred ->
                models = updated
                // 界面上的来源也要跟着变：不然刚更新完，徽标还写着「默认」，
                // 用户会以为这页什么都没干（真正落库由「保存」那一下完成）。
                sources = sources.toMutableMap().apply {
                    inferred.forEach { (modelId, fields) ->
                        val row = (this[modelId] ?: emptyMap()).toMutableMap()
                        fields.keys.forEach { key -> row[key] = FieldSource.Inferred }
                        this[modelId] = row
                    }
                }
                pendingInferred = pendingInferred.toMutableMap().apply {
                    inferred.forEach { (modelId, fields) ->
                        val row = (this[modelId] ?: emptyMap()).toMutableMap()
                        row.putAll(fields)
                        this[modelId] = row
                    }
                }
                resourceOpen = false
                notice = "从快照更新了 ${inferred.values.sumOf { it.size }} 处，记得点「保存」"
            },
        )
    }

    val draft = modelDraft
    if (draft != null) {
        ModelEditPage(
            draft = draft,
            siblings = models.filterNot { it.id == draft.originalId }.map { it.id },
            // 来源徽标的"打开时那一份"：老数据没有这段，全是空的 → 一律「默认」。
            storedSources = sources[draft.originalId].orEmpty(),
            provider = shape,
            onClose = { modelDraft = null },
            onSave = { raw, overrides ->
                // **新加的模型自动填参数**（用户 2026-10-31）：名字对得快照就补上
                // 窗口/输出/能力位/价格，填进去的记成「推断」。
                // 只补空的（`fill` 内部判空），所以用户手填的那几格一个字都不动。
                val match = snapshot?.match(raw.id)
                val (filled, written) = if (
                    !draft.existing && match != null && !match.how.guessed
                ) {
                    ResourceUpdate.fill(raw, match.entry)
                } else {
                    raw to emptyMap()
                }
                if (written.isNotEmpty()) {
                    pendingInferred = pendingInferred.toMutableMap().apply { put(filled.id, written) }
                }
                val updated = filled
                // 改名字就按原位替换，新加就追加：顺序是用户排的，别按 id 重排。
                val index = if (draft.existing) models.indexOfFirst { it.id == draft.originalId } else -1
                models = if (index >= 0) {
                    models.toMutableList().apply { set(index, updated) }
                } else {
                    models + updated
                }
                if (activeModel == draft.originalId || activeModel.isBlank()) {
                    activeModel = updated.id
                }
                // 模型级自定义（D644）：三项开关 + 单 Key 跟着这个模型落盘。
                // 改过 id 的，旧 id 那几格一起清掉（不然换名之后旧设置还在库里躺着）。
                if (draft.existing && draft.originalId != updated.id) {
                    ProviderWire.clearModel(context, id, draft.originalId)
                }
                ModelPrefs.setEndpointBase(context, id, updated.id, overrides.baseUrl)
                ModelPrefs.setApiPath(context, id, updated.id, overrides.apiPath)
                ModelPrefs.setKeyMode(context, id, updated.id, overrides.keyMode)
                if (overrides.keyDraft.isNotBlank()) {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            Vault.saveScope(
                                context,
                                KeyScopes.model(id, updated.id),
                                overrides.keyDraft,
                            )
                        }
                    }
                }
                modelDraft = null
                // 页顶那个 ✓ 就是「保存完毕」（真机反馈 2026-10-31：「自定义好像保存失败，
                // 再点进编辑没看到」——以前它只写回这个表单，用户以为已经落库了）。
                // 现在收起这一页之后立刻走**同一条**保存路径：校验、密钥、现读库都在 persist() 里，
                // 不在这里再抄一遍。校验没过（比如新供应商还没起名）不丢改动，
                // 提示行会说明差什么。
                persist()
            },
        )
    }

    // 多 Key 管理（D644）：页内浮层，压在编辑页上面——推路由会把这一页的草稿状态丢掉。
    val openPool = poolScope
    if (openPool != null) {
        KeyPoolScreen(
            context = context,
            scope = openPool,
            onBack = { poolScope = null },
        )
    }

    if (confirmDelete) {
        ConfirmProviderDelete(
            name = name.ifBlank { id },
            modelCount = models.size,
            onCancel = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    // 这一家底下的模型设置一起清（D435）：供应商没了，那些键永远对不上，
                    // 留着只会让启动那次对账每次都删一遍。
                    val cleared = ModelPrefs.clearProvider(context, id)
                    if (cleared > 0) NLog.i("Provider", "删供应商 $id：清了 $cleared 条模型设置")
                    ProviderRepository.delete(context, databasePath, id).fold(
                        onSuccess = { onDeleted() },
                        onFailure = { notice = "删除失败：${it.message}" },
                    )
                }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 小控件（这一页自己画的，形状跟别的设置页一套）
// ---------------------------------------------------------------------------

/** 一行页顶：返回 + 标题 + 右侧动作。 */
@Composable
private fun ScreenTopBar(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BackButton(onBack = onBack)
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        actions()
    }
}

/** 一组行装在一张卡里：**不拆成一排小卡**，那是最典型的"卡片汤"。 */
@Composable
private fun GroupCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
    ) {
        Column { content() }
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(bottom = 2.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 10.dp),
    )
}

@Composable
private fun SearchRow(value: String, onChange: (String) -> Unit, placeholder: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(
                    imageVector = ActionIcons.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 每一档思考强度的 JSON（D540）。
 *
 * 只画**真的会用到的那几档**：`off` / `auto` 两条，加上用户在「支持的级别」里勾了的那些。
 * 全档位摆出来会让这一块变成二十行——而其中大半这一家模型根本不接受。
 *
 * 每格当场校验：不是 JSON 对象就把边描红并说一句。**不拦保存**（用户可能正在写），
 * 但发请求前 core 还会再校验一次——那一道才是真闸，这里只是让他早点知道。
 */
@Composable
private fun ReasoningTiersBlock(
    tiers: Map<String, String>,
    onChange: (String, String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        for (kind in ReasoningTiers.ALL) {
            val body = tiers[kind.key].orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = kind.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(88.dp),
                )
                ProviderField(
                    value = body,
                    onChange = { onChange(kind.key, it) },
                    placeholder = kind.example,
                    modifier = Modifier.weight(1f),
                )
            }
            ReasoningTiers.problem(body)?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 96.dp, top = 2.dp, bottom = 2.dp),
                )
            }
        }
    }
}

/** 一行输入。自绘：系统 `TextField` 的内边距与圆角跟这套页面里其它控件对不上。 */
@Composable
private fun ProviderField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    secret: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Box(contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboard),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (secret) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            )
        }
    }
}

/**
 * 多端点下的一张端点卡（D644）：Base URL、API 路径、测试连接、自定义 KEY。
 *
 * 自定义 KEY 关着 = 跟随供应商级 KEY（单 Key / 多 Key 池按供应商那一个开关走）；
 * 打开之后可选单 Key / 多 Key 模式，两套数据独立（切模式不搬）。
 */
@Composable
private fun EndpointCard(
    draft: EndpointDraft,
    keyDraft: String,
    keyHint: String?,
    poolCount: Int?,
    note: String?,
    testing: Boolean,
    onDraft: (EndpointDraft) -> Unit,
    onKeyDraft: (String) -> Unit,
    onTest: () -> Unit,
    onOpenPool: () -> Unit,
    onRemove: () -> Unit,
) {
    GroupCard(modifier = Modifier.padding(top = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = ProviderKinds.label(draft.kind),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextAction(label = "移除", danger = true, onClick = onRemove)
        }
        SectionLabel("API Base URL", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
        ProviderField(
            value = draft.baseUrl,
            onChange = { onDraft(draft.copy(baseUrl = it)) },
            placeholder = "https://example.com/v1",
            keyboard = KeyboardType.Uri,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        SectionLabel("API 路径", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
        ProviderField(
            value = draft.apiPath,
            onChange = { onDraft(draft.copy(apiPath = it)) },
            placeholder = ProviderKinds.defaultPath(draft.kind),
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        if (draft.kind == ProviderKinds.WIRE_VERTEX) {
            SectionLabel("项目 ID", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
            ProviderField(
                value = draft.project,
                onChange = { onDraft(draft.copy(project = it)) },
                placeholder = "my-project",
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            SectionLabel("区域", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
            ProviderField(
                value = draft.region,
                onChange = { onDraft(draft.copy(region = it)) },
                placeholder = "us-central1",
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            Hint(
                "Vertex AI 的 KEY 可以填 Access Token（走 Authorization: Bearer），" +
                    "也可以直接贴服务账号 JSON（以 { 开头，自动换 token，过期前 60 秒续）。",
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextAction(
                label = if (testing) "测着…" else "测试连接",
                onClick = onTest,
            )
            val line = note
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (line.startsWith("失败")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        RowDivider(leading = 14.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "自定义 KEY",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Switch(
                checked = draft.customKey,
                onCheckedChange = { onDraft(draft.copy(customKey = it)) },
            )
        }
        if (draft.customKey) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "多 Key 模式",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = draft.multiKey,
                    onCheckedChange = { onDraft(draft.copy(multiKey = it)) },
                )
            }
            if (draft.multiKey) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenPool)
                        .padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "多Key管理",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (poolCount == null || poolCount == 0) "还没放 key" else "$poolCount 把",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        text = "›",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                SectionLabel("API KEY", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
                ProviderField(
                    value = keyDraft,
                    onChange = onKeyDraft,
                    placeholder = if (keyHint == null) "填了才存；从不回显" else "留空 = 不换",
                    secret = true,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Hint(
                    when {
                        keyHint != null -> "已存：$keyHint。要换就在上面重填，留空不动它。"
                        else -> "这个端点自己的单 Key，与池、与供应商级都是独立两份数据。"
                    },
                )
            }
        } else {
            Hint("跟随供应商级 KEY（单 Key / 多 Key 池按下面的开关走）。")
        }
    }
}

/** 多端点里的一个端点草稿（D644）：表单态，保存时才变成 [ProviderEndpoint]。 */
private data class EndpointDraft(
    val kind: String,
    val baseUrl: String = "",
    val apiPath: String = ProviderKinds.defaultPath(kind),
    val customKey: Boolean = false,
    val multiKey: Boolean = false,
    val project: String = "",
    val region: String = "",
) {
    fun toEndpoint(): ProviderEndpoint = ProviderEndpoint(
        kind = kind,
        baseUrl = baseUrl.trim(),
        apiPath = apiPath.trim(),
        keyMode = when {
            !customKey -> EndpointKeyModes.INHERIT
            multiKey -> EndpointKeyModes.MULTI
            else -> EndpointKeyModes.SINGLE
        },
        project = project.trim(),
        region = region.trim(),
    )
}

/** 两行两列的互斥选项（单端点 4 个 wire 形态全摆出来，不做下拉）。 */
@Composable
private fun KindGrid(selected: String, onSelect: (String) -> Unit) {
    val rows = ProviderKinds.SINGLE.chunked(2)
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        rows.forEach { pair ->
            Row(modifier = Modifier.fillMaxWidth()) {
                pair.forEach { kind ->
                    SegmentCell(
                        label = kind.label,
                        selected = kind.wire == selected,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(kind.wire) },
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** 多端点：类型可多选（D644），选中的才出端点卡。 */
@Composable
private fun MultiKindGrid(selected: List<String>, onToggle: (String) -> Unit) {
    val rows = ProviderKinds.ALL.chunked(2)
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        rows.forEach { pair ->
            Row(modifier = Modifier.fillMaxWidth()) {
                pair.forEach { kind ->
                    SegmentCell(
                        label = if (kind.wire in selected) "✓ ${kind.label}" else kind.label,
                        selected = kind.wire in selected,
                        modifier = Modifier.weight(1f),
                        onClick = { onToggle(kind.wire) },
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SegmentCell(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = modifier.padding(4.dp).clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        )
    }
}

/** 页签：2 项互斥，全部可见 → 分段控件，不用下拉、不用底栏。 */
@Composable
private fun Segmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(4.dp)) {
            options.forEachIndexed { index, label ->
                val active = index == selected
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (active) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        Color.Transparent
                    },
                    modifier = Modifier.weight(1f).clickable { onSelect(index) },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (active) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp),
                    )
                }
            }
        }
    }
}

/** 列表里的一行供应商：首字圆标 + 名字 + 类型/模型数 + 「当前」标记。 */
@Composable
private fun ProviderRow(
    entry: ProviderEntry,
    active: Boolean,
    selecting: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onClick: () -> Unit,
) {
    // 停用 = 整体压暗（D483）。用的是 `onSurface` 的透明度而不是换一套颜色：
    // 换色会在深浅两套主题下各错一次，压暗只需要一个 alpha。
    val dim = !entry.enabled
    val titleColor = if (dim) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(
        alpha = if (dim) 0.45f else 1f,
    )
    val avatarColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(
        alpha = if (dim) 0.5f else 1f,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { if (selecting) onToggleSelect() else onClick() }
            .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 多选时行首换成勾选框（不是"在头像旁边再加一个"——那一行会挤成两层信息）。
        if (selecting) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        RoundedCornerShape(6.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(
                        imageVector = ActionIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
        }

        Box(
            modifier = Modifier
                .size(30.dp)
                .background(avatarColor, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = entry.name.take(1).ifEmpty { "?" },
                style = MaterialTheme.typography.labelLarge,
                color = subColor,
            )
        }
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.name.ifBlank { entry.id },
                    style = MaterialTheme.typography.bodyLarge,
                    color = titleColor,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active && !dim) {
                    Text(
                        text = "当前",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            Text(
                text = buildString {
                    append(ProviderKinds.label(entry.kind))
                    append(" · ")
                    append(if (entry.models.isEmpty()) "未选择模型" else "${entry.models.size} 个模型")
                    // 有模型才写"当前那一条"；一条都没有时前面已经写了「未选择模型」。
                    entry.model?.let { append(" · ${it.id}") }
                },
                style = MaterialTheme.typography.labelSmall,
                color = subColor,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        if (selecting) {
            Spacer(Modifier.width(8.dp))
        } else {
            // 启用 / 停用不在列表里点了（D592）：进配置子页，开头那颗开关。
            Text(
                text = "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/**
 * 模型一行（2026-10-31 改）：**选它 / 改它 / 左滑删它**，删除不再放在编辑页里。
 *
 * 为什么左滑而不是右上角垃圾桶：一屏十来个模型时，每行挂一个红色垃圾桶既吵又容易误触；
 * 左滑是一次明确的手势，而且**松手就弹回去**（除非滑过一半）——不会留着一条红色待命。
 * 多选模式下行首是勾选框，这一行不再接受滑动（避免"想勾却滑开"）。
 */
@Composable
private fun ModelRow(
    model: ProviderModel,
    current: Boolean,
    selecting: Boolean,
    selected: Boolean,
    /** 多端点下这个模型解析到的端点（D644）；单端点传 null。 */
    endpoint: String?,
    onSelect: () -> Unit,
    onToggleSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    SwipeDeleteRow(
        resetKey = model.id,
        rowColor = MaterialTheme.colorScheme.surfaceContainerLow,
        swipeEnabled = !selecting,
        deleteDescription = "删除这个模型",
        onClick = { if (selecting) onToggleSelect() else onSelect() },
        onDelete = onDelete,
        contentPadding = PaddingValues(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            when {
                selecting -> SelectBox(checked = selected)
                current -> androidx.compose.material3.Icon(
                    imageVector = ActionIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f).padding(start = 6.dp)) {
            Text(
                text = model.id,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = buildList {
                    if (!model.isChat) add(ModelKinds.label(model.kind))
                    if (endpoint != null) add(endpoint)
                    add(model.summary)
                }.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (!selecting) {
            IconActionButton(
                image = ActionIcons.Pencil,
                description = "改这个模型",
                onClick = onEdit,
                compact = true,
            )
        }
    }
}

/**
 * 列表底部那一行"＋ 添加…"。
 *
 * 它和模型行之间**没有行线**（本来就不属于同一个列表），图标用主色、文字也用主色：
 * 这是一个动作，不是一条数据。
 */
@Composable
private fun AddRow(label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            androidx.compose.material3.Icon(
                imageVector = ActionIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(vertical = 12.dp),
        )
    }
}


/**
 * 一屏只有一个主按钮（填色）。页面底部那颗主按钮。**实现只有一份**（[WideButton]，在 Controls.kt）：
 * 资源更新页与供应商页都要用它，两边各画一颗，圆角 / 高度 / 禁用色迟早就对不上
 * （0.15m 那次"新页面自己画一组控件"就是这么歪的）。
 */
@Composable
private fun PrimaryButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) = WideButton(label = label, enabled = enabled, modifier = modifier, onClick = onClick)

@Composable
private fun SecondaryButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 13.dp),
        )
    }
}

/** 行内文字按钮（「显示 / 隐藏」这种只需一个字的地方）。`danger` 只给"删"这类动作用。 */
@Composable
internal fun TextAction(label: String, onClick: () -> Unit, danger: Boolean = false) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun EmptyProviders(onCreate: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "还没有供应商",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "建一份：填端点、填模型名、存一把钥匙。之后聊天页的 ↑ 就真的会发请求。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
        )
        PrimaryButton(
            label = "新建供应商",
            enabled = true,
            modifier = Modifier.padding(horizontal = 40.dp),
            onClick = onCreate,
        )
    }
}

/**
 * 「从端点拉回来的模型」挑选窗口（用户 2026-10-31 的要求）。
 *
 * 以前拉回来就整份并进列表，几十上百条之后还得一条条删。现在：搜索框 + 一行一个 + 右侧
 * 加/减。加 = 往这份配置里插一条只有 id 的模型（参数留空，让它走默认）；
 * 减 = 从这份配置里删掉**id 完全相同**的那一条（按名字比会误伤用户改过 id 的行）。
 *
 * 这一页同样**不直接落库**：改的是供应商页的表单，关掉时由那一次保存写进去。
 */
@Composable
private fun RemoteModelsPage(
    ids: List<String>,
    note: String?,
    isLocal: (String) -> Boolean,
    /** 批量加 / 删（D214）：单行按钮传一个元素的列表，全选 / 反选传一批。 */
    onAdd: (List<String>) -> Unit,
    onRemove: (List<String>) -> Unit,
    onClose: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    BackHandler(enabled = true) { onClose() }

    val filtered = remember(ids, query) {
        val needle = query.trim()
        if (needle.isEmpty()) ids else ids.filter { it.contains(needle, ignoreCase = true) }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onClose)
                Text(
                    text = "选择模型",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                Text(
                    text = "${filtered.size} / ${ids.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SearchRow(
                value = query,
                onChange = { query = it },
                placeholder = "按名称或 id 过滤",
            )

            // 批量操作（D214）：拉回来的模型动辄几十上百条，一条条点加号不现实。
            // 两颗动作都只作用在**当前过滤结果**上——看得到的就是会动的。
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已加入 ${ids.count { isLocal(it) }} / ${ids.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextAction(
                    label = "全选",
                    onClick = {
                        val missing = filtered.filterNot { isLocal(it) }
                        if (missing.isNotEmpty()) onAdd(missing)
                    },
                )
                TextAction(
                    label = "反选",
                    onClick = {
                        val toAdd = filtered.filterNot { isLocal(it) }
                        val toRemove = filtered.filter { isLocal(it) }
                        if (toRemove.isNotEmpty()) onRemove(toRemove)
                        if (toAdd.isNotEmpty()) onAdd(toAdd)
                    },
                )
            }

            val hint = note
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            if (filtered.isEmpty()) {
                Text(
                    text = if (ids.isEmpty()) "端点没给任何模型" else "没有匹配「${query.trim()}」的模型",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(filtered) { id ->
                        val local = isLocal(id)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .padding(start = 24.dp, end = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = id,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (local) {
                                    Text(
                                        text = "已在这份配置里",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            // 已经在配置里 → 减号（删掉它）；不在 → 加号（加进来）。
                            IconActionButton(
                                image = if (local) ActionIcons.Minus else ActionIcons.Plus,
                                description = if (local) "从这份配置里移除 $id" else "把 $id 加进这份配置",
                                onClick = { if (local) onRemove(listOf(id)) else onAdd(listOf(id)) },
                            )
                        }
                        RowDivider(leading = 24.dp)
                    }
                }
            }

            WideButton(
                label = "完成",
                enabled = true,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                onClick = onClose,
            )
        }
    }
}

/**
 * 模型编辑草稿（D201 第二片）：页面上正在改的那一份 + 打开时库里那一份。
 *
 * 两份都要。只有"打开时的那一份"才能回答**这一格改没改**——每个字段右边那个
 * 来源徽标全靠这个判断（改了 = `自定义`，没改 = 库里记的 `推断` / `默认`）。
 * `stored == null` = 新加的模型：没有"上一份"可比，填了值的格子一律算自定义。
 */
/** 模型级自定义（D644）：开关打开才落值，空 = 不覆盖。 */
private data class ModelEndpointOverrides(
    val baseUrl: String = "",
    val apiPath: String = "",
    val keyMode: String = "",
    val keyDraft: String = "",
)

private data class ModelDraft(
    val stored: ProviderModel? = null,
    val model: ProviderModel = ProviderModel(id = ""),
) {
    val existing: Boolean get() = stored != null
    val originalId: String get() = stored?.id.orEmpty()
}

/**
 * 模型编辑页（D201 第二片）：**整页、三个页签、每格带出处**。
 *
 * 为什么是一层整页浮层而不是路由里的一条：模型是**供应商草稿**的一部分，
 * 拆成路由就有两个写者（模型页直接落库 / 供应商页按「保存」），谁后按谁赢，
 * 而用户看不到这件事——他在供应商页改了一半的端点会被下一次保存盖掉。
 *
 * 三页按"这个问题属于哪一类"分，不按字段多少分：
 *
 * - **基本**：这个模型是什么（ID / 名字 / 类型 / 模态 / 能力 / 限额 / 定价）；
 * - **推理**：它怎么想（方言 / 档位 / 能不能关 / 默认档）；
 * - **高级**：这个请求要不要额外带东西（Headers / Body / 图片 / 内置工具）。
 *
 * 每一格右边是一个来源徽标（`自定义` / `推断` / `默认`），改过的格子多一个 ↺：
 * 点它回到"打开这一页时库里的值"。**现在没有"数据源给的原始值"可回**——
 * 那要等资源更新页把快照读进来，那时 ↺ 才真的回到"推断值"（见 notes/decisions.md D201）。
 *
 * 一部分字段**请求里还不会用到**（Headers / Body / 推理那一批 / 价格 / 模态 / 能力位），
 * 所以每一页底部都写了一句话把这件事说明白：宁可写"现在只记录"，也不做成假开关。
 */
@Composable
private fun ModelEditPage(
    draft: ModelDraft,
    /** 同一个供应商下**别的**模型的 id：用来拦重名。 */
    siblings: List<String>,
    /** 库里这个模型每个字段的来源（D201 第一片）。新模型是空的。 */
    storedSources: Map<String, FieldSource>,
    /** 现在这份供应商（表单里的值）：端点解析与占位都用它（D644）。 */
    provider: ProviderEntry,
    onClose: () -> Unit,
    onSave: (ProviderModel, ModelEndpointOverrides) -> Unit,
) {
    val context = LocalContext.current
    val base = draft.model
    val providerId = provider.id
    // 模型级自定义（D644）：三项开关 + 单 Key 草稿 + 池浮层。
    var baseOn by remember { mutableStateOf(ModelPrefs.endpointBase(context, providerId, draft.originalId) != null) }
    var baseValue by remember { mutableStateOf(ModelPrefs.endpointBase(context, providerId, draft.originalId).orEmpty()) }
    var pathOn by remember { mutableStateOf(ModelPrefs.apiPath(context, providerId, draft.originalId) != null) }
    var pathValue by remember { mutableStateOf(ModelPrefs.apiPath(context, providerId, draft.originalId).orEmpty()) }
    var keyOn by remember { mutableStateOf(ModelPrefs.keyMode(context, providerId, draft.originalId) != null) }
    var keyMulti by remember {
        mutableStateOf(ModelPrefs.keyMode(context, providerId, draft.originalId) == EndpointKeyModes.MULTI)
    }
    var modelKeyDraft by remember { mutableStateOf("") }
    var modelKeyHint by remember { mutableStateOf<String?>(null) }
    var modelPoolCount by remember { mutableStateOf(0) }
    var modelPoolOpen by remember { mutableStateOf(false) }

    var tab by remember { mutableStateOf(0) }
    var id by remember { mutableStateOf(base.id) }
    var name by remember { mutableStateOf(base.name) }
    var kind by remember { mutableStateOf(base.kind) }
    var window by remember { mutableStateOf(base.contextWindow?.toString().orEmpty()) }
    var maxOut by remember { mutableStateOf(base.maxTokens?.toString().orEmpty()) }
    var heat by remember { mutableStateOf(base.temperature?.toString().orEmpty()) }
    var inputs by remember { mutableStateOf(base.inputModalities) }
    var outputs by remember { mutableStateOf(base.outputModalities) }
    var tools by remember { mutableStateOf(base.tools) }
    var canReason by remember { mutableStateOf(base.reasoning) }
    var structured by remember { mutableStateOf(base.structuredOutput) }
    var inPrice by remember { mutableStateOf(base.inputPrice?.toString().orEmpty()) }
    var outPrice by remember { mutableStateOf(base.outputPrice?.toString().orEmpty()) }
    var cacheRead by remember { mutableStateOf(base.cacheReadPrice?.toString().orEmpty()) }
    var cacheWrite by remember { mutableStateOf(base.cacheWritePrice?.toString().orEmpty()) }
    var currency by remember { mutableStateOf(base.currency) }
    var dialect by remember { mutableStateOf(base.reasoningDialect) }
    // 每一档的整段 JSON（D540）：只在方言选成「自定义 JSON」时露出来。
    // 存的是原文——用户正在敲的时候那半截 JSON 还不是 JSON。
    var tiers by remember { mutableStateOf(base.thinkingTiers) }
    var efforts by remember { mutableStateOf(base.efforts) }
    var allowDisable by remember { mutableStateOf(base.allowDisable) }
    var defaultEffort by remember { mutableStateOf(base.defaultEffort) }
    var replayEncrypted by remember { mutableStateOf(base.replayEncryptedReasoning) }
    var sendHistory by remember { mutableStateOf(base.sendHistoryReasoning) }
    var headers by remember { mutableStateOf(base.headers) }
    var bodyRows by remember { mutableStateOf(base.bodyFields) }
    // **三态**：`null` = 没动过。用 Boolean 会在每次保存时凭空写出一个 false，
    // 徽标于是永远显示「自定义」——那不是用户改的。
    var remoteImages by remember { mutableStateOf(base.sendRemoteImages) }
    var builtinTools by remember { mutableStateOf(base.builtinTools) }
    var error by remember { mutableStateOf<String?>(null) }

    // 模型级 KEY 的已存提示 / 池里的把数（D644）：换模型 id 或关掉池浮层时重读。
    LaunchedEffect(providerId, id, modelPoolOpen) {
        if (modelPoolOpen) return@LaunchedEffect
        val scope = KeyScopes.model(providerId, id.trim())
        modelKeyHint = withContext(Dispatchers.IO) { Vault.loadScope(context, scope)?.let(::maskSecret) }
        modelPoolCount = withContext(Dispatchers.IO) { KeyPool.load(context, scope).keys.size }
    }

    // 返回键先关这一层（后注册者优先，轮不到页面栈那条）。
    BackHandler(enabled = true) { onClose() }

    /** 把页面上的字符串**尽量**拼回一个模型：解析不了的数值给 `null`。 */
    fun editing(): ProviderModel = ProviderModel(
        id = id.trim(),
        name = name.trim(),
        kind = kind,
        contextWindow = window.trim().toIntOrNull(),
        maxTokens = maxOut.trim().toIntOrNull(),
        temperature = heat.trim().toDoubleOrNull(),
        inputModalities = Modalities.normalize(inputs, Modalities.INPUT),
        outputModalities = Modalities.normalize(outputs, Modalities.OUTPUT),
        tools = tools,
        reasoning = canReason,
        structuredOutput = structured,
        inputPrice = inPrice.trim().toDoubleOrNull(),
        outputPrice = outPrice.trim().toDoubleOrNull(),
        cacheReadPrice = cacheRead.trim().toDoubleOrNull(),
        cacheWritePrice = cacheWrite.trim().toDoubleOrNull(),
        currency = currency.trim().uppercase(),
        reasoningDialect = dialect,
        thinkingTiers = tiers.filterValues { it.isNotBlank() },
        efforts = Efforts.normalize(efforts),
        allowDisable = allowDisable,
        defaultEffort = defaultEffort,
        replayEncryptedReasoning = replayEncrypted,
        sendHistoryReasoning = sendHistory,
        headers = headers.filter { it.name.isNotBlank() },
        bodyFields = bodyRows.filter { it.name.isNotBlank() },
        sendRemoteImages = remoteImages,
        builtinTools = builtinTools,
    )

    val editingModel = editing()
    // 与仓库保存时**完全同一条**规则（ModelFields.liveSources）：界面说"自定义"的，
    // 存下去也一定是自定义。
    val live = ModelField.liveSources(draft.stored, storedSources, editingModel)
    fun source(key: String): FieldSource = live[key] ?: FieldSource.Default
    fun dirty(key: String): Boolean = draft.stored != null && source(key) == FieldSource.Custom

    /** ↺：把这一格改回"打开这一页时库里的值"。 */
    fun reset(key: String) {
        when (key) {
            ModelField.ID -> id = base.id
            ModelField.NAME -> name = base.name
            ModelField.KIND -> kind = base.kind
            ModelField.CONTEXT_WINDOW -> window = base.contextWindow?.toString().orEmpty()
            ModelField.MAX_TOKENS -> maxOut = base.maxTokens?.toString().orEmpty()
            ModelField.TEMPERATURE -> heat = base.temperature?.toString().orEmpty()
            ModelField.INPUT_MODALITIES -> inputs = base.inputModalities
            ModelField.OUTPUT_MODALITIES -> outputs = base.outputModalities
            ModelField.TOOLS -> tools = base.tools
            ModelField.REASONING -> canReason = base.reasoning
            ModelField.STRUCTURED_OUTPUT -> structured = base.structuredOutput
            ModelField.INPUT_PRICE -> inPrice = base.inputPrice?.toString().orEmpty()
            ModelField.OUTPUT_PRICE -> outPrice = base.outputPrice?.toString().orEmpty()
            ModelField.CACHE_READ_PRICE -> cacheRead = base.cacheReadPrice?.toString().orEmpty()
            ModelField.CACHE_WRITE_PRICE -> cacheWrite = base.cacheWritePrice?.toString().orEmpty()
            ModelField.CURRENCY -> currency = base.currency
            ModelField.REASONING_DIALECT -> dialect = base.reasoningDialect
            ModelField.THINKING_TIERS -> tiers = base.thinkingTiers
            ModelField.EFFORTS -> efforts = base.efforts
            ModelField.ALLOW_DISABLE -> allowDisable = base.allowDisable
            ModelField.DEFAULT_EFFORT -> defaultEffort = base.defaultEffort
            ModelField.REPLAY_ENCRYPTED -> replayEncrypted = base.replayEncryptedReasoning
            ModelField.SEND_HISTORY_REASONING -> sendHistory = base.sendHistoryReasoning
            ModelField.HEADERS -> headers = base.headers
            ModelField.BODY -> bodyRows = base.bodyFields
            ModelField.REMOTE_IMAGES -> remoteImages = base.sendRemoteImages == true
            ModelField.BUILTIN_TOOLS -> builtinTools = base.builtinTools
        }
    }

    // 保存（页顶右上角那个 ＋ / ✓）。校验与落点都在这儿，别在按钮里再写一遍。
    val save: () -> Unit = {
        val cleanId = id.trim()
        val parsedWindow = window.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
        val parsedTokens = maxOut.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
        val parsedHeat = heat.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
        // 价格：空 = 没填（允许）；填了就得是 0 或更大的数。
        val badPrice = listOf(inPrice, outPrice, cacheRead, cacheWrite).any { raw ->
            val text = raw.trim()
            text.isNotEmpty() && (text.toDoubleOrNull()?.let { it >= 0.0 } != true)
        }
        when {
            cleanId.isEmpty() -> {
                tab = 0
                error = "模型 ID 不能是空的"
            }

            siblings.any { it == cleanId } -> {
                tab = 0
                error = "这个供应商下已经有「$cleanId」了"
            }

            window.trim().isNotEmpty() && (parsedWindow == null || parsedWindow <= 0) -> {
                tab = 0
                error = "上下文窗口要填正整数"
            }

            maxOut.trim().isNotEmpty() && (parsedTokens == null || parsedTokens <= 0) -> {
                tab = 0
                error = "最大输出要填正整数"
            }

            heat.trim().isNotEmpty() && (parsedHeat == null || parsedHeat < 0.0 || parsedHeat > 2.0) -> {
                tab = 0
                error = "温度是 0 到 2 之间的小数"
            }

            badPrice -> {
                tab = 0
                error = "定价要填 0 或更大的数字（每 100 万 token）"
            }

            // 按档位的 JSON（D540）：写歪了**在这里拦**，别等发请求时由 core 报回来——
            // 那时候用户已经在聊天页了，而这一页才是他改的地方。
            tiers.entries.firstOrNull { ReasoningTiers.problem(it.value) != null } != null -> {
                val bad = tiers.entries.first { ReasoningTiers.problem(it.value) != null }
                tab = 1
                error = "「${ReasoningTiers.label(bad.key)}」那一格：${ReasoningTiers.problem(bad.value)}"
            }

            defaultEffort.isNotEmpty() && defaultEffort !in Efforts.normalize(efforts) -> {
                tab = 1
                error = "默认级别要先在「支持的级别」里勾上"
            }

            bodyRows.any { row -> row.name.isBlank() && row.value.isNotBlank() } -> {
                tab = 2
                error = "有 Body 行只填了值、没填名字"
            }

            bodyRows.any { row -> ProviderRepository.bodyKeyReserved(row.name) } -> {
                tab = 2
                error = "messages / model / stream / tools 由核心写，Body 里不能填这几把键"
            }

            bodyRows.any {
                it.name.isNotBlank() && !ProviderRepository.bodyValueOk(it.value)
            } -> {
                tab = 2
                error = "Body 的值要写成 JSON：字符串带引号（\"abc\"），数字/对象/数组照写"
            }

            headers.any { it.name.isBlank() && it.value.isNotBlank() } -> {
                tab = 2
                error = "有 Header 只填了值、没填名字"
            }

            headers.any { it.name.contains(':') || it.name.contains('\n') } -> {
                tab = 2
                error = "Header 名里不能有冒号或换行"
            }

            baseOn && baseValue.isBlank() -> {
                tab = 3
                error = "自定义 Base URL 打开了，地址还没填"
            }

            baseOn && !baseValue.trim().startsWith("http://") &&
                !baseValue.trim().startsWith("https://") -> {
                tab = 3
                error = "自定义 Base URL 要以 http:// 或 https:// 开头"
            }

            pathOn && pathValue.isBlank() -> {
                tab = 3
                error = "自定义 API 路径打开了，路径还没填"
            }

            else -> onSave(
                editingModel.copy(id = cleanId),
                ModelEndpointOverrides(
                    baseUrl = if (baseOn) baseValue.trim() else "",
                    apiPath = if (pathOn) pathValue.trim() else "",
                    keyMode = when {
                        !keyOn -> ""
                        keyMulti -> EndpointKeyModes.MULTI
                        else -> EndpointKeyModes.SINGLE
                    },
                    keyDraft = if (keyOn && !keyMulti) modelKeyDraft.trim() else "",
                ),
            )
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onClose)
                Text(
                    text = if (draft.existing) "改模型" else "添加模型",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                // 添加 = ＋、编辑 = ✓（用户 2026-10-31 给的图）。
                // 两个动作都是"提交这一页"，只是图标不同——**不写文字**，但读屏要能念出来。
                IconActionButton(
                    image = if (draft.existing) ActionIcons.Check else ActionIcons.Plus,
                    // description 是读屏念的，也是「这个图标到底干了什么」的唯一说明：
                    // **它会落库**（保存整份供应商配置），不是"只改表单"。
                    description = if (draft.existing) "保存这个模型并返回" else "添加这个模型并返回",
                    onClick = save,
                )
            }

            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Segmented(
                    options = listOf("基本", "推理", "高级", "端点"),
                    selected = tab,
                    onSelect = { tab = it },
                )
            }

            // 红字放在页签下面、内容上面：它与"哪一页"无关，切页之后也还在。
            val line = error
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                when (tab) {
                    0 -> {
                        GroupCard(modifier = Modifier.padding(top = 6.dp)) {
                            ModelFieldHead("模型 ID", source(ModelField.ID), dirty(ModelField.ID), top = true) { reset(ModelField.ID) }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ProviderField(
                                    value = id,
                                    onChange = { id = it },
                                    placeholder = "供应商那边怎么写的就怎么填",
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                )
                                IconActionButton(
                                    image = ActionIcons.Copy,
                                    description = "复制模型 ID",
                                    compact = true,
                                    onClick = { putClipboard(context, "模型 ID", id.trim()) },
                                )
                            }
                            Hint("改 ID 等于换成另一个模型；同一个供应商下不能重名。")
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("显示名（可空）", source(ModelField.NAME), dirty(ModelField.NAME), top = true) { reset(ModelField.NAME) }
                            ProviderField(
                                value = name,
                                onChange = { name = it },
                                placeholder = "聊天页顶部显示它；空 = 用 ID",
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("类型", source(ModelField.KIND), dirty(ModelField.KIND), top = true) { reset(ModelField.KIND) }
                            Row(modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp)) {
                                ModelKinds.ALL.forEachIndexed { index, option ->
                                    if (index > 0) Spacer(Modifier.width(8.dp))
                                    DialogButton(
                                        label = option.label,
                                        primary = kind == option.wire,
                                        onClick = { kind = option.wire },
                                    )
                                }
                            }
                            Hint(
                                if (kind == ModelKinds.CHAT) {
                                    "只有「聊天」型的会出现在聊天页与助手页的模型选择器里。"
                                } else {
                                    "「${ModelKinds.label(kind)}」不会出现在聊天页的选择器里——那里只列聊天模型。"
                                },
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("输入模式", source(ModelField.INPUT_MODALITIES), dirty(ModelField.INPUT_MODALITIES), top = true) { reset(ModelField.INPUT_MODALITIES) }
                            ChipGrid(
                                options = Modalities.INPUT,
                                selected = inputs,
                                onToggle = { wire ->
                                    inputs = toggle(inputs, wire, Modalities.INPUT)
                                },
                            )
                            Hint(
                                "勾出来的是**这个模型收得下**的东西。空着 = 不知道——" +
                                    "不知道的时候图片入口**不会**被拦（D210：拿推断值拦人比让上游报错更糟）。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("输出模式", source(ModelField.OUTPUT_MODALITIES), dirty(ModelField.OUTPUT_MODALITIES), top = true) { reset(ModelField.OUTPUT_MODALITIES) }
                            ChipGrid(
                                options = Modalities.OUTPUT,
                                selected = outputs,
                                onToggle = { wire ->
                                    outputs = toggle(outputs, wire, Modalities.OUTPUT)
                                },
                            )
                            Hint("输出侧没有 PDF / 视频：现在没有哪家生成得了它们，摆上去就是点不出东西的选项。")
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("工具调用", source(ModelField.TOOLS), dirty(ModelField.TOOLS), top = true) { reset(ModelField.TOOLS) }
                            TriChoices(tools, "支持", "不支持") { tools = it }
                            ModelFieldHead("推理", source(ModelField.REASONING), dirty(ModelField.REASONING), top = false) { reset(ModelField.REASONING) }
                            TriChoices(canReason, "支持", "不支持") { canReason = it }
                            ModelFieldHead("结构化输出", source(ModelField.STRUCTURED_OUTPUT), dirty(ModelField.STRUCTURED_OUTPUT), top = false) { reset(ModelField.STRUCTURED_OUTPUT) }
                            TriChoices(structured, "支持", "不支持") { structured = it }
                            Hint(
                                "三个都是三态：「不知道」不是「不支持」——没数据时不要替模型说它能或不能。" +
                                    "勾成「不支持」的地方，界面上对应功能该置灰（现在还没有置灰的读取点）。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            Hint(
                                "这些数字从哪来（D210，都是公开事实字段，脚本 `scripts/fetch_models.py`）：\n" +
                                    "· 上下文窗口 / 最大输出 / 价格 / 工具 / 推理 / 结构化输出 / 档位 → models.dev（MIT）为主，\n" +
                                    "  OpenRouter 与 aihubmix 补覆盖；\n" +
                                    "· 输入 / 输出模态 → models.dev 的 `modalities`，其次 OpenRouter 的 `architecture`；\n" +
                                    "· 没有一手来源的格子一律标「推断」，改一格就变「自定义」。\n" +
                                    "推断出来的模态**不会**用来灰掉图片入口——真机上见过快照写「纯文本」、实际能收图的模型。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("上下文窗口（可空）", source(ModelField.CONTEXT_WINDOW), dirty(ModelField.CONTEXT_WINDOW), top = true) { reset(ModelField.CONTEXT_WINDOW) }
                            ProviderField(
                                value = window,
                                onChange = { window = it },
                                placeholder = "例如 128000",
                                keyboard = KeyboardType.Number,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("最大输出（可空）", source(ModelField.MAX_TOKENS), dirty(ModelField.MAX_TOKENS), top = false) { reset(ModelField.MAX_TOKENS) }
                            ProviderField(
                                value = maxOut,
                                onChange = { maxOut = it },
                                placeholder = "例如 8192；空 = 不传",
                                keyboard = KeyboardType.Number,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("温度（可空）", source(ModelField.TEMPERATURE), dirty(ModelField.TEMPERATURE), top = false) { reset(ModelField.TEMPERATURE) }
                            ProviderField(
                                value = heat,
                                onChange = { heat = it },
                                placeholder = "例如 0.7；空 = 不传",
                                keyboard = KeyboardType.Decimal,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            Hint(
                                "窗口填了才显示占用百分比，压缩判据也按它算；输出与温度每次请求都会带" +
                                    "（助手页也填了的话，那里填的优先——模型这份是这个模型的常态）。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("定价：输入（每 100 万 token）", source(ModelField.INPUT_PRICE), dirty(ModelField.INPUT_PRICE), top = true) { reset(ModelField.INPUT_PRICE) }
                            ProviderField(
                                value = inPrice,
                                onChange = { inPrice = it },
                                placeholder = "例如 0.27",
                                keyboard = KeyboardType.Decimal,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("定价：输出", source(ModelField.OUTPUT_PRICE), dirty(ModelField.OUTPUT_PRICE), top = false) { reset(ModelField.OUTPUT_PRICE) }
                            ProviderField(
                                value = outPrice,
                                onChange = { outPrice = it },
                                placeholder = "例如 1.1",
                                keyboard = KeyboardType.Decimal,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("定价：缓存读取（可空）", source(ModelField.CACHE_READ_PRICE), dirty(ModelField.CACHE_READ_PRICE), top = false) { reset(ModelField.CACHE_READ_PRICE) }
                            ProviderField(
                                value = cacheRead,
                                onChange = { cacheRead = it },
                                placeholder = "没有缓存价就留空",
                                keyboard = KeyboardType.Decimal,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("定价：缓存写入（可空）", source(ModelField.CACHE_WRITE_PRICE), dirty(ModelField.CACHE_WRITE_PRICE), top = false) { reset(ModelField.CACHE_WRITE_PRICE) }
                            ProviderField(
                                value = cacheWrite,
                                onChange = { cacheWrite = it },
                                placeholder = "没有缓存价就留空",
                                keyboard = KeyboardType.Decimal,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            ModelFieldHead("货币", source(ModelField.CURRENCY), dirty(ModelField.CURRENCY), top = false) { reset(ModelField.CURRENCY) }
                            ProviderField(
                                value = currency,
                                onChange = { currency = it },
                                placeholder = "USD",
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            Hint(
                                "**现在只记录**：没有哪一处按它算过钱。等你真要看花费时，它才变成读取点——" +
                                    "所以这一格空着也不算错，别为了填满而猜。",
                            )
                        }

                        Hint(
                            "这一页里，类型 / 窗口 / 最大输出 / 温度真的会进请求；" +
                                "模态、能力位、定价现在只跟着配置一起存（导出、备份会带走），请求里还不会用到。",
                        )
                    }

                    1 -> {
                        GroupCard(modifier = Modifier.padding(top = 6.dp)) {
                            ModelFieldHead("推理方言", source(ModelField.REASONING_DIALECT), dirty(ModelField.REASONING_DIALECT), top = true) { reset(ModelField.REASONING_DIALECT) }
                            ChoiceRow(
                                value = dialect,
                                options = ReasoningDialects.ALL,
                                onSelect = { dialect = it },
                            )
                            Hint(
                                if (dialect == ReasoningDialects.CUSTOM) {
                                    "选成「自定义 JSON」之后，**每一档**的字段由下面那一块决定——" +
                                        "常规字段一个都不注，用户写什么就发什么。"
                                } else {
                                    "思考这一档**注到哪个字段上**。留「自动」就按供应商类型选——" +
                                        "选错了不会报错，只会得到一段读不懂的话。" +
                                        "要按档位写整段 JSON，把这一格选成「自定义 JSON」。"
                                },
                            )
                        }

                        // 按档位写 JSON（D540）：只有方言选成「自定义 JSON」时才出现。
                        //
                        // 为什么绑在方言上而不是另开一页：这两件事说的是同一个问题
                        // ——"思考字段长什么样"。分成两页之后，用户会以为它们是两个独立的开关。
                        if (dialect == ReasoningDialects.CUSTOM) {
                            GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                                ModelFieldHead(
                                    "每一档的 JSON",
                                    source(ModelField.THINKING_TIERS),
                                    dirty(ModelField.THINKING_TIERS),
                                    top = true,
                                ) { reset(ModelField.THINKING_TIERS) }
                                Hint(
                                    "这一格决定发什么。键是档位（off / auto / none / low / high …），" +
                                        "值是一段 JSON，**原样并进请求体**。留空的档位什么都不发。",
                                )
                                ReasoningTiersBlock(
                                    tiers = tiers,
                                    onChange = { key, body ->
                                        tiers = if (body.isBlank()) {
                                            tiers - key
                                        } else {
                                            tiers + (key to body)
                                        }
                                    },
                                )
                                Hint(
                                    "例：DeepSeek 关思考要 `{\"thinking\":{\"type\":\"disabled\"}}`，" +
                                        "填在 off 那一格；开思考只要 `{\"reasoning_effort\":\"high\"}`。" +
                                        "格式不对时这一页会当场拦下来，不会发出去再报错。",
                                )
                            }
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("支持的级别", source(ModelField.EFFORTS), dirty(ModelField.EFFORTS), top = true) { reset(ModelField.EFFORTS) }
                            ChipGrid(
                                options = Efforts.LEVELS,
                                selected = efforts,
                                onToggle = { wire -> efforts = toggle(efforts, wire, Efforts.LEVELS) },
                                perRow = 3,
                            )
                            Hint(
                                "只勾这个模型真接受的档。空着 = 按**全开**处理（D210）；" +
                                    "新建模型时默认就是全开 + 允许关闭，改过的格子会变成「自定义」。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("允许关闭", source(ModelField.ALLOW_DISABLE), dirty(ModelField.ALLOW_DISABLE), top = true) { reset(ModelField.ALLOW_DISABLE) }
                            TriChoices(allowDisable, "可以关", "不能关") { allowDisable = it }
                            Hint(
                                "有些模型只能开、不能关（传了 `none` 会 400）。" +
                                    "新建模型默认「可以关」；不知道就留「不知道」，聊天页按可以关处理。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("默认级别", source(ModelField.DEFAULT_EFFORT), dirty(ModelField.DEFAULT_EFFORT), top = true) { reset(ModelField.DEFAULT_EFFORT) }
                            val chosen = Efforts.normalize(efforts)
                            if (chosen.isEmpty()) {
                                Hint("先在上一块里勾出支持的级别，这里才有得选。")
                            } else {
                                ChipGrid(
                                    options = Efforts.LEVELS.filter { it.wire in chosen },
                                    selected = listOf(defaultEffort),
                                    onToggle = { wire ->
                                        defaultEffort = if (defaultEffort == wire) "" else wire
                                    },
                                    perRow = 3,
                                )
                                Hint("不选 = 每次都由助手页那份「思考」决定。")
                            }
                            Hint(
                                "这一页真的会进请求：助手页选了一档就用它，助手页留「自动」时才用这里的" +
                                    "「默认级别」；方言决定它注到哪个字段上。勾了「支持的级别」之后，发请求时" +
                                    "选了没勾的那一档会当场报错并点名——不会悄悄改成最近的一档。",
                            )
                        }

                        // 回传加密思维链（D592）：Claude 的 signature、Responses 的
                        // encrypted_content、Gemini 的 thoughtSignature。
                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead(
                                "回传加密思维链",
                                source(ModelField.REPLAY_ENCRYPTED),
                                dirty(ModelField.REPLAY_ENCRYPTED),
                                top = true,
                            ) { reset(ModelField.REPLAY_ENCRYPTED) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "回传加密思维链",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.Switch(
                                    checked = replayEncrypted,
                                    onCheckedChange = { replayEncrypted = it },
                                )
                            }
                            Hint(
                                "开着时，模型给的加密思考（带签名的那种）会在下一轮原样带回去。" +
                                    "消息被编辑、压缩过之后指纹对不上，那一条就不会回传——" +
                                    "不会把对不上的思考喂给模型。关掉就是一律不带。",
                            )
                        }

                        // 发送历史思考（D593）：关掉之后历史思考在发送前清掉。
                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead(
                                "发送历史思考",
                                source(ModelField.SEND_HISTORY_REASONING),
                                dirty(ModelField.SEND_HISTORY_REASONING),
                                top = true,
                            ) { reset(ModelField.SEND_HISTORY_REASONING) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "发送历史思考",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.Switch(
                                    checked = sendHistory,
                                    onCheckedChange = { sendHistory = it },
                                )
                            }
                            Hint(
                                "关掉之后，历史里的思考块在发送前会被清掉（当前这一轮的思考照常生成）。" +
                                    "长线任务里旧思考容易干扰新判断，关掉更好；代价是前缀缓存命中率会低一些。",
                            )
                        }
                    }

                    2 -> {
                        GroupCard(modifier = Modifier.padding(top = 6.dp)) {
                            ModelFieldHead("自定义 Headers", source(ModelField.HEADERS), dirty(ModelField.HEADERS), top = true) { reset(ModelField.HEADERS) }
                            headers.forEachIndexed { index, header ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ProviderField(
                                        value = header.name,
                                        onChange = { value ->
                                            headers = headers.toMutableList().also {
                                                it[index] = it[index].copy(name = value)
                                            }
                                        },
                                        placeholder = "名字",
                                        modifier = Modifier.weight(1f),
                                    )
                                    ProviderField(
                                        value = header.value,
                                        onChange = { value ->
                                            headers = headers.toMutableList().also {
                                                it[index] = it[index].copy(value = value)
                                            }
                                        },
                                        placeholder = "值",
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextAction(
                                        label = "删",
                                        danger = true,
                                        onClick = { headers = headers.filterIndexed { i, _ -> i != index } },
                                    )
                                }
                            }
                            AddRow(
                                label = "添加一行",
                                onClick = { headers = headers + HeaderRow("", "") },
                            )
                            Hint(
                                "每次请求都会带上。host / content-length / content-type / accept 这类" +
                                    "由核心自己写的头部不能覆盖，重名也会在保存前被拦住。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("自定义 Body", source(ModelField.BODY), dirty(ModelField.BODY), top = true) { reset(ModelField.BODY) }
                            bodyRows.forEachIndexed { index, field ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ProviderField(
                                        value = field.name,
                                        onChange = { value ->
                                            bodyRows = bodyRows.toMutableList().also {
                                                it[index] = it[index].copy(name = value)
                                            }
                                        },
                                        placeholder = "键",
                                        modifier = Modifier.weight(1f),
                                    )
                                    ProviderField(
                                        value = field.value,
                                        onChange = { value ->
                                            bodyRows = bodyRows.toMutableList().also {
                                                it[index] = it[index].copy(value = value)
                                            }
                                        },
                                        placeholder = "JSON 值",
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextAction(
                                        label = "删",
                                        danger = true,
                                        onClick = {
                                            bodyRows = bodyRows.filterIndexed { i, _ -> i != index }
                                        },
                                    )
                                }
                            }
                            AddRow(
                                label = "添加一行",
                                onClick = { bodyRows = bodyRows + BodyRow("", "") },
                            )
                            Hint(
                                "值写成 **JSON**：数字 `0.2`、布尔 `true`、对象 `{\"a\":1}`、字符串要带引号 " +
                                    "`\"text\"`。每次请求都会并进去，排在你填的温度/输出上限之后" +
                                    "（同名的键以这里为准）。messages / model / stream / tools 由核心写，填了会被拒。",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SectionLabel("远程图片链接", modifier = Modifier.weight(1f))
                                SourceBadge(source(ModelField.REMOTE_IMAGES))
                                if (dirty(ModelField.REMOTE_IMAGES)) {
                                    IconActionButton(
                                        image = ActionIcons.RotateCcw,
                                        description = "把「远程图片链接」改回保存前那一份",
                                        compact = true,
                                        onClick = { reset(ModelField.REMOTE_IMAGES) },
                                    )
                                }
                                Spacer(Modifier.size(8.dp))
                                androidx.compose.material3.Switch(
                                    checked = remoteImages == true,
                                    onCheckedChange = { remoteImages = it },
                                )
                            }
                            Hint(
                                "允许时，MCP 工具返回的**图片链接**按链接直接发（`image_url` 收 http 地址），" +
                                    "不下载、不转 base64。关着时那些链接**不进上下文**，只在回执里说一句。" +
                                    "只影响链接那一类；本地图片照旧内联。" +
                                    "（Anthropic 与 Gemini 不收远程图片链接，那两家上开了也会被拒，并说清原因。）",
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            ModelFieldHead("内置工具", source(ModelField.BUILTIN_TOOLS), dirty(ModelField.BUILTIN_TOOLS), top = true) { reset(ModelField.BUILTIN_TOOLS) }
                            TriChoices(builtinTools, "允许", "不允许") { builtinTools = it }
                            Hint(
                                "供应商侧自带的那类工具（联网搜索）。**允许**时按端口加进请求：" +
                                    "Anthropic 加 `web_search`、Responses 加 `web_search`、" +
                                    "OpenAI 兼容加 `web_search_options`。" +
                                    "Gemini 的搜索与自定义工具**不能同发**（上游 400），" +
                                    "而这一版每轮都声明工具，所以那条路上开不开都不会发出去。" +
                                    "不知道就留「不知道」——不会替你去开。",
                            )
                        }
                    }
                    3 -> {
                        val pick = EndpointResolver.resolve(provider, id.trim())
                        val endpoint = pick.endpoint
                        val effBase = if (baseOn && baseValue.isNotBlank()) {
                            baseValue.trim()
                        } else {
                            endpoint?.baseUrl?.trim().orEmpty()
                        }
                        val effPath = if (pathOn && pathValue.isNotBlank()) {
                            pathValue.trim()
                        } else {
                            endpoint?.apiPath?.trim().orEmpty()
                                .ifBlank { ProviderKinds.defaultPath(endpoint?.kind.orEmpty()) }
                        }
                        GroupCard(modifier = Modifier.padding(top = 6.dp)) {
                            SectionLabel("端点类型", modifier = Modifier.padding(start = 14.dp, top = 12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (endpoint == null) "—" else ProviderKinds.label(endpoint.kind),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = pick.why,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                Text(
                                    text = if (provider.multiEndpoint) "按供应商端点解析" else "跟随供应商设置",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Hint(
                                if (provider.multiEndpoint) {
                                    "多端点下这里不给自由选：按优先级 / 独有算。要换地址用下面的自定义。"
                                } else {
                                    "单端点：请求发到供应商配的那个地址。要换地址用下面的自定义。"
                                },
                            )
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "自定义 Base URL",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.Switch(
                                    checked = baseOn,
                                    onCheckedChange = { baseOn = it },
                                )
                            }
                            if (baseOn) {
                                ProviderField(
                                    value = baseValue,
                                    onChange = { baseValue = it },
                                    placeholder = endpoint?.baseUrl?.trim().orEmpty().ifBlank { "https://…" },
                                    keyboard = KeyboardType.Uri,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                            RowDivider(leading = 14.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "自定义 API 路径",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.Switch(
                                    checked = pathOn,
                                    onCheckedChange = { pathOn = it },
                                )
                            }
                            if (pathOn) {
                                ProviderField(
                                    value = pathValue,
                                    onChange = { pathValue = it },
                                    placeholder = endpoint?.apiPath?.trim().orEmpty()
                                        .ifBlank { ProviderKinds.defaultPath(endpoint?.kind.orEmpty()) },
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                            RowDivider(leading = 14.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "自定义 KEY",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.Switch(
                                    checked = keyOn,
                                    onCheckedChange = { keyOn = it },
                                )
                            }
                            if (keyOn) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "多 Key 模式",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    androidx.compose.material3.Switch(
                                        checked = keyMulti,
                                        onCheckedChange = { keyMulti = it },
                                    )
                                }
                                if (keyMulti) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { modelPoolOpen = true }
                                            .padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "多Key管理",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = if (modelPoolCount == 0) "还没放 key" else "$modelPoolCount 把",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(top = 2.dp),
                                            )
                                        }
                                        Text(
                                            text = "›",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Hint("池与单 Key 是两份独立数据：开关切回来，单 Key 还是原来那一把。")
                                } else {
                                    SectionLabel("API KEY", modifier = Modifier.padding(start = 14.dp, top = 6.dp))
                                    ProviderField(
                                        value = modelKeyDraft,
                                        onChange = { modelKeyDraft = it },
                                        placeholder = if (modelKeyHint == null) "填了才存；从不回显" else "留空 = 不换",
                                        secret = true,
                                        modifier = Modifier.padding(horizontal = 8.dp),
                                    )
                                    Hint(
                                        if (modelKeyHint != null) {
                                            "已存：$modelKeyHint。要换就在上面重填，留空不动它。"
                                        } else {
                                            "模型自定义 KEY 只给这个模型用；与端点 / 供应商级独立。"
                                        },
                                    )
                                }
                            }
                        }

                        GroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            SectionLabel("实际请求（预览）", modifier = Modifier.padding(start = 14.dp, top = 10.dp))
                            Text(
                                text = "POST ${effBase.trimEnd('/')}$effPath",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                            Hint("删模型 / 删供应商时，这里的三项自定义与 Key 池一起清掉。")
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // 模型级多 Key 管理（D644）：页内浮层，保住这一页的草稿状态。
    if (modelPoolOpen) {
        KeyPoolScreen(
            context = context,
            scope = KeyScopes.model(providerId, id.trim()),
            onBack = { modelPoolOpen = false },
        )
    }
}

/** 来源徽标（D201 第 3 条）：三种颜色，不写装饰、不加图标。 */
@Composable
private fun SourceBadge(source: FieldSource) {
    val ink = when (source) {
        FieldSource.Custom -> MaterialTheme.colorScheme.primary
        FieldSource.Inferred -> MaterialTheme.colorScheme.tertiary
        FieldSource.Default -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val plate = when (source) {
        FieldSource.Custom -> MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        FieldSource.Inferred -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f)
        FieldSource.Default -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    Surface(shape = RoundedCornerShape(999.dp), color = plate) {
        Text(
            text = source.label,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            color = ink,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** 多选 chips：每行 [perRow] 个，选中用主色实心（与「类型」那一排同形）。 */
@Composable
private fun ChipGrid(
    options: List<Kind>,
    selected: List<String>,
    onToggle: (String) -> Unit,
    perRow: Int = 3,
) {
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
        options.chunked(perRow).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                row.forEach { option ->
                    DialogButton(
                        label = option.label,
                        primary = option.wire in selected,
                        onClick = { onToggle(option.wire) },
                    )
                    Spacer(Modifier.width(8.dp))
                }
            }
        }
    }
}

/** 三态：不知道 / 支持 / 不支持。**不许省掉"不知道"**，它是"没数据"的唯一出口。 */
@Composable
private fun TriChoices(value: Boolean?, yes: String, no: String, onChange: (Boolean?) -> Unit) {
    Row(modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp)) {
        DialogButton(label = "不知道", primary = value == null, onClick = { onChange(null) })
        Spacer(Modifier.width(8.dp))
        DialogButton(label = yes, primary = value == true, onClick = { onChange(true) })
        Spacer(Modifier.width(8.dp))
        DialogButton(label = no, primary = value == false, onClick = { onChange(false) })
    }
}

/** 单选下拉（就地展开，不用弹窗）：选项多、标签长的时候用它，chips 会挤成一团。 */
@Composable
private fun ChoiceRow(value: String, options: List<Kind>, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.wire == value } ?: options.firstOrNull()
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
            .clickable { open = !open },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = current?.label ?: value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Icon(
                imageVector = ActionIcons.ChevronDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    if (!open) return
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        options.forEach { option ->
            val active = option.wire == value
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onSelect(option.wire)
                        open = false
                    }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f),
                )
                if (active) {
                    androidx.compose.material3.Icon(
                        imageVector = ActionIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            if (option != options.last()) RowDivider(leading = 12.dp)
        }
    }
}

/** 列表里的多选：勾上就加，勾掉就减，顺序按词表走（不按点击顺序）。 */
private fun toggle(current: List<String>, wire: String, choices: List<Kind>): List<String> {
    val next = if (wire in current) current - wire else current + wire
    return choices.map { it.wire }.filter { it in next }
}

/** 价格：空 = 没填（允许），填了就得是 0 或更大的数。 */
private fun priceOk(value: Double?): Boolean = value != null && value >= 0.0
/**
 * 一行"标签 + 来源徽标 + ↺"。
 *
 * 徽标贴在这一行右端、不另占一行：它是**这个标签的**一个属性（"这个数是谁说的"），
 * 不是这个字段的第二行内容。↺ 只在"改过"时出现——没改的格子没有可回的东西，
 * 摆一个点不动的图标就是假开关。
 */
@Composable
private fun ModelFieldHead(
    label: String,
    source: FieldSource,
    dirty: Boolean,
    top: Boolean = false,
    onReset: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 8.dp, top = if (top) 12.dp else 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionLabel(label, modifier = Modifier.weight(1f))
        SourceBadge(source)
        if (dirty) {
            IconActionButton(
                image = ActionIcons.RotateCcw,
                description = "把「$label」改回保存前那一份",
                compact = true,
                onClick = onReset,
            )
        }
    }
}

/** 复制到剪贴板：只复制、不弹自己的提示（系统自带的那条够了）。 */
private fun putClipboard(context: Context, label: String, text: String) {
    if (text.isEmpty()) return
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
private fun ConfirmProviderDelete(
    name: String,
    modelCount: Int,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayCard(onDismiss = onCancel) {
        Text(
            text = "删掉「$name」？",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "它的端点配置、$modelCount 个模型名，以及 vault 里那一个密钥文件一起删掉，" +
                "收不回来。别的供应商和聊天记录都不动。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogButton(label = "取消", onClick = onCancel)
            Spacer(Modifier.width(8.dp))
            DialogButton(label = "删除", danger = true, onClick = onConfirm)
        }
    }
}

/** 居中的自绘卡片（不用系统 `AlertDialog`：那套在这两套主题下都对不齐）。 */
@Composable
private fun OverlayCard(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    // 遮罩交给窗口的 dim（D420）：自己再画一层会跟系统那层叠起来，
    // 而系统那层盖整屏、自己画的只到内容区，状态栏与页面就差了半档。
    OverlayWindow(onDismiss = onDismiss, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) { content() }
        }
    }
}

@Composable
internal fun DialogButton(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val fill = when {
        danger -> MaterialTheme.colorScheme.error
        primary -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val ink = when {
        danger -> MaterialTheme.colorScheme.onError
        primary -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = fill,
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = ink,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}
