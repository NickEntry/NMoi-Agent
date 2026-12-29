//! 预设对话信息（D640）：新会话开头插入的几条 user / assistant 消息。
//!
//! 用户 2026-11-26 定的语义：
//!
//! - 只在会话开头插入，每轮请求都带上（因为它在上下文最前面）；
//! - **不是库里的消息**：不落 `messages` 表、不进版本、不进编辑范围；
//! - **优先级最低**：预算不够时先丢它，再丢历史尾部；
//! - 角色只有 `user` / `assistant` 两种——`system` 那一格由系统提示词负责。
//!
//! 存在助手配置文档里（`settings(assistant,<id>)` 的 `preset_messages`），不新开表。

use serde::{Deserialize, Serialize};

use crate::clock::LogicalClock;
use crate::ids::{MessageId, SessionId};
use crate::message::{Message, Role};
use crate::source::SourceTag;
use crate::tokens::estimate_tokens;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PresetMessage {
    pub role: String,
    pub text: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct PresetMessages {
    pub messages: Vec<PresetMessage>,
}

impl PresetMessages {
    pub fn from_json(text: &str) -> Result<Self, String> {
        let value: serde_json::Value =
            serde_json::from_str(text).map_err(|error| format!("不是 JSON：{error}"))?;
        Self::from_value(&value)
    }

    pub fn from_value(value: &serde_json::Value) -> Result<Self, String> {
        let items = value
            .as_array()
            .ok_or_else(|| "preset_messages 要是数组".to_string())?;
        let mut messages = Vec::with_capacity(items.len());
        for (index, item) in items.iter().enumerate() {
            let position = index + 1;
            let role = item
                .get("role")
                .and_then(|value| value.as_str())
                .map(str::trim)
                .ok_or_else(|| format!("preset_messages 第 {position} 条缺 role"))?;
            let role = match role {
                "user" | "assistant" => role.to_string(),
                other => {
                    return Err(format!(
                    "preset_messages 第 {position} 条的 role 只认 user / assistant，拿到 {other}"
                ))
                }
            };
            let text = item
                .get("text")
                .and_then(|value| value.as_str())
                .map(str::trim)
                .unwrap_or("");
            if text.is_empty() {
                return Err(format!("preset_messages 第 {position} 条的 text 是空的"));
            }
            messages.push(PresetMessage {
                role,
                text: text.to_string(),
            });
        }
        Ok(Self { messages })
    }

    pub fn is_set(&self) -> bool {
        !self.messages.is_empty()
    }

    /// 这一份要占多少 token（给"窗口不够先丢它"用）。
    pub fn tokens(&self) -> u64 {
        self.messages
            .iter()
            .map(|message| u64::from(estimate_tokens(&message.text)))
            .sum()
    }

    /// 转成请求里的消息。
    ///
    /// id 用高位数（`u64::MAX - index`）：这些消息不落库，但附件按消息 id 取，
    /// 用 1、2 这种小序号会和真实消息撞上，把别人的图挂到这一条上。
    pub fn to_messages(&self, session: SessionId, now: i64) -> Vec<Message> {
        self.messages
            .iter()
            .enumerate()
            .map(|(index, item)| {
                let role = if item.role == "assistant" {
                    Role::Assistant
                } else {
                    Role::User
                };
                let seq = u64::MAX - index as u64;
                Message::text(
                    MessageId::new(session, seq),
                    role,
                    SourceTag::Preset,
                    item.text.clone(),
                    estimate_tokens(&item.text),
                    now,
                    LogicalClock::new(seq),
                )
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_user_and_assistant_pairs() {
        let preset = PresetMessages::from_json(
            r#"[{"role":"user","text":"你好"},{"role":"assistant","text":"你好呀"}]"#,
        )
        .expect("合法 JSON");
        assert!(preset.is_set());
        assert_eq!(preset.messages.len(), 2);
        assert!(preset.tokens() > 0);
        let session = SessionId::new();
        let messages = preset.to_messages(session, 1000);
        assert_eq!(messages[0].role, Role::User);
        assert_eq!(messages[1].role, Role::Assistant);
        assert_eq!(messages[0].content(), "你好");
        assert_ne!(messages[0].id, messages[1].id);
        assert!(messages[0].id.seq() > 1_000_000, "高位序号，别和真实消息撞");
    }

    #[test]
    fn rejects_bad_entries_by_position() {
        let bad_role = PresetMessages::from_json(r#"[{"role":"system","text":"x"}]"#).unwrap_err();
        assert!(bad_role.contains("第 1 条"), "{bad_role}");
        let missing = PresetMessages::from_json(r#"[{"role":"user"}]"#).unwrap_err();
        assert!(missing.contains("第 1 条"), "{missing}");
        let not_array = PresetMessages::from_json(r#"{"role":"user"}"#).unwrap_err();
        assert!(not_array.contains("数组"), "{not_array}");
    }
}
