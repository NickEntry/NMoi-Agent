package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 备份与导入的**内容清单**（D464）。
 *
 * # 一份清单，两个方向
 *
 * 这份选择同时决定"导出什么"和"导入什么"。做成两份的话，用户勾了十项导出、
 * 导入时又得勾一遍，而且两份迟早会不一致——那时候他会以为是文件坏了。
 *
 * # 每项都分得开
 *
 * 分界线不是"存在哪"，而是**换一台设备还能不能原样用**：
 *
 * - **跟着走的**：用户数据。换手机之后重建不了，所以必须能带走。
 * - **留本机的**：描述"这台设备"的偏好。搬过去是错的，甚至是危险的。
 *   比如安全页那两个 shell 开关——导进一个 `ask=false` 就等于在新设备上
 *   替用户开了权限。
 *
 * 所以 `security.json`、刷新周期、桌面图标、日志、隔离环境、声库运行时
 * **不在清单里**，连开关都不给。摆一个开关在那里，用户会以为关掉就没事了，
 * 或者以为打开就能带走——两种误解都比不摆更糟。
 *
 * # 默认值
 *
 * 用户数据默认全开（他当然想带走）；体积大的与需要重建的默认关
 * （隔离环境几百 MB、声库换机要重装）。会话临时文件默认开——
 * 用户 2026-11-29 明确说的：「会话的临时文件应该是留的，只不过做好选择就行」。
 */
internal object BackupContent {

    /** 清单里的一项。 */
    internal enum class Kind(
        val key: String,
        val label: String,
        /** 一句话说清"这一项是什么"，写在开关下面。 */
        val note: String,
        val default: Boolean,
        /** 能不能点进去做二级选择（现在只有工作区有黑名单）。 */
        val drillable: Boolean = false,
    ) {
        Chat(
            key = "chat",
            label = "聊天记录",
            note = "会话、消息、版本、助手、供应商、预设",
            default = true,
        ),
        Lorebook(
            key = "lorebook",
            label = "世界书",
            note = "全部册与条目",
            default = true,
        ),
        Skills(
            key = "skills",
            label = "技能",
            note = "技能目录下的全部内容",
            default = true,
        ),
        Workspace(
            key = "workspace",
            label = "工作区文件",
            note = "可以进去把某些工作区排除",
            default = true,
            drillable = true,
        ),
        SessionFiles(
            key = "session_files",
            label = "会话附件与归档",
            note = "图片、上传的文件、压缩原文",
            default = true,
        ),
        SessionTemp(
            key = "session_temp",
            label = "会话临时文件",
            note = "工作区工具的中间产物；不带也能用，只是重跑一次",
            default = true,
        ),
        Drafts(
            key = "drafts",
            label = "草稿",
            note = "输入框里没发出去的字（不含待发图片）",
            default = true,
        ),
        Vault(
            key = "vault",
            label = "密钥",
            note = "API Key 的密文；同一台设备恢复能直接用，换机会解不开、要重填",
            default = true,
        ),
        Voice(
            key = "voice",
            label = "声库",
            note = "歌唱声库与运行时；换机通常要重装",
            default = false,
        ),
        Envir(
            key = "envir",
            label = "隔离环境",
            note = "整套 Linux 根文件系统，很大；与这台机器的架构绑定",
            default = false,
        ),
        Logs(
            key = "logs",
            label = "日志",
            note = "排查用的记录，不是用户数据",
            default = false,
        ),
        ;

        companion object {
            fun of(key: String): Kind? = entries.firstOrNull { it.key == key }
        }
    }

    private const val PREFS = "nmoi_backup"
    private const val KEY_SELECTION = "selection"
    private const val KEY_WORKSPACE_EXCLUDE = "workspace_exclude"

    /** 一份选择。 */
    internal data class Selection(
        val on: Set<Kind>,
        /** 被排除的工作区 id（或目录名）。只有 [Kind.Workspace] 开着时才有意义。 */
        val workspaceExclude: Set<String>,
    ) {
        fun has(kind: Kind): Boolean = kind in on

        /** `12/14` 那种计数，给入口那一行用。 */
        fun summary(): String = "${on.size}/${Kind.entries.size}"
    }

    /** 出厂默认：用户数据全开，体积大/需重建的关。 */
    fun defaults(): Selection = Selection(
        on = Kind.entries.filter { it.default }.toSet(),
        workspaceExclude = emptySet(),
    )

