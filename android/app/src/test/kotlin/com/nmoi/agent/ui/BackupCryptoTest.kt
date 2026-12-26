package com.nmoi.agent.ui

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 备份加密（D575）。
 *
 * 这一组**能在 JVM 上真跑**：`PBKDF2WithHmacSHA256` 与 `AES/GCM/NoPadding` 都是
 * 标准 JDK 自带的，不需要 Android Keystore。所以加解密本身是验过的，不是"编译过了"。
 *
 * 迭代数统一用下界（100k）：默认 210k 每条要几百毫秒，十几条加起来会让 CI 变慢。
 * 迭代数写在每个文件的头里，所以用哪个值不影响格式正确性——
 * 这一组要验的是"格式与判据"，不是"默认值是多少"。
 */
class BackupCryptoTest {

    private val iterations = 100_000

    private fun temp(): File = kotlin.io.path.createTempDirectory("nmoi-crypto").toFile()

    private fun roundTrip(plain: ByteArray, password: String): ByteArray {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes(plain) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, password, iterations)
        val out = File(dir, "out.7z")
        BackupCrypto.decrypt(packed, out, password)
        return out.readBytes()
    }

    // ---- 往返 ----

    @Test
    fun `加密之后能解回来`() {
        val plain = "这是一份备份的内容，里面还有中文与 emoji 🐱".toByteArray()
        assertArrayEquals(plain, roundTrip(plain, "correct horse battery"))
    }

    @Test
    fun `空文件也能往返`() {
        assertArrayEquals(ByteArray(0), roundTrip(ByteArray(0), "pw"))
    }

    @Test
    fun `中文密码能往返`() {
        val plain = "内容".toByteArray()
        assertArrayEquals(plain, roundTrip(plain, "我的密码是中文"))
    }

    // ---- 识别 ----

    @Test
    fun `加密之后能被认出来`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("x".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        assertTrue(BackupCrypto.isEncrypted(packed))
        // 明文包不该被认成加密包——导入时靠这一条决定弹不弹密码框。
        assertFalse(BackupCrypto.isEncrypted(source))
    }

    @Test
    fun `太短的文件不会被认成加密包`() {
        val dir = temp()
        val short = File(dir, "short.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertFalse(BackupCrypto.isEncrypted(short))
    }

    @Test
    fun `不存在的文件不会被认成加密包`() {
        assertFalse(BackupCrypto.isEncrypted(File("/nonexistent/x.enc")))
    }

    // ---- 密码 ----

    @Test
    fun `密码错会被拒`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("secret".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "right", iterations)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "wrong")
            fail("密码错应当抛")
        } catch (expected: BackupCrypto.WrongPassword) {
            // 对
        }
    }

    @Test
    fun `空密码解不开`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("x".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "right", iterations)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "")
            fail("空密码应当抛")
        } catch (expected: BackupCrypto.WrongPassword) {
            // 对
        }
    }

    @Test
    fun `空密码不能用来加密`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("x".toByteArray()) }
        try {
            BackupCrypto.encrypt(source, File(dir, "out"), "", iterations)
            fail("空密码加密应当被拒")
        } catch (expected: IllegalArgumentException) {
            // 对：空密码的"加密备份"比不加密更糟，用户会以为它安全。
        }
    }

    // ---- 完整性（AAD 与 GCM tag）----

    @Test
    fun `密文改一个字节就解不开`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("secret".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        val bytes = packed.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        packed.writeBytes(bytes)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "pw")
            fail("改过的密文应当解不开")
        } catch (expected: BackupCrypto.WrongPassword) {
            // 对：GCM 的 tag 拦住了
        }
    }

    @Test
    fun `salt 改一个字节就解不开`() {
        // AAD 覆盖了整个 40 字节头，所以改 salt 会 AEADBadTag 而不是"用错 salt 解出错内容"。
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("secret".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        val bytes = packed.readBytes()
        bytes[14] = (bytes[14].toInt() xor 0x01).toByte()
        packed.writeBytes(bytes)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "pw")
            fail("改过 salt 应当解不开")
        } catch (expected: BackupCrypto.WrongPassword) {
            // 对
        }
    }

    @Test
    fun `迭代数降到 1 会被拒`() {
        // 这一条防的是降级：一个 1 轮的 PBKDF2 等于没有，而它看起来完全合法。
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("x".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        val bytes = packed.readBytes()
        // 大端 u32，偏移 8。
        bytes[8] = 0; bytes[9] = 0; bytes[10] = 0; bytes[11] = 1
        packed.writeBytes(bytes)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "pw")
            fail("1 轮的包应当被拒")
        } catch (expected: BackupCrypto.Corrupt) {
            assertTrue(expected.message!!.contains("迭代数"))
        }
    }

    @Test
    fun `迭代数过大也会被拒`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("x".toByteArray()) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        val bytes = packed.readBytes()
        // 10 亿轮：导入会被卡到天荒地老。
        bytes[8] = 0x3B; bytes[9] = 0x9A.toByte(); bytes[10] = 0xCA.toByte(); bytes[11] = 0
        packed.writeBytes(bytes)
        try {
            BackupCrypto.decrypt(packed, File(dir, "out"), "pw")
            fail("迭代数过大应当被拒")
        } catch (expected: BackupCrypto.Corrupt) {
            // 对
        }
    }

    @Test
    fun `不是加密包时给出明确错误`() {
        val dir = temp()
        val plain = File(dir, "plain.7z").apply { writeBytes("not encrypted".toByteArray()) }
        try {
            BackupCrypto.decrypt(plain, File(dir, "out"), "pw")
            fail("应当说清不是加密包")
        } catch (expected: BackupCrypto.Corrupt) {
            // 对：这是"换一份备份"，不是"再输一次密码"。
        }
    }

    // ---- 随机性 ----

    @Test
    fun `两次加密同一份明文密文不同`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes("same".toByteArray()) }
        val first = File(dir, "a.enc")
        val second = File(dir, "b.enc")
        BackupCrypto.encrypt(source, first, "pw", iterations)
        BackupCrypto.encrypt(source, second, "pw", iterations)
        assertNotEquals(first.readBytes().toList(), second.readBytes().toList())
        // 但两把都能解开。
        val out1 = File(dir, "o1").also { BackupCrypto.decrypt(first, it, "pw") }
        val out2 = File(dir, "o2").also { BackupCrypto.decrypt(second, it, "pw") }
        assertArrayEquals(out1.readBytes(), out2.readBytes())
    }

    @Test
    fun `头部是 40 字节且迭代数写在里面`() {
        val dir = temp()
        val plain = ByteArray(100) { it.toByte() }
        val source = File(dir, "plain.7z").apply { writeBytes(plain) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "pw", iterations)
        // 40 头 + 100 明文 + 16 tag
        assertEquals(40 + plain.size + 16, packed.length().toInt())
        // 大端 u32 在偏移 8。
        val bytes = packed.readBytes()
        val read = ((bytes[8].toInt() and 0xFF) shl 24) or
            ((bytes[9].toInt() and 0xFF) shl 16) or
            ((bytes[10].toInt() and 0xFF) shl 8) or
            (bytes[11].toInt() and 0xFF)
        assertEquals(iterations, read)
    }

    // ---- 流式（D598）----

    @Test
    fun `大文件分块往返`() {
        // 跨多个 64 KiB 分块：输入、输出都不是整包一块。
        val plain = ByteArray(1_000_000 + 12_345) { ((it * 31) % 251).toByte() }
        assertArrayEquals(plain, roundTrip(plain, "pw"))
    }

    @Test
    fun `解密失败不发布明文也不留临时件`() {
        val dir = temp()
        val source = File(dir, "plain.7z").apply { writeBytes(ByteArray(300_000) { it.toByte() }) }
        val packed = File(dir, "packed.enc")
        BackupCrypto.encrypt(source, packed, "right", iterations)
        val target = File(dir, "out.7z")
        try {
            BackupCrypto.decrypt(packed, target, "wrong")
            fail("密码错应当抛")
        } catch (expected: BackupCrypto.WrongPassword) {
            // 对
        }
        assertFalse("认证没过不能发布明文", target.exists())
        assertFalse("临时件要清掉", File(dir, "out.7z.part").exists())
    }

    @Test
    fun `加密失败不留目标文件也不留临时件`() {
        val dir = temp()
        val missing = File(dir, "missing.7z")
        val target = File(dir, "out.enc")
        try {
            BackupCrypto.encrypt(missing, target, "pw", iterations)
            fail("明文不存在应当抛")
        } catch (expected: java.io.IOException) {
            // 对
        }
        assertFalse(target.exists())
        assertFalse(File(dir, "out.enc.part").exists())
    }

    // ---- 强度提示（不拦，只说）----

    @Test
    fun `强度提示只在必要时给`() {
        assertEquals(null, BackupCrypto.strengthHint(""))
        assertTrue(BackupCrypto.strengthHint("abc")!!.contains("太短"))
        assertTrue(BackupCrypto.strengthHint("abcdefgh")!!.contains("还可以"))
        assertEquals(null, BackupCrypto.strengthHint("a-long-enough-password"))
    }
}
