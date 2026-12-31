package com.nmoi.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * 定时任务（D545）：到点让模型自己发一句话。
 *
 * # 这一页要回答的三个问题
 *
 * 1. **它到底会不会发**：每一条右边写着"下一次 HH:mm"或者"已关"；
 * 2. **上一次怎么样**：`lastResult` 原样摆出来（成功/跳过/失败三种都摆）；
 * 3. **为什么晚了**：页脚那一句——系统省电会把闹钟推后，最多几十分钟。
 *
 * # 为什么开关是 Switch 而设置页里的小胶囊不是
 *
 * 设置页那几处是"二选一的两个值"（开 / 关各一颗），而这里每一条只有一个
 * "开不开"。一个布尔值用一个 Switch，比两颗胶囊省一行，也不会有"两颗都没选中"
 * 这种状态。
 */
@Composable
internal fun ScheduleScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var jobs by remember { mutableStateOf(ScheduleStore.load(context)) }
    /** 正在编辑的那一条；`null` = 不编辑。`id` 为空串 = 新建。 */
    var editing by remember { mutableStateOf<Schedule.Job?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 编辑表单开着时，返回键先收表单（与其它页同一个规矩）。
    BackHandler(enabled = editing != null) { editing = null }

    fun reload() {
        jobs = ScheduleStore.load(context)
        // 任何改动之后都要重挂：开关、间隔、删除都会改变"下一个是谁"。
        ScheduleAlarms.resync(context)
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "定时任务",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                notice?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp),
                    )
                }

                // 下一次什么时候。**从存储里算**，不查系统（见 `ScheduleAlarms.nextAt`）。
                Text(
                    text = ScheduleAlarms.nextLabel(context),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 10.dp),
                )

                if (jobs.isEmpty()) {
                    Text(
                        text = "还没有定时任务。加一条，到点它会自己发一句话——"
                            + "适合「每天早上一份简报」这类事。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                    )
                }

                for (job in jobs) {
                    SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                        JobRow(
                            job = job,
                            onToggle = { on ->
                                // 开的时候现算下一次：存储里那个 `nextAt` 可能是很久以前算的
                                // （关机放了两天），照它挂会立刻补一次。
                                val next = if (on) {
                                    Schedule.nextRun(job, from = 0, now = System.currentTimeMillis())
                                } else {
                                    0
                                }
                                val ok = ScheduleStore.upsertChecked(
                                    context,
                                    job.copy(enabled = on, nextAt = next, failures = 0),
                                )
                                reload()
                                notice = when {
                                    !ok -> "没写进去：存储写不了"
                                    on -> "「${job.label.ifBlank { "定时任务" }}」已开，下一次 ${Schedule.clock(next)}"
                                    else -> "已关"
                                }
                            },
                            onEdit = { editing = job },
                            onDelete = {
                                val ok = ScheduleStore.removeChecked(context, job.id)
                                reload()
                                notice = if (ok) "已删掉" else "没删掉：存储写不了"
                            },
                        )
                    }
                }

                SettingsCard(modifier = Modifier.padding(top = 12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                editing = Schedule.Job(
                                    id = "s${System.currentTimeMillis()}",
                                    label = "",
                                    prompt = "",
                                    target = Schedule.Target.LatestOrNew,
                                    assistantId = "",
                                    intervalMinutes = 0,
                                    atMinuteOfDay = 8 * 60,
                                    enabled = false,
                                )
                            }
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "加一条",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "＋",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                Text(
                    text = "系统省电（Doze）会把闹钟推后，最多可能晚几十分钟——" +
                        "所以别拿它当准点闹钟用。这一份配置只在这台手机上；换设备要重配。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 24.dp),
                )
            }
        }
    }

    editing?.let { draft ->
        ScheduleEditSheet(
            draft = draft,
            onSave = { saved ->
                val ok = ScheduleStore.upsertChecked(context, saved)
                reload()
                if (ok) {
                    editing = null
                    notice = "已保存「${saved.label.ifBlank { "定时任务" }}」"
                } else {
                    notice = "没保存：存储写不了"
                }
            },
            onDismiss = { editing = null },
        )
    }
}

