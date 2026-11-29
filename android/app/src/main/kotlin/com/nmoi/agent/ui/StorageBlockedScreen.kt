package com.nmoi.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 库没通过校验时那一屏（D452）。用户 2026-11-29：
 *
 * > 「库不通过校验应该弹错误界面这个应该做，然后再加个"继续"（就是不修复直接开始加载正常界面）」
 * > 「这玩意的检测和弹出应该尽量最早加载，避免再错误引发崩溃后才加载」
 *
 * # 它只管两件事
 *
 * 1. **把话说清楚**：哪一处坏了、坏在哪张表哪一行、放过去会怎样。
 * 2. **给两条路**：修（隔离坏数据）+ 继续（一个字节都不动）。
 *
 * 走的是 [OverlayWindow] 且 `onDismiss = null`——这一屏不能被点外面关掉：
 * 关掉之后底层每个仓库都会各自失败一次，那比停在这里更让人糊涂。
 *
 * # 为什么"继续"是实心那颗
 *
 * 这一屏不是"要不要删数据"的确认卡，是"要不要拦下整个应用"的判断。
 * 大多数时候用户会想先进去看看——所以默认动作是继续，修是第二颗。
 */
@Composable
internal fun StorageBlockedScreen(databasePath: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var repairing by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }

    val issues = StorageGate.issues
    val blocks = remember(issues) {
        issues.groupBy { it.block }.map { (key, rows) ->
            IssueBlock(
                key = key,
                label = blockLabelOf(key),
                issues = rows.size,
                repairable = rows.any { it.repair.isNotBlank() && it.repair != "none" },
            )
        }
    }
    val report = remember(blocks, issues) { renderReport(blocks, issues) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(report.toByteArray())
                    } ?: error("打不开这个位置")
                }
            }
            notice = ok.fold(
                onSuccess = { "已导出" },
                onFailure = { "导出失败：${it.message}" },
            )
        }
    }

    OverlayWindow(onDismiss = null, contentAlignment = Alignment.Center) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Spacer(Modifier.height(28.dp))
                Text(
                    text = "库没通过校验",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${issues.size} 处结构级问题。这一层坏的是「谁属于谁」——放过去之后，" +
                        "读写可能给出错乱的结果（消息挂错会话、单元对不上）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 14.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (issue in issues) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .background(
                                                MaterialTheme.colorScheme.error,
                                                RoundedCornerShape(999.dp),
                                            ),
                                    )
                                    Text(
                                        text = "${blockLabelOf(issue.block)} · ${issue.code}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(start = 8.dp).weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = issue.severity,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                Text(
                                    text = issue.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                                Text(
                                    text = "位置：${issue.table} / ${issue.rowKey}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                    notice?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "复制",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clickable {
                                copyReport(context, report)
                                notice = "已复制整份报告"
                            }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                    Text(
                        text = "导出",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clickable { exportLauncher.launch("库校验报告.txt") }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    ChipButton(
                        label = if (repairing) "修复中…" else "修复后继续",
                        primary = false,
                        enabled = !repairing,
                    ) { confirming = true }
                    Spacer(Modifier.width(8.dp))
                    ChipButton(label = "继续", primary = true) {
                        StorageGate.accept()
                    }
                }
                Text(
                    text = "「继续」不动任何数据：坏的那几条约照样读得出来，但顺序或归属可能是错的。" +
                        "「修复」把坏数据挪进隔离区（设置项回到默认、坏单元被隔离），能撤销。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 18.dp),
                )
            }
        }
    }

    if (confirming) {
        ConfirmDialog(
            title = "修复这几块？",
            detail = blocks.filter { it.issues > 0 }
                .joinToString("、") { "${it.label}（${it.issues} 处）" } +
                "。坏数据会被挪进隔离区，设置项回到默认值；能撤销。",
            confirmLabel = "修复",
            onCancel = { confirming = false },
            onConfirm = {
                confirming = false
                repairing = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { repairBlocks(databasePath, blocks) }
                    repairing = false
                    result.fold(
                        onSuccess = { fixed ->
                            notice = "已修复 $fixed 块"
                            StorageGate.recheck()
                            StorageGate.ensure(databasePath)
                            StorageGate.settle()
                            notice = if (StorageGate.phase == StorageGate.Phase.Ready) {
                                "修好了，继续"
                            } else {
                                "还有 ${StorageGate.issues.size} 处没修掉"
                            }
                        },
                        onFailure = { notice = "修复失败：${it.message}" },
                    )
                }
            },
        )
    }
}

/**
 * 按块修一遍。返回修了几块。
 *
 * 必须先 forced 开库：这时库处在 blocked，正常那条路不给句柄。
 * 每块各调一次 `repair_block`——与库体检页是同一个入口，不另造一条修法。
 */
private suspend fun repairBlocks(databasePath: String, blocks: List<IssueBlock>): Result<Int> {
    if (!NativeBridge.loaded) {
        return Result.failure(NmoiFfiException("not_loaded", "原生层没加载"))
    }
    val opened = runCatching {
        org.json.JSONObject(NativeBridge.openStorageForcedJson(databasePath))
    }.getOrElse { return Result.failure(NmoiFfiException("native_call", "打开库时报错：${it.message}")) }
    if (!opened.ok()) {
        return Result.failure(NmoiFfiException(opened.errorKind(), "打开库失败：${opened.errorText()}"))
    }
    val handle = opened.optLong("handle", 0L)
    if (handle == 0L) return Result.failure(NmoiFfiException("no_handle", "原生层没给句柄"))
    var fixed = 0
    try {
        for (block in blocks) {
            if (block.issues <= 0) continue
            NmoiFfi.repairBlock(handle, block.key).onSuccess { fixed += 1 }
        }
    } finally {
        runCatching { NativeBridge.closeStorageJson(handle) }
    }
    return Result.success(fixed)
}

/** 块的显示名。与库体检页一致（那边由原生给，这边只有 key）。 */
private fun blockLabelOf(key: String): String = when (key) {
    "settings" -> "设置项"
    "sessions" -> "会话结构"
    "dividers" -> "上下文分界线"
    "archive" -> "压缩存档"
    "attachments" -> "附件"
    else -> key
}

private fun copyReport(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText("库校验报告", text))
}
