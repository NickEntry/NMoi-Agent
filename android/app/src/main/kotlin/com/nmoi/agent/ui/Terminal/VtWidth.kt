package com.nmoi.agent.ui.Terminal

/**
 * 字符显示宽度（D478）。
 *
 * 终端里"一格"和"一个字符"不是一回事：中文与 emoji 占两格。判错的表现是
 * **整行右边开始错位**，而且只在含中文的行上错——最难查的那一类。
 *
 * 判据按 Unicode 的 East Asian Width 近似：W / F 两档算 2，其余算 1；
 * 组合符号（Mn / Me / 零宽）算 0。不去拉 ICU：那要多进一个依赖，
 * 而终端里真正会出现的宽字符就是中日韩 + 少量符号。
 */
internal object VtWidth {

    fun of(codePoint: Int): Int = when {
        codePoint == 0 -> 0
        isCombining(codePoint) -> 0
        isWide(codePoint) -> 2
        else -> 1
    }

    fun of(text: String): Int {
        var total = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            total += of(codePoint)
            index += Character.charCount(codePoint)
        }
        return total
    }

    /** 零宽：组合附加符号、变体选择符、零宽连接符。 */
    private fun isCombining(cp: Int): Boolean = when {
        cp in 0x0300..0x036F -> true
        cp in 0x1AB0..0x1AFF -> true
        cp in 0x1DC0..0x1DFF -> true
        cp in 0x20D0..0x20FF -> true
        cp in 0xFE00..0xFE0F -> true
        cp in 0xFE20..0xFE2F -> true
        cp == 0x200B || cp == 0x200C || cp == 0x200D -> true
        cp == 0xFEFF -> true
        else -> false
    }

    /**
     * 宽字符。这一串是按区间写的，不是逐个字符——逐个列会在某个新 emoji 上漏掉，
     * 而漏掉的表现是"一行里多出一个空格"。
     */
    private fun isWide(cp: Int): Boolean = when {
        cp in 0x1100..0x115F -> true
        cp in 0x2E80..0x303E -> true
        cp in 0x3041..0x33FF -> true
        cp in 0x3400..0x4DBF -> true
        cp in 0x4E00..0x9FFF -> true
        cp in 0xA000..0xA4CF -> true
        cp in 0xA960..0xA97F -> true
        cp in 0xAC00..0xD7A3 -> true
        cp in 0xF900..0xFAFF -> true
        cp in 0xFE10..0xFE19 -> true
        cp in 0xFE30..0xFE6F -> true
        cp in 0xFF00..0xFF60 -> true
        cp in 0xFFE0..0xFFE6 -> true
        cp in 0x1B000..0x1B2FF -> true
        cp in 0x1F300..0x1F64F -> true
        cp in 0x1F900..0x1F9FF -> true
        cp in 0x1FA70..0x1FAFF -> true
        cp in 0x20000..0x3FFFD -> true
        else -> false
    }
}
