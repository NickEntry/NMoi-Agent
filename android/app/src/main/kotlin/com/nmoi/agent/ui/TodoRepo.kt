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

    /**
     * 读一份清单。**读不出来给空表**——这是有意的，代价要写在这儿（类型 7）。
     *
     * 三处调用点都是"显示"：托管判据那边要的是一个条数，面板那边要的是几行。
     * 读失败时给空表，表现出来是"清单是空的"；给 `Result` 的话，这三处各要写一遍
     * 失败提示，而其中两处（判据、回执）根本没有地方显示它。
     *
     * 代价是：**库真的坏了的时候，用户看到的是"清单是空的"，不是"读不出来"**。
     * 这一条在 D544 里认了——清单是可再生的（模型下一轮会重记），而把它显示成
     * "读失败"会让一个能继续跑的会话看起来像坏了。真正要紧的是 `pending` 那个数：
     * 它偏小会让托管提前停，而那是"停下来等用户"，不是"悄悄做错"。
     */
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
