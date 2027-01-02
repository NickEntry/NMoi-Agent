package com.nmoi.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.drawBehind
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.Alignment
import android.os.SystemClock
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.rotate
import androidx.core.content.ContextCompat
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import android.util.Base64
import kotlinx.coroutines.CancellationException
import com.nmoi.agent.ui.Files.ArchivedMarker
import com.nmoi.agent.ui.Files.FileIntents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 聊天页的消息列表与渲染组件（D604，GitHub issue #3 的最后一步的第三刀）。
 *
 * 从 ChatScreen.kt 搬出来的第三组：`MessageArea`（消息列表）、`UserMessage` /
 * `AssistantMessage`、过程卡（`LiveProcessCard` / `ProcessGroupRow` / `UnitBlock` /
 * `ToolPlateRow` / `ToolCard`）、动作行与版本控制等。被 ChatScreen 或同文件之外
 * 引用到的改 `internal`；行为一个字没改。
 */
/**
 * 甩动的**加速度**（起始速度的倍数，D360）。
 *
 * 用户 2026-11-21：「滑动加速度好像还是不够快啊，可以弄个4倍加速度看看」，试过 4 倍之后
 * 同一天改成「加速度有点快，调到50%看看」——所以现在是 2 倍（平台默认是 1 倍）。
 * 系统那套衰减不变，只在入口把起始速度乘上去——衰减曲线自己画会跟应用里其它列表
 * 手感不一致（D356 的结论），乘倍数不会。
 */
internal const val FLING_GAIN = 2f

/**
 * 乘完之后的上限，按**屏高**算（屏/秒）。
 *
 * 用户 2026-11-20：「对滑动速度做个限制就行」，随后 2026-11-21：「滑动限制太严格了」。
 * 写死 px/s 的问题就在这儿：同一个数在不同分辨率上手感差一倍。改成屏高倍数之后，
 * 一台 2400 px 的机器上是 19200 px/s。上一版是 5 屏/秒，那一档把 4 倍加速度全吃掉了
 * （普通一甩就已经撞上限），所以跟着抬到 8。
 * 每次甩动写一行 `Perf 甩 v / ×4 / cap / 用`，下一轮按真机那四个数再调。
 */
internal const val MAX_FLING_SCREENS_PER_SECOND = 8f

/** 到底用的那个"很大"的偏移：`animateScrollToItem(last, 到这里)` 会被夹在滚动范围上 = 滚到底。 */
internal const val RAIL_BOTTOM_OFFSET_PX = 100_000

/**
 * 消息区。
 *
 * 状态必须说清是哪一种，不能都是"一片空"：
 * ① 还没读出来（`snapshot == null` 且已落库）；② 读不出来（`page == null`，附原因）；
 * ③ 读到了但一条没有；④ 有内容。
 */
