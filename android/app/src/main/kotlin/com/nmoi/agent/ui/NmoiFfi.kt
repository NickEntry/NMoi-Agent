package com.nmoi.agent.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一次原生调用失败。`kind` 是 D53 里的稳定词表（`bad_argument` / `storage` /
 * `null_argument` / `not_loaded` / `missing_symbol` / `bad_envelope`），`message` 只给人看。
 *
 * 做成异常而不是返回 `null`：`Result.failure` 只装得住异常，装不住"空了但不报错"——
 * 而"空了不报错"正是最难查的那种。
 */
internal class NmoiFfiException(
    val kind: String,
    message: String,
    /**
     * 上游回的 HTTP 状态（D315）。401/403 说明**这把钥匙不行**——
     * 界面靠这个把多 Key 池里的那一把标成错误，而不是在文案里找数字。
     */
    val status: Int? = null,
) : Exception(message)

/**
 * D86 的四类设置文档。**wire 值是契约**，跟 `crates/ffi/src/settings.rs` 的
 * `Scope::parse` 对表；写错一个词的后果是运行期 `bad_argument`，编译期看不出来。
 */
internal enum class SettingsScope(val wire: String) {
    ModelOverrides("model_overrides"),
    Assistant("assistant"),
    Conversation("conversation"),
    Roles("roles"),

    /** 模型服务（D156）：端点 / 模型名 / 供应商类型。密钥不在这里（见 [Vault]）。 */
    Provider("provider"),

    /** 预设词条（0.14t / D178）：key = `<预设 id>/<词条 id>`，值是 `{base_id,base_version,base_hash,content,disabled}`。 */
    Preset("preset"),

    /**
     * 提示词覆盖（D514）：key = 提示词 id（例如 `compress.draft`），值是 `{"body":"…"}`。
     *
     * 放库里而不是 prefs：改过的那段决定摘要怎么写，跟着库导出/恢复才说得通。
     */
    Prompt("prompt"),

    /**
     * 模型收藏（0.15x）：key = `<供应商 id>/<模型 id>`，值是 `{}`。
     * "收藏"只有在或不在，时间由 `settings` 行自己记着——不为它多存一份没人读的字段。
     */
    ModelFavorites("model_favorites"),
}

/**
 * 设置面的 Kotlin 绑定（P3.2 的 UI 接线，第一层）。
 *
 * `NativeBridge` 是 JNI 的裸转手：字符串进、字符串出。这一层补三件事——
 *
 * 1. **只在 IO 线程上跑**。每次调用都要开句柄、落一次 SQLite；放主线程就是
 *    "设置页点一下卡一帧"，而且卡顿会出现在看起来毫不相干的地方。
 * 2. **失败装成 `Result`，不抛给 Compose**。原生返回 `ok:false`、JNI 符号对不上、
 *    返回的不是 JSON——三种都是失败，界面只有一个分支要看（D55 的那条规矩到这里为止）。
 * 3. **scope 走枚举**，不是散落的字符串字面量。
 *
 * 这一层**不解释 `doc` 里有什么**：那是 `SettingsRepository` 的活（下一层）。
 * 这里只保证"输进去了、拿回来了、失败长什么样"。
 */
internal object NmoiFfi {
    /** C ABI 里 `limit ≤ 0` 就是默认值（上限 200），对齐着写。 */
    const val DEFAULT_LIST_LIMIT = 200

    /** 读会话的原子单元。limit ≤ 0 = 全给；首屏给 80 就够，翻页等接上再说。 */
    suspend fun loadUnits(handle: Long, session: String, limit: Long = 80L): Result<JSONObject> =
        call("load_units") { NativeBridge.loadUnitsJson(handle, session, limit) }

    /** 新建会话。返回的信封里 `session` 是会话 id，`assistant` 是它归到哪个助手（D174）。 */
    suspend fun createConversation(handle: Long, title: String, assistant: String): Result<JSONObject> =
        call("create_conversation") { NativeBridge.createConversationJson(handle, title, assistant) }

    /** 把会话移到另一个助手（D174）。改归属，不复制：id 不变、消息一条不搬。 */
    suspend fun moveConversation(handle: Long, session: String, assistant: String): Result<JSONObject> =
        call("move_conversation") { NativeBridge.moveConversationJson(handle, session, assistant) }

    /** 改会话标题（0.15d）。 */
    suspend fun renameConversation(handle: Long, session: String, title: String): Result<JSONObject> =
        call("rename_conversation") { NativeBridge.renameConversationJson(handle, session, title) }

    // ---- 同步（D617）----

    /** 读别的设备的日志并应用。 */
    suspend fun syncPull(handle: Long, dir: String): Result<JSONObject> =
        call("sync_pull") { NativeBridge.syncPullJson(handle, dir) }

