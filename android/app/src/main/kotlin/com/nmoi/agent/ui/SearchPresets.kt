package com.nmoi.agent.ui

/**
 * 搜索服务商的预置（D520）：贴一把 key，就多一台能用的 MCP 服务器。
 *
 * # 为什么是"预置 + 走 MCP"，不是"写一个搜索工具"
 *
 * MCP 那三层（HTTP/SSE 传输、请求头、工具注册进对话）在 D505–D509 就做完了。
 * 网络搜索缺的从来不是"一个能发 HTTP 的搜索函数"，而是**谁来搜**：搜索是别人的服务，
 * 有 key、有限额、有自己的结果形状。八家各写一套 HTTP 客户端，等于把八份限流与错误处理
 * 搬进 core，还要跟着人家改接口。
 *
 * 所以这一层只做一件事：把"这一家的地址 + 用哪个请求头 + 拼成什么值"记下来，
 * 剩下全交给已有的 MCP 管道——模型看到的是 `mcp__tavily__tavily_search` 这样的工具，
 * 与本地 MCP 服务器没有任何区别。
 *
 * # key 不进 URL
 *
 * 用户 2026-12-06 明确要求：**key 只走请求头**。这既是安全（URL 会进日志、进浏览器历史、
 * 进代理的访问记录），也是现实（有些平台声称只支持 OAuth，但请求头一直能用）。
 * 所以 [problem] 会把"地址里带着 key"当成一个要改的问题点出来，而不是默默接受。
 *
 * 落盘那边本来就只存密文：`McpRepository.upsert` 把请求头交给 `Vault`（D505），
 * `mcp.json` 里一个值都不留。
 */
internal class SearchPreset(
    /** 服务器 id，也是工具名中间那段（`mcp__<id>__<tool>`）。短、稳、不含 `__`。 */
    val id: String,
    val name: String,
    /** 托管地址。空串 = 官方没有托管搜索 MCP，要用户自己填。 */
    val url: String,
    /** 认证用的请求头名。 */
    val headerName: String,
    /** 值的前缀（`"Bearer "` 或空）。 */
    val headerPrefix: String,
    /** 一句实话：要什么、注意什么。 */
    val note: String,
)

internal object SearchPresets {

    /**
     * 八家（用户 2026-12-06 指定）。地址取自各家官方文档，抓取日期 2026-12-06；
     * 这些地址会变，所以界面上**可编辑**——预置只是省得手打。
     *
     * 其中 DeepSeek 与 Grok 两家，官方**没有**托管的搜索 MCP（见各自的 note），
     * 地址留空，等用户填自己那台。留空不是"没做"，是"不编一个地址给你"。
     */
    val all: List<SearchPreset> = listOf(
        SearchPreset(
            id = "tavily",
            name = "Tavily",
            url = "https://mcp.tavily.com/mcp/",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "搜索 + 抓取；key 在 tavily.com 的 API Keys 页。",
        ),
        SearchPreset(
            id = "exa",
            name = "Exa",
            url = "https://mcp.exa.ai/mcp",
            headerName = "x-api-key",
            headerPrefix = "",
            note = "语义搜索 + 抓页面；key 在 dashboard.exa.ai。不给 key 也能用，只是限额低。",
        ),
        SearchPreset(
            id = "linkup",
            name = "Linkup",
            url = "https://mcp.linkup.so/mcp",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "搜索 + 抓取；key 在 app.linkup.so。",
        ),
        SearchPreset(
            id = "firecrawl",
            name = "Firecrawl",
            url = "https://mcp.firecrawl.dev/v2/mcp",
            headerName = "x-firecrawl-api-key",
            headerPrefix = "",
            note = "搜索 + 抓取 + 爬站；默认按实测可用的 x-firecrawl-api-key，" +
                "官方文档也认 Authorization: Bearer。",
        ),
        SearchPreset(
            id = "tinyfish",
            name = "TinyFish",
            url = "https://agent.tinyfish.ai/mcp",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "搜索 + 浏览器自动化；key 在 agent.tinyfish.ai/api-keys。",
        ),
        SearchPreset(
            id = "parallel",
            name = "Parallel",
            url = "https://mcp.parallel.ai/mcp",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "搜索 / 抓取 / 深研究；key 在 platform.parallel.ai。",
        ),
        SearchPreset(
            id = "deepseek",
            name = "DeepSeek",
            url = "",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "官方没有托管的搜索 MCP（它自己的 Search & Fetch 是 REST：/v1/tools/search）。" +
                "地址填你实测那台的。",
        ),
        SearchPreset(
            id = "grok",
            name = "Grok / xAI",
            url = "",
            headerName = "Authorization",
            headerPrefix = "Bearer ",
            note = "xAI 的 web_search 在 Responses API 里，没有托管搜索 MCP。地址填你自己那台的。",
        ),
    )

    fun find(presetId: String): SearchPreset? = all.firstOrNull { it.id == presetId }

    /**
     * 这台服务器的 id 属于哪一家。`tavily-2`（同一家加第二台时自动编号）也认得出。
     */
    fun baseId(serverId: String): String? {
        find(serverId)?.let { return it.id }
        val head = serverId.substringBeforeLast('-', missingDelimiterValue = "")
        return find(head)?.id
    }

    /** 这一台是不是搜索服务商（界面用它决定要不要在"网络搜索"那里显示名字）。 */
    fun isSearch(serverId: String): Boolean = baseId(serverId) != null

    /**
     * 拼请求头的值。用户贴进来的 key 常常已经带了 `Bearer `（从文档里复制的那一行），
     * 直接拼会变成 `Bearer Bearer xxx`——那种失败是对面回 401，看起来像 key 错了。
     */
    fun headerValue(preset: SearchPreset, key: String): String {
        var clean = key.trim()
        // 只剥一次，且只在有前缀的那几家去剥：`x-api-key` 的值里理论上也可能出现这串。
        if (preset.headerPrefix.isNotEmpty()) {
            for (prefix in listOf("Bearer ", "bearer ", "BEARER ")) {
                if (clean.startsWith(prefix)) {
                    clean = clean.removePrefix(prefix).trim()
                    break
                }
            }
        }
        return preset.headerPrefix + clean
    }

    /**
     * key 有什么毛病。`null` = 能用。
     *
     * 允许贴进来的整行带 `Bearer `（文档里就是这么写的），先剥掉再判空白——
     * 否则"从文档复制一整行"这件最自然的事会被自己的检查拦住。
     */
    fun problem(key: String): String? {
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
     * 这里有一条是用户明确要求的：**别把 key 放进 URL**。地址里出现 `key=` / `apiKey=` /
     * `token=` 这类参数时，不是拦下来，而是说清"挪到下面的 key 框里，会走请求头"——
     * 因为那确实能用，只是不该这么用（URL 会进日志与代理记录）。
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

    /** 同一家加第二台时挪一个 id：`tavily` 已占 → `tavily-2`。 */
    fun uniqueId(taken: Collection<String>, base: String): String {
        if (base !in taken) return base
        var index = 2
        while (true) {
            val candidate = "$base-$index"
            if (candidate !in taken) return candidate
            index += 1
        }
    }
}