package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频芯片上那两行字（D535）：`0:12 · 2.4 MB`。
 *
 * 为什么值得单测：`sizeLabel` 是**用户挑视频时唯一能看到的量**。写成只有大小，
 * 一段 10 分钟的视频与一段 10 秒的视频在屏幕上一样长——而它们进上下文的代价差几十倍。
 */
class PendingFileTest {

    private fun file(name: String, mime: String, bytes: Long) =
        PendingFile(name = name, mime = mime, bytes = bytes, data = "")

    @Test
    fun 视频芯片写时长与大小() {
        val clip = file("clip.mp4", "video/mp4", 2_400_000).withDuration(12_000)
        assertEquals("0:12 · 2.2 MB", clip.sizeLabel)
    }

    @Test
    fun 没量到时长就只写大小() {
        // 时长量不出来（容器不认 / 纯音频流）时不能写 `0:00 · …`——那会让人以为片子是空的
        val clip = file("clip.mp4", "video/mp4", 2_400_000)
        assertEquals("2.2 MB", clip.sizeLabel)
    }

    @Test
    fun 其余文件照旧只写大小() {
        val pdf = file("a.pdf", "application/pdf", 1024).withDuration(5_000)
        assertEquals("1 KB", pdf.sizeLabel)
        val audio = file("a.m4a", "audio/mp4", 500).withDuration(9_000)
        assertEquals("500 B", audio.sizeLabel)
    }

    @Test
    fun 毫秒转成分秒且补零() {
        assertEquals("0:00", mmssOf(0))
        assertEquals("0:07", mmssOf(7_400))
        assertEquals("1:05", mmssOf(65_000))
        assertEquals("12:00", mmssOf(720_000))
        // 负数不该出现，真出现了也别写成 `-1:-5`
        assertEquals("0:00", mmssOf(-1))
    }

    @Test
    fun 视频与音频各认各的() {
        assertTrue(file("a.mp4", "video/mp4", 1).isVideo)
        assertFalse(file("a.mp4", "video/mp4", 1).isAudio)
        assertTrue(file("a.m4a", "audio/mp4", 1).isAudio)
        assertFalse(file("a.m4a", "audio/mp4", 1).isVideo)
    }
}