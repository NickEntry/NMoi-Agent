package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 备份的**导入**（D464 / D471）。
 *
 * # 一份清单，两个方向
 *
 * 用户勾了哪几项导出，导回来就该收哪几项。所以 [BackupContent.Selection] 同时决定
 * 导出什么与导入什么——两处各写一份的话，迟早不一致，而那时用户会以为是文件坏了。
 *
 * # 数据库要等下一次冷启动才换
 *
 * 7z 解开之后 `nmoi.db` 落在缓存里，**不能就地覆盖**正在用的那一份：
 * 库是 WAL 模式，`-wal` / `-shm` 还挂着，覆盖主文件之后那两个旁路文件描述的是
 * 另一份库的页——读出来是错乱数据，而界面上只会表现为"会话乱了"。
 *
 * 所以走两段：这里把库落成 `nmoi.db.restore-pending`，下一次冷启动、**在任何
 * 读库之前**由 [applyPendingDatabase] 换进去（删主文件与两个旁路 → rename）。
 * 换的时候还没有人打开库，那是最干净的一刻。
 *
 * # 两种方式（D474）
 *
 * - **合并**：按条目逐条写回，同名覆盖、不同名保留。导入是"把这些东西带回来"，
 *   不是"把别的东西删掉"。
 * - **完全覆盖**：先把选中的那几项**清空**，再把备份写上去。用户 2026-11-30 定的：
 *   「完全覆盖的话，校验完成后会把选择项全清然后把备份加载上」。
 *
 * 覆盖只清**备份里真有**的项。备份里没有的项清掉等于"删了却什么都没换回来"，
 * 那是纯损失——用户勾着十项、包里只有三项，清十项是灾难。
 *
 * # 先造合并结果，校验过了才写（D479）
 *
 * 原来是一边解一边往 `filesDir` 里写：写一半失败，盘上就是"一半新一半旧"，
 * 而用户看到的是"导入失败"——他不知道哪些已经变了。
 *
 * 现在分三步，**第三步之前 `filesDir` 一个字节都不动**：
 *
 * 1. 解包到 `cacheDir/nmoi-restore-*`（已有）；
 * 2. **合并库**：`nmoi_storage_merge_json` 把"现有库 + 备份库"合到
 *    staging 下的 `merged/nmoi.db`，并在那一份上跑
 *    `integrity_check` + `foreign_key_check` + schema 版本。不过就把结果删掉、
 *    报出哪一条不过；
 * 3. 校验过了才落盘：库落成 `nmoi.db.restore-pending`（等冷启动换），
 *    文件按条目写回。
 *
 * 顺序仍是**先解包、再清空、最后写入**。解包放在最前，是因为它是唯一会因文件
 * 损坏而失败的一步；失败时本机一个字节都还没动。反过来（先清再解）一旦包是坏的，
 * 用户既没了本机数据、也没拿到备份。
 *
 * # 覆盖模式：先留回滚副本，再写（D630）
 *
 * "先清空、再写入"那两步之间原本是裸的：清完写到一半失败（盘满、IO 错、进程被杀），
 * 用户手里既没有旧数据、也没有新数据。现在覆盖模式先把要清掉的旧文件**搬进**
 * `filesDir/nmoi.restore-rollback/`，全部写完才提交（rename 成 `.done` 再删）；
 * 中途失败按清单把这次写进去的删掉、把旧的搬回去。进程被杀则由
 * [recoverRollback] 在下次启动时收尾。清单与两个阶段见 [RestoreRollback]。
 */
internal object BackupImport {

    /**
     * 恢复方式（D474）。
     *
     * 两种都要有：合并适合"只补回几项"，完全覆盖适合"这台机器上的东西不要了，
     * 整个换回备份那一刻的样子"。少一个，另一种就得靠用户手动去存储管理里清，
     * 而那一步会连带清掉他没打算清的东西。
     */
    enum class Mode {
        /** 同名覆盖，别的不删。 */
        Merge,

        /** 先清空备份里真有的那几项，再写入。 */
        Overwrite,
    }

    /** 包里那份说明文件的名字（与 [BackupExport.MANIFEST] 同一个）。 */
    private const val MANIFEST = BackupExport.MANIFEST

    /** 当前应用能读的最高格式版本。 */
    private const val FORMAT = 1

    /** 等下一次冷启动换进去的那一份库。 */
    private const val PENDING_DB = "nmoi.db.restore-pending"

    /** 换库时旧库先挪到这里；新库确认能开之后才删（见 [confirmRestoredDatabase]）。 */
    private const val PREVIOUS_DB = "nmoi.db.restore-previous"

    /** 这一次进程里试过换库了没有（D596）：Activity 重建不该再换一次。 */
    @Volatile
    private var appliedInProcess = false

    /** 合并时的基准摘要（D596）：换库前比对当前库，判断合并结果有没有过期。 */
    private const val META = "nmoi.db.restore-meta"

    /** 旧库旁路文件挪到一边时的前缀（换库失败要原样放回）。 */
    private const val SIDE_PREFIX = "nmoi.db.restore-side"

