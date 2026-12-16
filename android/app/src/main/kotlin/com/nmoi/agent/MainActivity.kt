package com.nmoi.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.nmoi.agent.ui.AppSettings
import com.nmoi.agent.ui.PageHost
import com.nmoi.agent.ui.AppSettingsScreen
import com.nmoi.agent.ui.AppIconSwitcher
import com.nmoi.agent.ui.AssistantEditScreen
import com.nmoi.agent.ui.AssistantEntry
import com.nmoi.agent.ui.ChatRepository
import com.nmoi.agent.ui.ConversationSelection
import com.nmoi.agent.ui.AssistantList
import com.nmoi.agent.ui.AssistantRepository
import com.nmoi.agent.ui.AssistantScreen
import com.nmoi.agent.ui.AppearanceScreen
import com.nmoi.agent.ui.ChatScreen
import com.nmoi.agent.ui.ConversationDrawer
import com.nmoi.agent.ui.ConversationRepository
import com.nmoi.agent.ui.ConversationSnapshot
import com.nmoi.agent.ui.DebugScreen
import com.nmoi.agent.ui.MathProbeScreen
import com.nmoi.agent.ui.RouteMismatchScreen
import com.nmoi.agent.ui.LicenseDoc
import com.nmoi.agent.ui.LicenseDocScreen
import com.nmoi.agent.ui.LicensesScreen
import com.nmoi.agent.ui.LogChannelScreen
import com.nmoi.agent.ui.LogKind
import com.nmoi.agent.ui.LogListScreen
import com.nmoi.agent.ui.LogSettingsScreen
import com.nmoi.agent.ui.McpEditScreen
import com.nmoi.agent.ui.McpScreen
import com.nmoi.agent.ui.LorebookScreen
import com.nmoi.agent.ui.DraftStore
import com.nmoi.agent.ui.MessageEditScreen
import com.nmoi.agent.ui.NLog
import com.nmoi.agent.ui.NativeBridge
import com.nmoi.agent.ui.PresetEditScreen
import com.nmoi.agent.ui.PresetScreen
import com.nmoi.agent.ui.PinHighRefreshRate
import com.nmoi.agent.ui.Start
import com.nmoi.agent.ui.sinceProcessStartMs
import com.nmoi.agent.ui.KeyPoolScreen
import com.nmoi.agent.ui.ProviderEditScreen
import com.nmoi.agent.ui.ProviderListScreen
import com.nmoi.agent.ui.ProxyContainer
import com.nmoi.agent.ui.ProxyRepository
import com.nmoi.agent.ui.ModelRolesScreen
import com.nmoi.agent.ui.ProxyScreen
import com.nmoi.agent.ui.PromptEditScreen
import com.nmoi.agent.ui.PromptsScreen
import com.nmoi.agent.ui.ForgeScreen
import com.nmoi.agent.ui.ScheduleAlarms
import com.nmoi.agent.ui.ScheduleScreen
import com.nmoi.agent.ui.SettingsGroup
import com.nmoi.agent.ui.SettingsIndexScreen
import com.nmoi.agent.ui.EnvirRepository
import com.nmoi.agent.ui.EnvirScreen
import com.nmoi.agent.ui.SkillsScreen
import com.nmoi.agent.ui.StartupCheck
import com.nmoi.agent.ui.TokenizerProfilesScreen
import com.nmoi.agent.ui.BackupContent
import com.nmoi.agent.ui.BackupContentScreen
import com.nmoi.agent.ui.BackupScreen
import com.nmoi.agent.ui.BackupImport
import com.nmoi.agent.ui.OtherAppImportScreen
import com.nmoi.agent.ui.StorageDetailScreen
import com.nmoi.agent.ui.StorageBlockedScreen
import com.nmoi.agent.ui.StorageGate
import com.nmoi.agent.ui.StorageIssuesScreen
import com.nmoi.agent.ui.StorageKind
import com.nmoi.agent.ui.StorageScreen
import com.nmoi.agent.ui.SecurityScreen
import com.nmoi.agent.ui.ShellRulesScreen
import com.nmoi.agent.ui.ToolsScreen
import com.nmoi.agent.ui.VoiceScreen
import com.nmoi.agent.ui.WorkspaceScreen
import com.nmoi.agent.ui.TurnRunner
import com.nmoi.agent.ui.theme.NMoiTheme
import com.nmoi.agent.ui.theme.SystemBarsForTheme
import com.nmoi.agent.ui.theme.ThemeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.nmoi.agent.ui.theme.applySystemBars
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 路由。
 *
 * **根路由是聊天页**（D125）：启动直接进一个还没落库的空白会话，
 * 没有"先列表再进去"那一跳。会话列表收在左侧抽屉里，等价于别家的"历史记录"。
 *
 * 也正因为根是聊天页，[Route.Chat] 是唯一一个**没有返回箭头**的页面：
 * 它上面没有别的页面可退，根页面按返回键应当退出应用。
 */
private sealed interface Route {
    /** `sessionId == null` = 还没落库的空白会话，第一次存消息时建。 */
    data class Chat(val title: String, val sessionId: String?) : Route

    /** 设置索引页：六行分组入口，本身不摆开关。 */
    data object Settings : Route

    /**
     * 设置的分组子页。12 组里 6 组在这里各有一屏（应用设置 / 默认模型&提示词 / 外观 /
     * 工具与工作区 / 存储 / 调试&关于），另外 6 组在根页就被转成独立路由，不会构造出
     * 这一个（万一构造出来，落到 `RouteMismatchScreen`）。
     */
    data class SettingsGroupRoute(val group: SettingsGroup) : Route

    /**
     * 存储空间的一项（D426）：图片 / 文件 / 聊天记录 / … 各自的子页。
     *
     * **挂在设置分组下面**，不是独立路由：它只有一个入口（设置 → 存储），
     * 独立路由会让返回栈上同一屏有两个名字。
     */
    data class StorageDetail(val kind: StorageKind) : Route

    /** tokenizer 词表条目（D438）：从「设置 → 应用设置 → 上下文」进，一个入口。 */
    data object Tokenizers : Route

    /** 技能（D444）：从「设置 → 应用设置 → 上下文」旁边那一行进。 */
    data object Skills : Route

    /** 库体检（D451）：从「设置 → 调试」进。按块列问题、能修能清。 */
    data object StorageIssues : Route

    /**
     * 备份与导入内容（D464）：从「设置 → 存储」进。
     *
     * 一份选择同时管导出与导入——两份的话用户勾了十项导出、导入还得再勾一遍，
     * 而两份迟早不一致。
     */
    data object BackupContent : Route

    /** 备份&恢复子页（D475）。内容清单（[BackupContent]）是它下面的二级页。 */
    data object Backup : Route

    /** 从其他应用导入（D480）：备份&恢复下面的一级页，里面第一项是 Kelivo。 */
    data object OtherAppImport : Route

