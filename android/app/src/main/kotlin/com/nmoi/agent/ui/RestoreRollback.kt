package com.nmoi.agent.ui

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 覆盖导入的**回滚副本**（D630）。
 *
 * 覆盖模式以前的顺序是"先删旧文件、再写备份文件"：删完、写到一半失败（盘满、
 * IO 错、进程被杀），用户手里既没有旧数据，也没有新数据。现在先把要清掉的文件
 * **搬进** `filesDir/nmoi.restore-rollback/`，全部写完再把这一份丢掉；中途任何
 * 一步失败，按清单把这次写进去的删掉、把搬走的搬回去。
 *
 * 提交点是一次 rename：`nmoi.restore-rollback` → `nmoi.restore-rollback.done`。
 * 进程在写的时候被杀，下次启动看到前者就回滚、看到后者只清掉——不会把半份
 * 回滚副本当成完整备份恢复回去。
 *
 * 两个阶段用一个 `writing` 标记分开：
 * - 没有它（准备阶段）：旧文件还没搬完，回滚只把已经搬走的搬回去，**不删**别的；
 * - 有它（写回阶段）：旧文件已经全部搬走，回滚先把这次写进去的删掉再搬回去。
 *   准备阶段失败时若也按写回阶段删，会把"还没搬进回滚目录的旧文件"当成新文件删掉。
 */
internal object RestoreRollback {

    /** 回滚副本还开着（没提交）。启动时看到它就是"上次覆盖导入没写完"。 */
    const val DIR = "nmoi.restore-rollback"

    /** 已经提交、只剩删除的收尾目录。启动时看到它直接删。 */
    const val DONE = "nmoi.restore-rollback.done"

    private const val MANIFEST = "rollback.json"
    private const val FILES = "files"
    private const val DRAFTS = "drafts"
    private const val DRAFT_PREFS = "draft-prefs.json"
    private const val WRITING = "writing"
    private const val PENDING_MARK = "pending-db"

    /** 这一次覆盖要清哪几项、按什么过滤。回滚时靠它重算"当前属于这些项的文件"。 */
    data class Plan(
        val kinds: List<BackupContent.Kind>,
        val workspaceExclude: Set<String>,
        val backupWorkspaces: Set<String>,
        val manifestExclude: Set<String>,
    )

    fun dirOf(filesDir: File): File = File(filesDir, DIR)

    fun doneOf(filesDir: File): File = File(filesDir, DONE)

    /**
     * 覆盖模式要清掉的路径（相对 `filesDir`）。
     *
     * 与 `BackupContent.collect` 同一份清单、同一份过滤：清的时候多清一个，
     * 就是删了换不回来的东西。草稿不在这里——它的文字活在 SharedPreferences 里，
     * 由 `DraftBackup.clear` 处理，文件部分由调用方快照。
     */
    fun clearPaths(
        root: File,
        kind: BackupContent.Kind,
        selection: BackupContent.Selection,
        backupWorkspaces: Set<String>,
        manifestExclude: Set<String>,
    ): List<String> {
        if (kind == BackupContent.Kind.Drafts) return emptyList()
        val out = mutableListOf<String>()
        for (file in BackupContent.filesOf(root, kind)) {
            if (file.isFile) out.add(rel(root, file))
        }
        for (dir in BackupContent.dirsOf(root, kind)) {
            if (!isRealDirectory(dir)) continue
            for (file in walkFilesNoFollow(dir)) {
                val path = rel(root, file)
                if (kind == BackupContent.Kind.Workspace) {
                    val id = BackupContent.workspaceIdOf(path)
                    if (id != null && !BackupContent.clearWorkspace(
                            id,
                            selection.workspaceExclude,
                            manifestExclude,
                            backupWorkspaces,
                        )
                    ) {
                        continue
                    }
                }
                if (path.startsWith("sessions/")) {
                    val isTemp = path.contains("/tmp/")
                    val wanted = if (isTemp) {
                        selection.has(BackupContent.Kind.SessionTemp)
                    } else {
                        selection.has(BackupContent.Kind.SessionFiles)
                    }
                    if (!wanted) continue
                }
                out.add(path)
            }
        }
        return out
    }

    /** 建一份回滚副本并写下清单。已经有一份没提交的副本时拒绝——那是上一次的东西。 */
    fun begin(filesDir: File, plan: Plan): File {
        val dir = dirOf(filesDir)
        if (dir.exists()) error("回滚目录已经在了：${dir.absolutePath}")
        if (!dir.mkdirs() && !dir.isDirectory) error("建不出回滚目录：${dir.absolutePath}")
        File(dir, MANIFEST).writeText(
            JSONObject()
                .put("kinds", JSONArray().apply { plan.kinds.forEach { put(it.key) } })
                .put("workspace_exclude", JSONArray().apply { plan.workspaceExclude.sorted().forEach { put(it) } })
                .put("backup_workspaces", JSONArray().apply { plan.backupWorkspaces.sorted().forEach { put(it) } })
                .put("manifest_exclude", JSONArray().apply { plan.manifestExclude.sorted().forEach { put(it) } })
                .toString(),
        )
        return dir
    }

