package com.nmoi.agent.ui.Terminal

import android.content.Context

/**
 * 终端的按键布局（D397 / D478）：**只存本机、不进备份**（计划稿 §4）。
 *
 * # 命令历史为什么不在这儿了
 *
 * D395 那一版是回显式：没有 shell，上下键翻历史只能自己存。换成真 PTY 之后
 * 历史归 shell 自己（readline / busybox 的 `ash` 都有），我们的 ↑ 发 `ESC[A`
 * 就行——自己再存一份，两边就会不一致（shell 记的和你翻到的不是同一串）。
 *
 * 顺带一个好处：命令历史里有 token，而它在 `SharedPreferences` 里是个明文。
 * 不存就不存在这件事。
 */
internal object TerminalPrefs {
    private const val PREFS = "nmoi.local"
    private const val KEY_LAYOUT = "terminal.layout"
    private const val KEY_COLUMNS = "terminal.columns"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 按键布局：`ESC,TAB,CTRL,ALT,MINUS,UP,ENTER|INS,END,SHIFT,COLON,LEFT,DOWN,RIGHT`。
     *
     * 用枚举名而不是 label：label 是给人看的，改一次文案就会把用户的布局读坏。
     */
    fun layout(context: Context): Pair<List<List<TerminalKey>>, Int> {
        val columns = prefs(context)
            .getInt(KEY_COLUMNS, TerminalKeys.DEFAULT_COLUMNS)
            .coerceIn(TerminalKeys.MIN_COLUMNS, TerminalKeys.MAX_COLUMNS)
        val raw = prefs(context).getString(KEY_LAYOUT, null)
            ?: return TerminalKeys.DEFAULT_ROWS to columns
        val rows = raw.split('|').map { line ->
            line.split(',').mapNotNull { name ->
                TerminalKeys.ALL.firstOrNull { it.name == name.trim() }
            }
        }
        return TerminalKeys.sanitize(rows, columns)
    }

    fun setLayout(context: Context, rows: List<List<TerminalKey>>, columns: Int) {
        val (clean, fixedColumns) = TerminalKeys.sanitize(rows, columns)
        prefs(context).edit()
            .putString(KEY_LAYOUT, clean.joinToString("|") { row -> row.joinToString(",") { it.name } })
            .putInt(KEY_COLUMNS, fixedColumns)
            .apply()
    }
}
