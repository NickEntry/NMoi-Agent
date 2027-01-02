package com.nmoi.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.sp

/**
 * 工具与工作区（D159）。
 *
 * 这一页只放**真的会生效**的开关：
 *
 * - 工作区：`filesDir/workspace`。绑上之后六件文件工具（读/写/改/列/找/搜）才可用，
 *   `System-Shell` 也有起点。路径照用户要求落在 `/data/user/<uid>/…`，不走 `/sdcard`。
 * - `System-Shell`：默认**关**。打开要过一次确认——它跑在 App 自己的身份下，
 *   能碰的就是这个 App 能碰的文件。
 * - 隔离环境：**装在你自己的私有目录里**（proot + Ubuntu rootfs，D165）。这一行是入口，
 *   点进去装/看/删/自检；没装时它写清"未安装"和体积，不写成灰字糊过去。
 * - `WorkSpace-EnvirShell`（D172）：**真的开关**，默认关。环境没装时它是灰的——
 *   拨了也不会生效的那种开关比没有更糟；装了之后拨开要过一次确认（容器里的命令能改容器的一切，
 *   而工作区是共享的）。
 */
@Composable
internal fun ToolsScreen(
    onBack: () -> Unit,
    onOpenEnvir: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenVoice: () -> Unit,
    onOpenMcp: () -> Unit = {},
    /** 定时任务（D545）：这一页只放一个入口，配置在那一页里。 */
    onOpenSchedule: () -> Unit = {},
    /** 代码托管（D549）：GitHub / Codeberg 的令牌与网关。 */
    onOpenForge: () -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var nativeShell by remember { mutableStateOf(ToolingRepository.nativeShell(context)) }
    var confirmShell by remember { mutableStateOf(false) }
    val singEngine = remember { ToolingRepository.svsEngine(context) }
    var sing by remember { mutableStateOf(ToolingRepository.sing(context)) }
    val root = remember { ToolingRepository.workspaceRoot(context).absolutePath }
    // 工作区有几个、默认那个在哪儿：这一行要能回答"文件工具的根到底在哪"，不能为了知道点进去。
    // 只出名字与数量，不数文件（S4 剩处 / D650）：`list` 会走一遍目录树，五万文件时卡组合。
    val workspaces = remember { WorkspaceRepository.listRefs(context) }
    // 从安装页回来时这个 composable 会重新组合，所以每次读到的都是当下的状态。
    val envir = remember { EnvirRepository.installed(context) }
    // 容器里的命令（D172）：开关是"用户允不允许"，能不能跑由 `envir` 说话。
    var envirShell by remember { mutableStateOf(ToolingRepository.envirShell(context)) }
    var confirmEnvirShell by remember { mutableStateOf(false) }
    // 跨会话只读（D295）：默认关；关着时 `Session-Files` 不声明。
    var crossSession by remember { mutableStateOf(ToolingRepository.crossSession(context)) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "工具与工作区",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SectionLabel("工作区")
                GroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenWorkspace)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "工作区（${workspaces.size} 个）",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "默认：$root",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                SectionLabel("命令")
                GroupCard {
                    ToolSwitchRow(
                        title = "System-Shell",
                        subtitle = "平台原生命令。跑在这个 App 的身份下——它能碰的文件，命令都能碰。" +
                            "默认关；模型在没有你允许时也不该调用它。",
                        checked = nativeShell,
                        onChecked = { next ->
                            if (next) {
                                confirmShell = true
                            } else {
                                ToolingRepository.setNativeShell(context, false)
                                nativeShell = false
                            }
                        },
                    )
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(start = 14.dp),
                    )
                    ToolSwitchRow(
                        title = "WorkSpace-EnvirShell",
                        subtitle = if (envir == null) {
                            "隔离环境里的命令。**先把下面那个环境装上**——没有 rootfs 就没有东西可跑，" +
                                "所以这一行现在是灰的。"
                        } else if (envir.health == EnvirRepository.Health.NeedsRepair) {
                            "容器现在起不来（${envir.selfCheck?.reason ?: "自检没过"}）：" +
                                "去下面那一页点「覆盖安装」，修好之前这一行不发工具给模型。"
                        } else {
                            "在容器里的 Ubuntu 里跑命令，起点是工作区（容器里是 /workspace；" +
                                "这个会话自己的东西在 /chat）。" +
                                "容器里动什么都不影响这台手机；共享的只有工作区与这个会话的 /chat。默认关。"
                        },
                        checked = envir != null && envirShell,
                        enabled = envir != null,
                        onChecked = { next ->
                            if (next) {
                                confirmEnvirShell = true
                            } else {
                                ToolingRepository.setEnvirShell(context, false)
                                envirShell = false
                            }
                        },
                    )

                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(start = 14.dp),
                    )
                    ToolSwitchRow(
                        title = "唱歌",
                        subtitle = if (singEngine == null) {
                            "还没装声库或引擎运行时没就绪——先去语音服务里装一个声库。"
                        } else {
                            "按音符唱：给它歌词语句和音高，它出一段人声。"
                        },
                        checked = sing && singEngine != null,
                        enabled = singEngine != null,
                        onChecked = { next ->
                            ToolingRepository.setSing(context, next)
                            sing = next
                        },
                    )
                }

                SectionLabel("语音")
                GroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenVoice)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "语音服务",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "歌唱声库：装一个、选一个、删一个",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                SectionLabel("隔离环境")
                GroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenEnvir)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "proot + Ubuntu rootfs",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (envir == null) {
                                    "未安装 · 33.4 MB 下载，装在 App 私有目录里"
                                } else {
                                    "${envir.label} · ${envir.files} 个文件 · " + when (envir.health) {
                                        EnvirRepository.Health.Ok -> "已装 · 自检通过"
                                        EnvirRepository.Health.NeedsRepair -> "已装 · 需要修复"
                                        EnvirRepository.Health.Unchecked -> "已装 · 没自检过"
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                SectionLabel("MCP 服务器")
                GroupCard {
                    val servers = remember { McpRepository.load(context) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenMcp)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "服务器（${servers.size} 台）",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = when {
                                    servers.isEmpty() -> "HTTP / SSE / STDIO 三种都行；还没添加"
                                    else -> {
                                        val up = servers.count { it.enabled }
                                        val tools = servers.filter { it.enabled }.sumOf { it.tools.size }
                                        "$up 台启用 · $tools 个工具（上次连上时的清单）"
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                SectionLabel("会话")
                GroupCard {
                    ToolSwitchRow(
                        title = "跨会话读取",
                        subtitle = "读**别的会话**的 /tmp 与 /chat。只读；会话 id 要你从侧边栏长按复制给它。" +
                            "默认关——关着的时候这个工具根本不发给模型。",
                        checked = crossSession,
                        onChecked = { next ->
                            ToolingRepository.setCrossSession(context, next)
                            crossSession = next
                        },
                    )
                }

                // 代码托管（D549）：令牌加密存、模型用它调 API、容器里的 git 走本机网关。
                // 放在「定时」上面：它是"往外连"的那一类，与"自己动"分开读更顺。
                SectionLabel("代码托管")
                GroupCard {
                    val forges = remember { ForgeRepository.all(context) }
                    val ready = forges.count { it.hasToken }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenForge)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "GitHub / Codeberg",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = when {
                                    ready == 0 -> "还没配令牌：配了之后模型能直接读仓库、开 issue"
                                    ready == forges.size -> "两家都配好了"
                                    else -> "${forges.filter { it.hasToken }.joinToString("、") { row -> row.label }} 已配"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                // 定时任务（D545）：与托管同属"这个应用会自己动"。
                // 放在这一页而不是应用设置：那一页管的是"怎么生成、怎么显示"。
                SectionLabel("定时")
                GroupCard {
                    val schedules = remember { ScheduleStore.load(context) }
                    val live = schedules.count { it.enabled }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenSchedule)
                            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (schedules.isEmpty()) {
                                    "定时任务"
                                } else {
                                    "定时任务（$live / ${schedules.size} 条开着）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = when {
                                    schedules.isEmpty() -> "到点让模型自己发一句话；还没配"
                                    live == 0 -> "都关着，不会自己发"
                                    else -> ScheduleAlarms.nextLabel(context)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

            }
        }
    }

    if (confirmEnvirShell) {
        ConfirmEnvirShellDialog(
            onCancel = { confirmEnvirShell = false },
            onConfirm = {
                confirmEnvirShell = false
                ToolingRepository.setEnvirShell(context, true)
                envirShell = true
                // 刚打开容器：代理要是开着，把垫片与配置补上（失败只记日志）。
                kotlinx.coroutines.MainScope().launch {
                    ProxyContainer.sync(context).onFailure {
                        NLog.w("Proxy", "容器接线没成功：${it.message}")
                    }
                }
            },
        )
    }

    if (confirmShell) {
        ConfirmShellDialog(
            onCancel = { confirmShell = false },
            onConfirm = {
                confirmShell = false
                ToolingRepository.setNativeShell(context, true)
                nativeShell = true
            },
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 4.dp),
    )
}

@Composable
private fun GroupCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
    ) {
        Column { content() }
    }
}

@Composable
private fun ToolSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                },
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Spacer(Modifier.size(8.dp))
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChecked)
    }
}

