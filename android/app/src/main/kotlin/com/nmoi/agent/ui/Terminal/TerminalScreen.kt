package com.nmoi.agent.ui.Terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nmoi.agent.ui.ActionIcons
import com.nmoi.agent.ui.BackButton
import com.nmoi.agent.ui.BlurOnLeaveApp
import com.nmoi.agent.ui.IconActionButton
import com.nmoi.agent.ui.MenuSheet
import com.nmoi.agent.ui.OnImeHidden
import com.nmoi.agent.ui.SheetItem

/**
 * 终端（D478）：**真 PTY + 画布网格**。
 *
 * 上一版（D395）是"命令回显式"：一行一条命令、输出追加到列表、提示符自己画。
 * 它跑不了 `read` / `sudo` / `vim` / `cd`——用户截图里 `read $i` 立刻返回就是这个。
 * 这一版把底座换成了 `forkpty`（D477），界面这一侧只负责两件事：
 *
 * 1. **解释字节流**（`VtParser`）并画成网格（`TerminalCanvas`）；
 * 2. **把键盘上的东西原样送进去**——没有"提交一条命令"这回事，`Enter` 就是 `\r`。
 *
 * # 输入为什么藏着一个 1dp 的输入框
 *
 * 自己接 `KeyEvent` 拿不到输入法的候选词与组合状态：拼音打到一半，你只看到字母
 * 在 shell 里跳。所以留一个 `BasicTextField` 在画布下面，靠它拿 IME，
 * 再把内容变化翻成字节写进 PTY。
 *
 * # 组合输入不能边打边写
 *
 * 拼音候选阶段 `composition` 非空，那时候写字节会把 shell 弄乱（半截拼音会被当成
 * 命令）。判据是：组合中**不写**，commit 之后才写。
 */
