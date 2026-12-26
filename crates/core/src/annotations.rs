//! 作者注释与示例消息（D472）。
//!
//! 这两样在世界书里各占两个位置（`AN_TOP` / `AN_BOTTOM` / `EXAMPLE_TOP` / `EXAMPLE_BOTTOM`），
//! 但以前本应用**没有这两个概念**——那四种位置的条目一律落到「系统提示之后」，
//! 界面上标一句"本应用还没有作者注释与示例消息"。这一轮把它们建出来。
//!
//! # 与 SillyTavern 的对应
//!
//! ST 的「作者注释」（Author's Note）是**一份**内容 + 一组位置/频率/深度设置，
//! 不是一批条目：它由 ST 的扩展注入，默认插在对话里、每 N 条重复一次。
//! ST 的「示例消息」（Example Messages）是角色卡里的一串 `user/assistant` 对。
//!
//! 这里照着建，但有两处**故意不同**，都写在字段的注释里：
//!
//! - 作者注释挂在**会话**上（不是全局），因为它跟着角色/场景走。
//! - 示例消息存成一对对的 `user`/`assistant`，不是一整段文本——一整段没法判断
//!   谁说的，而"谁说的"决定了它在请求里怎么排。
//!
//! # 不进库的部分
//!
//! 这两样都**只存在于设置文档**（`ChatSettings`），不进消息表。它们是"组装请求时
//! 插进去的东西"，不是用户发过的消息——进了消息表就会在界面上长成两条真正的对话，
//! 而那正是 ST 用户最讨厌的那种错（示例消息变成了聊天记录）。

use serde::{Deserialize, Serialize};

use crate::lorebook::Anchor;

/// 作者注释重复的频率。
///
/// ST 的语义是"每 N 条对话重复一次"，`0` = 只在指定深度插一次。
/// 这里保持同一个数字语义：`every = 0` 时不重复。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct AnFrequency {
    /// 每 N 条重复一次。0 = 不重复。
    pub every: u32,
}

impl AnFrequency {
    /// 只在指定深度插一次。
    pub fn once() -> Self {
        Self { every: 0 }
    }

    /// 每 `every` 条重复一次；`0` 与 [`Self::once`] 同义。
    pub fn every(every: u32) -> Self {
        Self { every }
    }

    /// 这一条要不要在第 `index` 条（从 0 起，对话里的位置）重复。
    ///
    /// 判据只有一条：`every > 0` 且 `index` 是它的整数倍。`index = 0` 不算——
    /// 那一条离注入点太近，重复出来只是把同一段话摆两遍。
    pub fn repeats_at(self, index: usize) -> bool {
        self.every > 0 && index > 0 && index % self.every as usize == 0
    }
}

/// 作者注释：一份内容 + 一组位置设置。
///
/// 空内容 = 没有作者注释（这是默认状态）。**不设 `enabled` 开关**：
/// 清空内容就是关掉，多一个开关就多一个"关着但内容还在"的摆不明白的状态。
#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct AuthorNote {
    /// 内容。空 = 没有。
    pub content: String,
    /// 顶部还是底部（ST 的 `ANTop` / `ANBottom`）。
    ///
    /// 用 [`Anchor`] 而不是完整的 [`crate::lorebook::Position`]：作者注释只有这两个位置，
    /// 给它十种选择等于给用户九种错的。
    pub at_top: bool,
    /// 从末尾往前数第几条之前。`None` = 不按深度插，只在头/尾插一次。
    ///
    /// ST 的 `depth` 与 `position` 是**两个独立设置**：`ANTop` 加 `depth = 4`
    /// 表示"从末尾数第 4 条之前"，不是"顶部"。这一点照抄。
    pub depth: Option<usize>,
    /// 重复频率。
    pub frequency: AnFrequency,
    /// 伪装成哪个角色。
    pub role: crate::lorebook::InjectionRole,
}

impl AuthorNote {
    /// 有没有内容。判据是 `trim()` 之后非空——只有空白的作者注释不该进请求，
    /// 但它也不该被当成"没配"（用户可能正在编辑），所以两种情况都当"没有"。
    pub fn is_set(&self) -> bool {
        !self.content.trim().is_empty()
    }

    /// 落到请求里的锚点。`depth` 优先于 `at_top`——ST 也是这个顺序。
    pub fn anchor(&self) -> Anchor {
        if self.depth.is_some() {
            Anchor::FromEnd
        } else if self.at_top {
            Anchor::AfterSystem
        } else {
            Anchor::Last
        }
    }
}

/// 示例消息：一串 `user` / `assistant` 对。
///
/// 存成对而不是一整段文本：一整段没法判断谁说的，而"谁说的"决定了它在请求里
/// 怎么排（user 在前、assistant 在后，交替）。
#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct ExampleMessages {
    /// 按顺序排的消息。空 = 没有示例消息。
    pub messages: Vec<ExampleMessage>,
}