    /** 把还没导过的会话整份导进日志。 */
    suspend fun syncExport(handle: Long, dir: String): Result<JSONObject> =
        call("sync_export") { NativeBridge.syncExportJson(handle, dir) }

    /** 清共享目录里没人引用的 blob（D623）。 */
    suspend fun syncSweep(handle: Long, dir: String): Result<JSONObject> =
        call("sync_sweep") { NativeBridge.syncSweepJson(handle, dir) }

    /** 接管：把这条会话的写权交给另一台设备。 */
    suspend fun syncHandover(handle: Long, session: String, to: String, dir: String): Result<JSONObject> =
        call("sync_handover") { NativeBridge.syncHandoverJson(handle, session, to, dir) }

    /** 开/关同步。 */
    suspend fun syncSet(handle: Long, config: JSONObject): Result<JSONObject> =
        call("sync_set") { NativeBridge.syncSetJson(handle, config.toString()) }

    /** 同步页要的那几个数。 */
    suspend fun syncStatus(handle: Long): Result<JSONObject> =
        call("sync_status") { NativeBridge.syncStatusJson(handle) }

    /** 这条会话归谁写（D618）。 */
    suspend fun syncSession(handle: Long, session: String): Result<JSONObject> =
        call("sync_session") { NativeBridge.syncSessionJson(handle, session) }

    /** 这条会话自己绑的工作区（D271）。`workspace` 为 null = 跟助手。 */
    suspend fun conversationWorkspace(handle: Long, session: String): Result<JSONObject> =
        call("conversation_workspace") { NativeBridge.conversationWorkspaceJson(handle, session) }

    /** 改这条会话自己的工作区（D271）。空串 = 跟助手。 */
    suspend fun setConversationWorkspace(
        handle: Long,
        session: String,
        workspace: String,
    ): Result<JSONObject> =
        call("set_conversation_workspace") {
            NativeBridge.setConversationWorkspaceJson(handle, session, workspace)
        }

    /** 这个会话欠着什么（D323）：索引待补几条、哪几条消息没说完。 */
    suspend fun storageInterrupts(handle: Long, session: String): Result<JSONObject> =
        call("storage_interrupts") { NativeBridge.storageInterruptsJson(handle, session) }

    /** 这个 request_id 对应的用户消息还在不在（D632）。 */
    suspend fun requestSaved(handle: Long, requestId: String): Result<JSONObject> =
        call("request_saved") {
            NativeBridge.storageRequestSavedJson(
                handle,
                JSONObject().put("request_id", requestId).toString(),
            )
        }

    /** 删会话（0.15d）。`deleted=false` 不算失败。 */
    suspend fun deleteConversation(handle: Long, session: String): Result<JSONObject> =
        call("delete_conversation") { NativeBridge.deleteConversationJson(handle, session) }

    /** 读一页单元（D355）：`before` <= 0 = 最新一页（首屏）。 */
    suspend fun loadUnitsPage(
        handle: Long,
        session: String,
        before: Long,
        limit: Long = 40L,
    ): Result<JSONObject> =
        call("load_units_page") {
            NativeBridge.loadUnitsPageJson(handle, session, before, limit)
        }

    /** 往下翻一页（D365）：`after <= 0` 就是**从头读一页**。 */
    suspend fun loadUnitsAfter(
        handle: Long,
        session: String,
        after: Long,
        limit: Long = 40L,
    ): Result<JSONObject> =
        call("load_units_after") {
            NativeBridge.loadUnitsAfterJson(handle, session, after, limit)
        }

    /** 整轮编辑窗口（D650）：某条消息所在的整轮。 */
    suspend fun loadTurnAround(handle: Long, session: String, message: String): Result<JSONObject> =
        call("load_turn_around") {
            NativeBridge.loadTurnAroundJson(handle, session, message)
        }

    /** 按角色计数（D650）：单元总数 + 各角色消息数。 */
    suspend fun roleCounts(handle: Long, session: String): Result<JSONObject> =
        call("role_counts") { NativeBridge.roleCountsJson(handle, session) }

    /** 迷你地图（D365）：一条消息一行，只带正文开头那 24 个字。 */
    suspend fun unitPreviews(handle: Long, session: String): Result<JSONObject> =
        call("unit_previews") { NativeBridge.unitPreviewsJson(handle, session) }

    /** 删一批会话（D354）：一次开库、一次事务。`results` 与入参一一对应。 */
    suspend fun deleteConversations(handle: Long, sessions: List<String>): Result<JSONObject> =
        call("delete_conversations") {
            NativeBridge.deleteConversationsJson(handle, JSONArray(sessions).toString())
        }

    /** 复制会话（0.15d）：消息整份拷到新会话，原件一个字节不动。 */
    suspend fun copyConversation(handle: Long, session: String, title: String = ""): Result<JSONObject> =
        call("copy_conversation") { NativeBridge.copyConversationJson(handle, session, title) }

