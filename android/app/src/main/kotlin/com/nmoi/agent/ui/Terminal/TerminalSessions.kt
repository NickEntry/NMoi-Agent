package com.nmoi.agent.ui.Terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 一条终端会话（D478）：一扇真 PTY + 一块网格 + 一个读循环。
 *
 * # 为什么会话活在进程级
 *
 * 用户 2026-11-24 明确要求"返回不销毁终端"。PTY 里的 `cd`、`export`、正在跑的
 * `vim` 都挂在那个子进程上，页面一销毁就全没了——那不是"返回"，那是"关掉"。
 *
 * # 读循环为什么在 IO 线程上一直转
 *
 * 原生层是"给偏移拿增量"（`nmoi_pty_read_json`），没有回调也没有 fd 可以塞进
 * `select`。所以只能轮询。间隔 16 ms：一屏 60 帧，再快也只是把同样的字节多搬几遍。
 *
 * # `revision` 是给界面看的那一个数
 *
 * 网格里的数组是普通数组（不是 Compose 状态）：每格一个 `mutableStateOf` 就是
 * 960 个状态对象，一屏重画要遍历它们。改成一个 `revision: Int`，
 * 读循环每喂进一段字节就 +1，画布读它——一次重组，整块重画。
 */
internal class TerminalSession(
    /** 稳定的 id（`t:<序号>`）。改名字不改 id。 */
    val id: String,
    title: String,
    val workspaceId: String,
    val workspacePath: String,
    targetLabel: String,
    cols: Int,
    rows: Int,
) {
    var title by mutableStateOf(title)
    var targetLabel by mutableStateOf(targetLabel)

    /** 这一屏。resize 会换掉它，所以不是 val。 */
    var terminal: VtTerminal = VtTerminal(cols, rows)
        private set

    /** 每喂进一段字节 +1。画布读这个数决定要不要重画。 */
    var revision by mutableStateOf(0)
        private set

    /**
     * 网格现在多大。**单独存一份可观察的**：`terminal.cols` 要拿锁、
     * 而且不是快照状态——直接读它，状态行上那个 `40×20` 永远不更新。
     */
    var gridCols by mutableStateOf(cols)
        private set
    var gridRows by mutableStateOf(rows)
        private set

    /** 子进程还活着。 */
    var alive by mutableStateOf(false)
        private set

    /** 一条给用户看的状态行（`原生层没加载` / `起不来：…`）。空 = 没有要说的。 */
    var notice by mutableStateOf<String?>(null)
        private set

    /** 上一次读到的偏移。**只由读循环改**，界面不许自己算。 */
    private var offset = 0L

    private var job: Job? = null
    private var ptyId: String? = null

    val cols: Int get() = gridCols
    val rows: Int get() = gridRows

    /**
     * 开起来（或重开）。同一条会话再调一次会先把旧的关掉。
     *
     * [scope] 是进程级的，不跟着页面走——页面销毁之后读循环还要接着跑。
     */
    fun start(scope: CoroutineScope, target: ShellTarget, context: android.content.Context? = null) {
        stop()
        targetLabel = target.label
        if (!com.nmoi.agent.ui.NativeBridge.loaded) {
            notice = "原生层没加载：${com.nmoi.agent.ui.NativeBridge.failureMessage ?: "未知原因"}"
            return
        }
        if (!target.available) {
            notice = target.unavailableReason ?: "这一档现在用不了"
            return
        }
        // 容器那一档的命令行**现算**（D486）：DNS 要现取、`nativeLibraryDir` 升级 APK
        // 就会变、会话目录要先建。算不出来就停在"起不来 + 那句原因"上，
        // 不要拿一个空 argv 去开 PTY——那会得到一句 `argv 至少要有一个程序名`。
        val launch = target.resolve?.let { resolve ->
            val ctx = context ?: TerminalSessions.applicationContext()
            if (ctx == null) {
                notice = "这一档要应用上下文，终端还没挂上（先进一次终端页）"
                return
            }
            resolve(ctx, workspacePath).getOrElse { failure ->
                notice = "起不来：${failure.message ?: "算不出启动命令行"}"
                return
            }
        } ?: ShellLaunch(target.program, target.env)
        // PTY 的 id 带上纳秒：同一条会话重开时旧的那扇还在原生层里等回收，
        // 用同一个 id 会把它的缓冲接过来（那是上一屏的内容）。
        val ptyKey = "${this.id}:${System.nanoTime()}"
        ptyId = ptyKey
        terminal = VtTerminal(cols, rows)
        gridCols = cols
        gridRows = rows
        offset = 0
        val env = launch.env.toMutableMap()
        // 会话标记：`ps` 里能看出这一条是 App 起的（诊断用，也方便用户自己找）。
        env["NMOI_TERMINAL"] = this.id
        val opened = PtyBridge.open(
            id = ptyKey,
            // `cwd` 是**宿主**目录：proot 自己跑在宿主上，容器里的起点由 `-w` 决定。
            cwd = workspacePath,
            program = launch.argv,
            env = env,
            cols = cols,
            rows = rows,
            // 系统 shell 要摘掉指向 rootfs glibc 的那几个（D502），否则装过容器之后
            // 它一 execve 就 CANNOT LINK EXECUTABLE。
            envRemove = target.dropEnv,
        )
        opened.fold(
            onSuccess = {
                alive = true
                notice = null
                revision++
                TerminalSessions.notifyChanged()
                job = scope.launch { readLoop(ptyKey) }
            },
            onFailure = { failure ->
                alive = false
                notice = "起不来：${failure.message ?: "未知原因"}"
                revision++
                TerminalSessions.notifyChanged()
            },
        )
    }

    private suspend fun readLoop(id: String) {
        while (jobActive()) {
            val chunk = PtyBridge.read(id, offset)
            chunk.fold(
                onSuccess = { read ->
                    offset = read.next
                    if (read.dropped) {
                        // 中间有一段没了。整屏重画是唯一诚实的做法——
                        // 接着画等于把后面的字节接到错的列上。
                        terminal.rebuild()
                        revision++
                    }
                    if (read.data.isNotEmpty()) {
                        terminal.feed(read.data)
                        flushReplies(id)
                        revision++
                    }
                    val stillAlive = !read.closed
                    if (alive != stillAlive) {
                        alive = stillAlive
                        if (!stillAlive) notice = "子进程已退出"
                        revision++
                        TerminalSessions.notifyChanged()
                    }
                    if (read.closed && read.data.isEmpty()) return
                },
                onFailure = { failure ->
                    alive = false
                    notice = "读不下去了：${failure.message ?: "会话没了"}"
                    revision++
                    TerminalSessions.notifyChanged()
                    return
                },
            )
            delay(POLL_MS)
        }
    }

    /** 解析器要回给 PTY 的字节（`CSI 6n` 的光标报告）。 */
    private fun flushReplies(id: String) {
        for (bytes in terminal.takeOutbox()) {
            PtyBridge.write(id, bytes)
        }
    }

    private fun jobActive(): Boolean = job?.isActive ?: true

    /** 送按键。**不排队**：写不进去就报一句，别让用户以为按了没反应。 */
    fun send(bytes: ByteArray?) {
        if (bytes == null || bytes.isEmpty()) return
        val id = ptyId
        if (id == null || !alive) {
            notice = "终端已经不在跑了，按键没有接收方"
            return
        }
        PtyBridge.write(id, bytes).onFailure { notice = "写不进去：${it.message}" }
    }

    fun resize(cols: Int, rows: Int) {
        if (cols < MIN_COLS || rows < MIN_ROWS) return
        if (cols == gridCols && rows == gridRows) return
        terminal.resize(cols, rows)
        gridCols = cols
        gridRows = rows
        revision++
        // PTY 那一侧也要知道：全屏程序靠 `SIGWINCH` 重排。没开起来就算了。
        val id = ptyId ?: return
        PtyBridge.resize(id, cols, rows)
    }

    fun clearScreen() {
        terminal.reset()
        revision++
    }

    fun stop() {
        job?.cancel()
        job = null
        val id = ptyId
        if (id != null) PtyBridge.close(id)
        ptyId = null
        if (alive) {
            alive = false
            revision++
        }
    }

    fun copyText(): String = terminal.screenText()

    /** 往上翻的上限。走网格的锁，别直接读 `screen.history`（那是 IO 线程在改的）。 */
    fun historySize(): Int = terminal.historySize()

    companion object {
        /** 轮询间隔。60 帧一屏；再快只是把同样的字节多搬几遍。 */
        const val POLL_MS = 16L

        /** 再窄就一格都放不下字了（一列两三个像素）。 */
        const val MIN_COLS = 10
        const val MIN_ROWS = 4
    }
}