    /**
     * 冷启动时把待换的库换进去。返回一句给日志/界面用的话；没有待换的返回 null。
     *
     * **必须在任何读库之前调**：`MainActivity.onCreate` 里紧挨着 `StorageGate.ensure`。
     * 幂等——第二遍跑时 pending 已经不在了，什么都不做。
     *
     * 换库前先给旧库做一份一致快照（D596）：直接 rename 主文件会把 `-wal` 里已提交的
     * 页留在原地丢掉，回滚副本就不完整了。快照的摘要同时用来判断"导入之后本机库
     * 有没有再变过"——变了说明合并结果已经过期，中止并提示重新导入。
     */
    fun applyPendingDatabase(filesDir: File, context: Context? = null): String? {
        // 进程级只做一次（D596）：Activity 重建（旋转、换图标 alias）会再走一遍
        // `onCreate`，那时库可能已经被别的页面打开过——再换一次就会撞上正在用的
        // 连接与旁路文件。冷启动才是唯一干净的一刻。
        if (appliedInProcess) return null
        appliedInProcess = true
        val pending = File(filesDir, PENDING_DB)
        val temp = File(filesDir, "$PENDING_DB.tmp")
        if (temp.exists()) runCatching { temp.delete() }
        if (!pending.isFile) return null
        if (!sqliteHeaderOk(pending)) {
            return rememberProblem(
                context,
                "待换的库不完整（${pending.length()} 字节），这次没换；请重新导入",
            )
        }
        val target = File(filesDir, "nmoi.db")
        val previous = File(filesDir, PREVIOUS_DB)
        val swap = File(filesDir, "$PREVIOUS_DB.swap")
        if (!target.isFile && swap.isFile) {
            // 上一次换库在两步 rename 之间被杀：先把旧库放回原位再接着走。
            if (!runCatching { swap.renameTo(target) }.getOrDefault(false)) {
                return rememberProblem(
                    context,
                    "上一次换库留下的旧库放不回原位（${swap.name}），这次没换；下次启动再试",
                )
            }
        }
        val hadOld = target.isFile
        var snapshotOk = false
        var snapshotDigest = ""
        var snapshotNote = ""
        if (hadOld) {
            if (!NativeBridge.loaded) {
                return rememberProblem(
                    context,
                    "原生层没加载，旧库没法做快照，这次没换；下次启动再试",
                )
            }
            val spec = JSONObject()
                .put("src", target.absolutePath)
                .put("dest", previous.absolutePath)
                .toString()
            val snap = runCatching { JSONObject(NativeBridge.storageSnapshotJson(spec)) }.getOrNull()
            if (snap == null) {
                snapshotNote = "旧库快照调用失败"
            } else if (!snap.ok()) {
                snapshotNote = "旧库快照没做成（${snap.errorText()}）"
            } else if (!snap.optBoolean("verified", false)) {
                val first = snap.optJSONArray("problems")?.optString(0).orEmpty()
                snapshotNote = "旧库快照没通过校验" + if (first.isEmpty()) "" else "（$first）"
            } else {
                snapshotOk = true
                snapshotDigest = snap.optString("digest", "")
            }
            if (!snapshotOk) {
                // 快照没成：表单上那句"旧库快照"是假话，先清掉它再走改名那条路。
                runCatching { previous.delete() }
            }
        }
        val meta = readMeta(filesDir)
        val baseDigest = meta?.baseDigest.orEmpty()
        // 没法核对就不换（B4）：缺清单、快照没做成、摘要缺失，都走"保留当前库"那条路。
        val refuse: (String) -> String = { why ->
            runCatching { pending.delete() }
            runCatching { File(filesDir, META).delete() }
            // 旧库原样没动，这份快照只是多余的副本。
            if (hadOld) runCatching { previous.delete() }
            rememberProblem(context, why)
        }
        if (meta == null || meta.mode.isEmpty()) {
            return refuse("待换的库缺核对信息（可能是旧版本的导入），这次没换；请重新导入")
        }
        if (meta.mode != "overwrite" && hadOld) {
            if (!snapshotOk) {
                return refuse(
                    "旧库快照没做成（${snapshotNote.ifEmpty { "原因不明" }}），" +
                        "合并的基线核对不了，这次没换；请重新导入",
                )
            }
            if (baseDigest.isEmpty() || snapshotDigest.isEmpty()) {
                return refuse("合并的基线摘要缺失，这次没换；请重新导入")
            }
            if (baseDigest != snapshotDigest) {
                return refuse("本机库在导入之后又变过，这份导入已经过期，没有换库；请重新导入")
            }
        }
        // 旧库的旁路文件属于**旧库**：先挪到一边，换库失败时原样放回。
        val movedSides = mutableListOf<Pair<File, File>>()
        for (suffix in listOf("-wal", "-shm")) {
            val from = File(filesDir, "nmoi.db$suffix")
            if (!from.exists()) continue
            val to = File(filesDir, SIDE_PREFIX + suffix)
            runCatching { to.delete() }
            if (!runCatching { from.renameTo(to) }.getOrDefault(false)) {
                for ((a, b) in movedSides) runCatching { b.renameTo(a) }
                return rememberProblem(
                    context,
                    "旧库的旁路文件挪不开（${from.name}），这次没换；下次启动再试",
                )
            }
            movedSides.add(from to to)
        }
        if (hadOld) {
            runCatching { swap.delete() }
            if (!runCatching { target.renameTo(swap) }.getOrDefault(false)) {
                for ((a, b) in movedSides) runCatching { b.renameTo(a) }
                return rememberProblem(
                    context,
                    "旧库挪不开（${target.absolutePath}），这次没换；下次启动再试",
                )
            }
        }
        val moved = runCatching { pending.renameTo(target) }.getOrDefault(false)
        if (!moved) {
            if (hadOld) runCatching { swap.renameTo(target) }
            for ((a, b) in movedSides) runCatching { b.renameTo(a) }
            return rememberProblem(
                context,
                "导入的库换不进去（${target.absolutePath}），这次没换；下次启动再试",
            )
        }
        // 新库已经就位。
        if (!hadOld) {
            for ((_, to) in movedSides) runCatching { to.delete() }
        } else if (snapshotOk) {
            // 一致快照在 previous 里，旧主文件与旁路都可以清掉。
            runCatching { swap.delete() }
            for ((_, to) in movedSides) runCatching { to.delete() }
        } else {
            // 快照没成：旧主文件与旁路原样留成 previous（手动回滚三件一起改名）。
            runCatching { previous.delete() }
            runCatching { swap.renameTo(previous) }
            for ((_, to) in movedSides) {
                val keep = File(filesDir, PREVIOUS_DB + to.name.removePrefix(SIDE_PREFIX))
                runCatching { keep.delete() }
                runCatching { to.renameTo(keep) }
            }
        }
        runCatching { File(filesDir, META).delete() }
        if (context != null) forgetPendingProblem(context)
        return "已换入导入的数据库（${target.length()} 字节）" +
            when {
                !hadOld -> ""
                snapshotOk -> "；旧库快照留在 ${previous.name}"
                else -> "；$snapshotNote，旧库按原样留在 ${previous.name}"
            }
    }

    /** 文件头是不是一份 SQLite 库（"SQLite format 3" + NUL）。 */
    private fun sqliteHeaderOk(file: File): Boolean {
        if (!file.isFile || file.length() < 100) return false
        return runCatching {
            val head = ByteArray(16)
            file.inputStream().use { stream ->
                if (stream.read(head) != head.size) return@use false
            }
            String(head, Charsets.US_ASCII) == "SQLite format 3\u0000"
        }.getOrDefault(false)
    }

    /** 待换库的核对信息（B4）：模式与基准摘要。缺失 = 老版本的导入，没法核对。 */
    private data class PendingMeta(val mode: String, val baseDigest: String)

