package com.nmoi.agent.ui

/**
 * 分享出去的那一份内容（D517）：先把"带哪些东西"定成一份结构，再分别渲染。
 *
 * # 为什么要有这一层
 *
 * 分享面板上有两个开关（思考调用 / 详细信息），下面有两个出口（Markdown / 图片）。
 * 如果两个出口各写一遍"哪些算进去"，迟早出现"MD 里带着思考，图片里没有"——
 * 而用户点的是同一组开关。所以：**结构只有一份**（[sections]），
 * Markdown 与图片都是它的渲染。
 *
 * 这一层不碰 Android（`stampOf` 由调用方传进来），所以能被 JVM 单测打到：
 * `ShareDocTest` 钉的是"开关一开一关，带上的东西怎么变"。
 */
internal data class ShareSection(
    /** 抬头：`我 · 14:05` / `助手 · 14:06`。 */
    val title: String,
    /** 正文。空消息写成一句"（空消息）"，不画一个空块。 */
    val body: String,
    /** 思考与工具（开着「思考调用」才有）。 */
    val extras: List<ShareExtra> = emptyList(),
    /** 元数据一行（开着「详细信息」才有）。 */
    val details: String? = null,
)

/** 一段思考，或者一次工具调用 + 它的结果。 */
internal data class ShareExtra(val label: String, val body: String)

internal object ShareDoc {

    /** 空消息的那一句。与界面上气泡里写的是同一句。 */
    const val EMPTY = "（空消息）"

    /**
     * 选中的消息 → 要带出去的那几段。
     *
     * [stampOf] 由调用方给（界面里是 `stampOf(context, millis)`，单测里给一个假的）——
     * 这一层不该知道时间怎么格式化。
     */
    fun sections(
        picked: List<ChatMessage>,
        includeThinkingTools: Boolean,
        includeDetails: Boolean,
        stampOf: (Long) -> String,
        userName: String,
        assistantName: String,
    ): List<ShareSection> = picked.map { message ->
        ShareSection(
            title = "${if (message.isUser) userName else assistantName} · ${stampOf(message.createdAt)}",
            body = message.content.ifBlank { EMPTY },
            extras = if (includeThinkingTools) extrasOf(message) else emptyList(),
            details = if (includeDetails) detailsOf(message) else null,
        )
    }

    private fun extrasOf(message: ChatMessage): List<ShareExtra> = buildList {
        message.reasoning?.takeIf { it.isNotBlank() }?.let { add(ShareExtra("思考", it)) }
        message.toolArgs.forEach { call ->
            add(ShareExtra("工具调用", "${call.name} ${call.arguments}"))
            if (call.output.isNotBlank()) add(ShareExtra("工具结果", call.output))
        }
    }

    private fun detailsOf(message: ChatMessage): String = buildString {
        append("id=").append(message.id)
        append(" · seq=").append(message.seq)
        append(" · source=").append(message.source)
        append(" · tokens=").append(message.tokens)
        if (message.incomplete) append(" · 未完成")
    }

    /**
     * 同一份结构 → Markdown。
     *
     * 形状与从前那一版逐字一致（`### 抬头` / `<details>` 折思考 / `> 元数据` / `---` 分隔）：
     * 这一次只换了"内容从哪儿来"，不换贴出去的样子。
     */
    fun markdown(sections: List<ShareSection>): String = buildString {
        sections.forEach { section ->
            append("### ").append(section.title).append("\n\n")
            append(section.body).append("\n")
            if (section.extras.isNotEmpty()) {
                append("\n<details><summary>思考与工具调用（")
                append(section.extras.size)
                append(" 段）</summary>\n\n")
                section.extras.forEach { extra ->
                    append("- **").append(extra.label).append("**：")
                    append(extra.body.replace("\n", "\n  "))
                    append("\n")
                }
                append("\n</details>\n")
            }
            section.details?.let { append("\n> ").append(it).append("\n") }
            append("\n---\n\n")
        }
    }
}