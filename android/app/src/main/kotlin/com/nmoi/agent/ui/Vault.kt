package com.nmoi.agent.ui

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 密钥仓（D156 / `notes/secrets.md` 的 L1；D157 起按供应商分开；D549 加固）。
 *
 * 只解决一件事：**落盘的是密文**。设备被拿走、备份被翻出来，看到的是
 * `[12 字节 IV][密文]`，主密钥在 AndroidKeyStore 里不可导出。
 *
 * # 为什么这一层不能是唯一的防线（D549）
 *
 * 容器与 App **同 UID**（`secrets.md` §1 的地基）。proot 只绑了
 * `/workspace` `/chat` `/images` `/tmp` `/archive` `/dev` `/proc` `/sys`——
 * `vault/` 不在其中。但**这不是硬边界**：同 UID 的进程可以用
 * `/proc/self/root/data/...` 这类经由 procfs 的路径去够 App 私有目录，
 * 而 proot 的路径拦截**不保证**盖住这种走法。
 *
 * 所以这里的立场是：**假设容器能读到 `vault/` 下那些 `.bin`**。那些文件是密文，
 * 而主密钥在 Keystore 里、不可导出。真正要防的是"容器里的代码让 App 自己去解密"，
 * 那件事由 broker（P7.5 第 3 步）管：解密只发生在 App 进程，且只在**授权过的**
 * 目标 host 上交付。
 *
 * 换句话说：这一层的判据不是"容器看不见"，而是"看见了也没用"。
 *
 * # 为什么不用 SQLite
 *
 * 库要能导出、能备份、能被 `load_units` 之类的路径碰到。凭据单独一个文件，
 * 删掉它等于吊销，也不会跟着库一起被拷走。
 *
 * **一个供应商一个文件**（D157）：`vault/provider-<id>.bin`。删掉某个供应商时
 * 只删它自己那一个文件，不碰别人的钥匙。`id = default` 沿用 D156 那版的文件名
 * `vault/provider.bin`——老配置升级上来不需要重新填密钥。
 *
 * # 只有设置能管（D549，用户 2026-12-10 的要求）
 *
 * 增删改只从「供应商」与「密钥管理」那两页发生。系统 shell 与容器里
 * **不给任何关于密钥存放位置的提示**——不打印路径、不在工具描述里提、
 * 不在错误消息里带目录名。理由：那些提示对用户没有用（他不会去翻
 * `/data/data/.../vault`），对读它的代码却是地图。
 */
internal object Vault {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "nmoi.vault.v1"
    /** StrongBox 那一把用单独的名字：生成失败之后不能拿同一个别名去普通 Keystore 里找。 */
    private const val STRONGBOX_ALIAS = "nmoi.vault.v1.sb"
    private const val LEGACY_ID = "default"
    private const val LEGACY_FILE = "provider.bin"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun dir(context: Context): File =
        File(context.filesDir, "vault").apply { mkdirs() }

    /** 文件名只认字母数字与 `-_`：id 是我们自己生成的，但**别拿库里的字符串当路径**。 */
    private fun fileName(id: String): String {
        if (id == LEGACY_ID) return LEGACY_FILE
        val safe = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        return "provider-$safe.bin"
    }

    private fun file(context: Context, id: String): File = File(dir(context), fileName(id))

    /** 有没有存过。不解密，只看文件在不在——打开设置页不该触发一次密钥运算。 */
    fun has(context: Context, id: String): Boolean = file(context, id).exists()

