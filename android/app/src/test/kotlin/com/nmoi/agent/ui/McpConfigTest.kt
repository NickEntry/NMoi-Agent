package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 配置的纯逻辑（D505）：几段文本 ↔ 几个字段、标识的规矩、状态那一句。
 *
 * 打的是不碰 Android 的那一半：`McpRepository` 里读盘/写盘的部分要 `Context`，
 * 那是真机与 CI 的编译产物去管的，这里只钉"解析出来的东西对不对"。
 */
class McpConfigTest {

    @Test
    fun 请求头一行一条且值里的冒号不被吃掉() {
        val headers = parseHeaderLines(
            """
            Authorization: Bearer a:b
            X-Trace: 1

            # 注释不算
            没有冒号的那种跳过
            """.trimIndent(),
        )
        assertEquals("Bearer a:b", headers["Authorization"])
        assertEquals("1", headers["X-Trace"])
        assertEquals(2, headers.size)
    }

    @Test
    fun 请求头写出去再读回来是同一份() {
        val original = linkedMapOf("Authorization" to "Bearer x", "X-A" to "1")
        assertEquals(original, parseHeaderLines(formatHeaderLines(original)))
    }

    @Test
    fun 环境变量值里可以有等号() {
        val env = parseEnvLines("TOKEN=a=b=c\nEMPTY=\n")
        assertEquals("a=b=c", env["TOKEN"])
        assertEquals("", env["EMPTY"])
    }

    @Test
    fun 参数一行一个且不裁剪前导空格() {
        val args = parseArgLines("-y\n  --flag\n\n/workspace\n")
        assertEquals(listOf("-y", "  --flag", "/workspace"), args)
    }

    @Test
    fun 标识不许空不许双下划线不许大写和空格() {
        assertTrue(mcpIdProblem("")!!.contains("不能为空"))
        assertTrue(mcpIdProblem("file__system")!!.contains("下划线"))
        assertTrue(mcpIdProblem("File System")!!.contains("a-z"))
        assertNull(mcpIdProblem("fs-1"))
        assertNull(mcpIdProblem("fs_1"))
    }

    @Test
    fun 工作目录两档的坐标系不一样() {
        // 系统 shell：宿主机绝对路径
        assertNull(mcpCwdProblem(McpShellKind.System, "/data/user/0/com.nmoi.agent/files"))
        assertTrue(mcpCwdProblem(McpShellKind.System, "mcp")!!.contains("绝对路径"))
        // 容器：相对 /workspace
        assertNull(mcpCwdProblem(McpShellKind.Container, "mcp/fs"))
        assertTrue(mcpCwdProblem(McpShellKind.Container, "/workspace/mcp")!!.contains("相对"))
        // 留空两档都行
        assertNull(mcpCwdProblem(McpShellKind.System, "  "))
        assertNull(mcpCwdProblem(McpShellKind.Container, ""))
    }

    @Test
    fun 工具名按服务器标识前缀拼起来() {
        val server = McpServerConfig(id = "fs", name = "文件", transport = McpTransportKind.Stdio)
        assertEquals("mcp__fs__read_file", server.toolName("read_file"))
        assertEquals("read_file", mcpToolShortName("fs", "mcp__fs__read_file"))
        // 前缀不是自己的就别动它：显示原样，不猜。
        assertEquals("mcp__other__read", mcpToolShortName("fs", "mcp__other__read"))
    }

    @Test
    fun 状态那一句只说有依据的话() {
        val base = McpServerConfig(id = "fs", name = "文件", transport = McpTransportKind.Http)
        assertEquals("还没连过", McpRepository.statusLine(base))
        assertEquals(
            "已停用",
            McpRepository.statusLine(base.copy(enabled = false)),
        )
        assertEquals(
            "已连 · 2 个工具",
            McpRepository.statusLine(
                base.copy(
                    lastOk = true,
                    tools = listOf(McpToolRow("read", ""), McpToolRow("write", "")),
                ),
            ),
        )
        assertEquals(
            "没连上：连不上：Connection refused",
            McpRepository.statusLine(base.copy(lastOk = false, lastError = "连不上：Connection refused")),
        )
        // 试过但没记下原因：也别写成"还没连过"，那是两件事。
        assertTrue(
            McpRepository.statusLine(base.copy(lastOk = false))
                .startsWith("没连上"),
        )
    }

    @Test
    fun 传输与shell的wire值认得出也认得回() {
        assertEquals(McpTransportKind.Sse, McpTransportKind.of("SSE"))
        assertEquals(McpTransportKind.Http, McpTransportKind.of("不认识的那种"))
        assertEquals("http", McpTransportKind.Http.wire)
        assertEquals(McpShellKind.Container, McpShellKind.of("container"))
        assertEquals(McpShellKind.System, McpShellKind.of(""))
        assertEquals("container", McpShellKind.Container.wire)
    }
}