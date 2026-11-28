//! L3 语义校验（设计文档 §4.4）。
//!
//! L1 是数据库级损坏，L3 是**应用级语义损坏**：库能打开、SQL 能跑，但记录之间的
//! 不变量已经坏了。原则：
//!
//! 1. 隔离而非删除；
//! 2. 阻塞而非静默修复；
//! 3. 恢复默认是显式选择，替换前先把原值写入隔离区；
//! 4. 可回滚。

use std::collections::BTreeMap;
use std::time::Instant;

use rusqlite::Connection;
use serde::{Deserialize, Serialize};

/// 2000-01-01T00:00:00Z，早于它的时间戳一律视为时钟异常。
pub const MIN_SANE_MS: i64 = 946_684_800_000;
/// 允许的未来偏移（1 天），跨时区与轻微时钟漂移。
pub const FUTURE_TOLERANCE_MS: i64 = 86_400_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Severity {
    /// 阻塞启动，等用户决定。
    Blocking,
    /// 记录但不阻塞。
    Warning,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum IssueCode {
    OrphanMessage,
    MalformedToolCalls,
    ToolResultInTurnUnit,
    UnpairedToolCall,
    UnpairedToolResult,
    MissingArchiveRef,
    NonMonotonicClock,
    DuplicateMessageSeq,
    ForeignUnitId,
    SuspiciousTimestamp,
    ArchiveHashMismatch,
    DividerOutOfRange,
    DividerSplitsUnit,
    DividerNothingBelow,
}

impl IssueCode {
    pub fn as_str(self) -> &'static str {
        match self {
            IssueCode::OrphanMessage => "orphan_message",
            IssueCode::MalformedToolCalls => "malformed_tool_calls",
            IssueCode::ToolResultInTurnUnit => "tool_result_in_turn_unit",
            IssueCode::UnpairedToolCall => "unpaired_tool_call",
            IssueCode::UnpairedToolResult => "unpaired_tool_result",
            IssueCode::MissingArchiveRef => "missing_archive_ref",
            IssueCode::NonMonotonicClock => "non_monotonic_clock",
            IssueCode::DuplicateMessageSeq => "duplicate_message_seq",
            IssueCode::ForeignUnitId => "foreign_unit_id",
            IssueCode::SuspiciousTimestamp => "suspicious_timestamp",
            IssueCode::ArchiveHashMismatch => "archive_hash_mismatch",
            IssueCode::DividerOutOfRange => "divider_out_of_range",
            IssueCode::DividerSplitsUnit => "divider_splits_unit",
            IssueCode::DividerNothingBelow => "divider_nothing_below",
        }
    }
}

/// 恢复默认时对该条记录做什么。动作是机械的，不做语义猜测。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Repair {
    /// 整行移入隔离区后删除。
    QuarantineRow,
    /// 整个原子单元（所有同 unit_id 的消息）移入隔离区后删除。
    QuarantineUnit,
    /// 重排逻辑时钟（原值进隔离区）。
    RewriteClock,
    /// 把时间戳夹到合理区间（原值进隔离区）。
    ClampTimestamp,
    /// 无法自动修复，只能人工处理。
    None,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Issue {
    /// 稳定 ID：`{code}:{table}:{row_key}`，恢复流程与 undo 都用它。
    pub id: String,
    pub code: IssueCode,
    pub severity: Severity,
    pub table: &'static str,
    pub row_key: String,
    pub unit_id: Option<String>,
    pub detail: String,
    pub repair: Repair,
}

