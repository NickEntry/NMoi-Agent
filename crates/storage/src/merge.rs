//! 合并导入（D479）：**先造合并结果，校验过了才算数**。
//!
//! # 为什么不能在正在用的库上逐条写
//!
//! 旧实现是"解包 → 逐条 `copyTo` 进 `filesDir`"。写一半失败，盘上就是
//! "一半新一半旧"，而用户看到的是"导入失败"——他不知道哪些已经变了。
//! 覆盖模式更糟：先清空再写，清完写失败 = 数据没了。
//!
//! # 现在的形状
//!
//! ```text
//! base（现有库，可以不存在）  +  src（备份里的库）  →  dest（合并结果）
//! dest 跑 integrity_check + foreign_key_check + schema 版本  →  过了才允许换上
//! ```
//!
//! `dest` 是**另一个文件**，`base` 一个字节都不动。校验不过就把 `dest` 删掉，
//! 报出哪一条不过。这条判据是本模块存在的全部理由。
//!
//! # 合并语义（三条，都要在确认卡上写清）
//!
//! 1. **会话 id 撞了就跳过**，不换新 id。合并是"把没有的补上"，不是"覆盖已有的"
//!    ——覆盖有「完全覆盖」那一档。跳过的条数要报出来。
//! 2. **消息跟着会话走**：会话被跳过，它的消息、部件、版本、附件、归档、分界线、
//!    编辑审计一条都不进来。反过来会话是新的话，它的消息整体是新的，`seq` 直接用
//!    备份里的——同一个会话内的 `seq` 唯一，而这一整个会话都是新的，不冲突。
//! 3. **`settings` 与 `meta` 不动**。设置是"这台设备怎么用"（模型、代理、界面偏好），
//!    被别人的备份改掉是最难解释的一种变化。`meta` 里是设备 id 与 schema 版本。
//!
//! # 覆盖模式走同一条路
//!
//! 覆盖 = `base` 不存在（起点是空的），其余完全一样。两条路只有起点不同，
//! 校验与换上只有一份实现——这是这一版最重要的结构决定。

use std::path::{Path, PathBuf};

use rusqlite::{Connection, OpenFlags};
use serde::Serialize;

use crate::backup;
use crate::migrate::SCHEMA_VERSION;
use crate::repo::StorageError;

/// 合并结果里每一项搬了多少。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct MergeReport {
    /// 合并结果落在哪儿。
    pub path: String,
    /// 新进来的会话数。
    pub conversations: usize,
    /// 因为 id 已存在而跳过的会话数。
    pub skipped_conversations: usize,
    pub messages: usize,
    pub parts: usize,
    pub versions: usize,
    pub attachments: usize,
    pub archive: usize,
    pub dividers: usize,
    pub edits: usize,
    /// 校验发现的问题。**非空就代表这次合并不能用**。
    pub problems: Vec<String>,
    /// 结果库的 schema 版本（校验通过时才有意义）。
    pub schema_version: i64,
    /// 合并前那份 base 快照的 SHA-256（D596）。
    ///
    /// 换库前拿它比对当前库：不一致说明导入之后本机又写过，合并结果已经过期。
    /// 覆盖模式（base 为空）是空串——那一路本来就是"不要本机这一份"。
    pub base_digest: String,
}

impl MergeReport {
    pub fn verified(&self) -> bool {
        self.problems.is_empty()
    }
}

