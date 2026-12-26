package com.nmoi.agent.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入体积上限（D567 / 审查 R-05）。
 *
 * 这一层要证明的是三件事：
 *
 * 1. `limit = 0` 真的是"不限制"，不是"一个字节都不许"；
 * 2. 超限**抛错而不是静默截断**——截断出来的备份"看起来成功、实际少一半"，比失败更坏；
 * 3. 超限之后盘上不留半截文件（`copyToFileWithLimit` 负责删）。
 */
class ImportLimitsTest {

    private fun bytes(count: Int): ByteArrayInputStream =
        ByteArrayInputStream(ByteArray(count) { (it % 251).toByte() })

    @Test
    fun zero_means_no_limit() {
        // 0 是默认值，也是最容易写错的那一档：写成"最多 0 字节"的话，
        // 所有导入都会立刻失败，而用户什么都没改过。
        val sink = ByteArrayOutputStream()
        val written = copyWithLimit(bytes(2_000_000), sink, limit = 0)
        assertEquals(2_000_000L, written)
        assertEquals(2_000_000, sink.size())
    }

    @Test
    fun a_negative_limit_also_means_no_limit() {
        // 负数与 0 同义：界面上只让填数字，而"负几 MB"没有意义，
        // 与其报错拦住，不如当成"不限制"。
        val sink = ByteArrayOutputStream()
        assertEquals(1000L, copyWithLimit(bytes(1000), sink, limit = -5))
    }

    @Test
    fun exactly_at_the_limit_is_allowed() {
        // 边界：正好等于上限要放行。写成 `>=` 的话，"设 10 MB、导入 10 MB"
        // 会被拒——而那是用户最自然的用法。
        val sink = ByteArrayOutputStream()
        assertEquals(1000L, copyWithLimit(bytes(1000), sink, limit = 1000))
    }

    @Test
    fun one_byte_over_the_limit_throws() {
        val sink = ByteArrayOutputStream()
        val error = runCatching {
            copyWithLimit(bytes(1001), sink, limit = 1000)
        }.exceptionOrNull()
        assertTrue("该抛 ImportTooLarge，实际：$error", error is ImportTooLarge)
        val tooLarge = error as ImportTooLarge
        assertEquals(1000L, tooLarge.limitBytes)
        assertTrue("写出的计数该大于上限：${tooLarge.writtenBytes}", tooLarge.writtenBytes > 1000L)
        // 提示里要能看出"调大哪儿"，而不是只说一句"太大了"。
        assertTrue(tooLarge.message!!.contains("设置"))
    }

    @Test
    fun a_half_written_file_is_removed() {
        val dir = File(System.getProperty("java.io.tmpdir"), "nmoi-limit-test-${System.nanoTime()}")
        dir.mkdirs()
        val target = File(dir, "half.bin")
        val error = runCatching {
            copyToFileWithLimit(bytes(5000), target, limit = 1000)
        }.exceptionOrNull()
        assertTrue(error is ImportTooLarge)
        assertFalse("超限之后不该留下半截文件：$target", target.exists())
        dir.deleteRecursively()
    }

    @Test
    fun a_file_within_the_limit_is_kept() {
        val dir = File(System.getProperty("java.io.tmpdir"), "nmoi-limit-ok-${System.nanoTime()}")
        dir.mkdirs()
        val target = File(dir, "ok.bin")
        val written = copyToFileWithLimit(bytes(500), target, limit = 1000)
        assertEquals(500L, written)
        assertEquals(500L, target.length())
        dir.deleteRecursively()
    }

    @Test
    fun progress_reports_the_limit_so_the_ui_can_say_which() {
        // 上限为 0 时第二个参数也是 0：界面据此显示"不知道总量"，
        // 而不是显示一个假的 0% 进度条。
        var seen: Pair<Long, Long>? = null
        val sink = ByteArrayOutputStream()
        copyWithLimit(bytes(100), sink, limit = 0) { done, total -> seen = done to total }
        assertEquals(100L to 0L, seen)
    }
}
