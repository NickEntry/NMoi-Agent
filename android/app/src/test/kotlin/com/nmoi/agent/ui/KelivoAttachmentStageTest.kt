package com.nmoi.agent.ui

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 从包里取一条附件（D490）。
 *
 * 这一层只做两件事：把 `root/relative` 拼成 zip 条目名，解到暂存目录。
 * 错起来**不报错**——包里找不到就返回 null，调用方写成一条警告；
 * 但如果路径拼错了，表现是"每张图都没搬"，而那种错看起来像"这份包没有附件"。
 *
 * 所以每条判据都按"解出来的文件在不在、内容对不对"写。
 */
class KelivoAttachmentStageTest {

    private fun workspace(): File = kotlin.io.path.createTempDirectory("nmoi-att").toFile()

    /** 造一个包：`name → 内容`。 */
    private fun zipOf(dir: File, entries: Map<String, ByteArray>): File {
        val zip = File(dir, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            for ((name, bytes) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return zip
    }

    /** 包里有那一条：解出来，内容逐字节一致。 */
    @Test
    fun `包里有的条目能解出来且内容一致`() {
        val dir = workspace()
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val zip = zipOf(dir, mapOf("images/abc.png" to bytes))
        val stage = File(dir, "att").apply { mkdirs() }

        val out = AttachmentStage.extract(zip, stage, "images", "abc.png", 1)

        assertNotNull("应当解出来", out)
        assertEquals(bytes.toList(), out!!.readBytes().toList())
    }

    /** 文件附件走 `upload/`，一样按 `root/relative` 拼。 */
    @Test
    fun `upload 下的文件也能解出来`() {
        val dir = workspace()
        val zip = zipOf(dir, mapOf("upload/报告.md" to "# 标题".toByteArray()))
        val stage = File(dir, "att").apply { mkdirs() }

        val out = AttachmentStage.extract(zip, stage, "upload", "报告.md", 2)

        assertNotNull(out)
        assertEquals("# 标题", out!!.readText())
    }

    /** 包里没有那一条：返回 null，**不抛**（调用方要把它写成一条警告）。 */
    @Test
    fun `包里没有就返回 null`() {
        val dir = workspace()
        val zip = zipOf(dir, mapOf("images/other.png" to byteArrayOf(1)))
        val stage = File(dir, "att").apply { mkdirs() }

        assertNull(AttachmentStage.extract(zip, stage, "images", "abc.png", 3))
    }

    /** `relative` 里带 `..`：拒绝，不往暂存目录外面写。 */
    @Test
    fun `带上级目录的相对路径被拒绝`() {
        val dir = workspace()
        val zip = zipOf(dir, mapOf("images/../../evil.png" to byteArrayOf(9)))
        val stage = File(dir, "att").apply { mkdirs() }

        assertNull(AttachmentStage.extract(zip, stage, "images", "../../evil.png", 4))
        // 暂存目录外面不该多出东西。
        assertEquals(false, File(dir, "evil.png").exists())
    }

    /** 条目是目录：不当附件（那不是一份文件）。 */
    @Test
    fun `目录条目不算附件`() {
        val dir = workspace()
        val zip = File(dir, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("images/dir/"))
            out.closeEntry()
        }
        val stage = File(dir, "att").apply { mkdirs() }

        assertNull(AttachmentStage.extract(zip, stage, "images", "dir/", 5))
    }
}
