package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 迷你地图（D365 的数据，这一版才接上界面）。
 *
 * # 为什么要有它
 *
 * 会话一长，滚动条就不再说得出"我现在在哪儿"——一页 40 个单元、整条几百轮，
 * 位置键只能一次走一条。这一屏把整条会话压成几十行（每行 24 个字），
 * 点一行就跳到那一轮。
 *
 * # 数据从哪儿来
 *
 * `messages.preview` 是**写入时**算好的那 24 个字（`unit_previews`），
 * 不是打开面板现截的——几千条会话也只在打开时读一次，几十 KB。
 *
 * # 点一行跳到哪儿
 *
 * 用那一行的 `seq`（这一单元第一个消息的序号）走 `PageAnchor.After`：
 * 从那条开始读一页，与位置键的「从头一页」是同一条路。
 * 不用 `unit` 当游标——翻页收的是 seq，不是 unit id。
 *
 * # 空态
 *
 * 一条消息都没有时写"还没有消息"，不写"暂无数据"；说清下一步是什么。
 */
@Composable
internal fun MiniMapSheet(
    sessionId: String,
    onJump: (seq: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var rows by remember(sessionId) { mutableStateOf<List<ChatRepository.PreviewRow>?>(null) }
    var problem by remember(sessionId) { mutableStateOf<String?>(null) }

    LaunchedEffect(sessionId) {
        val path = File(context.filesDir, "nmoi.db").absolutePath
        val loaded = withContext(Dispatchers.IO) {
            runCatching { ChatRepository.previews(path, sessionId) }
        }
        loaded.fold(
            onSuccess = { rows = it },
            onFailure = {
                problem = "读不出来：${it.message}"
                rows = emptyList()
            },
        )
    }

    SheetFrame(title = "整条会话", onDismiss = onDismiss) {
        val list = rows
        when {
            list == null -> {
                // 读的时候不摆转圈：面板本身就是"刚打开"的，一屏灰字比转圈更安静。
                Text(
                    text = "读…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }

            list.isEmpty() -> {
                Text(
                    text = problem ?: "这个会话还没有消息。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (problem != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }

            else -> {
                Text(
                    text = "${list.size} 轮 · 点一行跳到那里",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
                )
                LazyColumn(
                    state = listState,
                    // 上限跟别的面板一致（420）：再多就该用搜索，不是滚。
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                ) {
                    items(list, key = { it.unit }) { row ->
                        MiniMapRow(row = row, onClick = { onJump(row.seq) })
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

/**
 * 面板里的一行：角色点 + 24 个字 + 时间。
 *
 * 角色用**一个字符**区分（我 / 助 / 具），不用颜色——色弱的人分不出，
 * 而且这一屏是扫读用的，字比色快。
 */
@Composable
private fun MiniMapRow(row: ChatRepository.PreviewRow, onClick: () -> Unit) {
    val mark = when (row.role) {
        "user" -> "我"
        "assistant" -> "助"
        "tool" -> "具"
        "system" -> "系"
        else -> "·"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = mark,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(width = 18.dp, height = 18.dp),
        )
        Text(
            text = row.preview.ifBlank { "（这一轮没有正文）" },
            style = MaterialTheme.typography.bodySmall,
            color = if (row.preview.isBlank()) {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
        )
        val stamp = stampOf(context = LocalContext.current, epochMillis = row.at)
        if (stamp != null) {
            Text(
                text = stamp,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}
