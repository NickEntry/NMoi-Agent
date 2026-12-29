package com.nmoi.agent.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

/**
 * 默认模型提示词里的站位字符串（D316）。
 *
 * 提示词里写 `<ContextMode>` 这样的占位符，**发请求之前**换成当前状态，于是同一段提示词
 * 能按档位分叉：模式一老老实实写摘要，模式三 / 四因为原文还在、会话里也有编辑工具能补救，
 * 就可以写得极短甚至不写。一份提示词套所有档位，只能按最保守的那档写，等于白花 token。
 *
 * 三条规矩：
 * 1. 只替换**声明过的**变量；没声明的原样留着，不猜、也不吞成空串——
 *    提示词里写错一个字母，宁可让它在请求里显形，也不要静默变成空。
 * 2. **一遍扫完，不递归**：替换进去的值里就算又出现 `<X>`，也不会被二次替换。
 *    递归替换是注入的入口，也是"为什么我的提示词被吃了"的来源。
 * 3. 界面上那一行「变量：…」只列这个角色真的会被填的那些——列了不填就是假开关。
 */
internal object PromptVars {
    /** 当前的上下文管理档位（模式一 全量 / 二 规则 / 三 打标 / 四 灰烬）。 */
    const val CONTEXT_MODE = "<ContextMode>"

    /**
     * 助手系统提示词能用的变量（D641）。
     *
     * 统一用 `<Name>` 语法（与 `<ContextMode>`、`<var>…</var>` 同一套），不引第二套 `{name}`。
     * 只列**真的能填**的：没有昵称设置，就不放 `<nickname>`。
     */
    val ASSISTANT_VARS = listOf(
        "<cur_date>",
        "<cur_time>",
        "<cur_datetime>",
        "<model_id>",
        "<model_name>",
        "<locale>",
        "<timezone>",
        "<system_version>",
        "<device_info>",
        "<battery_level>",
        "<assistant_name>",
    )

    /** 每轮都在变的那几个：界面上要提醒会打掉提示词缓存。 */
    val VOLATILE_ASSISTANT_VARS = listOf("<cur_date>", "<cur_time>", "<cur_datetime>", "<battery_level>")

    private val TOKEN = Regex("<[A-Za-z][A-Za-z0-9_]*>")

    /**
     * 这个角色的提示词支持哪些变量。空表 = 没有可填的，界面也不摆那一行。
     *
     * 现在只给**处理"往上下文里留多少"的那两个角色**：压缩（把窗口压小）与摘要（把原文挪出上下文）。
     * 标题 / 建议 / 翻译 / 视觉跟档位无关，给了就是噪声。
     */
    fun names(role: ModelRole): List<String> = when (role) {
        ModelRole.Compress, ModelRole.Summary -> listOf(CONTEXT_MODE)
        else -> emptyList()
    }

    /** 这一次要填的值。没声明的角色给空表。 */
    fun values(context: Context, role: ModelRole): Map<String, String> {
        val names = names(role)
        if (names.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(names.size)
        names.forEach { name ->
            when (name) {
                CONTEXT_MODE -> out[name] = AppSettings.contextMode(context)
            }
        }
        return out
    }

    /** 助手系统提示词那一组变量的当前值（D641）。 */
    fun assistantValues(
        context: Context,
        assistantName: String,
        modelId: String,
    ): Map<String, String> {
        val now = LocalDateTime.now()
        val battery = runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) "${level * 100 / scale}%" else ""
        }.getOrDefault("")
        val family = runCatching {
            ModelSnapshot.load(context)?.find(modelId)?.family
        }.getOrNull().orEmpty()
        return linkedMapOf(
            "<cur_date>" to now.format(DateTimeFormatter.ISO_LOCAL_DATE),
            "<cur_time>" to now.format(DateTimeFormatter.ofPattern("HH:mm")),
            "<cur_datetime>" to now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
            "<model_id>" to modelId,
            "<model_name>" to family.ifBlank { modelId },
            "<locale>" to Locale.getDefault().toLanguageTag(),
            "<timezone>" to TimeZone.getDefault().id,
            "<system_version>" to "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            "<device_info>" to "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            "<battery_level>" to battery,
            "<assistant_name>" to assistantName,
        )
    }

    /** 把助手系统提示词里声明过的变量换掉（一遍扫完，不递归）。 */
    fun fillAssistant(
        text: String,
        context: Context,
        assistantName: String,
        modelId: String,
    ): String = fill(text, assistantValues(context, assistantName, modelId))

    /**
     * 三层提示词拼成一段（D318）：内置那段 → 全局那段 → 角色自己那段。
     *
     * 拼法只有这一处。三处各拼一遍的话，第一处换了顺序，另外两处还按老顺序发出去，
     * 而症状只是"某句话好像没生效"——这种错查一整天。
     *
     * 空串一律当没有：发一个空 system，有的上游会把它当成"清空系统提示"。
     */
    fun compose(builtin: String?, global: String?, own: String?): String? = listOf(builtin, global, own)
        .mapNotNull { layer -> layer?.takeIf { it.isNotBlank() } }
        .joinToString("\n\n")
        .ifBlank { null }

    /**
     * 把声明过的占位符换掉。**一遍扫完**：替换结果不再被扫（见文件头第 2 条）。
     */
    fun fill(text: String, values: Map<String, String>): String {
        if (text.isEmpty() || values.isEmpty()) return text
        return TOKEN.replace(text) { match -> values[match.value] ?: match.value }
    }
}