    /** 隔离环境（D165）：安装 / 状态 / 删除 / 自检。入口在「工具与工作区」里。 */
    data object Envir : Route

    /**
     * MCP 服务器列表（D505）：入口在「工具与工作区」，聊天页「工具」面板那一行也通到这儿。
     *
     * 与工作区那一条同一个道理：一个页面、两个入口，所以只留一个路由。
     */
    data object Mcp : Route

    /**
     * 定时任务（D545）：入口在「工具与工作区」。
     *
     * 放在工具那一组而不是应用设置：它跟托管、工作区是同一类事——
     * "这个应用会自己动"，而应用设置那一页管的是"怎么生成、怎么显示"。
     */
    data object Schedule : Route

    /**
     * 代码托管（D549）：GitHub / Codeberg 的令牌与网关。
     *
     * 放在「工具与工作区」而不是应用设置：它与定时任务同一类——
     * "这个应用会替你做什么事"。应用设置那一页管的是"怎么生成、怎么显示"。
     */
    data object Forge : Route

    /** 一台 MCP 服务器的编辑页（D505）：`id == null` = 新建。 */
    data class McpEdit(val id: String?) : Route

    /** 工作区（D234）：列 / 新建 / 改名 / 删除。入口在「工具与工作区」里。 */
    data object Workspace : Route

    /**
     * 一个工作区的文件与工具（D392）：文件页签 / 工具页签。
     *
     * **一个页面、两个入口**：设置 → 工具与工作区 → 工作区 → 这一个，
     * 以及聊天页工具菜单那一行的 ⚙。两条路打开的是同一屏，所以只留一个路由——
     * 两个路由指同一个页面，返回栈会变得说不清（同一屏在栈上有两个名字）。
     *
     * 返回去哪由**进来时压了几层**决定，不由这个路由决定：
     * 从设置进来，栈里本来就有中间两层，返回自然回工作区列表；
     * 从聊天页进来只压一层，返回直接回聊天页。
     */
    data class WorkspaceFiles(val id: String) : Route

    /** 终端（D395）：命令回显式，起点是工作区。 */
    data class Terminal(val workspaceId: String) : Route

    /** 安全（0.17g）：两颗总开关 + 规则组（主项与子项）。入口在设置根页。 */
    data object Security : Route

    /** 内置规则清单（D329）：十组 79 条，只读。入口在安全页。 */
    data object ShellRules : Route

    /** 语音服务（0.17b）：歌唱声库的装/选/删。 */
    data object Voice : Route

    /** 网络代理（D226）：开关 / 类型 / 地址 / 凭证 / 绕过。入口在设置根页。 */
    data object Proxy : Route

    /** 世界书（D281）：册 → 条目两级。入口在设置根页。 */
    data object Lorebook : Route

    /** 助手列表页（D174）。点铅笔进编辑页。 */
    data object Assistant : Route

    /** 单个助手的编辑页（D176）：名字 / 子 AGENT / 删除。**整页**，不是弹窗。 */
    data class AssistantEdit(val id: String) : Route

    /** 一条提示词的编辑页（D514）：按 id 打开（`compress.draft` 这一类）。 */
    data class PromptEdit(val id: String) : Route

    /** 一条消息的手动块编辑器（D177）：正文 / 思考 / 工具参数。 */
    data class MessageEdit(val sessionId: String, val messageId: String) : Route

    /** 提示词只读页。以后编辑页同样从设置 push 进来。 */
    /** 供应商列表（D157）。编辑页、模型表都从这一页 push 进去。 */
    data object Provider : Route

    /** 供应商编辑页。`id == null` = 新建（页面自己先定下 id，保存两次也只会有一份）。 */
    /**
     * 供应商编辑页。`focusModel`（D209）：从模型选择器长按进来时，直接打开这个模型的编辑页。
     *
     * 为什么不单独开一条"模型编辑"路由：模型是**供应商草稿的一部分**，
     * 拆成路由就有两个写者（模型页直接落库 / 供应商页按「保存」），谁后按谁赢。
     */
    data class ProviderEdit(val id: String?, val focusModel: String? = null) : Route

    /** 多 Key 管理（D302）：压在供应商编辑页上面，返回一次回编辑页，不会跳到列表。 */
    data class ProviderKeys(val id: String) : Route

    data object Prompts : Route

    /** 预设列表（0.14t / D178）：四态徽标 + 逐条编辑。 */
    data object Preset : Route

    /** 一份预设的整页编辑：正文可改，`base_version` 只显示不可改。 */
    data class PresetEdit(val id: String) : Route

    /** 日志索引页：三种通道各一行，右上角齿轮进设置。 */
    data object Logs : Route

    /** 公式排版探针（D586）：阶段 4 接入前的一次性验证页。 */
    data object MathProbe : Route

    /** 单个日志通道的子页：查看 / 复制 / 导出 / 清除。 */
    data class LogChannel(val kind: LogKind) : Route

    /** 日志设置页：三种通道各自的开关与上限。 */
    data object LogSettings : Route

    /** 开源许可索引：本项目许可 / 第三方声明 / LICENSES/ 下各份全文。 */
    data object Licenses : Route

    /** 单份许可全文。 */
    data class LicenseDocRoute(val doc: LicenseDoc) : Route
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 日志开关必须在**第一行日志之前**就读到，所以放在最前。
        NLog.init(this)
        // 窗口底色 + 状态栏底色 + 系统栏图标深浅：这三件必须在第一帧之前一次做完，
        // 否则冷启动会先闪一帧错色（浅色主题闪黑、深色主题闪白图标）。
        // **edge-to-edge**（D416）：状态栏那块区域要由应用自己画，才能做到
        // "抽屉那半是白的、聊天页那半是暗的"。不开的话那一块永远是一整条窗口底色。
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBars(window, dark = ThemeStore.isDarkNow(this))
        // alias 启动时 componentName 是那个 alias，不是 MainActivity。
        // 这条日志同时回答两件事：入口是不是别名、现在生效的是哪一个图标。
        NLog.i("App", "启动入口：$componentName")
        NLog.i("Start", "onCreate 进程起 +${sinceProcessStartMs()}ms")

