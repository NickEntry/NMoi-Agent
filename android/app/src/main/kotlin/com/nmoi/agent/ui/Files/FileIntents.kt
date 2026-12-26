package com.nmoi.agent.ui.Files

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * 文件预览页那三颗按钮（D511）：打开方式 / 分享 / 导出。
 *
 * # 为什么要有这一层
 *
 * 这三件事都过 Android 的 Intent，而 Intent 的失败方式全是"运行时才知道"：
 * 没有能打开这种文件的应用、FileProvider 没配、文档提供方不给写。
 * 各写一遍的话，三处的失败提示会分叉，用户看到的会是三种说法。
 *
 * # 为什么用 FileProvider 而不是 `file://`
 *
 * Android 7 起 `file://` 直接抛 `FileUriExposedException`。`content://` 还要
 * **显式授读权限**（`FLAG_GRANT_READ_URI_PERMISSION`），否则对面的应用打开时是空文件
 * ——那种失败最像"文件坏了"。
 */
internal object FileIntents {

    /** 与 `AndroidManifest.xml` 里那个 provider 的 authority 对齐（`${applicationId}.files`）。 */
    fun authority(context: Context): String = "${context.packageName}.files"

    /** 一个能在别的应用里读到的 URI。文件不在（被删了）或 provider 没配时给 `null`。 */
    fun uriOf(context: Context, file: File): Uri? {
        if (!file.isFile) return null
        return runCatching { FileProvider.getUriForFile(context, authority(context), file) }.getOrNull()
    }

    /** 扩展名 → mime。认不出的按二进制给，别猜成文本：猜错的那一方会用文本编辑器打开一个包。 */
    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "log", "md" -> "text/plain"
        "json", "jsonl" -> "application/json"
        "xml" -> "text/xml"
        "csv" -> "text/csv"
        "html", "htm" -> "text/html"
        "pdf" -> "application/pdf"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "ogg", "opus" -> "audio/ogg"
        "flac" -> "audio/flac"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "zip" -> "application/zip"
        "7z" -> "application/x-7z-compressed"
        "gz" -> "application/gzip"
        "tar" -> "application/x-tar"
        else -> "application/octet-stream"
    }

    /** 交给系统去挑一个应用打开。没有能打开的应用时给一句人话，不是静默。 */
    fun open(context: Context, file: File): Result<Unit> {
        val uri = uriOf(context, file)
            ?: return Result.failure(IllegalStateException("这个文件已经不在了：${file.name}"))
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeOf(file.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            val chooser = Intent.createChooser(view, "打开方式").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        }.recoverCatching { failure ->
            if (failure is ActivityNotFoundException) {
                throw IllegalStateException("这台机器上没有能打开「${file.name}」的应用")
            }
            throw failure
        }
    }

    /** 分享这一个文件（不是它的路径，是它的字节）。 */
    fun share(context: Context, file: File): Result<Unit> {
        val uri = uriOf(context, file)
            ?: return Result.failure(IllegalStateException("这个文件已经不在了：${file.name}"))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeOf(file.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            val chooser = Intent.createChooser(send, "分享文件").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        }
    }

    /**
     * "导出"用的那一份 Intent：让用户自己挑落点（SAF，`ACTION_CREATE_DOCUMENT`）。
     *
     * 不往 `/sdcard` 直接写：那要 `MANAGE_EXTERNAL_STORAGE`（设置页里那一项是给"文件权限"
     * 用的，不该为了导出一个文件去要它），而 SAF 不需要任何权限。
     */
    fun exportIntent(file: File): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = mimeOf(file.name)
        putExtra(Intent.EXTRA_TITLE, file.name)
    }

    /** 把文件写进用户选中的那份文档里。返回写了多少字节。 */
    fun copyTo(context: Context, file: File, target: Uri): Result<Long> = runCatching {
        val resolver = context.contentResolver
        val written = resolver.openOutputStream(target)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: throw IllegalStateException("那个位置写不进去（提供方没给流）")
        written
    }

    /** 结果码是不是"用户选了地方"。抽出来是为了那一行判据能读得像一句话。 */
    fun picked(resultCode: Int): Boolean = resultCode == Activity.RESULT_OK
}
