package com.nmoi.agent

import androidx.compose.runtime.saveable.Saver
import com.nmoi.agent.ui.LicenseDoc
import com.nmoi.agent.ui.LogKind
import com.nmoi.agent.ui.SettingsGroup
import com.nmoi.agent.ui.StorageKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * 路由栈的编解码（D651）：旋转 / 进程重建之后 `backStack` 要能原样回来。
 *
 * 为什么不直接把 `Route` 塞进 Bundle：它是 sealed interface，`data object` 与带参的
 * `data class` 混在一起，Parcelable 写起来比一份小 JSON 长；而这里本来就有 org.json。
 *
 * 规矩：
 * - 每个条目带 `t`（类型标签），字段名就是构造参数名；
 * - 缺字段、类型不对、枚举不认识、`t` 不认识 → **整份返回 `null`**，调用方退回根路由；
 *   半份栈比一份空栈更难查（"回到首页"至少是确定的）。
 */
internal object RouteCodec {

    fun encode(routes: List<Route>): String {
        val array = JSONArray()
        routes.forEach { route -> array.put(encodeOne(route)) }
        return array.toString()
    }

    fun decode(text: String): List<Route>? {
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return null
        if (array.length() == 0) return null
        val routes = ArrayList<Route>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: return null
            routes += decodeOne(row) ?: return null
        }
        return routes
    }

    /** `rememberSaveable` 用的那一份：存成字符串，回来解不开就回根路由。 */
    fun saver(defaultTitle: String): Saver<List<Route>, String> = Saver(
        save = { encode(it) },
        restore = { decode(it) ?: listOf(Route.Chat(defaultTitle, null)) },
    )

    private fun encodeOne(route: Route): JSONObject = when (route) {
        is Route.Chat -> JSONObject()
            .put("t", "chat")
            .put("title", route.title)
            .putNullable("sessionId", route.sessionId)

        Route.Settings -> JSONObject().put("t", "settings")
        is Route.SettingsGroupRoute -> JSONObject()
            .put("t", "settingsGroup")
            .put("group", route.group.name)

        is Route.StorageDetail -> JSONObject()
            .put("t", "storageDetail")
            .put("kind", route.kind.name)

        Route.Tokenizers -> JSONObject().put("t", "tokenizers")
        Route.Skills -> JSONObject().put("t", "skills")
        Route.StorageIssues -> JSONObject().put("t", "storageIssues")
        Route.BackupContent -> JSONObject().put("t", "backupContent")
        Route.Backup -> JSONObject().put("t", "backup")
        Route.OtherAppImport -> JSONObject().put("t", "otherAppImport")
        Route.Envir -> JSONObject().put("t", "envir")
        Route.Mcp -> JSONObject().put("t", "mcp")
        Route.Schedule -> JSONObject().put("t", "schedule")
        Route.Forge -> JSONObject().put("t", "forge")

        is Route.McpEdit -> JSONObject()
            .put("t", "mcpEdit")
            .putNullable("id", route.id)

        Route.Workspace -> JSONObject().put("t", "workspace")
        is Route.WorkspaceFiles -> JSONObject()
            .put("t", "workspaceFiles")
            .put("id", route.id)

        is Route.Terminal -> JSONObject()
            .put("t", "terminal")
            .put("workspaceId", route.workspaceId)

        Route.Security -> JSONObject().put("t", "security")
        Route.ShellRules -> JSONObject().put("t", "shellRules")
        Route.Voice -> JSONObject().put("t", "voice")
        Route.Proxy -> JSONObject().put("t", "proxy")
        Route.Sync -> JSONObject().put("t", "sync")
        Route.Lorebook -> JSONObject().put("t", "lorebook")
        Route.Assistant -> JSONObject().put("t", "assistant")

        is Route.AssistantEdit -> JSONObject()
            .put("t", "assistantEdit")
            .put("id", route.id)

        is Route.PromptEdit -> JSONObject()
            .put("t", "promptEdit")
            .put("id", route.id)

        is Route.MessageEdit -> JSONObject()
            .put("t", "messageEdit")
            .put("sessionId", route.sessionId)
            .put("messageId", route.messageId)

        Route.Provider -> JSONObject().put("t", "provider")

        is Route.ProviderEdit -> JSONObject()
            .put("t", "providerEdit")
            .putNullable("id", route.id)
            .putNullable("focusModel", route.focusModel)

        Route.Prompts -> JSONObject().put("t", "prompts")
        Route.Preset -> JSONObject().put("t", "preset")

        is Route.PresetEdit -> JSONObject()
            .put("t", "presetEdit")
            .put("id", route.id)

        Route.Logs -> JSONObject().put("t", "logs")

        is Route.LogChannel -> JSONObject()
            .put("t", "logChannel")
            .put("kind", route.kind.name)

        Route.LogSettings -> JSONObject().put("t", "logSettings")
        Route.Licenses -> JSONObject().put("t", "licenses")

        is Route.LicenseDocRoute -> JSONObject()
            .put("t", "licenseDoc")
            .put("assetPath", route.doc.assetPath)
            .put("title", route.doc.title)
            .put("subtitle", route.doc.subtitle)
            .put("markdown", route.doc.markdown)
    }

    private fun decodeOne(row: JSONObject): Route? {
        return when (row.optString("t")) {
        "chat" -> {
            val title = row.string("title") ?: return null
            val session = row.nullableField("sessionId")
            if (!session.first) return null
            Route.Chat(title, session.second)
        }

        "settings" -> Route.Settings
        "settingsGroup" -> Route.SettingsGroupRoute(
            enumOf<SettingsGroup>(row.string("group")) ?: return null,
        )

        "storageDetail" -> Route.StorageDetail(
            enumOf<StorageKind>(row.string("kind")) ?: return null,
        )

        "tokenizers" -> Route.Tokenizers
        "skills" -> Route.Skills
        "storageIssues" -> Route.StorageIssues
        "backupContent" -> Route.BackupContent
        "backup" -> Route.Backup
        "otherAppImport" -> Route.OtherAppImport
        "envir" -> Route.Envir
        "mcp" -> Route.Mcp
        "schedule" -> Route.Schedule
        "forge" -> Route.Forge
        "mcpEdit" -> {
            val id = row.nullableField("id")
            if (!id.first) return null
            Route.McpEdit(id.second)
        }
        "workspace" -> Route.Workspace
        "workspaceFiles" -> Route.WorkspaceFiles(id = row.string("id") ?: return null)
        "terminal" -> Route.Terminal(workspaceId = row.string("workspaceId") ?: return null)
        "security" -> Route.Security
        "shellRules" -> Route.ShellRules
        "voice" -> Route.Voice
        "proxy" -> Route.Proxy
        "sync" -> Route.Sync
        "lorebook" -> Route.Lorebook
        "assistant" -> Route.Assistant
        "assistantEdit" -> Route.AssistantEdit(id = row.string("id") ?: return null)
        "promptEdit" -> Route.PromptEdit(id = row.string("id") ?: return null)
        "messageEdit" -> Route.MessageEdit(
            sessionId = row.string("sessionId") ?: return null,
            messageId = row.string("messageId") ?: return null,
        )

        "provider" -> Route.Provider
        "providerEdit" -> {
            val id = row.nullableField("id")
            val focus = row.nullableField("focusModel")
            if (!id.first || !focus.first) return null
            Route.ProviderEdit(id.second, focus.second)
        }

        "prompts" -> Route.Prompts
        "preset" -> Route.Preset
        "presetEdit" -> Route.PresetEdit(id = row.string("id") ?: return null)
        "logs" -> Route.Logs
        "logChannel" -> Route.LogChannel(
            kind = enumOf<LogKind>(row.string("kind")) ?: return null,
        )

        "logSettings" -> Route.LogSettings
        "licenses" -> Route.Licenses
        "licenseDoc" -> Route.LicenseDocRoute(
            doc = LicenseDoc(
                assetPath = row.string("assetPath") ?: return null,
                title = row.string("title") ?: return null,
                subtitle = row.string("subtitle") ?: return null,
                markdown = row.optBoolean("markdown", false),
            ),
        )

        else -> null
        }
    }

    /**
     * 可空字段：`null` 与"这个键不在"是两回事。
     *
     * `null` 是合法的（`Chat.sessionId == null`、`ProviderEdit.id == null`）；
     * 键不在 / 类型不对说明这份 JSON 不是我们写的 → `first = false`，由调用方判失败。
     */
    private fun JSONObject.nullableField(key: String): Pair<Boolean, String?> {
        if (!has(key)) return false to null
        if (isNull(key)) return true to null
        val value = opt(key)
        return if (value is String) true to value else false to null
    }

    private fun JSONObject.string(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        return if (value is String) value else null
    }

    private fun JSONObject.putNullable(key: String, value: String?): JSONObject =
        put(key, value ?: JSONObject.NULL)

    private inline fun <reified T : Enum<T>> enumOf(name: String?): T? =
        enumValues<T>().firstOrNull { it.name == name }
}
