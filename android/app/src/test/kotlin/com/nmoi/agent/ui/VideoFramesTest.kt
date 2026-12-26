package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 抽帧的纯逻辑（D529）：帧名、完成标记名、边界。
 *
 * 真正解码那一段（`VideoFrames.extract`）**不在这里**：`MediaMetadataRetriever` 是
 * Android 框架类，JVM 单测里是桩。它的判据在 `verification-sheet.md` V250。
 */
class VideoFramesTest {

    @Test
    fun 帧名跟着视频名走且两位补零() {
        assertEquals("clip-f01.jpg", VideoFrames.frameName("clip.mp4", 0))
        assertEquals("clip-f02.jpg", VideoFrames.frameName("clip.mp4", 1))
        assertEquals("clip-f10.jpg", VideoFrames.frameName("clip.mp4", 9))
        // 没有扩展名也认
        assertEquals("clip-f01.jpg", VideoFrames.frameName("clip", 0))
        // 名字里带点：只去掉最后那一段
        assertEquals("a.b-f03.jpg", VideoFrames.frameName("a.b.mp4", 2))
    }

    @Test
    fun 完成标记与视频同名() {
        assertEquals("clip-frames.txt", FrameQueue.markerName("clip.mp4"))
        assertEquals("a.b-frames.txt", FrameQueue.markerName("a.b.webm"))
        assertEquals("clip-frames.txt", FrameQueue.markerName("clip"))
    }

    @Test
    fun 帧名与完成标记不会互相撞上() {
        val frame = VideoFrames.frameName("clip.mp4", 0)
        val marker = FrameQueue.markerName("clip.mp4")
        assertTrue("帧是 .jpg，标记是 .txt，扫旧帧时不该把标记当帧删掉", frame != marker)
        assertTrue(marker.endsWith(".txt"))
    }

    // ---- 时刻表（D530）：与 core 的 `FramePlan::parse` 是同一套规则 ----

    @Test
    fun 点名时刻优先于间隔与张数() {
        assertEquals(
            listOf(12, 45, 90),
            FrameQueue.planOf(at = listOf(12.0, 45.0, 90.0), from = null, every = 3, count = 2),
        )
    }

    @Test
    fun 点名里的小数取整且去重保序() {
        assertEquals(
            listOf(90, 12, 45),
            FrameQueue.planOf(at = listOf(90.0, 12.7, 12.0, 45.2), from = null, every = null, count = null),
        )
    }

    @Test
    fun 点名超过十二个就截断() {
        val many = (0 until 20).map { it.toDouble() }
        assertEquals(12, FrameQueue.planOf(at = many, from = null, every = null, count = null).size)
    }

    @Test
    fun 从某一秒起每隔几秒一张() {
        assertEquals(listOf(60, 65, 70), FrameQueue.planOf(at = null, from = 60, every = 5, count = 3))
    }

    @Test
    fun 什么都不给就是每十秒六张() {
        assertEquals(listOf(0, 10, 20, 30, 40, 50), FrameQueue.planOf(null, null, null, null))
    }

    @Test
    fun 越界的数被压住而不是报错() {
        val plan = FrameQueue.planOf(at = null, from = null, every = 9999, count = 99)
        assertEquals(12, plan.size)
        assertEquals(600, plan[1] - plan[0])
    }

    // ---- 查看帧范围（D531）：时长与时刻表两份旁注的名字，core 那边按同一个拼法读 ----

    @Test
    fun 时长那一份与核心同一个名字() {
        // core 侧是 `media_inspect::meta_file(stem)`，拼法必须一致：对不上就等于没有时长
        assertEquals("clip-meta.json", FrameQueue.metaName("clip.mp4"))
        assertEquals("a.b-meta.json", FrameQueue.metaName("a.b.webm"))
        assertEquals("clip-meta.json", FrameQueue.metaName("clip"))
        // 三份旁注互不撞名：帧 .jpg / 完成标记 -frames.txt / 时长 -meta.json
        assertTrue(FrameQueue.metaName("clip.mp4") != FrameQueue.markerName("clip.mp4"))
        assertTrue(!FrameQueue.metaName("clip.mp4").endsWith(".jpg"))
    }

    @Test
    fun 临时目录里的文件名必须带扩展名() {
        // 解码器靠扩展名判容器：叫 `video` 的文件 getFrameAtTime 会直接失败
        assertEquals("clip.mp4", VideoFrames.localName("clip.mp4", "video/mp4"))
        assertEquals("clip.webm", VideoFrames.localName("clip", "video/webm"))
        assertEquals("clip.mov", VideoFrames.localName("clip", "video/quicktime"))
        assertEquals("clip.mkv", VideoFrames.localName("clip", "video/x-matroska"))
        // 认不出的类型按 mp4 给：宁可能解开，不要因为名字没扩展名整段失败
        assertEquals("clip.mp4", VideoFrames.localName("clip", "video/whatever"))
        assertEquals("video.mp4", VideoFrames.localName("", "video/mp4"))
    }

    @Test
    fun 上限与核心那边同一个数() {
        // core 的 `media_frames::MAX_FRAMES` 是 12；两边对不上会让"要 12 张"变成静默少抽
        assertEquals(12, VideoFrames.MAX_FRAMES)
    }
}