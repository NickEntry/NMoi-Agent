package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置搜索通道的纯逻辑（D521）：八家预置、请求头怎么拼、参数按对面 schema 怎么填。
 *
 * 三样容易错、错了不会崩的：
 * 1. 请求头值拼重了（`Bearer Bearer xxx`）→ 对面 401，看起来像 key 错；
 * 2. 参数名写死（`max_results` 发给要 `numResults` 的那家）→ 对面回"未知参数"，
 *    看起来像工具坏了；
 * 3. key 进了 URL → 能用，但会进日志与代理记录（用户明确要求别这么干）。
 *
 * 所以这一份全是不碰 `org.json` 的判据（`fieldsOf` 那一层碰，它靠编译与真机）。
 */
class SearchChannelTest {

    private val tavily = SearchProviders.find("tavily")!!
    private val exa = SearchProviders.find("exa")!!

    // ---- 预置 ----

    @Test
    fun 八家都在且标识不重复() {
        assertEquals(
            listOf("tavily", "exa", "linkup", "firecrawl", "tinyfish", "parallel", "deepseek", "grok"),
            SearchProviders.all.map { it.id },
        )
        assertEquals(SearchProviders.all.size, SearchProviders.all.map { it.id }.toSet().size)
    }

    @Test
    fun 六家有地址两家留空() {
        val missing = SearchProviders.all.filter { it.url.isBlank() }.map { it.id }
        // DeepSeek 与 Grok 官方没有托管搜索服务：地址要用户自己填，不编一个给他。
        assertEquals(listOf("deepseek", "grok"), missing)
        SearchProviders.all.filter { it.url.isNotBlank() }.forEach {
            assertTrue("${it.id} 的地址不是 https", it.url.startsWith("https://"))
        }
    }

    @Test
    fun 预置地址里没有key() {
        SearchProviders.all.forEach {
            assertFalse("${it.id} 的地址带着 key", it.url.contains("key=", ignoreCase = true))
            assertFalse("${it.id} 的地址带着 token", it.url.contains("token=", ignoreCase = true))
        }
    }

    // ---- 请求头 ----

    @Test
    fun 贴进来的key自带Bearer就不重复拼() {
        assertEquals("Bearer sk-abc", SearchProviders.headerValue(tavily, "Bearer sk-abc"))
        assertEquals("Bearer sk-abc", SearchProviders.headerValue(tavily, "  bearer sk-abc  "))
        assertEquals("Bearer sk-abc", SearchProviders.headerValue(tavily, "sk-abc"))
    }

    @Test
    fun 用x_api_key那家不剥前缀() {
        // Exa 的值本身就是 key：`Bearer ` 若真是 key 的一部分就不能动。
        // 剥不剥由 headerPrefix 决定，不是一视同仁。
        assertEquals("Bearer sk-abc", SearchProviders.headerValue(exa, "Bearer sk-abc"))
        assertEquals("abc", SearchProviders.headerValue(exa, "abc"))
    }

    @Test
    fun key的毛病() {
        assertNotNull(SearchProviders.keyProblem(""))
        assertNotNull(SearchProviders.keyProblem("sk abc"))
        assertNotNull(SearchProviders.keyProblem("https://mcp.exa.ai/mcp"))
        assertNotNull(SearchProviders.keyProblem("x".repeat(600)))
        assertNull(SearchProviders.keyProblem("sk-proj-1234567890"))
        assertNull(SearchProviders.keyProblem("Bearer sk-proj-1234567890"))
    }

    @Test
    fun 地址的毛病与key不许进URL() {
        assertNotNull(SearchProviders.urlProblem(""))
        assertNotNull(SearchProviders.urlProblem("http://mcp.tavily.com/mcp"))
        assertNotNull(SearchProviders.urlProblem("https://localhost"))
        assertNull(SearchProviders.urlProblem("https://mcp.tavily.com/mcp/"))
        assertNull(SearchProviders.urlProblem("https://mcp.exa.ai/mcp?tools=web_search_exa"))
        listOf(
            "https://mcp.exa.ai/mcp?exaApiKey=sk-1",
            "https://mcp.tavily.com/mcp?tavilyApiKey=sk-1",
            "https://x.example/mcp?api_key=sk-1",
            "https://x.example/mcp?token=sk-1",
        ).forEach { url ->
            val problem = SearchProviders.urlProblem(url)
            assertTrue("这一条没被拦下：$url", problem != null && problem.contains("请求头"))
        }
    }

    // ---- 挑工具 ----

    @Test
    fun 挑名字里带search的那个() {
        val tools = listOf(
            McpToolRow("tavily_extract", "抓页面"),
            McpToolRow("tavily_search", "搜索"),
        )
        assertEquals("tavily_search", SearchTool.pick(tools)?.name)
    }

    @Test
    fun 名字里没有search时退而求其次() {
        assertEquals(
            "web_fetch",
            SearchTool.pick(listOf(McpToolRow("scrape_url", ""), McpToolRow("web_fetch", "")))?.name,
        )
        assertEquals("only_one", SearchTool.pick(listOf(McpToolRow("only_one", "")))?.name)
        assertNull(SearchTool.pick(emptyList()))
    }

