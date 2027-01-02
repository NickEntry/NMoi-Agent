package com.nmoi.agent.ui

import android.content.Context

/**
 * 应用级设置（0.15m）：不是某个模型、也不是某个助手的开关都放这儿。
 *
 * 为什么用 SharedPreferences 而不是库里的 `settings` 表：这两项都是"装在这台手机上的
 * 偏好"，跟着库一起导出没有意义（换个设备，压缩窗口该按那台设备的模型重算）。
 */
internal object AppSettings {
    private const val FILE = "nmoi_app_settings"
    private const val KEY_ALLOW_NEW_VERSION = "allow_new_version"
    private const val KEY_DEFAULT_WINDOW = "default_context_window"
    private const val KEY_IMAGE_COMPRESS = "image.compress"
    private const val KEY_AUTO_COMPRESS = "context.auto_compress"
    private const val KEY_APPEND_SEND_TIME = "chat.append_send_time"
    private const val KEY_IMAGE_LONG = "image.long_edge"
    private const val KEY_IMAGE_SHORT = "image.short_edge"
    private const val KEY_IMAGE_QUALITY = "image.quality"
    private const val KEY_MAX_ROUNDS = "turn.max_rounds"
    private const val KEY_SKILL_DESCRIPTION_CHARS = "skills.description_chars"
    private const val KEY_IMPORT_LIMIT_MB = "import.limit_mb"
    private const val KEY_IMAGE_LIMIT = "context.image_limit"
    private const val KEY_VIDEO_LIMIT = "context.video_limit"
    private const val KEY_AUDIO_LIMIT = "context.audio_limit"
    private const val KEY_IMAGE_MODE = "context.image_mode"
    private const val KEY_REGEN_OLD = "turn.regen_old"
    private const val KEY_RETRY = "turn.retry"
    private const val KEY_RETRY_SPEC = "turn.retry.spec"
    private const val KEY_IMAGE_TEMP = "context.image_temp_limit"
    private const val KEY_MEDIA_TOTAL_MB = "context.media_total_mb"
    private const val KEY_BLOCK_UNRELATED = "sessions.block_unrelated"
    private const val KEY_SUGGEST = "context.suggest"
    private const val KEY_ABSOLUTE = "context.absolute"
    private const val KEY_RESERVE = "context.reserve_output"
    private const val KEY_CONTEXT_MODE = "context.mode"
    private const val KEY_NOTE_STATE = "context.note_state"
    private const val KEY_ROUTER_SMALL = "context.router.small"
    private const val KEY_ROUTER_LARGE = "context.router.large"
    private const val KEY_ROUTER_HUGE = "context.router.huge"
    private const val KEY_ROUTER_HEAD = "context.router.head"
    private const val KEY_ROUTER_TAIL = "context.router.tail"
    private const val KEY_UI_REFRESH = "ui.refresh_ms"

    /**
     * 一轮里允许模型"调工具再开口"几次。**0 = 不限制**（D245，默认就是 0）。
     *
     * 一个 agent 该能在一句话里调任意多次工具，只要上下文还装得下——真正的边界是
     * 绝对线（上下文）、用户取消、上游自己的限制。硬性轮数是早期拍的安全阀，
     * 撞上会把话截断。想设闸的人可以显式填个数，到顶后还会再给一轮不带工具的收尾。
     */
    const val DEFAULT_MAX_ROUNDS = 0
    const val MIN_MAX_ROUNDS = 0
    const val MAX_MAX_ROUNDS = 10_000

