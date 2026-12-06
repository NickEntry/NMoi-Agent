package com.nmoi.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把选中的消息画成一张图片（D517）。
 *
 * # 为什么是"自己画"，不是"截屏 / 抓 GraphicsLayer"
 *
 * 要分享的那几条**不一定在屏幕上**——它们在 `LazyColumn` 里，滚过去的早就被回收了。
 * 抓当前这一帧只能抓到看得见的那部分，滚出去的那几条就没了；而"先滚到开头、一屏屏截、
 * 再拼起来"这件事的失败方式全是静默的（拼缝、复制不全、截图期间用户滑了一下）。
 *
 * 所以这里用 `Canvas` + `StaticLayout` **按同一份结构重新画一遍**：内容来自 [ShareDoc]，
 * 与 Markdown 出口同源；画出来的东西与屏幕上长得像，但不是屏幕的拷贝。
 *
 * # 上限
 *
 * 一张图最多 [MAX_HEIGHT] 像素高（1080 × 6000 × 4 ≈ 26 MB，再高容易 OOM）。
 * 画不下的那几条**会写出来**（"还有 N 条没画进来"），不是悄悄丢掉——
 * 用户以为全带上了，发出去却少几条，比生成失败更糟。
 */
internal object ShareCard {

    /** 固定 1080 宽：微信/相册/任何聊天软件里都算清晰，也不至于大得传不动。 */
    const val WIDTH = 1080

    /** 高度上限。超过就截断，并在图上写清楚还差几条。 */
    const val MAX_HEIGHT = 6000

    private const val PAD = 56f
    private const val CARD_PAD = 32f
    private const val CARD_GAP = 22f
    private const val CARD_RADIUS = 26f
    private const val TITLE_SIZE = 40f
    private const val BODY_SIZE = 36f
    private const val NAME_SIZE = 28f
    private const val EXTRA_SIZE = 28f
    private const val DETAIL_SIZE = 24f
    private const val FOOTER_SIZE = 26f

    /** 正文行距倍数。缩放开的那一支要按它算"还剩几行"，所以它得是个常量。 */
    private const val BODY_LINE_SPACING = 1.35f

    /** 抬头与正文之间的间隔。 */
    private const val NAME_GAP = 8f

    /** 图片里用到的那几个色。由调用方从当前 `MaterialTheme.colorScheme` 取——
     *  自己猜一套的话，深色主题下导出的图会是浅色的，与用户看到的不是一回事。 */
    data class Colors(
        val background: Int,
        val card: Int,
        val ink: Int,
        val dim: Int,
        val accent: Int,
    )