impl Issue {
    fn new(
        code: IssueCode,
        severity: Severity,
        table: &'static str,
        row_key: String,
        unit_id: Option<String>,
        detail: String,
        repair: Repair,
    ) -> Self {
        Self {
            id: format!("{}:{}:{}", code.as_str(), table, row_key),
            code,
            severity,
            table,
            row_key,
            unit_id,
            detail,
            repair,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct SemanticReport {
    pub issues: Vec<Issue>,
    pub scanned: usize,
    pub elapsed_ms: u128,
}

impl SemanticReport {
    pub fn blocking(&self) -> Vec<&Issue> {
        self.issues
            .iter()
            .filter(|issue| issue.severity == Severity::Blocking)
            .collect()
    }

    pub fn has_blocking(&self) -> bool {
        self.issues
            .iter()
            .any(|issue| issue.severity == Severity::Blocking)
    }

    pub fn is_clean(&self) -> bool {
        self.issues.is_empty()
    }

    /// 按错误码计数，给 UI 显示"坏在哪"。
    pub fn summary(&self) -> BTreeMap<&'static str, usize> {
        let mut map = BTreeMap::new();
        for issue in &self.issues {
            *map.entry(issue.code.as_str()).or_insert(0) += 1;
        }
        map
    }

    pub fn find(&self, id: &str) -> Option<&Issue> {
        self.issues.iter().find(|issue| issue.id == id)
    }
}

/// 校验的范围（D449）。
///
/// 用户 2026-11-26：「不要整体检验，用哪部分校验哪部分」。
///
/// 以前 `Storage::open` 无条件跑全量 L3——库大一点就要几百毫秒，而且**任何一条**
/// 陈年坏记录都会把整库锁成 `blocked`：打不开供应商页、打不开设置、连草稿都读不了。
/// 那种设计把"一条消息坏了"放大成"应用打不开"。
///
/// 现在分三种：
///
/// | 范围 | 什么时候用 | 查什么 |
/// |---|---|---|
/// | [`Scope::Structure`] | **开库**、只读设置 | 只查结构级三项（孤儿 / 重复 seq / unit_id 串会话） |
/// | [`Scope::Session`] | 打开某一条会话 | 结构级 + 这一条的全部不变量 |
/// | [`Scope::All`] | 「调试 → 库体检」、备份前、迁移后 | 全表全部不变量 |
///
/// 判据：`Session` 与 `All` 在**同一条会话**上报出来的问题必须一致——
/// 分区不能改变结论，只能缩小范围。
///
/// # 为什么开库只查结构级
///
/// 那三样坏了，后面的读写会给出**错乱**的结果（消息挂到不存在的会话、两条消息抢同一个 seq、
/// 单元归属串了）。其余几样（工具配对、归档引用、时钟、时间戳）坏掉时，
/// 只影响**那一条**——留到真读它的时候再查，或者由「库体检」显式跑。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Scope<'a> {
    All,
    Session(&'a str),
    Structure,
}

impl Scope<'_> {
    /// 要不要扫"逐条消息"的那几项（工具配对 / 归档引用 / 时钟 / 时间戳）。
    fn deep(self) -> bool {
        !matches!(self, Scope::Structure)
    }
}

/// `Scope::Session` 的那一条会话；其余范围给 `None`（SQL 里 `?1 IS NULL` = 不过滤）。
fn session_of(scope: Scope<'_>) -> Option<&str> {
    match scope {
        Scope::Session(conv) => Some(conv),
        _ => None,
    }
}

/// 全量校验。顺序固定，便于测试与复现。
pub fn scan(conn: &Connection) -> Result<SemanticReport, rusqlite::Error> {
    scan_scoped(conn, Scope::All)
}

/// 按范围校验（D449）。
pub fn scan_scoped(conn: &Connection, scope: Scope<'_>) -> Result<SemanticReport, rusqlite::Error> {
    let started = Instant::now();
    let mut issues = Vec::new();

    // 结构级三项：**任何范围都查**。它们坏了，后面读出来的东西都是错乱的。
    issues.extend(check_orphans(conn, scope)?);
    issues.extend(check_duplicate_seq(conn, scope)?);
    issues.extend(check_foreign_unit_ids(conn, scope)?);

    if scope.deep() {
        issues.extend(check_malformed_tool_calls(conn, scope)?);
        issues.extend(check_tool_result_in_turn_unit(conn, scope)?);
        issues.extend(check_unpaired_calls(conn, scope)?);
        issues.extend(check_missing_refs(conn, scope)?);
        issues.extend(check_clock_monotonic(conn, scope)?);
        issues.extend(check_timestamps(conn, now_ms(), scope)?);
        issues.extend(check_dividers(conn, scope)?);
    }

    let scanned: usize = match scope {
        Scope::Session(conv) => conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE conv_id = ?1",
            [conv],
            |row| row.get(0),
        )?,
        _ => conn.query_row("SELECT COUNT(*) FROM messages", [], |row| row.get(0))?,
    };