@Composable
internal fun MessageArea(
    /** 消息区的滚动状态（D362）：位置键与消息区共用同一个，滚到哪、键就指到哪。 */
    listState: androidx.compose.foundation.lazy.LazyListState,
    /** 换到"从头一页"之后要滚到最上面（D365）。 */
    scrollToTop: Boolean = false,
    onScrollToTop: () -> Unit = {},
    /** 点底部那行"下面还有更新的"→ 换回最新一页（D365）。 */
    onNewer: () -> Unit = {},
    snapshot: ChatSnapshot?,
    /** 刚发出去、还在路上的那句话：**立刻显示在消息区里**，不要留在输入框里等。 */
    pending: PendingSend?,
    /** 这一轮正在长的回复（0.15ah）。`null` = 没有在跑，也没留残文。状态原样传：只有画它的那几行读 value。 */
    live: androidx.compose.runtime.State<LiveReply?>,
    /**
     * 这一轮长在哪条消息上（D227）。非空时 `live` **不再**在底部画，
     * 而是画在这条消息的正文位置——重试看着像"这条回答在重写"，不是"又开了一个气泡"。
     */
    regenTarget: String?,
    /** 这一轮是"只换这一条"（D284）：只藏目标那一条，正文画在它自己的位置。 */
    inPlaceRegen: Boolean = false,
    /** 过程块（D229）展开状态：键是组的第一项 id。 */
    openGroups: Map<String, Boolean> = emptyMap(),
    onToggleGroup: (String) -> Unit = {},
    /** 工具块点开：在**半屏弹窗**里看**那一次调用**（D261），不把整轮铺在一起。 */
    onOpenTool: (ChatUnit, ToolCallArg) -> Unit = { _, _ -> },
    /** 这一轮正在写的思考展开没有（0.15ak）。 */
    liveThinkingOpen: Boolean = false,
    onToggleLiveThinking: () -> Unit = {},
    /** 点开一条正在跑的调用（0.15ak）。 */
    onOpenRunningCall: (RunningCall) -> Unit = {},
    /** 点开一条**跑完了、还没落库**的调用（D261）：结果要等收尾才进库，这中间也得能看。 */
    onOpenDoneCall: (DoneCall) -> Unit = {},
    /** 第 N 轮（已经收口的）思考展开没有。 */
    finishedThinkingOpen: (Int) -> Boolean = { false },
    onToggleFinishedThinking: (Int) -> Unit = {},
    /** 断在中途那一段：点一下收掉（它没落库，留着只是让他看见写到哪儿）。 */
    onDismissCut: () -> Unit,
    selecting: Boolean,
    selected: Set<String>,
    onLongPressMessage: (String) -> Unit,
    onToggleMessage: (String) -> Unit,
    onCopied: () -> Unit,
    onShareMessage: (String) -> Unit,
    onMoreMessage: (String) -> Unit,
    onVersionMessage: (String, Long, String) -> Unit,
    /** 会话落库了没有（重试要写版本）。 */
    retryEnabled: Boolean = false,
    onRetryMessage: (String) -> Unit = {},
    /** 点顶上那行"已移走 N 条"（D324）：摘要正文与还原在上一层，这里只管举手。 */
    onOpenCompacted: () -> Unit = {},
    /** 托管暂停那张卡（D542）：`null` = 没开或还在跑。 */
    watchPaused: Watch.Session? = null,
    watchPending: Int = 0,
    onWatchResume: () -> Unit = {},
    onWatchStopHere: () -> Unit = {},
    /** 点那个圆圈叉号删线（D445）：删线 = 还原，原文一条都没删。 */
    onRemoveCompacted: () -> Unit = {},
    /** 删掉**某一条**分界线（D452）：线上那几条重新进请求，原文一条不删。 */
    onRemoveDivider: (String) -> Unit = {},
    /** 每条**消息**的行起点（D363）：位置键按消息跳，不按行走。 */
    onMessageStarts: (List<Int>) -> Unit = {},
    /** 点变更芯片（D381）。`null` = 这一屏不接。 */
    onOpenChange: ((ChangeRow) -> Unit)? = null,
    onOpenAllChanges: ((List<ChangeRow>) -> Unit)? = null,
    /**
     * 翻译这一条（D306）。**动作行第 4 颗图标与「更多 → 翻译这条」共用它**。
     * `null` = 这一屏不接（预览/测试里挂的），那颗图标会灰着。
     */
    onTranslateMessage: ((String) -> Unit)? = null,
    /** 「已读」：删掉某条消息上的报错块（D648）。 */
    onDismissError: (String) -> Unit = {},
) {
    if (snapshot == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                // 不写"正在读…"（D358）：这一屏的字会被当成内容的一部分读进去。
                // 空着只是空着，写上就是一句会闪的假消息。
                text = "",
            )
        }
        return
    }

    val hasLive by remember(live) { derivedStateOf { live.value != null } }
    val page = snapshot.page
    if ((page == null || page.isEmpty) && pending == null && !hasLive) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (page == null) "这一段历史还没被读出来" else "这个会话还空着",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val note = snapshot.note
                if (note != null) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp),
                    )
                }
            }
        }
        return
    }

    // **滑动中不读任何东西**（D357）：列表就是库里读出来的这一页。
    // 上一版在这里做"窗口 + 翻页 + 丢页"，滑起来一页一读库、还要重新布局，
    // 用户看到的是"画面变形"——其实是掉帧。原生列表本身够快，不要在它下面加活。
    val units = page?.units.orEmpty()
    // 连续的思考/工具合成一行（D229）。分组只影响渲染，数据一个字都不动。
    // 建行耗时（D358）：只在超过 4 ms 时写一行——"滑起来卡不卡"要能落到数字上。
    val rows = remember(units) {
        val started = System.nanoTime()
        val built = buildRows(units)
        val cost = (System.nanoTime() - started) / 1_000_000
        if (cost >= 4) NLog.i("Perf", "建行：${units.size} 个单元 → ${built.size} 行，${cost}ms")
        built
    }
    // 「这一轮最后一段正文才带动作行」原来是每个可见行现算 `rows.drop(index + 1)…`：
    // 长会话里那是 O(n²) 的分配，而且每次重组都重来一遍（D354）。这里一次算完。
    val showActions = remember(rows) { showActionsByRow(rows) }
    // 重试/续话期间（D251）：**这一轮的过程块不画**。
    //
    // 用户 2026-11-04：「UI 上在生成的时候不显示旧的」。那些块属于上一版的那一轮，
    // 而屏幕上正在写的是新的一版——旧的挂在那儿，看起来就像"新版本带着旧块"。
    // 判据：目标消息之前、最后一条用户消息之后的那几块就是这一轮的。
    val regenFrom = if (regenTarget == null || inPlaceRegen) {
        -1
    } else {
        rows.indexOfLast { row -> row is ChatRow.Single && row.unit.messages.any { it.isUser } }
    }
    val truncated = page?.truncated == true
    // 压缩线（D324）：压过就在列表顶上摆一行，写明"移走了几条、摘要多少字"，点开能看摘要、能还原。
    // **线上那几条仍然画在列表里**（原文一条都没删）——不标出来，用户会以为模型还看得见它们。
    val compacted = page?.compacted == true
    // 消息区的滚动状态由上一层持有（D362）：右侧那排位置键要跟它用同一个 state。

    // 滑动帧统计（D358 / D360）：只在滑动期间采样，一次滑动结束写一行。
    //
    // 用户问"能不能做性能测试"——没有 adb 的时候，这一行就是证据：
    // `frames` 这次滑了多少帧、`fps` 实际帧率（首末帧之间算）、`max`/`p95` 最慢的一帧、
    // `>16ms`/`>33ms` 掉了多少。成本是每帧一次 `withFrameNanos` 和几次比较，可以忽略。
    LaunchedEffect(listState) {
        var frames = 0
        var maxMs = 0L
        var over16 = 0
        var over33 = 0
        var firstAt = 0L
        var lastAt = 0L
        val samples = ArrayList<Long>(512)
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) {
                while (listState.isScrollInProgress) {
                    val now = androidx.compose.runtime.withFrameNanos { it }
                    if (lastAt != 0L) {
                        val ms = (now - lastAt) / 1_000_000
                        frames += 1
                        if (samples.size < 512) samples.add(ms)
                        if (ms > maxMs) maxMs = ms
                        if (ms > 16) over16 += 1
                        if (ms > 33) over33 += 1
                    } else {
                        firstAt = now
                    }
                    lastAt = now
                }
            }
            if (frames > 0) {
                samples.sort()
                val p95 = samples[(samples.size * 95 / 100).coerceAtMost(samples.size - 1)]
                val span = lastAt - firstAt
                val fps = if (span > 0) frames * 1_000_000_000L / span else 0L
                NLog.i(
                    "Perf",
                    "滑动 frames=$frames fps=$fps max=${maxMs}ms p95=${p95}ms >16ms=$over16 >33ms=$over33",
                )
                frames = 0
                maxMs = 0
                over16 = 0
                over33 = 0
                firstAt = 0L
                lastAt = 0L
                samples.clear()
            }
        }
    }
    // 分界线落在哪两行之间（D452）。压缩线不在这里画——它另有一条带摘要的横幅。
    val dividerPlan = remember(rows, page?.dividers) {
        planDividers(rows, page?.dividers.orEmpty())
    }
    val headerCount = (if (truncated) 1 else 0) + (if (compacted) 1 else 0)
    // 每条消息的起点（D363）：一轮助手拆成几行也只算一个，位置键按这份索引跳。
    val messageStartRows = remember(rows, headerCount) {
        messageStarts(rows).map { it + headerCount }
    }
    SideEffect { onMessageStarts(messageStartRows) }
    val maxBubble = (LocalConfiguration.current.screenWidthDp * 0.78f).dp

    // 打开会话应当看到最新的一条，而不是最早的一条。
    // 发出去那一刻 `pending` 会插在末尾，所以它也要进 key——否则新气泡在屏幕外面。
    // 重试那一轮的目标行被藏起来了，所以 live 一律画在底部——那个位置就是它要去的地方。
    // 逐帧在变的是 `live`（正文在长）。它要是被每个可见行读到，长会话里每一帧都得把
    // 整屏重画一遍（D354）。放进快照状态：只有真在画它的那两行去读，其余行读 `hasLive`
    // （只在"开始写 / 写完"时变一次）。
    // 原地重试时 live 画在目标那一行上，底部不再多一项（D624）。
    val liveItem = if (hasLive && !inPlaceRegen) 1 else 0
    // 末尾那几条分界线也是列表项：不算进去的话滚到底会停在最后一个气泡上，
    // 而线正好在它下面一格——用户看不见"已经清了"。
    val trailItem = dividerPlan.trailing.size
    // 换页时行数可能一样（都是 40 个单元），所以把"第一行的 id"也算进 key（D365）。
    val pageFirstId = rows.firstOrNull()?.let { rowKey(it) }
    LaunchedEffect(rows.size, pageFirstId, truncated, pending, hasLive, regenTarget) {
        if (scrollToTop) {
            listState.scrollToItem(0)
            onScrollToTop()
            return@LaunchedEffect
        }
        val target = headerCount + rows.size + trailItem +
            (if (pending != null) 1 else 0) + liveItem
        // 到底用大偏移：`scrollToItem(last, 0)` 是**这一条的开头**，长消息（比一屏高）会被拉回顶部。
        if (target - 1 >= 0) listState.scrollToItem(target - 1, RAIL_BOTTOM_OFFSET_PX)
    }

    // 边写边跟（0.15ah）：只在**已经在底部**时跟。用户往上翻看旧消息时不抢他的位置——
    // 判断用的是这一帧的 `canScrollForward`：能往前滚就说明底下还有东西没看到。
    val followTarget by rememberUpdatedState(
        headerCount + rows.size + trailItem + (if (pending != null) 1 else 0) + liveItem,
    )
    // 换会话时 `live` 是另一个状态对象：effect 只起一次，所以从这里读当前那一份。
    val liveNow by rememberUpdatedState(live)
    LaunchedEffect(Unit) {
        snapshotFlow {
            liveNow.value?.let { reply -> reply.text.length to reply.reasoning.length }
        }.collect { lengths ->
            if (lengths == null) return@collect
            if (listState.canScrollForward) return@collect
            val target = followTarget
            if (target - 1 >= 0) listState.scrollToItem(target - 1, RAIL_BOTTOM_OFFSET_PX)
        }
    }

    val baseFling = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()
    // 封顶按屏高算（D359）：写死 px/s 在不同分辨率上手感差一倍，用户说的"太严格"就是这个。
    val flingCap = with(LocalDensity.current) {
        (LocalConfiguration.current.screenHeightDp * MAX_FLING_SCREENS_PER_SECOND).dp.toPx()
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        // 惯性封顶（D356 / D359）：甩得再猛，起始速度也不超过一屏高的 5 倍/秒。
        // 衰减仍交给系统那套——自己画曲线会跟应用里其它列表手感不一致。
        flingBehavior = remember(listState, flingCap) {
            // `flingBehavior()` 本身是 @Composable，只能在组合里取；取出来再包一层倍数与封顶。
            CappedFlingBehavior(baseFling, flingCap, FLING_GAIN)
        },
        // 左右边距一致 18dp（2026-10-24 第二轮：8dp 太贴边，按 2.2 倍放大）。
        // 助手正文**整行铺开**、左边缘和头像左边缘同一条线（D142）。
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        // 同角色 4dp、异角色 12dp（D126）：4 是基准间距，换人时再加 8。
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (truncated) {
            item(key = "older-banner") {
                Text(
                    text = "上面还有更早的消息：共 ${page?.total} 个单元，这里只读了最后 ${units.size} 个",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
        }
        // 托管暂停（D542）：放在最上面，因为它是"要你现在处理"的事——
        // 压缩横幅、更早消息那些是"知道一下"，这一条是"它停着等你"。
        watchPaused?.let { session ->
            item(key = "watch-paused") {
                WatchPausedCard(
                    session = session,
                    pending = watchPending,
                    onResume = onWatchResume,
                    onStop = onWatchStopHere,
                )
            }
        }
        if (compacted) {
            item {
                CompactedBanner(
                    covered = page?.covered ?: 0,
                    summaryChars = page?.summary?.length ?: 0,
                    onOpen = onOpenCompacted,
                    onRemove = onRemoveCompacted,
                )
            }
        }
        itemsIndexed(
            rows,
            key = { _, row -> rowKey(row) },
            contentType = { _, row -> rowContentType(row) },
        ) { index, row ->
            // 重试/续话期间（D263）：这一轮**整轮**都不画。
            // 折行之后一轮回答是好几条消息，只藏「过程块」会把工具那半行留下——
            // 屏幕上就是"新正文 + 上一轮的工具块"（2026-11-06 真机报的）。
            if (regenFrom >= 0 && index > regenFrom) {
                return@itemsIndexed
            }
            // 只换这一条（D284）：目标那一条让位给正在长的那份，其余照常画。
            // 长消息拆成多段（D629）时只有第一段画 live，其余段直接让位。
            val streamingHere = inPlaceRegen && hasLive &&
                (row as? ChatRow.Single)?.unit?.messages?.any { it.id == regenTarget } == true
            if (streamingHere) {
                if (((row as ChatRow.Single).mdPart?.index ?: 0) == 0) {
                    val current = live.value
                    if (current != null) {
                        LiveReplyRow(
                            reply = current,
                            onDismissCut = onDismissCut,
                            thinkingOpen = liveThinkingOpen,
                            onToggleThinking = onToggleLiveThinking,
                            onOpenCall = onOpenRunningCall,
                            onOpenDoneCall = onOpenDoneCall,
                            finishedThinkingOpen = finishedThinkingOpen,
                            onToggleFinishedThinking = onToggleFinishedThinking,
                        )
                    }
                }
                return@itemsIndexed
            }
            val previous = rows.getOrNull(index - 1)
            // 换人（用户 ↔ 助手）才加那 8dp；同一轮里的几个块贴在一起。
            val gap = if (previous != null && previous.alignsRight() != row.alignsRight()) 8.dp else 0.dp
            // 一轮助手的话可能被拆成好几个单元（工具往返一段、正文一段），抬头只画一次。
            val assistantSide = !row.alignsRight()
            val previousAssistantSide = previous != null && !previous.alignsRight()
            val showHeader = assistantSide && !previousAssistantSide
            val dividerAbove = dividerPlan.above[index]
            if (row is ChatRow.Process) {
                ProcessGroupRow(
                    group = row,
                    showHeader = showHeader,
                    gapAbove = gap,
                    dividerAbove = dividerAbove,
                    onRemoveDivider = onRemoveDivider,
                    expanded = openGroups[row.key] == true,
                    onToggle = { onToggleGroup(row.key) },
                    onOpenTool = onOpenTool,
                    thinkingOpen = { id -> openGroups["think:$id"] == true },
                    onToggleThinking = { id -> onToggleGroup("think:$id") },
                )
                return@itemsIndexed
            }
            val unit = (row as ChatRow.Single).unit
            // 这一轮助手的话后面还有没有别的正文段：有就说明现在这段不是最后一段，
            // 动作行留给最后那段（同一轮只出现一排）。
            val lastTextOfTurn = showActions.getOrElse(index) { true }
            UnitBlock(
                unit = unit,
                showHeader = showHeader,
                hideReasoning = row.hideReasoning,
                slice = row.slice,
                mdPart = row.mdPart,
                onOpenTool = onOpenTool,
                liveThinkingOpen = liveThinkingOpen,
                onToggleLiveThinking = onToggleLiveThinking,
                onOpenRunningCall = onOpenRunningCall,
                onOpenDoneCall = onOpenDoneCall,
                finishedThinkingOpen = finishedThinkingOpen,
                onToggleFinishedThinking = onToggleFinishedThinking,
                maxBubble = maxBubble,
                gapAbove = gap,
                selecting = selecting,
                selected = selected,
                onLongPressMessage = onLongPressMessage,
                onToggleMessage = onToggleMessage,
                onCopied = onCopied,
                onShareMessage = onShareMessage,
                onMoreMessage = onMoreMessage,
                onVersionMessage = onVersionMessage,
                retryEnabled = retryEnabled,
                onRetryMessage = onRetryMessage,
                showActions = lastTextOfTurn,
                onTranslateMessage = onTranslateMessage,
                onOpenChange = onOpenChange,
                onOpenAllChanges = onOpenAllChanges,
                dividerAbove = dividerAbove,
                onRemoveDivider = onRemoveDivider,
            )
            val errorRow = unit.messages.lastOrNull()?.error
            if (errorRow != null) {
                ErrorBlockRow(
                    error = errorRow,
                    onDismiss = { onDismissError(unit.messages.last().id) },
                )
            }
        }

        // 线插在最后一条消息之后时没有"下一行"可挂，就摆在列表末尾。
        for (divider in dividerPlan.trailing) {
            item(key = "divider:${divider.id}") {
                ContextDividerBanner(divider = divider, onRemove = onRemoveDivider)
            }
        }

        val outbox = pending
        if (outbox != null) {
            item(key = "pending-user") {
                // 这一条还没从库里读回来（`run_session_turn` 是先落库再发请求，
                // 但读完要等这一轮收尾），所以先按用户消息的形状画出来。
                UserMessage(
                    message = ChatMessage(
                        id = "pending:user",
                        seq = Long.MAX_VALUE,
                        role = "user",
                        source = "history",
                        content = outbox.text,
                        tokens = 0,
                        createdAt = outbox.at,
                        incomplete = false,
                        locked = false,
                        toolCalls = 0,
                    ),
                    maxBubble = maxBubble,
                    selecting = false,
                    isSelected = false,
                    onLongPress = {},
                    onTap = {},
                    onCopied = {},
                    onShare = {},
                    onMore = {},
                    onVersion = { _, _ -> },
                    // 「发送中」不是一个装饰：它说明这条**还没进库**，
                    // 失败时会退回输入框而不是留在这里（TurnEvent.Failed 那条）。
                    sending = true,
                    pendingImageCount = outbox.imageCount,
                    pendingFileCount = outbox.fileCount,
                )
            }
        }
        // 从"从头一页"看起时，下面还有更新的（D365）。不说的话，上面的提示行一消失，
        // 用户会以为这就是全部——那正是铁律②要防的"存了但看不见"。
        if (page?.hasNewer == true) {
            item(key = "newer-banner") {
                Text(
                    text = "下面还有更新的：共 ${page.total} 个单元，这里读的是最早 ${units.size} 个",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onNewer)
                        .padding(vertical = 4.dp),
                )
            }
        }
        val streamingHere = !inPlaceRegen && hasLive
        // 重试与发送同一个画法：这一轮画在**底部**。目标那一条属于旧的那一轮，
        // 它已经整轮藏掉了（D263），再往它身上画就等于把旧的又放出来一半。
        // 「只换这一条」（D284）是例外：那份已经画在目标自己的位置上了，底部不再重复。
        if (streamingHere) {
            item(key = "live-assistant") {
                // 读快照状态放在 item 里：每帧变的是这一项，整张列表不动。
                val current = live.value
                if (current != null) {
                    LiveReplyRow(
                        reply = current,
                        onDismissCut = onDismissCut,
                        thinkingOpen = liveThinkingOpen,
                        onToggleThinking = onToggleLiveThinking,
                        onOpenCall = onOpenRunningCall,
                        onOpenDoneCall = onOpenDoneCall,
                        finishedThinkingOpen = finishedThinkingOpen,
                        onToggleFinishedThinking = onToggleFinishedThinking,
                    )
                }
            }
        }
    }
}

