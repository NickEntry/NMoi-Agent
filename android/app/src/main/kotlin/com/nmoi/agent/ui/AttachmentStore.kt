package com.nmoi.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 一张待发的图片（D208）：界面里先拿在手上，发送时随这一轮交出去。
 *
 * `data` 是 base64（`Base64.NO_WRAP`）：FFI 那条路只认字符串，
 * 而图片最多 8 MB，编一次比来回切 JNI 数组便宜。
 */
internal data class PendingImage(
    val mime: String,
    val data: String,
    val bytes: Int,
) {
    /**
     * 预览用的小图。解码失败给 `null`——界面画一个占位，而不是崩掉。
     *
     * `maxSide > 0` 时按采样率缩着解（D625）：56dp 的缩略图没必要把整张原图解出来。
     */
    fun bitmap(maxSide: Int = 0): Bitmap? = runCatching {
        val raw = Base64.decode(data, Base64.NO_WRAP)
        if (maxSide <= 0) {
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (longest / sample > maxSide * 2) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
        }
    }.getOrNull()
}

/**
 * 读库里那张图片（D208）。
 *
 * 为什么按需取而不是跟着消息列表一起下来：80 条消息乘几 MB base64，
 * 首屏会被拖死；而屏幕上真正要画的往往只有一两条。
 * 结果留在内存里（最多 24 张），滚回去不用再走一次 JNI。
 */
/** 存储管理页的一行（D216）：带会话标题与盘上路径。 */
internal data class StoredAttachment(
    val id: String,
    val conversation: String,
    val title: String,
    val message: String,
    val mime: String,
    val size: Long,
    val path: String?,
)

/** 一张图的上限：与存储层 `MAX_ATTACHMENT_BYTES` 同一个数，界面先挡一次（D208）。 */
internal const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

/**
 * 原始字节 → 待发的图片（D208 / D518）。
 *
 * 压缩在**拿到字节这一刻**做（D241）：这张图后面还要落库、落盘、base64 编进请求，
 * 三处都按同一份字节算，压得越早越省。
 *
 * 为什么抽成函数：相册选图与**拍照**（D518）走的是同一条路——两条各写一遍的话，
 * 迟早出现"拍的照片没有压缩"（多花一倍 token），而且两边的错误话术会分叉。
 */
internal fun pendingImageOf(raw: ByteArray, mime: String, limits: ImageLimits): PendingImage {
    if (raw.isEmpty()) error("这张图是空的")
    val packed = ImageCompress.apply(raw, mime, limits)
    if (packed.bytes.isEmpty()) error("压缩之后是空的")
    if (packed.bytes.size > MAX_IMAGE_BYTES) {
        error("图片 ${packed.bytes.size / 1024 / 1024} MB，超过 ${MAX_IMAGE_BYTES / 1024 / 1024} MB 上限")
    }
    if (packed.reencoded) {
        NLog.i(
            "Image",
            "图片已压缩：${raw.size / 1024} KB → ${packed.bytes.size / 1024} KB（${packed.mime}）",
        )
    }
    return PendingImage(
        mime = packed.mime,
        data = Base64.encodeToString(packed.bytes, Base64.NO_WRAP),
        bytes = packed.bytes.size,
    )
}

internal object AttachmentStore {

