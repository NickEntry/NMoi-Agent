package com.nmoi.agent.ui

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 把 App 私有目录里有什么读出来（D426）。
 *
 * 只读**自己家**：`filesDir` 与 `cacheDir`，走 `File.listFiles()` 递归。不需要越界检查——
 * 这两个目录是 App 私有的，越界的意思在这里不存在；而工作区那套 `nmoi_workspace_*`
 * 是给"模型与用户一起改文件"用的，拿来量磁盘占用是另一件事（它还会把忽略清单算进去）。
 *
 * 两件事必须做对：
 *
 * 1. **符号链接不跟**：`filesDir` 里可能有指向 `nativeLibraryDir` 的链接（`envir/lib/` 那两个），
 *    跟过去会把 APK 里的 13 MB 算成沙箱环境。判据是 `canonicalPath` 去重。
 * 2. **每一项都要能对上账**：`StorageUsage.kindOf` 认不出的归「其他」，不丢。
 */
internal object StorageRepository {

    /** 一次扫描的结果。`entries` 里每一条都带"归哪一项"。 */
    data class Scan(
        val entries: List<UsageEntry>,
        /** 扫的时候跳过的路径（符号链接、读不了的目录）。界面上要能说出来。 */
        val skipped: List<String>,
    ) {
        val buckets: List<UsageBucket> get() = StorageUsage.buckets(entries)
        val total: Long get() = StorageUsage.total(entries)
    }

    /**
     * 扫一遍。**不报进度**：App 私有目录正常几千个文件，一秒钟内扫完；
     * 真有上万个（工作区里放着 node_modules）时界面上那个转圈也只转一两秒。
     */
    suspend fun scan(context: Context): Scan = withContext(Dispatchers.IO) {
        val roots = listOf(
            // `filesDir` 的路径前缀是空的：相对路径就相对它。
            context.filesDir to "",
            // `cacheDir` 的每一条都加 `cache/` 前缀，否则它会被认成「其他」。
            context.cacheDir to "cache/",
        )
        val entries = mutableListOf<UsageEntry>()
        val skipped = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        for ((root, prefix) in roots) {
            if (!isRealDirectory(root)) continue
            walk(root, prefix, entries, skipped, seen)
        }
        Scan(entries = entries, skipped = skipped)
    }

    private fun walk(
        dir: File,
        prefix: String,
        out: MutableList<UsageEntry>,
        skipped: MutableList<String>,
        seen: MutableSet<String>,
    ) {
        val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        // 环与重复都挡在这里：`envir/lib/` 里那两个链接指回 nativeLibraryDir，
        // 跟过去会把 APK 的内容算进沙箱环境。
        if (!seen.add(key)) {
            skipped += "$prefix（已经走过，或是链接）"
            return
        }
        for (file in dir.listFiles().orEmpty()) {
            val relative = if (prefix.isEmpty()) file.name else "$prefix${file.name}"
            // 判断走不跟随链接的版本：`file.isDirectory` 会跟随，于是
            // `workspace/link -> /data/...` 会被当成目录走进去，把根外的文件算进
            // 存储页，而那一行的"删除"也会删到根外去（审查第 1.3 条）。
            // 链接本身仍然列进 `skipped`，界面上要说出来——铁律②不允许"看不见的东西"。
            when {
                isRealDirectory(file) -> walk(file, "$relative/", out, skipped, seen)
                isRegularFileNoFollow(file) -> {
                    val bytes = runCatching { file.length() }.getOrDefault(0L)
                    out += UsageEntry(
                        kind = StorageUsage.kindOf(relative),
                        relative = relative,
                        bytes = bytes,
                    )
                }
                // 符号链接 / 设备节点：不算，但要说出来。
                else -> skipped += relative
            }
        }
    }

    /**
     * 某一项底下的文件清单（子页用）。返回的是**绝对路径 + 相对路径 + 大小 + 时间**，
     * 因为子页要能点开、要能删、要能排序。
     */
    data class Item(
        val relative: String,
        val file: File,
        val bytes: Long,
        val modifiedMs: Long,
        /** 目录行：子页里点进去是它底下那一层。 */
        val isDir: Boolean,
    )