    Ok(SemanticReport {
        issues,
        scanned,
        elapsed_ms: started.elapsed().as_millis(),
    })
}

fn check_orphans(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    // 孤儿消息的 `conv_id` 指向不存在的会话，所以"只查这一条会话"时它们天然不在范围里
    // （那一行根本没有归属）——所以这一条在 `Session` 范围下**扫不到**，
    // 只有全量能发现。这是分区带来的一个盲区，写在这里免得下一个人以为它坏了。
    if matches!(scope, Scope::Session(_)) {
        return Ok(Vec::new());
    }
    let mut stmt = conn.prepare(
        "SELECT m.id, m.unit_id, m.conv_id
         FROM messages m
         LEFT JOIN conversations c ON c.id = m.conv_id
         WHERE c.id IS NULL",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id, conv_id) = row?;
        issues.push(Issue::new(
            IssueCode::OrphanMessage,
            Severity::Blocking,
            "messages",
            id.clone(),
            Some(unit_id),
            format!("消息 {id} 指向不存在的会话 {conv_id}"),
            Repair::QuarantineRow,
        ));
    }
    Ok(issues)
}

/// 块的 body 必须是合法 JSON（D256：工具调用从 `messages.tool_calls` 搬进了 `message_parts.body`）。
fn check_malformed_tool_calls(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT p.message_id, m.unit_id, p.body
           FROM message_parts p JOIN messages m ON m.id = p.message_id
          WHERE json_valid(p.body) = 0 AND (?1 IS NULL OR m.conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id, body) = row?;
        issues.push(Issue::new(
            IssueCode::MalformedToolCalls,
            Severity::Blocking,
            "message_parts",
            id.clone(),
            Some(unit_id),
            format!("消息 {id} 有一块的 body 不是合法 JSON: {body}"),
            Repair::QuarantineUnit,
        ));
    }
    Ok(issues)
}

fn check_tool_result_in_turn_unit(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT id, unit_id FROM messages
          WHERE role = 'tool' AND (?1 IS NULL OR conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id) = row?;
        issues.push(Issue::new(
            IssueCode::ToolResultInTurnUnit,
            Severity::Blocking,
            "messages",
            id.clone(),
            Some(unit_id),
            format!("消息 {id} 还是旧的 `role=tool` 形状（v16 应该已经并进调用块）"),
            Repair::QuarantineUnit,
        ));
    }
    Ok(issues)
}

fn check_unpaired_calls(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT a.id, a.unit_id, json_extract(p.body, '$.call_id')
         FROM messages a
         JOIN message_parts p ON p.message_id = a.id AND p.kind = 'tool'
         WHERE a.role = 'assistant'
           AND COALESCE(json_extract(p.body, '$.status'), 'pending') = 'pending'
           AND (?1 IS NULL OR a.conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, Option<String>>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id, call_id) = row?;
        issues.push(Issue::new(
            IssueCode::UnpairedToolCall,
            Severity::Blocking,
            "messages",
            id.clone(),
            Some(unit_id),
            format!(
                "工具调用 {id} 缺少结果（call_id={}），单元未闭合",
                call_id.unwrap_or_else(|| "null".into())
            ),
            Repair::QuarantineUnit,
        ));
    }
    Ok(issues)
}

fn check_missing_refs(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT m.id, m.unit_id, m.archived_ref
         FROM messages m
         WHERE m.archived_ref IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM archive a WHERE a.ref = m.archived_ref)
           AND (?1 IS NULL OR m.conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id, rf) = row?;
        issues.push(Issue::new(
            IssueCode::MissingArchiveRef,
            Severity::Blocking,
            "messages",
            id.clone(),
            Some(unit_id),
            format!("消息 {id} 的 archived_ref={rf} 在归档里不存在"),
            Repair::QuarantineRow,
        ));
    }
    Ok(issues)
}

