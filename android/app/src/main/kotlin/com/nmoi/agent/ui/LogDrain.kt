package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 把 core 攒下的上下文 / 请求日志搬进 [NLog]（D573 / 审查第 7 条）。
 *
 * # 为什么要有这一层
 *
 * 设置页上那两个开关（[LogKind.Context] / [LogKind.Request]）承诺了
 * "组装过程：注入了哪些块、各来源 token、压缩轮次与分界线位置"和
 * "HTTP：URL、状态码、耗时、重试；header 脱敏"。而这两个通道**从来没有调用点**——
 * 用户打开开关，对应文件永远是空的。承诺与实现不一致，比没有这个开关更糟。
 *
 * # 分工
 *
 * - core（`nmoi_core::eventlog`）负责**产生**事件，攒在 native 那边一个 512 条的缓冲里；
 * - [pull] 负责**取走并落盘**，一次取一批，取走即清空；
 * - 关掉某个通道时**由这里丢弃**，不往 native 传开关：传过去的话，开关一改就要
 *   重新装钩子，而钩子是在 `turn_run` 入口装的，改开关时那一轮可能正在跑。
 *
 * # 脱敏
 *
 * core 那边**只记主机 + 路径、状态码、耗时**，不记 header、不记 body
 * （`Authorization` 在 header 里，用户原话在 body 里）。这一层不做脱敏，
 * 是因为最省事的脱敏就是不记——按模式猜哪里是凭据，猜漏一次就落盘了。
 *
 * 所以这里**原样转发**，不再过一遍。真要在这里再猜一遍，等于给了"猜漏了也还能救"
 * 的错觉。
 */
internal object LogDrain {

    /** 取一批并写进 [NLog]。失败就当这一拍没取到（下一拍还会来）。 */
    suspend fun pull() {
        val envelope = runCatching { NmoiFfi.logDrain() }.getOrNull()?.getOrNull() ?: return
        val rows = envelope.optJSONArray("rows") ?: return
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            deliver(row)
        }
    }

    /**
     * 一条日志 → 对应的通道。
     *
     * `channel` 是 native 那边的 `Channel::as_str()`（`context` / `request`）。
     * 认不出的通道**丢掉**而不是塞进 Debug：塞进去等于让一个拼错的通道名
     * 悄悄污染调试日志，而真正的问题（两边名字对不上）反而看不出来。
     */
    private fun deliver(row: JSONObject) {
        val kind = when (row.optString("channel")) {
            "context" -> LogKind.Context
            "request" -> LogKind.Request
            else -> return
        }
        // 关掉就丢：`NLog` 自己也会挡一次，但那一次挡在写文件之前，
        // 这里先挡是为了省掉一次格式化与文件系统调用。
        if (!NLog.isEnabled(kind)) return
        val tag = row.optString("tag").ifEmpty { "Core" }
        val message = row.optString("message")
        if (message.isEmpty()) return
        when (kind) {
            LogKind.Context -> NLog.context(tag, message)
            LogKind.Request -> NLog.request(tag, message)
            LogKind.Debug -> NLog.i(tag, message)
        }
    }
}
