package com.nmoi.agent.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * MCP 服务器（D505）：配置存在 `files/mcp.json`，条目与 `crates/ffi/src/mcp.rs` 的
 * spec 一一对应。
 *
 * # 为什么不进库
 *
 * 一台服务器"能不能连"取决于这台设备：`npx` 在不在、容器装没装、`/workspace` 绑到谁。
 * 跟着数据走的话，导到另一台机器上就是一句空话（与 `tool.*` 那一批开关同一个理由）。
 * 但**工具清单与上次的结果**也一起存在这儿：它们是"上一次连上时对面说了什么"，
 * 换个设备本来就该重连一次，留着只是让面板能显示数字而不是"未知"。
 *
 * # 谁在用
 *
 * - 设置 → 工具与工作区 → MCP 服务器：列表 / 编辑 / 测试连接；
 * - 聊天页「工具」面板：每个服务器一行（名字 + `已连/总数`），点开进编辑页。
 *
 * # 工具怎么进对话（D506）
 *
 * `turnJson()` 把"启用且探到过工具"的服务器连清单一起递进 `turn_run`，core 按
 * `mcp__<服务器>__<工具>` 注册进本轮的工具表。所以界面上那两个开关都真的有效果：
 * 服务器那一颗决定"这一台带不带"，工具那一颗落在 `tools_off` 里、决定"这一条声明不声明"。
 *
 * 清单是**上一次 probe 的结果**：没探到过的服务器这一轮不参与（`tools` 为空就不发）。
 */
internal enum class McpTransportKind(val wire: String, val label: String) {
    Http("http", "HTTP"),
    Sse("sse", "SSE"),
    Stdio("stdio", "STDIO"),
    ;

    companion object {
        fun of(text: String): McpTransportKind =
            entries.firstOrNull { it.wire == text.trim().lowercase() } ?: Http
    }
}

/**
 * STDIO 用哪种 shell 起（D505）。
 *
 * 与终端那三档不是一回事：那三档是"用谁的身份"（普通 / root / Shizuku），
 * 这一格是"跑在宿主上还是容器里"。容器那一档要 proot，所以只有装过隔离环境才可选。
 */
internal enum class McpShellKind(val wire: String, val label: String) {
    System("system", "系统 shell"),
    Container("container", "容器"),
    ;

    companion object {
        fun of(text: String): McpShellKind =
            entries.firstOrNull { it.wire == text.trim().lowercase() } ?: System
    }
}

/**
 * `tools/list` 回来的一条。
 *
 * `schema` 是对面报的 `inputSchema` 原文（JSON 文本）。留着它是因为**模型要看参数**：
 * 只给名字与描述，模型只能瞎猜参数名。空串 = 那次 probe 没带 schema，
 * 发给 core 时按"没有参数"处理，不编一个。
 */
internal class McpToolRow(
    val name: String,
    val description: String,
    val schema: String = "",
)

/**
 * 一台服务器。
 *
 * `id` 是**工具名的中间那段**（`mcp__<id>__<tool>`），所以它要短、要稳、不许含 `__`；
 * 改名不影响它，改它等于换了一套工具名。
 */
