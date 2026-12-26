package com.nmoi.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 头像的字节那一半（D515）：解码、缩到 256、编回去、落盘、扫旧的。
 *
 * 名字与算式在 [ProfileRules]（那一半能单测）；这里只做必须碰 Android 的事。
 *
 * # 三件刻意的事
 *
 * 1. **先写临时文件再改名**。半份 JPEG 被当成头像画出来是一块花屏，而"没换成功"
 *    至少还是旧的那张脸。
 * 2. **扫旧头像只认我们自己的名字**（见 `ProfileRules.isOurs`）。目录里别的东西一律不动。
 * 3. **同一份不重写**：换回一张以前用过的图时，内容哈希一样，文件名一样，
 *    字节也一样——那就别动盘上的东西，只改偏好里的指针。
 */
internal object AvatarStore {

    /** 放在 `files/` 下而不是 `cache/`：cache 在低存储时会被系统清掉，头像不该随机消失。 */
    private const val DIR = "avatars"

    /** 存下来那张的编码质量。头像是给人看的，不上模型，90 够。 */
    private const val JPEG_QUALITY = 90

    /** 一张要落盘的图：编码后的字节、文件名、mime。 */
    data class Encoded(val bytes: ByteArray, val name: String, val mime: String) {
        // data class 带 ByteArray 时 `equals` 是引用比较——这里显式改掉，
        // 免得哪天有人拿它比"这张是不是同一张"。
        override fun equals(other: Any?): Boolean =
            other is Encoded && name == other.name && mime == other.mime && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * (31 * name.hashCode() + mime.hashCode()) + bytes.contentHashCode()
    }

    fun dir(context: Context): File = File(context.applicationContext.filesDir, DIR)

    /** 偏好里那个名字对应的文件；文件不在（被清过、被删了）就当没有。 */
    fun fileOf(context: Context, name: String?): File? {
        if (name.isNullOrBlank() || !ProfileRules.isOurs(name)) return null
        val file = File(dir(context), name)
        return if (file.isFile && file.length() > 0) file else null
    }

    /**
     * 原图字节 → 落盘用的字节。
     *
     * 解不开就带一句人话回去（"这张图片解不开"），不是 `null`——界面上要把它念出来。
     */
    fun encode(raw: ByteArray, mime: String?): Result<Encoded> {
        if (raw.isEmpty()) return Result.failure(IllegalStateException("这张图是空的"))
        if (raw.size > ProfileRules.MAX_SOURCE_BYTES) {
            val mb = raw.size / 1024 / 1024
            return Result.failure(
                IllegalStateException("图片 $mb MB，超过 ${ProfileRules.MAX_SOURCE_BYTES / 1024 / 1024} MB 上限"),
            )
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            return Result.failure(IllegalStateException("这张图片解不开（不是图片，或者格式不认识）"))
        }
        val (targetW, targetH) = ProfileRules.scaleTo(width, height)
        val decoded = decode(raw, targetW, targetH)
            ?: return Result.failure(IllegalStateException("这张图片解不开（不是图片，或者格式不认识）"))
        val scaled = if (decoded.width != targetW || decoded.height != targetH) {
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        val png = ProfileRules.extOf(mime) == ProfileRules.EXT_PNG
        val out = ByteArrayOutputStream()
        scaled.compress(
            if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
            if (png) 100 else JPEG_QUALITY,
            out,
        )
        scaled.recycle()
        val bytes = out.toByteArray()
        if (bytes.isEmpty()) return Result.failure(IllegalStateException("压完之后是空的"))
        val ext = if (png) ProfileRules.EXT_PNG else ProfileRules.EXT_JPEG
        return Result.success(
            Encoded(
                bytes = bytes,
                name = ProfileRules.fileName(ProfileRules.keyOf(bytes), ext),
                mime = if (png) "image/png" else "image/jpeg",
            ),
        )
    }

    /**
     * 落盘并把它设成当前头像。返回文件名。
     *
     * 顺序：目录 → 临时文件 → 验字节数 → 改名 → 改偏好 → 扫旧的。
     * 每一道都往前一格：改名失败时盘上还是旧头像，偏好也还没改。
     */
    fun save(context: Context, encoded: Encoded): Result<String> = runCatching {
        val dir = dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) error("建不了头像目录：${dir.absolutePath}")
        val target = File(dir, encoded.name)
        if (target.isDirectory) error("${target.absolutePath} 是个目录，不是文件")
        val sameOnDisk = target.isFile && target.length() == encoded.bytes.size.toLong()
        if (!sameOnDisk) {
            val temp = File(dir, "${encoded.name}.tmp")
            temp.writeBytes(encoded.bytes)
            if (temp.length() != encoded.bytes.size.toLong()) {
                temp.delete()
                error("写下去只有 ${temp.length()} 字节，应该是 ${encoded.bytes.size} 字节")
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                error("换不上去（${target.absolutePath} 改名失败）")
            }
        }
        UserProfile.setAvatarName(context, encoded.name)
        val swept = sweep(context, encoded.name)
        NLog.i(
            "Avatar",
            "头像已落盘：${encoded.name}（${encoded.bytes.size / 1024} KB，${encoded.mime}）" +
                if (swept > 0) "，扫掉 $swept 份旧的" else "",
        )
        encoded.name
    }

    /** 去掉头像。文件删掉，偏好里的名字清空——两件事一起，不留"名字还在、文件没了"。 */
    fun clear(context: Context) {
        val current = fileOf(context, UserProfile.avatarFileName(context))
        UserProfile.setAvatarName(context, null)
        sweep(context, null)
        if (current != null && current.exists() && !current.delete()) {
            NLog.w("Avatar", "删不掉 ${current.absolutePath}（下一轮扫旧头像时会再试一次）")
        }
    }

    /** 扫掉目录里别的头像文件，留下 [keep]。返回删了几份。 */
    fun sweep(context: Context, keep: String?): Int {
        val dir = dir(context)
        val names = dir.list()?.toList().orEmpty()
        var removed = 0
        for (name in ProfileRules.orphans(names, keep)) {
            val file = File(dir, name)
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }

    /**
     * 画出来的那一张。
     *
     * 缓存一份在内存里：同一条会话里 80 条用户消息就是 80 个圆标，
     * 每次都从盘上解一遍是白烧（256 px 也要几毫秒，滚起来会掉帧）。
     * 键是文件名——换了头像名字就变了，不需要额外失效逻辑。
     */
    private var cachedName: String? = null
    private var cached: Bitmap? = null

    fun bitmap(context: Context, name: String?): Bitmap? {
        if (name.isNullOrBlank()) return null
        synchronized(this) {
            if (cachedName == name) return cached
        }
        val file = fileOf(context, name) ?: return null
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        val bitmap = decode(raw, ProfileRules.MAX_EDGE, ProfileRules.MAX_EDGE) ?: return null
        synchronized(this) {
            cachedName = name
            cached = bitmap
        }
        return bitmap
    }

    /** 刚选的那张图（还没落盘）的预览。 */
    fun previewBitmap(bytes: ByteArray): Bitmap? = decode(bytes, ProfileRules.MAX_EDGE, ProfileRules.MAX_EDGE)

    /** 缩着解码：先按 2 的幂取样，再让调用方精确缩——一张 8 MB 的原图整张解出来会 OOM。 */
    private fun decode(raw: ByteArray, targetW: Int, targetH: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        while (
            bounds.outWidth / (sample * 2) >= targetW &&
            bounds.outHeight / (sample * 2) >= targetH
        ) {
            sample *= 2
        }
        BitmapFactory.decodeByteArray(
            raw,
            0,
            raw.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }.getOrNull()
}