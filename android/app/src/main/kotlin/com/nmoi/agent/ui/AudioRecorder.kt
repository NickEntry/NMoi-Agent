package com.nmoi.agent.ui

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

/**
 * 录音（D519）：录一段，交给"听觉覆盖"转写。
 *
 * # 为什么用 `MediaRecorder` 而不是 AudioRecord
 *
 * 要的是**一段能发给转写端点的文件**，不是波形。`MediaRecorder` 直接出 m4a（AAC），
 * 端点的 `/audio/transcriptions` 认这个格式；`AudioRecord` 拿到的是裸 PCM，
 * 还得自己封 WAV，多一层容易错的代码。
 *
 * # 为什么要权限、相机不要
 *
 * 拍照是让系统相机去拍（`ACTION_IMAGE_CAPTURE`），我们只收字节；录音是**我们自己**
 * 开麦克风，所以 `RECORD_AUDIO` 是运行时权限，必须在按下去那一刻要，而不是启动时要。
 *
 * # 时长上限
 *
 * [MAX_SECONDS] = 120。这是"看得见的闸"：录音条上显示秒数，到点自动停，
 * 界面上还有一句"最长 2 分钟"。不设上限的话，忘在那儿录一夜就是一个几十 MB 的
 * base64 塞进请求——而那一步失败得很晚（发出去时才炸）。
 */
internal object AudioRecorder {

    /** 最长录多久（秒）。到点自动停，界面上一路显示已经录了多久。 */
    const val MAX_SECONDS = 120

    private const val DIR = "recording"

    /** 自己的名字：`nmoi-rec-<毫秒>.m4a`。扫的时候只认这一种。 */
    private val OUR_NAME = Regex("^nmoi-rec-\\d+\\.m4a$")

    fun dir(context: Context): File = File(context.cacheDir, DIR)

    fun nameOf(stamp: Long): String = "nmoi-rec-$stamp.m4a"

    fun isOurs(name: String): Boolean = OUR_NAME.matches(name)

    /** 该扫掉的：输入按新→旧排好，留前 [keep] 份。 */
    fun stale(names: List<String>, keep: Int = 2): List<String> =
        names.filter { isOurs(it) }.drop(keep)

    /** `07` / `1:05` 那种写法。秒数不给负数（计时器有时候会先跑一拍）。 */
    fun mmss(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return "%02d:%02d".format(safe / 60, safe % 60)
    }

    /**
     * 一次录音会话。`stop()` 之后文件就是可以读的那一段；`cancel()` 之下一个字节都不留。
     *
     * 这两个都必须被调用**一次**（界面上的停止/取消/到点），否则麦克风一直被占着——
     * 那时别的应用录音会失败，而用户看到的只是"那边坏了"。
     */
    class Session internal constructor(val file: File, private var recorder: MediaRecorder?) {

        /**
         * 收尾并交出文件。
         *
         * `stop()` 抛异常是常见事：录得太短（不到一秒）、或者已经因为到点被系统停过。
         * 所以这里不把那次异常当结论——**看文件**：非空就算成了，空的才报错。
         */
        fun stop(): Result<File> = runCatching {
            val active = recorder
            recorder = null
            if (active != null) {
                runCatching { active.stop() }
                runCatching { active.release() }
            }
            if (!file.isFile || file.length() == 0L) {
                file.delete()
                error("没有录到声音（可能太短，或者麦克风被别的应用占着）")
            }
            file
        }

        /** 放弃这一段：停掉、放掉、删掉。 */
        fun cancel() {
            val active = recorder
            recorder = null
            if (active != null) {
                runCatching { active.stop() }
                runCatching { active.release() }
            }
            file.delete()
        }
    }

    /**
     * 开始录。调用之前权限必须有——没有的话这里会拿到一句"打不开麦克风"，
     * 而不是崩掉（`MediaRecorder.start()` 在没有权限时抛的是 `RuntimeException`）。
     */
    fun start(context: Context, stamp: Long = System.currentTimeMillis()): Result<Session> = runCatching {
        val dir = dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) error("建不了录音目录：${dir.absolutePath}")
        sweep(context)
        val file = File(dir, nameOf(stamp))
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        runCatching {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            // 64 kbps / 44.1 kHz：语音够清楚，两分钟也就 1 MB 上下。
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(44_100)
            // 兜底：界面上的计时器会先停，但进程被杀之类的情况下还有这一道。
            recorder.setMaxDuration(MAX_SECONDS * 1000)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
        }.onFailure { failure ->
            runCatching { recorder.release() }
            file.delete()
            throw IllegalStateException("打不开麦克风：${failure.message ?: failure.javaClass.simpleName}")
        }
        Session(file, recorder)
    }

    /** 扫掉太旧的录音。返回删了几份。 */
    fun sweep(context: Context, keep: Int = 2): Int {
        val dir = dir(context)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            .orEmpty()
        var removed = 0
        for (name in stale(files.map { it.name }, keep)) {
            if (File(dir, name).delete()) removed++
        }
        return removed
    }
}