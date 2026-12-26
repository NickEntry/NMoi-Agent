package com.nmoi.agent.ui

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份包的**可选加密**（D575）。
 *
 * # 为什么是"整包加密"而不是"包内逐条加密"
 *
 * 用户 2026-12-15 定的：**加密会把文件名一起加密**。7z 的头里写着每条文件的名字
 * （`skills/xxx.md`、`workspaces/w1/a.txt`、`sessions/<id>/...`）——那些名字本身
 * 就是信息：能看出用户用了哪些技能、有几个工作区、有几个会话。
 * 所以加密必须在**打包之后**对整个 `.7z` 做，而不是在包里挑几个文件加密。
 *
 * 代价是整包要解出来才能用：一份 500 MB 的备份，加密导入时要先整份过一遍。
 * 从前（D575–D597）是 `readBytes()` 整份读进内存、`doFinal` 再出一份输出数组——
 * 100 MiB 的包峰值堆约 200 MiB。D598 起改成流式：按 [CHUNK_BYTES] 分块 `cipher.update`，
 * 输入输出各只有一块缓冲。**格式一个字没变**，旧包照样解得开。
 * 认证成功前不发布明文：解密先写 `target.part`，`doFinal` 过了才改名；
 * 失败或取消时把 `.part` 删掉。
 *
 * # 格式
 *
 * ```text
 * 偏移  长度   内容
 * 0     8      "NMOIENC1"（魔数 + 格式版本）
 * 8     4      迭代数（大端 u32）
 * 12    16    salt
 * 28    12    IV
 * 40    …     AES-GCM 密文（含 16 字节 tag）
 * ```
 *
 * 头部 40 字节是**明文**的：不写迭代数与 salt，解密方就不知道该用哪组参数。
 * 它们不是秘密——迭代数是公开的强度参数，salt 与 IV 每次随机生成。
 *
 * **密文里绑了 AAD**（`NMOIENC1` + 迭代数 + salt + IV 那 40 字节原文）：
 * 改任何一个字节都会在解密时 AEADBadTag，而不是"用一个被改过的参数去解密"。
 * 这一条防的是"把迭代数改成 1"那种降级——没有 AAD 时它照样能解出来。
 *
 * # 密码学选择
 *
 * - **PBKDF2-HMAC-SHA256**，默认 210,000 轮（见 [DEFAULT_ITERATIONS] 那段：这个数是量出来的）。
 * - **AES-256-GCM**：带认证，改一个字节就失败，不需要另算 MAC。
 * - salt 16 字节、IV 12 字节，都来自 `SecureRandom`。
 *
 * **不用 Keystore 里那把主密钥**：那样备份只能在造它的那台机器上打开，
 * "带走一份备份"就没有意义了。密码由用户在导出时输入，我们也**不存**它——
 * 存了就等于没有加密（同 UID 的容器能读到那个存储）。
 *
 * # 为什么不用 Argon2 / scrypt
 *
 * 它们在 Android 上没有系统实现，要么引依赖（几 MB 的 .so），要么自己写。
 * 而 PBKDF2 是 JDK 自带的（`SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")`），
 * 从 Android 8（API 26，本项目的 minSdk）起就有。对一个"防备份被翻出来"的场景，
 * 二十万轮 PBKDF2 已经足够——真正的威胁是"网盘里的包被人拿到"，不是"有人有 GPU 农场
 * 并且专门盯着你"。
 */
internal object BackupCrypto {

    /** 魔数 + 格式版本。改格式就改这里，旧版会明确说"认不出"。 */
    private const val MAGIC = "NMOIENC1"

    /** 头部：8 魔数 + 4 迭代数 + 16 salt + 12 IV。 */
    private const val HEADER_BYTES = 40
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256

    /** 流式分块大小（D598）：加解密都按它一块一块过，不再整包进内存。 */
    private const val CHUNK_BYTES = 64 * 1024

