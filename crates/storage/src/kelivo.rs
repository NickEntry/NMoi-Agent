//! 从 Kelivo 的备份导入（D480）。
//!
//! # 一条法律约束（先读这个）
//!
//! **Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。** 所以这一层**只按文件格式实现**：
//! 格式是事实（不受版权保护），代码不是。具体做法是拿一份真备份、用 SQL 看它的表结构，
//! 用我们自己写的 SQL 去读，**不参考它的 Dart 代码**。
//!
//! # 为什么整份实现是"探测式"的
//!
//! 它的库会随版本变（文档里写着 SQL v1 / v3 / v5）。把字段名写死，等于对着一个
//! 快照下注：升一个小版本就整份读不出来，而报出来的错会是"少了某一列"——
//! 用户看不懂，下一个人也查不出。
//!
//! 所以这里做三件事：
//!
//! 1. **探测**：`PRAGMA table_info` 把每张表的列读出来，按别名表认领；
//! 2. **转换**：只认领得到的列才读，认领不到的**列名 + 条数**进报告；
//! 3. **点名**：必需的东西（会话 id、消息正文）缺了就报"缺什么、在哪张表"，
//!    不猜一个默认值顶上去。
//!
//! # id 必须重分配
//!
//! 它的 id 是它自己的空间（可能是自增整数，可能是字符串）。我们的是 UUID，
//! 而 `messages` 的外键是 `conv_id`。直接把它的 id 搬过来会跟本机已有的撞车——
//! 表现是"导入之后某个老会话里多出一堆别人的消息"，而那种错最难发现。
//!
//! 映射只活在内存里：那是一次性转换的中间产物，存下来只会变成一份会过期的东西。
//!
//! # 这一版不做的
//!
//! - **Hive 形态**（v1.1.x 的 `chats.json`）：报"这份备份太老，请先在 Kelivo 里
//!   升到新版再导一次"。那句话是**可执行**的，而"不支持"不是。
//! - 图片与文件：包里带的是它自己的目录结构，路径要重写；第一版只导文本与结构，
//!   附件在报告里如实说"没带过来"。
//! - 群聊 / 主动消息 / 定时任务：它 fork 才有的概念，报告里点名。

use std::collections::BTreeMap;
use std::path::Path;

use rusqlite::{Connection, OpenFlags};
use serde::Serialize;
use uuid::Uuid;

use crate::migrate::SCHEMA_VERSION;
use crate::repo::StorageError;

/// 认出来的形态。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Shape {
    /// 一个 SQLite 快照（较新的版本）。
    Sqlite,
    /// Hive 形态（`chats.json`，v1.1.x）。这一版不导。
    Hive,
    /// 认不出来。
    Unknown,
}

/// 探测结果：给界面看的"这个包里有什么"。
#[derive(Debug, Clone, Serialize)]
pub struct KelivoProbe {
    pub shape: Shape,
    /// 源库里每张表的列（`表 → 列名`）。认不出的表也列出来，用户能自己对照。
    pub tables: BTreeMap<String, Vec<String>>,
    /// 认出来的会话表叫什么（没有就是空）。
    pub conversation_table: Option<String>,
    /// 认出来的消息表叫什么。
    pub message_table: Option<String>,
    pub conversations: usize,
    pub messages: usize,
    /// 缺什么。非空就代表导不了，而且**每一条都要能照着改**。
    pub blockers: Vec<String>,
}

/// 导入结果。
#[derive(Debug, Clone, Default, Serialize)]
pub struct KelivoReport {
    pub conversations: usize,
    pub messages: usize,
    /// 因为没认领到列而丢掉的字段：`表.列 → 影响多少行`。
    pub dropped_columns: BTreeMap<String, usize>,
    /// 概念层面的损失（群聊、主动消息……）。
    pub unsupported: Vec<String>,
    /// 缺什么。非空就代表这次导入没写任何东西。
    pub blockers: Vec<String>,
}

impl KelivoReport {
    pub fn ok(&self) -> bool {
        self.blockers.is_empty()
    }
}