        // 开库闸（D452）：**抢在一切读库之前**把库开一次、把结构级问题收下。
        //
        // 为什么不在界面里等它：读库的地方有七八处（助手列表、会话列表、草稿、置顶…），
        // 它们各自 `open` 一次，谁先谁后不确定。等某个页面发现"打不开"再弹窗，
        // 那时屏幕上的已经是"列表是空的"——用户会以为数据没了。
        // 这里在 `setContent` 之前就起，第一条查询要等它的结论（`StorageGate.ensure` 那把锁）。
        // 导入的数据库要在这里换进去（D471）：**必须在开库闸之前**，因为那一刻
        // 还没有任何人打开库，删旧库 + rename 是最干净的。晚一步就会碰上正在写的
        // `-wal` / `-shm`，换出来的库读的是另一份页。
        // 缓存里的中间产物先扫掉（D479 / 计划 §B.5）：`nmoi-restore-*` 是解开的
        // 备份包（聊天记录与密钥的明文副本），页面被杀时没人跑 `finally`。
        // **在换库之前**：换库那一步只看 `filesDir`，与缓存无关。
        val swept = BackupImport.sweepCache(cacheDir)
        if (swept > 0) NLog.i("Storage", "清掉了 $swept 个上次没删干净的中间目录")
        val restored = BackupImport.applyPendingDatabase(filesDir, applicationContext)
        if (restored != null) NLog.i("Storage", restored)
        val databaseFile = File(filesDir, "nmoi.db").absolutePath
        val gateStart = Start.now()
        CoroutineScope(Dispatchers.IO).launch {
            StorageGate.ensure(databaseFile)
            Start.mark("开库闸", gateStart)
            // 导入换库之后，旧库先留在 `nmoi.db.restore-previous`（D471）。
            // **只有闸放行才删**：新库打不开时（Blocked / Failed）那一份是唯一能回去的。
            if (StorageGate.phase == StorageGate.Phase.Ready) {
                BackupImport.confirmRestoredDatabase(filesDir)
            }
        }

