package com.nmoi.agent.ui

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.withLock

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
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun dir(context: Context): File =
        File(context.filesDir, "vault").apply { mkdirs() }

    private fun file(context: Context, id: String): File? =
        providerFileName(id)?.let { File(dir(context), it) }

    /** 有没有存过。不解密，只看文件在不在——打开设置页不该触发一次密钥运算。 */
    fun has(context: Context, id: String): Boolean = file(context, id)?.exists() ?: false

    /**
     * 加密写到 `vault/provider-<id>.bin`。
     *
     * 三件事，都是审查第 5 条报的：
     *
     * 1. **文件名作为 AAD 绑进密文**。没有 AAD 时，`provider-A.bin` 与 `provider-B.bin`
     *    互换之后两边都能正常解开——密文与文件名之间没有任何密码学绑定。
     *    同 UID 的容器能写 `vault/`，所以"换文件"是一个真实可用的手法。
     * 2. **临时文件用随机后缀**。以前固定是 `<name>.tmp`：同一个 id 并发保存会共用
     *    同一个临时文件，两次写入交错之后 rename，落下的是一份混合密文——
     *    而且是**悄悄**坏的，下次 load 才炸。
     * 3. **同一份文件的保存串行**（见 [lockFor]）。
     */
    fun save(context: Context, id: String, plain: String): Result<Unit> = runCatching {
        val target = file(context, id)
            ?: run {
                // 说出来：调用方多半会把失败弹给用户，而"存不上"必须有个原因。
                // 不打印 id 本身（它可能带着用户填的东西），只说长度与第一个非法字符的位置。
                NLog.w("Vault", "这个 id 不能当文件名（长度 ${id.length}），拒绝保存")
                error("这个 id 不能当文件名（含非法字符）")
            }
        writeEncrypted(target, plain)
    }

    /**
     * 加密 + 原子落盘。**save 与 savePool 共用这一份**。
     *
     * 分开写两份的话，AAD 迟早只在一处加上（或者两处用了不同的东西），
     * 而那种错的表现是"某一个渠道的密钥突然解不开"——排查时没人会先想到 AAD。
     *
     */
    private fun writeEncrypted(target: File, plain: String) {
        // 锁键就是文件名：它才是磁盘上那一份的身份，也天然把 pool 与 provider 分开
        // （`pool-x.bin` 与 `provider-x.bin` 是两个不同的键）。
        lockFor(target.name).withLock {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, masterKey())
            // AAD 用**文件名**而不是裸 id：文件名是磁盘上真正的那一份的身份，
            // 用它绑住之后"把 A 的文件改名叫 B"会在解密时 AEADBadTag。
            cipher.updateAAD(target.name.toByteArray(StandardCharsets.UTF_8))
            val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val payload = cipher.iv + body

            // 随机后缀：并发时两个临时文件互不覆盖。
            val tmp = File.createTempFile("vault-", ".tmp", target.parentFile)
            try {
                tmp.writeBytes(payload)
                if (!tmp.renameTo(target)) {
                    // rename 失败（跨设备、目标被占）就原地写。这条路不原子，
                    // 但比"什么都不写却报成功"好——失败了会把异常交回去。
                    target.writeBytes(payload)
                }
            } finally {
                // 写成功时 rename 已经把 tmp 移走了，这里删的是失败残留。
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    /**
     * 解密。**load 与 loadPool 共用这一份**，理由同 [writeEncrypted]。
     *
     * # 旧格式回落（升级路径）
     *
     * D573 之前的密文**没有 AAD**。加 AAD 之后那些文件会 AEADBadTag 解不开，
     * 而它们的明文是用户手上唯一的一份供应商密钥——解不开就等于让升级把密钥弄丢。
     *
     * 所以解不开时**再用不带 AAD 的老办法试一次**，成功就**原地升级**成新格式
     * （读出来之后立刻 `writeEncrypted` 覆盖）。这样：
     *
     * - 老用户升级上来，密钥照常能用，且下一次用到时自动变成有 AAD 的；
     * - 新格式解不开时不再回落——那说明文件真的坏了或主密钥变了，
     *   回落只会把"坏了"多拖一次解密。
     *
     * 回落的窗口只有一次：升级之后文件里就是新格式了。
     */
    private fun readEncrypted(context: Context, file: File, label: String): String? {
        if (!file.exists()) return null
        val bytes = try {
            file.readBytes()
        } catch (failure: Throwable) {
            NLog.w("Vault", "读不出来（${failure.javaClass.simpleName}）：$label")
            return null
        }
        if (bytes.size <= IV_BYTES) {
            NLog.w("Vault", "密文长度不对（${bytes.size} 字节），当成没配过：$label")
            return null
        }

        // 先按新格式（带 AAD）。
        decryptWith(bytes, file.name)?.let { return it }

        // 再按旧格式（不带 AAD）。**只在还有旧格式文件时**才试。
        //
        // 为什么要这个开关：不加的话，"把 provider-A.bin 改名成 provider-B.bin"
        // 可以靠回落绕过 AAD——新格式解不开，旧格式却能解开，等于 AAD 白加。
        // 开关是**一次性的**：全部文件都升级完之后关掉，之后就只有新格式。
        if (!legacyFormatStillPossible(context)) return null
        val legacy = decryptWith(bytes, aad = null)
        if (legacy == null) {
            // 两种都解不开：真的坏了，或者主密钥没了（换机、清数据）。
            NLog.w("Vault", "解不开（新旧两种格式都试过），需要重填密钥：$label")
            return null
        }
        NLog.i("Vault", "旧格式密文，原地升级成带 AAD 的新格式：$label")
        runCatching { writeEncrypted(file, legacy) }
            .onFailure { failure ->
                // 升级失败不影响这一次使用：明文已经拿到了，下次再试。
                NLog.w("Vault", "升级失败（${failure.javaClass.simpleName}），这次照旧用：$label")
                return legacy
            }
        // 升级成功了：看看目录里还有没有旧文件。全升级完了就写标记，
        // 从此关掉回落（否则那个绕过口永远开着）。
        retireLegacyIfDone(context)
        return legacy
    }

    /**
     * 还有没有可能是旧格式（D573 之前的密文没有 AAD）。
     *
     * 判据是一个标记文件 `vault/.format`：里面写着 `2` 就说明这一台设备上
     * **所有**文件都已经升级成新格式了，此后不再回落。
     *
     * 为什么需要它：回落是给"升级上来的老用户"用的，但它同时是一个绕过口——
     * 把 `provider-A.bin` 改名成 `provider-B.bin`，新格式解不开、旧格式却解得开，
     * AAD 就白加了。所以回落只在"这台设备上还可能有旧文件"时打开，
     * 一旦确认全部升级完（[markFormatV2]），就永久关掉。
     *
     * 升级的时机：每次成功用回落解出一个文件，就检查一遍目录里还有没有
     * 不带标记的旧文件（见 [markFormatV2] 的调用点）。
     */
    private fun legacyFormatStillPossible(context: Context): Boolean =
        !formatMarker(context).exists()

    private fun formatMarker(context: Context): File = File(dir(context), ".format")

    /**
     * 确认"这一台设备上已经没有旧格式文件了"，写下标记。
     *
     * 只在**全部文件都用新格式解得开**之后调（见 [readEncrypted] 的调用方）。
     * 写失败不影响正确性——只是下次还会走一遍回落，多一次解密而已。
     */
    private fun markFormatV2(context: Context) {
        runCatching {
            formatMarker(context).writeText("2")
        }.onFailure { failure ->
            NLog.w("Vault", "写格式标记失败（${failure.javaClass.simpleName}），下次还会回落一次")
        }
    }

    /**
     * 如果目录里已经没有任何"只能按旧格式解开"的文件了，写下标记关掉回落。
     *
     * 怎么判断"只能按旧格式解开"：对每个 `.bin` 只试**新格式**，全部都能解开就是升级完了。
     * 这里**不**用旧格式去试——那会把"坏文件"当成"还需要回落"，
     * 于是标记永远写不下、绕过口永远开着。
     *
     * 只在刚升级完一个文件时调（频率就是"用户升级之后第一次用到密钥"那一下）。
     */
    private fun retireLegacyIfDone(context: Context) {
        if (!legacyFormatStillPossible(context)) return
        val files = dir(context).listFiles { file ->
            file.isFile && file.name.endsWith(".bin")
        } ?: return
        // 密钥只取一次：Keystore 是跨进程的，几十个文件各取一次会明显卡。
        val key = runCatching { masterKey() }.getOrNull() ?: return
        for (file in files) {
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return
            if (bytes.size <= IV_BYTES) continue
            // 只要有一个解不开新格式，就说明还没升级完，这一次不写标记。
            if (decryptWith(bytes, file.name, key) == null) return
        }
        markFormatV2(context)
        NLog.i("Vault", "全部密文已是新格式，此后不再回落旧格式")
    }

    /**
     * 一次解密尝试。`aad = null` 表示旧格式。失败返回 `null`，不抛。
     *
     * `key` 可以不传：批量检查时传同一把，省掉每个文件一次 Keystore 取密钥
     * （那一次是真的慢——Keystore 是跨进程的）。
     */
    private fun decryptWith(
        bytes: ByteArray,
        aad: String?,
        key: SecretKey? = null,
    ): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key ?: masterKey(),
            GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES),
        )
        if (aad != null) {
            cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        }
        val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        String(plain, Charsets.UTF_8)
    } catch (failure: Throwable) {
        // 不打明文、不打密文。调用方决定要不要报。
        null
    }

    /**
     * 解出来。返回 `null` 的三种情况要分开看（日志里会写是哪一种）：
     * 没存过 / 文件坏了 / 主密钥没了（换机、清数据、Keystore 被重置）。
     * 后两种都意味着"要重填一次密钥"，界面该这么说，而不是装作没配过。
     */
    fun load(context: Context, id: String): String? {
        val file = file(context, id) ?: run {
            NLog.w("Vault", "这个 id 不能当文件名（长度 ${id.length}），当成没配过")
            return null
        }
        return readEncrypted(context, file, id)
    }

    /** 吊销：删掉这一个供应商的密钥文件。主密钥留着（下次存同一把，省一次生成）。 */
    fun clear(context: Context, id: String) {
        val file = file(context, id) ?: return
        if (file.exists() && !file.delete()) {
            NLog.w("Vault", "删不掉 ${file.name}（还在盘上，但界面已当作没配过）")
        }
    }

    /**
     * 多 Key 池这类"一份 JSON"的密文（D302）。
     *
     * 和供应商自己的 `provider-<id>.bin` 是两个文件——单 Key 与多 Key **数据不共用**，
     * 关掉多 Key 开关不会把池里的 key 当成那把唯一的。
     *
     * **命名空间要分开**（审查第 5 条）：以前 pool 的 id 是 `keys-<供应商 id>`，
     * 而 `fileName` 又把它拼成 `provider-keys-<供应商 id>.bin`。于是
     * 一个 id 恰好叫 `keys-openai` 的供应商，和 `openai` 的 pool 会落在同一个文件上，
     * 互相覆盖。现在 pool 走自己的前缀（`pool-<id>.bin`），两套 id 永远不相交。
     */
    fun savePool(context: Context, providerId: String, plain: String): Result<Unit> = runCatching {
        val target = poolFile(context, providerId)
            ?: error("这个供应商 id 不能当文件名（含非法字符）")
        writeEncrypted(target, plain)
    }

    fun loadPool(context: Context, providerId: String): String? {
        val file = poolFile(context, providerId) ?: run {
            NLog.w("Vault", "这个供应商 id 不能当文件名（长度 ${providerId.length}），当成没配过")
            return null
        }
        return readEncrypted(context, file, providerId)
    }

    fun hasPool(context: Context, providerId: String): Boolean =
        poolFile(context, providerId)?.exists() ?: false

    fun clearPool(context: Context, providerId: String) {
        val file = poolFile(context, providerId) ?: return
        if (file.exists() && !file.delete()) {
            NLog.w("Vault", "删不掉 ${file.name}（还在盘上，但界面已当作没配过）")
        }
    }

    private fun poolFile(context: Context, providerId: String): File? =
        poolFileName(providerId)?.let { File(dir(context), it) }

    // ---- 作用域（D644）：供应商 / 端点 / 模型三层各自一套单 Key 与池 ----

    /**
     * 单 Key 按作用域读写。
     *
     * `provider:<id>` 沿用老文件名（升级不用重填）；端点与模型走 [scopeFileName] 的十六进制名——
     * 模型 id 里带 `/`、`.`、`[分组]` 这类字符，直接当文件名会撞或写不进去。
     */
    fun saveScope(context: Context, scope: String, plain: String): Result<Unit> = runCatching {
        val target = scopeKeyFile(context, scope) ?: error("这个作用域不能当文件名")
        writeEncrypted(target, plain)
    }

    fun loadScope(context: Context, scope: String): String? {
        val file = scopeKeyFile(context, scope) ?: run {
            NLog.w("Vault", "这个作用域不能当文件名（长度 ${scope.length}），当成没配过")
            return null
        }
        return readEncrypted(context, file, scope)
    }

    fun hasScope(context: Context, scope: String): Boolean =
        scopeKeyFile(context, scope)?.exists() ?: false

    fun clearScope(context: Context, scope: String) {
        val file = scopeKeyFile(context, scope) ?: return
        if (file.exists() && !file.delete()) {
            NLog.w("Vault", "删不掉 ${file.name}（还在盘上，但界面已当作没配过）")
        }
    }

    fun savePoolScope(context: Context, scope: String, plain: String): Result<Unit> = runCatching {
        val target = scopePoolFile(context, scope) ?: error("这个作用域不能当文件名")
        writeEncrypted(target, plain)
    }

    fun loadPoolScope(context: Context, scope: String): String? {
        val file = scopePoolFile(context, scope) ?: run {
            NLog.w("Vault", "这个作用域不能当文件名（长度 ${scope.length}），当成没配过")
            return null
        }
        return readEncrypted(context, file, scope)
    }

    fun hasPoolScope(context: Context, scope: String): Boolean =
        scopePoolFile(context, scope)?.exists() ?: false

    fun clearPoolScope(context: Context, scope: String) {
        val file = scopePoolFile(context, scope) ?: return
        if (file.exists() && !file.delete()) {
            NLog.w("Vault", "删不掉 ${file.name}（还在盘上，但界面已当作没配过）")
        }
    }

    /**
     * 启动对账（D644）：端点 / 模型作用域里已经不在 `alive` 里的那些文件删掉。
     *
     * 只碰新前缀（`epkey-` / `eppool-` / `mkey-` / `mpool-`）——供应商级的
     * `provider-*.bin` / `pool-*.bin` 由删供应商那条路管，不在这里动。
     * 判据是**算出来的文件名**，不解码：文件名可能是哈希（太长的 scope）。
     */
    fun pruneScopes(context: Context, alive: Set<String>): Int {
        val keep = HashSet<String>()
        for (scope in alive) {
            scopeKeyFile(context, scope)?.let { keep.add(it.name) }
            scopePoolFile(context, scope)?.let { keep.add(it.name) }
        }
        val files = dir(context).listFiles { file ->
            file.isFile && file.name.endsWith(".bin") && SCOPE_PREFIXES.any { file.name.startsWith(it) }
        } ?: return 0
        var removed = 0
        for (file in files) {
            if (file.name in keep) continue
            if (file.delete()) removed += 1
        }
        return removed
    }

    private fun scopeKeyFile(context: Context, scope: String): File? {
        if (scope.startsWith(KeyScopes.PROVIDER_PREFIX)) {
            return providerFileName(scope.removePrefix(KeyScopes.PROVIDER_PREFIX))
                ?.let { File(dir(context), it) }
        }
        val prefix = if (scope.startsWith(KeyScopes.ENDPOINT_PREFIX)) "epkey" else "mkey"
        return scopeFileName(prefix, scope)?.let { File(dir(context), it) }
    }

    private fun scopePoolFile(context: Context, scope: String): File? {
        if (scope.startsWith(KeyScopes.PROVIDER_PREFIX)) {
            return poolFileName(scope.removePrefix(KeyScopes.PROVIDER_PREFIX))
                ?.let { File(dir(context), it) }
        }
        val prefix = if (scope.startsWith(KeyScopes.ENDPOINT_PREFIX)) "eppool" else "mpool"
        return scopeFileName(prefix, scope)?.let { File(dir(context), it) }
    }

    private val SCOPE_PREFIXES = listOf("epkey-", "eppool-", "mkey-", "mpool-")

    /**
     * 一个 id 一把锁：同一个 id 的保存串行，不同 id 互不影响（审查第 5 条）。
     *
     * 为什么需要：`save` 是"读主密钥 → 加密 → 写临时文件 → 改名"四步。
     * 两个线程同时存同一个 id 时，各自的临时文件（以前是固定的 `.tmp`）会互相覆盖，
     * rename 之后落下的是一份**混合密文**——坏得很安静，下次 load 才炸。
     *
     * 为什么不用一把全局锁：不同供应商各存各的钥匙，本来就没有共享状态；
     * 一把大锁会让"同时改两个供应商的密钥"白等，而那种等待在界面上表现为卡一下。
     *
     * 表只增不减：id 的数量是"用户配过几个供应商"，几十的量级，
     * 为它做回收不值得（回收本身就要一把锁，等于把问题挪了个位置）。
     */
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    private fun lockFor(id: String): ReentrantLock =
        locks.computeIfAbsent(id) { ReentrantLock() }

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

