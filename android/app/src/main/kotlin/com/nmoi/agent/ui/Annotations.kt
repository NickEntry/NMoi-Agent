package com.nmoi.agent.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * 作者注释与示例消息（D547）：`annotations` 这一段 JSON 的形状。
 *
 * # 为什么在这里定义，不在 core
 *
 * core 那边（`crates/core/src/annotations.rs`）已经有一份完整的 `Annotations`，
 * 而且 FFI 收的就是它那一份 JSON。这一层只做**同一形状的 Kotlin 镜像**——
 * 界面要能改它，就得有 Kotlin 类型；而"照 core 抄一份"这种事，
 * 抄错的代价是"界面上改了、请求里没有"。
 *
 * 所以字段名与 `annotations.rs` 的 `serde` 名一字不差，并且有一张表说明对应关系
 * （见 [AuthorNote] / [ExampleLine] 的注释）。**改那边要改这边。**
 *
 * # 为什么不做成"两样各自一份文档"
 *
 * core 的 `Annotations` 是一个结构体，FFI 收一个字符串。分成两个 key 存的话，
 * 拼的时候要保证两段一起进去，而"只配了一半"的状态没有任何意义。
 */
internal data class Annotations(
    val note: AuthorNote = AuthorNote(),
    val examples: List<ExampleLine> = emptyList(),
) {
    /** 有没有配任何一样。空的时候不必往请求里塞这一段。 */
    val isSet: Boolean get() = note.isSet || examples.any { it.text.isNotBlank() }

    /** 拼成 FFI 收的那一段 JSON。 */
    fun toJson(): String {
        val examples = JSONArray()
        for (line in this.examples) {
            if (line.text.isBlank()) continue
            examples.put(
                JSONObject()
                    // core 的 `ExampleMessage.from_user`：`true` = 用户说的。
                    .put("from_user", line.fromUser)
                    .put("text", line.text),
            )
        }
        return JSONObject()
            .put("note", note.toJson())
            .put("examples", JSONObject().put("messages", examples))
            .toString()
    }
}

/**
 * 作者注释（对应 core 的 `AuthorNote`）。
 *
 * 空内容 = 没有。**不设 enabled 开关**：清空内容就是关掉（与 core 同一个判断），
 * 多一个开关就多一个"关着但内容还在"的摆不明白的状态。
 */
