package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 图片尺寸处理（D550）的判据。
 *
 * 这一层只测**不碰 Android 的那一半**：名字前缀、"是不是 MCP 给的图"、
 * "同一个文件只压一遍"那本账。真正解码与压缩在 `ImageCompress`
 * （要用 `BitmapFactory`，JVM 单测里是桩），那一条只能真机验。
 */
class ImageShrinkQueueTest {

    @Test
    fun the_prefix_matches_what_core_writes() {
        // core 那边（`view_media::adopt`）写的是 `mcp-<序号>.<ext>`。
        // 两边拼法不一致的话，这里的扫描会一张都认不出来——而那种错没有报错。
        assertEquals("mcp-", ImageShrinkQueue.PREFIX)
    }

    @Test
    fun only_mcp_images_are_recognised() {
        assertTrue(ImageShrinkQueue.isMcpImage("mcp-1.png"))
        assertTrue(ImageShrinkQueue.isMcpImage("mcp-12.webp"))
        // 用户发的图与 View-Media 拉进来的图走的是别的名字，不该被这里再压一遍
        // （聊天那条路在选图那一刻已经压过了）。
        for (name in listOf("a1b2c3.png", "photo.jpg", "screenshot-2.png", "x.png", "mcp-.png.bak")) {
            assertFalse(name, ImageShrinkQueue.isMcpImage(name))
        }
    }

    @Test
    fun the_book_keeps_one_entry_per_file() {
        // 同一个文件不压第二遍：100 ms 一轮的轮询会把它扫十几次。
        ImageShrinkQueue.forget("s1")
        assertFalse(ImageShrinkQueue.processed("s1", "mcp-1.png"))
    }

    @Test
    fun sessions_do_not_share_the_book() {
        // 两条会话各有各的目录，同名文件互不相干。
        ImageShrinkQueue.forget("a")
        ImageShrinkQueue.forget("b")
        assertFalse(ImageShrinkQueue.processed("a", "mcp-1.png"))
        assertFalse(ImageShrinkQueue.processed("b", "mcp-1.png"))
    }

    @Test
    fun extensions_map_to_the_four_mimes_adopt_writes() {
        // `adopt` 只会写这四种；认不出的返回 null（那张跳过，不瞎猜）。
        assertEquals("image/png", ImageShrinkQueue.mimeOf("mcp-1.png"))
        assertEquals("image/jpeg", ImageShrinkQueue.mimeOf("mcp-1.jpg"))
        assertEquals("image/jpeg", ImageShrinkQueue.mimeOf("mcp-1.jpeg"))
        assertEquals("image/webp", ImageShrinkQueue.mimeOf("mcp-1.webp"))
        assertEquals("image/gif", ImageShrinkQueue.mimeOf("mcp-1.gif"))
        assertEquals(null, ImageShrinkQueue.mimeOf("mcp-1.bmp"))
        assertEquals(null, ImageShrinkQueue.mimeOf("mcp-1"))
    }
}
