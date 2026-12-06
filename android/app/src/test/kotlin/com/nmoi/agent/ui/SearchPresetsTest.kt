package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索服务商预置（D520）。
 *
 * 钉的是三条容易错、且错了不会崩的：
 * 1. **请求头的值怎么拼**——贴进去的 key 常常自带 `Bearer `，拼重了对面回 401，
 *    看起来像"key 不对"；
 * 2. **key 不许进 URL**——地址里带着 `key=` 要被点出来（用户 2026-12-06 明确要求）；
 * 3. **同一家加第二台时的 id**——`tavily` 已占就要挪成 `tavily-2`，
 *    否则第二台会覆盖第一台，而界面上看着是"加了一台"。
 */
class SearchPresetsTest {

    private val tavily = SearchPresets.find("tavily")!!
    private val exa = SearchPresets.find("exa")!!

    @Test
    fun 八家都在且标识不重复() {
        assertEquals(
            listOf("tavily", "exa", "linkup", "firecrawl", "tinyfish", "parallel", "deepseek", "grok"),
            SearchPresets.all.map { it.id },
        )
        assertEquals(SearchPresets.all.size, SearchPresets.all.map { it.id }.toSet().size)
    }

    @Test
    fun 六家有官方托管地址两家留空() {
        val missing = SearchPresets.all.filter { it.url.isBlank() }.map { it.id }
        // DeepSeek 与 Grok：官方没有托管的搜索 MCP（一个是 REST，一个是 Responses API 内置），
        // 地址要用户自己填——留空是"不编一个地址给你"，不是没做。
        assertEquals(listOf("deepseek", "grok"), missing)
        SearchPresets.all.filter { it.url.isNotBlank() }.forEach {
            assertTrue("${it.id} 的地址不是 https", it.url.startsWith("https://"))
        }
    }

    @Test
    fun 地址里没有key() {
        SearchPresets.all.forEach {
            assertFalse("${it.id} 的预置地址里带着 key", it.url.contains("key=", ignoreCase = true))
            assertFalse("${it.id} 的预置地址里带着 token", it.url.contains("token=", ignoreCase = true))
        }
    }

    @Test
    fun 贴进来的key自带Bearer就不重复拼() {
        assertEquals("Bearer sk-abc", SearchPresets.headerValue(tavily, "Bearer sk-abc"))
        assertEquals("Bearer sk-abc", SearchPresets.headerValue(tavily, "  bearer sk-abc  "))
        assertEquals("Bearer sk-abc", SearchPresets.headerValue(tavily, "sk-abc"))
    }

    @Test
    fun 用x_api_key那家不剥前缀() {
        // Exa 的值本身就是 key，`Bearer ` 若真的是 key 的一部分就不能动它；
        // 这条钉住"剥不剥由 headerPrefix 决定"，而不是一视同仁地剥。
        assertEquals("Bearer sk-abc", SearchPresets.headerValue(exa, "Bearer sk-abc"))
        assertEquals("abc", SearchPresets.headerValue(exa, "abc"))
    }

    @Test
    fun key的毛病() {
        assertNotNull(SearchPresets.problem(""))
        assertNotNull(SearchPresets.problem("   "))
        assertNotNull(SearchPresets.problem("sk abc"))
        assertNotNull(SearchPresets.problem("https://mcp.exa.ai/mcp"))
        assertNotNull(SearchPresets.problem("x".repeat(600)))
        assertNull(SearchPresets.problem("sk-proj-1234567890"))
        assertNull(SearchPresets.problem("Bearer sk-proj-1234567890"))
    }

    @Test
    fun 地址的毛病() {
        assertNotNull(SearchPresets.urlProblem(""))
        assertNotNull(SearchPresets.urlProblem("http://mcp.tavily.com/mcp"))
        assertNotNull(SearchPresets.urlProblem("https://localhost"))
        assertNull(SearchPresets.urlProblem("https://mcp.tavily.com/mcp/"))
        // `?tools=…` 这类参数是正常的（Exa 用它挑工具），不该被当成问题。
        assertNull(SearchPresets.urlProblem("https://mcp.exa.ai/mcp?tools=web_search_exa"))
    }

    @Test
    fun key放进地址会被点出来() {
        listOf(
            "https://mcp.exa.ai/mcp?exaApiKey=sk-1",
            "https://mcp.tavily.com/mcp?tavilyApiKey=sk-1",
            "https://x.example/mcp?api_key=sk-1",
            "https://x.example/mcp?token=sk-1",
        ).forEach { url ->
            val problem = SearchPresets.urlProblem(url)
            assertTrue("这一条没被拦下：$url", problem != null && problem.contains("请求头"))
        }
    }

    @Test
    fun 同一家加第二台挪标识() {
        assertEquals("tavily", SearchPresets.uniqueId(emptyList(), "tavily"))
        assertEquals("tavily-2", SearchPresets.uniqueId(listOf("tavily"), "tavily"))
        assertEquals("tavily-3", SearchPresets.uniqueId(listOf("tavily", "tavily-2"), "tavily"))
        // 别的家占着同名不算：`exa` 已占，加 tavily 还是 tavily。
        assertEquals("tavily", SearchPresets.uniqueId(listOf("exa"), "tavily"))
    }

    @Test
    fun 认得出哪台是搜索服务商() {
        assertEquals("tavily", SearchPresets.baseId("tavily"))
        assertEquals("tavily", SearchPresets.baseId("tavily-2"))
        assertNull(SearchPresets.baseId("local-fs"))
        assertTrue(SearchPresets.isSearch("exa-3"))
        assertFalse(SearchPresets.isSearch("local-fs"))
    }
}