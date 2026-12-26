package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * ASR（语音转写）的配置与请求形状（D523 / D528）。
 *
 * # 为什么是一套 OpenAI 兼容，而不是内建某一家
 *
 * `POST {base_url}/audio/transcriptions`（multipart：`file` / `model` / 可选 `language` /
 * `prompt` / `response_format`）已经是事实标准：OpenAI、Groq、DeepInfra、Fireworks、
 * SiliconFlow、LM Studio、本机 `faster-whisper-server`、`whisper.cpp` 的 server 示例
 * 都照着它实现。一套适配 = 覆盖绝大多数，而且与「供应商自定义 base_url + key + model」
 * 完全同构——用户加一条「本机 whisper」或「Groq」，ASR 就配好了。
 *
 * # 与「听觉覆盖」（`ModelRole::Audio`）的分工
 *
 * 那条路是**让多模态模型听音频**：只有少数模型吃、按 token 计费、长音频很贵，是兜底。
 * 这条路是**转写**：几秒回一段文字，便宜、通用。配了就走这里；没配才退回模型自己听。
 */
internal class AsrSettings(
    /** 例如 `https://api.groq.com/openai/v1` 或 `http://127.0.0.1:8000/v1`。 */
    val baseUrl: String = "",
    /** 对面要的模型名，例如 `whisper-large-v3`、`Systran/faster-whisper-small`。 */
    val model: String = "",
    /** ISO-639-1，例如 `zh`。空 = 让对面自己判。 */
    val language: String = "",
    /** 给转写的提示（专有名词、人名）。空 = 不发。 */
    val prompt: String = "",
    /** 上次测通的时间（毫秒）。0 = 没测过。 */
    val lastOkAt: Long = 0L,
    /** 上次失败的原因。空 = 没失败过。 */
    val lastError: String = "",
) {
    fun copy(
        baseUrl: String = this.baseUrl,
        model: String = this.model,
        language: String = this.language,
        prompt: String = this.prompt,
        lastOkAt: Long = this.lastOkAt,
        lastError: String = this.lastError,
    ): AsrSettings = AsrSettings(
        baseUrl = baseUrl,
        model = model,
        language = language,
        prompt = prompt,
        lastOkAt = lastOkAt,
        lastError = lastError,
    )
}

/**
 * 一次转写请求要发的东西。**纯数据**，不碰网络——网络那一层在 [AsrClient]，
 * 这样这一份能在 JVM 单测里逐条验。
 */
internal class AsrRequest(
    val url: String,
    val headers: List<Pair<String, String>>,
    /** 文件名（multipart 里的 `filename=`）。对面靠扩展名判容器，写错就是 400。 */
    val fileName: String,
    val mime: String,
    val bytes: ByteArray,
    val model: String,
    val language: String,
    val prompt: String,
) {
    /** 这一份的字节数——日志与"太大"的判据都用它。 */
    val size: Long get() = bytes.size.toLong()
}

internal object AsrRepository {

    private const val FILE_NAME = "asr.json"
    private const val VAULT_ID = "asr-key"

    /** 单次上传上限。OpenAI 是 25 MB，取它——换一家更宽的端点也不该因为一份大文件就 400。 */
    const val MAX_UPLOAD_BYTES: Long = 25L * 1024 * 1024

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** `null` = 还没配过。配过但没填全也能读出来——界面要能显示"缺什么"。 */
    fun load(context: Context): AsrSettings? {
        val target = file(context)
        if (!target.isFile) return null
        val text = runCatching { target.readText() }.getOrNull() ?: return null
        val row = runCatching { JSONObject(text) }.getOrElse {
            NLog.w("Asr", "asr.json 读不出来：当成没配过（${it.message}）")
            return null
        }
        return AsrSettings(
            baseUrl = row.optString("base_url", "").trim(),
            model = row.optString("model", "").trim(),
            language = row.optString("language", "").trim(),
            prompt = row.optString("prompt", ""),
            lastOkAt = row.optLong("last_ok_at", 0L),
            lastError = row.optString("last_error", ""),
        )
    }

    fun save(context: Context, settings: AsrSettings) {
        val row = JSONObject()
            .put("version", 1)
            .put("base_url", settings.baseUrl.trim())
            .put("model", settings.model.trim())
            .put("language", settings.language.trim())
            .put("prompt", settings.prompt)
            .put("last_ok_at", settings.lastOkAt)
            .put("last_error", settings.lastError)
        val target = file(context)
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        temp.writeText(row.toString())
        // 先写完再改名：写到一半被杀时盘上不会留下读不出来的配置（与 search.json 同一条规矩）。
        if (!temp.renameTo(target)) {
            target.writeText(row.toString())
            temp.delete()
        }
    }

    /** key 在 `Vault` 里，配置文件里一个字符都不留。空串 = 这条端点不需要 key（本机服务）。 */
    fun key(context: Context): String = Vault.load(context, VAULT_ID).orEmpty()

    fun saveKey(context: Context, key: String): Result<Unit> =
        Vault.save(context, VAULT_ID, key.trim())

    /** 配齐了没有：有地址、有模型。key 可以没有（本机服务就是不用的）。 */
    fun configured(context: Context): Boolean {
        val settings = load(context) ?: return false
        return settings.baseUrl.isNotBlank() && settings.model.isNotBlank()
    }

    fun clear(context: Context) {
        file(context).delete()
        Vault.clear(context, VAULT_ID)
        NLog.i("Asr", "ASR 配置已清掉")
    }

