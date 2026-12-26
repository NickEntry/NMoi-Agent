package com.nmoi.agent.ui

import android.content.Context
import android.content.pm.PackageManager

/**
 * 包里那一份版本号（`versionName` / `versionCode`）。
 *
 * 为什么不走 `BuildConfig`：`app/build.gradle.kts` 里 `buildConfig = false`，
 * 骨架阶段不需要随包带一份常量。但版本号本身在 `AndroidManifest` 里就有，
 * 运行期从 `PackageManager` 读一次即可，不必为它打开 BuildConfig。
 *
 * **提交号不在这里**：提交历史按约定不写进仓库任何文件
 * （见 `NMoi-Notes/constraints.md`），所以它只能从构建时注入。
 * 那一条真没接，界面上如实写"没有接"，而不是写一个会过期的字符串。
 *
 * 读失败时返回 `"未知"`，不返回空串：界面上留一个空白比写"未知"更像坏了。
 */
internal object BuildInfo {

    fun versionName(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName?.takeIf { it.isNotBlank() } ?: "未知"
    }.getOrDefault("未知")

    fun versionCode(context: Context): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }.getOrDefault(0L)
}
