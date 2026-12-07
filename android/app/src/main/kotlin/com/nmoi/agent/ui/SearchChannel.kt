package com.nmoi.agent.ui

import org.json.JSONObject

/**
 * 内置搜索通道（D521）：八家服务商、参数怎么填、结果怎么摆。
 *
 * # 这不是 MCP 页里的东西
 *
 * 用户 2026-12-06 说清了两件事：**搜索要内置**；**MCP 那一页不要预置**（想填什么填什么）。
 * 所以 MCP 页保持一张白纸——自己加服务器、自己填传输与请求头。
 * 而"搜索"是一个**功能**：配一家、贴 key 就能搜，用户不需要知道底下是 MCP 协议。
 *
 * 底下确实还是 MCP（D505–D509 那套 HTTP/SSE 客户端），但那是实现细节：
 * 界面上的服务器 id 是 [SERVER_ID]（`web`），工具名长成 `mcp__web__tavily_search`，
 * 与用户自己加的 MCP 服务器走同一条管道，不另起一套 HTTP 客户端。
 *
 * # 参数为什么不是写死的
 *
 * 各家搜索工具的参数名不一样（`max_results` / `numResults` / `limit` / `count`…），
 * 而这些名字**对面会在 `tools/list` 里声明**——D505 起就存下来了（`McpToolRow.schema`）。
 * 所以这里不做"每家一张参数名表"：给一份 schema，按里面**声明过的**字段去填，
 * 没声明的就丢掉并回报。写死表的下场是某家改了字段名，报错在对面、看起来像 key 错了。
 */
internal class SearchProvider(
    val id: String,
    val name: String,
    /** 托管地址。空串 = 官方没有托管地址，要用户自己填。 */
    val url: String,
    /** 认证用的请求头名。 */
    val headerName: String,
    /** 值的前缀（`"Bearer "` 或空）。 */
    val headerPrefix: String,
    /** 一句实话：这家的 key 在哪拿、有什么要注意的。 */
    val note: String,
)

internal object SearchProviders {

    /**
     * 八家（用户 2026-12-06 指定）。地址取自各家官方文档（抓取日期 2026-12-06），
     * 界面上可改——这些地址会变，预置只是省得手打。
     *
     * DeepSeek 与 Grok 留空：这两家官方**没有**托管的搜索服务（一个是 REST Search&Fetch，
     * 一个是 Responses API 内置工具），地址要用户填自己那台。留空是"不编一个地址给你"。
     */
    val all: List<SearchProvider> = listOf(
        SearchProvider(
            "tavily", "Tavily", "https://mcp.tavily.com/mcp/",
            "Authorization", "Bearer ",
            "搜索 + 抓取；key 在 tavily.com 的 API Keys 页。",
        ),
        SearchProvider(
            "exa", "Exa", "https://mcp.exa.ai/mcp",
            "x-api-key", "",
            "语义搜索 + 抓页面；key 在 dashboard.exa.ai。不给 key 也能用，只是限额低。",
        ),
        SearchProvider(
            "linkup", "Linkup", "https://mcp.linkup.so/mcp",
            "Authorization", "Bearer ",
            "搜索 + 抓取；key 在 app.linkup.so。",
        ),
        SearchProvider(
            "firecrawl", "Firecrawl", "https://mcp.firecrawl.dev/v2/mcp",
            "x-firecrawl-api-key", "",
            "搜索 + 抓取 + 爬站；默认按实测可用的 x-firecrawl-api-key，" +
                "官方文档也认 Authorization: Bearer。",
        ),
        SearchProvider(
            "tinyfish", "TinyFish", "https://agent.tinyfish.ai/mcp",
            "Authorization", "Bearer ",
            "搜索 + 浏览器自动化；key 在 agent.tinyfish.ai/api-keys。",
        ),
        SearchProvider(
            "parallel", "Parallel", "https://mcp.parallel.ai/mcp",
            "Authorization", "Bearer ",
            "搜索 / 抓取 / 深研究；key 在 platform.parallel.ai。",
        ),
        SearchProvider(
            "deepseek", "DeepSeek", "",
            "Authorization", "Bearer ",
            "官方没有托管的搜索服务（它自己的 Search & Fetch 是 REST：/v1/tools/search）。" +
                "地址填你手上那台的。",
        ),
        SearchProvider(
            "grok", "Grok / xAI", "",
            "Authorization", "Bearer ",
            "xAI 的 web_search 在 Responses API 里。地址填你手上那台的。",
        ),
    )

    fun find(id: String): SearchProvider? = all.firstOrNull { it.id == id }

    /**
     * 拼请求头的值。贴进来的 key 常常自带 `Bearer `（从文档复制整行），直接拼会变成
     * `Bearer Bearer xxx`——对面回 401，看起来像 key 错了。只有需要前缀的那几家才剥。
     */
    fun headerValue(provider: SearchProvider, key: String): String {
        var clean = key.trim()
        if (provider.headerPrefix.isNotEmpty()) {
            for (prefix in listOf("Bearer ", "bearer ", "BEARER ")) {
                if (clean.startsWith(prefix)) {
                    clean = clean.removePrefix(prefix).trim()
                    break
                }
            }
        }
        return provider.headerPrefix + clean
    }

