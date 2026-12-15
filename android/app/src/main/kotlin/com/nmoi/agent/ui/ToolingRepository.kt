package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 工作区与本地开关（D159）。
 *
 * 工作区根：`/data/user/<uid>/com.nmoi.agent/files/workspace`（就是 `filesDir/workspace`）。
 * **不走 `/sdcard`**：那要额外权限、会被别的 App 看到，而这里的六件文件工具 + 原生命令
 * 本来就是"一个自己的目录"。用户 2026-10-27 明确要的是这个位置。
 *
 * 为什么开关不放在库里：`System-Shell` 这一项关乎"这台设备允不允许跑命令"，
 * 跟着数据走的话，换台机器导入一个 `true` 就成了一句空话。所以它只存本地
 * （SharedPreferences），**不进库、不进导出/导入**。
 */
internal object ToolingRepository {
    private const val PREFS = "nmoi.local"
    private const val KEY_NATIVE_SHELL = "tool.native_shell"
    private const val KEY_ENVIR_SHELL = "tool.envir_shell"
    private const val KEY_CROSS_SESSION = "tool.cross_session"
    private const val KEY_SING = "tool.sing"
    private const val KEY_FOLDED_GROUPS = "tool.panel_folded"

    private const val PREFIX_TOOL_OFF = "tool.off."

    /** 工作区那一级的开关前缀（D394）：`tool.ws.<工作区 id>.<工具名>`。 */
    private const val PREFIX_WORKSPACE_OFF = "tool.ws."

    /** 默认工作区（`files/workspace`）。**先建好再绑**：FFI 那边不替用户建目录。 */
    fun sharedRoot(context: Context): File = WorkspaceRepository.defaultRoot(context)

    /**
     * 一个会话自己的工作区（D231 / 0.15ao）：`files/sessions/<会话>/chat`。
     *
     * 为什么是 `chat` 而不是直接 `sessions/<id>`：同一个会话目录下还要放图片（`images/`），
     * 模型能看到的只有 `chat/` 这一层——它不该顺手看见自己的附件原图。
     */
    fun chatRoot(context: Context, sessionId: String): File =
        File(File(File(context.filesDir, "sessions"), sessionId), "chat").apply { mkdirs() }

    /**
     * 这个会话的附件目录（`sessions/<id>/images`，D216）。
     *
     * 路径由 Rust 侧 `attachment_dir` 决定，这里只是**同一个位置**的另一处引用：
     * 容器里要把它绑到 `/images`（D234 / D339），模型才读得到自己的附件。
     */
    fun sessionImagesRoot(context: Context, sessionId: String): File =
        File(File(File(context.filesDir, "sessions"), sessionId), "images")

    /**
     * 这个会话自己的暂存目录（`sessions/<id>/tmp`，D294）。
     *
     * 文件工具里的 `/tmp` 落到这儿，容器里的 `/tmp` 挂的也是它——**两边是同一份**。
     * 系统 shell 不做这个映射：它跑在宿主上，`/tmp` 是宿主自己的。
     *
     * 这里不 `mkdirs()`：谁用谁建（工具第一次写时建、容器起之前 `EnvirSpec` 建），
     * 光打开一条会话不该在盘上多出一个空目录。
     */
    fun sessionTmpRoot(context: Context, sessionId: String): File =
        File(File(File(context.filesDir, "sessions"), sessionId), "tmp")

    /**
     * 这个会话的归档目录（`sessions/<id>/archive`，D317）。
     *
     * F2–F4 换掉的原文物化在这儿，标记行里写的是 `/archive/<hex>.txt`；
     * 文件工具与容器里的 `/archive` 都是这一份。
     *
     * 同样不 `mkdirs()`：`put_archive` 落文件时会建，容器起之前 `EnvirSpec` 也会建。
     */
    fun sessionArchiveRoot(context: Context, sessionId: String): File =
        File(File(File(context.filesDir, "sessions"), sessionId), "archive")

