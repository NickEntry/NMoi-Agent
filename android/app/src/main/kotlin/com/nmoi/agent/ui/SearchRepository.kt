package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 搜索通道的配置（D521）：哪一家、地址、默认参数、上次探到哪些工具。
 *
 * 配置在 `files/search.json`，**key 在 `Vault`**（与供应商、MCP 请求头同一把主密钥）。
 * 这台服务器**不进 `mcp.json`**：用户 2026-12-06 要求 MCP 页保持"想填什么填什么"，
 * 搜索是功能，不是一条要他自己维护的服务器配置。
 */
internal class SearchSettings(
    val provider: String = "tavily",
    val url: String = "",
    /** 默认搜几条（模型没指定时用它）。 */
    val count: Int = SearchRequest.DEFAULT_COUNT,
    /** 默认要不要让对面把正文抓回来。 */
    val fetch: Boolean = false,
    /**
     * 模型**不能**自己调工具时：每次发消息前先搜一次，把结果拼进正文。
     *
     * 默认关。支持工具调用的模型根本用不上它——那种模型自己决定什么时候搜。
     */
    val everyTurn: Boolean = false,
    /** 上次探到的工具（含 schema，`turn` 要递给 core）。 */
    val tools: List<McpToolRow> = emptyList(),
    /** 挑中的那个搜索工具名。 */
    val tool: String = "",
    val lastOk: Boolean? = null,
    val lastError: String = "",
    val lastAt: Long = 0L,
) {
    val providerName: String get() = SearchProviders.find(provider)?.name ?: provider

    fun copy(
        provider: String = this.provider,
        url: String = this.url,
        count: Int = this.count,
        fetch: Boolean = this.fetch,
        everyTurn: Boolean = this.everyTurn,
        tools: List<McpToolRow> = this.tools,
        tool: String = this.tool,
        lastOk: Boolean? = this.lastOk,
        lastError: String = this.lastError,
        lastAt: Long = this.lastAt,
    ): SearchSettings = SearchSettings(
        provider = provider,
        url = url,
        count = count,
        fetch = fetch,
        everyTurn = everyTurn,
        tools = tools,
        tool = tool,
        lastOk = lastOk,
        lastError = lastError,
        lastAt = lastAt,
    )
}

/** 一次搜索的结果：拼好的一段文字 + 出处 + 哪些参数对面没接。 */
internal class SearchAnswer(
    val text: String,
    val provider: String,
    val ms: Long,
    val dropped: List<String>,
)

internal object SearchRepository {

    private const val FILE_NAME = "search.json"
    private const val VAULT_ID = "search-key"