    private fun readMeta(filesDir: File): PendingMeta? {
        val file = File(filesDir, META)
        if (!file.isFile) return null
        return runCatching {
            val row = JSONObject(file.readText())
            PendingMeta(
                mode = row.optString("mode", ""),
                baseDigest = row.optString("base_digest", ""),
            )
        }.getOrNull()
    }

    /** 把待换的库写成 `.tmp` → fsync → 原子替换（D596）。返回成没成（B4：失败要报，不能当写好了）。 */
    private fun writePending(filesDir: File, origin: File): Boolean {
        val pending = File(filesDir, PENDING_DB)
        val temp = File(filesDir, "$PENDING_DB.tmp")
        runCatching { temp.delete() }
        return try {
            java.io.FileOutputStream(temp).use { out ->
                origin.inputStream().use { input -> input.copyTo(out) }
                out.flush()
                out.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    temp.toPath(),
                    pending.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (unsupported: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    temp.toPath(),
                    pending.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            true
        } catch (failure: Throwable) {
            NLog.w("Backup", "待换库写不进去：${failure.message}")
            false
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }

    /** 记下合并时的基准摘要与模式：换库前拿它判断本机库有没有再变过（D596 / B4）。 */
    private fun writeMeta(filesDir: File, baseDigest: String, mode: Mode): Boolean {
        val meta = File(filesDir, META)
        val temp = File(filesDir, "$META.tmp")
        return runCatching {
            temp.writeText(
                JSONObject()
                    .put("base_digest", baseDigest)
                    .put("mode", if (mode == Mode.Merge) "merge" else "overwrite")
                    .put("at", System.currentTimeMillis())
                    .toString(),
            )
            if (!temp.renameTo(meta)) {
                meta.delete()
                temp.renameTo(meta)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * 换库失败的那句话，留在盘上（D489）。
     *
     * 为什么不能只写日志：失败之后 `restore-pending` 会一直躺在 `filesDir` 里，
     * 而界面上只有一行"有一份导入的库在等下次启动换进去"——用户看不出它**已经**
     * 试过一次、也不知道为什么没成（库坏了？被占着？）。那句话必须留在能看见的地方。
     *
     * 存 `SharedPreferences` 而不是另一个文件：它只是一句话，且必须跟着 App 一起被清掉；
     * 多一个文件就多一个"删不干净"的地方。
     */
    private const val PREFS = "nmoi.restore"
    private const val KEY_PROBLEM = "pending_problem"
    private const val KEY_AT = "pending_problem_at"

    private fun rememberProblem(context: Context?, message: String): String {
        if (context != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PROBLEM, message)
                .putLong(KEY_AT, System.currentTimeMillis())
                .apply()
        }
        return message
    }

    /**
     * 上一次换库为什么没成（给界面）。`null` = 没失败过，或者失败记录已经被放弃/换成功了。
     *
     * 带一个时间戳：同一句话隔了三天还挂着，用户会以为刚才又失败了一次。
     */
    fun pendingProblem(context: Context): String? {
        val store = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val text = store.getString(KEY_PROBLEM, null)?.takeIf { it.isNotBlank() } ?: return null
        val at = store.getLong(KEY_AT, 0L)
        if (at <= 0L) return text
        val minutes = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0L)
        val whenText = when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "$minutes 分钟前"
            minutes < 60 * 24 -> "${minutes / 60} 小时前"
            else -> "${minutes / (60 * 24)} 天前"
        }
        return "$whenText：$text"
    }

    /** 放弃待换的库之后，那条失败记录也该跟着走。 */
    fun forgetPendingProblem(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_PROBLEM)
            .remove(KEY_AT)
            .apply()
    }

    /**
     * 启动时扫一遍 `cacheDir`，删掉我们自己的中间产物（D479 / 计划 §B.5）。
     *
     * 判据（前缀、不看时间）与理由在 [CacheSweep]——那一份能单独测，
     * 而"删错东西"不该等到真机才发现。
     *
     * 返回删掉了几个（给日志）。
     */
    fun sweepCache(cacheDir: File): Int = CacheSweep.sweep(cacheDir)

    /**
     * 有一份导入等着换库吗（`nmoi.db.restore-pending` 在不在）。
     *
     * 界面上要能看见它、也要能放弃它：换库失败（或者用户导完再没打开过应用）时
     * 它会一直躺在 `filesDir` 里，而**没有任何入口能指出它存在**——那正好撞在
     * 铁律 ② 上（不许有"看不见的东西"）。
     */
    fun pendingDatabase(filesDir: File): File? =
        File(filesDir, PENDING_DB).takeIf { it.isFile }

    /** 放弃那份待换的库。返回删掉了几个字节（0 = 本来就没有）。 */
    fun discardPendingDatabase(filesDir: File): Long {
        val pending = File(filesDir, PENDING_DB)
        val size = if (pending.isFile) pending.length() else 0L
        runCatching { pending.delete() }
        runCatching { File(filesDir, META).delete() }
        return size
    }

    /**
     * 新库确认能开之后，删掉留着的那份旧库。由 `MainActivity` 在开库闸放行之后调。
     *
     * 没放行（`Blocked` / `Failed`）就**不调**：那时候旧库是唯一能回去的那一份。
     */
    fun confirmRestoredDatabase(filesDir: File) {
        // 还有待换的库时不能删旧库快照（D596）：换库没成，那份是唯一能回去的。
        if (File(filesDir, PENDING_DB).isFile) return
        runCatching { File(filesDir, PREVIOUS_DB).delete() }
        runCatching { File(filesDir, META).delete() }
        for (suffix in listOf("-wal", "-shm")) {
            runCatching { File(filesDir, SIDE_PREFIX + suffix).delete() }
            runCatching { File(filesDir, PREVIOUS_DB + suffix).delete() }
        }
    }

    /** 有一份旧库留着（上一次导入换库之后还没确认过）。 */
    fun hasPreviousDatabase(context: Context): Boolean =
        File(context.filesDir, PREVIOUS_DB).isFile ||
            File(context.filesDir, PREVIOUS_DB + "-wal").isFile ||
            File(context.filesDir, PREVIOUS_DB + "-shm").isFile

    /** 有没有等着换的库。界面据此说"重启后生效"。 */
    fun hasPendingDatabase(context: Context): Boolean = pendingDatabase(context.filesDir) != null

    /**
     * 包里收了哪几项。
     *
     * `inspect` 与 `restore` 都要它，而**必须同一份**：`inspect` 拿它算"包里没有哪几项"，
     * `restore` 拿它算"覆盖时清哪几项"。两处各解析一遍，一处认错就变成
     * "卡上说有、实际没清"或者反过来。
     */
    /**
     * 往 [root] 底下这个 [target] 写，安全吗（D567 / 审查 R-04、第 1.2 条）。
     *
     * 三条判据，**缺一条都能被绕过去**：
     *
     * 1. `target` 自己不能是符号链接（`copyTo(overwrite = true)` 会跟随它，
     *    内容就写到链接指向的地方去了）；
     * 2. `target` 的每一级祖先都真实存在、都是目录、且都不是符号链接
     *    （[ancestorsStayInside]）；
     * 3. `target` 的父目录真实路径必须在 `root` 里。
     *
     * 第 2 条是这一版新加的，也是原来的缺口：以前"父目录不存在就放行"，
     * 而 `filesDir/workspace/link -> /data/.../outside` 时条目
     * `workspace/link/sub/file` 的父目录 `sub` 并不存在——放行之后
     * `mkdirs` 会顺着 `link` 在根外建目录，`copyTo` 再把内容写出去。
     *
     * 缺的段**不拒绝**：那是"新建一个目录"，由调用方 `mkdirs` 建出真目录。
     * 关键是"已经存在的那几段"必须干净——可跟随的东西只可能在那几段上。
     */
    private fun safeToWrite(root: File, relative: String): Boolean {
        // 用调用方手里那条**字面**相对路径判祖先，不从 `File` 反推：
        // 反推时一旦用了 `canonicalPath`，链接会被解开，"经由链接的路径"
        // 看起来就成了一条正常路径——正是要拦的那一种。
        if (relative.contains("..")) return false
        val parts = relative.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return false
        if (!ancestorsStayInside(root, relative)) return false

        val target = File(root, relative)
        if (isSymlink(target)) return false
        val parent = target.parentFile ?: return false
        if (!parent.exists()) return true
        // 父目录已存在时再核一次真实路径：`ancestorsStayInside` 看的是"每一段本身"，
        // 这一条看的是"整条解析之后落在哪"——两道一起才盖住中间某段被换成链接。
        val rootReal = runCatching { root.canonicalPath }.getOrNull() ?: return false
        val parentReal = runCatching { parent.canonicalPath }.getOrNull() ?: return false
        return parentReal == rootReal || parentReal.startsWith(rootReal + File.separator)
    }

    private fun kindsOf(manifest: JSONObject): Set<BackupContent.Kind> {
        val content = manifest.optJSONObject("content")
        val array = content?.optJSONArray("on") ?: JSONArray()
        return buildSet {
            for (index in 0 until array.length()) {
                BackupContent.Kind.of(array.optString(index))?.let { add(it) }
            }
        }
    }

    /** 包里排除过的工作区。 */
    private fun workspaceExcludeOf(manifest: JSONObject): Set<String> {
        val content = manifest.optJSONObject("content")
        val array = content?.optJSONArray("workspace_exclude") ?: JSONArray()
        return buildSet {
            for (index in 0 until array.length()) {
                val id = array.optString(index)
                if (id.isNotBlank()) add(id)
            }
        }
    }

    /**
     * 这个包要不要密码（D575）。
     *
     * **只看前 8 字节**，不问密码、不解密：判断"要不要弹密码框"不能依赖密码。
     */
    fun isEncrypted(source: File): Boolean = BackupCrypto.isEncrypted(source)

    /**
     * 打开一个备份包，读它的说明与清单。不解压正文。
     *
     * **加密包在这一层直接拒绝**，让调用方先要密码：没有密码就没有清单可读，
     * 而"猜一个密码试试能不能解开"不该发生在这里。
     *
     * 但**给了密码就解开再读**：密码那一步已经验过一次（UI 那边试解成功才进来），
     * 这里再解一次是因为 `inspect` 是独立入口，不该依赖"调用方刚解过"这种约定。
     * 解出来的明文包在 `finally` 里删掉——它是一份完整的、没有加密的备份。
     */
    suspend fun inspect(
        context: Context,
        source: File,
        password: String? = null,
    ): Result<Inspection> = runCatching {
        if (!NativeBridge.loaded) error("原生层没加载（${NativeBridge.failureMessage ?: "未知原因"}）")
        if (isEncrypted(source)) {
            if (password.isNullOrEmpty()) throw NeedsPassword()
            val plain = File(context.cacheDir, "nmoi-inspect-${System.currentTimeMillis()}.7z")
            try {
                BackupCrypto.decrypt(source, plain, password)
                inspectPlain(context, plain, encrypted = true)
            } finally {
                runCatching { if (plain.exists()) plain.delete() }
            }
        } else {
            inspectPlain(context, source, encrypted = false)
        }
    }

    /** 读一份**已经解密**（或者本来就没加密）的包。 */
    private fun inspectPlain(context: Context, source: File, encrypted: Boolean): Inspection {
        val manifest = readManifest(source)
            ?: error("这个文件里没有 $MANIFEST，不是本应用的备份包")
        val format = manifest.optInt("format", 0)
        if (format <= 0) error("备份包的格式字段读不出来")
        if (format > FORMAT) {
            error("这份备份是更新版本的应用打的（格式 $format），当前只认到 $FORMAT")
        }
        val kinds = kindsOf(manifest)
        val excluded = workspaceExcludeOf(manifest)
        // 条目清单：只数"能落到盘上的文件"，目录不算。有了它才能在按下去之前说清
        // "会收 312 个文件、48 MB"，而不是解完再发现。
        val entries = listEntries(source)
        return Inspection(
            format = format,
            createdAt = manifest.optLong("created_at", 0L),
            kinds = kinds,
            workspaceExclude = excluded,
            bytes = source.length(),
            fileCount = entries.count { !it.isDir },
            unpackedBytes = entries.filter { !it.isDir }.sumOf { it.size },
            encrypted = encrypted,
        )
    }

    /**
     * 这个包是加密的，得先给密码。
     *
     * 单独一个类型而不是一句话：调用方要能把它与"包坏了"分开——
     * 前者弹密码框，后者说"换一份备份"。
     */
    class NeedsPassword : java.io.IOException("这是一份加密备份，需要密码")

    internal data class Inspection(
        val format: Int,
        val createdAt: Long,
        val kinds: Set<BackupContent.Kind>,
        val workspaceExclude: Set<String>,
        val bytes: Long,
        val fileCount: Int,
        val unpackedBytes: Long,
        /** 这一份是不是加密包（D575）。确认页据此说一句"已用你刚输的密码解开"。 */
        val encrypted: Boolean = false,
    ) {
        /** 包里没有、但当前选择里有开着的项：这些导不回来。 */
        fun missing(selection: BackupContent.Selection): List<BackupContent.Kind> =
            BackupContent.Kind.entries.filter { selection.has(it) && it !in kinds }
    }

    /** 包里的一条（只要名字、是不是目录、多大）。 */
    internal data class Entry(val name: String, val isDir: Boolean, val size: Long)

    /**
     * 真正落盘：把包里**当前选择要的**那几项写回 `filesDir`。
     *
     * `source` 可以是 `.7z`，也可以是已经解开的目录（用户手动解过、或者我们自己的
     * 中间形态）。两种都走同一条落盘路径——不然"从 7z 导入"与"从目录导入"
     * 会各自长出一套规则，而规则分叉只会在换机那天暴露。
     */
    suspend fun restore(
        context: Context,
        source: File,
        selection: BackupContent.Selection,
        mode: Mode = Mode.Merge,
        password: String? = null,
        onProgress: (String) -> Unit = {},
    ): Result<Report> = runCatching {
        if (!NativeBridge.loaded) error("原生层没加载")

        // 加密包：先把外层解开成一份普通 `.7z`，之后走同一条路。
        //
        // 解出来的那份明文包**只活在这次调用里**，`finally` 里删掉
        // （见下面 `outer` 的处理）——它是一份完整的、没有加密的备份。
        val encrypted = isEncrypted(source)
        var outer: File? = null
        val working = if (encrypted) {
            if (password.isNullOrEmpty()) throw NeedsPassword()
            onProgress("正在解密…")
            val plain = File(context.cacheDir, "nmoi-restore-plain-${System.currentTimeMillis()}.7z")
            try {
                BackupCrypto.decrypt(source, plain, password)
            } catch (failure: Throwable) {
                // 解不开就当场清掉半截文件：留着它既没用又是明文风险。
                runCatching { if (plain.exists()) plain.delete() }
                throw failure
            }
            outer = plain
            plain
        } else {
            source
        }

        try {
            restoreFrom(context, working, selection, mode, onProgress)
        } finally {
            outer?.let { runCatching { if (it.exists()) it.delete() } }
        }
    }

    /**
     * 真正落盘的那一段（D575 从 `restore` 里拆出来）。
     *
     * 拆开是为了让"解开外层"与"写回内容"各有一个 `finally`：
     * 前者负责删明文包，后者负责删 staging。混在一个函数里，
     * 任何一条早退路径都可能漏掉其中一个。
     */
    private suspend fun restoreFrom(
        context: Context,
        source: File,
        selection: BackupContent.Selection,
        mode: Mode,
        onProgress: (String) -> Unit,
    ): Report {
        val manifest = readManifest(source)
            ?: error("这个文件里没有 $MANIFEST，不是本应用的备份包")
        val format = manifest.optInt("format", 0)
        if (format <= 0) error("备份包的格式字段读不出来")
        if (format > FORMAT) error("这份备份是更新版本的应用打的（格式 $format）")

        val filesDir = context.filesDir
        val staging = File(context.cacheDir, "nmoi-restore-${System.currentTimeMillis()}")
        try {
            // 目录形态直接用；7z 形态先解到缓存。
            val root = if (source.isDirectory) {
                source
            } else {
                onProgress("正在解开备份包…")
                staging.mkdirs()
                if (!staging.isDirectory) error("建不出临时目录：${staging.absolutePath}")
                extract(source, staging)
                staging
            }

            // ---- 第二步：合并库并校验（D479）----
            //
            // 这一步在**清空之前**：它只看两个库文件，不碰 `filesDir`。
            // 合并结果落在 staging 里，校验不过就把它删掉、直接报错——
            // 那时候本机一个字节都还没动。
            var merged: MergeSummary? = null
            var mergedDb: File? = null
            val sourceDb = File(root, "nmoi.db")
            if (selection.has(BackupContent.Kind.Chat) && sourceDb.isFile) {
                onProgress("正在合并数据库…")
                val out = File(root, "merged").apply { mkdirs() }
                val target = File(out, "nmoi.db")
                val base = if (mode == Mode.Merge) {
                    File(filesDir, "nmoi.db").takeIf { it.isFile }
                } else {
                    null
                }
                val result = mergeDatabase(base, sourceDb, target)
                if (result.problems.isNotEmpty()) {
                    // **一个字节都不换**：删掉那份结果，把哪一条不过报出来。
                    runCatching { deleteTreeNoFollow(out) }
                    error("合并结果没通过校验，没有改动本机任何东西：\n" +
                        result.problems.joinToString("\n") { "· $it" })
                }
                merged = result
                mergedDb = target
            }

            // **不跟随符号链接**（D567 / 审查 R-04）：`root` 是从备份包里解出来的
            // 目录，里面可以有指向任何地方的链接。`walkTopDown` 会跟随它们，
            // 于是这一遍既可能读到包外的文件，也可能被一个 `-> .` 拖进无限递归。
            val files = java.nio.file.Files.walk(root.toPath()).use { stream ->
                // `collect(Collectors.toList())` 而不是 `Stream.toList()`：
                // 后者是 Java 16 的 API，Android 上要靠 desugar 才有（minSdk 26）。
                stream.filter { java.nio.file.Files.isRegularFile(it) }
                    .collect(java.util.stream.Collectors.toList())
            }
            val relOf = { file: File ->
                file.absolutePath.removePrefix(root.absolutePath).trimStart('/')
            }
            // 包里**实际收录**的工作区（D596）：覆盖时只清这一批。
            // 导出时排除掉的工作区，包里没有它的副本；按恢复侧的黑名单去清，
            // 等于"删了却什么都没换回来"。导出侧排除写在 manifest 的
            // `workspace_exclude` 里，这里再并上恢复侧的黑名单。
            val backupWorkspaces = buildSet {
                for (path in files) {
                    val rel = relOf(path.toFile())
                    if (BackupContent.kindOf(rel) == BackupContent.Kind.Workspace) {
                        BackupContent.workspaceIdOf(rel)?.let { add(it) }
                    }
                }
            }
            val manifestExclude = workspaceExcludeOf(manifest)

            // 覆盖模式：**解包成功之后**才清。清的是"备份里真有、而且这次勾了"的项。
            //
            // 两处都满足才清，少一个都是纯损失：
            // - 没勾：用户没要它，凭什么删；
            // - 备份里没有：删了就换不回来。
            //
            // 库不在这里删——它在 `pending` 上等着冷启动换（见文件头），
            // 换的那一步自己会把旧的挪开。在这里删等于把正在用的库抽走。
            //
            // 清不是直接删（D630）：先把要清掉的旧文件搬进回滚目录，写完再丢；
            // 中途失败按清单把这次写进去的删掉、把旧的搬回去（见 [RestoreRollback]）。
            var cleared = 0
            var rollbackDir: File? = null
            var rollbackPlan: RestoreRollback.Plan? = null
            if (mode == Mode.Overwrite) {
                // 包里收了哪几项：从**同一个 manifest** 现算，与 `inspect` 用的是同一份解析。
                // 用界面上那份 `Inspection` 也行，但它是打开包那一刻的快照——
                // 而这一刀是删东西，宁可再读一遍。
                val inBackup = kindsOf(manifest)
                val targets = BackupContent.Kind.entries.filter {
                    selection.has(it) && it in inBackup && it != BackupContent.Kind.Chat
                }
                if (targets.isNotEmpty()) {
                    if (RestoreRollback.dirOf(filesDir).exists()) {
                        error("上一次覆盖导入还没收尾（${RestoreRollback.DIR} 还在），这次没动；重启应用再试")
                    }
                    onProgress("正在留回滚副本…")
                    val plan = RestoreRollback.Plan(
                        kinds = targets,
                        workspaceExclude = selection.workspaceExclude,
                        backupWorkspaces = backupWorkspaces,
                        manifestExclude = manifestExclude,
                    )
                    val dir = RestoreRollback.begin(filesDir, plan)
                    rollbackDir = dir
                    rollbackPlan = plan
                    try {
                        if (BackupContent.Kind.Drafts in targets) {
                            RestoreRollback.writeDraftPrefs(dir, DraftStore.all(context))
                            for (file in filesDir.listFiles().orEmpty()) {
                                if (!file.isFile || !DraftBackup.isDraftFile(file.name)) continue
                                if (!RestoreRollback.snapshotDraftFile(filesDir, dir, file.name)) {
                                    error("草稿快照写不进回滚目录（${file.name}）")
                                }
                            }
                        }
                        for (kind in targets) {
                            for (rel in RestoreRollback.clearPaths(
                                filesDir,
                                kind,
                                selection,
                                backupWorkspaces,
                                manifestExclude,
                            )) {
                                if (!RestoreRollback.stash(filesDir, dir, rel)) {
                                    error("旧文件搬不进回滚目录（$rel）")
                                }
                                cleared += 1
                            }
                        }
                        if (BackupContent.Kind.Drafts in targets) {
                            cleared += DraftBackup.clear(context)
                        }
                        RestoreRollback.markWriting(dir)
                    } catch (failure: Throwable) {
                        // 还没开始写新的：把搬走的原样放回，回滚目录删掉。
                        val ok = runCatching { rollbackStashing(context, filesDir, dir) }.getOrDefault(false)
                        val tail = if (ok) "本机没有改动" else "旧文件留在 ${dir.absolutePath}"
                        throw IllegalStateException("${failure.message}；$tail", failure)
                    }
                }
            }

            var written = 0
            var skipped = 0
            var bytes = 0L
            val touched = mutableSetOf<BackupContent.Kind>()
            val unknown = mutableListOf<String>()
            var pendingDb = false
            var draftsApplied = 0
            val rollback = rollbackDir

            try {
                onProgress("正在写回…")
                files.map { it.toFile() }.forEach { file ->
                    val rel = relOf(file)
                    if (rel == MANIFEST) return@forEach
                    // 我们自己造的合并结果（`merged/nmoi.db`）：不是包里的条目，别当成认不出的路径。
                    if (rel.startsWith("merged/")) return@forEach
                    val kind = BackupContent.kindOf(rel)
                    if (kind == null) {
                        // 认不出的路径**不静默跳过**：包里多出来的东西要说出来，
                        // 否则"导入完了少了一个目录"没人知道是从哪儿少的。
                        if (unknown.size < 20) unknown.add(rel)
                        skipped += 1
                        return@forEach
                    }
                    if (!selection.has(kind)) {
                        skipped += 1
                        return@forEach
                    }
                    if (kind == BackupContent.Kind.Workspace) {
                        val id = BackupContent.workspaceIdOf(rel)
                        if (id != null && id in selection.workspaceExclude) {
                            skipped += 1
                            return@forEach
                        }
                    }
                    if (rel == "nmoi.db") {
                        // 库不能就地覆盖，见文件头。落成 pending，冷启动换。
                        //
                        // 落的**是合并结果**，不是包里那一份：包里那一份还没跟本机
                        // 合过，直接换上去等于"覆盖"，而合并模式下用户要的是合并。
                        //
                        // 先写 `.tmp` 再原子换名（D596）：直接写正式路径，复制到一半被杀
                        // 留下的是一个能通过"是不是文件"检查的半截库。
                        val origin = mergedDb ?: file
                        // 先写核对信息、再发布待换库（B4）：没有它，下次启动就证明不了
                        // "合并的基线还是这一份"，那一份只能不换。
                        val baseDigest = merged?.baseDigest.orEmpty()
                        if (mode == Mode.Merge && baseDigest.isEmpty()) {
                            error("合并结果没带基准摘要，这次不换库（没法核对本机库有没有再变过）")
                        }
                        if (!writeMeta(filesDir, baseDigest, mode)) {
                            error("核对信息写不进去，这次不换库")
                        }
                        if (!writePending(filesDir, origin)) {
                            runCatching { File(filesDir, META).delete() }
                            error("导入的库写不进去（磁盘满了？），这次不换库")
                        }
                        pendingDb = true
                        if (rollback != null) RestoreRollback.markPending(rollback)
                        bytes += origin.length()
                        touched.add(kind)
                        return@forEach
                    }
                    if (kind == BackupContent.Kind.Drafts) {
                        // 草稿（D596）：文字写回 DraftStore；附件字节本来就不在备份里。
                        draftsApplied += DraftBackup.applyFile(context, rel, file)
                        written += 1
                        bytes += file.length()
                        touched.add(kind)
                        return@forEach
                    }
                    if (rel == "nmoi.db-wal" || rel == "nmoi.db-shm") {
                        // 我们自己的包不含这两个（`filesOf(Chat)` 只有 `nmoi.db`，库走备份 API）。
                        // 手改过的包里可能有——**绝不能写进正在用的库旁边**：
                        // 那两个文件描述的是别的库的页，写下去等于当场把当前库搅坏。
                        skipped += 1
                        return@forEach
                    }
                    val target = File(filesDir, rel)
                    // **写回前先问磁盘**（D567 / 审查 R-04）。
                    //
                    // 7z 解包只保证包内条目名不含 `..` / 绝对路径；而写回目标是
                    // `filesDir` 下**未清理的现有树**——模型/容器在里面 `ln -s` 过什么
                    // 都有可能（`ln -s` 不在 shellguard 的询问规则里）。
                    // `copyTo(target, overwrite = true)` 会跟随最终符号链接或父目录链接，
                    // 把备份内容写到链接指向的地方（`filesDir/vault`、别的会话目录，
                    // 甚至应用目录外）。
                    //
                    // 判据：目标（如果已存在）不能是符号链接；父目录的真实路径必须在
                    // `filesDir` 里。两条都不满足就跳过并记进 `unknown`，不静默写。
                    if (!safeToWrite(filesDir, rel)) {
                        if (unknown.size < 20) unknown.add("$rel（路径里有符号链接，跳过）")
                        skipped += 1
                        return@forEach
                    }
                    target.parentFile?.mkdirs()
                    file.copyTo(target, overwrite = true)
                    written += 1
                    bytes += file.length()
                    touched.add(kind)
                }

                if (!pendingDb) {
                    runCatching { File(filesDir, META).delete() }
                }
            } catch (failure: Throwable) {
                val dir = rollbackDir
                val plan = rollbackPlan
                if (dir != null && plan != null) {
                    val ok = runCatching { rollbackWriting(context, filesDir, plan, dir) }.getOrDefault(false)
                    if (!ok) {
                        throw IllegalStateException(
                            "${failure.message}；回滚没做成，旧文件留在 ${dir.absolutePath}",
                            failure,
                        )
                    }
                    throw IllegalStateException("${failure.message}；已回滚到导入前", failure)
                }
                throw failure
            }
            if (rollbackDir != null) RestoreRollback.commit(filesDir)

            return Report(
                kinds = touched,
                files = written,
                skipped = skipped,
                cleared = cleared,
                bytes = bytes,
                databasePending = pendingDb,
                unknown = unknown,
                merged = merged,
                drafts = draftsApplied,
            )
        } finally {
            // 里面是聊天记录与密钥的明文副本，删迟一步就留在了缓存里。
            runCatching { deleteTreeNoFollow(staging) }
        }
    }

    internal data class Report(
        val kinds: Set<BackupContent.Kind>,
        val files: Int,
        val skipped: Int,
        /** 覆盖模式下清掉了多少个文件（合并模式恒为 0）。 */
        val cleared: Int,
        val bytes: Long,
        /** 库落在 pending 上，要重启才生效。 */
        val databasePending: Boolean,
        /** 包里认不出的路径（最多留 20 条，够说明问题）。 */
        val unknown: List<String>,
        /** 合并结果（D479）：搬了多少条、跳过了几个会话。没有库时为 null。 */
        val merged: MergeSummary? = null,
        /** 写回了多少条草稿文字（D596）。 */
        val drafts: Int = 0,
    )

    /** `nmoi_storage_merge_json` 那份报告的界面侧形状。 */
    internal data class MergeSummary(
        val conversations: Int,
        val skippedConversations: Int,
        val messages: Int,
        val parts: Int,
        val attachments: Int,
        val archive: Int,
        /** 校验问题。**非空就代表这次导入没有落盘**。 */
        val problems: List<String>,
        /** 合并时那份 base 的 SHA-256（D596）。覆盖模式为空串。 */
        val baseDigest: String = "",
    )

    // ------------------------------------------------------------ 清空与回滚

    /**
     * 启动时收尾上一次没写完的覆盖导入（D630）。
     *
     * 覆盖导入的旧文件在 `filesDir/nmoi.restore-rollback` 里等提交；进程在写着的时候
     * 被杀，那一份就是唯一的旧数据。必须在任何读库之前跑（和换库同一处）：回滚要把
     * 这次落的 pending 库一起撤掉。
     */
    fun recoverRollback(context: Context): String? {
        val filesDir = context.filesDir
        RestoreRollback.sweepDone(filesDir)
        val dir = RestoreRollback.dirOf(filesDir)
        if (!dir.isDirectory) return null
        val plan = RestoreRollback.readPlan(dir)
            ?: return rememberProblem(
                context,
                "上一次覆盖导入的回滚副本读不出清单（${dir.name}），这次没动；请重新导入",
            )
        val writing = RestoreRollback.inWriting(dir)
        val ok = runCatching {
            if (writing) {
                rollbackWriting(context, filesDir, plan, dir)
            } else {
                rollbackStashing(context, filesDir, dir)
            }
        }.getOrDefault(false)
        if (ok) {
            return if (writing) {
                "上一次覆盖导入没写完，已回滚到导入前的样子"
            } else {
                "上一次覆盖导入在准备阶段中断，旧文件已放回"
            }
        }
        return rememberProblem(
            context,
            "上一次覆盖导入没写完，回滚也没做成；旧文件留在 ${dir.name}，请重新导入",
        )
    }

    /**
     * 准备阶段的回滚：旧文件还没搬完，只把已经搬走的搬回去，**不删**别的。
     * 草稿快照也一并放回（`DraftBackup.clear` 可能已经跑过）。
     */
    private fun rollbackStashing(context: Context, filesDir: File, dir: File): Boolean {
        restoreDrafts(context, filesDir, dir)
        val total = RestoreRollback.stashedCount(dir)
        val restored = RestoreRollback.restoreStashed(filesDir, dir)
        if (restored < total) return false
        RestoreRollback.discard(dir)
        return true
    }

    /**
     * 写回阶段的回滚：先把这次写进去的删掉，再把旧的搬回去。
     *
     * 判"哪几个是这次写进去的"：属于这几项、又不在回滚副本清单里的就是。
     * 已经搬回去的旧文件也在那份清单里，所以这一步重跑多少遍都一样。
     */
    private fun rollbackWriting(
        context: Context,
        filesDir: File,
        plan: RestoreRollback.Plan,
        dir: File,
    ): Boolean {
        val selection = BackupContent.Selection(
            on = plan.kinds.toSet(),
            workspaceExclude = plan.workspaceExclude,
        )
        val stashed = RestoreRollback.stashedRels(dir)
        for (kind in plan.kinds) {
            for (rel in RestoreRollback.clearPaths(
                filesDir,
                kind,
                selection,
                plan.backupWorkspaces,
                plan.manifestExclude,
            )) {
                if (rel in stashed) continue
                runCatching { File(filesDir, rel).delete() }
            }
        }
        restoreDrafts(context, filesDir, dir)
        val total = RestoreRollback.stashedCount(dir)
        val restored = RestoreRollback.restoreStashed(filesDir, dir)
        if (RestoreRollback.pendingMarked(dir)) {
            runCatching { File(filesDir, PENDING_DB).delete() }
            runCatching { File(filesDir, META).delete() }
        }
        if (restored < total) return false
        RestoreRollback.discard(dir)
        return true
    }

    /** 把草稿快照放回去：先清掉这次写进来的文字，再写回快照里的。 */
    private fun restoreDrafts(context: Context, filesDir: File, dir: File) {
        if (!RestoreRollback.hasDraftPrefs(dir) && RestoreRollback.draftFiles(dir).isEmpty()) return
        runCatching { DraftBackup.clear(context) }
        for ((key, text) in RestoreRollback.readDraftPrefs(dir)) DraftStore.save(context, key, text)
        for (name in RestoreRollback.draftFiles(dir)) {
            val from = RestoreRollback.draftSource(dir, name)
            val to = File(filesDir, name)
            runCatching { from.copyTo(to, overwrite = true) }
        }
    }

    // ------------------------------------------------------------ 读包

    /**
     * 把 `src` 合并进 `base`，结果写到 `dest`，并在结果上跑校验（D479）。
     *
     * `base = null` 就是"起点是空的"（完全覆盖）。这一层只转发，语义全在
     * `crates/storage/src/merge.rs`：那边决定 id 撞了怎么办、哪些子表跟着会话走、
     * `settings` 要不要动。在这里再判一次只会变成两份规则。
     *
     * **校验不过也回结果**（`problems` 非空）：把它当异常抛出去会让"哪一条不过"
     * 丢掉，而那句话正是用户要看的。
     */
    private fun mergeDatabase(base: File?, src: File, dest: File): MergeSummary {
        if (!NativeBridge.loaded) error("原生层没加载，合并不了数据库")
        val spec = JSONObject()
            .put("src", src.absolutePath)
            .put("dest", dest.absolutePath)
        if (base != null) spec.put("base", base.absolutePath)
        val envelope = JSONObject(NativeBridge.storageMergeJson(spec.toString()))
        if (!envelope.ok()) error("合并不了：${envelope.errorText()}")
        val problems = buildList {
            val array = envelope.optJSONArray("problems") ?: return@buildList
            for (index in 0 until array.length()) {
                val line = array.optString(index, "")
                if (line.isNotEmpty()) add(line)
            }
        }
        return MergeSummary(
            conversations = envelope.optInt("conversations", 0),
            skippedConversations = envelope.optInt("skipped_conversations", 0),
            messages = envelope.optInt("messages", 0),
            parts = envelope.optInt("parts", 0),
            attachments = envelope.optInt("attachments", 0),
            archive = envelope.optInt("archive", 0),
            problems = problems,
            baseDigest = envelope.optString("base_digest", ""),
        )
    }

    /** 包里的条目清单。7z 走原生层；目录形态直接走文件系统。 */
    private fun listEntries(source: File): List<Entry> {
        if (source.isDirectory) {
            // **不跟随符号链接**（D567 / 审查 R-04）：`walkTopDown` 默认会跟随目录
            // 符号链接，于是一个指向自己（或指回上层）的链接能让它无限递归，
            // 也会让它读到备份目录之外的文件。用 `Files.walk` 且不开 `FOLLOW_LINKS`。
            //
            // 这一条在 R-01 那边实测过：`walkTopDown` + 一个 `a -> .` 就让 CI 卡了 15 分钟。
            return java.nio.file.Files.walk(source.toPath()).use { stream ->
                stream.filter { java.nio.file.Files.isRegularFile(it) }
                    .collect(java.util.stream.Collectors.toList())
            }
                .map { path -> path.toFile() }
                .filter { it.isFile }
                .map { file ->
                    Entry(
                        name = file.absolutePath
                            .removePrefix(source.absolutePath)
                            .trimStart('/'),
                        isDir = false,
                        size = file.length(),
                    )
                }
                .toList()
        }
        val spec = JSONObject().put("src", source.absolutePath).toString()
        val envelope = JSONObject(NativeBridge.sevenzListJson(spec))
        if (!envelope.ok()) error("读不了这个包：${envelope.errorText()}")
        val array = envelope.optJSONArray("entries") ?: JSONArray()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name")
                if (name.isEmpty()) continue
                add(
                    Entry(
                        name = name,
                        isDir = item.optBoolean("is_dir", false),
                        size = item.optLong("size", 0L),
                    ),
                )
            }
        }
    }

    /** 解到 `dest`。名字里的 `..` 与绝对路径由 core 拒绝，这一层不重判。 */
    private fun extract(source: File, dest: File) {
        val spec = JSONObject()
            .put("src", source.absolutePath)
            .put("dest", dest.absolutePath)
            .toString()
        val envelope = JSONObject(NativeBridge.sevenzExtractJson(spec))
        if (!envelope.ok()) error("解包失败：${envelope.errorText()}")
    }

    /** 只读包里那份 `backup.json`（不解压整包）。 */
    private fun readManifest(source: File): JSONObject? {
        if (source.isDirectory) {
            val file = File(source, MANIFEST)
            if (!file.isFile) return null
            return runCatching { JSONObject(file.readText()) }.getOrNull()
        }
        val spec = JSONObject()
            .put("src", source.absolutePath)
            .put("entry", MANIFEST)
            .toString()
        val envelope = JSONObject(NativeBridge.sevenzReadJson(spec))
        if (!envelope.ok()) return null
        return runCatching { JSONObject(envelope.optString("text")) }.getOrNull()
    }
}