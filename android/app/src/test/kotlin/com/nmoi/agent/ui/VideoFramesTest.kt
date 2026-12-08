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

    @Test
    fun 上限与核心那边同一个数() {
        // core 的 `media_frames::MAX_FRAMES` 是 12；两边对不上会让"要 12 张"变成静默少抽
        assertEquals(12, VideoFrames.MAX_FRAMES)
    }
}