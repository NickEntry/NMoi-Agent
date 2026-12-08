package com.nmoi.agent.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 按角色跑一次「一次性补全」（D291）。
 *
 * 只做一件事：把「默认模型」里这个角色的配置（供应商 + 模型）翻成 `nmoi_complete` 的入参。
 * 没有会话、不落库——这类旁路不该在历史里留下假对话（D158 的理由）。
 *
 * 现在接上的消费者有两个：**视觉覆盖**（发图时先转录成文字）与**听觉覆盖**
 * （发音频时先转写成文字）。主模型收不收这些附件都不影响——它拿到的是文字。
 */
internal object RoleRunner {
    /**
     * 视觉覆盖那段固定提示词。
     *
     * 要的是**转录**：看得见的人不需要，看不见的那个模型需要的正是"图里到底有什么"。
     * 所以这里点明"不要评论、不要建议、不要总结成一句话"——那三种是模型的默认反应。
     */
    const val VISION_PROMPT =
        "把这张图里的内容完整转录成文字，写给一个看不见这张图的人。\n\n" +
            "要写到：画面里有什么（人物 / 物体 / 界面），图上的文字原样抄下来，布局与先后顺序，" +
            "颜色与状态（例如按钮是亮的还是灰的、哪一行被选中），以及一眼能看出含义的细节" +
            "（报错信息、进度、数字、光标位置）。\n\n" +
            "不要评论，不要给建议，不要总结成一句话。看不清的地方写「看不清」，不要猜。"

    /**
     * 听觉覆盖那段固定提示词。
     *
     * 与视觉那份同一个理由：要的是**转写**，不是评论。多要两样东西——
     * 谁在说（分辨得出几个人时就分），以及时间点（几分钟处说了什么，
     * 主模型后面要"回到 12:30 那句"时才找得到）。
     */
    const val AUDIO_PROMPT =
        "把这段音频里的话完整转写成文字，写给一个听不见这段音频的人。\n\n" +
            "要写到：谁在说话（能分清几个人就分开写，分不清就写「说话人」）、说了什么（原话，不要概括）、" +
            "语气与状态（在笑、在犹豫、在喊、背景里有杂音）、以及大致的时间点" +
            "（每一段前面标一个 [分:秒]，从音频开头算）。\n\n" +
            "听不清的地方写「[听不清]」，不要猜。不要评论，不要给建议，不要总结成一句话。"

    /** 这个角色要用的 (供应商, 模型)；`null` = 不启用（未启用 / 跟随 / 供应商没了）。 */
    suspend fun target(
        context: Context,
        databasePath: String,
        role: ModelRole,
    ): Pair<ProviderEntry, String>? = withContext(Dispatchers.IO) {
        val raw = AppSettings.roleValue(context, role.key, role.followByDefault)
        // `disabled` / `follow` 都不是"指定了模型"：跟随 = 用同一个模型，旁路没有意义。
        if (!raw.contains('|')) return@withContext null
        val providerId = raw.substringBefore('|').trim()
        val modelId = raw.substringAfter('|').trim()
        if (providerId.isEmpty() || modelId.isEmpty()) return@withContext null
        val provider = ProviderRepository.load(databasePath, providerId).getOrNull()
            ?: return@withContext null
        if (provider.baseUrl.isBlank()) return@withContext null
        provider to modelId
    }

    /** 跑一次补全。`null` = 这个角色没指定模型（调用方按"这条旁路不启用"走）。 */
    suspend fun complete(
        context: Context,
        databasePath: String,
        role: ModelRole,
        prompt: String,
        system: String? = null,
        images: List<PendingImage> = emptyList(),
        audio: List<PendingFile> = emptyList(),
    ): String? = withContext(Dispatchers.IO) {
        val (provider, model) = target(context, databasePath, role) ?: return@withContext null
        // 三层拼在一处（D318）：内置那段（调用方给的 `system`）→ 全局 → 这个角色自己的。
        // 角色那段排最后，所以它压得过全局那段；全局那段是"这些旁路共用的底"。
        // 空串一律当没有——发一个空 system 会让某些上游把它当成"清空系统提示"。
        val global = AppSettings.globalSystem(context)
        val own = AppSettings.roleSystem(context, role.key)
        // 站位字符串（D316）：`<ContextMode>` 这类在**发请求之前**换成当前状态，
        // 于是同一段提示词能按档位分叉。没声明的原样留着，不猜。
        val systemText = PromptVars.compose(system, global, own)
        val merged = systemText?.let { PromptVars.fill(it, PromptVars.values(context, role)) }
        val picked = if (provider.multiKey) KeyPool.pick(context, provider.id) else null
        val key = if (provider.multiKey) picked?.value else Vault.load(context, provider.id)
        // 这个角色自己的思考强度与世界书（D313）。世界书空集 = 一册都不带，老行为不变。
        val thinking = AppSettings.roleThinking(context, role.key).trim()
        val books = AppSettings.roleLorebooks(context, role.key)
        val lorebook = if (books.isEmpty()) {
            null
        } else {
            LorebookStore.filterBy(LorebookStore.library(context), books).toString()
        }
        val config = JSONObject()
            .put(
                "provider",
                JSONObject()
                    .put("id", provider.id)
                    .put("kind", provider.kind)
                    .put("base_url", provider.baseUrl.trim())
                    .also { row -> if (key != null) row.put("api_key", key) },
            )
            .put("model", model)
            .put("prompt", prompt)
            .also { row -> merged?.let { row.put("system", it) } }
            .also { row -> if (thinking.isNotEmpty()) row.put("thinking", thinking) }
            .also { row -> lorebook?.let { row.put("lorebook", it) } }
            .also { row ->
                if (images.isNotEmpty()) {
                    val array = JSONArray()
                    images.forEach { image ->
                        array.put(JSONObject().put("mime", image.mime).put("data", image.data))
                    }
                    row.put("images", array)
                }
            }
            .also { row ->
                // 音频与图走同一个 `request.images`，块形状由 kind 决定（`input_audio`）。
                if (audio.isNotEmpty()) {
                    val array = JSONArray()
                    audio.forEach { file ->
                        array.put(
                            JSONObject()
                                .put("mime", file.mime)
                                .put("data", file.data)
                                .put("name", file.name),
                        )
                    }
                    row.put("audio", array)
                }
            }
        val result = NmoiFfi.complete(config)
        // 旁路失败不出声，但钥匙被拒这件事要说给池子听（D315）：下一轮换一把。
        val refused = (result.exceptionOrNull() as? NmoiFfiException)?.status
            ?.takeIf { it == 401 || it == 403 }
        if (refused != null) {
            picked?.let { key -> KeyPool.markError(context, provider.id, key.id) }
        }
        result.getOrThrow().optString("text").trim()
    }

