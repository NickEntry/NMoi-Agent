package com.nmoi.agent.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动清扫的判据（D479 / D489）。
 *
 * 缓存里那三个前缀下是聊天记录与密钥的**明文副本**。它们在 `finally` 里会删，
 * 但页面被杀、进程被系统收掉、导入到一半断电——那些路径上没人跑 `finally`。
 *
 * 所以这里钉两件事：
 *
 * 1. 我们自己造的三种名字（解开的包 / 导出暂存 / 导入的包与目录）**都要被扫掉**；
 * 2. 前缀之外的东西**一个都不许碰**——按时间删会在"刚导入到一半 App 被杀、
 *    马上重开"时删掉正在用的那一份。
 */
class BackupSweepTest {

    private fun cache(): File = kotlin.io.path.createTempDirectory("nmoi-sweep").toFile()

    @Test
    fun `三个前缀下的东西都会被扫掉`() {
        val dir = cache()
        // 三种真实名字，来自三处调用点：
        // `BackupImport` 解开的包、`BackupScreen` 导出时的暂存、`BackupScreen` / `KelivoImport` 的导入包。
        val restore = File(dir, "nmoi-restore-1730000000000").apply { mkdirs() }
        File(restore, "nmoi.db").writeText("明文库")
        val stage = File(dir, "nmoi-backup-stage-1730000000000").apply { mkdirs() }
        File(stage, "backup.json").writeText("{}")
        // 导入包是**文件**，不是目录（`nmoi-import-<时间戳>.7z` / `.zip`）。
        val packed = File(dir, "nmoi-import-1730000000000.7z").apply { writeText("7z") }
        val kelivoZip = File(dir, "nmoi-import-1730000000001.zip").apply { writeText("zip") }
        val kelivoDir = File(dir, "nmoi-import-1730000000002").apply { mkdirs() }
        File(kelivoDir, "kelivo.db").writeText("db")

        val removed = CacheSweep.sweep(dir)

        assertEquals("五个都要扫掉", 5, removed)
        for (gone in listOf(restore, stage, packed, kelivoZip, kelivoDir)) {
            assertFalse("应当被删：${gone.name}", gone.exists())
        }
    }

    /** 前缀之外的一个都不许碰：别的缓存是别人的。 */
    @Test
    fun `前缀之外的东西留着`() {
        val dir = cache()
        val keep = File(dir, "image-loader").apply { mkdirs() }
        File(keep, "x.png").writeText("png")
        val keepFile = File(dir, "cache-1.txt").apply { writeText("x") }
        val near = File(dir, "nmoi-restore").apply { mkdirs() } // 少一个连字符
        File(near, "y").writeText("y")

        assertEquals(0, CacheSweep.sweep(dir))
        assertTrue(keep.isDirectory)
        assertTrue(keepFile.isFile)
        assertTrue("`nmoi-restore` 不在前缀里（前缀带连字符）", near.isDirectory)
    }

    /** 空目录不该炸，也不该返回非 0。 */
    @Test
    fun `空缓存什么也不做`() {
        val dir = cache()
        assertEquals(0, CacheSweep.sweep(dir))
    }

    /** 目录不在盘上（用户清了缓存）也返回 0，不抛。 */
    @Test
    fun `缓存目录不存在也不抛`() {
        val dir = File(cache(), "nope")
        assertEquals(0, CacheSweep.sweep(dir))
    }
}