/// 合并 `src` 进 `base`，结果写到 `dest`。
///
/// `base` 不存在（第一次导入 / 完全覆盖）时，`dest` 从 `src` 的表结构重建。
/// 无论哪种情况，`base` 与 `src` 都**只读**。
pub fn merge(base: Option<&Path>, src: &Path, dest: &Path) -> Result<MergeReport, StorageError> {
    if dest.exists() {
        // 上一轮的残骸（同一个 dest 被复用）：先清掉，不然会往旧结果里叠。
        remove_with_sidecars(dest)?;
    }
    if let Some(parent) = dest.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }

    let mut base_digest = String::new();
    match base {
        Some(path) if path.is_file() => {
            // 起点是现有库：用 Online Backup API 拷一份快照，再往副本里合并。
            //
            // **不用 `std::fs::copy`**：正在用的库挂着 WAL，`-wal` 里的页还没并进
            // 主文件，直接拷主文件会少一段。`backup_to` 读到的是一致快照，
            // 而且它自己会在副本上跑一遍完整性校验。
            let source = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
            let report = backup::backup_to(&source, dest)?;
            if !report.verified {
                return Ok(MergeReport {
                    path: dest.display().to_string(),
                    problems: report.problems,
                    ..Default::default()
                });
            }
            // 合并之前那份快照的摘要：合并会改写 dest，所以先算（D596）。
            base_digest = backup::file_digest(dest)?;
        }
        _ => {
            // 起点是空的：先整份拷过来，再把内容表清空（表结构、索引、设置都留着）。
            //
            // 先清旁路再拷：`-wal` / `-shm` 是**另一个文件**的日志，拷完留在旁边
            // 会让 SQLite 把主文件当成"有未合并 WAL"，读出来是错乱数据。
            for suffix in ["-wal", "-shm"] {
                let stale = PathBuf::from(format!("{}{suffix}", dest.display()));
                if stale.exists() {
                    std::fs::remove_file(&stale)?;
                }
            }
            std::fs::copy(src, dest)?;
            let conn = Connection::open(dest)?;
            // 清空所有数据，只留 schema。`DELETE FROM` 而不是 `DROP`：
            // 表结构要原样留着，索引与触发器也是。
            conn.pragma_update(None, "foreign_keys", "OFF")?;
            let tx = conn.unchecked_transaction()?;
            for table in DATA_TABLES {
                // 表可能不存在（老版本的库少了新表）：`DELETE` 失败就当它没有。
                let _ = tx.execute(&format!("DELETE FROM {table}"), []);
            }
            let _ = tx.execute("DELETE FROM sqlite_sequence", []);
            tx.commit()?;
            conn.pragma_update(None, "foreign_keys", "ON")?;
        }
    }

    let mut report = merge_into(dest, src)?;
    report.path = dest.display().to_string();
    report.base_digest = base_digest;
    Ok(report)
}

