package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 提示词（D514）。
 *
 * 现在**只有一条真的**：压缩脚手架（`compress.draft`）。界面上另外六条是计划里的
 * L1 / L2 / L3 与质检，代码里还没有——所以它们被标成"还没实现"，而不是摆成能编辑的假开关。
 *
 * # 默认正文从 core 取
 *
 * `catalog()` 问的是 `nmoi_prompts_json()`（core 里那份登记表）。Kotlin 这边**不抄**那段字：
 * 抄一份之后，"编辑页显示的默认值"与"core 真正用的默认值"迟早分叉，而分叉的表现是
 * "我什么都没改，摘要却变了"。
 *
 * # 覆盖值存哪里
 *
 * `settings(prompt, <id>)` → `{"body": "…"}`。放库里而不是 prefs：改过的那段决定摘要怎么写，
 * 跟着库一起导出/恢复才说得通。
 */
internal class PromptSlotInfo(
    val id: String,
    val label: String,
    val body: String,
    val variables: List<String>,
)

internal class PromptCatalog(val slots: List<PromptSlotInfo>, val planned: List<String>)

internal object PromptStore {
    /** 压缩脚手架的 id（`settings(prompt, …)` 的 key）。 */
    const val COMPRESS_DRAFT = "compress.draft"

    /** 计划里的那几条在界面上的名字。**只用于显示**：它们没有正文可编辑。 */
    val PLANNED_LABELS: Map<String, String> = mapOf(
        "compress.fallback.strip" to "L1 Pass A（剔思考块压事实层）",
        "compress.fallback.merge" to "L1 Pass B（合并思考要点）",
        "compress.single" to "L2 单步",
        "compress.segment" to "L3 逐段",
        "compress.merge_segments" to "L3 合并",
        "compress.verify" to "质检（默认关）",
    )

    /** 清单。不需要 storage 句柄（读的是编译进包里的登记表）。 */
    suspend fun catalog(): Result<PromptCatalog> =
        NmoiFfi.prompts().mapCatching { envelope ->
            val slots = mutableListOf<PromptSlotInfo>()
            val rows = envelope.optJSONArray("slots")
            if (rows != null) {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val id = row.optString("id", "")
                    if (id.isEmpty()) continue
                    val variables = mutableListOf<String>()
                    row.optJSONArray("variables")?.let { list ->
                        for (at in 0 until list.length()) {
                            list.optString(at).takeIf { it.isNotBlank() }?.let { variables.add(it) }
                        }
                    }
                    slots.add(
                        PromptSlotInfo(
                            id = id,
                            label = row.optString("label", id),
                            body = row.optString("body", ""),
                            variables = variables,
                        ),
                    )
                }
            }
            val planned = mutableListOf<String>()
            envelope.optJSONArray("planned")?.let { list ->
                for (at in 0 until list.length()) {
                    list.optString(at).takeIf { it.isNotBlank() }?.let { planned.add(it) }
                }
            }
            PromptCatalog(slots = slots, planned = planned)
        }

    /**
     * 用户改过的那一份正文。`null` = 没改过（或改成了空白）。
     *
     * 「没改过」与「改成了空白」在调用点是一件事：都用默认那份。空白覆盖会让模型
     * 自由发挥，比默认更糟（core 的 `usable_override` 也是这么判的）。
     */
    suspend fun savedBody(databasePath: String, id: String): String? =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsGet(handle, SettingsScope.Prompt, id).mapCatching { envelope ->
                val doc = envelope.optJSONObject("doc") ?: return@mapCatching null
                doc.optString("body", "").takeIf { it.isNotBlank() }
            }
        }.getOrNull()

    /** 保存一份覆盖。空白正文**不写**——那是"恢复默认"的意思，调 [reset]。 */
    suspend fun save(databasePath: String, id: String, body: String): Result<Unit> {
        val text = body.trim()
        if (text.isEmpty()) return Result.failure(NmoiFfiException("bad_argument", "正文是空的：要恢复默认请按「恢复默认」"))
        return withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsPut(
                handle,
                SettingsScope.Prompt,
                id,
                JSONObject().put("body", body),
            ).map { }
        }
    }

    /** 恢复默认：删掉那份覆盖（再读就是 core 里那份正文）。 */
    suspend fun reset(databasePath: String, id: String): Result<Unit> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.settingsDelete(handle, SettingsScope.Prompt, id).map { }
        }
}
