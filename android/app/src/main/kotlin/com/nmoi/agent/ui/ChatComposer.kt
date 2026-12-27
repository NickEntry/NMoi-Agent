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
import androidx.compose.runtime.State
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
 * 聊天页的输入区（D603，GitHub issue #3 的最后一步的第二刀）。
 *
 * 从 ChatScreen.kt 搬出来的第二组：`Composer`（输入岛）、`SendStopButton`、
 * `messageSheetItems`（长按菜单）、`NativeEditText`（原生输入框的 Compose 包装）。
 * 签名一个字没改；`Composer` / `NativeEditText` / `messageSheetItems` 改 `internal`
 * 供 ChatScreen 调用，其余仍是本文件的私有件。
 */
/**
 * 输入岛。
 *
 * 形状（圆角 24 的整条输入区、圆形的发送键）是聊天软件的通行做法：
 * 手指落在屏幕底部中间，不看也能点准。左边**没有**假附件按钮——附件管线没接，
 * 摆一个点了没反应的图标比不摆更糟。
 *
 * 长按发送键 = 存为助手消息：这条留着是因为还没有模型可发，
 * 只有"能往库里写两侧"才验得了气泡形状。等 `nmoi_turn_run_json` 接上，这个手势就删掉。
 */
@Composable
internal fun Composer(
    /** 草稿那份状态原样递进来：只有输入框与发送键读它，整页不跟着每一下敲字重组。 */
    draft: State<String>,
    onDraftChange: (String) -> Unit,
    notice: String?,
    canSend: Boolean,
    busy: Boolean,
    /** 已经请求停止、这一轮还没真的收尾：按钮灰着，别让他连点（2026-11-06 用户）。 */
    stopping: Boolean = false,
    unsaved: Boolean,
    onHint: (String) -> Unit,
    onModel: () -> Unit,
    onThinking: () -> Unit,
    thinkingLabel: String,
    /** 速度那一档的显示名（D402）：`跟随默认` / `priority (优先)`。 */
    speedLabel: String = "跟随默认",
    /** 思考档位的 wire 值：图标底下那行英文缩写用它（`min` / `mid`）。 */
    thinkingWire: String = "auto",
    /**
     * 助手那份配置读到了没有（D414）：读到之前不画仪表盘与星图。
     *
     * 不这么做的话，第一帧画的是默认值（auto），库读回来才跳成真正的档位——
     * 用户看到的是图标闪一下。
     */
    thinkingReady: Boolean = false,
    /** 图标底下那圈星（D402）：标准档是 [StarSpecs.NONE]。 */
    starSpec: StarSpec = StarSpecs.NONE,
    onEditTextReady: (EditText) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    /** 两种中断（D323）：索引待补几条、有没有没说完的那一条。 */
    interrupts: Interrupts = Interrupts(),
    /** 点「续话」：接上没说完的那一条。`null` = 现在没有可接的（或它不可重试）。 */
    onContinueStalled: (() -> Unit)? = null,
    /** 长按菜单里进"发送队列"那一层（用户 2026-10-31 指定的入口）。 */
    onQueue: () -> Unit,
    queued: Int,
    /**
     * 长按菜单里进"待办清单"那一层（D544）。
     *
     * `null` = 这一屏不接（预览里挂的）。`todoPending` 只用来在那一行右边写"还剩几条"，
     * 判据不在这儿——条数由 core 那一份清单数出来，界面只显示。
     */
    onTodo: (() -> Unit)? = null,
    todoPending: Int = 0,
    onSaveAssistant: () -> Unit,
    onSaveUser: () -> Unit,
    /** 这条会话的托管状态（D541）：`null` = 没开。长按菜单按它决定露不露「停止托管」。 */
    watch: Watch.Session? = null,
    onWatch: (Watch.Mode) -> Unit = {},
    onWatchStop: () -> Unit = {},
    /** 待发的图片（D208）：输入框上方那排缩略图。 */
    pending: List<PendingImage>,
    onRemovePending: (Int) -> Unit,
    /** 待发的文件（D304）：输入框上方那排文件条。 */
    pendingFiles: List<PendingFile> = emptyList(),
    /**
     * 正在录音（D519）：已经录了多少秒；`null` = 没在录。
     *
     * 摆成"秒数而不是布尔"是因为这一条要**一直看得见**：用户在对着麦克风说话，
     * 屏幕上得有一个东西告诉他"在录、录了多久、最多多久"。
     */
    recordSeconds: Int? = null,
    onStopRecording: () -> Unit = {},
    onCancelRecording: () -> Unit = {},
    /** 聊天建议（D306）：点一下填进输入框，不直接发。 */
    suggestions: List<String> = emptyList(),
    onRemoveFile: (Int) -> Unit = {},
    onPickFiles: () -> Unit = {},
    /** 「＋ → 视频」选完之后走这条（D535）：与「上传文件」分开，因为视频要量时长。 */
    onPickVideo: () -> Unit = {},
    /** 「工具」面板（D271）：这一条会话绑哪个工作区。 */
    onTools: () -> Unit = {},
    /** 「对话文件」面板（D393）：附件 / 输出 / 工作区。 */
    onFiles: () -> Unit = {},
    /** 「＋」面板：附件入口。 */
    onPlus: () -> Unit,
    /**
     * 录音（D536 收尾）：输入岛那颗麦克风直接开录，与「＋ → 录一段」同一个动作。
     *
     * 从前这颗写的是「语音识别待接：ASR（未排期）」——而 ASR 在 D528 就落地了、
     * 「＋」里那一格也真的能录。一个点得动却什么都不做的入口，比没有更坏。
     */
    onRecord: () -> Unit = {},
    /** 「网络搜索」那一层（D520）。 */
    onSearch: () -> Unit = {},
    /**
     * 搜索配成了什么样（D544）：`null` = 没配。
     *
     * 只用于把那颗放大镜画对（颜色 + 读屏文案），不参与开与关——
     * 没配也能点开面板去配。
     */
    searchLabel: String? = null,
    /** `false` = 这个模型明确不收图（灰掉「图片」那一项并给原因）。 */
    imageCapability: Boolean?,
    /** 这一轮上下文里已经有几份媒体（D248）：`View-Media` 拉进来的那些。 */
    contextImageCount: Int = 0,
    contextImageLimit: Int = 12,
    onOpenContextImages: () -> Unit = {},
    /**
     * 托管正在跑（D544）：那一行"托管中 · 还剩 N 条 · 已用 X/Y token"。
     *
     * 从前只有暂停卡——托管跑着的时候屏幕上没有任何一行说它开着，
     * `WatchRunningRow` 写完就零引用（类型 1）。它和暂停卡是一对：
     * 一个"它还在动"，一个"它停了等你"。
     *
     * `null` = 没开，或者已经停了（停了由暂停卡说，这里不重复）。
     */
    watchRunning: Watch.Session? = null,
    watchPending: Int = 0,
) {
    Column {
        // 托管那一条放在最上面：它是"这个会话现在自己在跑"的唯一线索，
        // 而输入框底下那行小字在长会话里会被手指挡住。
        watchRunning?.let { WatchRunningRow(session = it, pending = watchPending) }
        if (notice != null) {
            Text(
                text = notice,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
            )
        }

        // 中断标记（D323）：只报状态，不解释。索引那一项会**自己消掉**（下次请求先补），
        // 没说完那一项要续话才消——所以只有它带一个动作。
        if (!interrupts.isEmpty) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = buildString {
                        if (interrupts.summaries > 0) append("索引待补 ${interrupts.summaries} 段")
                        if (interrupts.summaries > 0 && interrupts.incomplete.isNotEmpty()) append(" · ")
                        if (interrupts.incomplete.isNotEmpty()) append("有 ${interrupts.incomplete.size} 条没说完")
                        if (interrupts.incomplete.isNotEmpty() && onContinueStalled != null) {
                            append(" · 续话可接着写")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (onContinueStalled != null) {
                    ChipButton("续话", primary = false) { onContinueStalled() }
                }
            }
        }

        // 形状照 PLAN §3.12（也是 kelivo 那一套）：**输入框 + 底部一行图标按钮**。
        // 左：模型 / 搜索 / 思考 / 工具；右：＋菜单 / 语音 / 发送（生成中变停止，同一按钮换形态）。
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            // 输入框本身的页边距：8 太贴屏幕边了，给 16。
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp),
        ) {
            Column(modifier = Modifier.padding(top = 6.dp, bottom = 6.dp)) {
                if (recordSeconds != null) {
                    val recordLabel = AudioRecorder.mmss(recordSeconds)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 红点 + 秒数：正在录这件事要在屏幕上占一个位置，不是只改一行小字。
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error),
                        )
                        Text(
                            text = "录音中 $recordLabel",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                        Text(
                            text = "最长 ${AudioRecorder.MAX_SECONDS / 60} 分钟",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp).weight(1f),
                        )
                        ChipButton("放弃", primary = false) { onCancelRecording() }
                        Spacer(Modifier.width(8.dp))
                        ChipButton("停止", primary = true) { onStopRecording() }
                    }
                }
                if (pending.isNotEmpty()) {
                    PendingImageStrip(images = pending, onRemove = onRemovePending)
                }
                if (pendingFiles.isNotEmpty()) {
                    PendingFileStrip(files = pendingFiles, onRemove = onRemoveFile)
                    // 视频那一行小字（D535）：这一轮带了几段视频、加起来多长。
                    // 用户挑完最想知道的是"这段会不会太贵"，而芯片只有一段一段的时长，
                    // 加起来这个数得有人替他们算。
                    val videos = pendingFiles.filter { it.isVideo }
                    if (videos.isNotEmpty()) {
                        val totalMs = videos.sumOf { it.durationMs }
                        Text(
                            text = buildString {
                                append("这一轮 ${videos.size} 段视频")
                                if (totalMs > 0) append("，共 ${mmssOf(totalMs)}")
                                append("：整段发只有 Gemini 收；其它模型会先抽帧或先转写成文字")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 2.dp),
                        )
                    }
                }
                // 上下文里已经有图（D248）：一行小字 + 入口。没有就不摆——
                // 常驻一行"0 张"等于让人以为哪里坏了。
                if (contextImageCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenContextImages)
                            .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = ActionIcons.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "其他模态 $contextImageCount/$contextImageLimit",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).padding(start = 6.dp),
                        )
                        Icon(
                            imageVector = ActionIcons.ChevronRight,
                            contentDescription = "查看这一轮的其他模态上下文",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                if (suggestions.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        suggestions.forEach { line ->
                            ChipButton(label = line, primary = false) { onDraftChange(line) }
                        }
                    }
                }
                NativeEditText(
                    value = { draft.value },
                    onValueChange = onDraftChange,
                    hint = "说点什么…",
                    modifier = Modifier.fillMaxWidth(),
                    onReady = onEditTextReady,
                )
                // 图标热区 36dp、视觉 18dp 居中，那 18dp 图形离热区左边还有
                // (36-18)/2 = 9dp。要让图标的**视觉**左边落在 20，热区起点给 11。
                // 文字那边是 60：比图标缩进更多（用户 2026-11-24 定的）。
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 六个里还剩五个没接：点一下把"差什么、等哪个阶段"写进上面那行提示。
                    // 不给假开关的意思是"点了要有回应"，不是"不许摆"。
                    // 模型这一颗 0.15x 接上了：和顶部那条模型条开的是同一个面板。
                    IconActionButton(
                        image = ActionIcons.Cpu,
                        description = "模型",
                        onClick = onModel,
                        compact = true,
                    )
                    // 网络搜索（D520）：配过一次就变成"能搜"，没配就打开配的那一层。
                    // 读屏念的是**配了谁**（D544）：只念"已配"的话，用户还得再点进去才知道是那一家。
                    IconActionButton(
                        image = ActionIcons.SearchInput,
                        description = searchLabel?.let { "网络搜索（已配：$it）" } ?: "网络搜索（还没配）",
                        onClick = onSearch,
                        compact = true,
                        // 配了就给主色：一眼看出这颗现在是活的。
                        tint = if (searchLabel != null) MaterialTheme.colorScheme.primary else null,
                    )
                    // 思考强度（D402）：仪表盘 + 底下的星图 + 英文档位名。
                    // 星图表达速度，名字是档位缩写——两个线索都在这一颗按钮上。
                    Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        if (thinkingReady) {
                            StarField(
                                spec = starSpec,
                                modifier = Modifier.align(Alignment.Center),
                                size = 44.dp,
                            )
                        }
                        // 图标本体跟着档位变（环数 = 档位，红针 = 强度）。
                        // 之前这里是固定的 ActionIcons.Gauge，调档位时图标一直不动。
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .pointerInput(Unit) {
                                    detectTapGestures(onTap = { onThinking() })
                                }
                                .semantics {
                                    contentDescription = "思考强度：$thinkingLabel · 速度：$speedLabel"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            // 读到之前画一个同尺寸的占位圈：位置不跳，也不显示错的档位。
                            if (thinkingReady) {
                                // 再上移 1dp（用户 2026-11-24 那张截图里还差一点）。
                                ThinkingGauge(
                                    wire = thinkingWire,
                                    size = 22.dp,
                                    modifier = Modifier.offset(y = (-1).dp),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                                .copy(alpha = 0.12f),
                                        ),
                                )
                            }
                        }
                        if (thinkingReady) Text(
                            text = shortLevelName(thinkingWire),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .offset(y = 8.dp),
                        )
                    }
                    IconActionButton(
                        image = ActionIcons.Wrench,
                        description = "工具",
                        onClick = onTools,
                        compact = true,
                    )
                    // 「对话文件」与「终端」的入口在工具菜单里（D401）：
                    // 用户 2026-11-24 明确"文件页和终端按钮都要在工具菜单里面"。
                    // 这里不再摆第二颗——一个动作两个入口，改一处另一处就成了旧的。
                    Spacer(Modifier.weight(1f))
                    IconActionButton(
                        image = ActionIcons.Plus,
                        description = "＋ 菜单",
                        onClick = onPlus,
                        compact = true,
                    )
                    IconActionButton(
                        image = ActionIcons.Mic,
                        description = "录一段",
                        onClick = onRecord,
                        compact = true,
                    )
                    SendStopButton(
                        canSend = canSend,
                        draft = draft,
                        busy = busy,
                        stopping = stopping,
                        onSend = onSend,
                        onQueue = onQueue,
                        queued = queued,
                        onTodo = onTodo,
                        todoPending = todoPending,
                        onStop = onStop,
                        onSaveAssistant = onSaveAssistant,
                        onSaveUser = onSaveUser,
                        watch = watch,
                        onWatch = onWatch,
                        onWatchStop = onWatchStop,
                    )
                }
            }
        }

        Text(
            text = if (unsaved) {
                "这是还没落库的新会话：第一条消息发出去时才建会话。"
            } else {
                "点 ↑ 发请求；生成中再点一下是停止（停在这一次请求回来之后）。" +
                    "长按 ↑ 可以只保存、不发送。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // 与输入框外边距（16）对齐：这行字在框下面，比框还靠里会显得歪。
            // 底边再抬到 16（D417）：全面屏四角是圆角，贴边太近会被切掉一角。
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 16.dp),
        )
    }
}