    /**
     * 默认迭代数。
     *
     * 这个数是**量出来**的，不是抄的：本机 JDK（比真机慢得多的 PRoot 沙箱）上
     * 600k 要 926ms、300k 要 467ms。手机上大约是这个的 1/3 到 1/2。
     *
     * 取 210,000：OWASP 对 PBKDF2-HMAC-**SHA512** 的建议值就是 210k，而 SHA256 的
     * 每一轮更便宜，所以 210k 的 SHA256 在"猜密码的成本"上并不比 600k 的 SHA512 弱太多。
     * 再往上加，用户按完"开始导出"要等一秒多才看到进度条动——那种等待会让人以为卡住了。
     *
     * **这一条是取舍，不是最优解**：真要按 OWASP 对 SHA256 的 600k，手机上约 0.3–0.5 秒，
     * 也能接受。改这个常量不影响兼容性——迭代数写在每个文件的头里，
     * 旧包用旧参数解得开（只要不低于 [MIN_ITERATIONS]）。
     */
    const val DEFAULT_ITERATIONS = 210_000

    /**
     * 迭代数的下界。解密时读到的迭代数低于这个就拒绝。
     *
     * 为什么要有下界：迭代数写在明文头里，而它是 AAD 的一部分——
     * 改了会 AEADBadTag。但**如果攻击者同时改头和重算密文**（他得知道密码），
     * 那本来就没意义了。真正要防的是"我们自己的旧版本写了 1 轮"那种情况：
     * 一个 1 轮的 PBKDF2 等于没有，而它看起来完全合法。
     */
    private const val MIN_ITERATIONS = 100_000

    /** 迭代数的上界：防止一个恶意包声明 10 亿轮，让导入卡到天荒地老。 */
    private const val MAX_ITERATIONS = 4_000_000

    /**
     * 这个文件是不是加密备份。
     *
     * 只看前 8 字节，不解密、不问密码——**判断"要不要弹密码框"不能依赖密码**。
     */
    fun isEncrypted(source: File): Boolean = runCatching {
        if (!source.isFile) return false
        val head = ByteArray(MAGIC.length)
        source.inputStream().use { stream ->
            if (stream.read(head) != head.size) return false
        }
        String(head, Charsets.US_ASCII) == MAGIC
    }.getOrDefault(false)