@Composable
internal fun TerminalScreen(
    workspaceId: String,
    workspacePath: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // 进页面：有会话就复用，没有才建（用户 2026-11-24 明确要求）。
    //
    // **建会话是副作用，不能写在 `remember { }` 里**：那是在组合阶段跑，组合被取消
    // 或者重跑一次就会多开一扇 PTY（表现是"进一次终端多一个 shell"）。
    // 所以先只算一个 id，真正的 `openOrCreate` 放进 `LaunchedEffect`。
    //
    // 初始行列数给一个保守值；真正的尺寸由画布第一帧回调过来。
    var activeId by remember(workspaceId) {
        mutableStateOf(TerminalSessions.existingId(workspaceId) ?: "")
    }
    LaunchedEffect(workspaceId) {
        val opened = TerminalSessions.openOrCreate(
            workspaceId = workspaceId,
            workspacePath = TerminalSessions.resolveCwd(workspacePath),
            target = ShellTargets.default(),
            cols = 40,
            rows = 20,
        )
        if (activeId.isEmpty()) activeId = opened.id
    }
    val session = TerminalSessions.sessions.firstOrNull { it.id == activeId }
    if (session == null) {
        // 第一帧还没有会话（`LaunchedEffect` 还没跑）：给一屏空的，别崩。
        TerminalPlaceholder(onBack = onBack)
        return
    }
    // 重画信号只在画布里读（见 `TerminalCanvas` 的 `revision` 参数）。

    var focused by remember { mutableStateOf(false) }
    var scrollback by remember(activeId) { mutableStateOf(0) }
    var modifiers by remember(activeId) { mutableStateOf<Set<TerminalKey>>(emptySet()) }
    var sessionSheet by remember { mutableStateOf(false) }
    var renameSheet by remember { mutableStateOf<TerminalSession?>(null) }
    var keysSheet by remember { mutableStateOf(false) }
    var notice by remember(activeId) { mutableStateOf<String?>(null) }
    // 布局只读一次：`SharedPreferences` 第一次读会碰磁盘，每次重组读一遍是在主线程上做 IO。
    // 改完布局那一页返回时 `keysSheet` 变 false，这个 key 会跟着重读一次。
    val layout = remember(keysSheet) { TerminalPrefs.layout(context) }

    LaunchedEffect(focused) {
        if (focused) keyboard?.show()
    }
    // 通知的同步在会话表里做（`TerminalSessions.attach`）：页面销毁之后 PTY 死了，
    // 也要把那颗通知收掉，而这一页的 `LaunchedEffect` 那时候已经不在了。
    LaunchedEffect(Unit) { TerminalSessions.attach(context.applicationContext) }
    BlurOnLeaveApp {
        focusManager.clearFocus()
        keyboard?.hide()
    }
    OnImeHidden { focusManager.clearFocus() }

    /** 发一段字节；没有接收方时说清。 */
    fun send(bytes: ByteArray?) {
        if (bytes == null || bytes.isEmpty()) return
        session.send(bytes)
    }

    fun press(key: TerminalKey) {
        if (key.isModifier) {
            modifiers = if (modifiers.contains(key)) modifiers - key else modifiers + key
            return
        }
        when (key) {
            TerminalKey.Copy -> {
                // 复制的是**当前屏**（不含历史）。历史要复制就先用 ↑ 翻上去，
                // 画布上看到的与复制到的是同一份——那是"所见即所得"。
                val text = session.copyText()
                if (text.isEmpty()) {
                    notice = "屏幕是空的，没有可复制的"
                } else {
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText("终端", text),
                    )
                    notice = "已复制当前屏 ${text.length} 个字符"
                }
                modifiers = emptySet()
                return
            }

            TerminalKey.Paste -> {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                val text = clipboard.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
                    .orEmpty()
                if (text.isEmpty()) {
                    notice = "剪贴板是空的"
                } else {
                    // 换行换成回车：贴进来的多行文本要逐行执行。
                    // 裸 LF 在 PTY 里只换行、不回行首，表现是斜着一路往右下走。
                    send(TerminalInput.bytesFor(text))
                    notice = "已粘贴 ${text.length} 个字符"
                }
                modifiers = emptySet()
                return
            }

            else -> Unit
        }
        send(TerminalKeys.bytesFor(key, modifiers))
        modifiers = emptySet()
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = session.title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                IconActionButton(
                    image = ActionIcons.Ellipsis,
                    description = "更多",
                    onClick = { sessionSheet = true },
                    compact = true,
                )
            }

            // 会话胶囊：一排，点切换，长按重命名。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(TerminalSessions.sessions.size) { index ->
                        val item = TerminalSessions.sessions[index]
                        SessionChip(
                            session = item,
                            active = item.id == activeId,
                            onClick = { activeId = item.id },
                            onLongPress = { renameSheet = item },
                        )
                    }
                }
                IconActionButton(
                    image = ActionIcons.Plus,
                    description = "新建会话",
                    onClick = {
                        val fresh = TerminalSessions.create(
                            workspaceId = workspaceId,
                            workspacePath = TerminalSessions.resolveCwd(workspacePath),
                            target = ShellTargets.default(),
                            cols = session.cols,
                            rows = session.rows,
                        )
                        activeId = fresh.id
                    },
                    compact = true,
                )
            }

            // 状态行：档位 + 死活 + 行列数。三个都要看得见——
            // 「跑着但没输出」与「进程已经退出」在画面上长得一样，这一行是唯一的分界。
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.clickable { sessionSheet = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(
                                    if (session.alive) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    RoundedCornerShape(999.dp),
                                ),
                        )
                        Text(
                            text = session.targetLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(start = 7.dp),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (session.alive) "${session.cols}×${session.rows}" else "已退出",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val stateLine = notice ?: session.notice
            if (stateLine != null) {
                Text(
                    text = stateLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }

            if (modifiers.isNotEmpty()) {
                Text(
                    text = modifiers.joinToString("+") { it.label } +
                        "+ ？  ·  敲一个字母发送，其他键取消",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }

            // 历史位置：翻上去时给一条"现在在哪"，否则用户不知道自己看的是哪一段。
            if (scrollback > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "历史 · 往上 $scrollback 行",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "回到最新",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { scrollback = 0 },
                    )
                }
            }

            // 终端正文：画布 + 藏在下面的输入框。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
            ) {
                TerminalCanvas(
                    terminal = session.terminal,
                    revision = { session.revision },
                    scrollback = scrollback,
                    cursorVisible = focused,
                    modifier = Modifier.fillMaxSize(),
                    onTap = {
                        focusRequester.requestFocus()
                        keyboard?.show()
                    },
                    onLongPress = { scrollback = 0 },
                    onGrid = { cols, rows -> session.resize(cols, rows) },
                )

                // 隐藏的输入框：拿 IME 与候选词。1dp、透明、不占位。
                var field by remember(activeId) { mutableStateOf(TextFieldValue("")) }
                BasicTextField(
                    value = field,
                    onValueChange = { next ->
                        val composition = next.composition
                        if (composition != null && !composition.collapsed) {
                            // 组合中（拼音候选阶段）：只更新，不写字节。
                            field = next
                            return@BasicTextField
                        }
                        val inserted = TerminalInput.diff(field.text, next.text)
                        field = TextFieldValue("", selection = TextRange(0))
                        if (inserted.isEmpty()) return@BasicTextField
                        if (modifiers.isNotEmpty()) {
                            if (TerminalKeys.isSingleLetter(inserted)) {
                                send(TerminalKeys.bytesForLetter(inserted[0], modifiers))
                            } else {
                                notice = "组合键只接单个字母，已取消"
                            }
                            modifiers = emptySet()
                            return@BasicTextField
                        }
                        send(TerminalInput.bytesFor(inserted))
                    },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 1.sp,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.None),
                    modifier = Modifier
                        .size(1.dp)
                        .focusRequester(focusRequester)
                        .onFocusChanged { focused = it.isFocused },
                )
            }

            KeyPad(
                rows = layout.first,
                columns = layout.second,
                modifiers = modifiers,
                onPress = ::press,
                onLongPressEmpty = { keysSheet = true },
            )

            // 系统键一排：退格、回车、翻历史。**不进可配的那两排**——
            // 它们每天都要用，配到哪一格都可能被换掉。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SystemKey("⌫", Modifier.weight(1f)) { send(byteArrayOf(0x7F)) }
                SystemKey("⏎", Modifier.weight(1f)) { send(byteArrayOf(0x0D)) }
                SystemKey("↑", Modifier.weight(1f)) {
                    scrollback = (scrollback + 1).coerceAtMost(session.historySize())
                }
                SystemKey("↓", Modifier.weight(1f)) {
                    scrollback = (scrollback - 1).coerceAtLeast(0)
                }
                SystemKey("⇤", Modifier.weight(1f)) { send(byteArrayOf(0x09)) }
            }
        }
    }

    if (sessionSheet) {
        MenuSheet(
            title = "终端",
            items = buildList {
                add(
                    SheetItem(
                        label = "按键布局",
                        icon = ActionIcons.Wrench,
                        onClick = {
                            sessionSheet = false
                            keysSheet = true
                        },
                    ),
                )
                add(
                    SheetItem(
                        label = "清屏",
                        icon = ActionIcons.RotateCcw,
                        onClick = {
                            sessionSheet = false
                            session.clearScreen()
                        },
                    ),
                )
                add(
                    SheetItem(
                        label = "重开这一条",
                        icon = ActionIcons.Plus,
                        onClick = {
                            sessionSheet = false
                            TerminalSessions.restart(session, ShellTargets.byLabel(session.targetLabel))
                        },
                    ),
                )
                add(
                    SheetItem(
                        label = "关闭全部会话",
                        icon = ActionIcons.Trash2,
                        onClick = {
                            sessionSheet = false
                            TerminalSessions.closeAll()
                            TerminalNotifications.sync(context)
                            onBack()
                        },
                    ),
                )
                for (candidate in ShellTargets.all) {
                    add(
                        SheetItem(
                            label = candidate.label,
                            value = if (candidate.label == session.targetLabel) "当前" else null,
                            hint = if (!candidate.available) candidate.unavailableReason else null,
                            onClick = if (!candidate.available) {
                                null
                            } else {
                                {
                                    sessionSheet = false
                                    TerminalSessions.restart(session, candidate)
                                }
                            },
                        ),
                    )
                }
            },
            onHint = { notice = it },
            onDismiss = { sessionSheet = false },
        )
    }

    renameSheet?.let { target ->
        com.nmoi.agent.ui.Files.NameInputSheet(
            title = "重命名会话",
            placeholder = target.title,
            initial = target.title,
            onCancel = { renameSheet = null },
            onSubmit = { name ->
                TerminalSessions.rename(target.id, name)
                renameSheet = null
            },
        )
    }

    if (keysSheet) {
        TerminalKeysSheet(
            onDismiss = { keysSheet = false },
            onSaved = { notice = "按键布局已保存" },
        )
    }
}

