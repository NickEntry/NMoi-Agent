//! 来源标签（设计文档 §5.3）。
//!
//! 这一层是整套架构的地基：没有它，模式 2 的规则无法"只压工具输出、不动用户输入"，
//! 模式 3 的语义判断也没有依据。

use std::str::FromStr;

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SourceTag {
    /// 系统提示词本体。
    System,
    /// 运行时注入的指令（压缩脚手架、任务锚点等）。
    InstructionInjection,
    /// 对话历史（用户与助手的普通发言）。
    History,
    /// 助手发起的工具调用。
    ToolCall,
    /// 工具返回值。
    ToolResult,
    /// 工具定义（schema）。路由规则 1 的保护对象之一。
    ToolDefinition,
    /// 长期记忆。
    Memory,
    /// 世界书条目。
    WorldBook,
    /// 技能包内容。
    Skills,
    /// 工作区文件。
    Workspace,
    /// 搜索结果。
    Search,
    /// 模型思考内容。
    ModelThinking,
    /// 断块修复产出的文字块（P4.1 / D66）。
    ///
    /// 它不是模型说过的话，也不是用户打的字：是"这一段当时断了"的翻译结果。
    /// 单独一类，压缩与路由才能区别对待——比如它可以被压缩，但描述里要保住声明行。
    BrokenBlock,
    /// 视觉覆盖产出的文字描述（D22 / D62）。
    ///
    /// 它不是用户打的字，也不是模型自己想说的：是"附件被人替你看过了"的产物。
    /// 单独一类的好处是路由与压缩能区别对待——比如压缩时它跟着它描述的那条消息走，
    /// 而不是被当成用户输入保护起来。
    VisionBridge,
    /// 托管（D541）或定时任务（D545）替用户发的那一句（D546）。
    ///
    /// 它在库里长得像用户消息（角色就是 `user`，模型也该把它当指令读），
    /// 但**不是用户打的字**。单独一类是为了界面上分得出来：
    /// 用户第二天翻回去，得能看出哪一句是自己说的、哪一句是程序替他说的。
    ///
    /// 与 [`SourceTag::History`] 的差别只有这一条，所以路由与压缩都按 `History` 处理
    /// （见 `is_programmatic` 的用法）；写进库时落 `watch`，读回来按它决定左侧那条竖线。
    Watch,
    /// 预设对话信息（D640）：新会话开头那几条，不进库、每轮注入。
    ///
    /// 与 `History` 分开只为两件事：`agent` 算新消息序号时跳过它（它的 id 是高位合成序号，
    /// 不该把真消息的 seq 顶到高位）；界面上它永远不出现（不落库）。
    Preset,
}

impl SourceTag {
    pub const ALL: [SourceTag; 16] = [
        SourceTag::System,
        SourceTag::InstructionInjection,
        SourceTag::History,
        SourceTag::ToolCall,
        SourceTag::ToolResult,
        SourceTag::ToolDefinition,
        SourceTag::Memory,
        SourceTag::WorldBook,
        SourceTag::Skills,
        SourceTag::Workspace,
        SourceTag::Search,
        SourceTag::ModelThinking,
        SourceTag::BrokenBlock,
        SourceTag::VisionBridge,
        SourceTag::Watch,
        SourceTag::Preset,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            SourceTag::System => "system",
            SourceTag::InstructionInjection => "instruction_injection",
            SourceTag::History => "history",
            SourceTag::ToolCall => "tool_call",
            SourceTag::ToolResult => "tool_result",
            SourceTag::ToolDefinition => "tool_definition",
            SourceTag::Memory => "memory",
            SourceTag::WorldBook => "world_book",
            SourceTag::Skills => "skills",
            SourceTag::Workspace => "workspace",
            SourceTag::Search => "search",
            SourceTag::ModelThinking => "model_thinking",
            SourceTag::BrokenBlock => "broken_block",
            SourceTag::VisionBridge => "vision_bridge",
            SourceTag::Watch => "watch",
            SourceTag::Preset => "preset",
        }
    }

    /// 这类来源是否**永不参与自动路由**（§2.3 规则 1）。
    pub fn never_routed(self) -> bool {
        matches!(
            self,
            SourceTag::System | SourceTag::ToolDefinition | SourceTag::InstructionInjection
        )
    }

    /// 是否属于"模型产出的废料"，可被 `discard_candidate` 处理（§3.4.2）。
    pub fn is_model_waste(self) -> bool {
        matches!(self, SourceTag::ModelThinking | SourceTag::ToolCall)
    }

    /// 这一条是**程序替用户说的**（D546），不是他亲手打的。
    ///
    /// 托管与定时任务发的那一句角色是 `user`、内容也是给模型的指令，所以路由与压缩
    /// 都该按普通历史对待；只有界面要拿它画那条竖线、说清"这句是它自己发的"。
    /// 判据只写这一处，界面别再自己比字符串。
    pub fn is_programmatic(self) -> bool {
        matches!(self, SourceTag::Watch)
    }
}

impl FromStr for SourceTag {
    type Err = UnknownSourceTag;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        for tag in Self::ALL {
            if tag.as_str() == value {
                return Ok(tag);
            }
        }
        Err(UnknownSourceTag(value.to_string()))
    }
}

impl std::fmt::Display for SourceTag {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("未知来源标签: {0}")]
pub struct UnknownSourceTag(pub String);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_all_tags() {
        for tag in SourceTag::ALL {
            assert_eq!(tag.as_str().parse::<SourceTag>().unwrap(), tag);
        }
    }

    #[test]
    fn protected_sources_are_never_routed() {
        assert!(SourceTag::System.never_routed());
        assert!(SourceTag::ToolDefinition.never_routed());
        assert!(!SourceTag::ToolResult.never_routed());
    }

    /// 程序替用户说的那一句（D546）：**只有它**算 `is_programmatic`。
    ///
    /// 这一条写死的不是"有哪几个"，而是"别的都不算"——加变体时忘了归类，
    /// 这条会红；而错了的后果是普通用户消息被标成「自动」。
    #[test]
    fn only_watch_counts_as_programmatic() {
        for tag in SourceTag::ALL {
            assert_eq!(
                tag.is_programmatic(),
                tag == SourceTag::Watch,
                "{tag:?} 的归类不对",
            );
        }
        assert_eq!(SourceTag::Watch.as_str(), "watch");
    }
}
