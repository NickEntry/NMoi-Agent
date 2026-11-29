package com.nmoi.agent.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 库错误页（D451）。用户 2026-11-26：
 *
 * > 「库不通过校验应该给我弹一个错误界面，然后给出具体报错，可以查看，
 * > 查看界面可以点复制、导出。然后还能选择清理出错的区域」
 *
 * > 「这种简单修复，或者清除该区域数据以强制修复，这两种按钮都要有确认窗口，
 * > 点确认才能继续，然后设置项简单修复的确认窗口会提醒有哪些值会被重置，
 * > 已经默认值是什么（用一个内嵌长页来显示，避免内容太长把窗口撑出屏幕）」
 *
 * # 结构
 *
 * 一页一块（[Block] 那五种），每块一行：
 *
 * ```text
 * 设置项            3 处        [ 修复 ]
 * 会话结构          干净
 * 上下文分界线      1 处        [ 修复 ]
 * ```
 *
 * 点一行展开那块的逐条问题；点「修复」先弹确认卡（卡里内嵌可滚长页）。
 *
 * # 两个动作的区别
 *
 * - **修复**（`repair`）：按每条问题自己的 `Repair` 动作做——设置项是"删掉那一份
 *   回到默认"，会话结构是"隔离坏行/坏单元"，分界线是"删掉越界那条"。
 *   原值进隔离区，能撤销。
 * - **清空这一块**（`clear`）：把这一块的数据整块清掉。只有用户明确说
 *   "我不要这些了"时才用——那是不可撤销的。
 */
@Composable
internal fun StorageIssuesScreen(
    databasePath: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var blocks by remember { mutableStateOf<List<IssueBlock>>(emptyList()) }
    var issues by remember { mutableStateOf<List<IssueRow>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeIsError by remember { mutableStateOf(false) }
    /** 展开的那一块（`null` = 都收起）。 */
    var expanded by remember { mutableStateOf<String?>(null) }
    /** 正在等确认的那一块 + 哪种动作。 */
    var confirming by remember { mutableStateOf<Confirm?>(null) }
    var reload by remember { mutableStateOf(0) }

    suspend fun scan() {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                withStorageHandle(databasePath) { handle ->
                    NmoiFfi.storageIssues(handle)
                }.getOrThrow()
            }
        }
        loading = false
        result.fold(
            onSuccess = { envelope ->
                blocks = parseBlocks(envelope.optJSONArray("blocks"))
                issues = parseIssues(envelope.optJSONArray("issues"))
                notice = null
            },
            onFailure = {
                notice = "体检跑不起来：${it.message}"
                noticeIsError = true
            },
        )
        PageReady.notifyReadyAfterFrame()
    }

    LaunchedEffect(reload) { scan() }

    // 导出：把整份报告写成一份文本，用户自己留着或者发给别人。
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = renderReport(blocks, issues)
            val done = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    } ?: error("打不开目标文件")
                }
            }
            notice = done.fold(
                onSuccess = { "已导出报告" },
                onFailure = { "导出失败：${it.message}" },
            )
            noticeIsError = done.isFailure
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = "库体检",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = when {
                            loading -> "检查中…"
                            issues.isEmpty() -> "没有发现问题"
                            else -> "${issues.size} 处问题 · ${blocks.count { it.issues > 0 }} 块"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "复制",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(enabled = issues.isNotEmpty()) {
                            val manager = context.getSystemService(
                                android.content.ClipboardManager::class.java,
                            )
                            manager?.setPrimaryClip(
                                android.content.ClipData.newPlainText(
                                    "库体检报告",
                                    renderReport(blocks, issues),
                                ),
                            )
                            notice = "已复制整份报告"
                            noticeIsError = false
                        }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
                Text(
                    text = "导出",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(enabled = issues.isNotEmpty()) {
                            exportLauncher.launch("nmoi-storage-report.txt")
                        }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }

            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (noticeIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (block in blocks) {
                    BlockCard(
                        block = block,
                        issues = issues.filter { it.block == block.key },
                        expanded = expanded == block.key,
                        onToggle = { expanded = if (expanded == block.key) null else block.key },
                        onRepair = { confirming = Confirm(block, Action.Repair) },
                        onClear = { confirming = Confirm(block, Action.Clear) },
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    val pending = confirming
    if (pending != null) {
        RepairConfirm(
            block = pending.block,
            action = pending.action,
            issues = issues.filter { it.block == pending.block.key },
            onDismiss = { confirming = null },
            onConfirm = {
                confirming = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            withStorageHandle(databasePath) { handle ->
                                NmoiFfi.repairBlock(handle, pending.block.key)
                            }.getOrThrow()
                        }
                    }
                    result.fold(
                        onSuccess = { envelope ->
                            notice = "「${pending.block.label}」修好了 ${envelope.optInt("recovered", 0)} 处"
                            noticeIsError = false
                        },
                        onFailure = {
                            notice = "修复失败：${it.message}"
                            noticeIsError = true
                        },
                    )
                    reload += 1
                }
            },
        )
    }
}

