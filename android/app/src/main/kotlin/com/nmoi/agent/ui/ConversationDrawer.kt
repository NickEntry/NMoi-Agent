package com.nmoi.agent.ui

import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 左侧抽屉：用户块 / 搜索 / 会话列表 / 助手切换（D139）。
 *
 * 手势（D136）：按下的前一小段路径与水平夹角 ≤ 25° 才算"在滑抽屉"，之后跟手；
 * 松手看位移或速度（开 350 dp/s · 25%，关 160 dp/s · 15%），并补一段带初速的动画。
 *
 * 展开时**主动收键盘**（用户 2026-10-24 提）：抽屉盖住输入区之后，输入框还顶着焦点，
 * 安卓的输入法就不会自己收回去。这里清焦点 + 直接让 IME 收窗（`clearFocus` 对
 * `AndroidView` 里的原生 `EditText` 不一定够，所以两件事都做）。
 */
@Composable
internal fun ConversationDrawer(
    open: Boolean,
    /** 会话信息面板要现读库里的计数，所以这一层也得拿到路径。 */
    databasePath: String,
    rows: List<ConversationRow>,
    currentId: String? = null,
    /** 全部助手（D174）。底部那一行显示当前那个，点它弹出切换面板。 */
    assistants: List<AssistantEntry> = emptyList(),
    activeAssistantId: String = AssistantRepository.DEFAULT_ID,
    onOpen: () -> Unit,
    onOpenConversation: (ConversationRow) -> Unit,
    /**
     * 每个会话的草稿（0.15b）：`会话 id → 文字`，非空的那些。
     *
     * 抽屉自己不去读 SharedPreferences：那一层读盘要跟着"抽屉打开"刷新，
     * 让外层一次算好再传进来，这里只负责显示。
     */
    drafts: Map<String, String> = emptyMap(),
    /**
     * 正在跑的会话（多会话并发，2026-10-31）。
     *
     * 为什么抽屉要知道：并发之后"看不见的那个会话还在烧钱"是最难受的状态——
     * 用户切走了，回来才发现它早跑完了或者卡住了。有一行字总比什么都没有强。
     */
    runningIds: Set<String> = emptySet(),
    /**
     * 能不能"从边缘拖出来"。
     *
     * 子页面（助手页、设置页…）上不该能拖出抽屉：那会让用户以为自己在另一层里滑，
     * 也让这些页面的返回手势和抽屉手势打架（2026-10-28 用户报的"这页为什么能划出侧边栏"）。
     * 抽屉打开状态本身仍由外层控制——聊天页用得上。
     */
    canOpenByDrag: Boolean = true,
    /**
     * 现在画的内容是不是**压在抽屉上面**的一层（0.15j ①）。
     *
     * 层级：聊天页(0) < 抽屉(1) < 子页面(2)。抽屉是后绘制的，天生盖住聊天页；
     * 子页面要盖住抽屉，只能靠这一层把自己抬上去。不给它抬，就会出现
     * "从抽屉进了设置页，左边还露着半截抽屉"。
     */
    contentAboveDrawer: Boolean = false,
    /** 切到某个助手：只改"当前是哪个"，会话与配置一个都不搬。 */
    onSwitchAssistant: (String) -> Unit = {},
    onNewAssistant: () -> Unit = {},
    onEditAssistant: (AssistantEntry) -> Unit = {},
    /** 把某条会话移到某个助手（D174）：改归属，不复制。 */
    onMoveConversation: (ConversationRow, String) -> Unit = { _, _ -> },
    /** 置顶的会话（按用户排的顺序）。置顶的行排在列表最前面（0.15d）。 */
    pinnedIds: List<String> = emptyList(),
    onTogglePin: (ConversationRow) -> Unit = {},
    onRename: (ConversationRow, String) -> Unit = { _, _ -> },
    onDelete: (ConversationRow) -> Unit = {},
    /** 复制会话（0.15d）：消息整份拷到一条新会话里，原件一个字节不动。 */
    onCopy: (ConversationRow) -> Unit = {},
    /** 多选（0.15d）：置顶 / 移动 / 删除。选中的行**按列表顺序**给，顺序即用户看到的顺序。 */
    onPinMany: (List<ConversationRow>) -> Unit = {},
    onMoveMany: (List<ConversationRow>, String) -> Unit = { _, _ -> },
    onDeleteMany: (List<ConversationRow>) -> Unit = {},
    /**
     * 抽屉外面算出来的提示（例如"已复制 42 条"）。
     *
     * 为什么不走 `onHint`：那个是抽屉内部点的结果，写在这里的是"外面干完一件事"。
     * 两条同时存在时内部那条优先——用户刚点的动作，比他刚才干的事更该先看见。
     */
    notice: String? = null,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    content: @Composable () -> Unit,
) {
    val width = 300.dp
    val widthPx = with(LocalDensity.current) { width.toPx() }
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val view = LocalView.current

    // 拖动位移（px）。拖动阶段只能写普通 state：`awaitEachGesture` 是受限协程，
    // 里面挂起不了 Animatable 的方法（CI 会报 Restricted suspending functions...）。
    // 提示行与助手面板的状态放在最外层：面板要盖住整屏，不能缩在 300dp 的抽屉里。
    var hint by remember { mutableStateOf<String?>(null) }
    var assistantMenu by remember { mutableStateOf(false) }
    // 当前助手：面板与底部那一行都读它。找不到就退回一份默认（老库没有 assistant 文档）。
    val activeAssistant = assistants.firstOrNull { it.id == activeAssistantId } ?: AssistantEntry(id = activeAssistantId)
    var dragPx by remember { mutableStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val inertia = remember { Animatable(0f) }
    var animating by remember { mutableStateOf(false) }
    val manual = dragging || animating

    // 抽屉一开始露头就收键盘：这是用户要的手感，不是可选项。
    // **拖动也算**（2026-11-06）：以前只在 `open` 变成 true 时收，于是从边缘拖出来的时候
    // 键盘还在、面板矮一截，松手那一瞬窗口变高、列表跟着挪——按按钮开没有这一步，
    // 所以只有"滑动呼出"看着会跳。
    LaunchedEffect(open, dragging) {
        if (open || dragging) {
            focusManager.clearFocus(force = true)
            val imm = view.context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    // 开合位置（D266）：手动阶段看拖动/惯性；其余时候看 `open` 的动画值。
    // 以前"点开"走的是 `AnimatedVisibility` 的 slideIn，而抽屉**只在那条分支里**才被组合——
    // 于是第一次打开要现场排整个列表（卡一下），而且拖动与点开是两份 `DrawerPanel`，
    // 各有各的列表状态（真机上就是"拉出途中选中项高了两行"，2026-11-06 录屏量出来的）。
    // 现在只有一份：内容按最终宽度排一次，开合只移动它。
    val settle = remember { Animatable(if (open) widthPx else 0f) }
    LaunchedEffect(open, manual) {
        if (manual) return@LaunchedEffect
        settle.animateTo(
            targetValue = if (open) widthPx else 0f,
            animationSpec = tween(durationMillis = 200, easing = LinearOutSlowInEasing),
        )
    }
    // 位置只在**布局/绘制**里读（D360）：`shownPx` 每帧都在变，在组合里读一次就等于
    // 每帧重组整个抽屉外壳——120 帧下 8.3 ms 的预算里，这是最贵的一项。
    // 用 `derivedStateOf` 包一层：谁在 lambda 里读它，谁才被通知（重组不会发生）。
    val shown = remember {
        derivedStateOf {
            when {
                animating -> inertia.value
                dragging -> dragPx
                else -> settle.value
            }
        }
    }
    // 遮板开不开只关心"过了没"（阈值 0.5 px）：用一个布尔 state 把每帧的变化挡在外面。
    val scrimOn by remember { derivedStateOf { shown.value > 0.5f } }

    // 助手面板盖在抽屉上面，返回键要先把这一层收掉，而不是把抽屉一起关掉（2026-10-26 报的同类问题）。
    // 这里后于 MainActivity 的 drawerOpen 处理器注册，所以内层先轮到。
    BackHandler(enabled = assistantMenu) { assistantMenu = false }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(open, canOpenByDrag) {
                // 关门的手势永远留着（抽屉开着时总得能收）；**开门**只在允许的页面上认。
                if (!open && !canOpenByDrag) return@pointerInput
                // 两个方向两套阈值（D136）：开门 350 dp/s / 25%，关门 160 dp/s / 15%。
                val openFling = 350.dp.toPx()
                val closeFling = 160.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)

                    var dx = 0f
                    var dy = 0f
                    var decided = false
                    var horizontal = false
                    var progress = if (open) 1f else 0f

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        // 列表/输入框已经把这次事件拿走了：立刻退出，绝不抢。
                        if (change.isConsumed) break

                        dx += change.positionChange().x
                        dy += change.positionChange().y
                        tracker.addPosition(change.uptimeMillis, change.position)

                        if (!decided) {
                            if (hypot(dx.toDouble(), dy.toDouble()) > viewConfiguration.touchSlop) {
                                decided = true
                                val degrees = Math.toDegrees(
                                    atan2(abs(dy).toDouble(), abs(dx).toDouble()),
                                )
                                horizontal = degrees <= 25.0
                                if (!horizontal) break
                                dragging = true
                                dragPx = progress * widthPx
                            }
                        }

                        if (decided && horizontal) {
                            progress = (progress + change.positionChange().x / widthPx).coerceIn(0f, 1f)
                            dragPx = progress * widthPx
                            change.consume()
                        }
                        if (!change.pressed) break
                    }

                    if (!decided || !horizontal) return@awaitEachGesture

                    val velocityX = tracker.calculateVelocity().x
                    val targetOpen = if (open) {
                        when {
                            velocityX < -closeFling -> false
                            velocityX > openFling -> true
                            else -> progress > 0.85f
                        }
                    } else {
                        when {
                            velocityX > openFling -> true
                            velocityX < -openFling -> false
                            else -> progress >= 0.25f
                        }
                    }

                    if (targetOpen) {
                        if (!open) onOpen()
                    } else {
                        if (open) onClose()
                    }

                    val start = dragPx
                    val target = if (targetOpen) widthPx else 0f
                    if (abs(start - target) < 1f) {
                        dragging = false
                        dragPx = 0f
                        return@awaitEachGesture
                    }
                    val speed = abs(velocityX).coerceAtLeast(1f)
                    val duration = ((abs(target - start) / speed) * 1000f).coerceIn(80f, 260f).toInt()
                    scope.launch {
                        inertia.snapTo(start)
                        animating = true
                        dragging = false
                        inertia.animateTo(
                            targetValue = target,
                            animationSpec = tween(
                                durationMillis = duration,
                                easing = LinearOutSlowInEasing,
                            ),
                        )
                        // 交棒给 `settle`：先把它摆到同一个位置，再撤掉手动状态——
                        // 顺序反了会闪一下（`shownPx` 从 inertia 切到 settle 的那一帧）。
                        settle.snapTo(target)
                        animating = false
                        dragPx = 0f
                        inertia.snapTo(0f)
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(if (contentAboveDrawer) 2f else 0f),
        ) {
            content()
        }

        // 抽屉（D266）：**只有一份**，按最终宽度排好，开合只移动它。
        if (scrimOn) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // 用 `drawBehind` 画那一块黑（D361）：`background(Color.Black)` +
                    // `graphicsLayer { alpha }` 的顺序一旦写反，alpha 就作用在"空白"上，
                    // 黑底本身全不透明——真机上就是"抽屉一开，聊天看不见了"。
                    // `drawBehind` 在绘制阶段读 `shown`，既不重组也不吃 modifier 顺序。
                    .drawBehind {
                        drawRect(
                            color = Color.Black,
                            alpha = 0.60f * (shown.value / widthPx).coerceIn(0f, 1f),
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
            )
        }
        // 抽屉**画到状态栏下面**（D416）：这样状态栏左半是抽屉的白、右半是聊天页的暗，
        // 两半各自跟着下面的内容走——而不是整条状态栏一个颜色。
        // 代价是内容要自己让开状态栏（`DrawerPanel` 里那个 `statusBarsPadding`）。
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .width(width)
                .fillMaxHeight()
                .offset { IntOffset((shown.value - widthPx).roundToInt(), 0) },
        ) {
            DrawerPanel(
                databasePath = databasePath,
                rows = rows,
                currentId = currentId,
                hint = hint,
                onHint = { hint = it },
                activeAssistant = activeAssistant,
                onOpenAssistantMenu = { assistantMenu = true },
                onEditAssistant = onEditAssistant,
                onOpenConversation = onOpenConversation,
                drafts = drafts,
                runningIds = runningIds,
                onMoveConversation = onMoveConversation,
                assistants = assistants,
                onOpenSettings = onOpenSettings,
                pinnedIds = pinnedIds,
                onTogglePin = onTogglePin,
                onRename = onRename,
                onDelete = onDelete,
                onCopy = onCopy,
                onPinMany = onPinMany,
                onMoveMany = onMoveMany,
                onDeleteMany = onDeleteMany,
                notice = notice,
            )
        }

        // 助手列表：自己画的底部面板（头像 + 名称 + 铅笔），不是下拉菜单。
        // D174：真数据。**当前那个写「（当前）」**——不写的话，两个助手名字相像时
        // 用户不知道点下去有没有变化。
        if (assistantMenu) {
            val items = assistants.map { entry ->
                val current = entry.id == activeAssistantId
                SheetItem(
                    label = entry.name + if (current) "（当前）" else "",
                    avatar = entry.name.take(1).ifBlank { "助" },
                    trailing = ActionIcons.Pencil,
                    onTrailing = { onEditAssistant(entry) },
                    onClick = {
                        assistantMenu = false
                        if (!current) onSwitchAssistant(entry.id)
                    },
                )
            } + listOf(
                SheetItem(
                    label = "新建助手",
                    icon = ActionIcons.Plus,
                    onClick = {
                        assistantMenu = false
                        onNewAssistant()
                    },
                ),
            )
            MenuSheet(
                title = "切换助手",
                items = items,
                onHint = { hint = it },
                onDismiss = { assistantMenu = false },
            )
        }
    }
}

