package com.nmoi.agent.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 「网络搜索」这一层（D521）：配一家、贴 key、测一次。
 *
 * # 它不讲 MCP
 *
 * 底下确实走 MCP 协议（复用 D505–D509 那套客户端），但用户不需要知道：
 * 这里只有"哪一家 / 地址 / key / 搜几条 / 要不要抓正文"。
 * MCP 那一页保持一张白纸——那是给想自己搭服务器的人用的（用户 2026-12-06 要求）。
 *
 * # 什么时候会搜
 *
 * - 模型**能**自己调工具：搜索作为 `mcp__web__<对面工具>` 并进这一轮的工具表，
 *   模型觉得需要就搜，不需要就不搜。这里显示"它自己会搜"。
 * - 模型**不能**调工具：那就由我们替它搜——发送前搜一次，把结果按**正常的工具块**存进
 *   会话（与支持工具时一模一样），只在请求时转成它能读的文本。开关见 [TOGGLE_EVERY]。
 *
 * 两种情况的共同点：搜到的东西**看得见**（工具卡 / 那一条工具结果），不是偷偷塞进上下文的。
 */
private const val TOGGLE_EVERY = "每次发消息前先搜一次（模型不能自己调工具时用）"

@Composable
internal fun SearchPanel(
    /** 这个模型能不能自己调工具。`null` = 不知道，按"能"处理（与 core 同一套判据）。 */
    toolsCapable: Boolean,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val saved = remember { SearchRepository.load(context) }
    var hasKey by remember { mutableStateOf(SearchRepository.key(context).isNotBlank()) }
    var providerId by remember { mutableStateOf(saved?.provider ?: "tavily") }
    val provider = SearchProviders.find(providerId) ?: SearchProviders.all.first()
    var url by remember(providerId) { mutableStateOf(saved?.takeIf { it.provider == providerId }?.url ?: provider.url) }
    var key by remember(providerId) { mutableStateOf("") }
    var count by remember { mutableStateOf(saved?.count ?: SearchRequest.DEFAULT_COUNT) }
    var fetch by remember { mutableStateOf(saved?.fetch ?: false) }
    var reveal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun currentSettings(): SearchSettings = (saved ?: SearchSettings()).copy(
        provider = provider.id,
        url = url.trim(),
        count = count,
        fetch = fetch,
        everyTurn = saved?.everyTurn ?: false,
    )

    /** 存下来（key 一起）。地址与 key 的毛病先拦一道，别把一份用不了的东西写进去。 */
    fun persist(): Result<SearchSettings> {
        SearchProviders.urlProblem(url)?.let { return Result.failure(IllegalStateException(it)) }
        // key 是**这次新填的**才校验；已经存过、这次没动它就用旧的。
        val effectiveKey = if (key.isNotBlank()) key else SearchRepository.key(context)
        SearchProviders.keyProblem(effectiveKey)?.let { return Result.failure(IllegalStateException(it)) }
        if (key.isNotBlank()) {
            SearchRepository.saveKey(context, key).onFailure {
                return Result.failure(IllegalStateException("key 没存进 vault：${it.message}"))
            }
            hasKey = true
        }
        val settings = currentSettings()
        SearchRepository.save(context, settings)
        onChanged()
        return Result.success(settings)
    }

    fun test() {
        if (busy) return
        busy = true
        notice = "正在连 ${provider.name}…"
        scope.launch {
            val prepared = persist()
            val settings = prepared.getOrElse {
                busy = false
                notice = it.message
                return@launch
            }
            val keyNow = SearchRepository.key(context)
            val probed = SearchRepository.probe(context, settings, keyNow)
            val ready = probed.getOrElse {
                busy = false
                onChanged()
                notice = "没连上：${it.message.orEmpty().ifBlank { "原因没记下来" }}"
                return@launch
            }
            val answer = SearchRepository.search(
                context,
                SearchRequest(query = "今天有什么新闻", count = count, fetch = fetch),
            )
            busy = false
            onChanged()
            answer.fold(
                onSuccess = { result ->
                    notice = "已连上 ${ready.providerName} · ${ready.tools.size} 个工具 · " +
                        "用 ${ready.tool}（${result.ms} ms）\n" + result.text.take(400)
                },
                onFailure = { failure ->
                    notice = "连上了，但搜不动：${failure.message}（工具 ${ready.tool}）"
                },
            )
        }
    }

    OverlayCardBox(onDismiss = onDismiss) {
        Text(
            text = "网络搜索",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = if (toolsCapable) {
                "配好之后模型会自己决定什么时候搜——它调的是对面的搜索工具，结果按正常的工具块进会话。"
            } else {
                "这个模型不能自己调工具：开关打开后，每次发消息前先替你搜一次，" +
                    "结果同样按工具块存进会话，只在发请求时转成它能读的文字。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 430.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchProviders.all.forEach { item ->
                    SearchChip(
                        label = item.name,
                        selected = item.id == provider.id,
                        onClick = {
                            providerId = item.id
                            notice = null
                        },
                    )
                }
            }

            Text(
                text = provider.note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )

            Label("地址")
            Field(value = url, onValue = { url = it })

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "key（走 ${provider.headerName}）" +
                        if (hasKey && key.isBlank()) " · 已经存过，不填就沿用" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (reveal) "隐藏" else "显示",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { reveal = !reveal }
                        .padding(start = 8.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                )
            }
            Field(value = key, onValue = { key = it }, masked = !reveal)

            Label("一次搜几条（模型没指定时用它）")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(3, 5, 10, 20).forEach { value ->
                    SearchChip(
                        label = "$value 条",
                        selected = count == value,
                        onClick = { count = value },
                    )
                }
            }

            Label("默认参数")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SearchChip(
                    label = if (fetch) "抓正文：开" else "抓正文：关",
                    selected = fetch,
                    onClick = { fetch = !fetch },
                )

            }
            Text(
                text = if (toolsCapable) {
                    "抓正文＝让对面把网页内容一起带回来（更慢、更贵，但答得准）。"
                } else {
                    // 不摆一个还不知道什么时候生效的开关。这一句是实话：文本工具协议还没接。
                    "$TOGGLE_EVERY——这一版还没接：这个模型现在不会自己搜（下一步是让工具说明进提示词、" +
                        "请求里去掉 tools 字段）。抓正文＝让对面把网页内容一起带回来。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            val savedLine = saved?.let { previous ->
                when {
                    previous.lastOk == true -> "上次连上了：${previous.tools.size} 个工具"
                    previous.lastOk == false ->
                        "上次没连上：${previous.lastError.ifBlank { "原因没记下来" }}"
                    else -> "还没连过"
                }
            }
            val line = notice ?: savedLine
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (notice != null && notice!!.startsWith("已连上")) {
                        MaterialTheme.colorScheme.primary
                    } else if (notice != null && !notice!!.startsWith("正在")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (saved != null) {
                Text(
                    text = "清掉",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .clickable {
                            SearchRepository.clear(context)
                            onChanged()
                            onDismiss()
                        }
                        .padding(vertical = 6.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            DialogPill(label = "关闭", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            DialogPill(
                label = if (busy) "连接中…" else "测一下",
                primary = true,
                enabled = !busy,
                onClick = { test() },
            )
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 12.dp),
    )
}

@Composable
private fun SearchChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** 一行输入框。`masked` 时画成圆点——key 在屏幕上不该一直明摆着。 */
@Composable
private fun Field(
    value: String,
    onValue: (String) -> Unit,
    masked: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onValue,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (masked) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 搜索那一格旁边的一句话：配了谁、模型怎么用。
 *
 * `null` = 还没配。摆在这儿而不是散在别处，是因为用户看完这一句就该知道"下一步做什么"。
 */
internal fun searchSummary(context: Context): String? {
    val settings = SearchRepository.load(context) ?: return null
    if (!SearchRepository.configured(context)) return null
    val tools = if (settings.tools.isEmpty()) "还没连过" else "${settings.tools.size} 个工具"
    return "${settings.providerName} · $tools"
}

/** 小圆点：配好了是主色，没配是灰的。给那颗放大镜用。 */
@Composable
internal fun SearchDot(ready: Boolean) {
    Box(
        modifier = Modifier
            .size(6.dp)
            .background(
                if (ready) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                },
                CircleShape,
            ),
    )
}