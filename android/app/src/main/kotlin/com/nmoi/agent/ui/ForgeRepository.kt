package com.nmoi.agent.ui

import android.content.Context

/**
 * 代码托管平台（D549）：GitHub 与 Codeberg 的令牌、网关、审计。
 *
 * # 令牌存在哪
 *
 * 走 [Vault]：`vault/forge-github.bin` / `vault/forge-codeberg.bin`，AndroidKeyStore
 * 的 AES-GCM 加密，落盘只有密文。**不进库、不进 prefs、不进导出**——
 * 与供应商的 API Key 同一套处置。
 *
 * # 为什么"允许写入"存在 prefs 而令牌存在 Vault
 *
 * 那一位是"这个开关开没开"，不是凭据。放进 Vault 会让"改开关"触发一次密钥运算，
 * 而它本身泄露了也没有危害（危害在令牌上）。
 *
 * # 网关
 *
 * 容器里的 `git` 走 [startGateway] 起的本机端点（`forge_gateway.rs`）。
 * 令牌**不进容器**——容器只看到自己的 git 进程与一个 `127.0.0.1` 端口。
 *
 * # 审计
 *
 * [audit] 读网关记下的那几行（哪一家、什么操作、放行没有）。**不含令牌**。
 */
internal object ForgeRepository {
    private const val FILE = "nmoi_forge"

    /** 一家平台的配置。 */
    data class Entry(
        val forge: String,
        /** 有没有存过令牌（**不解密**，只看文件在不在）。 */
        val hasToken: Boolean,
        /** 允不允许 push / 发评论 / 建 issue。读永远允许。 */
        val allowWrite: Boolean,
    ) {
        val label: String get() = labelOf(forge)
    }

    /** 一家的 wire 名与显示名。顺序就是界面上那一列的顺序。 */
    val ALL: List<Pair<String, String>> = listOf(
        "github" to "GitHub",
        "codeberg" to "Codeberg",
    )

    fun labelOf(forge: String): String =
        ALL.firstOrNull { it.first == forge }?.second ?: forge

    private fun key(forge: String) = "allow_write.$forge"
    private fun vaultId(forge: String) = "forge-$forge"

    /** 一家的当前状态。 */
    fun entry(context: Context, forge: String): Entry = Entry(
        forge = forge,
        hasToken = Vault.has(context, vaultId(forge)),
        allowWrite = prefs(context).getBoolean(key(forge), false),
    )

    fun all(context: Context): List<Entry> = ALL.map { (forge, _) -> entry(context, forge) }

    /**
     * 存令牌。**空串等于删掉**——与供应商那条口径一致（清空即关闭）。
     *
     * 返回 `false` = 写不进 Keystore（换机、清数据、设备被重置）。界面要据此说
     * "要重填一次"，而不是装作存上了。
     */
    fun saveToken(context: Context, forge: String, token: String): Boolean {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            Vault.clear(context, vaultId(forge))
            return true
        }
        return Vault.save(context, vaultId(forge), trimmed).isSuccess
    }

    /** 吊销：删掉这一家的令牌。**网关照常跑**，只是它拿不到凭据了。 */
    fun revoke(context: Context, forge: String) {
        Vault.clear(context, vaultId(forge))
    }

    fun setAllowWrite(context: Context, forge: String, allow: Boolean) {
        prefs(context).edit().putBoolean(key(forge), allow).apply()
    }

    /**
     * 给 FFI 的那一份：`[{forge, token, allow_write}]`。
     *
     * **解出来的明文只活在这个函数与 FFI 调用之间**：拼成 JSON 之后立刻被 FFI 收走，
     * 那边马上包进 `SecretHandle`。这个字符串本身没有别的地方存。
     */
    fun turnArray(context: Context): org.json.JSONArray? {
        val rows = ALL.mapNotNull { (forge, _) ->
            val token = Vault.load(context, vaultId(forge)) ?: return@mapNotNull null
            if (token.isBlank()) return@mapNotNull null
            Triple(forge, token, prefs(context).getBoolean(key(forge), false))
        }
        if (rows.isEmpty()) return null
        val array = org.json.JSONArray()
        for ((forge, token, allowWrite) in rows) {
            array.put(
                org.json.JSONObject()
                    .put("forge", forge)
                    .put("token", token)
                    .put("allow_write", allowWrite),
            )
        }
        return array
    }

    /** 同上，但给 `turn_run` 那种"整份 JSON 里嵌一段"的地方用。 */
    fun turnSpec(context: Context): String? = turnArray(context)?.toString()

    /**
     * 起网关。返回 `{port, prefix, gitconfig, hosts}`；起不来就是 `null`。
     *
     * 前缀每次重新生成（反滥用那一道，见 `forge_gateway.rs` 模块头）。
     * 它**不落日志**——只在容器里那份 `gitconfig` 里出现。
     */
    suspend fun startGateway(context: Context): org.json.JSONObject? {
        if (!NativeBridge.loaded) return null
        val forge = turnArray(context) ?: return null
        val spec = org.json.JSONObject()
            .put("forge", forge)
            .put("prefix", randomPrefix())
        return NmoiFfi.forgeGatewayStart(spec.toString()).getOrNull()
    }

    /** 停网关。幂等。 */
    suspend fun stopGateway() {
        if (!NativeBridge.loaded) return
        runCatching { NmoiFfi.forgeGatewayStop() }
    }

    /** 读审计。**不含令牌**。 */
    suspend fun audit(): List<AuditLine> {
        if (!NativeBridge.loaded) return emptyList()
        return NmoiFfi.forgeAudit().getOrNull()?.let { root ->
            val array = root.optJSONArray("rows") ?: return@let emptyList()
            buildList {
                for (index in 0 until array.length()) {
                    val row = array.optJSONObject(index) ?: continue
                    add(
                        AuditLine(
                            at = row.optLong("at", 0L),
                            host = row.optString("host", ""),
                            action = row.optString("action", ""),
                            allowed = row.optBoolean("allowed", false),
                            label = row.optString("label", ""),
                        ),
                    )
                }
            }
        }.orEmpty()
    }

    /** 审计里的一行。 */
    data class AuditLine(
        val at: Long,
        val host: String,
        val action: String,
        val allowed: Boolean,
        val label: String,
    )

    /**
     * 反滥用前缀。
     *
     * 与 Rust 侧 `random_prefix` 同一个思路：只取时钟会在时钟精度被裁到毫秒时
     * 退化成同一个串。混一个只增不减的计数器，两次调用必然不同。
     */
    private var sequence = 0L

    @Synchronized
    private fun randomPrefix(): String {
        sequence += 1
        val nanos = System.nanoTime()
        // 常数取 Long 的字面量（`0x9E37…` 在 Kotlin 里默认就是 Long），
        // 写成 `uL` 会变成 `ULong`，与 `nanos` 的 `Long` 混用要显式转，没必要。
        val mixed = nanos xor (nanos ushr 17) xor (sequence * -0x61c8864680b583ebL)
        return java.lang.Long.toHexString(mixed).padStart(16, '0').takeLast(16)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
