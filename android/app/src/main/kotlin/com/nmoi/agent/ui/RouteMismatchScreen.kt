package com.nmoi.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 走到了"这一组不该用分组页渲染"的那一条。
 *
 * `SettingsGroup` 的 12 个成员分两拨：6 个在设置根页就被转成独立路由
 * （供应商 / 助手 / 世界书 / 代理 / 安全 / 备份），6 个由分组页渲染。
 * 所以 `Route.SettingsGroupRoute(Providers)` 这种构造**正常路径上不会发生**。
 *
 * 那为什么还要这一屏：`when` 必须穷尽，穷尽就要给那 6 个写点什么。写一屏空白，
 * 用户会以为"设置页坏了"；写一个跳转，等于在组合期改路由（会闪一下、返回栈还多一层）。
 * 所以写一句实话 + 一个出口——它不该出现，一旦出现要能说清为什么、并且退得出去。
 *
 * 判据：这一屏在任何正常操作路径上都看不到。看到它就意味着有人从别处构造了这个路由。
 */
@Composable
internal fun RouteMismatchScreen(group: SettingsGroup, onBack: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.Top,
            ) {
                Text(
                    text = "这一组有自己的整页，不走分组页。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    text = "从「设置」根页进「${group.title}」那一行。走到这一屏说明入口绕了远路，" +
                        "页面本身没坏。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