/// 认领列名用的别名表。
///
/// 两边都列：它可能用 camelCase（Dart 的习惯）也可能用 snake_case（SQL 的习惯）。
/// 认领不到的列不会被静默丢掉——它们进 `dropped_columns`。
const CONV_ID: &[&str] = &[
    "id",
    "conversationId",
    "conversation_id",
    "sessionId",
    "session_id",
];
// `name` **不在**这里：它太宽，助手表、模型表都有 `name`，会把那张表认成会话表。
const CONV_TITLE: &[&str] = &["title", "topic", "subject", "conversationTitle"];
const CONV_CREATED: &[&str] = &[
    "createdAt",
    "created_at",
    "createTime",
    "create_time",
    "timestamp",
];
const CONV_UPDATED: &[&str] = &[
    "updatedAt",
    "updated_at",
    "updateTime",
    "update_time",
    "lastMessageAt",
    "last_message_at",
];
const CONV_ASSISTANT: &[&str] = &["assistantId", "assistant_id", "botId", "bot_id"];

const MSG_ID: &[&str] = &["id", "messageId", "message_id"];
const MSG_CONV: &[&str] = &[
    "conversationId",
    "conversation_id",
    "sessionId",
    "session_id",
    "chatId",
    "chat_id",
];
const MSG_ROLE: &[&str] = &["role", "sender", "author"];
const MSG_CONTENT: &[&str] = &["content", "text", "body", "message"];
const MSG_REASONING: &[&str] = &[
    "reasoning",
    "thinking",
    "reasoningContent",
    "reasoning_content",
];
const MSG_CREATED: &[&str] = &[
    "createdAt",
    "created_at",
    "createTime",
    "create_time",
    "timestamp",
];
const MSG_INDEX: &[&str] = &[
    "index",
    "indexInConversation",
    "index_in_conversation",
    "seq",
    "position",
    "order",
    "ordinal",
];

