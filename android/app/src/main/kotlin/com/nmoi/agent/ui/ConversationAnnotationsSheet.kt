package com.nmoi.agent.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「这一条会话的作者注释」（D554）：三态的界面。
 *
 * # 为什么入口在聊天页，不在助手编辑页
 *
 * 助手页那张卡改的是**助手级**的一份，新建的会话都从它复制。这一层是"就这一条不同"。
 * 两处都能改同一件事的时候，用户要能一眼分出改的是哪一级——所以标题写「这一条会话」，
 * 副标题写清现在是跟随还是单设。
 *
 * # 三态怎么摆
 *
 * 顶上那一行是**状态**，不是开关：
 *
 * - `跟随助手`：下面是助手那份的**只读预览**，改它要去助手页；
 * - `这一条单设`：下面是可编辑的一份，与助手那份无关；
 * - `这一条关掉`：下面还是可编辑的（内容留着），但请求里一个字都不带。
 *
 * 「关掉」不等于「回到跟随」，也不等于「删掉内容」：
 *
 * - 内容留着，用户随时能再打开，不必重打一遍；
 * - 文档留着（空的那一份），这样"关掉"与"从没设过"在库里分得开——
 *   前者是用户明确说过"这一条不要"，后者是"跟着助手走"。两件事在请求里长得一样
 *   （都是不发这一段），所以只能靠库里有没有那个 key 来区分。
 */
@Composable
internal fun ConversationAnnotationsSheet(
    sessionId: String?,
    databasePath: String,
    /** 助手那份，用来做「跟随」时的预览，也是「改这一条」时的起点。 */
    assistantAnnotations: Annotations,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()

    var source by remember(sessionId) {
        mutableStateOf<AnnotationsSource>(AnnotationsSource.Follow)
    }
    var loaded by remember(sessionId) { mutableStateOf(false) }
    var draft by remember(sessionId) { mutableStateOf(Annotations()) }
    /**
     * 有未落库的改动。
     *
     * 为什么需要这一位：`draft` 与库里那份相同时（比如从空助手那份抄过来，
     * 抄完还是空的），"按内容变化去存"就一次都不会触发——用户点完「改这一条」，
     * 重开面板又回到跟随。那不是"存了没生效"，是压根没存。所以三态切换时显式置脏。
     */
    var dirty by remember(sessionId) { mutableStateOf(false) }

    LaunchedEffect(sessionId) {
        val sid = sessionId
        if (sid.isNullOrBlank()) {
            loaded = true
            return@LaunchedEffect
        }
        val read = withContext(Dispatchers.IO) { ConversationAnnotations.load(databasePath, sid) }
        source = read
        draft = when (read) {
            AnnotationsSource.Follow -> assistantAnnotations
            is AnnotationsSource.Own -> read.annotations
        }
        dirty = false
        loaded = true
    }

    // 停手 300 ms 落一次（与助手编辑页同一个节奏）：这一页也没有「保存」按钮。
    // 只在 `Own` 且有改动时写——`Follow` 时下面那份是助手的，写它等于改错了一级。
    LaunchedEffect(draft, dirty, loaded) {
        val sid = sessionId
        if (!loaded || !dirty || sid.isNullOrBlank()) return@LaunchedEffect
        if (source !is AnnotationsSource.Own) return@LaunchedEffect
        delay(300)
        val next = draft
        withContext(Dispatchers.IO) { ConversationAnnotations.save(databasePath, sid, next) }
            .onSuccess { dirty = false }
            .onFailure { onNotice("存不进去：${it.message}") }
    }

    SheetFrame(title = "这一条会话的作者注释", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.78f).dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
        ) {
            Text(
                text = if (loaded) annotationsStateLabel(source) else "读…",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = when {
                    !loaded -> "正在读这一条会话的设置"
                    source is AnnotationsSource.Follow ->
                        "这一条跟着助手走：改助手那份，这一条也跟着变。"
                    (source as AnnotationsSource.Own).annotations.isSet ->
                        "这一条用自己的那一份，助手改了也不影响它。"
                    else ->
                        "这一条明确关掉了：请求里不带任何作者注释与示例消息，也不退回助手那份。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
            )

            if (loaded) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    if (source !is AnnotationsSource.Own) {
                        // 跟随 → 单设：把助手那份**抄过来**当起点，不是从空白开始。
                        // 从空白开始等于让用户重打一遍他已经写好的东西。
                        ChipButton("改这一条", primary = true) {
                            val sid = sessionId
                            if (sid.isNullOrBlank()) {
                                onNotice("这一条会话还没落库，先发一句话再改")
                            } else {
                                draft = assistantAnnotations
                                source = AnnotationsSource.Own(assistantAnnotations)
                                dirty = true
                            }
                        }
                    } else {
                        ChipButton("关掉（这一条不带）", primary = false) {
                            if (sessionId.isNullOrBlank()) return@ChipButton
                            // 关掉 = 内容清空但**文档留着**：清空是 core 与界面共同的"关"
                            // 判据（D547），文档留着才分得出"关掉"与"从没设过"。
                            draft = Annotations()
                            source = AnnotationsSource.Own(Annotations())
                            dirty = true
                            onNotice("这一条不再带作者注释")
                        }
                        Spacer(Modifier.width(8.dp))
                        ChipButton("回到跟随助手", primary = false) {
                            val sid = sessionId
                            if (sid.isNullOrBlank()) return@ChipButton
                            // 删整份文档 = 回到"从没设过"。与"关掉"是两件事，
                            // 所以两颗键分开摆，不合成一颗"清除"。
                            scope.launch(Dispatchers.IO) {
                                ConversationAnnotations.clear(databasePath, sid)
                                    .onSuccess {
                                        source = AnnotationsSource.Follow
                                        draft = assistantAnnotations
                                        dirty = false
                                        onNotice("这一条改回跟随助手")
                                    }
                                    .onFailure { onNotice("解除失败：${it.message}") }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))

                // 跟随的时候是**只读预览**：可编辑的话，用户在这里改完却发现没生效
                // （因为写的是助手那份、而这里没写库），那种"看着能改、其实改了别处"最坏。
                if (source is AnnotationsSource.Follow) {
                    AnnotationsCard(value = assistantAnnotations, onChange = {})
                    Text(
                        text = "上面是助手那份，这里只读。要改它去「助手 → 作者注释」。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else {
                    AnnotationsCard(
                        value = draft,
                        onChange = {
                            draft = it
                            dirty = true
                        },
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
