//! 云同步的阶段 1（D614）：把一条会话导成 op 序列、把 op 应用到另一份库。
//!
//! 设计在 `notes/sync-design.md`。这一版**只做库与日志**——不接 FFI、不接界面，
//! 也不在现有的写入口上挂钩子（那只读闸与接管一起做，见设计 §13 阶段 2）。
//!
//! 三条口径：
//!
//! 1. **一行一个 op**（UTF-8 JSON，行尾 `\n`）：append-only 文件天然容忍"写到一半"，
//!    读的时候按行读、遇到半行就停在那儿，下次接着读。
//! 2. **幂等靠 `sync_seen(op_id)`**：应用一条 op 与记下它的 id 在**同一个事务**里。
//! 3. **删除靠墓碑**：`sync_tombstone` 里有的会话，`conv.create` / `unit.append` 一律跳过——
//!    没有它，对方日志里那条 `conv.create` 会把删掉的会话重新推回来。

use std::fs::{self, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::AtomicUnit;
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::repo::StorageError;
use crate::Storage;

/// 共享目录里我们这一层的名字。
pub const SYNC_DIR: &str = "nmoi-sync";
/// 每台设备一条日志，放在 `nmoi-sync/devices/<device_id>.jsonl`。
pub const DEVICES_DIR: &str = "devices";
/// 附件字节按内容寻址放在 `nmoi-sync/blobs/<sha256>`（D622）。
pub const BLOBS_DIR: &str = "blobs";

/// 64 位小写十六进制。名字直接拼进路径，不合法的一律不认。
fn is_blob_name(name: &str) -> bool {
    name.len() == 64 && name.bytes().all(|byte| byte.is_ascii_hexdigit())
}

/// 附件 id 会拼进本地文件名（`<id>.<ext>`），只认 UUID 那种字符集。
fn safe_id(text: &str) -> bool {
    !text.is_empty()
        && text.len() <= 64
        && text
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

/// 把一份字节按内容寻址写进 `nmoi-sync/blobs/<sha256>`（D622）。
///
/// 已存在且大小对得上就不重写；先写 `.part` 再改名，对方读到的要么是完整的一份，要么没有。
pub fn put_blob(shared: &Path, sha256: &str, bytes: &[u8]) -> Result<(), std::io::Error> {
    if !is_blob_name(sha256) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("blob 名不合法：{sha256}"),
        ));
    }
    let dir = shared.join(SYNC_DIR).join(BLOBS_DIR);
    fs::create_dir_all(&dir)?;
    let path = dir.join(sha256);
    if let Ok(meta) = fs::metadata(&path) {
        if meta.is_file() && meta.len() == bytes.len() as u64 {
            return Ok(());
        }
    }
    let tmp = dir.join(format!("{sha256}.part"));
    fs::write(&tmp, bytes)?;
    fs::rename(&tmp, &path)?;
    Ok(())
}

/// 会话行在 op 里的样子（`conversations` 里同步要带的那几列）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ConversationRow {
    pub id: String,
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub device_origin: String,
    pub assistant_id: String,
    pub workspace_id: Option<String>,
    pub model: Option<String>,
}

/// `message_versions` 里的一行（同步带走的那几列）。
///
/// 版本行进不了 `unit_append`（那一条只有 messages + parts），所以单独一条 op 带。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncedVersion {
    pub version_no: i64,
    pub origin_message: String,
    pub tooledit_message: Option<String>,
    pub edited_by_tool: bool,
    pub active_view: String,
    pub created_at: i64,
    pub reasoning: Option<String>,
    pub parts_json: Option<String>,
}

/// 第一版只做这四种（设计 §5）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum OpBody {
    ConvCreate {
        conv: ConversationRow,
    },
    ConvRename {
        session: String,
        title: String,
    },
    UnitAppend {
        session: String,
        unit: AtomicUnit,
    },
    ConvDelete {
        session: String,
    },
    /// 接管（设计 §3 / §8）：把这条会话的写权从 `from` 交给 `to`。
    ///
    /// 两台同时接管时按 `(at, device)` 比大小，大的赢——不是"谁先读到谁赢"，
    /// 那样两台设备算出来的 owner 会不一样（见 `sync_owner` 那张表）。
    Handover {
        session: String,
        from: String,
        to: String,
    },
    /// 一条消息的全部版本行 + 当前第几版（D621）。
    ///
    /// 重试、切版本、改字、删一版都改 `message_versions`，而 `unit_append`
    /// 带不了这几行。整组一起发：行数最多 50，比"增/改/删"三种 op 好对。
    VersionSet {
        session: String,
        message_id: String,
        version_count: i64,
        version_active: i64,
        versions: Vec<SyncedVersion>,
    },
    /// 删掉一个单元（重试换掉旧一轮、删消息）（D621）。
    UnitDelete {
        session: String,
        unit_id: String,
    },
    /// 一条附件（D622）：字节在 `blobs/<sha256>`，op 里只写哈希、大小与元数据。
    ///
    /// 顺序是**先落 blob 再写 op**；应用时 blob 不在或大小对不上直接报「缺字节」，
    /// 不写半条（那条 op 也不会记进 `sync_seen`，下次还会重试）。
    BlobAdd {
        session: String,
        attachment: String,
        message_id: String,
        name: String,
        mime: String,
        kind: String,
        size: i64,
        sha256: String,
        created_at: i64,
    },
}

/// 一条变更。`id` 是幂等键，`device` 是写它的设备。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Op {
    pub id: String,
    pub at: i64,
    pub device: String,
    #[serde(flatten)]
    pub body: OpBody,
}

impl Op {
    pub fn new(device: &str, body: OpBody) -> Self {
        Self {
            id: Uuid::now_v7().to_string(),
            at: crate::validate::now_ms(),
            device: device.to_string(),
            body,
        }
    }

    /// 写成日志里的一行（带行尾 `\n`）。
    pub fn line(&self) -> String {
        let mut text = serde_json::to_string(self).unwrap_or_default();
        text.push('\n');
        text
    }

    /// 从一行（不带行尾也行）读回来。
    pub fn parse(line: &str) -> Result<Self, String> {
        serde_json::from_str(line.trim_end_matches(['\r', '\n'])).map_err(|error| error.to_string())
    }
}

/// 应用一条 op 的结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Applied {
    /// 进去了。
    New,
    /// 这条 op 之前应用过（`sync_seen` 里有）。
    Duplicate,
    /// 没应用，但也不是错：会话已删 / 本地没有这条会话。原因写在里面。
    Skipped(String),
}

/// 一次清理同步缓存的账（D623）。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SweepReport {
    /// 还有人引用的 blob（留着）。
    pub kept: usize,
    /// 没人引用、删掉的 blob。
    pub removed: usize,
    /// 删掉的总字节数。
    pub bytes: u64,
}

/// 一次 `sync_pull` 的账。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PullReport {
    /// 读了几台设备的日志。
    pub files: usize,
    /// 读了几条完整的行。
    pub lines: usize,
    pub applied: usize,
    pub duplicates: usize,
    pub skipped: usize,
    /// 读不懂的行（不是合法 JSON / 不是认识的 op）。跳过并计数，不卡住后面的。
    pub bad: usize,
    /// 停在半行上（对端还在写）。下次从那一行开头接着读。
    pub partial: bool,
    pub notes: Vec<String>,
}