/// 看一眼这个包里有什么。`db` 是解出来的那个 SQLite 文件。
pub fn probe(db: &Path) -> Result<KelivoProbe, StorageError> {
    let conn = Connection::open_with_flags(db, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let mut tables = BTreeMap::new();
    let names: Vec<String> = conn
        .prepare("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")?
        .query_map([], |row| row.get(0))?
        .collect::<Result<_, _>>()?;
    for name in &names {
        // 表名来自 `sqlite_master`，不是用户输入；仍用引号包住，免得名字里有怪字符。
        let columns: Vec<String> = conn
            .prepare(&format!(
                "PRAGMA table_info(\"{}\")",
                name.replace('"', "\"\"")
            ))?
            .query_map([], |row| row.get::<_, String>(1))?
            .collect::<Result<_, _>>()?;
        tables.insert(name.clone(), columns);
    }

    // 认表用**两条线索一起**：表名像不像 + 列齐不齐。
    //
    // 只看列会把 `assistants`（也有 id 与 name）认成会话表；只看表名会在它改名字时
    // 整份读不出来。两条一起要求，两个方向都稳一点。
    let message_table = names.iter().find(|name| {
        let columns = &tables[*name];
        pick(columns, MSG_CONV).is_some() && pick(columns, MSG_CONTENT).is_some()
    });
    let conversation_table = names.iter().find(|name| {
        let columns = &tables[*name];
        let named = looks_like_conversation(name);
        let shaped = pick(columns, CONV_ID).is_some()
            && (pick(columns, CONV_TITLE).is_some()
                || pick(columns, CONV_CREATED).is_some()
                || pick(columns, CONV_UPDATED).is_some());
        named && shaped
    });
    // 表名不像、但形状像：退回只按形状认（只留**一个**候选，多个就当认不出）。
    let conversation_table = conversation_table.or_else(|| {
        let mut shaped = names.iter().filter(|name| {
            let columns = &tables[*name];
            pick(columns, CONV_ID).is_some()
                && pick(columns, CONV_TITLE).is_some()
                && (pick(columns, CONV_CREATED).is_some() || pick(columns, CONV_UPDATED).is_some())
        });
        let first = shaped.next();
        if shaped.next().is_some() {
            // 两个都像：宁可不认，也不要认错——认错会把"会话"写成别的东西。
            None
        } else {
            first
        }
    });

    let mut blockers = Vec::new();
    let (conversations, messages) = match (conversation_table, message_table) {
        (Some(c), Some(m)) => {
            let conversations = count(&conn, c)?;
            let messages = count(&conn, m)?;
            (conversations, messages)
        }
        (None, _) => {
            blockers.push(format!(
                "这个库里找不到会话表（要求同时有 id 与标题这两列）。找到的表：{}",
                names.join("、")
            ));
            (0, 0)
        }
        (_, None) => {
            blockers.push(format!(
                "这个库里找不到消息表（要求同时有会话 id 与正文这两列）。找到的表：{}",
                names.join("、")
            ));
            (0, 0)
        }
    };

    Ok(KelivoProbe {
        shape: Shape::Sqlite,
        tables,
        conversation_table: conversation_table.cloned(),
        message_table: message_table.cloned(),
        conversations,
        messages,
        blockers,
    })
}

/// 把一份 Kelivo 的 SQLite 快照写进我们的 `dest`（**一个空库**）。
///
/// `dest` 必须是已经建好表、且内容为空的本应用库（调用方负责）。
/// 返回报告；`blockers` 非空就代表这次一条都没写。
pub fn convert(src: &Path, dest: &Path) -> Result<KelivoReport, StorageError> {
    let probe = probe(src)?;
    let mut report = KelivoReport {
        blockers: probe.blockers.clone(),
        ..Default::default()
    };
    if !report.blockers.is_empty() {
        return Ok(report);
    }
    let conversation_table = probe.conversation_table.clone().unwrap_or_default();
    let message_table = probe.message_table.clone().unwrap_or_default();

    let source = Connection::open_with_flags(src, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let mut target = Connection::open(dest)?;
    target.pragma_update(None, "foreign_keys", "OFF")?;
    let tx = target.transaction()?;

    // ---- 会话 ----
    let conv_columns = &probe.tables[&conversation_table];
    let c_id = pick(conv_columns, CONV_ID).unwrap_or("id");
    let c_title = pick(conv_columns, CONV_TITLE).unwrap_or("title");
    let c_created = pick(conv_columns, CONV_CREATED);
    let c_updated = pick(conv_columns, CONV_UPDATED);
    let c_assistant = pick(conv_columns, CONV_ASSISTANT);

    let mut mapping: BTreeMap<String, String> = BTreeMap::new();
    let now = now_ms();
    {
        let sql = format!(
            "SELECT \"{c_id}\", \"{c_title}\"{}{}{} FROM \"{conversation_table}\"",
            c_created.map(|c| format!(", \"{c}\"")).unwrap_or_default(),
            c_updated.map(|c| format!(", \"{c}\"")).unwrap_or_default(),
            c_assistant
                .map(|c| format!(", \"{c}\""))
                .unwrap_or_default(),
        );
        let mut stmt = source.prepare(&sql)?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let old_id = row.get::<_, String>(0).unwrap_or_default();
            if old_id.is_empty() {
                continue;
            }
            let title = row.get::<_, String>(1).unwrap_or_default();
            let created = if c_created.is_some() {
                number(row, 2).unwrap_or(now)
            } else {
                now
            };
            let updated = if c_updated.is_some() {
                number(row, if c_created.is_some() { 3 } else { 2 }).unwrap_or(created)
            } else {
                created
            };
            let _assistant = c_assistant.and_then(|_| {
                let index = 2 + usize::from(c_created.is_some()) + usize::from(c_updated.is_some());
                row.get::<_, Option<String>>(index).ok().flatten()
            });
            let id = Uuid::new_v4().to_string();
            tx.execute(
                "INSERT INTO conversations
                     (id, title, created_at, updated_at, schema_version, device_origin)
                 VALUES (?1, ?2, ?3, ?4, ?5, 'kelivo')",
                rusqlite::params![id, title, created, updated, SCHEMA_VERSION],
            )?;
            mapping.insert(old_id, id);
            report.conversations += 1;
        }
    }

    // ---- 消息 ----
    let msg_columns = &probe.tables[&message_table];
    let m_id = pick(msg_columns, MSG_ID);
    let m_conv = pick(msg_columns, MSG_CONV).unwrap_or("conversationId");
    let m_role = pick(msg_columns, MSG_ROLE);
    let m_content = pick(msg_columns, MSG_CONTENT).unwrap_or("content");
    let m_reasoning = pick(msg_columns, MSG_REASONING);
    let m_created = pick(msg_columns, MSG_CREATED);
    let m_index = pick(msg_columns, MSG_INDEX);

    // 会话内序号：源里的 `seq` 认得到就用它，认不到就按读出顺序编。
    // **不能直接用源 id 当序号**：它是它自己的空间，可能从 0 开始、可能重复。
    let mut seq: BTreeMap<String, i64> = BTreeMap::new();
    {
        let mut parts = vec![format!("\"{m_conv}\""), format!("\"{m_content}\"")];
        if let Some(c) = m_role {
            parts.push(format!("\"{c}\""));
        }
        if let Some(c) = m_reasoning {
            parts.push(format!("\"{c}\""));
        }
        if let Some(c) = m_created {
            parts.push(format!("\"{c}\""));
        }
        if let Some(c) = m_index {
            parts.push(format!("\"{c}\""));
        }
        if let Some(c) = m_id {
            parts.push(format!("\"{c}\""));
        }
        let order = m_index
            .map(|c| format!(" ORDER BY \"{c}\""))
            .or_else(|| m_created.map(|c| format!(" ORDER BY \"{c}\"")))
            .unwrap_or_default();
        let sql = format!(
            "SELECT {} FROM \"{message_table}\"{order}",
            parts.join(", ")
        );
        let mut stmt = source.prepare(&sql)?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let old_conv = row.get::<_, String>(0).unwrap_or_default();
            let Some(new_conv) = mapping.get(&old_conv) else {
                // 会话没导进来（源里那条会话缺 id）：它的消息也不该进来。
                report
                    .dropped_columns
                    .entry(format!("{message_table}.{m_conv}=未导入的会话"))
                    .and_modify(|n| *n += 1)
                    .or_insert(1);
                continue;
            };
            let content = row.get::<_, String>(1).unwrap_or_default();
            let mut cursor = 2;
            let role = if let Some(_c) = m_role {
                let value = row.get::<_, String>(cursor).unwrap_or_default();
                cursor += 1;
                normal_role(&value)
            } else {
                "user"
            };
            let reasoning = if let Some(_c) = m_reasoning {
                let value = row.get::<_, Option<String>>(cursor).ok().flatten();
                cursor += 1;
                value
            } else {
                None
            };
            let created = if let Some(_c) = m_created {
                let value = number(row, cursor).unwrap_or(now);
                cursor += 1;
                value
            } else {
                now
            };
            let _source_index = if let Some(_c) = m_index {
                let value = number(row, cursor);
                cursor += 1;
                value
            } else {
                None
            };
            let _source_id = if let Some(_c) = m_id {
                row.get::<_, Option<String>>(cursor).ok().flatten()
            } else {
                None
            };

            let next = seq.entry(new_conv.clone()).or_insert(0);
            *next += 1;
            let message_id = Uuid::new_v4().to_string();
            let unit_id = format!("u-{message_id}");
            tx.execute(
                "INSERT INTO messages
                     (id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source, form,
                      tokens, created_at, logical_clock, preview)
                 VALUES (?1, ?2, ?3, 'turn', 1, ?4, ?5, 'kelivo', 'text', ?6, ?7, ?8, ?9)",
                rusqlite::params![
                    message_id,
                    new_conv,
                    unit_id,
                    *next,
                    role,
                    estimate_tokens(&content),
                    created,
                    *next,
                    preview(&content),
                ],
            )?;
            // 正文进 `message_parts`（v15 起正文的落点）：只写 `messages.content`
            // 的话界面上是空的——那是"存了但看不见"，铁律 ②。
            tx.execute(
                "INSERT INTO message_parts (message_id, part_id, ord, kind, body)
                 VALUES (?1, 'p1', 0, 'text', ?2)",
                rusqlite::params![message_id, json_text(&content)],
            )?;
            if let Some(text) = reasoning.as_deref().filter(|text| !text.trim().is_empty()) {
                tx.execute(
                    "INSERT INTO message_parts (message_id, part_id, ord, kind, body)
                     VALUES (?1, 'p0', -1, 'reasoning', ?2)",
                    rusqlite::params![message_id, json_text(text)],
                )?;
            }
            report.messages += 1;
        }
    }

    // ---- 认领不到的列：如实报出来 ----
    let mut dropped = BTreeMap::new();
    for (table, columns) in &probe.tables {
        if table != &conversation_table && table != &message_table {
            // 别的表整张都没导（助手、世界书、设置……）。条数一起报，
            // 否则用户不知道"少的那一大块"是什么。
            let rows = count(&source, table).unwrap_or(0);
            if rows > 0 {
                dropped.insert(format!("{table}（整张表）"), rows);
            }
            continue;
        }
        let claimed: &[&[&str]] = if table == &conversation_table {
            &[
                CONV_ID,
                CONV_TITLE,
                CONV_CREATED,
                CONV_UPDATED,
                CONV_ASSISTANT,
            ]
        } else {
            &[
                MSG_ID,
                MSG_CONV,
                MSG_ROLE,
                MSG_CONTENT,
                MSG_REASONING,
                MSG_CREATED,
                MSG_INDEX,
            ]
        };
        for column in columns {
            if claimed
                .iter()
                .any(|aliases| aliases.contains(&column.as_str()))
            {
                continue;
            }
            let rows = count(&source, table).unwrap_or(0);
            dropped.insert(format!("{table}.{column}"), rows);
        }
    }
    report.dropped_columns = dropped;
    report.unsupported = vec![
        "助手（它那边每个会话挂一个 assistant）：只带过来会话与消息，助手要你自己在本机建"
            .to_string(),
        "图片与文件：包里是它自己的目录结构，这一版没搬".to_string(),
        "群聊 / 主动消息 / 定时任务：这一版没有对应概念".to_string(),
    ];

    tx.commit()?;
    Ok(report)
}

