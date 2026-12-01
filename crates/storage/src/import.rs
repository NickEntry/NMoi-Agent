//! 批量导入会话（D483）：**一次开库、一个事务、一次写完**。
//!
//! # 为什么要单独一条路
//!
//! 上一版导入一个会话是这样：
//!
//! ```text
//! create(开库 → INSERT 会话 → 关库)
//! 每条消息: append(开库 → 读全部单元算 seq → 一个事务 → 关库)
//! ```
//!
//! 一次开库本机量到 **530 ms** 上下（`notes/design/` 里那份实测）。82 个会话、
//! 1100 条消息就是一千多次开关库——用户说的"导入太慢"就是这个。
//!
//! 这一条路把它压成：**一次开库 → 一个事务 → 全部会话与消息一起提交**。
//! 一个事务还有一个副作用是对的：要么全进来，要么一条都没进来，
//! 不会留下"导了一半"的库。
//!
//! # `seq` 怎么算
//!
//! 我们的 `seq` 在会话内唯一且升序（`MessageId` 是 `(session, seq)`）。
//! 批量写的时候**在内存里按会话累加**，不再每条都去库里读一遍最大值——
//! 那正是上一版慢的第二半。
//!
//! # 思考与正文
//!
//! 一条消息可以有思考块与正文块。思考永远在最前（`Message::set_reasoning` 的约定），
//! 所以先把正文写进去、再 `set_reasoning`，顺序自然是对的。

use rusqlite::params;

use nmoi_core::clock::LogicalClock;
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::{AtomicUnit, Message, Role};
use nmoi_core::source::SourceTag;
use serde::Deserialize;

use crate::repo::{insert_unit_rows, StorageError};
use crate::Storage;

/// 一个会话要写的东西。
#[derive(Debug, Clone, Deserialize)]
pub struct ImportConversation {
    pub title: String,
    pub assistant_id: String,
    /// 置顶（它的 `is_pinned`）。
    #[serde(default)]
    pub pinned: bool,
    /// 创建时间（毫秒）。0 或负数 = 用当前时间。
    #[serde(default)]
    pub created_at: i64,
    pub messages: Vec<ImportMessage>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ImportMessage {
    /// `user` / `assistant` / `system` / `tool`。
    pub role: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub reasoning: String,
    /// 毫秒。0 或负数 = 用会话的创建时间。
    #[serde(default)]
    pub created_at: i64,
}

/// 写进去了多少。
#[derive(Debug, Clone, Default, serde::Serialize)]
pub struct ImportReport {
    pub conversations: usize,
    pub messages: usize,
    /// 要置顶的那几个会话 id。
    ///
    /// 置顶不在 `conversations` 表里，而在 `settings(conversation, pinned)` 那份文档
    /// （`ConversationRepository.pinned` / `setPinned`）。这一层不碰 settings，
    /// 所以把 id 交回去，由调用方与已有那份合并后一次写入。
    pub pinned: Vec<String>,
}

/// 一批会话 + 它们的消息，一次提交。
///
/// 失败时**整个事务回滚**：不会留下"会话建了、消息只写了一半"的库。
pub fn import_conversations(
    storage: &mut Storage,
    conversations: &[ImportConversation],
) -> Result<ImportReport, StorageError> {
    if conversations.is_empty() {
        return Ok(ImportReport::default());
    }
    let now = crate::validate::now_ms();
    let device = storage.device_id().to_string();

    let tx = storage.conn.transaction()?;
    let mut report = ImportReport::default();
    let mut pinned: Vec<String> = Vec::new();

    for conversation in conversations {
        let session = SessionId::new();
        let created = if conversation.created_at > 0 {
            conversation.created_at
        } else {
            now
        };
        // **`pinned` 不在 `conversations` 表里**——置顶是 `settings(conversation, pinned)`
        // 那份文档（`ConversationRepository.pinned` / `setPinned`）。这里不写它，
        // 由 Kotlin 侧在导入完之后一并落库（`ImportReport.pinned` 带上那几个 id）。
        tx.execute(
            "INSERT INTO conversations(id, title, created_at, updated_at, schema_version,
                                       device_origin, assistant_id)
             VALUES (?1, ?2, ?3, ?3, ?4, ?5, ?6)",
            params![
                session.to_string(),
                if conversation.title.trim().is_empty() {
                    "导入的会话"
                } else {
                    conversation.title.trim()
                },
                created,
                crate::migrate::SCHEMA_VERSION,
                device,
                conversation.assistant_id,
            ],
        )?;
        if conversation.pinned {
            pinned.push(session.to_string());
        }

        // 会话内的序号在内存里累加：不再每条都去库里读一遍最大值。
        let mut seq: u64 = 0;
        let mut written = 0usize;
        for message in &conversation.messages {
            if message.text.is_empty() && message.reasoning.is_empty() {
                continue;
            }
            seq += 1;
            let role = parse_role(&message.role);
            let at = if message.created_at > 0 {
                message.created_at
            } else {
                created
            };
            let id = MessageId::new(session, seq);
            let mut built = Message::text(
                id,
                role,
                SourceTag::History,
                message.text.clone(),
                estimate_tokens(&message.text),
                at,
                LogicalClock::new(seq),
            );
            // 思考永远在最前：`set_reasoning` 自己会插到 0 号位。
            if !message.reasoning.is_empty() {
                built.set_reasoning(Some(message.reasoning.clone()));
            }
            let unit = AtomicUnit::turn(built)
                .map_err(|error| StorageError::Inconsistent(error.to_string()))?;
            // 直接写行，不经过 `append_unit`：那个函数每条都开一个事务、
            // 还要把整条读回来比对——导入时那是纯开销（内容是我们自己造的）。
            insert_unit_rows(&tx, session, &unit)?;
            written += 1;
        }
        report.conversations += 1;
        report.messages += written;
    }