        setContent {
            val context = LocalContext.current
            // 把窗口钉在屏幕的最高刷新率上（D360）：不申请的时候系统只给 60，
            // 于是"同一个列表两个帧率"。设一次，不跟着手势开关。
            PinHighRefreshRate()
            // 定时任务重挂（D545）：`AlarmManager` 的闹钟会丢（重启、被系统清掉、
            // 用户强停），进程每次起来都对一遍。**同步做**：它只读一次 prefs 挂一个闹钟，
            // 几十毫秒，而"晚一点再挂"意味着这段时间里到点的那条不会响。
            LaunchedEffect(Unit) {
                runCatching { ScheduleAlarms.ensureScheduled(context) }
                    .onFailure { NLog.w("Schedule", "重挂失败：${it.message}") }
            }
            // 首帧的判据（D359）：不是"组合跑完了"，是"这一帧真的画了"。
            LaunchedEffect(Unit) {
                androidx.compose.runtime.withFrameNanos { }
                NLog.i("Start", "首帧 进程起 +${sinceProcessStartMs()}ms")
            }
            // 后台预热（D351）：首屏先跑起来，两秒之后再让**一条**后台线程去解析那几个
            // 大而不可变的资源（现在只有模型快照：1.2 MB JSON，几百毫秒）。
            // 一次一种、单条线程：启动那一帧最缺的是 CPU，预热跟它抢就会变成"启动卡一下"。
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(2_000)
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val from = Start.now()
                    com.nmoi.agent.ui.ModelSnapshot.warm(context)
                    Start.mark("预热模型快照", from)
                }
            }
            // 主题必须在第一帧之前定：跟随系统时要读当下的系统配置（用户切系统主题会触发重组）。
            var themeMode by remember { mutableStateOf(ThemeStore.load(context)) }
            // 主题色（D516）：与模式同一层。换一次要整棵树重新取色，所以它是组合状态，
            // 不是"哪一页自己去读偏好"——各页自己读的话，换完只有当前那一页变色。
            var accent by remember { mutableStateOf(ThemeStore.accent(context)) }
            val dark = ThemeStore.isDark(themeMode)
            // 主题运行中切换时，系统栏图标要跟着改（浅底配深图标）。
            // 代理配置要在第一次发请求之前推给原生层：重启后不推，请求就是直连的。
            LaunchedEffect(Unit) {
                val proxyFrom = Start.now()
                ProxyRepository.apply(context).onFailure {
                    NLog.w("Proxy", "启动时应用代理失败：${it.message}")
                }
                // 容器那一侧要跟着起来：端点不重启，容器里的新连接就直连了。
                ProxyContainer.sync(context).onFailure {
                    NLog.w("Proxy", "启动时容器接线失败：${it.message}")
                }
                Start.mark("代理接线", proxyFrom)
            }
            // 抽屉挂在最外层：任何页面都能滑出来，而不是只有聊天页有。
            // 声明在这里（而不是更下面）：状态栏压暗要读它。
            var drawerOpen by remember { mutableStateOf(false) }
            // 路由栈：返回 = 回上一级。子页面以后（模型详情、世界书编辑…）同样只需 push，
            // 不用每页各写一个返回逻辑。根是聊天页，它不接管返回键。
            var backStack by remember {
                mutableStateOf(listOf<Route>(Route.Chat(NEW_CHAT_TITLE, null)))
            }
            val route = backStack.last()
            // 抽屉只在**聊天页**真正看得见：别的路由压在它上面（`contentAboveDrawer`），
            // 那半屏的白跟遮罩都被盖住了。所以状态栏的取色只在聊天页跟着抽屉走（D421）——
            // 以前不分路由，只要抽屉还开着（从抽屉进设置页时它不收回），
            // 设置页的状态栏就还按抽屉的白算，跟页面对不上。
            val drawerVisible = drawerOpen && route is Route.Chat
            // 状态栏那一块（D416）：edge-to-edge 之后它是应用自己画的。
            // 抽屉开着时左边那半是抽屉的白，所以图标要按"白底用深色图标"来定——
            // 这就是之前"状态栏和背景不适合"的根源：那时按主题算，浅色主题下拉出抽屉，
            // 底色暗了图标还是深色。
            SystemBarsForTheme(
                dark = dark,
                dim = if (drawerVisible) 0.60f else 0f,
                // 抽屉宽 300dp 上下，屏幕普遍 390dp 宽 → 覆盖过半，按抽屉底色算。
                drawerCoverage = if (drawerVisible) 1f else 0f,
            )
            NMoiTheme(dark = dark, accent = accent) {
                // 库没通过校验那一屏（D452）：整窗盖住，不能点外面关掉。
                // 摆在最外层，所以不管底下是哪一页、加载到什么程度，它都在最上面。
                if (StorageGate.phase == StorageGate.Phase.Blocked) {
                    StorageBlockedScreen(databasePath = File(filesDir, "nmoi.db").absolutePath)
                }
                var iconChoice by remember { mutableStateOf(AppIconSwitcher.load(context)) }
                var iconWarning by remember { mutableStateOf<String?>(null) }
                // 日志摘要给设置索引页那一行用；三种通道各自的开关在「日志 → 齿轮」里。
                val logSummary = "3 通道 · 调试" + if (NLog.isEnabled(LogKind.Debug)) "开" else "关"
                // 隔离环境装没装：设置索引页那一行要写实话，所以每次换页现读一次 state.json。
                val envirStatus by produceState(initialValue = "", route) {
                    val from = Start.now()
                    value = withContext(Dispatchers.IO) {
                        when (EnvirRepository.installed(context)?.health) {
                            null -> ""
                            EnvirRepository.Health.NeedsRepair -> "环境需修复"
                            else -> "环境已装"
                        }
                    }
                    Start.mark("环境状态", from)
                }
                // 抽屉挂在最外层：任何页面都能滑出来，而不是只有聊天页有。

                val nativeStatus = remember {
                    // 第一次碰 NativeBridge 就是 `System.loadLibrary`：算在启动账上（D359）。
                    val from = Start.now()
                    val status = NativeBridge.status()
                    Start.mark("原生层状态", from)
                    status
                }
                val databasePath = remember { File(filesDir, "nmoi.db").absolutePath }
                // 闸放行 / 修好之后要重读（D452）：那一刻之前所有列表都各自失败过一次，
                // 不重读就会停在"空列表 + 一句错"上，看着像库是空的。
                val gateEpoch = StorageGate.epoch
                // 建了会话之后要让抽屉重读：produceState 只有 key 变了才会重跑。
                var listReload by remember { mutableStateOf(0) }
                // "编辑消息"存完之后让消息区重读（铁律 ①：以库里那份为准）。
                var messageReload by remember { mutableStateOf(0) }
                /** 启动对账的结论（D435）：一行字，给设置页看。空 = 还没跑完。 */
                var startupReport by remember { mutableStateOf("") }
                // 当前助手（D174）：抽屉里的列表和"新建会话归谁"都看它。
                // 它跟着 `listReload` 重读——切了助手就是一次列表刷新。
                val assistantList by produceState<AssistantList?>(
                    initialValue = null,
                    listReload,
                    gateEpoch,
                ) {
                    val from = Start.now()
                    value = withContext(Dispatchers.IO) {
                        // 默认助手是"第一次启动自带的那一个"：少了它，归在 default 的会话就没有家。
                        // 补写与列表**一次开库**（D359）：两次就是两次 open，各 500 ms 上下。
                        AssistantRepository.ensureDefaultThenList(databasePath).getOrNull()
                    }
                    Start.mark("助手列表", from)
                }
                val activeAssistantId = assistantList?.activeId ?: AssistantRepository.DEFAULT_ID
                // 启动对账（D435）：**先加载供应商与模型，再清跟着模型走的设置**。
                // 顺序不能反——读失败被当成"一个模型都没有"，那一次启动就会把用户设过的
                // 思考强度全清掉（`ModelPrefs.prune` 的 alive 是空集），而且不报任何异常。
                // 它不阻塞首屏：在 IO 上跑，结论只进日志与设置页那行提示。
                LaunchedEffect(Unit) {
                    val from = Start.now()
                    val report = StartupCheck.run(context, databasePath)
                    startupReport = report.summary()
                    Start.mark("启动对账", from)
                }
                // 开库和列表读盘都碰磁盘，不许在主线程上做。
                val snapshot by produceState<ConversationSnapshot?>(
                    initialValue = null,
                    listReload,
                    activeAssistantId,
                    gateEpoch,
                ) {
                    val from = Start.now()
                    value = withContext(Dispatchers.IO) {
                        ConversationRepository.load(databasePath, activeAssistantId)
                    }
                    Start.mark("会话列表", from)
                }

                // 草稿标记（0.15b）与置顶顺序（0.15d）。
                //
                // 抽屉现在是**常驻组合**的（D266：只有一份，开合只移动它），关着的时候
                // 也会被排一次——所以这里不能"没开就给空列表"。以前只在 `drawerOpen` 时读，
                // 于是滑动呼出（松手才 open）时列表先按"没有置顶"排，松手那一刻两条置顶
                // 跳到最上面（2026-11-06 真机）。跟着 `listReload` 读，开与不开都是同一份。
                val pinnedIds by produceState(
                    initialValue = emptyList<String>(),
                    drawerOpen, listReload,
                ) {
                    value = withContext(Dispatchers.IO) {
                        ConversationRepository.pinned(databasePath).getOrDefault(emptyList())
                    }
                }

                val drafts by produceState(
                    initialValue = emptyMap<String, String>(),
                    drawerOpen, listReload,
                ) {
                    value = withContext(Dispatchers.IO) { DraftStore.all(context) }
                }

                // 返回键优先级（0.15j / D184）：浮层 → 选择模式 → 页面栈 → 抽屉 → 退出。
                // Compose 里**后注册的优先**，所以抽屉这一条要先注册：
                // 从抽屉进的设置页按返回，先回聊天页（抽屉还开着），再按一次才收抽屉。
                BackHandler(enabled = drawerOpen) { drawerOpen = false }
                // 只在栈深 > 1 时接管：根页面按返回应当退出应用，
                // 而不是被我们拦下来变成"什么都不发生"。全局只注册这一处，子页面不各自注册。
                BackHandler(enabled = backStack.size > 1) {
                    backStack = backStack.dropLast(1)
                }

                // D125 的"无感建会话"：路由原地换掉（栈深不变），页面不重建、不闪。
                // 返回 null = 建不出来，调用方负责把原因写在界面上，不静默丢字。
                // 空白会话里拨的工作区（用户 2026-11-10）：还没落库，先放在内存里。
                // 落库的那一刻写进去；切走就丢，再开一个空白会话回到初始态。
                var draftWorkspace by remember { mutableStateOf<String?>(null) }
                val ensureSession: suspend () -> String? = {
                    val created = withContext(Dispatchers.IO) {
                        // 会话归**当前助手**：界面上看到的是哪个，建出来的就归哪个（D174）。
                        ConversationRepository.create(
                            databasePath,
                            NEW_CHAT_TITLE,
                            AssistantRepository.active(databasePath).getOrNull()?.id
                                ?: AssistantRepository.DEFAULT_ID,
                        )
                    }
                    created.fold(
                        onSuccess = { id ->
                            listReload += 1
                            backStack = backStack.dropLast(1) + Route.Chat(NEW_CHAT_TITLE, id)
                            val pending = draftWorkspace
                            if (pending != null) {
                                draftWorkspace = null
                                withContext(Dispatchers.IO) {
                                    ConversationRepository.setWorkspace(databasePath, id, pending)
                                }
                            }
                            id
                        },
                        onFailure = {
                            NLog.w("Storage", "首次存消息时建会话失败：${it.message}")
                            null
                        },
                    )
                }

                // 切助手 / 新建助手 / 移动会话（D174）：三个动作都要落库，然后让抽屉重读。
                val scope = rememberCoroutineScope()
                // 抽屉顶部（底部提示行）那一句话：复制这种"外面才算出条数"的动作要有回话，
                // 不然用户只能翻列表自己确认，而列表里两条长得一样。
                var drawerNotice by remember { mutableStateOf<String?>(null) }
                ConversationDrawer(
                    open = drawerOpen,
                    databasePath = databasePath,
                    rows = snapshot?.rows.orEmpty(),
                    currentId = (route as? Route.Chat)?.sessionId,
                    assistants = assistantList?.rows.orEmpty(),
                    activeAssistantId = activeAssistantId,
                    // 只有聊天页能从边缘拖出抽屉；子页面上不认这个手势。
                    canOpenByDrag = route is Route.Chat,
                    drafts = drafts,
                    pinnedIds = pinnedIds,
                    // 抽屉里给"正在跑"的会话加一行小字（多会话并发之后才有意义）。
                    runningIds = TurnRunner.running.collectAsState().value,
                    onTogglePin = { row ->
                        scope.launch {
                            val next = if (row.id in pinnedIds) {
                                pinnedIds - row.id
                            } else {
                                pinnedIds + row.id
                            }
                            withContext(Dispatchers.IO) {
                                ConversationRepository.setPinned(databasePath, next)
                            }.onFailure { NLog.w("Storage", "置顶失败：${it.message}") }
                            listReload += 1
                        }
                    },
                    onRename = { row, title ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                ConversationRepository.rename(databasePath, row.id, title)
                            }.onFailure { NLog.w("Storage", "改名失败：${it.message}") }
                            listReload += 1
                        }
                    },
                    onDelete = { row ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                ConversationRepository.delete(databasePath, row.id, this@MainActivity)
                            }.onFailure { NLog.w("Storage", "删会话失败：${it.message}") }
                            // 删掉的正是开着的那个：回空白会话，别停在一个不存在的会话里。
                            if ((route as? Route.Chat)?.sessionId == row.id) {
                                backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                            }
                            // 置顶数组里也要把它摘掉，否则 settings 里留着一个界面上不存在的 id。
                            if (row.id in pinnedIds) {
                                withContext(Dispatchers.IO) {
                                    ConversationRepository.setPinned(databasePath, pinnedIds - row.id)
                                }
                            }
                            listReload += 1
                        }
                    },
                    notice = drawerNotice,
                    onCopy = { row ->
                        scope.launch {
                            val title = row.title.ifBlank { "会话" }
                            withContext(Dispatchers.IO) {
                                ConversationRepository.copy(databasePath, row.id, "$title 副本")
                            }.fold(
                                onSuccess = { result ->
                                    NLog.i("Storage", "复制会话成功：${result.messages} 条 → ${result.sessionId}")
                                    drawerNotice = "已复制 ${result.messages} 条到「$title 副本」"
                                    listReload += 1
                                },
                                onFailure = {
                                    NLog.w("Storage", "复制会话失败：${it.message}")
                                    drawerNotice = "复制失败：${it.message}"
                                },
                            )
                        }
                    },
                    onPinMany = { chosen ->
                        scope.launch {
                            // 与抽屉里那颗按钮的文案用同一个判断，不然"写着置顶、结果是取消"。
                            val next = ConversationSelection.pinAfterToggle(pinnedIds, chosen)
                            withContext(Dispatchers.IO) {
                                ConversationRepository.setPinned(databasePath, next)
                            }.onFailure { NLog.w("Storage", "批量置顶失败：${it.message}") }
                            listReload += 1
                        }
                    },
                    onMoveMany = { chosen, assistantId ->
                        scope.launch {
                            var moved = 0
                            for (row in chosen) {
                                withContext(Dispatchers.IO) {
                                    ConversationRepository.move(databasePath, row.id, assistantId)
                                }.onSuccess { moved += 1 }
                                    .onFailure { NLog.w("Storage", "移动 ${row.id} 失败：${it.message}") }
                            }
                            // 开着的那个被移走了：它已经不属于当前助手，留着就再也从列表里进不去。
                            if (chosen.any { it.id == (route as? Route.Chat)?.sessionId }) {
                                backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                            }
                            drawerNotice = "已移动 $moved 条"
                            listReload += 1
                        }
                    },
                    onDeleteMany = { chosen ->
                        scope.launch {
                            // 一次开库、一次事务（D354）：挨个调 delete 会让每个会话
                            // 各付一次 open 的代价（quick_check + L3 全表扫）。
                            val ids = chosen.map { it.id }
                            var deleted = 0
                            withContext(Dispatchers.IO) {
                                ConversationRepository.deleteMany(databasePath, ids, this@MainActivity)
                            }.fold(
                                onSuccess = { deleted = it },
                                onFailure = { NLog.w("Storage", "批量删会话失败：${it.message}") },
                            )
                            // 置顶数组里一次摘干净，别留下界面上已经不存在的 id。
                            val gone = ids.toSet()
                            val stillPinned = pinnedIds.filterNot { it in gone }
                            if (stillPinned != pinnedIds) {
                                withContext(Dispatchers.IO) {
                                    ConversationRepository.setPinned(databasePath, stillPinned)
                                }
                            }
                            if (chosen.any { it.id == (route as? Route.Chat)?.sessionId }) {
                                backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                            }
                            drawerNotice = "已删除 $deleted 个会话"
                            listReload += 1
                        }
                    },
                    onSwitchAssistant = { id ->
                        scope.launch {
                            withContext(Dispatchers.IO) { AssistantRepository.setActive(databasePath, id) }
                                .onFailure { NLog.w("Storage", "切助手失败：${it.message}") }
                            listReload += 1
                            // 换了助手就回一个空白会话：留在上一个助手的会话里，
                            // 输入框里的下一句会发给"看着不像它"的那个助手。
                            backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                        }
                    },
                    onNewAssistant = {
                        scope.launch {
                            val created = withContext(Dispatchers.IO) {
                                // 复制当前助手的那套配置（模型/参数/思考档位），不复制会话。
                                val base = AssistantRepository.active(databasePath).getOrNull()
                                    ?: AssistantEntry()
                                val all = AssistantRepository.list(databasePath).getOrNull()
                                val name = "助手 ${(all?.rows?.size ?: 1) + 1}"
                                val entry = base.copy(
                                    id = AssistantRepository.newId(),
                                    name = name,
                                )
                                AssistantRepository.save(databasePath, entry)
                                    .map { entry.id }
                            }
                            created.fold(
                                onSuccess = { id ->
                                    withContext(Dispatchers.IO) {
                                        AssistantRepository.setActive(databasePath, id)
                                    }
                                    listReload += 1
                                    backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                                },
                                onFailure = { NLog.w("Storage", "新建助手失败：${it.message}") },
                            )
                        }
                    },
                    onEditAssistant = { entry ->
                        // 铅笔 → 这个助手的编辑页（D176）：整页，改名/子 AGENT/删除都在那儿。
                        NLog.i("Storage", "打开助手编辑页（${entry.id}）")
                        backStack = backStack + Route.AssistantEdit(entry.id)
                    },
                    onMoveConversation = { row, targetAssistant ->
                        scope.launch {
                            val moved = withContext(Dispatchers.IO) {
                                ConversationRepository.move(databasePath, row.id, targetAssistant)
                            }
                            moved.fold(
                                onSuccess = {
                                    listReload += 1
                                    // 挪走的那条如果正开着，回到空白会话：
                                    // 继续留在里面的话，下一句会写进"别的助手的会话"。
                                    if ((route as? Route.Chat)?.sessionId == row.id) {
                                        backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                                    }
                                },
                                onFailure = { NLog.w("Storage", "移动会话失败：${it.message}") },
                            )
                        }
                    },
                    onOpen = { drawerOpen = true },
                    // 子页面要压在抽屉上面（0.15j ①）：层级 = 聊天页(0) < 抽屉(1) < 子页面(2)。
                    contentAboveDrawer = route !is Route.Chat,
                    onOpenConversation = { picked ->
                        drawerOpen = false
                        draftWorkspace = null
                        backStack = listOf(Route.Chat(picked.title, picked.id.ifEmpty { null }))
                    },
                    // 从抽屉进设置页：**不收回抽屉**（0.15j ②）。页面压在抽屉上面，
                    // 返回聊天页时它还在，再按一次返回（或点遮罩）才收。
                    onOpenSettings = { backStack = backStack + Route.Settings },
                    onClose = { drawerOpen = false },
                ) {
                    // 页面宿主（D346）：这一页要是连第一帧都没画出来，2.5 秒后给「重试 / 返回」。
                    // 抓不到的东西写在 PageHost 的注释里：组合异常会崩、主线程死锁救不了。
                    PageHost(
                        pageKey = routeKeyOf(route),
                        preview = previewable(route),
                        waitsForData = waitsForData(route),
                        onLeave = { if (backStack.size > 1) backStack = backStack.dropLast(1) },
                    ) {
                    when (route) {
                        is Route.Chat -> ChatScreen(
                            title = route.title,
                            sessionId = route.sessionId,
                            // 抽屉打开时要让输入框失焦并收键盘（D139），所以把状态传下去。
                            drawerOpen = drawerOpen,
                            onOpenDrawer = { drawerOpen = true },
                            onCreateSession = ensureSession,
                            draftWorkspace = draftWorkspace,
                            onDraftWorkspace = { draftWorkspace = it },
                            onEditMessage = { messageId ->
                                val sessionId = (route as? Route.Chat)?.sessionId
                                if (sessionId == null) {
                                    NLog.w("Edit", "还没有会话，编辑消息无处可落")
                                } else {
                                    backStack = backStack + Route.MessageEdit(sessionId, messageId)
                                }
                            },
                            // 切了助手要让聊天页顶部跟着换模型（D174）。
                            assistantKey = listReload,
                            externalReload = messageReload,
                            // 文件页 / 终端 / 环境：都从工具菜单进（D401），
                            // 起点是菜单里点的那一个工作区。
                            onOpenFiles = { id -> backStack = backStack + Route.WorkspaceFiles(id) },
                            onOpenTerminal = { id -> backStack = backStack + Route.Terminal(id) },
                            onOpenEnvir = { backStack = backStack + Route.Envir },
                            // MCP（D505）：工具面板那一组装在列表页里，也直接通到某一台的编辑页。
                            // 两条都只压一层，返回一次回聊天页。
                            onOpenMcp = { backStack = backStack + Route.Mcp },
                            onOpenMcpEdit = { id -> backStack = backStack + Route.McpEdit(id) },
                            // 分叉（D512）：**压一层**，不替换栈底。返回一次回到原来那条会话，
                            // 两个走向可以对着看——那正是"分支"的用处。
                            onOpenBranch = { id, title -> backStack = backStack + Route.Chat(title, id) },
                            // 技能（D444）：与设置 → 应用设置 → 技能是同一屏，
                            // 所以只压一层，返回直接回聊天页。
                            onOpenSkills = { backStack = backStack + Route.Skills },
                            // 从聊天页进工作区那一页：**只压一层**。
                            //
                            // 之前这里塞了三层（工具与工作区 → 工作区列表 → 工作区），
                            // 于是从聊天页点进去要按三次返回才回得来。中间那两层是
                            // "从设置页走下去"的路径，不是用户这次走过的路径——
                            // 返回栈记的是走过的路，不是可能的路。
                            onOpenWorkspacePage = { id ->
                                backStack = backStack + Route.WorkspaceFiles(id)
                            },
                            onNewChat = {
                                // 已经是空白会话就不用再开一个：那只是把用户刚打的字清掉。
                                if (route.sessionId != null) {
                                    draftWorkspace = null
                                    backStack = listOf(Route.Chat(NEW_CHAT_TITLE, null))
                                }
                            },
                            // 长按模型 / 供应商组头 → 去改它（D209）。
                            // 页面压在抽屉之上（contentAboveDrawer），返回一次就回到聊天页。
                            onEditModel = { providerId, modelId ->
                                backStack = backStack + Route.ProviderEdit(providerId, modelId)
                            },
                            onEditProvider = { providerId ->
                                backStack = backStack + Route.ProviderEdit(providerId)
                            },
                            // 自动起名（D306）：库已经改了，这里把路由与侧边栏一起刷新。
                            onRenamed = { newTitle ->
                                val current = backStack.lastOrNull()
                                if (current is Route.Chat) {
                                    backStack = backStack.dropLast(1) + Route.Chat(newTitle, current.sessionId)
                                }
                                listReload += 1
                            },
                            defaultTitle = NEW_CHAT_TITLE,
                        )

                        Route.Provider -> ProviderListScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                            onCreate = { backStack = backStack + Route.ProviderEdit(null) },
                            onOpen = { id -> backStack = backStack + Route.ProviderEdit(id) },
                        )

                        is Route.ProviderEdit -> ProviderEditScreen(
                            providerId = route.id,
                            focusModelId = route.focusModel,
                            onBack = { backStack = backStack.dropLast(1) },
                            // 删掉了就退回列表：留在编辑页会编辑一份已经不存在的配置。
                            onDeleted = { backStack = backStack.dropLast(1) },
                            onOpenKeys = { providerId ->
                                backStack = backStack + Route.ProviderKeys(providerId)
                            },
                        )

                        is Route.ProviderKeys -> KeyPoolScreen(
                            context = applicationContext,
                            providerId = route.id,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        is Route.PromptEdit -> PromptEditScreen(
                            promptId = route.id,
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Prompts -> PromptsScreen(
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                            onOpen = { id -> backStack = backStack + Route.PromptEdit(id) },
                        )

                        Route.Preset -> PresetScreen(
                            context = applicationContext,
                            databasePath = remember { File(filesDir, "nmoi.db").absolutePath },
                            reloadKey = messageReload,
                            onOpen = { id -> backStack = backStack + Route.PresetEdit(id) },
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        is Route.PresetEdit -> PresetEditScreen(
                            context = applicationContext,
                            databasePath = remember { File(filesDir, "nmoi.db").absolutePath },
                            presetId = route.id,
                            reloadKey = messageReload,
                            onBack = { backStack = backStack.dropLast(1) },
                            // 存完让列表与请求都重读：四态是算出来的，不重读就还是旧徽标。
                            onSaved = { messageReload += 1 },
                        )

                        Route.Logs -> LogListScreen(
                            onOpen = { kind -> backStack = backStack + Route.LogChannel(kind) },
                            onOpenSettings = { backStack = backStack + Route.LogSettings },
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        is Route.LogChannel -> LogChannelScreen(
                            kind = route.kind,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.LogSettings -> LogSettingsScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.MathProbe -> MathProbeScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Licenses -> LicensesScreen(
                            onOpenDoc = { doc -> backStack = backStack + Route.LicenseDocRoute(doc) },
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        is Route.LicenseDocRoute -> LicenseDocScreen(
                            doc = route.doc,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Envir -> EnvirScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Mcp -> McpScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                            onOpen = { id -> backStack = backStack + Route.McpEdit(id) },
                        )

                        is Route.McpEdit -> McpEditScreen(
                            serverId = route.id,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Voice -> VoiceScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Security -> SecurityScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                            onOpenRules = { backStack = backStack + Route.ShellRules },
                        )

                        Route.ShellRules -> ShellRulesScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Workspace -> WorkspaceScreen(
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                            onOpenFiles = { id -> backStack = backStack + Route.WorkspaceFiles(id) },
                        )

                        is Route.Terminal -> {
                            val ws = remember(route.workspaceId) {
                                com.nmoi.agent.ui.WorkspaceRepository.resolve(context, route.workspaceId)
                            }
                            com.nmoi.agent.ui.Terminal.TerminalScreen(
                                workspaceId = ws.id,
                                workspacePath = ws.dir.absolutePath,
                                onBack = { backStack = backStack.dropLast(1) },
                            )
                        }

                        is Route.WorkspaceFiles -> {
                            val ws = remember(route.id) {
                                com.nmoi.agent.ui.WorkspaceRepository.resolve(context, route.id)
                            }
                            com.nmoi.agent.ui.Files.WorkspaceFilesScreen(
                                root = ws.dir,
                                workspaceId = ws.id,
                                title = ws.name,
                                onBack = { backStack = backStack.dropLast(1) },
                            )
                        }

                        Route.Assistant -> AssistantScreen(
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                            // 铅笔 / 新建之后都进编辑页：整页，不是弹窗。
                            onEdit = { id -> backStack = backStack + Route.AssistantEdit(id) },
                            // 助手动了（切/名/删）：抽屉与聊天页都要重读。
                            onChanged = { listReload += 1 },
                        )

                        is Route.MessageEdit -> MessageEditScreen(
                            databasePath = databasePath,
                            sessionId = route.sessionId,
                            messageId = route.messageId,
                            onBack = { backStack = backStack.dropLast(1) },
                            // 存完只加一次计数：编辑页自己会 `onBack()`，这里再弹一次就多退一级。
                            onSaved = { messageReload += 1 },
                        )

                        is Route.AssistantEdit -> AssistantEditScreen(
                            databasePath = databasePath,
                            assistantId = route.id,
                            onBack = { backStack = backStack.dropLast(1) },
                            onChanged = { listReload += 1 },
                        )

                        Route.Proxy -> ProxyScreen(onBack = { backStack = backStack.dropLast(1) })

                        Route.Lorebook -> LorebookScreen(
                            context = context,
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        // 右侧那一列摘要已经去掉（D485）：十行里有六行被截成带省略号的半句。
                        // 摘要的来源（iconChoice / logSummary / envirStatus / AppSettings.summary /
                        // BackupContent.load）仍在别处用得到，这里只是不再往这一屏递。
                        Route.Settings -> SettingsIndexScreen(
                            onOpen = { group ->
                                backStack = backStack + when (group) {
                                    SettingsGroup.Providers -> Route.Provider
                                    SettingsGroup.Assistants -> Route.Assistant
                                    SettingsGroup.Lorebook -> Route.Lorebook
                                    SettingsGroup.Proxy -> Route.Proxy
                                    SettingsGroup.Security -> Route.Security
                                    // 备份&恢复是一个独立路由：它自己下面还挂着
                                    // 内容清单那一页（D475）。挂在分组下面的话，
                                    // `SettingsGroupRoute` 那一层还得再分一次。
                                    SettingsGroup.Backup -> Route.Backup
                                    else -> Route.SettingsGroupRoute(group)
                                }
                            },
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.StorageIssues -> StorageIssuesScreen(
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.BackupContent -> BackupContentScreen(
                            context = context,
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Backup -> BackupScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                            onOpenContent = { backStack = backStack + Route.BackupContent },
                            onOpenOtherApps = { backStack = backStack + Route.OtherAppImport },
                        )

                        Route.OtherAppImport -> OtherAppImportScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Skills -> SkillsScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Schedule -> ScheduleScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Forge -> ForgeScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        Route.Tokenizers -> TokenizerProfilesScreen(
                            onBack = { backStack = backStack.dropLast(1) },
                        )

                        is Route.StorageDetail -> StorageDetailScreen(
                            kind = route.kind,
                            databasePath = databasePath,
                            onBack = { backStack = backStack.dropLast(1) },
                            // 「日志」那一页的三张卡点「查看」时进已有的通道页：
                            // 那里有查看/复制/导出/清除四个动作，不在存储页重写一个查看器。
                            onOpenLog = { logKind -> backStack = backStack + Route.LogChannel(logKind) },
                        )

                        is Route.SettingsGroupRoute -> when (val group = route.group) {
                            // 12 组各有真落点（6 组在根页转独立路由，6 组在这里）；
                            // 少一个不会有编译错，靠 `scripts/check_settings_groups.py` 对账。
                            // 应用设置（0.15m）：默认上下文窗口 + 重试是否留新版本。
                            SettingsGroup.App -> AppSettingsScreen(
                                context = context,
                                onBack = { backStack = backStack.dropLast(1) },
                                onOpenTokenizers = { backStack = backStack + Route.Tokenizers },
                                onOpenSkills = { backStack = backStack + Route.Skills },
                            )

                            SettingsGroup.Defaults -> ModelRolesScreen(
                                context = context,
                                databasePath = databasePath,
                                onOpenPrompts = { backStack = backStack + Route.Prompts },
                                onOpenPresets = { backStack = backStack + Route.Preset },
                                onBack = { backStack = backStack.dropLast(1) },
                            )

                            SettingsGroup.Appearance -> AppearanceScreen(
                                choice = iconChoice,
                                warning = iconWarning,
                                themeMode = themeMode,
                                darkTheme = dark,
                                accent = accent,
                                onAccentPick = { picked ->
                                    ThemeStore.saveAccent(context, picked)
                                    accent = picked
                                    NLog.i("Appearance", "主题色改成 ${picked.label}")
                                },
                                onThemePick = { mode ->
                                    ThemeStore.save(context, mode)
                                    themeMode = mode
                                    NLog.i("Appearance", "主题改成 ${mode.label}")
                                },
                                onPick = { picked ->
                                    if (AppIconSwitcher.apply(context, picked)) {
                                        iconChoice = picked
                                        iconWarning = null
                                    } else {
                                        iconWarning = "切换没生效，详情看 logcat（tag: NMoiIcon）"
                                    }
                                },
                                onBack = { backStack = backStack.dropLast(1) },
                            )

                            SettingsGroup.Tools -> ToolsScreen(
                                onBack = { backStack = backStack.dropLast(1) },
                                onOpenEnvir = { backStack = backStack + Route.Envir },
                                onOpenWorkspace = { backStack = backStack + Route.Workspace },
                                onOpenVoice = { backStack = backStack + Route.Voice },
                                onOpenMcp = { backStack = backStack + Route.Mcp },
                                onOpenSchedule = { backStack = backStack + Route.Schedule },
                                onOpenForge = { backStack = backStack + Route.Forge },
                            )

                            // 存储只管"清"（空间都被谁占了）；备份只管"搬"（带走 / 搬回来）。
                            // 以前备份挤在这一页最上面，用户想找备份得先想到"存储"——
                            // 那是最不像"备份"的一个词（D475）。
                            SettingsGroup.Storage -> StorageScreen(
                                onBack = { backStack = backStack.dropLast(1) },
                                onOpen = { kind -> backStack = backStack + Route.StorageDetail(kind) },
                            )

                            SettingsGroup.DebugAbout -> DebugScreen(
                                logSummary = logSummary,
                                nativeStatus = nativeStatus,
                                onOpenLogs = { backStack = backStack + Route.Logs },
                                onBack = { backStack = backStack.dropLast(1) },
                                startupReport = startupReport,
                                onOpenIssues = { backStack = backStack + Route.StorageIssues },
                                onOpenLicenses = { backStack = backStack + Route.Licenses },
                                onOpenMathProbe = { backStack = backStack + Route.MathProbe },
                            )

                            // 下面这 6 组**不该**走到这里：它们在设置根页那一层就被转成了
                            // 独立路由（供应商 / 助手 / 世界书 / 代理 / 安全 / 备份）。
                            // 但 `when` 要穷尽，所以给一个说人话的出口，而不是 `else -> {}`
                            // 那种一屏空白——空白会让人以为"设置坏了"。
                            //
                            // 这里原来是一个 `else -> GroupScreen(...)`。那个分支一次都进不去，
                            // 而 `GroupScreen` 自己也只会在 `Defaults` 时列出条目，
                            // `Defaults` 走的又是 `ModelRolesScreen`——整页等于死代码，
                            // 连带它那 4 条"待接"文案从来没有显示过。两样一起删了。
                            SettingsGroup.Providers,
                            SettingsGroup.Assistants,
                            SettingsGroup.Lorebook,
                            SettingsGroup.Security,
                            SettingsGroup.Proxy,
                            SettingsGroup.Backup,
                            -> RouteMismatchScreen(
                                group = group,
                                onBack = { backStack = backStack.dropLast(1) },
                            )
                        }
                    }
                    }

                }
            }
        }
    }

    private companion object {
        /** 空白会话的显示名。落库时也用它；改名是后面的事（等模型跑起来自动起名）。 */
        const val NEW_CHAT_TITLE = "新会话"
    }
}

/**
 * 换页判据（D346）：只按"哪一页 + 哪个对象"算。
 *
 * 不能拿 `route` 本身当 key：聊天页每自动改一次名就换一个 `Route.Chat` 实例，
 * 拿它当 key 会把整页重建一次——输入框里的字、滚动位置全没。
 */
/**
 * 哪些页面走预渲染（D348）。
 *
 * 用户 2026-11-18 划的范围：「聊天以外的界面，比如各种设置编辑页面，而不是聊天页内的
 * 那些消息相关」。所以只有聊天页排除在外——它第一帧最要紧的是输入框、键盘、滚动位置，
 * 为了"不闪一下"让它晚几十毫秒才响应点击，是拿最常用的页面换最少的收益。
 *
 * 新增整页时默认**会**预渲染；只有"第一帧就要能打字/滚到底"的页面才需要加进排除。
 */
private fun previewable(route: Route): Boolean = route !is Route.Chat

/**
 * 这一页会不会在读完数据后报 `PageReady`（D352）。
 *
 * 报了就得等它——用户要的是「先加载数据再渲染」，别切过去才填。
 * 没报的页面（设置索引、外观、许可、日志、世界书、消息编辑器……）首帧就是最终内容，
 * 两帧就走；把它们也算成"要等"，等于让每次点击都空等 600 ms。
 *
 * 名单要和页面里的 `PageReady.notifyReadyAfterFrame()` 对齐：加了新页面又接了这一行，就把路由补进来；
 * 忘了补也只是退回"两帧就走"，不会坏。
 */
private fun waitsForData(route: Route): Boolean = when (route) {
    Route.Provider, Route.Assistant, Route.Security, Route.ShellRules, Route.Preset -> true

    is Route.ProviderEdit, is Route.AssistantEdit -> true

    // 存储页挂在设置分组下，不是独立路由；它的子页也要等扫完盘。
    is Route.SettingsGroupRoute -> route.group == SettingsGroup.Storage
    is Route.StorageDetail -> true
    // 读一次索引（很小，但它在盘上）。
    //
    // **备份那两页不在这里**（D476）：`BackupScreen` 的 `withContext(IO)` 全在按钮回调里，
    // 首帧就是最终内容；`BackupContentScreen` 只同步读一次 prefs。把它们算进"要等"，
    // 每次进出都白等 600 ms 再遮 300 ms——用户看到的就是一个不该出现的转圈。
    // 判据是"首帧有没有真数据要等"，不是"这一页有没有读过盘"。
    Route.Tokenizers, Route.Skills, Route.StorageIssues -> true

    else -> false
}

private fun routeKeyOf(route: Route): String = when (route) {
    is Route.Chat -> "chat:${route.sessionId ?: "new"}"
    is Route.WorkspaceFiles -> "wsfiles:${route.id}"
    is Route.Terminal -> "terminal:${route.workspaceId}"
    is Route.SettingsGroupRoute -> "group:${route.group.name}"
    is Route.StorageDetail -> "storage:${route.kind.name}"
    is Route.AssistantEdit -> "assistant:${route.id}"
    is Route.MessageEdit -> "edit:${route.sessionId}:${route.messageId}"
    is Route.ProviderEdit -> "provider:${route.id ?: "new"}:${route.focusModel ?: ""}"
    is Route.ProviderKeys -> "keys:${route.id}"
    is Route.PresetEdit -> "preset:${route.id}"
    is Route.McpEdit -> "mcp:${route.id ?: "new"}"
    is Route.LogChannel -> "log:${route.kind}"
    is Route.LicenseDocRoute -> "license:${route.doc}"
    else -> route.javaClass.simpleName ?: "page"
}