    /**
     * 删掉这个会话自己的目录（`sessions/<id>/`，含 `chat/`、`images/` 与 `tmp/`）。
     *
     * 只在**库里的会话真的删掉之后**调：先删库再删文件，顺序反了会出现
     * "消息还在、图没了"——那比留着垃圾目录糟得多。
     * 删不掉不报错（目录可能本来就不存在），但要留一行日志。
     */
    fun removeSessionDir(context: Context, sessionId: String) {
        val dir = File(File(context.filesDir, "sessions"), sessionId)
        if (!dir.exists()) return
        // 不跟随链接：`sessions/<id>/tmp` 是容器可写的，模型可以在里面建一个
        // 指向别处的链接；`deleteRecursively` 会跟过去把链接目标删掉（审查第 1.3 条）。
        val removed = runCatching {
            deleteTreeNoFollow(dir)
            !dir.exists()
        }.getOrDefault(false)
        if (removed) {
            NLog.i("Tools", "已删掉会话目录：sessions/$sessionId")
        } else {
            NLog.w("Tools", "会话目录没删干净：sessions/$sessionId（下次清理时会再试）")
        }
    }

    /** 没有会话上下文的地方（设置页显示路径）用：默认工作区。 */
    fun workspaceRoot(context: Context): File = sharedRoot(context)

    /**
     * 开一个句柄，根目录由调用方给（D234：助手绑哪个工作区就用哪个）。
     *
     * 失败给原因，不返回 0 顶数。
     */
    fun open(context: Context, root: File = sharedRoot(context)): Result<Long> {
        if (!NativeBridge.loaded) {
            return Result.failure(NmoiFfiException("not_loaded", "原生层没加载"))
        }
        root.mkdirs()
        val path = root.absolutePath
        val envelope = runCatching { JSONObject(NativeBridge.openWorkspaceJson(path)) }
            .getOrElse {
                return Result.failure(NmoiFfiException("native_call", "绑工作区时报错：${it.message}"))
            }
        if (!envelope.ok()) {
            return Result.failure(NmoiFfiException(envelope.errorKind(), envelope.errorText()))
        }
        val handle = envelope.optLong("handle", 0L)
        return if (handle == 0L) {
            Result.failure(NmoiFfiException("bad_envelope", "绑工作区没拿到句柄"))
        } else {
            NLog.i("Tools", "工作区已绑定：${envelope.optString("root", path)}（handle=$handle）")
            Result.success(handle)
        }
    }

    fun close(handle: Long) {
        runCatching { NativeBridge.closeWorkspaceJson(handle) }
            .onFailure { NLog.w("Tools", "解绑工作区失败：${it.message}") }
    }

    private const val KEY_SKILLS_USE_ALL = "skills.use_all"
    private const val KEY_SKILLS_PICKED = "skills.picked"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 面板上被**逐个关掉**的工具名（0.17e）。
     *
     * 关掉 = 这一轮**不声明**它，不是声明了再拒绝：声明了再拒绝，模型会一直试，
     * 用户看到的是一串"被拒绝"。默认一个都没关。
     */
    fun toolsOff(context: Context): List<String> =
        prefs(context).all
            .filter { (key, value) -> key.startsWith(PREFIX_TOOL_OFF) && value == true }
            .keys
            .map { it.removePrefix(PREFIX_TOOL_OFF) }
            .sorted()

    /**
     * 工具面板里收起来的组（D344）。用户 2026-11-18：「这个折叠/展开状态要存的」。
     *
     * 存在 prefs 而不是内存：面板关掉再开、应用重开，收起的那一组还在原处——
     * 一个人收起某一组，通常是因为他不用那一组，不是这一眼不想看。
     */
    fun foldedGroups(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_FOLDED_GROUPS, emptySet()).orEmpty().toSet()

    fun setFoldedGroups(context: Context, names: Set<String>) {
        prefs(context).edit().putStringSet(KEY_FOLDED_GROUPS, names).apply()
    }

    /**
     * 技能选择（D444）：**全部 / 点名**。
     *
     * 与工具那两级开关是两件事：工具关掉 = 不声明（模型够不着）；
     * 技能关掉 = 不告诉模型它存在（文件照样能读，D80）。
     * 所以技能用的是 `use_all + names` 这一对，不是一串 `off`。
     */
    fun skillsUseAll(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKILLS_USE_ALL, true)

