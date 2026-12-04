package com.nmoi.agent.ui.Terminal

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * 系统 shell 用**什么身份**跑（D502）。
 *
 * 用户 2026-12-03：「在安卓要实现，这个全平台都要实现的」，并且要在系统 shell 下面
 * 加文件权限 / Shizuku / root 三个开关。三档的区别只有"exec 什么程序"：
 *
 * - [Normal]：`/system/bin/sh`（Android）或 `sh`（桌面），App 自己的身份；
 * - [Root]：`su` 起的 root shell；没装 su 时这一档如实报"没找到 su"；
 * - [Shizuku]：`sh <rish 脚本>`，Shizuku 授权过的 adb 级 shell。
 *
 * **三档都要摘掉 `LD_PRELOAD` / `LD_LIBRARY_PATH`**：容器装过之后这两个变量可能指向
 * rootfs 里的 glibc，而 `/system/bin/sh` 是 bionic 编的——它会 `CANNOT LINK EXECUTABLE`。
 * 也就是说"不摘"的坏法只在装过隔离环境的机器上出现，本地怎么试都试不出来。
 *
 * 只存本机（SharedPreferences）：它描述的是"这台设备允不允许"，跟着数据走没意义。
 */
internal enum class ShellMode(val key: String, val label: String) {
    Normal("normal", "普通"),
    Root("root", "root"),
    Shizuku("shizuku", "Shizuku"),
}

internal object ShellPrivilege {
    private const val PREFS = "nmoi.local"
    private const val KEY_MODE = "shell.mode"

    /** 读当前那一档。没存过就是 [ShellMode.Normal]。 */
    fun mode(context: Context): ShellMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, ShellMode.Normal.key)
        return ShellMode.entries.firstOrNull { it.key == raw } ?: ShellMode.Normal
    }

    fun setMode(context: Context, mode: ShellMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.key).apply()
    }

    /**
     * 这一档现在能不能用。`null` = 能用；否则是一句"缺什么"。
     *
     * 判据是**文件在不在**，不是"试着跑一次"：后者每次打开菜单都要 fork 一个进程，
     * 而失败的样子（没装 su）与"su 存在但被拒绝授权"必须分开说。
     */
    fun unavailable(context: Context, mode: ShellMode): String? = when (mode) {
        ShellMode.Normal -> null
        ShellMode.Root -> if (suPath() == null) "没找到 su：这一档要有 root（Magisk / KernelSU 之类）" else null
        ShellMode.Shizuku -> if (rishPath(context) == null) {
            "没找到 Shizuku 的 shell 入口：先装 Shizuku 并在它里面开一次 shell"
        } else {
            null
        }
    }

    /** `su` 在哪。只认这几个固定位置——PATH 里捞出来的同名程序不一定是 superuser。 */
    fun suPath(): String? = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
    ).firstOrNull { File(it).canExecute() }

    /**
     * Shizuku 的 shell 入口（`rish` 脚本）。
     *
     * 两份都可能：新版在 `/data/local/tmp/rish`，旧版是 Shizuku 数据目录下的 `start.sh`。
     * 都不在就说明用户没在 Shizuku 里开过 shell——那时候摆一颗点不动的开关不如说清缺什么。
     */
    fun rishPath(context: Context): String? = listOf(
        "/data/local/tmp/rish",
        "/storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh",
        "${context.getExternalFilesDir(null)?.absolutePath}/../moe.shizuku.privileged.api/start.sh",
    ).firstOrNull { File(it).isFile }

    /** 系统 shell 这一档真正要 exec 的命令行（不含 cwd / env）。 */
    fun argv(mode: ShellMode, context: Context): List<String>? = when (mode) {
        ShellMode.Normal -> listOf(shellPath())
        ShellMode.Root -> suPath()?.let { listOf(it) }
        ShellMode.Shizuku -> rishPath(context)?.let { listOf("sh", it) }
    }

    /** 系统那一份 `sh`。Android 上是 bionic 编的 mksh；桌面上按 PATH 找。 */
    private fun shellPath(): String {
        val android = File("/system/bin/sh")
        return if (android.canExecute()) android.absolutePath else "sh"
    }

    /**
     * 三项都要从继承来的环境里摘掉。
     *
     * `PROOT_*` 那两个是 proot 自己的坐标：留在环境里不会让 sh 起不来，
     * 但会让它以为自己在容器里（`/workspace` 之类），报告里那句话就成了假的。
     */
    val dropEnv: List<String> = listOf(
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "PROOT_LOADER",
        "PROOT_TMP_DIR",
        "PROOT_NO_SECCOMP",
    )
}

/**
 * 文件权限（D502）：`sh` 能碰到哪些目录。
 *
 * 两个层次，判据不一样：
 *
 * - **应用私有目录**：永远有，不需要权限；
 * - **共享存储**（`/sdcard`）：Android 11 起要 `MANAGE_EXTERNAL_STORAGE`（"所有文件访问"），
 *   10 及以下是 `READ/WRITE_EXTERNAL_STORAGE` 两个运行时权限。
 *
 * 已有权限时界面上**不摆按钮**，只写「已激活」——摆一颗按了没反应的按钮比不摆更坏。
 */
internal object FileAccess {
    /** 现在有没有"能看见共享存储"的权限。 */
    fun granted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /**
     * 去要权限。两代的入口不一样，所以分两条：
     * 11+ 是"所有文件访问"那个设置页（`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`），
     * 10 及以下是系统的运行时权限对话框。
     *
     * 返回 `true` 表示已经发起了跳转；拿不到入口（个别 ROM 裁掉了那一页）就返回 `false`，
     * 由界面说一句"请去系统设置里给"，而不是静默什么都不做。
     */
    fun request(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val uri = android.net.Uri.parse("package:${context.packageName}")
            val intent = android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                uri,
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { context.startActivity(intent) }.isSuccess
        }
        val intent = android.content.Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:${context.packageName}"),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}