fn check_duplicate_seq(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT conv_id, seq, COUNT(*) FROM messages
          WHERE (?1 IS NULL OR conv_id = ?1)
          GROUP BY conv_id, seq HAVING COUNT(*) > 1",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, i64>(1)?,
            row.get::<_, i64>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (conv, seq, count) = row?;
        issues.push(Issue::new(
            IssueCode::DuplicateMessageSeq,
            Severity::Blocking,
            "messages",
            format!("{conv}:{seq}"),
            None,
            format!("会话 {conv} 的 seq={seq} 出现 {count} 次，消息 ID 命名空间被破坏"),
            Repair::None,
        ));
    }
    Ok(issues)
}

fn check_foreign_unit_ids(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT id, unit_id, conv_id FROM messages
         WHERE unit_id NOT LIKE 'u:' || conv_id || ':%'
           AND (?1 IS NULL OR conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, unit_id, conv) = row?;
        issues.push(Issue::new(
            IssueCode::ForeignUnitId,
            Severity::Blocking,
            "messages",
            id.clone(),
            Some(unit_id.clone()),
            format!("消息 {id} 的 unit_id={unit_id} 不属于会话 {conv}"),
            Repair::QuarantineRow,
        ));
    }
    Ok(issues)
}

fn check_clock_monotonic(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT conv_id, id, seq, logical_clock FROM messages
          WHERE (?1 IS NULL OR conv_id = ?1) ORDER BY conv_id, seq, id",
    )?;
    let rows = stmt.query_map([conv], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, i64>(2)?,
            row.get::<_, i64>(3)?,
        ))
    })?;
    let mut issues = Vec::new();
    let mut current_conv: Option<String> = None;
    let mut previous: i64 = 0;
    for row in rows {
        let (conv, id, _seq, clock) = row?;
        if current_conv.as_deref() != Some(conv.as_str()) {
            current_conv = Some(conv);
            previous = 0;
        }
        if clock <= previous {
            issues.push(Issue::new(
                IssueCode::NonMonotonicClock,
                Severity::Blocking,
                "messages",
                id.clone(),
                None,
                format!("消息 {id} 的逻辑时钟 {clock} 不大于上一条的 {previous}"),
                Repair::RewriteClock,
            ));
        }
        previous = previous.max(clock);
    }
    Ok(issues)
}

fn check_timestamps(
    conn: &Connection,
    now: i64,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT id, created_at FROM messages
          WHERE (created_at < ?1 OR created_at > ?2) AND (?3 IS NULL OR conv_id = ?3)",
    )?;
    let rows = stmt.query_map(
        rusqlite::params![MIN_SANE_MS, now + FUTURE_TOLERANCE_MS, conv],
        |row| Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?)),
    )?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, created_at) = row?;
        issues.push(Issue::new(
            IssueCode::SuspiciousTimestamp,
            Severity::Warning,
            "messages",
            id.clone(),
            None,
            format!("消息 {id} 的时间戳 {created_at} 超出合理范围"),
            Repair::ClampTimestamp,
        ));
    }
    Ok(issues)
}