    // ---- 参数按 schema 填 ----

    @Test
    fun 没有schema时只发查询词() {
        val args = SearchTool.argumentsFor(null, SearchRequest("今天下雨吗", count = 8))
        assertEquals(listOf<Pair<String, Any>>("query" to "今天下雨吗"), args.values)
        assertTrue(args.dropped.contains("条数"))
    }

    @Test
    fun 对面要max_results就填max_results() {
        val fields = SchemaFields(
            mapOf("query" to "string", "max_results" to "integer", "search_depth" to "string"),
        )
        val args = SearchTool.argumentsFor(fields, SearchRequest("x", count = 7))
        assertEquals(listOf<Pair<String, Any>>("query" to "x", "max_results" to 7), args.values)
        assertEquals(listOf("查询", "条数 7"), args.filled)
    }

    @Test
    fun 对面要numResults就填numResults() {
        val fields = SchemaFields(mapOf("query" to "string", "numResults" to "integer"))
        val args = SearchTool.argumentsFor(fields, SearchRequest("x", count = 3))
        assertEquals(listOf<Pair<String, Any>>("query" to "x", "numResults" to 3), args.values)
    }

    @Test
    fun 对面只要字符串的条数就给字符串() {
        val fields = SchemaFields(mapOf("q" to "string", "limit" to "string"))
        val args = SearchTool.argumentsFor(fields, SearchRequest("x", count = 4))
        assertEquals(listOf<Pair<String, Any>>("q" to "x", "limit" to "4"), args.values)
    }

    @Test
    fun 条数夹在一到二十之间() {
        val fields = SchemaFields(mapOf("query" to "string", "max_results" to "integer"))
        assertEquals(
            listOf<Pair<String, Any>>("query" to "x", "max_results" to 1),
            SearchTool.argumentsFor(fields, SearchRequest("x", count = 0)).values,
        )
        assertEquals(
            listOf<Pair<String, Any>>("query" to "x", "max_results" to 20),
            SearchTool.argumentsFor(fields, SearchRequest("x", count = 99)).values,
        )
    }

    @Test
    fun 对面不声明条数就丢掉并说出来() {
        val fields = SchemaFields(mapOf("query" to "string"))
        val args = SearchTool.argumentsFor(fields, SearchRequest("x", count = 9))
        assertEquals(listOf<Pair<String, Any>>("query" to "x"), args.values)
        assertTrue(args.dropped.contains("条数"))
    }

    @Test
    fun 站点筛选按对面的类型给数组或逗号分隔() {
        val asArray = SchemaFields(
            mapOf("query" to "string", "include_domains" to "array"),
        )
        assertEquals(
            listOf("a.com", "b.com"),
            SearchTool.argumentsFor(
                asArray,
                SearchRequest("x", includeDomains = listOf("a.com", "b.com")),
            ).values.first { it.first == "include_domains" }.second,
        )
        val asString = SchemaFields(
            mapOf("query" to "string", "include_domains" to "string"),
        )
        assertEquals(
            "a.com,b.com",
            SearchTool.argumentsFor(
                asString,
                SearchRequest("x", includeDomains = listOf("a.com", "b.com")),
            ).values.first { it.first == "include_domains" }.second,
        )
    }

    @Test
    fun 抓正文只在对面是布尔字段时才发() {
        val booleanField = SchemaFields(mapOf("query" to "string", "scrape" to "boolean"))
        assertEquals(
            true,
            SearchTool.argumentsFor(booleanField, SearchRequest("x", fetch = true))
                .values.first { it.first == "scrape" }.second,
        )
        val objectField = SchemaFields(mapOf("query" to "string", "contents" to "object"))
        val args = SearchTool.argumentsFor(objectField, SearchRequest("x", fetch = true))
        assertTrue(args.dropped.contains("抓正文"))
        assertFalse(args.values.any { it.first == "contents" })
    }

    @Test
    fun 时间范围没声明就丢掉() {
        val fields = SchemaFields(mapOf("query" to "string", "freshness" to "string"))
        assertEquals(
            "week",
            SearchTool.argumentsFor(fields, SearchRequest("x", freshness = "week"))
                .values.first { it.first == "freshness" }.second,
        )
        val none = SchemaFields(mapOf("query" to "string"))
        assertTrue(
            SearchTool.argumentsFor(none, SearchRequest("x", freshness = "day"))
                .dropped.contains("时间范围"),
        )
    }

    // ---- 结果 ----

    @Test
    fun 结果前面写出处() {
        val text = SearchTool.format("Tavily", "今天有什么新闻", " 1. 某条新闻\n 2. 另一条 ")
        assertTrue(text.startsWith("〔网络搜索 · Tavily · 今天有什么新闻〕"))
        assertTrue(text.contains("1. 某条新闻"))
        assertFalse(text.endsWith(" "))
    }
}