package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 草稿与发送前后的状态（D599，issue #3 的第一步）。
 *
 * 这一组钉的是 issue 里点名的几条行为：切换会话不串草稿、发送成功后旧草稿不回填、
 * 建会话失败后文字与附件能恢复、只有附件时给的占位正文。
 * 用内存表替掉 `DraftStore` / `NewChatDraft`，所以能在 JVM 上真跑。
 */
class ChatDraftControllerTest {

    private class FakeTexts : DraftTextBacking {
        val map = mutableMapOf<String, String>()
        override fun load(key: String): String = map[key].orEmpty()
        override fun save(key: String, text: String) {
            // 与 DraftStore 同一条：空草稿删键。
            if (text.isBlank()) map.remove(key) else map[key] = text
        }
    }

    private class FakeAttachments : DraftAttachmentBacking {
        val map = mutableMapOf<String, NewChatDraft.Snapshot>()
        override fun load(bucket: String): NewChatDraft.Snapshot =
            map[bucket] ?: NewChatDraft.Snapshot()
        override fun save(bucket: String, snapshot: NewChatDraft.Snapshot) {
            if (snapshot.isEmpty) map.remove(bucket) else map[bucket] = snapshot
        }
        override fun clear(bucket: String) {
            map.remove(bucket)
        }
    }

    private fun controller(): Pair<ChatDraftController, FakeTexts> {
        val texts = FakeTexts()
        val attachments = FakeAttachments()
        return ChatDraftController(texts, attachments) to texts
    }

    private fun image(data: String) = PendingImage(mime = "image/png", data = data, bytes = data.length)

    private fun file(data: String) =
        PendingFile(name = "a.bin", mime = "application/octet-stream", bytes = data.length.toLong(), data = data)

    @Test
    fun `切换会话不串草稿`() {
        val (drafts, _) = controller()
        drafts.saveText("A", "A 的半句")
        drafts.saveText("B", "B 的半句")
        drafts.saveAttachments("A", "A 的半句", listOf(image("aW1nLWE=")), emptyList())
        drafts.saveAttachments("B", "B 的半句", emptyList(), listOf(file("ZmlsZS1i")))

        assertEquals("A 的半句", drafts.loadText("A"))
        assertEquals("B 的半句", drafts.loadText("B"))
        assertEquals("aW1nLWE=", drafts.loadAttachments("A").images.single().data)
        assertTrue(drafts.loadAttachments("A").files.isEmpty())
        assertEquals("ZmlsZS1i", drafts.loadAttachments("B").files.single().data)
        assertTrue(drafts.loadAttachments("B").images.isEmpty())
    }

    @Test
    fun `发送成功后旧草稿不回填`() {
        val (drafts, _) = controller()
        drafts.saveText(null, "新会话要发的话")
        drafts.saveAttachments(null, "新会话要发的话", listOf(image("aW1n")), listOf(file("ZmlsZQ==")))

        drafts.clearOnSend(null)

        assertEquals("", drafts.loadText(null))
        assertTrue(drafts.loadAttachments(null).isEmpty)
        // 已经落到真会话上的那一桶不受影响。
        drafts.saveText("S1", "S1 的草稿")
        drafts.clearOnSend(null)
        assertEquals("S1 的草稿", drafts.loadText("S1"))
    }

    @Test
    fun `建会话失败后文字与附件能恢复`() {
        val (drafts, _) = controller()
        val text = "这句话不能丢"
        val images = listOf(image("aW1n"))
        val files = listOf(file("ZmlsZQ=="))
        drafts.saveText(null, text)
        drafts.saveAttachments(null, text, images, files)

        drafts.clearOnSend(null)
        // 建会话失败：放回去。
        drafts.restoreOnFailure(null, text, images, files)

        assertEquals(text, drafts.loadText(null))
        val restored = drafts.loadAttachments(null)
        assertEquals(text, restored.text)
        assertEquals("aW1n", restored.images.single().data)
        assertEquals("ZmlsZQ==", restored.files.single().data)
    }

    @Test
    fun `发送清的是当前会话的桶不是新会话位`() {
        val (drafts, _) = controller()
        drafts.saveText(null, "新会话的半句")
        drafts.saveText("S1", "S1 的半句")
        drafts.clearOnSend("S1")
        assertEquals("", drafts.loadText("S1"))
        assertEquals("新会话的半句", drafts.loadText(null))
    }

    @Test
    fun `只有附件时给占位正文`() {
        val (drafts, _) = controller()
        assertEquals("", drafts.bodyOf("", emptyList(), emptyList()))
        assertEquals("（图片）", drafts.bodyOf("", listOf(image("aW1n")), emptyList()))
        assertEquals("（文件）", drafts.bodyOf("", emptyList(), listOf(file("ZmlsZQ=="))))
        assertEquals("（文件）", drafts.bodyOf("", listOf(image("aW1n")), listOf(file("ZmlsZQ=="))))
        assertEquals("有字", drafts.bodyOf("有字", listOf(image("aW1n")), emptyList()))
    }
}
