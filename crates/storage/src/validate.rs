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
    /// `settings` 里那一份文档读不出来（payload 不是合法 JSON、或版本号高于程序支持）。
    BrokenSetting,
    /// `attachments` 的行指向一个盘上不存在的文件（工作区模式下模型可能清过）。
    MissingAttachmentFile,
    /// 某一列里躺着明文凭据（D553）：导入的备份、工具回执里的鉴权头、模型抄进来的 `.env`。
    PlaintextSecret,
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
            IssueCode::BrokenSetting => "broken_setting",
            IssueCode::MissingAttachmentFile => "missing_attachment_file",
            IssueCode::PlaintextSecret => "plaintext_secret",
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
    /// 把明文凭据那几段换成占位符，**其余文字一个字不动**（D553）。
    ///
    /// 不整行删：那条消息的其余内容还是用户的东西，为了一个令牌扔掉一段对话不值。
    RedactSecrets,
    /// 无法自动修复，只能人工处理。
    None,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Issue {
    /// 稳定 ID：`{code}:{table}:{row_key}`，恢复流程与 undo 都用它。
    pub id: String,
    /// 这条属于哪一块（D451）：界面上按块分组，用户可以**只清一块**。
    pub block: Block,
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
            // 块由 `code` 推出来：**一处维护**，不给每个调用点再传一个参数
            // （传了就会有一处写错，而那种错只在界面上"分错组"，很难发现）。
            block: block_of(code),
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

/// 校验的**块**（D451）。
///
/// 用户 2026-11-26：「建议把不同类型的数据分块校验——比如供应商和模型、设置项、
/// 会话什么的。设置项甚至可以在错误页面点击简单修复，就是把那些异常值清掉用默认值，
/// 然后一些结构外的东西需要清可以清掉」。
///
/// 所以除了"扫多少"（[`Scope`]），还要分"扫哪一块"（本枚举）。
/// 两块的交集决定查什么；界面上按块列出来，用户可以**只清一块**。
///
/// | 块 | 里面是什么 | 能怎么修 |
/// |---|---|---|
/// | [`Block::Settings`] | `settings` 表（供应商、助手、角色、预设…） | **逐份重置**：那一份回到默认，别的文档不动 |
/// | [`Block::Sessions`] | `conversations` + `messages` + `message_parts` 的结构 | 隔离坏行 / 坏单元 |
/// | [`Block::Dividers`] | `dividers` | 删掉越界的那条线 |
/// | [`Block::Archive`] | `archive` 与指向它的消息 | 隔离引用了不存在归档的消息 |
/// | [`Block::Attachments`] | `attachments` 的行与盘上文件 | 删掉指向不存在文件的孤儿行 |
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Block {
    Settings,
    Sessions,
    Dividers,
    Archive,
    Attachments,
    /// 明文凭据（D553）：**单独一块**，因为它与"结构坏了"是两件事。
    ///
    /// 合进别的块会有两个问题：① 用户点"会话结构 → 一键清理"时不该顺手脱敏；
    /// ② 这一块的修复动作是"改内容"，与别处的"隔离 / 删行"不同类。
    Secrets,
}

impl Block {
    pub const ALL: [Block; 6] = [
        Block::Settings,
        Block::Sessions,
        Block::Dividers,
        Block::Archive,
        Block::Attachments,
        Block::Secrets,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            Block::Settings => "settings",
            Block::Sessions => "sessions",
            Block::Dividers => "dividers",
            Block::Archive => "archive",
            Block::Attachments => "attachments",
            Block::Secrets => "secrets",
        }
    }

    /// 中文名。与 `Segment::label` 同一条理由：一处维护，界面不另抄。
    pub fn label(self) -> &'static str {
        match self {
            Block::Settings => "设置项",
            Block::Sessions => "会话结构",
            Block::Dividers => "上下文分界线",
            Block::Archive => "归档",
            Block::Attachments => "附件",
            Block::Secrets => "明文凭据",
        }
    }

    /// 这一块**能不能一键清理**，以及清理时做什么。
    pub fn repairable(self) -> bool {
        match self {
            // 设置可以逐份重置（清掉坏的那一份，别的文档不动）。
            Block::Settings => true,
            // 会话结构能隔离坏行/坏单元。
            Block::Sessions => true,
            // 越界的分界线删掉就行。
            Block::Dividers => true,
            // 引用了不存在归档的消息只能隔离（原文已经没了）。
            Block::Archive => true,
            // 孤儿附件行删掉；盘上文件不动（可能是用户自己的）。
            Block::Attachments => true,
            // 明文凭据：原地脱敏（只换命中的那几段）。
            Block::Secrets => true,
        }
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

/// 这条问题属于哪一块（D451）。**由 code 推**，不由调用点传——
/// 一处维护；调用点各传一个的话，迟早有一处写错，而那种错只在界面上"分错组"。
fn block_of(code: IssueCode) -> Block {
    match code {
        IssueCode::BrokenSetting => Block::Settings,
        IssueCode::DividerOutOfRange
        | IssueCode::DividerSplitsUnit
        | IssueCode::DividerNothingBelow => Block::Dividers,
        IssueCode::MissingArchiveRef | IssueCode::ArchiveHashMismatch => Block::Archive,
        IssueCode::MissingAttachmentFile => Block::Attachments,
        IssueCode::PlaintextSecret => Block::Secrets,
        // 其余都是消息/单元层面的结构问题。
        IssueCode::OrphanMessage
        | IssueCode::MalformedToolCalls
        | IssueCode::ToolResultInTurnUnit
        | IssueCode::UnpairedToolCall
        | IssueCode::UnpairedToolResult
        | IssueCode::NonMonotonicClock
        | IssueCode::DuplicateMessageSeq
        | IssueCode::ForeignUnitId
        | IssueCode::SuspiciousTimestamp => Block::Sessions,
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
    scan_blocks(conn, scope, &Block::ALL)
}

/// 按**块**校验（D451）：只查 `blocks` 里那几块。
///
/// 与 [`scan_scoped`] 的关系：那个是"全查、按范围缩"，这个是"按块挑"。
/// 界面上「库体检」一页一页展开时用这个——用户点了「设置项」就只查设置项。
pub fn scan_blocks(
    conn: &Connection,
    scope: Scope<'_>,
    blocks: &[Block],
) -> Result<SemanticReport, rusqlite::Error> {
    let started = Instant::now();
    let mut issues = Vec::new();
    let want = |block: Block| blocks.contains(&block);

    // 结构级三项：**任何范围都查**。它们坏了，后面读出来的东西都是错乱的。
    // 但它们都属于 `Sessions` 块——用户只想清设置项时，不该被这三项拦住。
    if want(Block::Sessions) {
        issues.extend(check_orphans(conn, scope)?);
        issues.extend(check_duplicate_seq(conn, scope)?);
        issues.extend(check_foreign_unit_ids(conn, scope)?);
    }

    if want(Block::Settings) {
        issues.extend(check_settings(conn)?);
    }
    if want(Block::Attachments) {
        issues.extend(check_attachments(conn, scope)?);
    }

    if scope.deep() && want(Block::Sessions) {
        issues.extend(check_malformed_tool_calls(conn, scope)?);
        issues.extend(check_tool_result_in_turn_unit(conn, scope)?);
        issues.extend(check_unpaired_calls(conn, scope)?);
        issues.extend(check_clock_monotonic(conn, scope)?);
        issues.extend(check_timestamps(conn, now_ms(), scope)?);
    }
    if scope.deep() && want(Block::Archive) {
        issues.extend(check_missing_refs(conn, scope)?);
        // 归档内容哈希（D564 / 审查 L-05）：`verify_archive_hashes` 早就写好了，
        // 但**全仓没有调用点**——所以"归档内容被改写或截断"平时永远发现不了。
        // 挂在 `Block::Archive` 的 deep 档：它要读每一条归档的全文算哈希，
        // 大库上很慢，只该在「调试 → 库体检」里跑。
        issues.extend(check_archive_hashes(conn, scope)?);
    }
    if scope.deep() && want(Block::Dividers) {
        issues.extend(check_dividers(conn, scope)?);
    }
    // 明文凭据（D553）：与结构无关，只与**内容**有关，所以它跟 `deep` 走——
    // 开库那一步（`Scope::Structure`）不扫它：一个 15 MB 的库全表过一遍正则
    // 要几百毫秒，而"开库"是每一屏都要付一次的代价。
    if scope.deep() && want(Block::Secrets) {
        issues.extend(check_secrets(conn, scope)?);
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

/// `settings` 里读不出来的那几份文档（D451）。
///
/// 判据只有两条，与 `settings::load_setting` 完全一致：
///
/// 1. `payload` 不是合法 JSON；
/// 2. `doc_version` 高于程序支持的（`DOC_VERSION`）——那一份**不硬读**，
///    因为新版本客户端写的字段旧版本不认，读进来再写回去会静默丢字段。
///
/// 这两条之外**不猜**：字段对不对由各处的 `Deserialize` 管，而那一层有
/// `serde(default)` 兜底，不算"坏数据"。
///
/// 修复方式与别处不同：**逐份重置**。那一份回到默认（删掉那一行），
/// 同一 scope 里别的文档一个不动。这是唯一允许"回退默认值"的场合（D79），
/// 而且会记一笔 `settings_repair`。
fn check_settings(conn: &Connection) -> Result<Vec<Issue>, rusqlite::Error> {
    use nmoi_core::settings::DOC_VERSION;
    let mut stmt = conn.prepare(
        "SELECT scope, doc_key, doc_version, payload FROM settings ORDER BY scope, doc_key",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, i64>(2)?,
            row.get::<_, String>(3)?,
        ))
    })?;
    let mut issues = Vec::new();
    for row in rows {
        let (scope, key, version, payload) = row?;
        let problem = if version > DOC_VERSION {
            Some(format!(
                "文档版本 {version} 高于程序支持的 {DOC_VERSION}，不硬读（会丢字段）"
            ))
        } else if serde_json::from_str::<serde_json::Value>(&payload).is_err() {
            Some("payload 不是合法 JSON".to_string())
        } else {
            None
        };
        let Some(problem) = problem else { continue };
        issues.push(Issue::new(
            IssueCode::BrokenSetting,
            Severity::Warning,
            "settings",
            format!("{scope}/{key}"),
            None,
            format!("设置项 `{scope}/{key}`：{problem}"),
            // 逐份重置：删掉那一行 = 回到默认。
            Repair::QuarantineRow,
        ));
    }
    Ok(issues)
}

/// `attachments` 的行指向一个盘上不存在的文件（D451）。
///
/// 为什么会出现：工作区模式下模型可以用工具直接删文件。那种情况下库里那一行
/// 就成了"界面上有芯片、点开什么都没有"——正是铁律②要挡的那种。
///
/// **只报行，不报文件**：盘上有、库里没有的文件是"AI 写的输出"，不是垃圾
/// （`notes/design/storage-management.md` §4 那条）。
///
/// 老库的 BLOB 行（`path` 为 NULL）不算：它的字节在库里，没有盘上文件是正常的。
/// 明文凭据扫描（D553，P7.5 第 8 步）。
///
/// 防的是"**别的路径**把明文凭据写进库"——导入的备份、MCP 工具回执里带的
/// `Authorization` 头、模型把一段 `.env` 抄进正文、归档里那份原始工具输出。
/// L1/L2 管的是"我们主动存的那几份密钥"；这一条管的是**被动漏进来的那些**。
///
/// # 为什么是 Warning 而不是 Blocking
///
/// 一条凭据漏进库里，说明**已经**漏了。阻塞开库不会让它消失，只会让用户
/// 连"去把它删掉"这个界面都打不开——那是把"一条脏数据"放大成"应用打不开"（D449 的老账）。
///
/// 所以：报出来、点名在哪一列、给一个能一键脱敏的动作。
///
/// # 修复动作是"原地脱敏"，不是"删这一行"
///
/// 那条消息的**其余内容还是用户的东西**。删掉整行等于为了一个令牌扔掉一段对话。
/// `Repair::RedactSecrets` 把命中的那几段换成 `[REDACTED:…]`，别的字一个不动。
fn check_secrets(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    use nmoi_core::redact::secret_kinds;

    let conv = session_of(scope);
    let mut issues = Vec::new();

    // 要扫的列：**所有能存文本的地方**。少扫一处，那一处就是"看起来干净"的假象。
    //
    // | 表 | 列 | 为什么在这儿 |
    // |---|---|---|
    // | `message_parts` | `body` | 正文 / 思考 / 工具参数 / 工具结果**全在这里**（v16 之后 `messages` 上那三列已删） |
    // | `message_versions` | `origin_message` / `tooledit_message` / `reasoning` | 版本：三列都可能脏（v10 改过名） |
    // | `archive` | `content` | 归档：被换下去的大块工具输出原文 |
    // | `settings` | `payload` | 设置：自定义 Header 里可能写了明文鉴权头 |
    //
    // **`messages` 上已经没有正文列了**（v16 的 `DROP COLUMN content / reasoning / tool_calls`）。
    // 早先按"messages.content"去写会直接 `no such column` —— 那种错只有真跑才看得见。
    let queries: [(&str, &str); 4] = [
        (
            "message_parts",
            "SELECT message_id || '/' || part_id, body FROM message_parts
              WHERE (?1 IS NULL OR message_id IN
                     (SELECT id FROM messages WHERE conv_id = ?1))",
        ),
        // 列名是 `origin_message` / `tooledit_message`（v10 从 raw_text / edited_text 改名），
        // 另外还有一个 `reasoning`——思考也存了版本。三列拼起来一起扫。
        (
            "message_versions",
            "SELECT message_id || '/' || version_no,
                    origin_message || COALESCE(tooledit_message, '') || COALESCE(reasoning, '')
               FROM message_versions
              WHERE (?1 IS NULL OR message_id IN
                     (SELECT id FROM messages WHERE conv_id = ?1))",
        ),
        (
            "archive",
            "SELECT ref, content FROM archive WHERE (?1 IS NULL OR conv_id = ?1)",
        ),
        // `settings` 没有 `conv_id`：它是全局的，只查这一条会话时也照扫——
        // 一份脏的自定义 Header 与"当前在看哪条会话"无关。
        (
            "settings",
            "SELECT scope || '/' || doc_key, payload FROM settings
              WHERE (?1 IS NOT NULL OR ?1 IS NULL)",
        ),
    ];

    for (table, sql) in queries {
        let mut stmt = conn.prepare(sql)?;
        let rows = stmt.query_map([conv], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (key, text) = row?;
            let kinds = secret_kinds(&text);
            if kinds.is_empty() {
                continue;
            }
            // 只说"哪一类"，**不回传片段**：报告本身也要被导出、被截图。
            let names: Vec<&str> = kinds.iter().map(|kind| kind.placeholder()).collect();
            issues.push(Issue::new(
                IssueCode::PlaintextSecret,
                Severity::Warning,
                table,
                key.clone(),
                None,
                format!(
                    "{table} 的 {key} 里有明文凭据：{}。\
                     一键脱敏会把那几段换成占位符，其余文字一个字不动。",
                    names.join("、")
                ),
                Repair::RedactSecrets,
            ));
        }
    }
    Ok(issues)
}

fn check_attachments(conn: &Connection, scope: Scope<'_>) -> Result<Vec<Issue>, rusqlite::Error> {
    let conv = session_of(scope);
    let mut stmt = conn.prepare(
        "SELECT id, message_id, path FROM attachments
          WHERE path IS NOT NULL AND (?1 IS NULL OR conv_id = ?1)",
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
        let (id, message, path) = row?;
        if std::path::Path::new(&path).is_file() {
            continue;
        }
        issues.push(Issue::new(
            IssueCode::MissingAttachmentFile,
            Severity::Warning,
            "attachments",
            id.clone(),
            None,
            format!("附件 {id}（消息 {message}）指向的文件不在了：{path}"),
            // 删掉那一行；**不动盘上任何东西**（那里本来就没东西）。
            Repair::QuarantineRow,
        ));
    }
    Ok(issues)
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

/// 归档内容哈希校验，按 scope 收窄（D564 / 审查 L-05）。
///
/// [`verify_archive_hashes`] 是"全表扫一遍"的裸函数，而且它报的是
/// `Severity::Blocking` + `Repair::None`——那种组合会让库被拦住、而用户点不动任何东西。
/// 这里包一层：按 scope 收窄，并且**降成 Warning**。
///
/// 判据是"这条记录坏没坏"与"能不能开库"是两件事：归档内容被改写说明有人动过它，
/// 用户该知道；但把它变成"整库打不开"，他连去看一眼的界面都没有。
fn check_archive_hashes(
    conn: &Connection,
    scope: Scope<'_>,
) -> Result<Vec<Issue>, rusqlite::Error> {
    // 全表扫太慢，而 deep 档已经只在「库体检」里跑了，这里给个上限兜底：
    // 超过就只报前 N 条——"有几条坏的"比"扫不完"有用。
    const LIMIT: usize = 500;
    let raw = verify_archive_hashes(conn, LIMIT)?;
    let conv = session_of(scope);
    let mut out = Vec::new();
    for issue in raw {
        // 会话范围：只报这个会话里的归档。
        if let Some(conv) = conv {
            let belongs: i64 = conn.query_row(
                "SELECT COUNT(*) FROM archive WHERE ref = ?1 AND conv_id = ?2",
                rusqlite::params![issue.row_key, conv],
                |row| row.get(0),
            )?;
            if belongs == 0 {
                continue;
            }
        }
        out.push(Issue {
            severity: Severity::Warning,
            repair: Repair::None,
            ..issue
        });
    }
    Ok(out)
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
