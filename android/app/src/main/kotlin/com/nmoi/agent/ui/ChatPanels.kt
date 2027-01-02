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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
 * 聊天页的面板与对话框（D605，GitHub issue #3 的最后一步的第四刀）。
 *
 * 从 ChatScreen.kt 搬出来的最后一组：各种底部面板（工具 / 工作区 / 上下文图片 / ＋ /
 * 压缩 / 压缩记录 / 思考速度 / 分享）、对话框（编辑版本 / 停止 / 重试失败 / 删除确认 /
 * 工具详情）、顶栏与选择条、位置滑键、`ToolCallBlock`、`ModelBar` 等。
 * 被 ChatScreen 或跨文件引用的改 `internal`（`DialogChip` / `AddRow` 与别处同名，
 * 保持私有）；行为一个字没改。
 */
/**
 * 分享选项：**上排两个开关、下排两个动作**（用户 2026-10-24 定的形状）。
 *
 * - 上排：思考调用（把这条消息所属单元里的思考 / 工具往返一并带上）、详细信息（带上 id / seq / token 这类元数据）。
 * - 下排：MD（走系统分享）、图片（`ShareCard` 渲染成一张长图再分享出去）。
 *
 * 从前图片那颗是灰的（注释写着"渲染成图片那一层还没做"），而 `ShareCard.render`
 * 早就写好了、`shareAsImage` 也接上了——只是这一句注释没跟着改（D546）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareOptionsSheet(
    count: Int,
    includeThinkingTools: Boolean,
    includeDetails: Boolean,
    onToggleThinkingTools: () -> Unit,
    onToggleDetails: () -> Unit,
    onMarkdown: () -> Unit,
    onImage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Text(
                text = if (count == 0) "分享" else "分享 $count 条消息",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "先选要带上的内容，再决定导成什么。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            // 上排：两个开关。选中的按钮用 tonal 底色 + 勾，别只靠颜色差别。
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SheetToggle(
                    label = "思考调用",
                    checked = includeThinkingTools,
                    onClick = onToggleThinkingTools,
                    modifier = Modifier.weight(1f),
                )
                SheetToggle(
                    label = "详细信息",
                    checked = includeDetails,
                    onClick = onToggleDetails,
                    modifier = Modifier.weight(1f),
                )
            }

            // 下排：两个动作。
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilledTonalButton(
                    onClick = onMarkdown,
                    enabled = count > 0,
                    modifier = Modifier.weight(1f),
                ) { Text("MD") }
                FilledTonalButton(
                    onClick = onImage,
                    enabled = count > 0,
                    modifier = Modifier.weight(1f),
                ) { Text("图片") }
            }
        }
    }
}

/** 分享面板里的开关：勾选态用图标 + 底色两个信号，色盲也分得出来。 */
@Composable
internal fun SheetToggle(
    label: String,
    checked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (checked) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (checked) ActionIcons.Check else ActionIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

/**
 * 选择模式的顶栏：取消 + 已选条数 + 更多 + 删除。
 *
 * 为什么"带走"那一族收进「更多」（D552）：原来这里是三颗图标（复制 / 分享 / 删除），
 * 加上"复制到新会话"就是四颗排一排——四颗并排等于每颗都看不清是干什么的。
 * 现在右边只剩两颗：一颗装着一族的「更多」，一颗是破坏性的删除（破坏性动作要一眼看见）。
 *
 * 删除从前是灰的（注释写着"`delete` 的 FFI 还没有"）——而那个动词 D152 就落地了，
 * 只是单条删除走的是「更多 → 删除」那条路，多选这条路一直没接（D546）。
 */
@Composable
internal fun SelectionTopBar(
    count: Int,
    onCancel: () -> Unit,
    onMore: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconActionButton(
            image = ActionIcons.Close,
            description = "取消选择",
            onClick = onCancel,
        )
        Text(
            text = if (count == 0) "选择消息" else "已选 $count 条",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            maxLines = 1,
        )
        IconActionButton(
            image = ActionIcons.Ellipsis,
            description = "复制、复制到新会话、分享",
            onClick = onMore,
            enabled = count > 0,
        )
        IconActionButton(
            image = ActionIcons.Trash2,
            description = "删除选中的消息",
            onClick = onDelete,
            enabled = count > 0,
        )
    }
}

/**
 * 顶栏：抽屉 + 标题 + 新建。
 *
 * 标题只给一行、可省略：会话名长了之后换行会把顶栏撑高，滚动时看着像页面在跳。
 * 右上角是"新建"而不是"更多"——这是每次都要用的动作，藏进菜单等于每次多点一层。
 */
@Composable
internal fun ChatTopBar(title: String, onOpenDrawer: () -> Unit, onNewChat: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MenuButton(onClick = onOpenDrawer)
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconActionButton(
            image = ActionIcons.Plus,
            description = "新建会话",
            onClick = onNewChat,
        )
    }
}

/** 还没落库的空会话：说明"接下来会发生什么"，不摆一个假的欢迎卡。 */
@Composable
internal fun BlankConversationHint() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "还没有消息",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "写第一句存下去，会话就在那一刻建立。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, start = 24.dp, end = 24.dp),
            )
        }
    }
}

/** 这一页是从哪一头读的（D365）。 */
internal sealed interface PageAnchor {
    /** 最新一页（首屏默认）。 */
    data object Tail : PageAnchor

    /** 从头一页：位置键的"真正最上方"。 */
    data object Head : PageAnchor

    /** 从某个 seq 之后的一页（迷你地图点某一条时用）。 */
    data class After(val seq: Long) : PageAnchor
}

/** 位置键自己弹出时停多久（D362）。 */
internal const val RAIL_HOLD_MS = 1_000L

/** 按了键之后停多久（D363）：连点的时候它得一直在。 */
internal const val RAIL_KEY_HOLD_MS = 1_500L

/**
 * 右侧那排位置键（D362 / D363）。
 *
 * 用户 2026-11-21：「不如后面弄成侧边的位置移动键吧」。从上到下四个：
 * 最上方 / 上一条消息（或这一条的开头）/ 下一条消息（最后一条时到结尾）/ 最下方。
 *
 * **按消息跳，不按行走**（D363）：一轮助手的回答会被拆成过程卡、正文、又一张思考卡……
 * 按行走的话同一条消息会有好几个停留点（用户截图里是三个），而且只有第一个在头像上方。
 * `starts` 是每条消息的行起点，由消息区算好递上来（`messageStarts`）。
 *
 * 「当前位置」= 视口顶落在哪条消息里：`starts` 里最后一个 ≤ 它的那个。
 * 它的开头正好贴住视口顶（`firstVisibleItemScrollOffset == 0`）时，第二个键去的是**前一条**；
 * 否则去的是**这一条**的开头。
 *
 * 第三、四个键在最后一条时改成"到结尾"，参考点也跟着换成**下边缘**：按上边缘算会指到一个
 * 不存在的位置，屏幕上就是一片空白（用户原话：「就会切换到一个不存在的位置，然后显示空白」）。
 */
@Composable
internal fun JumpRail(
    listState: androidx.compose.foundation.lazy.LazyListState,
    starts: List<Int>,
    visible: Boolean,
    onHold: () -> Unit,
    /** 上面还有更早的时候，换到"从头一页"（D365）：一次查询就到头。 */
    onHead: () -> Unit = {},
    /** 换回最新一页（D365）。 */
    onTail: () -> Unit = {},
    /**
     * 打开迷你地图（整条会话压成几十行）。
     *
     * 为什么挂在位置键上：这一排本来就是"在长会话里找位置"的东西，
     * 而位置键一次只能走一条。`null` = 这一屏不给（预览/测试）。
     */
    onMiniMap: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()

    fun jumpTo(row: Int) {
        scope.launch { listState.animateScrollToItem(row) }
    }

    /** 当前位置落在第几条消息上（`-1` = 还停在它上面，比如顶上那几行提示）。 */
    fun anchorAt(): Int = RailJump.rowOf(listState.firstVisibleItemIndex, starts)

    /** 到底 = 最后一条消息的结尾（下边缘作参考）。已经在底就什么都不做。 */
    fun jumpToEnd() {
        if (!listState.canScrollForward) return
        val last = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
        scope.launch { listState.animateScrollToItem(last, RAIL_BOTTOM_OFFSET_PX) }
    }

    AnimatedVisibility(
        visible = visible,
        // 从侧面弹出、往右划走：位移看得见，结果不产生（它不改任何数据）。
        enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
        exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
        modifier = modifier,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onMiniMap != null) {
                RailKey(double = false, up = true, name = "整条会话（迷你地图）", enabled = visible, map = true) {
                    onHold()
                    NLog.i("Perf", "位置键 迷你地图（当前第 ${anchorAt()} 条）")
                    onMiniMap()
                }
            }
            RailKey(double = true, up = true, name = "滑到最上方", enabled = visible) {
                onHold()
                NLog.i("Perf", "位置键 最上方（当前第 ${anchorAt()} 条）")
                // 这一页上面还有更早的：换页（一次查询），换完会滚到最上面。
                onHead()
                jumpTo(0)
            }
            RailKey(double = false, up = true, name = "滑到上一条消息", enabled = visible) {
                onHold()
                val target = RailJump.up(
                    topIndex = listState.firstVisibleItemIndex,
                    topOffset = listState.firstVisibleItemScrollOffset,
                    starts = starts,
                )
                NLog.i(
                    "Perf",
                    "位置键 上一条 → 行 ${target ?: "不动"}（当前第 ${anchorAt()} 条，" +
                        "行 ${listState.firstVisibleItemIndex}，偏移 ${listState.firstVisibleItemScrollOffset}）",
                )
                if (target != null) jumpTo(target)
            }
            RailKey(double = false, up = false, name = "滑到下一条消息", enabled = visible) {
                onHold()
                val target = RailJump.down(
                    topIndex = listState.firstVisibleItemIndex,
                    starts = starts,
                    canScrollForward = listState.canScrollForward,
                )
                NLog.i(
                    "Perf",
                    "位置键 下一条 → " + when (target) {
                        null -> "不动（共 ${starts.size} 条，已在最后一条的结尾）"
                        RailJump.END -> "到底（共 ${starts.size} 条，已是最后一条）"
                        else -> "行 $target（当前第 ${anchorAt()} 条）"
                    },
                )
                when (target) {
                    null -> Unit
                    // 已经是最新那一条：到底 = 这一条的结尾（下边缘作参考）。
                    RailJump.END -> jumpToEnd()
                    else -> jumpTo(target)
                }
            }
            RailKey(double = true, up = false, name = "滑到最下方", enabled = visible) {
                onHold()
                NLog.i("Perf", "位置键 最下方（共 ${starts.size} 条）")
                // 这一页下面还有更新的：换回最新一页，再滚到底。
                onTail()
                jumpToEnd()
            }
        }
    }
}

