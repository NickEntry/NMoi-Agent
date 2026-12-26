package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/**
 * 世界书导出：先选格式（D464）。
 *
 * # 三种格式的差别是真的，不是换后缀
 *
 * - **Kelivo**：`{"version":1,"type":"lorebook","data":{…}}`，位置与角色大写蛇形。
 * - **RikkaHub**：同一套字段，位置与角色小写。两边的文件可以互导。
 * - **SillyTavern**：`{"entries":{"0":{…}}}`，位置与角色是数字；**一个文件只有一册**。
 *
 * 第三种那条限制必须写在选项下面：用户勾了五册、只拿到一个文件，
 * 那种事他事后才发现。所以这一页的"文件预览"不是装饰，是判据。
 */
@Composable
internal fun LorebookExportSheet(
    /** 这次要导的册数（调用方已经排掉了内置册）。 */
    bookCount: Int,
    /** 要导的册名，用来预览文件名。 */
    bookNames: List<String>,
    onExport: (format: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var format by remember { mutableStateOf("kelivo") }

    SheetFrame(title = "导出为", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            FormatOption(
                title = "Kelivo",
                detail = "字段全在；位置写成 AFTER_SYSTEM_PROMPT",
                note = null,
                selected = format == "kelivo",
                onClick = { format = "kelivo" },
            )
            FormatOption(
                title = "RikkaHub",
                detail = "同一套字段，位置与角色写成小写；两边可以互导",
                note = null,
                selected = format == "rikkahub",
                onClick = { format = "rikkahub" },
            )
            FormatOption(
                title = "SillyTavern",
                detail = "位置与角色是数字（0–7 / 0–2）",
                note = if (bookCount > 1) {
                    "一个文件只有一册：这次会导出 $bookCount 个文件，文件名就是册名。"
                } else {
                    null
                },
                selected = format == "st",
                onClick = { format = "st" },
            )

            Spacer(Modifier.height(12.dp))
            // 文件预览：按下去之前就知道会得到几个文件、各叫什么。
            Text(
                text = "将生成",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, bottom = 4.dp),
            )
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    for (name in previewNames(format, bookCount, bookNames)) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(vertical = 1.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = when (format) {
                    "st" -> "ST 的顶层 `name` 与 `description` 都写进去了，册名不会丢。" +
                        "但一个文件装不下一册以上——那是它的文件形状决定的。"
                    "rikkahub" -> "与 Kelivo 只差大小写；导回本应用或 Kelivo 都能读。"
                    else -> "导回 Kelivo、或导回本应用，都不变样。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChipButton("取消", primary = false, onClick = onDismiss)
                Spacer(Modifier.weight(1f))
                ChipButton("导出", primary = true) { onExport(format) }
            }
        }
    }
}

/** 按格式算出会生成哪些文件。与 `nmoi_lorebook_export_json` 里那一套同名规则。 */
private fun previewNames(format: String, count: Int, names: List<String>): List<String> {
    if (count <= 0) return listOf("（没有可导出的册）")
    val clean = names.map { it.trim().ifBlank { "lorebook" } }
    return when (format) {
        // ST 一个文件一册。
        "st" -> clean.map { "$it.json" }
        // 单册就按册名；多册装一个文件。
        else -> if (count == 1) listOf("${clean.first()}.json") else listOf("世界书-$count 册.json")
    }
}

@Composable
private fun FormatOption(
    title: String,
    detail: String,
    note: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier.size(20.dp),
        ) {
            if (selected) {
                Icon(
                    imageVector = ActionIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(3.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
            note?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
    }
}

/** 导出结果：哪些文件写成了、哪些没写成。 */
internal data class ExportOutcome(val written: Int, val failed: String?)

/** 一次导出要写的文件（与 Rust 那一侧的 `files` 同形）。 */
internal data class ExportFile(val name: String, val text: String)

/** 从 FFI 信封里读文件列表。 */
internal fun parseExportFiles(envelope: org.json.JSONObject): List<ExportFile> {
    val array = envelope.optJSONArray("files") ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val name = row.optString("name")
            if (name.isBlank()) continue
            add(ExportFile(name = name, text = row.optString("text")))
        }
    }
}
