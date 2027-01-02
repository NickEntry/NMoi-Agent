package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * MCP 服务器（D505）：列表。
 *
 * 一行一台：名字 + 一句状态（`已连 · N 个工具` / `没连上：原因` / `还没连过`），
 * 右边一个开关（这台参不参与），点行本身进编辑页。
 *
 * # 两级开关各管一件事（D506）
 *
 * 列表这一行的开关 = **这台参不参与**（关掉之后 `turn_run` 不带它，core 也就不会声明
 * 它的工具）。工具级的开关在编辑页的「工具」那一段，落在 `tools_off` 里，
 * 管的是"这一条声明不声明"。两者都真的有效果——所以都摆出来。
 *
 * # 状态那一句从哪来
 *
 * `mcp.json` 里记着上一次测试连接的结果，所以打开面板不用现连（连一次可能要几秒，
 * 而列表是随手翻的地方）。要现连就进编辑页按「测试连接」。
 */
@Composable
internal fun McpScreen(
    onBack: () -> Unit,
    onOpen: (String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var servers by remember { mutableStateOf(McpRepository.load(context)) }
    val enabled = servers.count { it.enabled }
    // 探活进度：`(做完几台, 一共几台)`。`null` = 没在探。
    // 为什么要有这一行：STDIO 那一档一台可能要起进程、几秒才回；没有进度就是"点了没反应"。
    var probing by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    fun refresh(targets: List<McpServerConfig>) {
        if (probing != null || targets.isEmpty()) return
        probing = 0 to targets.size
        scope.launch {
            for (server in targets) {
                // 一台一台来：同时起三个 STDIO server 没有收益，而失败原因会挤在一起。
                McpRepository.probe(context, server)
                servers = McpRepository.load(context)
                probing = (probing?.first?.plus(1) ?: 0) to targets.size
            }
            probing = null
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = "MCP 服务器",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = when {
                            probing != null -> "连接中 ${probing!!.first}/${probing!!.second}…"
                            servers.isEmpty() -> "还没添加"
                            else -> "${servers.size} 台 · $enabled 台启用"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 进这一页时，把"启用但从没连过"的探一次（通常就是刚从编辑页加完回来那一台）。
            // 只探这一种：连过的服务器不重连——列表是随手翻的地方，每次进来都全探一遍
            // 就成了"打开设置要等五秒"。想强制刷新用下面那一行「重新检测全部」。
            LaunchedEffect(Unit) {
                refresh(servers.filter { it.enabled && it.lastOk == null })
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (servers.isEmpty()) {
                    McpEmpty()
                } else {
                    SettingsCard {
                        servers.forEachIndexed { index, server ->
                            McpServerRow(
                                server = server,
                                onOpen = { onOpen(server.id) },
                                onToggle = { on ->
                                    servers = McpRepository.setEnabled(context, server.id, on)
                                },
                            )
                            if (index != servers.lastIndex) RowDivider(leading = 14.dp)
                        }
                    }
                }

                Box(modifier = Modifier.padding(horizontal = 24.dp)) {
                    WideButton(
                        label = "添加服务器",
                        enabled = true,
                        onClick = { onOpen(null) },
                    )
                }

                if (servers.any { it.enabled }) {
                    // 次动作走文字，不再摆第二颗填色按钮：一屏一个主按钮。
                    // 现成的清单是"上一次 probe 的结果"，服务器后来加了工具，只有重探才知道。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp)
                            .clickable(enabled = probing == null) {
                                refresh(servers.filter { it.enabled })
                            }
                            .padding(vertical = 10.dp),
                    ) {
                        Text(
                            text = if (probing == null) {
                                "重新检测全部（${servers.count { it.enabled }} 台）"
                            } else {
                                "正在检测…"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (probing == null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun McpEmpty() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "还没有服务器",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "HTTP、SSE、STDIO 三种都行；加一台之后可以在编辑页里测试连接。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun McpServerRow(
    server: McpServerConfig,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(onClick = onOpen)
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = server.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${server.transport.label} · ${server.id} · ${McpRepository.statusLine(server)}",
                style = MaterialTheme.typography.labelSmall,
                color = if (server.lastOk == false && server.enabled) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Spacer(modifier = Modifier.size(8.dp))
        Switch(checked = server.enabled, onCheckedChange = onToggle)
    }
}

/**
 * MCP 服务器：编辑一台（`serverId == null` = 新建）。
 *
 * 表单按传输分开：HTTP / SSE 要地址与请求头，STDIO 要命令、参数、工作目录与 shell。
 * 三样都留着一个**测试连接**：填完不点一下，用户没法知道对面是不是 MCP。
 */
@Composable
internal fun McpEditScreen(
    serverId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val existing = remember(serverId) { serverId?.let { McpRepository.find(context, it) } }
    // 只出名字（S4 剩处 / D650）：这一页只用 id 与名字，不数文件。
    val workspaces = remember { WorkspaceRepository.listRefs(context) }
    val containerReady = remember { EnvirConfig.ready(context) != null }

    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var id by remember { mutableStateOf(existing?.id.orEmpty()) }
    var transport by remember { mutableStateOf(existing?.transport ?: McpTransportKind.Http) }
    var url by remember { mutableStateOf(existing?.url.orEmpty()) }
    var headerText by remember { mutableStateOf(formatHeaderLines(existing?.headers.orEmpty())) }
    var command by remember { mutableStateOf(existing?.command.orEmpty()) }
    var argText by remember { mutableStateOf(existing?.args.orEmpty().joinToString("\n")) }
    var cwd by remember { mutableStateOf(existing?.cwd.orEmpty()) }
    var envText by remember { mutableStateOf(formatEnvLines(existing?.env.orEmpty())) }
    // 新加一台时的默认档：装过隔离环境就用容器。Android 宿主上没有 node / python，
    // 系统 shell 那一档只能跑 PATH 里真有的程序——默认落在它上面等于第一把就失败。
    var shell by remember {
        mutableStateOf(
            existing?.shell ?: if (containerReady) McpShellKind.Container else McpShellKind.System,
        )
    }
    var workspaceId by remember { mutableStateOf(existing?.workspaceId.orEmpty()) }
    var enabled by remember { mutableStateOf(existing?.enabled ?: true) }
    var tools by remember { mutableStateOf(existing?.tools.orEmpty()) }
    // 面板上关掉的那一批。工具级的开关落在 `tools_off` 里（键是 `mcp__<id>__<工具>`）：
    // 关掉 = 这一轮**不声明**，不是声明了再拒绝（与本地工具那一条同一套语义）。
    var off by remember { mutableStateOf(ToolingRepository.toolsOff(context).toSet()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var probing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    /** 当前表单拼出来的一台（保存与测试连接共用同一份，避免两处口径不同）。 */
    fun draft(): McpServerConfig = McpServerConfig(
        id = id.trim(),
        name = name.trim().ifEmpty { id.trim() },
        transport = transport,
        url = url.trim(),
        headers = parseHeaderLines(headerText),
        command = command.trim(),
        args = parseArgLines(argText),
        cwd = cwd.trim(),
        env = parseEnvLines(envText),
        shell = shell,
        workspaceId = workspaceId,
        enabled = enabled,
        tools = tools,
        lastOk = existing?.lastOk,
        lastError = existing?.lastError.orEmpty(),
        lastAt = existing?.lastAt ?: 0L,
        lastServerName = existing?.lastServerName.orEmpty(),
        lastProtocol = existing?.lastProtocol.orEmpty(),
    )

    /** 保存前的检查：返回第一件说不通的事，`null` = 可以存。 */
    fun problem(server: McpServerConfig): String? {
        if (name.isBlank()) return "给这台服务器起个名字"
        mcpIdProblem(server.id)?.let { return it }
        if (McpRepository.load(context).any { it.id == server.id && it.id != existing?.id }) {
            return "标识 `${server.id}` 已经有一台在用了"
        }
        return when (server.transport) {
            McpTransportKind.Stdio -> when {
                server.command.isEmpty() -> "STDIO 这一档要填命令"
                // 两档的 cwd 不是同一个坐标系，判据抽在 `mcpCwdProblem` 里（可单测）。
                else -> mcpCwdProblem(server.shell, server.cwd)
            }
            else ->
                if (server.url.isEmpty()) "${server.transport.label} 这一档要填地址" else null
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = if (existing == null) "添加 MCP 服务器" else existing.name,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (existing == null) {
                            "填完先测试连接，再保存"
                        } else {
                            McpRepository.statusLine(existing)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ---- 名称与标识 ----
                SettingsCard {
                    McpFieldRow("名称") {
                        SettingField(
                            value = name,
                            onChange = {
                                name = it
                                if (id.isBlank()) id = McpRepository.suggestId(context, it)
                            },
                            placeholder = "文件系统",
                        )
                    }
                    RowDivider(leading = 14.dp)
                    McpFieldRow("标识", note = "工具名里用它：mcp__标识__工具") {
                        SettingField(
                            value = id,
                            onChange = { id = it.trim().lowercase() },
                            placeholder = "fs",
                        )
                    }
                }

                // ---- 传输 ----
                SettingsCard {
                    McpFieldRow("传输") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            McpTransportKind.entries.forEach { kind ->
                                SettingChip(
                                    label = kind.label,
                                    selected = transport == kind,
                                    onClick = { transport = kind },
                                )
                            }
                        }
                    }
                    if (transport == McpTransportKind.Stdio) {
                        RowDivider(leading = 14.dp)
                        McpFieldRow(
                            "命令",
                            note = if (shell == McpShellKind.Container) {
                                "容器里的程序（node / python / npx 在这一档）"
                            } else {
                                "只认 PATH 或绝对路径：宿主上没有 node"
                            },
                        ) {
                            SettingField(
                                value = command,
                                onChange = { command = it },
                                placeholder = if (shell == McpShellKind.Container) "npx" else "/system/bin/sh",
                            )
                        }
                        RowDivider(leading = 14.dp)
                        McpFieldRow("参数", note = "一行一个") {
                            McpLinesField(
                                value = argText,
                                onChange = { argText = it },
                                placeholder = "-y\n@modelcontextprotocol/server-filesystem\n/workspace",
                                rows = 3,
                            )
                        }
                        RowDivider(leading = 14.dp)
                        McpFieldRow("shell") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SettingChip(
                                    label = McpShellKind.System.label,
                                    selected = shell == McpShellKind.System,
                                    onClick = { shell = McpShellKind.System },
                                )
                                if (containerReady) {
                                    SettingChip(
                                        label = McpShellKind.Container.label,
                                        selected = shell == McpShellKind.Container,
                                        onClick = { shell = McpShellKind.Container },
                                    )
                                } else {
                                    // 灰的判据是"有没有东西可跑"：隔离环境没装，容器这一档起不来。
                                    // 名字里就把原因带上——挂一行小字解释是文档该说的话。
                                    SettingChip(
                                        label = "容器（未安装）",
                                        selected = false,
                                        enabled = false,
                                        onClick = {},
                                    )
                                }
                            }
                        }
                        if (shell == McpShellKind.Container) {
                            RowDivider(leading = 14.dp)
                            McpFieldRow("工作区", note = "绑到容器的 /workspace") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    workspaces.forEach { workspace ->
                                        val current = workspaceId.ifEmpty {
                                            workspaces.firstOrNull()?.id.orEmpty()
                                        }
                                        SettingChip(
                                            label = workspace.name,
                                            selected = current == workspace.id,
                                            onClick = { workspaceId = workspace.id },
                                        )
                                    }
                                }
                            }
                        }
                        RowDivider(leading = 14.dp)
                        McpFieldRow(
                            "工作目录",
                            note = if (shell == McpShellKind.Container) "相对 /workspace，留空就是 /workspace" else "留空跟随 App",
                        ) {
                            SettingField(
                                value = cwd,
                                onChange = { cwd = it },
                                placeholder = if (shell == McpShellKind.Container) "mcp/" else "/data/…",
                            )
                        }
                        RowDivider(leading = 14.dp)
                        McpFieldRow("环境变量", note = "一行一个 KEY=VALUE") {
                            McpLinesField(
                                value = envText,
                                onChange = { envText = it },
                                placeholder = "KEY=VALUE",
                                rows = 2,
                            )
                        }
                    } else {
                        RowDivider(leading = 14.dp)
                        McpFieldRow("地址") {
                            SettingField(
                                value = url,
                                onChange = { url = it },
                                placeholder = "https://host/mcp",
                            )
                        }
                        RowDivider(leading = 14.dp)
                        McpFieldRow("请求头", note = "一行一个 名称: 值") {
                            McpLinesField(
                                value = headerText,
                                onChange = { headerText = it },
                                placeholder = "Authorization: Bearer …",
                                rows = 2,
                            )
                        }
                    }
                }

                // ---- 启用与测试 ----
                SettingsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "启用",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "关掉之后这一台的工具不声明给模型",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }

                notice?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }

                Box(modifier = Modifier.padding(horizontal = 24.dp)) {
                    WideButton(
                        label = if (probing) "连接中…" else "测试连接",
                        enabled = !probing,
                        onClick = {
                            val server = draft()
                            problem(server)?.let {
                                notice = it
                                return@WideButton
                            }
                            probing = true
                            notice = null
                            scope.launch {
                                val result = McpRepository.probe(context, server)
                                probing = false
                                result.fold(
                                    onSuccess = { probe ->
                                        tools = probe.tools
                                        notice = "已连上 ${probe.name.ifEmpty { server.id }} · " +
                                            "${probe.protocol} · ${probe.tools.size} 个工具 · ${probe.ms} ms"
                                    },
                                    onFailure = { failure ->
                                        notice = "没连上：${failure.message}"
                                    },
                                )
                            }
                        },
                    )
                }

                // ---- 工具（只读）----
                if (tools.isNotEmpty()) {
                    Text(
                        text = "工具（${tools.size}）· 关掉的不声明给模型",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                    )
                    SettingsCard {
                        tools.forEachIndexed { index, tool ->
                            val full = "mcp__${id.trim()}__${tool.name}"
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                                    Text(
                                        text = tool.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    if (tool.description.isNotBlank()) {
                                        Text(
                                            text = tool.description,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 3.dp),
                                        )
                                    }
                                }
                                Switch(
                                    checked = !off.contains(full),
                                    onCheckedChange = { on ->
                                        ToolingRepository.setToolOff(context, full, !on)
                                        off = if (on) off - full else off + full
                                    },
                                )
                            }
                            if (index != tools.lastIndex) RowDivider(leading = 14.dp)
                        }
                    }
                }

                Box(modifier = Modifier.padding(horizontal = 24.dp)) {
                    WideButton(
                        label = "保存",
                        enabled = true,
                        onClick = {
                            val server = draft()
                            problem(server)?.let {
                                notice = it
                                return@WideButton
                            }
                            // 标识改过名：先把旧那一条删掉，再按新标识存——
                            // 否则盘上会多出一台"同一台服务器"，工具名前缀也留着一个没人认的。
                            if (existing != null && existing.id != server.id) {
                                McpRepository.remove(context, existing.id)
                            }
                            McpRepository.upsert(context, server)
                            onBack()
                        },
                    )
                }

                if (existing != null) {
                    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                        Text(
                            text = "删除这台服务器",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { confirmDelete = true }
                                .padding(vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete && existing != null) {
        ConfirmDialog(
            title = "删除「${existing.name}」？",
            detail = "只删这台服务器的配置（含它上次连上的工具清单）。工具本身在对面，不受影响。",
            confirmLabel = "删除",
            onCancel = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                McpRepository.remove(context, existing.id)
                onBack()
            },
        )
    }
}

/** 一行"标题 + 控件"：标题占一列，控件占剩下的。 */
@Composable
private fun McpFieldRow(
    title: String,
    note: String? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 10.dp),
    ) {
        Text(
            text = if (note == null) title else "$title · $note",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        content()
    }
}

/** 多行输入框：参数、请求头、环境变量都是"一行一条"，用同一个。 */
@Composable
private fun McpLinesField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    rows: Int,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = (rows * 20).dp),
            )
            if (value.isBlank()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}