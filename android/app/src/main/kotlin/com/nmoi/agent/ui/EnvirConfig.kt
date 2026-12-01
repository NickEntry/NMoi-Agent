package com.nmoi.agent.ui

import android.content.Context
import java.io.File
import org.json.JSONObject

/**
 * 交给 core 的那一块 `envir`（D172 / D486）。
 *
 * # 为什么单独一份
 *
 * 这一块有两个使用者：发一轮请求时的 `WorkSpace-EnvirShell`，以及**容器终端**。
 * 两处各拼一遍就会分叉——一边绑了 `/chat`、另一边没绑，表现是"模型能读到附件、
 * 用户在终端里 `ls /chat` 是空的"，两边都"对"，就是不在一处。
 *
 * 所以拼法只留这一份，两边都从这里取。
 *
 * # 五个必填，其余可选
 *
 * `proot` / `loader` / `lib_dir` / `rootfs` / `tmp` 缺一个就是一条拼不起来的命令行，
 * core 那边（`parse_envir`）会点名缺的是哪个。其余几项（DNS、`/chat`、`/images`、
 * `/tmp`、`/archive`）都是"有就绑、没有就不绑"——绑一个不存在的宿主目录，
 * proot 会直接起不来。
 *
 * # 为什么 `sessionId` 可以是 null
 *
 * 终端是按**工作区**开的（`Route.Terminal(workspaceId)`），它不属于某一条聊天会话，
 * 所以拿不到会话 id。那时只绑工作区，容器里的 `/tmp` 用 rootfs 自己那份。
 * 这是"少绑几条"而不是"绑错地方"——后者会让用户在终端里看到一个空目录，
 * 以为文件丢了。
 */
internal object EnvirConfig {

    /**
     * `envir` 那一块 JSON。
     *
     * 目录**先建好再写路径**：proot 的 `-b` 在宿主目录不存在时静默不生效，
     * 表现是"容器里那个路径不见了"，而日志里一句错都没有。
     */
    fun json(
        context: Context,
        installed: EnvirRepository.Installed,
        sessionId: String?,
    ): JSONObject = JSONObject()
        .put("proot", EnvirRepository.prootPath(context).absolutePath)
        .put("loader", File(EnvirRepository.runtimeDir(context), "libnmoi_proot_loader.so").absolutePath)
        .put("lib_dir", EnvirRepository.ensureLibLinks(context).getOrThrow().absolutePath)
        .put("rootfs", installed.rootfs)
        .put("tmp", File(EnvirRepository.envirDir(context), "tmp").apply { mkdirs() }.absolutePath)
        .also { row ->
            // DNS（D173）：**现取现写**，写在容器起来之前。没有 DNS 就干脆不给这个字段，
            // core 那边（`parse_envir`）把它当可选——离线也能跑，只是解析不出域名。
            EnvirRepository.writeResolvConf(context)?.let { file -> row.put("resolv", file.absolutePath) }
            if (sessionId == null) return@also
            // 会话自己的 `/chat`（D234）：工具产物与附件落在那儿，模型要看就自己用命令读。
            // 附件目录单独一条绑定，是因为它不挪地方（D216 的路径写进了库与存储页）。
            row.put("chat", ToolingRepository.chatRoot(context, sessionId).absolutePath)
            // 附件目录**先建好再绑**：这一份配置是在用户那条消息落库之前拼的，
            // 那时 `images/` 还不存在（第一次带图就是这样），
            // 于是"有条件才绑"等于永远不绑——容器里 `/images` 一直缺席。
            val images = ToolingRepository.sessionImagesRoot(context, sessionId).apply { mkdirs() }
            row.put("chat_images", images.absolutePath)
            // 会话自己的 `/tmp`（D294）：容器里的 `/tmp` 与文件工具的 `/tmp` 是同一份。
            // 同样**先建好**——目录不存在时 proot 的 `-b` 静默不生效。
            val scratch = ToolingRepository.sessionTmpRoot(context, sessionId).apply { mkdirs() }
            row.put("session_tmp", scratch.absolutePath)
            // 归档（D317）：标记行里的 `/archive/<hex>.txt` 要在容器里读得到，所以绑成 `/archive`。
            // 同样先建好——目录不存在时 proot 的 `-b` 静默不生效。
            val archive = ToolingRepository.sessionArchiveRoot(context, sessionId).apply { mkdirs() }
            row.put("archive", archive.absolutePath)
        }

    /**
     * 现在能不能开容器终端：装好了、运行时齐、库链接建得出来，三样都要。
     *
     * 自检没过（`NeedsRepair`）也算不能：那种状态下每条命令都会带一句看不懂的错回来，
     * 与其让用户在终端里撞一脸，不如在菜单上写清原因。
     */
    fun ready(context: Context): EnvirRepository.Installed? =
        EnvirRepository.installed(context)?.takeIf { it.health != EnvirRepository.Health.NeedsRepair }
}
