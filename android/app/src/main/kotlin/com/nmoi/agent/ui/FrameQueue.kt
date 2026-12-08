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
        // 时刻表（D530）：与 core 的 `FramePlan::parse` 是同一套规则、同一个顺序。
        // 两边各推一遍的话，迟早会在"第 3 帧是哪一秒"上分叉，而回执里看不出来。
        val seconds = framePlanOf(row)

        val dir = ToolingRepository.sessionImagesRoot(context, session)
        val marker = File(dir, markerName(video))
        // 上一轮的标记不该被这一轮读到：先删掉，抽完再写。
        marker.delete()
        val file = File(dir, video)
        val outcome = VideoFrames.extractAt(file, seconds)
        return when (outcome) {
            is VideoFrames.FrameResult.Done -> {
                marker.writeText("")
                // 时长落一份（D531）：帧的"时间范围"要拿总长才算得出最后一段覆盖到哪儿，
                // 而解码器在平台这边——core 读这一份就不必再开一次解码器。
                writeMeta(dir, video, outcome.durationMs)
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

    /** 时长那一份的文件名：与 core 的 `media_inspect::meta_file` 是同一个拼法。 */
    fun metaName(video: String): String =
        "${video.substringBeforeLast('.', video)}-meta.json"

    /**
     * 视频的时长写盘（`<视频名>-meta.json`）。与 core 的 `media_inspect::meta_file` 同一个拼法。
     *
     * 只写时长：宽高现在没人用，多写一列就多一处会过期的东西。
     * 写不进去不报错——它是"下次来看更方便"，不是这一轮的必要条件。
     */
    fun writeMeta(dir: File, video: String, durationMs: Long) {
        if (durationMs <= 0L) return
        val file = File(dir, metaName(video))
        runCatching {
            file.writeText(org.json.JSONObject().put("duration_ms", durationMs).toString())
        }.onFailure {
            NLog.w("Frames", "${video} 的时长没写下来：${it.message}")
        }
    }

    /**
     * 参数 → 时刻表（秒）。规则与 core 的 `FramePlan::parse` 逐条对齐：
     *
     * 1. `at` 给了就只用它（去重保序、超过 12 个截断）；
     * 2. 否则 `from`（默认 0）起，每隔 `every`（默认 10）秒一帧，共 `count`（默认 6）帧。
     */
    fun framePlanOf(row: org.json.JSONObject): List<Int> {
        val at = row.optJSONArray("at")
        val points = if (at == null) {
            null
        } else {
            (0 until at.length()).map { at.optDouble(it, Double.NaN) }
        }
        return planOf(
            at = points,
            from = if (row.has("from")) row.optInt("from", 0) else null,
            every = if (row.has("every")) row.optInt("every", 10) else null,
            count = if (row.has("count")) row.optInt("count", 6) else null,
        )
    }

    /**
     * 单测入口：只跑时刻表那一半。`org.json` 在 JVM 单测里是桩，所以测试里**不构造
     * `JSONObject`**，而是把参数摊成三个值递进来。
     */
    fun planOf(
        at: List<Double>?,
        from: Int?,
        every: Int?,
        count: Int?,
    ): List<Int> {
        if (at != null) {
            val out = ArrayList<Int>()
            for (value in at) {
                if (out.size >= VideoFrames.MAX_FRAMES) break
                if (value.isNaN() || value < 0.0) continue
                val whole = value.toInt()
                if (!out.contains(whole)) out.add(whole)
            }
            if (out.isNotEmpty()) return out
        }
        val step = (every ?: 10).coerceIn(1, 600)
        val want = (count ?: 6).coerceIn(1, VideoFrames.MAX_FRAMES)
        val start = (from ?: 0).coerceIn(0, 24 * 3600)
        return (0 until want).map { start + it * step }
    }

    /** 会话删掉时清一下内存里的记录。 */
    fun forget(session: String) {
        synchronized(started) { started.remove(session) }
    }
}