internal data class AuthorNote(
    /** `content`。空 = 没有。 */
    val content: String = "",
    /**
     * `at_top`：顶部还是底部。
     *
     * 与 [depth] 的关系照抄 ST：**`depth` 优先**（`anchor()` 里就是那个顺序）。
     * 两个都设了的时候，用户以为选的是顶部，实际按深度插——所以界面上
     * 设了深度就把那两颗置灰并说明。
     */
    val atTop: Boolean = false,
    /** `depth`：从末尾往前数第几条之前。`null` = 不按深度插。 */
    val depth: Int? = null,
    /** `frequency.every`：每 N 条重复一次。`0` = 只插一次。 */
    val every: Int = 0,
    /**
     * `role`：伪装成哪个角色。wire 值是 `SYSTEM` / `USER` / `ASSISTANT`
     * （core 的 `InjectionRole` 是 `SCREAMING_SNAKE_CASE`）。
     *
     * **大小写必须对**：core 那边 `role` 是枚举，`"user"` 会让**整段**反序列化失败
     * （`unknown variant \`user\``）——作者注释与示例消息会一起进不去请求，
     * 而界面上看起来还配着。所以读写两端都过 [normalizeRole]。
     */
    val role: String = "USER",
) {
    val isSet: Boolean get() = content.isNotBlank()

    /** 界面上那一行写什么：位置 + 频率，一句说完。 */
    fun positionLabel(): String = buildString {
        if (depth != null) {
            append("从末尾数第 ${depth + 1} 条之前")
        } else {
            append(if (atTop) "系统提示之后" else "最后面")
        }
        if (every > 0) append(" · 每 $every 条重复")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("content", content)
        .put("at_top", atTop)
        // `depth` 是 `Option<usize>`：`null` 要写成 JSON null，不能省略——
        // 省略了 serde 用 `default()` 也是 None，两种都能读；但显式写 null
        // 让"这一份里有没有这个字段"这件事在导出的 JSON 里看得出来。
        .put("depth", depth ?: JSONObject.NULL)
        .put("frequency", JSONObject().put("every", every.coerceAtLeast(0)))
        .put("role", role)
}

/**
 * 把任意来源的 `role` 归一成 core 认的那三个。
 *
 * 为什么要归一而不是照抄：这一份 JSON 可能是**手改过的导出文件**、或者是更早版本写的。
 * core 那边是枚举，认不出就整段失败——`unknown variant \`user\`` 会让作者注释与示例消息
 * 一起进不去请求，而界面上一切正常。**认不出的退回 `USER`**：那是默认值，
 * 也是这三者里最不容易"改变权重"的一个。
 */
internal fun normalizeRole(raw: String): String = when (raw.trim().uppercase()) {
    "SYSTEM" -> "SYSTEM"
    "ASSISTANT" -> "ASSISTANT"
    else -> "USER"
}

/** 示例消息里的一条（对应 core 的 `ExampleMessage`）。 */
internal data class ExampleLine(
    /** `from_user`：`true` = 用户说的。 */
    val fromUser: Boolean = true,
    val text: String = "",
) {
    /** 界面上那一边的标签。 */
    val sideLabel: String get() = if (fromUser) "用户" else "助手"
}

/**
 * 解析 FFI 那一段 JSON（也就是我们写进去的那一份）。
 *
 * **认不出来就当没配**：这一段是"请求里插进去的东西"，读坏了最坏的结果是
 * 那一段话不进请求（用户会立刻发现），而不是把一份错的内容发出去。
 * 与 `TodoRepo.load` 那条静默是同一类，代价也写在那里。
 *
 * 会话级覆盖那里**不能用这一条**：那一层的"当没配"意思是"跟随助手"，
 * 而"当没配"与"关掉"是两件事（D554）。那边用 [parseAnnotationsOrNull]。
 */
internal fun parseAnnotations(raw: String?): Annotations =
    parseAnnotationsOrNull(raw) ?: Annotations()

/**
 * 同上，但读不出来给 `null`——把"没有这一段"与"这一段读坏了"分开。
 *
 * 为什么需要分开：会话级覆盖（D554）的三态里，`null` 与"空的一份"是两种完全不同的
 * 结果（跟随助手 / 一份都不带）。这里要是像 [parseAnnotations] 那样把读坏的也当成
 * 空的一份，一份坏文档就会让**助手那份作者注释也消失**——静默、而且看起来像"我明明配了"。
 */
internal fun parseAnnotationsOrNull(raw: String?): Annotations? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val root = JSONObject(raw)
        val note = root.optJSONObject("note")?.let { row ->
            AuthorNote(
                content = row.optString("content", ""),
                atTop = row.optBoolean("at_top", false),
                depth = if (row.has("depth") && !row.isNull("depth")) {
                    row.optInt("depth", 0).coerceAtLeast(0)
                } else {
                    null
                },
                every = row.optJSONObject("frequency")
                    ?.optInt("every", 0)?.coerceAtLeast(0) ?: 0,
                role = normalizeRole(row.optString("role", "USER")),
            )
        } ?: AuthorNote()
        val examples = root.optJSONObject("examples")
            ?.optJSONArray("messages")
            ?.let { array ->
                buildList {
                    for (index in 0 until array.length()) {
                        val row = array.optJSONObject(index) ?: continue
                        add(
                            ExampleLine(
                                fromUser = row.optBoolean("from_user", true),
                                text = row.optString("text", ""),
                            ),
                        )
                    }
                }
            }
            .orEmpty()
        Annotations(note = note, examples = examples)
    }.getOrElse { failure ->
        NLog.w("Annotations", "作者注释读不出来：${failure.message}")
        null
    }
}
