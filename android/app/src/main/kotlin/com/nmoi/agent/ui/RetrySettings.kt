package com.nmoi.agent.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自动重试的设置区（D648）：开关、两种编排、三张阈值清单。
 *
 * 每次改动都整份写回 `AppSettings.retrySpec`（一份 JSON，core 直接读）。
 */
@Composable
internal fun RetrySettingsCards(
    context: Context,
    notice: (String) -> Unit,
) {
    var spec by remember { mutableStateOf(AppSettings.retrySpec(context)) }

    fun commit(next: JSONObject) {
        spec = next
        AppSettings.setRetrySpec(context, next)
    }

    fun edit(block: (JSONObject) -> Unit) {
        val next = JSONObject(spec.toString())
        block(next)
        commit(next)
    }

    val enabled = spec.optBoolean("enabled", false)
    val onNetwork = spec.optBoolean("on_network", true)
    val scheduleMode = spec.optString("mode", "interval") == "schedule"

    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "失败自动重试",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (enabled) "失败后按下面的编排再试" else "关着：一次失败就是一次失败",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                SettingChip("开", selected = enabled) {
                    edit { it.put("enabled", true) }
                    notice("失败会按编排再试")
                }
                Spacer(Modifier.width(6.dp))
                SettingChip("关", selected = !enabled) {
                    edit { it.put("enabled", false) }
                    notice("失败就失败，不重发")
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "网络错误时重试",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "连不上、超时、被重置这类错误",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SettingChip("开", selected = onNetwork) { edit { it.put("on_network", true) } }
                Spacer(Modifier.width(6.dp))
                SettingChip("关", selected = !onNetwork) { edit { it.put("on_network", false) } }
            }
        }
    }

    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row {
                SettingChip("时刻编排", selected = scheduleMode) {
                    edit { it.put("mode", "schedule") }
                }
                Spacer(Modifier.width(6.dp))
                SettingChip("间隔配置", selected = !scheduleMode) {
                    edit { it.put("mode", "interval") }
                }
            }
            if (scheduleMode) {
                ScheduleEditor(spec, { block -> edit(block) }, notice)
            } else {
                IntervalEditor(spec, { block -> edit(block) })
            }
        }
    }

    ChipListCard(
        title = "可重试状态码",
        items = codesOf(spec, "codes").map { it.toString() },
        onAdd = { raw ->
            val code = raw.trim().toIntOrNull()
            if (code == null || code < 100 || code > 599) {
                notice("状态码要是 100–599 的数字")
            } else {
                edit { row ->
                    val list = JSONArray()
                    (codesOf(row, "codes") + code).distinct().forEach { list.put(it) }
                    row.put("codes", list)
                }
            }
        },
        onRemove = { value ->
            edit { row ->
                val list = JSONArray()
                codesOf(row, "codes").filter { it.toString() != value }.forEach { list.put(it) }
                row.put("codes", list)
            }
        },
        onRestore = {
            edit { it.put("codes", JSONArray(RetrySpec.DEFAULT_CODES)) }
            notice("可重试状态码恢复默认")
        },
    )

    ChipListCard(
        title = "重试关键字",
        items = wordsOf(spec, "keywords"),
        onAdd = { raw ->
            val word = raw.trim()
            if (word.isEmpty()) {
                notice("写一个关键词")
            } else {
                edit { row ->
                    val list = JSONArray()
                    (wordsOf(row, "keywords") + word).distinct().forEach { list.put(it) }
                    row.put("keywords", list)
                }
            }
        },
        onRemove = { value ->
            edit { row ->
                val list = JSONArray()
                wordsOf(row, "keywords").filter { it != value }.forEach { list.put(it) }
                row.put("keywords", list)
            }
        },
        onRestore = {
            edit { it.put("keywords", JSONArray(RetrySpec.DEFAULT_KEYWORDS)) }
            notice("重试关键字恢复默认")
        },
    )

    ChipListCard(
        title = "停止重试关键字",
        items = wordsOf(spec, "stop_keywords"),
        onAdd = { raw ->
            val word = raw.trim()
            if (word.isEmpty()) {
                notice("写一个关键词")
            } else {
                edit { row ->
                    val list = JSONArray()
                    (wordsOf(row, "stop_keywords") + word).distinct().forEach { list.put(it) }
                    row.put("stop_keywords", list)
                }
            }
        },
        onRemove = { value ->
            edit { row ->
                val list = JSONArray()
                wordsOf(row, "stop_keywords").filter { it != value }.forEach { list.put(it) }
                row.put("stop_keywords", list)
            }
        },
        onRestore = {
            edit { it.put("stop_keywords", JSONArray(RetrySpec.DEFAULT_STOP_KEYWORDS)) }
            notice("停止重试关键字恢复默认")
        },
    )
}