    /** key 有什么毛病。`null` = 能用。允许整行带 `Bearer `（文档里就是这么写的）。 */
    fun keyProblem(key: String): String? {
        var clean = key.trim()
        for (prefix in listOf("Bearer ", "bearer ", "BEARER ")) {
            if (clean.startsWith(prefix)) {
                clean = clean.removePrefix(prefix).trim()
                break
            }
        }
        if (clean.isEmpty()) return "还没贴 key"
        if (clean.any { it.isWhitespace() }) return "key 里不该有空格：多半是把一整行连标签一起粘进来了"
        if (clean.startsWith("http://") || clean.startsWith("https://")) return "这看着像地址，不是 key"
        if (clean.length > 512) return "这一串太长了，不像 key"
        return null
    }

    /**
     * 地址有什么毛病。`null` = 能用。
     *
     * 用户明确要求过 **key 不进 URL**，所以地址里出现 `key=` / `apiKey=` / `token=`
     * 这类参数时要点出来——不是拦死（它确实能用），是说清该挪到 key 框里走请求头。
     */
    fun urlProblem(url: String): String? {
        val clean = url.trim()
        if (clean.isEmpty()) return "地址还没填"
        if (!clean.startsWith("https://")) return "地址要以 https:// 开头"
        if (!clean.contains(".")) return "这不像一个地址"
        val query = clean.substringAfter('?', missingDelimiterValue = "").lowercase()
        if (query.isNotEmpty()) {
            val keys = listOf("apikey=", "api_key=", "key=", "token=", "secret=")
            if (keys.any { query.contains(it) }) {
                return "把 key 从地址里挪到下面的框里：它只走请求头，不进 URL（URL 会进日志）"
            }
        }
        return null
    }
}

/** 一次搜索要带的参数。**这几个就是 AI 能自己填的**（条数、站点、时间、要不要抓正文）。 */
internal data class SearchRequest(
    val query: String,
    val count: Int = DEFAULT_COUNT,
    val includeDomains: List<String> = emptyList(),
    val excludeDomains: List<String> = emptyList(),
    /** `day` / `week` / `month` / `year`；空 = 不限。 */
    val freshness: String = "",
    val fetch: Boolean = false,
) {
    companion object {
        /** 没指定时搜几条。5 条够答一个问题，又不至于把上下文塞满。 */
        const val DEFAULT_COUNT = 5

        /** 一次最多要几条。20 是各家免费档也吃得下的量。 */
        const val MAX_COUNT = 20
    }
}

/**
 * 给对面工具的那一份参数：填了什么、对面没声明所以丢掉了什么。
 *
 * `dropped` 是**要给人看的**：模型想按站点筛，对面不支持，界面上就该说
 * "这家不支持按站点筛"，而不是悄悄不筛。
 */
internal data class SearchArguments(
    /** 有序的键值对。值是 `String` / `Int` / `Boolean` / `List<String>`——转成 JSON 是调用方的事。 */
    val values: List<Pair<String, Any>>,
    val filled: List<String>,
    val dropped: List<String>,
)

/**
 * schema 里声明过的字段：名字 → 类型。
 *
 * 单独抽出来是因为 `org.json` 在 JVM 单测里是**桩**（一调就 `Stub!`），
 * 而"该填哪几个字段"正是最该被测的那一段。所以：[fieldsOf] 碰 JSON（薄、靠编译与真机），
 * [SearchTool.argumentsFor] 只吃这张表（纯、可测）。
 */
internal class SchemaFields(val types: Map<String, String>) {
    fun has(name: String): Boolean = types.containsKey(name)
}

internal object SearchTool {

    /** 把对面报的 `inputSchema` 读成字段表。`null` = 没报 schema（只填查询词）。 */
    fun fieldsOf(schema: String): SchemaFields? =
        runCatching {
            val properties = JSONObject(schema).optJSONObject("properties") ?: return null
            val types = LinkedHashMap<String, String>()
            properties.keys().forEach { name ->
                val field = properties.optJSONObject(name)
                val type = field?.opt("type")
                types[name] = when {
                    type is String -> type
                    field?.optJSONArray("type") != null -> {
                        val array = field.optJSONArray("type")
                        (0 until array.length())
                            .map { array.optString(it) }
                            .firstOrNull { it.isNotEmpty() && it != "null" }
                            .orEmpty()
                    }
                    else -> ""
                }
            }
            SchemaFields(types)
        }.getOrNull()

