package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASR 的请求形状（D528）。
 *
 * 三样错了不会崩、只会"看起来像对面坏了"：
 *
 * 1. 地址拼重了（`/v1/audio/transcriptions/audio/transcriptions`）→ 404；
 * 2. 文件名没扩展名 → whisper 那边按容器判格式，直接 400 且原因含糊；
 * 3. 空 key 也发 `Authorization: Bearer ` → 本机服务本来不需要鉴权，反而被判成认证失败。
 *
 * 所以这一份全是纯判据，不碰网络。
 */
class AsrRepositoryTest {

    private val settings = AsrSettings(
        baseUrl = "https://api.groq.com/openai/v1",
        model = "whisper-large-v3",
    )

    // ---- 地址 ----

    @Test
    fun 地址尾部斜杠不影响端点() {
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            AsrRepository.endpointOf("https://api.groq.com/openai/v1/"),
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            AsrRepository.endpointOf("  https://api.groq.com/openai/v1  "),
        )
    }

    @Test
    fun 已经粘了完整端点就不再加一段() {
        val full = "http://127.0.0.1:8000/v1/audio/transcriptions"
        assertEquals(full, AsrRepository.endpointOf(full))
        assertEquals(full, AsrRepository.endpointOf("$full/"))
    }

    @Test
    fun 空地址返回空串而不是一个斜杠() {
        assertEquals("", AsrRepository.endpointOf(""))
        assertEquals("", AsrRepository.endpointOf("   "))
    }

    @Test
    fun 地址的毛病要点名() {
        assertTrue(AsrRepository.urlProblem("")!!.contains("还没填"))
        assertTrue(AsrRepository.urlProblem("api.groq.com/v1")!!.contains("http://"))
        assertTrue(AsrRepository.urlProblem("https://")!!.contains("主机名"))
        assertNull(AsrRepository.urlProblem("http://127.0.0.1:8000/v1"))
    }

    @Test
    fun 模型名不能空() {
        assertNotNull(AsrRepository.modelProblem(""))
        assertNotNull(AsrRepository.modelProblem("   "))
        assertNull(AsrRepository.modelProblem("whisper-large-v3"))
    }

    // ---- 文件名 ----

    @Test
    fun 有扩展名就原样用() {
        assertEquals("录音.m4a", AsrRepository.uploadName("录音.m4a", "audio/mp4"))
        assertEquals("a.mp3", AsrRepository.uploadName("a.mp3", "audio/mpeg"))
    }

    @Test
    fun 没有扩展名就按 mime 补一个() {
        assertEquals("录音.m4a", AsrRepository.uploadName("录音", "audio/mp4"))
        assertEquals("录音.wav", AsrRepository.uploadName("录音", "audio/wav"))
        assertEquals("录音.mp3", AsrRepository.uploadName("录音", "audio/mpeg"))
        assertEquals("录音.ogg", AsrRepository.uploadName("录音", "audio/opus"))
    }

    @Test
    fun 空名字也给一个() {
        assertEquals("audio.wav", AsrRepository.uploadName("", "audio/wav"))
        assertEquals("audio.wav", AsrRepository.uploadName("   ", ""))
    }

    // ---- 请求 ----

    @Test
    fun 配齐了才构造得出请求() {
        val request = AsrRepository.requestOf(settings, "k", "a.m4a", "audio/mp4", byteArrayOf(1, 2))
        assertNotNull(request)
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", request!!.url)
        assertEquals("whisper-large-v3", request.model)
        assertEquals(2L, request.size)
    }

    @Test
    fun 没填模型就构造不出请求() {
        assertNull(
            AsrRepository.requestOf(settings.copy(model = ""), "k", "a.m4a", "audio/mp4", byteArrayOf(1)),
        )
    }

    @Test
    fun 空 key 一个头部都不发() {
        val request = AsrRepository.requestOf(settings, "", "a.m4a", "audio/mp4", byteArrayOf(1))!!
        assertTrue("本机服务不需要鉴权", request.headers.isEmpty())
    }

    @Test
    fun 有 key 就发 Bearer() {
        val request = AsrRepository.requestOf(settings, " sk-123 ", "a.m4a", "audio/mp4", byteArrayOf(1))!!
        assertEquals(listOf("Authorization" to "Bearer sk-123"), request.headers)
    }

    @Test
    fun 空语言与空提示词不发字段() {
        val body = String(
            AsrRepository.multipartBody(
                AsrRepository.requestOf(settings, "", "a.m4a", "audio/mp4", byteArrayOf(1))!!,
                "BOUND",
            ),
        )
        assertTrue(body.contains("name=\"model\""))
        assertTrue(body.contains("name=\"response_format\""))
        assertFalse("空语言不该发一个空字段", body.contains("name=\"language\""))
        assertFalse(body.contains("name=\"prompt\""))
    }

    @Test
    fun 填了就发出来() {
        val request = AsrRepository.requestOf(
            settings.copy(language = "zh", prompt = "NMoi、Kelivo"),
            "",
            "a.m4a",
            "audio/mp4",
            byteArrayOf(1),
        )!!
        val body = String(AsrRepository.multipartBody(request, "BOUND"))
        assertTrue(body.contains("name=\"language\"\r\n\r\nzh\r\n"))
        assertTrue(body.contains("name=\"prompt\"\r\n\r\nNMoi、Kelivo\r\n"))
    }

    @Test
    fun 文件那一段带文件名与类型且是原始字节() {
        val bytes = byteArrayOf(0x00, 0x01, 0x7f, 0xff.toByte())
        val request = AsrRepository.requestOf(settings, "", "录音", "audio/mp4", bytes)!!
        val body = AsrRepository.multipartBody(request, "BOUND")
        val text = String(body, Charsets.ISO_8859_1)
        assertTrue(text.contains("filename=\"录音.m4a\""))
        assertTrue(text.contains("Content-Type: audio/mp4"))
        // 原始字节原样在里面（不是 base64）
        val at = body.indexOfFirst { it == 0x00.toByte() }
        assertTrue("原始字节应当原样拼进正文", at > 0)
        assertEquals(0x01.toByte(), body[at + 1])
    }

    @Test
    fun 结尾那个边界是单独一段() {
        assertEquals("--BOUND--\r\n", String(AsrRepository.closing("BOUND")))
    }

    // ---- 回复 ----

    @Test
    fun 认_json_里的_text() {
        assertEquals("你好世界", AsrRepository.textOf("""{"text":"  你好世界  "}"""))
    }

    @Test
    fun 认_segments_拼起来的那种() {
        val body = """{"segments":[{"text":"你好"},{"text":"世界"}]}"""
        assertEquals("你好 世界", AsrRepository.textOf(body))
    }

    @Test
    fun 裸文本也认() {
        assertEquals("就是一句话", AsrRepository.textOf("  就是一句话  "))
    }

    @Test
    fun 空回复是空串不是错误() {
        assertEquals("", AsrRepository.textOf(""))
        assertEquals("", AsrRepository.textOf("   "))
    }
}