/**
 * 一颗位置键：视觉 36、热区 44（看得见的大小与点得到的大小不是一件事）。
 *
 * `map = true` 是第三种形态（迷你地图）：画一条竖线加三个点，不画箭头——
 * 它不做"上一条 / 下一条"那种位移，它打开的是整条会话的目录。
 */
@Composable
internal fun RailKey(
    double: Boolean,
    up: Boolean,
    name: String,
    enabled: Boolean,
    map: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.68f),
            tonalElevation = 1.dp,
            shadowElevation = 1.dp,
            modifier = Modifier.size(36.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(enabled = enabled, onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                if (map) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        listOf(6.dp, 9.dp, 6.dp).forEach { width ->
                            Box(
                                modifier = Modifier
                                    .size(width = width, height = 2.dp)
                                    .background(tint, RoundedCornerShape(999.dp)),
                            )
                        }
                    }
                } else {
                    val icon = if (up) ActionIcons.ChevronUp else ActionIcons.ChevronDown
                    if (double) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy((-6).dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = name,
                                tint = tint,
                                modifier = Modifier.size(15.dp),
                            )
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    } else {
                        Icon(
                            imageVector = icon,
                            contentDescription = name,
                            tint = tint,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 刚发出去、还没从库里读回来的那一句。
 *
 * 它**不是**一条"看不见的存了的数据"（铁律 ② 管的是库里）：这一条只活在内存里，
 * 屏幕上看得见，`turn_run` 收尾后就用库里那份替换掉它。
 */
internal data class PendingSend(
    /** 它属于哪个会话：切到别的会话时这一条不该跟过去。 */
    val session: String,
    val text: String,
    val at: Long,
    /** 随这一条一起发出去的图（还没从库里读回来，所以只能给数量）。 */
    val imageCount: Int = 0,
    /** 随这一条一起发出去的文件（同上，只给数量）。 */
    val fileCount: Int = 0,
)

/** 一轮最多带几张图（多选之后按总数算，不是按"这一次挑了几张"）。 */
internal const val MAX_PENDING_IMAGES = 4
/**
 * 时间戳。
 *
 * 两个坑都在这一行里：
 * - **库里存的是毫秒**（`SystemTime::as_millis`，见 `crates/storage`）。上一版按秒解，
 *   界面上出现 `+58782-03-11`——年份 5 万多，是"毫秒当秒用"的典型症状。
 * - **12/24 小时制要跟系统走**：用户在系统设置里选的，不该被我们写死成 24 小时。
 */
internal var cachedStampPattern: String? = null
internal var cachedStampFormat: DateTimeFormatter? = null

internal fun stampFormatFor(context: Context): DateTimeFormatter {
    val pattern = if (DateFormat.is24HourFormat(context)) {
        "yyyy-MM-dd HH:mm:ss"
    } else {
        "yyyy-MM-dd hh:mm:ss a"
    }
    cachedStampFormat?.let { if (cachedStampPattern == pattern) return it }
    // 缓存一份：每条消息都新建 Formatter 在长会话里是纯浪费。
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .also {
            cachedStampPattern = pattern
            cachedStampFormat = it
        }
}

/**
 * 0 表示库里没给，宁可不显示也不写一个假时间。
 *
 * `internal` 而不是 private：迷你地图那一屏也要用它。两处各写一份时间格式，
 * 迟早会出现"聊天页 14:05、迷你地图 2:05 PM"。
 */
internal fun stampOf(context: Context, epochMillis: Long): String? =
    if (epochMillis <= 0L) null else stampFormatFor(context).format(Instant.ofEpochMilli(epochMillis))

/**
 * 编辑某一版的正文。
 *
 * **改的是"现在显示的那一组"**（D148）：显示着原文就改原文，显示着 AI 改后那份就改它——
 * 两份各存各的，互不覆盖。改完还是显示他改的那份，**颜色不变**（颜色只表示"被 AI 改过"）。
 * 预填的正文由调用方给（库里现读的 `shown`），不是列表快照里的 `content`。
 *
 * 用自绘的居中卡片，不用系统 `AlertDialog`：这里要放进原生 `EditText`（中文输入法那套），
 * 而系统对话框的尺寸与输入法联动在深浅两套主题下都不好对齐。
 */
@Composable
internal fun EditVersionDialog(initial: String, onCancel: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    OverlayWindow(onDismiss = onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "编辑这一版",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "改的是现在显示的那一组（原文 / AI 改后各存一份，互不覆盖）；颜色不变。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                ) {
                    NativeEditText(
                        value = { text },
                        onValueChange = { text = it },
                        hint = "编辑后的正文",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialogAction(label = "取消", primary = false, onClick = onCancel)
                    Spacer(Modifier.width(8.dp))
                    DialogAction(label = "保存", primary = true, onClick = { onSave(text) })
                }
            }
        }
    }
}

@Composable
internal fun DialogAction(
    label: String,
    primary: Boolean,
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
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/**
 * 重试失败之后要用户拍板的那一份东西（D228）。
 *
 * 存的是**内存里这一轮收到的正文**：它还没落过库，所以这不是"点开那一刻的副本"，
 * 而是唯一的一份。用户选「保留这一版」时才把它写进库里。
 */
/** 重试一条旧消息、而设置是「删掉后面的」时的那一问（D284）。 */
internal data class RegenAsk(
    val sessionId: String,
    val upTo: String,
    val target: String?,
    /** 这条之后还有几条消息会一起没掉。 */
    val later: Int,
)

internal data class RegenFailure(
    val messageId: String,
    val text: String,
    val reasoning: String,
    val reason: String,
    val sessionId: String,
)

/** 失败三选一里选中的那一项。 */
internal enum class KeepMode { Previous, This, Both }

/**
 * 手动停止之后要问的那一份东西。
 *
 * 和 [RegenFailure] 的区别：这一版**已经落库了**（core 在停止时照样收尾落版本），
 * 所以"回到上一版"是删掉刚落的那一版，不是"这次收到的内容不存"。
 */
internal data class StoppedTurn(
    val messageId: String,
    val length: Int,
)

/**
 * 停止之后问一句（D273）：留哪一版。
 *
 * 只在"允许生成新版本"关着时弹——开着的话两版本来就都留着，没什么可问的。
 * 三项和失败三选一同形：保留上一版 / 保留这一版 / 都保留。
 *
 * 默认「保留上一版」：停止留下的是半截，回到能看的那一版是最常想做的事（D228 同一条）。
 */
@Composable
internal fun StopPromptDialog(
    stopped: StoppedTurn,
    onKeepPrevious: () -> Unit,
    onKeepThis: () -> Unit,
    onKeepBoth: () -> Unit,
) {
    var mode by remember(stopped) { mutableStateOf(KeepMode.Previous) }
    OverlayWindow(onDismiss = null, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "已停止",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "你按了停止，这一轮写到一半就收了尾。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Text(
                    text = "这一版已经存进库里（正文 ${stopped.length} 字，工具与思考也一起），上一版还在。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(10.dp))
                KeepChoice(
                    title = "保留上一版",
                    note = "回到停止之前那一版，这次写到的内容不留。",
                    selected = mode == KeepMode.Previous,
                    enabled = true,
                    onPick = { mode = KeepMode.Previous },
                )
                KeepChoice(
                    title = "保留这一版",
                    note = "只留这次写到的（${stopped.length} 字正文，工具与思考也在里面），上一版删掉。",
                    selected = mode == KeepMode.This,
                    enabled = true,
                    onPick = { mode = KeepMode.This },
                )
                KeepChoice(
                    title = "都保留",
                    note = "两版都留着，当前显示这一版，可以切回上一版。",
                    selected = mode == KeepMode.Both,
                    enabled = true,
                    onPick = { mode = KeepMode.Both },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    DialogAction(label = "确定", primary = true) {
                        when (mode) {
                            KeepMode.Previous -> onKeepPrevious()
                            KeepMode.This -> onKeepThis()
                            KeepMode.Both -> onKeepBoth()
                        }
                    }
                }
            }
        }
    }
}

/**
 * 重试失败：保留上一版 / 保留这一版 / 都保留（D228）。
 *
 * 三条规矩：
 *
 * 1. **必须处理**——它决定库里留下哪一版，点外面与返回键都不关（不是"关掉就回到原样"）。
 * 2. **默认选上一版**：失败之后最常想做的是回到能看的那一版。
 * 3. **这一版是空的时候两个"留这一版"灰掉并写原因**——留着一条 0 字消息，
 *    比报错更让人以为消息被吞了。
 */
