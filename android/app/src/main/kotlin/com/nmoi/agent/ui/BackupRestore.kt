package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 导入前的确认卡（D471）。
 *
 * 这一张要回答的是**"按下去会发生什么"**，不是"要不要导入"：
 *
 * - 会写回哪些项（按当前「备份与导入内容」的选择，不是按包里的清单）；
 * - 包里有多少文件、解出来多大；
 * - 包里**没有**但选择里开着的项——那几项导不回来，必须在按之前说；
 * - 数据库要重启才生效。这一条最要紧：不说的话，用户按完发现会话没变，
 *   会以为导入失败了，然后再按一次。
 */
@Composable
internal fun BackupRestoreConfirm(
    inspection: BackupImport.Inspection,
    selection: BackupContent.Selection,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val missing = inspection.missing(selection)
    val included = BackupContent.Kind.entries.filter { selection.has(it) && it in inspection.kinds }
    OverlayWindow(onDismiss = if (busy) null else onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "从这个备份恢复？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "会写回 ${included.size} 项 · ${inspection.fileCount} 个文件 · " +
                        "解出来 ${formatBytes(inspection.unpackedBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    text = included.joinToString("、") { it.label }.ifEmpty { "（一项都没选）" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (missing.isNotEmpty()) {
                    Text(
                        text = "包里没有：" + missing.joinToString("、") { it.label } + "（这几项不会变）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                if (inspection.kinds.contains(BackupContent.Kind.Chat) &&
                    selection.has(BackupContent.Kind.Chat)
                ) {
                    Text(
                        text = "聊天记录要下次启动才换过来：库正开着，就地覆盖会让旁路文件描述另一份库。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Text(
                    text = "同名文件覆盖，别的不删。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (busy) "正在写回…" else "取消",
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
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = "恢复",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (busy) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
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

/**
 * 导入结果的收尾话术（D471）。
 *
 * 三件事分开说，因为它们各自会被当成别的东西：
 * 写回了几个文件、跳过了几个（包里认不出或没勾）、数据库是不是要重启。
 * 合成一句"导入完成"的话，用户看到会话没变就会再导一次。
 */
internal fun restoreNotice(report: BackupImport.Report): String {
    val parts = mutableListOf<String>()
    parts.add("写回 ${report.files} 个文件 · ${formatBytes(report.bytes)}")
    if (report.skipped > 0) parts.add("跳过 ${report.skipped} 个（没勾或者包里认不出）")
    if (report.databasePending) parts.add("聊天记录下次启动生效")
    if (report.unknown.isNotEmpty()) {
        parts.add("包里认不出的路径：" + report.unknown.take(3).joinToString("、") +
            if (report.unknown.size > 3) "…" else "")
    }
    return "已恢复：" + parts.joinToString("；")
}