@Composable
private fun ScheduleEditor(
    spec: JSONObject,
    edit: ((JSONObject) -> Unit) -> Unit,
    notice: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val moments = momentsOf(spec)
    Column(modifier = Modifier.padding(top = 10.dp)) {
        if (moments.isEmpty()) {
            Text(
                text = "还没有时刻：空着等于没开",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        moments.forEach { ms ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            ) {
                Text(
                    text = RetrySpec.formatMoment(ms),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "$ms ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingChip("×", selected = false) {
                    edit { row ->
                        val list = JSONArray()
                        momentsOf(row).filter { it != ms }.forEach { list.put(it) }
                        row.put("moments_ms", list)
                    }
                }
            }
        }
        SettingField(
            value = input,
            onChange = { input = it; error = "" },
            placeholder = "15:20.533 / 20:10:10 / 30（秒）",
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(modifier = Modifier.padding(top = 8.dp)) {
            SettingChip("添加", selected = false) {
                val (ms, why) = RetrySpec.parseMoment(input)
                if (ms == null) {
                    error = why ?: "看不懂这个时刻"
                } else {
                    edit { row ->
                        val list = JSONArray()
                        (momentsOf(row) + ms).distinct().sorted().forEach { list.put(it) }
                        row.put("moments_ms", list)
                    }
                    input = ""
                    error = ""
                }
            }
        }
        if (error.isNotEmpty()) {
            Text(
                text = error,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Text(
            text = "按时刻重试：0s 立刻重试；重试请求进行时计时暂停，失败后再接着走。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun IntervalEditor(
    spec: JSONObject,
    edit: ((JSONObject) -> Unit) -> Unit,
) {
    var formula by remember { mutableStateOf(spec.optString("formula", "*2")) }
    val formulaOk = remember(formula) { RetrySpec.formulaValid(formula) }
    Column(modifier = Modifier.padding(top = 10.dp)) {
        NumberField("最大重试次数（0 = 关）", spec.optInt("max_retries", 3)) { value ->
            edit { it.put("max_retries", value) }
        }
        NumberField("首次重试延迟下限（毫秒）", spec.optInt("first_min_ms", 1000)) { value ->
            edit { it.put("first_min_ms", value) }
        }
        NumberField("首次重试延迟上限（毫秒）", spec.optInt("first_max_ms", 2000)) { value ->
            edit { it.put("first_max_ms", value) }
        }
        Text(
            text = "后续重试延迟算式（x = 上一次延迟）",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
        SettingField(
            value = formula,
            onChange = { raw ->
                val cleaned = RetrySpec.cleanFormula(raw)
                formula = cleaned
                if (RetrySpec.formulaValid(cleaned)) edit { it.put("formula", cleaned) }
            },
            placeholder = "*2+3000",
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            text = if (formulaOk) {
                "算式不成立或空着时，后续延迟直接用首次那一次"
            } else {
                "算式不成立：后续延迟会用首次那一次"
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (formulaOk) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.error
            },
            modifier = Modifier.padding(top = 6.dp),
        )
        NumberField("最大延迟（毫秒，0 = 不限）", spec.optInt("max_delay_ms", 8000)) { value ->
            edit { it.put("max_delay_ms", value) }
        }
        NumberField("抖动（%）", spec.optInt("jitter_pct", 0)) { value ->
            edit { it.put("jitter_pct", value.coerceIn(0, 100)) }
        }
    }
}

@Composable
private fun NumberField(label: String, value: Int, onChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 10.dp),
    )
    SettingField(
        value = text,
        onChange = { raw ->
            val digits = raw.filter { it.isDigit() }.take(9)
            text = digits
            if (digits.isNotEmpty()) onChange(digits.toIntOrNull() ?: 0)
        },
        placeholder = value.toString(),
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun ChipListCard(
    title: String,
    items: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onRestore: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                SettingChip("恢复默认", selected = false) { onRestore() }
            }
            if (items.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    items.chunked(3).forEach { row ->
                        Row(modifier = Modifier.padding(bottom = 6.dp)) {
                            row.forEach { value ->
                                SettingChip("$value  ×", selected = false) { onRemove(value) }
                                Spacer(Modifier.width(6.dp))
                            }
                        }
                    }
                }
            }
            SettingField(
                value = input,
                onChange = { input = it },
                placeholder = "添加",
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(modifier = Modifier.padding(top = 8.dp)) {
                SettingChip("添加", selected = false) {
                    onAdd(input)
                    input = ""
                }
            }
        }
    }
}

private fun codesOf(spec: JSONObject, key: String): List<Int> {
    val array = spec.optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.optInt(it, -1).takeIf { code -> code >= 0 } }
}

private fun wordsOf(spec: JSONObject, key: String): List<String> {
    val array = spec.optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.optString(it).takeIf { word -> word.isNotBlank() } }
}

private fun momentsOf(spec: JSONObject): List<Long> {
    val array = spec.optJSONArray("moments_ms") ?: return emptyList()
    return (0 until array.length()).map { array.optLong(it) }.filter { it >= 0 }.sorted()
}
