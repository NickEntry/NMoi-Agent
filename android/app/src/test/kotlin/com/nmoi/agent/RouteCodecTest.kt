package com.nmoi.agent

import com.nmoi.agent.ui.LicenseDoc
import com.nmoi.agent.ui.LogKind
import com.nmoi.agent.ui.SettingsGroup
import com.nmoi.agent.ui.StorageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 路由栈编解码（D651）：旋转后 `backStack` 靠它回来。
 *
 * 漏一个变体的表现是「旋转之后回到首页」——不会报错，只会让人以为页面丢了。
 * 所以这里把全部变体走一遍往返，再钉住「解不开就整份 null」那条规矩。
 */
class RouteCodecTest {

    private fun roundTrip(route: Route) {
        val encoded = RouteCodec.encode(listOf(route))
        val decoded = RouteCodec.decode(encoded)
        assertEquals("往返后要一样：$route", listOf(route), decoded)
    }

    @Test
    fun `全部路由变体往返一致`() {
        val all = listOf(
            Route.Chat("新会话", null),
            Route.Chat("标题带 \"引号\" 与 : 冒号", "s:12"),
            Route.Settings,
            Route.SettingsGroupRoute(SettingsGroup.Defaults),
            Route.SettingsGroupRoute(SettingsGroup.DebugAbout),
            Route.StorageDetail(StorageKind.Images),
            Route.StorageDetail(StorageKind.SessionFiles),
            Route.Tokenizers,
            Route.Skills,
            Route.StorageIssues,
            Route.BackupContent,
            Route.Backup,
            Route.OtherAppImport,
            Route.Envir,
            Route.Mcp,
            Route.Schedule,
            Route.Forge,
            Route.McpEdit(null),
            Route.McpEdit("m1"),
            Route.Workspace,
            Route.WorkspaceFiles("w1"),
            Route.Terminal("w1"),
            Route.Security,
            Route.ShellRules,
            Route.Voice,
            Route.Proxy,
            Route.Sync,
            Route.Lorebook,
            Route.Assistant,
            Route.AssistantEdit("a1"),
            Route.PromptEdit("compress.draft"),
            Route.MessageEdit("s:1", "s:2"),
            Route.Provider,
            Route.ProviderEdit(null, null),
            Route.ProviderEdit("p1", "model-x"),
            Route.Prompts,
            Route.Preset,
            Route.PresetEdit("pre1"),
            Route.Logs,
            Route.LogChannel(LogKind.Context),
            Route.LogChannel(LogKind.Request),
            Route.LogChannel(LogKind.Debug),
            Route.LogSettings,
            Route.Licenses,
            Route.LicenseDocRoute(
                LicenseDoc(
                    assetPath = "notices/LICENSE",
                    title = "GPL-3.0-only",
                    subtitle = "本项目许可",
                    markdown = false,
                ),
            ),
            Route.LicenseDocRoute(
                LicenseDoc(
                    assetPath = "notices/THIRD-PARTY-NOTICES.md",
                    title = "第三方声明",
                    subtitle = "随包组件",
                    markdown = true,
                ),
            ),
        )
        // 整栈一起走：顺序也要保住。
        val decoded = RouteCodec.decode(RouteCodec.encode(all))
        assertEquals(all, decoded)
        all.forEach { roundTrip(it) }
    }

    @Test
    fun `未知类型整份解不开`() {
        val encoded = RouteCodec.encode(listOf(Route.Settings, Route.Proxy))
        val broken = encoded.replace("\"proxy\"", "\"somethingNew\"")
        assertNull(RouteCodec.decode(broken))
    }

    @Test
    fun `缺字段或类型不对整份解不开`() {
        assertNull(RouteCodec.decode("""[{"t":"chat","title":"新会话"}]"""))
        assertNull(RouteCodec.decode("""[{"t":"chat","title":3,"sessionId":null}]"""))
        assertNull(RouteCodec.decode("""[{"t":"settingsGroup","group":"NoSuchGroup"}]"""))
        assertNull(RouteCodec.decode("""[{"t":"workspaceFiles"}]"""))
        assertNull(RouteCodec.decode("""[{"t":"licenseDoc","assetPath":"a"}]"""))
    }

    @Test
    fun `不是 JSON 或空栈都退回 null`() {
        assertNull(RouteCodec.decode(""))
        assertNull(RouteCodec.decode("not json"))
        assertNull(RouteCodec.decode("[]"))
        assertNull(RouteCodec.decode("{}"))
        assertNull(RouteCodec.decode("[1,2]"))
    }

    @Test
    fun `可空字段 null 与空串分得开`() {
        assertEquals(
            listOf(Route.Chat("新会话", null)),
            RouteCodec.decode(RouteCodec.encode(listOf(Route.Chat("新会话", null)))),
        )
        assertEquals(
            listOf(Route.Chat("新会话", "")),
            RouteCodec.decode(RouteCodec.encode(listOf(Route.Chat("新会话", "")))),
        )
    }
}
