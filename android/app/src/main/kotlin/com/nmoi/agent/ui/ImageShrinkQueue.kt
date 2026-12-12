package com.nmoi.agent.ui

import android.content.Context
import java.io.File

/**
 * MCP 图片的尺寸处理（D550）：工具刚写进 `sessions/<id>/images/` 的那几张，
 * 按用户在设置里定的规矩压一遍，**原地覆盖**。
 *
 * # 为什么在这里，不在 core
 *
 * core 不解码图像（引一个解码器就是几 MB），而平台侧本来就有 `BitmapFactory` +
 * `Bitmap.compress`——`ImageCompress.kt` 一直在给聊天发图用。同一件事只有一个实现。
 *
 * # 时机
 *
 * MCP 图落盘之后、**下一次请求之前**。`attach_context_images` 在每次请求前都会
 * 按文件名重读盘上的字节，所以只要在这之间压好，下一次请求带上去的就是压过的那份。
 *
 * 与 [FrameQueue] 同一个位置：轮询那一拍。区别是那边 core 在**等**（等帧出现），
 * 这边 core 不等——它下一次请求自然就读到了。所以这里失败也不拦任何东西。
 *
 * # 为什么按文件名认
 *
 * core 落盘时的名字是 `mcp-<序号>.<ext>`（`view_media::adopt`）。带这个前缀的
 * 只可能是 MCP 工具给的图，用户发的附件与 `View-Media` 拉进来的都是别的名字。
 *
 * # 压完写回原文件名
 *
 * 不换名字：清单里存的就是这个名字，换了名要两处一起改，而中间任何一步出错
 * 都会变成"清单里有一项、盘上没有这个文件"。
 */
internal object ImageShrinkQueue {

    /**
     * core 给 MCP 图用的文件名前缀，与 `view_media::adopt` 里那个拼法一字不差。
     *
     * 完整形状是 `mcp-<批次:8位hex>-<序号>.<ext>`——**带批次**是因为同一会话
     * 第二次调用不能覆盖上一轮那张（D551）。前缀本身没变，所以这里不用跟着改。
     */
    const val PREFIX = "mcp-"

    /** 已经处理过的文件（按会话）。同一个文件不压第二遍。 */
    private val done = HashMap<String, MutableSet<String>>()

    /**
     * 这个名字是不是 core 给 MCP 图用的那一种。
     *
     * 判据写在这里而不是散在 `handle` 里：测试要能单独验它，而"哪张该压"
     * 是这一层最要紧的一条——认错了就会把用户发的图也压一遍（那是白干），
     * 或者一张都认不出来（那是没做）。
     */
    fun isMcpImage(name: String): Boolean {
        if (!name.startsWith(PREFIX)) return false
        // 前缀之后要真的有东西，而且扩展名认得出来：`mcp-.png.bak` 这种不算。
        val rest = name.removePrefix(PREFIX)
        return rest.isNotEmpty() && mimeOf(name) != null
    }

    /** 这个文件是不是已经处理过。测试与排查用。 */
    fun processed(session: String, file: String): Boolean =
        synchronized(done) { done[session]?.contains(file) == true }

    /** 清掉记录（会话切换、测试）。 */
    fun forget(session: String) {
        synchronized(done) { done.remove(session) }
    }

    /**
     * 扫一遍这个会话的图片目录，把还没压过的 MCP 图压掉。返回**这一次压了几张**。
     *
     * 调用方要放在 IO 线程上：解码一张 2560×1440 的 PNG 是几十毫秒。
     *
     * @param limits 用户设置的那一套。`enabled = false` 时直接返回 0——
     *   关掉压缩是用户的明确选择，不该被"这是 MCP 的图"绕过。
     */
    fun handle(context: Context, session: String, limits: ImageLimits): Int {
        if (!limits.enabled) return 0
        val dir = ToolingRepository.sessionImagesRoot(context, session)
        if (!dir.isDirectory) return 0
        val seen = synchronized(done) { done.getOrPut(session) { mutableSetOf() } }
        var compressed = 0
        // 按名字排序：稳定，测试里好断言；也让日志读起来是顺序的。
        val files = dir.listFiles()
            ?.filter { it.isFile && isMcpImage(it.name) }
            ?.sortedBy { it.name }
            .orEmpty()
        for (file in files) {
            // 同一个文件不压第二遍：100 ms 一轮的轮询会把它扫十几次。
            //
            // 写成"取一个布尔再判"而不是 `synchronized { continue }`：
            // `synchronized` 是 inline 函数，里面 `continue` 要开实验性的
            // "break continue in inline lambdas"，而为一个跳过多开一个编译开关不值当。
            val first = synchronized(seen) { seen.add(file.name) }
            if (!first) continue
            val mime = mimeOf(file.name) ?: continue
            val raw = runCatching { file.readBytes() }.getOrNull() ?: continue
            val result = runCatching { ImageCompress.apply(raw, mime, limits) }.getOrNull()
                ?: continue
            // `apply` 已经判过"压完反而更大就退回原图"（`resized=false, reencoded=false`）。
            // 那一种不必写盘——写回去的是同一份字节。
            if (!result.resized && !result.reencoded) continue
            runCatching { file.writeBytes(result.bytes) }
                .onSuccess { compressed += 1 }
                .onFailure { NLog.w("MCP", "压完写不回去：${file.name}（${it.message}）") }
        }
        return compressed
    }

    /** 按扩展名推 mime。只认 `adopt` 会写出来的那四种。 */
    fun mimeOf(name: String): String? = when (name.substringAfterLast('.', "")) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> null
    }
}