internal class McpServerConfig(
    val id: String,
    val name: String,
    val transport: McpTransportKind,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: String = "",
    val args: List<String> = emptyList(),
    val cwd: String = "",
    val env: Map<String, String> = emptyMap(),
    val shell: McpShellKind = McpShellKind.System,
    val workspaceId: String = "",
    val enabled: Boolean = true,
    val tools: List<McpToolRow> = emptyList(),
    /** `null` = 还没试过。试过之后无论成败都记一笔，面板上才有一句实话。 */
    val lastOk: Boolean? = null,
    val lastError: String = "",
    val lastAt: Long = 0L,
    val lastServerName: String = "",
    val lastProtocol: String = "",
) {
    /** 模型看到的那个工具名。 */
    fun toolName(tool: String): String = "mcp__${id}__$tool"

    fun copy(
        id: String = this.id,
        name: String = this.name,
        transport: McpTransportKind = this.transport,
        url: String = this.url,
        headers: Map<String, String> = this.headers,
        command: String = this.command,
        args: List<String> = this.args,
        cwd: String = this.cwd,
        env: Map<String, String> = this.env,
        shell: McpShellKind = this.shell,
        workspaceId: String = this.workspaceId,
        enabled: Boolean = this.enabled,
        tools: List<McpToolRow> = this.tools,
        lastOk: Boolean? = this.lastOk,
        lastError: String = this.lastError,
        lastAt: Long = this.lastAt,
        lastServerName: String = this.lastServerName,
        lastProtocol: String = this.lastProtocol,
    ): McpServerConfig = McpServerConfig(
        id = id,
        name = name,
        transport = transport,
        url = url,
        headers = headers,
        command = command,
        args = args,
        cwd = cwd,
        env = env,
        shell = shell,
        workspaceId = workspaceId,
        enabled = enabled,
        tools = tools,
        lastOk = lastOk,
        lastError = lastError,
        lastAt = lastAt,
        lastServerName = lastServerName,
        lastProtocol = lastProtocol,
    )
}

/** 一次测试连接的结果。`tools` 是**这一次**回来的清单，会一起落盘。 */
internal class McpProbe(
    val protocol: String,
    val name: String,
    val ms: Long,
    val tools: List<McpToolRow>,
)