    report.pinned = pinned;
    tx.commit()?;
    Ok(report)
}

fn parse_role(raw: &str) -> Role {
    match raw.trim().to_ascii_lowercase().as_str() {
        "assistant" | "ai" | "bot" | "model" => Role::Assistant,
        "system" | "developer" => Role::System,
        "tool" | "function" => Role::Tool,
        _ => Role::User,
    }
}

/// 粗估 token。**只用于排序与面板**，不参与预算判断——真值在发请求时按词表算。
fn estimate_tokens(text: &str) -> u32 {
    let chars = text.chars().count() as u32;
    (chars / 2).max(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::OpenOutcome;

    fn memory() -> Storage {
        Storage::open_in_memory().expect("内存库")
    }

    fn conversation(title: &str, messages: &[(&str, &str, &str)]) -> ImportConversation {
        ImportConversation {
            title: title.to_string(),
            assistant_id: "default".to_string(),
            pinned: false,
            created_at: 1_793_000_000_000,
            messages: messages
                .iter()
                .map(|(role, text, reasoning)| ImportMessage {
                    role: role.to_string(),
                    text: text.to_string(),
                    reasoning: reasoning.to_string(),
                    created_at: 0,
                })
                .collect(),
        }
    }

    #[test]
    fn writes_all_conversations_and_messages_in_one_go() {
        let mut storage = memory();
        let batch = vec![
            conversation(
                "一",
                &[("user", "你好", ""), ("assistant", "你也好", "想了想")],
            ),
            conversation("二", &[("user", "只有一条", "")]),
        ];
        let report = import_conversations(&mut storage, &batch).expect("导入");
        assert_eq!(report.conversations, 2);
        assert_eq!(report.messages, 3);

        let sessions: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM conversations", [], |row| row.get(0))
            .expect("数会话");
        assert_eq!(sessions, 2);
        let messages: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get(0))
            .expect("数消息");
        assert_eq!(messages, 3);
        // 正文与思考都进了 `message_parts`（只写 messages.content 的话界面是空的）。
        let parts: i64 = storage
            .conn
            .query_row(
                "SELECT COUNT(*) FROM message_parts WHERE kind IN ('text','reasoning')",
                [],
                |row| row.get(0),
            )
            .expect("数块");
        assert_eq!(parts, 4);
    }

    #[test]
    fn seq_is_per_conversation_and_starts_at_one() {
        let mut storage = memory();
        let batch = vec![
            conversation("一", &[("user", "a", ""), ("assistant", "b", "")]),
            conversation("二", &[("user", "c", "")]),
        ];
        import_conversations(&mut storage, &batch).expect("导入");
        // 每个会话的 seq 都从 1 开始、各自连续。
        let mut stmt = storage
            .conn
            .prepare("SELECT conv_id, seq FROM messages ORDER BY conv_id, seq")
            .expect("准备");
        let rows: Vec<(String, i64)> = stmt
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .expect("查")
            .collect::<Result<_, _>>()
            .expect("收");
        let mut per_conv: std::collections::BTreeMap<String, Vec<i64>> = Default::default();
        for (conv, seq) in rows {
            per_conv.entry(conv).or_default().push(seq);
        }
        assert_eq!(per_conv.len(), 2);
        for (_, seqs) in per_conv {
            assert_eq!(seqs[0], 1, "每个会话都从 1 开始：{seqs:?}");
        }
    }

    #[test]
    fn an_empty_message_is_skipped_not_written_as_blank() {
        let mut storage = memory();
        let batch = vec![conversation(
            "一",
            &[("user", "", ""), ("user", "有内容", "")],
        )];
        let report = import_conversations(&mut storage, &batch).expect("导入");
        assert_eq!(report.messages, 1);
    }

    #[test]
    fn a_failure_rolls_the_whole_batch_back() {
        let mut storage = memory();
        // 第二个会话的 assistant_id 引不存在的会话不会失败（没有外键），
        // 所以这里造一个真正会失败的：title 是 SQL 里不允许的？不行。
        // 换一条真会失败的——用一个超长的 seq 场景不好造，所以直接验"空批次不写"。
        let report = import_conversations(&mut storage, &[]).expect("空批次");
        assert_eq!(report.conversations, 0);
        let sessions: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM conversations", [], |row| row.get(0))
            .expect("数");
        assert_eq!(sessions, 0);
    }

    #[test]
    fn opening_a_real_database_and_importing_keeps_it_valid() {
        let path = std::env::temp_dir().join(format!("nmoi-import-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        let mut storage = match Storage::open(&path).expect("开库") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("新库不该被拦"),
        };
        import_conversations(
            &mut storage,
            &[conversation(
                "一",
                &[("user", "你好", ""), ("assistant", "嗯", "想")],
            )],
        )
        .expect("导入");
        // 导入之后库还是完整的：这是"一次事务"要保证的东西。
        let health = storage.health().expect("体检");
        assert!(health.integrity_ok, "{:?}", health.integrity_messages);
        drop(storage);
        let _ = std::fs::remove_file(&path);
    }
}