    fun setSkillsUseAll(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKILLS_USE_ALL, value).apply()
        NLog.i("Skills", "使用全部技能：$value")
    }

    /** `use_all` 为假时点名启用的那些。空集 + `use_all=false` = 一个都不带。 */
    fun skillsPicked(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_SKILLS_PICKED, emptySet()).orEmpty().toSet()

    fun setSkillsPicked(context: Context, names: Set<String>) {
        prefs(context).edit().putStringSet(KEY_SKILLS_PICKED, names).apply()
    }

    fun setToolOff(context: Context, name: String, off: Boolean) {
        prefs(context).edit().putBoolean(PREFIX_TOOL_OFF + name, off).apply()
        NLog.i("Tools", "$name：${if (off) "不声明" else "声明"}")
    }

    /**
     * **某一个工作区**里被关掉的工具（D394）。
     *
     * 用户 2026-11-22 要的是「工作区页签里的工具开关，改完即时保存」，
     * 落 `settings(workspace, <id>)` 的一份文档。但那一份文档要 `storage` 句柄才能读写，
     * 而这里（读 prefs 的这一层）拿不到句柄——所以第一版落在 prefs 里，
     * **键里带工作区 id**：`tool.ws.<id>.<工具名>`。
     *
     * 为什么不先等库那条路：开关的价值在"这个工作区的会话不再声明它"，
     * 而那件事这一版就能做到。落库要等 policy 那一层把工作区这一级读进去——
     * 那时把这一份搬进 `settings` 即可，判据不变。
     *
     * 与全局那一份的关系：**取并集**（任何一级关掉就不声明）。它是"再收一道"。
     */
    fun workspaceToolsOff(context: Context, workspaceId: String): List<String> {
        if (workspaceId.isBlank()) return emptyList()
        val prefix = "$PREFIX_WORKSPACE_OFF$workspaceId."
        return prefs(context).all
            .filter { (key, value) -> key.startsWith(prefix) && value == true }
            .keys
            .map { it.removePrefix(prefix) }
            .sorted()
    }

    fun setWorkspaceToolOff(context: Context, workspaceId: String, name: String, off: Boolean) {
        if (workspaceId.isBlank()) return
        prefs(context).edit()
            .putBoolean("$PREFIX_WORKSPACE_OFF$workspaceId.$name", off)
            .apply()
        NLog.i("Tools", "工作区 $workspaceId：$name ${if (off) "不声明" else "声明"}")
    }

    /** 本机开关：原生命令（`System-Shell`）。默认关。 */
    fun nativeShell(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NATIVE_SHELL, false)

    /**
     * 本机开关：容器里的命令（`WorkSpace-EnvirShell`，D172）。默认关。
     *
     * 跟 `native_shell` 一样**只存本机**：它描述的是"这台设备上允不允许"，换机导入一个 `true`
     * 只会得到"看着开着、其实没有 rootfs"。真正的可用性由 `EnvirRepository.installed()` 说话，
     * 这里只表示用户的意愿。
     */
    fun envirShell(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENVIR_SHELL, false)

    /**
     * 本机开关：跨会话只读（`Session-Files`，D295）。默认关。
     *
     * 关着的时候这个工具**不声明**（不是灰的、不是声明了再拒绝）——不声明，模型就不会去试。
     * 与 `native_shell` 一样只存本机：它描述的是"这台设备允不允许"。
     */
    fun crossSession(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CROSS_SESSION, false)

    fun setCrossSession(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CROSS_SESSION, enabled)
            .apply()
        NLog.i("Tools", "跨会话读取开关：${if (enabled) "开" else "关"}")
    }

    /**
     * 本机开关：唱歌（`Sing`，0.17b）。默认关。
     *
     * 开着也还要有引擎：`svsEngine(context)` 为空时这一行是灰的——
     * "拨了也不会生效"的开关比没有更糟，所以灰的判据是"有没有东西可跑"。
     */
    fun sing(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SING, false)

    fun setSing(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SING, enabled)
            .apply()
        NLog.i("Tools", "唱歌开关：${if (enabled) "开" else "关"}")
    }

    /**
     * 歌唱引擎（运行时）装好没有。
     *
     * 声库装在 `voice/svs/<id>/`（见 `VoiceBankRepository`），但**运行时还没接**——
     * 这里认的是运行时自己写的 `runtime.json`，它现在不存在，所以恒为 null。
     * 判据用"有没有运行时"而不是"有没有声库"：声库装上不能唱，跟没装一样。
     */
    fun svsEngine(context: Context): File? {
        val runtime = File(File(File(context.filesDir, "voice"), "svs"), "runtime.json")
        return if (runtime.isFile) runtime.parentFile else null
    }

    fun setEnvirShell(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENVIR_SHELL, enabled)
            .apply()
        NLog.i("Tools", "WorkSpace-EnvirShell 开关：${if (enabled) "开" else "关"}")
    }

    fun setNativeShell(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NATIVE_SHELL, enabled)
            .apply()
        NLog.i("Tools", "System-Shell 开关：${if (enabled) "开" else "关"}")
    }
}
