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
 * 聊天页——**这一页就是主页**（D125）。
 *
 * 消息区的形状照 D129（2026-10-24 用户按截图重新定的）：
 *
 * - **用户**：右侧。上面一行是「名字 + 时间 + 头像」，下面是气泡（`primaryContainer`、圆角 16），
 *   气泡下面一排动作（复制 / 重新生成 / 编辑 / 更多）。
 * - **助手**：左侧。**没有气泡**——头像 + 名字 + 时间，正文直接铺在背景上，
 *   走 [MarkdownBody] 渲染。思考块与工具卡在这里仍然是卡片（它们是"过程"，不是"回答"）。
 * - **长按 = 进入选择模式**（不是复制）：整行泛出选中底色，顶部换成选择条，
 *   可以逐条点选，然后复制。删除也在选择条里（`delete` 的 FFI 早就有了）。
 *
 * 名字与头像仍是占位（写死「我」/「助手」+ 首字母圆标）：助手页（D174）已经有了、
 * 能改名，但 `Assistant` 上还没有头像字节，所以这里不按名字取头像。
 * 名字这一块要等头像存储（D140）接上，那时两处一起换。
 */
@Composable
internal fun ChatScreen(
    title: String,
    sessionId: String?,
    drawerOpen: Boolean,
    onOpenDrawer: () -> Unit,
    onCreateSession: suspend () -> String?,
    onNewChat: () -> Unit,
    /**
     * 空白会话里拨的工作区（用户 2026-11-10）：还没落库，先放在内存里。
     * 会话落库的那一刻由建会话的那一侧写进去；切走就丢。
     */
    draftWorkspace: String? = null,
    onDraftWorkspace: (String?) -> Unit = {},
    /**
     * 助手换了就变（D174）：用户切了助手之后，这一页顶部的模型条必须跟着换。
     *
     * 为什么不能只靠 `sessionId`：切换助手时如果本来就停在一个空白会话上，
     * `sessionId` 一直是 null，那个 `LaunchedEffect` 不会重跑——于是顶部还写着上一个助手的模型，
     * 而下一句话已经发给新的那个。这就是"看到的和发出去的不是同一个"。
     */
    assistantKey: Int = 0,
    /** 进"编辑消息"整页（D177）。没给就退回到旧的行为（弹输入框问模型）。 */
    onEditMessage: ((String) -> Unit)? = null,
    /**
     * 外部要求重读（比如"编辑消息"存完了）。**不能只靠内部 `reloadKey`**：
     * 那个只有本页自己发起的动作才会加一，从别的页面回来时它没变，消息区就不会重画。
     */
    externalReload: Int = 0,
    /** 长按模型选择里的一行 → 去改这个模型（D209）。 */
    onEditModel: ((providerId: String, modelId: String) -> Unit)? = null,
    /** 长按模型选择里的供应商组头 → 去改这个供应商。 */
    onEditProvider: ((providerId: String) -> Unit)? = null,
    /** 会话标题还是默认值时，用「标题总结」那个角色起一个（D306）；起好了往外说一声。 */
    onRenamed: (String) -> Unit = {},
    /** 默认标题的字面量：等于它才自动起名，用户改过的标题不动。 */
    defaultTitle: String = "新会话",
    /**
     * 终端入口**只有工具面板里那一行**（`onOpenTerminal(id)`）。
     *
     * 这里原来还有一个 `onTerminal: () -> Unit`，一路传到 `Composer`，而 `Composer`
     * 的函数体里一次都没用它、`MainActivity` 也从没传过——一个点了不动的空参数。
     * 用户 2026-11-24 明确"文件页和终端按钮都要在工具菜单里面"，所以入口就那一个。
     */
    /** 从工具菜单里打开某个工作区的文件页（D401）。 */
    onOpenFiles: (String) -> Unit = {},
    /** 从工具菜单里打开某个工作区的终端（D401）。 */
    onOpenTerminal: (String) -> Unit = {},
    /** 从工具菜单里进隔离环境页（D401）。 */
    onOpenEnvir: () -> Unit = {},
    /** 从「＋」面板进「技能」那一页（D444）：与设置 → 应用设置 → 技能是同一屏。 */
    onOpenSkills: () -> Unit = {},
    /** 从工具菜单的工作区那一行进「设置 → 工具与工作区 → 工作区 → 这一个」（D403）。 */
    onOpenWorkspacePage: (String) -> Unit = {},
    /** 从工具菜单的 MCP 那一组进服务器列表（D505）。 */
    onOpenMcp: () -> Unit = {},
    /** 从工具菜单里点一台 MCP 服务器：直接进它的编辑页（`id == null` = 新建）。 */
    onOpenMcpEdit: (String?) -> Unit = {},
    /** 分叉出来的会话（D512）：`(会话 id, 标题)`，压一层新页面过去。 */
    onOpenBranch: (String, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    // 草稿按会话存（0.15b）：切走再切回来，那半句还在。空白会话也有自己的桶。
    val draftKey = sessionId ?: DraftStore.NEW_DRAFT_KEY
    // **这个状态对象必须跨会话稳定**（D210）。原生输入框的 `TextWatcher` 在 factory 里
    // 只绑一次，它写的就是这个 `MutableState`；以前写成 `remember(draftKey)`，切会话
    // （包括"首次保存时新建会话"）会换一个新对象，之后敲的字全写进旧对象——
    // 发送键永远是灰的，而"仅保存"因为读的是屏幕上那一份，照样能用。
    var draft by remember { mutableStateOf(DraftStore.load(context, draftKey)) }
    // 换会话时才重新装载草稿；状态对象本身不换。
    LaunchedEffect(draftKey) { draft = DraftStore.load(context, draftKey) }
    // 打一个字存一次（`apply()` 是异步落盘，不卡输入）。空草稿会被 `save` 删键，
    // 抽屉里那一行"草稿"标记才不会一直亮着。
    LaunchedEffect(draft, draftKey) { DraftStore.save(context, draftKey, draft) }

    val scope = rememberCoroutineScope()
    // 存完一条要重读：`produceState` 只有 key 变了才会重跑，所以用它当"刷新一下"。
    var reloadKey by remember { mutableStateOf(0) }
    // 压缩那一条线的详情（D324）：压过之后整段历史不再进请求，用户得能看见、也得能撤回。
    var showCompacted by remember(sessionId) { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 朗读（D503）：**切会话要打断并复位**。播放器只有一份（`ReadAloud`），
    // 不清的话上一场的声音会跟着进新会话，而那个位置是"另一个人的消息"。
    LaunchedEffect(sessionId) {
        ReadAloud.stop()
        ReadAloud.attach(scope)
    }
    // 朗读失败（没配语音 / 端点拒了）在消息区上方给一行，不弹窗：
    // 失败的原因通常是一句话（"还没选文字转语音"），弹窗之后还要再点一次关。
    LaunchedEffect(ReadAloud.problem) {
        ReadAloud.problem?.let { message ->
            notice = message
            ReadAloud.clearProblem()
        }
    }
    // 提示"上一轮还没结束"）。原来 `remember {}` 不带 key，切会话时这个状态跟着上一场
    // 留在原地，于是新会话一进来就是 busy。
    var busy by remember(sessionId) {
        mutableStateOf(sessionId != null && GeneratingTracker.isRunning(sessionId))
    }
    // 刚发出去的那句话：**先进消息区**（用户 2026-10-27："发送的时候先把消息推到消息框"），
    // 输入框当场清空。这一条不进库、也不算"已存"——库里有没有得等这一轮收尾后现读。
    var pending by remember { mutableStateOf<PendingSend?>(null) }
    // "这一轮正在等模型"——只给消息区那个"正在生成…"占位用（`busy` 还管别的事）。
    //
    // 初值从 `GeneratingTracker` 取（0.15c）：切走再切回来时，那一轮其实还在跑，
    // 而这里的 state 已经随重组回到初值了。写成 `remember(sessionId)` 才跟着会话换。
    // 这一轮已经收到的正文/思考（0.15ah）。**只用于画**：一轮结束以落库结果为准，
    // 免得"流里画的和库里存的"两套东西对不上（铁律①）。
    var live by remember(sessionId) { mutableStateOf<LiveReply?>(null) }
    // 关掉一条正在跑的工具调用（0.15ak）。**先改屏幕上那一行再发请求**：
    // 点了之后立刻变「已请求关闭」，等 native 杀完、结果回来时整块被库里那份替掉。
    // 反过来（等 native 回了再改）会出现"点了没反应"——而这条命令可能要跑几十秒。
    val cancelCall: (String) -> Unit = { callId ->
        live = live?.let { reply ->
            reply.copy(
                calls = reply.calls.map { call ->
                    if (call.callId == callId) call.copy(cancelled = true) else call
                },
            )
        }
        val target = sessionId
        if (target != null) {
            scope.launch {
                val result = NmoiFfi.toolCancel(target, callId)
                // 点晚了一拍：那条调用已经结束了。说一句，别留一个永远转着的"已请求关闭"。
                if (result.isSuccess && result.getOrNull()?.optBoolean("found") == false) {
                    notice = "那条调用已经结束了"
                }
            }
        }
    }
    // 工具块点开的那一条（D243）：半屏弹窗，不在聊天页里就地展开。
    var toolSheet by remember(sessionId) { mutableStateOf<ToolSheetTarget?>(null) }
    // 变更面板（D381 / D383）：点一个芯片 → 详情；点 `+N` → 整页。
    // 两个都按会话重置——切走时不该跟着过去。
    var changeSheet by remember(sessionId) { mutableStateOf<ChangeRow?>(null) }
    var changeListOpen by remember(sessionId) { mutableStateOf<List<ChangeRow>?>(null) }
    var missingHint by remember(sessionId) { mutableStateOf<String?>(null) }
    // 在等回答的那条命令（D329）。**只存这一拍的副本**：它在等，屏幕上也该写着"在等"。
    var commandAsk by remember(sessionId) { mutableStateOf<CommandAsk?>(null) }
    // 正在跑的那条调用点开的弹窗（0.15ak）。**只存 id**：对象是这一拍的副本，
    // 而秒数每 100 ms 在变——存对象的话弹窗里的时间会冻在点开那一刻。
    // 这一轮的上下文媒体（D248）：`View-Media` 拉进来的那些。界面只读它、只能移出。
    var contextImages by remember(sessionId) { mutableStateOf(listOf<ContextImageRow>()) }
    var contextImagesOpen by remember(sessionId) { mutableStateOf(false) }
    // 收尾之后还要等一次重读：库里那份到了才把内存里这条换掉，否则气泡会闪一下。
    var settling by remember(sessionId) { mutableStateOf(false) }
    // 已经请求停止、这一轮还没真的收尾（2026-11-06 用户）：停止键灰着，别让他连点。
    // 判据是"这一轮还在不在跑"，不是"点过没有"——收尾（`busy` 变 false）就恢复。
    var stopping by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(busy) {
        if (!busy) stopping = false
    }
    // 重试落在哪条消息上（D227）：这一轮的部分正文**就地**画在它身上，不再在底部另起一个
    // 「助手 / 正在生成…」的块。`null` = 这一轮不是重试，或者目标为空（结果会落成新消息）。
    var regenTarget by remember(sessionId) { mutableStateOf<String?>(null) }
    // 这一轮是"只换这一条"（D284）：只藏目标那一条、正文就画在它自己的位置上，
    // 后面的消息一条都不动。整轮替换时仍然是"整轮不画 + 底部画"（D263）。
    var regenInPlace by remember(sessionId) { mutableStateOf(false) }
    // 重试失败 → 三选一（D228）。它决定库里留下哪一版，所以是"必须处理"的那种，点外面不关。
    var regenFailure by remember { mutableStateOf<RegenFailure?>(null) }
    // 重试一条旧消息、而设置里选的是"删掉后面的"（D284）：先问一句会没掉几条。
    var truncateAsk by remember { mutableStateOf<RegenAsk?>(null) }
    // 手动停止（重试/续话）→ 问一句"这一版留不留"。停止不是失败，可它同样把残句写成了
    // 新版本；不给一句话，用户只会发现"我明明按了停止，回答却变了"（2026-11-06 真机）。
    var stopPrompt by remember { mutableStateOf<StoppedTurn?>(null) }
    // 「工具」面板（D271）：这一条会话绑哪个工作区。
    // 名字别叫 toolSheet——那是工具详情弹窗（D261）的 state，撞上就变成两个类型抢一个名字。
    var toolsPanel by remember { mutableStateOf(false) }
    // 「对话文件」三页签（D393）：附件 / 输出 / 工作区。与工具面板同一层，互斥。
    var filesPanel by remember { mutableStateOf(false) }
    // 预览页（D393）：从「对话文件」点进来的那一份。`root` 决定相对路径从哪儿算。
    var filesPreview by remember { mutableStateOf<Pair<java.io.File, com.nmoi.agent.ui.Files.FileRow>?>(null) }
    // 归档原文（D398）：点「摘要化」进来的 `/archive/xxx.txt`。走同一套文件预览页。
    var archivePreview by remember(sessionId) { mutableStateOf<String?>(null) }
    // 过程块展开/收起（D229）：**只在本次浏览会话内记忆**——切到别的会话再回来，
    // 恢复默认（最新两个 + 其余折叠）。所以键里带 sessionId，换会话就是一张新表。
    val openGroups = remember(sessionId) { mutableStateMapOf<String, Boolean>() }
    // 正在跑的那一轮挂在哪个会话上——点"停止"要的就是这个 id。
    // 单独存一份而不是直接读 `sessionId`：跑的过程中用户可能切了会话。
    var runningSession by remember(sessionId) {
        mutableStateOf(sessionId?.let { GeneratingTracker.sessionFor(it) })
    }
    // 选择模式：长按任意一条进入，点别的消息加选，顶部条上「更多」/ 删除。
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    // 选择模式顶栏那颗「更多」（D552）：装的是"带走这一族"——复制、复制到新会话、分享。
    // 不收进顶栏那排图标里，是因为加上它就是四颗并排，每颗都看不清是干什么的。
    var selectionMoreOpen by remember { mutableStateOf(false) }
    // 分享底部两排：上排两个开关（思考调用 / 详细信息），下排两个动作（MD / 图片）。
    var shareOpen by remember { mutableStateOf(false) }
    // 「更多」是一个**自己画的底部面板**（不是 DropdownMenu）：要带图标、要盖住整屏。
    //
    // **只记 id，不记对象**（D155）：`ChatMessage` 是点开那一刻的副本，拿它当动作输入，
    // 中间刷新过的版本/正文就用不上——"我明明改了，它复制的还是旧的"就是这么来的。
    var moreForId by remember { mutableStateOf<String?>(null) }
    // 「编辑」：把某一版的正文改一遍（写 `edited_text` 并切到"编辑后"，D137）。
    // `editingVersion` 是**点开「编辑」那一刻面板确认过的版号**，不许回退到列表里的旧值。
    var editingId by remember { mutableStateOf<String?>(null) }
    var editingVersion by remember { mutableStateOf(0L) }
    // 编辑框**预填的那一份正文**。必须是库里现读的 `shown`（屏幕上显示的就是它），
    // 不能用列表快照里的 content：两者一旦错开，就会出现"看着改后、编辑框里是原文"
    // 而保存又落到改后那一组上（2026-10-26 报）。
    var editingInitial by remember { mutableStateOf("") }
    // 待确认的"删除整条消息"（破坏性动作要确认，D152）。
    var confirmDelete by remember { mutableStateOf<ChatMessage?>(null) }
    /**
     * 待确认的"删掉选中的这几条"（D546）。
     *
     * 与 [confirmDelete] 分开存：一个是"这一条"，一个是"选中的那几条"。
     * 合成一个 `List` 会让单条那条路多一层 `firstOrNull`，而它是最常用的那一条。
     */
    var confirmDeleteMany by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    // 「更多」面板自己读一次库：显示与动作都用这一份。
    // 为什么不信列表里的字段：列表是快照，面板是"点开那一刻"的副本，
    // 两者一旦错开就会出现"看着 2/2、编辑落到 1/2"（2026-10-26 报）。
    val moreVersion by produceState<ChatRepository.VersionInfo?>(
        initialValue = null,
        moreForId,
        reloadKey,
    ) {
        value = moreForId?.let { id ->
            withContext(Dispatchers.IO) {
                ChatRepository.versions(File(context.filesDir, "nmoi.db").absolutePath, id)
                    .getOrNull()
            }
        }
    }
    var includeThinkingTools by remember { mutableStateOf(false) }
    var includeDetails by remember { mutableStateOf(false) }
    val databasePath = remember { File(context.filesDir, "nmoi.db").absolutePath }
    // 用哪一套端点 / 哪个模型归**助手**（D161）。这一屏只负责显示和切换它。
    var assistant by remember { mutableStateOf(AssistantEntry()) }
    /**
     * 助手那份配置**读到了没有**（D414）。
     *
     * `AssistantEntry()` 的默认值里 `thinking = "auto"`，所以第一帧必然先画出 auto，
     * 等库读回来再跳成 `max`——用户看到的就是"闪一下"。图标这一类"跟着值变"的东西
     * 在读到之前不画，比画一个错的再改要诚实。
     */
    var assistantReady by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf(listOf<Pair<ProviderEntry, ProviderModel>>()) }
    /**
     * 供应商 id → 名字。
     *
     * 为什么不从 `choices` 里取：那一份只收"能跑的聊天模型"。助手指着的模型被删掉之后
     * 它就消失了，于是标题掉回内部 id（`pmvtgpg6c`）——真机截图里那一行就是这么来的。
     * 名称要按**供应商**查，与"那个模型还在不在"无关。
     */
    var providerNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var modelSheet by remember { mutableStateOf(false) }
    /** 「这一条会话的作者注释」（D554）。 */
    var annotationsSheet by remember(sessionId) { mutableStateOf(false) }
    var thinkingSheet by remember { mutableStateOf(false) }
    /** 发送队列那一层小窗（长按发送键进）。 */
    var queueSheet by remember { mutableStateOf(false) }
    /** 「网络搜索」那一层（D521）：配一家、贴 key、测一次。 */
    var searchOpen by remember { mutableStateOf(false) }
    /**
     * 搜索配成了什么样（D544）：`null` = 没配，否则是"哪一家 · 几个工具"。
     *
     * 从前这里存的是一个布尔（配没配），另有一个 `searchSummary` 专门拼那句话——两处
     * 各读一次 `SearchRepository`，而界面上只用得上那个布尔。同一件事两个来源，
     * 迟早出现"点进去说没配、外面那颗是主色"（类型 4）。
     * 现在只留这一句：`null` 就是没配，主色与读屏文案都从它推。
     */
    var searchLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(searchOpen) {
        // 开与关都读一次：面板里刚存完、刚清掉，回来时这一格要跟着变。
        searchLabel = withContext(Dispatchers.IO) { searchSummary(context) }
    }
    /** 「语音转写」那一层（D528）：配一套 OpenAI 兼容的 /audio/transcriptions。 */
    var asrOpen by remember { mutableStateOf(false) }
    // 托管（D541）：这条会话现在开着没有；`watchSheet` 是"要开哪一种"那个小面板。
    var watch by remember(sessionId) { mutableStateOf<Watch.Session?>(null) }
    var watchSheet by remember(sessionId) { mutableStateOf<Watch.Mode?>(null) }
    var watchPending by remember(sessionId) { mutableStateOf(0) }
    /**
     * 待办清单那一层（D544）。
     *
     * 从前 `TodoRepo` 只被用来数数和拼文案，清单本身在界面上指不出来——存了、
     * 用户看不见（铁律 ②）。这一层是**只读**的，入口在长按发送键那个菜单里。
     */
    var todoSheet by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(sessionId, reloadKey) {
        val sid = sessionId ?: return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            // 启动时先对账（D542）：盘上留着 `in_flight` 就是"上一轮没走完"。
            // 这一步每次进会话都跑，因为"上一次是不是崩溃退出"只有盘上那个标记说得清。
            WatchRepo.reconcileInFlight(databasePath, sid)
        }
        watch = loaded
        watchPending = withContext(Dispatchers.IO) { TodoRepo.pending(databasePath, sid) }
    }
    /** 转写配齐了没有。那颗麦克风旁边的小圆点与读屏文案靠它。 */
    // 「＋」里那一行右边写什么：配了就是模型名，没配是「还没配」。
    // 用 `asrSummary` 现读，不另存一份布尔——存了就有两个答案，而它们迟早对不上。
    var asrLabel by remember { mutableStateOf(asrSummary(context)) }
    LaunchedEffect(asrOpen) {
        asrLabel = withContext(Dispatchers.IO) { asrSummary(context) }
    }

    /** 「＋」面板（D208）：附件入口在这里，不再靠一句"待接"。 */
    var plusMenu by remember { mutableStateOf(false) }
    /** 「＋ → 世界书」那一层：勾哪几册真正生效（2026-11-08）。 */
    var lorebookPick by remember { mutableStateOf(false) }
    /** 「＋ → 独特功能」（D576）：只对这一条会话生效的那几项设置。 */
    var uniqueOpen by remember { mutableStateOf(false) }
    /** 这一条会话自己的上下文管理档位（null = 跟随全局）。 */
    var ownContextMode by remember { mutableStateOf<String?>(null) }
    /** 这一条会话自己的工具描述三态（null = 跟随全局）。 */
    var ownNoteState by remember { mutableStateOf<String?>(null) }
    /** 正在补描述时那一句进度（null = 没在跑）。 */
    var fillingNotes by remember { mutableStateOf<String?>(null) }
    /** 这一轮可勾的世界书册 + 当前助手勾了哪几册（`null` = 没设置过 → 全勾）。 */
    var bookOptions by remember { mutableStateOf(listOf<BookRow>()) }
    /**
     * 待发的图片（D208）。发送时随这一轮交出去，发完清空。
     *
     * 为什么不先进库再发：这一轮的用户消息由 core 在跑的时候落（`run_session_turn`），
     * 图片跟着那条消息一起落——先落一条再补图，中间断掉就会留下"一条没有图的空消息"。
     */
    var pendingImages by remember { mutableStateOf(listOf<PendingImage>()) }
    // 图片可以**多选**（2026-11-08）：一次挑几张，逐张压缩、逐张算上限。
    // 上限按"这一轮总共几张"算，不是"这一次挑了几张"——分两次挑也不该超。
    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val room = MAX_PENDING_IMAGES - pendingImages.size
        if (room <= 0) {
            notice = "一轮最多带 $MAX_PENDING_IMAGES 张图"
            return@rememberLauncherForActivityResult
        }
        val take = uris.take(room)
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                val loaded = ArrayList<PendingImage>()
                var failure: String? = null
                for (uri in take) {
                    runCatching {
                        val mime = context.contentResolver.getType(uri)
                            ?.takeIf { it.startsWith("image/") }
                            ?: "image/jpeg"
                        val raw = context.contentResolver.openInputStream(uri)
                            ?.use { it.readBytes() }
                            ?: error("读不到这张图")
                        pendingImageOf(raw, mime, ImageLimits.of(context))
                    }.onSuccess { loaded.add(it) }
                        .onFailure { failure = it.message }
                }
                loaded to failure
            }
            val (loaded, failure) = picked
            if (loaded.isNotEmpty()) pendingImages = pendingImages + loaded
            notice = when {
                loaded.isEmpty() -> "选图失败：${failure ?: "没有可用的图"}"
                uris.size > take.size ->
                    "已加 ${loaded.size} 张；一轮最多 $MAX_PENDING_IMAGES 张，多出来的没加"
                failure != null -> "已加 ${loaded.size} 张，有 ${uris.size - loaded.size} 张没读出来"
                else -> "已加 ${loaded.size} 张（这一轮共 ${pendingImages.size + loaded.size} 张）"
            }
        }
    }
    /** 这一次拍照的落点（D518）：相机往这个已存在的空文件里写。 */
    var shotFile by remember { mutableStateOf<File?>(null) }
    val takePicture = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val file = shotFile
        shotFile = null
        if (file == null) return@rememberLauncherForActivityResult
        if (result.resultCode != android.app.Activity.RESULT_OK) {
            // 取消：文件删掉，一句话说清"没有拍"。静默关掉的话用户不知道发没发出去。
            file.delete()
            notice = "没有拍照（你取消了）"
            return@rememberLauncherForActivityResult
        }
        if (pendingImages.size >= MAX_PENDING_IMAGES) {
            file.delete()
            notice = "一轮最多带 $MAX_PENDING_IMAGES 张图"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = CameraShot.readAndDrop(file).getOrThrow()
                    pendingImageOf(raw, "image/jpeg", ImageLimits.of(context))
                }
            }
            loaded.onSuccess {
                pendingImages = pendingImages + it
                notice = "已拍一张（这一轮共 ${pendingImages.size} 张）"
            }.onFailure { notice = "这张照片没读出来：${it.message}" }
        }
    }

    /**
     * 待发的文件（D304）：只收读得出文本的，读出来的内容会拼进这一条消息的正文。
     * 界面上看到的就是发出去的那段字——不是另存一份、显示时再叠上去。
     */
    var pendingFiles by remember { mutableStateOf(listOf<PendingFile>()) }
    /**
     * 录音（D519）：一次只录一段。`null` = 没在录。
     *
     * 为什么开麦克风要单独的权限而拍照不用：拍照是**让系统相机去拍**，我们只收字节；
     * 录音是我们自己开麦克风。所以 `RECORD_AUDIO` 在按下去那一刻才要。
     */
    var recording by remember { mutableStateOf<AudioRecorder.Session?>(null) }
    var recordSeconds by remember { mutableStateOf(0) }
    var recordStartedAt by remember { mutableStateOf(0L) }

    fun startRecording() {
        if (recording != null) return
        if (pendingFiles.size >= FileAttach.MAX_FILES) {
            notice = "一轮最多带 ${FileAttach.MAX_FILES} 个文件"
            return
        }
        AudioRecorder.start(context)
            .onSuccess { session ->
                recording = session
                recordStartedAt = System.currentTimeMillis()
                recordSeconds = 0
                notice = null
            }
            .onFailure { notice = "录不了：${it.message}" }
    }

    fun stopRecording() {
        val session = recording ?: return
        recording = null
        if (pendingFiles.size >= FileAttach.MAX_FILES) {
            session.cancel()
            notice = "一轮最多带 ${FileAttach.MAX_FILES} 个文件"
            return
        }
        notice = "正在收尾这段录音…"
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // `mapCatching` 的 lambda 要交出**值**：直接交 `Result` 会套成 Result<Result<…>>。
                session.stop().mapCatching { file -> FileAttach.readFile(file, "audio/mp4").getOrThrow() }
            }
            loaded.onSuccess { pending ->
                pendingFiles = pendingFiles + pending
                notice = "已录一段（${pending.sizeLabel}）：配了「听觉」角色时，发出去前会先转写成文字"
            }.onFailure { notice = "这段录音没用上：${it.message}" }
        }
    }

    fun cancelRecording() {
        recording?.cancel()
        recording = null
        notice = "已放弃这段录音"
    }

    // 到点自动停。闸要看得见：录音条上一直显示秒数，到 2 分钟自己收——
    // 而不是"录着录着忽然没了"。
    LaunchedEffect(recording) {
        if (recording == null) return@LaunchedEffect
        while (recording != null) {
            delay(250)
            val elapsed = ((System.currentTimeMillis() - recordStartedAt) / 1000).toInt()
            recordSeconds = elapsed
            if (elapsed >= AudioRecorder.MAX_SECONDS) stopRecording()
        }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            // 权限刚给上：把用户按「音频」的意图直接兑现，不让他再点一次。
            startRecording()
        } else {
            notice = "没有麦克风权限：录音要用它。给权限之后再点「＋ → 录一段」"
        }
    }

    // 新会话草稿（D450）：**只有空白会话**才有这一份，且它比 DraftStore 多存附件。
    //
    // 为什么单独存：切到别的会话再点「新会话」时，输入框里的字与待发附件都该回来。
    // 而 `DraftStore` 只存文字（它每开一次抽屉都要整份读，混进几 MB base64 会拖慢）。
    //
    // 载入只在**进空白会话时**做一次：之后附件增删由下面那条 `LaunchedEffect` 写回，
    // 两者不能同时跑，否则"刚载入"会把用户刚删掉的那个附件又写回去。
    // 待发附件按**会话**落盘（D542）。
    //
    // 从前只存新会话那一份：已有会话的待发附件在进程被杀时整个丢掉——文字有
    // `DraftStore` 兜着，附件没有。而用户可能已经挑好了几张图、几个文件，
    // 那是他花时间挑的。
    //
    // 载入只在**进这一条会话时**做一次（`draftKey` 变了才跑）：之后附件增删由下面
    // 那条写回，两者不能同时跑，否则"刚载入"会把用户刚删掉的那个附件又写回去。
    val attachmentBucket = sessionId ?: NewChatDraft.NEW
    LaunchedEffect(draftKey) {
        val saved = withContext(Dispatchers.IO) { NewChatDraft.load(context, attachmentBucket) }
        if (saved.text.isNotBlank() && draft.isBlank()) draft = saved.text
        if (saved.images.isNotEmpty() && pendingImages.isEmpty()) pendingImages = saved.images
        if (saved.files.isNotEmpty() && pendingFiles.isEmpty()) pendingFiles = saved.files
    }
    LaunchedEffect(draft, pendingImages, pendingFiles, attachmentBucket) {
        delay(100)
        withContext(Dispatchers.IO) {
            NewChatDraft.save(
                context,
                attachmentBucket,
                NewChatDraft.Snapshot(text = draft, images = pendingImages, files = pendingFiles),
            )
        }
    }
    var compressOpen by remember { mutableStateOf(false) }
    /** 真正跑压缩那一层（D443）：面板里按「上下文压缩」才进来。 */
    var compressSheet by remember { mutableStateOf(false) }
    var suggestions by remember(sessionId) { mutableStateOf(listOf<String>()) }
    // 已经为哪一轮生成过建议：不记的话，打完字删光会再请求一次（每一次都要钱）。
    var suggestFor by remember(sessionId) { mutableStateOf(-1) }
    var translateFor by remember { mutableStateOf<TranslateResult?>(null) }
    var translating by remember { mutableStateOf(false) }
    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val room = FileAttach.MAX_FILES - pendingFiles.size
        if (room <= 0) {
            notice = "一轮最多带 ${FileAttach.MAX_FILES} 个文件"
            return@rememberLauncherForActivityResult
        }
        val take = uris.take(room)
        scope.launch {
            val loaded = ArrayList<PendingFile>()
            var failure: String? = null
            for (uri in take) {
                FileAttach.read(context, uri)
                    .onSuccess { loaded.add(it) }
                    .onFailure { failure = it.message }
            }
            if (loaded.isNotEmpty()) pendingFiles = pendingFiles + loaded
            notice = when {
                loaded.isEmpty() -> failure ?: "没有读得出来的文件"
                failure != null -> "已加 ${loaded.size} 个，有 ${take.size - loaded.size} 个没收下：$failure"
                else -> "已加 ${loaded.size} 个（这一轮共 ${pendingFiles.size + loaded.size} 个）"
            }
        }
    }

    // 视频（D535）：单独一个选择器，`GetMultipleContents("video/*")`。
    //
    // 为什么不复用「上传文件」那一格：那一格是 `*/*`，用户在里面翻半天才找得到视频；
    // 而且视频要额外量一次时长（芯片上要写"0:12"），走这条路才量得到。
    val pickVideo = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val room = FileAttach.MAX_FILES - pendingFiles.size
        if (room <= 0) {
            notice = "一轮最多带 ${FileAttach.MAX_FILES} 个文件"
            return@rememberLauncherForActivityResult
        }
        val take = uris.take(room)
        scope.launch {
            val loaded = ArrayList<PendingFile>()
            var failure: String? = null
            for (uri in take) {
                FileAttach.readVideo(context, uri)
                    .onSuccess { loaded.add(it) }
                    .onFailure { failure = it.message }
            }
            if (loaded.isNotEmpty()) pendingFiles = pendingFiles + loaded
            notice = when {
                loaded.isEmpty() -> failure ?: "没有读得出来的视频"
                failure != null -> "已加 ${loaded.size} 段，有 ${take.size - loaded.size} 段没收下：$failure"
                else -> "已加 ${loaded.size} 段视频（这一轮共 ${pendingFiles.size + loaded.size} 个附件）"
            }
        }
    }

    LaunchedEffect(sessionId, assistantKey, externalReload, lorebookPick) {
        withContext(Dispatchers.IO) {
            bookOptions = LorebookStore.bookRows(LorebookStore.library(context))
        }
    }
    LaunchedEffect(sessionId, reloadKey, assistantKey, externalReload) {
        withContext(Dispatchers.IO) {
            AssistantRepository.current(databasePath).onSuccess {
                assistant = it
                assistantReady = true
            }
            AssistantRepository.choices(databasePath).onSuccess { choices = it }
            ProviderRepository.list(databasePath).onSuccess { page ->
                providerNames = page.rows.associate { it.id to it.name.ifBlank { it.id } }
            }
        }
    }
    // 这个助手当前用的那个模型：思考档位能选哪几档由它说了算（D201 第四片之后的读取点）。
    val currentModel = remember(assistant, choices) {
        choices.firstOrNull {
            it.first.id == assistant.providerId && it.second.id == assistant.modelId
        }?.second
    }
    /**
     * 这个模型收不收图片（D208 的能力位）：`true` 收、`false` 明确不收、`null` 不知道。
     * 只有 `false` 才拦——没数据就当它能发，等上游报错也比冤枉它强。
     */
    val imageCapability = remember(currentModel, choices) {
        // 只有**用户自己勾的**模态才拿来拦（D210）。快照/默认值推断出来的不可靠：
        // 真机上 `deepseek-v4.1-flash` 明明能收图，快照却写着纯文本——
        // 拿这种数据把图片入口灰掉，比让上游报错更糟。
        val source = choices
            .firstOrNull { it.first.id == assistant.providerId && it.second.id == assistant.modelId }
            ?.first?.fieldSources?.get(assistant.modelId)?.get(ModelField.INPUT_MODALITIES)
        if (ModelCapabilities.blocksImages(source, currentModel?.inputModalities.orEmpty())) {
            false
        } else {
            null
        }
    }
    /**
     * 「思考」那一张表：**只列这个模型真接受的档位**。
     *
     * 真机反馈（2026-10-31）：模型里只勾了 low / medium，助手这边照样能把「高」选上，
     * 然后发请求时被 FFI 顶回来——选的时候不拦，发的时候才报错，等于让用户白填一次。
     *
     * 三条兜底：
     * - 模型没勾任何档位（`efforts` 空 = 没数据）→ **全列**，别替它做决定；
     * - `off` 只在「允许关闭」不是 `false` 时出现；
     * - `auto` 永远在场（它是"这次不指定"）。
     */
    val thinkingLevels = remember(currentModel) {
        val allowed = currentModel?.efforts.orEmpty()
        val canDisable = currentModel?.allowDisable != false
        THINKING_LEVELS.filter { (wire, _) ->
            when {
                wire == "auto" -> true
                wire == "off" -> canDisable
                allowed.isEmpty() -> true
                else -> wire in allowed
            }
        }
    }
    /**
     * 速度那几档（D402）：**按模型与端口现算**，不是一张固定表。
     *
     * GPT 四档、Claude 两档、Gemini 空表（整条隐藏）。空表时这一排不出现——
     * 不给假开关。
     */
    val speedChoices = remember(assistant.providerId, assistant.modelId) {
        val kind = choices
            .firstOrNull { it.first.id == assistant.providerId }
            ?.first?.kind
            .orEmpty()
        SpeedLevels.forModel(kind, assistant.modelId)
    }
    val effectiveThinking = ModelPrefs.resolveThinking(
        context,
        assistant.providerId,
        assistant.modelId,
        assistant.thinking,
    )
    val thinkingLabel = remember(effectiveThinking, thinkingLevels) {
        val known = THINKING_LEVELS.firstOrNull { it.first == effectiveThinking }?.second
            ?: effectiveThinking
        val supported = thinkingLevels.any { it.first == effectiveThinking }
        if (supported) known else "$known（这个模型不支持）"
    }
    /** 速度的显示名：空 = 跟随默认；这个模型没有这根轴时也按"跟随默认"显示。 */
    val speedLabel = remember(assistant.speed, speedChoices) {
        val tier = SpeedLevels.parse(assistant.speed)
        when {
            // 模型没有速度档位：库里可能还留着上一个模型的档位，但这一轮根本不发，
            // 显示它只会让人以为"选了 flex"。
            speedChoices.isEmpty() -> "跟随默认"
            assistant.speed.isBlank() -> "跟随默认"
            tier == null -> assistant.speed
            tier !in speedChoices -> "${SpeedLevels.label(tier)}（这个模型没有）"
            else -> SpeedLevels.label(tier)
        }
    }
    /** 图标底下那圈星：标准档不画。 */
    val speedStarSpec = remember(assistant.speed) {
        SpeedLevels.parse(assistant.speed)?.let { StarSpecs.of(it) } ?: StarSpecs.NONE
    }
    // 顶部这一行是**显示**，不是选择器（用户 2026-10-31）：一轮里用哪个模型由这一页决定，
    // 而模型条还兼着"当前用的是谁"的说明作用。格式「模型名称 (模型提供商)」——
    // id 是给端点看的，摆在标题下面只会让用户读到一串内部编号。
    val modelLabel = remember(assistant, choices, providerNames) {
        val pair = choices.firstOrNull {
            it.first.id == assistant.providerId && it.second.id == assistant.modelId
        }
        val providerName = providerNames[assistant.providerId]
            ?: assistant.providerId.ifBlank { "" }
        when {
            pair != null -> "${pair.second.displayName} ($providerName)"
            // 供应商里已经没有这个模型了：说清楚"没选"，而不是继续显示一个不存在的名字。
            assistant.providerId.isBlank() || assistant.modelId.isBlank() -> "还没选模型"
            else -> "未选择模型（$providerName 里已没有 ${assistant.modelId}）"
        }
    }

    // 界面刷新周期（D277）：流式轮询与"跑了多久"的刷新节奏。默认 50 ms，设置里可调。
    val refreshMs = remember { AppSettings.uiRefreshMs(context) }

    // 原生 EditText 的引用：抽屉打开时要主动清焦点 + 收输入法。
    // Compose 的 clearFocus 对 AndroidView 里的原生控件不一定生效，所以这里拿真控件。
    val editTextRef = remember { mutableStateOf<EditText?>(null) }
    LaunchedEffect(drawerOpen) {
        if (drawerOpen) {
            editTextRef.value?.let { field ->
                field.clearFocus()
                val imm = context.getSystemService(
                    android.view.inputmethod.InputMethodManager::class.java,
                )
                imm?.hideSoftInputFromWindow(field.windowToken, 0)
            }
        }
    }
    // 离开应用（切后台 / 手势退回桌面）时把输入框的焦点放掉（D417）：
    // 不放的话回来那一刻系统按"上一帧还有焦点"把键盘重新弹起来，
    // 用户什么都没点，键盘先自己冒出来盖住半屏。
    val hideIme = {
        editTextRef.value?.let { field ->
            field.clearFocus()
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(field.windowToken, 0)
        }
        Unit
    }
    BlurOnLeaveApp(hideIme)
    // 用户自己把键盘按回去：焦点跟着掉，否则下一次点屏幕它又自己冒出来。
    OnImeHidden { editTextRef.value?.clearFocus() }

    // 边收边画（0.15ah）：等的时候每 ~100 ms 问一次 `turn_busy`。
    //
    // 拿的是**尾部 + 总量**：尾部只有 8 KiB，所以这里自己往上接——
    // 只把新长出来的那一段补到手里已有的正文后面。直接显示尾部的话，
    // 回答一过 8 KiB 开头就会凭空消失（看着像"前面被吞了"）。
    //
    // 轮号变了就是工具往返之后模型重新开口：清掉上一轮那截，别把两轮拼成一段。
    LaunchedEffect(sessionId, live?.running) {
        val sid = sessionId ?: return@LaunchedEffect
        if (live?.running != true) return@LaunchedEffect
        // `Started` 是在**发请求之前**发的，而 native 那边要等 `turn_run` 进来才登记。
        // 这一小段里 `turn_busy` 说"没在跑"——不能当成跑完了（D236 / D240）。
        var poll = LivePoll()
        var waited = 0
        while (true) {
            val info = withContext(Dispatchers.IO) { NmoiFfi.turnBusy(sid).getOrNull() } ?: break
            // 上下文 / 请求两条日志（D573 / 审查第 7 条）：core 攒一批，这里取走写进文件。
            //
            // 为什么在这一拍取：这是**唯一**一个"一轮正在跑、界面上有人在看"的循环。
            // 换到别处（比如收尾时取一次）的话，跑到一半崩掉就什么都没留下——
            // 而"跑到一半崩掉"正是最需要那两条日志的时候。
            //
            // 取走即清空，所以这一拍失败（`getOrNull()` 为 null）不影响下一拍：
            // 那一批还在 native 那边，下次再取。
            LogDrain.pull()
            val reply = live ?: break
            val snapshot = BusySnapshot(
                running = info.optBoolean("running", false),
                round = info.optInt("round", 0),
                textLen = info.optInt("text_len", 0),
                reasoningLen = info.optInt("reasoning_len", 0),
                text = info.optString("text", ""),
                reasoning = info.optString("reasoning", ""),
                calls = runningCallsOf(info),
                done = doneCallsOf(info),
            )
            // 抽帧（D529）：模型调 `Media-Frames` 时，core 那一侧在等帧出现。
            // 这里看到那条调用在跑就抽——**必须在这一拍做**，因为 core 正卡在它自己的
            // 等待循环里，它不会自己解码（解码器在平台这边）。
            snapshot.calls
                .firstOrNull { it.name == FrameQueue.TOOL }
                ?.let { call ->
                    withContext(Dispatchers.IO) {
                        FrameQueue.handle(context, sid, call.callId, call.arguments)
                    }
                }
            // MCP 图片的尺寸处理（D550）：工具刚写进 `/images` 的那几张，按用户设置压一遍。
            //
            // 放在这一拍是因为**它必须赶在下一次请求之前**：`attach_context_images`
            // 每次请求前按文件名重读盘上的字节，所以在这之间压好，下一次带上去的就是压过的。
            // 与抽帧不同，core **不等**这个——压不压得成都不拦这一轮。
            //
            // 只在有工具在跑时扫：没有工具就没有新图，扫一遍目录是白费。
            if (snapshot.calls.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    ImageShrinkQueue.handle(context, sid, ImageLimits.of(context))
                }
            }
            // 询问跟着同一拍刷新：`asks` 空了就是已经答过 / 超时了，面板自己收掉。
            commandAsk = asksOf(info).firstOrNull()
            when (val step = advanceLive(reply, poll, snapshot)) {
                is LiveStep.Update -> {
                    live = step.reply
                    poll = step.poll
                }
                is LiveStep.Stop -> {
                    live = step.reply
                    break
                }
            }
            // 还没开始：给 native 一点时间登记，但别无限空转。
            if (!poll.started) {
                waited += refreshMs
                if (waited > 15_000) break
            }
            delay(refreshMs.toLong())
        }
    }

    // 收尾之后等一次重读：`reloadKey` 变了 → `snapshot` 换了新对象 → 这里把内存里
    // 那条换成库里那份。等不到（内容没变）就 1.2 秒后收掉，别让"正在生成"一直挂着。
    LaunchedEffect(settling) {
        if (!settling) return@LaunchedEffect
        delay(1_200)
        if (settling) {
            settling = false
            live = null
            pending = null
        }
    }

    // 开库闸放行之后重读一次（D452）：闸拦着的时候这一页读失败过，
    // 不重读就停在"读不出消息"上，而用户已经点过继续了。
    LaunchedEffect(StorageGate.epoch) {
        if (StorageGate.epoch > 0) reloadKey += 1
    }

    // 上下文图片清单（D248）：会话变了、或者这一轮收尾重读之后现问一次。
    // 不在界面里自己维护这份清单——`View-Media` 是 native 那边加的，界面数一遍必然对不上。
    LaunchedEffect(sessionId, reloadKey) {
        val sid = sessionId ?: run {
            contextImages = emptyList()
            return@LaunchedEffect
        }
        contextImages = withContext(Dispatchers.IO) {
            NmoiFfi.contextImages(sid).getOrNull()?.let { parseContextImages(it) }.orEmpty()
        }
    }

    // 换会话就把选择清掉：跨会话的选中集合没有任何意义，还容易误复制。
    LaunchedEffect(sessionId) {
        selecting = false
        selected = emptySet()
    }

    // 这一页是从哪一头读的（D365）：默认最新一页；⇈ 换成"从头一页"，⇊ 换回最新。
    // 换页只换这一段（一页 40 个单元），不"把整条会话读进来"——那是 800 MB 会话做不到的事。
    var anchor by remember(sessionId) { mutableStateOf<PageAnchor>(PageAnchor.Tail) }
    // 换到从头一页之后要滚到最上面（页码换了但列表还没滚，会停在下半截）。
    var wantTop by remember(sessionId) { mutableStateOf(false) }

    // 空白会话（还没落库）不发读请求：没有 id 可读，界面直接给"还没有消息"的静态提示。
    val snapshot by produceState<ChatSnapshot?>(
        initialValue = null,
        sessionId,
        reloadKey,
        externalReload,
        anchor,
    ) {
        value = if (sessionId == null) {
            null
        } else {
            val from = Start.now()
            val path = File(context.filesDir, "nmoi.db").absolutePath
            val page = withContext(Dispatchers.IO) {
                when (val where = anchor) {
                    // 只读一页（D355）：长会话不再"整条读进来再裁"。
                    PageAnchor.Tail -> ChatRepository.loadPage(path, sessionId)
                    PageAnchor.Head -> ChatRepository.loadAfter(path, sessionId, null)
                    is PageAnchor.After -> ChatRepository.loadAfter(path, sessionId, where.seq)
                }
            }
            Start.mark("消息首页", from)
            page
        }
    }

    // 库里动过（新消息 / 改版本）就把预载的那几页丢掉（铁律①：动作的源是库里此刻那份）。
    LaunchedEffect(reloadKey) {
        ChatRepository.forgetPages()
    }
    // 慢速预载这一圈（D367）：首页、尾页、上一页、下一页。当前页本来就在手上。
    // 换页之后也重新补一次——新位置的两邻才是接下来要用到的那两页。
    LaunchedEffect(sessionId, reloadKey, anchor, snapshot?.page?.nextBefore, snapshot?.page?.nextAfter) {
        val sid = sessionId ?: return@LaunchedEffect
        ChatRepository.prefetchAround(
            File(context.filesDir, "nmoi.db").absolutePath,
            sid,
            snapshot?.page,
        )
    }

    val allMessages = snapshot?.page?.units?.flatMap { it.messages }.orEmpty()
    // 两种中断（D323）：从库里现读，界面只画标记。`busy` 翻回 false 就是"这一轮收尾了"，
    // 顺手读一次——续话 / 发消息都会走到这里，所以"做完就消"不用另加动作。
    var interrupts by remember(sessionId) { mutableStateOf(Interrupts()) }
    LaunchedEffect(sessionId, busy, allMessages.size) {
        val sid = sessionId
        if (sid == null) {
            interrupts = Interrupts()
            return@LaunchedEffect
        }
        if (busy) return@LaunchedEffect
        val loaded = TurnRepository.interrupts(databasePath, sid)
        // 没配「摘要」角色：那些归档的索引永远不会被补上，报一句"待补 N 段"就是个
        // 不会消失的噪音——用户既没法点它、也不知道该去配什么。真配了再报。
        val canSummarize = runCatching {
            RoleRunner.target(context, databasePath, ModelRole.Summary)
        }.getOrNull() != null
        interrupts = if (canSummarize) loaded else loaded.copy(summaries = 0)
    }
    // 没说完的那一条：续话只对"列表里最后一条可重试的消息"有意义，中间那些交给重试。
    val stalled = interrupts.incomplete.lastOrNull()
        ?.let { id -> allMessages.lastOrNull { it.id == id } }
        ?.takeIf { it.canRetry }

    // 库里那份到了：收尾（0.15ah）。放在 `snapshot` 之后——它要等这个值换过才动。
    LaunchedEffect(snapshot) {
        if (settling) {
            settling = false
            live = null
            pending = null
        }
        // 用户那条**已经落库了**就把「发送中…」收掉（D261）。
        //
        // 以前只在一轮结束时收：一轮十个工具调用能跑二十几秒，这中间屏幕上一直写着
        // 「发送中…」，像没发出去（2026-11-05 真机报的"发送后没有即时显示"）。
        // 判据是"库里真有这一条"——按正文和发送时刻对，不按顺序猜。
        val sending = pending ?: return@LaunchedEffect
        val page = snapshot?.page ?: return@LaunchedEffect
        val arrived = page.units
            .flatMap { it.messages }
            .any { it.role == "user" && it.content == sending.text && it.createdAt >= sending.at - 5_000 }
        if (arrived) pending = null
    }

    // 发出去之后盯一小段：那条用户消息一进库就换掉乐观气泡。
    //
    // 为什么是轮询而不是等事件：`Started` 在**落库之前**就发出来了（TurnRunner 先报开场，
    // 再进 native 那一轮），所以那一刻读库还读不到。每 300ms 重读一次，通常一两拍就够。
    LaunchedEffect(pending, busy) {
        if (pending == null || !busy) return@LaunchedEffect
        repeat(12) {
            delay(300)
            if (pending == null) return@LaunchedEffect
            reloadKey += 1
        }
    }

    // 上下文占用（D453）：**一份数，三个地方读**——顶栏、面板、以后的浮窗。
    //
    // 以前这里是"这一页消息的 tokens 之和 ÷ 窗口"，面板里是另一趟 FFI 现算，
    // 于是新会话顶栏 0%、面板 12.4k（用户 2026-11-29 报的）。
    // 现在只有 `ContextMeter` 那一处算，这里只负责**什么时候**让它算。
    //
    // 分母与压缩判据同一份：模型没填窗口就按应用设置里的默认值。
    val meterWindow = remember(assistant, choices) {
        (
            choices
                .firstOrNull { it.first.id == assistant.providerId && it.second.id == assistant.modelId }
                ?.second?.contextWindow
                ?: AppSettings.defaultContextWindow(context)
            ).toLong()
    }
    val meterKey = ContextMeter.key(sessionId, assistant.providerId, assistant.modelId, meterWindow)
    // 只留当前这一份（D462）：切会话、换模型都会生新 key，旧的留着只会越堆越多。
    SideEffect { ContextMeter.keep(meterKey) }
    // 新会话（`sessionId == null`）也算：系统提示词 / 工具 / 世界书 / 技能 / 草稿都在窗口里，
    // 那不是 0。用户 2026-11-29：「新会话也应该有这个预估」。
    var meterTick by remember(meterKey) { mutableStateOf(0) }
    /**
     * 输入指纹（D461）：这几样变了才值得重算。
     *
     * 以前是"每 3 秒无条件重算"，那在新会话里是纯浪费——历史 0 条、草稿没变、
     * 世界书没变，算出来每次都一样，但每 3 秒还是读一遍盘 + 走一次 FFI。
     * 用户停在新会话页不动，手机就一直在温着耗电。
     *
     * 指纹里放的都是**会让那九行数字变的东西**：
     * - `sessionId` / 模型 / 窗口：换一个就是另一份账（`meterKey` 已经含了，这里不重复）
     * - `draft` 长度：草稿那一行
     * - 附件数：附件那一行
     * - 世界书 / 技能：那两行（它们要读盘，所以只在勾选变了时读）
     * - `reloadKey`：一轮结束、压缩、清空之后要重算
     * - `meterTick`：面板打开时手动催一次
     */
    val meterStamp = remember(meterKey, draft.length, pendingImages.size, pendingFiles.size, reloadKey, meterTick, assistant.lorebooks, assistant.system) {
        listOf(
            meterKey,
            draft.length.toString(),
            pendingImages.size.toString(),
            pendingFiles.size.toString(),
            reloadKey.toString(),
            meterTick.toString(),
            assistant.lorebooks.joinToString(","),
            assistant.system.hashCode().toString(),
        ).joinToString("|")
    }
    LaunchedEffect(meterStamp) {
        // 防抖：打字时每一拍都算一次是白烧 CPU，400ms 之后停下来再算。
        delay(400)
        val extra = withContext(Dispatchers.IO) {
            runCatching {
                val books = assistant.lorebooks
                val lorebook = LorebookStore.text(context).let { text ->
                    if (text.isBlank()) {
                        ""
                    } else {
                        LorebookStore.filterBy(LorebookStore.parse(text), books).toString()
                    }
                }
                val root = java.io.File(context.filesDir, "skills")
                val skills = if (!root.isDirectory) {
                    ""
                } else {
                    val useAll = ToolingRepository.skillsUseAll(context)
                    val picked = ToolingRepository.skillsPicked(context).toList()
                    if (!useAll && picked.isEmpty()) {
                        ""
                    } else {
                        NmoiFfi.skillsBlock(
                            root = root.absolutePath,
                            useAll = useAll,
                            names = picked,
                            // 与真实请求同一个数（D554）：面板里看到的长度就是发出去的长度。
                            descriptionChars = AppSettings.skillDescriptionChars(context),
                        )
                            .getOrNull()?.optString("text").orEmpty()
                    }
                }
                // 面板与真实请求用同一份词表（D492 / D496）：命中的条目还是内置兜底，
                // 与 `runTurn` 走同一个 `tokenizerChoice`，并且把"是不是兜底"一起递过去。
                val tokenizer = currentModel?.id?.let { id -> tokenizerChoice(context, id) }
                buildExtra(
                    context = context,
                    draft = draft,
                    imageCount = pendingImages.size,
                    window = meterWindow,
                    lorebookJson = lorebook,
                    skillsBlock = skills,
                    assistantSystem = assistant.system,
                    tokenizerPath = tokenizer?.path,
                    tokenizerBuiltin = tokenizer?.builtin == true,
                )
            }.getOrDefault(JSONObject())
        }
        // 指纹相同就什么都不做（`ask` 自己判）。
        ContextMeter.ask(
            key = meterKey,
            stamp = meterStamp,
            databasePath = databasePath,
            sessionId = sessionId,
            extra = extra,
            window = meterWindow,
        )
    }
    val meterUsage = ContextMeter.read(meterKey)
    // 判据还是那个百分比（用户看到 56%、线画在 55%，压缩就是他预期的），
    // 只是数从 `ContextMeter` 来。没算完时是 null——那时**不触发**自动压缩，
    // 也不在顶栏写 0（写 0 等于说"窗口是空的"）。
    val contextPercent = meterUsage?.percent

    // 自动命名（D306）：**第一轮正常结束之后**，标题还是默认值时才起。
    //
    // 起名是旁路：没有配置「标题总结」这个角色就什么都不做（默认未启用），
    // 失败也不打扰用户——一条没起出来的标题，不值得在他眼前写一行红字。
    var titled by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(sessionId, busy, allMessages.size, title) {
        val sid = sessionId ?: return@LaunchedEffect
        if (titled || busy) return@LaunchedEffect
        if (title != defaultTitle) {
            titled = true
            return@LaunchedEffect
        }
        val first = allMessages.firstOrNull { it.role == "user" && it.content.isNotBlank() }
            ?: return@LaunchedEffect
        val answer = allMessages.firstOrNull { it.role == "assistant" && it.content.isNotBlank() }
            ?: return@LaunchedEffect
        titled = true
        val prompt = buildString {
            append("给下面这段对话起一个标题。\n\n")
            append("要求：不超过 12 个字；不要标点、不要引号、不要书名号；\n")
            append("说清这件事在做什么，不写「关于……的讨论」这种；只输出标题本身，不要解释。\n\n")
            append("用户：").append(first.content.take(400)).append('\n')
            append("助手：").append(answer.content.take(400))
        }
        val raw = RoleRunner.complete(context, databasePath, ModelRole.Title, prompt)
            ?: return@LaunchedEffect
        val clean = raw.trim().lines().firstOrNull().orEmpty()
            .trim()
            .trim('"', '\'', '“', '”', '「', '」', '《', '》')
            .take(24)
        if (clean.isBlank()) return@LaunchedEffect
        ConversationRepository.rename(databasePath, sid, clean).onSuccess { onRenamed(clean) }
    }

    // 自动压缩（D326）：到了**绝对线**自己压一次。只在轮末动手，不打断正在看的那一段。
    //
    // 判据用屏幕上那个百分比（`contextPercent`）：用户看到 56%、线画在 55%，压缩就是他预期的；
    // 另算一个"core 那边的数"只会让两个数字在界面上打架。
    // `armed` 是"过一次线压一次"：压完窗口真会变小，但万一还压不动（没有可压的切点），
    // 没有这一道就会每次重组都试一遍。
    // 自动压缩搬去 `AfterTurn`（D541）之后这两个只在"手动压一次"那条路上还用得到。
    var autoCompressing by remember(sessionId) { mutableStateOf(false) }
    // 只在**一轮真的结束之后**动手：进会话就压会让人莫名其妙（他可能只是回来看看）。
    var turnDone by remember(sessionId) { mutableStateOf(0) }
    var wasBusy by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(busy) {
        if (wasBusy && !busy) turnDone += 1
        wasBusy = busy
    }
    // 自动压缩搬去了 `AfterTurn`（D541）：它现在是"队列 → 压缩 → 托管"那条链里的第二步。
    //
    // 为什么必须搬走：托管模式要求"压完才继续"，而托管那条链跑在 `TurnRunner` 的协程上
    // （离开聊天页也要跑得完）。挂在页面上的话，去设置里转一圈这一条就不会跑，
    // 而托管照样继续——下一轮立刻撞同一个墙。
    //
    // 这里只剩一件事：压完了要重读。`AutoCompress.epochOf(会话)` 变了就是**这一条**压过了
    // （D543：按会话订阅，A 压完不该让 B 也重读）。
    val compressEpochFlow = remember(sessionId) {
        AutoCompress.epochOf(sessionId ?: "")
    }
    val compressEpoch by compressEpochFlow.collectAsState()
    LaunchedEffect(compressEpoch) {
        if (compressEpoch > 0) reloadKey += 1
    }

    // 聊天建议（D306）：一轮结束、输入框空着、最后一条是助手时，用「聊天建议」那个角色起几条。
    // 与自动命名同一条规矩：角色没启用就什么都不做，失败不出声。
    LaunchedEffect(sessionId, busy, allMessages.size, draft.isEmpty()) {
        val sid = sessionId ?: return@LaunchedEffect
        if (busy || draft.isNotEmpty()) return@LaunchedEffect
        if (allMessages.lastOrNull()?.role != "assistant") return@LaunchedEffect
        if (suggestFor == allMessages.size) return@LaunchedEffect
        suggestFor = allMessages.size
        val tail = allMessages.takeLast(6).joinToString("\n\n") { message ->
            val who = if (message.role == "user") "用户" else "助手"
            "$who：${message.content.take(600)}"
        }
        suggestions = emptyList()
        val prompt = buildString {
            append("看下面这段对话的结尾，给用户写三条**接下来可能想说的话**。\n\n")
            append("要求：每条不超过 20 个字；三条之间换行；不要编号、不要引号、不要解释；\n")
            append("要具体到这件事上（提到文件、命令、下一步），不要写「继续」「好的」这种空话。\n\n")
            append(tail)
        }
        val raw = RoleRunner.complete(context, databasePath, ModelRole.Suggest, prompt)
            ?: return@LaunchedEffect
        val picked = raw.lines()
            .map { line ->
                line.trim()
                    .removePrefix("-").removePrefix("*")
                    .trim()
                    .trimStart('1', '2', '3', '4', '.', '、', '）', ')', ' ')
                    .trim('"', '\'', '“', '”', '「', '」')
                    .trim()
            }
            .filter { it.isNotBlank() && it.length in 2..30 }
            .distinct()
            .take(3)
        suggestions = if (sid == sessionId) picked else emptyList()
    }

    val selectedMessages = allMessages.filter { it.id in selected }.sortedBy { it.seq }

    /**
     * 删掉选中的这几条（D546）。
     *
     * 逐条调 `deleteMessage` 而不是造一个批量 FFI：那个动词已经处理了
     * "这条消息带着工具往返就整单元一起删"（`removed > 1`），批量那条路要重新实现一遍
     * 同一套判据，而两份判据迟早分叉。代价是 N 次开库——多选十几条的时候能感觉到，
     * 但那是一次用户主动发起的破坏性动作，慢一点比删错好。
     *
     * **一条失败就停**，并把已经删掉的条数说清：继续删下去的话，用户看到的是
     * "删了一半、界面停在选择模式"，而他不知道该重来还是接着点。
     */
    val deleteSelected: () -> Unit = {
        if (selectedMessages.isEmpty()) {
            notice = "先选一条消息"
        } else {
            scope.launch {
                var gone = 0
                // 失败原因装在一个不可变的值里，靠 `Result` 带出来——被闭包捕获的 `var`
                // Kotlin 不给智能转换，写成 `var failure: String?` 会在 `if (failure != null)`
                // 那一步编译不过（"captured member cannot be smart cast"）。
                var failed: Result<Unit>? = null
                for (message in selectedMessages) {
                    val outcome = ChatRepository.deleteMessage(databasePath, message.id)
                        .map { }
                    if (outcome.isSuccess) {
                        gone += 1
                    } else {
                        failed = outcome
                        break
                    }
                }
                val error = failed?.exceptionOrNull()?.message
                selecting = false
                selected = emptySet()
                reloadKey += 1
                notice = when {
                    error != null && gone == 0 -> "删除失败：$error"
                    error != null -> "删掉了 $gone 条，第 ${gone + 1} 条失败：$error"
                    else -> "已删除 $gone 条消息"
                }
            }
        }
    }

    val copySelected: () -> Unit = {
        if (selectedMessages.isEmpty()) {
            notice = "先选一条消息"
        } else {
            putClipboard(context, "选中的消息", selectedMessages.joinToString("\n\n") { it.content })
            notice = "已复制 ${selectedMessages.size} 条消息"
            selecting = false
            selected = emptySet()
        }
    }

    /**
     * 把选中的这几条复制到一条**新会话**（D552）。
     *
     * 与「更多 → 创建分支」不是同一件事，别照抄那边的语义：
     * - 分支是"从这条往前都算"，切点按单元算；
     * - 这里是"就这几条，中间隔着的不要"。
     *
     * 所以它走 `copyMessages`（storage 那边 `CopyScope::Only`），副本里的序号会重排成 1..N。
     *
     * **不自动跳过去**：用户点的是"搬一份出去"，搬完他还在原地看原来的会话；
     * 想接着在新会话里写，抽屉顶上就是它（`updated_at` 是刚写的）。
     * 复制成功要说清条数与标题——只说"已复制"的话他得翻列表自己确认。
     */
    val copySelectedToNewChat: () -> Unit = {
        val target = sessionId
        when {
            selectedMessages.isEmpty() -> notice = "先选一条消息"
            target == null -> notice = "这条会话还没落库：先发一句，再回来复制"
            else -> scope.launch {
                // 源按 id 现取（铁律①）：`selectedMessages` 是这一拍的列表快照，
                // 而复制要用的必须是库里此刻的那几条。storage 那边还会再核一遍归属。
                val ids = selectedMessages.map { it.id }
                ConversationRepository.copyMessages(
                    databasePath = databasePath,
                    sessionId = target,
                    messageIds = ids,
                ).fold(
                    onSuccess = { made ->
                        notice = "已复制 ${made.copied} 条到「${made.title}」"
                        selecting = false
                        selected = emptySet()
                    },
                    onFailure = { notice = "没复制成：${it.message}" },
                )
            }
        }
    }

    // 切版本 / 切原文-编辑（D137）：成功后重读，界面只看库里的状态，不做本地猜测。
    val switchVersion: (String, Long, String) -> Unit = { id, versionNo, view ->
        scope.launch {
            ChatRepository.switchVersion(databasePath, id, versionNo, view).fold(
                onSuccess = { reloadKey += 1 },
                onFailure = { notice = "切版本失败：${it.message}" },
            )
        }
    }

    // 「更多 → 翻译这条」（D306）：旁路跑一次，结果在弹层里看。
    // 没启用「翻译」这个角色时说清怎么启用——不落库、不改消息，这条旁路不留痕。
    val translateMessage: (ChatMessage) -> Unit = { message ->
        moreForId = null
        translating = true
        notice = "正在翻译…"
        scope.launch {
            val prompt = buildString {
                append("把下面这段文字翻译一下。\n\n")
                append("规则：它是中文就翻成英文，是别的语言就翻成中文；\n")
                append("只输出译文，不要解释、不要加引号、不要保留原文、不要写「译文：」。\n\n")
                append(message.content)
            }
            val raw = RoleRunner.complete(context, databasePath, ModelRole.Translate, prompt)
            translating = false
            if (raw == null) {
                notice = "翻译没启用：设置 → 模型与提示词 → 默认模型 → 翻译 里选一个模型"
            } else {
                notice = null
                translateFor = TranslateResult(source = message.content.take(60), text = raw.trim())
            }
        }
    }

    // 这里原来有一支「复制为新版本（临时探针）」：`turn_run` 没接之前用它给版本 UI 造数据。
    // 2026-11-26 按用户要求删掉——菜单一行只放短标签，而且"临时"两个字不该出现在
    // 用户每天点的菜单里。`ChatRepository.saveVersion` 还在（重试失败那条路用它留残文），
    // 重新生成接上之后版本自然会有数据。

    val saveEdit: (ChatMessage, Long, String, String) -> Unit = { message, versionNo, text, before ->
        val trimmed = text.trim()
        when {
            trimmed.isEmpty() -> notice = "编辑后的内容不能为空"
            // 比的是**预填的那一份**，不是列表快照：快照滞后时会误判成"内容没变"。
            trimmed == before.trim() -> notice = "内容没变"
            else -> scope.launch {
                ChatRepository.editVersion(databasePath, message.id, versionNo, trimmed).fold(
                    onSuccess = {
                        reloadKey += 1
                        notice = "已保存（用户编辑：不改颜色）"
                    },
                    onFailure = { notice = "编辑失败：${it.message}" },
                )
            }
        }
    }

    // 这里原来有一支「用工具改这一版（临时探针）」。它验的是 `message_versions` 里那两份正文
    // 的颜色，而不是"工具改一条消息"这件事——工具改消息早就是真的了（`apply_unit_edits`，
    // 一次事务写这条消息的所有块）。用户 2026-11-26 要求把那一条从菜单里去掉：留着它等于
    // 让人以为"工具改消息"还没接。

    val deleteVersion: (String, Long) -> Unit = { id, versionNo ->
        // 先记下"界面想删哪一版"，再看仓储那边回的 count/active：两行对不上就能定位。
        NLog.i("Version", "点删除：id=$id 请求版号=$versionNo")
        scope.launch {
            ChatRepository.deleteVersion(databasePath, id, versionNo).fold(
                onSuccess = { left ->
                    reloadKey += 1
                    notice = "已删除这一版（剩 $left 版）"
                },
                onFailure = { notice = "删版本失败：${it.message}" },
            )
        }
    }

    // 删整条消息（D152）：正文连版本一起没。破坏性动作，先问一次。
    val deleteMessage: (ChatMessage) -> Unit = { message ->
        NLog.i("Version", "点删除整条消息：id=${message.id}")
        scope.launch {
            ChatRepository.deleteMessage(databasePath, message.id).fold(
                onSuccess = { removed ->
                    reloadKey += 1
                    notice = if (removed > 1) {
                        "已删除这条消息（连同它的 $removed 条工具往返）"
                    } else {
                        "已删除这条消息"
                    }
                },
                onFailure = { notice = "删除失败：${it.message}" },
            )
        }
    }

    // 分享的两个出口（D517）同源于一份结构（`ShareDoc`）：开关一开一关，两边带上的东西一样。
    // 各写一遍的话，迟早出现"MD 里带着思考、图片里没有"——而用户点的是同一组开关。
    val shareSections: () -> List<ShareSection> = {
        ShareDoc.sections(
            picked = selectedMessages,
            includeThinkingTools = includeThinkingTools,
            includeDetails = includeDetails,
            stampOf = { millis -> stampOf(context, millis) ?: "—" },
            userName = UserProfile.name(context),
            assistantName = ASSISTANT_NAME,
        )
    }
    // 主题色要在这里读一次（`MaterialTheme.colorScheme` 只能在组合里读）：
    // 图里的色必须与用户眼睛看到的那一套一致，自己猜一套的话深色主题会导出浅色的图。
    val cardColors = MaterialTheme.colorScheme
    val shareAsMarkdown: () -> Unit = {
        if (selectedMessages.isEmpty()) {
            notice = "先选一条消息"
        } else {
            val body = ShareDoc.markdown(shareSections())
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, body)
            }
            context.startActivity(Intent.createChooser(send, "分享对话"))
            shareOpen = false
            selecting = false
            selected = emptySet()
            notice = "已打开分享（Markdown，含 ${selectedMessages.size} 条消息）"
        }
    }
    // 图片：按同一份结构重画一张（不是截屏——滚出屏幕的那几条根本不在屏幕上）。
    val shareAsImage: () -> Unit = {
        if (selectedMessages.isEmpty()) {
            notice = "先选一条消息"
        } else {
            val sections = shareSections()
            val colors = ShareCard.Colors(
                background = cardColors.background.toArgb(),
                card = cardColors.surfaceContainerHigh.toArgb(),
                ink = cardColors.onSurface.toArgb(),
                dim = cardColors.onSurfaceVariant.toArgb(),
                accent = cardColors.primary.toArgb(),
            )
            shareOpen = false
            notice = "正在生成图片…"
            scope.launch {
                val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
                    .format(Instant.now().atZone(ZoneId.systemDefault()))
                val built = withContext(Dispatchers.IO) {
                    ShareCard.render(
                        sections = sections,
                        title = title,
                        subtitle = "NMoi · $stamp · ${sections.size} 条消息",
                        colors = colors,
                    ).mapCatching { bitmap ->
                        val size = "${bitmap.width}×${bitmap.height}"
                        val file = ShareCard.save(context, bitmap).getOrThrow()
                        bitmap.recycle()
                        file to size
                    }
                }
                built.onSuccess { (file, size) ->
                    FileIntents.share(context, file)
                        .onSuccess {
                            notice = "已生成图片 $size，选一个应用发出去"
                            selecting = false
                            selected = emptySet()
                        }
                        .onFailure { notice = "图片已经生成（$size），但没有应用能收它：${it.message}" }
                }.onFailure { notice = "生成图片失败：${it.message}" }
            }
        }
    }

    // 选择模式也要吃返回键：先退选择，再谈退出页面（和抽屉同一套"后注册者优先"）。
    // 返回键要一层一层退（用户 2026-10-26 报：浮层弹出来后按返回直接退应用，不是关浮层）。
    // 优先级按叠放层次从高到低：编辑对话框 → 「更多」面板 → 分享面板 → 选择模式。
    // 抽屉与页面栈的返回在 MainActivity 里；ChatScreen 后注册，所以内层先轮到它。
    val overlayOpen = confirmDelete != null || confirmDeleteMany.isNotEmpty() ||
        editingId != null || moreForId != null || shareOpen || selectionMoreOpen ||
        selecting || modelSheet || thinkingSheet || queueSheet || todoSheet || plusMenu || regenFailure != null ||
        stopPrompt != null || toolsPanel || filesPanel || filesPreview != null ||
            archivePreview != null || recording != null || searchOpen || asrOpen ||
            annotationsSheet || uniqueOpen
    BackHandler(enabled = overlayOpen) {
        when {
            // 录音（D519）先收：按返回等于"这段不要了"。不拦的话它会退到抽屉/退出应用，
            // 而麦克风还开着——用户看不出来，只觉得"返回之后微信语音录不了"。
            recording != null -> cancelRecording()
            searchOpen -> searchOpen = false
            watchSheet != null -> watchSheet = null
            asrOpen -> asrOpen = false
            // 三选一**必须处理**（D228）：它决定库里留哪一版，返回键在这里什么也不做。
            // 点外面也不关——不是"关掉就回到原样"，关掉等于替用户选了"保留上一版"。
            regenFailure != null -> Unit
            // 停止之后那一问同理：关掉等于替他选了"留着这一版"。
            stopPrompt != null -> Unit
            // 顺序 = 叠放顺序，从上往下退：先关最后打开的那一层。
            uniqueOpen -> uniqueOpen = false
            plusMenu -> plusMenu = false
            queueSheet -> queueSheet = false
            todoSheet -> todoSheet = false
            toolsPanel -> toolsPanel = false
            archivePreview != null -> archivePreview = null
            filesPreview != null -> filesPreview = null
            filesPanel -> filesPanel = false
            thinkingSheet -> thinkingSheet = false
            modelSheet -> modelSheet = false
            annotationsSheet -> annotationsSheet = false
            confirmDelete != null -> confirmDelete = null
            confirmDeleteMany.isNotEmpty() -> confirmDeleteMany = emptyList()
            editingId != null -> editingId = null
            moreForId != null -> moreForId = null
            // 顺序按叠放：分享是从「更多」里点开的，它压在上面，先关它。
            shareOpen -> shareOpen = false
            // 选择模式那颗「更多」：关掉它，选择模式本身还在（再按一次才退选择）。
            selectionMoreOpen -> selectionMoreOpen = false
            else -> {
                selecting = false
                selected = emptySet()
            }
        }
    }

    /**
     * 重试（0.15h / D185）：**前缀重发**——发出去的是"这一条（含）之前的历史"，不新增用户消息。
     *
     * `upTo` = 最后一条发出去的消息，`target` = 结果落成哪条助手消息的新版本。
     * 助手消息重试 → 重新生成这条回答，旧回答留成上一版；用户消息重试 → 这一句再发一次，
     * 下面那条助手消息多一版（下面没有就新增一条）。
     *
     * **关于"段"**：`upTo` 取的是列表里的上一条。分界线在界面上还画不出来、也插不了，
     * 所以真会话里目前只有一段；等线能插了，core 会用 `NotInWindow` 把跨段的请求顶回来
     * （不泄漏别的段），界面上再补"这条是这段的第一条"那种前置判断。
     */
    val runRegen: (String, String, String?, Boolean, String?) -> Unit =
        { sid, upTo, target, append, regenScope ->
        scope.launch {
            busy = true
            notice = null
            runningSession = sid
            // 就地渲染（D227）：这一轮的正文画在**目标消息**上，不再在底部另起一块。
            // 目标为空（用户消息重试、下面没有回答可挂）时仍然在底部——结果会落成一条新消息，
            // 那个位置就是它要去的地方，提前摆一个气泡在那里不算撒谎。
            regenTarget = target
            regenInPlace = regenScope == AppSettings.REGEN_OLD_IN_PLACE
            // 续话（0.15av）：落库那份是「原正文 + 续文」，流里只有续文那一截。
            // 这里把原正文预置成起点——native 那边的缓冲也垫了同一段，两边的字数才对得上。
            val before = if (append && target != null) {
                allMessages.firstOrNull { it.id == target }?.content.orEmpty()
            } else {
                ""
            }
            live = LiveReply(
                round = 0,
                running = true,
                text = before,
                prefix = before,
                regen = true,
                append = append,
            )
            settling = false
            // 和发送同一条记录：切走再切回来时"还在跑"要能显示（0.15c）。
            GeneratingTracker.mark(sid, true)
            try {
                // 「允许生成新版本」（D185）。读的是应用设置，不是页面里的缓存。
                val allowNewVersion = AppSettings.allowNewVersion(context)
                val result = TurnRepository.regen(
                    context = context,
                    databasePath = databasePath,
                    sessionId = sid,
                    upTo = upTo,
                    target = target,
                    // **永远先留着两版**（D273）：停止时要问"留哪一版"，问之前上一版不能已经没了。
                    // 关着"允许生成新版本"的话，成功之后由下面把上一版删掉（覆盖语义不变）。
                    allowNewVersion = true,
                    append = append,
                    regenScope = regenScope,
                    stream = assistant.stream,
                )
                result.fold(
                    onSuccess = { outcome ->
                        notice = (if (append) "续话：" else "重试：") + outcome.describe()
                        // 停止（D273 / D588）：**一律问**"留哪一版"——用户按了停止，两版都在库里，
                        // 留哪一版必须由他自己选（以前只在"允许生成新版本"关着时弹，开着时
                        // 直接停在半截那一版，用户会觉得"我刚看到的正文怎么变回去了"）。
                        val anchor = outcome.anchor ?: target
                        if (outcome.cancelled && anchor != null) {
                            stopPrompt = StoppedTurn(
                                messageId = anchor,
                                length = outcome.assistant?.length ?: 0,
                            )
                        }
                        // 成功 + 设置是"覆盖"：把上一版删掉（D273 把覆盖从 core 挪到这儿，
                        // 因为停止时要先留着它）。版号现读，不猜。
                        if (!outcome.cancelled && !allowNewVersion && anchor != null) {
                            val info = ChatRepository.versions(databasePath, anchor).getOrNull()
                            val previous = ((info?.active ?: 1) - 1).toLong()
                            if (previous >= 1L) {
                                ChatRepository.deleteVersion(databasePath, anchor, previous)
                                reloadKey += 1
                            }
                        }
                    },
                    onFailure = { error ->
                        // 残文要在清掉 `live` 之前取：三选一里「保留这一版」存的就是这一份。
                        val partial = live?.text.orEmpty()
                        val partialReasoning = live?.reasoning.orEmpty()
                        val reason = error.message ?: "原因不明"
                        if (target != null) {
                            // 三选一（D228）：这一版要不要留、上一版要不要留，由用户定。
                            // 一个字都没收到时也弹——「保留这一版」灰着写原因，
                            // 比一行会自己消失的提示更能说清"你的消息还在"。
                            regenFailure = RegenFailure(
                                messageId = target,
                                text = partial,
                                reasoning = partialReasoning,
                                reason = reason,
                                sessionId = sid,
                            )
                        } else {
                            notice = (if (append) "续话失败：" else "重试失败：") + reason
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                // 页面走了：状态跟着一起销毁，不用收尾（也不该在这里写 state）。
                throw cancelled
            } catch (failure: Throwable) {
                // **这条 catch 是补出来的**（2026-11-04）：以前只要 `regen` 抛出来（不是回
                // `Result.failure`），协程就死在这一行，下面的 `busy = false` 永远不执行——
                // 界面上"正在生成"一直转，而原生那边早就没有请求了。
                notice = (if (append) "续话失败：" else "重试失败：") +
                    (failure.message ?: failure.javaClass.simpleName)
            } finally {
                // 收尾只写一次，放在 finally 里：抛不抛都得把界面收干净。
                runningSession = null
                GeneratingTracker.mark(sid, false)
                busy = false
                live = null
                regenTarget = null
        regenInPlace = false
                regenInPlace = false
                settling = false
                reloadKey += 1
            }
        }
    }

    /**
     * 点「重试」：按这一条在列表里的位置算出 `upTo` / `target`，算不出来就说原因。
     *
     * **落在哪儿**（D284）：这一条之后还有没有新的一轮。
     * - 没有（它就是最新的那条）→ 整轮替换，跟以前一样。
     * - 有（点的是中间某条）→ 默认**只换这一条**，后面的消息一条都不动；
     *   应用设置里选成「删掉后面的」才走整轮替换，而且先问一句"会没掉几条"。
     *
     * 以前一律整轮替换：点 a1 会把 u2 / a2 一起删掉，屏幕上还看着像"在 a2 的位置重试"。
     */
    val retryTurn: (ChatMessage) -> Unit = { message ->
        val sid = sessionId
        val index = allMessages.indexOfFirst { it.id == message.id }
        val hasLaterTurn = allMessages.drop(index + 1).any { it.isUser }
        val truncate = AppSettings.regenOldMessage(context) == AppSettings.REGEN_OLD_TRUNCATE
        when {
            busy -> notice = "上一轮还没结束（要打断就先点停止）"
            sid == null -> notice = "这条会话还没落库，没法重发"
            index < 0 -> notice = "这条消息已经不在列表里了：先刷新再看"
            message.isUser -> {
                // 用户消息重试：这一句自己就是最后一条发出去的东西。
                val reply = allMessages.getOrNull(index + 1)?.takeIf { !it.isUser }
                val scope = if (hasLaterTurn && !truncate) {
                    AppSettings.REGEN_OLD_IN_PLACE
                } else {
                    null
                }
                if (hasLaterTurn && truncate) {
                    truncateAsk = RegenAsk(sid, message.id, reply?.id, allMessages.size - index - 1)
                } else {
                    runRegen(sid, message.id, reply?.id, false, scope)
                }
            }

            else -> {
                // `up_to` 取的是**这一轮的用户消息**，不是列表里的上一条。
                // 列表里上一条很可能是这一轮自己的工具结果——那样重发等于把"已经跑过的 9 步"
                // 一起递过去，模型看见结果就只补一句总结，看着像"根本没重测"（用户 2026-11-04 报的）。
                val user = allMessages.take(index).lastOrNull { it.isUser }
                when {
                    user == null -> notice = "这条前面没有用户消息，没法重发"
                    hasLaterTurn && truncate ->
                        truncateAsk = RegenAsk(sid, user.id, message.id, allMessages.size - index - 1)
                    else -> runRegen(
                        sid,
                        user.id,
                        message.id,
                        false,
                        if (hasLaterTurn) AppSettings.REGEN_OLD_IN_PLACE else null,
                    )
                }
            }
        }
    }

    /**
     * 续话（D193）：把这一段再发一次，让模型**接着往下写**。
     *
     * - 最后一条是助手消息：`upTo` 与 `target` 都是它，正文接在原正文后面，落成新版本
     *   （切回上一版能看见接之前的样子）。
     * - 最后一条是用户消息：照常落一条新的助手消息。
     *
     * 只在"列表里最后一条可重试的消息"上给这一项——续话问的是"现在聊到哪儿了"，
     * 挂在中间某条上会让模型把后面的话再写一遍。
     */
    val continueTurn: (ChatMessage) -> Unit = { message ->
        val sid = sessionId
        when {
            busy -> notice = "上一轮还没结束（要打断就先点停止）"
            sid == null -> notice = "这条会话还没落库，没法接着说"
            message.isUser -> runRegen(sid, message.id, null, false, null)
            else -> runRegen(sid, message.id, message.id, true, null)
        }
    }

    // 只落库、不请求（长按 ↑ 的那两项，PLAN §3.12）：语义是"先记下来、晚点再发"。
    // 会话不存在就先建——建失败要说原因，不能静默丢掉用户刚打的字。
    /**
     * 屏幕上此刻的正文（D209）。**以原生输入框为准**，`draft` 只当兜底：
     * 输入法、程序化清空、草稿恢复三条路都可能让两者短暂不一致，
     * 而用户点发送时看到的是框里那一份。
     */
    fun composerText(): String =
        editTextRef.value?.text?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: draft.trim()

    val appendOnly: (String) -> Unit = { role ->
        val text = composerText()
        when {
            text.isEmpty() -> notice = "先写点什么"
            busy -> notice = "上一轮还没结束（要打断就先点停止）"
            else -> scope.launch {
                busy = true
                try {
                    val sid = sessionId ?: onCreateSession()
                    if (sid == null) {
                        notice = "建会话失败：原因在 设置 → 调试 → 日志"
                    } else {
                        ChatRepository.append(databasePath, sid, role, text).fold(
                            onSuccess = {
                                draft = ""
                                // 同上：键还停在 `__new__` 上，等 effect 下一帧再存就晚了。
                                DraftStore.save(context, draftKey, "")
                                reloadKey += 1
                                notice = if (role == "user") {
                                    "已存为用户消息（没发给模型）"
                                } else {
                                    "已存为助手消息（没发给模型）"
                                }
                            },
                            onFailure = { notice = "存失败：${it.message}" },
                        )
                    }
                } finally {
                    // 与重试那条同一个道理（D249）：抛出去也得把 `busy` 收回来，
                    // 否则整页再也发不出东西。
                    busy = false
                }
            }
        }
    }

    /**
     * 把"以为在跑、其实没在跑"的状态收干净（D249）。
     *
     * watchdog 与「停止」键共用这一份：两处各写一遍，迟早一边忘了清 `pending` 或 `live`。
     * 收完补领一次结果——那一轮可能刚好在这一段里结束。
     */
    fun clearStuckTurn() {
        val sid = sessionId ?: return
        busy = false
        runningSession = null
        GeneratingTracker.mark(sid, false)
        settling = false
        live = null
        regenTarget = null
        regenInPlace = false
        pending = null
        reloadKey += 1
        notice = when (val missed = TurnRunner.takeRecent(sid)) {
            is TurnEvent.Finished -> missed.message
            is TurnEvent.Failed -> missed.message
            else -> "这一轮在原生那边已经结束了（界面刚才没收到收尾）：没有新消息就是它失败了，原因在 设置 → 调试 → 日志"
        }
    }

    /**
     * 状态对账（D249）：**`busy` 只能由"原生那一轮真的结束了"来清**。
     *
     * 为什么要有这一条：`busy` 原来只有两个清的地方——发送那条路等 `TurnEvent.Finished`，
     * 重试那条路等 `regen(...)` 返回。两个都可能漏：事件丢了（页面刚重组完）、
     * 协程死在中途（抛在 `Result` 之外）、native 卡住不返回。任何一种都让界面永远停在
     * "正在生成"，而原生那边早就没有请求了——用户看到的就是"卡住了，也不发请求"。
     *
     * 判据跟 D236 一样：**以原生为准**。连续三拍（约 3 秒）都说没在跑才收——
     * 刚点下去那一小段 native 还没登记，一看见 false 就收会误杀刚起的一轮。
     */
    LaunchedEffect(sessionId, busy) {
        val sid = sessionId ?: return@LaunchedEffect
        if (!busy) return@LaunchedEffect
        var idle = 0
        while (busy) {
            delay(1_000)
            if (!busy) break
            val running = withContext(Dispatchers.IO) {
                NmoiFfi.turnBusy(sid).getOrNull()?.optBoolean("running") ?: true
            }
            if (running) {
                idle = 0
                continue
            }
            idle += 1
            if (idle < 3) continue
            clearStuckTurn()
            break
        }
    }

    // 进页面时跟原生对一次账（0.15c）：本地缓存可能是上一轮的残留。
    // 查不到就当他还在跑——宁可多显示一次"正在生成"，也别把真在跑的那一轮当成结束了。
    LaunchedEffect(sessionId) {
        val sid = sessionId ?: return@LaunchedEffect
        if (!GeneratingTracker.isRunning(sid)) return@LaunchedEffect
        // 刚点发送那一小段：native 还没登记，`turnBusy` 一定是 false。
        // 一拍就判"没在跑"会把刚发出去的那一轮连 `pending` 一起清掉——屏幕上就是
        // "发完什么都没有"（2026-11-05 真机第一张图）。跟 watchdog 一样连看三拍。
        var alive = false
        for (attempt in 0 until 3) {
            alive = withContext(Dispatchers.IO) {
                NmoiFfi.turnBusy(sid).getOrNull()?.optBoolean("running") ?: true
            }
            if (alive) break
            delay(700)
        }
        if (GeneratingTracker.reconcile(sid, alive)) {
            // 这一轮在我们不在的时候结束了（或者根本没跑起来）。
            // 三样都要收干净：`pending` 不清，那句「发送中…」会一直挂着（用户 2026-11-04 报的）。
            runningSession = null
            pending = null
            live = null
            settling = false
            busy = false
            reloadKey += 1
            // 结果可能是在页面不在的时候到的：那时候事件没人收，从 `TurnRunner` 补领一次。
            notice = when (val missed = TurnRunner.takeRecent(sid)) {
                is TurnEvent.Finished -> missed.message
                is TurnEvent.Failed -> missed.message
                else -> "上一轮已经结束（原生那边没有在跑的了）：没有新消息就是它失败了，原因在 设置 → 调试 → 日志"
            }
        } else if (alive) {
            runningSession = sid
            // 切走再切回来：这一轮还在跑，把流式气泡重新立起来，轮询才会开始。
            if (live == null) live = LiveReply(round = 0, running = true)
            // 用户那条消息已经落库了（`turn_run` 先存再发），让库里那份顶掉乐观气泡。
            pending = null
            reloadKey += 1
        }
    }

    // 真的发一轮（D157；2026-10-31 改成"交给 TurnRunner，页面只订阅"）。
    //
    // 三条规矩合起来是用户那天口述的语义：
    // - 会话**空闲** → 立刻发；
    // - 会话**正在跑** → 不报错、不丢字，**排进这个会话的队列**，并告诉他排第几位；
    // - 这一轮**正常结束** → TurnRunner 自动取队首接着发；**失败 / 被停止** → 队列停在原地等他处理。
    val sendTurn: () -> Unit = {
        val text = composerText()
        val images = pendingImages
        val files = pendingFiles
        // 只有图/文件没有字：正文给一句占位，否则库里会是一条空消息（`Message::validate` 也拒）。
        // 这句话是**用户那条消息的正文**，界面上能看见，不是藏在别处的元数据。
        val body = text.ifEmpty {
            when {
                files.isNotEmpty() -> "（文件）"
                images.isNotEmpty() -> "（图片）"
                else -> ""
            }
        }
        when {
            body.isEmpty() -> notice = "先写点什么"
            else -> {
                draft = ""
                // 同步落一次空草稿：只靠 `draft = ""` 的话，`LaunchedEffect` 要下一帧才存，
                // 而新建会话那条路是先建会话、再回来重新装载草稿——那一下会把刚发出去的字读回来。
                DraftStore.save(context, draftKey, "")
                // 新会话草稿也要**同步清掉**（D450）：它已经落成一条真会话了。
                // 不清的话，下一次点「新会话」会把刚发出去的字与附件又摆回输入框。
                NewChatDraft.clear(context, sessionId ?: NewChatDraft.NEW)
                pendingImages = emptyList()
                pendingFiles = emptyList()
                notice = null
                scope.launch {
                    val sid = sessionId ?: onCreateSession()
                    if (sid == null) {
                        // 连会话都建不出来：把字放回输入框，别吞掉用户刚打的。
                        draft = text
                        pendingImages = images
                        pendingFiles = files
                        // 回填之后草稿也要跟上，否则切走再回来会丢掉它们。
                        NewChatDraft.save(
                            context,
                            sid ?: NewChatDraft.NEW,
                            NewChatDraft.Snapshot(text = text, images = images, files = files),
                        )
                        notice = "建会话失败：原因在 设置 → 调试 → 日志"
                        return@launch
                    }
                    // 视觉覆盖（D291）：这个角色指定了独立模型时，先把图转录成文字再发。
                    // 失败或没启用就照旧发图——旁路挂了不该把用户的消息卡住。
                    var bodyToSend = body
                    var imagesToSend = images
                    if (images.isNotEmpty()) {
                        if (RoleRunner.target(context, databasePath, ModelRole.Vision) != null) {
                            notice = "视觉覆盖：正在读 ${images.size} 张图…"
                        }
                        val transcript = runCatching {
                            RoleRunner.transcribe(context, databasePath, images)
                        }.getOrNull()
                        notice = null
                        if (transcript != null) {
                            bodyToSend = if (text.isBlank()) {
                                transcript
                            } else {
                                "$text\n\n$transcript"
                            }
                            imagesToSend = emptyList()
                            NLog.i("Chat", "视觉覆盖：${images.size} 张图已转录成 ${transcript.length} 字")
                        }
                    }
                    // 听觉覆盖（D341）：附件里的音频先转写成文字。文件照旧发下去——
                    // 芯片与落盘都是它，主模型拿到的是"文件 + 一段转写"，不是音频字节。
                    // 两条路都算"启用了"：配了 ASR 走转写（便宜、通用），没配才退回让模型自己听（D523/D528）。
                    val audioFiles = files.filter { it.isAudio }
                    val asrOn = AsrRepository.configured(context)
                    if (audioFiles.isNotEmpty() &&
                        (asrOn || RoleRunner.target(context, databasePath, ModelRole.Audio) != null)
                    ) {
                        notice = if (asrOn) {
                            "语音转写：正在处理 ${audioFiles.size} 段音频…"
                        } else {
                            "听觉覆盖：正在听 ${audioFiles.size} 段音频…"
                        }
                        val heard = runCatching {
                            RoleRunner.transcribeAudio(context, databasePath, audioFiles)
                        }.getOrNull()
                        notice = null
                        if (heard != null) {
                            bodyToSend = if (bodyToSend.isBlank()) heard else "$bodyToSend\n\n$heard"
                            NLog.i("Chat", "听觉覆盖：${audioFiles.size} 段音频已转成 ${heard.length} 字")
                        }
                    }
                    // 视频的画面分析（D533）：配了视觉覆盖时，附件里的视频先抽帧、
                    // 再让视觉模型逐帧写成"极其详细"的文字。文件照旧发下去（芯片与落盘都是它），
                    // 主模型拿到的是"文件 + 一段画面分析"，不是几十万 token 的视频字节。
                    //
                    // 为什么要有这一条：能收视频的模型只有 Gemini 一家，而 1 分钟就是 6k–18k token；
                    // 更多的是收不了的模型——对它们，这段文字是**唯一**能知道画面里有什么的办法。
                    val videoFiles = files.filter { it.isVideo }
                    if (videoFiles.isNotEmpty() &&
                        RoleRunner.target(context, databasePath, ModelRole.Vision) != null
                    ) {
                        for (video in videoFiles) {
                            notice = "视觉覆盖：正在逐帧读 ${video.name}…"
                            val analysis = runCatching {
                                RoleRunner.describeVideo(context, databasePath, video)
                            }.getOrNull()
                            if (analysis != null) {
                                bodyToSend =
                                    if (bodyToSend.isBlank()) analysis else "$bodyToSend\n\n$analysis"
                                NLog.i("Chat", "视觉覆盖：${video.name} 已写成 ${analysis.length} 字")
                            }
                        }
                        notice = null
                    }
                    // 文件是芯片（D337）：正文一个字不加；落盘与"给路径还是内联"由 core 决定。
                    val outgoing = bodyToSend
                    if (TurnRunner.isRunning(sid)) {
                        if (imagesToSend.isNotEmpty() || files.isNotEmpty()) {
                            // 队列里只存文字：带附件的这一轮排进去，附件就悄悄丢了。
                            draft = text
                            pendingImages = images
                            pendingFiles = files
                            notice = "这一轮还在跑：等它结束再发附件（排队暂不支持图片与文件）"
                            return@launch
                        }
                        val position = SendQueue.enqueue(sid, outgoing)
                        notice = "已排队（第 $position 位）：这一轮结束后自动继续"
                    } else if (!TurnRunner.start(
                            context,
                            databasePath,
                            sid,
                            outgoing,
                            imagesToSend,
                            files,
                            meterKey,
                        )
                    ) {
                        if (imagesToSend.isNotEmpty() || files.isNotEmpty()) {
                            draft = text
                            pendingImages = images
                            pendingFiles = files
                            notice = "这一轮马上结束：等它收尾再发附件（排队暂不支持图片与文件）"
                            return@launch
                        }
                        // 抢跑（刚好在这一瞬间被别的入口起来了）：退一步排队，不丢字。
                        SendQueue.enqueue(sid, outgoing)
                        notice = "已排队：这一轮马上结束，等它收尾就继续"
                    } else {
                        // 立刻上屏（0.15ah）：**不等 Started 事件**。
                        // 新建会话时页面要先换到新 id，事件可能赶在那之前到、随后被
                        // `remember(sessionId)` 清掉——那样第一句话就看不见了。
                        pending = PendingSend(
                            session = sid,
                            text = outgoing,
                            at = System.currentTimeMillis(),
                            imageCount = imagesToSend.size,
                            fileCount = files.size,
                        )
                    }
                }
            }
        }
    }

    // 后台跑出来的结果。**只在"正看着这个会话"时反应**：事件带 sessionId，
    // 不是当前这个就丢掉——这正是以前"跑完 A 却把 B 的按钮点亮"的那类错。
    LaunchedEffect(sessionId) {
        val watching = sessionId ?: return@LaunchedEffect
        TurnRunner.events.collect { event ->
            if (event.sessionId != watching) return@collect
            when (event) {
                is TurnEvent.Started -> {
                    pending = PendingSend(
                        session = event.sessionId,
                        text = event.text,
                        at = System.currentTimeMillis(),
                        // 图已经交给 core 了，界面上得留个痕：不然发完那一刻图凭空消失，
                        // 看着像"图被吞了"。
                        imageCount = event.imageCount,
                    )
                    // 空壳先立起来：正文与思考各自从零开始长。
                    live = LiveReply(round = 0, running = true)
                    settling = false
                    busy = true
                }

                is TurnEvent.Finished -> {
                    // **不立刻清**：库里那份还没读回来，先清会让气泡闪一下。
                    // 保持"正在生成"的形态，等 `snapshot` 换过再收（见上面那条 effect）。
                    val streamed = live?.sawDelta == true
                    live = live?.copy(running = false)
                    settling = true
                    busy = false
                    reloadKey += 1
                    val left = SendQueue.count(watching)
                    // 一个字都没逐字长出来：说清是哪一种原因（D242）。不说的话，
                    // 用户只会看到"等半天一下全出来"，然后问"流式意义何在"。
                    val why = when {
                        streamed -> ""
                        !assistant.stream -> "（助手的「逐字输出」关着：去助手设置里打开）"
                        else -> "（这一轮没收到任何增量：端点可能不支持流式，已退回非流式一次性返回）"
                    }
                    notice = buildString {
                        append(event.message)
                        append(why)
                        if (left > 0) append("（队列还有 $left 条）")
                    }
                }

                is TurnEvent.Failed -> {
                    // 断在中途：已经收到的部分**留在屏幕上**（用户要能看见它写到哪儿断的），
                    // 但不假装它落库了——库里没有，所以标一句、点一下收掉。
                    val cut = live?.let { reply ->
                        if (reply.text.isBlank() && reply.reasoning.isBlank()) null
                        else reply.copy(running = false, cut = true)
                    }
                    live = cut
                    settling = false
                    pending = null
                    busy = false
                    reloadKey += 1
                    // 没存进去就把字还回输入框：宁可让他看到重复的一句，也不要静默丢字。
                    if (!event.textSaved) draft = event.text
                    notice = event.message
                }
            }
        }
    }

    // 位置键（D362）：点一下 / 滑一下、然后停手，右侧滑出四个键，驻留一秒自己退回。
    // 状态放在这一层：`listState` 要同时给消息区和这四个键用。
    val listState = rememberLazyListState()
    // 每条消息的行起点（D363）：由消息区算好递上来（那里才知道行是怎么分的）。
    val messageStarts = remember { mutableStateOf<List<Int>>(emptyList()) }
    var railTick by remember { mutableStateOf(0L) }
    var railHoldMs by remember { mutableStateOf(RAIL_HOLD_MS) }
    val railVisible = railTick != 0L
    /** 迷你地图（整条会话的目录）。关掉时不留任何东西。 */
    var miniMapOpen by remember(sessionId) { mutableStateOf(false) }
    // 自己出来：停 1 秒。按了键：停 1.5 秒——连点「下一条」逐条走的时候它不该走一半消失。
    val pokeRail = {
        railHoldMs = RAIL_HOLD_MS
        railTick = SystemClock.elapsedRealtime()
    }
    val holdRail = {
        railHoldMs = RAIL_KEY_HOLD_MS
        railTick = SystemClock.elapsedRealtime()
    }
    LaunchedEffect(railTick) {
        if (railTick == 0L) return@LaunchedEffect
        delay(railHoldMs)
        railTick = 0L
    }
    LaunchedEffect(listState) {
        // 只在"滑过又停下"的那一刻叫出来：一进页面 `isScrollInProgress` 就是 false，
        // 直接用它的值会让键在打开会话的瞬间自己弹一次。
        // 滑动**开始**时不去掐它：位置键自己按下的跳转也算一次滑动，掐了就会"按下就消失"。
        var was = false
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (was && !scrolling) pokeRail()
            was = scrolling
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (selecting) {
                SelectionTopBar(
                    count = selected.size,
                    onCancel = {
                        selecting = false
                        selected = emptySet()
                    },
                    onMore = { selectionMoreOpen = true },
                    onDelete = { confirmDeleteMany = selectedMessages },
                )
                // 选择模式下输入区是藏起来的，所以"已复制 N 条"这类提示要放在这儿。
                // 注意不能写 `if (notice != null) Text(notice)`：notice 是委托属性，
                // Kotlin 不给它做智能转换（编译期就会报 Smart cast is impossible）。
                val selectingNotice = notice
                if (selectingNotice != null) {
                    Text(
                        text = selectingNotice,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp),
                    )
                }
            } else {
                ChatTopBar(
                    title = title,
                    onOpenDrawer = onOpenDrawer,
                    onNewChat = onNewChat,
                )
                // 「文件已不存在」（D383）：**标题栏下方**、向上划出消失。
                // 为什么不放底部：用户点的是列表里的一行，眼睛在那儿；提示出现在底部看不见。
                // 为什么向上划：向下划像"又一个面板要收"，向上划才像"一句话飘走了"。
                missingHint?.let { hint ->
                    MissingFileHint(text = hint, onDone = { missingHint = null })
                }
                // 顶栏这一格也读 `ContextMeter`（D453）：没算完写「计算中」，
                // 不写 0——0 会被当成"窗口是空的"，而真实情况往往是"还没算"。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ModelBar(
                        label = modelLabel,
                        percentText = ContextMeter.label(meterKey),
                        percent = contextPercent,
                        onClick = { modelSheet = true },
                        modifier = Modifier.weight(1f),
                    )
                    // 「这一条会话的作者注释」（D554）：三态（跟随 / 单设 / 关掉）的入口。
                    //
                    // 为什么挂在模型条这一行的右端：这一行已经是"这一条会话现在按什么发"
                    // 的说明区（模型、占用），而作者注释也是同一类东西——它决定这一轮
                    // 请求里带什么。放进工具面板或助手页都不对：那两处分别是"能力"与"助手级"。
                    IconActionButton(
                        image = ActionIcons.Ellipsis,
                        description = "这一条会话的作者注释",
                        onClick = { annotationsSheet = true },
                        compact = true,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    // 点空白处（非按钮区）也叫一次：按钮自己会消费掉点击，这里收不到。
                    .pointerInput(Unit) { detectTapGestures(onTap = { pokeRail() }) },
            ) {
                if (sessionId == null) {
                    BlankConversationHint()
                } else {
                    MessageArea(
                        listState = listState,
                        onMessageStarts = { messageStarts.value = it },
                        // 换到"从头一页"之后滚到最上面（D365）。
                        scrollToTop = wantTop,
                        onScrollToTop = { wantTop = false },
                        onNewer = { anchor = PageAnchor.Tail },
                        snapshot = snapshot,
                        // 变更（D381）：点芯片先判文件还在不在——那一轮跑完到用户点开
                        // 之间，文件完全可能被删掉或改名。不在就只弹一句，不开空面板。
                        onOpenChange = { row ->
                            val action = ChangeList.onTap(
                                row.copy(exists = java.io.File(row.path).exists()),
                            )
                            when (action) {
                                is ChangeList.TapAction.Missing ->
                                    missingHint = "文件已不存在"
                                is ChangeList.TapAction.Open ->
                                    changeSheet = action.row
                            }
                        },
                        onOpenAllChanges = { rows -> changeListOpen = rows },
                        // 只画**当前这个会话**的那一条：切走时它不该跟着过去。
                        pending = pending?.takeIf { it.session == sessionId },
                        live = live,
                        // 托管暂停那张卡（D542）：只在"停着"时给，跑着的时候不给
                        // （那是另一条细行，在输入岛上面）。
                        watchPaused = watch?.takeIf { it.paused },
                        watchPending = watchPending,
                        onWatchResume = {
                            val sid = sessionId
                            if (sid != null) {
                                scope.launch {
                                    // 「继续」按**当前选的模型**重来（用户可能刚换过）——
                                    // `TurnRunner` 每次都是现读助手/供应商/模型的，
                                    // 所以这里只要发一条"继续"就够了，不必传模型。
                                    val resumed = WatchRepo.resume(databasePath, sid)
                                    watch = resumed
                                    if (resumed != null) {
                                        val todo = TodoRepo.load(databasePath, sid)
                                        val body = Watch.message(
                                            mode = resumed.mode,
                                            goal = resumed.goal,
                                            pending = todo.filter { it.state != "done" }
                                                .joinToString("\n") { "- [${it.state}] ${it.text}" },
                                        )
                                        // 令牌（D543）：与 `WatchRunner` 那条路同一个规矩——
                                        // 先落盘再发，发不出去就撤回来。
                                        val token = "${System.currentTimeMillis()}-r"
                                        WatchRepo.markInFlight(databasePath, sid, token)
                                        if (TurnRunner.startWatch(
                                                context, databasePath, sid, body, token,
                                            )
                                        ) {
                                            notice = "托管已继续（当前模型）"
                                        } else {
                                            WatchRepo.clearInFlight(databasePath, sid, token)
                                            notice = "这一轮已经在跑了"
                                        }
                                    }
                                }
                            }
                        },
                        onWatchStopHere = {
                            val sid = sessionId
                            if (sid != null) {
                                scope.launch {
                                    WatchRepo.stop(databasePath, sid)
                                    watch = null
                                    notice = "托管已终止"
                                }
                            }
                        },
                        // 重试就地渲染（D227）：这一轮的正文画在它身上，不在底部另起一块。
                        regenTarget = regenTarget,
                        inPlaceRegen = regenInPlace,
                        // 过程块（D229）：展开状态只活在这个会话的这次浏览里。
                        openGroups = openGroups,
                        onToggleGroup = { key -> openGroups[key] = openGroups[key] != true },
                        onOpenTool = { _, call -> toolSheet = ToolSheetTarget(call.callId, call) },
                        liveThinkingOpen = openGroups["live:think"] == true,
                        onToggleLiveThinking = {
                            openGroups["live:think"] = openGroups["live:think"] != true
                        },
                        onOpenRunningCall = { call ->
                            toolSheet = ToolSheetTarget(
                                callId = call.callId,
                                call = ToolCallArg(
                                    callId = call.callId,
                                    part = "",
                                    name = call.name,
                                    arguments = call.arguments,
                                    output = "",
                                    status = "running",
                                ),
                                running = true,
                                elapsedMs = call.elapsedMs,
                            )
                        },
                        onOpenDoneCall = { done ->
                            toolSheet = ToolSheetTarget(
                                callId = done.callId,
                                call = ToolCallArg(
                                    callId = done.callId,
                                    part = "",
                                    name = done.name,
                                    arguments = done.arguments,
                                    output = done.output,
                                    status = if (done.ok) "ok" else "error",
                                ),
                            )
                        },
                        finishedThinkingOpen = { index -> openGroups["live:fin:$index"] == true },
                        onToggleFinishedThinking = { index ->
                            val key = "live:fin:$index"
                            openGroups[key] = openGroups[key] != true
                        },
                        onDismissCut = { live = null },
                        selecting = selecting,
                        selected = selected,
                        onLongPressMessage = { id ->
                            selecting = true
                            selected = setOf(id)
                        },
                        onToggleMessage = { id ->
                            val next = if (id in selected) selected - id else selected + id
                            selected = next
                            if (next.isEmpty()) selecting = false
                        },
                        onCopied = { notice = "已复制这条消息" },
                        onMoreMessage = { id ->
                            // 只记 id（D155）：对象是这一拍的副本，写操作要用时现取。
                            // 这一行仍是排查版本的**第一现场**，但打的是"此刻行内认为"的值。
                            val target = allMessages.firstOrNull { it.id == id }
                            if (target != null) {
                                NLog.i(
                                    "Version",
                                    "打开更多：id=$id 行内=${target.versionCount}/${target.versionActive} " +
                                        "view=${target.versionView} edited=${target.versionEdited}",
                                )
                            }
                            moreForId = id
                        },
                        onVersionMessage = switchVersion,
                        // 重试（0.15av）：动作行里那颗「刷新」不再是灰的。
                        // 只传 id，点下去再按 id 现取——列表是快照，动作要用的是库里那一份。
                        retryEnabled = sessionId != null,
                        onRetryMessage = { id ->
                            val target = allMessages.firstOrNull { it.id == id }
                            if (target == null) {
                                notice = "这条消息已经不在列表里了：先刷新再看"
                            } else {
                                retryTurn(target)
                            }
                        },
                        // 翻译（D306）：动作行那颗图标与「更多 → 翻译这条」走同一个动作。
                        // 源按 id 现取（铁律 ①）——列表是快照，翻译要用的是库里那一份。
                        onTranslateMessage = { id ->
                            val target = allMessages.firstOrNull { it.id == id }
                            if (target == null) {
                                notice = "这条消息已经不在列表里了：先刷新再看"
                            } else {
                                translateMessage(target)
                            }
                        },
                        // 「更多 → 分享」= 选中这一条并直接打开分享面板：
                        // 分享本来就是"选几条再导"，让它从一条开始，少两步。
                        onShareMessage = { id ->
                            selecting = true
                            selected = setOf(id)
                            shareOpen = true
                        },
                        onOpenCompacted = { showCompacted = true },
                        onRemoveDivider = { id ->
                            scope.launch {
                                ChatRepository.deleteDivider(databasePath, id).fold(
                                    onSuccess = { deleted ->
                                        notice = if (deleted) {
                                            "已删掉这条分界线：线上那些重新进请求"
                                        } else {
                                            "这条线已经不在了"
                                        }
                                        reloadKey += 1
                                    },
                                    onFailure = { notice = "没删成：${it.message}" },
                                )
                            }
                        },
                        onRemoveCompacted = {
                            // 删线 = 还原：线上那些重新进请求（D324 的判据没变）。
                            val divider = snapshot?.page?.dividerId
                            if (divider == null) {
                                notice = "没有可删的那条线"
                            } else {
                                scope.launch {
                                    withStorageHandle(databasePath) { handle ->
                                        NmoiFfi.deleteDivider(handle, divider)
                                    }.fold(
                                        onSuccess = {
                                            notice = "已删除分界线：上面那些重新进请求"
                                            reloadKey += 1
                                        },
                                        onFailure = { notice = "没删成：${it.message}" },
                                    )
                                }
                            }
                        },
                    )
                    // 压缩线的详情与还原（D324）：压在列表之上，跟别的面板同一层。
                    // 放这里而不是放 MessageArea 里，是因为"删线"要写库，而那一层只负责画。
                    if (showCompacted) {
                        CompactedSheet(
                            databasePath = databasePath,
                            covered = snapshot?.page?.covered ?: 0,
                            summary = snapshot?.page?.summary,
                            dividerId = snapshot?.page?.dividerId,
                            onRestored = {
                                showCompacted = false
                                reloadKey += 1
                            },
                            onDismiss = { showCompacted = false },
                        )
                    }
                }
                if (sessionId != null && !selecting) {
                    JumpRail(
                        listState = listState,
                        starts = messageStarts.value,
                        visible = railVisible,
                        onHold = { holdRail() },
                        // 迷你地图（整条会话压成几十行）：点一行就从那一轮开始读一页。
                        onMiniMap = if (sessionId != null) {
                            { miniMapOpen = true }
                        } else {
                            null
                        },
                        onHead = {
                            val page = snapshot?.page
                            if (page != null && page.truncated) {
                                // 上面还有更早的：换成"从头一页"，一次查询就到头。
                                wantTop = true
                                anchor = PageAnchor.Head
                            }
                        },
                        onTail = {
                            anchor = PageAnchor.Tail
                        },
                        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                    )
                }
            }

            if (!selecting) {
                Composer(
                    // 待办清单那一层（D544）：只读，入口在长按发送键的菜单里。
                    onTodo = { todoSheet = true },
                    todoPending = watchPending,
                    // 托管跑着时那一行（D544）：`paused` 是"停了"，交给暂停卡说，不重复。
                    watchRunning = watch?.takeIf { !it.paused },
                    watchPending = watchPending,
                    draft = draft,
                    onDraftChange = { draft = it },
                    notice = notice,
                    canSend = !busy,
                    busy = busy,
                    stopping = stopping,
                    unsaved = sessionId == null,
                    onHint = { notice = it },
                    onModel = { modelSheet = true },
                    onThinking = { thinkingSheet = true },
                    thinkingLabel = thinkingLabel,
                    thinkingWire = effectiveThinking,
                    speedLabel = speedLabel,
                    starSpec = speedStarSpec,
                    thinkingReady = assistantReady,
                    onEditTextReady = { editTextRef.value = it },
                    onSend = sendTurn,
                    interrupts = interrupts,
                    // 正在跑（或刚点了停止、还没收尾）时不给「续话」：那一轮还没结束，
                    // 这时候点续话要么被 busy 顶回来，要么接在上一条上——两种都不是他想的。
                    onContinueStalled = if (busy || stopping) {
                        null
                    } else {
                        stalled?.let { message -> { continueTurn(message) } }
                    },
                    onQueue = { queueSheet = true },
                    queued = if (sessionId == null) 0 else SendQueue.count(sessionId),
                    onStop = {
                        val running = runningSession
                            ?: sessionId?.takeIf { GeneratingTracker.isRunning(it) }
                        if (running == null) {
                            // 界面以为在跑、原生那边其实早就没了（D249）：把状态收干净再说话。
                            clearStuckTurn()
                            notice = "这一轮已经收尾了"
                        } else {
                            scope.launch {
                                val hard = stopping
                                TurnRepository.cancel(running).fold(
                                    onSuccess = { cancelled ->
                                        if (cancelled) {
                                            // 第一次 = 停在这一次请求回来之后；再点一下 = 急停（D588）。
                                            stopping = true
                                            notice = if (hard) {
                                                "已急停：下一次读到事件就断（残文照常落库）"
                                            } else {
                                                "已请求停止：当前这一次请求回来之后就不再往下走了"
                                            }
                                        } else {
                                            // 点晚了一拍：原生那边没有在跑的这一轮。别把界面留在"生成中"。
                                            clearStuckTurn()
                                            notice = "这一轮已经收尾了"
                                        }
                                    },
                                    onFailure = { notice = "取消失败：${it.message}" },
                                )
                            }
                        }
                    },
                    onSaveAssistant = { appendOnly("assistant") },
                    onSaveUser = { appendOnly("user") },
                    watch = watch,
                    onWatch = { mode -> watchSheet = mode },
                    onWatchStop = {
                        val sid = sessionId
                        if (sid != null) {
                            scope.launch {
                                WatchRepo.stop(databasePath, sid)
                                watch = null
                                notice = "托管已停"
                            }
                        }
                    },
                    pending = pendingImages,
                    onRemovePending = { index ->
                        pendingImages = pendingImages.filterIndexed { i, _ -> i != index }
                    },
                    pendingFiles = pendingFiles,
                    recordSeconds = if (recording != null) recordSeconds else null,
                    onStopRecording = { stopRecording() },
                    onCancelRecording = { cancelRecording() },
                    suggestions = suggestions,
                    onRemoveFile = { index ->
                        pendingFiles = pendingFiles.filterIndexed { i, _ -> i != index }
                    },
                    onPickFiles = { pickFiles.launch("*/*") },
                    onPickVideo = {
                        plusMenu = false
                        pickVideo.launch("video/*")
                    },
                    onPlus = { plusMenu = true },
                    // 与「＋ → 录一段」同一条路：权限问过就直接开录。
                    onRecord = {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            android.Manifest.permission.RECORD_AUDIO,
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            startRecording()
                        } else {
                            askMic.launch(android.Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onSearch = { searchOpen = true },
                    searchLabel = searchLabel,
                    onTools = { toolsPanel = true },
                    onFiles = { filesPanel = true },
                    imageCapability = imageCapability,
                    contextImageCount = contextImages.size,
                    contextImageLimit = AppSettings.imageLimit(context),
                    onOpenContextImages = { contextImagesOpen = true },
                )

            } else {
                // 选择模式下藏起输入区，但留 10dp 底边，免得最后一条消息贴住屏幕边缘。
                Spacer(Modifier.heightIn(min = 10.dp))
            }
        }

        if (plusMenu) {
            AddSheet(
                lorebookValue = lorebookCount(bookOptions, assistant?.lorebooks.orEmpty()),
                // 「＋」里那一行叫**上下文管理**（D443）：点开是面板，不是直接压缩。
                // 有会话才出现（没有会话时它没有任何东西可管）。
                // 新会话也出数（D453）：窗口里已经有系统提示词、工具、世界书、草稿了。
                // 没算完写「计算中」，不写 0——0 会被当成"窗口是空的"。
                compressLabel = ContextMeter.label(meterKey),
                onCompress = {
                    plusMenu = false
                    compressOpen = true
                    // 面板里那几行由 `ContextMeter` 定期算（D453），这里不再现读一遍：
                    // 两处各读一次，就会出现"面板 12.4k、顶栏 11.9k"。
                    meterTick += 1
                },
                onPickFiles = {
                    plusMenu = false
                    pickFiles.launch("*/*")
                },
                onPickVideo = {
                    plusMenu = false
                    pickVideo.launch("video/*")
                },
                onPickImages = {
                    plusMenu = false
                    if (imageCapability == false) {
                        notice = ModelCapabilities.refusal(currentModel?.inputModalities.orEmpty()) +
                            "（仍会发出去；要换模型再说）"
                    }
                    pickImage.launch("image/*")
                },
                onTakePhoto = {
                    plusMenu = false
                    if (pendingImages.size >= MAX_PENDING_IMAGES) {
                        notice = "一轮最多带 $MAX_PENDING_IMAGES 张图"
                    } else {
                        // 先把文件建出来再启动相机：相机只负责往里写（见 `CameraShot`）。
                        CameraShot.newFile(context)
                            .mapCatching { file -> file to CameraShot.uriOf(context, file).getOrThrow() }
                            .onSuccess { (file, uri) ->
                                // 启动可能是同步抛的（这台机器上没有相机应用）：
                                // 抛了就把刚建的空文件删掉，别在缓存里留一串空壳。
                                runCatching { takePicture.launch(CameraShot.intentFor(uri)) }
                                    .onSuccess { shotFile = file }
                                    .onFailure {
                                        file.delete()
                                        notice = "这台机器上没有能拍照的应用"
                                    }
                            }
                            .onFailure { notice = "启动相机失败：${it.message}" }
                    }
                },
                onRecord = {
                    plusMenu = false
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.RECORD_AUDIO,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        startRecording()
                    } else {
                        askMic.launch(android.Manifest.permission.RECORD_AUDIO)
                    }
                },
                onHint = { notice = it },
                // 语音转写（D528）：录完发出去之前「先转成文字还是让模型整段听」由这一层定。
                // 放在「＋」里而不是设置深处：用户是在这里按的录音，配置就该在这一层够得着。
                asrLabel = asrLabel ?: "还没配",
                onAsr = {
                    plusMenu = false
                    asrOpen = true
                },
                onOpenLorebook = {
                    plusMenu = false
                    lorebookPick = true
                },
                onOpenSkills = {
                    plusMenu = false
                    onOpenSkills()
                },
                onOpenUnique = {
                    plusMenu = false
                    uniqueOpen = true
                },
                onDismiss = { plusMenu = false },
            )
        }

        if (compressOpen) {
            // 上下文管理（D443）：先看窗口里都是什么，再决定压不压。
            //
            // 数字**不在这里算**（D453）：面板读 `ContextMeter` 里那一份，
            // 与顶栏、与自动压缩判据是同一个数。以前面板自己跑一趟 FFI，
            // 于是"顶栏 0%、面板 12.4k"——两个数都对，也都不是当下这个。
            ContextPanelSheet(
                meterKey = meterKey,
                provider = choices.firstOrNull { it.first.id == assistant?.providerId }?.first,
                modelId = assistant?.modelId.orEmpty(),
                imageCount = contextImages.size,
                imageLimit = AppSettings.imageLimit(context),
                compacted = snapshot?.page?.compacted == true,
                covered = snapshot?.page?.covered ?: 0,
                onCompress = {
                    compressOpen = false
                    compressSheet = true
                },
                onOpenImages = {
                    compressOpen = false
                    contextImagesOpen = true
                },
                onClearContext = {
                    // 「清空上下文」（D445）：**只在最新消息之后插一条分界线**，
                    // 不调模型、不删原文。与压缩的区别只有一个——压缩会把上面那段
                    // 换成摘要，它不会。所以它快得多，也不花钱。
                    compressOpen = false
                    // 新会话（还没落库）没有可分的：那不是一个错误，只是没东西。
                    // 面板现在在新会话里也能开（D453），所以这一句必须有——
                    // 不然 `sessionId!!` 会在空会话上崩。
                    val sid = sessionId
                    if (sid == null) {
                        notice = "还没有消息，没有可分界的"
                    } else scope.launch {
                        val last = allMessages.lastOrNull()?.seq ?: 0L
                        if (last <= 0L) {
                            notice = "还没有消息，没有可分界的"
                            return@launch
                        }
                        withStorageHandle(databasePath) { handle ->
                            NmoiFfi.insertDivider(handle, sid, last)
                        }.fold(
                            onSuccess = { result ->
                                val created = result.optBoolean("created", false)
                                notice = if (created) "已在这里清空上下文" else "这里已经有一条分界线了"
                                reloadKey += 1
                            },
                            onFailure = { notice = "没插上：${it.message}" },
                        )
                    }
                },
                onRestore = {
                    val divider = snapshot?.page?.dividerId
                    if (divider == null) {
                        notice = "没有可还原的那条线"
                    } else {
                        scope.launch {
                            withStorageHandle(databasePath) { handle ->
                                NmoiFfi.deleteDivider(handle, divider)
                            }.fold(
                                onSuccess = {
                                    notice = "已还原：上面那些重新进请求"
                                    reloadKey += 1
                                },
                                onFailure = { notice = "还原失败：${it.message}" },
                            )
                        }
                    }
                },
                onDismiss = { compressOpen = false },
            )
        }

        if (uniqueOpen) {
            // 独特功能（D576）：只对这一条会话生效的那几项设置。
            //
            // 读会话那一份要开库（挂起），所以放在 LaunchedEffect 里；
            // 面板本身只在拿到值之后画，免得"跟随"那颗闪一下又变。
            LaunchedEffect(uniqueOpen, sessionId) {
                // `load` 自己就是 `String?`（读不出来当跟随），不是 `Result`。
                val sid = sessionId
                ownContextMode = sid?.let {
                    withContext(Dispatchers.IO) { ConversationContextMode.load(databasePath, it) }
                }
                ownNoteState = sid?.let {
                    withContext(Dispatchers.IO) { ConversationNoteState.load(databasePath, it) }
                }
            }
            UniqueFeaturesSheet(
                globalMode = AppSettings.contextMode(context),
                ownMode = ownContextMode,
                onMode = { picked ->
                    val sid = sessionId
                    if (sid == null) {
                        notice = "还没有会话：先发一句话再改这一项"
                    } else {
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                if (picked == null) {
                                    ConversationContextMode.clear(databasePath, sid)
                                } else {
                                    ConversationContextMode.save(databasePath, sid, picked)
                                }
                            }
                            result.fold(
                                onSuccess = {
                                    ownContextMode = picked
                                    notice = if (picked == null) {
                                        "这一条会话回到跟随全局（${modeLabel(AppSettings.contextMode(context))}）"
                                    } else {
                                        "这一条会话：${modeLabel(picked)}"
                                    }
                                },
                                onFailure = { notice = "没存上：${it.message}" },
                            )
                        }
                    }
                },
                globalNote = AppSettings.noteState(context),
                ownNote = ownNoteState,
                onNote = { picked ->
                    val sid = sessionId
                    if (sid == null) {
                        notice = "还没有会话：先发一句话再改这一项"
                    } else {
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                if (picked == null) {
                                    ConversationNoteState.clear(databasePath, sid)
                                } else {
                                    ConversationNoteState.save(databasePath, sid, picked)
                                }
                            }
                            result.fold(
                                onSuccess = {
                                    ownNoteState = picked
                                    notice = if (picked == null) {
                                        "这一条会话回到跟随全局（${NoteState.of(AppSettings.noteState(context)).label}）"
                                    } else {
                                        "这一条会话的工具描述：${NoteState.of(picked).label}"
                                    }
                                },
                                onFailure = { notice = "没存上：${it.message}" },
                            )
                        }
                    }
                },
                onFillNotes = {
                    val sid = sessionId
                    if (sid == null) {
                        notice = "还没有会话：先发一句话再补描述"
                    } else {
                        scope.launch {
                            fillingNotes = "正在补描述…"
                            val effective = effectiveNoteState(
                                ownNoteState,
                                AppSettings.noteState(context),
                            )
                            val result = withContext(Dispatchers.IO) {
                                NoteFiller.fill(context, databasePath, sid, effective)
                            }
                            fillingNotes = null
                            notice = result.fold(
                                onSuccess = { it },
                                onFailure = { "补描述失败：${it.message}" },
                            )
                        }
                    }
                },
                filling = fillingNotes,
                onDismiss = { uniqueOpen = false },
            )
        }

        if (compressSheet && sessionId != null) {
            CompressSheet(
                databasePath = databasePath,
                sessionId = sessionId,
                provider = choices.firstOrNull { it.first.id == assistant?.providerId }?.first,
                modelId = assistant?.modelId.orEmpty(),
                onDone = { reloadKey += 1 },
                onDismiss = { compressSheet = false },
            )
        }

        if (lorebookPick) {
            val active = assistant?.lorebooks.orEmpty()
            LorebookPickerSheet(
                books = bookOptions,
                active = active,
                onToggle = { bookId, on ->
                    val current = assistant ?: return@LorebookPickerSheet
                    val now = active.toMutableSet()
                    if (on) now.add(bookId) else now.remove(bookId)
                    val next = current.copy(lorebooks = now.toList())
                    scope.launch {
                        AssistantRepository.save(databasePath, next).fold(
                            onSuccess = { assistant = next },
                            onFailure = { notice = "保存世界书勾选失败：${it.message}" },
                        )
                    }
                },
                onDismiss = { lorebookPick = false },
            )
        }

        val shownTranslate = translateFor
        if (shownTranslate != null) {
            SheetFrame(title = "译文", onDismiss = { translateFor = null }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "原文：${shownTranslate.source}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) {
                        Text(
                            text = shownTranslate.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 18.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        ChipButton("复制", primary = false) {
                            putClipboard(context, "译文", shownTranslate.text)
                        }
                        Spacer(Modifier.width(8.dp))
                        ChipButton("收起", primary = true, onClick = { translateFor = null })
                    }
                }
            }
        }

        if (modelSheet) {
            ModelPickerSheet(
                databasePath = databasePath,
                title = "用哪个模型",
                choices = choices.map { (provider, model) -> ModelChoice(provider, model) },
                selected = ModelFavorites.key(assistant.providerId, assistant.modelId),
                emptyHint = "还没有可用的模型：先去 设置 → 模型与提示词 → 模型服务 里填一套端点与模型",
                onPick = { choice ->
                    modelSheet = false
                    scope.launch {
                        val next = assistant.copy(
                            providerId = choice.provider.id,
                            modelId = choice.model.id,
                        )
                        AssistantRepository.save(databasePath, next).fold(
                            onSuccess = {
                                assistant = next
                                notice = "这一轮起用 ${choice.model.displayName}"
                            },
                            onFailure = { notice = "切换失败：${it.message}" },
                        )
                    }
                },
                onNotice = { notice = it },
                onDismiss = { modelSheet = false },
                onEditModel = onEditModel?.let { edit ->
                    { choice ->
                        modelSheet = false
                        edit(choice.provider.id, choice.model.id)
                    }
                },
                onEditProvider = onEditProvider?.let { edit ->
                    { providerId ->
                        modelSheet = false
                        edit(providerId)
                    }
                },
            )
        }

        // 待办清单（D544）：只读面板。打开那一刻现读（铁律 ①），不用快照。
        if (todoSheet) {
            val sid = sessionId
            if (sid == null) {
                // 还没落库的会话没有清单：这一层不该出现（调用方已经拦了）。
                todoSheet = false
            } else {
                TodoSheet(
                    databasePath = databasePath,
                    sessionId = sid,
                    refreshKey = reloadKey,
                    onDismiss = { todoSheet = false },
                )
            }
        }

        if (queueSheet) {
            val sid = sessionId
            if (sid == null) {
                // 还没有会话就没有队列：这一层不该出现（调用方已经拦了，这里只是兜底）。
                queueSheet = false
            } else {
                SendQueueSheet(
                    sessionId = sid,
                    running = TurnRunner.isRunning(sid),
                    onSendNow = { text ->
                        // 手动发队首：只在"这个会话没在请求"时允许（用户 2026-10-31 的口径）。
                        pending = PendingSend(
                            session = sid,
                            text = text,
                            at = System.currentTimeMillis(),
                        )
                        live = LiveReply(round = 0, running = true)
                        settling = false
                        busy = true
                        TurnRunner.start(context, databasePath, sid, text)
                        queueSheet = false
                    },
                    onClose = { queueSheet = false },
                )
            }
        }

        // 工具块点开的那一条（D243 / D261）：**一次调用一个弹窗**。
        // 以前点开哪一行都弹同一个块、把这一轮的全部调用铺在一起，用户分不清自己点的是哪一条。
        // 弹窗里的那一次调用**每一拍现查**（D264）：跑着的看实时输出，跑完了看结果，
        // 整轮收尾之后看库里那一份。点开那一刻抓的那份只当兜底——
        // 拿快照画，用户看到的就是"工具跑完了，小窗口还写着正在运行"。
        commandAsk?.let { ask ->
            val sid = sessionId
            CommandAskSheet(
                ask = ask,
                onAnswer = { verdict ->
                    commandAsk = null
                    if (sid != null) {
                        scope.launch {
                            val result = NmoiFfi.toolAnswer(sid, ask.callId, verdict)
                            if (result.isSuccess && result.getOrNull()?.optBoolean("answered") == false) {
                                notice = "那条询问已经结束了"
                            }
                        }
                    }
                },
                onDismiss = { commandAsk = null },
            )
        }

        toolSheet?.let { opened ->
            val target = resolveToolSheet(opened, live?.calls, live?.done, allMessages)
            ToolDetailSheet(
                target = target,
                onCancel = { cancelCall(target.callId) },
                onDismiss = { toolSheet = null },
                onOpenArchive = { path ->
                    toolSheet = null
                    archivePreview = path
                },
            )
        }

        // 变更（D381 / D383）：点 `+N` 开整页，点一个芯片开详情。
        // 两个面板互斥：开详情时先把整页关掉，免得两层遮罩叠在一起（那样颜色就不对了）。
        changeListOpen?.let { rows ->
            ChangeListSheet(
                changes = rows,
                onDismiss = { changeListOpen = null },
                onOpenFile = { row ->
                    changeListOpen = null
                    val action = ChangeList.onTap(
                        row.copy(exists = java.io.File(row.path).exists()),
                    )
                    when (action) {
                        is ChangeList.TapAction.Missing -> missingHint = "文件已不存在"
                        is ChangeList.TapAction.Open -> changeSheet = action.row
                    }
                },
            )
        }
        changeSheet?.let { row ->
            ChangeFileSheet(row = row, onDismiss = { changeSheet = null })
        }

        // 多媒体上下文（D248 / D526）：这一轮会发出去的图 / 视频 / 音频，能看、能移出、能清空。
        if (contextImagesOpen) {
            ContextImagesSheet(
                images = contextImages,
                onRemove = { id ->
                    val sid = sessionId
                    if (sid != null) {
                        scope.launch {
                            val result = NmoiFfi.removeContextImage(sid, id)
                            result.getOrNull()?.let { contextImages = parseContextImages(it) }
                            notice = if (result.isSuccess) "已移出上下文（图还在消息里）" else "移出失败"
                        }
                    }
                },
                onClear = {
                    val sid = sessionId
                    if (sid != null) {
                        scope.launch {
                            val result = NmoiFfi.clearContextImages(sid)
                            result.getOrNull()?.let { contextImages = parseContextImages(it) }
                            notice = if (result.isSuccess) "已清空这一轮的其他模态" else "清空失败"
                        }
                    }
                },
                onDismiss = { contextImagesOpen = false },
            )
        }

        if (thinkingSheet) {
            ThinkingSpeedSheet(
                levels = thinkingLevels,
                // 选中态读**模型那一格**（D435）：换模型之后要显示那个模型自己的档。
                selected = ModelPrefs.resolveThinking(
                    context,
                    assistant.providerId,
                    assistant.modelId,
                    assistant.thinking,
                ),
                speedLevels = speedChoices,
                speedSelected = assistant.speed,
                onThinking = { wire ->
                    // 思考强度**跟着模型走**（D435）：写的是这个模型那一格，不是助手那一行。
                    // 助手行上那份仍然一起写（老数据要能读回来），但它只是兜底。
                    val providerId = assistant.providerId
                    val modelId = assistant.modelId
                    ModelPrefs.setThinking(context, providerId, modelId, wire)
                    scope.launch {
                        val next = assistant.copy(thinking = wire)
                        AssistantRepository.save(databasePath, next).fold(
                            onSuccess = {
                                assistant = next
                                val label = thinkingLevels.firstOrNull { it.first == wire }?.second
                                    ?: wire
                                notice = "思考强度：$label（下一轮开始生效）"
                            },
                            onFailure = { notice = "保存失败：${it.message}" },
                        )
                    }
                },
                onSpeed = { wire ->
                    scope.launch {
                        val next = assistant.copy(speed = wire)
                        AssistantRepository.save(databasePath, next).fold(
                            onSuccess = {
                                assistant = next
                                val tier = SpeedLevels.parse(wire)
                                notice = if (tier == null) {
                                    "速度：跟随默认（下一轮开始生效）"
                                } else {
                                    "速度：${SpeedLevels.label(tier)}（下一轮开始生效）"
                                }
                            },
                            onFailure = { notice = "保存失败：${it.message}" },
                        )
                    }
                },
                onDismiss = { thinkingSheet = false },
            )
        }

        if (miniMapOpen && sessionId != null) {
            MiniMapSheet(
                sessionId = sessionId,
                onJump = { seq ->
                    miniMapOpen = false
                    // 从那一轮开始读一页（`After` 给的是"这一条之前那个 seq"，
                    // 所以传 `seq - 1` 才是"从这一条开始"）。`seq` 从 1 起，减不到 0 以下。
                    anchor = PageAnchor.After((seq - 1).coerceAtLeast(0))
                    wantTop = true
                },
                onDismiss = { miniMapOpen = false },
            )
        }

        if (annotationsSheet) {
            // 这一条会话的作者注释（D554）。助手那份从 `assistant` 现读——
            // 用户可能刚在助手页改过，这里再拿一份缓存的会显示旧内容。
            ConversationAnnotationsSheet(
                sessionId = sessionId,
                databasePath = databasePath,
                assistantAnnotations = assistant.annotations,
                onDismiss = { annotationsSheet = false },
                onNotice = { notice = it },
            )
        }

        if (toolsPanel) {
            ToolSheet(
                sessionId = sessionId,
                assistantWorkspaceId = assistant?.workspaceId,
                draft = draftWorkspace,
                onDraft = onDraftWorkspace,
                onDismiss = { toolsPanel = false },
                onNotice = { notice = it },
                onOpenFiles = { id -> onOpenFiles(id) },
                onOpenTerminal = { id -> onOpenTerminal(id) },
                onOpenEnvir = { onOpenEnvir() },
                onOpenWorkspacePage = { id -> onOpenWorkspacePage(id) },
                onOpenMcp = { onOpenMcp() },
                onOpenMcpEdit = { id -> onOpenMcpEdit(id) },
            )
        }

        // 「对话文件」三页签（D393）。预览页压在它上面：先关面板再开预览，
        // 两层遮罩叠在一起颜色就不对了（D390 同一条理由）。
        if (filesPanel) {
            com.nmoi.agent.ui.Files.DialogFilesSheet(
                sessionId = sessionId,
                workspaceRoot = com.nmoi.agent.ui.WorkspaceRepository
                    .resolve(context, draftWorkspace ?: assistant?.workspaceId).dir,
                onDismiss = { filesPanel = false },
                onOpenFile = { root, row ->
                    filesPanel = false
                    filesPreview = root to row
                },
            )
        }

        filesPreview?.let { (root, row) ->
            com.nmoi.agent.ui.Files.FilePreviewScreen(
                root = root,
                row = row,
                onBack = { filesPreview = null },
            )
        }

        // 归档原文（D398）：同一套文件预览页，根是这个会话的 `archive/`。
        archivePreview?.let { path ->
            val sid = sessionId
            if (sid == null) {
                archivePreview = null
            } else {
                com.nmoi.agent.ui.Files.FilePreviewScreen(
                    root = com.nmoi.agent.ui.ToolingRepository.sessionArchiveRoot(context, sid),
                    row = com.nmoi.agent.ui.Files.FileRow(
                        name = path.substringAfterLast('/'),
                        path = path.removePrefix("/archive/"),
                        isDir = false,
                        sizeBytes = 0L,
                        modifiedMs = 0L,
                    ),
                    onBack = { archivePreview = null },
                )
            }
        }

        if (asrOpen) {
            AsrPanel(
                onDismiss = { asrOpen = false },
                onChanged = { asrLabel = asrSummary(context) },
            )
        }

        // 开托管那个小面板（D541）。
        watchSheet?.let { mode ->
            WatchSheet(
                mode = mode,
                onStart = { goal, budget ->
                    val sid = sessionId
                    if (sid != null) {
                        scope.launch {
                            WatchRepo.start(
                                databasePath = databasePath,
                                sessionId = sid,
                                mode = mode,
                                goal = goal,
                                tokenBudget = if (mode == Watch.Mode.Forever) budget else 0,
                            )
                            watch = WatchRepo.load(databasePath, sid)
                            notice = if (mode == Watch.Mode.Task) {
                                "任务托管已开：还有 To-Do 没做完时会自动继续"
                            } else {
                                "无限托管已开：上限 $budget token"
                            }
                        }
                    }
                    watchSheet = null
                },
                onDismiss = { watchSheet = null },
            )
        }

        if (searchOpen) {
            SearchPanel(
                // 这个模型能不能自己调工具：`null`（不知道）按"能"处理，与 core 同一套判据。
                toolsCapable = currentModel?.tools != false,
                onDismiss = { searchOpen = false },
                onChanged = { searchLabel = searchSummary(context) },
            )
        }

        if (selectionMoreOpen) {
            // 选择模式的「带走这一族」（D552）。三项的对象都是"勾中的那几条消息"，
            // 所以放在一个面板里；顶栏只留一颗「更多」，否则四颗图标并排谁也看不清。
            MenuSheet(
                title = "已选 ${selectedMessages.size} 条",
                items = listOf(
                    SheetItem(
                        label = "复制",
                        icon = ActionIcons.Copy,
                        onClick = {
                            selectionMoreOpen = false
                            copySelected()
                        },
                    ),
                    SheetItem(
                        label = "复制到新会话",
                        icon = ActionIcons.CopyPlus,
                        onClick = {
                            selectionMoreOpen = false
                            copySelectedToNewChat()
                        },
                    ),
                    SheetItem(
                        label = "分享",
                        icon = ActionIcons.Share2,
                        onClick = {
                            selectionMoreOpen = false
                            shareOpen = true
                        },
                    ),
                ),
                onHint = { notice = it },
                onDismiss = { selectionMoreOpen = false },
            )
        }

        if (shareOpen) {
            ShareOptionsSheet(
                count = selectedMessages.size,
                includeThinkingTools = includeThinkingTools,
                includeDetails = includeDetails,
                onToggleThinkingTools = { includeThinkingTools = !includeThinkingTools },
                onToggleDetails = { includeDetails = !includeDetails },
                onMarkdown = shareAsMarkdown,
                onImage = shareAsImage,
                onDismiss = { shareOpen = false },
            )
        }

        val pendingDelete = confirmDelete
        if (pendingDelete != null) {
            ConfirmDeleteDialog(
                preview = pendingDelete.content,
                versionCount = pendingDelete.versionCount,
                onCancel = { confirmDelete = null },
                onConfirm = {
                    confirmDelete = null
                    deleteMessage(pendingDelete)
                },
            )
        }

        // 多选删除（D546）：一次说清"几条、会连带没掉什么"。
        // 不用 `ConfirmDeleteDialog`（那是给单条写的，要预览正文）；这里给的是清单。
        val pendingMany = confirmDeleteMany
        if (pendingMany.isNotEmpty()) {
            val toolRounds = pendingMany.sumOf { maxOf(0, it.toolCalls) }
            ConfirmDialog(
                title = "删掉选中的 ${pendingMany.size} 条消息？",
                detail = buildString {
                    append("它们的正文与全部版本会一起没掉，收不回来。")
                    if (toolRounds > 0) {
                        append("其中 $toolRounds 条带着工具往返，那几轮会整单元一起删。")
                    }
                },
                confirmLabel = "删掉这 ${pendingMany.size} 条",
                onCancel = { confirmDeleteMany = emptyList() },
                onConfirm = {
                    confirmDeleteMany = emptyList()
                    deleteSelected()
                },
            )
        }

        // 失败三选一（D228）的两个"留残文"分支：先存成新版本，再按选择决定上一版去留。
        // 存的是**内存里这一轮收到的正文**——它还没落过库，所以这是唯一的一份，不是快照。
        val keepPartial: (RegenFailure, Boolean) -> Unit = { failure, dropPrevious ->
            regenFailure = null
            scope.launch {
                var saved = ChatRepository.saveVersion(databasePath, failure.messageId, failure.text)
                if (saved.isFailure) {
                    // 重试/停止之后消息 id 可能已经重排（`replace_turn` 按新轮次重编号），
                    // 旧 id 指向的那条不在了（D588）。退回"这一轮最后一条助手消息"再存一次。
                    val fallback = ChatRepository.load(databasePath, failure.sessionId).page
                        ?.units?.flatMap { it.messages }
                        ?.lastOrNull { !it.isUser && !it.isThinking && !it.isToolCall && !it.isToolResult }
                        ?.id
                    if (fallback != null && fallback != failure.messageId) {
                        saved = ChatRepository.saveVersion(databasePath, fallback, failure.text)
                    }
                }
                if (saved.isFailure) {
                    notice = "存这一版失败：${saved.exceptionOrNull()?.message}"
                } else {
                    reloadKey += 1
                    if (!dropPrevious) {
                        notice = "两版都留着（这一版是这次收到的 ${failure.text.length} 字，切回去能看上一版）"
                    } else {
                        // 「保留这一版」= 只留这一版：上一版删掉。版号现读——存完之后
                        // 新的那一版才是 `active`，上一版就是它前面那个。
                        val info = ChatRepository.versions(databasePath, failure.messageId).getOrNull()
                        val previous = ((info?.active ?: 2) - 1).toLong()
                        val dropped = if (previous >= 1L) {
                            ChatRepository.deleteVersion(databasePath, failure.messageId, previous)
                        } else {
                            Result.success(0)
                        }
                        reloadKey += 1
                        notice = if (dropped.isSuccess) {
                            "只留这一版（上一版已删）"
                        } else {
                            "这一版存下了，但上一版没删掉：${dropped.exceptionOrNull()?.message}"
                        }
                    }
                }
            }
        }
        val pendingFailure = regenFailure
        if (pendingFailure != null) {
            RegenFailureDialog(
                failure = pendingFailure,
                onKeepPrevious = {
                    regenFailure = null
                    notice = "已保留上一版：这次收到的内容没有存进库里"
                },
                onKeepThis = { keepPartial(pendingFailure, true) },
                onKeepBoth = { keepPartial(pendingFailure, false) },
            )
        }

        val pendingTruncate = truncateAsk
        if (pendingTruncate != null) {
            ConfirmDialog(
                title = "重试这一条会删掉后面的对话？",
                detail = "这条之后还有 ${pendingTruncate.later} 条消息：整轮替换会把它们删掉，" +
                    "重跑出来的回答落在这里。只想换这一条的话，去设置 → 应用设置 → 生成，" +
                    "把「重试旧消息」改成「只换这一条」。",
                confirmLabel = "删掉并重试",
                onCancel = { truncateAsk = null },
                onConfirm = {
                    truncateAsk = null
                    runRegen(
                        pendingTruncate.sessionId,
                        pendingTruncate.upTo,
                        pendingTruncate.target,
                        false,
                        null,
                    )
                },
            )
        }

        // 停止之后那一问（D273）：两版都在库里，留哪一版由用户定。
        // 只在"允许生成新版本"关着的时候弹——开着的话两版本来就都留着，没什么可问的。
        val pendingStop = stopPrompt
        if (pendingStop != null) {
            StopPromptDialog(
                stopped = pendingStop,
                onKeepPrevious = {
                    stopPrompt = null
                    scope.launch {
                        val info = ChatRepository.versions(databasePath, pendingStop.messageId).getOrNull()
                        val active = (info?.active ?: 1).toLong()
                        val dropped = if (active >= 2L) {
                            ChatRepository.deleteVersion(databasePath, pendingStop.messageId, active)
                        } else {
                            Result.success(0)
                        }
                        reloadKey += 1
                        notice = if (dropped.isSuccess) {
                            "已回到上一版：这一版删掉了"
                        } else {
                            "上一版没切回去：${dropped.exceptionOrNull()?.message}"
                        }
                    }
                },
                onKeepThis = {
                    stopPrompt = null
                    scope.launch {
                        val info = ChatRepository.versions(databasePath, pendingStop.messageId).getOrNull()
                        val previous = ((info?.active ?: 1) - 1).toLong()
                        val dropped = if (previous >= 1L) {
                            ChatRepository.deleteVersion(databasePath, pendingStop.messageId, previous)
                        } else {
                            Result.success(0)
                        }
                        reloadKey += 1
                        notice = if (dropped.isSuccess) {
                            "只留这一版（上一版已删）"
                        } else {
                            "这一版留着，但上一版没删掉：${dropped.exceptionOrNull()?.message}"
                        }
                    }
                },
                onKeepBoth = {
                    stopPrompt = null
                    notice = "两版都留着：这一版是停止时那一段，切得回上一版"
                },
            )
        }

        // 现取（D155）：编辑的是"这一条现在的内容"，不是点开那一刻的副本。
        val editingMessage = editingId?.let { id -> allMessages.firstOrNull { it.id == id } }
        if (editingMessage != null) {
            EditVersionDialog(
                initial = editingInitial,
                onCancel = { editingId = null },
                onSave = { text ->
                    editingId = null
                    saveEdit(editingMessage, editingVersion.coerceAtLeast(1L), text, editingInitial)
                },
            )
        }

        // 现取（D155）：面板显示的、动作改的，都是"现在这一条"。
        val sheetMessage = moreForId?.let { id -> allMessages.firstOrNull { it.id == id } }
        // 那一条已经不在了（删掉 / 换了会话）：把面板收掉。
        // 不收的话浮层状态还挂着，按返回会先"退"这个看不见的层，用户以为返回没反应。
        LaunchedEffect(moreForId, allMessages) {
            if (moreForId != null && allMessages.isNotEmpty() &&
                allMessages.none { it.id == moreForId }
            ) {
                moreForId = null
            }
        }
        LaunchedEffect(editingId, allMessages) {
            if (editingId != null && allMessages.isNotEmpty() &&
                allMessages.none { it.id == editingId }
            ) {
                editingId = null
            }
        }
        if (sheetMessage != null) {
            // 面板显示/动作统一用 `moreVersion`（开面板时现读的库）；还没读到时先用行内那份顶一下。
            val sheetCount = moreVersion?.count ?: sheetMessage.versionCount
            val sheetActive = (moreVersion?.active ?: sheetMessage.versionActive).coerceAtLeast(1)
            // 第一现场：**同一刻**两个来源（行内快照 / 现读库）。不相等说明行内那条旧了。
            val nowCount = moreVersion?.count ?: -1
            val nowActive = moreVersion?.active ?: -1
            val nowView = moreVersion?.view ?: "none"
            LaunchedEffect(moreVersion, sheetMessage.versionCount) {
                NLog.i(
                    "Version",
                    "面板 id=${sheetMessage.id} 行内=${sheetMessage.versionCount}/${sheetMessage.versionActive} " +
                        "view=${sheetMessage.versionView} | 现读=$nowCount/$nowActive view=$nowView",
                )
            }
            val shown = sheetMessage.copy(
                versionCount = sheetCount,
                versionActive = sheetActive,
                versionView = moreVersion?.view ?: sheetMessage.versionView,
                versionEdited = moreVersion?.edited ?: sheetMessage.versionEdited,
            )
            MenuSheet(
                title = if (shown.isUser) "这条用户消息" else "这条助手消息",
                items = messageSheetItems(
                    message = shown,
                    // 重试（0.15h）：会话都没落库时不给这一项——没有可重发的东西，
                    // 摆一个点了只能说"不行"的行，比不摆更吵（「空位可以、假开关不行」）。
                    retryItem = if (sessionId == null || !shown.canRetry) {
                        null
                    } else {
                        SheetItem(
                            label = if (shown.isUser) "重试这条之后" else "重试这一轮",
                            icon = ActionIcons.RotateCcw,
                            onClick = { retryTurn(shown) },
                        )
                    },
                    // 续话（D193）：只挂在**列表里最后一条**可重试的消息上。
                    // 挂在中间那条上，模型会把后面已经说过的话再写一遍。
                    continueItem = if (
                        sessionId == null || !shown.canRetry ||
                        allMessages.lastOrNull { it.canRetry }?.id != shown.id
                    ) {
                        null
                    } else {
                        SheetItem(
                            label = "续话",
                            icon = ActionIcons.ArrowRight,
                            onClick = { continueTurn(shown) },
                        )
                    },
                    onShare = {
                        selecting = true
                        selected = setOf(sheetMessage.id)
                        shareOpen = true
                    },
                    onSelectOnly = {
                        selecting = true
                        selected = setOf(sheetMessage.id)
                    },
                    onEdit = {
                        // 版号与预填都取**面板确认过的那个**，不是列表里的：
                        // 这就是"编辑 2/2 却改到 1/2"和"看着改后、编辑框里是原文"的病根。
                        editingVersion = sheetActive.toLong()
                        editingInitial = moreVersion?.shown?.takeIf { it.isNotEmpty() }
                            ?: sheetMessage.content
                        editingId = sheetMessage.id
                    },
                    onOpenEditor = {
                        moreForId = null
                        // 整页编辑器要的是**消息 id**（它进页再现读库，铁律①）。
                        // 没传回调说明这一屏不是从 MainActivity 挂上来的（预览/测试），
                        // 那时候要说清"差什么"，不能点了没反应。
                        val open = onEditMessage
                        if (open != null) {
                            open(sheetMessage.id)
                        } else {
                            notice = "编辑页还没接上：这一屏没有传 onEditMessage"
                        }
                    },
                    // `versionActive` 兜底成 1：万一它是 0（老库/字段没读到），
                    // 传 0 会被 storage 当成"删除所有版本"，那不是用户点"删除此版本"的意思。
                    onDeleteThis = {
                        deleteVersion(sheetMessage.id, sheetActive.toLong())
                    },
                    onDeleteAll = { confirmDelete = sheetMessage },
                    onTranslate = { translateMessage(sheetMessage) },
                    // 从这条消息分叉（D512）：复制"这条（含）之前"的单元到一条新会话，
                    // 然后**压一层新页面**过去——返回一次回到原来那条，方便对照两个走向。
                    branchItem = if (sessionId == null) {
                        null
                    } else {
                        SheetItem(
                            label = "创建分支",
                            icon = ActionIcons.GitBranch,
                            onClick = {
                                moreForId = null
                                scope.launch {
                                    ConversationRepository.branch(
                                        databasePath = databasePath,
                                        sessionId = sessionId,
                                        messageId = sheetMessage.id,
                                    ).fold(
                                        onSuccess = { branch ->
                                            notice = "已分叉：带过来 ${branch.copied} 轮"
                                            onOpenBranch(branch.sessionId, branch.title)
                                        },
                                        onFailure = { notice = "没建成分支：${it.message}" },
                                    )
                                }
                            },
                        )
                    },
                    // 「插入上下文分界线」（D445）：在这条消息之后画一条线，
                    // 线上的不再进请求。不调模型、不删原文，所以它比压缩快得多也不花钱。
                    insertDividerItem = if (sessionId == null) {
                        null
                    } else {
                        SheetItem(
                            label = "插入上下文分界线",
                            icon = ActionIcons.Minus,
                            onClick = {
                                moreForId = null
                                scope.launch {
                                    withStorageHandle(databasePath) { handle ->
                                        NmoiFfi.insertDivider(handle, sessionId, sheetMessage.seq)
                                    }.fold(
                                        onSuccess = { result ->
                                            notice = if (result.optBoolean("created", false)) {
                                                "已在这里插入分界线"
                                            } else {
                                                "这里已经有一条分界线了"
                                            }
                                            reloadKey += 1
                                        },
                                        onFailure = { notice = "没插上：${it.message}" },
                                    )
                                }
                            },
                        )
                    },
                ),
                onHint = { notice = it },
                onDismiss = { moreForId = null },
                compact = true,
            )
        }
    }
}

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
private fun ShareOptionsSheet(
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
private fun SheetToggle(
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
private fun SelectionTopBar(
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
private fun ChatTopBar(title: String, onOpenDrawer: () -> Unit, onNewChat: () -> Unit) {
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
private fun BlankConversationHint() {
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

/**
 * 甩动的**加速度**（起始速度的倍数，D360）。
 *
 * 用户 2026-11-21：「滑动加速度好像还是不够快啊，可以弄个4倍加速度看看」，试过 4 倍之后
 * 同一天改成「加速度有点快，调到50%看看」——所以现在是 2 倍（平台默认是 1 倍）。
 * 系统那套衰减不变，只在入口把起始速度乘上去——衰减曲线自己画会跟应用里其它列表
 * 手感不一致（D356 的结论），乘倍数不会。
 */
private const val FLING_GAIN = 2f

/**
 * 乘完之后的上限，按**屏高**算（屏/秒）。
 *
 * 用户 2026-11-20：「对滑动速度做个限制就行」，随后 2026-11-21：「滑动限制太严格了」。
 * 写死 px/s 的问题就在这儿：同一个数在不同分辨率上手感差一倍。改成屏高倍数之后，
 * 一台 2400 px 的机器上是 19200 px/s。上一版是 5 屏/秒，那一档把 4 倍加速度全吃掉了
 * （普通一甩就已经撞上限），所以跟着抬到 8。
 * 每次甩动写一行 `Perf 甩 v / ×4 / cap / 用`，下一轮按真机那四个数再调。
 */
private const val MAX_FLING_SCREENS_PER_SECOND = 8f

/** 这一页是从哪一头读的（D365）。 */
private sealed interface PageAnchor {
    /** 最新一页（首屏默认）。 */
    data object Tail : PageAnchor

    /** 从头一页：位置键的"真正最上方"。 */
    data object Head : PageAnchor

    /** 从某个 seq 之后的一页（迷你地图点某一条时用）。 */
    data class After(val seq: Long) : PageAnchor
}

/** 位置键自己弹出时停多久（D362）。 */
private const val RAIL_HOLD_MS = 1_000L

/** 按了键之后停多久（D363）：连点的时候它得一直在。 */
private const val RAIL_KEY_HOLD_MS = 1_500L

/** 到底用的那个"很大"的偏移：`animateScrollToItem(last, 到这里)` 会被夹在滚动范围上 = 滚到底。 */
private const val RAIL_BOTTOM_OFFSET_PX = 100_000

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
private fun JumpRail(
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
private fun RailKey(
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
 * 消息区。
 *
 * 状态必须说清是哪一种，不能都是"一片空"：
 * ① 还没读出来（`snapshot == null` 且已落库）；② 读不出来（`page == null`，附原因）；
 * ③ 读到了但一条没有；④ 有内容。
 */
@Composable
private fun MessageArea(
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
    /** 这一轮正在长的回复（0.15ah）。`null` = 没有在跑，也没留残文。 */
    live: LiveReply?,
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

    val page = snapshot.page
    if ((page == null || page.isEmpty) && pending == null && live == null) {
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
    val liveState = remember { mutableStateOf<LiveReply?>(null) }
    SideEffect { liveState.value = live }
    val hasLive = live != null
    val liveItem = if (hasLive) 1 else 0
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
        val target = headerCount + rows.size + trailItem + if (pending != null) 1 else 0 + liveItem
        // 到底用大偏移：`scrollToItem(last, 0)` 是**这一条的开头**，长消息（比一屏高）会被拉回顶部。
        if (target - 1 >= 0) listState.scrollToItem(target - 1, RAIL_BOTTOM_OFFSET_PX)
    }

    // 边写边跟（0.15ah）：只在**已经在底部**时跟。用户往上翻看旧消息时不抢他的位置——
    // 判断用的是这一帧的 `canScrollForward`：能往前滚就说明底下还有东西没看到。
    LaunchedEffect(live?.text?.length ?: 0, live?.reasoning?.length ?: 0) {
        if (live == null) return@LaunchedEffect
        if (listState.canScrollForward) return@LaunchedEffect
        val target = headerCount + rows.size + trailItem + if (pending != null) 1 else 0 + liveItem
        if (target - 1 >= 0) listState.scrollToItem(target - 1, RAIL_BOTTOM_OFFSET_PX)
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
            val streamingHere = inPlaceRegen && hasLive &&
                (row as? ChatRow.Single)?.unit?.messages?.any { it.id == regenTarget } == true
            if (streamingHere) {
                val current = liveState.value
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
                onOpenChange = onOpenChange,
                onOpenAllChanges = onOpenAllChanges,
                dividerAbove = dividerAbove,
                onRemoveDivider = onRemoveDivider,
            )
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
                val current = liveState.value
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
private class CappedFlingBehavior(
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
 * 这一轮正在长出来的回复（0.15ah）。
 *
 * 三件事必须**同时**成立，否则真机上看着就像坏了：
 *
 * 1. 形状与落库那条一致（抬头、思考卡、正文的字体与边距）——收尾换成库里那份时不跳；
 * 2. 思考块只显示字数、默认收起——几百字的思考铺开会把正文挤到屏幕外；
 * 3. 断在中途要**留着**并说清楚（它没落库），点一下才收掉。
 */
@Composable
private fun LiveReplyRow(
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
    val transition = rememberInfiniteTransition(label = "live")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900), RepeatMode.Reverse),
        label = "live-alpha",
    )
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
            MarkdownBody(
                text = reply.text,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
        val note = when {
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
        Text(
            text = note,
            style = MaterialTheme.typography.labelSmall,
            color = if (reply.cut) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha)
            },
            modifier = Modifier
                .padding(top = 6.dp)
                .then(if (reply.cut) Modifier.clickable(onClick = onDismissCut) else Modifier),
        )
    }
}


/**
 * 抬头该用哪个时间：优先这一段里**正文**那条的时间（用户看到的就是它），
 * 纯工具单元没有正文，退回单元自己的时间。思考块的时间更早，不拿它当抬头。
 */
private fun ChatUnit.headerAt(): Long =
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
private fun ProcessGroupRow(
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
                    ProcessNode(index = index, last = index == visible.lastIndex) {
                        when (item.kind) {
                            ProcessItem.Kind.Thinking -> item.thinking?.let { thinking ->
                                // 思考**在聊天页里**展开（用户 2026-11-04 定的）：一行标题 + 一个竖标，
                                // 点开就地长出来，不弹窗——它属于这条回答的一部分。
                                ThinkingProcessRow(
                                    message = thinking,
                                    expanded = thinkingOpen(item.id),
                                    onToggle = { onToggleThinking(item.id) },
                                )
                            }
                            ProcessItem.Kind.Tool -> ToolProcessRow(
                                unit = item.unit,
                                onOpen = { call -> onOpenTool(item.unit, call) },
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
private fun ToolCard(unit: ChatUnit, onOpen: (ToolCallArg) -> Unit) {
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
            ProcessNode(index = 0, last = true) {
                ToolProcessRow(unit = unit, onOpen = onOpen)
            }
        }
    }
}

/** 一个原子单元：`turn`（一条文本）或 `tool_pair`（assistant(tool_calls) + 全部 tool_result）。 *//** 一个原子单元：`turn`（一条文本）或 `tool_pair`（assistant(tool_calls) + 全部 tool_result）。 */
@Composable
private fun UnitBlock(
    unit: ChatUnit,
    /** 这一段是不是"这一轮助手的头一块"。连续的工具卡/正文只画一次抬头。 */
    showHeader: Boolean,
    /** 思考已经并进上面那个大块了：这里别再画一遍（见 `ProcessRows.buildRows`）。 */
    hideReasoning: Boolean = false,
    /** 这一行画单元的哪一半（D258 折行之后，工具那一轮里也有正文与思考）。 */
    slice: UnitSlice = UnitSlice.Whole,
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

/**
 * 刚发出去、还没从库里读回来的那一句。
 *
 * 它**不是**一条"看不见的存了的数据"（铁律 ② 管的是库里）：这一条只活在内存里，
 * 屏幕上看得见，`turn_run` 收尾后就用库里那份替换掉它。
 */
private data class PendingSend(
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
private const val MAX_PENDING_IMAGES = 4
private const val ASSISTANT_NAME = "助手"

/**
 * 时间戳。
 *
 * 两个坑都在这一行里：
 * - **库里存的是毫秒**（`SystemTime::as_millis`，见 `crates/storage`）。上一版按秒解，
 *   界面上出现 `+58782-03-11`——年份 5 万多，是"毫秒当秒用"的典型症状。
 * - **12/24 小时制要跟系统走**：用户在系统设置里选的，不该被我们写死成 24 小时。
 */
private var cachedStampPattern: String? = null
private var cachedStampFormat: DateTimeFormatter? = null

private fun stampFormatFor(context: Context): DateTimeFormatter {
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

private fun putClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** 用户那一条：右对齐的头像/名字/时间 + 气泡 + 动作行。 */
/**
 * 待发图片那排缩略图（D208）。
 *
 * 为什么画在输入框**上面**：那是"还没发出去"的东西，跟草稿同一个位置；
 * 塞进输入框里会被原生 `EditText` 盖住，画在下面又会被当成"已经发过"。
 */
/**
 * 待发的文件（D304）：一行小条，名字 + 大小 + 移除。
 *
 * 不画缩略图：文件里没有能画的东西。但"这一轮带了什么"必须看得见——它会被拼进正文，
 * 看不见就成了藏在别处的元数据。
 */
@Composable
private fun PendingFileStrip(files: List<PendingFile>, onRemove: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        files.forEachIndexed { index, file ->
            Row(
                modifier = Modifier
                    .widthIn(max = 240.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
                    .padding(start = 10.dp, end = 0.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = ActionIcons.Paperclip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = file.sizeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconActionButton(
                    image = ActionIcons.Close,
                    description = "移除这个文件",
                    onClick = { onRemove(index) },
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun PendingImageStrip(images: List<PendingImage>, onRemove: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        images.forEachIndexed { index, image ->
            Box {
                val bitmap = remember(image) { image.bitmap() }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "待发图片 $index",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                RoundedCornerShape(10.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("读不出", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 6.dp, y = (-6).dp)
                        .size(20.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .clickable { onRemove(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ActionIcons.Close,
                        contentDescription = "移除这张图",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}

/**
 * 消息气泡里的图片（D208）。
 *
 * 字节按 id 现取：一条消息可能带几张图，而首屏只画看得见的那几条。
 * 读不出来的**要说出来**——画一个空白框，用户会以为图被吞了。
 */
/**
 * 一张附件图在气泡里占多大：**等比塞进 240×200 的框**。
 *
 * 只给宽度上限是不够的——竖屏截图会按原始比例把高度顶到整屏（用户 2026-11-04 报的）。
 * 这里直接算出宽高，`ContentScale.Fit` 就不会再留黑边。
 */
private fun imageBox(bitmap: android.graphics.Bitmap): Pair<Dp, Dp> {
    val maxW = 240f
    val maxH = 200f
    if (bitmap.width <= 0 || bitmap.height <= 0) return maxW.dp to maxH.dp
    val ratio = bitmap.width.toFloat() / bitmap.height.toFloat()
    return if (ratio >= maxW / maxH) {
        maxW.dp to (maxW / ratio).dp
    } else {
        (maxH * ratio).dp to maxH.dp
    }
}

@Composable
private fun MessageFiles(files: List<ChatFile>) {
    if (files.isEmpty()) return
    Column(
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (file in files) {
            Row(
                modifier = Modifier
                    .widthIn(max = 240.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(10.dp),
                    )
                    .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = ActionIcons.Paperclip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = fileSizeLabel(file.size) +
                            if (file.mime.isBlank()) "" else " · ${file.mime}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun fileSizeLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${(bytes / 1024.0 / 1024.0 * 10).toInt() / 10.0} MB"
}

@Composable
private fun MessageImages(images: List<ChatImage>) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    val databasePath = remember(context) { ProviderRepository.databasePath(context) }
    // 照常读（D356）：用户明确不要"滑动期间先不出图"。扛帧率靠的是别的东西——
    // 一条消息**一次开库**读完整组图、按显示尺寸 720 px 取样解码、缓存 48 张。
    // 真正被 LazyColumn 挡住的只是"没进视野的那几条"，不是"正在滑的那几条"。
    val cached = remember(images) {
        images.map { image -> image to AttachmentStore.cached(image.id) }
    }
    val loaded by produceState(
        initialValue = cached.takeIf { rows -> rows.any { it.second != null } },
        images,
    ) {
        value = withContext(Dispatchers.IO) {
            val bitmaps = AttachmentStore.bitmaps(databasePath, images.map { it.id })
            images.map { image -> image to bitmaps[image.id] }
        }
    }
    val rows = loaded
    Column(
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (rows == null) {
            Text(
                text = "读图…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
            )
        } else {
            for ((image, bitmap) in rows) {
                if (bitmap != null) {
                    // 等比塞进一个框（用户 2026-11-04：太大，调小点）。
                    // 只给 `widthIn` 的话高度不设限——一张竖屏截图能占满整屏。
                    val box = imageBox(bitmap)
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "图片附件",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(width = box.first, height = box.second)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    Text(
                        text = "有一张图读不出来（${image.mime}，${image.size / 1024} KB）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun UserMessage(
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
    // 「发送中」的呼吸：它是"还在路上"的唯一信号，静态一行字看着像已经存好了。
    val pulse = rememberInfiniteTransition(label = "sending")
    val sendingAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900), RepeatMode.Reverse),
        label = "sending-alpha",
    )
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
                        Text(
                            text = "发送中…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = sendingAlpha),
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
                    putClipboard(context, "消息", message.content)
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
private fun AssistantMessage(
    message: ChatMessage,
    /** 抬头由 [UnitBlock] 统一画（思考卡/工具卡要排在它下面），所以这里默认不画。 */
    showHeader: Boolean = false,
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
        if (message.content.isNotBlank()) {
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
        if (message.incomplete) {
            Text(
                text = "未完成 · 这一轮被中断",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // 变更卡片（D372 / D383）：**回答结尾、动作行之前**。
        // 用户原话：「在助手消息的结尾加上文件变动」。没有变更就不画（不写"无文件变更"）。
        if (message.changes.isNotEmpty()) {
            ChangeChips(
                changes = message.changes,
                onOpenAll = { onOpenAllChanges?.invoke(message.changes) },
                onOpenFile = { row -> onOpenChange?.invoke(row) },
            )
        }
        if (showActions) {
            MessageActionRow(
                mine = false,
                // 用量（D442）：只在"正常请求结束的那条助手消息"上出现一行。
                // `turnEnd` 决定有没有这一行；`usage` 决定写数字还是 `unknown tokens`。
                // 数字是端点报的上下文大小，不是这条消息的字数。
                usage = message.usage,
                showUsage = message.turnEnd,
                onCopy = {
                    putClipboard(context, "消息", message.content)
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
private fun ProgrammaticTag() {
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
private fun AssistantHeader(createdAt: Long) {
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
private fun EditVersionDialog(initial: String, onCancel: () -> Unit, onSave: (String) -> Unit) {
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
                        value = text,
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
private fun DialogAction(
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
private data class RegenAsk(
    val sessionId: String,
    val upTo: String,
    val target: String?,
    /** 这条之后还有几条消息会一起没掉。 */
    val later: Int,
)

private data class RegenFailure(
    val messageId: String,
    val text: String,
    val reasoning: String,
    val reason: String,
    val sessionId: String,
)

/** 失败三选一里选中的那一项。 */
private enum class KeepMode { Previous, This, Both }

/**
 * 手动停止之后要问的那一份东西。
 *
 * 和 [RegenFailure] 的区别：这一版**已经落库了**（core 在停止时照样收尾落版本），
 * 所以"回到上一版"是删掉刚落的那一版，不是"这次收到的内容不存"。
 */
private data class StoppedTurn(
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
private fun StopPromptDialog(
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
private fun RegenFailureDialog(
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
private fun KeepChoice(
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
private fun ConfirmDeleteDialog(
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
private fun ChatRow.lastSeq(): Long = when (this) {
    is ChatRow.Single -> unit.messages.maxOfOrNull { it.seq } ?: 0L
    is ChatRow.Process -> items.maxOfOrNull { item ->
        item.unit.messages.maxOfOrNull { it.seq } ?: 0L
    } ?: 0L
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
private fun ContextDividerBanner(divider: ChatDivider, onRemove: (String) -> Unit) {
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
private fun VersionControl(message: ChatMessage, onPick: (Long, String) -> Unit) {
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
private fun VersionArrow(description: String, rotate: Float, enabled: Boolean, onClick: () -> Unit) {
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
private fun MessageActionRow(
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
private fun usageLabel(usage: UsageRow?): String =
    usage?.let { "${it.prompt} tokens" } ?: "unknown tokens"

/**
 * 思考块：**默认收起**，只显示"思考 · N 字"。展开看全文。
 *
 * 收起是刻意的：思考通常很长，默认铺开会把真正的回答挤到屏幕外。
 * 左边留出头像那一段缩进，让它看起来属于助手那一条，而不是一条独立卡片。
 */
@Composable
private fun ThinkingBlock(message: ChatMessage) {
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
                } else {
                    Text(
                        text = message.content.trimEnd().lines().takeLast(2).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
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
private fun ToolProcessRow(unit: ChatUnit, onOpen: (ToolCallArg) -> Unit) {
    val calls = unit.messages.flatMap { it.toolArgs }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        // **一次调用一行、一行一个弹窗**（D261）：点哪一行就只看那一次调用。
        // 以前点开的是整个单元，两条调用铺在同一个弹窗里，分不清自己点的是哪条。
        if (calls.isEmpty()) {
            ToolCallLine(name = "工具调用", summary = "", preview = "")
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
                val summary = toolSummaryOf(call)
                ToolCallLine(
                    name = call.name.takeIf { it.isNotBlank() }?.let { toolDisplayName(it) } ?: "工具调用",
                    summary = summary.text,
                    preview = toolArgumentPreview(call.arguments),
                    icon = toolIcon(call.name),
                    failed = summary.failed,
                    note = call.note,
                    onClick = { onOpen(call) },
                )
            }
        }
    }
}

/** 一行的摘要 + 它该不该标红。 */
private data class ToolSummary(val text: String, val failed: Boolean)

/**
 * 一行的摘要：从结果 JSON 里取 `exit_code` / `duration_ms`，拿不到就写"结果 N 字"。
 *
 * `failed` 的判据是**退出码非 0**（用户 2026-11-06："状态码非 0，这个块的 exit 连着数字都显示红色，
 * 这样比较直观能看出来哪个是正常退出"）。注意它跟 `status` 不是一回事——shell 跑完就是 `ok`，
 * 退出码 1 只是命令自己这么退的；那一行照样该红，因为用户要一眼分出正常/不正常。
 */
private fun toolSummaryOf(call: ToolCallArg): ToolSummary {
    if (call.status == "pending") return ToolSummary("还没结果", false)
    if (call.status == "killed") return ToolSummary("没跑", true)
    val text = call.output.trim()
    if (text.isEmpty()) return ToolSummary("（空）", false)
    val exit = Regex("\"exit_code\"\\s*:\\s*(-?\\d+)").find(text)?.groupValues?.get(1)
    val millis = Regex("\"duration_ms\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)
    val failed = call.status == "error" || (exit != null && exit != "0")
    if (exit != null && millis != null) return ToolSummary("exit $exit · ${millis}ms", failed)
    if (exit != null) return ToolSummary("exit $exit", failed)
    // 查看媒体：它没有退出码，写"N 字"等于什么都没说（2026-11-06 用户提的）。
    val at = Regex("\"in_context\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)
    val limit = Regex("\"limit\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)
    if (at != null && limit != null) return ToolSummary("第 $at/$limit 张", false)
    return ToolSummary("${text.length} 字", failed)
}

/** 工具行的图标：图像类的不该挂一把扳手（图标是扫读锚点，不是装饰）。 */
private fun toolIcon(name: String): androidx.compose.ui.graphics.vector.ImageVector =
    // 工具卡上的图标：媒体类是"看图"那一个，其余是扳手。旧历史里还留着 `View-Image`
    // 这个名字（D524 之后叫 `View-Media`，旧调用不迁移），两个都认。
    if (name == "View-Media" || name == "View-Image") ActionIcons.Image else ActionIcons.Wrench

/** 过程块里的一行：扳手 + 名字 + 结果摘要 + chevron，下面一行参数预览。 */
@Composable
private fun ToolCallLine(
    name: String,
    summary: String,
    preview: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector = ActionIcons.Wrench,
    failed: Boolean = false,
    /** 这一块在做什么（D577）。空串 = 没写过，那一行不占位。 */
    note: String = "",
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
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

/** 结果摘要：`exit 0 · 202ms`。取不到就说"结果 N 条"，不编数字。 */
private fun toolSummary(results: List<ChatMessage>): String {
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

/** 参数里的"那一眼能认出来"的一句：`command` 优先，其次第一个字符串字段。 */
private fun toolArgumentPreview(arguments: String): String {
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
private fun ThinkingProcessRow(message: ChatMessage, expanded: Boolean, onToggle: () -> Unit) {
    // 思考单独成单元时 `content` 就是思考；跟着正文一起进来时它在 `reasoning` 里。
    // 以前一律读 `content`，于是"深度思考 · N 字"数的是正文——两类消息混在一张卡里时看不出来。
    val body = message.reasoning?.takeIf { it.isNotBlank() } ?: message.content
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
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

/**
 * 工具结果里的音频（0.17d）：`Speak` 的回包是 JSON，认 `path` 那一格。
 *
 * 只认 `.wav` / `.mp3` 且文件真的在——认不出来就不画这一行，
 * 摆一个点了没反应的播放键比不摆更坏。
 */
private data class AudioResult(val path: String, val durationMs: Long)

private fun audioResultOf(output: String?): AudioResult? {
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
private fun AudioResultRow(audio: AudioResult) {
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
private fun ToolDetailSheet(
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
private data class ToolSheetTarget(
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
private fun resolveToolSheet(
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

/** 断块（P4.1 / D67）：声明行由 core 给，UI 不自己拼。 */
@Composable
private fun BrokenCard(declaration: String, reason: String) {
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
private fun Composer(
    draft: String,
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
                    value = draft,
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
                        enabled = canSend && draft.isNotBlank(),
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
    enabled: Boolean,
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
    val active = enabled && !busy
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
private fun messageSheetItems(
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
private fun NativeEditText(
    value: String,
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
            if (editText.text?.toString() != value) {
                if (value.isEmpty()) {
                    // **原地清空**，不要 `setText("")`：那会把 Editable 换成一个新对象，
                    // 而输入法还连着旧的——之后敲的字进不了这个框，`afterTextChanged`
                    // 也不再触发。真机上的"保存一次之后再也发不出去、提示先写点什么"
                    // 就是这个：界面看着有字，`draft` 一直是空串。
                    editText.text?.clear()
                } else {
                    editText.setText(value)
                    editText.setSelection(value.length)
                }
            }
        },
    )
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
private fun ToolCallBlock(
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
        CopyHint(text = shown.ifEmpty { command.arguments }, onCopied = { putClipboard(context, "命令", it) })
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
        CopyHint(text = body, onCopied = { putClipboard(context, if (tab == 0) "stdout" else "stderr", it) })
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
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
private fun MonoBox(text: String) {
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
private fun CopyHint(text: String, onCopied: (String) -> Unit) {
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
private fun ModelBar(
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
private fun ThinkingSpeedSheet(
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
 * 一条消息的思考块（D162）。折叠起来只占一行，点开看全文。
 *
 * 为什么不做成"气泡旁边的小字"：思考经常几百字，铺开之后正文就被挤到屏外，
 * 而那才是他要读的东西。
 */
@Composable
private fun ReasoningCard(text: String) {
    var expanded by remember(text) { mutableStateOf(false) }
    ReasoningShell(text = text, expanded = expanded, writing = false) { expanded = !expanded }
}

/**
 * 流式期间的思考块（0.15ah）：**展开状态不能跟着增量重置**。
 *
 * `ReasoningCard` 的 `remember(text)` 在正文每长一个字时就换一次键，展开会被收回——
 * 100 ms 一次，等于永远打不开。所以这里用不带键的 `remember`，只有换会话才复位。
 */
@Composable
private fun LiveReasoningCard(text: String) {
    var expanded by remember { mutableStateOf(false) }
    ReasoningShell(text = text, expanded = expanded, writing = true) { expanded = !expanded }
}

@Composable
private fun ReasoningShell(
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
private fun runningCallsOf(info: JSONObject): List<RunningCall> {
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
private fun doneCallsOf(info: JSONObject): List<DoneCall> {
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
                    arguments = row.text("arguments"),
                    output = row.text("output"),
                    ok = row.optBoolean("ok", true),
                    summary = row.text("summary"),
                ),
            )
        }
    }
}

/** 跑了多久。毫秒级只在这一行的头一秒出现，之后按秒走——一直跳小数看着像在闪。 */
private fun elapsedLabel(ms: Int): String = when {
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
private fun ProcessNode(
    index: Int,
    last: Boolean,
    content: @Composable () -> Unit,
) {
    val line = MaterialTheme.colorScheme.outlineVariant
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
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
        Box(modifier = Modifier.weight(1f)) { content() }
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
private fun LiveProcessCard(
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
                    ProcessNode(index = index, last = index == total - 1) {
                        DoneCallRow(call = call, onOpen = { onOpenDone(call) })
                    }
                    index += 1
                }
            }
            if (reasoning.isNotBlank()) {
                ProcessNode(index = index, last = index == total - 1) {
                    LiveThinkingRow(
                        text = reasoning,
                        expanded = thinkingOpen,
                        onToggle = onToggleThinking,
                        live = live,
                    )
                }
                index += 1
            }
            if (!live) {
                done.forEach { call ->
                    ProcessNode(index = index, last = index == total - 1) {
                        DoneCallRow(call = call, onOpen = { onOpenDone(call) })
                    }
                    index += 1
                }
            }
            calls.forEach { call ->
                ProcessNode(index = index, last = index == total - 1) {
                    RunningCallRow(call = call, onOpen = { onOpenCall(call) })
                }
                index += 1
            }
        }
    }
}

/** 正在写的思考：一行标题 + 展开（和落库那条同一个形状，只是标题写「还在写」）。 */
@Composable
private fun LiveThinkingRow(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    /** `false` = 这一轮已经收口，标题不写"还在写"。 */
    live: Boolean = true,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 8.dp),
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
            // 正在写的思考：折叠时只露**最新三行**（D588），让人看见它在动。
            val tail = text.trimEnd().lines().takeLast(3).joinToString("\n")
            if (tail.isNotBlank()) {
                Text(
                    text = tail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 24.dp, bottom = 8.dp),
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
private fun DoneCallRow(call: DoneCall, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = ActionIcons.Wrench,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = toolDisplayName(call.name),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        if (call.summary.isNotEmpty()) {
            // 跑完还没落库的这一行：摘要里的退出码非 0 也标红（与库里那份同一套判据）。
            val exit = Regex("exit (-?\\d+)").find(call.summary)?.groupValues?.get(1)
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
    }
}

/**
 * 正在跑的一条调用：一行 + 命令预览，点开是弹窗。
 *
 * 形状照落库后的 `ToolProcessRow`（同一个扳手、同一个 chevron、同样一行 mono 预览）——
 * 收尾换成库里那份时不跳。秒数在涨，那是"它真的在跑"的唯一证据。
 */
@Composable
private fun RunningCallRow(call: RunningCall, onOpen: () -> Unit) {
    val preview = toolArgumentPreview(call.arguments)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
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
                text = toolDisplayName(call.name),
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
        if (preview.isNotEmpty()) {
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

/** 一组图的总大小：`1.2 MB` / `860 KB`。整数 KB 就够，这里不是账本。 */
private fun imageBytesLabel(bytes: Long): String {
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
private fun parseContextImages(info: JSONObject): List<ContextImageRow> {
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
private fun kindLabelOf(kind: String): String = when (kind) {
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
private fun ToolSheet(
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
    val workspaces = remember { WorkspaceRepository.list(context) }

    LaunchedEffect(Unit) {
        catalog = withContext(Dispatchers.IO) {
            parseToolCatalog(NmoiFfi.toolNames().getOrNull())
        }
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
        WorkspaceRepository.resolve(context, shown ?: assistantWorkspaceId)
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
                    note = WorkspaceRepository.resolve(context, assistantWorkspaceId).name,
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
private fun ToolGroupHeader(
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
private fun ToolEntryRow(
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
private fun WorkspaceToolsSheet(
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
                    val blocked = globalOff.contains(name)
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
private fun WorkspaceChoice(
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
private fun ContextImagesSheet(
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
                            "这一轮共 ${images.size} 份 · 图片 $imageLimit / 视频 $videoLimit / 音频 $audioLimit · " +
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
                                    text = "${image.kindLabel} · ${imageBytesLabel(image.bytes)} · " +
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
private fun AddSheet(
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
private fun AddTile(icon: ImageVector, label: String, onClick: () -> Unit) {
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
private fun CompressSheet(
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
private data class TranslateResult(val source: String, val text: String)

/**
 * 列表顶上那一行：这条会话压过（D324）。
 *
 * 它只回答一个问题——"模型现在还看得见上面那些吗"。所以只写两个数：移走几条、摘要多少字。
 * 摘要正文与还原都在点开之后那一层：铺在聊天里，会把一句答案变成三屏。
 */
@Composable
private fun CompactedBanner(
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

/**
 * 压缩那一条线的详情（D324）：摘要正文 + 还原。
 *
 * 为什么还原放在这里而不是"再压一次"：压缩只画线、不删原文，删线就是还原——
 * 这是这条链路上唯一一个**能撤回**的动作，藏起来等于告诉用户"压下去就别想了"。
 */
@Composable
private fun CompactedSheet(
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