    /**
     * 地址规整：用户多半会粘成 `https://host/v1/` 或干脆粘整条 `/audio/transcriptions`。
     * 两种都认，其余原样拼——**不猜**它是不是少了 `/v1`（有的服务根本没有那一段）。
     */
    fun endpointOf(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith("/audio/transcriptions")) return trimmed
        return "$trimmed/audio/transcriptions"
    }

    /**
     * 地址的毛病。返回 `null` = 没问题。
     *
     * 只拦"发出去必然失败"的那几种：空、不是 http(s)、少了主机。
     * 剩下的（端点不存在、模型名不对）要对面回了才知道，测一下就是干这个的。
     */
    fun urlProblem(baseUrl: String): String? {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return "还没填地址"
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return "地址要以 http:// 或 https:// 开头（拿到的是 $trimmed）"
        }
        val host = trimmed.removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (host.isBlank()) return "地址里没有主机名"
        return null
    }

    /** 模型名的毛病。空就是毛病——对面不会替你挑一个。 */
    fun modelProblem(model: String): String? =
        if (model.trim().isEmpty()) "还没填模型名（例如 whisper-large-v3）" else null

    /**
     * 一次转写请求。`null` = 还没配齐（调用方按"这条旁路不启用"走）。
     *
     * 文件名从**用户看到的那个名字**来：对面靠扩展名判容器，`audio.mp4` 与 `audio.m4a`
     * 在 whisper 那边是两种处理。名字里没有扩展名就按 mime 补一个。
     */
    fun requestOf(
        settings: AsrSettings,
        key: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
    ): AsrRequest? {
        if (urlProblem(settings.baseUrl) != null) return null
        if (modelProblem(settings.model) != null) return null
        val endpoint = endpointOf(settings.baseUrl)
        if (endpoint.isEmpty()) return null
        val headers = ArrayList<Pair<String, String>>()
        // 空 key 一个头部都不发：发个空 `Bearer ` 会被上游当成"认证失败"，
        // 而本机 whisper 本来什么都不需要（与 `runtime::auth_headers` 同一条规矩）。
        if (key.isNotBlank()) headers.add("Authorization" to "Bearer ${key.trim()}")
        return AsrRequest(
            url = endpoint,
            headers = headers,
            fileName = uploadName(fileName, mime),
            mime = mime.ifBlank { "application/octet-stream" },
            bytes = bytes,
            model = settings.model.trim(),
            language = settings.language.trim(),
            prompt = settings.prompt,
        )
    }

    /** 上传用的文件名：有扩展名就用它，没有就按 mime 补一个。**空名也补**。 */
    fun uploadName(fileName: String, mime: String): String {
        val trimmed = fileName.trim().ifEmpty { "audio" }
        if (trimmed.substringAfterLast('.', "").isNotEmpty()) return trimmed
        val extension = when (mime.trim().lowercase()) {
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac" -> "m4a"
            "audio/ogg", "audio/opus" -> "ogg"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/webm" -> "webm"
            else -> "wav"
        }
        return "$trimmed.$extension"
    }

    /**
     * multipart 的正文（不含结尾那个 `--boundary--`，那是 [closing] 的事）。
     *
     * 手写而不是引一个库：只有四个字段，而多一个依赖就多一条要核的许可与体积。
     * 字节部分**直接拼**，不做 base64——转写接口要的是原始字节。
     */
    fun multipartBody(request: AsrRequest, boundary: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(request.bytes.size + 1024)
        fun field(name: String, value: String) {
            if (value.isEmpty()) return
            out.write("--$boundary\r\n".toByteArray())
            out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
            out.write(value.toByteArray())
            out.write("\r\n".toByteArray())
        }
        field("model", request.model)
        field("language", request.language)
        field("prompt", request.prompt)
        // `response_format` 显式要 json：有的服务默认回 text，那也能用，但多了个分支。
        field("response_format", "json")
        out.write("--$boundary\r\n".toByteArray())
        out.write(
            ("Content-Disposition: form-data; name=\"file\"; filename=\"${request.fileName}\"\r\n" +
                "Content-Type: ${request.mime}\r\n\r\n").toByteArray(),
        )
        out.write(request.bytes)
        out.write("\r\n".toByteArray())
        return out.toByteArray()
    }

    fun closing(boundary: String): ByteArray = "--$boundary--\r\n".toByteArray()

    /**
     * 从对面的回复里取文字。
     *
     * 两种形状都认：`{"text": "..."}`（`response_format=json`）与裸文本（有的服务
     * 无视那个字段）。认不出就把原文截一段交回去——总比一句"转写失败"有用。
     */
    fun textOf(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        // 先看它像不像 JSON：不像就是裸文本，**不去碰 `JSONObject`**。
        // 这一条不只是省事——`org.json` 在 JVM 单测里是桩（每个方法抛"not mocked"），
        // 随手 new 一个就让这条判据只能在真机上验。
        if (!trimmed.startsWith("{")) return trimmed
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return trimmed
        val text = runCatching { parsed.optString("text", "") }.getOrDefault("")
        if (text.isNotBlank()) return text.trim()
        // 有的服务把结果包在 `segments` 里
        val segments = runCatching { parsed.optJSONArray("segments") }.getOrNull()
        if (segments != null) {
            val joined = (0 until segments.length())
                .mapNotNull { runCatching { segments.optJSONObject(it)?.optString("text") }.getOrNull() }
                .joinToString(" ")
                .trim()
            if (joined.isNotEmpty()) return joined
        }
        return trimmed
    }
}