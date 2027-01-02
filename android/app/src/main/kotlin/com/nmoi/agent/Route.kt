package com.nmoi.agent

import com.nmoi.agent.ui.LicenseDoc
import com.nmoi.agent.ui.LogKind
import com.nmoi.agent.ui.SettingsGroup
import com.nmoi.agent.ui.StorageKind

/**
 * 路由。
 *
 * **根路由是聊天页**（D125）：启动直接进一个还没落库的空白会话，
 * 没有"先列表再进去"那一跳。会话列表收在左侧抽屉里，等价于别家的"历史记录"。
 *
 * 也正因为根是聊天页，[Route.Chat] 是唯一一个**没有返回箭头**的页面：
 * 它上面没有别的页面可退，根页面按返回键应当退出应用。
 */
internal sealed interface Route {
    /** `sessionId == null` = 还没落库的空白会话，第一次存消息时建。 */
    data class Chat(val title: String, val sessionId: String?) : Route

    /** 设置索引页：六行分组入口，本身不摆开关。 */
    data object Settings : Route

    /**
     * 设置的分组子页。12 组里 6 组在这里各有一屏（应用设置 / 默认模型&提示词 / 外观 /
     * 工具与工作区 / 存储 / 调试&关于），另外 6 组在根页就被转成独立路由，不会构造出
     * 这一个（万一构造出来，落到 `RouteMismatchScreen`）。
     */
    data class SettingsGroupRoute(val group: SettingsGroup) : Route

    /**
     * 存储空间的一项（D426）：图片 / 文件 / 聊天记录 / … 各自的子页。
     *
     * **挂在设置分组下面**，不是独立路由：它只有一个入口（设置 → 存储），
     * 独立路由会让返回栈上同一屏有两个名字。
     */
    data class StorageDetail(val kind: StorageKind) : Route

    /** tokenizer 词表条目（D438）：从「设置 → 应用设置 → 上下文」进，一个入口。 */
    data object Tokenizers : Route

    /** 技能（D444）：从「设置 → 应用设置 → 上下文」旁边那一行进。 */
    data object Skills : Route

    /** 库体检（D451）：从「设置 → 调试」进。按块列问题、能修能清。 */
    data object StorageIssues : Route

    /**
     * 备份与导入内容（D464）：从「设置 → 存储」进。
     *
     * 一份选择同时管导出与导入——两份的话用户勾了十项导出、导入还得再勾一遍，
     * 而两份迟早不一致。
     */
    data object BackupContent : Route

    /** 备份&恢复子页（D475）。内容清单（[BackupContent]）是它下面的二级页。 */
    data object Backup : Route

    /** 从其他应用导入（D480）：备份&恢复下面的一级页，里面第一项是 Kelivo。 */
    data object OtherAppImport : Route

    /** 隔离环境（D165）：安装 / 状态 / 删除 / 自检。入口在「工具与工作区」里。 */
    data object Envir : Route

    /**
     * MCP 服务器列表（D505）：入口在「工具与工作区」，聊天页「工具」面板那一行也通到这儿。
     *
     * 与工作区那一条同一个道理：一个页面、两个入口，所以只留一个路由。
     */
    data object Mcp : Route

    /**
     * 定时任务（D545）：入口在「工具与工作区」。
     *
     * 放在工具那一组而不是应用设置：它跟托管、工作区是同一类事——
     * "这个应用会自己动"，而应用设置那一页管的是"怎么生成、怎么显示"。
     */
    data object Schedule : Route

    /**
     * 代码托管（D549）：GitHub / Codeberg 的令牌与网关。
     *
     * 放在「工具与工作区」而不是应用设置：它与定时任务同一类——
     * "这个应用会替你做什么事"。应用设置那一页管的是"怎么生成、怎么显示"。
     */
    data object Forge : Route

    /** 一台 MCP 服务器的编辑页（D505）：`id == null` = 新建。 */
    data class McpEdit(val id: String?) : Route

