package com.nmoi.agent.ui.Terminal

/**
 * 一档终端（D478）：**PTY 里到底 exec 什么**。
 *
 * 上一版（D395）这里叫 `ShellSession`，是个接口，下面挂三档实现，其中两档是
 * `available() = false` 的占位。换成真 PTY 之后，三档的差别只剩下"程序 + 环境变量"，
 * 不需要三个类——一档就是一个 [ShellTarget]。
 *
 * 容器那一档仍然没接：它要复用发请求时那一份 proot 配置（`envirJson` 还没抽出来）。
 * 这里如实写成"不可用 + 原因"，而不是一颗拨了没反应的按钮。
 */
internal data class ShellTarget(
    val label: String,
    /** 程序 + 参数。第一个是程序本身；不带 `/` 时由原生层按 PATH 解析。 */
    val program: List<String>,
    val env: Map<String, String>,
    val available: Boolean = true,
    val unavailableReason: String? = null,
)

internal object ShellTargets {

    /**
     * 系统 shell：跑在 App 自己的身份下，起点是工作区。
     *
     * `TERM` 必须是 `xterm-256color`：默认的 `dumb` 会让 `vim` 关掉颜色、让
     * `opencode` 这类程序走降级渲染。`COLORTERM=truecolor` 是给认这个变量的程序看的
     * （`38;2;r;g;b` 真彩）。
     */
    val system = ShellTarget(
        label = "系统 shell",
        program = listOf("sh"),
        env = mapOf(
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
        ),
    )

    /** 容器终端：要 `envirJson`，下一批。 */
    val container = ShellTarget(
        label = "容器（Ubuntu 24.04）",
        program = listOf("sh"),
        env = emptyMap(),
        available = false,
        unavailableReason = "容器终端还没接：它要复用发请求时那一份 proot 配置，" +
            "得先把 envirJson 抽出来共用（下一批）",
    )

    val all: List<ShellTarget> = listOf(container, system)

    fun default(): ShellTarget = system

    fun byLabel(label: String): ShellTarget = all.firstOrNull { it.label == label } ?: system
}