    /** 存一张图片（D208）：`data` 是 base64。 */
    suspend fun putAttachment(
        handle: Long,
        session: String,
        message: String,
        mime: String,
        data: String,
    ): Result<JSONObject> =
        call("put_attachment") { NativeBridge.putAttachmentJson(handle, session, message, mime, data) }

    /** 取一张图片（D208）：回 base64。 */
    suspend fun attachment(handle: Long, id: String): Result<JSONObject> =
        call("attachment") { NativeBridge.attachmentJson(handle, id) }

    /** 一个会话的附件清单（D208）。 */
    suspend fun listAttachments(handle: Long, session: String): Result<JSONObject> =
        call("list_attachments") { NativeBridge.listAttachmentsJson(handle, session) }

    /** 全部附件（D216，存储管理页）。 */
    suspend fun listAllAttachments(handle: Long): Result<JSONObject> =
        call("list_all_attachments") { NativeBridge.listAllAttachmentsJson(handle) }

    /** 删一张附件（D216）。 */
    /** 「已读」（D648）：删掉这条消息上的报错块。 */
    suspend fun dismissError(handle: Long, message: String): Result<JSONObject> =
        call("dismiss_error") { NativeBridge.dismissErrorJson(handle, message) }

    suspend fun deleteAttachment(handle: Long, id: String): Result<JSONObject> =
        call("delete_attachment") { NativeBridge.deleteAttachmentJson(handle, id) }

    /**
     * 备份库到 `dest`（D48 / D424）。
     *
     * 返回体里 `verified` 才是判据：`verified=false` 表示副本没通过完整性检查、
     * **没有发布**（旧备份还在原处）。拿到 ok 就报"备份成功"是错的。
     */
    suspend fun backup(handle: Long, dest: String): Result<JSONObject> =
        call("backup") { NativeBridge.storageBackupJson(handle, dest) }

    /**
     * 校验子助手名单（D176）。**不需要存储句柄**：它是一条纯检查，
     * 保存助手配置之前调它，撞名当场红字，而不是等发请求时才 400。
     */
    suspend fun validateVars(listJson: String): Result<JSONObject> =
        call("vars_validate") { NativeBridge.validateVarsJson(listJson) }

    /** 这个助手底下有几个会话（D174）。删助手之前必须先问这一句。 */
    suspend fun countConversationsOf(handle: Long, assistant: String): Result<JSONObject> =
        call("count_conversations_of") { NativeBridge.countConversationsOfJson(handle, assistant) }

