package com.nmoi.agent.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 网络代理（D226）。设置 → 应用设置 →「网络代理」。
 *
 * 三条口径，跟 `notes/proxy.md` 对齐：
 *
 * 1. **热生效**：保存后立刻 `proxyApply`，下一次请求就用新的；正在飞的那条不变。
 * 2. **密码进 Vault**：`prefs` 里只存非密字段，密码在 `vault/proxy.bin`。
 * 3. **没有"测试"按钮之前不摆它**：这一版先不做连通性探测（要另开一条 FFI），
 *    摆一个点了没反应的按钮比没有更糟。
 */
internal object ProxyRepository {
    private const val PREFS = "nmoi_proxy"
    private const val KEY_JSON = "config"
    private const val VAULT_ID = "proxy"

    internal data class Config(
        val enabled: Boolean = false,
        val kind: String = "socks5",
        val host: String = "127.0.0.1",
        val port: Int = 2080,
        val username: String = "",
        val bypass: String = "[REDACTED]",
        val trust: String = "bundle",
        val hasPassword: Boolean = false,
        /** 「本地凭据」要信任的证书正文（D611）。住在 `filesDir/proxy-ca.pem`，不进 prefs。 */
        val caPem: String = "",
    ) {
        /** 交给 FFI 的那一份。密码由调用方现取，不放在这里。 */
        fun toJson(password: String?): JSONObject {
            val json = JSONObject()
                .put("kind", kind)
                .put("host", host.trim())
                .put("port", port)
                .put("username", username.takeIf { it.isNotBlank() })
                .put("password", password?.takeIf { it.isNotBlank() })
                .put("bypass", bypass)
                .put("trust", trust)
            // 只有这一档用得上它；`bundle` 那一档原生层看都不看
            if (trust == "local" && caPem.isNotBlank()) json.put("ca_pem", caPem)
            return json
        }

        fun summary(): String = when {
            !enabled -> "关（直连）"
            else -> "$kind · ${host.trim()}:$port"
        }
    }

    fun load(context: Context): Config {
        val fallback = Config(caPem = ProxyCa.load(context))
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null) ?: return fallback
        return runCatching {
            val json = JSONObject(raw)
            Config(
                enabled = json.optBoolean("enabled", false),
                kind = json.optString("kind", "socks5"),
                host = json.optString("host", "127.0.0.1"),
                port = json.optInt("port", 2080),
                username = json.optString("username", ""),
                bypass = json.optString("bypass", Config().bypass),
                trust = json.optString("trust", "bundle"),
                hasPassword = json.optBoolean("has_password", false),
                caPem = ProxyCa.load(context),
            )
        }.getOrDefault(fallback)
    }

    /** 保存并立刻应用。返回给界面一句话。 */
    suspend fun save(context: Context, config: Config, password: String?): Result<Unit> = runCatching {
        val payload = JSONObject()
            .put("enabled", config.enabled)
            .put("kind", config.kind)
            .put("host", config.host)
            .put("port", config.port)
            .put("username", config.username)
            .put("bypass", config.bypass)
            .put("trust", config.trust)
            .put("has_password", config.hasPassword || !password.isNullOrBlank())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_JSON, payload.toString()).apply()

        if (!password.isNullOrBlank()) {
            Vault.save(context, VAULT_ID, password).getOrThrow()
        }
        apply(context).getOrThrow()
        // 容器那一侧跟着走：开 → 起端点 + 写配置；关 → 只删配置。失败只记日志，
        // 不让"容器没装"把"代理保存成功"这件事吞掉。
        ProxyContainer.sync(context).onFailure {
            NLog.w("Proxy", "容器接线没成功：${it.message}")
        }
    }

    /** 把当前配置推给原生层。启动时也要调一次，否则重启后请求是直连的。 */
    suspend fun apply(context: Context): Result<Unit> {
        val config = load(context)
        val body = JSONObject().put(
            "proxy",
            if (!config.enabled) JSONObject.NULL else config.toJson(password(context)),
        )
        return NmoiFfi.proxyApply(body).map { }
    }

    /**
     * 把已存的密码从 Vault 里删掉，并把 `has_password` 置假。
     *
     * # 为什么需要这个（D465）
     *
     * 有些代理端口**本来就没有密码**。以前填过一次、后来那边改成了免密，
     * 界面上就只能一直留着那串密码——"留空 = 不改"那条规矩在这里正好挡住人：
     * 空着保存等于什么都没改，而用户想要的恰恰是把密码去掉。
     *
     * 所以给一个显式动作：点「清空」= 真的删。与"留空保存"是两件事。
     */
    suspend fun clearPassword(context: Context): Result<Unit> = runCatching {
        // `Vault.clear` 自己吞掉删文件失败（只记日志）：这里要的是"界面上当作没配过"，
        // 与它那一条的语义一致。删不掉时 `has_password` 也要置假——否则界面
        // 说"有密码"、实际加载出来是 null，那两处就各说各话了。
        Vault.clear(context, VAULT_ID)
        val current = load(context)
        val payload = JSONObject()
            .put("enabled", current.enabled)
            .put("kind", current.kind)
            .put("host", current.host)
            .put("port", current.port)
            .put("username", current.username)
            .put("bypass", current.bypass)
            .put("trust", current.trust)
            .put("has_password", false)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_JSON, payload.toString()).apply()
        apply(context).getOrThrow()
        ProxyContainer.sync(context).onFailure {
            NLog.w("Proxy", "容器接线没成功：${it.message}")
        }
    }

    /** 测试按钮要用已存的密码（界面上那个框是空的）。 */
    fun passwordForTest(context: Context): String? = password(context)

    private fun password(context: Context): String? =
        if (!Vault.has(context, VAULT_ID)) null else Vault.load(context, VAULT_ID)
}