internal object McpRepository {
    private const val FILE_NAME = "mcp.json"

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /**
     * 读全部。文件不在 = 一台都没有；文件坏了也按"一台都没有"读，但**不覆盖**它——
     * 下一次保存会把它换掉，而覆盖之前用户至少有日志可查。
     */
    fun load(context: Context): List<McpServerConfig> {
        val file = file(context)
        if (!file.isFile) return emptyList()
        val parsed = runCatching { JSONObject(file.readText()) }.getOrElse {
            NLog.w("Mcp", "mcp.json 读不出来（${it.message}）：按空清单处理，文件没动")
            return emptyList()
        }
        val rows = parsed.optJSONArray("servers") ?: return emptyList()
        val out = mutableListOf<McpServerConfig>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.optString("id", "").trim()
            if (id.isEmpty()) continue
            out.add(
                McpServerConfig(
                    id = id,
                    name = row.optString("name", id),
                    transport = McpTransportKind.of(row.optString("transport", "http")),
                    url = row.optString("url", ""),
                    headers = loadHeaders(context, id),
                    command = row.optString("command", ""),
                    args = readList(row.optJSONArray("args")),
                    cwd = row.optString("cwd", ""),
                    env = readMap(row.optJSONObject("env")),
                    shell = McpShellKind.of(row.optString("shell", "system")),
                    workspaceId = row.optString("workspace", ""),
                    enabled = row.optBoolean("enabled", true),
                    tools = readTools(row.optJSONArray("tools")),
                    lastOk = if (row.has("last_ok") && !row.isNull("last_ok")) {
                        row.optBoolean("last_ok")
                    } else {
                        null
                    },
                    lastError = row.optString("last_error", ""),
                    lastAt = row.optLong("last_at", 0L),
                    lastServerName = row.optString("last_name", ""),
                    lastProtocol = row.optString("last_protocol", ""),
                ),
            )
        }
        return out
    }

    fun save(context: Context, servers: List<McpServerConfig>) {
        val rows = JSONArray()
        for (server in servers) rows.put(write(server))
        val document = JSONObject().put("version", 1).put("servers", rows)
        val file = file(context)
        val temp = File(file.parentFile, "$FILE_NAME.tmp")
        temp.writeText(document.toString())
        // 先写完再改名：写到一半被杀时，盘上不会留下一份读不出来的配置。
        if (!temp.renameTo(file)) {
            file.writeText(document.toString())
            temp.delete()
        }
        NLog.i("Mcp", "已保存 ${servers.size} 台 MCP 服务器")
    }

    fun find(context: Context, id: String): McpServerConfig? =
        load(context).firstOrNull { it.id == id }

    /** 新增或按 `id` 替换。返回替换后的整份清单，调用方拿它刷界面，不用再读一次盘。 */
    fun upsert(context: Context, server: McpServerConfig): List<McpServerConfig> {
        val rows = load(context).toMutableList()
        val index = rows.indexOfFirst { it.id == server.id }
        if (index >= 0) rows[index] = server else rows.add(server)
        save(context, rows)
        // 请求头（`Authorization` 这类）**只以密文存在**（notes/secrets.md L1）：
        // 与供应商的 key 同一把主密钥，落盘的是密文，配置那份明文里一个值都不留。
        saveHeaders(context, server.id, server.headers)
        return rows
    }

    fun remove(context: Context, id: String): List<McpServerConfig> {
        val rows = load(context).filterNot { it.id == id }
        save(context, rows)
        Vault.clear(context, vaultId(id))
        return rows
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean): List<McpServerConfig> {
        val rows = load(context).map { if (it.id == id) it.copy(enabled = enabled) else it }
        save(context, rows)
        return rows
    }

    /**
     * 一台服务器的状态，一句话。**只写有依据的那几种**：
     *
     * - 停用：不参与；
     * - 连过：`已连 · N 个工具`（N 是上一次 `tools/list` 的数量）；
     * - 试过没连上：把对面/系统那句话原样带出来；
     * - 没试过：`还没连过`。
     */
    fun statusLine(server: McpServerConfig): String = when {
        !server.enabled -> "已停用${if (server.tools.isEmpty()) "" else " · ${server.tools.size} 个工具"}"
        server.lastOk == true -> "已连 · ${server.tools.size} 个工具"
        server.lastOk == false -> "没连上：${server.lastError.ifBlank { "原因没记下来" }}"
        else -> "还没连过"
    }

    /** 拼给 core 的那一份 spec（`crates/ffi/src/mcp.rs` 的输入）。 */
    fun spec(context: Context, server: McpServerConfig): JSONObject {
        val row = JSONObject().put("id", server.id).put("transport", server.transport.wire)
        if (server.headers.isNotEmpty()) {
            val headers = JSONObject()
            for ((key, value) in server.headers) headers.put(key, value)
            row.put("headers", headers)
        }
        if (server.transport == McpTransportKind.Stdio) {
            row.put("command", server.command.trim())
            if (server.args.isNotEmpty()) row.put("args", JSONArray(server.args))
            if (server.env.isNotEmpty()) {
                val env = JSONObject()
                for ((key, value) in server.env) env.put(key, value)
                row.put("env", env)
            }
            row.put("shell", server.shell.wire)
            if (server.shell == McpShellKind.Container) {
                // 容器那一档要五件坐标；装没装由 `EnvirConfig.ready` 说话，
                // 没装就**别发**——发一份缺路径的配置，core 只会回一句"缺 proot"。
                val installed = EnvirConfig.ready(context)
                    ?: throw McpConfigException(
                        "隔离环境还没装好（设置 → 工具与工作区 → 隔离环境）",
                    )
                val workspace = WorkspaceRepository.resolveRef(context, server.workspaceId)
                row.put("envir", EnvirConfig.json(context, installed, null))
                row.put("workspace", workspace.dir.absolutePath)
            }
            if (server.cwd.isNotBlank()) row.put("cwd", server.cwd.trim())
        } else {
            row.put("url", server.url.trim())
        }
        return row
    }

    /**
     * 连一次，拿工具清单。**成功与失败都落盘**：面板上下一次打开就能说出上次的结果，
     * 而不是又从"还没连过"开始。
     */
    suspend fun probe(context: Context, server: McpServerConfig): Result<McpProbe> =
        probe(context, server, save = true)

    /**
     * 探一次，**不往 `mcp.json` 里写**（D521）。
     *
     * 搜索通道那台服务器是拼出来的（id `web`），它不在 MCP 清单里；
     * 让它走 `probe` 会顺手触发一次按 id 匹配的 `save`——内容虽然不变，
     * 但 `mcp.json` 会多一次写入，而"谁写了我这份配置"以后会是个问题。
     */
    suspend fun probeOnce(context: Context, server: McpServerConfig): Result<McpProbe> =
        probe(context, server, save = false)

    private suspend fun probe(
        context: Context,
        server: McpServerConfig,
        save: Boolean,
    ): Result<McpProbe> {
        val row = runCatching { spec(context, server) }.getOrElse {
            if (save) remember(context, server.id, null, it.message.orEmpty(), emptyList(), "", "")
            return Result.failure(it)
        }
        val result = NmoiFfi.mcpProbe(row)
        return result.fold(
            onSuccess = { envelope ->
                // `input_schema` 原样留成文本：它是给模型看的声明，中间不改一个字节。
                val tools = readTools(envelope.optJSONArray("tools"), withSchema = true)
                if (save) {
                    remember(
                        context,
                        server.id,
                        true,
                        "",
                        tools,
                        envelope.optString("name", ""),
                        envelope.optString("protocol", ""),
                    )
                }
                Result.success(
                    McpProbe(
                        protocol = envelope.optString("protocol", ""),
                        name = envelope.optString("name", ""),
                        ms = envelope.optLong("ms", 0L),
                        tools = tools,
                    ),
                )
            },
            onFailure = { failure ->
                if (save) {
                    remember(context, server.id, false, failure.message.orEmpty(), emptyList(), "", "")
                }
                Result.failure(failure)
            },
        )
    }

    /**
     * 一轮请求里带的那一份（D506）：**只带启用且探到过工具的**服务器。
     *
     * 没探到工具的（新加的、上次没连上的）不发——发了 core 也只会注册出零个工具，
     * 而"启用着却一条都没声明"在界面上就是一句空话。
     */
    fun turnJson(context: Context): JSONArray {
        val array = JSONArray()
        for (server in load(context)) {
            if (!server.enabled || server.tools.isEmpty()) continue
            val built = runCatching { spec(context, server) }
            val spec = built.getOrNull()
            if (spec == null) {
                // 拼不出来（容器没装、命令空着）：这一台这一轮不参与，记一行日志。
                NLog.w("Mcp", "${server.id} 这一轮没带上：${built.exceptionOrNull()?.message}")
                continue
            }
            val tools = JSONArray()
            for (tool in server.tools) {
                tools.put(
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put(
                            "input_schema",
                            runCatching { JSONObject(tool.schema.ifBlank { "{}" }) }
                                .getOrElse { JSONObject() },
                        ),
                )
            }
            spec.put("tools", tools)
            array.put(spec)
        }
        return array
    }

    /** 调一个工具。参数是 JSON 对象文本（模型给的那一份原样转交）。 */
    suspend fun call(
        context: Context,
        server: McpServerConfig,
        tool: String,
        arguments: String,
    ): Result<String> {
        val row = runCatching {
            spec(context, server).put("tool", tool).put("arguments", JSONObject(arguments.ifBlank { "{}" }))
        }.getOrElse { return Result.failure(it) }
        return NmoiFfi.mcpCall(row).map { envelope ->
            envelope.optString("text", "")
        }
    }

    private suspend fun remember(
        context: Context,
        id: String,
        ok: Boolean?,
        error: String,
        tools: List<McpToolRow>,
        serverName: String,
        protocol: String,
    ) = withContext(Dispatchers.IO) {
        val rows = load(context).map { server ->
            if (server.id != id) {
                server
            } else {
                server.copy(
                    lastOk = ok,
                    lastError = error,
                    lastAt = System.currentTimeMillis(),
                    tools = tools,
                    lastServerName = serverName,
                    lastProtocol = protocol,
                )
            }
        }
        save(context, rows)
    }

    private fun vaultId(id: String): String = "mcp-headers-$id"

    private fun loadHeaders(context: Context, id: String): Map<String, String> {
        if (!Vault.has(context, vaultId(id))) return emptyMap()
        val plain = Vault.load(context, vaultId(id)) ?: return emptyMap()
        val parsed = runCatching { JSONObject(plain) }.getOrElse {
            NLog.w("Mcp", "$id 的请求头解出来不是 JSON：当成没配过")
            return emptyMap()
        }
        return readMap(parsed)
    }

    private fun saveHeaders(context: Context, id: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            Vault.clear(context, vaultId(id))
            return
        }
        Vault.save(context, vaultId(id), jsonOf(headers).toString()).onFailure {
            NLog.w("Mcp", "$id 的请求头没存进 vault：${it.message}")
        }
    }

    private fun write(server: McpServerConfig): JSONObject = JSONObject()
        .put("id", server.id)
        .put("name", server.name)
        .put("transport", server.transport.wire)
        .put("url", server.url)
        .put("command", server.command)
        .put("args", JSONArray(server.args))
        .put("cwd", server.cwd)
        .put("env", jsonOf(server.env))
        .put("shell", server.shell.wire)
        .put("workspace", server.workspaceId)
        .put("enabled", server.enabled)
        .put(
            "tools",
            JSONArray().also { rows ->
                for (tool in server.tools) {
                    rows.put(
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("schema", tool.schema),
                    )
                }
            },
        )
        .apply {
            if (server.lastOk != null) put("last_ok", server.lastOk)
            if (server.lastError.isNotEmpty()) put("last_error", server.lastError)
            if (server.lastAt > 0L) put("last_at", server.lastAt)
            if (server.lastServerName.isNotEmpty()) put("last_name", server.lastServerName)
            if (server.lastProtocol.isNotEmpty()) put("last_protocol", server.lastProtocol)
        }

    private fun jsonOf(values: Map<String, String>): JSONObject {
        val out = JSONObject()
        for ((key, value) in values) out.put(key, value)
        return out
    }

    private fun readMap(value: JSONObject?): Map<String, String> {
        if (value == null) return emptyMap()
        val out = mutableMapOf<String, String>()
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = value.optString(key, "")
        }
        return out
    }

    private fun readList(value: JSONArray?): List<String> {
        if (value == null) return emptyList()
        val out = mutableListOf<String>()
        for (index in 0 until value.length()) {
            value.optString(index).takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    private fun readTools(value: JSONArray?, withSchema: Boolean = false): List<McpToolRow> {
        if (value == null) return emptyList()
        val out = mutableListOf<McpToolRow>()
        for (index in 0 until value.length()) {
            val row = value.optJSONObject(index) ?: continue
            val name = row.optString("name", "").trim()
            if (name.isEmpty()) continue
            out.add(
                McpToolRow(
                    name = name,
                    description = row.optString("description", ""),
                    // 探回来的那一份叫 `input_schema`（FFI 的信封名），盘上那一份叫
                    // `schema`——两个名字是同一个东西，只在这里对齐一次。
                    schema = if (withSchema) {
                        row.optJSONObject("input_schema")?.toString().orEmpty()
                    } else {
                        row.optString("schema", "")
                    },
                ),
            )
        }
        return out
    }

    /**
     * 新的标识：短、稳、不含 `__`（那是工具名的分隔符），也不许以数字开头之外的花样。
     * 从名字生成，撞了加序号——工具名是给模型看的，不该因为两个"文件系统"就互相顶掉。
     */
    fun suggestId(context: Context, name: String): String {
        val slug = name.trim().lowercase()
        .map { char -> if (char.isLetterOrDigit()) char else '-' }
        .joinToString("")
        .trim('-')
        .ifEmpty { "server" }
        val taken = load(context).map { it.id }.toSet()
        if (slug !in taken) return slug
        var index = 2
        while ("$slug-$index" in taken) index += 1
        return "$slug-$index"
    }
}

/** 配置拼不出来时（缺容器、缺命令）的失败：界面直接把这句显示在页面上。 */
internal class McpConfigException(message: String) : Exception(message)

// ---------------------------------------------------------------------------
// 纯逻辑：几段文本 ↔ 几个字段。放在这里是为了能在单测里打（不需要 Context）。
// ---------------------------------------------------------------------------

/**
 * 请求头：一行一条，`名称: 值`。
 *
 * 用冒号而不是 `=`：HTTP 头本来就是这个写法，用户从 curl / 文档里抄过来不用改。
 * 第一条冒号切分，后面允许再出现冒号（`Bearer a:b` 那种值不该被吃掉）。
 */
internal fun parseHeaderLines(text: String): Map<String, String> {
    val out = linkedMapOf<String, String>()
    for (line in text.lines()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        val at = trimmed.indexOf(':')
        if (at <= 0) continue
        val name = trimmed.substring(0, at).trim()
        val value = trimmed.substring(at + 1).trim()
        if (name.isEmpty()) continue
        out[name] = value
    }
    return out
}

internal fun formatHeaderLines(headers: Map<String, String>): String =
    headers.entries.joinToString("\n") { (name, value) -> "$name: $value" }

/** 环境变量：一行一条，`KEY=VALUE`。值里可以再出现 `=`。 */
internal fun parseEnvLines(text: String): Map<String, String> {
    val out = linkedMapOf<String, String>()
    for (line in text.lines()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        val at = trimmed.indexOf('=')
        if (at <= 0) continue
        val name = trimmed.substring(0, at).trim()
        if (name.isEmpty()) continue
        out[name] = trimmed.substring(at + 1).trim()
    }
    return out
}

internal fun formatEnvLines(env: Map<String, String>): String =
    env.entries.joinToString("\n") { (name, value) -> "$name=$value" }

/** 参数：一行一个。空行跳过，**不 trim**——参数里的前导空格有时候是有意义的。 */
internal fun parseArgLines(text: String): List<String> = text.lines().filter { it.isNotBlank() }

/**
 * 标识能不能用。`null` = 能用；否则是一句"改哪儿"。
 *
 * 三条：非空、不含 `__`（工具名的分隔符）、只用 `[a-z0-9_-]`（工具名要发给模型，
 * 大小写与空格在那边会被当成不同的名字）。
 */
internal fun mcpIdProblem(id: String): String? {
    val text = id.trim()
    if (text.isEmpty()) return "标识不能为空"
    if (text.contains("__")) return "标识里不能有连续两个下划线（那是工具名的分隔符）"
    if (text.any { !(it.isLowerCase() || it.isDigit() || it == '-' || it == '_') }) {
        return "标识只能用 a-z、0-9、- 和 _"
    }
    return null
}

/**
 * `cwd` 与 shell 档位配不配。`null` = 可以。
 *
 * 两档的"工作目录"根本不是同一个坐标系：系统 shell 是宿主机路径（绝对路径），
 * 容器那一档是**相对 `/workspace`** 的（core 会拼成 `/workspace/<相对>`）。
 * 混着填不会立刻报错——它会以一句 spawn 失败的样子出现在测试连接里，
 * 而那句话看不出是路径填错了。
 */
internal fun mcpCwdProblem(shell: McpShellKind, cwd: String): String? {
    val text = cwd.trim()
    if (text.isEmpty()) return null
    return when (shell) {
        McpShellKind.System ->
            if (text.startsWith("/")) null else "系统 shell 的工作目录要写绝对路径"
        McpShellKind.Container ->
            if (text.startsWith("/")) "容器那一档的工作目录要写相对 /workspace 的路径" else null
    }
}

/** 一个工具在面板上的短名：去掉服务器前缀，剩下的就是对面给的那个名字。 */
internal fun mcpToolShortName(serverId: String, full: String): String =
    full.removePrefix("mcp__${serverId}__")