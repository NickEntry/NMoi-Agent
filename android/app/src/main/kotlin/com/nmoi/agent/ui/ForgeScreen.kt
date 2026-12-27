package com.nmoi.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 代码托管（D549）：GitHub 与 Codeberg 的令牌。
 *
 * # 这一页要回答的三件事
 *
 * 1. **配没配**：每一家一行，写着"已配 / 没配"，令牌只显示掩码。
 * 2. **能不能写**：一颗「允许推送」开关。关着的时候模型只能读（看仓库、看 issue）。
 * 3. **它用过什么**：下面那一列审计（哪一家、什么操作、放行没有）。
 *
 * # 为什么令牌框只写不读
 *
 * 存过之后不再回显——与供应商的 API Key 同一条规矩。要看"是不是同一把"就看掩码，
 * 要换就整个重填。回显等于把明文摆到屏幕上，而屏幕上会有截图。
 *
 * # 为什么这一页不在「应用设置」里
 *
 * 它与「工具与工作区」是同一类：**这个应用会替你做什么事**。
 * 应用设置那一页管的是"怎么生成、怎么显示"。
 */
@Composable
internal fun ForgeScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(ForgeRepository.all(context)) }
    var notice by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var audit by remember { mutableStateOf<List<ForgeRepository.AuditLine>>(emptyList()) }
    /** 网关在不在跑。它由容器那边按需起，这一页只显示。 */
    var gateway by remember { mutableStateOf<String?>(null) }

    fun reload() {
        rows = ForgeRepository.all(context)
    }

    BackHandler(enabled = editing != null) { editing = null }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "代码托管",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                notice?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp),
                    )
                }

                Text(
                    text = "令牌加密存在这台设备上（Android Keystore），不进容器、不进日志、不进导出。" +
                        "模型用这两个工具时，令牌只在应用进程里活一次。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 10.dp),
                )

                for (row in rows) {
                    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                        ForgeRow(
                            row = row,
                            onToggleWrite = { on ->
                                ForgeRepository.setAllowWrite(context, row.forge, on)
                                // 立刻推给已起着的网关（D558）：不然关掉写权限之后
                                // 它还拿着旧的那一份，push 照样能过。
                                scope.launch(Dispatchers.IO) { ForgeRepository.pushToGateway(context) }
                                reload()
                                notice = if (on) {
                                    "「${row.label}」允许写入：模型可以发评论、建 issue、开 PR"
                                } else {
                                    "「${row.label}」只能读"
                                }
                            },
                            onEdit = {
                                editing = row.forge
                                draft = ""
                            },
                            onRevoke = {
                                ForgeRepository.revoke(context, row.forge)
                                // 吊销也要立刻生效（D558）：网关那份副本里还有这个令牌。
                                scope.launch(Dispatchers.IO) { ForgeRepository.pushToGateway(context) }
                                reload()
                                notice = "已吊销「${row.label}」的令牌"
                            },
                        )
                    }
                }

                // 令牌输入那一格。**一次只开一家**，避免两个框同时出现在屏幕上。
                editing?.let { forge ->
                    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text(
                                text = "填 ${ForgeRepository.labelOf(forge)} 的令牌",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = tokenHint(forge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            SettingField(
                                value = draft,
                                onChange = { draft = it },
                                placeholder = "粘贴令牌",
                                secret = true,
                                modifier = Modifier.padding(top = 10.dp),
                            )
                            Row(modifier = Modifier.padding(top = 10.dp)) {
                                ChipButton("取消", primary = false) { editing = null }
                                Spacer(Modifier.width(8.dp))
                                ChipButton(
                                    label = "存进去",
                                    primary = true,
                                    enabled = draft.isNotBlank(),
                                ) {
                                    val ok = ForgeRepository.saveToken(context, forge, draft)
                                    editing = null
                                    draft = ""
                                    // 新令牌同样要推进去（D558）：不然这一轮网关还用着旧的。
                                    scope.launch(Dispatchers.IO) { ForgeRepository.pushToGateway(context) }
                                    reload()
                                    notice = if (ok) {
                                        "已存好「${ForgeRepository.labelOf(forge)}」的令牌"
                                    } else {
                                        "存不进 Keystore：换机或清过数据之后要重填一次"
                                    }
                                }
                            }
                        }
                    }
                }

                // 网关状态 + 审计。网关由容器那边按需起，这一页只显示与刷新。
                SettingsCard(modifier = Modifier.padding(top = 12.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "容器里的 git",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = gateway ?: "网关没在跑：第一次在容器里 clone / push 时自动起。" +
                                "它只监听 127.0.0.1，别的设备连不上；令牌一步都不进容器。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            ChipButton("起网关", primary = false) {
                                scope.launch {
                                    val info = withContext(Dispatchers.IO) {
                                        ForgeRepository.startGateway(context)
                                    }
                                    gateway = if (info == null) {
                                        "起不来：先在上面配一家令牌"
                                    } else {
                                        "在跑：127.0.0.1:${info.optInt("port", 0)}"
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            ChipButton("停", primary = false) {
                                scope.launch {
                                    withContext(Dispatchers.IO) { ForgeRepository.stopGateway() }
                                    gateway = null
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            ChipButton("看审计", primary = false) {
                                scope.launch {
                                    audit = withContext(Dispatchers.IO) { ForgeRepository.audit() }
                                    // 蜜罐命中（D633）要顶到提示那一行：它藏在下面那串
                                    // 请求里，用户不会一条条去认。
                                    notice = when {
                                        audit.isEmpty() -> "还没有请求"
                                        audit.any { it.action == "honeypot" } ->
                                            "⚠ 诱饵令牌被用过：容器里有人在找凭据"
                                        else -> null
                                    }
                                }
                            }
                        }
                        if (audit.isNotEmpty()) {
                            Text(
                                text = "最近的请求（不含令牌）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                            for (line in audit.takeLast(20).reversed()) {
                                Text(
                                    text = line.label,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    fontFamily = FontFamily.Monospace,
                                    color = if (line.allowed) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "GitHub 的令牌：Settings → Developer settings → Personal access tokens，" +
                        "勾 repo（fine-grained 就选具体仓库 + Contents 读写）。\n" +
                        "Codeberg 的令牌：Settings → Applications → Generate new token，勾 repository 读写。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 24.dp),
                )
            }
        }
    }
}

/** 每一家的令牌该去哪儿拿、要什么权限。 */
private fun tokenHint(forge: String): String = when (forge) {
    "github" -> "fine-grained PAT：选具体仓库，Contents 读写（要 push 才需要写）"
    "codeberg" -> "Forgejo 的 access token：scope 勾 repository 读写"
    else -> ""
}

@Composable
private fun ForgeRow(
    row: ForgeRepository.Entry,
    onToggleWrite: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onRevoke: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (row.hasToken) {
                        "已配 · ${if (row.allowWrite) "可读可写" else "只读"}"
                    } else {
                        "没配：模型用不了这一家的工具"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (row.hasToken) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    },
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            // 「允许写入」只在配了令牌时才有意义：没配的时候拨它什么都不会发生。
            Switch(
                checked = row.allowWrite,
                onCheckedChange = onToggleWrite,
                enabled = row.hasToken,
            )
        }
        Row(modifier = Modifier.padding(top = 8.dp)) {
            ChipButton(if (row.hasToken) "换令牌" else "填令牌", primary = false) { onEdit() }
            if (row.hasToken) {
                Spacer(Modifier.width(8.dp))
                ChipButton("吊销", primary = false) { onRevoke() }
            }
        }
    }
}