fn tombstoned(conn: &rusqlite::Connection, kind: &str, key: &str) -> Result<bool, StorageError> {
    let found: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM sync_tombstone WHERE kind = ?1 AND key = ?2",
            params![kind, key],
            |row| row.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

/// 这条会话现在归谁写（`conversations.device_origin`）。`None` = 本地没有这条会话。
fn owner_of(conn: &rusqlite::Connection, session: &str) -> Result<Option<String>, StorageError> {
    Ok(conn
        .query_row(
            "SELECT device_origin FROM conversations WHERE id = ?1",
            [session],
            |row| row.get(0),
        )
        .optional()?)
}

/// 目前赢的那一次接管：`(at, by)`。没接管过就是 `(0, "")`。
fn handover_winner(
    conn: &rusqlite::Connection,
    session: &str,
) -> Result<(i64, String), StorageError> {
    let found: Option<(i64, String)> = conn
        .query_row(
            "SELECT at, by FROM sync_owner WHERE session = ?1",
            [session],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    Ok(found.unwrap_or((0, String::new())))
}

fn not_writer(owner: &str) -> Applied {
    Applied::Skipped(format!("不是这条会话的写者（归 {owner} 写）"))
}

/// 把一版的内容铺回消息上（正文 + 思考；`parts_json` 是普通块清单时连块一起换）。
///
/// 整轮快照（`{"turn":[…]}`）不在这里展开：那要把这一轮的消息删了重排，
/// 而 `unit_append` 已经把消息带过来了。这里只保证"当前显示的那一版"对得上。
fn apply_version_content(
    tx: &rusqlite::Transaction<'_>,
    message: &str,
    row: &SyncedVersion,
) -> Result<(), StorageError> {
    if let Some(json) = row.parts_json.as_deref() {
        let is_list = matches!(
            serde_json::from_str::<serde_json::Value>(json),
            Ok(serde_json::Value::Array(_))
        );
        if is_list {
            let parts = crate::parts::restore(json)?;
            crate::parts::write_part_list(tx, message, &parts)?;
        }
    }
    let effective = if row.edited_by_tool {
        row.active_view.as_str()
    } else {
        "raw"
    };
    let text = match effective {
        "edited" => row
            .tooledit_message
            .clone()
            .unwrap_or_else(|| row.origin_message.clone()),
        _ => row.origin_message.clone(),
    };
    crate::parts::set_part_text(tx, message, "text", &text)?;
    crate::parts::set_part_text(
        tx,
        message,
        "reasoning",
        row.reasoning.as_deref().unwrap_or_default(),
    )?;
    Ok(())
}

fn session_of(text: &str) -> Result<SessionId, StorageError> {
    text.parse::<SessionId>()
        .map_err(|_| StorageError::Inconsistent(format!("会话 id 不合法: {text}")))
}

/// 应用一条 op。**一个事务**：整条进去或整条没进去。
pub(crate) fn apply_op(
    conn: &mut rusqlite::Connection,
    root: &Path,
    shared: Option<&Path>,
    op: &Op,
) -> Result<Applied, StorageError> {
    let tx = conn.transaction()?;
    let seen: Option<String> = tx
        .query_row(
            "SELECT op_id FROM sync_seen WHERE op_id = ?1",
            [&op.id],
            |row| row.get(0),
        )
        .optional()?;
    if seen.is_some() {
        return Ok(Applied::Duplicate);
    }

    let outcome = match &op.body {
        OpBody::ConvCreate { conv } => {
            if tombstoned(&tx, "conv", &conv.id)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                tx.execute(
                    "INSERT OR IGNORE INTO conversations(
                         id, title, created_at, updated_at, schema_version, device_origin,
                         assistant_id, workspace_id, model)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                    params![
                        conv.id,
                        conv.title,
                        conv.created_at,
                        conv.updated_at,
                        crate::migrate::SCHEMA_VERSION,
                        conv.device_origin,
                        conv.assistant_id,
                        conv.workspace_id,
                        conv.model,
                    ],
                )?;
                Applied::New
            }
        }
        OpBody::ConvRename { session, title } => {
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                match owner_of(&tx, session)? {
                    None => Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string()),
                    Some(owner) if owner != op.device => not_writer(&owner),
                    Some(_) => {
                        tx.execute(
                            "UPDATE conversations SET title = ?1 WHERE id = ?2",
                            params![title, session],
                        )?;
                        Applied::New
                    }
                }
            }
        }
        OpBody::UnitAppend { session, unit } => {
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                let target = session_of(session)?;
                if unit.id.session() != target {
                    return Err(StorageError::Inconsistent(format!(
                        "单元 {} 不属于会话 {session}",
                        unit.id
                    )));
                }
                let owner = owner_of(&tx, session)?;
                if owner
                    .as_deref()
                    .is_some_and(|owner| owner != op.device.as_str())
                {
                    not_writer(owner.as_deref().unwrap_or_default())
                } else if owner.is_none() {
                    Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string())
                } else {
                    unit.validate()?;
                    crate::repo::insert_unit_rows(&tx, target, unit)?;
                    tx.execute(
                        "UPDATE conversations SET updated_at = ?1 WHERE id = ?2",
                        params![op.at, session],
                    )?;
                    Applied::New
                }
            }
        }
        OpBody::ConvDelete { session } => match owner_of(&tx, session)? {
            Some(owner) if owner != op.device => not_writer(&owner),
            _ => {
                let target = session_of(session)?;
                let removed = crate::repo::delete_conversation_rows(&tx, target)?;
                tx.execute(
                    "INSERT INTO sync_tombstone(kind, key, at, device) VALUES ('conv', ?1, ?2, ?3)
                     ON CONFLICT(kind, key) DO UPDATE SET at = excluded.at, device = excluded.device",
                    params![session, op.at, op.device],
                )?;
                if removed {
                    Applied::New
                } else {
                    Applied::Skipped("本地本来就没有这条会话（只记墓碑）".to_string())
                }
            }
        },
        OpBody::Handover { session, to, .. } => {
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else if owner_of(&tx, session)?.is_none() {
                Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string())
            } else {
                // 只比 `(at, device)`，**不看当前写者**：看了就不收敛——
                // 先应用 X 再应用 Y 与反过来，两台设备会算出不同的 owner。
                // `from` 只是给人看的（界面上那句"谁把会话交给了谁"），不参与判定。
                let (last_at, last_by) = handover_winner(&tx, session)?;
                if (op.at, op.device.as_str()) <= (last_at, last_by.as_str()) {
                    Applied::Skipped("更晚的一次接管已经生效".to_string())
                } else {
                    tx.execute(
                        "UPDATE conversations SET device_origin = ?1 WHERE id = ?2",
                        params![to, session],
                    )?;
                    tx.execute(
                        "INSERT INTO sync_owner(session, device, at, by)
                         VALUES (?1, ?2, ?3, ?4)
                         ON CONFLICT(session) DO UPDATE SET device = excluded.device,
                             at = excluded.at, by = excluded.by",
                        params![session, to, op.at, op.device],
                    )?;
                    Applied::New
                }
            }
        }
        OpBody::VersionSet {
            session,
            message_id,
            version_count,
            version_active,
            versions,
        } => {
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                match owner_of(&tx, session)? {
                    None => Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string()),
                    Some(owner) if owner != op.device => not_writer(&owner),
                    Some(_) => {
                        let exists: Option<i64> = tx
                            .query_row(
                                "SELECT 1 FROM messages WHERE id = ?1 AND conv_id = ?2",
                                params![message_id, session],
                                |row| row.get(0),
                            )
                            .optional()?;
                        if exists.is_none() {
                            Applied::Skipped("本地没有这条消息（unit.append 还没到）".to_string())
                        } else {
                            tx.execute(
                                "DELETE FROM message_versions WHERE message_id = ?1",
                                [message_id],
                            )?;
                            for row in versions {
                                tx.execute(
                                    "INSERT INTO message_versions(
                                         message_id, version_no, origin_message, tooledit_message,
                                         edited_by_tool, active_view, created_at, reasoning,
                                         parts_json)
                                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                                    params![
                                        message_id,
                                        row.version_no,
                                        row.origin_message,
                                        row.tooledit_message,
                                        if row.edited_by_tool { 1 } else { 0 },
                                        row.active_view,
                                        row.created_at,
                                        row.reasoning,
                                        row.parts_json,
                                    ],
                                )?;
                            }
                            tx.execute(
                                "UPDATE messages SET version_count = ?1, version_active = ?2
                                  WHERE id = ?3",
                                params![version_count, version_active, message_id],
                            )?;
                            if let Some(row) = versions
                                .iter()
                                .find(|row| row.version_no == *version_active)
                            {
                                apply_version_content(&tx, message_id, row)?;
                            }
                            Applied::New
                        }
                    }
                }
            }
        }
        OpBody::UnitDelete { session, unit_id } => {
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                match owner_of(&tx, session)? {
                    None => Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string()),
                    Some(owner) if owner != op.device => not_writer(&owner),
                    Some(_) => {
                        let removed = tx.execute(
                            "DELETE FROM messages WHERE conv_id = ?1 AND unit_id = ?2",
                            params![session, unit_id],
                        )?;
                        if removed > 0 {
                            Applied::New
                        } else {
                            Applied::Skipped("本地没有这个单元（已经被换掉了）".to_string())
                        }
                    }
                }
            }
        }
        OpBody::BlobAdd {
            session,
            attachment,
            message_id,
            name,
            mime,
            kind,
            size,
            sha256,
            created_at,
        } => {
            let id = attachment;
            if tombstoned(&tx, "conv", session)? {
                Applied::Skipped("这条会话已经被删过（墓碑）".to_string())
            } else {
                match owner_of(&tx, session)? {
                    None => Applied::Skipped("本地没有这条会话（conv.create 还没到）".to_string()),
                    Some(owner) if owner != op.device => not_writer(&owner),
                    Some(_) => {
                        let has_message: Option<i64> = tx
                            .query_row(
                                "SELECT 1 FROM messages WHERE id = ?1 AND conv_id = ?2",
                                params![message_id, session],
                                |row| row.get(0),
                            )
                            .optional()?;
                        let present: Option<i64> = tx
                            .query_row("SELECT 1 FROM attachments WHERE id = ?1", [id], |row| {
                                row.get(0)
                            })
                            .optional()?;
                        if has_message.is_none() {
                            Applied::Skipped("本地没有这条消息（unit.append 还没到）".to_string())
                        } else if present.is_some() {
                            Applied::Skipped("本地已经有这条附件".to_string())
                        } else if !safe_id(id) {
                            return Err(StorageError::Inconsistent(format!(
                                "附件 id 不合法：{id}"
                            )));
                        } else if !is_blob_name(sha256) {
                            return Err(StorageError::Inconsistent(format!(
                                "附件 {id} 的 sha256 不合法：{sha256}"
                            )));
                        } else {
                            let Some(shared) = shared else {
                                return Err(StorageError::Inconsistent(format!(
                                    "缺字节：同步目录没设，读不到附件 {id} 的字节"
                                )));
                            };
                            let blob = shared.join(SYNC_DIR).join(BLOBS_DIR).join(sha256);
                            let found = fs::metadata(&blob)
                                .ok()
                                .filter(|meta| meta.is_file() && meta.len() == *size as u64);
                            if found.is_none() {
                                return Err(StorageError::Inconsistent(format!(
                                    "缺字节：blob {sha256} 不在或大小对不上（要 {size} 字节）"
                                )));
                            }
                            let bytes = fs::read(&blob)?;
                            let target = session_of(session)?;
                            let file = if kind == "file" {
                                let dir = crate::repo::chat_dir_at(root, target)
                                    .join(crate::repo::CHAT_ATTACHMENTS_DIR);
                                fs::create_dir_all(&dir)?;
                                let short = &id[id.len().saturating_sub(8)..];
                                dir.join(format!(
                                    "{short}-{}",
                                    crate::repo::sanitize_file_name(name)
                                ))
                            } else {
                                let dir = Storage::attachment_dir_at(root, target);
                                fs::create_dir_all(&dir)?;
                                dir.join(format!("{id}.{}", crate::repo::extension_for(mime)))
                            };
                            fs::write(&file, bytes)?;
                            let path = file.to_string_lossy().to_string();
                            tx.execute(
                                "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes,
                                                     path, size, created_at, kind)
                                 VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7, ?8, ?9)",
                                params![
                                    id,
                                    session,
                                    message_id,
                                    name,
                                    mime,
                                    path,
                                    size,
                                    created_at,
                                    kind
                                ],
                            )?;
                            Applied::New
                        }
                    }
                }
            }
        }
    };

    tx.execute(
        "INSERT INTO sync_seen(op_id, at) VALUES (?1, ?2)",
        params![op.id, op.at],
    )?;
    tx.commit()?;
    Ok(outcome)
}