/**
 * 发送 / 停止：**同一个按钮换形态**（PLAN §3.12）。
 *
 * - 空闲：↑，草稿非空才亮；
 * - 生成中：方块，点它 = 取消（`turn_cancel`，在下一个回合边界断开，D58 那条代价）；
 * - **长按出菜单**（用户 2026-10-21 定的）：仅保存为助手消息 / 仅保存为用户消息。
 *   这两项走 `append_text`，语义是"先记下来、晚点再发"，**不发请求**。
 */
@Composable
private fun SendStopButton(
    canSend: Boolean,
    draft: State<String>,
    busy: Boolean,
    stopping: Boolean = false,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onQueue: () -> Unit,
    queued: Int,
    /** 长按菜单里进"待办清单"那一层（D544）。`null` = 这一屏不接。 */
    onTodo: (() -> Unit)? = null,
    todoPending: Int = 0,
    onSaveAssistant: () -> Unit,
    onSaveUser: () -> Unit,
    /** 这条会话现在的托管状态（D541）。`null` = 没开。 */
    watch: Watch.Session? = null,
    onWatch: (Watch.Mode) -> Unit = {},
    onWatchStop: () -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    val active = canSend && draft.value.isNotBlank() && !busy
    // 已经请求停止：灰着，直到这一轮真的收尾（`busy` 变 false）。
    // 停止是"停在这一轮之后"，不是立刻断——这段窗口里再点几下都只是重复请求同一次取消。
    val background = when {
        stopping -> MaterialTheme.colorScheme.error
        active || busy -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f)
    }

    Box {
        Box(
            modifier = Modifier
                .size(44.dp)
                .pointerInput(active, busy, stopping) {
                    detectTapGestures(
                        onTap = {
                            when {
                                busy -> onStop()
                                active -> onSend()
                            }
                        },
                        // **生成中也允许长按**：队列窗口正是在"它还在跑"的时候最需要打开
                        // （看排到第几条、要不要插队、要不要删掉）。以前这一下被 `if (!busy)` 挡了。
                        onLongPress = { menuOpen = true },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Surface(shape = CircleShape, color = background, modifier = Modifier.size(36.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (busy) ActionIcons.Square else ActionIcons.ArrowUp,
                        contentDescription = when {
                            stopping -> "急停"
                            busy -> "停止"
                            else -> "发送"
                        },
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = {
                    Text(if (queued > 0) "发送队列（$queued）" else "发送队列")
                },
                onClick = {
                    menuOpen = false
                    onQueue()
                },
            )
            // 待办清单（D544）：**只读**。从前它只存在于库里和托管那条"继续"消息里，
            // 界面上指不出来（违反铁律 ②）。
            if (onTodo != null) {
                DropdownMenuItem(
                    text = {
                        Text(if (todoPending > 0) "待办清单 · 还剩 $todoPending 条" else "待办清单")
                    },
                    onClick = {
                        menuOpen = false
                        onTodo?.invoke()
                    },
                )
            }
            // 托管（D541）：分会话、手动开。两种模式分开列，因为"什么时候停"完全不同。
            DropdownMenuItem(
                text = { Text(if (watch?.mode == Watch.Mode.Task) "任务托管 · 已开" else "任务托管") },
                onClick = {
                    menuOpen = false
                    onWatch(Watch.Mode.Task)
                },
            )
            DropdownMenuItem(
                text = { Text(if (watch?.mode == Watch.Mode.Forever) "无限托管 · 已开" else "无限托管") },
                onClick = {
                    menuOpen = false
                    onWatch(Watch.Mode.Forever)
                },
            )
            if (watch != null) {
                DropdownMenuItem(
                    text = { Text("停止托管") },
                    onClick = {
                        menuOpen = false
                        onWatchStop()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("仅保存为助手消息") },
                onClick = {
                    menuOpen = false
                    onSaveAssistant()
                },
            )
            DropdownMenuItem(
                text = { Text("仅保存为用户消息") },
                onClick = {
                    menuOpen = false
                    onSaveUser()
                },
            )
        }
    }
}

/**
 * 「更多」面板的内容。
 *
 * 顺序照用户 2026-10-24 给的：编辑 / 增强编辑 / 分享 / 选择消息 / 创建分支 / 删除此版本 /
 * 删除所有版本（**只有真的还有其他版本时才出现**）。
 *
 * 创建分支（D512）已经接了：它要现开库复制，所以由调用方拼好一条 `branchItem` 传进来
 * （与「插入上下文分界线」同一种做法）——这一层是纯函数，不开库。
 */
internal fun messageSheetItems(
    message: ChatMessage,
    /** 重试（0.15h）。`null` = 这一条现在没有可重发的东西（比如会话还没落库）。 */
    retryItem: SheetItem? = null,
    /** 续话（D193）。只有列表里最后一条可重试的消息才有。 */
    continueItem: SheetItem? = null,
    onShare: () -> Unit,
    onSelectOnly: () -> Unit,
    onEdit: () -> Unit,
    onOpenEditor: () -> Unit,
    onDeleteThis: () -> Unit,
    onDeleteAll: () -> Unit,
    onTranslate: () -> Unit,
    /**
     * 在这条消息之后插一条「清空上下文」分界线（D445）。`null` = 不给这一项
     * （会话还没落库时没有 seq 可插）。
     */
    insertDividerItem: SheetItem? = null,
    /**
     * 从这条消息分叉（D512）。`null` = 不给这一项（会话还没落库时没有消息 id 可切）。
     */
    branchItem: SheetItem? = null,
): List<SheetItem> {
    val items = mutableListOf(
        // 翻译（D306）：旁路跑一次，结果只在弹层里看，不落库（D158 的理由）。
        SheetItem(
            label = "翻译这条",
            icon = ActionIcons.Languages,
            onClick = onTranslate,
        ),
        // 重试 / 续话排在最前：它们是对这一条最常见的动作，也是仅有的两条会真的再发请求的。
        *listOfNotNull(retryItem, continueItem).toTypedArray(),
        // 「编辑」是**这一版正文**的行内编辑（改的是当前显示的那一份）；
        // 「编辑整条消息」是整页的块编辑器。两个都叫"编辑"分不出谁是谁，所以前一个写"正文"。
        SheetItem(
            label = "编辑正文",
            icon = ActionIcons.Pencil,
            onClick = onEdit,
        ),
        // D177：增强编辑 = **用户手动改整条消息的块**（正文 / 思考 / 工具参数），整页编辑、点保存落库。
        // 模型改消息走工具调用（`edit_unit`，0.14y 叫 `edit_message`），不在这张表里。
        //
        // 「整条消息」这四个字是用户 2026-11-26 定的：一次编辑的范围就是**屏幕上那一个红框**
        // （工具块 + 正文），不是框里那段正文。所以页头写清"整轮 N 条消息"，
        // 别让"编辑整条消息"看起来像"编辑正文"的另一种叫法。
        //
        // 入口走 `onEditMessage`（MainActivity 那边 push `Route.MessageEdit`）。
        // 以前这里接的是旧的"问模型改"弹窗：那个入口在 0.14x 之后就没有意义了，
        // 而且它让整页编辑器**在真机上一个入口都没有**（2026-10-29 找出来的）。
        SheetItem(
            label = "编辑整条消息",
            icon = ActionIcons.Wrench,
            onClick = onOpenEditor,
        ),
        SheetItem(
            label = "分享",
            icon = ActionIcons.Share2,
            onClick = onShare,
        ),
        SheetItem(
            label = "选择消息",
            icon = ActionIcons.Check,
            onClick = onSelectOnly,
        ),
        *listOfNotNull(branchItem).toTypedArray(),
        *listOfNotNull(insertDividerItem).toTypedArray(),
    )
    // 多版：两个都给。只有一版：只给"删除所有版本"——它是**清空版本记录**
    // （连这一版一起删、正文不动，D151），所以单版也能用。
    //
    // 「删除此版本」只在多版时出现，这是**故意**的，不是没做完：
    // 删到零版在语义上等于"这条消息没有了"，而那是另一个动词（「删除这条消息」）。
    // 存储层也是这么判的——`delete_message_version` 在 `count <= 1` 时直接拒绝，
    // 理由写的是"删了就等于删消息（用「删除这条消息」）"。
    // 两个动词各自只在自己讲得通的时候出现，比一个动词悄悄干另一件事好。
    if (message.versionCount > 1) {
        items += SheetItem(
            label = "删除此版本",
            icon = ActionIcons.Trash2,
            onClick = onDeleteThis,
        )
    }
    // 这一项删的是**整条消息**（正文连所有版本一起没，D152）：只要有消息就给，不限版本数。
    // "含所有版本"这句不写在标签里（菜单一行只放短标签），确认卡里会写清删掉什么。
    items += SheetItem(
        label = "删除这条消息",
        icon = ActionIcons.Trash2,
        onClick = onDeleteAll,
    )
    return items
}

/**
 * 原生 `EditText` 塞进 Compose。三处要留神：
 * - **别在 `update` 里无脑 `setText`**：中文输入法还在组字时改内容会把候选打断。
 *   只在外部值真的变了、且与控件当前文本不同才写。
 * - 背景置空、padding 交给外层 Surface，否则会看到两层圆角。
 * - `maxLines` 给 6、`heightIn` 给下限：一行时不能塌成一条缝。
 */
@Composable
internal fun NativeEditText(
    value: () -> String,
    onValueChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    onReady: (EditText) -> Unit = {},
) {
    // 文字色跟着主题走：写死深色主题的两支颜色，换到浅色就是"浅灰字压白底"，读不出来。
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    AndroidView(
        modifier = modifier.heightIn(min = 44.dp),
        factory = { context ->
            EditText(context).apply {
                background = null
                setTextColor(textColor)
                setHintTextColor(hintColor)
                this.hint = hint
                textSize = 16f
                maxLines = 6
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_ACTION_NONE
                // 左右各 60：48 还是窄（用户 2026-11-24 第二次提"还窄"）。
                // 这个数只影响文字，与下面那排图标的 20 是两件事。
                setPadding(60, 22, 60, 18)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // 光标跟着主题走；不设的话某些 ROM 上是纯黑，深色底看不见。
                    textCursorDrawable = null
                }
                onReady(this)
                addTextChangedListener(
                    object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                        override fun afterTextChanged(s: android.text.Editable?) {
                            onValueChange(s?.toString().orEmpty())
                        }
                    },
                )
            }
        },
        update = { editText ->
            // factory 只跑一次：主题在运行中切换时，颜色要在这里跟上来，
            // 否则从浅色切回深色，输入框还是白底黑字的旧色。
            editText.setTextColor(textColor)
            editText.setHintTextColor(hintColor)
            val current = value()
            if (editText.text?.toString() != current) {
                if (current.isEmpty()) {
                    // **原地清空**，不要 `setText("")`：那会把 Editable 换成一个新对象，
                    // 而输入法还连着旧的——之后敲的字进不了这个框，`afterTextChanged`
                    // 也不再触发。真机上的"保存一次之后再也发不出去、提示先写点什么"
                    // 就是这个：界面看着有字，`draft` 一直是空串。
                    editText.text?.clear()
                } else {
                    editText.setText(current)
                    editText.setSelection(current.length)
                }
            }
        },
    )
}