/** 一块（设置项 / 会话结构 / …）。 */
internal data class IssueBlock(
    val key: String,
    val label: String,
    val issues: Int,
    val repairable: Boolean,
)

/** 一条问题。 */
internal data class IssueRow(
    val id: String,
    val block: String,
    val code: String,
    val severity: String,
    val table: String,
    val rowKey: String,
    val detail: String,
    val repair: String,
)

/** 等确认的那个动作。 */
internal data class Confirm(val block: IssueBlock, val action: Action)

internal enum class Action { Repair, Clear }

private fun parseBlocks(array: JSONArray?): List<IssueBlock> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val key = row.optString("key")
            if (key.isEmpty()) continue
            add(
                IssueBlock(
                    key = key,
                    label = row.optString("label").ifBlank { key },
                    issues = row.optInt("issues", 0),
                    repairable = row.optBoolean("repairable", false),
                ),
            )
        }
    }
}

/**
 * 读一份问题清单。
 *
 * **不是 private**：`StorageGate`（开库闸）也要用它把 blocked 信封里的报告
 * 收成界面能画的那一份。两处各写一份解析的话，字段名改了一处另一处会静默少读。
 */
internal fun parseIssues(array: JSONArray?): List<IssueRow> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            add(
                IssueRow(
                    id = row.optString("id"),
                    block = row.optString("block"),
                    code = row.optString("code"),
                    severity = row.optString("severity", "warning"),
                    table = row.optString("table"),
                    rowKey = row.optString("row_key"),
                    detail = row.optString("detail"),
                    repair = row.optString("repair"),
                ),
            )
        }
    }
}

/**
 * 整份报告写成文本。复制与导出用的是**同一份**——两处各拼一遍，
 * 迟早一处漏了某个字段，而用户拿着两份不一样的报告来问。
 */
internal fun renderReport(blocks: List<IssueBlock>, issues: List<IssueRow>): String = buildString {
    appendLine("NMoi 库体检报告")
    appendLine("共 ${issues.size} 处问题")
    appendLine()
    for (block in blocks) {
        val rows = issues.filter { it.block == block.key }
        appendLine("== ${block.label}（${block.key}）· ${rows.size} 处")
        if (rows.isEmpty()) {
            appendLine("  干净")
        }
        for (row in rows) {
            appendLine("  - [${row.severity}] ${row.code}")
            appendLine("    ${row.detail}")
            appendLine("    位置：${row.table} / ${row.rowKey}")
            appendLine("    修复动作：${row.repair}")
        }
        appendLine()
    }
}