/** 设置 → 应用设置 → 网络代理。 */
@Composable
internal fun ProxyScreen(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(ProxyRepository.load(context)) }
    var password by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var probeUrl by remember { mutableStateOf("https://www.google.com") }
    var probeResult by remember { mutableStateOf<String?>(null) }

    // 「本地凭据」的证书（D611）：选一份 PEM → 落到 filesDir/proxy-ca.pem。
    // 选完只是存进本机，**要再点「保存并应用」才推给原生层**——跟其它字段一个节奏。
    val pickCa = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.use { input ->
                        ProxyCa.readCapped(input.bufferedReader())
                    } ?: error("打不开选中的文件")
                    ProxyCa.save(context, text).getOrThrow()
                }
            }
            result.fold(
                onSuccess = { count ->
                    config = config.copy(caPem = ProxyCa.load(context))
                    notice = "已导入 $count 张证书；点「保存并应用」才会用它"
                },
                onFailure = { notice = "导入失败：${it.message}" },
            )
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "网络代理",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启动代理", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "关掉就是直连；改完立刻生效，下一次请求就用新的",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.enabled,
                            onCheckedChange = { on -> config = config.copy(enabled = on) },
                        )
                    }
                }

                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text("代理类型", style = MaterialTheme.typography.bodyLarge)
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            listOf("socks5" to "SOCKS5", "http" to "HTTP", "https" to "HTTPS")
                                .forEach { (wire, label) ->
                                    SettingChip(label, selected = config.kind == wire) {
                                        config = config.copy(kind = wire)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                }
                        }
                        if (config.kind == "https") {
                            Text(
                                "凭据来源",
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                            Row(modifier = Modifier.padding(top = 8.dp)) {
                                SettingChip("可信凭据源", selected = config.trust == "bundle") {
                                    config = config.copy(trust = "bundle")
                                }
                                Spacer(Modifier.width(8.dp))
                                SettingChip("本地凭据", selected = config.trust == "local") {
                                    config = config.copy(trust = "local")
                                }
                            }
                            if (config.trust == "local") {
                                val caCount = ProxyCa.count(config.caPem)
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (caCount == 0) "还没导入证书" else "已导入 $caCount 张证书",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    SettingChip("导入 PEM", selected = false) {
                                        pickCa.launch(arrayOf("*/*"))
                                    }
                                    if (caCount > 0) {
                                        Spacer(Modifier.width(8.dp))
                                        SettingChip("清除", selected = false) {
                                            ProxyCa.clear(context)
                                            config = config.copy(caPem = "")
                                            notice = "已清除导入的证书；点「保存并应用」才会推给原生层"
                                        }
                                    }
                                }
                                Text(
                                    "这一档只信任你导入的 PEM 证书：不读系统根，也不走平台信任库。导入后点「保存并应用」",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            } else {
                                Text(
                                    "内置那一份 Mozilla 根，三端一致；用户装的证书不会被它信任",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }

                        ProxyField("服务器地址", config.host, Modifier.padding(top = 12.dp)) {
                            config = config.copy(host = it)
                        }
                        ProxyField("端口", config.port.toString(), Modifier.padding(top = 10.dp)) {
                            config = config.copy(port = it.trim().toIntOrNull() ?: config.port)
                        }
                        ProxyField("用户名", config.username, Modifier.padding(top = 10.dp)) {
                            config = config.copy(username = it)
                        }
                        ProxyField(
                            label = if (config.hasPassword) "密码（留空 = 不改）" else "密码",
                            value = password,
                            modifier = Modifier.padding(top = 10.dp),
                            secret = true,
                        ) { password = it }
                        // 「清空」（D465）：有些端口本来就没有密码。
                        // 只在**已经存了密码**时出现——没存过的时候摆一颗，
                        // 用户会以为"清空"是清输入框。
                        if (config.hasPassword) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Spacer(Modifier.weight(1f))
                                SettingChip("清空已存密码", selected = false) {
                                    scope.launch {
                                        ProxyRepository.clearPassword(context).fold(
                                            onSuccess = {
                                                config = ProxyRepository.load(context)
                                                password = ""
                                                notice = "已清空密码：这个代理现在按免密连接"
                                            },
                                            onFailure = { notice = "清空失败：${it.message}" },
                                        )
                                    }
                                }
                            }
                        }
                        ProxyField("代理绕过", config.bypass, Modifier.padding(top = 10.dp)) {
                            config = config.copy(bypass = it)
                        }
                        Text(
                            "当同时开启全局代理与供应商代理时，将优先使用供应商代理。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }

                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text("连接测试", style = MaterialTheme.typography.bodyLarge)
                        ProxyField("测试地址", probeUrl, Modifier.padding(top = 8.dp)) {
                            probeUrl = it
                        }
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("测试", selected = false) {
                                scope.launch {
                                    val body = JSONObject()
                                        .put("url", probeUrl.trim())
                                        .put(
                                            "proxy",
                                            if (!config.enabled) JSONObject.NULL
                                            else config.toJson(password.ifBlank { ProxyRepository.passwordForTest(context) }),
                                        )
                                    probeResult = "测试中…"
                                    NmoiFfi.proxyProbe(body).fold(
                                        onSuccess = { result ->
                                            probeResult = if (result.optBoolean("ok", false)) {
                                                "成功 · ${result.optInt("status", 0)} · ${result.optLong("ms", 0)} ms"
                                            } else {
                                                "失败：${result.optString("error", "原因不明")}"
                                            }
                                        },
                                        onFailure = { probeResult = "失败：${it.message}" },
                                    )
                                }
                            }
                        }
                        probeResult?.let { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                }

                Row(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    SettingChip("保存并应用", selected = true) {
                        scope.launch {
                            ProxyRepository.save(context, config, password).fold(
                                onSuccess = {
                                    config = ProxyRepository.load(context)
                                    password = ""
                                    notice = "已应用：${config.summary()}"
                                },
                                onFailure = { notice = "保存失败：${it.message}" },
                            )
                        }
                    }
                }

                Row(modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
                    SettingChip("移除容器垫片", selected = false) {
                        scope.launch {
                            ProxyContainer.removeShim(context).fold(
                                onSuccess = { notice = it },
                                onFailure = { notice = "移除失败：${it.message}" },
                            )
                        }
                    }
                }

                notice?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ProxyField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    secret: Boolean = false,
    onChange: (String) -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        SettingField(
            value = value,
            onChange = onChange,
            placeholder = "",
            secret = secret,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}