impl ExampleMessages {
    pub fn is_set(&self) -> bool {
        self.messages
            .iter()
            .any(|message| !message.text.trim().is_empty())
    }

    /// 有效的那几条（跳过空白的），保持顺序。
    pub fn effective(&self) -> impl Iterator<Item = &ExampleMessage> {
        self.messages
            .iter()
            .filter(|message| !message.text.trim().is_empty())
    }
}

/// 示例消息里的一条。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExampleMessage {
    /// `true` = 用户说的，`false` = 助手说的。
    pub from_user: bool,
    pub text: String,
}

impl ExampleMessage {
    pub fn user(text: impl Into<String>) -> Self {
        Self {
            from_user: true,
            text: text.into(),
        }
    }

    pub fn assistant(text: impl Into<String>) -> Self {
        Self {
            from_user: false,
            text: text.into(),
        }
    }
}

/// 一个会话/助手带的这两样（D472）。
///
/// 合成一个结构体而不是两个参数：它们在 `ChatSettings` 里挨着，
/// 注入时也总是一起算。分成两个参数的话，调用点会有一半传 `default()`，
/// 而"这里为什么是空的"要翻两处才知道。
#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Annotations {
    pub note: AuthorNote,
    pub examples: ExampleMessages,
}

impl Annotations {
    /// 有没有配任何一样。空的时候调用方什么都不必做。
    pub fn is_set(&self) -> bool {
        self.note.is_set() || self.examples.is_set()
    }
}

/// 一次注入算出来的东西：往哪儿插、插什么。
///
/// 与世界书的 [`crate::lorebook::Injection`] 分开：那一种带条目 id 与优先级，
/// 这一种只有位置与内容——作者注释与示例消息没有"条目"这一层。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PresetInjection {
    pub anchor: Anchor,
    /// `FromEnd` 时的深度。
    pub depth: Option<usize>,
    pub role: crate::lorebook::InjectionRole,
    pub content: String,
    /// 这一条是从哪儿来的（`an` / `example`），给上下文面板与排查用。
    pub origin: &'static str,
}

