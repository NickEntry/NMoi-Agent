package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject

/**
 * 上下文压缩的入口（D305）。
 *
 * 两步走：`plan` 只算切点（不调模型、不动数据），`run` 真的跑一轮并把结果写进库。
 * 分两步是因为压缩**永久移走一段历史**：先让用户看见"会移走哪一段"，再让他按下去。
 *
 * 密钥跟着供应商的模式走（D302）：多 Key 时从池里挑一把，单 Key 时读那一个文件——
 * 与聊天发请求是同一条规矩，不然"压缩用 A 号、聊天用 B 号"会很难查。
 */
internal object CompressRunner {
    /** 窗口里默认留多少 token 的原文不动。 */
    const val KEEP_RECENT = 8_192

    suspend fun plan(
        context: Context,
        databasePath: String,
        sessionId: String,
        modelId: String,
    ): Result<JSONObject> =
        withStorageHandle(databasePath) { handle ->
            val config = JSONObject()
                .put("storage", handle)
                .put("session", sessionId)
                .put("keep_recent", KEEP_RECENT)
                // 手动压缩（D534）：这一档**不看保留预算**。用户点的是"压"，
                // 不是"看看该不该压"——以前这里不带这个字段，于是窗口还没满时
                // 界面上会回一句"全部内容都在保留预算内，不需要压缩"，而按钮就在那儿。
                .put("manual", true)
            // 切点与判据必须用同一档口径（D494）：带上模型与词表，core 才能按
            // 与上下文面板、绝对线同一个估算器算 `keep_recent`。不带的话它退回
            // 库里存着的 L0 数，用户看到的"留 8192"与实际留下的不是一个量。
            if (modelId.isNotBlank()) {
                config.put("model", modelId)
                val tokenizer = tokenizerChoice(context, modelId)
                tokenizer.path?.let { config.put("tokenizer", it) }
                if (tokenizer.builtin) config.put("tokenizer_builtin", true)
            }
            NmoiFfi.compressPlan(config)
        }

    suspend fun run(
        context: Context,
        databasePath: String,
        sessionId: String,
        provider: ProviderEntry,
        modelId: String,
        keepRecent: Int = KEEP_RECENT,
    ): Result<JSONObject> = withStorageHandle(databasePath) { handle ->
        val key = if (provider.multiKey) {
            KeyPool.pick(context, provider.id)?.value
        } else {
            Vault.load(context, provider.id)
        }
        val config = JSONObject()
            .put("storage", handle)
            .put("session", sessionId)
            .put("keep_recent", keepRecent)
            // 同一个开关（D534）：`plan` 与 `run` 必须算同一个切点，否则
            // 用户看见的"移走 3 条"与真的移走的不是同一批。
            .put("manual", true)
            .put("model", modelId)
            .put(
                "provider",
                JSONObject()
                    .put("id", provider.id)
                    .put("kind", provider.kind)
                    .put("base_url", provider.baseUrl.trim()),
            )
        if (!key.isNullOrBlank()) config.put("api_key", key)
        // 与 `plan` 同一份词表（D494）：两处各算一次、算出来不一样的话，
        // 用户按下的那条切点就和看见的那条不是一个位置。
        val tokenizer = if (modelId.isNotBlank()) tokenizerChoice(context, modelId) else null
        tokenizer?.path?.let { config.put("tokenizer", it) }
        if (tokenizer?.builtin == true) config.put("tokenizer_builtin", true)
        // 这个角色的提示词（D318）：全局那段 + 「压缩」自己那段，站位字符串在发之前填掉。
        // 压缩这条路是核心自己拼请求的，不从这里带进去，面板里写的东西一个字也到不了模型。
        val composed = PromptVars.compose(null, AppSettings.globalSystem(context), AppSettings.roleSystem(context, ModelRole.Compress.key))
        composed?.let { text ->
            config.put("system", PromptVars.fill(text, PromptVars.values(context, ModelRole.Compress)))
        }
        // 提示词覆盖（D514）：界面上改过「压缩脚手架」就带上；没改过不发这个字段，
        // core 那边回落到登记表里的默认正文（空白覆盖在 core 里也会被挡掉）。
        PromptStore.savedBody(databasePath, PromptStore.COMPRESS_DRAFT)?.let { body ->
            config.put("scaffold", body)
        }
        NmoiFfi.compressRun(config)
    }
}
