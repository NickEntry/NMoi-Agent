package com.nmoi.agent.ui

import android.content.Context
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「朗读」这一颗按钮的状态机（D503）。
 *
 * 用户 2026-12-03 要的三条：
 *
 * 1. 点一下读**这条消息的正文**（不读思考、不读工具输出——那些不是"他说的话"）；
 * 2. 按钮要有"启动 / 停止"两态**并且记得住**：正在读哪一条、哪一条就是"停止"；
 * 3. 读完自动复位成"启动"；**切会话要打断并复位**。
 *
 * 为什么是一个进程级单例而不是 Compose 里的 `remember`：朗读会跨页（用户点开面板、
 * 翻到别处），而"现在有没有在响"必须是**唯一**的一份——两处各记一份，
 * 就会出现"点了停止但还在响"。
 *
 * 播放器只有一个：同时读两条消息没有意义，而两个 `MediaPlayer` 抢音频焦点
 * 在真机上的表现是"其中一个永远不出声"。
 */
internal object ReadAloud {
    /** 正在读的那条消息 id；`null` = 没在读。 */
    var speakingId by mutableStateOf<String?>(null)
        private set

    /** 这一条正在**准备**（请求合成还没回来）。按钮上要转一下，否则点了像没反应。 */
    var preparingId by mutableStateOf<String?>(null)
        private set

    /** 上一次失败的原因，给界面显示一行红字。 */
    var problem by mutableStateOf<String?>(null)
        private set

    private var player: MediaPlayer? = null
    private var scope: CoroutineScope? = null

    fun attach(scope: CoroutineScope) {
        this.scope = scope
    }

    /** 点一下：没在读就读起来，正在读就停下来。 */
    fun toggle(context: Context, sessionId: String, messageId: String, text: String) {
        if (speakingId == messageId || preparingId == messageId) {
            stop()
            return
        }
        val runner = scope ?: return
        stop()
        problem = null
        preparingId = messageId
        runner.launch {
            val outcome = withContext(Dispatchers.IO) { synthesize(context, sessionId, text) }
            preparingId = null
            outcome.fold(
                onSuccess = { path -> play(path, messageId) },
                onFailure = { error -> problem = error.message ?: "朗读失败" },
            )
        }
    }

    /** 界面把那一行显示出去之后调它，免得同一句红字每次重组都再冒一次。 */
    fun clearProblem() {
        problem = null
    }

    /** 停掉并复位。切会话、离开这一屏、播放出错都走它。 */
    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        speakingId = null
        preparingId = null
    }

    private fun play(path: String, messageId: String) {
        val fresh = MediaPlayer()
        val ready = runCatching {
            fresh.setDataSource(path)
            fresh.setOnCompletionListener {
                // 读完自动复位：用户要的是"读完就回到启动"。
                runCatching { player?.release() }
                player = null
                speakingId = null
            }
            fresh.setOnErrorListener { _, _, _ ->
                runCatching { player?.release() }
                player = null
                speakingId = null
                problem = "这段音频放不出来"
                true
            }
            fresh.prepare()
            fresh.start()
        }
        if (ready.isSuccess) {
            player = fresh
            speakingId = messageId
        } else {
            runCatching { fresh.release() }
            problem = "打不开这段音频：" + (ready.exceptionOrNull()?.message ?: "未知原因")
        }
    }

    /**
     * 合成一段音频，返回文件路径。
     *
     * 落点与会话自己的音频目录一致（`sessions/<id>/audio`）：删会话一起删，
     * 而 `Speak` 工具产出的文件也在同一个地方——两处不各建一套目录。
     */
    private suspend fun synthesize(context: Context, sessionId: String, text: String): Result<String> {
        val spoken = text.trim()
        if (spoken.isEmpty()) return Result.failure(IllegalStateException("这条消息没有正文可读"))
        val voice = VoiceRepository.turnJson(context)
            ?: return Result.failure(
                IllegalStateException("还没开语音：设置 → 工具与工作区 → 语音 → 语音服务里加一条并选中它"),
            )
        val dir = File(File(File(context.filesDir, "sessions"), sessionId), "audio")
        val config = org.json.JSONObject()
            .put("text", spoken)
            .put("voice", voice)
            .put("dir", dir.absolutePath)
        return NmoiFfi.speak(config).map { json ->
            val path = json.optString("path")
            if (path.isBlank()) error("原生层没给音频路径")
            path
        }
    }
}