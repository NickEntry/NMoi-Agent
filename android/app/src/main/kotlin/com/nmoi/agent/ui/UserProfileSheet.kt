package com.nmoi.agent.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「我」这一层（D515）：改名字、换头像、去掉头像。
 *
 * 抽屉顶上那一行点了进这里——从前它只弹一句"编辑用户名字/头像待接"，
 * 而那句话背后的两样东西（名字、头像）现在都有了。这一层就是它们的入口。
 *
 * # 为什么头像不选完立刻换
 *
 * 选图只是"我打算用这张"。真正落盘发生在**保存**那一刻：那样点「取消」什么都不动，
 * 与这一层其它动作一致（改名字也是保存才生效）。代价是选完到保存之间多一份内存里的字节，
 * 一张 256 px 的图，无所谓。
 */
@Composable
internal fun UserProfileSheet(onDismiss: () -> Unit, onSaved: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var text by remember { mutableStateOf(UserProfile.name(context)) }
    /** 刚选的新图（已缩好、已编码）；`null` = 不动头像。 */
    var picked by remember { mutableStateOf<AvatarStore.Encoded?>(null) }
    /** 保存时要**去掉**头像。与 [picked] 互斥：选了新图就不是"去掉"。 */
    var removeAvatar by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    val currentName = UserProfile.avatarFileName(context)
    val currentBitmap: Bitmap? = remember(currentName) { AvatarStore.bitmap(context, currentName) }
    val preview: Bitmap? = remember(picked) { picked?.let { AvatarStore.previewBitmap(it.bytes) } }

    // 显示的是"存下去之后会是什么样"：选了新图就是新的（**先压到 256 再给看**——
    // 原图直出的话用户看到的是那张，落盘的却是缩过的，两样东西）。
    val shown = preview ?: if (removeAvatar) null else currentBitmap

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        problem = null
        scope.launch {
            val packed = withContext(Dispatchers.IO) {
                runCatching {
                    val mime = context.contentResolver.getType(uri)
                    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("读不到这张图")
                    AvatarStore.encode(raw, mime).getOrThrow()
                }
            }
            busy = false
            packed.onSuccess {
                picked = it
                removeAvatar = false
            }.onFailure { problem = it.message ?: "这张图没读出来" }
        }
    }

    fun save() {
        if (busy) return
        busy = true
        problem = null
        val chosen = picked
        val removing = removeAvatar
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    when {
                        chosen != null -> AvatarStore.save(context, chosen).getOrThrow()
                        removing -> AvatarStore.clear(context)
                        else -> Unit
                    }
                }
            }
            busy = false
            result.onSuccess {
                val name = UserProfile.rename(context, text)
                onSaved(
                    when {
                        chosen != null -> "头像已换（名字：$name）"
                        removing -> "头像已去掉（名字：$name）"
                        else -> "名字已改：$name"
                    },
                )
            }.onFailure { problem = "没存上：${it.message}" }
        }
    }

    OverlayCardBox(onDismiss = onDismiss) {
        Text(
            text = "我",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (shown != null) {
                Image(
                    bitmap = shown.asImageBitmap(),
                    contentDescription = "头像预览",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(56.dp).clip(CircleShape),
                )
            } else {
                InitialDisc(letter = text.take(1), size = 56.dp, mine = true)
            }
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    text = when {
                        picked != null -> "已选新图，保存后生效"
                        removeAvatar -> "保存后会去掉头像"
                        currentBitmap != null -> "当前头像"
                        else -> "还没有头像：现在是首字圆标"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialogPill(
                        label = if (busy) "处理中…" else "选择图片",
                        enabled = !busy,
                        onClick = { picker.launch("image/*") },
                    )
                    if (shown != null) {
                        Spacer(Modifier.size(8.dp))
                        DialogPill(
                            label = "去掉",
                            enabled = !busy,
                            onClick = {
                                picked = null
                                removeAvatar = true
                                problem = null
                            },
                        )
                    }
                }
            }
        }

        Text(
            text = "名字",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 14.dp),
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        ) {
            BasicTextField(
                value = text,
                onValueChange = { text = it.take(UserProfile.MAX_NAME) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            )
        }
        Text(
            text = problem ?: "最多 ${UserProfile.MAX_NAME} 个字；清空会回到「${UserProfile.DEFAULT_NAME}」。" +
                "头像只存在这台设备上，不跟着库导出。",
            style = MaterialTheme.typography.labelSmall,
            color = if (problem != null) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(top = 8.dp),
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogPill(label = "取消", onClick = onDismiss)
            Spacer(Modifier.size(8.dp))
            DialogPill(label = "保存", primary = true, enabled = !busy, onClick = { save() })
        }
    }
}