/** 一条任务。**右边那颗开关就是"它会不会发"**，别把它藏进编辑页。 */
@Composable
private fun JobRow(
    job: Schedule.Job,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = job.label.ifBlank { "定时任务" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = buildString {
                        append(Schedule.intervalLabel(job.intervalMinutes))
                        if (job.intervalMinutes == 0) {
                            append(" ${Schedule.minuteLabel(job.atMinuteOfDay)}")
                        }
                        append(" · ")
                        append(job.target.label)
                        if (job.enabled) {
                            append(" · 下一次 ${job.nextLabel()}")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Switch(checked = job.enabled, onCheckedChange = onToggle)
        }

        // 上一次怎么样。**跳过与失败分开写**：跳过是"这一拍没轮到"，
        // 失败是"试了但没成"——前者不需要用户做什么，后者要。
        if (job.lastResult.isNotBlank()) {
            Text(
                text = job.lastResult,
                style = MaterialTheme.typography.labelSmall,
                color = if (job.failures > 0) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        Row(modifier = Modifier.padding(top = 8.dp)) {
            ChipButton("编辑", primary = false) { onEdit() }
            Spacer(Modifier.width(8.dp))
            ChipButton("删掉", primary = false) { onDelete() }
        }
    }
}

/**
 * 新建 / 编辑那一条。
 *
 * 用一个底部面板而不是整页：字段只有五个，整页会显得空，而"填完点保存"
 * 这个动作跟别的面板是一致的（`SheetFrame` 统一处理返回键与遮罩）。
 */
@Composable
private fun ScheduleEditSheet(
    draft: Schedule.Job,
    onSave: (Schedule.Job) -> Unit,
    onDismiss: () -> Unit,
) {
    var label by remember(draft.id) { mutableStateOf(draft.label) }
    var prompt by remember(draft.id) { mutableStateOf(draft.prompt) }
    var target by remember(draft.id) { mutableStateOf(draft.target) }
    // 间隔：`0` = 每天一次（与 `Schedule.Job` 同一套编码）。
    var daily by remember(draft.id) { mutableStateOf(draft.intervalMinutes == 0) }
    var intervalText by remember(draft.id) {
        mutableStateOf(if (draft.intervalMinutes > 0) draft.intervalMinutes.toString() else "60")
    }
    var atText by remember(draft.id) { mutableStateOf(Schedule.minuteLabel(draft.atMinuteOfDay)) }

    val interval = intervalText.trim().toIntOrNull() ?: 0
    val at = Schedule.parseClock(atText)
    val intervalOk = !daily && interval >= Schedule.MIN_INTERVAL_MINUTES
    val atOk = daily && at != null
    val canSave = prompt.isNotBlank() && (intervalOk || atOk)

    SheetFrame(
        title = if (draft.label.isBlank() && draft.lastAt == 0L) "新建定时任务" else "编辑定时任务",
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = "名字（只在这台设备上用）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ScheduleField(value = label, onChange = { label = it }, placeholder = "早间简报")

            Spacer(Modifier.height(12.dp))
            Text(
                text = "到点发什么",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ScheduleField(
                value = prompt,
                onChange = { prompt = it },
                placeholder = "把昨天到现在的改动总结成三条",
                minHeight = 72.dp,
            )

            Spacer(Modifier.height(12.dp))
            Text(
                text = "发给谁",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(modifier = Modifier.padding(top = 6.dp)) {
                for (option in Schedule.Target.entries) {
                    SettingChip(option.label, selected = target == option) { target = option }
                    Spacer(Modifier.width(6.dp))
                }
            }
            if (target == Schedule.Target.Latest) {
                Text(
                    text = "一条会话都没有的时候**跳过**，不会替你建。要「没有就新开」就选右边那个。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(Modifier.height(12.dp))
            Text(
                text = "什么时候",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(modifier = Modifier.padding(top = 6.dp)) {
                SettingChip("每天一次", selected = daily) { daily = true }
                Spacer(Modifier.width(6.dp))
                SettingChip("每隔一段", selected = !daily) { daily = false }
            }
            if (daily) {
                Text(
                    text = "每天几点（24 小时制）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                ScheduleField(value = atText, onChange = { atText = it }, placeholder = "08:00")
                if (!atOk) {
                    Text(
                        text = "写成 HH:mm，例如 08:00 或 21:30",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            } else {
                Text(
                    text = "间隔多少分钟（最少 ${Schedule.MIN_INTERVAL_MINUTES}）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                ScheduleField(
                    value = intervalText,
                    onChange = { intervalText = it.filter { ch -> ch.isDigit() } },
                    placeholder = "60",
                )
                if (!intervalOk) {
                    Text(
                        text = "最少 ${Schedule.MIN_INTERVAL_MINUTES} 分钟：比它更短的话，" +
                            "系统本来就不会按时叫醒",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChipButton("取消", primary = false, onClick = onDismiss)
                Spacer(Modifier.width(8.dp))
                ChipButton(
                    label = if (draft.enabled) "保存" else "保存并开启",
                    primary = true,
                    enabled = canSave,
                    onClick = {
                        val now = System.currentTimeMillis()
                        // 保存时**按新配置重算下一次**：改了间隔还留着旧的 nextAt，
                        // 会按上一份配置的时间发一次。
                        val next = Schedule.nextRun(
                            job = draft.copy(
                                intervalMinutes = if (daily) 0 else interval,
                                atMinuteOfDay = at ?: draft.atMinuteOfDay,
                            ),
                            from = 0,
                            now = now,
                        )
                        onSave(
                            draft.copy(
                                label = label.trim(),
                                prompt = prompt.trim(),
                                target = target,
                                intervalMinutes = if (daily) 0 else interval,
                                atMinuteOfDay = at ?: draft.atMinuteOfDay,
                                enabled = true,
                                nextAt = next,
                                failures = 0,
                            ),
                        )
                    },
                )
            }
        }
    }
}

/** 面板里的输入框：与 `SettingField` 同形，但允许多行（那一句 prompt 常常不止一行）。 */
@Composable
private fun ScheduleField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    minHeight: androidx.compose.ui.unit.Dp = 40.dp,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Default,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().height(minHeight),
            )
            if (value.isBlank()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