/// 逐表合并。返回搬了多少条。
fn merge_into(dest: &Path, src: &Path) -> Result<MergeReport, StorageError> {
    let conn = Connection::open(dest)?;
    // 合并过程中外键一律关掉：插入顺序按"会话 → 消息 → 子表"走，中间态本来就不满足
    // 外键；开着一律要按依赖拓扑排，而拓扑一变（加表）就会在这里炸。
    // **校验在事务提交之后单独跑 `foreign_key_check`**——那才是真正的判据。
    conn.pragma_update(None, "foreign_keys", "OFF")?;
    conn.execute("ATTACH DATABASE ?1 AS src", [src.display().to_string()])?;

    let tx = conn.unchecked_transaction()?;

    // 会话：id 撞了就跳过。用临时表记下"这次真的进来了哪些"，后面的子表都按它筛。
    tx.execute_batch(
        "CREATE TEMP TABLE merged_convs(id TEXT PRIMARY KEY);
         CREATE TEMP TABLE merged_msgs(id TEXT PRIMARY KEY);",
    )?;

    // **先把"这次要进来的会话"定下来，再插**。
    //
    // 反过来写（先插、再按"主库里没有的"筛）会把刚插进去的那批也筛成"已存在"，
    // 于是 `merged_convs` 是空的、消息一条都进不来——而 `conversations` 那个计数
    // 还是对的，所以看起来像"会话进来了、消息丢了"。这一条是本模块最容易写错的地方。
    tx.execute(
        "INSERT INTO merged_convs(id) SELECT id FROM src.conversations
          WHERE id NOT IN (SELECT id FROM main.conversations)",
        [],
    )?;
    let skipped_conversations: usize = tx.query_row(
        "SELECT COUNT(*) FROM src.conversations WHERE id NOT IN (SELECT id FROM merged_convs)",
        [],
        |row| row.get(0),
    )?;
    let conversations = tx.execute(
        "INSERT INTO main.conversations
             (id, title, created_at, updated_at, schema_version, device_origin,
              model, assistant_id, workspace_id)
         SELECT id, title, created_at, updated_at, schema_version, device_origin,
                model, assistant_id, workspace_id
           FROM src.conversations
          WHERE id IN (SELECT id FROM merged_convs)",
        [],
    )?;

    // 同上：先定集合，再插。
    tx.execute(
        "INSERT INTO merged_msgs(id) SELECT id FROM src.messages
          WHERE conv_id IN (SELECT id FROM merged_convs)
            AND id NOT IN (SELECT id FROM main.messages)",
        [],
    )?;
    let messages = tx.execute(
        "INSERT INTO main.messages
             (id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source, form, tokens,
              created_at, logical_clock, archived_ref, protected, pinned, locked, revision,
              tool_call_id, incomplete, version_count, version_active, preview, changes_json,
              usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning)
         SELECT id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source, form, tokens,
                created_at, logical_clock, archived_ref, protected, pinned, locked, revision,
                tool_call_id, incomplete, version_count, version_active, preview, changes_json,
                usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning
           FROM src.messages
          WHERE id IN (SELECT id FROM merged_msgs)",
        [],
    )?;

    // 部件与版本：主键分别是 `(message_id, part_id)` 与自增 id。
    // 版本表的 `id` 是 AUTOINCREMENT，**不显式给**：给了会跟目标库已有的 id 撞。
    let parts = tx.execute(
        "INSERT INTO main.message_parts (message_id, part_id, ord, kind, body)
         SELECT message_id, part_id, ord, kind, body
           FROM src.message_parts
          WHERE message_id IN (SELECT id FROM merged_msgs)
            AND message_id || '/' || part_id NOT IN
                (SELECT message_id || '/' || part_id FROM main.message_parts)",
        [],
    )?;
    let versions = tx.execute(
        "INSERT INTO main.message_versions
             (message_id, version_no, origin_message, tooledit_message, edited_by_tool,
              active_view, created_at, reasoning, parts_json)
         SELECT message_id, version_no, origin_message, tooledit_message, edited_by_tool,
                active_view, created_at, reasoning, parts_json
           FROM src.message_versions
          WHERE message_id IN (SELECT id FROM merged_msgs)",
        [],
    )?;

    // 附件：`path` 指的是 `sessions/<conv>/chat/...`，会话被跳过时那条路径在目标库里
    // 没有主，所以按会话筛。
    let attachments = tx.execute(
        "INSERT INTO main.attachments
             (id, conv_id, message_id, mime, bytes, path, size, created_at, name, kind)
         SELECT id, conv_id, message_id, mime, bytes, path, size, created_at, name, kind
           FROM src.attachments
          WHERE conv_id IN (SELECT id FROM merged_convs)
            AND id NOT IN (SELECT id FROM main.attachments)",
        [],
    )?;

    // 归档：`ref` 是主键，`conv_id` 没有外键约束（归档可能在会话删掉之后还在），
    // 所以按 `merged_convs` 筛——别的会话的归档不该被顺手带进来。
    let archive = tx.execute(
        "INSERT INTO main.archive
             (ref, conv_id, content, tokens, source, descriptor, protected,
              origin_session, origin_message, origin_turn, content_hash, created_at, note)
         SELECT ref, conv_id, content, tokens, source, descriptor, protected,
                origin_session, origin_message, origin_turn, content_hash, created_at, note
           FROM src.archive
          WHERE conv_id IN (SELECT id FROM merged_convs)
            AND ref NOT IN (SELECT ref FROM main.archive)",
        [],
    )?;

    let dividers = tx.execute(
        "INSERT INTO main.dividers (id, conv_id, after_seq, kind, note, created_at)
         SELECT id, conv_id, after_seq, kind, note, created_at
           FROM src.dividers
          WHERE conv_id IN (SELECT id FROM merged_convs)
            AND id NOT IN (SELECT id FROM main.dividers)",
        [],
    )?;
    let edits = tx.execute(
        "INSERT INTO main.edits
             (id, conv_id, unit_id, message_id, block, before_hash, after_hash,
              tokens_before, tokens_after, revision, at)
         SELECT id, conv_id, unit_id, message_id, block, before_hash, after_hash,
                tokens_before, tokens_after, revision, at
           FROM src.edits
          WHERE conv_id IN (SELECT id FROM merged_convs)
            AND id NOT IN (SELECT id FROM main.edits)",
        [],
    )?;

    // `events` 是每会话的过程日志（payload 是 BLOB）。跟着会话走，
    // `id` 是自增，同样不显式给。
    let _ = tx.execute(
        "INSERT INTO main.events (conv_id, kind, payload, at)
         SELECT conv_id, kind, payload, at
           FROM src.events
          WHERE conv_id IN (SELECT id FROM merged_convs)",
        [],
    );

    tx.commit()?;
    conn.execute("DETACH DATABASE src", [])?;

    // ---- 校验：这一份结果能不能用，全看下面几行 ----
    let problems = verify(dest)?;
    let schema_version = if problems.is_empty() {
        conn.query_row("PRAGMA user_version", [], |row| row.get(0))
            .unwrap_or(0)
    } else {
        0
    };

    Ok(MergeReport {
        path: dest.display().to_string(),
        conversations,
        skipped_conversations,
        messages,
        parts,
        versions,
        attachments,
        archive,
        dividers,
        edits,
        problems,
        schema_version,
        base_digest: String::new(),
    })
}