/// 把 op 追加进这台设备的日志（`<共享目录>/nmoi-sync/devices/<device>.jsonl`）。
///
/// 返回写了几行。**先落文件再返回**：调用方拿到 `Ok` 才能认为"对方读得到"。
pub fn append_ops(shared: &Path, device: &str, ops: &[Op]) -> Result<usize, std::io::Error> {
    if ops.is_empty() {
        return Ok(0);
    }
    let dir = shared.join(SYNC_DIR).join(DEVICES_DIR);
    fs::create_dir_all(&dir)?;
    let path = dir.join(format!("{device}.jsonl"));
    let mut file = OpenOptions::new().create(true).append(true).open(path)?;
    let mut written = 0;
    for op in ops {
        file.write_all(op.line().as_bytes())?;
        written += 1;
    }
    file.flush()?;
    // 断电之后"半行"比没有更糟：对方会读到一条读不懂的完整行。
    let _ = file.sync_all();
    Ok(written)
}

impl Storage {
    /// 把一条会话整份导成 op 序列（`conv.create` + 每个单元一条 `unit.append`）。
    ///
    /// 这是"播种"：首次同步、补传时用。顺序按 `seq`，`conv.create` 在最前。
    pub fn sync_seed(&self, session: SessionId) -> Result<Vec<Op>, StorageError> {
        let conv = self.sync_conversation_row(session)?;
        let mut ops = vec![Op::new(&self.device, OpBody::ConvCreate { conv })];
        for unit in self.load_units(session)? {
            ops.push(Op::new(
                &self.device,
                OpBody::UnitAppend {
                    session: session.to_string(),
                    unit: unit.clone(),
                },
            ));
            // 版本行跟着单元走（D621）：播种也要把它们带上，不然同步之前就有的
            // `n/n` 到对面就没了。
            for message in &unit.messages {
                if let Some(op) = self.sync_version_op(&message.id)? {
                    ops.push(op);
                }
            }
        }
        Ok(ops)
    }

