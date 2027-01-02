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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.State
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
import kotlinx.coroutines.flow.collectLatest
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
    // 草稿与发送前后的状态收在一个组件里（D599）：读写都绑明确的会话 id，
    // 单测在 JVM 上跑（`ChatDraftControllerTest`）。
    val drafts = remember {
        ChatDraftController(
            texts = object : DraftTextBacking {
                override fun load(key: String): String = DraftStore.load(context, key)
                override fun save(key: String, text: String) = DraftStore.save(context, key, text)
            },
            attachments = object : DraftAttachmentBacking {
                override fun load(bucket: String): NewChatDraft.Snapshot =
                    NewChatDraft.load(context, bucket)
                override fun save(bucket: String, snapshot: NewChatDraft.Snapshot) =
                    NewChatDraft.save(context, bucket, snapshot)
                override fun clear(bucket: String) = NewChatDraft.clear(context, bucket)
            },
        )
    }
    // 草稿按会话存（0.15b）：切走再切回来，那半句还在。空白会话也有自己的桶。
    val draftKey = drafts.keyOf(sessionId)
    // **这个状态对象必须跨会话稳定**（D210）。原生输入框的 `TextWatcher` 在 factory 里
    // 只绑一次，它写的就是这个 `MutableState`；以前写成 `remember(draftKey)`，切会话
    // （包括"首次保存时新建会话"）会换一个新对象，之后敲的字全写进旧对象——
    // 发送键永远是灰的，而"仅保存"因为读的是屏幕上那一份，照样能用。
    val draftState = remember { mutableStateOf(drafts.loadText(sessionId)) }
    // 换会话时才重新装载草稿；状态对象本身不换。
    // 存盘走 `snapshotFlow`：`draftState` 不进这一层的组合读，每敲一个字只有输入框那一层重组。
    LaunchedEffect(draftKey) {
        draftState.value = drafts.loadText(sessionId)
        // 打一个字存一次（`apply()` 是异步落盘，不卡输入）。空草稿会被 `save` 删键，
        // 抽屉里那一行"草稿"标记才不会一直亮着。
        snapshotFlow { draftState.value }.collect { text -> drafts.saveText(sessionId, text) }
    }
    // 只跟着"空 / 非空"这一位变：整页需要知道它，但不需要知道每一下敲了什么。
    val draftEmpty by remember { derivedStateOf { draftState.value.isEmpty() } }

    val scope = rememberCoroutineScope()
    // 存完一条要重读：`produceState` 只有 key 变了才会重跑，所以用它当"刷新一下"。
    var reloadKey by remember { mutableStateOf(0) }
    /**
     * 库里动过（S8）：**先**把这一会话的数据版本加一，再发刷新。
     *
     * 两件事的顺序是承重的：读页的键里带着版本，版本先变，随后重跑的那次读就命中不到
     * 旧页；反过来（先刷新、后清缓存）会让新的读先撞上旧缓存。
     */
    fun reload() {
        sessionId?.let { ChatRepository.bumpVersion(it) }
        reloadKey += 1
    }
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
    val liveState = remember(sessionId) { mutableStateOf<LiveReply?>(null) }
    // 轮询那条 effect 只看"在不在跑"这一位：正文每长一个字不该重启它，也不该重组这一层。
    val liveRunning by remember(liveState) { derivedStateOf { liveState.value?.running == true } }
    // 关掉一条正在跑的工具调用（0.15ak）。**先改屏幕上那一行再发请求**：
    // 点了之后立刻变「已请求关闭」，等 native 杀完、结果回来时整块被库里那份替掉。
    // 反过来（等 native 回了再改）会出现"点了没反应"——而这条命令可能要跑几十秒。
    val cancelCall: (String) -> Unit = { callId ->
        liveState.value = liveState.value?.let { reply ->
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
    // 同步（D618）：这条会话归谁写。别的设备建的会话在本机只读，要接着写就接管。
    var sessionOwner by remember(sessionId) { mutableStateOf("") }
    var myDevice by remember { mutableStateOf("") }
    var syncOn by remember { mutableStateOf(false) }
    LaunchedEffect(sessionId, reloadKey) {
        val sid = sessionId ?: return@LaunchedEffect
        val info = withContext(Dispatchers.IO) {
            runCatching {
                val opened = StorageGate.open(databasePath)
                if (!opened.ok()) return@runCatching null
                val handle = opened.optLong("handle", 0L)
                if (handle == 0L) return@runCatching null
                try {
                    NmoiFfi.syncSession(handle, sid).getOrNull()
                } finally {
                    runCatching { NativeBridge.closeStorageJson(handle) }
                }
            }.getOrNull()
        }
        sessionOwner = info?.optString("owner").orEmpty()
        myDevice = info?.optString("me").orEmpty()
        syncOn = info?.optBoolean("sync_on", false) ?: false
    }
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
            // 但**正在跑**的那一轮本来就有这个标记（D624）：刷新 / 切回来时不能把它
            // 当成"上一轮崩了"清掉，只读状态、不动它。
            if (GeneratingTracker.isRunning(sid)) {
                WatchRepo.load(databasePath, sid)
            } else {
                WatchRepo.reconcileInFlight(databasePath, sid)
            }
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
    val attachmentBucket = drafts.bucketOf(sessionId)
    LaunchedEffect(draftKey) {
        val saved = withContext(Dispatchers.IO) { drafts.loadAttachments(sessionId) }
        if (saved.text.isNotBlank() && draftState.value.isBlank()) draftState.value = saved.text
        if (saved.images.isNotEmpty() && pendingImages.isEmpty()) pendingImages = saved.images
        if (saved.files.isNotEmpty() && pendingFiles.isEmpty()) pendingFiles = saved.files
    }
    LaunchedEffect(pendingImages, pendingFiles, attachmentBucket) {
        snapshotFlow { draftState.value }.collectLatest { text ->
            delay(100)
            withContext(Dispatchers.IO) {
                drafts.saveAttachments(sessionId, text, pendingImages, pendingFiles)
            }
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
    LaunchedEffect(sessionId, liveRunning) {
        val sid = sessionId ?: return@LaunchedEffect
        if (!liveRunning) return@LaunchedEffect
        // `Started` 是在**发请求之前**发的，而 native 那边要等 `turn_run` 进来才登记。
        // 这一小段里 `turn_busy` 说"没在跑"——不能当成跑完了（D236 / D240）。
        var poll = LivePoll()
        var waited = 0
        while (true) {
            // D626：`done` 只要新的那几条（按已经拿到的条数切），不再每拍重传整轮工具输出。
            val doneSoFar = liveState.value?.done?.size ?: 0
            val info = withContext(Dispatchers.IO) {
                NmoiFfi.turnBusySince(sid, doneSoFar).getOrNull()
            } ?: break
            // 上下文 / 请求两条日志（D573 / 审查第 7 条）：core 攒一批，这里取走写进文件。
            //
            // 为什么在这一拍取：这是**唯一**一个"一轮正在跑、界面上有人在看"的循环。
            // 换到别处（比如收尾时取一次）的话，跑到一半崩掉就什么都没留下——
            // 而"跑到一半崩掉"正是最需要那两条日志的时候。
            //
            // 取走即清空，所以这一拍失败（`getOrNull()` 为 null）不影响下一拍：
            // 那一批还在 native 那边，下次再取。
            LogDrain.pull()
            val reply = liveState.value ?: break
            val snapshot = BusySnapshot(
                running = info.optBoolean("running", false),
                round = info.optInt("round", 0),
                textLen = info.optInt("text_len", 0),
                reasoningLen = info.optInt("reasoning_len", 0),
                text = info.optString("text", ""),
                reasoning = info.optString("reasoning", ""),
                calls = runningCallsOf(info),
                done = doneCallsOf(info),
                retry = info.optJSONObject("retry")?.let { row ->
                    row.optInt("attempt", 0) to row.optInt("max", 0)
                },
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
                    liveState.value = step.reply
                    poll = step.poll
                }
                is LiveStep.Stop -> {
                    liveState.value = step.reply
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
            liveState.value = null
            pending = null
        }
    }

    // 开库闸放行之后重读一次（D452）：闸拦着的时候这一页读失败过，
    // 不重读就停在"读不出消息"上，而用户已经点过继续了。
    LaunchedEffect(StorageGate.epoch) {
        if (StorageGate.epoch > 0) reload()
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
            // 版本键（S8）：这一会话的数据版本 + 外部重读计数，读、预取、发布用同一个。
            val version = "${ChatRepository.dataVersion(sessionId)}:$externalReload"
            val page = withContext(Dispatchers.IO) {
                when (val where = anchor) {
                    // 只读一页（D355）：长会话不再"整条读进来再裁"。
                    PageAnchor.Tail -> ChatRepository.loadPage(path, sessionId, version = version)
                    PageAnchor.Head -> ChatRepository.loadAfter(path, sessionId, null, version = version)
                    is PageAnchor.After ->
                        ChatRepository.loadAfter(path, sessionId, where.seq, version = version)
                }
            }
            Start.mark("消息首页", from)
            // 过时响应直接丢（S8）：读完时版本已经变了，这一份不进界面。
            if ("${ChatRepository.dataVersion(sessionId)}:$externalReload" != version) null else page
        }
    }

    // 慢速预载这一圈（D367）：首页、尾页、上一页、下一页。当前页本来就在手上。
    // 换页之后也重新补一次——新位置的两邻才是接下来要用到的那两页。
    LaunchedEffect(
        sessionId,
        reloadKey,
        externalReload,
        anchor,
        snapshot?.page?.nextBefore,
        snapshot?.page?.nextAfter,
    ) {
        val sid = sessionId ?: return@LaunchedEffect
        ChatRepository.prefetchAround(
            File(context.filesDir, "nmoi.db").absolutePath,
            sid,
            snapshot?.page,
            "${ChatRepository.dataVersion(sid)}:$externalReload",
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
            liveState.value = null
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
            reload()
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
    val meterStamp = remember(meterKey, pendingImages.size, pendingFiles.size, reloadKey, meterTick, assistant.lorebooks, assistant.system) {
        listOf(
            meterKey,
            pendingImages.size.toString(),
            pendingFiles.size.toString(),
            reloadKey.toString(),
            meterTick.toString(),
            assistant.lorebooks.joinToString(","),
            assistant.system.hashCode().toString(),
        ).joinToString("|")
    }
    LaunchedEffect(meterStamp) {
        // 草稿内容走 `snapshotFlow`：打字不重组这一层，防抖照旧（停下来 400ms 再算）。
        // 用整段文本而不是长度（S7）：等长替换（4 个英文字换 4 个汉字）长度没变，
        // 只看长度的话计量就停在旧值上。
        snapshotFlow { draftState.value }.collectLatest { snapshot ->
            delay(400)
            val draftText = snapshot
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
                        draft = draftText,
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
                stamp = "$meterStamp|${draftText.hashCode()}|${draftText.length}",
                databasePath = databasePath,
                sessionId = sessionId,
                extra = extra,
                window = meterWindow,
            )
        }
    }
    val meterUsage = ContextMeter.read(meterKey)
    // 这一份是给屏幕看的（顶栏、面板）。自动压缩的判据不再读它（D631）：
    // 轮末由 `AutoCompress` 从已提交的会话现算（`ContextMeter.measure`）。
    // 没算完时是 null——不在顶栏写 0（写 0 等于说"窗口是空的"）。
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
    // 判据用同一个百分比算法，但数从**已提交的会话**现算（D631，见 `AutoCompress`）：
    // 界面这份 400ms 防抖、切会话会被收掉，轮末读到 null 就漏压。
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
        if (compressEpoch > 0) reload()
    }

    // 聊天建议（D306）：一轮结束、输入框空着、最后一条是助手时，用「聊天建议」那个角色起几条。
    // 与自动命名同一条规矩：角色没启用就什么都不做，失败不出声。
    LaunchedEffect(sessionId, busy, allMessages.size, draftEmpty) {
        val sid = sessionId ?: return@LaunchedEffect
        if (busy || !draftEmpty) return@LaunchedEffect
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
                reload()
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
            copyToClipboard(context, "选中的消息", selectedMessages.joinToString("\n\n") { it.content })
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
                onSuccess = { reload() },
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
                        reload()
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
                    reload()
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
                    reload()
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
     * 重试 / 续话的结果落回界面（D651）：进程级的 [RegenRunner] 跑，页面只订阅。
     *
     * 旋转 / 离开页面期间结束的那一次由 `LaunchedEffect(sessionId)` 补领（`takeRecent`）。
     */
    val applyRegenEvent: (RegenRunner.Event) -> Unit = { event ->
        when (event) {
            is RegenRunner.Event.Started -> {
                busy = true
                notice = null
                runningSession = event.sessionId
                regenTarget = event.target
                regenInPlace = event.inPlace
                settling = false
                if (liveState.value == null) {
                    liveState.value = LiveReply(
                        round = 0,
                        running = true,
                        text = event.before,
                        prefix = event.before,
                        regen = true,
                        append = event.append,
                    )
                }
            }

            is RegenRunner.Event.Done -> {
                runningSession = null
                busy = false
                regenTarget = null
                regenInPlace = false
                settling = false
                liveState.value = null
                if (event.failure != null) {
                    if (event.target != null) {
                        // 三选一（D228）：这一版要不要留、上一版要不要留，由用户定。
                        regenFailure = RegenFailure(
                            messageId = event.target,
                            text = event.partial,
                            reasoning = event.partialReasoning,
                            reason = event.failure,
                            sessionId = event.sessionId,
                        )
                    } else {
                        notice = (if (event.append) "续话失败：" else "重试失败：") + event.failure
                    }
                } else {
                    notice = (if (event.append) "续话：" else "重试：") + event.describe
                    // 停止（D273 / D588）：一律问「留哪一版」。
                    if (event.cancelled && event.anchor != null) {
                        stopPrompt = StoppedTurn(
                            messageId = event.anchor,
                            length = event.assistantLength,
                        )
                    }
                }
                reload()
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
     *
     * 真正跑的那条协程在 [RegenRunner]（D651）：旋转销毁页面不再把它掐掉。
     */
    val runRegen: (String, String, String?, Boolean, String?) -> Unit =
        { sid, upTo, target, append, regenScope ->
        // 续话（0.15av）：落库那份是「原正文 + 续文」，流里只有续文那一截。
        // 这里把原正文预置成起点——native 那边的缓冲也垫了同一段，两边的字数才对得上。
        val before = if (append && target != null) {
            allMessages.firstOrNull { it.id == target }?.content.orEmpty()
        } else {
            ""
        }
        val started = RegenRunner.start(
            context = context,
            databasePath = databasePath,
            sessionId = sid,
            upTo = upTo,
            target = target,
            append = append,
            regenScope = regenScope,
            before = before,
            stream = assistant.stream,
        )
        if (!started) {
            notice = "上一轮还没结束（要打断就先点停止）"
        } else {
            // 立刻上屏（不等事件）：这一拍的状态与 Started 事件同形。
            busy = true
            notice = null
            runningSession = sid
            // 就地渲染（D227）：这一轮的正文画在**目标消息**上，不再在底部另起一块。
            // 目标为空（用户消息重试、下面没有回答可挂）时仍然在底部——结果会落成一条新消息，
            // 那个位置就是它要去的地方，提前摆一个气泡在那里不算撒谎。
            regenTarget = target
            regenInPlace = regenScope == AppSettings.REGEN_OLD_IN_PLACE
            liveState.value = LiveReply(
                round = 0,
                running = true,
                text = before,
                prefix = before,
                regen = true,
                append = append,
            )
            settling = false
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
        // 分页只读了一部分时，`allMessages` 只是**这一页**（D624）：下面还有更新的
        // （`hasNewer`）就不能当成"后面没有轮次"，否则整轮替换会把没读进来的话删掉。
        val hasLaterTurn = snapshot?.page?.hasNewer == true ||
            allMessages.drop(index + 1).any { it.isUser }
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
            ?: draftState.value.trim()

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
                                draftState.value = ""
                                // 同上：键还停在 `__new__` 上，等 effect 下一帧再存就晚了。
                                drafts.saveText(sessionId, "")
                                reload()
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
        runningSession = null
        GeneratingTracker.mark(sid, false)
        regenTarget = null
        regenInPlace = false
        val next = ChatTurn.onStuck(
            ChatTurnState(
                busy = busy,
                settling = settling,
                pending = pending,
                live = liveState.value,
                notice = notice,
            ),
            ChatTurn.missedNotice(
                TurnRunner.takeRecent(sid),
                "这一轮在原生那边已经结束了（界面刚才没收到收尾）：没有新消息就是它失败了，原因在 设置 → 调试 → 日志",
            ),
        )
        busy = next.busy
        settling = next.settling
        pending = next.pending
        liveState.value = next.live
        notice = next.notice
        if (next.reload) reload()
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
            idle = ChatTurn.watchdogTick(idle, running)
            if (idle < ChatTurn.STUCK_TICKS) continue
            clearStuckTurn()
            break
        }
    }

    // 进页面时跟原生对一次账（0.15c）：本地缓存可能是上一轮的残留。
    // 查不到就当他还在跑——宁可多显示一次"正在生成"，也别把真在跑的那一轮当成结束了。
    LaunchedEffect(sessionId) {
        val sid = sessionId ?: return@LaunchedEffect
        // 页面不在的时候结束的重试/续话：补领一次结果（D651）。
        // 放在 `isRunning` 判断之前——失败/成功之后 tracker 已经清掉了。
        RegenRunner.takeRecent(sid)?.let { event -> applyRegenEvent(event) }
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
            val next = ChatTurn.onStuck(
                ChatTurnState(
                    busy = busy,
                    settling = settling,
                    pending = pending,
                    live = liveState.value,
                    notice = notice,
                ),
                ChatTurn.missedNotice(
                    TurnRunner.takeRecent(sid),
                    "上一轮已经结束（原生那边没有在跑的了）：没有新消息就是它失败了，原因在 设置 → 调试 → 日志",
                ),
            )
            busy = next.busy
            settling = next.settling
            pending = next.pending
            liveState.value = next.live
            notice = next.notice
            if (next.reload) reload()
        } else if (alive) {
            runningSession = sid
            // 切走再切回来：这一轮还在跑，把流式气泡重新立起来，轮询才会开始。
            // 重试/续话（D651）：目标与"就地/整轮"从进程级那一份拿回来，否则旋转之后
            // 正文会画到页面底部而不是目标消息上。
            val active = RegenRunner.activeFor(sid)
            if (active != null) {
                regenTarget = active.target
                regenInPlace = active.inPlace
                if (liveState.value == null) {
                    liveState.value = LiveReply(
                        round = 0,
                        running = true,
                        text = active.before,
                        prefix = active.before,
                        regen = true,
                        append = active.append,
                    )
                }
            } else if (liveState.value == null) {
                liveState.value = LiveReply(round = 0, running = true)
            }
            // 用户那条消息已经落库了（`turn_run` 先存再发），让库里那份顶掉乐观气泡。
            pending = null
            reload()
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
        val body = drafts.bodyOf(text, images, files)
        when {
            body.isEmpty() -> notice = "先写点什么"
            else -> {
                draftState.value = ""
                // 同步清掉这一桶的文字与附件（D450 / D599）：只靠 `draft = ""` 的话，
                // `LaunchedEffect` 要下一帧才存，而新建会话那条路是先建会话、再回来重新
                // 装载草稿——那一下会把刚发出去的字读回来。
                drafts.clearOnSend(sessionId)
                pendingImages = emptyList()
                pendingFiles = emptyList()
                notice = null
                scope.launch {
                    // 旋转销毁页面会取消这一段（预处理：建会话 / 视觉听觉转录 / 排队）。
                    // 还没交出去就取消的话，把字和附件放回草稿——不能因为转了个屏就吞掉（D651）。
                    var handedOff = false
                    try {
                    val sid = sessionId ?: onCreateSession()
                    if (sid == null) {
                        // 连会话都建不出来：把字放回输入框，别吞掉用户刚打的。
                        draftState.value = text
                        pendingImages = images
                        pendingFiles = files
                        // 回填之后草稿也要跟上，否则切走再回来会丢掉它们。
                        drafts.restoreOnFailure(sessionId, text, images, files)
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
                    // 从这里往下要么进队列、要么进 TurnRunner：都算交出去了。
                    handedOff = true
                    if (TurnRunner.isRunning(sid)) {
                        if (imagesToSend.isNotEmpty() || files.isNotEmpty()) {
                            // 队列里只存文字：带附件的这一轮排进去，附件就悄悄丢了。
                            draftState.value = text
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
                        )
                    ) {
                        if (imagesToSend.isNotEmpty() || files.isNotEmpty()) {
                            draftState.value = text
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
                    } catch (cancelled: CancellationException) {
                        if (!handedOff) {
                            drafts.restoreOnFailure(sessionId, text, images, files)
                        }
                        throw cancelled
                    }
                }
            }
        }
    }

    // 后台跑出来的结果。**只在"正看着这个会话"时反应**：事件带 sessionId，
    // 不是当前这个就丢掉——这正是以前"跑完 A 却把 B 的按钮点亮"的那类错。
    // 状态怎么变收在 `ChatTurn.onEvent`（纯函数，单测在 `ChatTurnTest`）。
    LaunchedEffect(sessionId) {
        val watching = sessionId ?: return@LaunchedEffect
        TurnRunner.events.collect { event ->
            val next = ChatTurn.onEvent(
                state = ChatTurnState(
                    busy = busy,
                    settling = settling,
                    pending = pending,
                    live = liveState.value,
                    notice = notice,
                ),
                watching = watching,
                event = event,
                streaming = assistant.stream,
                queued = SendQueue.count(watching),
                now = System.currentTimeMillis(),
            )
            busy = next.busy
            settling = next.settling
            pending = next.pending
            liveState.value = next.live
            notice = next.notice
            if (next.reload) reload()
            next.restoreDraft?.let { draftState.value = it }
            if (next.restoreImages.isNotEmpty() && pendingImages.isEmpty()) {
                pendingImages = next.restoreImages
            }
            if (next.restoreFiles.isNotEmpty() && pendingFiles.isEmpty()) {
                pendingFiles = next.restoreFiles
            }
        }
    }

    // 重试/续话的进程级事件（D651）：只认当前会话；事件到了就把 `recent` 摘掉，
    // 免得下次进页面又补领一遍。
    LaunchedEffect(sessionId) {
        val watching = sessionId ?: return@LaunchedEffect
        RegenRunner.events.collect { event ->
            if (event.sessionId != watching) return@collect
            RegenRunner.takeRecent(event.sessionId)
            applyRegenEvent(event)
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
                        live = liveState,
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
                                    note = call.note,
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
                                    note = done.note,
                                ),
                            )
                        },
                        finishedThinkingOpen = { index -> openGroups["live:fin:$index"] == true },
                        onToggleFinishedThinking = { index ->
                            val key = "live:fin:$index"
                            openGroups[key] = openGroups[key] != true
                        },
                        onDismissCut = { liveState.value = null },
                        onDismissError = { id ->
                            scope.launch {
                                ChatRepository.dismissError(databasePath, id).fold(
                                    onSuccess = { reload() },
                                    onFailure = { notice = "没删掉这条报错：${it.message}" },
                                )
                            }
                        },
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
                                        reload()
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
                                            reload()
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
                                reload()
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

            if (!selecting && syncOn && sessionOwner.isNotBlank() && sessionOwner != myDevice) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "这条会话归 ${sessionOwner.take(8)} 写 · 接管后可以继续",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "接管",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            val dir = SyncSettings.dir(context).trim()
                            val sid = sessionId
                            when {
                                dir.isBlank() -> notice = "先在 设置 → 同步 里填共享目录"
                                sid == null || myDevice.isBlank() ->
                                    notice = "接管失败：拿不到会话或设备 id"
                                else -> scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val opened = StorageGate.open(databasePath)
                                            check(opened.ok()) { "打开库失败" }
                                            val handle = opened.optLong("handle", 0L)
                                            check(handle != 0L) { "打不开库" }
                                            try {
                                                NmoiFfi.syncHandover(handle, sid, myDevice, dir)
                                                    .getOrThrow()
                                            } finally {
                                                runCatching { NativeBridge.closeStorageJson(handle) }
                                            }
                                        }
                                    }
                                    result.fold(
                                        onSuccess = {
                                            notice = "已接管这条会话"
                                            reload()
                                        },
                                        onFailure = { notice = "接管失败：${it.message}" },
                                    )
                                }
                            }
                        },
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
                    draft = draftState,
                    onDraftChange = { draftState.value = it },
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
                                reload()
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
                                    reload()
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
                onDone = { reload() },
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
                            copyToClipboard(context, "译文", shownTranslate.text)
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
                    onSendNow = { queued ->
                        // 手动发队首：只在"这个会话没在请求"时允许（用户 2026-10-31 的口径）。
                        pending = PendingSend(
                            session = sid,
                            text = queued.text,
                            at = queued.at,
                        )
                        liveState.value = LiveReply(round = 0, running = true)
                        settling = false
                        busy = true
                        // 起不来（比如刚好有一轮在跑）就把这条放回队首（D624）：
                        // 以前不管返回什么，消息就这么没了。
                        if (!TurnRunner.start(context, databasePath, sid, queued.text)) {
                            SendQueue.restore(sid, listOf(queued))
                            pending = null
                            liveState.value = null
                            busy = false
                            notice = "这一轮已经在跑了：消息放回队列"
                        }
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
            ToolSheetHost(
                opened = opened,
                liveState = liveState,
                allMessages = allMessages,
                onCancel = cancelCall,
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
                    reload()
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
                        reload()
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
                        reload()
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
                        reload()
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
                                            reload()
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
 * 工具弹窗那一层：`live` 在跑的时候每拍都在变，读它的事放在这个小组件里，
 * 整页不跟着重组。
 */
@Composable
private fun ToolSheetHost(
    opened: ToolSheetTarget,
    liveState: State<LiveReply?>,
    allMessages: List<ChatMessage>,
    onCancel: (String) -> Unit,
    onDismiss: () -> Unit,
    onOpenArchive: (String) -> Unit,
) {
    val target = resolveToolSheet(opened, liveState.value?.calls, liveState.value?.done, allMessages)
    ToolDetailSheet(
        target = target,
        onCancel = { onCancel(target.callId) },
        onDismiss = onDismiss,
        onOpenArchive = onOpenArchive,
    )
}
