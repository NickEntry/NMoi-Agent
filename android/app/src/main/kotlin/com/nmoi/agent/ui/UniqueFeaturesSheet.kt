package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 「独特功能」（D576）：只对**这一条会话**生效的那几项设置。
 *
 * # 顶上那句声明不是装饰
 *
 * 这一页改的东西与设置页里的同名项是**两层**：设置页改的是全局默认，
 * 这里改的是"就这一条不同"。用户点进来时最容易犯的错是把这里当成设置页——
 * 改完发现别的会话也变了（或者反过来，以为改了全局、其实只改了这一条）。
 * 所以最上面必须写清楚：**这里的改动跟随会话生效**。
 *
 * # 现在有哪两项
 *
 * 1. **上下文管理档位**（D576）：模式一–四，模型对上下文的编辑权。
 * 2. **工具描述**（D577）：三态（禁用 / 仅自己可见 / 启用），一键补描述。
 */
@Composable
internal fun UniqueFeaturesSheet(
    /** 全局默认档位（设置页那一份）。这里只用来显示"跟随"时是哪一档。 */
    globalMode: String,
    /** 会话自己的档位；`null` = 跟随全局。 */
    ownMode: String?,
    onMode: (String?) -> Unit,
    /** 工具描述三态；`null` = 跟随全局。 */
    ownNote: String?,
    /** 全局那一档（显示"跟随（…）"用）。 */
    globalNote: String,
    onNote: (String?) -> Unit,
    /** 一键补描述：只补没有 note 的块，从新到旧，到上下文断点为止。 */
    onFillNotes: () -> Unit,
    /** 正在补描述时写一句进度（null = 没在跑）。 */
    filling: String?,
    onDismiss: () -> Unit,
) {
    SheetFrame(title = "独特功能", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 16.dp)) {
            // 顶上那句声明：这一页改的每一项都是**这一条会话**的。
            Text(
                text = "这一页的改动跟随会话生效，只影响当前这一条会话；" +
                    "全局默认在「设置 → 应用设置」里改。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )

            // ---- 上下文管理档位 ----
            SectionLabel("上下文管理档位")
            Text(
                text = "模式一 什么都不做 · 模式二 规则路由 · 模式三 模型打标 · 模式四 灰烬模式",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingChip(label = "跟随（${modeShort(globalMode)}）", selected = ownMode == null) {
                    onMode(null)
                }
                for (mode in AppSettings.CONTEXT_MODES) {
                    SettingChip(label = modeShort(mode), selected = ownMode == mode) {
                        onMode(mode)
                    }
                }
            }

            RowDivider(leading = 20.dp)

            // ---- 工具描述 ----
            SectionLabel("工具描述")
            Text(
                text = "给工具块写一句话说明它做了什么。禁用时不发给模型、也不再生成；" +
                    "仅自己可见只在界面上显示，不发给模型。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingChip(
                    label = "跟随（${NoteState.of(globalNote).label}）",
                    selected = ownNote == null,
                ) { onNote(null) }
                for (state in NoteState.entries) {
                    SettingChip(label = state.label, selected = ownNote == state.wire) {
                        onNote(state.wire)
                    }
                }
            }

            // 一键补描述：只补没有 note 的块，从新到旧，到上下文断点为止。
            //
            // **禁用态不生成**（用户 2026-12-15：「禁用的时候不会生成 note」）：
            // 按钮灰着、点了不动。灰着而不是藏起来，是因为用户要能看出
            // "有这个功能、现在被那一档关掉了"。
            val effective = effectiveNoteState(ownNote, globalNote)
            val canFill = generatesNote(effective) && filling == null
            Text(
                text = when {
                    filling != null -> filling
                    !generatesNote(effective) -> "补描述（当前是禁用，不会生成）"
                    else -> "补描述（只补还没有描述的块）"
                },
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    !generatesNote(effective) -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    filling != null -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.primary
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = canFill, onClick = onFillNotes)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            )
            Spacer(Modifier.height(4.dp))
        }
    }
}

internal fun modeLabel(mode: String): String = when (mode) {
    "rule" -> "模式二 规则路由"
    "mark" -> "模式三 模型打标"
    "ash" -> "模式四 灰烬模式"
    else -> "模式一 全量保留"
}

internal fun modeShort(mode: String): String = when (mode) {
    "rule" -> "二"
    "mark" -> "三"
    "ash" -> "四"
    else -> "一"
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
    )
}