/// 合并结果能不能用。
///
/// 三条，缺一条都不能换上：
/// 1. `integrity_check`：页级完好（撕裂、坏索引）；
/// 2. `foreign_key_check`：引用都指得到（会话被跳过时最容易漏这一条）；
/// 3. `schema` 版本不高于客户端支持的。
pub fn verify(path: &Path) -> Result<Vec<String>, StorageError> {
    let mut problems = backup::verify(path)?;

    let conn = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    if version > SCHEMA_VERSION {
        problems.push(format!(
            "这份库是更新版本的应用写的（schema v{version}），当前客户端只支持到 v{SCHEMA_VERSION}"
        ));
    }
    if version == 0 {
        problems.push("这份库没有 schema 版本（不是本应用的库？）".to_string());
    }
    Ok(problems)
}

/// 内容表，按"先父后子"排。只用于"清空起点"，不用于合并（合并是逐表写列的）。
///
/// **`settings` 与 `meta` 不在里面**：设置是"这台设备怎么用"，`meta` 里是设备 id。
/// 空起点（完全覆盖）时保留备份里的那两份——那时候本机没有更该被信的一份；
/// 有起点时它们根本不参与（合并不碰这两张表）。
const DATA_TABLES: &[&str] = &[
    "message_parts",
    "message_versions",
    "attachments",
    "messages",
    "archive",
    "dividers",
    "edits",
    "events",
    "conversations",
    "quarantine",
    "recovery",
];