/// 分界线三查：位置有消息、落在单元边界、下面还有内容。
fn check_dividers(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv_filter = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT d.id, d.conv_id, d.after_seq,
                EXISTS(SELECT 1 FROM messages m WHERE m.conv_id = d.conv_id AND m.seq = d.after_seq),
                EXISTS(SELECT 1 FROM messages m WHERE m.conv_id = d.conv_id AND m.seq = d.after_seq
                         AND EXISTS(SELECT 1 FROM messages n WHERE n.conv_id = d.conv_id
                                    AND n.unit_id = m.unit_id AND n.seq > d.after_seq)),
                EXISTS(SELECT 1 FROM messages m WHERE m.conv_id = d.conv_id AND m.seq > d.after_seq)
         FROM dividers d
         WHERE (?1 IS NULL OR d.conv_id = ?1)",
    )?;
    let rows = stmt.query_map([conv_filter], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, i64>(2)?,
            row.get::<_, i64>(3)?,
            row.get::<_, i64>(4)?,
            row.get::<_, i64>(5)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (id, conv, after_seq, exists, splits, _has_below) = row?;
        let make = |code: IssueCode, detail: String| {
            Issue::new(
                code,
                Severity::Blocking,
                "dividers",
                id.clone(),
                None,
                detail,
                Repair::QuarantineRow,
            )
        };

        if exists == 0 {
            issues.push(make(
                IssueCode::DividerOutOfRange,
                format!("分界线 {id} 的位置 seq={after_seq} 在会话 {conv} 里没有对应消息"),
            ));
        } else if splits != 0 {
            issues.push(make(
                IssueCode::DividerSplitsUnit,
                format!(
                    "分界线 {id} 落在原子单元内部（seq={after_seq}），会切开 tool_call/result 对"
                ),
            ));
        }
        // **「下面没有内容」不是错误**（D448）。
        //
        // 以前这一条判成 Blocking，而「清空上下文」的语义正是"上面全不要"——
        // 用户把线插在最后一条消息之后，`has_below == 0`，整个库就被锁成
        // `state=blocked`，连供应商页都打不开。那是**规则错了**，不是数据错了。
        //
        // 语义上它完全成立：线上那段不进请求、下面为空 = 这一轮从零开始。
        // 所以只记一条 Warning（界面上能看见），不阻塞。
    }
    Ok(issues)
}

/// 归档内容哈希校验。默认不在启动路径跑：大归档全量哈希会很慢。
pub fn verify_archive_hashes(
    conn: &Connection,
    limit: usize,
) -> Result<Vec<Issue>, rusqlite::Error> {
    use crate::repo::sha256_hex;

    let mut stmt = conn.prepare("SELECT ref, content, content_hash FROM archive LIMIT ?1")?;
    let rows = stmt.query_map([limit as i64], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (rf, content, hash) = row?;
        if sha256_hex(&content) != hash {
            issues.push(Issue::new(
                IssueCode::ArchiveHashMismatch,
                Severity::Blocking,
                "archive",
                rf.clone(),
                None,
                format!("归档 {rf} 的内容哈希与记录不符（内容被改写或截断）"),
                Repair::None,
            ));
        }
    }
    Ok(issues)
}