/**
 * 惯性：**先乘倍数，再封顶**（D360）。
 *
 * 顺序不能反。先封顶再乘，一个轻甩（2000 px/s）乘完 8000 又会绕过上限；
 * 先乘再封顶，上限才真的算是上限。衰减仍交给系统那套，只在入口处动一次。
 */
internal class CappedFlingBehavior(
    private val base: androidx.compose.foundation.gestures.FlingBehavior,
    private val maxVelocity: Float,
    private val gain: Float = 1f,
) : androidx.compose.foundation.gestures.FlingBehavior {
    override suspend fun androidx.compose.foundation.gestures.ScrollScope.performFling(
        initialVelocity: Float,
    ): Float {
        val scope = this
        val gained = initialVelocity * gain
        val capped = gained.coerceIn(-maxVelocity, maxVelocity)
        NLog.i(
            "Perf",
            "甩 v=${initialVelocity.toInt()} ×${gain.toInt()} → ${gained.toInt()} " +
                "cap=${maxVelocity.toInt()} 用=${capped.toInt()}",
        )
        return with(base) { scope.performFling(capped) }
    }
}


/**
 * 文本的节流版（D625）：最多每 [intervalMs] 毫秒跟一次最新的值。
 *
 * 为什么不是 `LaunchedEffect(text) { delay(...) }`：那样每来一个 token 就把上一个
 * 延迟取消掉，连着流的时候反而永远不更新。这里是一条常驻的 80ms 心跳。
 */
@Composable
private fun rememberThrottled(text: String, intervalMs: Long = 80L): String {
    val latest by rememberUpdatedState(text)
    val shown = remember { mutableStateOf(text) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(intervalMs)
            if (shown.value != latest) shown.value = latest
        }
    }
    return shown.value
}

/**
 * 一行会呼吸的字（D624）。
 *
 * 动画的读取放在 `graphicsLayer` 的 lambda 里（绘制阶段读），**不进组合**——
 * 以前 `val alpha by transition.animateFloat(...)` 写在入口，生成期间每帧把整块
 * 正文（含 Markdown）重组一遍。
 */
@Composable
private fun PulsingText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha = transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900), RepeatMode.Reverse),
        label = "pulse-alpha",
    )
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        textAlign = textAlign,
        modifier = modifier.graphicsLayer { this.alpha = alpha.value },
    )
}

/**
 * 这一轮正在长出来的回复（0.15ah）。
 *
 * 三件事必须**同时**成立，否则真机上看着就像坏了：
 *
 * 1. 形状与落库那条一致（抬头、思考卡、正文的字体与边距）——收尾换成库里那份时不跳；
 * 2. 思考块只显示字数、默认收起——几百字的思考铺开会把正文挤到屏幕外；
 * 3. 断在中途要**留着**并说清楚（它没落库），点一下才收掉。
 */
