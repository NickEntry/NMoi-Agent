//! 隔离区与"恢复默认"（设计文档 §4.4、§4.5）。
//!
//! 铁律：
//! - 绝不自动删除：先改名 / 先复制进隔离区，再动主库；
//! - 恢复默认是显式选择：用户确认后才替换；
//! - 可回滚：隔离区保留，提供"撤销上次恢复"。

use rusqlite::types::ValueRef;
use rusqlite::{Connection, OptionalExtension};
use serde_json::{Map, Value};
use uuid::Uuid;

use crate::repo::StorageError;
use crate::validate::{
    now_ms, Block, Issue, IssueCode, Repair, SemanticReport, Severity, MIN_SANE_MS,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RecoveredAction {
    pub issue_id: String,
    pub action: Repair,
    pub table: String,
    pub row_key: String,
    pub quarantine_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SkippedAction {
    pub issue_id: String,
    pub reason: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RecoveryReport {
    pub batch_id: Option<String>,
    pub actions: Vec<RecoveredAction>,
    pub skipped: Vec<SkippedAction>,
}

impl RecoveryReport {
    pub fn recovered_count(&self) -> usize {
        self.actions.len()
    }
}

/// 对报告里的（可修复）问题执行"恢复默认"。
///
/// `only` 为 `None` 时处理全部可修复项；否则只处理列出的 issue id。
/// 被跳过的项进 `skipped`，不会静默吞掉。
pub fn restore_defaults(
    conn: &mut Connection,
    report: &SemanticReport,
    only: Option<&[String]>,
) -> Result<RecoveryReport, StorageError> {
    let batch_id = Uuid::now_v7().to_string();
    let now = now_ms();
    let mut out = RecoveryReport {
        batch_id: Some(batch_id.clone()),
        ..RecoveryReport::default()
    };

    for issue in &report.issues {
        if let Some(only) = only {
            if !only.iter().any(|id| id == &issue.id) {
                continue;
            }
        }
        if issue.repair == Repair::None {
            out.skipped.push(SkippedAction {
                issue_id: issue.id.clone(),
                reason: "没有可自动执行的修复动作，需要人工处理".into(),
            });
            continue;
        }
        if issue.severity != Severity::Blocking && issue.block != Block::Secrets {
            // 警告项默认不动：它们不阻塞启动。
            //
            // **凭据那一块是例外**（D553）：它的严重度是 `Warning`（不该因为一条令牌
            // 就把整库锁成打不开），但它**该被修**——"有明文凭据在库里"与
            // "有个时间戳可疑"不是一回事。判据按块走，不按严重度走：
            // 严重度说的是"要不要拦住启动"，块说的是"这属于哪一类问题"。
            out.skipped.push(SkippedAction {
                issue_id: issue.id.clone(),
                reason: "警告项，不需要阻塞修复".into(),
            });
            continue;
        }

        match apply_repair(conn, issue, &batch_id, now)? {
            Some(action) => out.actions.push(action),
            None => out.skipped.push(SkippedAction {
                issue_id: issue.id.clone(),
                reason: "目标行已不存在".into(),
            }),
        }
    }

    if out.actions.is_empty() {
        out.batch_id = None;
    }
    Ok(out)
}

fn apply_repair(
    conn: &mut Connection,
    issue: &Issue,
    batch_id: &str,
    now: i64,
) -> Result<Option<RecoveredAction>, StorageError> {
    match issue.repair {
        Repair::QuarantineRow => {
            let Some(json) =
                read_row_json(conn, issue.table, key_column(issue.table), &issue.row_key)?
            else {
                return Ok(None);
            };
            let quarantine_id =
                quarantine_row(conn, issue.table, &issue.row_key, issue.code, &json, now)?;
            delete_row(conn, issue.table, &issue.row_key)?;
            log_recovery(conn, batch_id, issue, &quarantine_id, now)?;
            Ok(Some(RecoveredAction {
                issue_id: issue.id.clone(),
                action: issue.repair,
                table: issue.table.to_string(),
                row_key: issue.row_key.clone(),
                quarantine_id,
            }))
        }
        Repair::QuarantineUnit => {
            let unit_id = issue
                .unit_id
                .clone()
                .ok_or_else(|| StorageError::Inconsistent("QuarantineUnit 缺少 unit_id".into()))?;
            let mut stmt =
                conn.prepare("SELECT id FROM messages WHERE unit_id = ?1 ORDER BY seq")?;
            let ids: Vec<String> = stmt
                .query_map([unit_id.as_str()], |row| row.get(0))?
                .collect::<Result<_, _>>()?;
            drop(stmt);
            if ids.is_empty() {
                return Ok(None);
            }
            let mut last_quarantine = String::new();
            for id in &ids {
                let Some(json) = read_row_json(conn, "messages", "id", id)? else {
                    continue;
                };
                last_quarantine = quarantine_row(conn, "messages", id, issue.code, &json, now)?;
                log_recovery(conn, batch_id, issue, &last_quarantine, now)?;
            }
            conn.execute("DELETE FROM messages WHERE unit_id = ?1", [&unit_id])?;
            Ok(Some(RecoveredAction {
                issue_id: issue.id.clone(),
                action: issue.repair,
                table: "messages".into(),
                row_key: unit_id,
                quarantine_id: last_quarantine,
            }))
        }
        Repair::RewriteClock => {
            let Some(json) = read_row_json(conn, "messages", "id", &issue.row_key)? else {
                return Ok(None);
            };
            let quarantine_id =
                quarantine_row(conn, "messages", &issue.row_key, issue.code, &json, now)?;
            conn.execute(
                "UPDATE messages
                 SET logical_clock = (
                     SELECT COALESCE(MAX(m2.logical_clock), 0) + 1
                     FROM messages m2, messages m1
                     WHERE m1.id = ?1 AND m2.conv_id = m1.conv_id AND m2.seq < m1.seq
                 )
                 WHERE id = ?1",
                [&issue.row_key],
            )?;
            log_recovery(conn, batch_id, issue, &quarantine_id, now)?;
            Ok(Some(RecoveredAction {
                issue_id: issue.id.clone(),
                action: issue.repair,
                table: "messages".into(),
                row_key: issue.row_key.clone(),
                quarantine_id,
            }))
        }
        Repair::ClampTimestamp => {
            let Some(json) = read_row_json(conn, "messages", "id", &issue.row_key)? else {
                return Ok(None);
            };
            let quarantine_id =
                quarantine_row(conn, "messages", &issue.row_key, issue.code, &json, now)?;
            conn.execute(
                "UPDATE messages SET created_at = MIN(MAX(created_at, ?2), ?3) WHERE id = ?1",
                rusqlite::params![issue.row_key, MIN_SANE_MS, now],
            )?;
            log_recovery(conn, batch_id, issue, &quarantine_id, now)?;
            Ok(Some(RecoveredAction {
                issue_id: issue.id.clone(),
                action: issue.repair,
                table: "messages".into(),
                row_key: issue.row_key.clone(),
                quarantine_id,
            }))
        }
        Repair::None => Ok(None),
        // 明文凭据（D553）：**原地脱敏**，不隔离、不删行。
        //
        // 与其他分支的根本区别：别的修复是"这一行不能要了"，这一条是
        // "这一行里有一小段不能要了"。所以先把这一行抄进隔离区（万一用户想对照），
        // 再把命中的那几段换成占位符，其余文字一个字不动。
        //
        // 抄进隔离区的那一份**也要脱敏**（D556 / 审查 F-03）：隔离区在同一个
        // SQLite 文件里，而 `check_secrets` 不扫它、整库备份会把它一起带走——
        // 原样留底等于"从被扫的正文搬到了不被扫的隔离区"，用户以为清干净了，其实没有。
        // 代价说清楚：`undo_last` 撤销之后，那几段回来的是 `[REDACTED:…]` 而不是原值。
        // 这是有意的取舍——撤销的目的是"把这一行恢复原样"，不是"把凭据请回来"。
        Repair::RedactSecrets => {
            let Some(before) = read_secret_row(conn, issue)? else {
                return Ok(None);
            };
            let scrubbed = redact_payload(&before);
            let quarantine_id = quarantine_row(
                conn,
                issue.table,
                &issue.row_key,
                issue.code,
                &scrubbed,
                now,
            )?;
            let changed = redact_secret_row(conn, issue)?;
            if changed == 0 {
                // 读到了、但正则一个也没命中：说明这一条已经被人手动改干净了。
                // 不当成"修好了"——隔离区那条留着，跳过这一项。
                return Ok(None);
            }
            log_recovery(conn, batch_id, issue, &quarantine_id, now)?;
            Ok(Some(RecoveredAction {
                issue_id: issue.id.clone(),
                action: issue.repair,
                table: issue.table.to_string(),
                row_key: issue.row_key.clone(),
                quarantine_id,
            }))
        }
    }
}

/// 隔离区留底用的脱敏（D556）。
///
/// 那一行是 JSON（`read_secret_row` 拼出来的），凭据在**字符串值**里。
/// 直接对整段 JSON 跑正则也可以，但那样会把 JSON 的引号与转义一起搅进占位符，
/// 于是留底那份不再是一份能读的 JSON——而"留底能对照"正是它存在的理由。
///
/// 所以逐字段走一遍：字符串值过 [`redact`]，其余（数字、布尔、嵌套）原样。
/// 认不出是 JSON 就整段过一遍——宁可留底难看，也不要留底里带着明文。
fn redact_payload(payload: &str) -> String {
    use nmoi_core::redact::redact;

    let Ok(value) = serde_json::from_str::<Value>(payload) else {
        return redact(payload).text;
    };
    scrub_value(value).to_string()
}

fn scrub_value(value: Value) -> Value {
    use nmoi_core::redact::redact;

    match value {
        Value::String(text) => Value::String(redact(&text).text),
        Value::Array(items) => Value::Array(items.into_iter().map(scrub_value).collect()),
        Value::Object(map) => Value::Object(
            map.into_iter()
                .map(|(key, item)| (key, scrub_value(item)))
                .collect(),
        ),
        other => other,
    }
}

/// 旧 ref 对应的物化文件路径（D556）。
///
/// 拼法是 `archive_file` 那一份：`<库目录>/sessions/<会话 id>/archive/<去掉 ref# 的名字>.txt`。
/// `archive` 表上有 `conv_id`，而会话目录要的就是它——所以在删行**之前**把路径算出来。
/// 删完再查就查不到了，这是这条函数必须在这里调用的原因。
///
/// 文件不在就给 `None`：脱敏不该因为"物化文件早就被删了"而失败。
fn stale_archive_file(conn: &Connection, old_ref: &str) -> Option<std::path::PathBuf> {
    // 文件名走 `ArchiveRef::file_name`，不自己拼：它负责去掉 `ref#` 并补 `.txt`。
    // 自己拼少一个 `.txt` 的话 `remove_file` 只会报 NotFound，而那种失败是静默的。
    let reference = nmoi_core::ids::ArchiveRef::parse(old_ref).ok()?;
    Some(archive_dir_for(conn, old_ref)?.join(reference.file_name()))
}

/// 那条归档所在的会话归档目录（`<库目录>/sessions/<id>/archive`）。
fn archive_dir_for(conn: &Connection, rf: &str) -> Option<std::path::PathBuf> {
    let conv: String = conn
        .query_row("SELECT conv_id FROM archive WHERE ref = ?1", [rf], |row| {
            row.get(0)
        })
        .optional()
        .ok()
        .flatten()?;
    let uuid = uuid::Uuid::parse_str(&conv).ok()?;
    archive_dir_of(conn, nmoi_core::ids::SessionId::from_uuid(uuid))
}

/// 库目录下的 `sessions/<id>/archive`。库路径存在 `PRAGMA database_list` 里。
fn archive_dir_of(
    conn: &Connection,
    session: nmoi_core::ids::SessionId,
) -> Option<std::path::PathBuf> {
    let mut stmt = conn.prepare("PRAGMA database_list").ok()?;
    let path: Option<String> = stmt
        .query_map([], |row| row.get::<_, String>(2))
        .ok()?
        .filter_map(Result::ok)
        .find(|path| !path.is_empty());
    let path = std::path::PathBuf::from(path?);
    let root = path.parent().map(|parent| parent.to_path_buf())?;
    Some(
        root.join("sessions")
            .join(session.to_string())
            .join("archive"),
    )
}

/// 把要脱敏的那一行读成 JSON（给隔离区留底用）。
/// 与 [`read_row_json`] 分开是因为这两件事允许的表不一样：那个只认三张表
/// （隔离流程只对它们有意义），而这个要认 `check_secrets` 扫的那四处。
fn read_secret_row(conn: &Connection, issue: &Issue) -> Result<Option<String>, StorageError> {
    // `Issue::table` 就是 `check_secrets` 里写的那一段（`message_parts` / `archive` /
    // `settings`），没有"表.列"的写法——那是我中途改过一版留下的，现在不成立了。
    let base = issue.table.split('.').next().unwrap_or(issue.table);
    let (key_column, key) = match base {
        "archive" => ("ref", issue.row_key.as_str()),
        "settings" => {
            // `settings` 的主键是两列，row_key 是拼出来的 `scope/doc_key`。
            //
            // **从左边切**（D564 / 审查 L-04）：`scope` 是枚举里那几个固定串
            // （`conversation` / `assistant` / `preset` …），**永远不含 `/`**；
            // 而 `doc_key` 自己可能带（`watch/<会话 id>`、`annotations/<会话 id>`、
            // `<预设 id>/<词条 id>`）。所以第一个 `/` 是分界，后面整段都属于 doc_key。
            //
            // 从右边切是错的（试过）：`conversation/watch/abc` 会切成
            // scope=`conversation/watch`，那一行查不到，脱敏静默失效。
            //
            // 审查担心的是"`scope` 里将来出现 `/`"——那要改的是 `Scope` 的取值，
            // 不是这里：真到了那一天，应该把 row_key 换成结构化编码（长度前缀或 JSON），
            // 而不是靠调换切的方向。这一条记在 todo 的 L-04 里。
            let (scope, doc_key) = issue.row_key.split_once('/').ok_or_else(|| {
                StorageError::Inconsistent("settings 的 row_key 不是 scope/key".into())
            })?;
            let payload: Option<String> = conn
                .query_row(
                    "SELECT payload FROM settings WHERE scope = ?1 AND doc_key = ?2",
                    rusqlite::params![scope, doc_key],
                    |row| row.get(0),
                )
                .optional()?;
            return Ok(payload.map(|text| serde_json::json!({ "payload": text }).to_string()));
        }
        "message_parts" | "message_versions" => {
            let (message, part) = issue
                .row_key
                .split_once('/')
                .ok_or_else(|| StorageError::Inconsistent("row_key 不是 消息/块".into()))?;
            let column = if base == "message_parts" {
                "body"
            } else {
                "origin_message"
            };
            let text: Option<String> = conn
                .query_row(
                    &format!(
                        "SELECT {column} FROM {base} WHERE message_id = ?1 AND {} = ?2",
                        if base == "message_parts" {
                            "part_id"
                        } else {
                            "version_no"
                        }
                    ),
                    rusqlite::params![message, part],
                    |row| row.get(0),
                )
                .optional()?;
            return Ok(text.map(|text| serde_json::json!({ "text": text }).to_string()));
        }
        _ => return Ok(None),
    };
    read_row_json(conn, base, key_column, key)
}

/// 原地脱敏：把命中那几段换成占位符。返回改了几列（0 = 没命中，什么也没动）。
fn redact_secret_row(conn: &Connection, issue: &Issue) -> Result<usize, StorageError> {
    use crate::repo::sha256_hex;
    use nmoi_core::ids::ArchiveRef;
    use nmoi_core::redact::redact;

    let base = issue.table.split('.').next().unwrap_or(issue.table);
    let mut changed = 0usize;

    // 每一处要改的（列名, 定位条件, 参数）。
    //
    // 一条消息可能有三列同时脏（正文 + 思考 + 块），所以要逐列过一遍，
    // 而不是"改完第一处就 return"。
    // `messages` 上没有正文列（v16 把 content / reasoning / tool_calls 都删了），
    // 所以这里没有那一支——要脱敏的文字全在 `message_parts` 与 `message_versions` 里。
    match base {
        "message_parts" => {
            let Some((message, part)) = issue.row_key.split_once('/') else {
                return Ok(0);
            };
            let current: Option<String> = conn
                .query_row(
                    "SELECT body FROM message_parts WHERE message_id = ?1 AND part_id = ?2",
                    rusqlite::params![message, part],
                    |row| row.get(0),
                )
                .optional()?;
            if let Some(text) = current {
                let cleaned = redact(&text);
                if !cleaned.is_clean() {
                    conn.execute(
                        "UPDATE message_parts SET body = ?1 WHERE message_id = ?2 AND part_id = ?3",
                        rusqlite::params![cleaned.text, message, part],
                    )?;
                    changed += 1;
                }
            }
        }
        "message_versions" => {
            let Some((message, version)) = issue.row_key.split_once('/') else {
                return Ok(0);
            };
            // 三列都可能脏（v10 之后叫 origin_message / tooledit_message，另有 reasoning）。
            for column in ["origin_message", "tooledit_message", "reasoning"] {
                let current: Option<String> = conn
                    .query_row(
                        &format!(
                            "SELECT {column} FROM message_versions
                              WHERE message_id = ?1 AND version_no = ?2"
                        ),
                        rusqlite::params![message, version],
                        |row| row.get(0),
                    )
                    .optional()?
                    .flatten();
                let Some(text) = current else { continue };
                let cleaned = redact(&text);
                if cleaned.is_clean() {
                    continue;
                }
                conn.execute(
                    &format!(
                        "UPDATE message_versions SET {column} = ?1
                          WHERE message_id = ?2 AND version_no = ?3"
                    ),
                    rusqlite::params![cleaned.text, message, version],
                )?;
                changed += 1;
            }
        }
        "archive" => {
            let current: Option<String> = conn
                .query_row(
                    "SELECT content FROM archive WHERE ref = ?1",
                    [&issue.row_key],
                    |row| row.get(0),
                )
                .optional()?;
            if let Some(text) = current {
                let cleaned = redact(&text);
                if !cleaned.is_clean() {
                    // 只改 `content` 是不够的（D556 / 审查 F-04）：
                    //
                    // - `content_hash` 与 `ref` 都是由内容算出来的（`ArchiveEntry::new_redacted`），
                    //   改了内容不跟着改，`verify_archive_hashes` 会判 Blocking，
                    //   而同一个 ref 之后再次 `commit_compression` 会撞 `Inconsistent`；
                    // - 物化文件 `sessions/<id>/archive/<ref>.txt` 是 `/archive` 与容器
                    //   `cat` 真正读的那一份，不改它就是"库里干净了、明文还在磁盘上"；
                    // - `messages.archived_ref` 指着这个 ref，改 ref 就得一起改。
                    //
                    // ref 变了之后行主键也变，所以用新 ref 重新插一行、删旧行、
                    // 把引用改过去——三步在同一个事务里（调用方已经包在事务里了）。
                    let new_ref = ArchiveRef::from_content(&cleaned.text).to_string();
                    let new_hash = sha256_hex(&cleaned.text);
                    if new_ref != issue.row_key {
                        // 物化文件的路径要在**删行之前**算出来（D556）：删完再查
                        // `archive WHERE ref = 旧 ref` 就查不到了，旧文件于是留在盘上。
                        let stale = stale_archive_file(conn, &issue.row_key);
                        let write_dir = archive_dir_for(conn, &issue.row_key);
                        let new_ref_reference = ArchiveRef::parse(&new_ref)
                            .expect("new_ref 是 from_content 造出来的，必然合法");
                        // 三步必须一起成或一起不成：中间断了会留下"两行同内容"
                        // 或者"消息指着一个不存在的 ref"。这里没有外层事务
                        // （`apply_repair` 是逐项调用的），所以自己开一个 SAVEPOINT。
                        conn.execute_batch("SAVEPOINT redact_archive")?;
                        let done = (|| -> Result<(), rusqlite::Error> {
                            conn.execute(
                                "INSERT INTO archive (ref, conv_id, content, tokens, source, descriptor,
                                                      protected, origin_session, origin_message,
                                                      origin_turn, content_hash, created_at, note)
                                 SELECT ?1, conv_id, ?2, tokens, source, descriptor,
                                        protected, origin_session, origin_message,
                                        origin_turn, ?3, created_at, note
                                 FROM archive WHERE ref = ?4",
                                rusqlite::params![new_ref, cleaned.text, new_hash, issue.row_key],
                            )?;
                            conn.execute(
                                "UPDATE messages SET archived_ref = ?1 WHERE archived_ref = ?2",
                                rusqlite::params![new_ref, issue.row_key],
                            )?;
                            conn.execute("DELETE FROM archive WHERE ref = ?1", [&issue.row_key])?;
                            Ok(())
                        })();
                        match done {
                            Ok(()) => {
                                conn.execute_batch("RELEASE redact_archive")?;
                                // 旧物化文件必须删掉（D556）：`/archive/<hex>.txt` 与
                                // 容器里的 `cat` 读的就是它，留着等于明文还在磁盘上。
                                //
                                // 删文件不在事务里（SQLite 管不到文件系统），所以放在
                                // RELEASE 之后：库已经改完了，文件删不掉也不该回滚库。
                                if let Some(stale) = stale {
                                    let _ = std::fs::remove_file(stale);
                                }
                                // 再按新 ref 写一份（D556）：`/archive/<hex>.txt` 与
                                // 容器里的 `cat` 读的是文件，不是库里那一列。
                                // 只删不写的话，那条归档在文件这一侧就"取不回来了"。
                                if let Some(dir) = write_dir {
                                    let _ = std::fs::create_dir_all(&dir);
                                    let _ = std::fs::write(
                                        dir.join(new_ref_reference.file_name()),
                                        cleaned.text.as_bytes(),
                                    );
                                }
                            }
                            Err(error) => {
                                let _ = conn.execute_batch("ROLLBACK TO redact_archive");
                                let _ = conn.execute_batch("RELEASE redact_archive");
                                return Err(StorageError::Sqlite(error));
                            }
                        }
                    } else {
                        // 内容变了但 ref 撞上同一个值（哈希前 16 hex 相同）：极不可能，
                        // 但也不能只改一半——直接按新内容更新，ref 不动。
                        conn.execute(
                            "UPDATE archive SET content = ?1, content_hash = ?2 WHERE ref = ?3",
                            rusqlite::params![cleaned.text, new_hash, issue.row_key],
                        )?;
                    }
                    changed += 1;
                }
            }
        }
        "settings" => {
            let Some((scope, doc_key)) = issue.row_key.split_once('/') else {
                return Ok(0);
            };
            let current: Option<String> = conn
                .query_row(
                    "SELECT payload FROM settings WHERE scope = ?1 AND doc_key = ?2",
                    rusqlite::params![scope, doc_key],
                    |row| row.get(0),
                )
                .optional()?;
            if let Some(text) = current {
                let cleaned = redact(&text);
                if !cleaned.is_clean() {
                    conn.execute(
                        "UPDATE settings SET payload = ?1 WHERE scope = ?2 AND doc_key = ?3",
                        rusqlite::params![cleaned.text, scope, doc_key],
                    )?;
                    changed += 1;
                }
            }
        }
        _ => {}
    }
    Ok(changed)
}

/// 撤销最近一批恢复：把隔离区的原始 JSON 整行写回。
pub fn undo_last(conn: &mut Connection) -> Result<RecoveryReport, StorageError> {
    let batch: Option<String> = conn
        .query_row(
            "SELECT batch_id FROM recovery WHERE undone_at IS NULL
             ORDER BY created_at DESC, id DESC LIMIT 1",
            [],
            |row| row.get(0),
        )
        .optional()?;
    let Some(batch) = batch else {
        return Ok(RecoveryReport::default());
    };

    let now = now_ms();
    let mut stmt = conn.prepare(
        "SELECT r.id, r.source_table, r.row_key, r.quarantine_id, q.payload
         FROM recovery r JOIN quarantine q ON q.id = r.quarantine_id
         WHERE r.batch_id = ?1 AND r.undone_at IS NULL
         ORDER BY r.created_at ASC, r.id ASC",
    )?;
    let rows: Vec<(String, String, String, String, String)> = stmt
        .query_map([&batch], |row| {
            Ok((
                row.get(0)?,
                row.get(1)?,
                row.get(2)?,
                row.get(3)?,
                row.get(4)?,
            ))
        })?
        .collect::<Result<_, _>>()?;
    drop(stmt);

    let mut out = RecoveryReport {
        batch_id: Some(batch.clone()),
        ..RecoveryReport::default()
    };
    for (recovery_id, table, row_key, quarantine_id, payload) in rows {
        let value: Value = serde_json::from_str(&payload).map_err(|e| {
            StorageError::Inconsistent(format!("隔离区 payload 不是合法 JSON: {e}"))
        })?;
        let object = value
            .as_object()
            .ok_or_else(|| StorageError::Inconsistent("隔离区 payload 不是对象".into()))?;
        insert_json_row(conn, &table, object)?;
        conn.execute(
            "UPDATE recovery SET undone_at = ?1 WHERE id = ?2",
            rusqlite::params![now, recovery_id],
        )?;
        out.actions.push(RecoveredAction {
            issue_id: recovery_id,
            action: Repair::None,
            table,
            row_key,
            quarantine_id,
        });
    }
    Ok(out)
}

/// 隔离区里的条目数。
pub fn quarantine_count(conn: &Connection) -> Result<usize, StorageError> {
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM quarantine", [], |row| row.get(0))?;
    Ok(count as usize)
}

fn key_column(table: &str) -> &'static str {
    match table {
        "archive" => "ref",
        _ => "id",
    }
}

fn delete_row(conn: &Connection, table: &str, key: &str) -> Result<(), StorageError> {
    let sql = match table {
        "archive" => "DELETE FROM archive WHERE ref = ?1",
        "messages" => "DELETE FROM messages WHERE id = ?1",
        "dividers" => "DELETE FROM dividers WHERE id = ?1",
        other => {
            return Err(StorageError::Inconsistent(format!(
                "不允许对表 {other} 执行删除"
            )))
        }
    };
    conn.execute(sql, [key])?;
    Ok(())
}

fn quarantine_row(
    conn: &Connection,
    table: &str,
    row_key: &str,
    code: IssueCode,
    payload: &str,
    now: i64,
) -> Result<String, StorageError> {
    let id = Uuid::now_v7().to_string();
    conn.execute(
        "INSERT INTO quarantine(id, source_table, row_key, reason, payload, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        rusqlite::params![id, table, row_key, code.as_str(), payload, now],
    )?;
    Ok(id)
}

fn log_recovery(
    conn: &Connection,
    batch_id: &str,
    issue: &Issue,
    quarantine_id: &str,
    now: i64,
) -> Result<(), StorageError> {
    conn.execute(
        "INSERT INTO recovery(id, batch_id, issue_code, source_table, row_key, action, quarantine_id, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
        rusqlite::params![
            Uuid::now_v7().to_string(),
            batch_id,
            issue.code.as_str(),
            issue.table,
            issue.row_key,
            format!("{:?}", issue.repair),
            quarantine_id,
            now
        ],
    )?;
    Ok(())
}

/// 读一整行为 JSON 对象。列名即 key。
fn read_row_json(
    conn: &Connection,
    table: &str,
    key_column: &str,
    key: &str,
) -> Result<Option<String>, StorageError> {
    if !matches!(table, "messages" | "archive" | "dividers") {
        return Err(StorageError::Inconsistent(format!("不允许读取表 {table}")));
    }
    let sql = format!("SELECT * FROM {table} WHERE {key_column} = ?1");
    let mut stmt = conn.prepare(&sql)?;
    let columns: Vec<String> = stmt.column_names().iter().map(|c| c.to_string()).collect();
    let mut rows = stmt.query([key])?;
    let Some(row) = rows.next()? else {
        return Ok(None);
    };
    let mut object = Map::new();
    for (index, name) in columns.iter().enumerate() {
        let value = match row.get_ref(index)? {
            ValueRef::Null => Value::Null,
            ValueRef::Integer(v) => Value::from(v),
            ValueRef::Real(v) => serde_json::Number::from_f64(v)
                .map(Value::Number)
                .unwrap_or(Value::Null),
            ValueRef::Text(bytes) => Value::String(String::from_utf8_lossy(bytes).into_owned()),
            ValueRef::Blob(bytes) => Value::String(format!("__blob_hex__:{}", hex(bytes))),
        };
        object.insert(name.clone(), value);
    }
    let json = serde_json::to_string(&Value::Object(object))
        .map_err(|e| StorageError::Inconsistent(e.to_string()))?;
    Ok(Some(json))
}

fn insert_json_row(
    conn: &Connection,
    table: &str,
    object: &Map<String, Value>,
) -> Result<(), StorageError> {
    if !matches!(table, "messages" | "archive" | "dividers") {
        return Err(StorageError::Inconsistent(format!("不允许写回表 {table}")));
    }
    if object.is_empty() {
        return Err(StorageError::Inconsistent("空行无法写回".into()));
    }
    let mut columns = Vec::with_capacity(object.len());
    let mut placeholders = Vec::with_capacity(object.len());
    let mut values = Vec::with_capacity(object.len());
    for (index, (name, value)) in object.iter().enumerate() {
        if !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
            return Err(StorageError::Inconsistent(format!("非法列名: {name}")));
        }
        columns.push(name.clone());
        placeholders.push(format!("?{}", index + 1));
        values.push(json_to_sql(value, name)?);
    }
    let sql = format!(
        "INSERT OR REPLACE INTO {table} ({}) VALUES ({})",
        columns.join(", "),
        placeholders.join(", ")
    );
    conn.execute(&sql, rusqlite::params_from_iter(values))?;
    Ok(())
}