// ------------------------------------------------------------ 小工具

/// 表名像不像"会话表"。
fn looks_like_conversation(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.contains("conversation") || lower.contains("chat") || lower.contains("session")
}

/// 从别名表里挑第一个真的存在的列名。
fn pick<'a>(columns: &'a [String], aliases: &[&str]) -> Option<&'a str> {
    aliases
        .iter()
        .find_map(|alias| columns.iter().find(|c| c.eq_ignore_ascii_case(alias)))
        .map(String::as_str)
}

fn count(conn: &Connection, table: &str) -> Result<usize, StorageError> {
    let sql = format!("SELECT COUNT(*) FROM \"{}\"", table.replace('"', "\"\""));
    Ok(conn.query_row(&sql, [], |row| row.get::<_, i64>(0))? as usize)
}

/// 取一列当时间戳。它可能存毫秒整数、也可能是秒、也可能是 ISO 字符串。
///
/// 判据：**大于 10^11 当毫秒，否则当秒**（10^11 ms ≈ 1973 年，10^11 s 已经是公元 5000 年）。
/// 认不出来就用当前时间——比写 0 好：0 会让会话排到 1970 年去。
fn number(row: &rusqlite::Row<'_>, index: usize) -> Option<i64> {
    if let Ok(value) = row.get::<_, i64>(index) {
        return Some(if value > 100_000_000_000 {
            value
        } else {
            value * 1000
        });
    }
    if let Ok(value) = row.get::<_, f64>(index) {
        let value = value as i64;
        return Some(if value > 100_000_000_000 {
            value
        } else {
            value * 1000
        });
    }
    if let Ok(text) = row.get::<_, String>(index) {
        if let Ok(value) = text.parse::<i64>() {
            return Some(if value > 100_000_000_000 {
                value
            } else {
                value * 1000
            });
        }
    }
    None
}

