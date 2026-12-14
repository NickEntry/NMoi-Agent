package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 这一条会话自己的作者注释与示例消息（D554）。
 *
 * # 三态，不是两态
 *
 * | 库里 | 请求里 |
 * |---|---|
 * | 没有这个 key | 用**助手**那一份（跟随） |
 * | 有，内容不空 | 用**会话**这一份（覆盖）——别的会话一条都不受影响 |
 * | 有，内容是空的 | **一份都不带**（关掉）——不是"退回助手那份" |
 *
 * 第三态是这一件事的全部意思：`清空` 与 `没设过` 在请求里长得一样（都是不发这一段），
 * 而在语义上是两件事——前者是用户明确说"这一条不要"，后者是"跟着助手走"。
 *
 * 判据只靠两样：**有没有那个 key**、**文档里内容空不空**。不另存一个布尔：
 * 那个布尔迟早会和内容打架，而打架的时候用户看到的是"我关了它还在"（D547 同一条理由）。
 *
 * # 为什么放在 `conversation` 这个 scope，不塞进会话行
 *
 * 与 `WatchRepo` 同一个理由：它是"一条会话的一份设置"，走 `settings` 就自带版本号、
 * 修复记录、导入导出，不必为它加列、加一次迁移。
 *
 * # 为什么不写进助手页
 *
 * 助手页那一张卡改的是**助手级**的一份，新建的会话都从它复制。这一层是"就这一条不同"，
 * 改的是会话。两处都能改同一件事的时候，界面上要能一眼分出改的是哪一级——
 * 所以入口在聊天页，标题写「这一条会话」。
 */
internal sealed interface AnnotationsSource {
    /** 库里没有这一条会话的那一份：跟助手。 */
    data object Follow : AnnotationsSource

    /**
     * 这一条自己的那一份。
     *
     * [annotations] 的 `isSet` 为假 = **关掉**（这一条一份都不带），不是跟随。
     */
    data class Own(val annotations: Annotations) : AnnotationsSource
}

internal object ConversationAnnotations {

    /** `annotations/<会话 id>`。前缀与 `watch/<会话 id>` 同形，一眼看出是哪个 scope 的东西。 */
    private const val PREFIX = "annotations"

    /** 会话 id 会是空串吗：还没落库的会话有，那时不该写出 `annotations/` 这种键。 */
    fun key(sessionId: String): String = "$PREFIX/$sessionId"

    /**
     * 读这一条会话的那一份。**读不出来当跟随**（不是当关掉）。
     *
     * 两种读不出来：库里没有（`missing`）、文档坏了被重置（`reset`）。两种都退回助手那一份——
     * 那是最接近"用户什么都没说"的结果。反过来（当成关掉）会让助手那份作者注释**静默消失**。
     */
    suspend fun load(databasePath: String, sessionId: String): AnnotationsSource {
        if (sessionId.isBlank()) return AnnotationsSource.Follow
        // 里面那一层已经是 `AnnotationsSource` 了，这里只把它包成 `Result` 交出去：
        // `withStorageHandle` 的 lambda 必须返回 `Result<T>`，直接返回一个值会编译不过。
        return withStorageHandle(databasePath) { handle ->
            Result.success(loadOn(handle, sessionId))
        }.getOrDefault(AnnotationsSource.Follow)
    }

    /**
     * 同上，但复用**已经开着的句柄**。
     *
     * 组请求那一处本来就在 `withStorageHandle` 里面，再走一次 [load] 就是同一个回合
     * 开两次库（本机量到一次 530 ms 上下）。同一个连接上先后两次调用就是同一件事。
     */
    suspend fun loadOn(handle: Long, sessionId: String): AnnotationsSource {
        if (sessionId.isBlank()) return AnnotationsSource.Follow
        return NmoiFfi.settingsGet(handle, SettingsScope.Conversation, key(sessionId))
            .onFailure { NLog.w("Annotations", "读会话作者注释失败：${it.message}") }
            .map { envelope -> sourceOf(envelope) }
            .getOrDefault(AnnotationsSource.Follow)
    }

    /**
     * 写这一条会话的那一份。**空内容也写**——那正是"关掉"那个状态。
     *
     * 与助手那边相反（助手那边空着就整段不写）：那边空 = 没配，写不写都一样；
     * 这边空 = 明确关掉，不写的话就退回跟随了。
     */
    suspend fun save(
        databasePath: String,
        sessionId: String,
        annotations: Annotations,
    ): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            // 形状与助手那份一字不差：`Annotations.toJson()` 只此一份，
            // core 收到的永远是它读得懂的那一段（D547 那条坑）。
            val doc = JSONObject(annotations.toJson())
            NmoiFfi.settingsPut(handle, SettingsScope.Conversation, key(sessionId), doc)
                .onSuccess {
                    NLog.i(
                        "Annotations",
                        "会话 $sessionId 的作者注释：${if (annotations.isSet) "这一条单设" else "关掉"}",
                    )
                }
                .onFailure { NLog.w("Annotations", "写会话作者注释失败：${it.message}") }
                .map { }
        }
    }

    /** 回到跟随：整份文档删掉，不留"空的但存在"那种半截状态。 */
    suspend fun clear(databasePath: String, sessionId: String): Result<Unit> {
        if (sessionId.isBlank()) return Result.success(Unit)
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Conversation, key(sessionId)).map { }
        }
    }
}

/**
 * 三态的判据，**不碰 JSON**（`org.json` 在 JVM 单测里是桩，D544）。
 *
 * @param present 库里有没有这个 key（`settings_get` 的 `state == "ready"`）
 * @param parsed 读到并解析出来的那一份；读坏了给 `null`
 */
internal fun sourceOf(present: Boolean, parsed: Annotations?): AnnotationsSource =
    if (present && parsed != null) {
        AnnotationsSource.Own(parsed)
    } else {
        AnnotationsSource.Follow
    }

/**
 * 从 `settings_get` 的回执里判三态。只做"取字段 + 交给人判"，
 * 判还是上面那一条判——两处各判一次，迟早有一处把"读坏了"当成"关掉了"。
 */
internal fun sourceOf(envelope: JSONObject?): AnnotationsSource {
    val doc = envelope?.takeIf { it.optString("state", "") == "ready" }?.optJSONObject("doc")
        ?: return sourceOf(false, null)
    return sourceOf(true, parseAnnotationsOrNull(doc.toString()))
}

/**
 * 组请求时实际要带的那一份。`null` = 这一段一个字都不发。
 *
 * 这条函数就是三态的全部实现，`TurnRepository` 只调它一次。
 */
internal fun effectiveAnnotations(
    source: AnnotationsSource,
    assistant: Annotations,
): Annotations? = when (source) {
    AnnotationsSource.Follow -> assistant.takeIf { it.isSet }
    is AnnotationsSource.Own -> source.annotations.takeIf { it.isSet }
}

/** 界面上那一行右边写什么。三种说法对应三态，别合成一句。 */
internal fun annotationsStateLabel(source: AnnotationsSource): String = when (source) {
    AnnotationsSource.Follow -> "跟随助手"
    is AnnotationsSource.Own -> if (source.annotations.isSet) "这一条单设" else "这一条关掉"
}