/**
 * 终端会话表（D478）：进程级，页面只读它。
 *
 * 读循环挂在一个**不随页面取消**的作用域上——用户切到别的页面、返回上一级，
 * 里面跑的 `vim` 与 `cd` 都还要在。
 */
internal object TerminalSessions {
    private var next = 1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 应用上下文：只在 [attach] 之后有值。前台服务那一颗通知要用它。 */
    private var appContext: android.content.Context? = null

    private val _sessions = mutableStateMapOf<String, TerminalSession>()
    val sessions: List<TerminalSession> get() = _sessions.values.toList()

    var activeId by mutableStateOf<String?>(null)
        private set

    fun active(): TerminalSession? = activeId?.let { _sessions[it] }

    fun select(id: String) {
        if (_sessions.containsKey(id)) activeId = id
    }

    fun create(
        workspaceId: String,
        workspacePath: String,
        target: ShellTarget,
        cols: Int,
        rows: Int,
        context: android.content.Context? = null,
    ): TerminalSession {
        val id = "t:${next++}"
        val session = TerminalSession(
            id = id,
            title = defaultTitle(_sessions.values.map { it.title }),
            workspaceId = workspaceId,
            workspacePath = workspacePath,
            targetLabel = target.label,
            cols = cols,
            rows = rows,
        )
        _sessions[id] = session
        activeId = id
        session.start(scope, target, context ?: appContext)
        return session
    }