    /// 一条消息的版本现状（全部版本行 + 当前第几版）打包成一条 op（D621）。
    ///
    /// 没有版本行的消息返回 `None`：空 op 会把对方手里已有的版本抹掉，不能发。
    pub fn sync_version_op(&self, message: &MessageId) -> Result<Option<Op>, StorageError> {
        let id = message.to_string();
        let (count, active): (i64, i64) = self.conn.query_row(
            "SELECT version_count, version_active FROM messages WHERE id = ?1",
            [&id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        if count <= 0 {
            return Ok(None);
        }
        let mut stmt = self.conn.prepare(
            "SELECT version_no, origin_message, tooledit_message, edited_by_tool, active_view,
                    created_at, reasoning, parts_json
               FROM message_versions WHERE message_id = ?1 ORDER BY version_no",
        )?;
        let rows = stmt.query_map([&id], |row| {
            Ok(SyncedVersion {
                version_no: row.get(0)?,
                origin_message: row.get(1)?,
                tooledit_message: row.get(2)?,
                edited_by_tool: row.get::<_, i64>(3)? != 0,
                active_view: row.get(4)?,
                created_at: row.get(5)?,
                reasoning: row.get(6)?,
                parts_json: row.get(7)?,
            })
        })?;
        let versions = rows.collect::<Result<Vec<_>, _>>()?;
        if versions.is_empty() {
            return Ok(None);
        }
        Ok(Some(Op::new(
            &self.device,
            OpBody::VersionSet {
                session: message.session().to_string(),
                message_id: id,
                version_count: count,
                version_active: active,
                versions,
            },
        )))
    }

    /// 把这条消息的版本现状发进日志（没开同步目录就什么都不做）。
    pub(crate) fn emit_version_op(&self, message: &MessageId) {
        if self.sync_dir.is_none() {
            return;
        }
        if let Ok(Some(op)) = self.sync_version_op(message) {
            self.emit_op(op);
        }
    }

    /// 附件要同步时：**先落 blob，再发一条 `blob_add`**（D622）。
    ///
    /// blob 写不进去就不发 op——反过来对方会先看到一条指向不存在字节的 op。
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn emit_blob_add(
        &self,
        session: SessionId,
        id: &str,
        message: &MessageId,
        name: &str,
        mime: &str,
        kind: &str,
        size: i64,
        created_at: i64,
        bytes: &[u8],
    ) {
        let Some(dir) = &self.sync_dir else {
            return;
        };
        let sha256 = crate::repo::sha256_hex_bytes(bytes);
        if put_blob(dir, &sha256, bytes).is_err() {
            return;
        }
        self.emit_op(Op::new(
            &self.device,
            OpBody::BlobAdd {
                session: session.to_string(),
                attachment: id.to_string(),
                message_id: message.to_string(),
                name: name.to_string(),
                mime: mime.to_string(),
                kind: kind.to_string(),
                size,
                sha256,
                created_at,
            },
        ));
    }

    /// 把一条会话的附件整份导进共享目录（播种用，D622）：blob 先落，再写 op。
    fn sync_export_attachments(
        &self,
        shared: &Path,
        session: SessionId,
    ) -> Result<usize, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, message_id, COALESCE(name, ''), mime, kind, size, created_at, path
               FROM attachments WHERE conv_id = ?1 ORDER BY created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([session.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, i64>(5)?,
                row.get::<_, i64>(6)?,
                row.get::<_, Option<String>>(7)?,
            ))
        })?;
        let mut ops = Vec::new();
        for row in rows {
            let (id, message_id, name, mime, kind, size, created_at, path) = row?;
            let Some(path) = path else { continue };
            let Ok(bytes) = fs::read(&path) else {
                // 盘上那份没了：跳过，别写一条指向不存在字节的 op。
                continue;
            };
            let sha256 = crate::repo::sha256_hex_bytes(&bytes);
            put_blob(shared, &sha256, &bytes)?;
            ops.push(Op::new(
                &self.device,
                OpBody::BlobAdd {
                    session: session.to_string(),
                    attachment: id,
                    message_id,
                    name,
                    mime,
                    kind,
                    size,
                    sha256,
                    created_at,
                },
            ));
        }
        if ops.is_empty() {
            return Ok(0);
        }
        Ok(append_ops(shared, &self.device, &ops)?)
    }

    /// 改名的 op。调用方负责落本地（这一版不挂钩子）。
    pub fn sync_rename_op(&self, session: SessionId, title: &str) -> Op {
        Op::new(
            &self.device,
            OpBody::ConvRename {
                session: session.to_string(),
                title: title.to_string(),
            },
        )
    }

    /// 删除的 op。调用方负责落本地（这一版不挂钩子）。
    pub fn sync_delete_op(&self, session: SessionId) -> Op {
        Op::new(
            &self.device,
            OpBody::ConvDelete {
                session: session.to_string(),
            },
        )
    }

    /// 接管的 op（D615）：把这条会话的写权交给 `to`。
    ///
    /// `from` 取**库里此刻的 owner**，不是调用方说的——两边说法不一致时，
    /// 应用方按 `from` 对不上直接跳过（那说明有人先接管了）。
    pub fn sync_handover_op(&self, session: SessionId, to: &str) -> Result<Op, StorageError> {
        let owner = owner_of(&self.conn, &session.to_string())?
            .ok_or_else(|| StorageError::Inconsistent(format!("会话 {session} 不存在")))?;
        Ok(Op::new(
            &self.device,
            OpBody::Handover {
                session: session.to_string(),
                from: owner,
                to: to.to_string(),
            },
        ))
    }

    /// 同步日志写到哪个共享目录（D616）。`None` = 不写日志。
    ///
    /// 与 [`Storage::set_sync_on`] 是两个旋钮：那个管"能不能写别人的会话"（只读闸），
    /// 这个管"写完之后要不要记进日志"。真机上两个一起开。
    pub fn set_sync_dir(&mut self, dir: Option<PathBuf>) {
        self.sync_dir = dir;
        crate::remember_sync(&self.path, self.sync_on, self.sync_dir.as_deref());
    }

    /// 把一条 op 追加进自己的日志。**尽力而为**：写不进去不让用户的动作回滚。
    ///
    /// 写失败的那一条不会重试（这一版）——`sync_export_all` 只补"整条会话没导过"的，
    /// 补不了"某一条 op 丢了"。这条边界写在这里，别当成已经可靠。
    pub(crate) fn emit_op(&self, op: Op) {
        let Some(dir) = &self.sync_dir else {
            return;
        };
        let _ = append_ops(dir, &self.device, &[op]);
    }

    /// 把还没导过的会话整份导进日志（D616）：打开同步时，库里已经有的那些会话
    /// 日志里一条都没有，得先补一遍。返回导了几条。
    ///
    /// 导过的记进 `sync_exported`——**只有在 op 真写进日志之后才记**，
    /// 写失败就留空，下次还会再导。
    pub fn sync_export_all(&mut self, shared: &Path) -> Result<usize, StorageError> {
        let sessions: Vec<String> = {
            let mut stmt = self.conn.prepare(
                "SELECT id FROM conversations
                  WHERE id NOT IN (SELECT session FROM sync_exported)
                  ORDER BY created_at ASC",
            )?;
            let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        let mut exported = 0usize;
        for text in sessions {
            let Ok(session) = text.parse::<SessionId>() else {
                continue;
            };
            let ops = self.sync_seed(session)?;
            append_ops(shared, &self.device, &ops)?;
            self.sync_export_attachments(shared, session)?;
            self.conn.execute(
                "INSERT INTO sync_exported(session, at) VALUES (?1, ?2)
                 ON CONFLICT(session) DO UPDATE SET at = excluded.at",
                params![text, crate::validate::now_ms()],
            )?;
            exported += 1;
        }
        Ok(exported)
    }

    /// 清掉共享目录里没人引用的 blob（D623）。
    ///
    /// 引用有两处：本机 `attachments` 盘上那几份（现算 sha256），以及**所有设备的日志**里
    /// `blob_add` 的 `sha256`——别的设备还没拉到的 op 也算引用。
    /// 只删 `blobs/` 里名字合法的普通文件；`.part` 是别人正在写的临时文件，不碰。
    pub fn sync_sweep_blobs(&self, shared: &Path) -> Result<SweepReport, StorageError> {
        let mut referenced: std::collections::BTreeSet<String> = std::collections::BTreeSet::new();
        {
            let mut stmt = self
                .conn
                .prepare("SELECT path FROM attachments WHERE path IS NOT NULL")?;
            let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
            for row in rows {
                let path = row?;
                if let Ok(bytes) = fs::read(&path) {
                    referenced.insert(crate::repo::sha256_hex_bytes(&bytes));
                }
            }
        }
        let devices = shared.join(SYNC_DIR).join(DEVICES_DIR);
        if let Ok(entries) = fs::read_dir(devices) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.extension().and_then(|ext| ext.to_str()) != Some("jsonl") {
                    continue;
                }
                let Ok(text) = fs::read_to_string(&path) else {
                    continue;
                };
                for line in text.lines() {
                    if let Ok(op) = Op::parse(line) {
                        if let OpBody::BlobAdd { sha256, .. } = &op.body {
                            referenced.insert(sha256.clone());
                        }
                    }
                }
            }
        }
        let mut report = SweepReport::default();
        let blobs = shared.join(SYNC_DIR).join(BLOBS_DIR);
        let entries = match fs::read_dir(blobs) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(report),
            Err(error) => return Err(StorageError::Io(error)),
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
                continue;
            };
            if !is_blob_name(name) {
                continue;
            }
            if referenced.contains(name) {
                report.kept += 1;
                continue;
            }
            let size = fs::metadata(&path).map(|meta| meta.len()).unwrap_or(0);
            if fs::remove_file(&path).is_ok() {
                report.removed += 1;
                report.bytes += size;
            }
        }
        Ok(report)
    }

    /// 这条会话现在归谁写（`conversations.device_origin`）。`None` = 本地没有这条会话。
    pub fn conversation_owner(&self, session: SessionId) -> Result<Option<String>, StorageError> {
        owner_of(&self.conn, &session.to_string())
    }

    /// 现在写到哪个共享目录（`None` = 不写日志）。
    pub fn sync_dir(&self) -> Option<&Path> {
        self.sync_dir.as_deref()
    }

    /// 同步页要的两个数：`(已导出会话数, 会话总数)`。
    ///
    /// 差就是"还没导过的"——界面上写「还有 N 条没导出」，不写"同步中"这种看不出进度的词。
    pub fn sync_summary(&self) -> Result<(usize, usize), StorageError> {
        let exported: i64 =
            self.conn
                .query_row("SELECT COUNT(*) FROM sync_exported", [], |row| row.get(0))?;
        let total: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM conversations", [], |row| row.get(0))?;
        Ok((exported.max(0) as usize, total.max(0) as usize))
    }

    /// 开/关同步（D615）。开着的时候，**不是自己写的会话一律拒写**（只读闸）。
    ///
    /// 默认关：现有的一百多条单测都是"建会话时 device 写成一个字面量、库自己的
    /// device_id 是 UUID"，闸一开就全红。真机上由同步页在打开同步时调它。
    pub fn set_sync_on(&mut self, on: bool) {
        self.sync_on = on;
        crate::remember_sync(&self.path, self.sync_on, self.sync_dir.as_deref());
    }

    pub fn sync_on(&self) -> bool {
        self.sync_on
    }

    /// 只读闸（D615）：同步开着时，不是自己写的会话不许改。
    ///
    /// 错误里**点名归谁写**——"改不了"三个字对用户没有用，他要的是"那我去哪台机器上改"。
    pub(crate) fn ensure_writable(&self, session: SessionId) -> Result<(), StorageError> {
        if !self.sync_on {
            return Ok(());
        }
        match owner_of(&self.conn, &session.to_string())? {
            Some(owner) if owner != self.device => Err(StorageError::Inconsistent(format!(
                "这条会话归 {owner} 写：接管之后才能改"
            ))),
            _ => Ok(()),
        }
    }

    /// 应用一行（日志里的一行 JSON）。
    pub fn sync_apply_line(&mut self, line: &str) -> Result<Applied, StorageError> {
        let op = Op::parse(line).map_err(StorageError::Inconsistent)?;
        let root = self.data_root();
        let shared = self.sync_dir.clone();
        apply_op(&mut self.conn, &root, shared.as_deref(), &op)
    }

    /// 读共享目录里**别的设备**的日志，从上次的位置接着读。
    ///
    /// 每条 op 一个事务；水位（`sync_peer.offset`）在读完那台设备的日志之后才写——
    /// 中途崩了会重读，靠 `sync_seen` 挡重复。
    pub fn sync_pull(&mut self, shared: &Path) -> Result<PullReport, StorageError> {
        let devices = shared.join(SYNC_DIR).join(DEVICES_DIR);
        let root = self.data_root();
        let mut report = PullReport::default();
        let entries = match fs::read_dir(devices) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(report),
            Err(error) => return Err(StorageError::Io(error)),
        };
        let mut files: Vec<PathBuf> = entries
            .filter_map(|entry| entry.ok().map(|entry| entry.path()))
            .collect();
        files.sort();
        for path in files {
            if path.extension().and_then(|ext| ext.to_str()) != Some("jsonl") {
                continue;
            }
            let peer = path
                .file_stem()
                .and_then(|stem| stem.to_str())
                .unwrap_or("")
                .to_string();
            if peer.is_empty() || peer == self.device {
                continue;
            }
            report.files += 1;
            let saved = self.sync_peer_offset(&peer)?;
            let mut file = fs::File::open(&path)?;
            let len = file.metadata()?.len();
            let start = if len < saved {
                report
                    .notes
                    .push(format!("{peer} 的日志变短了（{len} < {saved}），从头读"));
                0
            } else {
                saved
            };
            file.seek(SeekFrom::Start(start))?;
            let mut buf = Vec::new();
            file.read_to_end(&mut buf)?;

            let mut cursor = 0usize;
            while let Some(offset) = buf[cursor..].iter().position(|byte| *byte == b'\n') {
                let end = cursor + offset;
                let raw = &buf[cursor..end];
                cursor = end + 1;
                report.lines += 1;
                let line = match std::str::from_utf8(raw) {
                    Ok(text) => text,
                    Err(_) => {
                        report.bad += 1;
                        report.notes.push(format!("{peer} 有一行不是 UTF-8，跳过"));
                        continue;
                    }
                };
                match Op::parse(line) {
                    Ok(op) => match apply_op(&mut self.conn, &root, Some(shared), &op)? {
                        Applied::New => report.applied += 1,
                        Applied::Duplicate => report.duplicates += 1,
                        Applied::Skipped(reason) => {
                            report.skipped += 1;
                            report.notes.push(format!("跳过：{reason}"));
                        }
                    },
                    Err(error) => {
                        report.bad += 1;
                        report.notes.push(format!("{peer} 有一行读不懂：{error}"));
                    }
                }
            }
            if cursor < buf.len() {
                report.partial = true;
                report.notes.push(format!("{peer} 末尾有半行，留着下次读"));
            }
            self.sync_set_peer_offset(&peer, start + cursor as u64)?;
        }
        Ok(report)
    }

    pub(crate) fn sync_conversation_row(
        &self,
        session: SessionId,
    ) -> Result<ConversationRow, StorageError> {
        self.conn
            .query_row(
                "SELECT id, title, created_at, updated_at, device_origin, assistant_id,
                        workspace_id, model
                   FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| {
                    Ok(ConversationRow {
                        id: row.get(0)?,
                        title: row.get(1)?,
                        created_at: row.get(2)?,
                        updated_at: row.get(3)?,
                        device_origin: row.get(4)?,
                        assistant_id: row.get(5)?,
                        workspace_id: row.get(6)?,
                        model: row.get(7)?,
                    })
                },
            )
            .optional()?
            .ok_or_else(|| StorageError::Inconsistent(format!("会话 {session} 不存在")))
    }

    fn sync_peer_offset(&self, peer: &str) -> Result<u64, StorageError> {
        let offset: Option<i64> = self
            .conn
            .query_row(
                "SELECT offset FROM sync_peer WHERE device = ?1",
                [peer],
                |row| row.get(0),
            )
            .optional()?;
        Ok(offset.unwrap_or(0).max(0) as u64)
    }

    fn sync_set_peer_offset(&self, peer: &str, offset: u64) -> Result<(), StorageError> {
        self.conn.execute(
            "INSERT INTO sync_peer(device, offset, updated_at) VALUES (?1, ?2, ?3)
             ON CONFLICT(device) DO UPDATE SET offset = excluded.offset,
                                               updated_at = excluded.updated_at",
            params![peer, offset as i64, crate::validate::now_ms()],
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::ids::MessageId;
    use nmoi_core::message::{Message, Role};
    use nmoi_core::source::SourceTag;

    fn open(path: &Path) -> Storage {
        match Storage::open(path).expect("open 不应失败") {
            crate::OpenOutcome::Ready(storage) => storage,
            crate::OpenOutcome::Blocked(blocked) => {
                panic!("被拦下了：{:?}", blocked.report().issues)
            }
        }
    }

    fn unit(session: SessionId, seq: u64, text: &str) -> AtomicUnit {
        let message = Message::text(
            MessageId::new(session, seq),
            Role::User,
            SourceTag::History,
            text,
            3,
            1_700_000_000_000 + seq as i64,
            LogicalClock::new(seq),
        );
        AtomicUnit::turn(message).unwrap()
    }

    struct Pair {
        shared: tempfile::TempDir,
        _dir_a: tempfile::TempDir,
        _dir_b: tempfile::TempDir,
        a: Storage,
        b: Storage,
        session: SessionId,
    }

    fn seeded() -> Pair {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let b = open(&dir_b.path().join("b.db"));
        let device = a.device_id().to_string();
        let session = a.create_conversation("同步", &device, "default").unwrap();
        a.append_unit(session, &unit(session, 1, "第一条")).unwrap();
        a.append_unit(session, &unit(session, 2, "第二条")).unwrap();
        Pair {
            shared,
            _dir_a: dir_a,
            _dir_b: dir_b,
            a,
            b,
            session,
        }
    }

    #[test]
    fn a_session_seeded_from_a_lands_in_b_with_the_same_units() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        let ops = a.sync_seed(session).unwrap();
        assert_eq!(ops.len(), 3, "conv.create + 两个单元");
        assert_eq!(append_ops(shared.path(), a.device_id(), &ops).unwrap(), 3);

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 3, "{report:?}");
        assert_eq!(report.duplicates, 0);
        assert_eq!(report.bad, 0);
        assert!(!report.partial);

        assert_eq!(
            b.load_units(session).unwrap(),
            a.load_units(session).unwrap(),
            "单元逐字段一致（含 seq 与 logical_clock）"
        );
        // 再拉一次：水位已经到头，一行都不重读。
        let again = b.sync_pull(shared.path()).unwrap();
        assert_eq!(again.lines, 0, "{again:?}");
        assert_eq!(again.applied, 0);
    }

    #[test]
    fn the_same_op_twice_is_a_duplicate_not_a_second_write() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        let ops = a.sync_seed(session).unwrap();
        append_ops(shared.path(), a.device_id(), &ops).unwrap();
        b.sync_pull(shared.path()).unwrap();
        let before = b.load_units(session).unwrap().len();

        // 把水位抹掉，等于"日志被重建过"：重读同一批 op。
        b.conn.execute("DELETE FROM sync_peer", []).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.duplicates, 3, "{report:?}");
        assert_eq!(report.applied, 0);
        assert_eq!(b.load_units(session).unwrap().len(), before);
    }

    #[test]
    fn a_half_written_line_waits_for_the_rest() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        let ops = a.sync_seed(session).unwrap();
        let first = ops[0].line();
        let second = ops[1].line();
        // 切在字符边界上：JSON 里有中文，按字节折半会切在 UTF-8 中间。
        let cut = second
            .char_indices()
            .map(|(index, _)| index)
            .find(|index| *index > second.len() / 2)
            .unwrap_or(second.len());
        let (head, tail) = second.split_at(cut);

        // 先写第一条完整的 + 第二条的前半截（没有换行）。
        let dir = shared.path().join(SYNC_DIR).join(DEVICES_DIR);
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join(format!("{}.jsonl", a.device_id()));
        fs::write(&path, format!("{first}{head}")).unwrap();

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert!(report.partial, "末尾那半行要认出来：{report:?}");
        assert_eq!(b.load_units(session).unwrap().len(), 0, "半个单元不算数");

        // 把剩下那半截补上，再拉一次：只进第二条。
        let mut file = OpenOptions::new().append(true).open(&path).unwrap();
        file.write_all(tail.as_bytes()).unwrap();
        file.flush().unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert_eq!(report.duplicates, 0);
        assert!(!report.partial);
        assert_eq!(
            b.load_units(session).unwrap().len(),
            1,
            "补上的那一条进来了"
        );
    }

    #[test]
    fn a_deleted_session_stays_deleted_even_if_the_other_side_pushes_it_again() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            mut a,
            mut b,
            session,
        } = seeded();
        let ops = a.sync_seed(session).unwrap();
        append_ops(shared.path(), a.device_id(), &ops).unwrap();
        b.sync_pull(shared.path()).unwrap();
        assert_eq!(b.load_units(session).unwrap().len(), 2);

        // A 删掉它，并把删除写进日志。
        let delete = a.sync_delete_op(session);
        assert!(a.delete_conversation(session).unwrap());
        append_ops(shared.path(), a.device_id(), &[delete]).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert!(!b.conversation_exists(session).unwrap(), "B 那边也删了");
        let tomb: i64 = b
            .conn
            .query_row(
                "SELECT COUNT(*) FROM sync_tombstone WHERE kind = 'conv' AND key = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(tomb, 1, "墓碑要留着");

        // 对方再推一遍（新的 op id）：一律跳过，会话不回来。
        let again = a.sync_seed(session).ok();
        assert!(again.is_none(), "A 那边也没了，导不出来");
        let replay: Vec<Op> = ops
            .iter()
            .map(|op| Op::new(a.device_id(), op.body.clone()))
            .collect();
        append_ops(shared.path(), a.device_id(), &replay).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 0, "{report:?}");
        assert_eq!(report.skipped, 3, "{report:?}");
        assert!(!b.conversation_exists(session).unwrap());
    }

    #[test]
    fn a_rename_op_changes_the_title_on_the_other_side() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        append_ops(shared.path(), a.device_id(), &a.sync_seed(session).unwrap()).unwrap();
        b.sync_pull(shared.path()).unwrap();

        let rename = a.sync_rename_op(session, "改过的标题");
        append_ops(shared.path(), a.device_id(), &[rename]).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        let title: String = b
            .conn
            .query_row(
                "SELECT title FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(title, "改过的标题");
    }

    #[test]
    fn an_unreadable_line_is_counted_and_does_not_block_the_rest() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        let ops = a.sync_seed(session).unwrap();
        let dir = shared.path().join(SYNC_DIR).join(DEVICES_DIR);
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join(format!("{}.jsonl", a.device_id()));
        let mut text = String::from("这不是 JSON\n");
        for op in &ops {
            text.push_str(&op.line());
        }
        fs::write(path, text).unwrap();

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.bad, 1, "{report:?}");
        assert_eq!(report.applied, 3, "坏行后面的照样应用");
        assert_eq!(b.load_units(session).unwrap().len(), 2);
    }

    #[test]
    fn a_non_owner_cannot_write_once_sync_is_on() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        append_ops(shared.path(), a.device_id(), &a.sync_seed(session).unwrap()).unwrap();
        b.sync_pull(shared.path()).unwrap();
        b.set_sync_on(true);

        let error = b
            .append_unit(session, &unit(session, 3, "越权"))
            .expect_err("不是自己写的会话应当拒写");
        assert!(error.to_string().contains('归'), "{error}");
        assert!(
            error.to_string().contains(a.device_id()),
            "要点名归谁写：{error}"
        );
        assert!(b.rename_conversation(session, "改名").is_err());
        assert!(b.delete_conversation(session).is_err());

        // 接管之后就能写了
        let handover = a.sync_handover_op(session, b.device_id()).unwrap();
        append_ops(shared.path(), a.device_id(), &[handover]).unwrap();
        b.sync_pull(shared.path()).unwrap();
        b.append_unit(session, &unit(session, 3, "接管之后"))
            .unwrap();
        assert_eq!(b.load_units(session).unwrap().len(), 3);
    }

    #[test]
    fn the_old_owner_ops_are_skipped_after_a_handover() {
        let Pair {
            shared,
            _dir_a,
            _dir_b,
            a,
            mut b,
            session,
        } = seeded();
        append_ops(shared.path(), a.device_id(), &a.sync_seed(session).unwrap()).unwrap();
        b.sync_pull(shared.path()).unwrap();

        let handover = a.sync_handover_op(session, b.device_id()).unwrap();
        append_ops(shared.path(), a.device_id(), &[handover]).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");

        // A 离线期间又写了一条（它还不知道自己被接管了）
        let late = Op::new(
            a.device_id(),
            OpBody::UnitAppend {
                session: session.to_string(),
                unit: unit(session, 3, "旧写者离线时写的"),
            },
        );
        append_ops(shared.path(), a.device_id(), &[late]).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 0, "{report:?}");
        assert_eq!(report.skipped, 1, "{report:?}");
        assert_eq!(b.load_units(session).unwrap().len(), 2);
    }

    #[test]
    fn two_handovers_resolve_to_the_same_winner_in_either_order() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        let device_a = a.device_id().to_string();
        let session = a.create_conversation("抢", &device_a, "default").unwrap();
        append_ops(shared.path(), a.device_id(), &a.sync_seed(session).unwrap()).unwrap();
        b.sync_pull(shared.path()).unwrap();

        let make = |device: &str, to: &str| Op {
            id: Uuid::now_v7().to_string(),
            at: 1_000,
            device: device.to_string(),
            body: OpBody::Handover {
                session: session.to_string(),
                from: device_a.clone(),
                to: to.to_string(),
            },
        };
        let x = make("device-x", "device-x");
        let y = make("device-y", "device-y");

        // 同一对 op，两份库按相反顺序应用：最后都该是 device-y（`device-y` > `device-x`）。
        a.sync_apply_line(&x.line()).unwrap();
        a.sync_apply_line(&y.line()).unwrap();
        b.sync_apply_line(&y.line()).unwrap();
        b.sync_apply_line(&x.line()).unwrap();

        let owner = |storage: &Storage| -> String {
            storage
                .conn
                .query_row(
                    "SELECT device_origin FROM conversations WHERE id = ?1",
                    [session.to_string()],
                    |row| row.get(0),
                )
                .unwrap()
        };
        assert_eq!(owner(&a), "device-y");
        assert_eq!(owner(&b), "device-y");
    }

    #[test]
    fn writing_after_sync_dir_is_set_logs_by_itself() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        a.set_sync_on(true);
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("自动写日志", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "第一句")).unwrap();

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 2, "{report:?}");
        assert_eq!(b.load_units(session).unwrap().len(), 1);
    }

    #[test]
    fn sync_export_all_exports_existing_sessions_once() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("早就在库里", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "同步之前写的"))
            .unwrap();

        // 打开同步之前，日志里没有它
        assert_eq!(b.sync_pull(shared.path()).unwrap().applied, 0);
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        assert_eq!(a.sync_export_all(shared.path()).unwrap(), 1);
        assert_eq!(a.sync_export_all(shared.path()).unwrap(), 0, "导过的不再导");
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 2, "{report:?}");
        assert_eq!(b.load_units(session).unwrap().len(), 1);
    }

    #[test]
    fn a_delete_is_written_to_the_log_by_itself() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("要删的", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "一句")).unwrap();
        b.sync_pull(shared.path()).unwrap();
        assert!(b.conversation_exists(session).unwrap());

        a.delete_conversation(session).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert!(!b.conversation_exists(session).unwrap());
    }

    #[test]
    fn an_edit_is_written_to_the_log_and_lands_on_the_other_side() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a.create_conversation("改字", &device_a, "default").unwrap();
        a.append_unit(session, &unit(session, 1, "原来的字"))
            .unwrap();
        b.sync_pull(shared.path()).unwrap();
        assert_eq!(
            b.load_units(session).unwrap()[0].messages[0].content(),
            "原来的字"
        );

        a.apply_block_edit(
            &MessageId::new(session, 1),
            nmoi_core::edit::BlockSelector::Output,
            "改过的字",
        )
        .unwrap();

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert_eq!(
            b.load_units(session).unwrap()[0].messages[0].content(),
            "改过的字"
        );
    }

    fn reply(session: SessionId, seq: u64, text: &str) -> AtomicUnit {
        let message = Message::text(
            MessageId::new(session, seq),
            Role::Assistant,
            SourceTag::History,
            text,
            3,
            1_700_000_000_000 + seq as i64,
            LogicalClock::new(seq),
        );
        AtomicUnit::turn(message).unwrap()
    }

    #[test]
    fn versions_and_switching_follow_the_log() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a.create_conversation("版本", &device_a, "default").unwrap();
        a.append_unit(session, &unit(session, 1, "问")).unwrap();
        a.append_unit(session, &reply(session, 2, "第一版"))
            .unwrap();
        let reply_id = MessageId::new(session, 2);
        a.append_generated_version(&reply_id, "第二版").unwrap();
        assert_eq!(a.list_message_versions(&reply_id).unwrap().count, 2);

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 4, "{report:?}");
        let list = b.list_message_versions(&reply_id).unwrap();
        assert_eq!(list.count, 2, "{list:?}");
        assert_eq!(list.active, 2);
        assert_eq!(
            b.load_units(session).unwrap()[1].messages[0].content(),
            "第二版"
        );

        // A 切回第 1 版：对面也切到同一版，正文跟着换。
        a.switch_message_version(&reply_id, 1, crate::versions::VersionView::Raw)
            .unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        let list = b.list_message_versions(&reply_id).unwrap();
        assert_eq!(list.active, 1, "{list:?}");
        assert_eq!(
            b.load_units(session).unwrap()[1].messages[0].content(),
            "第一版"
        );
    }

    #[test]
    fn deleting_a_version_and_a_message_lands_on_the_other_side() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("删版本", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "问")).unwrap();
        a.append_unit(session, &reply(session, 2, "第一版"))
            .unwrap();
        let reply_id = MessageId::new(session, 2);
        a.append_generated_version(&reply_id, "第二版").unwrap();
        b.sync_pull(shared.path()).unwrap();

        a.delete_message_version(&reply_id, 1).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        let list = b.list_message_versions(&reply_id).unwrap();
        assert_eq!(list.count, 1, "{list:?}");
        assert_eq!(list.active, 1);
        assert_eq!(
            b.load_units(session).unwrap()[1].messages[0].content(),
            "第二版"
        );

        a.delete_message(&reply_id).unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 1, "{report:?}");
        assert_eq!(b.load_units(session).unwrap().len(), 1, "只剩那条提问");
    }

    #[test]
    fn a_retry_replaces_the_message_and_keeps_the_old_version() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a.create_conversation("重试", &device_a, "default").unwrap();
        a.append_unit(session, &unit(session, 1, "问")).unwrap();
        a.append_unit(session, &reply(session, 2, "第一版"))
            .unwrap();
        let reply_id = MessageId::new(session, 2);
        b.sync_pull(shared.path()).unwrap();

        a.replace_message(session, &reply_id, &reply(session, 2, "重试版"), true)
            .unwrap();
        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 3, "{report:?}");
        let units = b.load_units(session).unwrap();
        assert_eq!(units.len(), 2);
        assert_eq!(units[1].messages[0].content(), "重试版");
        let list = b.list_message_versions(&reply_id).unwrap();
        assert_eq!(list.count, 2, "{list:?}");
        assert_eq!(list.active, 2);
    }

    #[test]
    fn seeding_carries_version_rows() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("播种版本", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "问")).unwrap();
        a.append_unit(session, &reply(session, 2, "第一版"))
            .unwrap();
        let reply_id = MessageId::new(session, 2);
        a.append_generated_version(&reply_id, "第二版").unwrap();

        a.set_sync_dir(Some(shared.path().to_path_buf()));
        assert_eq!(a.sync_export_all(shared.path()).unwrap(), 1);
        b.sync_pull(shared.path()).unwrap();
        let list = b.list_message_versions(&reply_id).unwrap();
        assert_eq!(list.count, 2, "{list:?}");
        assert_eq!(list.active, 2);
    }

    #[test]
    fn an_attachment_lands_with_its_bytes_and_a_missing_blob_is_an_error() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        let mut b = open(&dir_b.path().join("b.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a.create_conversation("附件", &device_a, "default").unwrap();
        a.append_unit(session, &unit(session, 1, "看图")).unwrap();
        let message_id = MessageId::new(session, 1);
        let bytes = vec![1u8, 2, 3, 4, 5];
        let id = a
            .put_attachment(session, &message_id, "image/png", &bytes)
            .unwrap();

        let report = b.sync_pull(shared.path()).unwrap();
        assert_eq!(report.applied, 3, "{report:?}");
        let (path, size): (String, i64) = b
            .conn
            .query_row(
                "SELECT path, size FROM attachments WHERE id = ?1",
                [&id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .unwrap();
        assert_eq!(size, 5);
        assert_eq!(std::fs::read(path).unwrap(), bytes, "字节从 blob 拷了一份");

        // 坏顺序：一条指向不存在字节的 op。应用要报「缺字节」，而且不写半条。
        let bad = Op::new(
            a.device_id(),
            OpBody::BlobAdd {
                session: session.to_string(),
                attachment: Uuid::now_v7().to_string(),
                message_id: message_id.to_string(),
                name: String::new(),
                mime: "image/png".to_string(),
                kind: "image".to_string(),
                size: 3,
                sha256: "0".repeat(64),
                created_at: 1,
            },
        );
        append_ops(shared.path(), a.device_id(), &[bad]).unwrap();
        let error = b.sync_pull(shared.path()).expect_err("缺字节要报错");
        assert!(error.to_string().contains("缺字节"), "{error}");
        let count: i64 = b
            .conn
            .query_row("SELECT COUNT(*) FROM attachments", [], |row| row.get(0))
            .unwrap();
        assert_eq!(count, 1, "只该有前面那一条");
    }

    #[test]
    fn sweeping_blobs_keeps_the_referenced_ones_and_drops_orphans() {
        let shared = tempfile::tempdir().unwrap();
        let dir_a = tempfile::tempdir().unwrap();
        let mut a = open(&dir_a.path().join("a.db"));
        a.set_sync_dir(Some(shared.path().to_path_buf()));
        let device_a = a.device_id().to_string();
        let session = a
            .create_conversation("清缓存", &device_a, "default")
            .unwrap();
        a.append_unit(session, &unit(session, 1, "看图")).unwrap();
        let message_id = MessageId::new(session, 1);
        a.put_attachment(session, &message_id, "image/png", &[9u8, 8, 7])
            .unwrap();

        // 一条没人引用的孤儿 blob（7 字节）
        let orphan = vec![0xabu8; 7];
        let orphan_sha = crate::repo::sha256_hex_bytes(&orphan);
        put_blob(shared.path(), &orphan_sha, &orphan).unwrap();

        // 另一条只被日志里的 blob_add 指着（还没拉到本机）的 blob
        let remote = b"remote-bytes".to_vec();
        let remote_sha = crate::repo::sha256_hex_bytes(&remote);
        put_blob(shared.path(), &remote_sha, &remote).unwrap();
        let pending = Op::new(
            &device_a,
            OpBody::BlobAdd {
                session: session.to_string(),
                attachment: Uuid::now_v7().to_string(),
                message_id: message_id.to_string(),
                name: String::new(),
                mime: "image/png".to_string(),
                kind: "image".to_string(),
                size: remote.len() as i64,
                sha256: remote_sha.clone(),
                created_at: 1,
            },
        );
        append_ops(shared.path(), &device_a, &[pending]).unwrap();

        let report = a.sync_sweep_blobs(shared.path()).unwrap();
        assert_eq!(report.kept, 2, "{report:?}");
        assert_eq!(report.removed, 1, "{report:?}");
        assert_eq!(report.bytes, 7);
        let blobs = shared.path().join(SYNC_DIR).join(BLOBS_DIR);
        assert!(!blobs.join(&orphan_sha).exists(), "孤儿已经删掉");
        assert!(blobs.join(&remote_sha).exists(), "日志里指着的那份留着");
    }
}