    /**
     * 读当前选择。
     *
     * **不缓存**：这个对象只在用户进那一页、或者点备份/导入时读一次，
     * 每次现读一个几百字节的 JSON 比维护一份内存副本更不容易错。
     */
    fun load(context: Context): Selection {
        val raw = prefs(context).getString(KEY_SELECTION, null) ?: return defaults()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return defaults()
        val array = root.optJSONArray("on") ?: JSONArray()
        val on = buildSet {
            for (index in 0 until array.length()) {
                Kind.of(array.optString(index))?.let { add(it) }
            }
        }
        val excluded = root.optJSONArray("workspace_exclude") ?: JSONArray()
        val exclude = buildSet {
            for (index in 0 until excluded.length()) {
                val id = excluded.optString(index)
                if (id.isNotBlank()) add(id)
            }
        }
        return Selection(on = on, workspaceExclude = exclude)
    }

    /** 存一份选择。**只在用户点确认时调**——见 [BackupContentScreen] 的取消语义。 */
    fun save(context: Context, selection: Selection) {
        val on = JSONArray()
        // 按枚举顺序写，不按 Set 的迭代顺序：同一份选择写出来的字节要一样，
        // 否则"用户改过没有"这种判断会一直为真。
        Kind.entries.filter { it in selection.on }.forEach { on.put(it.key) }
        val excluded = JSONArray()
        selection.workspaceExclude.sorted().forEach { excluded.put(it) }
        prefs(context).edit()
            .putString(
                KEY_SELECTION,
                JSONObject().put("on", on).put("workspace_exclude", excluded).toString(),
            )
            .apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ 收集
    //
    // 下面这几个函数是"这一项具体对应哪些路径"。备份与导入共用它们——
    // 两处各写一份的话，导出收了 `sessions/*/chat`、导入只落 `sessions/*`，
    // 那种错要等到用户换机之后才发现。

    /** 这一项在 `filesDir` 下的目录（不含单文件）。 */
    fun dirsOf(context: Context, kind: Kind): List<File> = dirsOf(context.filesDir, kind)

    /** 同上，直接给根目录——回滚那份逻辑不碰 Android，只碰 `File`。 */
    fun dirsOf(root: File, kind: Kind): List<File> {
        return when (kind) {
            Kind.Lorebook, Kind.Chat, Kind.Drafts -> emptyList()
            // `vault/` 必须在这里：清单上写着「密钥 · 默认开」，而 `filesOf` 里没有它——
            // 少这一行，用户勾着"密钥"导出，包里一个密钥都没有，换机之后才发现要重填。
            Kind.Vault -> listOf(File(root, "vault"))
            Kind.Skills -> listOf(File(root, "skills"))
            Kind.Workspace -> workspaceDirs(root)
            Kind.SessionFiles, Kind.SessionTemp -> listOf(File(root, "sessions"))
            Kind.Voice -> listOf(File(root, "voice"))
            Kind.Envir -> listOf(File(root, "envir"))
            Kind.Logs -> listOf(File(root, "logs"))
        }
    }

    /**
     * 这一项在 `filesDir` 下的**单文件**。
     *
     * `nmoi.db` 不在这一列：它要走 SQLite 的备份 API（一致性），不能直接拷文件。
     * 它的收集由 `BackupExport` 单独处理，但它属于 [Kind.Chat]。
     */
    fun filesOf(context: Context, kind: Kind): List<File> = filesOf(context.filesDir, kind)

    fun filesOf(root: File, kind: Kind): List<File> = when (kind) {
        Kind.Chat -> listOf(File(root, "nmoi.db"))
        Kind.Lorebook -> listOf(File(root, "lorebook.json"))
        else -> emptyList()
    }

    /**
     * 工作区的全部目录。
     *
     * 两处来源：`workspace`（默认那一个）与 `workspaces/<id>`（多工作区）。
     * 后者按目录名（= 工作区 id）区分，黑名单就是拿这个名字比的。
     */
    fun workspaceDirs(context: Context): List<File> = workspaceDirs(context.filesDir)

    fun workspaceDirs(root: File): List<File> {
        val out = mutableListOf<File>()
        File(root, "workspace").takeIf { it.isDirectory }?.let { out.add(it) }
        File(root, "workspaces").takeIf { it.isDirectory }?.let { parent ->
            parent.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { it.name }
                ?.forEach { out.add(it) }
        }
        return out
    }

    /** 工作区在清单里的名字：默认那个叫 `workspace`，其余用目录名。 */
    fun workspaceId(dir: File, context: Context): String =
        if (dir.parentFile == context.filesDir) dir.name else dir.name

    /**
     * 这一次备份要收的路径（相对 `filesDir`）。
     *
     * 返回的是**相对路径**，因为包内要用它当条目名：绝对路径换个设备就变了，
     * 而且包里的 `/data/user/0/...` 不该出现在用户看得见的地方。
     *
     * `nmoi.db` 也在里面，但它的写入由调用方走 SQLite 备份 API 之后再放进来。
     */
    fun collect(context: Context, selection: Selection): List<String> {
        val root = context.filesDir
        val out = mutableListOf<String>()
        for (kind in Kind.entries) {
            if (!selection.has(kind)) continue
            // 判"是不是文件"与"能不能往下走"都不跟随链接：
            // 工作区里一个指向 `filesDir/vault` 的链接会让备份把密钥一起装进去，
            // 一个 `a -> .` 会让遍历无限递归（审查第 1 条）。
            filesOf(context, kind).filter { isRegularFileNoFollow(it) }.forEach { out.add(rel(root, it)) }
            for (dir in dirsOf(context, kind)) {
                if (!isRealDirectory(dir)) continue
                if (kind == Kind.Workspace && workspaceId(dir, context) in selection.workspaceExclude) {
                    continue
                }
                walkFilesNoFollow(dir).forEach { out.add(rel(root, it)) }
            }
        }
        // 会话临时文件与附件共用 `sessions` 目录：前者只取 `tmp/`，后者排除 `tmp/`。
        // 上面 `dirsOf` 两边都给了同一个目录，所以这里按开关再筛一遍。
        val withFiles = selection.has(Kind.SessionFiles)
        val withTemp = selection.has(Kind.SessionTemp)
        return out
            .filter { path ->
                if (!path.startsWith("sessions/")) return@filter true
                val isTemp = path.contains("/tmp/")
                if (isTemp) withTemp else withFiles
            }
            .distinct()
            .sorted()
    }

    private fun rel(root: File, file: File): String =
        file.absolutePath.removePrefix(root.absolutePath).trimStart('/')

    // ------------------------------------------------------------ 反查
    //
    // 导入时包里的条目名是相对路径，要靠它决定"这一条属于哪一项"。
    // 与上面 `dirsOf` / `filesOf` 必须对得上——两处各写一份就会漏项，
    // 表现是"导回来少了技能目录"这种要换机才发现的事。

    /** 一条相对路径属于哪一项；认不出返回 null（不属于任何一项，导入时跳过并点名）。 */
    fun kindOf(path: String): Kind? {
        // 单文件先判：`lorebook.json` 不能被 `lorebook/` 那条前缀抢走。
        when (path) {
            "nmoi.db", "nmoi.db-wal", "nmoi.db-shm" -> return Kind.Chat
            "lorebook.json" -> return Kind.Lorebook
        }
        if (DraftBackup.isDraftFile(path)) return Kind.Drafts
        val head = path.substringBefore('/')
        return when (head) {
            "skills" -> Kind.Skills
            "workspace", "workspaces" -> Kind.Workspace
            "voice" -> Kind.Voice
            "envir" -> Kind.Envir
            "logs" -> Kind.Logs
            "vault" -> Kind.Vault
            "sessions" -> if (path.contains("/tmp/")) Kind.SessionTemp else Kind.SessionFiles
            else -> null
        }
    }

    /**
     * 覆盖模式该不该清这个工作区（D596）。
     *
     * 三条都要满足才清：包里**真的收了**它（否则删了换不回来）、导出侧没排除、
     * 恢复侧也没排除。导出时排除掉的工作区包里没有副本，只看恢复侧的黑名单
     * 会把它悄悄清空。
     */
    fun clearWorkspace(
        id: String,
        selectionExclude: Set<String>,
        manifestExclude: Set<String>,
        inBackup: Set<String>,
    ): Boolean = id !in selectionExclude && id !in manifestExclude && id in inBackup

    /**
     * 一条工作区路径属于哪个工作区（黑名单拿它比）。
     *
     * `workspace/a.txt` → `workspace`；`workspaces/<id>/a.txt` → `<id>`。
     * 其余路径返回 null。
     */
    fun workspaceIdOf(path: String): String? {
        val parts = path.split('/')
        if (parts.size < 2) return null
        return when (parts[0]) {
            "workspace" -> "workspace"
            "workspaces" -> parts[1].takeIf { it.isNotEmpty() }
            else -> null
        }
    }
}