    /**
     * 列某一项的文件。
     *
     * `directories = true` 的那几项（工作区 / 沙箱 / 技能）只列**第一层**：
     * 一屏摊平整棵树没有意义，用户要的是"进哪个目录"。
     */
    suspend fun items(context: Context, kind: StorageKind): List<Item> = withContext(Dispatchers.IO) {
        val scan = scan(context)
        val matched = scan.entries.filter { it.kind == kind }
        matched.mapNotNull { entry ->
            val file = absolute(context, entry.relative) ?: return@mapNotNull null
            Item(
                relative = entry.relative,
                file = file,
                bytes = entry.bytes,
                modifiedMs = runCatching { file.lastModified() }.getOrDefault(0L),
                isDir = false,
            )
        }.sortedByDescending { it.bytes }
    }

    /** 相对路径 → 绝对文件。`cache/` 前缀回到 `cacheDir`，其余回 `filesDir`。 */
    fun absolute(context: Context, relative: String): File? {
        val clean = relative.trimStart('/')
        if (clean.isEmpty()) return null
        if (clean.startsWith("cache/")) {
            return File(context.cacheDir, clean.removePrefix("cache/"))
        }
        return File(context.filesDir, clean)
    }

    /**
     * 这一条相对路径删得吗。
     *
     * 扫描（[walk]）会经过符号链接目录，于是 `relative` 可能是一条"经由链接"的路径；
     * 直接 `delete()` 就删到链接指向的地方去了（审查第 1.3 条）。
     *
     * 判据：每一级祖先都真实存在、都是目录、都不是链接（[ancestorsStayInside]），
     * 最后一项是**不跟随链接**的普通文件。
     */
    private fun isSafeToDelete(context: Context, relative: String): Boolean {
        val clean = relative.trimStart('/')
        if (clean.isEmpty()) return false
        if (clean.contains("..")) return false
        val base = if (clean.startsWith("cache/")) {
            context.cacheDir
        } else {
            context.filesDir
        }
        val stripped = if (clean.startsWith("cache/")) clean.removePrefix("cache/") else clean
        if (!ancestorsStayInside(base, stripped)) return false
        return isRegularFileNoFollow(File(base, stripped))
    }

    /** 一次分页取多少会话：C 那一层的硬上限就是 200。 */
    private const val SESSION_PAGE = 200L

    /**
     * 会话 id → 标题。**不带助手过滤**（存储页的会话不属于某一个助手）。
     *
     * 读不到就回空表：界面那边会退回「（没有标题） · 短id」。这不是兜底掩盖错误——
     * 会话目录在盘上、名字读不出来时，用户仍然要能点进去看它有哪些文件。
     * 但**不编名字**：编一个「未知会话」会让两条不同的会话看起来像同一条。
     */
    suspend fun sessionTitles(databasePath: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            withStorageHandle(databasePath) { handle ->
                runCatching {
                    val titles = mutableMapOf<String, String>()
                    var offset = 0L
                    while (true) {
                        val page = JSONObject(
                            NativeBridge.listAllConversationsJson(handle, SESSION_PAGE, offset),
                        )
                        if (!page.ok()) error(page.errorText())
                        val items = page.optJSONArray("items") ?: break
                        for (index in 0 until items.length()) {
                            val row = items.optJSONObject(index) ?: continue
                            val id = row.optString("id")
                            if (id.isNotEmpty()) titles[id] = row.optString("title")
                        }
                        // 取回条数不足一页就是最后一页；到这儿还没完就继续翻。
                        if (items.length() < SESSION_PAGE) break
                        offset += SESSION_PAGE
                    }
                    titles
                }
            }.getOrElse { emptyMap() }
        }

    /** 缓存目录当前占多少（**不含目录本身**，只算内容）。清空之后这里会变 0。 */
    suspend fun cacheBytes(context: Context): Long = withContext(Dispatchers.IO) {
        var bytes = 0L
        val pending = ArrayDeque<File>()
        context.cacheDir.listFiles().orEmpty().forEach { pending.addLast(it) }
        while (pending.isNotEmpty()) {
            val file = pending.removeLast()
            when {
                isRealDirectory(file) -> file.listFiles().orEmpty().forEach { pending.addLast(it) }
                isRegularFileNoFollow(file) -> bytes += runCatching { file.length() }.getOrDefault(0L)
            }
        }
        bytes
    }

