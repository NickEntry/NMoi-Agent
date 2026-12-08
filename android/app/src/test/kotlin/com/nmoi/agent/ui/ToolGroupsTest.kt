package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolGroupsTest {
    private val all = listOf(
        "read_file", "write_file", "edit_file", "list_dir", "find_files", "search",
        "System-Shell", "View-Media", "WorkSpace-EnvirShell", "edit_unit",
        "Session-Files", "Voice-Caps", "Speak", "Media-Frames", "Media-Inspect",
    )

    @Test
    fun 十五个工具分成读写在语音命令四组() {
        val groups = toolGroups(all)
        assertEquals(listOf("读", "写", "语音", "命令"), groups.map { it.title })
        // 「读」里多了 `Media-Frames`（D529）与 `Media-Inspect`（D531）：
        // 两个都是读附件目录里的视频，与 `View-Media` 同一档
        assertEquals(listOf(7, 3, 2, 3), groups.map { it.names.size })
        assertEquals(15, groups.sumOf { it.names.size })
    }

    @Test
    fun 抽帧与看帧都在读那一组且各有自己的显示名() {
        val read = toolGroups(all).first()
        assertEquals("读", read.title)
        assertTrue("Media-Frames" in read.names)
        assertTrue("Media-Inspect" in read.names)
        assertEquals("视频抽帧", toolDisplayName("Media-Frames"))
        assertEquals("查看帧范围", toolDisplayName("Media-Inspect"))
    }

    @Test
    fun 读在最前命令在最后() {
        val names = toolGroups(all).flatMap { it.names }
        assertEquals("read_file", names.first())
        assertEquals("System-Shell", names[names.size - 3])
    }

    @Test
    fun 注册表里多出来的名字进其他并且不丢() {
        val groups = toolGroups(all + "mcp__Exa__web_search_exa")
        assertEquals("其他", groups.last().title)
        assertEquals(listOf("mcp__Exa__web_search_exa"), groups.last().names)
    }

    @Test
    fun 空清单没有分组() {
        assertEquals(emptyList<ToolGroup>(), toolGroups(emptyList()))
    }

    @Test
    fun 重复的名字只出现一次() {
        val groups = toolGroups(listOf("search", "search", "search"))
        assertEquals(1, groups.size)
        assertEquals(listOf("search"), groups.first().names)
    }

    @Test
    fun 空串不占一行() {
        assertEquals(emptyList<ToolGroup>(), toolGroups(listOf("", " ")))
    }

    /** 清单缺 `workspace` 那一列（老 `.so` 配新界面）：按"全部本地"退，不炸。 */
    @Test
    fun 清单缺工作区那一列时全部算本地() {
        val catalog = parseToolCatalog(null)
        assertEquals(emptyList<String>(), catalog.names)
        assertEquals(emptyList<String>(), catalog.local)
        assertEquals(emptyList<String>(), catalog.workspaceOnly)
    }

    /** 两份清单进来，分好组：工作区那一批只出现在 `workspaceOnly` 里。 */
    @Test
    fun 工作区那一批只出现在工作区清单里() {
        val catalog = toolCatalog(
            names = listOf("read_file", "View-Media", "Voice-Caps", "read_file", " "),
            workspace = listOf("read_file"),
        )
        assertEquals(listOf("read_file", "View-Media", "Voice-Caps"), catalog.names)
        assertEquals(listOf("View-Media", "Voice-Caps"), catalog.local)
        assertEquals(listOf("read_file"), catalog.workspaceOnly)
    }

    /** 原生列了一个界面没见过的名字：照样按"要工作区"处理，不丢。 */
    @Test
    fun 工作区清单里的陌生名字不丢() {
        val catalog = toolCatalog(
            names = listOf("read_file", "brand_new"),
            workspace = listOf("brand_new"),
        )
        assertEquals(listOf("brand_new"), catalog.workspaceOnly)
        assertEquals(listOf("read_file"), catalog.local)
    }
}
