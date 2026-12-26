package com.nmoi.agent.ui

import androidx.compose.foundation.background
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
    mode: BackupImport.Mode,
    busy: Boolean,
    onMode: (BackupImport.Mode) -> Unit,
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
                // 加密包要说出来：用户刚才输过密码，这一句让"我在恢复哪一份"对得上。
                if (inspection.encrypted) {
                    Text(
                        text = "已用你刚输的密码解开",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                // 方式选择（D474）：两段式，一个动作只有一颗能按。
                //
                // 为什么不用 switch：这两个是"二选一的方式"，不是"开或关"。
                // 用开关的话，"关"是什么意思没人说得清——是合并还是什么都不做？
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (item in BackupImport.Mode.entries) {
                        val picked = item == mode
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (picked) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier
                                .background(
                                    color = if (picked) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHighest
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                )
                                .clickable(enabled = !busy) { onMode(item) }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
                Text(
                    text = mode.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (mode == BackupImport.Mode.Overwrite) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = 6.dp),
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
                // 合并的语义（D479）三条，按下去之前就要说清——它们是"结果会长什么样"，
                // 不是实现细节。尤其是"id 相同的会话会被跳过"：不说的话用户导完发现
                // 少了几个会话，会以为导入坏了。
                Text(
                    text = if (mode == BackupImport.Mode.Merge) {
                        "合并：会话 id 相同的那几个会跳过（不覆盖已有的）；" +
                            "设置与模型配置不动。"
                    } else {
                        "完全覆盖：这几项先清空再写。聊天记录仍是下次启动才换。"
                    },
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
                        // 按钮文案跟着方式变：按下去会删东西的时候，
                        // 写"恢复"会让人以为它只是把东西放回来。
                        text = if (mode == BackupImport.Mode.Overwrite) "清空并覆盖" else "恢复",
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            busy -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            mode == BackupImport.Mode.Overwrite -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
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

/** 恢复方式在界面上的名字与一句说明（D474）。 */
internal val BackupImport.Mode.label: String
    get() = when (this) {
        BackupImport.Mode.Merge -> "合并"
        BackupImport.Mode.Overwrite -> "完全覆盖"
    }

internal val BackupImport.Mode.note: String
    get() = when (this) {
        BackupImport.Mode.Merge ->
            "同名文件覆盖，备份里没有的不动。"
        BackupImport.Mode.Overwrite ->
            "先把这几项清空，再把备份写上去。备份里没有的项不动；" +
                "聊天记录仍然是下次启动才换。"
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
    if (report.cleared > 0) parts.add("先清掉 ${report.cleared} 个旧文件")
    parts.add("写回 ${report.files} 个文件 · ${formatBytes(report.bytes)}")
    if (report.skipped > 0) parts.add("跳过 ${report.skipped} 个（没勾或者包里认不出）")
    // 合并结果（D479）：进来几个会话、跳过几个、多少条消息。三个数分开报——
    // "导入了 1200 条消息" 与 "1200 条里 200 条因为会话重名没进来" 是两件事。
    report.merged?.let { merged ->
        parts.add("库：新增 ${merged.conversations} 个会话 / ${merged.messages} 条消息")
        if (merged.skippedConversations > 0) {
            parts.add("${merged.skippedConversations} 个会话因为 id 已存在被跳过")
        }
    }
    if (report.drafts > 0) parts.add("草稿 ${report.drafts} 条")
    if (report.databasePending) parts.add("聊天记录下次启动生效")
    if (report.unknown.isNotEmpty()) {
        parts.add("包里认不出的路径：" + report.unknown.take(3).joinToString("、") +
            if (report.unknown.size > 3) "…" else "")
    }
    return "已恢复：" + parts.joinToString("；")
}