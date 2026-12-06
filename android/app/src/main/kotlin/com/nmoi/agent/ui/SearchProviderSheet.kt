package com.nmoi.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 「网络搜索」那一层（D520）：挑一家、贴 key、加一台 MCP 服务器。
 *
 * # 为什么从这里进，而不是让用户先去 MCP 页
 *
 * 聊天页输入框上那颗搜索图标从前点了只说"待接"。用户的心智是"我要能搜"，
 * 不是"我要配一台 MCP 服务器"——所以入口在这儿，MCP 那套字段（传输、id、工具名）
 * 全由预置填好。加完之后它照常出现在 MCP 页里，能改能停能删：**同一份配置，两个入口**。
 *
 * # key 只走请求头
 *
 * 用户 2026-12-06 明确要求。这里做三件事把它落住：
 * 1. key 输入框与地址框分开，地址框里出现 `key=` 会被拦下来并说清原因；
 * 2. 拼出来的是 `<header>: Bearer <key>` 这类请求头，**URL 一个字符都不带**；
 * 3. 落盘走 `McpRepository.upsert` → `Vault`（密文），`mcp.json` 里没有明文。
 */
@Composable
internal fun SearchProviderSheet(
    existing: List<McpServerConfig>,
    onDismiss: () -> Unit,
    onChanged: (List<McpServerConfig>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val configured = existing.filter { SearchPresets.isSearch(it.id) }
    // 默认停在"已经配过的第一家"，没有就停第一家预置。别默认成用户没在用的那一家。
    var chosen by remember {
        mutableStateOf(configured.firstOrNull()?.let { SearchPresets.baseId(it.id) } ?: "tavily")
    }
    val preset = SearchPresets.find(chosen) ?: SearchPresets.all.first()
    var url by remember(chosen) { mutableStateOf(preset.url) }
    var key by remember(chosen) { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun add() {
        if (busy) return
        val urlIssue = SearchPresets.urlProblem(url)
        if (urlIssue != null) {
            notice = urlIssue
            return
        }
        val keyIssue = SearchPresets.problem(key)
        if (keyIssue != null) {
            notice = keyIssue
            return
        }
        val server = McpServerConfig(
            id = SearchPresets.uniqueId(existing.map { it.id }, preset.id),
            name = preset.name,
            transport = McpTransportKind.Http,
            url = url.trim(),
            // 值里已经含前缀（`Bearer `），所以这里直接放进去。
            headers = mapOf(preset.headerName to SearchPresets.headerValue(preset, key)),
            enabled = true,
        )
        busy = true
        notice = "正在连 ${preset.name}…"
        onChanged(McpRepository.upsert(context, server))
        scope.launch {
            val result = McpRepository.probe(context, server)
            busy = false
            onChanged(McpRepository.load(context))
            result.fold(
                onSuccess = { probe ->
                    val tools = probe.tools.joinToString("、") { mcpToolShortName(server.id, it.name) }
                    notice = "已连上 ${probe.name.ifEmpty { preset.name }} · ${probe.tools.size} 个工具" +
                        "（${probe.ms} ms）：${tools.ifBlank { "—" }}"
                },
                onFailure = { failure ->
                    notice = "没连上：${failure.message.orEmpty().ifBlank { "原因没记下来" }}" +
                        "（配置已经存下了，可以去 MCP 页改地址或换 header）"
                },
            )
        }
    }

    OverlayCardBox(onDismiss = onDismiss) {
        Text(
            text = "网络搜索",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = if (configured.isEmpty()) {
                "挑一家，贴上 key，就有一台能搜的 MCP 服务器。key 只走请求头，落盘是密文，不进地址。"
            } else {
                "已经配了 ${configured.size} 台：" +
                    configured.joinToString("、") { "${it.name}（${it.tools.size} 个工具）" }
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchPresets.all.forEach { item ->
                    SearchChip(
                        label = item.name,
                        selected = item.id == preset.id,
                        onClick = {
                            chosen = item.id
                            notice = null
                        },
                    )
                }
            }

            Text(
                text = preset.note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )

            Text(
                text = "地址",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp),
            )
            Field(value = url, onValue = { url = it }, singleLine = true)

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "key（走 ${preset.headerName}）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (reveal) "隐藏" else "显示",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { reveal = !reveal }
                        .padding(start = 8.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                )
            }
            Field(
                value = key,
                onValue = { key = it },
                singleLine = true,
                masked = !reveal,
            )

            val urlIssue = if (url.isNotBlank()) SearchPresets.urlProblem(url) else null
            val keyIssue = if (key.isNotBlank()) SearchPresets.problem(key) else null
            val line = notice ?: urlIssue ?: keyIssue
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (line == notice && notice?.startsWith("已连上") == true) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogPill(label = if (configured.isEmpty()) "取消" else "完成", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            DialogPill(
                label = if (busy) "连接中…" else "加一台",
                primary = true,
                enabled = !busy,
                onClick = { add() },
            )
        }
    }
}

@Composable
private fun SearchChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** 一行输入框。`masked` 时画成圆点——key 在屏幕上也不该一直明着摆。 */
@Composable
private fun Field(
    value: String,
    onValue: (String) -> Unit,
    singleLine: Boolean = true,
    masked: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onValue,
                singleLine = singleLine,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (masked) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 搜索那一格旁边的一句话：配了谁、模型能用什么。
 *
 * `null` = 还没配。摆在这里而不是散在别处，是因为用户看完这一句就该知道"下一步做什么"。
 */
internal fun searchSummary(servers: List<McpServerConfig>): String? {
    val active = servers.firstOrNull {
        it.enabled && SearchPresets.isSearch(it.id) && it.tools.isNotEmpty()
    } ?: return null
    return "${active.name} · ${active.tools.size} 个工具"
}