package com.nmoi.agent.ui

import android.content.Context
import java.io.File

/**
 * 抽帧的执行端（D529）：模型调 `Media-Frames` 的那一刻，把帧抽出来写盘。
 *
 * # 为什么要等，而不是"排到下一轮"
 *
 * `Media-Frames` 是 core 里的工具，它不解码——解码器在平台这边（`MediaMetadataRetriever`）。
 * 所以工具会**等**：等的方式是盯目录，帧出现或出现完成标记就往下走（core 那边
 * `media_frames::wait_for_frames`）。这里就是那个"写盘与打标记"的另一半。
 *
 * 放在"两次请求之间"是唯一的正确位置：工具结果回去、模型还没发出下一次请求的那一段。
 * 放在发送前，模型还没说要抽；放在收尾后，这一轮已经过去了。
 *
 * # 怎么知道要抽
 *
 * 不看工具结果——那要把整段输出搬过来解析。看的是**正在跑的那一条调用**：
 * 界面的轮询里已经有 `calls`（哪一条在跑、参数是什么），名字对上了就抽。
 * 同一个 `call_id` 只抽一次（[started] 记住它），否则 100 ms 一轮会抽十几遍。
 *
 * # 失败怎么办
 *
 * 写一份**完成标记**（`<视频名>-frames.txt`，内容是原因；成功时内容为空）。
 * core 那边读到标记就知道"完了"，把原因原样写进工具结果。**不拦这一轮**——
 * 模型自己会决定换做法（换编码、或者干脆别依赖画面）。
 */
internal object FrameQueue {

    /** 工具名：与 core 的 `MediaFramesTool::name` 一字不差。 */
    const val TOOL = "Media-Frames"

    /** 已经抽过的 `call_id`（按会话）。同一条调用不会抽第二遍。 */
    private val started = HashMap<String, MutableSet<String>>()

    /** 完成标记的文件名：与 core 的 `media_frames::fail_marker` 是同一个拼法。 */
    fun markerName(video: String): String =
        "${video.substringBeforeLast('.', video)}-frames.txt"

    /**
     * 看到一条正在跑的 `Media-Frames` 就抽。返回 `true` = 这一次真的抽了（调用方可以据此刷提示）。
     *
     * 抽帧是同步的（`MediaMetadataRetriever` 没有异步版），所以调用方要在 IO 线程上调。
     */
    fun handle(context: Context, session: String, callId: String, arguments: String): Boolean {
        if (callId.isBlank()) return false
        val seen = synchronized(started) { started.getOrPut(session) { mutableSetOf() } }
        synchronized(seen) { if (!seen.add(callId)) return false }
        val row = runCatching { org.json.JSONObject(arguments) }.getOrNull() ?: return false
        val path = row.optString("path", "").trim()
        if (path.isEmpty()) return false
        val video = path.substringAfterLast('/')
        if (video.isEmpty()) return false
        val every = row.optInt("every", 10).coerceIn(1, 600)
        val count = row.optInt("count", 6).coerceIn(1, VideoFrames.MAX_FRAMES)

        val dir = ToolingRepository.sessionImagesRoot(context, session)
        val marker = File(dir, markerName(video))
        // 上一轮的标记不该被这一轮读到：先删掉，抽完再写。
        marker.delete()
        val file = File(dir, video)
        val outcome = VideoFrames.extract(file, every, count)
        return when (outcome) {
            is VideoFrames.FrameResult.Done -> {
                marker.writeText("")
                NLog.i(
                    "Frames",
                    "${video} 抽出 ${outcome.frames.size} 帧（时长 ${outcome.durationMs} ms）",
                )
                true
            }
            is VideoFrames.FrameResult.Reason -> {
                marker.writeText(outcome.message)
                NLog.w("Frames", "${video} 没抽出来：${outcome.message}")
                true
            }
        }
    }

    /** 会话删掉时清一下内存里的记录。 */
    fun forget(session: String) {
        synchronized(started) { started.remove(session) }
    }
}