@Composable
private fun SessionChip(
    session: TerminalSession,
    active: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (active) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.pointerInput(session.id, active) {
            detectTapGestures(onTap = { onClick() }, onLongPress = { onLongPress() })
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        if (session.alive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                        RoundedCornerShape(999.dp),
                    ),
            )
            Text(
                text = session.title,
                style = MaterialTheme.typography.labelLarge,
                color = if (active) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

/**
 * 第一帧的占位（D478）。
 *
 * `LaunchedEffect` 要等首帧之后才跑，所以进这一页的第一帧上还没有会话。
 * 给一屏空的 + 返回键，比"白屏"或者"等 600 ms 转圈"诚实——它马上就没了。
 */
@Composable
private fun TerminalPlaceholder(onBack: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "终端",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
            )
        }
    }
}

/** 底栏键区（D397 / D478）：两排等宽键，列数可配。 */
@Composable
private fun KeyPad(
    rows: List<List<TerminalKey>>,
    columns: Int,
    modifiers: Set<TerminalKey>,
    onPress: (TerminalKey) -> Unit,
    onLongPressEmpty: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .pointerInput(Unit) { detectTapGestures(onLongPress = { onLongPressEmpty() }) },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (row in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (index in 0 until columns) {
                    val key = row.getOrNull(index)
                    Box(modifier = Modifier.weight(1f)) {
                        if (key != null) {
                            KeyCell(
                                key = key,
                                selected = modifiers.contains(key),
                                onClick = { onPress(key) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemKey(label: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.heightIn(min = 40.dp).clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun KeyCell(key: TerminalKey, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = key.label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
            )
        }
    }
}
