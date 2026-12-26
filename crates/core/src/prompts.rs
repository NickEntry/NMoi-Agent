//! 提示词登记表（D514）。
//!
//! 现在**只有一条真的提示词**：压缩的脚手架（`compress.draft`）。它决定每一次压缩
//! 怎么写、留什么，是这个项目里唯一一条"改一个字就影响所有摘要"的文字。
//!
//! # 为什么要有这张表
//!
//! 界面上那张清单（`PromptsScreen`）从 0.15x 起就列着七条，而代码里只有这一条——
//! 另外六条（L1 剔思考 / L1 合并 / L2 单步 / L3 逐段 / L3 合并 / 质检）是**计划**，
//! 一直没有实现。清单和代码分家的后果是：用户以为那六条存在、以为改了会生效。
//!
//! 所以这里做两件事：给**存在的那一条**一个 id 与一份默认正文，以及一份
//! [`KNOWN`] —— 界面上其余六条据此标成"还没实现"，而不是摆成可编辑的假开关。
//!
//! # 覆盖值从哪来
//!
//! 调用方给（`LoopConfig.scaffold`）。存哪儿是上层的事（界面上走 `settings` 的
//! `prompt` 作用域），这一层只管"给了一份就用它，没给就用默认"。
//! **空串不算覆盖**：空 system 有的上游会当成"清空系统提示"，而且一片空白的脚手架
//! 会让模型自由发挥——那比没有更糟。

/// 压缩脚手架的 id（`settings(prompt, "compress.draft")` 里的 key）。
pub const COMPRESS_DRAFT_ID: &str = "compress.draft";

/// 压缩脚手架的默认正文。
///
/// 改动它等于改所有摘要的写法：`notes/compression.md` 里那几条判据（第一人称、地址与端口
/// 一起抄、不写流水账）都长在这段字里，删一条就会掉一项。
pub const COMPRESS_DRAFT: &str = "\
你是上下文压缩器。下面这段历史对话即将被移出上下文窗口，窗口里只留下你写的摘要。

规则：
1. 用 compress_draft_append 分段写入草稿。草稿不进对话上下文，写长没关系，但必须准确。
2. 写错了用 compress_draft_edit 改（只接受唯一匹配）；拿不准先用 compress_draft_read 读回来。
3. 必须留住：任务目标、做过的决定和理由、改过的文件路径与命令、失败的尝试及原因、还没做完的事。\
用户明确要求记住的内容照抄，不要改写。
3.1 **地址和端口是一件事的两半**：`127.0.0.1:8080` 与 `0.0.0.0:8080` 不是同一个东西，\
一个只听本机、一个对外。两半一起抄，别只留端口；`localhost`、`::1`、具体网段同理。
3.2 **话题换了，环境事实不跟着走**：服务在哪个地址、库在哪个路径、端口是多少，\
这些是「接下来要用的」，不是「刚才聊的」。下一步那件事要真做起来需不需要这个字——需要就留着。
4. 不要写「用户问……我回答……」的流水账，写成「改了什么、为什么、结果如何」。
5. **通篇用第一人称写**：写「我记得 / 我说过 / 我做过 / 我还没做完」，不写「用户与助手」的第三方报告。
   这份摘要之后会被当成你自己的记忆（D147：第三人称摘要的高置信率 22%，第一人称 62%）。
6. 写完调用 compress_draft_done。执行器会核对关键项，缺了会退回来让你补——补在原文里，别重写整篇。";

/// 一条提示词在界面上的样子。
///
/// `variables` 是这段正文里**允许出现**的占位符：目前那一条一个都没有
/// （它的材料是随后作为 user 消息附上去的，不是拼进正文的）。留着这一栏是为了
/// 将来真的出现占位符时，校验能说出"你删了一个必须留的"。
pub struct PromptSlot {
    pub id: &'static str,
    pub label: &'static str,
    pub body: &'static str,
    pub variables: &'static [&'static str],
}

/// 现在**真的存在**的提示词。界面上其余条目据此标"还没实现"。
pub const KNOWN: &[PromptSlot] = &[PromptSlot {
    id: COMPRESS_DRAFT_ID,
    label: "压缩脚手架（L0 多步）",
    body: COMPRESS_DRAFT,
    variables: &[],
}];

/// 界面上列着、但**代码里没有**的那几条（计划稿里的 L1 / L2 / L3 与质检）。
///
/// 摆在这里而不是只写在界面里：等哪天真做了，把 id 从这张表挪到 [`KNOWN`]，
/// 界面自动从"还没实现"变成"能编辑"——两处不必各改一次。
pub const PLANNED: &[&str] = &[
    "compress.fallback.strip",
    "compress.fallback.merge",
    "compress.single",
    "compress.segment",
    "compress.merge_segments",
    "compress.verify",
];

/// 按 id 取默认正文。认不出的 id 给 `None`（不是空串——空串会被当成"这段没有正文"）。
pub fn default_body(id: &str) -> Option<&'static str> {
    KNOWN
        .iter()
        .find(|slot| slot.id == id)
        .map(|slot| slot.body)
}

/// 按 id 取界面上的名字。
pub fn label_of(id: &str) -> Option<&'static str> {
    KNOWN
        .iter()
        .find(|slot| slot.id == id)
        .map(|slot| slot.label)
}

/// 这一份覆盖值该不该被采用。
///
/// 空 / 只有空白 → 不采用（见模块文档）。返回 `Option<&str>` 让调用方直接
/// `unwrap_or(默认)`，不必自己判一次。
pub fn usable_override(text: Option<&str>) -> Option<&str> {
    text.map(str::trim).filter(|body| !body.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_one_real_prompt_has_a_body_and_a_label() {
        assert_eq!(default_body(COMPRESS_DRAFT_ID), Some(COMPRESS_DRAFT));
        assert_eq!(label_of(COMPRESS_DRAFT_ID), Some("压缩脚手架（L0 多步）"));
        // 正文里那几条判据是压缩质量的地基，删一条就等于偷偷改了行为。
        for marker in ["第一人称", "127.0.0.1:8080", "compress_draft_done"] {
            assert!(
                COMPRESS_DRAFT.contains(marker),
                "默认正文里少了「{marker}」"
            );
        }
    }

    #[test]
    fn unknown_ids_are_not_given_an_empty_body() {
        assert!(default_body("compress.single").is_none());
        assert!(label_of("").is_none());
        assert!(default_body(COMPRESS_DRAFT_ID).unwrap().len() > 100);
    }

    /// 计划里那几条**不能**从 `default_body` 拿得到——否则界面会把它们当成"能编辑"。
    #[test]
    fn planned_prompts_are_declared_but_not_available() {
        for id in PLANNED {
            assert!(default_body(id).is_none(), "{id} 不该有正文");
            assert!(!KNOWN.iter().any(|slot| slot.id == *id));
        }
    }

    #[test]
    fn an_empty_override_is_not_an_override() {
        assert!(usable_override(None).is_none());
        assert!(usable_override(Some("")).is_none());
        assert!(usable_override(Some("  \n ")).is_none());
        assert_eq!(usable_override(Some(" 自定义 ")), Some("自定义"));
    }
}
