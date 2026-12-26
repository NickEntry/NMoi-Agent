package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 录音的纯逻辑（D519）：文件名、扫旧、秒数怎么写。
 *
 * 碰 `MediaRecorder` 的那一半只有真机能验；这里钉的是"删错文件"与"秒数写错"——
 * 两样都不崩，只在用户眼前变成一个看起来像 bug 的东西（录音条上跳成 `00:0-1`、
 * 或者刚录的那一段被自己扫掉）。
 */
class AudioRecorderTest {

    @Test
    fun 自己的名字认得出来() {
        assertTrue(AudioRecorder.isOurs("nmoi-rec-1765000000000.m4a"))
        assertTrue(AudioRecorder.isOurs("nmoi-rec-1.m4a"))
        assertFalse(AudioRecorder.isOurs("nmoi-rec-.m4a"))
        assertFalse(AudioRecorder.isOurs("nmoi-rec-1765000000000.m4a.tmp"))
        assertFalse(AudioRecorder.isOurs("nmoi-rec-1765000000000.mp3"))
        assertFalse(AudioRecorder.isOurs("nmoi-shot-1765000000000.jpg"))
        assertFalse(AudioRecorder.isOurs(""))
    }

    @Test
    fun 生成的名字自己认得出() {
        val name = AudioRecorder.nameOf(1765000000000)
        assertEquals("nmoi-rec-1765000000000.m4a", name)
        assertTrue(AudioRecorder.isOurs(name))
    }

    @Test
    fun 扫描时留下最新两份() {
        val names = listOf(
            "nmoi-rec-3000.m4a",
            "nmoi-rec-2000.m4a",
            "nmoi-rec-1000.m4a",
        )
        assertEquals(listOf("nmoi-rec-1000.m4a"), AudioRecorder.stale(names))
        assertTrue(AudioRecorder.stale(names, keep = 3).isEmpty())
    }

    @Test
    fun 扫描时不碰别人的文件() {
        val names = listOf("nmoi-rec-3000.m4a", "README.txt", "nmoi-shot-1.jpg", "")
        assertTrue(AudioRecorder.stale(names).isEmpty())
        assertEquals(listOf("nmoi-rec-3000.m4a"), AudioRecorder.stale(names, keep = 0))
    }

    @Test
    fun 秒数写成两位() {
        assertEquals("00:00", AudioRecorder.mmss(0))
        assertEquals("00:07", AudioRecorder.mmss(7))
        assertEquals("01:05", AudioRecorder.mmss(65))
        assertEquals("02:00", AudioRecorder.mmss(120))
    }

    @Test
    fun 负数不写成负的() {
        assertEquals("00:00", AudioRecorder.mmss(-3))
    }

    @Test
    fun 上限是两分钟() {
        // 界面上的"最长 2 分钟"与这里必须一致：两边对不上，用户看到的就是一句空话。
        assertEquals(120, AudioRecorder.MAX_SECONDS)
        assertEquals("02:00", AudioRecorder.mmss(AudioRecorder.MAX_SECONDS))
    }
}