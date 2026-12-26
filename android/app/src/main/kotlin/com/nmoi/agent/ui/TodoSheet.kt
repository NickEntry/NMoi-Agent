package com.nmoi.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 待办清单那一层（D544）。**只读**。
 *
 * # 为什么必须补这一层
 *
 * `settings(conversation, todo/<会话>)` 从 D541 起就在往库里写，`TodoRepo` 也被调过三次，
 * 但那三处只做两件事：数还剩几条、拼托管那条"继续"消息的正文。**清单本身从来没摆到
 * 用户面前过**——存了、界面上指不出来，直接违反铁律 ②。
 *
 * # 为什么不做勾选
 *
 * 清单是模型自己管的东西。界面插一手就会出现"用户勾掉一条、模型不知道、下一轮按旧的做"
 * 这种两边各有一份答案的状态（D541 那段"为什么界面不能写"）。用户想改就说一句，
 * 让模型去改——它改完 revision 会涨，托管也才认得出"这一轮真的推进了"。
 *
 * # 为什么打开时现读
 *
 * 铁律 ①：针对某条会话的动作，源必须是**此刻**那一份。`remember(sessionId)` 在
 * `if (todoSheet)` 里重建，每次打开都是新实例，所以这一份不是快照。
 */
@Composable
internal fun TodoSheet(
    databasePath: String,
    sessionId: String,
    /**
     * 重读的触发（`ChatScreen.reloadKey`）。
     *
     * 面板开着的时候那一轮可能刚好跑完、模型又勾掉一条——不重读的话，用户盯着的是一份
     * 打开那一刻的副本。铁律 ① 讲的是"动作要用此刻那一份"，这里没有动作，但"看着一份旧的"
     * 同样会让人以为它没动。
     */
    refreshKey: Int = 0,
    onDismiss: () -> Unit,
) {
    // `null` = 还没读到。用它区分"空的"和"还没读"——空态写成"清单是空的"之前，
    // 得先真的读到过一份空表（类型 7：读坏了当空，是要付代价的）。
    var rows by remember(sessionId) { mutableStateOf<List<TodoRepo.Row>?>(null) }
    LaunchedEffect(sessionId, refreshKey) {
        rows = withContext(Dispatchers.IO) { TodoRepo.load(databasePath, sessionId) }
    }

    SheetFrame(title = "待办清单", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
        ) {
            val items = rows
            if (items != null) {
                if (items.isEmpty()) {
                    Text(
                        text = "清单是空的。模型觉得一件事要分几步做的时候，会在这里记下第一条。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                } else {
                    val pending = items.count { it.state != "done" }
                    Text(
                        text = if (pending > 0) {
                            "共 ${items.size} 条 · 未完成 $pending 条"
                        } else {
                            "共 ${items.size} 条 · 全部做完了"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        items.forEachIndexed { index, item ->
                            if (index > 0) RowDivider(leading = 0.dp)
                            TodoRow(item)
                        }
                    }
                }
                Text(
                    text = "清单由模型维护，这里只读；想改就跟它说一句。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }
}

/**
 * 一条待办。
 *
 * 状态用**形状**表达，不只靠颜色：已完成是勾、进行中是实心点、待办是空心圈。
 * 色弱的人看不出"主色和灰色"，形状看得出（UI 册：选中态别只换颜色）。
 */
@Composable
private fun TodoRow(item: TodoRepo.Row) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        StateMark(item.state)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                // 正文空着就退回 id：一行什么都没有比一行 id 更像坏了。
                text = item.text.ifBlank { item.id },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (item.note.isNotBlank()) {
                Text(
                    text = item.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = stateLabel(item.state),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 20dp 的固定框：三种状态换的是里面的形状，不是框的大小（否则行会跟着上下跳）。 */
@Composable
private fun StateMark(state: String) {
    Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) {
        when (state) {
            "done" -> Icon(
                imageVector = ActionIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )

            "doing" -> Box(
                modifier = Modifier
                    .size(9.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
            )

            else -> Box(
                modifier = Modifier
                    .size(12.dp)
                    .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape),
            )
        }
    }
}

/** wire 值 → 给人看的字。未知值按"待办"处理：core 只有三个值，多出来的是别人写坏的。 */
private fun stateLabel(state: String): String = when (state) {
    "done" -> "已完成"
    "doing" -> "进行中"
    else -> "待办"
}
