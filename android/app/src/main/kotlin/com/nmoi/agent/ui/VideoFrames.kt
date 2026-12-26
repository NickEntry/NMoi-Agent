package com.nmoi.agent.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.File

/**
 * 视频抽帧（D529）：把一段视频按固定间隔抽成几张 JPEG，落在同一个目录里。
 *
 * # 为什么在 Kotlin 侧
 *
 * 解码器在平台这边（`MediaMetadataRetriever`）。core 里没有，也不该有——引一个 ffmpeg
 * 等于多一条 native 构建链，而 `notes/modality.md` §9.3 明确不做本地转码。
 *
 * # 为什么帧与视频同目录
 *
 * 帧名是 `<视频名>-f<序号>.jpg`，落在**视频所在的那个目录**（会话的 `images/`）。
 * 这样三件事同时成立：
 *
 * 1. 模型调 `Media-Frames` 时按 `/images/<视频名>` 找得到它，按 `/images/<帧名>` 找得到帧；
 * 2. 界面上"这一轮带了哪几张图"与磁盘上那份文件是同一批（铁律②：不得有不可见文件）；
 * 3. 删会话时整目录一起删，不会留下孤儿帧。
 *
 * # 两条边界
 *
 * - **只抽画面，不抽音轨**：音轨那条路是 `MediaExtractor` + 转写，是另一件事。
 * - 抽不到就说抽不到：纯音频文件、编码不支持、时长为 0——都返回 [FrameResult.Reason]，
 *   由调用方原样转述，不编一个"大约 6 帧"。
 */
internal object VideoFrames {

    /** 一张帧的宽上限。1280 够看清界面与人物，再大就是拿 token 换分辨率。 */
    const val MAX_WIDTH = 1280

    /** 一张帧的 JPEG 质量。0.8 是"看得清又不撑爆 5 MB"的那一档。 */
    const val QUALITY = 80

    /** 一次最多抽几帧（与 core 的 `media_frames::MAX_FRAMES` 同一个数）。 */
    const val MAX_FRAMES = 12

    /** 抽帧的结果。 */
    sealed class FrameResult {
        /** 抽出来了：帧文件 + 视频时长（毫秒，可能为 0——有些容器读不出来）。 */
        class Done(val frames: List<File>, val durationMs: Long) : FrameResult()

        /** 抽不出来，原因原样给人看。 */
        class Reason(val message: String) : FrameResult()
    }

    /** 帧名：`clip.mp4` → `clip-f01.jpg`。与 core 那边 `format!("{stem}-f{:02}.jpg")` 一致。 */
    fun frameName(video: String, index: Int): String {
        val stem = video.substringBeforeLast('.', video)
        return "$stem-f%02d.jpg".format(index + 1)
    }

    /**
     * 落到临时目录时用哪个文件名（D533）。
     *
     * 解码器靠**扩展名**判容器：`getFrameAtTime` 对一个叫 `video` 的文件会直接失败，
     * 所以名字里必须有扩展名。有就用，没有就按 mime 补一个。
     */
    fun localName(name: String, mime: String): String {
        val trimmed = name.trim().ifEmpty { "video" }
        if (trimmed.substringAfterLast('.', "").isNotEmpty()) return trimmed
        val extension = when {
            mime.contains("webm") -> "webm"
            mime.contains("quicktime") || mime.contains("mov") -> "mov"
            mime.contains("matroska") -> "mkv"
            mime.contains("3gpp") -> "3gp"
            else -> "mp4"
        }
        return "$trimmed.$extension"
    }

    /**
     * 按一份**时刻表**抽帧（D530）。时刻表由 core 那边算好递过来（`at` 那一列，单位秒），
     * 这里只负责"第几秒取一张、写成第几个文件"。
     *
     * 为什么时刻表在 core 算：两边各推一遍，迟早会在"第 3 帧是哪一秒"上分叉，
     * 而那种分叉在回执里看不出来——文件名对得上，时刻对不上。
     *
     * 已经存在的帧**不重抽**：同一段视频第二次调不该把同样的图再算一遍。
     */
    fun extractAt(video: File, seconds: List<Int>): FrameResult {
        if (!video.isFile) return FrameResult.Reason("读不到 ${video.name}")
        if (video.length() == 0L) return FrameResult.Reason("${video.name} 是空文件")
        if (seconds.isEmpty()) return FrameResult.Reason("没有要抽的时刻")
        val retriever = MediaMetadataRetriever()
        try {
            runCatching { retriever.setDataSource(video.absolutePath) }.onFailure {
                return FrameResult.Reason(
                    "${video.name} 打不开（${it.javaClass.simpleName}）：可能不是视频，或者这个编码这台机器解不了",
                )
            }
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) {
                return FrameResult.Reason("${video.name} 读不出时长——可能没有画面（纯音频？）或者容器不认")
            }
            val dir = video.parentFile ?: return FrameResult.Reason("${video.name} 没有所在目录")
            val out = ArrayList<File>()
            for ((index, second) in seconds.withIndex()) {
                val target = File(dir, frameName(video.name, index))
                if (target.isFile && target.length() > 0) {
                    out.add(target)
                    continue
                }
                // 点名的时刻落在片子之外：跳过，别拿最后一帧冒充。回执里会说"只抽到 N 张"。
                if (second.toLong() * 1000L >= durationMs) continue
                val bitmap = retriever.getFrameAtTime(
                    second.toLong() * 1000_000L, // API 要微秒
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                ) ?: continue
                val scaled = scaleTo(bitmap, MAX_WIDTH)
                val written = runCatching {
                    target.outputStream().use { stream ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, QUALITY, stream)
                    }
                }.getOrDefault(false)
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
                if (written && target.isFile && target.length() > 0) out.add(target)
            }
            if (out.isEmpty()) {
                return FrameResult.Reason(
                    "${video.name} 一帧也没取到：解码器可能不支持这个编码（试试换成 H.264 的 mp4），" +
                        "或者点名的时刻都在这段片子之外",
                )
            }
            return FrameResult.Done(out, durationMs)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * 老形状的入口（`every` 秒一张、最多 `count` 张）。**现在没人这么调了**——
     * `Media-Frames` 一定会递时刻表过来。留着是为了单测与"时刻表没到"的兜底，
     * 免得那种情况下抽帧整个不跑。
     */
    fun extract(video: File, every: Int = 10, count: Int = 6): FrameResult =
        extractAt(video, (0 until count.coerceIn(1, MAX_FRAMES)).map { it * every.coerceIn(1, 600) })

    /** 等比缩到宽 `maxWidth` 以内；本来就窄就原样返回（返回同一个对象，调用方别 recycle 两次）。 */
    private fun scaleTo(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val height = (bitmap.height.toLong() * maxWidth / bitmap.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, height, true)
    }

    /**
     * 扫掉某段视频留下的帧（用户把视频从上下文里移走时用）。
     *
     * 只删**自己的命名规则**下、且以这段视频名开头的那些：别把别人抽的帧一起扫掉。
     */
    fun sweep(dir: File, video: String): Int {
        val stem = video.substringBeforeLast('.', video)
        val prefix = "$stem-f"
        var removed = 0
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".jpg")) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    /** 时长的顺手一口：界面上要给芯片写"0:12"，不必再开一次解码器。 */
    fun durationOf(video: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            runCatching { retriever.setDataSource(video.absolutePath) }.isSuccess
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { retriever.release() }
        }
    }
}