    /**
     * 画一张。失败（OOM、没有内容）回一句人话，不是 `null`。
     *
     * 三块：会话标题在最上面、消息卡一张接一张、页脚写清"这是什么、什么时候、共几条"
     * （截断时再加上"还有 N 条没画进来"）。
     */
    fun render(
        sections: List<ShareSection>,
        title: String,
        subtitle: String,
        colors: Colors,
    ): Result<Bitmap> = runCatching {
        require(sections.isNotEmpty()) { "没有可画的消息" }
        val paints = Paints(colors)
        val inner = (WIDTH - PAD * 2).toInt()
        val titleLayout = layoutOf(title.ifBlank { "对话" }, paints.title, inner.toFloat())
        val cardWidth = WIDTH - PAD * 2 - CARD_PAD * 2

        val drawn = ArrayList<Card>()
        // 页脚要占的那一块先扣掉：最后一条卡贴到底、页脚被挤出去，看着像被裁了。
        val cap = MAX_HEIGHT - TITLE_RESERVE
        var cursor = PAD + titleLayout.height + CARD_GAP
        var dropped = 0
        for (section in sections) {
            val card = cardOf(section, paints, cardWidth.toFloat())
            if (cursor + card.height + CARD_GAP <= cap) {
                drawn.add(card)
                cursor += card.height + CARD_GAP
                continue
            }
            // 装不下。**第一张也走这一支**：一条很长的回答不该导出一张只有标题的空图。
            // 还剩下多少行就画多少行，末尾让 `StaticLayout` 打省略号，再加一句说明。
            val nameLine = paints.name.descent() - paints.name.ascent()
            val room = cap - cursor - CARD_PAD * 2 - nameLine - NAME_GAP - NAME_GAP
            val lines = (room / (BODY_SIZE * BODY_LINE_SPACING)).toInt()
            if (lines >= 2) {
                drawn.add(
                    cardOf(
                        // 思考与工具在这一支里不画：已经在截正文了，再塞几段只会把卡片顶出上限。
                        section.copy(extras = emptyList(), details = null),
                        paints,
                        cardWidth.toFloat(),
                        bodyMaxLines = lines,
                        note = "（这一段太长，图上只画了开头）",
                    ),
                )
            }
            dropped = sections.size - drawn.size
            break
        }

        val footerText = buildString {
            append(subtitle)
            if (dropped > 0) append(" · 还有 $dropped 条没画进来（一张图最多这么高）")
        }
        val footerLayout = layoutOf(footerText, paints.footer, inner.toFloat())
        val total = cursor + footerLayout.height + PAD

        val bitmap = Bitmap.createBitmap(WIDTH, total.toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(colors.background)

        canvas.drawLayout(titleLayout, PAD, PAD)
        var y = PAD + titleLayout.height + CARD_GAP
        for (card in drawn) {
            canvas.drawRoundRect(
                RectF(PAD, y, WIDTH - PAD, y + card.height),
                CARD_RADIUS,
                CARD_RADIUS,
                paints.cardFill,
            )
            var lineY = y + CARD_PAD
            for (piece in card.pieces) {
                lineY += piece.gapBefore
                piece.draw(canvas, PAD + CARD_PAD, lineY)
                lineY += piece.height
            }
            y += card.height + CARD_GAP
        }

        canvas.drawLayout(footerLayout, PAD, y)
        bitmap
    }

    /** 标题那一块最多占多少：标题 + 与第一张卡的间隔 + 底部留白。 */
    private const val TITLE_RESERVE = 200f

    private fun Canvas.drawLayout(layout: StaticLayout, x: Float, y: Float) {
        save()
        translate(x, y)
        layout.draw(this)
        restore()
    }

    /**
     * 落盘到 `cacheDir/share/`，返回那个文件。
     *
     * 放 cache 而不是 files：这是"发出去就完了"的中间产物，不是用户的文件。
     * 顺手扫掉旧的（最多留 [KEEP_FILES] 份）：分享面板点十次就是十张 1080 宽的 PNG。
     */
    fun save(context: Context, bitmap: Bitmap): Result<File> = runCatching {
        val dir = File(context.cacheDir, "share")
        if (!dir.isDirectory && !dir.mkdirs()) error("建不了分享目录：${dir.absolutePath}")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "nmoi-share-$stamp.png")
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) error("这张图压不出来")
        file.writeBytes(out.toByteArray())
        if (file.length() == 0L) {
            file.delete()
            error("写下去是空的：${file.absolutePath}")
        }
        sweep(dir)
        file
    }

    private const val KEEP_FILES = 3

    private fun sweep(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.startsWith("nmoi-share-") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        files.drop(KEEP_FILES).forEach { it.delete() }
    }

    /** 一段能画的东西：一行文字，或者一个排好版的块。 */
    private class Piece(
        val paint: TextPaint,
        val text: String? = null,
        val layout: StaticLayout? = null,
        val gapBefore: Float = 0f,
    ) {
        val height: Float
            get() = layout?.height?.toFloat() ?: (paint.descent() - paint.ascent())

        fun draw(canvas: Canvas, x: Float, y: Float) {
            val block = layout
            if (block == null) {
                canvas.drawText(text.orEmpty(), x, y - paint.ascent(), paint)
            } else {
                canvas.save()
                canvas.translate(x, y)
                block.draw(canvas)
                canvas.restore()
            }
        }
    }

    private class Card(val pieces: List<Piece>) {
        /** 卡片的高度 = 内边距 + 每块的高度与间隔 + 内边距。**只有这一处算**，
         *  画的时候也照它走，免得"量的和画的不一样"（那会是最后一行被裁掉）。 */
        val height: Float
            get() = CARD_PAD * 2 + pieces.sumOf { (it.gapBefore + it.height).toDouble() }.toFloat()
    }

    private fun cardOf(
        section: ShareSection,
        paints: Paints,
        width: Float,
        bodyMaxLines: Int = Int.MAX_VALUE,
        note: String? = null,
    ): Card {
        val pieces = ArrayList<Piece>()
        pieces.add(Piece(paint = paints.name, text = section.title))
        pieces.add(
            Piece(
                paint = paints.body,
                layout = layoutOf(section.body, paints.body, width, bodyMaxLines),
                gapBefore = NAME_GAP,
            ),
        )
        note?.let { pieces.add(Piece(paint = paints.detail, text = it, gapBefore = 10f)) }
        section.extras.forEach { extra ->
            pieces.add(Piece(paint = paints.extra, text = "· ${extra.label}", gapBefore = 14f))
            pieces.add(
                Piece(
                    paint = paints.extra,
                    layout = layoutOf(extra.body, paints.extra, width),
                    gapBefore = 4f,
                ),
            )
        }
        section.details?.let { details ->
            pieces.add(
                Piece(
                    paint = paints.detail,
                    layout = layoutOf(details, paints.detail, width),
                    gapBefore = 14f,
                ),
            )
        }
        return Card(pieces)
    }

    private fun layoutOf(
        text: String,
        paint: TextPaint,
        width: Float,
        maxLines: Int = Int.MAX_VALUE,
    ): StaticLayout {
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.toInt())
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            // 1.35 倍行距：中文小字行距太紧会糊成一片（界面上气泡里也是这个感觉）。
            .setLineSpacing(0f, BODY_LINE_SPACING)
            .setIncludePad(false)
        if (maxLines != Int.MAX_VALUE) {
            builder.setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }

    private class Paints(colors: Colors) {
        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.card }

        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.ink
            textSize = TITLE_SIZE
            typeface = Typeface.DEFAULT_BOLD
        }

        val name = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.accent
            textSize = NAME_SIZE
            typeface = Typeface.DEFAULT_BOLD
        }

        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.ink
            textSize = BODY_SIZE
        }

        val extra = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.dim
            textSize = EXTRA_SIZE
        }

        val detail = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.dim
            textSize = DETAIL_SIZE
        }

        val footer = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.dim
            textSize = FOOTER_SIZE
        }
    }
}