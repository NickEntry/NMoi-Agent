package com.nmoi.agent.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 一个待发的文件附件（D337）。
 *
 * 只拿"名字 / 大小 / 类型 / 字节"，**不在这里读成文本**：正文里一个字都不加。
 * 文件落到会话自己的 `chat/`，界面上是一块芯片；模型有文件工具就自己按
 * `/chat/<文件名>` 读，没有工具时由 core 把内容内联进发出去的那一份。
 *
 * `data` 是 base64（`Base64.NO_WRAP`）：FFI 那条路只认字符串。
 */
internal data class PendingFile(
    val name: String,
    val mime: String,
    val bytes: Long,
    val data: String,
) {
    /** 是不是一段录音。听觉覆盖只挑这一类。 */
    val isAudio: Boolean
        get() = mime.startsWith("audio/", ignoreCase = true)

    /** 是不是一段视频。视觉覆盖（D533）只挑这一类。 */
    val isVideo: Boolean
        get() = mime.startsWith("video/", ignoreCase = true)

    /** 时长（毫秒）。只有视频用得上：芯片上要写"0:12"这种，而不是只有大小。 */
    var durationMs: Long = 0L
        private set

    /** 记下时长（`VideoFrames.durationOf` 量出来之后调）。返回自己，链式用。 */
    fun withDuration(ms: Long): PendingFile {
        durationMs = ms
        return this
    }

    /**
     * 芯片上第二行写什么。
     *
     * 视频写"时长 · 大小"（`0:12 · 2.4 MB`）：用户挑视频时最想知道的是多长——
     * 一段 10 分钟的视频整段发进去就是几万 token，而大小看不出这件事。
     * 其余文件照旧只写大小。
     */
    val sizeLabel: String
        get() = if (isVideo && durationMs > 0) {
            "${mmssOf(durationMs)} · ${bytesLabel}"
        } else {
            bytesLabel
        }

    private val bytesLabel: String
        get() = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> "${(bytes / 1024.0 / 1024.0 * 10).toInt() / 10.0} MB"
        }
}

/**
 * 毫秒 → `m:ss`（`0:12` / `3:05`）。
 *
 * 与 core 的 `media_frames::mmss`、`AudioRecorder.mmss` 是同一个写法——三处写的是同一个东西，
 * 只是各自在不同层（core 的回执 / 录音条 / 文件芯片），不能有一处写成 `12秒`。
 */
internal fun mmssOf(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** 扩展名 → mime。只认这几个：认不出的留给 `application/octet-stream`（当文档处理）。 */
private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "mp3" -> "audio/mpeg"
    "wav" -> "audio/wav"
    "m4a" -> "audio/mp4"
    "ogg", "opus" -> "audio/ogg"
    "flac" -> "audio/flac"
    "aac" -> "audio/aac"
    "mp4" -> "video/mp4"
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "pdf" -> "application/pdf"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> ""
}

internal object FileAttach {
    const val MAX_FILES = 4

    /** 与 `nmoi_storage::repo::MAX_FILE_BYTES` 同值：超了 native 也会拒，这里先给一句人话。 */
    const val MAX_BYTES = 16 * 1024 * 1024

    /**
     * 本地文件 → 待发附件（D519）：录音录完就是这条路。
     *
     * 与 [read] 同一套上限与话术，只是来源不是 `content://` 而是一个我们自己的文件。
     */
    fun readFile(file: File, mime: String): Result<PendingFile> = runCatching {
        if (!file.isFile) error("「${file.name}」不在了")
        if (file.length() > MAX_BYTES) {
            error("「${file.name}」${file.length() / 1024 / 1024} MB，超过 ${MAX_BYTES / 1024 / 1024} MB 上限")
        }
        val raw = file.readBytes()
        if (raw.isEmpty()) error("「${file.name}」是空的")
        PendingFile(
            name = file.name,
            mime = mime.ifBlank { "application/octet-stream" },
            bytes = raw.size.toLong(),
            data = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP),
        )
    }

    /**
     * 读一个文件。任何类型都收——文件的价值在于"模型能自己读"，
     * 而不是"我们能把它转成文字"；二进制由 core 在没工具时如实说一句。
     */
    /**
     * 读一段**视频**并量出时长（D535）：芯片上要写"0:12 · 2.4 MB"。
     *
     * 为什么单独一条：`read` 只管字节，而时长要落一个临时文件再让解码器读——
     * 视频动辄几十 MB，不能常驻内存。临时文件读完就删，时长跟着 [PendingFile] 走。
     */
    suspend fun readVideo(context: Context, uri: Uri): Result<PendingFile> =
        withContext(Dispatchers.IO) {
            read(context, uri).mapCatching { file ->
                if (!file.isVideo) return@mapCatching file
                val probe = File(context.cacheDir, "probe-${System.currentTimeMillis()}-${file.name}")
                try {
                    val raw = Base64.decode(file.data, Base64.NO_WRAP)
                    probe.writeBytes(raw)
                    val ms = VideoFrames.durationOf(probe)
                    if (ms > 0) file.withDuration(ms) else file
                } finally {
                    probe.delete()
                }
            }
        }

    suspend fun read(context: Context, uri: Uri): Result<PendingFile> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                var shown = ""
                var size = 0L
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0) shown = cursor.getString(nameIndex).orEmpty()
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            size = cursor.getLong(sizeIndex)
                        }
                    }
                }
                val name = shown.ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "文件" }
                // 选择器常常给不出 mime（尤其从"最近使用"里点进来的）。按扩展名补一把：
                // 听觉覆盖靠 `audio/` 这个前缀认音频，补不上就等于那个开关对这个文件是哑的。
                val mime = resolver.getType(uri).orEmpty().trim().ifBlank { guessMime(name) }
                if (size > MAX_BYTES) {
                    error("「$name」${size / 1024 / 1024} MB，超过 ${MAX_BYTES / 1024 / 1024} MB 上限")
                }
                val raw = resolver.openInputStream(uri)?.use { input ->
                    val buffer = ByteArray(MAX_BYTES + 1)
                    var read = 0
                    while (read < buffer.size) {
                        val step = input.read(buffer, read, buffer.size - read)
                        if (step <= 0) break
                        read += step
                    }
                    buffer.copyOf(read)
                } ?: error("打不开「$name」")
                if (raw.isEmpty()) error("「$name」是空的")
                if (raw.size > MAX_BYTES) {
                    error("「$name」超过 ${MAX_BYTES / 1024 / 1024} MB 上限")
                }
                PendingFile(
                    name = name,
                    mime = mime.ifBlank { "application/octet-stream" },
                    bytes = if (size > 0) size else raw.size.toLong(),
                    data = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP),
                )
            }
        }
}