    /**
     * 清空缓存目录的**内容**，不删目录本身。
     *
     * 目录本身要留着：7z 导出的临时包、备份的临时库都 `File(cacheDir, …)`，
     * 目录没了不会"自动重建"，下一步会直接失败。（`cacheDir` 由系统建，但删掉之后
     * 到系统重建之间有一个窗口，而这个窗口正好是导出与备份在用的那一段。）
     *
     * 返回清掉了多少字节。**符号链接不跟**：用 `deleteTreeNoFollow` 与 `File.delete`。
     */
    suspend fun clearCache(context: Context): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            var freed = 0L
            for (child in context.cacheDir.listFiles().orEmpty()) {
                // 判目录与真删用同一套判据：链接当普通条目删（删的是链接本身）。
                val isDir = isRealDirectory(child)
                val size = if (isDir) StorageTree.measure(child).bytes
                else runCatching { child.length() }.getOrDefault(0L)
                if (isDir) deleteTreeNoFollow(child) else child.delete()
                freed += size
            }
            freed
        }
    }

    /**
     * 删掉一组文件（多选删除）。**返回真的删掉了几个**。
     *
     * # 图片与文件这两项必须连库里的行一起删
     *
     * 它们是 `attachments` 表里的记录。只删盘上那份，库里会留下一行指向不存在文件的
     * 附件——消息气泡上那块芯片还在，点开什么都没有。那正是铁律②要挡的
     * "库里每样东西都要能在界面上指出来"被反过来破坏的样子。
     *
     * 所以这两项走 `delete_attachment`（行与文件一起删）；表里查不到的那份是孤儿文件
     * （写库与落盘之间断过），直接删盘上的就行。
     *
     * 不删目录：目录里的文件由调用方逐个传进来。这样"删了一半"是可数的，
     * 而不是一句"删掉了 3 个目录"然后盘上还留着空壳。
     */
    suspend fun delete(
        context: Context,
        kind: StorageKind,
        relatives: List<String>,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (kind == StorageKind.Images || kind == StorageKind.Files) {
                return@runCatching deleteWithLibrary(context, relatives)
            }
            var removed = 0
            for (relative in relatives) {
                val file = absolute(context, relative) ?: continue
                // 库文件不在这里拦：`kindOf` 已经把 `nmoi.db` 归到「聊天记录」，
                // 而那一项在界面上不给删除按钮。这里再加一道会掩盖界面上的错。
                //
                // 但**路径本身**要拦：`relative` 来自上面的扫描，而扫描会经过
                // 符号链接目录，`delete()` 就删到链接指向的地方去了（审查第 1.3 条）。
                // 判据是"每一级祖先都真实存在、都是目录、都不是链接"，且最后一项是普通文件。
                if (!isSafeToDelete(context, relative)) continue
                if (file.delete()) removed += 1
            }
            removed
        }
    }

    /** 图 Attachments 表里那条记录走 `delete_attachment`；查不到就按孤儿文件删。 */
    private suspend fun deleteWithLibrary(
        context: Context,
        relatives: List<String>,
    ): Int {
        val databasePath = ProviderRepository.databasePath(context)
        val byPath = AttachmentStore.listAll(databasePath).getOrElse {
            // 读不到库时**不猜**：按孤儿文件删会把"有记录的附件"删成孤儿。
            error("读不到附件清单，删不了（${it.message}）")
        }.mapNotNull { row -> row.path?.let { path -> path to row.id } }.toMap()

        var removed = 0
        for (relative in relatives) {
            val file = absolute(context, relative) ?: continue
            val id = byPath[file.absolutePath]
            if (id != null) {
                if (AttachmentStore.delete(databasePath, id).getOrDefault(false)) removed += 1
            } else if (isSafeToDelete(context, relative) && file.delete()) {
                removed += 1
            }
        }
        return removed
    }
}
