package com.nmoi.agent.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 托管暂停那张卡（D542）。
 *
 * # 为什么要有它
 *
 * 托管是"程序替用户按继续"。它停下来的时候，用户必须**当场**知道两件事：
 * 为什么停、现在能做什么。只写一行小字（"托管暂停"）等于让他自己翻日志。
 *
 * # 给哪几个按钮由 [Watch.PausedKind] 决定
 *
 * ```text
 * Blocked  意外中断（失败 / 断流 / 撞线 / 没推进 / 程序退出）→ 终止 + 继续
 * Done     做完了（清单全勾 / 模型 stop）                    → 只给终止
 * Budget   到顶了（触发次数 / token）                        → 终止 + 继续（会明说后果）
 * ```
 *
 * 「继续」按**当前选的模型**重来一次——用户可能刚把模型换掉，那正是他要的
 * （"某个端点卡住了，换一个继续"）。
 */
@Composable
internal fun WatchPausedCard(
    session: Watch.Session,
    pending: Int,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = "该会话托管任务暂停，请选择",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = session.pausedWhy,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 「继续」只在"可以继续"的类别里给（见 KDoc）。
                if (session.pausedKind != Watch.PausedKind.Done) {
                    ChipButton("继续", primary = true, onClick = onResume)
                    Spacer(Modifier.width(8.dp))
                }
                ChipButton("终止", primary = false, onClick = onStop)
                Spacer(Modifier.weight(1f))
                Text(
                    text = when (session.pausedKind) {
                        Watch.PausedKind.Budget -> "到顶了，继续会从当前用量再往上走"
                        Watch.PausedKind.Done -> "已经做完了"
                        else -> if (pending > 0) "还剩 $pending 条" else ""
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/**
 * 托管开着、还在跑时那一条（D542）。
 *
 * 与暂停卡分开：一个是"它还在动"，一个是"它停了等你"。合成一条的话，
 * 用户看到它时得先分辨是哪一种——而这两种他要做的事完全不同。
 */
@Composable
internal fun WatchRunningRow(session: Watch.Session, pending: Int) {
    Text(
        text = buildString {
            append(
                if (session.isForever) "无限托管中" else "任务托管中",
            )
            if (pending > 0) append(" · 还剩 $pending 条")
            if (session.isForever && session.tokenBudget > 0) {
                append(" · 已用 ${session.tokensUsed}/${session.tokenBudget} token")
            }
            append(" · 长按发送键可停止")
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}
