package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分享出去的那一份结构（D517）。
 *
 * 钉的是"开关一开一关，带上的东西怎么变"——两个出口（Markdown / 图片）都从这一份渲染，
 * 所以这里错了，两边一起错。**不测画**：画要靠 `Canvas`，那是真机与编译期的事。
 */
class ShareDocTest {

    private var clock = 0L

    private fun message(
        content: String,
        role: String = "user",
        reasoning: String? = null,
        tools: List<ToolCallArg> = emptyList(),
        tokens: Long = 12,
        incomplete: Boolean = false,
    ) = ChatMessage(
        id = "m1",
        seq = 7,
        role = role,
        source = "turn",
        content = content,
        tokens = tokens,
        createdAt = ++clock,
        incomplete = incomplete,
        locked = false,
        toolCalls = tools.size,
        reasoning = reasoning,
        toolArgs = tools,
    )

    private fun tool(name: String = "run", output: String = "ok") = ToolCallArg(
        callId = "c1",
        part = "tool_call",
        name = name,
        arguments = "{\"cmd\":\"ls\"}",
        output = output,
        status = "done",
    )

    private fun sections(
        picked: List<ChatMessage>,
        thinking: Boolean = false,
        details: Boolean = false,
    ) = ShareDoc.sections(
        picked = picked,
        includeThinkingTools = thinking,
        includeDetails = details,
        stampOf = { millis -> "T$millis" },
        userName = "我",
        assistantName = "助手",
    )

    @Test
    fun 抬头写的是名字加时间() {
        val rows = sections(
            listOf(message("你好"), message("在", role = "assistant")),
        )
        assertEquals("我 · T1", rows[0].title)
        assertEquals("助手 · T2", rows[1].title)
    }

    @Test
    fun 空正文写成一句空消息() {
        assertEquals(ShareDoc.EMPTY, sections(listOf(message("   ")))[0].body)
    }

    @Test
    fun 关掉思考调用就不带思考与工具() {
        val row = sections(listOf(message("x", reasoning = "想了想", tools = listOf(tool()))))[0]
        assertTrue(row.extras.isEmpty())
    }

    @Test
    fun 打开思考调用就按思考工具调用工具结果的顺序带() {
        val row = sections(
            listOf(message("x", reasoning = "想了想", tools = listOf(tool()))),
            thinking = true,
        )[0]
        assertEquals(listOf("思考", "工具调用", "工具结果"), row.extras.map { it.label })
        assertEquals("想了想", row.extras[0].body)
        assertTrue(row.extras[1].body.startsWith("run "))
    }

    @Test
    fun 没有输出的工具只带一段() {
        val row = sections(
            listOf(message("x", tools = listOf(tool(output = "")))),
            thinking = true,
        )[0]
        assertEquals(listOf("工具调用"), row.extras.map { it.label })
    }

    @Test
    fun 详细信息那几个字段都在() {
        val row = sections(listOf(message("x", tokens = 42, incomplete = true)), details = true)[0]
        val details = row.details.orEmpty()
        listOf("id=m1", "seq=7", "source=turn", "tokens=42", "未完成").forEach {
            assertTrue("少了 $it：$details", details.contains(it))
        }
    }

    @Test
    fun 关掉详细信息就不带那几行() {
        assertNull(sections(listOf(message("x", incomplete = true)))[0].details)
    }

    @Test
    fun markdown与结构说的是同一件事() {
        val rows = sections(
            listOf(message("第一句", reasoning = "想了\n两行", tools = listOf(tool()))),
            thinking = true,
            details = true,
        )
        val text = ShareDoc.markdown(rows)
        assertTrue(text.startsWith("### 我 · T1\n\n第一句\n"))
        assertTrue(text.contains("<details><summary>思考与工具调用（3 段）</summary>"))
        // 多行的那一段在 Markdown 里缩进两格续行，否则第二行会掉出列表项
        assertTrue(text.contains("想了\n  两行"))
        assertTrue(text.contains("> id=m1 · seq=7 · source=turn · tokens=12"))
        assertTrue(text.trimEnd().endsWith("---"))
    }

    @Test
    fun 关掉两个开关之后markdown里只剩正文() {
        val text = ShareDoc.markdown(sections(listOf(message("只说这一句"))))
        assertEquals("### 我 · T1\n\n只说这一句\n\n---\n\n", text)
    }

    @Test
    fun 多条消息按传入的顺序排() {
        val rows = sections(listOf(message("一"), message("二"), message("三")))
        assertEquals(listOf("一", "二", "三"), rows.map { it.body })
    }
}