/** 打开原生命令前的确认。**红色实心**留给"收不回来的删除"，这里用主色就够。 */
@Composable
private fun ConfirmShellDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    // 遮罩交给窗口的 dim（D420），自己不画：两层叠起来状态栏与页面会差一档。
    OverlayWindow(onDismiss = onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "允许模型跑原生命令？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "命令跑在这个 App 的身份下：工作区以外、只要 App 有权限的地方它也能碰。" +
                        "删目录、改系统设置这类事收不回来。你随时可以在这一页关掉。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    DialogChip("取消", onClick = onCancel)
                    Spacer(Modifier.size(8.dp))
                    DialogChip("打开", primary = true, onClick = onConfirm)
                }
            }
        }
    }
}

/** 打开容器命令前的确认。跟 `System-Shell` 一样的形状，但危险面小一档：
 *  容器里动什么都不影响手机，共享的只有工作区。 */
@Composable
private fun ConfirmEnvirShellDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    OverlayWindow(onDismiss = onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "允许模型在容器里跑命令？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "容器是一个隔离的 rootfs：里面动的文件不影响手机，共享的只有这个工作区。" +
                        "第一次跑要装环境，可能要几分钟。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    DialogChip("取消", onClick = onCancel)
                    Spacer(Modifier.size(8.dp))
                    DialogChip("打开", primary = true, onClick = onConfirm)
                }
            }
        }
    }
}

@Composable
private fun DialogChip(label: String, primary: Boolean = false, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (primary) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (primary) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
    }
}