    /**
     * 技能描述进上下文时最多几个字（D554）。**默认 0 = 不截断**。
     *
     * 以前写死 160。那时技能描述都是一两句人话，160 够；而现在的描述常常把
     * "什么时候用、覆盖哪些东西"全塞在 `description:` 一行里——截到 160 正好切在
     * "Use when …"之前，模型看到的是一句半截的话，于是它不知道这个技能管什么，
     * 也不会去读全文。那种表现是"技能装了但好像没生效"，很难查。
     *
     * 代价说清楚：不截断时这一块随技能数线性变长（十来个技能、每条几百字，约两三千 token）。
     * 觉得吃窗口就填个正数回来；**0 永远是"一个字都不省"**。
     */
    const val DEFAULT_SKILL_DESCRIPTION_CHARS = 0
    const val MAX_SKILL_DESCRIPTION_CHARS = 20_000

    /**
     * 导入 / 下载的体积上限（D567 / 审查 R-05）。**默认 0 = 不限制**。
     *
     * 以前这三条路一点上限都没有：Kelivo 导入把选中的 zip 原样复制进 `cacheDir`、
     * 附件解包对单条目无解压上限、声库下载流式写盘无上限。一个高压缩比的包
     * 或者一个不报长度的下载就能把分区写满——那是资源耗尽，不是权限提升，
     * 但用户看到的是"导入到一半手机卡死"。
     *
     * **默认不限制**是有意的：这一项防的是"来路不明的包"，而正常用户导入自己的
     * 备份时不该先被一个数字拦住。谁在意就自己填一个；填了之后超限会中止并
     * 说清超了多少，而不是静默截断。
     *
     * 单位 MB。上限 100 GB——再大就不是"手机上一个文件"了。
     */
    const val DEFAULT_IMPORT_LIMIT_MB = 0
    const val MAX_IMPORT_LIMIT_MB = 100_000

    /** 图片压缩的出厂值（用户 2026-11-04 定）：开、长边 2048、短边 2048、质量 90%。 */
    const val DEFAULT_IMAGE_LONG = 2048
    const val DEFAULT_IMAGE_SHORT = 2048
    const val DEFAULT_IMAGE_QUALITY = 90

    /**
     * 上下文里最多带几张图（D248）。
     *
     * 20 是用户 2026-11-04 定的默认值。上限取 **100**：三家端点里最弱的 Anthropic 就是 100 张/请求
     * （OpenAI 500、Gemini 3 600）——填得比它大，换一家端点就会 400。
     */
    const val DEFAULT_IMAGE_LIMIT = 20
    const val MAX_IMAGE_LIMIT = 100

    /**
     * 视频与音频各自的默认上限（D526）。比图小一个量级，与 core 那边同一组数。
     *
     * 为什么不共用一个数：一帧图几百 token，10 秒视频就是几千到一万，30 秒录音也是几千。
     * 用"图片 20"那一个数管四类，等于把"允许 20 张图"顺手当成了"允许 20 段视频"。
     */
    const val DEFAULT_VIDEO_LIMIT = 4
    const val DEFAULT_AUDIO_LIMIT = 4

    /**
     * 多媒体上下文总占用上限（MB，D652）。**默认 0 = 不限制**。
     *
     * 超限时这一轮照常全量发，下一次发消息前才把最旧的移出上下文（消息与文件都还在）。
     */
    const val DEFAULT_MEDIA_TOTAL_MB = 0
    const val MAX_MEDIA_TOTAL_MB = 100_000

    fun mediaTotalMb(context: Context): Int =
        prefs(context).getInt(KEY_MEDIA_TOTAL_MB, DEFAULT_MEDIA_TOTAL_MB)
            .coerceIn(0, MAX_MEDIA_TOTAL_MB)

    fun setMediaTotalMb(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(KEY_MEDIA_TOTAL_MB, value.coerceIn(0, MAX_MEDIA_TOTAL_MB))
            .apply()
    }

    /**
     * 阻塞当前会话访问无关会话的文件（D652）。**默认开**。
     *
     * 开着时跨会话工具只能碰「本会话 + 本助手子 AGENT 的会话」；关掉之后任意会话都放行。
     */
    fun blockUnrelatedSessions(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BLOCK_UNRELATED, true)

