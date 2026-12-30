package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多端点的端点解析（D644）。
 *
 * 这一层错起来是"请求发到了错的端点"——不报错，只是回一段读不懂的话，或者花错人的钱。
 * 所以优先级逐条钉在这里：Gemini → Anthropic(claude) → OPENAI(Response) → OPENAI兼容，
 * 独有直接用，都没有 = 无端点。
 */
class EndpointResolverTest {

    private fun endpoint(kind: String, base: String = "https://$kind.example/v1") =
        ProviderEndpoint(kind = kind, baseUrl = base)

    private fun multi(vararg kinds: String): ProviderEntry = ProviderEntry(
        id = "p1",
        kind = ProviderKinds.WIRE_OPENAI,
        multiEndpoint = true,
        endpoints = kinds.map { endpoint(it) },
    )

    @Test
    fun `单端点跟随供应商设置`() {
        val provider = ProviderEntry(
            id = "p1",
            kind = ProviderKinds.WIRE_ANTHROPIC,
            baseUrl = "https://api.anthropic.com/v1",
            apiPath = "/messages",
        )
        val pick = EndpointResolver.resolve(provider, "claude-opus-5")
        assertEquals(ProviderKinds.WIRE_ANTHROPIC, pick.endpoint?.kind)
        assertEquals("https://api.anthropic.com/v1", pick.endpoint?.baseUrl)
        assertEquals("/messages", pick.endpoint?.apiPath)
        assertEquals(EndpointResolver.WHY_FOLLOW, pick.why)
    }

    @Test
    fun `只配了一个端点时不管名字都用它`() {
        val provider = multi(ProviderKinds.WIRE_ANTHROPIC)
        val pick = EndpointResolver.resolve(provider, "gpt-5.2")
        assertEquals(ProviderKinds.WIRE_ANTHROPIC, pick.endpoint?.kind)
        assertEquals(EndpointResolver.WHY_UNIQUE, pick.why)
    }

    @Test
    fun `gemini 端点优先于其它`() {
        val provider = multi(
            ProviderKinds.WIRE_OPENAI,
            ProviderKinds.WIRE_GEMINI,
            ProviderKinds.WIRE_RESPONSES,
        )
        val pick = EndpointResolver.resolve(provider, "gemini-3-pro")
        assertEquals(ProviderKinds.WIRE_GEMINI, pick.endpoint?.kind)
        assertEquals(EndpointResolver.WHY_PRIORITY, pick.why)
    }

    @Test
    fun `claude 走 anthropic，大小写不敏感`() {
        val provider = multi(
            ProviderKinds.WIRE_OPENAI,
            ProviderKinds.WIRE_ANTHROPIC,
            ProviderKinds.WIRE_RESPONSES,
        )
        assertEquals(
            ProviderKinds.WIRE_ANTHROPIC,
            EndpointResolver.resolve(provider, "Claude-Sonnet-4-5").endpoint?.kind,
        )
        // 不含 claude 的模型：落到 Responses（在兼容之前）
        assertEquals(
            ProviderKinds.WIRE_RESPONSES,
            EndpointResolver.resolve(provider, "gpt-5.2").endpoint?.kind,
        )
    }

    @Test
    fun `没有 responses 时落到兼容`() {
        val provider = multi(ProviderKinds.WIRE_OPENAI, ProviderKinds.WIRE_ANTHROPIC)
        assertEquals(
            ProviderKinds.WIRE_OPENAI,
            EndpointResolver.resolve(provider, "deepseek-v4.1-flash").endpoint?.kind,
        )
    }

    @Test
    fun `vertex 与 gemini 同在时 gemini 优先，只有 vertex 时用 vertex`() {
        val both = multi(ProviderKinds.WIRE_VERTEX, ProviderKinds.WIRE_GEMINI)
        assertEquals(
            ProviderKinds.WIRE_GEMINI,
            EndpointResolver.resolve(both, "gemini-2.5-pro").endpoint?.kind,
        )
        val onlyVertex = multi(ProviderKinds.WIRE_VERTEX)
        val pick = EndpointResolver.resolve(onlyVertex, "gemini-2.5-pro")
        assertEquals(ProviderKinds.WIRE_VERTEX, pick.endpoint?.kind)
        assertEquals(EndpointResolver.WHY_UNIQUE, pick.why)
    }

    @Test
    fun `没有端点接这个模型时返回无端点`() {
        val provider = multi(ProviderKinds.WIRE_GEMINI, ProviderKinds.WIRE_ANTHROPIC)
        val pick = EndpointResolver.resolve(provider, "gpt-5.2")
        assertNull(pick.endpoint)
        assertEquals(EndpointResolver.WHY_NONE, pick.why)
    }

    @Test
    fun `多端点但一个都没选时是无端点`() {
        val provider = ProviderEntry(id = "p1", multiEndpoint = true, endpoints = emptyList())
        assertNull(EndpointResolver.resolve(provider, "gemini-3-pro").endpoint)
    }

    @Test
    fun `作用域字符串按三层拼`() {
        assertEquals("provider:p1", KeyScopes.provider("p1"))
        assertEquals("ep:p1:gemini", KeyScopes.endpoint("p1", "gemini"))
        assertEquals("model:p1/claude-opus-5", KeyScopes.model("p1", "claude-opus-5"))
    }

    @Test
    fun `作用域文件名一一对应且总是合法`() {
        val a = scopeFileName("mkey", KeyScopes.model("p1", "claude-opus-5"))
        val b = scopeFileName("mkey", KeyScopes.model("p1", "claude-opus-4"))
        assertTrue(a!!.startsWith("mkey-"))
        assertTrue(a.endsWith(".bin"))
        assertTrue(a != b)
        // 带斜杠 / 方括号的模型 id 也能落成合法文件名（十六进制里只有 0-9a-f）
        val odd = scopeFileName("mkey", KeyScopes.model("p1", "[分组A]Claude/x"))
        assertTrue(odd!!.matches(Regex("mkey-[0-9a-f]+\\.bin")))
        // 同一个作用域算两次是同一个名字
        assertEquals(a, scopeFileName("mkey", KeyScopes.model("p1", "claude-opus-5")))
        // 不同前缀不会撞
        assertTrue(a != scopeFileName("mpool", KeyScopes.model("p1", "claude-opus-5")))
        assertNull(scopeFileName("mkey", ""))
    }
}
