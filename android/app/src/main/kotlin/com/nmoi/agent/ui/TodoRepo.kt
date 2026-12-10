package com.nmoi.agent.ui

/**
 * 界面这一侧读 To-Do（D541）。**只读**——写全在 core 的 `Todo` 工具里。
 *
 * 为什么界面不能写：清单是模型自己管的东西，界面插一手会出现"用户改了一条、
 * 模型不知道、下一轮按旧的做"这种两边各有一份答案的状态。用户想改就说一句，
 * 让模型去改。
 */
internal object TodoRepo {

    /** 一条待办。`state` 是 `open` / `doing` / `done`（wire 值，直接照 core 的）。 */
    data class Row(
        val id: String,
        val text: String,
        val state: String,
        val note: String = "",
    )

    suspend fun load(databasePath: String, sessionId: String): List<Row> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.todo(handle, sessionId).map { envelope ->
                val items = envelope.optJSONArray("items") ?: return@map emptyList()
                buildList {
                    for (index in 0 until items.length()) {
                        val row = items.optJSONObject(index) ?: continue
                        val id = row.optString("id", "").trim()
                        if (id.isEmpty()) continue
                        add(
                            Row(
                                id = id,
                                text = row.optString("text", ""),
                                state = row.optString("state", "open"),
                                note = row.optString("note", ""),
                            ),
                        )
                    }
                }
            }
        }.getOrElse { emptyList() }

    /** 未完成几条。托管模式那一屏要显示它（"还剩 3 条"）。 */
    suspend fun pending(databasePath: String, sessionId: String): Int =
        load(databasePath, sessionId).count { it.state != "done" }
}
