package com.nmoi.agent.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import com.nmoi.agent.ui.Files.FileIntents
import java.io.File

/**
 * 拍照（D518）：拍一张，读回字节，把中间文件删掉。
 *
 * # 为什么不需要相机权限
 *
 * 走的是 `ActivityResultContracts.TakePicture`——系统相机应用替我们拍，我们只提供一个
 * **自己目录里已存在的空文件**的 `content://` URI（`FileProvider` 授读+授写）。
 * 这条路不需要 `CAMERA` 权限，所以清单里**故意不声明**它：一旦声明了，
 * 系统就会要求运行时授权，而我们并不直接用相机 API。
 *
 * # 为什么文件要先建出来
 *
 * 相机应用拿到的是"往哪儿写"，它不会替你创建文件。有的机型拿不到已存在的文件时
 * 直接失败、界面上一句错话都没有——所以 `createNewFile()` 必须在启动相机之前。
 *
 * # 为什么放 cache 而不是 files
 *
 * 这是"拍完就交出去"的中间产物：字节进了待发列表之后它就没有用了。
 * 正常路径拍完立刻删；留在盘上的只可能是"拍完进程被杀"那种，所以扫的时候最多留 [KEEP] 份。
 */
internal object CameraShot {

    private const val DIR = "camera"

    /** 目录里最多留几份（正常路径一份都不留）。 */
    const val KEEP = 2

    /** 自己的名字：`nmoi-shot-<毫秒>.jpg`。扫的时候只认这一种，别的东西一律不动。 */
    private val OUR_NAME = Regex("^nmoi-shot-\\d+\\.jpg$")

    fun dir(context: Context): File = File(context.cacheDir, DIR)

    fun nameOf(stamp: Long): String = "nmoi-shot-$stamp.jpg"

    fun isOurs(name: String): Boolean = OUR_NAME.matches(name)

    /** 该扫掉的：输入按新→旧排好，留下前 [keep] 份，其余都删。 */
    fun stale(names: List<String>, keep: Int = KEEP): List<String> =
        names.filter { isOurs(it) }.drop(keep)

    /**
     * 建一个等着被写的新文件。顺手扫掉太旧的——不然一次失败会留下一串空文件。
     */
    fun newFile(context: Context, stamp: Long = System.currentTimeMillis()): Result<File> = runCatching {
        val dir = dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) error("建不了拍照目录：${dir.absolutePath}")
        sweep(context)
        val file = File(dir, nameOf(stamp))
        // 必须先建出来：相机只负责往里写，不给它一个已存在的文件，有些机型直接失败。
        if (!file.createNewFile() && !file.isFile) error("建不了这个文件：${file.absolutePath}")
        file
    }

    /**
     * 启动系统相机的那一条 Intent。
     *
     * 为什么不用 `ActivityResultContracts.TakePicture`：那个 contract 只把 URI 塞进
     * `EXTRA_OUTPUT`，**不带授写标志**。相机没有写权限时它不报错，只是写出一个 0 字节的
     * 文件——表现出来是"这张照片没读出来"，而真正的原因在权限上。
     * 所以这里自己拼：读 + 写两个标志，再加一份 `clipData`（有的相机应用只看后者）。
     */
    fun intentFor(uri: Uri): Intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
        putExtra(MediaStore.EXTRA_OUTPUT, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        clipData = ClipData.newRawUri("photo", uri)
    }

    /** 给相机应用的那个 URI。给不出来（provider 没配）就是一句人话，不是崩。 */
    fun uriOf(context: Context, file: File): Result<Uri> = runCatching {
        FileIntents.uriOf(context, file) ?: error("这个文件给不了相机：${file.absolutePath}")
    }

    /**
     * 读回字节并把它删掉。
     *
     * **成功失败都删**：它是中间产物，留着只占地方；而"相机没写出东西"这件事
     * 要在这里变成一句话（否则界面上会是一张 0 字节的图）。
     */
    fun readAndDrop(file: File): Result<ByteArray> = runCatching {
        if (!file.isFile) error("相机没有写出文件（${file.name}）")
        val raw = file.readBytes()
        if (raw.isEmpty()) error("相机写出来是空的（${file.name}）")
        raw
    }.also { file.delete() }

    /** 扫掉目录里太旧的自己那些文件。返回删了几份。 */
    fun sweep(context: Context, keep: Int = KEEP): Int {
        val dir = dir(context)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            .orEmpty()
        val doomed = stale(files.map { it.name }, keep)
        var removed = 0
        for (name in doomed) {
            if (File(dir, name).delete()) removed++
        }
        return removed
    }
}