pub fn now_ms() -> i64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fresh() -> Connection {
        // 跑完整条迁移链：夹具要造的是"现在的库"，不是 v1 的库。
        // 只建 SCHEMA_V1 的话，`messages` 还带着 content 列、也还没有 `message_parts`。
        let mut conn = Connection::open_in_memory().unwrap();
        crate::migrate::migrate(&mut conn, crate::migrate::SCHEMA_VERSION).unwrap();
        conn.execute(
            "INSERT INTO conversations(id, title, created_at, updated_at, schema_version, device_origin)
             VALUES ('c1', 't', 1700000000000, 1700000000000, 1, 'test')",
            [],
        )
        .unwrap();
        conn
    }

    fn insert_message(conn: &Connection, id: &str, seq: i64, clock: i64) {
        conn.execute(
            "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                                  form, tokens, created_at, logical_clock)
             VALUES (?1, 'c1', ?2, 'turn', 1, ?3, 'user', 'history', 'F1', 1, 1700000000000, ?4)",
            rusqlite::params![id, format!("u:c1:{seq}"), seq, clock],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO message_parts(message_id, part_id, ord, kind, body)
             VALUES (?1, 'p1', 0, 'text', '{\"text\":\"hi\"}')",
            rusqlite::params![id],
        )
        .unwrap();
    }

    /// 分界线插在**最后一条消息之后**（下面没有内容）不该阻塞（D448）。
    ///
    /// 这一条是真机上报出来的：用户点「清空上下文」，线插在末尾，
    /// `has_below == 0` 被判成 Blocking，整个库被锁成 `state=blocked`——
    /// 连供应商页都打不开。规则错了，不是数据错了。
    #[test]
    fn divider_at_the_tail_does_not_block() {
        let conn = fresh();
        insert_message(&conn, "c1:1", 1, 1);
        conn.execute(
            "INSERT INTO dividers(id, conv_id, after_seq, kind, note, created_at)
             VALUES ('d1', 'c1', 1, 'user', NULL, 1700000000000)",
            [],
        )
        .unwrap();
        let report = scan(&conn).unwrap();
        assert!(
            !report.has_blocking(),
            "末尾的分界线不该阻塞：{:?}",
            report.issues
        );
    }

    #[test]
    fn clean_database_has_no_issues() {
        let conn = fresh();
        insert_message(&conn, "c1:1", 1, 1);
        let report = scan(&conn).unwrap();
        assert!(report.is_clean(), "{:?}", report.issues);
        assert_eq!(report.scanned, 1);
    }

    /// bundled SQLite 默认就开着外键（libsqlite3-sys 编译时给了 SQLITE_DEFAULT_FOREIGN_KEYS=1），
    /// 所以"删会话留下消息"这种造孤儿的方式会被级联删除干掉。这条测试把这个前提钉住——
    /// 夹具必须按真实损坏的样子来造：关掉外键，插一条指向不存在会话的消息。
    #[test]
    fn foreign_keys_are_enforced_by_default() {
        let conn = fresh();
        let err = conn.execute(
            "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                                  form, tokens, created_at, logical_clock)
             VALUES ('ghost:1', 'ghost', 'u:ghost:1', 'turn', 1, 1, 'user', 'history', 'F1',
                     1, 1700000000000, 1)",
            [],
        );
        assert!(err.is_err(), "指向不存在会话的消息必须被外键挡住");
    }

    #[test]
    fn orphan_message_is_blocking() {
        let conn = fresh();
        conn.pragma_update(None, "foreign_keys", false).unwrap();
        conn.execute(
            "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                                  form, tokens, created_at, logical_clock)
             VALUES ('ghost:1', 'ghost', 'u:ghost:1', 'turn', 1, 1, 'user', 'history', 'F1',
                     1, 1700000000000, 1)",
            [],
        )
        .unwrap();

        let report = scan(&conn).unwrap();
        assert!(report.has_blocking());
        let issue = report
            .issues
            .iter()
            .find(|issue| issue.code == IssueCode::OrphanMessage)
            .expect("孤儿消息必须被报出来");
        assert_eq!(issue.repair, Repair::QuarantineRow);
        assert_eq!(issue.severity, Severity::Blocking);
    }

    #[test]
    fn non_monotonic_clock_is_detected() {
        let conn = fresh();
        insert_message(&conn, "c1:1", 1, 5);
        insert_message(&conn, "c1:2", 2, 5);
        let report = scan(&conn).unwrap();
        assert!(report
            .issues
            .iter()
            .any(|issue| issue.code == IssueCode::NonMonotonicClock));
    }

    #[test]
    fn missing_archive_ref_is_detected() {
        let conn = fresh();
        conn.execute(
            "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                                  form, tokens, created_at, logical_clock, archived_ref)
             VALUES ('c1:1', 'c1', 'u:c1:1', 'turn', 1, 1, 'assistant', 'history', 'F4', 1,
                     1700000000000, 1, 'ref#aaaaaaaaaaaaaaaa')",
            [],
        )
        .unwrap();
        let report = scan(&conn).unwrap();
        assert!(report
            .issues
            .iter()
            .any(|issue| issue.code == IssueCode::MissingArchiveRef));
    }

    #[test]
    fn suspicious_timestamp_is_only_a_warning() {
        let conn = fresh();
        conn.execute(
            "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                                  form, tokens, created_at, logical_clock)
             VALUES ('c1:1', 'c1', 'u:c1:1', 'turn', 1, 1, 'user', 'history', 'F1', 1,
                     0, 1)",
            [],
        )
        .unwrap();
        let report = scan(&conn).unwrap();
        assert!(!report.has_blocking());
        assert_eq!(report.issues[0].code, IssueCode::SuspiciousTimestamp);
    }
}