@Composable
internal fun RegenFailureDialog(
    failure: RegenFailure,
    onKeepPrevious: () -> Unit,
    onKeepThis: () -> Unit,
    onKeepBoth: () -> Unit,
) {
    val empty = failure.text.isBlank()
    var mode by remember(failure) { mutableStateOf(KeepMode.Previous) }
    OverlayWindow(onDismiss = null, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "重试失败",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = failure.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Text(
                    text = if (empty) {
                        "这一轮一个字都没收到。"
                    } else {
                        "这一轮收到了 ${failure.text.length} 字，还没存进库里。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(10.dp))
                KeepChoice(
                    title = "保留上一版",
                    note = "回到重试之前那一版，这次收到的内容不留。",
                    selected = mode == KeepMode.Previous,
                    enabled = true,
                    onPick = { mode = KeepMode.Previous },
                )
                KeepChoice(
                    title = "保留这一版",
                    note = if (empty) {
                        "这一版是空的"
                    } else {
                        "把这次收到的 ${failure.text.length} 字存成一版，删掉上一版。"
                    },
                    selected = mode == KeepMode.This,
                    enabled = !empty,
                    onPick = { mode = KeepMode.This },
                )
                KeepChoice(
                    title = "都保留",
                    note = if (empty) {
                        "这一版是空的"
                    } else {
                        "两版都留着，当前显示这一版，可以切回上一版。"
                    },
                    selected = mode == KeepMode.Both,
                    enabled = !empty,
                    onPick = { mode = KeepMode.Both },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    DialogAction(label = "确定", primary = true) {
                        when (mode) {
                            KeepMode.Previous -> onKeepPrevious()
                            KeepMode.This -> onKeepThis()
                            KeepMode.Both -> onKeepBoth()
                        }
                    }
                }
            }
        }
    }
}

