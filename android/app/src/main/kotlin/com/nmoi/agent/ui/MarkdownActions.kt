package com.nmoi.agent.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.nmoi.agent.ui.Files.FileIntents
import java.io.File
import kotlinx.coroutines.launch

/** 复制一段文本（表格原始 Markdown / 代码原文）。 */
internal fun copyMarkdownText(context: Context, label: String, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** 写一份临时文件（cacheDir/md-export/），交给 SAF 导出。 */
internal fun writeExportFile(context: Context, name: String, bytes: ByteArray): File {
    val dir = File(context.cacheDir, "md-export")
    if (!dir.isDirectory && !dir.mkdirs()) error("建不了导出目录：${dir.absolutePath}")
    val file = File(dir, name)
    file.writeBytes(bytes)
    if (file.length() == 0L && bytes.isNotEmpty()) error("写下去是空的：${file.absolutePath}")
    return file
}

/**
 * 导出一个临时文件到用户选的位置（SAF）。
 *
 * 返回的函数只管"启动选择器"，结果回来后在协程里写字节并回调提示。
 * 失败要说清是哪一步（选位置 / 写不进去），不能静默。
 */
@Composable
internal fun rememberFileExport(onNotice: (String) -> Unit): (File) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<File?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val target = result.data?.data
        val source = pending
        pending = null
        if (result.resultCode != Activity.RESULT_OK || target == null || source == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = runCatching {
                context.contentResolver.openOutputStream(target)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: error("那个位置写不进去（提供方没给流）")
            }
            outcome.fold(
                onSuccess = { onNotice("已导出 ${source.name}") },
                onFailure = { onNotice("导出失败：${it.message}") },
            )
        }
    }
    return { file ->
        pending = file
        launcher.launch(FileIntents.exportIntent(file))
    }
}

/** 块右上角的一颗动作图标（视觉 18dp、热区 40dp）。 */
@Composable
internal fun BlockActionButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * 把一张表格单独画成 PNG（D582）。
 *
 * 为什么用 `Canvas` + `StaticLayout` 重画，不抓屏幕：表格在横向滚动里，
 * 屏幕只看得见一部分；重画能拿到完整内容，也不依赖 Compose 的录制层。
 */
internal fun renderTableBitmap(
    table: MdTable,
    background: Int,
    card: Int,
    ink: Int,
    dim: Int,
    line: Int,
    density: Float,
): Bitmap {
    val pad = 18f * density
    val cellPadH = 12f * density
    val cellPadV = 9f * density
    val textPx = 14f * density
    val maxCol = 220f * density
    val minCol = 44f * density
    val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        textSize = textPx
        typeface = bold
    }
    val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        textSize = textPx
    }
    val cols = table.header.size.coerceAtLeast(1)
    val colWidths = FloatArray(cols) { minCol }

    fun layoutOf(text: String, paint: TextPaint, width: Float): StaticLayout {
        val safe = width.toInt().coerceAtLeast(1)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, safe)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.15f)
            .build()
    }

    fun measure(text: String, paint: TextPaint, col: Int) {
        val plain = plainInline(text)
        val probe = layoutOf(plain, paint, maxCol - cellPadH * 2)
        val width = (probe.width + cellPadH * 2).coerceIn(minCol, maxCol)
        if (width > colWidths[col]) colWidths[col] = width
    }

    table.header.forEachIndexed { i, cell -> if (i < cols) measure(cell, titlePaint, i) }
    table.rows.forEach { row -> row.forEachIndexed { i, cell -> if (i < cols) measure(cell, bodyPaint, i) } }

    class RowLayout(val layouts: List<StaticLayout>, val height: Float)

    fun buildRow(cells: List<String>, paint: TextPaint): RowLayout {
        val layouts = (0 until cols).map { i ->
            val text = plainInline(cells.getOrNull(i).orEmpty())
            layoutOf(text, paint, colWidths[i] - cellPadH * 2)
        }
        val height = layouts.maxOfOrNull { it.height.toFloat() } ?: 0f
        return RowLayout(layouts, height + cellPadV * 2)
    }

    val headerRow = buildRow(table.header, titlePaint)
    val bodyRows = table.rows.map { buildRow(it, bodyPaint) }
    val totalWidth = colWidths.sum() + pad * 2
    val totalHeight = headerRow.height + bodyRows.sumOf { it.height.toDouble() }.toFloat() + pad * 2
    val maxHeight = 6000f * density
    val scale = if (totalHeight > maxHeight) maxHeight / totalHeight else 1f
    val bitmap = Bitmap.createBitmap(
        (totalWidth * scale).toInt().coerceAtLeast(1),
        (totalHeight * scale).toInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val canvas = Canvas(bitmap)
    canvas.drawColor(background)
    canvas.scale(scale, scale)

    val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = card }
    canvas.drawRoundRect(RectF(0f, 0f, totalWidth, totalHeight), 10f * density, 10f * density, cardPaint)

    val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dim }
    headerPaint.alpha = 32
    canvas.drawRect(pad, pad, totalWidth - pad, pad + headerRow.height, headerPaint)

    val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = line
        strokeWidth = 1f * density
    }
    var y = pad
    canvas.drawLine(pad, y, totalWidth - pad, y, gridPaint)
    y += headerRow.height
    canvas.drawLine(pad, y, totalWidth - pad, y, gridPaint)
    bodyRows.forEach { row ->
        y += row.height
        canvas.drawLine(pad, y, totalWidth - pad, y, gridPaint)
    }
    var x = pad
    canvas.drawLine(x, pad, x, totalHeight - pad, gridPaint)
    colWidths.forEach { width ->
        x += width
        canvas.drawLine(x, pad, x, totalHeight - pad, gridPaint)
    }

    fun drawRow(row: RowLayout, top: Float) {
        var left = pad
        row.layouts.forEachIndexed { i, layout ->
            canvas.save()
            canvas.translate(left + cellPadH, top + cellPadV)
            layout.draw(canvas)
            canvas.restore()
            left += colWidths[i]
        }
    }
    drawRow(headerRow, pad)
    var top = pad + headerRow.height
    bodyRows.forEach { row ->
        drawRow(row, top)
        top += row.height
    }
    return bitmap
}