/**
 * 供应商密钥的文件名。**不合法就返回 `null`，不做过滤**（审查第 5 条）。
 *
 * 以前是 `id.filter { … }`：那是**静默删除**字符，不是拒绝。
 * 于是 `a/b` 与 `ab` 落到同一个 `provider-ab.bin`，两份密钥互相覆盖——
 * 用户看到的是"我配的两个供应商，只有一个的密钥是对的"，而日志里什么都不会有。
 *
 * 返回 `null` 表示"这个 id 不能当文件名"，调用方当作失败处理：
 * 让它当场失败，比让它悄悄写进另一个人的文件好。
 *
 * 抽成顶层纯函数是为了能单测——它不碰文件系统、不碰 Keystore。
 */
internal fun providerFileName(id: String): String? {
    // 老版本只有一条记录，文件名不带 id。沿用它是为了升级不用重填密钥。
    if (id == "default") return "provider.bin"
    if (id.isEmpty()) return null
    if (!id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
    return "provider-$id.bin"
}

/**
 * 多 Key 池的文件名。与供应商**分开前缀**（审查第 5 条）。
 *
 * 以前 pool 的 id 是 `keys-<供应商 id>`，再由 [providerFileName] 拼成
 * `provider-keys-<供应商 id>.bin`。于是：
 *
 * - 一个 id 恰好叫 `keys-openai` 的供应商，和 `openai` 的 pool 落在同一个文件上；
 * - 关掉多 Key 开关之后，池里那份会被当成"那把唯一的密钥"读出来。
 *
 * 现在 pool 用自己的前缀，两套 id 永远不相交。
 */
internal fun poolFileName(providerId: String): String? {
    if (providerId.isEmpty()) return null
    if (!providerId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
    return "pool-$providerId.bin"
}

/**
 * 三种作用域（D644）。字符串形态就是 KeyPool 的键、也是 Vault 文件名里的那一段：
 *
 * - `provider:<供应商 id>` —— 供应商级（老用户那一份）；
 * - `ep:<供应商 id>:<类型>` —— 多端点下某个端点自己的；
 * - `model:<供应商 id>/<模型 id>` —— 模型级自定义。
 */
internal object KeyScopes {
    const val PROVIDER_PREFIX = "provider:"
    const val ENDPOINT_PREFIX = "ep:"
    const val MODEL_PREFIX = "model:"

    fun provider(providerId: String): String = "$PROVIDER_PREFIX$providerId"
    fun endpoint(providerId: String, kind: String): String = "$ENDPOINT_PREFIX$providerId:$kind"
    fun model(providerId: String, modelId: String): String = "$MODEL_PREFIX$providerId/$modelId"
}

/**
 * 作用域的文件名（D644）：整段十六进制编码，**一一对应**（不像 filter 那样把两个 id 折成一个）。
 *
 * 为什么不用 [providerFileName] 那套「只许字母数字」：模型 id 里带 `/`、`.`、`[分组]`，
 * 那套会直接拒绝，而模型级的密钥总得有地方存。
 * 太长的用 sha256（文件名上限 255 字节），哈希不可逆——清理时按「现存作用域算出来的名字」比对，
 * 不靠解码。
 */
internal fun scopeFileName(prefix: String, scope: String): String? {
    if (scope.isEmpty()) return null
    val bytes = scope.toByteArray(Charsets.UTF_8)
    val hex = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append("0123456789abcdef"[value ushr 4])
            append("0123456789abcdef"[value and 0x0F])
        }
    }
    val body = if (hex.length <= 180) hex else "h" + sha256Hex(bytes)
    return "$prefix-$body.bin"
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(digest.size * 2) {
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            append("0123456789abcdef"[value ushr 4])
            append("0123456789abcdef"[value and 0x0F])
        }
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
