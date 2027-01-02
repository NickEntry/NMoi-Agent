package com.nmoi.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * tokenizer 词表（D438）：一列条目，**顺序就是优先级**。
 *
 * 用户 2026-11-26 的原话：
 * 「能新建项，然后配置每一项的名称、模型匹配关键词/正则、然后导入 tokenizer.json」
 * 「必须要有关键词/正则，且必须有 tokenizer.json，条目才能成功创建，然后可以编辑和删除条目，
 *   有适配的 tokenizer.json 的就用，按照条目排序来决定匹配的优先级，最上方的条目最先匹配，
 *   内置 tokenizer.json 是作为没有命中规则下的默认回退的 token 计算用的」
 *
 * # 从导入到生效
 *
 * 顺序即优先级：从上往下第一条命中的用它；一个都没命中时用**随包带的那份**
 * ——`DeepSeek-V4.1-Flash-1017` 的 `tokenizer.json`（128k 词表，MIT，D496）。
 * 只有它都读不出来（assets 没打进来 / 拷不出来）才退 tiktoken（o200k，L1）。
 *
 * 命中之后这个数是真的在用的：`turn_run` / `regenerate_turn` / `context_breakdown`
 * 都递词表进去（D493），压缩的切点与判据也走同一个估算器（D494）。
 * 往这一页加"导了也还没生效"之类的话之前先跑一遍链路——它现在会生效。
 *
 * # 顺序怎么改
 *
 * 先给**上移 / 下移**两个动作（行尾那两个箭头）。拖拽排序要跟横滑、长按抢手势，
 * 值得单独一轮；而"顺序就是优先级"这件事，两个箭头已经能表达清楚。
 */
@Composable
internal fun TokenizerProfilesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var profiles by remember { mutableStateOf(emptyList<TokenizerProfile>()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TokenizerProfile?>(null) }
    var creating by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<TokenizerProfile?>(null) }

    fun reload() {
        profiles = TokenizerProfileStore.load(context)
    }

    LaunchedEffect(Unit) {
        reload()
        PageReady.notifyReadyAfterFrame()
    }

    /** 写索引；成功才换界面上的那一份（S3 剩处 / D650）。返回是否成功。 */
    fun persist(next: List<TokenizerProfile>): Boolean {
        return TokenizerProfileStore.save(context, next).fold(
            onSuccess = {
                profiles = next
                true
            },
            onFailure = {
                notice = "没存下来：${it.message}"
                false
            },
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = "tokenizer 词表",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = if (profiles.isEmpty()) "还没有条目：全部模型用内置那份" else "${profiles.size} 条 · 上方的先匹配",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "新建",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(enabled = !busy) { creating = true }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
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
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (profiles.isEmpty()) {
                    Text(
                        text = "没有条目时，所有模型都用内置那份词表算。加一条就能让某一类模型用上它自己的词表。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                profiles.forEachIndexed { index, profile ->
                    ProfileCard(
                        profile = profile,
                        first = index == 0,
                        last = index == profiles.lastIndex,
                        onUp = { persist(TokenizerProfileStore.move(profiles, profile.id, up = true)) },
                        onDown = { persist(TokenizerProfileStore.move(profiles, profile.id, up = false)) },
                        onEdit = { editing = profile },
                        onDelete = { confirmDelete = profile },
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "没命中任何条目时，用随包带的 DeepSeek-V4.1-Flash-1017 词表兜底" +
                        "（128k 词表 · MIT · 不进你的条目列表，也删不掉）。\n" +
                        "命中条目之后，请求、上下文面板、压缩的切点都按那一份词表算。" +
                        "词表算出来的数一律标「预估」；端点回了 usage 的标「实际」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (creating || editing != null) {
        ProfileEditor(
            existing = editing,
            onDismiss = {
                creating = false
                editing = null
            },
            onSave = { draft, stream, name ->
                scope.launch {
                    busy = true
                    val id = draft.id
                    val imported = if (stream != null) {
                        withContext(Dispatchers.IO) {
                            stream.use { TokenizerProfileStore.importStream(context, id, it, name) }
                        }
                    } else {
                        Result.success(draft.bytes)
                    }
                    busy = false
                    imported.fold(
                        onSuccess = { size ->
                            val saved = draft.copy(bytes = size, importedAt = draft.importedAt)
                            val next = if (editing == null) profiles + saved else {
                                profiles.map { if (it.id == saved.id) saved else it }
                            }
                            // 先验后换索引（S3）：索引写失败时**不关编辑器、不报成功**，旧的那份还在。
                            if (persist(next)) {
                                notice = if (editing == null) "已加一条「${saved.name}」" else "已更新「${saved.name}」"
                                creating = false
                                editing = null
                            } else {
                                notice = "词表导进来了，但索引没写成：${notice ?: "存储写不了"}；旧的那份还在"
                            }
                        },
                        onFailure = { notice = "词表没导进来：${it.message}" },
                    )
                }
            },
        )
    }

    val doomed = confirmDelete
    if (doomed != null) {
        ConfirmDialog(
            title = "删掉「${doomed.name}」？",
            detail = "它导进来的词表文件也会一起删掉（${formatBytes(doomed.bytes)}）。" +
                "之后这一类模型会退回内置那份词表。",
            confirmLabel = "删除",
            onCancel = { confirmDelete = null },
            onConfirm = {
                confirmDelete = null
                scope.launch {
                    TokenizerProfileStore.delete(context, doomed.id).fold(
                        onSuccess = {
                            reload()
                            notice = "已删掉「${doomed.name}」"
                        },
                        onFailure = { notice = "删除失败：${it.message}" },
                    )
                }
            },
        )
    }
}

/** 一条件目：名字 + 规则 + 词表（大小 · 加载时间）+ 四个动作。 */
@Composable
private fun ProfileCard(
    profile: TokenizerProfile,
    first: Boolean,
    last: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val broken = !profile.usable
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            append(if (profile.matchType == TokenizerMatch.Regex) "正则 " else "关键词 ")
                            append(profile.matchValue)
                            append(" · ")
                            append(
                                if (profile.bytes > 0) {
                                    "${formatBytes(profile.bytes)} · 加载于 ${stamp(profile.importedAt)}"
                                } else {
                                    "词表不见了"
                                },
                            )
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (broken) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 上移 / 下移：顺序就是优先级，所以这两个动作是语义动作，不是装饰。
                SmallText("上移", enabled = !first, onClick = onUp)
                SmallText("下移", enabled = !last, onClick = onDown)
                Spacer(Modifier.weight(1f))
                SmallText("编辑", onClick = onEdit)
                SmallText("删除", danger = true, onClick = onDelete)
            }
        }
    }
}