/// 按当前对话长度算出作者注释与示例消息要插到哪儿。
///
/// `turns` 是对话里**已有的**条数（不含系统提示）。两个都空时返回空 vec——
/// 调用方不必自己判"有没有配"。
pub fn plan(note: &AuthorNote, examples: &ExampleMessages, turns: usize) -> Vec<PresetInjection> {
    let mut out = Vec::new();
    if note.is_set() {
        out.push(PresetInjection {
            anchor: note.anchor(),
            depth: note.depth,
            role: note.role,
            content: note.content.clone(),
            origin: "an",
        });
        // 重复：**按绝对位置数**，第 N、2N、3N… 条各插一份（`0` 不算，
        // 那一条离注入点太近，重复出来只是把同一段话摆两遍）。
        //
        // 不"从 depth 往后数"：那样重复的间隔取决于 depth，用户改一下深度
        // 就会看到重复次数跟着变，而他改的是"插在哪"、不是"多常重复"。
        if note.frequency.every > 0 {
            for index in 1..turns {
                if Some(index) == note.depth {
                    continue;
                }
                if !note.frequency.repeats_at(index) {
                    continue;
                }
                out.push(PresetInjection {
                    anchor: Anchor::FromEnd,
                    depth: Some(index),
                    role: note.role,
                    content: note.content.clone(),
                    origin: "an",
                });
            }
        }
    }
    if examples.is_set() {
        // 示例消息整体落在「系统提示之后」：它们要在对话之前，而且
        // user/assistant 交替的顺序不能被打散，所以**合成一条**注入内容，
        // 不逐条插。逐条插会被别的注入点插到中间去。
        let mut text = String::new();
        for message in examples.effective() {
            if !text.is_empty() {
                text.push('\n');
            }
            text.push_str(if message.from_user {
                "user: "
            } else {
                "assistant: "
            });
            text.push_str(message.text.trim());
        }
        out.push(PresetInjection {
            anchor: Anchor::AfterSystem,
            depth: None,
            role: crate::lorebook::InjectionRole::System,
            content: text,
            origin: "example",
        });
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_note_and_examples_plan_nothing() {
        let out = plan(&AuthorNote::default(), &ExampleMessages::default(), 10);
        assert!(out.is_empty(), "没配就不该有注入");
    }

    #[test]
    fn whitespace_only_counts_as_not_set() {
        let note = AuthorNote {
            content: "   \n\t ".into(),
            ..AuthorNote::default()
        };
        assert!(!note.is_set());
        assert!(plan(&note, &ExampleMessages::default(), 5).is_empty());
    }

    #[test]
    fn note_at_top_lands_after_system() {
        let note = AuthorNote {
            content: "记得保持语气".into(),
            at_top: true,
            ..AuthorNote::default()
        };
        let out = plan(&note, &ExampleMessages::default(), 5);
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].anchor, Anchor::AfterSystem);
        assert_eq!(out[0].depth, None);
    }

    #[test]
    fn note_at_bottom_lands_last() {
        let note = AuthorNote {
            content: "结尾提醒".into(),
            at_top: false,
            ..AuthorNote::default()
        };
        let out = plan(&note, &ExampleMessages::default(), 5);
        assert_eq!(out[0].anchor, Anchor::Last);
    }

    /// 深度优先于头/尾：ST 的 `depth` 与 `position` 是两个独立设置。
    #[test]
    fn depth_wins_over_top_and_bottom() {
        let note = AuthorNote {
            content: "每四条的提醒".into(),
            at_top: true,
            depth: Some(4),
            ..AuthorNote::default()
        };
        let out = plan(&note, &ExampleMessages::default(), 20);
        assert_eq!(out[0].anchor, Anchor::FromEnd);
        assert_eq!(out[0].depth, Some(4));
    }

    #[test]
    fn frequency_repeats_at_multiples() {
        let note = AuthorNote {
            content: "提醒".into(),
            depth: Some(2),
            frequency: AnFrequency::every(4),
            ..AuthorNote::default()
        };
        let out = plan(&note, &ExampleMessages::default(), 20);
        // 深度 2 那一份 + 第 4/8/12/16 条各一份。位置按绝对条数数，
        // 所以改 depth 不会改变重复的间隔。
        let depths: Vec<usize> = out.iter().filter_map(|item| item.depth).collect();
        assert_eq!(depths, vec![2, 4, 8, 12, 16], "每 4 条重复一次");
    }

    /// 改深度不改变重复间隔：这两件事在 ST 里是两个设置，混在一起会让人
    /// "只改了插在哪儿，怎么重复次数也变了"。
    #[test]
    fn changing_depth_does_not_change_the_repeat_cadence() {
        let base = AuthorNote {
            content: "提醒".into(),
            frequency: AnFrequency::every(4),
            ..AuthorNote::default()
        };
        let shallow = plan(
            &AuthorNote {
                depth: Some(1),
                ..base.clone()
            },
            &ExampleMessages::default(),
            20,
        );
        let deep = plan(
            &AuthorNote {
                depth: Some(3),
                ..base
            },
            &ExampleMessages::default(),
            20,
        );
        let cadence = |list: &[PresetInjection]| -> Vec<usize> {
            list.iter()
                .filter_map(|item| item.depth)
                .filter(|depth| *depth % 4 == 0)
                .collect()
        };
        assert_eq!(cadence(&shallow), cadence(&deep));
        assert_eq!(cadence(&deep), vec![4, 8, 12, 16]);
    }

    #[test]
    fn frequency_zero_does_not_repeat() {
        let note = AuthorNote {
            content: "只一次".into(),
            depth: Some(3),
            frequency: AnFrequency::once(),
            ..AuthorNote::default()
        };
        let out = plan(&note, &ExampleMessages::default(), 50);
        assert_eq!(out.len(), 1);
    }

    #[test]
    fn examples_merge_into_one_injection_after_system() {
        let examples = ExampleMessages {
            messages: vec![
                ExampleMessage::user("你好"),
                ExampleMessage::assistant("你好呀"),
                ExampleMessage::user("今天天气怎么样"),
                ExampleMessage::assistant("晴，风不大"),
            ],
        };
        let out = plan(&AuthorNote::default(), &examples, 3);
        assert_eq!(out.len(), 1, "示例消息合成一条，不逐条插");
        assert_eq!(out[0].anchor, Anchor::AfterSystem);
        assert_eq!(out[0].origin, "example");
        assert_eq!(
            out[0].content,
            "user: 你好\nassistant: 你好呀\nuser: 今天天气怎么样\nassistant: 晴，风不大"
        );
    }

    #[test]
    fn blank_example_messages_are_skipped() {
        let examples = ExampleMessages {
            messages: vec![
                ExampleMessage::user("  "),
                ExampleMessage::assistant("在的"),
            ],
        };
        let out = plan(&AuthorNote::default(), &examples, 3);
        assert_eq!(out[0].content, "assistant: 在的");
    }

    #[test]
    fn both_together_keep_their_own_anchors() {
        let note = AuthorNote {
            content: "提醒".into(),
            at_top: true,
            ..AuthorNote::default()
        };
        let examples = ExampleMessages {
            messages: vec![ExampleMessage::user("hi")],
        };
        let out = plan(&note, &examples, 3);
        assert_eq!(out.len(), 2);
        assert_eq!(out[0].origin, "an");
        assert_eq!(out[1].origin, "example");
    }
}