    /** 读回清单。读不出（缺文件、JSON 坏了、认不出的项）返回 null——调用方不许瞎猜。 */
    fun readPlan(dir: File): Plan? {
        val file = File(dir, MANIFEST)
        if (!file.isFile) return null
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        val array = root.optJSONArray("kinds") ?: return null
        val kinds = buildList {
            for (index in 0 until array.length()) {
                BackupContent.Kind.of(array.optString(index))?.let { add(it) }
            }
        }
        return Plan(
            kinds = kinds,
            workspaceExclude = stringsOf(root.optJSONArray("workspace_exclude")),
            backupWorkspaces = stringsOf(root.optJSONArray("backup_workspaces")),
            manifestExclude = stringsOf(root.optJSONArray("manifest_exclude")),
        )
    }

    /** 把一个旧文件搬进回滚目录（保留相对路径）。搬不动返回 false。 */
    fun stash(filesDir: File, dir: File, rel: String): Boolean {
        val from = File(filesDir, rel)
        if (!from.exists()) return true
        val to = File(File(dir, FILES), rel)
        to.parentFile?.mkdirs()
        if (to.exists()) runCatching { to.delete() }
        if (from.renameTo(to)) return true
        return runCatching {
            from.copyTo(to, overwrite = true)
            from.delete()
        }.getOrDefault(false)
    }

    /** 回滚副本里那些旧文件的相对路径。回滚时拿它区分"旧文件"与"这次写进去的"。 */
    fun stashedRels(dir: File): Set<String> {
        val base = File(dir, FILES)
        return walkFilesNoFollow(base).map { it.absolutePath.removePrefix(base.absolutePath).trimStart('/') }.toSet()
    }

    fun stashedCount(dir: File): Int = walkFilesNoFollow(File(dir, FILES)).size

    /** 把回滚目录里的旧文件搬回 `filesDir`。返回搬回去的个数。 */
    fun restoreStashed(filesDir: File, dir: File): Int {
        val base = File(dir, FILES)
        var restored = 0
        for (from in walkFilesNoFollow(base)) {
            val rel = from.absolutePath.removePrefix(base.absolutePath).trimStart('/')
            val target = File(filesDir, rel)
            target.parentFile?.mkdirs()
            if (target.exists()) runCatching { target.delete() }
            val ok = from.renameTo(target) ||
                runCatching {
                    from.copyTo(target, overwrite = true)
                    from.delete()
                    true
                }.getOrDefault(false)
            if (ok) restored += 1
        }
        return restored
    }

    /** 草稿文件（`draft-*.json` / `new-draft.json`）是复制一份进回滚目录，不是搬走。 */
    fun snapshotDraftFile(filesDir: File, dir: File, name: String): Boolean {
        val from = File(filesDir, name)
        if (!from.isFile) return true
        val to = File(File(dir, DRAFTS), name)
        to.parentFile?.mkdirs()
        return runCatching { from.copyTo(to, overwrite = true); true }.getOrDefault(false)
    }

    fun draftFiles(dir: File): List<String> =
        walkFilesNoFollow(File(dir, DRAFTS)).map { it.name }

    fun draftSource(dir: File, name: String): File = File(File(dir, DRAFTS), name)

    fun writeDraftPrefs(dir: File, texts: Map<String, String>) {
        val root = JSONObject()
        for ((key, text) in texts) root.put(key, text)
        runCatching { File(dir, DRAFT_PREFS).writeText(root.toString()) }
    }

    fun hasDraftPrefs(dir: File): Boolean = File(dir, DRAFT_PREFS).isFile

    fun readDraftPrefs(dir: File): Map<String, String> {
        val file = File(dir, DRAFT_PREFS)
        if (!file.isFile) return emptyMap()
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return emptyMap()
        val out = mutableMapOf<String, String>()
        for (key in root.keys()) {
            val text = root.optString(key, "")
            if (text.isNotBlank()) out[key] = text
        }
        return out
    }

    /** 旧文件全部搬完、开始写新的。从这一刻起回滚要连"这次写进去的"一起清。 */
    fun markWriting(dir: File) {
        runCatching { File(dir, WRITING).writeText("1") }
    }

    fun inWriting(dir: File): Boolean = File(dir, WRITING).isFile

    /** 待换的库已经落进 `filesDir` 了：回滚时要连它一起撤掉。 */
    fun markPending(dir: File) {
        runCatching { File(dir, PENDING_MARK).writeText("1") }
    }

    fun pendingMarked(dir: File): Boolean = File(dir, PENDING_MARK).isFile

    /**
     * 提交：rename 成 `.done` 再删。rename 失败（极少）就直接删——
     * 新数据已经就位，回滚副本留着只会让下次启动误以为没写完。
     */
    fun commit(filesDir: File): Boolean {
        val dir = dirOf(filesDir)
        val done = doneOf(filesDir)
        if (done.exists()) deleteTreeNoFollow(done)
        if (dir.renameTo(done)) {
            deleteTreeNoFollow(done)
            return true
        }
        deleteTreeNoFollow(dir)
        return !dir.exists()
    }

    /** 丢掉回滚目录（不再需要它）。 */
    fun discard(dir: File) {
        deleteTreeNoFollow(dir)
    }

    /** 上一次已经提交、只剩收尾的 `.done` 目录。返回有没有清掉东西。 */
    fun sweepDone(filesDir: File): Boolean {
        val done = doneOf(filesDir)
        if (!done.exists()) return false
        deleteTreeNoFollow(done)
        return true
    }

    private fun rel(root: File, file: File): String =
        file.absolutePath.removePrefix(root.absolutePath).trimStart('/')

    private fun stringsOf(array: JSONArray?): Set<String> {
        if (array == null) return emptySet()
        val out = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val text = array.optString(index)
            if (text.isNotBlank()) out.add(text)
        }
        return out
    }
}
