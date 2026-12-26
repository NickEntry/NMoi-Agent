package com.nmoi.agent.ui

import java.io.File
import java.io.StringReader
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本地凭据」的证书文件（D611）。
 *
 * 钉三件事：数证书只认 `BEGIN CERTIFICATE`；坏文件不落盘、原来那份不被顶掉；
 * 读的时候就把上限卡住（别把一个几百兆的"证书"整个读进内存）。
 */
class ProxyCaTest {

    private val cert = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"

    private fun root(): File = Files.createTempDirectory("proxy-ca").toFile()

    @Test
    fun `数证书只认 CERTIFICATE 块`() {
        assertEquals(0, ProxyCa.count(null))
        assertEquals(0, ProxyCa.count(""))
        assertEquals(1, ProxyCa.count(cert))
        assertEquals(2, ProxyCa.count(cert + cert))
        assertEquals(
            0,
            ProxyCa.count("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"),
        )
    }

    @Test
    fun `不是证书的文本要说清哪里不对`() {
        assertEquals("这个文件是空的", ProxyCa.problem("   \n"))
        assertTrue(ProxyCa.problem("hello").orEmpty().contains("CERTIFICATE"))
        assertNull(ProxyCa.problem(cert))
    }

    @Test
    fun `导入是整份替换-清除之后读不到`() {
        val dir = root()
        assertEquals(1, ProxyCa.saveTo(dir, cert).getOrThrow())
        assertEquals(cert, ProxyCa.loadFrom(dir))

        assertEquals(2, ProxyCa.saveTo(dir, cert + cert).getOrThrow())
        assertEquals(2, ProxyCa.count(ProxyCa.loadFrom(dir)))

        ProxyCa.clearIn(dir)
        assertEquals("", ProxyCa.loadFrom(dir))
        assertFalse(File(dir, "proxy-ca.pem").exists())
    }

    @Test
    fun `坏文件不落盘-原来那份还在`() {
        val dir = root()
        ProxyCa.saveTo(dir, cert).getOrThrow()
        val failed = ProxyCa.saveTo(dir, "这不是证书")
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull()!!.message!!.contains("CERTIFICATE"))
        assertEquals("原来那份不该被坏文件顶掉", cert, ProxyCa.loadFrom(dir))
        assertFalse("临时文件不该留下", File(dir, "proxy-ca.pem.part").exists())
    }

    @Test
    fun `读的时候就把上限卡住`() {
        val text = ProxyCa.readCapped(StringReader("x".repeat(600 * 1024)))
        assertTrue("读进来的不该超过上限太多", text.length <= 512 * 1024 + 8192)
        assertNotNull(ProxyCa.problem(text))
    }
}