/** 一块那一行：标题 + 计数 + 两个动作；展开是逐条。 */
@Composable
private fun BlockCard(
    block: IssueBlock,
    issues: List<IssueRow>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRepair: () -> Unit,
    onClear: () -> Unit,
) {
    val clean = block.issues == 0
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !clean, onClick = onToggle)
                    .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = block.label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (clean) "干净" else "${block.issues} 处问题",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (clean) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
                if (!clean && block.repairable) {
                    Text(
                        text = "修复",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable(onClick = onRepair)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .clickable(onClick = onClear)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            if (expanded && issues.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                ) {
                    for (row in issues) {
                        Text(
                            text = row.detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(vertical = 3.dp),
                        )
                        Text(
                            text = "${row.table} / ${row.rowKey} · ${row.repair}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 确认卡（D451）。**两种动作各一套话**，因为后果不一样：
 *
 * - 修复：说清"哪几条会被重置、重置成什么"；
 * - 清空：说清"整块没了，收不回来"。
 *
 * 内容用**内嵌长页**（`heightIn(max=360).verticalScroll`）——
 * 十几条问题铺在对话框里会把窗口撑出屏幕。
 */
@Composable
private fun RepairConfirm(
    block: IssueBlock,
    action: Action,
    issues: List<IssueRow>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = when (action) {
        Action.Repair -> "修复「${block.label}」？"
        Action.Clear -> "清空「${block.label}」？"
    }
    val detail = when (action) {
        Action.Repair -> buildString {
            append("这 ${issues.size} 处会被**按各自的动作处理**：")
            append("坏的那一份回到默认值、坏的行进隔离区（能撤销）。")
            append("同一块里**没出问题**的东西一个都不动。")
        }
        Action.Clear -> "这一块的数据会被整块清掉，**收不回来**。" +
            "只在「这些我确实不要了」的时候用——能修就别清。"
    }
    val danger = action == Action.Clear
    ConfirmDialog(
        title = title,
        detail = detail,
        confirmLabel = if (danger) "清空" else "修复",
        onCancel = onDismiss,
        onConfirm = onConfirm,
        // 内嵌长页：列出具体哪几条、各自的默认值/去向。
        // 不列出来的话，用户点"确认"时其实不知道自己同意了些什么。
        extra = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                for (row in issues) {
                    Text(
                        text = "· ${row.detail}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                    Text(
                        text = resetHint(row, action),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 10.dp, bottom = 6.dp),
                    )
                }
            }
        },
    )
}

/**
 * 这一条会被怎么处理。**说清默认值是什么**（用户点名要的）。
 *
 * 设置项那一条尤其要说：`provider/p1` 被重置 = 那个供应商的**端点与模型名回到空**，
 * 密钥不在这份文档里（它在 `vault/`），所以密钥不会丢——这一点必须写出来，
 * 否则用户会以为"修一下把密钥也清了"。
 */
private fun resetHint(row: IssueRow, action: Action): String = when {
    action == Action.Clear -> "整块清掉，不保留原值。"
    row.code == "broken_setting" -> buildString {
        append("重置为默认：这一份设置回到初始状态（")
        append(
            when {
                row.rowKey.startsWith("provider/") -> "端点与模型名清空；密钥不在这一份里，不会丢"
                row.rowKey.startsWith("assistant/") -> "回到「默认助手」那一份初始值"
                row.rowKey.startsWith("roles/") -> "这个角色的采样与提示词回到默认"
                row.rowKey.startsWith("conversation/") -> "这条会话的单独设置取消，跟随助手"
                row.rowKey.startsWith("preset/") -> "这条预设词条回到包内原文"
                row.rowKey.startsWith("model_overrides/") -> "这个模型的参数覆盖取消"
                else -> "回到默认"
            },
        )
        append("）。原值进隔离区，能撤销。")
    }
    row.repair == "quarantine_row" -> "这一行进隔离区（原值留着，能撤销）。"
    row.repair == "quarantine_unit" -> "这一整个单元进隔离区（能撤销）。"
    row.repair == "rewrite_clock" -> "重排逻辑时钟，原值进隔离区。"
    row.repair == "clamp_timestamp" -> "时间戳夹到合理区间，原值进隔离区。"
    else -> "没有自动动作，需要人工处理。"
}

/** 让 `Box` / `Alignment` 的导入有实际用处（这一页的加载态用它居中）。 */
@Composable
private fun LoadingBox(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