    /**
     * 加密：`plain` 按块读、按块写 `target`（D598 起不再整份进内存）。
     *
     * 密码为空时**直接拒绝**，不写任何东西——调用方应当先挡住这种情况，
     * 但这里再挡一次：一个空密码的"加密备份"比没有加密更糟，
     * 因为用户会以为它安全。
     */
    fun encrypt(plain: File, target: File, password: String, iterations: Int = DEFAULT_ITERATIONS) {
        require(password.isNotEmpty()) { "密码不能为空" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "迭代数不在允许范围" }

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val header = header(iterations, salt, iv)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, iterations),
            GCMParameterSpec(TAG_BITS, iv),
        )
        // AAD 就是那 40 字节头：改一个字节都解不开。
        cipher.updateAAD(header)

        // 先写 `.part`，收尾（tag 落盘）之后才改名成 target：中途失败留下的是半截 `.part`，
        // 被下面的 catch 删掉，不会让调用方看到一个"看起来完整"的坏包。
        val temp = partOf(target)
        try {
            FileOutputStream(temp).use { out ->
                out.write(header)
                plain.inputStream().use { input ->
                    val buffer = ByteArray(CHUNK_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        val chunk = cipher.update(buffer, 0, read)
                        if (chunk != null && chunk.isNotEmpty()) out.write(chunk)
                    }
                }
                val tail = cipher.doFinal()
                if (tail != null && tail.isNotEmpty()) out.write(tail)
                out.fd.sync()
            }
            publish(temp, target)
        } catch (failure: Throwable) {
            runCatching { if (temp.exists()) temp.delete() }
            throw failure
        }
    }

    /**
     * 解密：`source` 按块读、按块写 `target`；认证过了才改名发布（D598）。
     *
     * 密码错了抛 [WrongPassword]——调用方要能把它与"文件坏了"分开说：
     * 前者让用户重输，后者让用户换一份备份。把两者混成一句"导入失败"，
     * 用户会一直重输同一个密码。
     */
    fun decrypt(source: File, target: File, password: String) {
        if (password.isEmpty()) throw WrongPassword()
        if (source.length() < HEADER_BYTES + 16) {
            throw Corrupt("文件太短，不是一份完整的加密备份")
        }

        val head = ByteArray(HEADER_BYTES)
        val temp = partOf(target)
        try {
            source.inputStream().use { input ->
                readFully(input, head)
                if (String(head, 0, MAGIC.length, Charsets.US_ASCII) != MAGIC) {
                    throw Corrupt("不是加密备份（没有 $MAGIC 标记）")
                }
                val iterations = readU32(head, MAGIC.length)
                if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
                    // 这一条**先于解密**报：一个 1 轮的包要么是坏的，要么是有人在降级。
                    throw Corrupt("迭代数不在允许范围（$iterations）")
                }
                val salt = head.copyOfRange(MAGIC.length + 4, MAGIC.length + 4 + SALT_BYTES)
                val iv = head.copyOfRange(HEADER_BYTES - IV_BYTES, HEADER_BYTES)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    deriveKey(password, salt, iterations),
                    GCMParameterSpec(TAG_BITS, iv),
                )
                cipher.updateAAD(head)

                // 明文只写 `.part`；`doFinal` 验过 tag 才改名成 target。
                // 认证没过时 `.part` 里可能是半截明文——catch 里删掉它。
                FileOutputStream(temp).use { out ->
                    val buffer = ByteArray(CHUNK_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        val chunk = try {
                            cipher.update(buffer, 0, read)
                        } catch (failure: Throwable) {
                            throw WrongPassword()
                        }
                        if (chunk != null && chunk.isNotEmpty()) out.write(chunk)
                    }
                    val tail = try {
                        cipher.doFinal()
                    } catch (failure: Throwable) {
                        // GCM 只有一种失败：tag 不对。可能是密码错，也可能是文件被改了——
                        // 从密文本身分不出来。所以按"最可能是密码错"报，并说清另一种可能。
                        throw WrongPassword()
                    }
                    if (tail != null && tail.isNotEmpty()) out.write(tail)
                    out.fd.sync()
                }
            }
            publish(temp, target)
        } catch (failure: Throwable) {
            runCatching { if (temp.exists()) temp.delete() }
            throw failure
        }
    }

    /** 流式写盘用的临时件：与 target 同目录，改名是原子的。 */
    private fun partOf(target: File): File =
        File(target.absoluteFile.parentFile, target.name + ".part")

    /** `.part` 写好之后原子换到 target；换不过就把半截删掉再报。 */
    private fun publish(temp: File, target: File) {
        if (temp.renameTo(target)) return
        target.delete()
        if (!temp.renameTo(target)) {
            runCatching { temp.delete() }
            throw IOException("写不进去：${target.name}")
        }
    }

    /** 把 `into` 读满：一次 `read` 可能只给一部分。 */
    private fun readFully(input: InputStream, into: ByteArray) {
        var offset = 0
        while (offset < into.size) {
            val read = input.read(into, offset, into.size - offset)
            if (read < 0) throw Corrupt("文件太短，不是一份完整的加密备份")
            offset += read
        }
    }

    /** 密码不对（或者文件被改过——GCM 分不出这两者）。 */
    class WrongPassword : IOException("密码不对（或者这份备份被改过）")

    /** 文件本身不是一份完整的加密备份。 */
    class Corrupt(message: String) : IOException(message)

    private fun header(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val out = ByteArray(HEADER_BYTES)
        val magic = MAGIC.toByteArray(Charsets.US_ASCII)
        magic.copyInto(out, 0)
        // 大端 u32：与读的一侧同一套字节序，跨平台/跨语言都能对。
        out[MAGIC.length] = ((iterations ushr 24) and 0xFF).toByte()
        out[MAGIC.length + 1] = ((iterations ushr 16) and 0xFF).toByte()
        out[MAGIC.length + 2] = ((iterations ushr 8) and 0xFF).toByte()
        out[MAGIC.length + 3] = (iterations and 0xFF).toByte()
        salt.copyInto(out, MAGIC.length + 4)
        iv.copyInto(out, HEADER_BYTES - IV_BYTES)
        return out
    }

    private fun readU32(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or
            ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or
            (bytes[at + 3].toInt() and 0xFF)

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        // 密码按 UTF-8 取字符：中文密码能正常工作。
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        val raw = factory.generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    /**
     * 给界面用的强度提示。**不拦**，只是让用户知道自己在选什么。
     *
     * 这里不设密码规则（长度、大小写、符号）：备份密码的威胁模型是
     * "包被放到网盘上"，一个 12 位随机串就够了，而强制规则只会让人写在便签上。
     * 但"太短"要说出来——那是最常见的那个错。
     */
    fun strengthHint(password: String): String? = when {
        password.isEmpty() -> null
        password.length < 8 -> "太短：换一台机器也解不开，但别人猜得出来"
        password.length < 12 -> "还可以：再长一点更稳"
        else -> null
    }

}
