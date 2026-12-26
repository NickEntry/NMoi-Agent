package com.nmoi.agent.ui.Terminal

import android.content.Context
import com.nmoi.agent.ui.EnvirConfig
import com.nmoi.agent.ui.EnvirRepository
import com.nmoi.agent.ui.NativeBridge
import org.json.JSONObject

/**
 * 一档终端（D478 / D486）：**PTY 里到底 exec 什么**。
 *
 * 上一版（D395）这里叫 `ShellSession`，是个接口，下面挂三档实现，其中两档是
 * `available() = false` 的占位。换成真 PTY 之后，档与档的差别只剩下"程序 + 环境变量"，
 * 不需要三个类——一档就是一个 [ShellTarget]。
 *
 * # 容器档为什么带一个 lambda
 *
 * 进容器那一长串 `-b` 绑定**只在 Rust 那边写一遍**（`EnvirSpec::proot_prefix`），
 * 界面通过 `nmoi_pty_container_argv_json` 去问。所以这一档不能是一个静态的
 * `program: List<String>`——它得在**开终端的那一刻**现算（DNS 要现取、
 * `nativeLibraryDir` 升级 APK 就会变、会话目录要先建）。
 *
 * 用 lambda 而不是在 `ShellTargets` 初始化时算一次：那个对象是进程级常量，
 * 算一次之后用户装上 rootfs 了它还是"不可用"。
 */
internal data class ShellTarget(
    val label: String,
    /** 程序 + 参数。第一个是程序本身；不带 `/` 时由原生层按 PATH 解析。 */
    val program: List<String>,
    val env: Map<String, String>,
    val available: Boolean = true,
    val unavailableReason: String? = null,
    /**
     * 要从继承来的环境里摘掉的变量名（D502）。
     *
     * 系统 shell 必须摘 `LD_PRELOAD` / `LD_LIBRARY_PATH`：容器装过之后它们指向
     * rootfs 里的 glibc，而 `/system/bin/sh` 是 bionic 编的，留着就 `CANNOT LINK EXECUTABLE`。
     */
    val dropEnv: List<String> = emptyList(),
    /**
     * 真起终端前现算 argv / env（容器档用）。给了它就**不看** [program] / [env]。
     *
     * 失败要如实返回（比如 `ensureLibLinks` 建不出链接），那一句会被原样显示在状态行上。
     */
    val resolve: ((Context, String) -> Result<ShellLaunch>)? = null,
)

/** 一条终端真正要 exec 的东西：argv + 环境变量。 */
internal data class ShellLaunch(val argv: List<String>, val env: Map<String, String>)

internal object ShellTargets {

    /**
     * 系统 shell：跑在 App 自己的身份下，起点是工作区。
     *
     * `TERM` 必须是 `xterm-256color`：默认的 `dumb` 会让 `vim` 关掉颜色、让
     * `opencode` 这类程序走降级渲染。`COLORTERM=truecolor` 是给认这个变量的程序看的
     * （`38;2;r;g;b` 真彩）。
     */
    /**
     * 系统 shell（D502）：**全平台都要能起来**。
     *
     * 以前这里写死 `program = listOf("sh")`，于是 Android 上它只在没装隔离环境时能用——
     * 装过之后进程环境里留着指向 rootfs glibc 的 `LD_LIBRARY_PATH`，
     * bionic 的 `/system/bin/sh` 一 `execve` 就 `CANNOT LINK EXECUTABLE`。
     * 现在两件事一起改：程序走绝对路径（`/system/bin/sh`），并把那两个变量**摘掉**。
     *
     * `program` 随 [ShellPrivilege.mode] 变（普通 / root / Shizuku），
     * 而它的判据要**现算**——用户可能刚装上 root 或刚在 Shizuku 里开了 shell。
     */
    fun system(context: Context): ShellTarget {
        val mode = ShellPrivilege.mode(context)
        val argv = ShellPrivilege.argv(mode, context)
        val reason = ShellPrivilege.unavailable(context, mode)
        return ShellTarget(
            label = if (mode == ShellMode.Normal) "系统 shell" else "系统 shell（${mode.label}）",
            program = argv.orEmpty(),
            env = mapOf(
                "TERM" to "xterm-256color",
                "COLORTERM" to "truecolor",
            ),
            dropEnv = ShellPrivilege.dropEnv,
            available = argv != null,
            unavailableReason = reason,
        )
    }

    /**
     * 容器终端（D486）：`proot` 进 Ubuntu rootfs，起点是容器里的 `/workspace`。
     *
     * 与 `WorkSpace-EnvirShell` 共用同一份绑定序列（`EnvirConfig` 拼坐标、
     * `EnvirSpec::proot_prefix` 拼参数）。差别只在结尾：那边是 `/bin/sh -c 一条命令`，
     * 这里是**一个长期跑着的 `/bin/sh`**。
     */
    val container = ShellTarget(
        label = "容器（Ubuntu）",
        program = emptyList(),
        env = emptyMap(),
        resolve = { context, workspacePath ->
            runCatching {
                val installed = EnvirConfig.ready(context)
                    ?: error("隔离环境还没装好（设置 → 工具与工作区 → 隔离环境）")
                val spec = JSONObject()
                    .put("envir", EnvirConfig.json(context, installed, null))
                    .put("workspace", workspacePath)
                    .put("guest", org.json.JSONArray(listOf("/bin/sh")))
                val envelope = JSONObject(NativeBridge.ptyContainerArgvJson(spec.toString()))
                if (!envelope.optBoolean("ok", false)) {
                    val failure = envelope.optJSONObject("error")
                    throw IllegalStateException(
                        "原生层没给容器命令行：${failure?.optString("message").orEmpty()}",
                    )
                }
                val argv = envelope.optJSONArray("argv")
                    ?: throw IllegalStateException("原生层没给 argv")
                val program = (0 until argv.length()).map { argv.optString(it) }
                require(program.isNotEmpty()) { "容器命令行是空的" }
                val env = mutableMapOf<String, String>()
                envelope.optJSONObject("env")?.let { row ->
                    for (key in row.keys()) env[key] = row.optString(key)
                }
                ShellLaunch(program, env)
            }
        },
    )

    /**
     * 菜单上的那一份。**顺序就是优先级**：容器排第一（能用就用它）。
     *
     * `available` 在这里只是"大概能不能"，真正的判据在 [ShellTarget.resolve]——
     * 它每次开终端都现问一次。这里写死一个 `true` 会让装好 rootfs 之后菜单还是灰的。
     */
    fun all(context: Context): List<ShellTarget> {
        val envirReady = EnvirConfig.ready(context) != null
        return listOf(
            container.copy(
                available = envirReady,
                unavailableReason = if (envirReady) {
                    null
                } else {
                    "隔离环境还没装好：设置 → 工具与工作区 → 隔离环境里先装一次"
                },
            ),
            system(context),
        )
    }

    /**
     * 默认那一档：**容器可用就用容器**，否则系统 shell。
     *
     * 系统 shell 在 Android 上其实起不来（bionic 编的 `sh` 链不上 rootfs 里的 glibc），
     * 但它是"容器坏了还能进一个壳"的兜底，而且 Linux 桌面上它是正常的。所以留着一档，
     * 起不来时由 PTY 那一层如实报错（`起不来：在 PATH 里找不到 sh`）。
     */
    fun default(context: Context): ShellTarget =
        all(context).firstOrNull { it.available } ?: system(context)

    fun byLabel(context: Context, label: String): ShellTarget =
        all(context).firstOrNull { it.label == label } ?: default(context)
}