    /** 字段名的候选。不写死某一家——按 schema 里声明过的那个用。 */
    private val QUERY_NAMES = listOf("query", "q", "search_query", "searchQueries", "objective", "input")
    private val COUNT_NAMES = listOf(
        "max_results", "maxResults", "numResults", "num_results", "limit", "count",
    )
    private val INCLUDE_NAMES = listOf("include_domains", "includeDomains", "domains", "include")
    private val EXCLUDE_NAMES = listOf("exclude_domains", "excludeDomains", "exclude")
    private val FRESH_NAMES = listOf("freshness", "time_range", "timeRange", "recency", "recency_days")
    private val FETCH_NAMES = listOf("scrape", "fetch", "extract", "contents", "include_contents")

    /**
     * 从对面报的工具里挑一个"搜索"。
     *
     * 名字是唯一稳的线索：含 `search` 的优先，其次含 `web`，都没有就取第一个
     * （用户填的地址可能只有一件工具，那它就是搜索）。
     */
    fun pick(tools: List<McpToolRow>): McpToolRow? {
        if (tools.isEmpty()) return null
        val named = tools.filter { it.name.contains("search", ignoreCase = true) }
        return named.firstOrNull { it.name.contains("web", ignoreCase = true) }
            ?: named.firstOrNull()
            ?: tools.firstOrNull { it.name.contains("web", ignoreCase = true) }
            ?: tools.first()
    }

    /**
     * 把 [request] 落成对面 schema 认的那几个字段。
     *
     * `fields == null`（没报 schema）时只填 `query`——猜一个字段名发过去，对面会回一句
     * 参数错误，而那句话看上去像"这个工具坏了"。
     */
    fun argumentsFor(fields: SchemaFields?, request: SearchRequest): SearchArguments {
        val values = ArrayList<Pair<String, Any>>()
        val filled = mutableListOf<String>()
        val dropped = mutableListOf<String>()

        val queryKey = if (fields == null) "query" else pickName(fields, QUERY_NAMES)
        if (queryKey != null) {
            values.add(queryKey to request.query)
            filled.add("查询")
        }

        if (fields == null) {
            // 没有 schema：只发查询词，其余一律不猜。
            dropped.addAll(listOf("条数", "站点筛选", "时间范围"))
            if (request.fetch) dropped.add("抓正文")
            return SearchArguments(values, filled, dropped)
        }

        val wanted = request.count.coerceIn(1, SearchRequest.MAX_COUNT)
        val countKey = pickName(fields, COUNT_NAMES)
        if (countKey != null) {
            values.add(countKey to if (fields.types[countKey] == "string") wanted.toString() else wanted)
            filled.add("条数 $wanted")
        } else {
            dropped.add("条数")
        }

        val includeKey = pickName(fields, INCLUDE_NAMES)
        if (request.includeDomains.isNotEmpty()) {
            if (includeKey != null) {
                values.add(includeKey to domainValue(fields, includeKey, request.includeDomains))
                filled.add("只在这些站点")
            } else {
                dropped.add("只在这些站点")
            }
        } else if (includeKey == null) {
            // 没指定站点时不算"丢了参数"，但"这家支不支持按站点筛"仍要让人知道。
            dropped.add("站点筛选")
        }

        if (request.excludeDomains.isNotEmpty()) {
            val excludeKey = pickName(fields, EXCLUDE_NAMES)
            if (excludeKey != null) {
                values.add(excludeKey to domainValue(fields, excludeKey, request.excludeDomains))
                filled.add("排除站点")
            } else {
                dropped.add("排除站点")
            }
        }

        if (request.freshness.isNotBlank()) {
            val freshKey = pickName(fields, FRESH_NAMES)
            if (freshKey != null) {
                values.add(freshKey to request.freshness)
                filled.add("时间范围 ${request.freshness}")
            } else {
                dropped.add("时间范围")
            }
        }

        if (request.fetch) {
            val fetchKey = pickName(fields, FETCH_NAMES)
            if (fetchKey != null && fields.types[fetchKey] == "boolean") {
                values.add(fetchKey to true)
                filled.add("抓正文")
            } else {
                dropped.add("抓正文")
            }
        }
        return SearchArguments(values, filled, dropped)
    }

    /**
     * 结果拼成一段能进上下文的文字。
     *
     * 对面回来的本来就是"给人看的文本"（MCP 的 `content[].text`，多半是 JSON 或 Markdown），
     * 这里**不解析、不重排**：解析错了会丢内容，而丢的是用户看不到的。
     * 只在前面加一行出处——用户要知道这段话是搜来的，不是模型编的。
     */
    fun format(provider: String, query: String, text: String): String = buildString {
        append("〔网络搜索 · ")
        append(provider)
        append(" · ")
        append(query)
        append("〕\n")
        append(text.trim())
    }

    private fun pickName(fields: SchemaFields, names: List<String>): String? =
        names.firstOrNull { fields.has(it) }

    /** 站点列表：对面要数组就给数组，要字符串就逗号分隔——按它声明的类型来。 */
    private fun domainValue(fields: SchemaFields, name: String, domains: List<String>): Any =
        if (fields.types[name] == "string") domains.joinToString(",") else domains
}