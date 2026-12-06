package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * 提示词（D514）。
 *
 * 这一页以前是**只读清单**，而且列着七条——代码里其实只有一条（压缩脚手架），
 * 另外六条是计划稿里的 L1 / L2 / L3 与质检。清单和代码分家的后果是：
 * 用户以为那六条存在、以为改了会生效。
 *
 * 现在：**存在的那一条能编辑**（改了真的会进压缩请求），其余六条写明"还没实现"，
 * 点不动。默认正文从 core 的登记表取（`nmoi_prompts_json`），Kotlin 这边不抄一份。
 */
@Composable
internal fun PromptsScreen(
    databasePath: String,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    var catalog by remember { mutableStateOf<PromptCatalog?>(null) }
    // 哪些提示词被改过：`id → true`。列表上要能一眼看出"这条不是默认那份"。
    var overridden by remember { mutableStateOf<Set<String>>(emptySet()) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        PromptStore.catalog().fold(
            onSuccess = { loaded ->
                catalog = loaded
                val changed = mutableSetOf<String>()
                for (slot in loaded.slots) {
                    if (PromptStore.savedBody(databasePath, slot.id) != null) changed.add(slot.id)
                }
                overridden = changed
            },
            onFailure = { notice = "读不到提示词清单：${it.message}" },
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = "提示词",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = when (val loaded = catalog) {
                            null -> "读取中…"
                            else -> {
                                val planned = loaded.planned.size
                                "${loaded.slots.size} 条可编辑 · $planned 条还没实现"
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // ---- 能编辑的那些 ----
                catalog?.slots?.forEach { slot ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpen(slot.id) },
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text(
                                text = slot.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = slot.id + " · " + if (overridden.contains(slot.id)) "已改" else "默认",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (overridden.contains(slot.id)) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                    }
                }

                // ---- 计划里的那些：写明还没实现，点不动 ----
                val planned = catalog?.planned.orEmpty()
                if (planned.isNotEmpty()) {
                    Text(
                        text = "还没实现（计划里才有）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    planned.forEach { id ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = PromptStore.PLANNED_LABELS[id] ?: id,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = id,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 一条提示词的编辑页（D514）。
 *
 * 默认正文来自 core；用户改过的那一份存在 `settings(prompt, <id>)` 的 `body` 里。
 * 「恢复默认」是**删掉那一份覆盖**，不是把默认正文再存一遍——存一遍之后，下次
 * core 改默认值，用户这边就永远停在旧的那一份上，而他以为自己没改过。
 */
@Composable
internal fun PromptEditScreen(
    promptId: String,
    databasePath: String,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var defaultBody by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var overridden by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(promptId) {
        PromptStore.catalog().fold(
            onSuccess = { catalog ->
                val slot = catalog.slots.firstOrNull { it.id == promptId }
                if (slot == null) {
                    notice = "清单里没有这条提示词：$promptId"
                    return@fold
                }
                defaultBody = slot.body
                val saved = PromptStore.savedBody(databasePath, promptId)
                overridden = saved != null
                text = saved ?: slot.body
            },
            onFailure = { notice = "读不到默认正文：${it.message}" },
        )
    }

    fun save() {
        if (busy) return
        if (text.isBlank()) {
            notice = "正文是空的：要恢复默认请按「恢复默认」"
            return
        }
        busy = true
        scope.launch {
            PromptStore.save(databasePath, promptId, text).fold(
                onSuccess = {
                    busy = false
                    notice = "已保存：下一次压缩就用这一份"
                },
                onFailure = {
                    busy = false
                    notice = "没保存：${it.message}"
                },
            )
        }
    }

    fun reset() {
        if (busy) return
        busy = true
        scope.launch {
            PromptStore.reset(databasePath, promptId).fold(
                onSuccess = {
                    busy = false
                    overridden = false
                    text = defaultBody.orEmpty()
                    notice = "已恢复默认"
                },
                onFailure = {
                    busy = false
                    notice = "没恢复：${it.message}"
                },
            )
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = promptId,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (overridden) "已改（点「恢复默认」回到原来那份）" else "默认",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 14.sp,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 320.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                WideButton(
                    label = if (busy) "处理中…" else "保存",
                    enabled = !busy,
                    onClick = { save() },
                )
                if (overridden) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !busy) { reset() }
                            .padding(vertical = 10.dp),
                    ) {
                        Text(
                            text = "恢复默认",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}