/** 问候语按系统时间选，**文案一字不改**（用户 2026-10-24 指定）。 */
private fun greeting(): String = when (LocalTime.now().hour) {
    in 5..10 -> "早上好🤡"
    in 11..12 -> "中午好🤡"
    in 13..17 -> "下午好🤡"
    in 18..22 -> "晚上好🤡"
    else -> "夜猫子好😋"
}

/** 抽屉里那一列。拖动与动画两条路径共用同一份，免得两处慢慢长歪。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DrawerPanel(
    databasePath: String,
    rows: List<ConversationRow>,
    currentId: String?,
    hint: String?,
    onHint: (String) -> Unit,
    activeAssistant: AssistantEntry,
    assistants: List<AssistantEntry>,
    onOpenAssistantMenu: () -> Unit,
    /** 点头像进这个助手的编辑页（与助手列表里那颗铅笔同一个动作）。 */
    onEditAssistant: (AssistantEntry) -> Unit = {},
    onOpenConversation: (ConversationRow) -> Unit,
    drafts: Map<String, String> = emptyMap(),
    runningIds: Set<String> = emptySet(),
    /**
     * 能不能"从边缘拖出来"。
     *
     * 子页面（助手页、设置页…）上不该能拖出抽屉：那会让用户以为自己在另一层里滑，
     * 也让这些页面的返回手势和抽屉手势打架（2026-10-28 用户报的"这页为什么能划出侧边栏"）。
     * 抽屉打开状态本身仍由外层控制——聊天页用得上。
     */
    canOpenByDrag: Boolean = true,
    onMoveConversation: (ConversationRow, String) -> Unit,
    onOpenSettings: () -> Unit,
    pinnedIds: List<String> = emptyList(),
    onTogglePin: (ConversationRow) -> Unit = {},
    onRename: (ConversationRow, String) -> Unit = { _, _ -> },
    onDelete: (ConversationRow) -> Unit = {},
    onCopy: (ConversationRow) -> Unit = {},
    onPinMany: (List<ConversationRow>) -> Unit = {},
    onMoveMany: (List<ConversationRow>, String) -> Unit = { _, _ -> },
    onDeleteMany: (List<ConversationRow>) -> Unit = {},
    notice: String? = null,
) {
    var searchAll by remember { mutableStateOf(false) }
    // 一次搜多少条。**这是上限不是目标**：再多就不该在一屏里翻，而该收窄关键词。
    // 与 FFI 那边（最多 200）对齐，取 50 是因为抽屉一屏最多也就看十几条。
    val searchLimit = 50
    // 会话搜索（D510）：输入 → 防抖 → 问 storage → 结果。`searched` 是"这一轮搜过了"，
    // 没有它的话"0 条"会在输入的一瞬间就闪出来（那时还没搜）。
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    val assistantScope = remember(rows) { rows.map { it.id }.toSet() }
    // 长按某一行弹出的"移动到其他助手"（D174）。存这一行本身，不存索引——
    // 沙盒页面刷新之后索引会指到别的会话上去。
    var moveTarget by remember { mutableStateOf<ConversationRow?>(null) }
    /** 长按弹出的动作菜单（0.15d）：重命名 / 置顶 / 移动 / 删除。 */
    var actionTarget by remember { mutableStateOf<ConversationRow?>(null) }

    // 搜索（D510）：每次改词都取消上一轮、等 250 ms 再问库。
    // 每敲一个字就开一次库（`quick_check` + 读盘）在输入法快的时候会排队。
    // 助手范围**下推给 SQL**（S1）：以前是先全局取 50 条再筛，另一个助手占满
    // 最近 50 条时当前助手一条都搜不出来。
    LaunchedEffect(query, searchAll) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            hits = emptyList()
            searched = false
            searching = false
            return@LaunchedEffect
        }
        searching = true
        kotlinx.coroutines.delay(250)
        val scope = if (searchAll) null else activeAssistant.id
        hits = ConversationRepository.search(databasePath, needle, searchLimit, scope)
            .getOrElse { failure ->
                onHint("搜索失败：${failure.message}")
                emptyList()
            }
        searched = true
        searching = false
    }
    // 当前助手那一档的命中已经是 SQL 筛过的；「全部」那一档才需要标出别处的条数。
    val scopedHits = hits
    val outsideCount = if (searchAll) hits.count { it.session !in assistantScope } else 0
    var renameTarget by remember { mutableStateOf<ConversationRow?>(null) }
    var deleteTarget by remember { mutableStateOf<ConversationRow?>(null) }
    /** 「我」那一层（D515）：改名字、换头像。 */
    var profileOpen by remember { mutableStateOf(false) }

    /**
     * 多选（0.15d）：从长按菜单进来，勾中的 id 自己存。
     *
     * 存 id 不存行：列表会刷新（置顶、改名、别处删掉一条），存行就会把一条
     * 界面上已经不在的会话写进置顶数组里。
     */
    var selecting by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var bulkDeleteOpen by remember { mutableStateOf(false) }
    var bulkMoveOpen by remember { mutableStateOf(false) }

    // 列表变了就把已经不存在的 id 清掉：留着它，全选的判据会一直歪。
    LaunchedEffect(rows) { selectedIds = ConversationSelection.prune(selectedIds, rows) }
    // 返回键先退选择模式，再轮到抽屉（0.15j：选择模式在抽屉之前）。
    BackHandler(enabled = selecting) {
        selecting = false
        selectedIds = emptySet()
    }

    // 置顶在前（按置顶顺序），其余保持原顺序（updated_at 倒序）。
    // **算在 LazyColumn 外面**：它的内容 lambda 不是 @Composable，里面不能调 `remember`。
    // 现在更靠外：浮层是 Column 的兄弟，也要读这份顺序（多选的"置顶"按它算）。
    val ordered = remember(rows, pinnedIds) {
        if (pinnedIds.isEmpty()) {
            rows
        } else {
            val byId = rows.associateBy { it.id }
            pinnedIds.mapNotNull { byId[it] } + rows.filterNot { it.id in pinnedIds }
        }
    }
    val chosenNow = ConversationSelection.rowsInOrder(ordered, selectedIds)

    // 浮层是这一层的**兄弟**，不是 Column 的孩子：放进 Column 里，
    // `fillMaxSize` 只拿到剩余高度（遮罩只盖下半屏），还会把带 `weight(1f)` 的列表挤成 0 高。
    Box(modifier = Modifier.fillMaxSize()) {
    // 抽屉底色铺到状态栏下面（D416），内容让开：`statusBarsPadding` 一次，
    // 下面那些 `top = 44.dp` 的硬编码就换成真实高度——44 是猜的，
    // 刘海屏 / 挖孔屏上对不上。
    // 底边同样让开导航栏（D417）：抽屉贴底那一行按钮在全面屏上会被圆角切掉一角。
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        if (selecting) {
            // 选择时整块顶栏只回答一件事：勾了几条、还能不能全选、怎么退出去。
            // 用户块与搜索在这一层没有用处，留着只会把"已选 N 项"挤成一行小字。
            SelectionBar(
                count = selectedIds.size,
                unit = "项",
                allSelected = rows.isNotEmpty() && rows.all { it.id in selectedIds },
                onToggleAll = { selectedIds = ConversationSelection.toggleAll(rows, selectedIds) },
                onClose = {
                    selecting = false
                    selectedIds = emptySet()
                },
                topPadding = 0.dp,
            )
        } else {
            // —— 顶部：用户块（头像 + 名字上排 / 问候语下排）——
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 「我」那一层（D515）：点圆标或点名字都进。从前这里只弹一句"待接"，
                // 而那颗圆标一直是首字占位——现在两样都是真的。
                Box(modifier = Modifier.clickable { profileOpen = true }) {
                    UserAvatar(size = 40.dp)
                }
                Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(
                        text = UserProfile.name(LocalContext.current),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier.clickable { profileOpen = true },
                    )
                    Text(
                        text = greeting(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }

            // —— 搜索：真搜（D510）。两态还在：当前助手 / 全部会话（框上向右滑切换）。
            SearchPill(
                query = query,
                onQuery = { query = it },
                searchAll = searchAll,
                onSwitchToAll = { searchAll = !searchAll },
            )
        }

        // —— 搜索结果（有词时）或者会话列表 ——
        if (query.trim().isNotEmpty()) {
            SearchHitList(
                // 权重要在这一层给：`weight` 只在 Column/Row 的作用域里有效，
                // 而 `SearchHitList` 自己不是那个作用域。
                modifier = Modifier.weight(1f),
                hits = scopedHits,
                total = hits.size,
                outsideCount = outsideCount,
                searching = searching,
                searched = searched,
                query = query.trim(),
                onOpen = { hit ->
                    // 命中的会话可能不在抽屉已加载的那 50 行里（S1）：按 id 打开，
                    // 不依赖 `rows` 里有没有它。
                    val row = rows.firstOrNull { it.id == hit.session } ?: ConversationRow(
                        id = hit.session,
                        title = hit.title,
                        preview = hit.snippet,
                        model = null,
                        updatedAt = "",
                        incomplete = false,
                    )
                    onOpenConversation(row)
                },
            )
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                if (rows.isEmpty()) {
                    item {
                        Text(
                            text = "还没有会话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                items(ordered, key = { it.id }) { row ->
                    // 当前行按 **id** 高亮，不按标题：两个会话重名是常事。
                    val current = currentId != null && row.id == currentId
                    Surface(
                        color = if (current) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            Color.Transparent
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 1.dp)
                            // 点 = 打开；长按 = 这一条会话的更多动作。
                            // 多选时点 = 勾选，长按不再弹菜单（同一条手势不能有两种意思）。
                            .combinedClickable(
                                onClick = {
                                    if (selecting) {
                                        selectedIds = ConversationSelection.toggle(selectedIds, row.id)
                                    } else {
                                        onOpenConversation(row)
                                    }
                                },
                                onLongClick = { if (!selecting) actionTarget = row },
                            ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (selecting) {
                                SelectBox(checked = row.id in selectedIds)
                                Spacer(Modifier.width(10.dp))
                            }
                            // 置顶的那几条用主色 + 加粗（用户 2026-11-09）：光靠"排在最前面"
                            // 分不出"置顶"和"刚更新过"，而这两个原因都会把它顶到上面。
                            val isPinnedRow = row.id in pinnedIds
                            Text(
                                text = row.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isPinnedRow) FontWeight.Bold else null,
                                color = when {
                                    current -> MaterialTheme.colorScheme.onSecondaryContainer
                                    isPinnedRow -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            // 别的设备建的会话（D619）：同步开着时这边只读，接管之后才能写。
                            if (row.foreign) {
                                Text(
                                    text = "别的设备",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (current) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                            // 正在跑：先于「草稿」显示——它是"这一行此刻在动"，比"有半句话"更该先看见。
                            if (row.id in runningIds) {
                                Text(
                                    text = "生成中",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (current) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.tertiary
                                    },
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                            // 草稿标记（0.15b）：这一行里还留着没发出去的字。
                            if (drafts[row.id]?.isNotBlank() == true) {
                                Text(
                                    text = "草稿",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (current) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // —— 提示行（助手头像这类"还没接"的地方，原因写在这里）——
        val currentHint = hint ?: notice
        if (currentHint != null) {
            Text(
                text = currentHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        // —— 选择时底部换成动作条：这三件事都是"对勾中的那几条做" ——
        if (selecting) {
            BulkBar(count = selectedIds.size) {
                BulkText(
                    label = if (ConversationSelection.allPinned(pinnedIds, chosenNow)) "取消置顶" else "置顶",
                    onClick = {
                        onPinMany(chosenNow)
                        selecting = false
                        selectedIds = emptySet()
                    },
                )
                Spacer(Modifier.weight(1f))
                BulkText(
                    label = "移动",
                    enabled = assistants.size > 1,
                    onClick = {
                        if (assistants.size > 1) {
                            bulkMoveOpen = true
                        } else {
                            onHint("还没有别的助手：先用「新建助手」建一个")
                        }
                    },
                )
                BulkText(label = "删除", danger = true, onClick = { bulkDeleteOpen = true })
            }
        } else {
            // —— 底部：助手切换 + 设置 ——
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 点头像 = 这个助手的编辑页（与助手列表里那颗铅笔同一个动作）；
                // 点名字/箭头 = 助手列表。
                Row(
                    modifier = Modifier
                        .clickable { onOpenAssistantMenu() }
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                        Box(
                            // 助手页（D174）早就有了，这一颗以前写的是"要等助手页（P3.6）"，
                            // 点下去只弹一句过期的话。现在直接进编辑页——改名、子 AGENT、
                            // 删除都在那儿，与列表里那颗铅笔打开的是同一屏。
                            modifier = Modifier.clickable { onEditAssistant(activeAssistant) },
                        ) {
                            InitialDisc(
                                letter = activeAssistant.name.take(1).ifBlank { "助" },
                                size = 30.dp,
                                mine = false,
                            )
                        }
                        Text(
                            text = activeAssistant.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 10.dp),
                        )
                    Icon(
                        imageVector = ActionIcons.ChevronDown,
                        contentDescription = "切换助手",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 6.dp).size(18.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                // 设置图标是**自绘**的齿轮（D139），不用参考图里那个。
                IconActionButton(
                    image = ActionIcons.GearSelf,
                    description = "设置",
                    onClick = onOpenSettings,
                    compact = true,
                )
            }
        }
    }

        // —— 长按一条会话：动作菜单（0.15d）——
        //
        // 为什么是菜单而不是每行挂三个图标：抽屉本来就窄（300dp），一行里塞图标之后
        // 标题会被挤到看不清；而且这些动作里有破坏性的，露在外面容易误触。
        var infoTarget by remember { mutableStateOf<ConversationRow?>(null) }
        actionTarget?.let { target ->
            val pinned = target.id in pinnedIds
            MenuSheet(
                title = target.title.ifBlank { "（没有标题）" },
                items = listOf(
                    SheetItem(
                        label = "重命名",
                        icon = ActionIcons.Pencil,
                        onClick = {
                            actionTarget = null
                            renameTarget = target
                        },
                    ),
                    SheetItem(
                        label = "详细信息",
                        icon = ActionIcons.Database,
                        onClick = {
                            actionTarget = null
                            infoTarget = target
                        },
                    ),
                    SheetItem(
                        label = if (pinned) "取消置顶" else "置顶",
                        icon = ActionIcons.ChevronUp,
                        onClick = {
                            actionTarget = null
                            onTogglePin(target)
                        },
                    ),
                    SheetItem(
                        label = "移动到其他助手",
                        icon = ActionIcons.ArrowRight,
                        onClick = {
                            actionTarget = null
                            moveTarget = target
                        },
                    ),
                    SheetItem(
                        label = "复制会话",
                        icon = ActionIcons.Copy,
                        onClick = {
                            actionTarget = null
                            onCopy(target)
                        },
                    ),
                    SheetItem(
                        label = "多选",
                        icon = ActionIcons.CheckSquare,
                        // 进来时就把长按的这一条勾上：长按本身已经指名道姓选了它，
                        // 再让用户重勾一次，等于把刚才那个手势作废。
                        onClick = {
                            actionTarget = null
                            selecting = true
                            selectedIds = setOf(target.id)
                        },
                    ),
                    SheetItem(
                        label = "删除会话",
                        icon = ActionIcons.Trash2,
                        onClick = {
                            actionTarget = null
                            deleteTarget = target
                        },
                    ),
                ),
                onHint = onHint,
                onDismiss = { actionTarget = null },
            )
        }

        // 会话信息：跨会话访问要一个能复制出去的 id，所以每一项都能长按复制。
        infoTarget?.let { target ->
            SessionInfoSheet(
                sessionId = target.id,
                title = target.title,
                databasePath = databasePath,
                onDismiss = { infoTarget = null },
            )
        }

        // 改名：一个输入框 + 取消/保存。空标题不给保存（列表里一行没名字就认不出来了）。
        renameTarget?.let { target ->
            RenameConversationSheet(
                initial = target.title,
                onCancel = { renameTarget = null },
                onConfirm = { title ->
                    renameTarget = null
                    onRename(target, title)
                },
            )
        }

        // 「我」那一层（D515）：名字 + 头像。保存之后回一句"换成了什么"，
        // 而不是静默关掉——用户要判断的是"这一下到底动没动"。
        if (profileOpen) {
            UserProfileSheet(
                onDismiss = { profileOpen = false },
                onSaved = { message ->
                    profileOpen = false
                    onHint(message)
                },
            )
        }

        // 删除：破坏性动作，说清删掉的是什么、什么不会动。
        deleteTarget?.let { target ->
            ConfirmSheet(
                title = "删掉「${target.title.ifBlank { "（没有标题）" }}」？",
                body = "这个会话里的消息、版本、分界线一起删掉，收不回来。" +
                    "助手与其它会话都不动。",
                confirmLabel = "删除",
                onCancel = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    onDelete(target)
                },
            )
        }

        // —— 长按一条会话：移动到其他助手（D174）——
        // 只列**别的**助手：列当前那个，点下去等于什么都没发生。
        moveTarget?.let { target ->
            val others = assistants.filter { it.id != activeAssistant.id }
            // 只有一个助手时给一句实话，而不是一个空面板：这条动作现在做不了，
            // 缺的是"另一个助手"，不是这个功能坏了。
            val items = if (others.isEmpty()) {
                listOf(SheetItem(label = "还没有别的助手：先用「新建助手」建一个"))
            } else {
                others.map { entry ->
                    SheetItem(
                        label = entry.name,
                        avatar = entry.name.take(1).ifBlank { "助" },
                        onClick = {
                            moveTarget = null
                            onMoveConversation(target, entry.id)
                        },
                    )
                }
            }
            MenuSheet(
                title = "把「${target.title}」移到",
                items = items,
                onHint = onHint,
                onDismiss = { moveTarget = null },
            )
        }

        // —— 多选：移动 / 删除（0.15d）——
        // 两个都先确认再写：一次动好几条，误触的代价比单个动作大得多。

        if (bulkMoveOpen) {
            val others = assistants.filter { it.id != activeAssistant.id }
            val items = if (others.isEmpty()) {
                listOf(SheetItem(label = "还没有别的助手：先用「新建助手」建一个"))
            } else {
                others.map { entry ->
                    SheetItem(
                        label = entry.name,
                        avatar = entry.name.take(1).ifBlank { "助" },
                        onClick = {
                            bulkMoveOpen = false
                            onMoveMany(chosenNow, entry.id)
                            selecting = false
                            selectedIds = emptySet()
                        },
                    )
                }
            }
            MenuSheet(
                title = "把选中的 ${chosenNow.size} 条移到",
                items = items,
                onHint = onHint,
                onDismiss = { bulkMoveOpen = false },
            )
        }

        if (bulkDeleteOpen) {
            ConfirmSheet(
                title = "删掉选中的 ${chosenNow.size} 个会话？",
                body = "这些会话里的消息、版本、分界线一起删掉，收不回来。" +
                    "置顶位也一起清掉；助手与其它会话都不动。",
                confirmLabel = "删除 ${chosenNow.size} 个",
                onCancel = { bulkDeleteOpen = false },
                onConfirm = {
                    bulkDeleteOpen = false
                    onDeleteMany(chosenNow)
                    selecting = false
                    selectedIds = emptySet()
                },
            )
        }

    }
}


/**
 * 搜索框（D510）：真的能输入。
 *
 * 两态还在（搜索当前助手 / 搜索全部会话）：左图标跟着状态换、**在框上向右滑**切换。
 * 以前这一颗只给一句"搜索还没接"——那时候 storage 真没有 search 动词（P4/P10 的尾巴），
 * 现在有了，就该让它能打字。
 */
@Composable
private fun SearchPill(
    query: String,
    onQuery: (String) -> Unit,
    searchAll: Boolean,
    onSwitchToAll: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .pointerInput(searchAll) {
                var acc = 0f
                detectHorizontalDragGestures(
                    onDragStart = { acc = 0f },
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        acc += amount
                        if (acc > 44.dp.toPx()) {
                            acc = 0f
                            if (!searchAll) onSwitchToAll()
                        } else if (acc < -44.dp.toPx()) {
                            acc = 0f
                        }
                    },
                )
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (searchAll) ActionIcons.Database else ActionIcons.SearchAssistant,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Box(modifier = Modifier.padding(start = 10.dp).weight(1f)) {
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (query.isEmpty()) {
                    Text(
                        text = if (searchAll) "搜索全部会话" else "搜索当前助手",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = ActionIcons.Close,
                    contentDescription = "清空搜索",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp).clickable { onQuery("") },
                )
            }
        }
    }
}

/**
 * 搜索结果（D510）：一行一条命中，正文里那一段带上下文。
 *
 * 四种样子都要有话说：正在搜 / 没有命中 / 只有别的助手命中 / 有结果。空白一片是最糟的那种
 * ——用户不知道是"没有"还是"还没搜"。
 */
@Composable
private fun SearchHitList(
    modifier: Modifier = Modifier,
    hits: List<SearchHit>,
    total: Int,
    outsideCount: Int,
    searching: Boolean,
    searched: Boolean,
    query: String,
    onOpen: (SearchHit) -> Unit,
) {
    LazyColumn(modifier = modifier) {
        item {
            Text(
                text = when {
                    searching -> "搜索中…"
                    !searched -> ""
                    hits.isEmpty() && outsideCount > 0 -> "这个助手里没有命中（另有 $outsideCount 条在别的助手）"
                    hits.isEmpty() -> "没有匹配的消息"
                    else -> "$query · ${hits.size} 条"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        items(hits) { hit ->
            Surface(
                color = Color.Transparent,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 1.dp)
                    .clickable { onOpen(hit) },
            ) {
                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
                    Text(
                        text = hit.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = hit.snippet,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
        if (total > hits.size) {
            item {
                Text(
                    text = "还有 ${total - hits.size} 条不显示：收窄一下关键词更快",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** 改名那一层：一个输入框，空标题不许提交。 */
@Composable
private fun RenameConversationSheet(
    initial: String,
    onCancel: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    val clean = text.trim()
    OverlayCardBox(onDismiss = onCancel) {
        Text(
            text = "重命名会话",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        ) {
            BasicTextField(
                value = text,
                onValueChange = { text = it.take(60) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            )
        }
        Text(
            text = if (clean.isEmpty()) "标题不能是空的" else "最多 60 个字；改名不会让它跳到列表顶上。",
            style = MaterialTheme.typography.labelSmall,
            color = if (clean.isEmpty()) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogPill(label = "取消", onClick = onCancel)
            Spacer(Modifier.size(8.dp))
            DialogPill(
                label = "保存",
                primary = true,
                enabled = clean.isNotEmpty(),
                onClick = { onConfirm(clean) },
            )
        }
    }
}

/** 破坏性动作的确认层（删会话用）。 */
@Composable
private fun ConfirmSheet(
    title: String,
    body: String,
    confirmLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayCardBox(onDismiss = onCancel) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogPill(label = "取消", onClick = onCancel)
            Spacer(Modifier.size(8.dp))
            DialogPill(label = confirmLabel, danger = true, onClick = onConfirm)
        }
    }
}

/** 居中的小卡片（抽屉里这几层共用）。 */
@Composable
internal fun OverlayCardBox(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    // 与 `SheetFrame` 同一个理由（D413 / D416）：就地铺一层的话宽度跟着父布局走，
    // 从侧边栏里长出来的确认卡会被卡在侧边栏那么宽。`Dialog` 以窗口为基准。
    // 遮罩同样交给窗口的 dim（D420）：自己再画一层会跟系统的叠起来，
    // 而系统那层盖整屏、自己画的只到内容区——状态栏与页面就差了半档。
    OverlayWindow(onDismiss = onDismiss, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) { content() }
        }
    }
}

/** 小卡片里的胶囊按钮（与供应商页那颗同一形制）。 */
@Composable
internal fun DialogPill(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val fill = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        danger -> MaterialTheme.colorScheme.error
        primary -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val ink = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        danger -> MaterialTheme.colorScheme.onError
        primary -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = fill,
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = ink,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}
