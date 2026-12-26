package com.nmoi.agent.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 两套主题（D120）。**组件里不写死颜色**，一律取 `MaterialTheme.colorScheme.*`，
 * 否则切到另一套就会出现"背景变了、字还是那个色"。
 *
 * 深色不是把浅色调暗：背景取很暗的灰紫、卡片比背景抬一档、正文**不用纯白**——
 * OLED 上纯白正文会发光晕，夜里看着刺。
 *
 * 浅色也不是把深色反过来：正文用近黑而不是纯黑，背景留一点灰，避免白底刺眼与
 * 卡片/背景分不出来。
 */
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF101014),
    primaryContainer = Color(0xFF2A3A55),
    onPrimaryContainer = Color(0xFFD7E3FF),
    background = Color(0xFF101014),
    onBackground = Color(0xFFE6E6EA),
    surface = Color(0xFF14141A),
    onSurface = Color(0xFFE6E6EA),
    surfaceVariant = Color(0xFF1E1E26),
    onSurfaceVariant = Color(0xFF9AA0A6),
    // M3 的容器色阶（D126 用到的就是这几档）：助手气泡 `surfaceContainerLow`、
    // 思考块与工具卡 `surfaceContainer`、输入区 `surfaceContainerHigh`。
    // 不写死颜色，模板里就只剩"抬一档"这个说法；而 `darkColorScheme` 的默认值是从
    // 基线紫算出来的，和我们的灰紫背景不在一套里——所以必须在这里给值。
    surfaceContainerLowest = Color(0xFF0C0C10),
    surfaceContainerLow = Color(0xFF17171D),
    surfaceContainer = Color(0xFF1C1C23),
    surfaceContainerHigh = Color(0xFF22222A),
    surfaceContainerHighest = Color(0xFF282831),
    outlineVariant = Color(0xFF33333D),
    inverseSurface = Color(0xFFE6E6EA),
    inverseOnSurface = Color(0xFF1A1A20),
    error = Color(0xFFF2B8B5),
    // 左滑删除那条红底用的就是这一对（D375）。深色下**不能**照参考图铺浅粉：
    // 一条整行高的浅粉在灰紫底上刺眼。深红底 + 浅粉内容，深浅两套各自成立。
    errorContainer = Color(0xFF5C1A20),
    onErrorContainer = Color(0xFFFFD9D6),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F5BD0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD8E2FF),
    onPrimaryContainer = Color(0xFF001945),
    background = Color(0xFFF7F7FA),
    onBackground = Color(0xFF1A1A1F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1A1F),
    surfaceVariant = Color(0xFFEFEFF4),
    onSurfaceVariant = Color(0xFF5A5F66),
    // 浅色这一侧同理：气泡比背景深半档，输入区再深一点；不是"把深色反过来"。
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F1F6),
    surfaceContainer = Color(0xFFEAEAF0),
    surfaceContainerHigh = Color(0xFFE4E4EB),
    surfaceContainerHighest = Color(0xFFDDDDE5),
    outlineVariant = Color(0xFFDCDCE3),
    inverseSurface = Color(0xFF2E2E33),
    inverseOnSurface = Color(0xFFF4F4F8),
    error = Color(0xFFB3261E),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

/**
 * 真的在用的那套色：[dark] 决定底色，[accent] 决定主色。
 *
 * # 默认那一档必须一个字都不变
 *
 * `Accent.Default` 直接返回上面那两套原样——不是"用同样的值重算一遍"。
 * 重算一遍的话，`secondary` / `tertiary` 这些没在自定义里列出来的角色会从
 * Material 的默认色阶掉到主色上，而界面里 `secondaryContainer`（当前会话那一行）、
 * `tertiary`（"生成中"那几个字）都在用它们：默认主题会**悄悄变色**，没人要求过。
 *
 * # 自定义那一档：主色、容器色、以及跟着主色走的强调色
 *
 * 换主色而把 `secondary` 留在原来的紫上，反而更像没换干净——所以自定义档把
 * 次要/第三色一起指过去。中性色（背景、卡片、气泡、正文）一律不动，理由见 [Accent]。
 */
internal fun schemeFor(dark: Boolean, accent: Accent): ColorScheme {
    val base = if (dark) DarkColors else LightColors
    if (accent == Accent.Default) return base
    val roles = accent.roles(dark)
    return base.copy(
        primary = Color(roles.primary),
        onPrimary = Color(roles.onPrimary),
        primaryContainer = Color(roles.container),
        onPrimaryContainer = Color(roles.onContainer),
        inversePrimary = Color(roles.primary),
        secondary = Color(roles.primary),
        onSecondary = Color(roles.onPrimary),
        secondaryContainer = Color(roles.container),
        onSecondaryContainer = Color(roles.onContainer),
        tertiary = Color(roles.primary),
        onTertiary = Color(roles.onPrimary),
    )
}

/**
 * 主题入口。[dark] 由 `ThemeStore.isDark` 算出（跟随系统 / 强制深 / 强制浅），
 * [accent] 是外观页选的那一档。
 *
 * 还没有 `dynamicColor`：动态取色（Material You）会把"主题色"这一项整个盖掉，
 * 而那一项现在是真的能选了——两者叠在一起，用户选的颜色会不生效。
 */
@Composable
internal fun NMoiTheme(
    dark: Boolean = true,
    accent: Accent = Accent.Default,
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = schemeFor(dark, accent), content = content)
}
