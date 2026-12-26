package com.nmoi.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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

/**
 * 开托管那个小面板（D541）。
 *
 * # 两种模式为什么要分开问
 *
 * 任务托管的"什么时候停"由清单决定，用户什么都不用填——所以那个面板只有一句话。
 * 无限托管**没有**清单这个终点，所以必须问两样：Goal（它为什么一直在跑）
 * 和预算（跑到多少 token 就该停）。
 *
 * 用户 2026-12-10 定：「无限托管也可以在启动时设置一个消耗上限，达到相应的 tokens
 * 消耗就停止」。这一格**必填**——不填就是"跑到天亮"，而那笔钱是用户出。
 */
@Composable
internal fun WatchSheet(
    mode: Watch.Mode,
    onStart: (goal: String, tokenBudget: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    var goal by remember { mutableStateOf("") }
    // 默认空着 = 真无限（D542）：用户要"可以真无限，也可以设上限"，
    // 那么默认就该是"没设"，而不是替他填一个数。
    var budget by remember { mutableStateOf("") }

    SheetFrame(
        title = if (mode == Watch.Mode.Task) "任务托管" else "无限托管",
        onDismiss = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            if (mode == Watch.Mode.Task) {
                Text(
                    text = "这一轮正常说完之后，如果 To-Do 还有没做完的，会自动再发一条「继续」。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "三种情况会停：清单全勾完、你按停、或者模型自己调 `Watch stop`。" +
                        "上一轮没推进任何一条（它说要做但没动清单）会**暂停**并告诉你。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "无条件一直继续，没有轮数上限。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Goal（会注入在系统提示之前，每一轮都带着）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WatchField(
                    value = goal,
                    onChange = { goal = it },
                    placeholder = "不断优化完善这个项目",
                    minHeight = 72.dp,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "消耗上限（token）——到顶就停。**留空 = 真无限**。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WatchField(
                    value = budget,
                    onChange = { budget = it.filter { ch -> ch.isDigit() } },
                    placeholder = "留空 = 不限制",
                    minHeight = 44.dp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (budget.isBlank()) {
                        "不限制：它会一直跑到你按停、或者模型调 Watch stop。" +
                            "每一轮烧的都是你的钱，界面上会一直显示已经用了多少。"
                    } else {
                        "这一笔是这一次托管累计的（每轮的真实用量相加），关掉再开就从 0 算。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (budget.isBlank()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                ChipButton("取消", primary = false, onClick = onDismiss)
                Spacer(Modifier.width(8.dp))
                val ready = mode == Watch.Mode.Task || goal.trim().isNotEmpty()
                ChipButton(
                    "开始",
                    primary = true,
                    enabled = ready,
                    onClick = {
                        // 留空 = 0 = 真无限（D542）。不再兜一个默认值：
                        // 用户没填就是没填，替他定一个数等于替他决定花多少钱。
                        onStart(goal.trim(), budget.trim().toLongOrNull() ?: 0)
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}


/**
 * 一行输入。
 *
 * 这一页自己带一个，不复用别处那两个（`LoreField` / `ProviderField` 都是 private）：
 * 一个面板为了两格输入去开别人的私有件，最后只会把三个文件缠在一起。
 */
@Composable
private fun WatchField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    minHeight: androidx.compose.ui.unit.Dp = 44.dp,
) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        androidx.compose.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            androidx.compose.foundation.layout.Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = onChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(
                        MaterialTheme.colorScheme.primary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (minHeight > 44.dp) minHeight else 44.dp)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
        }
    }
}
