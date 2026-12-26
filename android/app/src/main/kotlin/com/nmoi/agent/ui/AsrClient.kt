package com.nmoi.agent.ui

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 真的发一次转写请求（D528）。形状在 [AsrRepository] 里，这里只管网络。
 *
 * 为什么用 `HttpURLConnection` 而不是引一个 HTTP 库：整个 App 的网络都在 native 那一侧，
 * 这是唯一一条直接发请求的地方，为它引 OkHttp 等于多一条要核的许可与体积。
 *
 * 失败一律收敛成 `Result`，不抛给调用方——转写是旁路，挂了不该把用户的消息卡住。
 */
internal object AsrClient {

    /** 连接 / 读超时。转写本身要几秒，读给到 120 秒（一段 25 MB 的音频在慢网上也就这个量级）。 */
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 120_000

    fun transcribe(request: AsrRequest): Result<String> = runCatching {
        if (request.size > AsrRepository.MAX_UPLOAD_BYTES) {
            throw IOException(
                "这一份 ${request.size / 1024 / 1024} MB，超过 ${AsrRepository.MAX_UPLOAD_BYTES / 1024 / 1024} MB 的上限",
            )
        }
        val boundary = "----nmoi${UUID.randomUUID().toString().replace("-", "")}"
        val body = AsrRepository.multipartBody(request, boundary)
        val closing = AsrRepository.closing(boundary)
        val connection = (URL(request.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty(
                "Content-Type",
                "multipart/form-data; boundary=$boundary",
            )
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "NMoi/0.0.1 (asr)")
            for ((name, value) in request.headers) setRequestProperty(name, value)
            // 长度必须自己算：`setChunkedStreamingMode` 有的服务不认，而 body 本来就在内存里。
            setFixedLengthStreamingMode(body.size + closing.size)
        }
        try {
            connection.outputStream.use { output ->
                output.write(body)
                output.write(closing)
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code：${firstLine(text)}")
            }
            val transcript = AsrRepository.textOf(text)
            if (transcript.isBlank()) {
                throw IOException("对面回了 200，但没有文字（原文：${firstLine(text)}）")
            }
            transcript
        } finally {
            connection.disconnect()
        }
    }

    private fun firstLine(text: String): String =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(300)
            ?: "（没有内容）"
}