@Composable
internal fun LiveReplyRow(
    reply: LiveReply,
    onDismissCut: () -> Unit,
    thinkingOpen: Boolean = false,
    onToggleThinking: () -> Unit = {},
    onOpenCall: (RunningCall) -> Unit = {},
    /** 点开一条跑完了、还没落库的调用（D261）。 */
    onOpenDoneCall: (DoneCall) -> Unit = {},
    /** 第 N 轮（已经收口的那几轮）的思考展开没有。每轮各记各的，不共用一个开关。 */
    finishedThinkingOpen: (Int) -> Boolean = { false },
    onToggleFinishedThinking: (Int) -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        // 抬头没有时间：这一条还没落库，写一个假时间比空着更糟。
        AssistantHeader(createdAt = 0L)
        // 工具往返之后模型重新开口：上一轮那段话**留在这里**，不能因为换轮就消失
        // （用户 2026-11-04 报的"流式过程吞消息"）。落库之后这一段会并进同一条消息，
        // 所以屏幕上它也该一直在。
        // 每一轮 = **一个过程块 + 一段正文**，按发生顺序交替排开：
        // 块A → 正文 → 块B → 正文 → 思考块 → 正文 → 块C → 正文（用户 2026-11-04 给的结构）。
        // 以前这里把 `finished` 的思考画成一张独立的思考卡、正文排在它后面，
        // 于是"上一轮的正文"看起来像被并进思考里了。
        reply.finished.forEachIndexed { index, done ->
            LiveProcessCard(
                reasoning = done.reasoning,
                calls = emptyList(),
                // 这一轮自己的工具块（D344）：以前这里是 `emptyList()`，于是历史轮的工具
                // 全被压到最后一轮那张卡里，屏幕上看着像"思考堆完才跑工具"。
                done = done.calls,
                thinkingOpen = finishedThinkingOpen(index),
                onToggleThinking = { onToggleFinishedThinking(index) },
                onOpenCall = {},
                // 跑完还没落库的那几条也要点得开（D652）：以前漏了这一行，正在生成时
                // 已经完成的工具块点了没反应。
                onOpenDone = onOpenDoneCall,
                live = false,
            )
            if (done.text.isNotBlank()) {
                MarkdownBody(
                    text = done.text,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
        }
        LiveProcessCard(
            reasoning = reply.reasoning,
            calls = reply.calls,
            // 只画**还没收进 finished** 的那几条：整轮累计的 `done` 里面有一截属于前面几轮。
            done = reply.done.drop(reply.doneCount),
            thinkingOpen = thinkingOpen,
            onToggleThinking = onToggleThinking,
            onOpenCall = onOpenCall,
            onOpenDone = onOpenDoneCall,
        )
        if (reply.text.isNotBlank()) {
            // 节流 + 后台解析（D625）：每个 token 整篇重解析太贵，80ms 一拍就够看。
            val shownText = rememberThrottled(reply.text)
            StreamingMarkdownBody(
                text = shownText,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
        val note = when {
            reply.retry != null -> "正在重试（${reply.retry.first}/${reply.retry.second}）"
            reply.cut -> "这一轮没写完：上面是已经收到的部分（没存进库里，点一下收掉）"
            reply.append && reply.text.isBlank() && reply.reasoning.isBlank() ->
                "正在接着写…（前半段还在那一版里）"
            reply.append -> "正在接着写…（前半段还在；停止键随时可用）"
            reply.regen && reply.text.isBlank() && reply.reasoning.isBlank() ->
                "正在重写这一版…（旧的留着，切得回去）"
            reply.regen -> "正在重写这一版…（旧的留着；停止键随时可用）"
            reply.text.isBlank() && reply.reasoning.isBlank() -> "正在生成…"
            else -> "正在生成…（停止键随时可用）"
        }
        if (reply.cut) {
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable(onClick = onDismissCut),
            )
        } else {
            // 呼吸只影响这一个字（D624）：以前在入口处读 alpha，整块正文每帧重组。
            PulsingText(note, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.padding(top = 6.dp))
        }
    }
}


/**
 * 抬头该用哪个时间：优先这一段里**正文**那条的时间（用户看到的就是它），
 * 纯工具单元没有正文，退回单元自己的时间。思考块的时间更早，不拿它当抬头。
 */
internal fun ChatUnit.headerAt(): Long =
    messages.firstOrNull { !it.isThinking && !it.isToolCall && !it.isToolResult }?.createdAt
        ?: messages.firstOrNull()?.createdAt
        ?: createdAt

/** 这个单元整体靠哪边——只用来算"换人"的间距，不参与别的判断。 */

/**
 * 一次回合里连续的过程项（D229）：思考与工具合成一个大块，左侧一条竖线串起来。
 *
 * 三条规矩都在这一屏上：
 *
 * 1. **≥3 才折**，折起来保留最新两个——用户要的是"最近发生了什么"，最早那几步只是过程。
 * 2. **正在跑的不折**：折起来就看不见它在动，而"它还在动"是此刻唯一想知道的事。
 * 3. 折叠状态由调用方记（`openGroups`），**只活在本次浏览会话里**。
 *
 * 没有做的那一条（D229 第 6 条）：运行中的工具块显示最新 3 行输出。
 * 现在没有"单条调用的实时输出"这条通道（0.15an 才有），所以只能显示标题行；
 * 硬画三行空行等于假装有输出。
 */
@Composable
internal fun ProcessGroupRow(
    group: ChatRow.Process,
    showHeader: Boolean,
    gapAbove: Dp,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenTool: (ChatUnit, ToolCallArg) -> Unit,
    /** 某一项的思考展开没有。键由调用方加前缀（`think:`），这里只管问、只管翻。 */
    thinkingOpen: (String) -> Boolean = { false },
    onToggleThinking: (String) -> Unit = {},
    dividerAbove: ChatDivider? = null,
    onRemoveDivider: (String) -> Unit = {},
) {
    val running = group.items.any { it.running }
    val foldable = foldable(group.items) && !running
    val open = expanded && foldable
    val visible = visibleItems(group.items, open)
    val hidden = hiddenCount(group.items, open)

    Column(modifier = Modifier.fillMaxWidth().padding(top = gapAbove)) {
        if (dividerAbove != null) {
            ContextDividerBanner(divider = dividerAbove, onRemove = onRemoveDivider)
        }
        if (showHeader) AssistantHeader(createdAt = group.items.first().unit.createdAt)
        // 一个块，不是一叠卡（用户 2026-11-03：块之间有空隙，看着是好几张）。
        // 所以整组套**一层**底色 + 圆角，里面的项不再各自留白、也不再各画一张卡面——
        // 头部（展开/收起）也在这层里，它属于这个块，不是块外面的一行字。
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                // 头部：折叠时「展开更多 N 步」，展开时「收起」；不够三个就没有这一行。
                if (foldable) {
                    Text(
                        text = if (expanded) "收起" else "展开更多 $hidden 步",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onToggle)
                            .padding(start = 18.dp, top = 8.dp, bottom = 2.dp),
                    )
                }
                visible.forEachIndexed { index, item ->
                    // 每项前面一个圆点节点（用户 2026-11-04 给的截图）：原来那条贯穿整块的竖线
                    // 又长又直，看着像表格边框；圆点加短连线才看得出"这是几步"。
                    ProcessNode(index = index, last = index == visible.lastIndex) { press ->
                        when (item.kind) {
                            ProcessItem.Kind.Thinking -> item.thinking?.let { thinking ->
                                // 思考**在聊天页里**展开（用户 2026-11-04 定的）：一行标题 + 一个竖标，
                                // 点开就地长出来，不弹窗——它属于这条回答的一部分。
                                ThinkingProcessRow(
                                    message = thinking,
                                    expanded = thinkingOpen(item.id),
                                    onToggle = { onToggleThinking(item.id) },
                                    press = press,
                                )
                            }
                            ProcessItem.Kind.Tool -> ToolProcessRow(
                                unit = item.unit,
                                onOpen = { call -> onOpenTool(item.unit, call) },
                                press = press,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 一次工具往返的那张卡（D262）：圆角底色 + 左侧一个节点。
 *
 * 折行之后工具那半行从 `ProcessGroupRow` 里拆出来了（正文要单独一行），
 * 拆出来就丢了那层壳——屏幕上只剩光秃秃几行。这里按同一形状补回去：
 * 同一轮多次调用仍然在**一张卡**里，一行一次调用。
 */
@Composable
internal fun ToolCard(unit: ChatUnit, onOpen: (ToolCallArg) -> Unit) {
    val calls = unit.messages.flatMap { it.toolArgs }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (calls.isEmpty()) {
                ToolPlateRow(
                    name = "工具调用",
                    summary = ToolSummary("", false),
                    preview = "",
                    icon = ActionIcons.Wrench,
                    note = "",
                    onClick = null,
                )
            } else {
                calls.forEachIndexed { index, call ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            modifier = Modifier.padding(start = 50.dp),
                        )
                    }
                    val summary = remember(call.status, call.output) { toolSummaryOf(call) }
                    val preview = remember(call.arguments) { toolArgumentPreview(call.arguments) }
                    ToolPlateRow(
                        name = call.name.takeIf { it.isNotBlank() }?.let { toolDisplayName(it) } ?: "工具调用",
                        summary = summary,
                        preview = preview,
                        icon = toolIcon(call.name),
                        note = call.note,
                        onClick = { onOpen(call) },
                    )
                }
            }
        }
    }
}

/**
 * 一张工具卡（D591）：28dp 图标底块 + 标题 / 等宽副行 + 摘要 + chevron。
 *
 * 换掉了「左侧节点圆点 + 一行文字」那一版：单独一次工具往返没有「几步」可数，
 * 圆点列只是在左边多占 18dp。失败才把摘要染成 errorContainer 的 chip，成功走主色字。
 * 按住时整行亮（含图标底块），不是只亮文字那一截。
 */
@Composable
internal fun ToolPlateRow(
    name: String,
    summary: ToolSummary,
    preview: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    note: String,
    onClick: (() -> Unit)?,
) {
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (pressed) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f) else Color.Transparent,
            )
            .then(
                if (onClick == null) {
                    Modifier
                } else {
                    Modifier.clickable(interactionSource = press, indication = null, onClick = onClick)
                },
            )
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }
        Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
            Text(
                text = note.ifEmpty { name },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = if (note.isNotEmpty() && preview.isNotEmpty()) {
                "$name · $preview"
            } else {
                preview.ifEmpty { if (note.isEmpty()) "" else name }
            }
            if (sub.isNotEmpty()) {
                Text(
                    text = sub,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (summary.text.isNotEmpty()) {
            if (summary.failed) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.padding(start = 8.dp),
                ) {
                    Text(
                        text = summary.text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            } else {
                Text(
                    text = summary.text,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        Icon(
            imageVector = ActionIcons.ChevronRight,
            contentDescription = "查看工具调用详情",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp).size(16.dp),
        )
    }
}

/** 一个原子单元：`turn`（一条文本）或 `tool_pair`（assistant(tool_calls) + 全部 tool_result）。 *//** 一个原子单元：`turn`（一条文本）或 `tool_pair`（assistant(tool_calls) + 全部 tool_result）。 */
@Composable
internal fun UnitBlock(
    unit: ChatUnit,
    /** 这一段是不是"这一轮助手的头一块"。连续的工具卡/正文只画一次抬头。 */
    showHeader: Boolean,
    /** 思考已经并进上面那个大块了：这里别再画一遍（见 `ProcessRows.buildRows`）。 */
    hideReasoning: Boolean = false,
    /** 这一行画单元的哪一半（D258 折行之后，工具那一轮里也有正文与思考）。 */
    slice: UnitSlice = UnitSlice.Whole,
    /** 长消息按块拆开时，这一行画哪一段（D629）；`null` = 整条。 */
    mdPart: MdPart? = null,
    /** 单独一条工具单元：点开也是弹窗，不是就地展开。 */
    onOpenTool: (ChatUnit, ToolCallArg) -> Unit = { _, _ -> },
    /** 这一轮正在写的思考展开没有（0.15ak）。 */
    liveThinkingOpen: Boolean = false,
    onToggleLiveThinking: () -> Unit = {},
    /** 点开一条正在跑的调用（0.15ak）。 */
    onOpenRunningCall: (RunningCall) -> Unit = {},
    /** 点开一条**跑完了、还没落库**的调用（D261）：结果要等收尾才进库，这中间也得能看。 */
    onOpenDoneCall: (DoneCall) -> Unit = {},
    finishedThinkingOpen: (Int) -> Boolean = { false },
    onToggleFinishedThinking: (Int) -> Unit = {},
    maxBubble: Dp,
    gapAbove: Dp,
    selecting: Boolean,
    selected: Set<String>,
    onLongPressMessage: (String) -> Unit,
    onToggleMessage: (String) -> Unit,
    onCopied: () -> Unit,
    onShareMessage: (String) -> Unit,
    onMoreMessage: (String) -> Unit,
    onVersionMessage: (String, Long, String) -> Unit,
    /** 会话落库了没有（重试要往库里写版本，没 id 就没有可写的地方）。 */
    retryEnabled: Boolean = false,
    /** 点重试（0.15av）：只传 id，动作发生时再按 id 现取。 */
    onRetryMessage: (String) -> Unit = {},
    /** 点翻译（D306）：动作行那颗图标与「更多 → 翻译这条」共用同一个动作。 */
    onTranslateMessage: ((String) -> Unit)? = null,
    /**
     * 这一条画不画动作行（复制 / 刷新 / 语音 / 翻译 / ⋯ / 版本）。
     *
     * 只有**整轮回答的最后一段正文**画（用户 2026-11-09 的截图：中间那段也挂一排，
     * 一排动作夹在正文与过程卡之间，看着像两块东西粘在一起）。一轮被拆成几段时，
     * 前面几段没有可"复制整条回答"的东西，动作行收在最后一段。
     */
    showActions: Boolean = true,
    onOpenChange: ((ChangeRow) -> Unit)? = null,
    onOpenAllChanges: ((List<ChangeRow>) -> Unit)? = null,
    /** 这一行**上面**那条分界线（D452）。null = 这里没有线。 */
    dividerAbove: ChatDivider? = null,
    onRemoveDivider: (String) -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = gapAbove),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (dividerAbove != null) {
            ContextDividerBanner(divider = dividerAbove, onRemove = onRemoveDivider)
        }
        val broken = unit.broken
        // 抬头（头像 + 助手 + 时间）要在**思考块与工具卡的上方**（用户 2026-10-27 报：
        // 思考卡排在"助手"名字上面，看着像别人说的话）。所以这里统一先画抬头，
        // 再画这一段的卡和正文；助手连续几段只画第一个，不然一轮里会冒出三四行"助手"。
        val assistantSide = unit.isToolPair || unit.messages.none { it.isUser }
        if (assistantSide && showHeader) {
            AssistantHeader(createdAt = unit.headerAt())
        }
        if (broken != null) {
            BrokenCard(declaration = broken.declaration, reason = broken.reason)
        }
        if (unit.isToolPair && slice != UnitSlice.TextOnly) {
            // 旧版那个样子（D262）：圆角底色 + 左侧一个节点，工具行在里面。
            // 折行之后这半行单独成行，`ProcessGroupRow` 那层壳没跟过来，这里补上。
            ToolCard(unit = unit, onOpen = { call -> onOpenTool(unit, call) })
            // 纯工具那一轮没有正文，动作行没地方挂——但**版本控件不能跟着一起消失**：
            // 这一轮有 `<n/n>` 的话，用户得能切回去（D273）。
            //
            // `unitBodyText` 非空时这里不画（D452）：这一轮还有一条正文行，那行的动作行里
            // 已经带着同一个版本控件了。两处都画，屏幕上就是两个 `‹ 2/2 ›`
            // （用户 2026-11-29 的截图：工具卡下面一个、正文下面又一个）。
            val last = unit.messages.lastOrNull()
            if (slice == UnitSlice.ToolsOnly && last != null && unitBodyText(unit).isBlank()) {
                // 纯工具那一轮也要有「更多」（D588）：续话 / 重试 / 编辑整条都挂在那个面板里，
                // 以前这里只有版本控件，用户没法对着一条只有工具的消息点续话。
                MessageActionRow(
                    mine = false,
                    usage = last.usage,
                    showUsage = last.turnEnd,
                    onCopy = onCopied,
                    onShare = { onShareMessage(last.id) },
                    onSelect = { onLongPressMessage(last.id) },
                    onMore = { onMoreMessage(last.id) },
                    onRetry = if (retryEnabled && last.canRetry) {
                        { onRetryMessage(last.id) }
                    } else {
                        null
                    },
                    retryNote = "重试这一轮",
                    onTranslate = onTranslateMessage?.let { translate -> { translate(last.id) } },
                    translateNote = "翻译这条",
                    onSpeak = null,
                    versionControl = { VersionControl(message = last) { no, view -> onVersionMessage(last.id, no, view) } },
                )
            }
        } else {
            unit.messages.forEach { message ->
                when {
                    // 空的思考消息没有内容可指，画一个"思考 · 0 字"的空壳只会让人以为坏了。
                    message.isThinking -> if (message.content.isNotBlank()) ThinkingBlock(message)
                    message.isUser -> UserMessage(
                        message = message,
                        maxBubble = maxBubble,
                        selecting = selecting,
                        isSelected = message.id in selected,
                        onLongPress = { onLongPressMessage(message.id) },
                        onTap = { if (selecting) onToggleMessage(message.id) },
                        onCopied = onCopied,
                        onShare = { onShareMessage(message.id) },
                        onMore = { onMoreMessage(message.id) },
                        onVersion = { no, view -> onVersionMessage(message.id, no, view) },
                        // 灰的判据是"有没有东西可跑"：思考/工具片段、断块、会话还没落库都不给。
                        onRetry = if (retryEnabled && message.canRetry) {
                            { onRetryMessage(message.id) }
                        } else {
                            null
                        },
                        onTranslate = onTranslateMessage?.let { translate ->
                            { translate(message.id) }
                        },
                    )

                    else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // 思考块（D162）：以前 `reasoning` 只存不显示，界面上永远看不见——
                        // 那是铁律 ②（不许有存了但看不见的东西）直接踩线的一处。
                        if (!hideReasoning) {
                            message.reasoning?.takeIf { it.isNotBlank() }?.let { ReasoningCard(it) }
                        }
                        AssistantMessage(
                            message = message,
                            showHeader = false,
                            mdPart = mdPart,
                            liveThinkingOpen = liveThinkingOpen,
                            onToggleLiveThinking = onToggleLiveThinking,
                            onOpenRunningCall = onOpenRunningCall,
                            onOpenDoneCall = onOpenDoneCall,
                            finishedThinkingOpen = finishedThinkingOpen,
                            onToggleFinishedThinking = onToggleFinishedThinking,
                            // 动作行跟着**正文**走（D273）：折行之后正文单独一行，
                            // 它就是这一条消息的正文，复制 / 更多 / 版本都该在这里。
                            // 只有"纯工具那半行"（ToolsOnly）不画——那里没有正文可复制。
                            showActions = showActions && slice != UnitSlice.ToolsOnly,
                            onOpenChange = onOpenChange,
                            onOpenAllChanges = onOpenAllChanges,
                            selecting = selecting,
                            isSelected = message.id in selected,
                            onLongPress = { onLongPressMessage(message.id) },
                            onTap = { if (selecting) onToggleMessage(message.id) },
                            onCopied = onCopied,
                            onShare = { onShareMessage(message.id) },
                            onMore = { onMoreMessage(message.id) },
                            onVersion = { no, view -> onVersionMessage(message.id, no, view) },
                            onRetry = if (retryEnabled && message.canRetry) {
                                { onRetryMessage(message.id) }
                            } else {
                                null
                            },
                            onTranslate = onTranslateMessage?.let { translate ->
                                { translate(message.id) }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal const val ASSISTANT_NAME = "助手"

internal fun copyToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** 用户那一条：右对齐的头像/名字/时间 + 气泡 + 动作行。 */
@Composable
internal fun UserMessage(
    message: ChatMessage,
    maxBubble: Dp,
    selecting: Boolean,
    isSelected: Boolean,
    onLongPress: () -> Unit,
    onTap: () -> Unit,
    onCopied: () -> Unit,
    onShare: () -> Unit,
    onMore: () -> Unit,
    onVersion: (Long, String) -> Unit,
    /** 重试（0.15av）。`null` = 现在不能重试，按钮灰着。 */
    onRetry: (() -> Unit)? = null,
    /** 翻译这一条（D306）。`null` = 这一条现在不能翻（那颗图标灰着）。 */
    onTranslate: (() -> Unit)? = null,
    /** 还没落库的那一条（0.15ah）：动作行换成「发送中」，别给一排点了没反应的按钮。 */
    sending: Boolean = false,
    /** 随这一条一起发出去、还没从库里读回来的图。 */
    pendingImageCount: Int = 0,
    /** 随这一条一起发出去、还没从库里读回来的文件。 */
    pendingFileCount: Int = 0,
) {
    val context = LocalContext.current
    val stamp = stampOf(context, message.createdAt)
    val tint = if (selecting && isSelected) {
        Modifier
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f), RoundedCornerShape(12.dp))
            .padding(4.dp)
    } else {
        Modifier
    }

    Column(modifier = Modifier.fillMaxWidth().then(tint)) {
        // 用户：**名字在上排、时间在下排**，两行都在头像左侧（D139）。
        // 文字块右对齐、头像贴右边，跟助手那边成镜像。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.Top,
        ) {
            Column(horizontalAlignment = Alignment.End) {
                // 程序替用户说的那一句（D546）：名字前面挂一枚小标签。
                //
                // 为什么不画左侧竖线：这一条是右对齐的气泡，竖线要画在气泡左边，
                // 而那一侧紧贴屏幕边缘的留白，画上去像"这一条没对齐"。
                // 标签挂在名字这一行，位置本来就属于"这条是谁说的"。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (message.isProgrammatic) {
                        ProgrammaticTag()
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = UserProfile.name(context),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
                if (stamp != null) {
                    Text(
                        text = stamp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        maxLines = 1,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            UserAvatar(size = 32.dp)
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .widthIn(max = maxBubble)
                    .pointerInput(selecting, message.id) {
                        detectTapGestures(
                            onTap = { onTap() },
                            onLongPress = { onLongPress() },
                        )
                    },
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    MessageImages(images = message.images)
                    MessageFiles(files = message.files)
                    if (sending && (pendingImageCount > 0 || pendingFileCount > 0)) {
                        // 附件已经随这一轮交出去了，库里那份要等收尾才读得回来。
                        // 这里留一句，免得发出去那一刻芯片凭空消失、看着像被吞了。
                        Text(
                            text = buildString {
                                if (pendingImageCount > 0) append("带 $pendingImageCount 张图")
                                if (pendingImageCount > 0 && pendingFileCount > 0) append(" · ")
                                if (pendingFileCount > 0) append("带 $pendingFileCount 个文件")
                                append("（发送中）")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                    if (message.content.isEmpty()) {
                        Text(
                            text = "（空消息）",
                            style = MaterialTheme.typography.bodyMedium,
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    } else {
                        MarkdownBody(
                            text = message.content,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    if (message.incomplete) {
                        Text(
                            text = "未完成 · 这一轮被中断",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    if (sending) {
                        // 「发送中」属于**这条消息**，所以画在气泡里、跟着气泡右对齐，
                        // 不是气泡外面飘一行灰字（用户 2026-11-04：「这个"发送中"谁教你的，渲染出来啊」）。
                        PulsingText(
                            text = "发送中…",
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }

        // 动作行在"发送中"没有意义：这条还没 id，复制/更多都指不到库里的东西。
        if (!sending) {
            MessageActionRow(
                mine = true,
                onCopy = {
                    copyToClipboard(context, "消息", message.content)
                    onCopied()
                },
                onShare = onShare,
                onSelect = onLongPress,
                onMore = onMore,
                onRetry = onRetry,
                retryNote = "重试这条之后",
                onTranslate = onTranslate,
                translateNote = "翻译这条",
                versionControl = { VersionControl(message = message, onPick = onVersion) },
            )
        }
    }
}

/**
 * 助手那一条：**没有气泡**。
 *
 * 头像在左上，名字、时间各自一行，正文用 [MarkdownBody] 铺开——气泡会把长回答框成一个
 * "大卡片"，读起来像在念一段引文；真实聊天客户端里助手本来也是贴着背景说话的。
 */
@Composable
internal fun AssistantMessage(
    message: ChatMessage,
    /** 抬头由 [UnitBlock] 统一画（思考卡/工具卡要排在它下面），所以这里默认不画。 */
    showHeader: Boolean = false,
    /** 长消息按块拆开时，这一行画哪一段（D629）；`null` = 整条。 */
    mdPart: MdPart? = null,
    selecting: Boolean,
    isSelected: Boolean,
    onLongPress: () -> Unit,
    onTap: () -> Unit,
    onCopied: () -> Unit,
    onShare: () -> Unit,
    onMore: () -> Unit,
    onVersion: (Long, String) -> Unit,
    /** 重试（0.15av）。`null` = 现在不能重试，按钮灰着。 */
    onRetry: (() -> Unit)? = null,
    /** 翻译这一条（D306）。`null` = 这一条现在不能翻（那颗图标灰着）。 */
    onTranslate: (() -> Unit)? = null,
    /** 这一轮正在写的思考展开没有（0.15ak：和落库那条共用一份展开状态）。 */
    liveThinkingOpen: Boolean = false,
    onToggleLiveThinking: () -> Unit = {},
    /** 点开一条正在跑的调用（弹窗底部才有「取消这次调用」）。 */
    onOpenRunningCall: (RunningCall) -> Unit = {},
    /** 点开一条跑完了、还没落库的调用（D261）。 */
    onOpenDoneCall: (DoneCall) -> Unit = {},
    /** 第 N 轮（已经收口的）思考展开没有。 */
    finishedThinkingOpen: (Int) -> Boolean = { false },
    onToggleFinishedThinking: (Int) -> Unit = {},
    /**
     * 动作行画不画在这一条里（D262）。折行之后一轮有正文也有工具：
     * 正文那半行不画（动作行收在整个块的最后），整条消息只有正文时才在这里画。
     */
    showActions: Boolean = true,
    /** 点变更芯片 / 点 `+N`（D381）。`null` = 这一屏不接（比如导出预览）。 */
    onOpenChange: ((ChangeRow) -> Unit)? = null,
    onOpenAllChanges: ((List<ChangeRow>) -> Unit)? = null,
) {
    val context = LocalContext.current
    val stamp = stampOf(context, message.createdAt)
    val tint = if (selecting && isSelected) {
        Modifier
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f), RoundedCornerShape(12.dp))
            .padding(4.dp)
    } else {
        Modifier
    }

    Column(modifier = Modifier.fillMaxWidth().then(tint)) {
        // 头像 + 名字/时间占一行；**正文在它们下面整行铺开**，
        // 左边缘和头像左边缘同一条线（用户 2026-10-24："消息要在头像下方，这样美观"）。
        if (showHeader) AssistantHeader(createdAt = message.createdAt)
        // 空正文什么都不画（2026-11-06 用户："（空消息）"不该出现）。
        // 工具那一轮的正文本来就是空的——它只有思考与工具，那两样已经画在上面了。
        val lastPart = mdPart == null || mdPart.index == mdPart.total - 1
        if (mdPart != null) {
            MarkdownBlocksView(
                blocks = mdPart.blocks,
                modifier = Modifier
                    .fillMaxWidth()
                    // 段与段之间 LazyColumn 已经隔了 4dp；补 2dp 凑成块间那 6dp。
                    .padding(top = if (mdPart.index == 0) 6.dp else 2.dp)
                    .pointerInput(selecting, message.id) {
                        detectTapGestures(
                            onTap = { onTap() },
                            onLongPress = { onLongPress() },
                        )
                    },
            )
        } else if (message.content.isNotBlank()) {
            MarkdownBody(
                text = message.content,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .pointerInput(selecting, message.id) {
                        detectTapGestures(
                            onTap = { onTap() },
                            onLongPress = { onLongPress() },
                        )
                    },
            )
        }
        if (message.incomplete && lastPart) {
            Text(
                text = "未完成 · 这一轮被中断",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // 变更卡片（D372 / D383）：**回答结尾、动作行之前**。
        // 用户原话：「在助手消息的结尾加上文件变动」。没有变更就不画（不写"无文件变更"）。
        if (message.changes.isNotEmpty() && lastPart) {
            ChangeChips(
                changes = message.changes,
                onOpenAll = { onOpenAllChanges?.invoke(message.changes) },
                onOpenFile = { row -> onOpenChange?.invoke(row) },
            )
        }
        if (showActions && lastPart) {
            MessageActionRow(
                mine = false,
                // 用量（D442）：只在"正常请求结束的那条助手消息"上出现一行。
                // `turnEnd` 决定有没有这一行；`usage` 决定写数字还是 `unknown tokens`。
                // 数字是端点报的上下文大小，不是这条消息的字数。
                usage = message.usage,
                showUsage = message.turnEnd,
                onCopy = {
                    copyToClipboard(context, "消息", message.content)
                    onCopied()
                },
                onShare = onShare,
                onSelect = onLongPress,
                onMore = onMore,
                onRetry = onRetry,
                retryNote = "重试这一轮",
                onTranslate = onTranslate,
                translateNote = "翻译这条",
                // 朗读（D503）：读的是正文，思考与工具输出不念。
                // `content` 空（纯工具消息）就没有可读的东西，按钮灰着。
                onSpeak = if (message.content.isBlank()) {
                    null
                } else {
                    {
                        // 会话 id 就在消息 id 里（`<会话>:<seq>`，见 `MessageId::Display`）：
                        // 音频目录要 `sessions/<会话>/audio`，不必再往这一层传一个 sessionId。
                        ReadAloud.toggle(
                            context = context,
                            sessionId = message.id.substringBefore(':'),
                            messageId = message.id,
                            text = message.content,
                        )
                    }
                },
                speaking = ReadAloud.speakingId == message.id,
                preparing = ReadAloud.preparingId == message.id,
                versionControl = { VersionControl(message = message, onPick = onVersion) },
            )
        }
    }
}

/**
 * 「自动」标签（D546）：这一句是托管或定时任务替用户发的。
 *
 * 只用两个字的标签，不用图标：它要能**一眼读出来**，而图标得配读屏文案才说得清，
 * 那在这一行里放不下。颜色走 `tertiary`——不是主色（那会像一颗按钮）、
 * 也不是错误色（它不是错误）。
 */
@Composable
internal fun ProgrammaticTag() {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text = "自动",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

/**
 * 助手抬头：头像 + 名字 + 时间。
 *
 * 单独拎出来是因为它要画在**思考块和工具卡的上方**（2026-10-27 报），
 * 而那些卡片不在 `AssistantMessage` 里，而是在同一个单元的更上面。
 */
@Composable
internal fun AssistantHeader(createdAt: Long) {
    val context = LocalContext.current
    val stamp = stampOf(context, createdAt)
    Row(verticalAlignment = Alignment.Top) {
        InitialDisc(letter = "助", size = 32.dp, mine = false)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text = ASSISTANT_NAME,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            if (stamp != null) {
                Text(
                    text = stamp,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    maxLines = 1,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
    }
}

/**
 * 一条分界线（D452）。用户 2026-11-29：「现在清空上下文看不到标记」。
 *
 * 以前插完线只弹一句提示（`notice`），提示一散就再也看不出来这条会话被切过——
 * 库里有、界面上没有，正是铁律 ② 说的那种东西。
 *
 * 形状：一条细线 + 一行字 + 一个删线按钮。**不用卡片**：它不是一条内容，
 * 是两段之间的一道缝；做成卡会被当成一条消息读。
 */
@Composable
internal fun ContextDividerBanner(divider: ChatDivider, onRemove: (String) -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(1.dp).background(line))
            Text(
                text = "上下文分界线",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            Box(Modifier.weight(1f).height(1.dp).background(line))
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (divider.covered > 0) {
                    "上面 ${divider.covered} 条不进请求；消息还在库里"
                } else {
                    "从这里开始算新上下文"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .pointerInput(divider.id) {
                        detectTapGestures { onRemove(divider.id) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = ActionIcons.Close,
                    contentDescription = "删掉这条分界线",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
internal fun VersionControl(message: ChatMessage, onPick: (Long, String) -> Unit) {
    // 什么时候不画：**只有一版、而且这一版没被 AI 改过**。
    // 只管条数会漏掉"一版被工具改过"——那时候数字有颜色、点它能切原文/改后，
    // 藏起来等于把这个能力藏了（2026-10-26 报：改完只有一条消息，应该出现 1/1）。
    if (message.versionCount <= 1 && !message.versionEdited) return
    val active = message.versionActive.coerceAtLeast(1)
    // 列表里 `version_count` 可能是 0（那条字段滞后的老问题），但只要有 AI 标记就至少是 1 版；
    // 不兜这一下会显示成 `1/0`。
    val total = message.versionCount.coerceAtLeast(active)
    val numberColor = when {
        !message.versionEdited -> MaterialTheme.colorScheme.onSurface
        message.versionView == "edited" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VersionArrow(
            description = "上一版",
            rotate = 90f,
            enabled = active > 1,
            onClick = { onPick((active - 1).toLong(), "keep") },
        )
        Text(
            text = "$active/$total",
            style = MaterialTheme.typography.labelMedium,
            color = numberColor,
            modifier = Modifier
                .pointerInput(message.id, message.versionView, message.versionEdited) {
                    detectTapGestures(
                        onTap = {
                            if (message.versionEdited) {
                                onPick(
                                    active.toLong(),
                                    if (message.versionView == "edited") "raw" else "edited",
                                )
                            }
                        },
                    )
                }
                .padding(horizontal = 8.dp),
        )
        VersionArrow(
            description = "下一版",
            rotate = -90f,
            enabled = active < total,
            onClick = { onPick((active + 1).toLong(), "keep") },
        )
    }
}

@Composable
internal fun VersionArrow(description: String, rotate: Float, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .pointerInput(enabled) {
                detectTapGestures { if (enabled) onClick() }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = ActionIcons.ChevronDown,
            contentDescription = description,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                alpha = if (enabled) 1f else 0.3f,
            ),
            modifier = Modifier.size(16.dp).rotate(rotate),
        )
    }
}

/**
 * 消息下面那排动作（照用户给的截图）：复制 / 重新生成 / 编辑 / 更多。
 *
 * **重新生成与编辑现在是灰的**：`turn_run` 没接（没有可重发的一轮），`edit` 没桥出 FFI。
 * 灰着而不是藏起来，是因为这两个动作的位置会一直在；藏起来用户会以为这里没有编辑。
 * 长按灰按钮会浮一句"待接什么"，不让人猜。
 */
@Composable
internal fun MessageActionRow(
    mine: Boolean,
    /** 端点报回来的用量（D442）。`null` = 没拿到，写 `unknown tokens`。 */
    usage: UsageRow? = null,
    /** 这一条该不该有那一行（D442）：只有整轮最后那条才有。 */
    showUsage: Boolean = false,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onSelect: () -> Unit,
    onMore: () -> Unit,
    /**
     * 重试（0.15av）。`null` = 这一条现在不能重试，按钮灰着。
     *
     * 为什么放在这一排而不是只留在「⋯」里：重试是这一条消息上最常用的动作，
     * 收进菜单等于每次多两下。菜单里那一项留着——两个入口打开的是同一个动作。
     */
    onRetry: (() -> Unit)? = null,
    /** 读屏与长按提示念的那句。灰着的时候它就是"为什么灰"。 */
    retryNote: String = "重试",
    /**
     * 翻译（D306）。`null` = 这一条现在不能翻（会话还没落库、或者没有「翻译」角色）。
     *
     * 两个入口打开的是**同一个动作**：这一排第 4 颗图标，和「更多 → 翻译这条」。
     * 以前这里只有「更多」那一处是真的，图标那颗写死 `enabled = false`——
     * 一个灰一个通，用户会以为翻译根本没做（`compress.md` §6.5 B 记的就是这一条）。
     */
    onTranslate: (() -> Unit)? = null,
    /** 读屏与长按提示念的那句。灰着的时候它就是"为什么灰"。 */
    translateNote: String = "翻译",
    /**
     * 朗读（D503）。`null` = 这一条没有可读的正文（工具消息、空白回复），按钮灰着。
     *
     * 读的是**这条消息的正文**：思考与工具输出不是"他说的话"，念出来只会让用户
     * 在听到一半时不知道现在读到哪儿了。
     */
    onSpeak: (() -> Unit)? = null,
    /** 这一条正在读。按钮变成"停止"，且用的是同一颗图标——状态记在这一个位置上。 */
    speaking: Boolean = false,
    /** 这一条正在请求合成（还没开始响）。点下去要有一眼看得见的变化。 */
    preparing: Boolean = false,
    versionControl: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 一排四个动作（用户 2026-10-24 定的最终形状）：复制 / 刷新 / 文字转语音 / 翻译。
        // 刷新与翻译现在都是真的；TTS 还灰着，原因写在下面对它的注释里。
        IconActionButton(
            image = ActionIcons.Copy,
            description = "复制",
            onClick = onCopy,
            compact = true,
        )
        IconActionButton(
            image = ActionIcons.RotateCcw,
            description = if (onRetry != null) retryNote else "$retryNote（现在不可用）",
            onClick = { onRetry?.invoke() },
            compact = true,
            enabled = onRetry != null,
        )
        // 朗读（D503）：点一下读这一条的正文，再点一下停。
        // 状态只有一份（`ReadAloud`）：正在读哪一条，哪一条的这一颗就是"停止"。
        // 读完自动复位；切会话由上面那一层调 `ReadAloud.stop()`。
        IconActionButton(
            image = if (speaking) ActionIcons.Square else ActionIcons.Volume2,
            description = when {
                preparing -> "正在合成这段音频…"
                speaking -> "停止朗读"
                onSpeak == null -> "朗读这条（这条消息没有正文可读）"
                else -> "朗读这条"
            },
            onClick = { onSpeak?.invoke() },
            compact = true,
            enabled = onSpeak != null && !preparing,
        )
        IconActionButton(
            image = ActionIcons.Languages,
            description = if (onTranslate != null) translateNote else "$translateNote（现在不可用）",
            onClick = { onTranslate?.invoke() },
            compact = true,
            enabled = onTranslate != null,
        )
        IconActionButton(
            image = ActionIcons.Ellipsis,
            description = "更多",
            onClick = onMore,
            compact = true,
        )
        // 版本控件跟在这一排里、⋯ 的右边，中间空一个图标的宽度（用户 2026-10-24 定的位置）。
        Spacer(Modifier.width(36.dp))
        versionControl()
        // 用量（D442）：贴在这一排的最右边，与用户给的截图同位置。
        // 只在"正常请求结束的助手消息"上出现——用户消息、工具往返的中间消息都不带它。
        if (!mine && showUsage) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = usageLabel(usage),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                maxLines = 1,
            )
        }
    }
}

/**
 * 那一行用量怎么写（D442）。
 *
 * 三种情况，**不许混**：
 * - 端点回了 → `641642 tokens`（这是**上下文**大小，不是这条消息的字数）；
 * - 端点没回 → `unknown tokens`，**不拿预估值顶上**——那会让人以为端点回了；
 * - 没拿到 usage 但这一条不是最后那条（工具往返的中间消息）→ 什么都不写。
 *
 * 第三种与第二种在数据上都是 `null`，差别在调用点：中间那些消息根本不传 `usage`
 * （它们本来就不该有这一行）。所以这里只处理前两种。
 */
internal fun usageLabel(usage: UsageRow?): String =
    usage?.let { "${it.prompt} tokens" } ?: "unknown tokens"

/**
 * 思考块：**默认收起**，只显示"思考 · N 字"。展开看全文。
 *
 * 收起是刻意的：思考通常很长，默认铺开会把真正的回答挤到屏幕外。
 * 左边留出头像那一段缩进，让它看起来属于助手那一条，而不是一条独立卡片。
 */
@Composable
internal fun ThinkingBlock(message: ChatMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = ActionIcons.ChevronDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (expanded) {
                            "思考（点一下收起）"
                        } else {
                            "思考 · ${message.content.length} 字（点一下展开）"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
                if (expanded) {
                    MarkdownBody(
                        text = message.content,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
    }
}

/**
 * 工具块的一行（D243，用户 2026-11-04 定的形状）。
 *
 * 以前是"点一下就地展开"，一展开就把整段命令输出铺在聊天页里，一条回答能顶三屏。
 * 现在只留一行：图标 + 名字 + 结果摘要（`exit 0 · 202ms`）+ 右侧 `>`，
 * 点开在**半屏弹窗**里看细节。
 *
 * 摘要从结果 JSON 里取（`exit_code` / `duration_ms`）：拿不到就不编，
 * 只写"结果 N 条"。
 */
@Composable
internal fun ToolProcessRow(
    unit: ChatUnit,
    onOpen: (ToolCallArg) -> Unit,
    /** 按住时整块（含左侧节点列）一起亮：由 [ProcessNode] 建、这里只管挂上。 */
    press: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    val calls = unit.messages.flatMap { it.toolArgs }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        // **一次调用一行、一行一个弹窗**（D261）：点哪一行就只看那一次调用。
        // 以前点开的是整个单元，两条调用铺在同一个弹窗里，分不清自己点的是哪条。
        if (calls.isEmpty()) {
            ToolCallLine(name = "工具调用", summary = "", preview = "", press = press)
        } else {
            calls.forEachIndexed { index, call ->
                // 两次调用之间留一条线：挨着排的时候看着像一次调用写了两行（D261）。
                if (index > 0) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 2.dp),
                    )
                }
                val summary = remember(call.status, call.output) { toolSummaryOf(call) }
                val preview = remember(call.arguments) { toolArgumentPreview(call.arguments) }
                ToolCallLine(
                    name = call.name.takeIf { it.isNotBlank() }?.let { toolDisplayName(it) } ?: "工具调用",
                    summary = summary.text,
                    preview = preview,
                    icon = toolIcon(call.name),
                    failed = summary.failed,
                    note = call.note,
                    press = press,
                    onClick = { onOpen(call) },
                )
            }
        }
    }
}

/** 一行的摘要 + 它该不该标红。 */
internal data class ToolSummary(val text: String, val failed: Boolean)

/**
 * 一行的摘要：从结果 JSON 里取 `exit_code` / `duration_ms`，拿不到就写"结果 N 字"。
 *
 * `failed` 的判据是**退出码非 0**（用户 2026-11-06："状态码非 0，这个块的 exit 连着数字都显示红色，
 * 这样比较直观能看出来哪个是正常退出"）。注意它跟 `status` 不是一回事——shell 跑完就是 `ok`，
 * 退出码 1 只是命令自己这么退的；那一行照样该红，因为用户要一眼分出正常/不正常。
 */
// 正则提到文件级（D624）：以前每次摘要都新建四条，滚动时一行工具卡就要重来一遍。
private val RE_EXIT_CODE = Regex("\"exit_code\"\\s*:\\s*(-?\\d+)")
private val RE_DURATION_MS = Regex("\"duration_ms\"\\s*:\\s*(\\d+)")
private val RE_IN_CONTEXT = Regex("\"in_context\"\\s*:\\s*(\\d+)")
private val RE_LIMIT = Regex("\"limit\"\\s*:\\s*(\\d+)")
private val RE_EXIT_SUMMARY = Regex("exit (-?\\d+)")

internal fun toolSummaryOf(call: ToolCallArg): ToolSummary {
    if (call.status == "pending") return ToolSummary("还没结果", false)
    if (call.status == "killed") return ToolSummary("没跑", true)
    val text = call.output.trim()
    if (text.isEmpty()) return ToolSummary("（空）", false)
    val exit = RE_EXIT_CODE.find(text)?.groupValues?.get(1)
    val millis = RE_DURATION_MS.find(text)?.groupValues?.get(1)
    val failed = call.status == "error" || (exit != null && exit != "0")
    if (exit != null && millis != null) return ToolSummary("exit $exit · ${millis}ms", failed)
    if (exit != null) return ToolSummary("exit $exit", failed)
    // 查看媒体：它没有退出码，写"N 字"等于什么都没说（2026-11-06 用户提的）。
    val at = RE_IN_CONTEXT.find(text)?.groupValues?.get(1)
    val limit = RE_LIMIT.find(text)?.groupValues?.get(1)
    if (at != null && limit != null) return ToolSummary("第 $at/$limit 张", false)
    return ToolSummary("${text.length} 字", failed)
}

/** 工具行的图标：图像类的不该挂一把扳手（图标是扫读锚点，不是装饰）。 */
internal fun toolIcon(name: String): androidx.compose.ui.graphics.vector.ImageVector =
    // 工具卡上的图标：媒体类是"看图"那一个，其余是扳手。旧历史里还留着 `View-Image`
    // 这个名字（D524 之后叫 `View-Media`，旧调用不迁移），两个都认。
    if (name == "View-Media" || name == "View-Image") ActionIcons.Image else ActionIcons.Wrench

/** 过程块里的一行：扳手 + 名字 + 结果摘要 + chevron，下面一行参数预览。 */
@Composable
internal fun ToolCallLine(
    name: String,
    summary: String,
    preview: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector = ActionIcons.Wrench,
    failed: Boolean = false,
    /** 这一块在做什么（D577）。空串 = 没写过，那一行不占位。 */
    note: String = "",
    press: MutableInteractionSource = remember { MutableInteractionSource() },
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = press, indication = null, onClick = onClick)
                } else {
                    Modifier
                },
            ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            // 有描述时**描述当标题**（D577）：用户要看的是"这次在做什么"，
            // 而不是"它调的是哪个工具"——后者是同一件事的机器说法。
            // 没有描述就退回工具名，界面不能因为没描述就空一行。
            Text(
                text = note.ifEmpty { name },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            if (summary.isNotEmpty()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Icon(
                imageVector = ActionIcons.ChevronRight,
                contentDescription = "查看工具调用详情",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp).size(16.dp),
            )
        }
        // 有描述时把工具名与参数预览一起压到第二行：描述已经说清"做什么"，
        // 工具名只是"用哪个工具做的"，属于次要信息。
        if (note.isNotEmpty() && preview.isNotEmpty()) {
            Text(
                text = "$name · $preview",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, top = 2.dp),
            )
        } else if (preview.isNotEmpty()) {
            Text(
                text = preview,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, top = 2.dp),
            )
        }
    }
}

/**
 * 工具名在界面上写什么。
 *
 * 工具名是给端点看的（OpenAI / Anthropic / Gemini 的函数名规则），界面上不该让人读
 * `WorkSpace-EnvirShell`——用户 2026-11-04 给的参考图里那一行写的是「运行命令」。
 * 认不出的名字原样显示：编一个中文名比显示原名更糟。
 */

/** 参数里的"那一眼能认出来"的一句：`command` 优先，其次第一个字符串字段。 */
internal fun toolArgumentPreview(arguments: String): String {
    val json = runCatching { org.json.JSONObject(arguments) }.getOrNull() ?: return arguments.take(80)
    json.optString("command", "").takeIf { it.isNotBlank() }?.let { return it }
    json.optString("path", "").takeIf { it.isNotBlank() }?.let { return it }
    json.optString("query", "").takeIf { it.isNotBlank() }?.let { return it }
    return json.keys().asSequence().firstOrNull()?.let { json.optString(it, "") }.orEmpty()
}

/**
 * 思考块的一行（D243）：标题 + 竖标，**在聊天页里**展开。
 *
 * 为什么思考不弹窗、工具弹窗：思考是"这条回答怎么想出来的"，属于正文的一部分，
 * 就地展开读起来是连着的；工具输出是"外部世界返回的一坨"，弹窗看更干净。
 */
@Composable
internal fun ThinkingProcessRow(
    message: ChatMessage,
    expanded: Boolean,
    onToggle: () -> Unit,
    press: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    // 思考单独成单元时 `content` 就是思考；跟着正文一起进来时它在 `reasoning` 里。
    // 以前一律读 `content`，于是"深度思考 · N 字"数的是正文——两类消息混在一张卡里时看不出来。
    val body = message.reasoning?.takeIf { it.isNotBlank() } ?: message.content
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(interactionSource = press, indication = null, onClick = onToggle)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = ActionIcons.Gauge,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "深度思考 · ${body.length} 字",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            Icon(
                imageVector = if (expanded) ActionIcons.ChevronUp else ActionIcons.ChevronDown,
                contentDescription = if (expanded) "收起思考" else "展开思考",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            MarkdownBody(
                text = body,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, bottom = 6.dp),
            )
        }
    }
}

/** 断块（P4.1 / D67）：声明行由 core 给，UI 不自己拼。 */
@Composable
internal fun BrokenCard(declaration: String, reason: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = declaration,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = reason,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 一条消息的思考块（D162）。折叠起来只占一行，点开看全文。
 *
 * 为什么不做成"气泡旁边的小字"：思考经常几百字，铺开之后正文就被挤到屏外，
 * 而那才是他要读的东西。
 */
@Composable
internal fun ReasoningCard(text: String) {
    var expanded by remember(text) { mutableStateOf(false) }
    ReasoningShell(text = text, expanded = expanded, writing = false) { expanded = !expanded }
}

@Composable
internal fun ReasoningShell(
    text: String,
    expanded: Boolean,
    /** 还在写：标题里说清楚，别让人以为这就是全部思考。 */
    writing: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = ActionIcons.ChevronDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = when {
                        expanded -> "思考（点一下收起）"
                        writing -> "思考 · ${text.length} 字（还在写）"
                        else -> "思考 · ${text.length} 字"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            if (expanded) {
                MarkdownBody(
                    text = text,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/** 跑了多久。毫秒级只在这一行的头一秒出现，之后按秒走——一直跳小数看着像在闪。 */
internal fun elapsedLabel(ms: Int): String = when {
    ms < 1_000 -> "${ms} 毫秒"
    ms < 60_000 -> "${ms / 1_000} 秒"
    else -> "${ms / 60_000} 分 ${(ms % 60_000) / 1_000} 秒"
}

/**
 * 过程块里的一项：左边一个**圆点节点**加一段连接线，右边是内容。
 *
 * 换掉了原来那条贯穿整块、从头画到尾的竖线（用户 2026-11-04：「大块左边的竖线就没必要画了，
 * 你画的有点丑，没有它这种节点」）。现在的样子是照他给的截图：每项前面一个点，
 * 点与点之间一段线，最后一项下面不拖尾巴。
 *
 * 线用 `drawBehind` 画而不是摆 `Box`：一项的高度可能是两行（标题 + 命令预览），
 * 也可能展开成几十行（思考），用布局去拼"从顶到点、从点到尾"两段要量高度，画反而简单。
 */
@Composable
internal fun ProcessNode(
    index: Int,
    last: Boolean,
    content: @Composable (MutableInteractionSource) -> Unit,
) {
    val line = MaterialTheme.colorScheme.outlineVariant
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(
                if (pressed) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f) else Color.Transparent,
                RoundedCornerShape(8.dp),
            ),
    ) {
        Box(
            modifier = Modifier
                .width(18.dp)
                .fillMaxHeight()
                .drawBehind {
                    val x = size.width / 2f
                    // 点对着**标题那一行**的中间，不是整项的正中：展开的思考有几十行，
                    // 点落在正中间会跑到正文里去。
                    val y = 14.dp.toPx()
                    val stroke = 1.dp.toPx()
                    if (index > 0) {
                        drawLine(line, Offset(x, 0f), Offset(x, y), stroke)
                    }
                    if (!last) {
                        drawLine(line, Offset(x, y), Offset(x, size.height), stroke)
                    }
                    drawCircle(line, radius = 2.5.dp.toPx(), center = Offset(x, y))
                },
        )
        Box(modifier = Modifier.weight(1f)) { content(press) }
    }
}

/**
 * 这一轮正在长的过程块：思考 + 正在跑的工具调用，**一个块**（0.15ak）。
 *
 * 形状照用户 2026-11-04 给的截图：一块圆角卡，里面每项前面一个圆点节点，
 * 思考一项、每条工具调用一项。工具那一行点开是半屏弹窗，弹窗底部才有「取消这次调用」——
 * 挂在聊天页里一行「关闭」不是他要的样子。
 *
 * 为什么它属于"正在生成"这一块：这些调用还没落库（D229），收尾后整块被库里那份替掉。
 */
@Composable
internal fun LiveProcessCard(
    reasoning: String,
    calls: List<RunningCall>,
    thinkingOpen: Boolean,
    onToggleThinking: () -> Unit,
    onOpenCall: (RunningCall) -> Unit,
    /** 这一轮已经跑完的调用（D251）：跑完就消失的话，屏幕上只剩"模型在思考"。 */
    done: List<DoneCall> = emptyList(),
    /** 点开一条跑完了、还没落库的调用（D261）。 */
    onOpenDone: (DoneCall) -> Unit = {},
    /** 这一块是**当前这一轮**还是已经收口的那几轮（决定思考那行写不写"还在写"）。 */
    live: Boolean = true,
) {
    if (reasoning.isBlank() && calls.isEmpty() && done.isEmpty()) return
    val total = (if (reasoning.isNotBlank()) 1 else 0) + done.size + calls.size
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            var index = 0
            // 正在写的这一轮：**上一轮跑完的工具在上、这一轮的思考在下**（D588）。
            // 以前思考永远排最前，于是「还在写」的思考卡挂在上一轮的工具块上面，
            // 看着像这一轮还没调工具就先想了——实际是上一轮的工具刚收尾、这一轮刚开口。
            if (live) {
                done.forEach { call ->
                    ProcessNode(index = index, last = index == total - 1) { press ->
                        DoneCallRow(call = call, onOpen = { onOpenDone(call) }, press = press)
                    }
                    index += 1
                }
            }
            if (reasoning.isNotBlank()) {
                ProcessNode(index = index, last = index == total - 1) { press ->
                    LiveThinkingRow(
                        text = reasoning,
                        expanded = thinkingOpen,
                        onToggle = onToggleThinking,
                        live = live,
                        press = press,
                    )
                }
                index += 1
            }
            if (!live) {
                done.forEach { call ->
                    ProcessNode(index = index, last = index == total - 1) { press ->
                        DoneCallRow(call = call, onOpen = { onOpenDone(call) }, press = press)
                    }
                    index += 1
                }
            }
            calls.forEach { call ->
                ProcessNode(index = index, last = index == total - 1) { press ->
                    RunningCallRow(call = call, onOpen = { onOpenCall(call) }, press = press)
                }
                index += 1
            }
        }
    }
}

/** 正在写的思考：一行标题 + 展开（和落库那条同一个形状，只是标题写「还在写」）。 */
@Composable
internal fun LiveThinkingRow(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    /** `false` = 这一轮已经收口，标题不写"还在写"。 */
    live: Boolean = true,
    press: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(interactionSource = press, indication = null, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = ActionIcons.Gauge,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = if (live) {
                    "深度思考 · ${text.length} 字（还在写）"
                } else {
                    "深度思考 · ${text.length} 字"
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            Icon(
                imageVector = if (expanded) ActionIcons.ChevronUp else ActionIcons.ChevronDown,
                contentDescription = if (expanded) "收起思考" else "展开思考",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            MarkdownBody(
                text = text,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, bottom = 8.dp),
            )
        } else if (live) {
            // 正在写的思考（D591）：定高 3 行、内部可滚、无滚动条。
            // 默认跟到最新；用户往上翻看时不再把他拽回底部，翻回最底才恢复跟随。
            val scroll = rememberScrollState()
            var atBottom by remember { mutableStateOf(true) }
            LaunchedEffect(scroll) {
                snapshotFlow {
                    Triple(scroll.isScrollInProgress, scroll.value, scroll.maxValue)
                }.collect { (active, value, max) ->
                    atBottom = !active && value >= max - 2
                }
            }
            LaunchedEffect(scroll) {
                snapshotFlow { scroll.maxValue }.collect { max ->
                    if (atBottom && max > 0 && !scroll.isScrollInProgress) scroll.scrollTo(max)
                }
            }
            Box(
                modifier = Modifier
                    .padding(start = 24.dp, bottom = 8.dp)
                    .heightIn(max = 54.dp)
                    .verticalScroll(scroll),
            ) {
                Text(
                    text = text.trimEnd(),
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                )
            }
        }
    }
}

/**
 * 这一轮**已经跑完**的一条调用（D251）：扳手 + 名字 + 摘要（`exit 0 · 121ms`）。
 *
 * 不可点：它的详情要等整轮收尾落库之后才有（那一条会带完整的参数与输出）。
 * 这一行只回答"刚才那一串到底跑了什么"。
 */
@Composable
internal fun DoneCallRow(
    call: DoneCall,
    onOpen: () -> Unit,
    press: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    val preview = remember(call.arguments) { toolArgumentPreview(call.arguments) }
    val name = toolDisplayName(call.name)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = press, indication = null, onClick = onOpen)
            .padding(vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = toolIcon(call.name),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = call.note.ifEmpty { name },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            if (call.summary.isNotEmpty()) {
                // 跑完还没落库的这一行：摘要里的退出码非 0 也标红（与库里那份同一套判据）。
                val exit = RE_EXIT_SUMMARY.find(call.summary)?.groupValues?.get(1)
                val failed = !call.ok || (exit != null && exit != "0")
                Text(
                    text = call.summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Icon(
                imageVector = ActionIcons.ChevronRight,
                contentDescription = "查看工具调用详情",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp).size(16.dp),
            )
        }
        val sub = if (call.note.isNotEmpty() && preview.isNotEmpty()) {
            "$name · $preview"
        } else {
            preview
        }
        if (sub.isNotEmpty()) {
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, top = 2.dp),
            )
        }
    }
}

/**
 * 正在跑的一条调用：一行 + 命令预览，点开是弹窗。
 *
 * 形状照落库后的 `ToolProcessRow`（同一个扳手、同一个 chevron、同样一行 mono 预览）——
 * 收尾换成库里那份时不跳。秒数在涨，那是"它真的在跑"的唯一证据。
 */
@Composable
internal fun RunningCallRow(
    call: RunningCall,
    onOpen: () -> Unit,
    press: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    val preview = toolArgumentPreview(call.arguments)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = press, indication = null, onClick = onOpen)
            .padding(vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = ActionIcons.Wrench,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = call.note.ifEmpty { toolDisplayName(call.name) },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            Text(
                text = if (call.cancelled) "正在关闭" else elapsedLabel(call.elapsedMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = ActionIcons.ChevronRight,
                contentDescription = "查看这次调用",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp).size(16.dp),
            )
        }
        val sub = if (call.note.isNotEmpty() && preview.isNotEmpty()) {
            "${toolDisplayName(call.name)} · $preview"
        } else {
            preview
        }
        if (sub.isNotEmpty()) {
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, top = 2.dp),
            )
        }
    }
}

/**
 * 列表顶上那一行：这条会话压过（D324）。
 *
 * 它只回答一个问题——"模型现在还看得见上面那些吗"。所以只写两个数：移走几条、摘要多少字。
 * 摘要正文与还原都在点开之后那一层：铺在聊天里，会把一句答案变成三屏。
 */
@Composable
internal fun CompactedBanner(
    covered: Int,
    summaryChars: Int,
    onOpen: () -> Unit,
    /** 删掉这条线 = 还原（D324/D445）。左边那个圆圈叉号就是它。 */
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左边那个圆圈叉号（用户 2026-11-26）：「清空上下文」这个标记的删除键。
            // 单独一个热区，点它删线；点其余部分才是展开摘要。
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = ActionIcons.Close,
                    contentDescription = "删除这条分界线",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = "清除上下文",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(start = 10.dp),
            )
            Text(
                text = "$covered 条 · $summaryChars 字",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}



/** 报错块的标题（D648）：按 `code` 填，认不出的一律「错误信息」。 */
internal fun errorTitleOf(code: String, text: String): String = when {
    text.isBlank() -> "未知错误，无报错信息"
    code == "network" -> "网络错误"
    code == "auth" -> "鉴权失败"
    code == "http_429" -> "HTTP 429 · 服务过载"
    code.startsWith("http_5") -> "HTTP ${code.removePrefix("http_")} · 服务端错误"
    code.startsWith("http_") -> "HTTP ${code.removePrefix("http_")}"
    else -> "错误信息"
}

/**
 * 报错块（D648）：挂在助手消息末尾，不进上下文。
 *
 * 只有「已读」一个动作——点掉就从库里删了这条块，重进页面不再出现。
 */
@Composable
internal fun ErrorBlockRow(
    error: ChatErrorBlock,
    onDismiss: () -> Unit,
) {
    var open by remember(error.id) { mutableStateOf(false) }
    val title = errorTitleOf(error.code, error.text)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(20.dp)
                        .background(MaterialTheme.colorScheme.error, CircleShape),
                ) {
                    Text(
                        text = "!",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.errorContainer,
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                Text(
                    text = "已读",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.75f),
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
            if (error.text.isNotBlank()) {
                Text(
                    text = error.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                    maxLines = if (open) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 28.dp, end = 8.dp, top = 4.dp),
                )
                if (error.text.length > 60) {
                    Text(
                        text = if (open) "收起" else "详情",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.7f),
                        modifier = Modifier
                            .padding(start = 28.dp, top = 6.dp)
                            .clickable { open = !open },
                    )
                }
            }
        }
    }
}