@Composable
private fun SmallText(
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = when {
            !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
            danger -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.primary
        },
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
    )
}

/** `2026-11-26 22:41`。用户要能凭这个认出"我导的是不是那一份"。 */
private fun stamp(millis: Long): String {
    if (millis <= 0L) return "未知时间"
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

/**
 * 新建 / 编辑一条。
 *
 * **两道门槛都是硬的**：名字、规则、词表缺一条，右上角那颗「保存」就是灰的，
 * 并且下面写着缺什么。用户的原话是"条目才能成功创建"——不是"建了之后再补"。
 */
@Composable
private fun ProfileEditor(
    existing: TokenizerProfile?,
    onDismiss: () -> Unit,
    /** `stream` 非 null = 这次选了新词表（保存时流式导入）；null = 沿用旧的。 */
    onSave: (TokenizerProfile, java.io.InputStream?, String) -> Unit,
) {
    val context = LocalContext.current
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var type by remember { mutableStateOf(existing?.matchType ?: TokenizerMatch.Keyword) }
    var rule by remember { mutableStateOf(existing?.matchValue.orEmpty()) }
    /**
     * 这一次选的词表（S3 剩处 / D650）：只持有一个打开的流 + 文件名，**不把整份读进 Compose 状态**。
     * 真正落盘在保存时由 `importStream` 分块复制；超上限在那里当场停。
     */
    var pickedStream by remember { mutableStateOf<java.io.InputStream?>(null) }
    var pickedName by remember { mutableStateOf<String?>(null) }
    var pickedSize by remember { mutableStateOf<Long?>(null) }
    var picking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 面板关掉时把没交出去的流关掉（谁持有谁清）。
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { runCatching { pickedStream?.close() } }
    }

    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        picking = true
        error = null
        runCatching {
            // 只开流 + 问大小（ContentResolver 的 OpenableColumns）；不读字节。
            val resolver = context.contentResolver
            val size = resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null
                    } else {
                        null
                    }
                }
            val stream = resolver.openInputStream(uri) ?: error("打不开这个文件")
            stream to size
        }.fold(
            onSuccess = { (stream, size) ->
                runCatching { pickedStream?.close() }
                pickedStream = stream
                pickedSize = size
                pickedName = uri.lastPathSegment?.substringAfterLast('/') ?: "tokenizer.json"
                error = if (size != null && size > TokenizerProfiles.MAX_BYTES) {
                    "这份文件 ${size / (1024 * 1024)} MB，超过 ${TokenizerProfiles.MAX_BYTES / (1024 * 1024)} MB 上限"
                } else {
                    null
                }
            },
            onFailure = { error = "读不出来：${it.message}" },
        )
        picking = false
    }

    val ruleProblem = TokenizerProfiles.missingRule(name, rule, type)
    val vocabProblem = TokenizerProfiles.missingVocabulary(
        bytes = pickedSize ?: pickedStream?.let { 1L } ?: existing?.bytes ?: 0L,
        importedAt = if (pickedStream != null) 1L else existing?.importedAt ?: 0L,
    )

    SheetFrame(title = if (existing == null) "新建词表条目" else "编辑词表条目", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp),
        ) {
            Text("名字", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SettingField(
                value = name,
                onChange = { name = it.take(TokenizerProfiles.MAX_NAME) },
                placeholder = "例如：Qwen2.5",
                modifier = Modifier.padding(top = 6.dp),
            )

            Text(
                text = "怎么匹配模型",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 14.dp),
            )
            Row(modifier = Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingChip("关键词", selected = type == TokenizerMatch.Keyword) {
                    type = TokenizerMatch.Keyword
                }
                SettingChip("正则", selected = type == TokenizerMatch.Regex) {
                    type = TokenizerMatch.Regex
                }
            }
            SettingField(
                value = rule,
                onChange = { rule = it },
                placeholder = if (type == TokenizerMatch.Regex) "例如：^qwen2\\.5" else "例如：qwen",
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = "比的是模型 id（不区分大小写）。带供应商前缀时两边都试：`p1/qwen2.5` 也能命中 `qwen`。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            Text(
                text = "tokenizer.json",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 14.dp),
            )
            val have = pickedSize ?: pickedStream?.let { 1L } ?: existing?.bytes ?: 0L
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = ActionIcons.FileUp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = when {
                            picking -> "正在选文件…"
                            pickedName != null -> if (pickedSize != null) {
                                "$pickedName · ${formatBytes(pickedSize!!)}（还没保存）"
                            } else {
                                "$pickedName（大小未知 · 还没保存）"
                            }
                            have > 0 -> "${formatBytes(have)} · 加载于 ${stamp(existing?.importedAt ?: 0L)}"
                            else -> "还没选文件"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f).padding(start = 10.dp),
                    )
                    SmallText("选文件") { pickFile.launch("application/json") }
                }
            }
            Text(
                text = "上限 ${TokenizerProfiles.MAX_BYTES / (1024 * 1024)} MB；" +
                    "必须是真的 HuggingFace tokenizer.json（有 model 段、能真切出 token）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            val problem = ruleProblem ?: vocabProblem ?: error
            if (problem != null) {
                Text(
                    text = problem,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                if (problem != null) {
                    // 两条门槛没过时不给按：用户要的是"必须……才能成功创建"。
                    Text(
                        text = "还差一步",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else {
                    ChipButton("保存", primary = true) {
                        val draft = TokenizerProfile(
                            id = existing?.id ?: TokenizerProfileStore.newId(),
                            name = name.trim(),
                            matchType = type,
                            matchValue = rule.trim(),
                            bytes = have,
                            importedAt = if (pickedStream != null) System.currentTimeMillis()
                            else existing?.importedAt ?: 0L,
                            source = pickedName?.let { "file:$it" } ?: existing?.source.orEmpty(),
                        )
                        val stream = pickedStream
                        pickedStream = null
                        onSave(draft, stream, pickedName ?: "tokenizer.json")
                    }
                }
            }
        }
    }
}