/** 三选一里的一行：圆点 + 标题 + 一句说明。灰掉的那行写清为什么灰。 */
@Composable
internal fun KeepChoice(
    title: String,
    note: String,
    selected: Boolean,
    enabled: Boolean,
    onPick: () -> Unit,
) {
    val ink = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .then(
                if (enabled) {
                    Modifier.clickable(onClick = onPick)
                } else {
                    Modifier
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .padding(top = 3.dp)
                .size(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .border(
                        width = if (selected) 5.dp else 1.dp,
                        color = if (enabled) {
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        } else {
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                        },
                        shape = CircleShape,
                    ),
            )
        }
        Column(modifier = Modifier.padding(start = 10.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, color = ink)
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * 删除整条消息前的确认（D152）。
 *
 * 这条动作把**正文、全部版本、编辑记录**一起删掉，收不回来——所以必须问一次，
 * 而且要把"会删掉什么"写出来（用户 2026-10-26 明确要的是"不保留任何正文"，
 * 那就更得先说清楚，别让他点完才发现）。
 *
 * 形制跟编辑框同一套：自绘居中卡片，不用系统 `AlertDialog`（那套在这两套主题下都不好对齐）。
 */
@Composable
internal fun ConfirmDeleteDialog(
    preview: String,
    versionCount: Int,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {    OverlayWindow(onDismiss = onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "删除这条消息？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (versionCount > 1) {
                        "正文、全部 $versionCount 个版本，以及它的工具往返一起删掉，收不回来。"
                    } else {
                        "正文、版本记录，以及它的工具往返一起删掉，收不回来。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (preview.isNotBlank()) {
                    Text(
                        text = preview.trim().take(80).let {
                            if (preview.trim().length > 80) "$it…" else it
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialogAction(label = "取消", primary = false, onClick = onCancel)
                    Spacer(Modifier.width(8.dp))
                    DialogAction(label = "删除", primary = false, danger = true, onClick = onConfirm)
                }
            }
        }
    }
}

/**
 * 版本切换（D135 / D137）：`<  n/n  >`。
 *
 * 那个数字的颜色就是三态语义：
 * - 白（`onSurface`）：这一版**没被工具编辑过**，点它没反应；
 * - 蓝（`primary`）：被编辑过，现在显示**原文**，点它切到编辑后；
 * - 红（`error`）：被编辑过，现在显示**编辑后**，点它切回原文。
 *
 * 左右箭头翻版本，传 `keep`：**沿用那一版自己记住的视图**。用当前这一版的视图去套邻居，
 * 会出现"翻过去突然变成编辑态"的怪事。
 *
 * `versionCount <= 1` 时整个控件不渲染——只有一个版本的消息不该看到翻页按钮。
 */
/**
 * 分界线落在哪两行之间（D452）。
 *
 * 一条线只说一件事：**它上面那些不进请求了**。所以它必须画在"被切走的那一段"与
 * "还在请求里的那一段"之间，不能一律摆到列表顶上——顶上那一条回答的是另一个问题
 * （"这一条会话压过没有"）。
 *
 * 压缩线不走这里：它有摘要、有"已移走 N 条"的横幅，再画一次就是同一件事两处说。
 */
internal data class DividerPlan(
    /** 行下标 → 画在这一行**上面**的线。 */
    val above: Map<Int, ChatDivider> = emptyMap(),
    /** 没有"下一行"可挂的线（插在最后一条消息之后）：摆在列表末尾。 */
    val trailing: List<ChatDivider> = emptyList(),
)

internal fun planDividers(rows: List<ChatRow>, dividers: List<ChatDivider>): DividerPlan {
    val above = HashMap<Int, ChatDivider>()
    val trailing = mutableListOf<ChatDivider>()
    for (divider in dividers.sortedBy { it.afterSeq }) {
        if (divider.kind != "user") continue
        val index = rows.indexOfFirst { row -> row.lastSeq() > divider.afterSeq }
        if (index < 0) {
            trailing += divider
        } else {
            // 同一个位置只可能有一条（插线那边已经按位置去重），这里不覆盖。
            above.putIfAbsent(index, divider)
        }
    }
    return DividerPlan(above = above, trailing = trailing)
}

/** 这一行覆盖到的最大的 seq：判断"线在这一行之前还是之后"只用它。 */
internal fun ChatRow.lastSeq(): Long = when (this) {
    is ChatRow.Single -> unit.messages.maxOfOrNull { it.seq } ?: 0L
    is ChatRow.Process -> items.maxOfOrNull { item ->
        item.unit.messages.maxOfOrNull { it.seq } ?: 0L
    } ?: 0L
}

/** 结果摘要：`exit 0 · 202ms`。取不到就说"结果 N 条"，不编数字。 */
internal fun toolSummary(results: List<ChatMessage>): String {
    val first = results.firstOrNull() ?: return ""
    val text = first.content.trim()
    if (!text.startsWith("{")) {
        return if (results.size > 1) "结果 ${results.size} 条" else ""
    }
    val json = runCatching { org.json.JSONObject(text) }.getOrNull()
    if (json == null) return if (results.size > 1) "结果 ${results.size} 条" else ""
    val exit = if (json.has("exit_code")) "exit ${json.optInt("exit_code", 0)}" else ""
    val ms = if (json.has("duration_ms")) "${json.optLong("duration_ms", 0)}ms" else ""
    return listOf(exit, ms).filter { it.isNotEmpty() }.joinToString(" · ")
}

/**
 * 工具结果里的音频（0.17d）：`Speak` 的回包是 JSON，认 `path` 那一格。
 *
 * 只认 `.wav` / `.mp3` 且文件真的在——认不出来就不画这一行，
 * 摆一个点了没反应的播放键比不摆更坏。
 */
internal data class AudioResult(val path: String, val durationMs: Long)

internal fun audioResultOf(output: String?): AudioResult? {
    if (output.isNullOrBlank()) return null
    val row = runCatching { JSONObject(output) }.getOrNull() ?: return null
    val path = row.optString("path", "")
    if (path.isBlank()) return null
    val lower = path.lowercase()
    if (!lower.endsWith(".wav") && !lower.endsWith(".mp3")) return null
    if (!java.io.File(path).isFile) return null
    return AudioResult(path, row.optLong("duration_ms", 0L))
}

/**
 * 播放一行音频。用系统的 `MediaPlayer`：一个 wav 文件不值得为它引一个播放库。
 *
 * 播放器跟着这一行活：换一条消息、关掉弹窗，`DisposableEffect` 释放。
 * 不释放的话，弹窗关掉之后声音还在响，用户找不到是谁在放。
 */
@Composable
internal fun AudioResultRow(audio: AudioResult) {
    val context = LocalContext.current
    var playing by remember(audio.path) { mutableStateOf(false) }
    var problem by remember(audio.path) { mutableStateOf<String?>(null) }
    val player = remember(audio.path) { android.media.MediaPlayer() }
    DisposableEffect(audio.path) {
        onDispose {
            runCatching { player.stop() }
            runCatching { player.release() }
        }
    }
    val seconds = (audio.durationMs / 100).toFloat() / 10f
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "音频",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = java.io.File(audio.path).name + " · " + seconds + " s",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        Text(
            text = if (playing) "停" else "播放",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable {
                    problem = null
                    if (playing) {
                        runCatching { player.stop() }
                        playing = false
                        return@clickable
                    }
                    val outcome = runCatching {
                        player.reset()
                        player.setDataSource(audio.path)
                        player.setOnCompletionListener { playing = false }
                        player.prepare()
                        player.start()
                    }
                    if (outcome.isSuccess) {
                        playing = true
                    } else {
                        playing = false
                        problem = "打不开这个文件：" + (outcome.exceptionOrNull()?.message ?: "未知原因")
                    }
                }
                .padding(horizontal = 12.dp, vertical = 12.dp),
        )
    }
    problem?.let { message ->
        Text(
            text = message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/**
 * 一次调用的详情弹窗（D243 / D261）：**初始最高半屏**，里面自己滚。
 *
 * 为什么半屏而不是整屏：它是"看一眼这次调用干了什么"，看完就收；
 * 整屏会让人以为换了一页，还得再找回去。
 *
 * 为什么是"一次"而不是"一轮"：点哪一行就该看哪一行。两条调用铺在同一个弹窗里，
 * 用户分不清自己点的是哪一条（2026-11-05 真机报的"两个调用粘一块了"）。
 */
@Composable
internal fun ToolDetailSheet(
    target: ToolSheetTarget,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    /** 点「摘要化」时交出归档路径（D398）。 */
    onOpenArchive: ((String) -> Unit)? = null,
) {
    val call = target.call
    val screen = LocalConfiguration.current.screenHeightDp
    val maxHeight = (screen * 0.5f).dp
    SheetFrame(title = call.name.takeIf { it.isNotBlank() }?.let { toolDisplayName(it) } ?: "工具调用", onDismiss = onDismiss) {
        val scroll = rememberScrollState()
        // 边跑边跟（D264）：输出在长的时候停在最底下，否则用户看到的是三分钟前的第一行。
        LaunchedEffect(
            target.live?.stdout?.length ?: 0,
            target.live?.stderr?.length ?: 0,
            target.running,
        ) {
            if (target.running && scroll.canScrollForward) scroll.scrollTo(scroll.maxValue)
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .verticalScroll(scroll)
                    .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            ) {
                if (target.running) {
                    Column {
                        Text(
                            text = "正在运行 · ${elapsedLabel(target.elapsedMs)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "参数",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                        )
                        MonoBox(text = call.arguments.ifEmpty { "（空）" })
                        // 实时输出也分两页（用户 2026-11-06："有些输出是抛出的错误输出"）。
                        // 默认页签的规则与结果那份一致：stdout 空、stderr 有东西就停在 stderr。
                        val out = target.live?.stdout.orEmpty()
                        val err = target.live?.stderr.orEmpty()
                        var pickedTab by remember(target.callId) { mutableStateOf<Int?>(null) }
                        val tab = pickedTab ?: if (out.isEmpty() && err.isNotBlank()) 1 else 0
                        Text(
                            text = "实时输出",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                        )
                        Row(modifier = Modifier.padding(bottom = 4.dp)) {
                            TabChip("stdout", selected = tab == 0) { pickedTab = 0 }
                            Spacer(Modifier.width(6.dp))
                            TabChip("stderr", selected = tab == 1) { pickedTab = 1 }
                        }
                        val body = if (tab == 0) out else err
                        val cut = if (tab == 0) {
                            target.live?.stdoutCut == true
                        } else {
                            target.live?.stderrCut == true
                        }
                        if (body.isEmpty()) {
                            Text(
                                text = "（还没有输出）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            MonoBox(
                                text = (if (cut) "…（只留了最近的 8 KiB）\n" else "") + body,
                            )
                        }
                        Text(
                            text = "结果回来之后，这一块会换成库里那次调用（带退出码与输出）。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                } else {
                    ToolCallBlock(
                        command = call,
                        result = call,
                        onOpenArchive = onOpenArchive,
                    )
                }
            }
            if (target.running) {
                Text(
                    text = "取消这次调用",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }
}

/** 弹窗要画的那一次调用：库里的、正在跑的、跑完还没落库的，都是这一份形状。 */
internal data class ToolSheetTarget(
    /** 按它现查：跑着的、跑完的、库里的，三处都认这一个键。 */
    val callId: String,
    val call: ToolCallArg,
    val running: Boolean = false,
    val elapsedMs: Int = 0,
    /** 跑着的那一份（实时 stdout / stderr 在它身上）。 */
    val live: RunningCall? = null,
)

/**
 * 弹窗这一刻该画什么（D264）。**现查**，不用点开那一刻的快照。
 *
 * 顺序就是事实的顺序：还在跑（带实时输出）→ 这一轮跑完了（还没落库）→ 库里那一份。
 * 三处都没有（比如整轮失败、这一条没跑）就退回点开时那一份。
 */
internal fun resolveToolSheet(
    opened: ToolSheetTarget,
    running: List<RunningCall>?,
    done: List<DoneCall>?,
    messages: List<ChatMessage>,
): ToolSheetTarget {
    val id = opened.callId
    if (id.isEmpty()) return opened
    running?.firstOrNull { it.callId == id }?.let { call ->
        return opened.copy(
            call = ToolCallArg(
                callId = id,
                part = "",
                name = call.name,
                arguments = call.arguments,
                output = "",
                status = "running",
                note = call.note,
            ),
            running = true,
            elapsedMs = call.elapsedMs,
            live = call,
        )
    }
    done?.firstOrNull { it.callId == id }?.let { call ->
        return opened.copy(
            call = ToolCallArg(
                callId = id,
                part = "",
                name = call.name,
                arguments = call.arguments,
                output = call.output,
                status = if (call.ok) "ok" else "error",
                note = call.note,
            ),
            running = false,
        )
    }
    messages.asSequence()
        .flatMap { it.toolArgs.asSequence() }
        .firstOrNull { it.callId == id }
        ?.let { stored -> return opened.copy(call = stored, running = false) }
    return opened
}

/**
 * 一次工具调用 + 它的结果（D159）。
 *
 * 形状照用户给的那张图：**命令**一块、**输出**一块（stdout / stderr 两个页签），
 * 各带复制。命令是模型传来的 `arguments.command`，输出是结果里那份结构化 JSON。
 *
 * 为什么不再"把参数和结果原样铺出来"：一条 `ls -la` 的输出几十行，
 * 原样铺开之后人根本看不出哪段是命令、哪段是 stdout、哪段是报错。
 */
@Composable
internal fun ToolCallBlock(
    command: ToolCallArg,
    result: ToolCallArg?,
    /** 点「摘要化」时把归档路径交出去（D398）。`null` = 这一屏不接（导出预览等）。 */
    onOpenArchive: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val payload = result?.output?.let { text ->
        runCatching { JSONObject(text) }.getOrNull()?.takeIf { it.has("stdout") || it.has("stderr") }
    }
    val shown = if (payload != null) {
        payload.optString("command", "")
    } else {
        runCatching { JSONObject(command.arguments).optString("command", "") }.getOrNull().orEmpty()
    }
    val label = if (command.name == "System-Shell") "运行命令" else command.name
    // 用「选过没有」+ 默认页签，而不是在组合过程里改状态：组合里赋值会多走一轮重组。
    var picked by remember(result?.part) { mutableStateOf<Int?>(null) }

    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (result == null || result.status == "pending" || result.status == "killed") {
                Text(
                    text = "没有结果（这一批里它没跑完）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        Text(
            text = "命令",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
        MonoBox(text = shown.ifEmpty { command.arguments })
        CopyHint(text = shown.ifEmpty { command.arguments }, onCopied = { copyToClipboard(context, "命令", it) })
        // 合成出来的音频（0.17d）：光给一条路径用户听不到，所以这里就地放一个播放键。
        audioResultOf(result?.output)?.let { audio -> AudioResultRow(audio) }

        if (payload == null) {
            if (result != null) {
                Text(
                    text = "输出",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
                MonoBox(text = result.output.ifEmpty { "（空）" })
            }
            return@Column
        }

        val stdout = payload.optString("stdout", "")
        val stderr = payload.optString("stderr", "")
        // 失败时默认停在 stderr：让人第一眼看到的就是报错，而不是一片空白。
        val failed = (payload.opt("exit_code") as? Number)?.toInt()?.let { it != 0 } ?: true
        val defaultTab = if (failed && stderr.isNotBlank() && stdout.isBlank()) 1 else 0
        val tab = picked ?: defaultTab

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "输出",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            val exit = payload.opt("exit_code")
            Text(
                text = buildString {
                    append(if (exit == null || exit == JSONObject.NULL) "被信号终止" else "退出码 $exit")
                    if (payload.optBoolean("timed_out", false)) append(" · 超时")
                    if (payload.optBoolean("truncated", false)) append(" · 已截断")
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabChip("stdout", selected = tab == 0) { picked = 0 }
            Spacer(Modifier.width(6.dp))
            TabChip("stderr", selected = tab == 1) { picked = 1 }
            // 「摘要化」（D398）：这一段被换成了归档标记时，右边给一颗蓝字。
            // 点它去看归档原文——那套页面就是工作区的文件预览，不是另做一份。
            val archived = ArchivedMarker.parse(if (tab == 0) stdout else stderr)
            if (archived != null) {
                Spacer(Modifier.weight(1f))
                Text(
                    text = archived.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(enabled = onOpenArchive != null) {
                            onOpenArchive?.invoke(archived.path)
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }

        val body = if (tab == 0) stdout else stderr
        MonoBox(text = body.ifEmpty { "（无输出）" })
        CopyHint(text = body, onCopied = { copyToClipboard(context, if (tab == 0) "stdout" else "stderr", it) })
    }
}

@Composable
internal fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** 等宽的一块内容。太长就截断显示——**复制复制的是全文**，不是这一屏。 */
@Composable
internal fun MonoBox(text: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Text(
            text = if (text.length > 4000) {
                text.take(4000) + "\n…（还有 ${text.length - 4000} 字，复制能拿到全文）"
            } else {
                text
            },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun CopyHint(text: String, onCopied: (String) -> Unit) {
    if (text.isEmpty()) return
    Text(
        text = "复制",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clickable { onCopied(text) }
            .padding(top = 4.dp, bottom = 2.dp),
    )
}

/** 聊天页顶部那条"现在用哪个模型"。点开是选择面板（D161）。 */
@Composable
internal fun ModelBar(
    label: String,
    /** 写给人看的那一格：`56%` / `计算中` / `—`。 */
    percentText: String,
    /** 着色用的数。`null` = 没有数（那时不按阈值染色）。 */
    percent: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 60.dp, end = 16.dp)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = ActionIcons.Cpu,
            contentDescription = "当前模型",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp).weight(1f, fill = false),
        )
        // 占用百分比：数字型信息用文字（ui-taste 的"图标优先、数字场景用文字"）。
        // 它和压缩判据读的是同一个窗口，所以这两个数字不会各说各话。
        //
        // 没算完时这里写「计算中」而不是藏起来（D453）：藏起来的话，用户看到的是
        // "这里什么都没有"，而真相是"还在算"。两种情况要能分得开。
        Text(
            text = percentText,
            style = MaterialTheme.typography.labelSmall,
            color = when {
                percent == null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                percent >= 80 -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(start = 6.dp),
        )
        Icon(
            imageVector = ActionIcons.ChevronDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(12.dp).padding(start = 2.dp),
        )
    }
}

/** 思考强度档位：wire 值必须跟 `crates/ffi/src/turn.rs` 的 `apply_thinking` 对表。 */
internal val THINKING_LEVELS = listOf(
    "auto" to "自动（不注字段）",
    "off" to "关闭",
    "minimal" to "最低",
    "low" to "低",
    "medium" to "中",
    "high" to "高",
    "xhigh" to "极高",
    "max" to "最大",
    "ultra" to "极限",
)

/**
 * 思考强度 + 速度（D402）：**两根滑块**，上思考、下速度。
 *
 * # 为什么从"一排胶囊"改成滑块
 *
 * 胶囊一排放到 9 档就挤成两行，而档位是**有序**的——滑块上"往右更强"这件事
 * 一眼看得出来，胶囊得逐个读。用户 2026-11-24 给的参考图也是滑块。
 *
 * # 速度那一排是**现算**的，不是固定四格
 *
 * GPT 写 `service_tier`（四档），Claude 写 `speed`（两档），Gemini 没有这个轴。
 * 所以档位表由 `SpeedLevels.forModel` 现算：空表时整条不出现——不给假开关，
 * 也不把四格里灰掉两格（那会让人以为那两档将来会有）。
 *
 * # 大字与小字
 *
 * 两个滑块各有自己的大字（`max (最大)` / `priority (优先)`）与一行说明。
 * 速度那行字号低一档：它是副轴，不该抢主标题。
 */
@Composable
internal fun ThinkingSpeedSheet(
    levels: List<Pair<String, String>>,
    selected: String,
    speedLevels: List<SpeedTier>,
    speedSelected: String,
    onThinking: (String) -> Unit,
    onSpeed: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // 思考滑块：`levels` 是 (wire, 长说明)，滑块底下用缩写。
    val thinkingIndex = levels.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val thinkingTier = levels.getOrNull(thinkingIndex)

    // 速度滑块：空 = 跟随默认，所以它比档位表多一格在最左。
    val speedLabels = remember(speedLevels) { listOf("auto") + speedLevels.map { it.en } }
    val speedIndex = remember(speedSelected, speedLevels) {
        if (speedSelected.isBlank()) {
            0
        } else {
            val at = speedLevels.indexOfFirst { it.wire == speedSelected }
            if (at < 0) 0 else at + 1
        }
    }
    val pickedTier = if (speedIndex <= 0) null else speedLevels.getOrNull(speedIndex - 1)

    SheetFrame(title = "思考强度", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 8.dp),
        ) {
            // ---- 思考强度 ----
            Spacer(Modifier.height(6.dp))
            LevelHeadline(
                title = thinkingTier?.let { "${it.first} (${thinkingShort(it.first)})" }
                    ?: selected,
                note = thinkingTier?.second,
            )
            Spacer(Modifier.height(10.dp))
            LevelSlider(
                labels = levels.map { shortLevelName(it.first) },
                index = thinkingIndex,
                onPick = { at -> levels.getOrNull(at)?.let { onThinking(it.first) } },
            )

            // ---- 速度档位（没有这个轴就整条不出现）----
            if (speedLevels.isNotEmpty()) {
                Spacer(Modifier.height(22.dp))
                LevelHeadline(
                    title = pickedTier?.let { SpeedLevels.label(it) } ?: "auto (跟随默认)",
                    note = pickedTier?.let { "${it.multiplierLabel()} · ${it.note}" }
                        ?: "一个字段都不注，用模型或供应商的默认档",
                    small = true,
                    color = pickedTier?.let { androidx.compose.ui.graphics.Color(it.tint) },
                )
                Spacer(Modifier.height(8.dp))
                LevelSlider(
                    labels = speedLabels,
                    index = speedIndex,
                    onPick = { at ->
                        onSpeed(if (at <= 0) "" else speedLevels.getOrNull(at - 1)?.wire.orEmpty())
                    },
                    activeColor = pickedTier?.let { androidx.compose.ui.graphics.Color(it.tint) },
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "改完下一轮生效。速度决定出字快慢与价格，思考决定想多深——两根轴互不影响。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 流式期间的思考块（0.15ah）：**展开状态不能跟着增量重置**。
 *
 * `ReasoningCard` 的 `remember(text)` 在正文每长一个字时就换一次键，展开会被收回——
 * 100 ms 一次，等于永远打不开。所以这里用不带键的 `remember`，只有换会话才复位。
 */
@Composable
internal fun LiveReasoningCard(text: String) {
    var expanded by remember { mutableStateOf(false) }
    ReasoningShell(text = text, expanded = expanded, writing = true) { expanded = !expanded }
}

@Composable
private fun DialogChip(label: String, primary: Boolean = false, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (primary) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (primary) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/**
 * `turn_busy.calls` → 正在跑的那几条（0.15ak）。
 *
 * 空 id 直接丢掉：那种行点「关闭」什么也关不掉，画出来就是"点了没反应"。
 */
internal fun runningCallsOf(info: JSONObject): List<RunningCall> {
    val array = info.optJSONArray("calls") ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.text("call_id")
            if (id.isEmpty()) continue
            add(
                RunningCall(
                    callId = id,
                    name = row.text("name").ifBlank { "工具" },
                    note = row.text("note"),
                    elapsedMs = row.optInt("elapsed_ms", 0),
                    arguments = row.text("arguments"),
                    stdout = row.text("stdout"),
                    stderr = row.text("stderr"),
                    stdoutCut = row.optBoolean("stdout_cut", false),
                    stderrCut = row.optBoolean("stderr_cut", false),
                ),
            )
        }
    }
}

/** `turn_busy.done` → 这一轮跑完的那些（D251）。 */
internal fun doneCallsOf(info: JSONObject): List<DoneCall> {
    val array = info.optJSONArray("done") ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val name = row.text("name")
            if (name.isEmpty()) continue
            add(
                DoneCall(
                    callId = row.text("call_id"),
                    name = name,
                    note = row.text("note"),
                    arguments = row.text("arguments"),
                    output = row.text("output"),
                    ok = row.optBoolean("ok", true),
                    summary = row.text("summary"),
                ),
            )
        }
    }
}

/** 一组图的总大小：`1.2 MB` / `860 KB`。整数 KB 就够，这里不是账本。 */
internal fun imageBytesLabel(bytes: Long): String {
    val total = bytes
    return when {
        total < 1024 -> "$total B"
        total < 1024 * 1024 -> "${total / 1024} KB"
        else -> String.format(Locale.US, "%.1f MB", total / 1024.0 / 1024.0)
    }
}

/** 上下文里的一张图（D248）。只从 native 那份清单来，界面不自己数。 */
internal data class ContextImageRow(
    val id: String,
    val mime: String,
    val bytes: Long,
    val kind: String = "image",
) {
    /** 一个小标签：图 / 视频 / 音频 / PDF。缩略图读不出来时，就是它告诉你这是什么。 */
    val kindLabel: String
        get() = when (kind) {
            "video" -> "视频"
            "audio" -> "音频"
            "document" -> "PDF"
            else -> "图片"
        }
}

/** `nmoi_images_json` 的信封 → 清单。 */
internal fun parseContextImages(info: JSONObject): List<ContextImageRow> {
    val array = info.optJSONArray("images") ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.text("id")
            if (id.isEmpty()) continue
            add(
                ContextImageRow(
                    id = id,
                    mime = row.text("mime"),
                    bytes = row.optLong("bytes", 0),
                    kind = row.text("kind").ifBlank { "image" },
                ),
            )
        }
    }
}

/** 类型的中文名。与 `ContextImageRow.kindLabel` 同一套词，只在这里给筛选行用。 */
internal fun kindLabelOf(kind: String): String = when (kind) {
    "video" -> "视频"
    "audio" -> "音频"
    "document" -> "PDF"
    else -> "图片"
}

/**
 * 「工具」面板（D401 / D403）：照用户给的截图。
 *
 * 三个分组**可展开收起**（`本地工具` / `MCP服务器` / `工作区`），工作区那一组里面
 * 是四项（有工作区时）或两项（没绑时）：
 *
 * - **有工作区**：工作区那一行（⚙ 设置 / 📁 文件 / `>_` 终端）、工作目录、环境、权限。
 * - **没绑工作区**：绑定工作区、权限。
 *
 * 收起时四项一起收（整组一个展开态）。**空的分组也能收**——MCP 那一组现在没有条目，
 * 但点了要有反应（用户 2026-11-24：「即使菜单里面没有项也可以展开和收起」）。
 *
 * 点工作区那一行**本身**弹「切换 / 解除绑定」；三颗图标各管一件事。
 * 分组标题用灰字、与条目左对齐（不缩进）：标题是"这一组的名字"，不是动作。
 */
@Composable
internal fun ToolSheet(
    sessionId: String?,
    assistantWorkspaceId: String?,
    /** 空白会话里已经拨好的那个（`null` = 跟随助手 / 没拨过）。 */
    draft: String?,
    onDraft: (String?) -> Unit,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
    onOpenFiles: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenEnvir: () -> Unit,
    /** 进「设置 → 工具与工作区 → 工作区 → 这一个」（D403）。 */
    onOpenWorkspacePage: (String) -> Unit = {},
    /** 进 MCP 服务器列表（D505）。 */
    onOpenMcp: () -> Unit = {},
    /** 直接进某一台 MCP 服务器的编辑页（D505）。 */
    onOpenMcpEdit: (String?) -> Unit = {},
) {
    val context = LocalContext.current
    val databasePath = remember(context) { ProviderRepository.databasePath(context) }
    // `null` = 跟助手。**先当"读到了空"**，`loaded` 才决定要不要显示"读…"。
    var bound by remember(sessionId) { mutableStateOf<String?>(null) }
    var loaded by remember(sessionId) { mutableStateOf(sessionId == null) }
    // 工具清单 + 哪些要工作区：一次读，两处都用（D419）。要工作区那一列由原生算。
    var catalog by remember { mutableStateOf(ToolCatalog(emptyList(), emptySet())) }
    var off by remember { mutableStateOf(ToolingRepository.toolsOff(context).toSet()) }
    // 三个分组的展开态（D344 的存法不变：收起过的组下次还是收起的）。
    var folded by remember { mutableStateOf(ToolingRepository.foldedGroups(context)) }
    var picking by remember(sessionId) { mutableStateOf(false) }
    var workspaceMenuFor by remember { mutableStateOf<com.nmoi.agent.ui.Workspace?>(null) }
    // 工作区列表要数文件（S4）：放到 IO 上，先给空表，读到再画。
    var workspaces by remember { mutableStateOf(emptyList<com.nmoi.agent.ui.Workspace>()) }

    LaunchedEffect(Unit) {
        catalog = withContext(Dispatchers.IO) {
            parseToolCatalog(NmoiFfi.toolNames().getOrNull())
        }
        // 只要名字与 id（S4 剩处 / D650）：这一层不显示容量，不数文件。
        workspaces = withContext(Dispatchers.IO) { WorkspaceRepository.listRefs(context) }
    }
    LaunchedEffect(sessionId) {
        val sid = sessionId ?: return@LaunchedEffect
        bound = withContext(Dispatchers.IO) {
            ConversationRepository.workspaceOf(databasePath, sid)
        }
        loaded = true
    }
    val shown = if (sessionId == null) draft else bound
    val current = shown?.let { id -> workspaces.firstOrNull { it.id == id } }
    val pending = if (sessionId == null) "（还没落库）" else ""
    val boundLabel = when {
        sessionId != null && !loaded -> "读…"
        shown == null -> "跟随助手"
        current == null -> "那个工作区不在了"
        else -> current.name + pending
    }

    fun toggleFold(title: String) {
        val next = if (folded.contains(title)) folded - title else folded + title
        folded = next
        ToolingRepository.setFoldedGroups(context, next)
    }

    val local = catalog.local
    val localOpen = local.count { !off.contains(it) }
    // 有没有真的绑着一个工作区。
    //
    // 判据是"两级都没表态"，**不是**"目录在不在"：`resolve` 总会退回默认工作区
    // （那是给工具用的兜底），拿 `isDirectory` 判断永远是 true——那样"未绑定"
    // 那一版界面就永远不出现。
    //
    // 会话这一级（`shown`）与助手那一级（`assistantWorkspaceId`）都为空 = 没绑。
    val resolved = remember(shown, assistantWorkspaceId) {
        WorkspaceRepository.resolveRef(context, shown ?: assistantWorkspaceId)
    }
    val hasWorkspace = !shown.isNullOrBlank() || !assistantWorkspaceId.isNullOrBlank()

    SheetFrame(title = "工具", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.72f).dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            if (picking) {
                // 选工作区：与原来那段同一个判据（`null` = 跟助手）。
                Text(
                    text = "这条会话用哪个工作区",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                WorkspaceChoice(
                    title = "跟随助手",
                    note = WorkspaceRepository.resolveRef(context, assistantWorkspaceId).name,
                    selected = shown == null,
                    onClick = {
                        if (sessionId == null) {
                            onDraft(null)
                            picking = false
                        } else {
                            kotlinx.coroutines.MainScope().launch {
                                ConversationRepository.setWorkspace(databasePath, sessionId, null)
                                    .fold(
                                        onSuccess = {
                                            bound = null
                                            picking = false
                                            onNotice("已改回跟随助手")
                                        },
                                        onFailure = { onNotice("绑定失败：${it.message}") },
                                    )
                            }
                        }
                    },
                )
                workspaces.forEach { workspace ->
                    WorkspaceChoice(
                        title = workspace.name + if (workspace.isDefault) "（默认）" else "",
                        note = "${workspace.files} 个文件 · ${formatBytes(workspace.bytes)}",
                        selected = shown == workspace.id,
                        onClick = {
                            if (sessionId == null) {
                                onDraft(workspace.id)
                                picking = false
                                onNotice("还没落库，先记着：这条会话绑「${workspace.name}」")
                            } else {
                                kotlinx.coroutines.MainScope().launch {
                                    ConversationRepository.setWorkspace(databasePath, sessionId, workspace.id)
                                        .fold(
                                            onSuccess = {
                                                bound = workspace.id
                                                picking = false
                                                onNotice("这条会话独立绑到「${workspace.name}」：老文件不搬")
                                            },
                                            onFailure = { onNotice("绑定失败：${it.message}") },
                                        )
                                }
                            }
                        },
                    )
                }
                return@Column
            }

            // ---- 本地工具（不依赖工作区）----
            ToolGroupHeader(
                title = "本地工具",
                value = "$localOpen/${local.size}",
                folded = folded.contains("本地工具"),
                onToggle = { toggleFold("本地工具") },
            )
            if (!folded.contains("本地工具")) {
                toolGroups(local).forEach { group ->
                    Text(
                        text = group.title,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                    group.names.forEach { name ->
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = toolDisplayName(name),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                            )
                            androidx.compose.material3.Switch(
                                checked = !off.contains(name),
                                onCheckedChange = { on ->
                                    ToolingRepository.setToolOff(context, name, !on)
                                    off = if (on) off - name else off + name
                                },
                            )
                        }
                    }
                }
            }

            // ---- MCP 服务器 ----
            // **空的分组也要能展开收起**（用户 2026-11-24：MCP 那个点了没反应）。
            //
            // 一行一台：名字 + 一句状态（`已连 · N 个工具` / `没连上：原因`）+ 开关。
            // 开关是"这台参不参与"（D506 起真的有后果：关掉之后 `turn_run` 不带这一台）；
            // 工具级的开关在编辑页里。点行本身进编辑页。
            var servers by remember { mutableStateOf(McpRepository.load(context)) }
            ToolGroupHeader(
                title = "MCP服务器",
                value = "${servers.count { it.enabled }}/${servers.size}",
                folded = folded.contains("MCP服务器"),
                onToggle = { toggleFold("MCP服务器") },
            )
            if (!folded.contains("MCP服务器")) {
                if (servers.isEmpty()) {
                    ToolEntryRow(
                        title = "添加服务器",
                        icon = ActionIcons.Plus,
                        value = "",
                        onClick = {
                            onDismiss()
                            onOpenMcp()
                        },
                    )
                } else {
                    servers.forEach { server ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clickable {
                                    onDismiss()
                                    onOpenMcpEdit(server.id)
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).padding(start = 12.dp, end = 4.dp),
                            ) {
                                Text(
                                    text = server.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = McpRepository.statusLine(server),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (server.enabled && server.lastOk == false) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            // 开关就是"这台参不参与"（D506 起它真的有后果了：关掉之后
                            // `turn_run` 不带这一台，core 也就不会声明它的工具）。
                            androidx.compose.material3.Switch(
                                checked = server.enabled,
                                onCheckedChange = { on ->
                                    servers = McpRepository.setEnabled(context, server.id, on)
                                },
                            )
                        }
                    }
                    ToolEntryRow(
                        title = "管理服务器",
                        icon = ActionIcons.Plus,
                        value = "",
                        onClick = {
                            onDismiss()
                            onOpenMcp()
                        },
                    )
                }
            }

            // ---- 工作区 ----
            // 展开后是四项（有工作区）：工作区那一行 / 工作目录 / 环境 / 权限；
            // 没绑工作区时只有两项：绑定工作区 / 权限。收起时四项一起收。
            ToolGroupHeader(
                title = "工作区",
                value = boundLabel,
                folded = folded.contains("工作区"),
                onToggle = { toggleFold("工作区") },
            )
            if (!folded.contains("工作区")) {
                if (hasWorkspace) {
                    // 一行：名字 + 三颗图标。**点行本身**弹「切换 / 解除绑定」，
                    // 三颗图标各自管一件事（用户 2026-11-24 明确分开）。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable { workspaceMenuFor = resolved },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = ActionIcons.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp).size(20.dp),
                        )
                        Text(
                            text = resolved.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 12.dp),
                        )
                        // ⚙ 直接进「设置 → 工具与工作区 → 工作区 → 这一个」。
                        IconActionButton(
                            image = ActionIcons.Wrench,
                            description = "这个工作区的设置",
                            onClick = {
                                onDismiss()
                                onOpenWorkspacePage(resolved.id)
                            },
                            compact = true,
                        )
                        IconActionButton(
                            image = ActionIcons.Folder,
                            description = "打开文件",
                            onClick = {
                                onDismiss()
                                onOpenFiles(resolved.id)
                            },
                            compact = true,
                        )
                        IconActionButton(
                            image = ActionIcons.PanelLeft,
                            description = "打开终端",
                            onClick = {
                                onDismiss()
                                onOpenTerminal(resolved.id)
                            },
                            compact = true,
                        )
                    }
                } else {
                    // 没绑工作区：只有「绑定工作区」这一行（点了选一个已有的）。
                    ToolEntryRow(
                        title = "绑定工作区",
                        icon = ActionIcons.Plus,
                        value = "",
                        onClick = { picking = true },
                    )
                }

                ToolEntryRow(
                    title = "工作目录",
                    icon = ActionIcons.Folder,
                    value = resolved.dir.absolutePath,
                    onClick = { picking = true },
                )
                ToolEntryRow(
                    title = "环境",
                    icon = ActionIcons.Cpu,
                    value = remember {
                        when (EnvirRepository.installed(context)?.health) {
                            null -> "未安装"
                            EnvirRepository.Health.NeedsRepair -> "需修复"
                            else -> "就绪"
                        }
                    },
                    onClick = {
                        onDismiss()
                        onOpenEnvir()
                    },
                )
                ToolEntryRow(
                    title = "权限",
                    icon = ActionIcons.Ban,
                    value = "请求批准",
                    note = "工作区外文件访问、桌面命令和其他需要授权的工具将在执行前询问。",
                    onClick = { onNotice("权限策略在 设置 → 安全 里改") },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    // 点工作区那一行：切换 / 解除绑定。
    workspaceMenuFor?.let { workspace ->
        MenuSheet(
            title = workspace.name,
            items = listOf(
                SheetItem(
                    label = "切换工作区",
                    icon = ActionIcons.Folder,
                    onClick = {
                        workspaceMenuFor = null
                        picking = true
                    },
                ),
                SheetItem(
                    label = "解除绑定",
                    icon = ActionIcons.Close,
                    hint = if (sessionId == null) "这条会话还没落库，没有绑定可解" else null,
                    onClick = if (sessionId == null) {
                        null
                    } else {
                        {
                            workspaceMenuFor = null
                            kotlinx.coroutines.MainScope().launch {
                                ConversationRepository.setWorkspace(databasePath, sessionId, null)
                                    .fold(
                                        onSuccess = {
                                            bound = null
                                            onNotice("已解除绑定，改回跟随助手")
                                        },
                                        onFailure = { onNotice("解除失败：${it.message}") },
                                    )
                            }
                        }
                    },
                ),
            ),
            onHint = onNotice,
            onDismiss = { workspaceMenuFor = null },
        )
    }
}

/**
 * 分组头：`>` / `v` + 标题 + 右侧计数。点整行展开收起。
 *
 * 标题用灰字（用户 2026-11-24）：它是"这一组的名字"，不是可点的动作；
 * 用正文色会和下面那些条目混成一片，看不出层级。
 */
@Composable
internal fun ToolGroupHeader(
    title: String,
    value: String,
    folded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (folded) ActionIcons.ChevronRight else ActionIcons.ChevronDown,
            contentDescription = if (folded) "展开「$title」" else "收起「$title」",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp).size(18.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 14.dp),
        )
    }
}

/** 固定入口那一行：图标 + 标题 + 右侧值 + `>`。 */
@Composable
internal fun ToolEntryRow(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    value: String,
    note: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 6.dp),
        )
        Text(
            text = "›",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 一个工作区的工具开关（D401）：**依赖工作区的那一批**在这里开和关。
 *
 * 与「本地工具」那一批分开是有意的（用户明确要求）：换个工作区就是另一批文件，
 * 所以"能不能写文件"天然跟着工作区走；而"能不能看图"跟工作区无关。
 */
@Composable
internal fun WorkspaceToolsSheet(
    workspace: com.nmoi.agent.ui.Workspace,
    names: List<String>,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    var off by remember(workspace.id) {
        mutableStateOf(ToolingRepository.workspaceToolsOff(context, workspace.id).toSet())
    }
    val globalOff = remember { ToolingRepository.toolsOff(context).toSet() }
    // 全局总开关（D652）：容器命令要「设置 → 工具与工作区」那个开关也开着才算可用。
    val globalSwitchOff = remember {
        buildSet {
            if (!ToolingRepository.envirShell(context)) add("WorkSpace-EnvirShell")
        }
    }
    SheetFrame(title = workspace.name, onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            Text(
                text = "这个工作区能用哪些工具（与全局取并集：任何一级关掉就不声明）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            toolGroups(names).forEach { group ->
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                )
                group.names.forEach { name ->
                    val blocked = globalOff.contains(name) || globalSwitchOff.contains(name)
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = toolDisplayName(name),
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (blocked) {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (blocked) {
                                Text(
                                    text = "全局关着：去 设置 → 工具与工作区 打开",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        androidx.compose.material3.Switch(
                            checked = !off.contains(name) && !blocked,
                            enabled = !blocked,
                            onCheckedChange = { on ->
                                ToolingRepository.setWorkspaceToolOff(context, workspace.id, name, !on)
                                off = if (on) off - name else off + name
                                onNotice("${toolDisplayName(name)}：${if (on) "这个工作区声明" else "不声明"}")
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}


/** 工作区选择里的一行：标题 + 一句说明 + 选中打勾。 */
@Composable
internal fun WorkspaceChoice(
    title: String,
    note: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(top = 4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (selected) {
            Icon(
                imageVector = ActionIcons.Check,
                contentDescription = "当前",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * 其他模态上下文（D248 / D341）：这一轮会发出去的非正文附件，一份一行。
 *
 * 为什么它不在消息里：这些附件是 `View-Media` **拉进上下文**的，不属于任何一条消息——
 * 原件还在它原来那条消息里，这一层只管"这一轮要发哪几个"。
 * 四种（图 / 视频 / 音频 / PDF）共用一张清单：代价、上限、丢弃顺序是同一件事。
 *
 * 能做的三件事：看（缩略图 / 格式 / 大小 / 附件 id）、移出一张、清空。
 * 移出**不删文件**，也不改消息：下一轮不带它而已。
 */
@Composable
internal fun ContextImagesSheet(
    images: List<ContextImageRow>,
    onRemove: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val databasePath = remember(context) { ProviderRepository.databasePath(context) }
    val screen = LocalConfiguration.current.screenHeightDp
    val maxHeight = (screen * 0.5f).dp
    val loaded by produceState(initialValue = null as List<Pair<ContextImageRow, android.graphics.Bitmap?>>?, images) {
        value = withContext(Dispatchers.IO) {
            // 一次开库读完这张清单（D354），不是每张各开一次。
            val bitmaps = AttachmentStore.bitmaps(databasePath, images.map { it.id })
            images.map { image -> image to bitmaps[image.id] }
        }
    }
    // 四类各算各的（D526）：筛选只是"看哪一类"，上限与丢弃都发生在 native 那一侧。
    val imageLimit = AppSettings.imageLimit(context)
    val videoLimit = AppSettings.videoLimit(context)
    val audioLimit = AppSettings.audioLimit(context)
    var filter by remember { mutableStateOf("all") }
    val counts = images.groupingBy { it.kind }.eachCount()
    fun limitOf(kind: String): Int = when (kind) {
        "video" -> videoLimit
        "audio" -> audioLimit
        else -> imageLimit
    }
    val shown = if (filter == "all") images else images.filter { it.kind == filter }
    // 顺序标记（D652）：清单顺序就是请求里的顺序（新的在前）。
    val orderOf = remember(images) { images.withIndex().associate { (index, row) -> row.id to index + 1 } }
    val totalBytes = remember(images) { images.sumOf { it.bytes } }
    val totalLimitMb = AppSettings.mediaTotalMb(context)
    SheetFrame(title = "多媒体上下文", onDismiss = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
            ) {
                Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "all" to "全部 ${images.size}",
                            "image" to "图片 ${counts["image"] ?: 0}",
                            "video" to "视频 ${counts["video"] ?: 0}",
                            "audio" to "音频 ${counts["audio"] ?: 0}",
                        ).forEach { (key, label) ->
                            ChipButton(label = label, primary = filter == key) { filter = key }
                        }
                    }
                    Text(
                        text = if (filter == "all") {
                            "这一轮共 ${images.size} 份 · 合计 ${imageBytesLabel(totalBytes)}" +
                                (if (totalLimitMb > 0) "（上限 $totalLimitMb MB）" else "") +
                                " · 图片 $imageLimit / 视频 $videoLimit / 音频 $audioLimit · " +
                                "新的在前，满了先丢同类最旧的"
                        } else {
                            val kind = filter
                            val used = counts[kind] ?: 0
                            "${kindLabelOf(kind)} $used / ${limitOf(kind)} 份 · 新的在前，满了先丢同类最旧的"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    if (shown.isEmpty()) {
                        Text(
                            text = if (images.isEmpty()) {
                                "这一轮还没有媒体附件。让模型用「查看媒体」把文件加进来，" +
                                    "或者在聊天页发一张图 / 一段视频。"
                            } else {
                                "这一类现在是空的：上面那排能切回「全部」。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    val rows = loaded
                    if (rows == null && shown.isNotEmpty()) {
                        Text(
                            text = "读图…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    rows?.filter { (image, _) -> filter == "all" || image.kind == filter }
                        ?.forEach { (image, bitmap) ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "上下文里的图片",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .size(width = 56.dp, height = 56.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(width = 56.dp, height = 56.dp)
                                        .background(
                                            MaterialTheme.colorScheme.surfaceContainerHigh,
                                            RoundedCornerShape(8.dp),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = image.kindLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    text = "#${orderOf[image.id] ?: 0} · ${image.kindLabel} · " +
                                    imageBytesLabel(image.bytes) + " · " +
                                    image.mime.ifBlank { "格式不明" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = image.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Text(
                                text = "移出",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .clickable { onRemove(image.id) }
                                    .padding(horizontal = 10.dp, vertical = 14.dp),
                            )
                        }
                    }
                    Text(
                        text = "移出只是下一轮不再带它：原图还在那条消息里，文件也没删。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                }
            }
            if (images.isNotEmpty()) {
                Text(
                    text = "清空这一轮的其他模态",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(onClick = onClear)
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }
}

/**
 * 「＋」面板（D303）：上面一排格子（一行最多三个，最后一行不满就居中），下面是带右侧值的行。
 *
 * 格子按住时底色渐变到灰：按下这个动作在这张面板里没有别的地方能看出来（没有涟漪、没有按下去的移位），
 * 而用户要的正是"按住的时候越来越深，一直到那个深度"。
 */
@Composable
internal fun AddSheet(
    lorebookValue: String,
    compressLabel: String?,
    onCompress: () -> Unit,
    onPickFiles: () -> Unit,
    onPickImages: () -> Unit,
    onPickVideo: () -> Unit,
    /** 拍一张（D518）：走系统相机，不需要相机权限。 */
    onTakePhoto: () -> Unit,
    /** 录一段（D519）：第一次按会先要麦克风权限。 */
    onRecord: () -> Unit,
    onHint: (String) -> Unit,
    /** 语音转写那一行右边写什么（配了就是模型名，没配是「还没配」）。 */
    asrLabel: String,
    onAsr: () -> Unit,
    onOpenLorebook: () -> Unit,
    /** 进「技能」那一页（D444）。与设置 → 应用设置 → 技能是同一屏。 */
    onOpenSkills: () -> Unit,
    /** 「独特功能」（D576）：只对**这一条会话**生效的那几项设置。 */
    onOpenUnique: () -> Unit,
    onDismiss: () -> Unit,
) {
    SheetFrame(title = "添加", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 10.dp)) {
            val tiles = listOf(
                Triple(ActionIcons.Camera, "拍照") { onTakePhoto() },
                Triple(ActionIcons.Image, "照片") { onPickImages() },
                Triple(ActionIcons.Paperclip, "上传文件") { onPickFiles() },
                Triple(ActionIcons.Video, "视频") { onPickVideo() },
                Triple(ActionIcons.Mic, "录一段") { onRecord() },
            )
            tiles.chunked(3).forEach { row ->
                // 末行不满时，每个格子的**中心**要落在上一排相邻两个格子的中心之间：
                // 两格就用 0.5 的边距（总权重 3，格子中心正好在 1/3 与 2/3），一格用 1（居中）。
                val side = if (row.size == 2) 0.5f else 1f
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (row.size < 3) Spacer(Modifier.weight(side))
                    row.forEach { (icon, label, action) ->
                        Box(modifier = Modifier.weight(1f)) {
                            AddTile(icon = icon, label = label, onClick = action)
                        }
                    }
                    if (row.size < 3) Spacer(Modifier.weight(side))
                }
            }
            RowDivider(leading = 20.dp)
            // 技能（D444）：这一行原来写的是「技能待接（P5.5）」，而 `SkillsScreen` 早就
            // 是活的（设置 → 应用设置 → 技能也是同一屏）。一个假入口比没有更坏。
            // 现在两处打开的是同一页，说明文字也照实写：进上下文的是 name + description。
            AddRow(ActionIcons.GitBranch, "技能", "按需读取", onClick = onOpenSkills)
            if (compressLabel != null) {
                RowDivider(leading = 20.dp)
                AddRow(ActionIcons.RotateCcw, "上下文管理", compressLabel) { onCompress() }
            }
            RowDivider(leading = 20.dp)
            // 语音转写（D528）：这一行原来什么都没有——录完的音频只能靠"让模型整段听"，
            // 而那条路只有少数模型吃、按 token 计费、长音频很贵。配了这一行就换成转写。
            AddRow(ActionIcons.Mic, "语音转写", asrLabel) { onAsr() }
            RowDivider(leading = 20.dp)
            AddRow(ActionIcons.Database, "世界书", lorebookValue) { onOpenLorebook() }
            RowDivider(leading = 20.dp)
            // 独特功能（D576）：这一页改的每一项都是**这一条会话**的——
            // 与设置页里的同名项是两层，所以入口放在「＋」里、贴着会话。
            AddRow(ActionIcons.Puzzle, "独特功能", "跟随会话") { onOpenUnique() }
        }
    }
}

@Composable
internal fun AddTile(icon: ImageVector, label: String, onClick: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val depth by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "add-tile",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f * depth))
            .clickable(interactionSource = interactions, indication = null, onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun AddRow(icon: ImageVector, label: String, value: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(start = 14.dp),
        )
        if (value != null) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            Text(
                text = "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 压缩上下文（D305）。
 *
 * 三步都在这一层里：先算切点（plan，不调模型）→ 用户按「开始压缩」→ 跑完给结果。
 * 中间那一步**不能省**：压缩会永久移走一段历史，先让他看清"移走哪一段、留多少"再按。
 *
 * 跑的时候没有百分比：模型在写草稿，往返几次只有它自己知道。给的是已用秒数与"它还在跑"，
 * 比编一个 30% → 70% 的进度条诚实。
 */
@Composable
internal fun CompressSheet(
    databasePath: String,
    sessionId: String,
    provider: ProviderEntry?,
    modelId: String,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<JSONObject?>(null) }
    var planError by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }
    var seconds by remember { mutableStateOf(0) }
    var result by remember { mutableStateOf<JSONObject?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    // 「压缩」这个角色指定了模型就用它，否则用当前对话的模型（D306）。
    var roleTarget by remember { mutableStateOf<Pair<ProviderEntry, String>?>(null) }

    LaunchedEffect(sessionId) {
        val target = RoleRunner.target(context, databasePath, ModelRole.Compress)
        roleTarget = target
        // 切点按"真的要跑的那一个模型"算（D494）：压缩角色指定了模型就用它。
        CompressRunner.plan(context, databasePath, sessionId, target?.second ?: modelId).fold(
            onSuccess = { plan = it },
            onFailure = { planError = it.message },
        )
    }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        while (true) {
            delay(1000)
            seconds += 1
        }
    }

    SheetFrame(title = "压缩上下文", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            val done = result
            when {
                done != null -> {
                    Text(
                        text = buildString {
                            append("归档 ${done.optInt("archived")} 条 · ")
                            append("摘要 ${done.optInt("summary_chars")} 字")
                            val used = done.optLong("elapsed_ms") / 1000
                            append(" · 用了 ${used} 秒")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (done.optBoolean("forced")) {
                            "模型没交出可用摘要，这一份是确定性兜底拼的（准确，但不是它写的）"
                        } else {
                            "模型写的摘要，已过覆盖率校验"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (done.optBoolean("forced")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        text = done.optString("coverage"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    ) {
                        Text(
                            text = done.optString("summary"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 18.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        ChipButton("收起", primary = true, onClick = onDismiss)
                    }
                }
                running -> {
                    Text(
                        text = "正在压缩…已 $seconds 秒",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "模型在写草稿，往返几次只有它自己知道；这一段不要退出应用。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                else -> {
                    val ready = plan
                    Text(
                        text = when {
                            planError != null -> "这只会话现在压不了：$planError"
                            ready == null -> "正在算切点…"
                            else -> "将移走 ${ready.optInt("above_units")} 条（切在第 " +
                                "${ready.optLong("cut_after_seq")} 条之后），" +
                                "窗口里保留最近约 ${ready.optInt("keep_recent")} token 的原文。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (planError != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    Text(
                        text = "用 ${
                            roleTarget?.second ?: modelId.ifBlank { "当前对话模型" }
                        } 来写这份摘要${if (roleTarget != null) "（模型 → 压缩 里指定的）" else ""}。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        text = "移走的消息不会删：它们进归档，摘要放在窗口最前面。" +
                            "压完这一条会话的历史就短了，撤回要自己动手。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    val text = failure
                    if (text != null) {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 18.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        ChipButton("取消", primary = false, onClick = onDismiss)
                        Spacer(Modifier.width(8.dp))
                        val useProvider = roleTarget?.first ?: provider
                        val useModel = roleTarget?.second ?: modelId
                        ChipButton(
                            label = "开始压缩",
                            primary = true,
                            enabled = ready != null && useProvider != null && !running,
                            onClick = {
                                if (useProvider == null) {
                                    failure = "当前对话没有可用的供应商配置"
                                    return@ChipButton
                                }
                                running = true
                                seconds = 0
                                failure = null
                                scope.launch {
                                    CompressRunner.run(
                                        context = context,
                                        databasePath = databasePath,
                                        sessionId = sessionId,
                                        provider = useProvider,
                                        modelId = useModel,
                                        keepRecent = ready?.optInt("keep_recent") ?: CompressRunner.KEEP_RECENT,
                                    ).fold(
                                        onSuccess = {
                                            running = false
                                            result = it
                                            onDone()
                                        },
                                        onFailure = {
                                            running = false
                                            failure = it.message
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 一次旁路翻译的结果（D306）。不落库：看完就没了，要留就复制。 */
internal data class TranslateResult(val source: String, val text: String)

/**
 * 压缩那一条线的详情（D324）：摘要正文 + 还原。
 *
 * 为什么还原放在这里而不是"再压一次"：压缩只画线、不删原文，删线就是还原——
 * 这是这条链路上唯一一个**能撤回**的动作，藏起来等于告诉用户"压下去就别想了"。
 */
@Composable
internal fun CompactedSheet(
    databasePath: String,
    covered: Int,
    summary: String?,
    dividerId: String?,
    onRestored: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    SheetFrame(title = "清除上下文", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Text(
                text = "线上 $covered 条已移走 · 摘要 ${summary?.length ?: 0} 字",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (summary == null) {
                Text(
                    text = "摘要取不回来了（归档里那条不在了）。还原之后整段历史重新进请求。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                ) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            val text = failure
            if (text != null) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                if (!confirming) {
                    ChipButton("收起", primary = true, onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    ChipButton(
                        label = "还原",
                        primary = false,
                        enabled = dividerId != null && !busy,
                        onClick = { confirming = true },
                    )
                } else {
                    ChipButton("算了", primary = false, onClick = { confirming = false })
                    Spacer(Modifier.width(8.dp))
                    ChipButton(
                        label = if (busy) "还原中…" else "确定还原",
                        primary = true,
                        enabled = !busy,
                        onClick = {
                            val id = dividerId
                            if (id != null) {
                                busy = true
                                failure = null
                                scope.launch {
                                    ChatRepository.deleteDivider(databasePath, id).fold(
                                        onSuccess = { onRestored() },
                                        onFailure = {
                                            failure = it.message ?: "还原失败"
                                            busy = false
                                            confirming = false
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
            }
            if (confirming) {
                Text(
                    text = "原文一条都没删。删掉这条线，上面 $covered 条重新进请求。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 18.dp),
                )
            } else {
                Spacer(Modifier.height(18.dp))
            }
        }
    }
}

