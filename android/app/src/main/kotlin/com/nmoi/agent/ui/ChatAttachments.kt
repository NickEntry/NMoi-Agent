package com.nmoi.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.text.format.DateFormat
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.drawBehind
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.Alignment
import android.os.SystemClock
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.rotate
import androidx.core.content.ContextCompat
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import android.util.Base64
import kotlinx.coroutines.CancellationException
import com.nmoi.agent.ui.Files.ArchivedMarker
import com.nmoi.agent.ui.Files.FileIntents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 聊天页的附件与消息媒体组件（D602，GitHub issue #3 的最后一步的第一刀）。
 *
 * 从 ChatScreen.kt 搬出来的第一组：待发附件条、消息里的图与文件、图片尺寸框。
 * 它们只依赖同包的附件类型与 Compose，不碰会话状态——搬出来之后 ChatScreen 少 170 行，
 * 行为一个字没改。
 */
/**
 * 待发图片那排缩略图（D208）。
 *
 * 为什么画在输入框**上面**：那是"还没发出去"的东西，跟草稿同一个位置；
 * 塞进输入框里会被原生 `EditText` 盖住，画在下面又会被当成"已经发过"。
 */
/**
 * 待发的文件（D304）：一行小条，名字 + 大小 + 移除。
 *
 * 不画缩略图：文件里没有能画的东西。但"这一轮带了什么"必须看得见——它会被拼进正文，
 * 看不见就成了藏在别处的元数据。
 */
@Composable
internal fun PendingFileStrip(files: List<PendingFile>, onRemove: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        files.forEachIndexed { index, file ->
            Row(
                modifier = Modifier
                    .widthIn(max = 240.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
                    .padding(start = 10.dp, end = 0.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = ActionIcons.Paperclip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = file.sizeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconActionButton(
                    image = ActionIcons.Close,
                    description = "移除这个文件",
                    onClick = { onRemove(index) },
                    compact = true,
                )
            }
        }
    }
}

@Composable
internal fun PendingImageStrip(images: List<PendingImage>, onRemove: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        images.forEachIndexed { index, image ->
            Box {
                // 解码挪到后台（D625）：以前在组合里同步解，选一张大图就卡一下。
                val bitmap by produceState<Bitmap?>(initialValue = null, image) {
                    value = withContext(Dispatchers.Default) { image.bitmap(maxSide = 256) }
                }
                val preview = bitmap
                if (preview != null) {
                    Image(
                        bitmap = preview.asImageBitmap(),
                        contentDescription = "待发图片 $index",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                RoundedCornerShape(10.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("读不出", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 6.dp, y = (-6).dp)
                        .size(20.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .clickable { onRemove(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ActionIcons.Close,
                        contentDescription = "移除这张图",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}

/**
 * 消息气泡里的图片（D208）。
 *
 * 字节按 id 现取：一条消息可能带几张图，而首屏只画看得见的那几条。
 * 读不出来的**要说出来**——画一个空白框，用户会以为图被吞了。
 */
/**
 * 一张附件图在气泡里占多大：**等比塞进 240×200 的框**。
 *
 * 只给宽度上限是不够的——竖屏截图会按原始比例把高度顶到整屏（用户 2026-11-04 报的）。
 * 这里直接算出宽高，`ContentScale.Fit` 就不会再留黑边。
 */
private fun imageBox(bitmap: android.graphics.Bitmap): Pair<Dp, Dp> {
    val maxW = 240f
    val maxH = 200f
    if (bitmap.width <= 0 || bitmap.height <= 0) return maxW.dp to maxH.dp
    val ratio = bitmap.width.toFloat() / bitmap.height.toFloat()
    return if (ratio >= maxW / maxH) {
        maxW.dp to (maxW / ratio).dp
    } else {
        (maxH * ratio).dp to maxH.dp
    }
}

@Composable
internal fun MessageFiles(files: List<ChatFile>) {
    if (files.isEmpty()) return
    Column(
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (file in files) {
            Row(
                modifier = Modifier
                    .widthIn(max = 240.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(10.dp),
                    )
                    .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = ActionIcons.Paperclip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = fileSizeLabel(file.size) +
                            if (file.mime.isBlank()) "" else " · ${file.mime}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun fileSizeLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${(bytes / 1024.0 / 1024.0 * 10).toInt() / 10.0} MB"
}

@Composable
internal fun MessageImages(images: List<ChatImage>) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    val databasePath = remember(context) { ProviderRepository.databasePath(context) }
    // 照常读（D356）：用户明确不要"滑动期间先不出图"。扛帧率靠的是别的东西——
    // 一条消息**一次开库**读完整组图、按显示尺寸 720 px 取样解码、缓存 48 张。
    // 真正被 LazyColumn 挡住的只是"没进视野的那几条"，不是"正在滑的那几条"。
    val cached = remember(images) {
        images.map { image -> image to AttachmentStore.cached(image.id) }
    }
    val loaded by produceState(
        initialValue = cached.takeIf { rows -> rows.any { it.second != null } },
        images,
    ) {
        value = withContext(Dispatchers.IO) {
            val bitmaps = AttachmentStore.bitmaps(databasePath, images.map { it.id })
            images.map { image -> image to bitmaps[image.id] }
        }
    }
    val rows = loaded
    Column(
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (rows == null) {
            Text(
                text = "读图…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
            )
        } else {
            for ((image, bitmap) in rows) {
                if (bitmap != null) {
                    // 等比塞进一个框（用户 2026-11-04：太大，调小点）。
                    // 只给 `widthIn` 的话高度不设限——一张竖屏截图能占满整屏。
                    val box = imageBox(bitmap)
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "图片附件",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(width = box.first, height = box.second)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    Text(
                        text = "有一张图读不出来（${image.mime}，${image.size / 1024} KB）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