fn json_to_sql(value: &Value, column: &str) -> Result<rusqlite::types::Value, StorageError> {
    use rusqlite::types::Value as SqlValue;
    Ok(match value {
        Value::Null => SqlValue::Null,
        Value::Bool(v) => SqlValue::Integer(i64::from(*v)),
        Value::Number(v) => {
            if let Some(i) = v.as_i64() {
                SqlValue::Integer(i)
            } else if let Some(f) = v.as_f64() {
                SqlValue::Real(f)
            } else {
                return Err(StorageError::Inconsistent(format!(
                    "列 {column} 的数值溢出"
                )));
            }
        }
        Value::String(s) => {
            if let Some(hex) = s.strip_prefix("__blob_hex__:") {
                SqlValue::Blob(hex_to_bytes(hex)?)
            } else {
                SqlValue::Text(s.clone())
            }
        }
        _ => {
            return Err(StorageError::Inconsistent(format!(
                "列 {column} 不支持嵌套 JSON 值"
            )))
        }
    })
}

fn hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

fn hex_to_bytes(text: &str) -> Result<Vec<u8>, StorageError> {
    if text.len() % 2 != 0 {
        return Err(StorageError::Inconsistent("blob hex 长度为奇数".into()));
    }
    let mut out = Vec::with_capacity(text.len() / 2);
    let bytes = text.as_bytes();
    for pair in bytes.chunks(2) {
        let hi = (pair[0] as char)
            .to_digit(16)
            .ok_or_else(|| StorageError::Inconsistent("blob hex 非法".into()))?;
        let lo = (pair[1] as char)
            .to_digit(16)
            .ok_or_else(|| StorageError::Inconsistent("blob hex 非法".into()))?;
        out.push((hi * 16 + lo) as u8);
    }
    Ok(out)
}