    /**
     * 视觉覆盖：把这几张图转录成一段文字。
     *
     * `null` = 没启用（照旧把图发给主模型）。一张一段、各自带标号：四张图一起喂，
     * 模型常常只描述最后一张，而用户要的是"这四张分别是什么"。
     */
    /**
     * 听觉覆盖：把这几段音频转写成文字。
     *
     * `null` = 没启用（音频文件照旧当文件发下去，主模型读不读得到由它自己说）。
     * 一个文件一段、各自带名字：三段录音一起喂，模型会把它们连成一段话。
     *
     * # 两条路，先走便宜的（D523 / D528）
     *
     * 1. 配了 **ASR**（`files/asr.json`，OpenAI 兼容的 `/audio/transcriptions`）→ 走它。
     *    几秒回一段文字，按请求计费，长音频也不贵。
     * 2. 没配 ASR、但配了 **`ModelRole::Audio`** → 让多模态模型自己听。
     *    只有少数模型吃、按 token 计费、长音频很贵——它是**兜底**，不是首选。
     *
     * 两条都没配就返回 `null`（调用方按"这条旁路不启用"走）。
     * ASR 失败**不降级**到模型自己听：那会把一段 30 秒的录音悄悄变成一次昂贵的多模态请求，
     * 而用户以为只是转写挂了。失败就返回 `null`，让调用方把音频原样发下去。
     */
    suspend fun transcribeAudio(
        context: Context,
        databasePath: String,
        files: List<PendingFile>,
    ): String? = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext null
        if (AsrRepository.configured(context)) {
            return@withContext transcribeWithAsr(context, files)
        }
        if (target(context, databasePath, ModelRole.Audio) == null) return@withContext null
        val parts = ArrayList<String>()
        files.forEach { file ->
            val text = complete(
                context = context,
                databasePath = databasePath,
                role = ModelRole.Audio,
                prompt = AUDIO_PROMPT,
                audio = listOf(file),
            ) ?: return@withContext null
            if (text.isBlank()) return@withContext null
            parts.add("〔${file.name} 的转写〕\n${text.trim()}")
        }
        parts.joinToString("\n\n").ifBlank { null }
    }

    /**
     * 走 ASR 那一套。一个文件一次请求（对面一次只收一个 `file`）。
     *
     * 任何一段失败就整体返回 `null`：一半转写一半原音频，模型会以为后面那段是"另一件事"。
     */
    private fun transcribeWithAsr(context: Context, files: List<PendingFile>): String? {
        val settings = AsrRepository.load(context) ?: return null
        val key = AsrRepository.key(context)
        val parts = ArrayList<String>()
        for (file in files) {
            val bytes = base64Decode(file.data) ?: run {
                NLog.w("Asr", "${file.name} 的 base64 解不开，这一轮不转写")
                return null
            }
            val request = AsrRepository.requestOf(
                settings = settings,
                key = key,
                fileName = file.name,
                mime = file.mime,
                bytes = bytes,
            ) ?: return null
            val started = System.currentTimeMillis()
            val result = AsrClient.transcribe(request)
            val elapsed = System.currentTimeMillis() - started
            val text = result.getOrElse { failure ->
                NLog.w("Asr", "${file.name} 转写失败（${elapsed} ms）：${failure.message}")
                AsrRepository.save(
                    context,
                    settings.copy(lastError = failure.message.orEmpty().take(300)),
                )
                return null
            }
            AsrRepository.save(context, settings.copy(lastOkAt = System.currentTimeMillis(), lastError = ""))
            NLog.i("Asr", "${file.name} 转写完成：${text.length} 字（${elapsed} ms）")
            parts.add("〔${file.name} 的转写〕\n${text.trim()}")
        }
        return parts.joinToString("\n\n").ifBlank { null }
    }

    /** base64 解码。`PendingFile.data` 是标准 base64（与 `parse_images` 同一份形状）。 */
    private fun base64Decode(text: String): ByteArray? = runCatching {
        android.util.Base64.decode(text, android.util.Base64.DEFAULT)
    }.getOrNull()

    suspend fun transcribe(
        context: Context,
        databasePath: String,
        images: List<PendingImage>,
    ): String? {
        if (images.isEmpty()) return null
        if (target(context, databasePath, ModelRole.Vision) == null) return null
        val parts = ArrayList<String>()
        images.forEachIndexed { index, image ->
            val text = complete(
                context = context,
                databasePath = databasePath,
                role = ModelRole.Vision,
                prompt = VISION_PROMPT,
                images = listOf(image),
            ) ?: return null
            if (text.isBlank()) return null
            parts.add("〔第 ${index + 1} 张图〕\n${text.trim()}")
        }
        return parts.joinToString("\n\n").ifBlank { null }
    }
}