/// 删掉一个文件连同它的旁路（`-wal` / `-shm`）。
///
/// 只删主文件会留下一个描述"另一份库的页"的 `-wal`，下次打开这个文件时
/// SQLite 会把它当成自己的日志——读出来是错乱数据。
fn remove_with_sidecars(path: &Path) -> Result<(), StorageError> {
    for suffix in ["", "-wal", "-shm"] {
        let target: PathBuf = if suffix.is_empty() {
            path.to_path_buf()
        } else {
            PathBuf::from(format!("{}{suffix}", path.display()))
        };
        if target.exists() {
            std::fs::remove_file(&target)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 造一个只有一条会话 + 一条消息的库。
    ///
    /// 用 `Connection` 直接建，不走 `Storage::open`：那条路会跑 L0–L3，
    /// 而这里要造的是"一份备份里的库"，它的来源不需要是"能正常打开的本机库"。
    fn seed(path: &Path, conv: &str, message: &str, text: &str) {
        if path.exists() {
            std::fs::remove_file(path).expect("删旧库");
        }
        let mut conn = Connection::open(path).expect("建库");
        // 走真正的迁移链：手抄 DDL 会漏掉 `ALTER TABLE` 那几列（`parts_json` 就是
        // 这么漏掉的，表现是"表里没有那一列"）。
        crate::migrate::migrate(&mut conn, SCHEMA_VERSION).expect("迁移");
        conn.execute(
            "INSERT INTO conversations
                 (id, title, created_at, updated_at, schema_version, device_origin)
             VALUES (?1, ?2, 1, 1, ?3, 'test')",
            rusqlite::params![conv, text, SCHEMA_VERSION],
        )
        .expect("插会话");
        conn.execute(
            "INSERT INTO messages
                 (id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source, form,
                  tokens, created_at, logical_clock)
             VALUES (?1, ?2, ?3, 'turn', 1, 1, 'user', 'user', 'text', 1, 1, 1)",
            rusqlite::params![message, conv, format!("u-{message}")],
        )
        .expect("插消息");
    }

    fn tmp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("nmoi-merge-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("建临时目录");
        dir.join(name)
    }

    #[test]
    fn merging_into_an_empty_base_brings_everything_over() {
        let src = tmp("src.db");
        let dest = tmp("dest.db");
        seed(&src, "c1", "m1", "会话一");

        let report = merge(None, &src, &dest).expect("合并");
        assert!(report.verified(), "问题：{:?}", report.problems);
        assert_eq!(report.conversations, 1);
        assert_eq!(report.messages, 1);
        assert_eq!(report.skipped_conversations, 0);
    }

    #[test]
    fn a_conversation_that_already_exists_is_skipped_not_replaced() {
        let base = tmp("base.db");
        let src = tmp("src2.db");
        let dest = tmp("dest2.db");
        seed(&base, "same", "m-base", "本机的标题");
        seed(&src, "same", "m-src", "备份里的标题");

        let report = merge(Some(&base), &src, &dest).expect("合并");
        assert!(report.verified(), "问题：{:?}", report.problems);
        // id 撞了：跳过，不覆盖。
        assert_eq!(report.conversations, 0);
        assert_eq!(report.skipped_conversations, 1);
        // 会话被跳过，它的消息也不进来。
        assert_eq!(report.messages, 0);

        let conn = Connection::open(&dest).expect("开结果库");
        let title: String = conn
            .query_row(
                "SELECT title FROM conversations WHERE id = 'same'",
                [],
                |row| row.get(0),
            )
            .expect("读标题");
        assert_eq!(title, "本机的标题", "合并不许改已有会话");
    }

    #[test]
    fn children_follow_their_conversation() {
        let base = tmp("base4.db");
        let src = tmp("src4.db");
        let dest = tmp("dest4.db");
        seed(&base, "keep", "m-keep", "本机的");
        seed(&src, "keep", "m-keep2", "同 id，跳过");
        // 给 src 再加一个**新**会话，带消息、部件、版本、附件、归档、分界线。
        let conn = Connection::open(&src).expect("开 src");
        conn.execute(
            "INSERT INTO conversations
                 (id, title, created_at, updated_at, schema_version, device_origin)
             VALUES ('fresh', '新会话', 2, 2, ?1, 'test')",
            rusqlite::params![SCHEMA_VERSION],
        )
        .expect("插会话");
        conn.execute(
            "INSERT INTO messages
                 (id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source, form,
                  tokens, created_at, logical_clock, version_count)
             VALUES ('m-fresh', 'fresh', 'u-fresh', 'turn', 1, 1, 'user', 'user', 'text',
                     1, 2, 2, 1)",
            [],
        )
        .expect("插消息");
        conn.execute(
            "INSERT INTO message_parts (message_id, part_id, ord, kind, body)
             VALUES ('m-fresh', 'p1', 0, 'text', '{\"text\":\"你好\"}')",
            [],
        )
        .expect("插部件");
        conn.execute(
            "INSERT INTO message_versions
                 (message_id, version_no, origin_message, edited_by_tool, active_view, created_at)
             VALUES ('m-fresh', 1, '你好', 0, 'raw', 2)",
            [],
        )
        .expect("插版本");
        conn.execute(
            "INSERT INTO attachments
                 (id, conv_id, message_id, mime, path, size, created_at, kind)
             VALUES ('a1', 'fresh', 'm-fresh', 'image/png', 'sessions/fresh/chat/a1.png', 12, 2, 'image')",
            [],
        )
        .expect("插附件");
        conn.execute(
            "INSERT INTO archive
                 (ref, conv_id, content, tokens, source, descriptor, origin_session,
                  origin_message, origin_turn, content_hash, created_at)
             VALUES ('r1', 'fresh', '摘要', 3, 'compress', 'd', 'fresh', 'm-fresh', 1, 'h', 2)",
            [],
        )
        .expect("插归档");
        conn.execute(
            "INSERT INTO dividers (id, conv_id, after_seq, kind, created_at)
             VALUES ('d1', 'fresh', 1, 'user', 2)",
            [],
        )
        .expect("插分界线");
        drop(conn);

        let report = merge(Some(&base), &src, &dest).expect("合并");
        assert!(report.verified(), "问题：{:?}", report.problems);
        assert_eq!(report.conversations, 1, "只有 fresh 是新的");
        assert_eq!(report.skipped_conversations, 1, "keep 撞了 id");
        assert_eq!(report.messages, 1, "只有 fresh 的消息进来");
        assert_eq!(report.parts, 1);
        assert_eq!(report.versions, 1);
        assert_eq!(report.attachments, 1);
        assert_eq!(report.archive, 1);
        assert_eq!(report.dividers, 1);

        let conn = Connection::open(&dest).expect("开结果库");
        // 撞 id 的那个会话，它的消息不该被带进来。
        let orphan: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM messages WHERE id = 'm-keep2'",
                [],
                |row| row.get(0),
            )
            .expect("数");
        assert_eq!(orphan, 0, "被跳过会话的消息不该进来");
    }

    /// 合并报告带出 base 的摘要（D596）：本机库没动时与快照一致；再写一条就变。
    #[test]
    fn merge_reports_the_base_digest_that_changes_when_the_base_changes() {
        let base = tmp("base-digest.db");
        let src = tmp("src-digest.db");
        let dest = tmp("dest-digest.db");
        seed(&base, "c1", "m1", "本机");
        seed(&src, "c2", "m2", "备份");
        // 基准摘要与换库前那次快照是**同一种快照**的摘要（都走 backup API，
        // 不是主文件的裸哈希——快照会把 WAL 页并进去，字节与主文件不同）。
        let probe = tmp("probe-digest.db");
        let before = crate::backup::snapshot(&base, &probe).unwrap().digest;

        let report = merge(Some(&base), &src, &dest).expect("合并");
        assert!(report.verified(), "问题：{:?}", report.problems);
        assert_eq!(
            report.base_digest, before,
            "基准摘要该等于合并前那份 base 的快照"
        );

        // 合并之后本机库又写了一条：再快照一次，摘要必须变。
        let conn = Connection::open(&base).unwrap();
        conn.execute(
            "INSERT INTO conversations(id, title, created_at, updated_at, schema_version, device_origin)
             VALUES ('c3', '后来的', 0, 0, ?1, 'test')",
            rusqlite::params![SCHEMA_VERSION],
        )
        .unwrap();
        drop(conn);
        let after = crate::backup::snapshot(&base, &probe).unwrap().digest;
        assert_ne!(report.base_digest, after, "本机库变了，摘要该对不上");
    }

    /// 覆盖模式（base 为空）没有基准摘要。
    #[test]
    fn overwrite_merge_has_no_base_digest() {
        let src = tmp("src-overwrite.db");
        let dest = tmp("dest-overwrite.db");
        seed(&src, "c1", "m1", "备份");
        let report = merge(None, &src, &dest).expect("合并");
        assert!(report.verified(), "问题：{:?}", report.problems);
        assert!(report.base_digest.is_empty());
    }

    #[test]
    fn a_broken_source_leaves_the_base_untouched() {
        let base = tmp("base3.db");
        let src = tmp("src3.db");
        let dest = tmp("dest3.db");
        seed(&base, "c1", "m1", "本机");
        // 造一个不是 SQLite 的"库"。
        std::fs::write(&src, b"this is not a database").expect("写坏文件");

        let before = std::fs::read(&base).expect("读原库");
        let result = merge(Some(&base), &src, &dest);
        let after = std::fs::read(&base).expect("再读原库");
        assert_eq!(before, after, "base 一个字节都不许动");
        // 要么报错、要么报问题；总之不能"看起来成功"。
        if let Ok(report) = result {
            assert!(!report.verified(), "坏源库不该校验通过");
        }
    }
}