    /**
     * 把一段文本存成一条消息。`role` 只收 `user` / `assistant` / `system`。
     *
     * **不发模型**：这是"先记下来、晚点再发"的那条路（PLAN §3.12 发送键长按菜单）。
     * 存成 assistant 会让历史变成"以助手结尾"——那是用户要的语义，别在 UI 层"顺手修正"。
     */
    suspend fun appendText(
        handle: Long,
        session: String,
        role: String,
        text: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<JSONObject> = call("append_text") {
        NativeBridge.appendTextJson(handle, session, role, text, nowMs)
    }

    /** 记一版新正文（D137）。目前只有「更多 → 复制为新版本」这个临时探针会调。 */
    suspend fun saveVersion(handle: Long, message: String, text: String): Result<JSONObject> =
        call("save_version") {
            NativeBridge.saveVersionJson(handle, message, text)
        }

    /** 读一条消息的全部版本（面板自己拉的真相，不依赖列表快照）。 */
    suspend fun versions(handle: Long, message: String): Result<JSONObject> =
        call("versions") { NativeBridge.versionsJson(handle, message) }

    /** 写入"编辑后"正文并切到它（UI 的「编辑」走这一条）。 */
    suspend fun editVersion(
        handle: Long,
        message: String,
        versionNo: Long,
        text: String,
    ): Result<JSONObject> = call("edit_version") {
        NativeBridge.editVersionJson(handle, message, versionNo, text)
    }

    /** 把某一版标成"被工具改过"（D148）。界面上暂时没有入口，见 [NativeBridge.toolEditVersionJson]。 */
    suspend fun toolEditVersion(
        handle: Long,
        message: String,
        versionNo: Long,
        text: String,
    ): Result<JSONObject> = call("tool_edit_version") {
        NativeBridge.toolEditVersionJson(handle, message, versionNo, text)
    }

    /** 切版本 / 切原文-编辑。`view` 只收 `raw` / `edited`。 */
    suspend fun switchVersion(
        handle: Long,
        message: String,
        versionNo: Long,
        view: String,
    ): Result<JSONObject> = call("switch_version") {
        NativeBridge.switchVersionJson(handle, message, versionNo, view)
    }

    /** 删掉这条消息本身（连正文带版本，D152）。 */
    suspend fun deleteMessage(handle: Long, message: String): Result<JSONObject> =
        call("delete_message") { NativeBridge.deleteMessageJson(handle, message) }

    /**
     * 跑一轮会话：真发请求、落库、回 `turn_json`（D157）。
     *
     * `call` 已经把整段放在 `Dispatchers.IO` 上——这一条会阻塞到模型收尾，
     * 放主线程就是 ANR。**取消**走 [turnCancel]，不是靠丢线程。
     */
    suspend fun turnRun(config: JSONObject): Result<JSONObject> =
        call("turn_run") { NativeBridge.turnRunJson(config.toString()) }

    /**
     * 用户点「朗读」那一下（D503）：把一段文字合成为音频文件。
     *
     * 与 `Speak` 工具的区别只有"谁发起"：那边是模型在工具循环里调、要过能力开关；
     * 这一条是用户自己按的按钮。返回 `{path, bytes, duration_ms, voice, model, cached}`。
     */
    suspend fun speak(config: JSONObject): Result<JSONObject> =
        call("speak") { NativeBridge.speakJson(config.toString()) }

    /**
     * MCP：连一次，拿工具清单（D505）。返回值里有 `tools` 与 `protocol`。
     *
     * **在 IO 线程上**：HTTP/SSE 是一次真实往返，STDIO 要起一个进程（可能要几秒）。
     * 界面点「测试连接」时就按“正在连”显示，不要在主线程等。
     */
    /**
     * 会话搜索（D510）：`spec = {"query":"…","limit":50}`。
     *
     * 空查询由 storage 直接回空——**不是"全部"**：搜索框里一个字都没输时给一屏结果，
     * 与列表没有区别，用户会以为搜索没生效。
     */
    /**
     * 从某条消息分叉（D512）。返回 `{session,title,copied}`。
     *
     * 复制的是"这条消息（含）之前的单元"——一个单元是一轮，从中间切会让那一轮的工具结果
     * 与正文分家。
     */
    /**
     * 提示词清单（D514）：真的存在的那几条 + 还只是计划的那几条。
     *
     * 不需要 storage 句柄（它读的是编译进包里的登记表）。
     */
    suspend fun prompts(): Result<JSONObject> = call("prompts") { NativeBridge.promptsJson() }

    suspend fun branchConversation(handle: Long, spec: JSONObject): Result<JSONObject> =
        call("branch_conversation") { NativeBridge.branchConversationJson(handle, spec.toString()) }

    /** 只把选中的几条复制到新会话（D552）：副本里的序号重排成 1..N。 */
    suspend fun copyMessages(handle: Long, spec: JSONObject): Result<JSONObject> =
        call("copy_messages") { NativeBridge.copyMessagesJson(handle, spec.toString()) }

    suspend fun storageSearch(handle: Long, spec: JSONObject): Result<JSONObject> =
        call("storage_search") { NativeBridge.storageSearchJson(handle, spec.toString()) }

    suspend fun mcpProbe(spec: JSONObject): Result<JSONObject> =
        call("mcp_probe") { NativeBridge.mcpProbeJson(spec.toString()) }

    /** MCP：调一个工具（D505）。`spec` 里要带 `tool` 与 `arguments`。 */
    suspend fun mcpCall(spec: JSONObject): Result<JSONObject> =
        call("mcp_call") { NativeBridge.mcpCallJson(spec.toString()) }

    /** 只算压缩切点：调它不会动任何数据（D305）。 */
    suspend fun compressPlan(config: JSONObject): Result<JSONObject> =
        call("compress_plan") { NativeBridge.compressPlanJson(config.toString()) }

    /**
     * 真的压一轮（D305）：模型写草稿 → 校验 → 归档 + 分界线 + 摘要。
     *
     * 阻塞到模型收尾或轮数用尽，`call` 已经在 IO 上。压完这一条会话的历史就短了。
     */
    suspend fun compressRun(config: JSONObject): Result<JSONObject> =
        call("compress_run") { NativeBridge.compressRunJson(config.toString()) }

    /**
     * 这个会话现在有没有一轮在跑（0.15c）。
     *
     * 不需要 storage 句柄：那张表是进程内的，跟着 `Registration` 的 Drop 走。
     */
    suspend fun turnBusy(session: String): Result<JSONObject> =
        call("turn_busy") { NativeBridge.turnBusyJson(session) }

    /** 同 [turnBusy]，但 `done` 只给从第 [doneFrom] 条起的新条目（D626）。 */
    suspend fun turnBusySince(session: String, doneFrom: Int): Result<JSONObject> =
        call("turn_busy_since") { NativeBridge.turnBusySinceJson(session, doneFrom.toLong()) }

    /**
     * 取走 core 攒下的上下文 / 请求日志（D573 / 审查第 7 条）。
     *
     * 返回的是**已经清空过**的那一批：这一层不留历史，调用方负责写进 NLog。
     */
    suspend fun logDrain(): Result<JSONObject> =
        call("log_drain") { NativeBridge.logDrainJson() }

    /**
     * 补工具描述（D577）。
     *
     * `config` 里至少要有 `storage` / `session` / `note`（用哪个模型写）。
     * 回 `{filled:[…], remaining, considered}`——界面据此说"补了 N 条、还剩 M 条"。
     */
    suspend fun notesFill(config: JSONObject): Result<JSONObject> =
        call("notes_fill") { NativeBridge.notesFillJson(config.toString()) }

    /** 改一条工具块的描述（D577）。`note` 空串 = 清空。 */
    suspend fun noteSet(config: JSONObject): Result<JSONObject> =
        call("note_set") { NativeBridge.noteSetJson(config.toString()) }

    /**
     * 这一轮的上下文图片清单（D248）。
     *
     * 只有 `View-Media` 能往里加；界面只能看和移出——界面能加的话，模型就不知道
     * 上下文里多了什么，那正是"看不见的上下文"。
     */
    suspend fun contextImages(session: String): Result<JSONObject> =
        call("images") { NativeBridge.imagesJson(session) }

    /** 把一张图移出上下文。`removed:false` = 它本来就不在里面，不是失败。 */
    suspend fun removeContextImage(session: String, id: String): Result<JSONObject> =
        call("image_remove") {
            NativeBridge.imageRemoveJson(
                JSONObject().put("session", session).put("id", id).toString(),
            )
        }

    /** 清空这一轮的上下文图片。 */
    suspend fun clearContextImages(session: String): Result<JSONObject> =
        call("image_clear") { NativeBridge.imageClearJson(session) }

    /** 应用代理配置。`proxy` 为 null 就是关。 */
    suspend fun proxyApply(config: JSONObject): Result<JSONObject> =
        call("proxy_apply") { NativeBridge.proxyApplyJson(config.toString()) }

    suspend fun proxyStatus(): Result<JSONObject> =
        call("proxy_status") { NativeBridge.proxyStatusJson() }

    /** 用表单里这一份探一次；不落库、不改全局。 */
    suspend fun proxyProbe(config: JSONObject): Result<JSONObject> =
        call("proxy_probe") { NativeBridge.proxyProbeJson(config.toString()) }

    suspend fun proxyServerStart(config: JSONObject): Result<JSONObject> =
        call("proxy_server_start") { NativeBridge.proxyServerStartJson(config.toString()) }

    suspend fun proxyServerStop(): Result<JSONObject> =
        call("proxy_server_stop") { NativeBridge.proxyServerStopJson() }

    /** 请求取消正在跑的那一轮。没在跑不算失败（`cancelled:false`）。 */
    suspend fun turnCancel(session: String): Result<JSONObject> =
        call("turn_cancel") { NativeBridge.turnCancelJson(session) }

    /**
     * 关掉一条正在跑的工具调用（0.15ak）。
     *
     * 只置标志，杀进程由 native 的等待循环做（超时与关闭在同一处，才分得清是谁停的）。
     * `found:false` = 那条调用已经结束了，**不是失败**——界面据此写"已经结束了"。
     */
    suspend fun toolCancel(session: String, callId: String): Result<JSONObject> =
        call("tool_cancel") {
            NativeBridge.toolCancelJson(
                JSONObject().put("session", session).put("call_id", callId).toString(),
            )
        }

    /**
     * 回答一条命令询问（D329）。
     *
     * `answered:false` = 那条已经不在等了（超时 / 被停 / 点晚了一拍），**不是失败**。
     */
    suspend fun toolAnswer(session: String, callId: String, verdict: String): Result<JSONObject> =
        call("tool_answer") {
            NativeBridge.toolAnswerJson(
                JSONObject()
                    .put("session", session)
                    .put("call_id", callId)
                    .put("verdict", verdict)
                    .toString(),
            )
        }

    /** 内置命令规则清单（D329）：设置页照它渲染分组开关。 */
    suspend fun shellRules(): Result<JSONObject> =
        call("shell_rules") { NativeBridge.shellRulesJson() }

    /**
     * 前缀重发：重试 / 续话（0.15h / D185）。**阻塞**到模型收尾，和 [turnRun] 一样在 IO 上跑。
     *
     * `up_to` / `target` 由调用方按"段内第几条"算好再传——这一层不替它算，
     * 因为"哪条算段首"是界面与 core 都必须一致的规矩（见 `TurnRepository.regen`）。
     */
    suspend fun turnRegen(config: JSONObject): Result<JSONObject> =
        call("turn_regen") { NativeBridge.turnRegenJson(config.toString()) }

    /**
     * 一次性补全（D158）。**空串也是有意义的结果**（模型回了空），
     * 所以只把 `ok:false` 当失败，交给调用方去判断拿到的东西能不能用。
     */
    suspend fun complete(config: JSONObject): Result<JSONObject> =
        call("complete") { NativeBridge.completeJson(config.toString()) }

    /** 改一条消息的某一块。`block` = `output` / `thinking` / `tool:<index>`。 */
    suspend fun applyBlockEdit(
        handle: Long,
        message: String,
        block: String,
        content: String,
    ): Result<JSONObject> = call("apply_block_edit") {
        NativeBridge.applyBlockEditJson(handle, message, block, content)
    }

    /**
     * 一次改几块（0.15f / D188）：正文落红、思考 / 工具块就地改，整批一个事务。
     *
     * `spec` = `{"message_id":"<具体 id>","ops":[…]}`——和模型的 `edit_unit` 同一套解析，
     * 所以界面上写错的 ops 与模型写错的 ops 会得到同一句报错。
     */
    suspend fun applyUnitEdits(handle: Long, spec: JSONObject): Result<JSONObject> =
        call("apply_unit_edits") { NativeBridge.applyUnitEditsJson(handle, spec.toString()) }

    /** 一个会话的 undo 日志（最近的在前）。`before` 是原文，导出直接用它。 */
    suspend fun undoLog(handle: Long, session: String): Result<JSONObject> =
        call("undo_log") { NativeBridge.undoLogJson(handle, session) }

    /** 删一版（`versionNo` 从 1 起；删整条消息走 [deleteMessage]）。 */
    suspend fun deleteVersion(
        handle: Long,
        message: String,
        versionNo: Long,
    ): Result<JSONObject> = call("delete_version") {
        NativeBridge.deleteVersionJson(handle, message, versionNo)
    }

    suspend fun settingsList(
        handle: Long,
        scope: SettingsScope,
        limit: Long = DEFAULT_LIST_LIMIT.toLong(),
    ): Result<JSONObject> = call("settings_list") {
        NativeBridge.listSettingsJson(handle, scope.wire, limit)
    }

    /**
     * 读一份文档。返回的信封里 `state` 有三种，**都不是错误**：
     * `ready`（带 `doc`）/ `missing` / `reset`（带 `reason`，核心已经按默认处理并记了一笔）。
     * 所以这里只把 `ok:false` 当失败，`state` 交给调用方解释。
     */
    suspend fun settingsGet(
        handle: Long,
        scope: SettingsScope,
        key: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<JSONObject> = call("settings_get") {
        NativeBridge.getSettingsJson(handle, scope.wire, key, nowMs)
    }

    /**
     * 写一份文档。`doc` 必须是 JSON **对象**——不是对象会被 C ABI 挡在写入口
     * （`bad_argument`），这里不预先判：判两遍就有两份规矩。
     *
     * `nowMs` 由这边给：客户端和核心各取一次系统时钟，同一次写入就会有两个时间戳。
     */
    suspend fun settingsPut(
        handle: Long,
        scope: SettingsScope,
        key: String,
        doc: JSONObject,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<JSONObject> = call("settings_put") {
        NativeBridge.putSettingsJson(handle, scope.wire, key, doc.toString(), nowMs)
    }

    /**
     * 预设列表 + 四态（0.14t / D178）。
     *
     * `assets` 是平台侧从 APK 读出来拼好的原文（[PresetRepository.assetsText]）；
     * 用户改过的那一份由核心自己从 `settings(scope=preset)` 读。
     */
    suspend fun presets(handle: Long, assets: String): Result<JSONObject> =
        call("presets") { NativeBridge.presetsJson(handle, assets) }

    /** 注册表里的全部工具名（0.17e）。面板按它渲染，不在 Kotlin 里另列一份。 */
    suspend fun toolNames(): Result<JSONObject> = call("tool_names") { NativeBridge.toolNamesJson() }

    /** 每个工具的默认说明（D536）：`{specs:[{name, description, parameters}], count}`。 */
    suspend fun toolSpecs(): Result<JSONObject> = call("tool_specs") { NativeBridge.toolSpecsJson() }

    /** 一条会话的待办清单（D541）。只读；`read` 这条路不推进 revision。 */
    /** 起代码托管网关（D549）。返回 `{port, prefix, gitconfig, hosts}`。 */
    suspend fun forgeGatewayStart(spec: String): Result<JSONObject> =
        call("forge_gateway_start") { NativeBridge.forgeGatewayStartJson(spec) }

    /**
     * 就地换凭据（D558）。端口与前缀不变，所以 `gitconfig` 不用重写。
     *
     * 用户吊销令牌、或者拨动「允许写入」之后**立刻**调它：不然已经起着的网关
     * 还拿着旧的那一份，照样能 push，直到应用重启（审查 F-06）。
     */
    suspend fun forgeGatewayUpdate(spec: String): Result<JSONObject> =
        call("forge_gateway_update") { NativeBridge.forgeGatewayUpdateJson(spec) }

    /** 停网关（D549）。幂等。 */
    suspend fun forgeGatewayStop(): Result<JSONObject> =
        call("forge_gateway_stop") { NativeBridge.forgeGatewayStopJson() }

    /** 读审计（D549）。**不含令牌**。 */
    suspend fun forgeAudit(): Result<JSONObject> =
        call("forge_audit") { NativeBridge.forgeAuditJson() }

    suspend fun todo(handle: Long, session: String): Result<JSONObject> =
        call("todo") { NativeBridge.storageTodoJson(handle, session) }

    /** 按块列库里的问题（D451）。 */
    suspend fun storageIssues(
        handle: Long,
        blocks: String = "",
        session: String = "",
    ): Result<JSONObject> = call("storage_issues") {
        NativeBridge.storageIssuesJson(handle, blocks, session)
    }

    /** 清掉某一块的坏数据（D451）。 */
    suspend fun repairBlock(handle: Long, block: String): Result<JSONObject> =
        call("repair_block") {
            NativeBridge.repairBlockJson(handle, JSONObject().put("block", block).toString())
        }

    /** **只摘掉库里那一行**，不动盘上的文件（D446）。 */
    suspend fun detachAttachment(handle: Long, id: String): Result<JSONObject> =
        call("attachment_detach") { NativeBridge.detachAttachmentJson(handle, id) }

    /** 在某条消息之后插一条用户分界线（D445）。 */
    suspend fun insertDivider(handle: Long, session: String, afterSeq: Long): Result<JSONObject> =
        call("divider_insert") {
            NativeBridge.insertDividerJson(
                handle,
                JSONObject().put("session", session).put("after_seq", afterSeq).toString(),
            )
        }

    /** 世界书导出（D464）：`{format, files:[{name,text}], books}`。 */
    suspend fun lorebookExport(library: String, format: String, books: List<String>): Result<JSONObject> =
        call("lorebook_export") {
            NativeBridge.lorebookExportJson(
                JSONObject()
                    .put("library", library)
                    .put("format", format)
                    .put("books", org.json.JSONArray(books))
                    .toString(),
            )
        }

    /** 扫一遍技能目录（D444）。 */
    suspend fun skillsList(root: String): Result<JSONObject> =
        call("skills_list") { NativeBridge.skillsListJson(root) }

    /** 这一轮要进上下文的技能块（D444）：`{text, count}`。 */
    /**
     * 技能块（D444）。`descriptionChars` = 每条描述最多几个字，**0 = 不截断**（D554）。
     *
     * 这个数由界面递进来：core 不认识 SharedPreferences，"哪台机器上的偏好"不该进协议层。
     * 不传时 core 用它自己的默认值（0，不截断）。
     */
    suspend fun skillsBlock(
        root: String,
        useAll: Boolean,
        names: List<String>,
        descriptionChars: Int = 0,
    ): Result<JSONObject> =
        call("skills_block") {
            NativeBridge.skillsBlockJson(
                JSONObject()
                    .put("root", root)
                    .put("use_all", useAll)
                    .put("names", org.json.JSONArray(names))
                    // 负数当 0：core 那边是无符号，负数传过去会被当成"省略"。
                    .put("description_chars", descriptionChars.coerceAtLeast(0))
                    .toString(),
            )
        }

    /**
     * 上下文管理面板的八行用量（D443）。
     *
     * `extra` 只放**库里没有的那几行**的原文；给数也行（`*_tokens`），但两边都算
     * 就会双倍——所以这一层只递原文，算数在 core 里做一次。
     */
    suspend fun contextBreakdown(
        handle: Long,
        session: String,
        extra: JSONObject,
    ): Result<JSONObject> = call("context_breakdown") {
        NativeBridge.contextBreakdownJson(handle, session, extra.toString())
    }

    /** 工具声明占多少 token（D443）：`{tools:[{name,tokens}], count}`。 */
    suspend fun toolDefinitionTokens(workspaceHandle: Long): Result<JSONObject> =
        call("tool_tokens") { NativeBridge.toolDefinitionTokensJson(workspaceHandle) }

    /**
     * 这一轮会注入什么（自检用）。真正跑一轮时 `turn_run` 在里面算同一份，
     * 所以这里的结果与请求里的那一段不会各说各话。
     */
    suspend fun presetsInject(
        handle: Long,
        assets: String,
        declared: String,
    ): Result<JSONObject> = call("presets_inject") {
        NativeBridge.presetsInjectJson(handle, assets, declared)
    }

    /** 删一份文档。幂等：删不存在的返回 `deleted:false`，不是失败。 */
    suspend fun settingsDelete(
        handle: Long,
        scope: SettingsScope,
        key: String,
    ): Result<JSONObject> = call("settings_delete") {
        NativeBridge.deleteSettingsJson(handle, scope.wire, key)
    }

    /**
     * 删一条分界线（D324）：压缩**只画线、不删原文**，所以删线就等于还原。
     *
     * 幂等：线本来就不在时返回 `deleted:false`。重开一次页面再点一下不该是失败。
     */
    suspend fun deleteDivider(handle: Long, divider: String): Result<JSONObject> =
        call("divider_delete") { NativeBridge.deleteDividerJson(handle, divider) }

    /**
     * 一次调用的外壳：三态检查 + `ok:false` 落成 `failure`。
     *
     * 不重试、不兜底、不缓存：这层只搬东西。哪一步失败都有 `kind` 说清楚是哪一类，
     * 界面上要写原因时直接拿来用。
     */
    private suspend fun call(what: String, block: () -> String): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!NativeBridge.loaded) {
                    throw NmoiFfiException(
                        "not_loaded",
                        "$what：原生层未加载（${NativeBridge.failureMessage ?: "未知原因"}）",
                    )
                }
                val text = try {
                    block()
                } catch (failure: UnsatisfiedLinkError) {
                    // `.so` 在、符号名不对：这跟"没打进包"是两种故障，混成一句会带偏排查方向。
                    throw NmoiFfiException(
                        "missing_symbol",
                        "$what：JNI 符号对不上（logcat 搜 No implementation found）",
                    )
                } catch (failure: Throwable) {
                    // 原生给了 null（OOM 兜底路径）会在调用点变成 NPE——这里也接住，
                    // 否则它会以"空指针"的样子冒到 Compose 里，跟设置面毫无关系。
                    throw NmoiFfiException(
                        "native_call",
                        "$what：原生调用抛错 ${failure.javaClass.simpleName}: ${failure.message}",
                    )
                }
                val envelope = try {
                    JSONObject(text)
                } catch (failure: Throwable) {
                    throw NmoiFfiException(
                        "bad_envelope",
                        "$what：原生层返回的不是 JSON——${text.take(80)}",
                    )
                }
                if (!envelope.ok()) {
                    throw NmoiFfiException(
                        envelope.errorKind(),
                        envelope.errorText(),
                        envelope.errorStatus(),
                    )
                }
                envelope
            }
        }
}

