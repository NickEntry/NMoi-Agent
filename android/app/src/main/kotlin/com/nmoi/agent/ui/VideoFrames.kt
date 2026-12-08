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
     * 抽帧。`every` 秒一张、最多 `count` 张；已经存在的帧**不重抽**（同一段视频调两次
     * 不该把同样的图再算一遍）。
     *
     * 间隔的算法：从 0 秒开始，每 `every` 秒取一帧，直到片子结束或取满 `count`。
     * 取 0 秒是有意的——第一帧常常就是"这段视频是什么"的答案。
     */
    fun extract(
        video: File,
        every: Int = 10,
        count: Int = 6,
    ): FrameResult {
        if (!video.isFile) return FrameResult.Reason("读不到 ${video.name}")
        if (video.length() == 0L) return FrameResult.Reason("${video.name} 是空文件")
        val step = every.coerceIn(1, 600)
        val want = count.coerceIn(1, MAX_FRAMES)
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
            for (index in 0 until want) {
                val atMs = index.toLong() * step * 1000L
                if (atMs >= durationMs) break
                val target = File(dir, frameName(video.name, index))
                if (target.isFile && target.length() > 0) {
                    out.add(target)
                    continue
                }
                val bitmap = retriever.getFrameAtTime(
                    atMs * 1000L, // API 要微秒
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
                    "${video.name} 一帧也没取到：解码器可能不支持这个编码（试试换成 H.264 的 mp4）",
                )
            }
            return FrameResult.Done(out, durationMs)
        } finally {
            runCatching { retriever.release() }
        }
    }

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