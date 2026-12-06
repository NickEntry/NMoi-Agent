package com.nmoi.agent.ui.theme

/**
 * 主题色（D516）：六档，第一档是**现在这一套**。
 *
 * 只换主色，其余中性色（背景、卡片、气泡、正文）一律不动。理由是这一套灰紫底
 * 是整份界面调过的（D120：深色不用纯黑、正文不用纯白），跟着一个色相重算一遍，
 * 得逐屏重新对对比度；而"换主色"本身已经解决用户真正的需求——
 * 蓝的看腻了想换个别的。
 *
 * 每一档只存一个**种子色**（一个色相 + 饱和度）。深浅两套的明度由 [roles] 现算：
 * 深色要亮的那一档（字压在上面才看得见），浅色要暗的那一档。所以同一个"青"，
 * 在夜里和白天的界面上不是同一个 RGB——这是一档种子能同时管两套主题的原因。
 */
internal enum class Accent(val id: String, val label: String, val seed: Int) {
    Default("default", "默认", 0),
    Teal("teal", "青", 0xFF14B8A6.toInt()),
    Violet("violet", "紫", 0xFF8B5CF6.toInt()),
    Amber("amber", "琥珀", 0xFFF59E0B.toInt()),
    Rose("rose", "玫瑰", 0xFFF43F5E.toInt()),
    Forest("forest", "森林", 0xFF22C55E.toInt()),
    ;

    /**
     * 这一档在主色位置上的四个值（ARGB）。深色主题与浅色主题各算一次。
     *
     * `Default` 给的是**当前正在用的那四个字面值**——它不该因为这一条新功能
     * 有一丝一毫的变化。
     */
    fun roles(dark: Boolean): AccentRoles = when (this) {
        Default -> if (dark) {
            AccentRoles(
                primary = 0xFF8AB4F8.toInt(),
                onPrimary = 0xFF101014.toInt(),
                container = 0xFF2A3A55.toInt(),
                onContainer = 0xFFD7E3FF.toInt(),
            )
        } else {
            AccentRoles(
                primary = 0xFF2F5BD0.toInt(),
                onPrimary = 0xFFFFFFFF.toInt(),
                container = 0xFFD8E2FF.toInt(),
                onContainer = 0xFF001945.toInt(),
            )
        }

        else -> {
            // 明度：深色 0.72 / 浅色 0.42。两档都在"看起来很亮 / 很暗"的一侧，
            // 于是黑或白压上去总有足够对比度（见 `AccentTest`）。
            val primary = AccentMath.withLightness(seed, if (dark) 0.72f else 0.42f)
            // 容器色 = 底色掺一点主色。深色往背景里掺（暗底上的深色块），
            // 浅色往白里掺（浅底上的浅色块）：两边都是"比底再偏一点主色"，不是一个色阶。
            val container = if (dark) {
                // 与窗口底色同一个字面值（`SystemBarColors.DARK_BACKGROUND`）：
                // 容器色掺的是**真正铺在下面的那层底**，猜一个近似值会偏。
                AccentMath.mix(DARK_BACKGROUND, seed, 0.30f)
            } else {
                AccentMath.mix(AccentMath.WHITE, seed, 0.16f)
            }
            AccentRoles(
                primary = primary,
                onPrimary = AccentMath.readableOn(primary),
                container = container,
                onContainer = AccentMath.readableOn(container),
            )
        }
    }

    companion object {
        /** 偏好里读出来的 id → 一档。认不出（老版本、手改过的文件）就当默认。 */
        fun of(id: String?): Accent = entries.firstOrNull { it.id == id } ?: Default
    }
}

/** 一档颜色在"主色"位置上要填的四个值。 */
internal data class AccentRoles(
    val primary: Int,
    val onPrimary: Int,
    val container: Int,
    val onContainer: Int,
)