fn normal_role(value: &str) -> &'static str {
    match value.to_ascii_lowercase().as_str() {
        "assistant" | "ai" | "bot" | "model" => "assistant",
        "system" | "developer" => "system",
        "tool" | "function" => "tool",
        _ => "user",
    }
}

/// 粗估 token。**只用于排序与面板**，不参与预算判断——真值在发请求时按词表算。
fn estimate_tokens(text: &str) -> i64 {
    // 中文一字约 1 token，英文四字符约 1 token。取两者里大的那个量级。
    let chars = text.chars().count() as i64;
    (chars / 2).max(1)
}

fn preview(text: &str) -> String {
    text.chars().take(24).collect()
}

fn json_text(text: &str) -> String {
    serde_json::json!({ "text": text }).to_string()
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("nmoi-kelivo-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("建临时目录");
        let path = dir.join(name);
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{suffix}", path.display()));
        }
        path
    }

    /// 造一份"长得像 Kelivo 快照"的库。
    ///
    /// **这是按文档描述的形状造的，不是真备份**。它验的是转换机制
    /// （认列、重分配 id、报丢掉的列），不是"真包能读"——后者要用户给一份真备份。
    fn seed(path: &Path) {
        let conn = Connection::open(path).expect("建库");
        conn.execute_batch(
            "CREATE TABLE conversations (
                 id TEXT PRIMARY KEY,
                 title TEXT,
                 assistantId TEXT,
                 createdAt INTEGER,
                 updatedAt INTEGER,
                 extraBlob TEXT
             );
             CREATE TABLE messages (
                 id TEXT PRIMARY KEY,
                 conversationId TEXT,
                 role TEXT,
                 content TEXT,
                 reasoning TEXT,
                 createdAt INTEGER,
                 indexInConversation INTEGER
             );
             CREATE TABLE assistants (id TEXT PRIMARY KEY, name TEXT);",
        )
        .expect("建表");
        conn.execute(
            "INSERT INTO conversations VALUES ('c-1', '旧会话', 'a-1', 1700000000000, 1700000100000, 'x')",
            [],
        )
        .expect("插会话");
        conn.execute(
            "INSERT INTO messages VALUES ('m-1', 'c-1', 'user', '你好', NULL, 1700000000000, 0)",
            [],
        )
        .expect("插消息");
        conn.execute(
            "INSERT INTO messages VALUES ('m-2', 'c-1', 'assistant', '你也好', '想了想', 1700000001000, 1)",
            [],
        )
        .expect("插消息");
        conn.execute("INSERT INTO assistants VALUES ('a-1', '助手')", [])
            .expect("插助手");
    }

    fn empty_target(path: &Path) {
        let mut conn = Connection::open(path).expect("建目标库");
        crate::migrate::migrate(&mut conn, SCHEMA_VERSION).expect("迁移");
    }

    #[test]
    fn probe_names_the_tables_and_counts_rows() {
        let src = tmp("probe.db");
        seed(&src);
        let probe = probe(&src).expect("探测");
        assert_eq!(probe.shape, Shape::Sqlite);
        assert_eq!(probe.conversation_table.as_deref(), Some("conversations"));
        assert_eq!(probe.message_table.as_deref(), Some("messages"));
        assert_eq!(probe.conversations, 1);
        assert_eq!(probe.messages, 2);
        assert!(probe.blockers.is_empty(), "问题：{:?}", probe.blockers);
    }

    #[test]
    fn convert_remaps_ids_and_keeps_order() {
        let src = tmp("src.db");
        let dest = tmp("dest.db");
        seed(&src);
        empty_target(&dest);

        let report = convert(&src, &dest).expect("转换");
        assert!(report.ok(), "问题：{:?}", report.blockers);
        assert_eq!(report.conversations, 1);
        assert_eq!(report.messages, 2);

        let conn = Connection::open(&dest).expect("开目标库");
        // 会话 id 被换成 UUID（不是它原来的 'c-1'）。
        let (id, title): (String, String) = conn
            .query_row("SELECT id, title FROM conversations", [], |row| {
                Ok((row.get(0)?, row.get(1)?))
            })
            .expect("读会话");
        assert_ne!(id, "c-1");
        assert_eq!(title, "旧会话");
        // 消息按源里的顺序进来，`seq` 从 1 开始。
        let seqs: Vec<i64> = conn
            .prepare("SELECT seq FROM messages ORDER BY seq")
            .expect("准备")
            .query_map([], |row| row.get(0))
            .expect("查")
            .collect::<Result<_, _>>()
            .expect("收");
        assert_eq!(seqs, vec![1, 2]);
        // 正文进了 `message_parts`（只写 messages.content 的话界面是空的）。
        let parts: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM message_parts WHERE kind = 'text'",
                [],
                |row| row.get(0),
            )
            .expect("数");
        assert_eq!(parts, 2);
        let reasoning: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM message_parts WHERE kind = 'reasoning'",
                [],
                |row| row.get(0),
            )
            .expect("数");
        assert_eq!(reasoning, 1);
    }

    #[test]
    fn unknown_columns_are_reported_not_silently_dropped() {
        let src = tmp("src2.db");
        let dest = tmp("dest2.db");
        seed(&src);
        empty_target(&dest);
        let report = convert(&src, &dest).expect("转换");
        // `extraBlob` 认不出来，要报出来。
        assert!(
            report
                .dropped_columns
                .contains_key("conversations.extraBlob"),
            "丢掉的列：{:?}",
            report.dropped_columns
        );
        // 整张 assistants 表都没导，也要报。
        assert!(
            report
                .dropped_columns
                .keys()
                .any(|key| key.starts_with("assistants")),
            "丢掉的表：{:?}",
            report.dropped_columns
        );
    }

    #[test]
    fn a_database_without_the_expected_tables_is_refused_by_name() {
        let src = tmp("weird.db");
        let dest = tmp("dest3.db");
        let conn = Connection::open(&src).expect("建库");
        conn.execute_batch("CREATE TABLE something (a TEXT);")
            .expect("建表");
        drop(conn);
        empty_target(&dest);

        let probe = probe(&src).expect("探测");
        assert!(!probe.blockers.is_empty());
        // 报错要点名：说清"缺什么"和"找到了哪些表"。
        let text = probe.blockers.join(" ");
        assert!(text.contains("会话表"), "{text}");
        assert!(text.contains("something"), "{text}");
    }
}