/**
 * 开库 → 跑一段 → 关库。**所有需要 storage 句柄的仓库共用这一份**（D156）。
 *
 * 每个仓库各抄一遍 open/close 的话，迟早有一处漏了 `finally`，
 * 然后句柄泄漏到"库被锁住"——那种故障离现场很远，查起来最贵。
 *
 * `block` 必须写成 `suspend (Long) -> Result<T>`：里面要等 FFI（`NmoiFfi` 是挂起的）。
 *
 * # 先过闸（D452）
 *
 * 开头那句 `StorageGate.ensure` 是"错先到、说明后到"的补丁：库没通过结构级校验时，
 * 这里不去开，而是等那一屏问题先摆出来。用户还没选（`Blocked`）时直接失败——
 * 否则每个仓库各自撞一次 blocked，界面上就成了一堆互不相干的报错。
 */
internal suspend fun <T> withStorageHandle(
    databasePath: String,
    block: suspend (Long) -> Result<T>,
): Result<T> = withContext(Dispatchers.IO) {
    // 统一在 IO 上（S4 剩处 / D650）：以前每个调用方各自 `withContext(IO)`，漏一个
    // 就是主线程开库（quick_check + 迁移）——一次几百毫秒的卡顿。`block` 内部可以再切，
    // 嵌套的 `withContext(IO)` 不换线程，代价为零。
    if (!NativeBridge.loaded) {
        return@withContext Result.failure(NmoiFfiException("not_loaded", "原生层没加载"))
    }
    StorageGate.ensure(databasePath)
    if (StorageGate.phase == StorageGate.Phase.Blocked) {
        return@withContext Result.failure(
            NmoiFfiException(
                "blocked",
                "库没通过校验（${StorageGate.issues.size} 处）：先选「修复」或「继续」",
            ),
        )
    }
    val opened = runCatching { StorageGate.open(databasePath) }
        .getOrElse {
            return@withContext Result.failure(
                NmoiFfiException("native_call", "打开库时报错：${it.message}"),
            )
        }
    if (!opened.ok()) {
        return@withContext Result.failure(
            NmoiFfiException(opened.errorKind(), "打开库失败：${opened.errorText()}"),
        )
    }
    if (opened.optString("state", "") != "ready") {
        return@withContext Result.failure(
            NmoiFfiException("blocked", "库没通过校验（state=${opened.optString("state")}）"),
        )
    }
    val handle = opened.optLong("handle", 0L)
    try {
        block(handle)
    } finally {
        runCatching { NativeBridge.closeStorageJson(handle) }
    }
}