    fun setBlockUnrelatedSessions(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_BLOCK_UNRELATED, value).apply()
        NLog.i("Settings", "阻塞无关会话文件：${if (value) "开" else "关"}")
    }

    /** 这一轮最多带几张图。**保证在 1..100 之间**：0 张等于把图全关了，超出最弱端点就 400。 */
    fun imageLimit(context: Context): Int {
        val value = prefs(context).getInt(KEY_IMAGE_LIMIT, DEFAULT_IMAGE_LIMIT)
        return value.coerceIn(1, MAX_IMAGE_LIMIT)
    }

    fun setImageLimit(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_IMAGE_LIMIT, value.coerceIn(1, MAX_IMAGE_LIMIT)).apply()
    }

    /** 视频上限（D526）。与图片同一个夹取范围，默认 4。 */
    fun videoLimit(context: Context): Int =
        prefs(context).getInt(KEY_VIDEO_LIMIT, DEFAULT_VIDEO_LIMIT).coerceIn(1, MAX_IMAGE_LIMIT)

    fun setVideoLimit(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_VIDEO_LIMIT, value.coerceIn(1, MAX_IMAGE_LIMIT)).apply()
    }

    /** 音频上限（D526）。默认 4。 */
    fun audioLimit(context: Context): Int =
        prefs(context).getInt(KEY_AUDIO_LIMIT, DEFAULT_AUDIO_LIMIT).coerceIn(1, MAX_IMAGE_LIMIT)

    fun setAudioLimit(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_AUDIO_LIMIT, value.coerceIn(1, MAX_IMAGE_LIMIT)).apply()
    }

    /**
     * 图片清单满了之后还能临时多留几张（D272）。
     *
     * `0` = 关（满了直接丢最旧的）。默认 4：一屏的量——模型连着看几张时，
     * 前面那几张不会在它还没说完结论的时候就被挤掉。
     * 临时那几张活到**下一次思考结束**，然后被收掉。
     */
    const val DEFAULT_IMAGE_TEMP = 4

    fun imageTempLimit(context: Context): Int =
        prefs(context).getInt(KEY_IMAGE_TEMP, DEFAULT_IMAGE_TEMP).coerceIn(0, MAX_IMAGE_LIMIT)

    fun setImageTempLimit(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_IMAGE_TEMP, value.coerceIn(0, MAX_IMAGE_LIMIT)).apply()
    }

    /** 图片模式（D270）：`inline` = 直发（默认），`path` = 只给路径，让模型自己挑。 */
    const val IMAGE_MODE_INLINE = "inline"
    const val IMAGE_MODE_PATH = "path"

    /**
     * 用户发的图怎么进请求。
     *
     * `path` 只在**这一轮真的能调「查看媒体」**时才生效（要读权限，也就是会话绑了工作区）；
     * 否则图会变成"看得见文件名、永远读不到"，比直发更糟——所以 `path` 是"能省就省"，
     * 不是"一定不发"。
     */
    fun imageMode(context: Context): String {
        val value = prefs(context).getString(KEY_IMAGE_MODE, IMAGE_MODE_INLINE).orEmpty()
        return if (value == IMAGE_MODE_PATH) IMAGE_MODE_PATH else IMAGE_MODE_INLINE
    }

    fun setImageMode(context: Context, value: String) {
        val mode = if (value == IMAGE_MODE_PATH) IMAGE_MODE_PATH else IMAGE_MODE_INLINE
        prefs(context).edit().putString(KEY_IMAGE_MODE, mode).apply()
    }

    /**
     * 重试一条**不是最新**的消息时落在哪儿（D284）。
     *
     * `in_place`（默认）= 只换这一条，后面的消息一条都不动——用户点的是 a1，他要的是 a1 换个说法。
     * `truncate` = 整轮替换（删掉后面的），动手前会问一句"会没掉几条"。
     */
    const val REGEN_OLD_IN_PLACE = "in_place"
    const val REGEN_OLD_TRUNCATE = "truncate"

    fun regenOldMessage(context: Context): String {
        val value = prefs(context).getString(KEY_REGEN_OLD, REGEN_OLD_IN_PLACE).orEmpty()
        return if (value == REGEN_OLD_TRUNCATE) REGEN_OLD_TRUNCATE else REGEN_OLD_IN_PLACE
    }

    /**
     * 失败自动重试（D513）。默认**关**。
     *
     * 关着的时候一次 429 就是一次失败；开着的时候 core 会按出厂那张表等一会儿再发，
     * 最长等 180 秒——那段时间界面上只有"在跑"，所以默认不替用户做这个决定。
     */
    fun retry(context: Context): Boolean = prefs(context).getBoolean(KEY_RETRY, false)

    fun setRetry(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RETRY, enabled).apply()
        NLog.i("Settings", "失败自动重试：${if (enabled) "开" else "关"}")
    }

    /** 自动重试的整份编排（D648）：开关 + 模式 + 时刻表 / 间隔 + 三张清单。 */
    fun retrySpec(context: Context): org.json.JSONObject {
        val raw = prefs(context).getString(KEY_RETRY_SPEC, "").orEmpty()
        val spec = if (raw.isBlank()) {
            org.json.JSONObject()
        } else {
            runCatching { org.json.JSONObject(raw) }.getOrElse { org.json.JSONObject() }
        }
        return RetrySpec.withDefaults(spec, enabled = retry(context))
    }

    fun setRetrySpec(context: Context, spec: org.json.JSONObject) {
        prefs(context).edit().putString(KEY_RETRY_SPEC, spec.toString()).apply()
        val enabled = spec.optBoolean("enabled", false)
        if (enabled != retry(context)) setRetry(context, enabled)
    }

    fun setRegenOldMessage(context: Context, value: String) {
        val mode = if (value == REGEN_OLD_TRUNCATE) REGEN_OLD_TRUNCATE else REGEN_OLD_IN_PLACE
        prefs(context).edit().putString(KEY_REGEN_OLD, mode).apply()
    }

    /**
     * 默认模型那六个角色（D289）。
     *
     * 三态：`disabled`（未启用）/ `follow`（跟着当前对话模型）/ `provider|model`（指定）。
     * 每个角色的**初始值**不一样：标题总结 / 聊天建议 / 视觉覆盖 初始未启用；
     * 摘要 / 压缩 / 翻译 初始跟随——这三样永远有活干，没有"关掉"这一说。
     */
    const val ROLE_DISABLED = "disabled"
    const val ROLE_FOLLOW = "follow"

    fun roleValue(context: Context, role: String, followByDefault: Boolean): String {
        val fallback = if (followByDefault) ROLE_FOLLOW else ROLE_DISABLED
        return prefs(context).getString("role.$role", fallback)?.takeIf { it.isNotBlank() } ?: fallback
    }

    fun setRoleValue(context: Context, role: String, value: String) {
        prefs(context).edit().putString("role.$role", value).apply()
    }

    /**
     * 这个角色的**系统提示词**（D298）。空 = 用内置那段，不额外加什么。
     *
     * 为什么存 prefs 而不进库：它是"这台设备上怎么调这个模型"的事，跟会话无关，
     * 也不该跟着导出/导入跑到别人机器上。以后搬进内置册（D293）时这一对函数就是出口。
     */
    fun roleSystem(context: Context, role: String): String =
        prefs(context).getString("role.$role.system", "").orEmpty()

    fun setRoleSystem(context: Context, role: String, text: String) {
        prefs(context).edit().putString("role.$role.system", text).apply()
    }

    /**
     * **所有角色共用**的那段系统提示词（D318）。空 = 没有这一层。
     *
     * 拼法只有一处（`RoleRunner.complete`）：内置那段 → 这一段 → 角色自己那段。
     * 角色那段排最后，所以它压得过这一段——"全局说的"是底，"这个角色说的"是例外。
     *
     * 为什么存 prefs：跟角色那几份一样，是"这台设备上怎么调这些旁路"的事，
     * 跟会话无关，也不该跟着导出/导入跑到别人机器上。
     */
    fun globalSystem(context: Context): String =
        prefs(context).getString("role.global.system", "").orEmpty()

    fun setGlobalSystem(context: Context, text: String) {
        prefs(context).edit().putString("role.global.system", text).apply()
    }

    /**
     * 这个角色的思考强度（D313）。空 = 自动（一个字段都不注）。
     *
     * 档位与聊天页同一套（`auto` / `off` / `low` / `medium` / `high` / `max`），
     * 由 `nmoi_complete_json` 的 `thinking` 带进请求。
     */
    fun roleThinking(context: Context, role: String): String =
        prefs(context).getString("role.$role.thinking", "").orEmpty()

    fun setRoleThinking(context: Context, role: String, value: String) {
        prefs(context).edit().putString("role.$role.thinking", value).apply()
    }

    /**
     * 这个角色自己的世界书（D313）：勾了哪几册。
     *
     * 没设置过 = **一册都不生效**（空集）。跟助手的语义正好相反（那边 `null` = 全部启用册）：
     * 角色是一次性旁路，默认什么设定都不带，老行为一个字不变。
     */
    fun roleLorebooks(context: Context, role: String): List<String> =
        prefs(context).getString("role.$role.lorebooks", "").orEmpty()
            .split(SEP).filter { it.isNotBlank() }

    fun setRoleLorebooks(context: Context, role: String, ids: List<String>) {
        prefs(context).edit().putString("role.$role.lorebooks", ids.joinToString(SEP)).apply()
    }

    /** 册 id 之间的分隔：id 来自导入文件，用肉眼看不见的那个字符，别用逗号。 */
    private const val SEP = "\u001f"

    /**
     * 压缩的两条线（D274）：占"可用预算"的百分比。
     *
     * 建议线到了就发压缩信号（界面上是"该压了"），绝对线到了就**必须先压再发**。
     * 绝对线不许低于建议线——反过来的话建议线永远轮不到，等于把提前压这条线悄悄关掉。
     */
    const val DEFAULT_SUGGEST = 0.45
    const val DEFAULT_ABSOLUTE = 0.55
    const val MIN_SUGGEST = 0.30
    const val MAX_SUGGEST = 0.95
    const val MIN_ABSOLUTE = 0.40
    const val MAX_ABSOLUTE = 0.99

    fun suggestLine(context: Context): Double =
        prefs(context).getFloat(KEY_SUGGEST, DEFAULT_SUGGEST.toFloat()).toDouble()
            .coerceIn(MIN_SUGGEST, MAX_SUGGEST)

    fun setSuggestLine(context: Context, value: Double) {
        prefs(context).edit()
            .putFloat(KEY_SUGGEST, value.coerceIn(MIN_SUGGEST, MAX_SUGGEST).toFloat())
            .apply()
    }

    fun absoluteLine(context: Context): Double =
        prefs(context).getFloat(KEY_ABSOLUTE, DEFAULT_ABSOLUTE.toFloat()).toDouble()
            .coerceIn(MIN_ABSOLUTE, MAX_ABSOLUTE)

    fun setAbsoluteLine(context: Context, value: Double) {
        prefs(context).edit()
            .putFloat(KEY_ABSOLUTE, value.coerceIn(MIN_ABSOLUTE, MAX_ABSOLUTE).toFloat())
            .apply()
    }

    /**
     * 到了**绝对线**要不要自己压一次（2026-11-12）。
     *
     * 默认**关**：压缩会把一段历史移出请求，第一次必须是用户自己按下去的。
     * 开了之后也只认绝对线——建议线只是"该压了"的提示，拿它自动动手会打断正在看的那段。
     */
    fun autoCompress(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS, false)

    fun setAutoCompress(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS, value).apply()
    }

    /** 每条用户消息末尾带上发送时间（D642）。默认关；只改发出去的那一份，库里的正文不动。 */
    fun appendSendTime(context: Context): Boolean =
        prefs(context).getBoolean(KEY_APPEND_SEND_TIME, false)

    fun setAppendSendTime(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_APPEND_SEND_TIME, value).apply()
    }

    /**
     * 给输出留多少 token（D274）。**0 = 按模型算**（`max_tokens`，夹 1024–8192）。
     *
     * 为什么留 0 这个档：大多数模型自己那份 `max_tokens` 就是对的，
     * 硬塞一个数只会让"预留"和模型实际能写多少对不上。
     */
    const val DEFAULT_RESERVE = 0
    const val MIN_RESERVE = 1024
    const val MAX_RESERVE = 8192

    fun reserveOutput(context: Context): Int =
        prefs(context).getInt(KEY_RESERVE, DEFAULT_RESERVE).coerceIn(0, MAX_RESERVE)

    fun setReserveOutput(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_RESERVE, value.coerceIn(0, MAX_RESERVE)).apply()
    }

    /**
     * 界面刷新周期（D277）：流式那一轮的轮询间隔，也是"正在跑"那些秒数的刷新节奏。
     *
     * 默认 **50 ms**（用户 2026-11-07 定的）。这一条不是"越快越好"：
     * 每一拍都要过 JNI 读一次 `turn_busy`，太快只是白烧电。20–500 之间可调。
     */
    const val DEFAULT_UI_REFRESH = 50
    const val MIN_UI_REFRESH = 20
    const val MAX_UI_REFRESH = 500

    fun uiRefreshMs(context: Context): Int =
        prefs(context).getInt(KEY_UI_REFRESH, DEFAULT_UI_REFRESH)
            .coerceIn(MIN_UI_REFRESH, MAX_UI_REFRESH)

    fun setUiRefreshMs(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(KEY_UI_REFRESH, value.coerceIn(MIN_UI_REFRESH, MAX_UI_REFRESH))
            .apply()
    }

    /**
     * 上下文管理档位（D576）：模型对上下文的**编辑权**到哪一档。
     *
     * `full` 全量保留（什么都不做，与普通 AI 客户端一样）/ `rule` 规则路由 /
     * `mark` 模型打标 / `ash` 灰烬模式（完全编辑权）。
     *
     * **默认 `full`**：没选过的用户行为与普通客户端完全一致——不路由、不归档、
     * 不给编辑工具。这是"默认不动用户的东西"。
     *
     * 会话级覆盖在 [ConversationContextMode]：这一条会话自己那一档优先，
     * 没有就用这里的全局默认。
     */
    const val DEFAULT_CONTEXT_MODE = "full"
    val CONTEXT_MODES = listOf("full", "rule", "mark", "ash")

    fun contextMode(context: Context): String {
        val value = prefs(context).getString(KEY_CONTEXT_MODE, DEFAULT_CONTEXT_MODE).orEmpty()
        return if (value in CONTEXT_MODES) value else DEFAULT_CONTEXT_MODE
    }

    fun setContextMode(context: Context, value: String) {
        prefs(context).edit()
            .putString(KEY_CONTEXT_MODE, if (value in CONTEXT_MODES) value else DEFAULT_CONTEXT_MODE)
            .apply()
    }

    /** 内容形态阈值（D275）：小 / 大 / 超大 + 头尾保留量。三个阈值必须递增。 */
    const val DEFAULT_ROUTER_SMALL = 2_000
    const val DEFAULT_ROUTER_LARGE = 8_000
    const val DEFAULT_ROUTER_HUGE = 32_000
    const val DEFAULT_ROUTER_HEAD = 1_000
    const val DEFAULT_ROUTER_TAIL = 1_000

    fun routerValue(context: Context, key: String, fallback: Int): Int =
        prefs(context).getInt(key, fallback).coerceIn(0, 1_000_000)

    fun setRouterValue(context: Context, key: String, value: Int) {
        prefs(context).edit().putInt(key, value.coerceIn(0, 1_000_000)).apply()
    }

    /**
     * 工具描述三态（D577）：`off` 禁用 / `private` 仅自己可见 / `on` 启用。
     *
     * **默认 `private`**：用户 2026-12-15 明确要的——描述写出来自己先看得见，
     * 但不会悄悄改变发给模型的内容。想让它进上下文，得自己开。
     *
     * 会话级覆盖在 [ConversationNoteState]。
     */
    const val DEFAULT_NOTE_STATE = NoteState.DEFAULT_WIRE
    val NOTE_STATES = listOf("off", "private", "on")

    fun noteState(context: Context): String {
        val value = prefs(context).getString(KEY_NOTE_STATE, DEFAULT_NOTE_STATE).orEmpty()
        return if (value in NOTE_STATES) value else DEFAULT_NOTE_STATE
    }

    fun setNoteState(context: Context, value: String) {
        prefs(context).edit()
            .putString(KEY_NOTE_STATE, if (value in NOTE_STATES) value else DEFAULT_NOTE_STATE)
            .apply()
    }

    /**
     * 模型没填上下文窗口时用的参考值。
     *
     * 128k 是现在主流聊天模型的常见窗口。用户要求"没填也要算"——所以它会在压缩判据里
     * 当分母用；界面上也会说明"这个数是按默认值算的"，免得用户以为模型报了 128k。
     */
    const val DEFAULT_WINDOW = 1_048_576

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 重试时结果落成新版本（`true`，默认）还是覆盖当前版（`false`）——D185。 */
    fun allowNewVersion(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ALLOW_NEW_VERSION, true)

    fun setAllowNewVersion(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALLOW_NEW_VERSION, value).apply()
    }

    /** 压缩判据的默认窗口。**保证 > 0**：分母为 0 的判据比没有判据更糟。 */
    fun defaultContextWindow(context: Context): Int {
        val value = prefs(context).getInt(KEY_DEFAULT_WINDOW, DEFAULT_WINDOW)
        return if (value > 0) value else DEFAULT_WINDOW
    }

    fun setDefaultContextWindow(context: Context, value: Int) {
        if (value > 0) {
            prefs(context).edit().putInt(KEY_DEFAULT_WINDOW, value).apply()
        }
    }

    /**
     * 发图前压不压、压到多大。**默认开**：手机拍的图动辄 4–8 MB，
     * 原样发出去既慢又贵（按 token 算钱的模型尤其），而 2048 长边对聊天够用。
     */
    fun imageCompress(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IMAGE_COMPRESS, true)

    fun setImageCompress(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_IMAGE_COMPRESS, value).apply()
    }

    /** 长边上限（像素）。**保证 > 0**：0 会让缩放算出一个空图。 */
    fun imageLongEdge(context: Context): Int {
        val value = prefs(context).getInt(KEY_IMAGE_LONG, DEFAULT_IMAGE_LONG)
        return if (value > 0) value else DEFAULT_IMAGE_LONG
    }

    fun setImageLongEdge(context: Context, value: Int) {
        if (value > 0) prefs(context).edit().putInt(KEY_IMAGE_LONG, value).apply()
    }

    fun imageShortEdge(context: Context): Int {
        val value = prefs(context).getInt(KEY_IMAGE_SHORT, DEFAULT_IMAGE_SHORT)
        return if (value > 0) value else DEFAULT_IMAGE_SHORT
    }

    fun setImageShortEdge(context: Context, value: Int) {
        if (value > 0) prefs(context).edit().putInt(KEY_IMAGE_SHORT, value).apply()
    }

    /** 质量（1–100）。夹住而不是报错：滑到 0 只是"看不清"，不该拦住发送。 */
    fun imageQuality(context: Context): Int =
        prefs(context).getInt(KEY_IMAGE_QUALITY, DEFAULT_IMAGE_QUALITY).coerceIn(1, 100)

    fun setImageQuality(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_IMAGE_QUALITY, value.coerceIn(1, 100)).apply()
    }

    /**
     * 工具轮数上限（D244）。**这是安全阀，不是产品决定**——防的是模型无限调工具。
     * 撞上会 `finished=false`，界面显示"没收尾"。所以默认给 32，并且允许用户调。
     */
    fun maxRounds(context: Context): Int =
        prefs(context).getInt(KEY_MAX_ROUNDS, DEFAULT_MAX_ROUNDS)
            .coerceIn(MIN_MAX_ROUNDS, MAX_MAX_ROUNDS)

    /** 界面上那一行怎么念：0 读作"不限制"。 */
    fun maxRoundsLabel(context: Context): String =
        maxRounds(context).let { if (it <= 0) "不限制" else "$it 轮" }

    fun setMaxRounds(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(KEY_MAX_ROUNDS, value.coerceIn(MIN_MAX_ROUNDS, MAX_MAX_ROUNDS))
            .apply()
    }

    /**
     * 技能描述进上下文时最多几个字（D554）。**0 = 不截断**，这也是默认。
     *
     * 负数当 0 处理：界面上只让填数字，而"负几个字"没有意义，
     * 与其报错拦住发送，不如当成"不限制"——那正是用户最可能的意思。
     */
    fun skillDescriptionChars(context: Context): Int =
        prefs(context).getInt(KEY_SKILL_DESCRIPTION_CHARS, DEFAULT_SKILL_DESCRIPTION_CHARS)
            .coerceIn(0, MAX_SKILL_DESCRIPTION_CHARS)

    fun setSkillDescriptionChars(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(
                KEY_SKILL_DESCRIPTION_CHARS,
                value.coerceIn(0, MAX_SKILL_DESCRIPTION_CHARS),
            )
            .apply()
    }

    /** 那一行右边的摘要：0 读作"不截断"，别让用户去猜 0 是什么意思。 */
    fun skillDescriptionLabel(context: Context): String =
        skillDescriptionChars(context).let { if (it <= 0) "不截断" else "$it 字" }

    /**
     * 导入 / 下载的体积上限（D567）。**0 = 不限制**，这也是默认。
     *
     * 单位 MB；界面上的输入框也按 MB 收。内部一律折成字节给调用方（见 [importLimitBytes]）——
     * 让每个调用点各乘一次 1024 * 1024，迟早有一处乘错。
     */
    fun importLimitMb(context: Context): Int =
        prefs(context).getInt(KEY_IMPORT_LIMIT_MB, DEFAULT_IMPORT_LIMIT_MB)
            .coerceIn(0, MAX_IMPORT_LIMIT_MB)

    fun setImportLimitMb(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(KEY_IMPORT_LIMIT_MB, value.coerceIn(0, MAX_IMPORT_LIMIT_MB))
            .apply()
    }

    /** 上面那个数折成字节。`0` = 不限制，调用方据此跳过检查。 */
    fun importLimitBytes(context: Context): Long =
        importLimitMb(context).toLong() * 1024L * 1024L

    /** 那一行右边的摘要：0 读作"不限制"。 */
    fun importLimitLabel(context: Context): String =
        importLimitMb(context).let { if (it <= 0) "不限制" else "$it MB" }

    /** 一行摘要，给设置索引页那一行用。 */
    fun summary(context: Context): String =
        "默认窗口 ${defaultContextWindow(context)} · 新版本" +
            if (allowNewVersion(context)) "开" else "关"
}