    /** 工作区（D234）：列 / 新建 / 改名 / 删除。入口在「工具与工作区」里。 */
    data object Workspace : Route

    /**
     * 一个工作区的文件与工具（D392）：文件页签 / 工具页签。
     *
     * **一个页面、两个入口**：设置 → 工具与工作区 → 工作区 → 这一个，
     * 以及聊天页工具菜单那一行的 ⚙。两条路打开的是同一屏，所以只留一个路由——
     * 两个路由指同一个页面，返回栈会变得说不清（同一屏在栈上有两个名字）。
     *
     * 返回去哪由**进来时压了几层**决定，不由这个路由决定：
     * 从设置进来，栈里本来就有中间两层，返回自然回工作区列表；
     * 从聊天页进来只压一层，返回直接回聊天页。
     */
    data class WorkspaceFiles(val id: String) : Route

    /** 终端（D395）：命令回显式，起点是工作区。 */
    data class Terminal(val workspaceId: String) : Route

    /** 安全（0.17g）：两颗总开关 + 规则组（主项与子项）。入口在设置根页。 */
    data object Security : Route

    /** 内置规则清单（D329）：十组 79 条，只读。入口在安全页。 */
    data object ShellRules : Route

    /** 语音服务（0.17b）：歌唱声库的装/选/删。 */
    data object Voice : Route

    /** 网络代理（D226）：开关 / 类型 / 地址 / 凭证 / 绕过。入口在设置根页。 */
    data object Proxy : Route

    /** 同步（D617）：共享目录里的每设备一份日志。 */
    data object Sync : Route

    /** 世界书（D281）：册 → 条目两级。入口在设置根页。 */
    data object Lorebook : Route

    /** 助手列表页（D174）。点铅笔进编辑页。 */
    data object Assistant : Route

    /** 单个助手的编辑页（D176）：名字 / 子 AGENT / 删除。**整页**，不是弹窗。 */
    data class AssistantEdit(val id: String) : Route

    /** 一条提示词的编辑页（D514）：按 id 打开（`compress.draft` 这一类）。 */
    data class PromptEdit(val id: String) : Route

    /** 一条消息的手动块编辑器（D177）：正文 / 思考 / 工具参数。 */
    data class MessageEdit(val sessionId: String, val messageId: String) : Route

    /** 提示词只读页。以后编辑页同样从设置 push 进来。 */
    /** 供应商列表（D157）。编辑页、模型表都从这一页 push 进去。 */
    data object Provider : Route

    /** 供应商编辑页。`id == null` = 新建（页面自己先定下 id，保存两次也只会有一份）。 */
    /**
     * 供应商编辑页。`focusModel`（D209）：从模型选择器长按进来时，直接打开这个模型的编辑页。
     *
     * 为什么不单独开一条"模型编辑"路由：模型是**供应商草稿的一部分**，
     * 拆成路由就有两个写者（模型页直接落库 / 供应商页按「保存」），谁后按谁赢。
     */
    data class ProviderEdit(val id: String?, val focusModel: String? = null) : Route

    data object Prompts : Route

    /** 预设列表（0.14t / D178）：四态徽标 + 逐条编辑。 */
    data object Preset : Route

    /** 一份预设的整页编辑：正文可改，`base_version` 只显示不可改。 */
    data class PresetEdit(val id: String) : Route

    /** 日志索引页：三种通道各一行，右上角齿轮进设置。 */
    data object Logs : Route

    /** 单个日志通道的子页：查看 / 复制 / 导出 / 清除。 */
    data class LogChannel(val kind: LogKind) : Route

    /** 日志设置页：三种通道各自的开关与上限。 */
    data object LogSettings : Route

    /** 开源许可索引：本项目许可 / 第三方声明 / LICENSES/ 下各份全文。 */
    data object Licenses : Route

    /** 单份许可全文。 */
    data class LicenseDocRoute(val doc: LicenseDoc) : Route
}