    /** 全部附件（存储管理页）。 */
    suspend fun listAll(databasePath: String): Result<List<StoredAttachment>> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.listAllAttachments(handle).mapCatching { envelope ->
                val items = envelope.optJSONArray("items") ?: org.json.JSONArray()
                buildList {
                    for (index in 0 until items.length()) {
                        val row = items.optJSONObject(index) ?: continue
                        val id = row.optString("id", "")
                        if (id.isEmpty()) continue
                        add(
                            StoredAttachment(
                                id = id,
                                conversation = row.optString("conversation", ""),
                                title = row.optString("title", ""),
                                message = row.optString("message", ""),
                                mime = row.optString("mime", ""),
                                size = row.optLong("size", 0L),
                                // `optString` 对 JSONObject.NULL 会返回字符串 "null"——
                                // 真机上就是它让存储页写出 `sessions/null`（D217）。
                                path = row.optString("path", "")
                                    .takeUnless { it.isEmpty() || it == "null" },
                            ),
                        )
                    }
                }
            }
        }

    /** 删一张附件：行与文件一起删。 */
    suspend fun delete(databasePath: String, id: String): Result<Boolean> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.deleteAttachment(handle, id)
                .map { envelope -> envelope.optBoolean("deleted", false) }
        }

    /** 原图字节（导出用）。 */
    suspend fun bytes(databasePath: String, id: String): Result<ByteArray> =
        withStorageHandle(databasePath) { handle ->
            NmoiFfi.attachment(handle, id).mapCatching { envelope ->
                val data = envelope.optString("data", "")
                if (data.isEmpty()) error("附件 $id 没有字节")
                Base64.decode(data, Base64.NO_WRAP)
            }
        }


    private const val MAX_CACHED = 48
    /** 按**字节**封顶（D625）：48 张 1440px 的图能到几百 MB，按张数限等于没限。 */
    private const val MAX_CACHED_BYTES = 32L * 1024L * 1024L
    private val cache = object : LinkedHashMap<String, Bitmap>(MAX_CACHED, 0.75f, true) {}
    private var cachedBytes = 0L

    private fun cachePut(id: String, bitmap: Bitmap) {
        synchronized(cache) {
            cache.remove(id)?.let { cachedBytes -= it.allocationByteCount }
            cache[id] = bitmap
            cachedBytes += bitmap.allocationByteCount
            val iterator = cache.entries.iterator()
            while (iterator.hasNext() && cache.size > 1 &&
                (cachedBytes > MAX_CACHED_BYTES || cache.size > MAX_CACHED)
            ) {
                val eldest = iterator.next()
                cachedBytes -= eldest.value.allocationByteCount
                iterator.remove()
            }
            if (cachedBytes < 0) cachedBytes = 0
        }
    }

    /**
     * 缩着解码（D354）：界面上最大也就 240×200 dp（3 倍屏约 720×600 px），
     * 按原图整张解出来再画，只多占内存与解码时间——一条竖屏截图能吃掉几十 MB，
     * 滚过去几屏就开始 GC 抖。
     *
     * 只缩不放：小图原样解。**只用于显示**；导出走 [bytes]，那份是原字节。
     */
    private fun decodeForDisplay(raw: ByteArray, maxSide: Int = 720): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > maxSide * 2) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    }

    /** 已经解过的就现拿（同步、不读库）：滑动中能立刻画出来的那一部分。 */
    fun cached(id: String): Bitmap? = synchronized(cache) { cache[id] }

    /** 读一张图。`null` = 读不到（附件被删、base64 坏了、原生层没加载）。 */
    suspend fun bitmap(databasePath: String, id: String): Bitmap? =
        bitmaps(databasePath, listOf(id))[id]

    /**
     * 一次取多张（D354）：**一个句柄**读多张图。
     *
     * 以前每张图各走一次 `withStorageHandle`，也就是每张各付一次 `open`
     * （`quick_check` + L3 全表扫，15.8 MB 的库上约 500 ms）——一条消息带四张图
     * 就是两秒，滚动时每进一屏再来一遍。
     */
    suspend fun bitmaps(databasePath: String, ids: List<String>): Map<String, Bitmap?> =
        withContext(Dispatchers.IO) {
            val wanted = ids.distinct()
            val missing = wanted.filter { cached(it) == null }
            if (missing.isNotEmpty()) {
                val loaded: Map<String, Bitmap?> = withStorageHandle(databasePath) { handle ->
                    val out = LinkedHashMap<String, Bitmap?>()
                    for (id in missing) {
                        out[id] = NmoiFfi.attachment(handle, id).mapCatching { envelope ->
                            val data = envelope.optString("data", "")
                            if (data.isEmpty()) error("附件 $id 没有字节")
                            val raw = Base64.decode(data, Base64.NO_WRAP)
                            decodeForDisplay(raw) ?: error("附件 $id 解不成图片")
                        }.getOrNull()
                    }
                    Result.success(out as Map<String, Bitmap?>)
                }.getOrDefault(emptyMap())
                for ((id, bitmap) in loaded) {
                    if (bitmap != null) cachePut(id, bitmap)
                }
            }
            wanted.associateWith { cached(it) }
        }
}