    /**
     * 加密写到 `vault/provider-<id>.bin`。
     *
     * 写临时文件再改名：写一半被杀不会留下半截密文。改名失败就直接写，
     * 也可能失败——那就把错误交回去，别装作存上了。
     */
    fun save(context: Context, id: String, plain: String): Result<Unit> = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val target = file(context, id)
        val tmp = File(dir(context), "${target.name}.tmp")
        tmp.writeBytes(cipher.iv + body)
        if (!tmp.renameTo(target)) {
            target.writeBytes(cipher.iv + body)
            tmp.delete()
        }
    }

    /**
     * 解出来。返回 `null` 的三种情况要分开看（日志里会写是哪一种）：
     * 没存过 / 文件坏了 / 主密钥没了（换机、清数据、Keystore 被重置）。
     * 后两种都意味着"要重填一次密钥"，界面该这么说，而不是装作没配过。
     */
    fun load(context: Context, id: String): String? {
        val file = file(context, id)
        if (!file.exists()) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.size <= IV_BYTES) {
                NLog.w("Vault", "密文长度不对（${bytes.size} 字节），当成没配过：$id")
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                masterKey(),
                GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES),
            )
            val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            String(plain, Charsets.UTF_8)
        } catch (failure: Throwable) {
            // 不打明文、不打密文。只说哪一类失败。
            NLog.w("Vault", "解不开（${failure.javaClass.simpleName}），需要重填密钥：$id")
            null
        }
    }

    /** 吊销：删掉这一个供应商的密钥文件。主密钥留着（下次存同一把，省一次生成）。 */
    fun clear(context: Context, id: String) {
        val file = file(context, id)
        if (file.exists() && !file.delete()) {
            NLog.w("Vault", "删不掉 ${file.name}（还在盘上，但界面已当作没配过）")
        }
    }

    /**
     * 多 Key 池这类"一份 JSON"的密文（D302）。
     *
     * 复用同一个加密与文件名规则，id 取 `keys-<供应商 id>`：和供应商自己的 `provider-<id>.bin`
     * 是两个文件——单 Key 与多 Key **数据不共用**，关掉多 Key 开关不会把池里的 key 当成那把唯一的。
     */
    fun savePool(context: Context, providerId: String, plain: String): Result<Unit> =
        save(context, "keys-$providerId", plain)

    fun loadPool(context: Context, providerId: String): String? = load(context, "keys-$providerId")

    fun hasPool(context: Context, providerId: String): Boolean = has(context, "keys-$providerId")

    fun clearPool(context: Context, providerId: String) {
        clear(context, "keys-$providerId")
    }

    /**
     * 主密钥。**StrongBox 优先，TEE 回落**（`secrets.md` L1）。
     *
     * StrongBox 是独立的防篡改芯片；没有它的设备（大多数中端机）退回 TEE。
     * 两者都是"密钥不可导出"，差别在物理攻击那一档——而那一档本来就不是
     * 这个应用能解决的（设备被拿走 / 被 root 时靠的是别的）。
     *
     * 两个别名：StrongBox 生成失败之后**不能**再拿同一个别名去普通 Keystore 里找
     * （会拿到一个坏掉的 entry）。所以 StrongBox 用一个单独的名字，
     * 找不到再试普通那一个。
     *
     * `setUnlockedDeviceRequired`（Android 9+）：设备锁着时这把钥匙用不了。
     * 这一条挡的是"手机在兜里、某个后台进程想解密"——而本应用的解密只发生在
     * 用户正在用的时候（发请求、开设置页），所以代价可以接受。
     */
    private fun masterKey(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        // 两个别名都找：上一次可能落在 StrongBox 上，也可能落在 TEE 上。
        for (alias in listOf(ALIAS, STRONGBOX_ALIAS)) {
            (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        }

        // 先试 StrongBox（Android 9+ 才有那个 API）。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            runCatching { generate(strongBox = true) }
                .onSuccess { key ->
                    NLog.i("Vault", "主密钥生成在 StrongBox 上")
                    return key
                }
                .onFailure { failure ->
                    // 没有 StrongBox 是常态，不是错误。只在调试通道记一句。
                    NLog.i("Vault", "StrongBox 不可用（${failure.javaClass.simpleName}），退回 TEE")
                }
        }
        val key = generate(strongBox = false)
        NLog.i("Vault", "主密钥生成在 TEE 上")
        return key
    }

    /** 生成一把主密钥。`strongBox = true` 时要求硬件安全模块，失败会抛。 */
    private fun generate(strongBox: Boolean): SecretKey {
        val alias = if (strongBox) STRONGBOX_ALIAS else ALIAS
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // 常驻 API key 不绑生物识别：否则每一次请求都要按一次指纹（secrets.md L1）。
            .setUserAuthenticationRequired(false)
            // 设备锁着时用不了这把钥匙（Android 9+）。见上面那段注释。
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    setUnlockedDeviceRequired(true)
                }
            }
            .apply {
                if (strongBox && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    setIsStrongBoxBacked(true)
                }
            }
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}

/** `sk-abcdef…9f3a` → `sk-****3f9a`。太短就全星：短串的前缀本身就是信息。 */
internal fun maskSecret(plain: String): String {
    val text = plain.trim()
    return when {
        text.isEmpty() -> ""
        text.length <= 8 -> "********"
        else -> text.take(3) + "****" + text.takeLast(4)
    }
}
