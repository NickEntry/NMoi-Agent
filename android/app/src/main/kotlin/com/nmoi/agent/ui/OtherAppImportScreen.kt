package com.nmoi.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 从其他应用导入（D481）。
 *
 * # 为什么做成列表而不是一颗按钮
 *
 * 以后同一页还要加 Chatbox / RikkaHub。一颗按钮的话，加第二家就得改这一页的结构；
 * 列表只是多一行。
 *
 * # 一次导入的完整链路
 *
 * ```text
 * 选 zip → 只解出里面的 kelivo.db → 读计划（供应商/助手/世界书/会话）
 *        → 给用户看「会带过来什么、会丢什么」→ 确认之后才写
 * ```
 *
 * 中间那一步不能省：这份备份里可能有群聊、有它 fork 才有的东西，而那些我们这边
 * 没有对应概念。**在按之前说清**，比按完之后报一句"导完了"诚实。
 *
 * # 写什么、不写什么（用户 2026-11-30 定的）
 *
 * 供应商与助手只取**类型 / 端点 / key / 模型**；思考强度、温度、上下文条数这类
 * 详细参数一律不带——「kelivo 本身这块的数据不够可靠」。模型的模态与能力不抄它的，
 * 写进去之后由我们自己的快照补。世界书整册搬。会话搬标题 + 消息 + 角色。
 *
 * # 法律约束
 *
 * Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。所以只按**文件格式**读
 * （它的表名、JSON 键），用我们自己的代码写。不复制它的代码。
 */
@Composable
internal fun OtherAppImportScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    /** 读完了、等用户确认的那一份。 */
    var pending by remember { mutableStateOf<KelivoImport.Prepared?>(null) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "正在读这份备份…"
            val result = withContext(Dispatchers.IO) {
                runCatching { KelivoImport.prepare(context, uri) }
            }
            busy = null
            result.fold(
                onSuccess = { prepared ->
                    if (prepared.plan.blockers.isNotEmpty()) {
                        notice = "这份备份导不了：" + prepared.plan.blockers.joinToString("；")
                        KelivoImport.cleanup(prepared)
                    } else {
                        pending = prepared
                    }
                },
                onFailure = { notice = "读不了这份备份：${it.message}" },
            )
        }
    }

    pending?.let { prepared ->
        KelivoConfirm(
            plan = prepared.plan,
            busy = busy != null,
            onCancel = {
                KelivoImport.cleanup(prepared)
                pending = null
            },
            onConfirm = {
                scope.launch {
                    busy = "正在写入…"
                    val result = withContext(Dispatchers.IO) {
                        runCatching { KelivoImport.commit(context, prepared) }
                    }
                    busy = null
                    pending = null
                    notice = result.fold(
                        onSuccess = { KelivoImport.describe(it) },
                        onFailure = { "导入失败：${it.message}" },
                    )
                    StorageGate.settle()
                }
            },
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "从其他应用导入",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }
            busy?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(enabled = busy == null) {
                                picker.launch(
                                    arrayOf(
                                        "application/zip",
                                        "application/octet-stream",
                                        "*/*",
                                    ),
                                )
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "从 Kelivo 导入",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "选它导出的 .zip。先读一遍给你看会带过来什么、" +
                                    "会丢什么，确认之后才写。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Icon(
                            imageVector = ActionIcons.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text(
                    text = "带过来：供应商（类型 / 端点 / 密钥 / 模型）、助手（名字 / 系统提示词 / " +
                        "绑的模型）、世界书（整册）、会话（标题 / 消息 / 角色）。\n" +
                        "不带：思考强度、温度、上下文条数这些详细参数；模型的能力与模态" +
                        "按我们自己的数据补。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                Text(
                    text = "只按文件格式读，不复制对方应用的代码——它是 AGPL，我们是 GPL，" +
                        "两边的许可不兼容。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

/** 读完计划之后给用户看的那一张（D481）。 */
@Composable
private fun KelivoConfirm(
    plan: KelivoImport.Plan,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayWindow(onDismiss = if (busy) null else onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                Text(
                    text = "从这份 Kelivo 备份导入？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                // 四类分开报：一个总数会让人以为"少的那一块"是漏了。
                Text(
                    text = "${plan.providers.size} 个供应商 · ${plan.assistants.size} 个助手 · " +
                        "${plan.books.size} 册世界书 · ${plan.conversations.size} 个会话" +
                        "（${plan.messageCount} 条消息）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp),
                )

                Text(
                    text = "供应商与助手只带类型 / 端点 / 密钥 / 模型；思考强度、温度、" +
                        "上下文条数这类详细参数不带。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )

                if (plan.providers.isNotEmpty()) {
                    Text(
                        text = "供应商：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    for (provider in plan.providers.take(10)) {
                        Text(
                            text = "· ${provider.name.ifBlank { provider.sourceId }}" +
                                "（${provider.models.size} 个模型，" +
                                if (provider.apiKey.isBlank()) "没有密钥）" else "带密钥）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (plan.providers.size > 10) {
                        Text(
                            text = "… 还有 ${plan.providers.size - 10} 个",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (plan.skipped.isNotEmpty()) {
                    Text(
                        text = "不会带过来的东西：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    for (line in plan.skipped.take(8)) {
                        Text(
                            text = "· $line",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (plan.skipped.size > 8) {
                        Text(
                            text = "… 还有 ${plan.skipped.size - 8} 项",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (busy) "正在写入…" else "取消",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (busy) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .clickable(enabled = !busy, onClick = onCancel)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.padding(horizontal = 4.dp))
                    Text(
                        text = "导入",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (busy) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier
                            .clickable(enabled = !busy, onClick = onConfirm)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}
