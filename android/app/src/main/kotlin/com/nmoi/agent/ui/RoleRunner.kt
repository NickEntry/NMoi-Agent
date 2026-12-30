package com.nmoi.agent.ui

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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

    /**
     * 视觉覆盖读视频那段固定提示词（D533）。
     *
     * 要的是**逐帧的高精度描述**，不是观后感。分两种落点写清，因为下游模型要的东西不一样：
     *
     * - 画面是**界面**：组件层级与位置关系（谁在谁上面、贴左还是居中）、
     *   尺寸与留白、文字原文、状态（选中 / 灰掉 / 报错红字 / 加载中）、光标位置；
     * - 画面是**实物或场景**：材质与颜色、光源方向与明暗、姿态与朝向、相对位置、
     *   文字与标牌原文。
     *
     * 为什么不笼统写"描述得详细一点"："详细"对模型是个可以随便满足的词，
     * 而"贴左还是居中""红的是边框还是字"这种是**判据**。
     */
    const val VIDEO_PROMPT =
        "把这几帧视频画面逐帧转写成文字，写给一个看不见画面的人。按时间顺序，每帧一段。\n\n" +
            "如果画面是**界面**（网页 / App / 软件窗口），写清：\n" +
            "  · 布局：哪些区域、各在什么位置（顶部/左侧/居中/右下）、谁覆盖谁、大致占比；\n" +
            "  · 控件：按钮 / 输入框 / 列表 / 弹窗各在哪，文字**原文照抄**；\n" +
            "  · 状态：选中的是哪一个、哪些是灰的、有没有红字报错、有没有加载指示、光标在哪一格；\n" +
            "  · 变化：这一帧相对上一帧，哪里变了（多了一个弹窗 / 列表少了一行 / 颜色变了）。\n\n" +
            "如果画面是**实物或场景**，写清：\n" +
            "  · 主体：是什么、朝向、姿态、在画面的位置与大小；\n" +
            "  · 细节：材质、颜色（明/暗、饱和/发灰）、纹理、磨损与反光；\n" +
            "  · 环境：光源方向与明暗、背景里有什么、景深与模糊；\n" +
            "  · 文字：场景里的标牌 / 屏幕 / 包装上写了什么，原样抄下来。\n\n" +
            "看不清的地方写「看不清」，不要猜。不要评论，不要给建议，不要总结成一句观后感。"

    /**
     * 视觉覆盖读视频（D533）：抽几帧 → 逐帧描述 → 拼成一段"极其详细的视频分析"。
     *
     * `null` = 没启用（照旧把视频当文件发下去）。
     *
     * 抽哪几帧与 `Media-Frames` 那套规则同源（每 10 秒一张、最多 12 张），
     * 但这里不需要模型来点：视觉覆盖是**发之前**做的，那时还没有"模型想看的时刻"。
     */
    suspend fun describeVideo(
        context: Context,
        databasePath: String,
        file: PendingFile,
    ): String? = withContext(Dispatchers.IO) {
        if (target(context, databasePath, ModelRole.Vision) == null) return@withContext null
        // 发之前视频还只在内存里（`PendingFile.data` 是 base64）——解码写到缓存目录，
        // 抽完帧、描述完就整目录删掉。不落在会话目录里：那是"发出去之后"的位置，
        // 而现在这一份是**旁路的临时材料**，不该被界面当成附件显示。
        val work = File(context.cacheDir, "vision-video-${System.currentTimeMillis()}")
        if (!work.mkdirs()) return@withContext null
        try {
            val raw = runCatching { Base64.decode(file.data, Base64.NO_WRAP) }.getOrNull()
                ?: return@withContext null
            val video = File(work, VideoFrames.localName(file.name, file.mime))
            video.writeBytes(raw)
            // 与 `Media-Frames` 那套规则同源：每 10 秒一张、最多 12 张。
            // 这里不让模型点：视觉覆盖发生在**发之前**，那时还没有"它想看的时刻"。
            val plan = FrameQueue.planOf(at = null, from = null, every = 10, count = 12)
            val frames = when (val outcome = VideoFrames.extractAt(video, plan)) {
                is VideoFrames.FrameResult.Done -> outcome.frames
                is VideoFrames.FrameResult.Reason -> {
                    NLog.w("Vision", "${file.name} 抽不出帧：${outcome.message}")
                    return@withContext null
                }
            }
            if (frames.isEmpty()) return@withContext null
            val limits = ImageLimits.of(context)
            val images = ArrayList<PendingImage>()
            for (frame in frames) {
                val packed = runCatching {
                    pendingImageOf(frame.readBytes(), "image/jpeg", limits)
                }.getOrNull() ?: continue
                images.add(packed)
            }
            if (images.isEmpty()) return@withContext null
            val text = complete(
                context = context,
                databasePath = databasePath,
                role = ModelRole.Vision,
                prompt = VIDEO_PROMPT,
                // 一帧一段标号：模型被要求"逐帧"，而它得先知道有几帧。
                system = "这一段共 ${images.size} 帧，每 10 秒一帧，第一帧是 0 秒。请按帧号顺序逐帧写。",
                images = images,
            ) ?: return@withContext null
            if (text.isBlank()) return@withContext null
            NLog.i("Vision", "${file.name} 的画面分析：${images.size} 帧 → ${text.length} 字")
            "〔${file.name} 的画面分析（${images.size} 帧，每 10 秒一张）〕\n${text.trim()}"
        } finally {
            runCatching { deleteTreeNoFollow(work) }
        }
    }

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
        // 多端点（D644）：这个模型解析出来的端点要有地址，否则等于没配。
        val pick = EndpointResolver.resolve(provider, modelId)
        if (pick.endpoint == null) return@withContext null
        if (ModelPrefs.endpointBase(context, providerId, modelId).isNullOrBlank() &&
            pick.endpoint.baseUrl.isBlank()
        ) {
            return@withContext null
        }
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
        val wire = ProviderWire.of(context, provider, model)
            ?: error("模型「$model」没有可用的端点")
        // 这个角色自己的思考强度与世界书（D313）。世界书空集 = 一册都不带，老行为不变。
        val thinking = AppSettings.roleThinking(context, role.key).trim()
        val books = AppSettings.roleLorebooks(context, role.key)
        val lorebook = if (books.isEmpty()) {
            null
        } else {
            LorebookStore.filterBy(LorebookStore.library(context), books).toString()
        }
        val config = JSONObject()
            .put("provider", ProviderWire.providerJson(provider.id, wire))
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
            val scope = wire.poolScope
            val keyId = wire.poolKeyId
            if (scope != null && keyId != null) KeyPool.markError(context, scope, keyId)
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
