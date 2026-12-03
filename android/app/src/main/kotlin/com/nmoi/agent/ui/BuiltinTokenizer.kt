package com.nmoi.agent.ui

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 随包带的兜底词表（D496）：`deepseek-ai/DeepSeek-V4.1-Flash-1017` 的 `tokenizer.json`。
 *
 * 为什么落到文件而不是像模型快照那样直接读 assets：Rust 侧按**路径**加载词表
 * （`tokens::hf::cache()`），它手里没有 AssetManager。所以第一次用到时把 assets 里
 * 那一份拷到 `files/tokenizers/`，之后把路径交给 core。
 *
 * 三件必须做对的事：
 *
 * 1. **写完才发**：先写 `.tmp`，字节数对上再改名。半份词表留在盘上比没有更糟——
 *    下一次会以为它已经好了。
 * 2. **改名要真的换掉旧的**：同一目录下 `renameTo` 是原子的，但目标已存在时先删一次，
 *    不留"改了一半"的中间态。
 * 3. **拷不动不拦这一轮**：返回 `null`，调用方退回 tiktoken（级别如实报 l1）。
 *    词表是"算得更准"，不是"能跑起来"的前提。
 *
 * 许可：MIT，版权与全文在仓库 `LICENSES/MIT-deepseek-tokenizer.txt`。
 */
internal object BuiltinTokenizer {
    /** assets 里的路径（`src/main/assets` 整个打进包）。 */
    const val ASSET = "tokenizers/builtin-1017.json"

    /** 落地后的文件名。与用户导入的条目同目录，但带固定名字，不进索引、不可删。 */
    const val NAME = "builtin-1017.json"

    /** 拷完之后写这个，内容是字节数。它存在且与文件长度相等，才算盘上那份是完整的。 */
    private const val MARK = "$NAME.ok"

    @Volatile
    private var ready: File? = null

    @Volatile
    private var failed: Boolean = false

    private val gate = Mutex()

    /**
     * 拿到可用的路径。**并发安全**：两个调用同时进来只拷一份。
     *
     * 失败过一次就不再重试（`failed`）：坏掉的是随包带的资产，重试一万次也还是坏的，
     * 而每次重试都是 6.4 MB 的 IO。
     */
    suspend fun ensure(context: Context): File? {
        healthy(ready)?.let { return it }
        if (failed) return null
        return withContext(Dispatchers.IO) {
            gate.withLock {
                healthy(ready)?.let { return@withLock it }
                if (failed) return@withLock null
                val landed = land(context)
                if (landed == null) failed = true else ready = landed
                landed
            }
        }
    }

    /** 盘上那份还在不在（不触发拷贝）：界面拿它说"兜底词表已就绪"。 */
    fun prepared(context: Context): File? = healthy(File(TokenizerProfileStore.dir(context), NAME))

    private fun healthy(file: File?): File? =
        file?.takeIf { it.isFile && it.length() > 0L }

    private fun land(context: Context): File? {
        val dir = TokenizerProfileStore.dir(context)
        val target = File(dir, NAME)
        val mark = File(dir, MARK)

        // 已经在盘上、而且记的字节数对得上：不动它（绝大多数情况走这条）。
        val marked = mark.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
        if (target.isFile && marked != null && marked == target.length()) {
            return target
        }

        val temp = File(dir, "$NAME.tmp")
        return runCatching {
            context.assets.open(ASSET).use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            val bytes = temp.length()
            if (bytes <= 0L) error("拷出来是空的")
            if (target.exists() && !target.delete()) error("旧的那份删不掉")
            if (!temp.renameTo(target)) error("改名失败")
            mark.writeText(bytes.toString())
            NLog.i("Token", "内置词表落地：$bytes 字节 → ${target.absolutePath}")
            target
        }.getOrElse { error ->
            temp.delete()
            NLog.w("Token", "内置词表没落地：${error.message}")
            null
        }
    }
}