    /** 拼给 core 的那台服务器 id：工具名会长成 `mcp__web__<对面工具>`。 */
    const val SERVER_ID = "web"

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** `null` = 还没配过（文件不存在）。配过但没填全也能读出来——界面要能显示"缺什么"。 */
    fun load(context: Context): SearchSettings? {
        val target = file(context)
        if (!target.isFile) return null
        val text = runCatching { target.readText() }.getOrNull() ?: return null
        val row = runCatching { JSONObject(text) }.getOrElse {
            NLog.w("Search", "search.json 读不出来：当成没配过（${it.message}）")
            return null
        }
        val tools = ArrayList<McpToolRow>()
        val array = row.optJSONArray("tools") ?: JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("name", "").trim()
            if (name.isEmpty()) continue
            tools.add(
                McpToolRow(
                    name = name,
                    description = item.optString("description", ""),
                    schema = item.optString("schema", ""),
                ),
            )
        }
        val lastOk = if (row.has("last_ok") && !row.isNull("last_ok")) row.optBoolean("last_ok") else null
        return SearchSettings(
            provider = row.optString("provider", "tavily"),
            url = row.optString("url", ""),
            count = row.optInt("count", SearchRequest.DEFAULT_COUNT)
                .coerceIn(1, SearchRequest.MAX_COUNT),
            fetch = row.optBoolean("fetch", false),
            everyTurn = row.optBoolean("every_turn", false),
            tools = tools,
            tool = row.optString("tool", ""),
            lastOk = lastOk,
            lastError = row.optString("last_error", ""),
            lastAt = row.optLong("last_at", 0L),
        )
    }

    fun save(context: Context, settings: SearchSettings) {
        val tools = JSONArray()
        for (tool in settings.tools) {
            tools.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("schema", tool.schema),
            )
        }
        val row = JSONObject()
            .put("version", 1)
            .put("provider", settings.provider)
            .put("url", settings.url)
            .put("count", settings.count)
            .put("fetch", settings.fetch)
            .put("every_turn", settings.everyTurn)
            .put("tools", tools)
            .put("tool", settings.tool)
            .put("last_ok", settings.lastOk ?: JSONObject.NULL)
            .put("last_error", settings.lastError)
            .put("last_at", settings.lastAt)
        val target = file(context)
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        temp.writeText(row.toString())
        // 先写完再改名：写到一半被杀时盘上不会留下读不出来的配置（与 mcp.json 同一条规矩）。
        if (!temp.renameTo(target)) {
            target.writeText(row.toString())
            temp.delete()
        }
    }

    /** key 在 `Vault` 里，配置文件里一个字符都不留。 */
    fun key(context: Context): String = Vault.load(context, VAULT_ID).orEmpty()

    fun saveKey(context: Context, key: String): Result<Unit> =
        Vault.save(context, VAULT_ID, key.trim())

    /** 配齐了没有：有配置、有地址、有 key。三者缺一都不能搜。 */
    fun configured(context: Context): Boolean {
        val settings = load(context) ?: return false
        return settings.url.isNotBlank() && key(context).isNotBlank()
    }

    fun clear(context: Context) {
        file(context).delete()
        Vault.clear(context, VAULT_ID)
        NLog.i("Search", "搜索配置已清掉")
    }

    /** 拼出一台临时服务器（不写进 `mcp.json`）。 */
    private fun configOf(settings: SearchSettings, key: String): McpServerConfig? {
        val provider = SearchProviders.find(settings.provider) ?: return null
        if (settings.url.isBlank()) return null
        return McpServerConfig(
            id = SERVER_ID,
            name = "网络搜索（${provider.name}）",
            transport = McpTransportKind.Http,
            url = settings.url.trim(),
            headers = mapOf(
                provider.headerName to SearchProviders.headerValue(provider, key),
            ),
            enabled = true,
            tools = settings.tools,
        )
    }

    /**
     * 这一轮带进对话的那一份（形状与 `McpRepository.turnJson` 里的一条完全一样）。
     *
     * 带**对面报的全部工具**：搜索之外，抓取（`scrape` / `extract`）、爬站这些也是
     * "搜到之后接着做"的下一步，塞给模型才有意义；只带搜索那一个等于把工具砍掉一半。
     */
    fun turnSpec(context: Context): JSONObject? {
        val settings = load(context) ?: return null
        if (settings.tools.isEmpty()) return null
        val key = key(context)
        if (key.isBlank()) return null
        val server = configOf(settings, key) ?: return null
        val spec = runCatching { McpRepository.spec(context, server) }.getOrElse {
            NLog.w("Search", "这一轮没带上搜索：${it.message}")
            return null
        }
        val tools = JSONArray()
        for (tool in settings.tools) {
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
        return spec
    }

    /**
     * 探一次：连上去、拿工具清单、挑出搜索工具、落盘。
     *
     * **不写 `mcp.json`**（走 `probeOnce`）：这台服务器本来就不在 MCP 清单里。
     */
    suspend fun probe(
        context: Context,
        settings: SearchSettings,
        key: String,
    ): Result<SearchSettings> {
        val server = configOf(settings, key)
            ?: return Result.failure(IllegalStateException("地址或服务商还没填全"))
        val probed = McpRepository.probeOnce(context, server)
        probed.onFailure { failure ->
            save(
                context,
                settings.copy(
                    lastOk = false,
                    lastError = failure.message.orEmpty(),
                    lastAt = System.currentTimeMillis(),
                ),
            )
        }
        return probed.mapCatching { result ->
            val tool = SearchTool.pick(result.tools)
                ?: error("对面一个工具都没报（${result.name.ifBlank { settings.providerName }}）")
            val updated = settings.copy(
                tools = result.tools,
                tool = tool.name,
                lastOk = true,
                lastError = "",
                lastAt = System.currentTimeMillis(),
            )
            save(context, updated)
            NLog.i(
                "Search",
                "${settings.providerName} 已连上：${result.tools.size} 个工具，" +
                    "用 ${tool.name}（${result.ms} ms）",
            )
            updated
        }
    }

    /**
     * 真搜一次。
     *
     * 参数按对面声明的 schema 填（[SearchTool.argumentsFor]）：对面没声明的字段不发，
     * 免得它回一句"未知参数"，而那句话看起来像"这个工具坏了"。
     */
    suspend fun search(context: Context, request: SearchRequest): Result<SearchAnswer> {
        val settings = load(context)
            ?: return Result.failure(IllegalStateException("还没配搜索：点输入框左边那颗放大镜"))
        val key = key(context)
        if (key.isBlank()) return Result.failure(IllegalStateException("还没填 key"))
        val ready = if (settings.tool.isBlank()) {
            probe(context, settings, key).getOrElse { return Result.failure(it) }
        } else {
            settings
        }
        val tool = ready.tools.firstOrNull { it.name == ready.tool }
            ?: SearchTool.pick(ready.tools)
            ?: return Result.failure(IllegalStateException("对面没有可用的搜索工具"))
        val server = configOf(ready, key)
            ?: return Result.failure(IllegalStateException("地址还没填"))
        // 参数按对面声明的 schema 填（`fieldsOf` 读 schema，`argumentsFor` 是纯逻辑）。
        val arguments = SearchTool.argumentsFor(SearchTool.fieldsOf(tool.schema), request)
        val payload = JSONObject()
        for ((name, value) in arguments.values) {
            payload.put(name, if (value is List<*>) JSONArray(value.toList()) else value)
        }
        val started = System.currentTimeMillis()
        return McpRepository.call(context, server, tool.name, payload.toString())
            .mapCatching { text ->
                if (text.isBlank()) error("对面回了空结果（${tool.name}）")
                SearchAnswer(
                    text = SearchTool.format(ready.providerName, request.query, text),
                    provider = ready.providerName,
                    ms = System.currentTimeMillis() - started,
                    dropped = arguments.dropped,
                )
            }
    }
}