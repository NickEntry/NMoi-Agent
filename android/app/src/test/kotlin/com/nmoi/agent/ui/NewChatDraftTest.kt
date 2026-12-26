package com.nmoi.agent.ui

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 草稿附件单独落盘（D598）。
 *
 * 以前附件 base64 与文字写在同一个 JSON 里：每改一个字（停手 100 ms 写一次），
 * 几 MB 的附件跟着重写一遍。现在附件按内容哈希落 `draft-att-<sha256>`，
 * JSON 只留 `ref`——文字变化只重写那一小份 JSON。
 */
class NewChatDraftTest {

    private fun temp(): File = kotlin.io.path.createTempDirectory("nmoi-draft").toFile()

    private fun attachments(root: File): List<File> =
        root.listFiles()?.filter { it.isFile && it.name.startsWith("draft-att-") } ?: emptyList()

    @Test
    fun `文字变化只重写 JSON 附件文件只写一次`() {
        val root = temp()
        val data = "A".repeat(1_000_000)
        val image = PendingImage(mime = "image/png", data = data, bytes = 750_000)
        NewChatDraft.saveTo(
            root,
            "b1",
            NewChatDraft.Snapshot(text = "第一句", images = listOf(image)),
        )
        val stored = attachments(root)
        assertEquals(1, stored.size)
        val stamp = stored[0].lastModified()
        val length = stored[0].length()

        for (index in 0 until 20) {
            NewChatDraft.saveTo(
                root,
                "b1",
                NewChatDraft.Snapshot(text = "第一句 $index", images = listOf(image)),
            )
        }

        assertEquals("同内容附件不该再写一份", 1, attachments(root).size)
        assertEquals("附件文件不该被重写", stamp, attachments(root)[0].lastModified())
        assertEquals(length, attachments(root)[0].length())
        val json = File(root, "draft-b1.json")
        assertTrue("JSON 里不该再带 base64：${json.length()}", json.length() < 4096)
        assertTrue(json.readText().contains("\"ref\""))

        // 进程重建之后（重新 load）附件还在。
        val loaded = NewChatDraft.loadFrom(root, "b1")
        assertEquals("第一句 19", loaded.text)
        assertEquals(1, loaded.images.size)
        assertEquals(data, loaded.images[0].data)
    }

    @Test
    fun `文件附件同样按哈希落盘并能读回`() {
        val root = temp()
        val data = "ZmlsZS1kYXRh".repeat(1000)
        val file = PendingFile(name = "a.bin", mime = "application/octet-stream", bytes = 9000L, data = data)
        NewChatDraft.saveTo(root, "b2", NewChatDraft.Snapshot(files = listOf(file)))
        assertEquals(1, attachments(root).size)
        val loaded = NewChatDraft.loadFrom(root, "b2")
        assertEquals(1, loaded.files.size)
        assertEquals("a.bin", loaded.files[0].name)
        assertEquals(data, loaded.files[0].data)
    }

    @Test
    fun `老格式内联附件仍能读`() {
        val root = temp()
        val legacy = JSONObject()
            .put("text", "老草稿")
            .put(
                "images",
                JSONArray().put(
                    JSONObject()
                        .put("mime", "image/jpeg")
                        .put("data", "aW5saW5l")
                        .put("bytes", 4),
                ),
            )
        File(root, "draft-old.json").writeText(legacy.toString())
        val loaded = NewChatDraft.loadFrom(root, "old")
        assertEquals("老草稿", loaded.text)
        assertEquals(1, loaded.images.size)
        assertEquals("aW5saW5l", loaded.images[0].data)
    }

    @Test
    fun `clear 删掉 JSON 与没人引用的附件`() {
        val root = temp()
        val image = PendingImage(mime = "image/png", data = "c29tZS1ieXRlcw==", bytes = 10)
        NewChatDraft.saveTo(root, "b3", NewChatDraft.Snapshot(text = "x", images = listOf(image)))
        assertEquals(1, attachments(root).size)
        NewChatDraft.clearIn(root, "b3")
        assertFalse(File(root, "draft-b3.json").exists())
        assertEquals(0, attachments(root).size)
    }

    @Test
    fun `两个草稿共用同一份附件时清一个不删文件`() {
        val root = temp()
        val image = PendingImage(mime = "image/png", data = "c2hhcmVk", bytes = 6)
        NewChatDraft.saveTo(root, "a", NewChatDraft.Snapshot(images = listOf(image)))
        NewChatDraft.saveTo(root, "b", NewChatDraft.Snapshot(images = listOf(image)))
        assertEquals("同内容只落一份", 1, attachments(root).size)
        NewChatDraft.clearIn(root, "a")
        assertEquals("b 还在引用，文件要留着", 1, attachments(root).size)
        val loaded = NewChatDraft.loadFrom(root, "b")
        assertEquals("c2hhcmVk", loaded.images[0].data)
    }
}