    /**
     * 进终端时该打开哪一个（D399 的规矩不变）：**有就复用，没有才新建**。
     *
     * 判据是"同一个工作区"。现在复用的意义比上一版大得多：里面那个 shell 的
     * 当前目录与变量都还在。
     */
    /** 这个工作区已经有会话了吗（有就返回 id）。**不建东西**，组合阶段可以调。 */
    fun existingId(workspaceId: String): String? =
        _sessions.values.firstOrNull { it.workspaceId == workspaceId }?.id

    fun openOrCreate(
        workspaceId: String,
        workspacePath: String,
        target: ShellTarget,
        cols: Int,
        rows: Int,
        context: android.content.Context? = null,
    ): TerminalSession {
        val existing = _sessions.values.firstOrNull { it.workspaceId == workspaceId }
        if (existing != null) {
            activeId = existing.id
            // 之前没起来（原生层没加载、或那一档不可用）：这次再试一次。
            if (!existing.alive) existing.start(scope, target, context ?: appContext)
            return existing
        }
        return create(workspaceId, workspacePath, target, cols, rows, context)
    }

    fun rename(id: String, title: String) {
        val session = _sessions[id] ?: return
        val cleaned = title.trim().take(40)
        if (cleaned.isEmpty()) return
        session.title = cleaned
    }

    /** 重开一条已有的会话（换档位、或者子进程死了重来）。 */
    fun restart(session: TerminalSession, target: ShellTarget) {
        session.start(scope, target, appContext)
    }

    /** 应用上下文（容器终端现算命令行要用）。没 [attach] 过时是 null。 */
    fun applicationContext(): android.content.Context? = appContext

    /** 关掉一条会话：**先停 PTY 再删**，不然那个子进程会一直跑着而界面上找不到它。 */
    fun close(id: String) {
        val session = _sessions.remove(id) ?: return
        session.stop()
        if (activeId == id) activeId = _sessions.keys.lastOrNull()
        notifyChanged()
    }

    fun closeAll(): Int {
        val ids = _sessions.keys.toList()
        for (id in ids) close(id)
        return ids.size
    }

    fun runningCount(): Int = _sessions.values.count { it.alive }

    /**
     * 挂上应用上下文，之后每一处"死活变了"都会顺手同步那颗通知。
     *
     * 为什么不放在页面的 `LaunchedEffect` 里：页面销毁之后 PTY 还活着（那是设计），
     * 而它死了的时候没有人去收那颗通知——通知会一直挂着说"N 个会话在跑"。
     */
    fun attach(context: android.content.Context) {
        appContext = context.applicationContext
        notifyChanged()
    }

    /** 死活变了 / 会话增减了：同步那颗通知。页面不在时也要调。 */
    internal fun notifyChanged() {
        val context = appContext ?: return
        TerminalNotifications.sync(context)
    }

    private fun defaultTitle(taken: List<String>): String {
        if (taken.isEmpty()) return "Default"
        var index = 2
        while (taken.contains("Default $index")) index += 1
        return "Default $index"
    }

    /**
     * 按像素尺寸算行列数。
     *
     * 判据是"一列几个像素"：`cellWidth` 是等宽字体下 `M` 的宽度。算出来小于
     * 下限时夹住——宁可让字小一点、也不要让 `vim` 收到 3 列然后画成一团。
     */
    fun gridSize(
        widthPx: Float,
        heightPx: Float,
        cellWidth: Float,
        cellHeight: Float,
    ): Pair<Int, Int> {
        if (cellWidth <= 0f || cellHeight <= 0f) return 80 to 24
        val cols = (widthPx / cellWidth).toInt().coerceIn(TerminalSession.MIN_COLS, 400)
        val rows = (heightPx / cellHeight).toInt().coerceIn(TerminalSession.MIN_ROWS, 200)
        return cols to rows
    }

    /** 起点的当前目录：工作区目录不在盘上时退回 App 私有目录（不然 PTY 里 `chdir` 失败）。 */
    fun resolveCwd(path: String): String {
        val dir = File(path)
        return if (dir.isDirectory) dir.absolutePath else File("/").absolutePath
    }
}
