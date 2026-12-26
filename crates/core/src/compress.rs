//! 上下文压缩（计划 §3.4）：草稿式多步压缩 + 确定性执行器。
//!
//! 分工是硬的，不能含糊：
//!
//! - **模型只写草稿**。四件工具：`compress_draft_append` / `compress_draft_edit` /
//!   `compress_draft_read` / `compress_draft_done`。草稿在内存里，**不进上下文、不进归档、
//!   零缓存代价**——它要是进了上下文，每追加一次就要把草稿本身再算一遍全量输入。
//! - **提交由代码决定**。模型说"我写完了"只是举手，`commit` 才是那个把历史换掉的地方：
//!   覆盖率校验不过就拒绝提交、把缺失项回给模型补；过了才归档线上内容、画分界线。
//!
//! 三条硬规则：
//!
//! 1. 线上原文**不删**：只写归档 + 画一条 `kind = compression` 的线，删线即还原。
//! 2. 草稿操作全部**确定性**：`edit` 要求唯一匹配，不做正则、不做模糊替换。
//! 3. 模型不守协议（超轮次、草稿空、迟迟不 `done`）时走 [`CompressionJob::commit_fallback`]：
//!    确定性的指针摘要 + 画线，宁可摘要难看，不能把会话卡死在压缩上。
//!
//! # 摘要放在哪
//!
//! 计划原话是"把草稿作为一条新消息放到线下"。实现上摘要**不是消息**，它挂在分界线上：
//! 分界线带一个内容寻址的 `summary_ref`，组上下文时窗口 = `[摘要] + 线下方单元`。
//! 原因是 `seq` 是整数：切点 `cut` 与它下面第一条消息之间没有编号空隙，硬插摘要要么改
//! 编号分配器、要么重排已有消息，两条都比"挂在线上"风险大。见 `notes/decisions.md` D44。
//!
//! # 覆盖率校验（本轮只做宽松版）
//!
//! 完整版是 §3.6 的硬事实抽取（路径 / 命令 / 错误码 / 数字 / 未完成项）。本轮先做关键字级：
//! 对线上每条 `protected` 消息和每条用户消息，挑一个最有辨识度的 token（路径 > 错误码 >
//! 命令 > 蛇形标识符），要求草稿里出现过。抽不出关键字的（纯中文闲聊、纯短句）算"跳过"，
//! **不判不合格**——宽松的意义是宁可放过，不可卡死。

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::archive::{truncate_chars, ArchiveEntry, ArchiveError, ArchiveStore, Origin};
use crate::clock::LogicalClock;
use crate::divider::{self, Divider, DividerError, DividerKind};
use crate::ids::{ArchiveRef, MessageId, SessionId};
use crate::message::{AtomicUnit, Message, Role};
use crate::runtime::ToolSpec;
use crate::source::SourceTag;
use crate::tokens::{estimate_tokens, Count};

pub mod excerpt;
pub mod files;
pub mod runner;

/// 追加草稿。
/// 压缩后窗口至少要留几个完整轮（D143）。
///
/// 实测：窗口里助手发言不足 2 轮时，语气承接就没有样本了——只摘要条件下口癖率归零（0.00 / 0.14），
/// 补到 2 轮以上才回到 2.30 附近。所以这条是"下限"，不是"目标"。
pub const MIN_HIDDEN_TURNS: usize = 2;

/// 确定性兜底摘要里"逐条列出归档指针"那部分的 token 上限（D144 的长度闸也要管到兜底）。
///
/// 取摘要上限的一半：剩下的一半留给标题、统计行、以及"其余 N 条未列出"这类尾巴。
pub const FALLBACK_LIST_TOKENS: u32 = 1024;

pub const DRAFT_APPEND_TOOL: &str = "compress_draft_append";
/// 局部改写草稿（唯一匹配）。
pub const DRAFT_EDIT_TOOL: &str = "compress_draft_edit";
/// 读回草稿（按字符区间）。
pub const DRAFT_READ_TOOL: &str = "compress_draft_read";
/// 声明草稿完成，交给执行器校验。
pub const DRAFT_DONE_TOOL: &str = "compress_draft_done";

/// 与工具名一一对应的常量表（UI 与测试共用）。
pub const DRAFT_TOOLS: [&str; 4] = [
    DRAFT_APPEND_TOOL,
    DRAFT_EDIT_TOOL,
    DRAFT_READ_TOOL,
    DRAFT_DONE_TOOL,
];

// ---------------------------------------------------------------------------
// 上限
// ---------------------------------------------------------------------------

/// 草稿上限。默认值按"压缩角色 `max_tokens = 8192`"折算（约 32 KiB）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DraftLimits {
    /// 草稿总字节上限。
    pub max_bytes: usize,
    /// 单次追加的上限。
    pub max_bytes_per_append: usize,
    /// 操作次数上限（`done` 不算）。
    pub max_ops: u32,
    /// `read` 不给 `limit` 时返回多少字。
    pub read_chars: usize,
}

impl Default for DraftLimits {
    fn default() -> Self {
        Self {
            max_bytes: 64 * 1024,
            max_bytes_per_append: 8 * 1024,
            max_ops: 64,
            read_chars: 4_000,
        }
    }
}

/// 一次压缩任务的预算。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CompressionLimits {
    pub draft: DraftLimits,
    /// 覆盖率不合格时允许退回几次（每退一次，模型可以继续补）。
    pub max_rounds: u32,
}

impl Default for CompressionLimits {
    fn default() -> Self {
        Self {
            draft: DraftLimits::default(),
            max_rounds: 2,
        }
    }
}

// ---------------------------------------------------------------------------
// 草稿
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum DraftError {
    #[error("文本为空")]
    EmptyText,
    #[error("单次追加 {got} 字节超过上限 {max} 字节，请分多次 append")]
    AppendTooLarge { got: usize, max: usize },
    #[error("草稿已满：{current} + {added} 字节超过上限 {max} 字节，请先 edit 压缩掉冗余")]
    DraftFull {
        current: usize,
        added: usize,
        max: usize,
    },
    #[error("操作次数已达上限 {max}，请直接调用 compress_draft_done")]
    TooManyOps { max: u32 },
    #[error("草稿已定稿，不能再改；等执行器校验，或等它把缺失项退回来")]
    AlreadyDone,
    #[error("草稿里找不到要替换的片段：{needle}")]
    FindMissing { needle: String },
    #[error("要替换的片段出现 {count} 处，只接受唯一匹配；请多带几句上下文：{needle}")]
    FindAmbiguous { needle: String, count: usize },
    #[error("读取区间越界：offset={offset} total={total}")]
    ReadRange { offset: usize, total: usize },
    #[error("未知的草稿工具：{name}")]
    UnknownTool { name: String },
    #[error("工具参数不合法：{detail}")]
    BadArguments { detail: String },
}

/// 错误信息里只带一小段 needle，别把整段草稿抄回模型。
fn needle_preview(needle: &str) -> String {
    truncate_chars(needle, 40)
}

/// 追加结果（也是回给模型的工具返回值）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AppendReport {
    pub added_bytes: usize,
    pub bytes: usize,
    pub chars: usize,
    pub ops: u32,
}

/// 草稿本体。**只存在于内存**，不落库、不进上下文。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Draft {
    text: String,
    ops: u32,
    limits: DraftLimits,
}

impl Draft {
    pub fn new(limits: DraftLimits) -> Self {
        Self {
            text: String::new(),
            ops: 0,
            limits,
        }
    }

    pub fn text(&self) -> &str {
        &self.text
    }

    pub fn len_bytes(&self) -> usize {
        self.text.len()
    }

    pub fn len_chars(&self) -> usize {
        self.text.chars().count()
    }

    pub fn ops(&self) -> u32 {
        self.ops
    }

    pub fn limits(&self) -> DraftLimits {
        self.limits
    }

    pub fn is_empty(&self) -> bool {
        self.text.trim().is_empty()
    }

    fn bump_op(&mut self) -> Result<(), DraftError> {
        if self.ops >= self.limits.max_ops {
            return Err(DraftError::TooManyOps {
                max: self.limits.max_ops,
            });
        }
        self.ops += 1;
        Ok(())
    }

    /// 追加。草稿非空且不以换行结尾时，自动补一个换行——否则两段会粘成一行，
    /// 模型事后 `edit` 也找不回边界。
    pub fn append(&mut self, text: &str) -> Result<AppendReport, DraftError> {
        if text.trim().is_empty() {
            return Err(DraftError::EmptyText);
        }
        if text.len() > self.limits.max_bytes_per_append {
            return Err(DraftError::AppendTooLarge {
                got: text.len(),
                max: self.limits.max_bytes_per_append,
            });
        }
        let separator = !self.text.is_empty() && !self.text.ends_with('\n');
        let added_bytes = text.len() + usize::from(separator);
        if self.text.len() + added_bytes > self.limits.max_bytes {
            return Err(DraftError::DraftFull {
                current: self.text.len(),
                added: added_bytes,
                max: self.limits.max_bytes,
            });
        }
        self.bump_op()?;
        if separator {
            self.text.push('\n');
        }
        self.text.push_str(text);
        Ok(AppendReport {
            added_bytes,
            bytes: self.len_bytes(),
            chars: self.len_chars(),
            ops: self.ops,
        })
    }

    /// 唯一匹配替换。出现 0 次或多次都报错，由模型自己补上下文重新指定。
    pub fn edit(&mut self, find: &str, replace: &str) -> Result<AppendReport, DraftError> {
        if find.is_empty() {
            return Err(DraftError::EmptyText);
        }
        let count = self.text.matches(find).count();
        if count == 0 {
            return Err(DraftError::FindMissing {
                needle: needle_preview(find),
            });
        }
        if count > 1 {
            return Err(DraftError::FindAmbiguous {
                needle: needle_preview(find),
                count,
            });
        }
        let next_len = self.text.len() - find.len() + replace.len();
        if next_len > self.limits.max_bytes {
            return Err(DraftError::DraftFull {
                current: self.text.len(),
                added: replace.len().saturating_sub(find.len()),
                max: self.limits.max_bytes,
            });
        }
        self.bump_op()?;
        self.text = self.text.replacen(find, replace, 1);
        Ok(AppendReport {
            added_bytes: replace.len(),
            bytes: self.len_bytes(),
            chars: self.len_chars(),
            ops: self.ops,
        })
    }

    /// 按字符区间读回。`offset` 是字符下标（不是字节），给中文留余地。
    pub fn read(&self, offset: usize, limit: usize) -> Result<ReadSlice, DraftError> {
        let total = self.len_chars();
        if offset > total {
            return Err(DraftError::ReadRange { offset, total });
        }
        let slice: String = self.text.chars().skip(offset).take(limit).collect();
        let end = offset + slice.chars().count();
        Ok(ReadSlice {
            text: slice,
            start: offset,
            end,
            total,
        })
    }
}

/// 草稿的一段。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadSlice {
    pub text: String,
    pub start: usize,
    pub end: usize,
    pub total: usize,
}

// ---------------------------------------------------------------------------
// 工具调用解析
// ---------------------------------------------------------------------------

/// 一次草稿操作。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DraftCommand {
    Append { text: String },
    Edit { find: String, replace: String },
    Read { offset: usize, limit: usize },
    Done,
}

impl DraftCommand {
    pub fn tool_name(&self) -> &'static str {
        match self {
            DraftCommand::Append { .. } => DRAFT_APPEND_TOOL,
            DraftCommand::Edit { .. } => DRAFT_EDIT_TOOL,
            DraftCommand::Read { .. } => DRAFT_READ_TOOL,
            DraftCommand::Done => DRAFT_DONE_TOOL,
        }
    }
}

fn field(value: &Value, key: &str) -> Result<String, DraftError> {
    value
        .get(key)
        .and_then(Value::as_str)
        .map(str::to_string)
        .ok_or_else(|| DraftError::BadArguments {
            detail: format!("缺少字符串字段 `{key}`"),
        })
}

fn number_field(value: &Value, key: &str, default: usize) -> usize {
    value
        .get(key)
        .and_then(Value::as_u64)
        .map(|v| v as usize)
        .unwrap_or(default)
}

/// 把工具名 + 原始 JSON 参数解析成命令。
pub fn parse_command(
    name: &str,
    arguments: &str,
    limits: DraftLimits,
) -> Result<DraftCommand, DraftError> {
    if !DRAFT_TOOLS.contains(&name) {
        return Err(DraftError::UnknownTool {
            name: name.to_string(),
        });
    }
    let value: Value = if arguments.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(arguments).map_err(|err| DraftError::BadArguments {
            detail: err.to_string(),
        })?
    };
    match name {
        DRAFT_APPEND_TOOL => Ok(DraftCommand::Append {
            text: field(&value, "text")?,
        }),
        DRAFT_EDIT_TOOL => Ok(DraftCommand::Edit {
            find: field(&value, "find")?,
            replace: field(&value, "replace")?,
        }),
        DRAFT_READ_TOOL => Ok(DraftCommand::Read {
            offset: number_field(&value, "offset", 0),
            limit: number_field(&value, "limit", limits.read_chars),
        }),
        DRAFT_DONE_TOOL => Ok(DraftCommand::Done),
        other => Err(DraftError::UnknownTool {
            name: other.to_string(),
        }),
    }
}

/// 四件草稿工具的声明（直接塞进 `ChatRequest::tools`）。
pub fn tool_specs(limits: DraftLimits) -> Vec<ToolSpec> {
    vec![
        ToolSpec::new(
            DRAFT_APPEND_TOOL,
            json!({
                "type": "object",
                "properties": {
                    "text": {
                        "type": "string",
                        "description": "要追加到压缩草稿末尾的文本"
                    }
                },
                "required": ["text"]
            }),
        )
        .describe(format!(
            "往压缩草稿末尾追加一段。草稿不进对话上下文。单次上限 {} 字节，总上限 {} 字节。",
            limits.max_bytes_per_append, limits.max_bytes
        )),
        ToolSpec::new(
            DRAFT_EDIT_TOOL,
            json!({
                "type": "object",
                "properties": {
                    "find": {
                        "type": "string",
                        "description": "要被替换的原文片段，必须在草稿里只出现一次"
                    },
                    "replace": {
                        "type": "string",
                        "description": "替换成什么"
                    }
                },
                "required": ["find", "replace"]
            }),
        )
        .describe("局部改写草稿。只接受唯一匹配；写了 0 处或多处都会报错，不会猜。"),
        ToolSpec::new(
            DRAFT_READ_TOOL,
            json!({
                "type": "object",
                "properties": {
                    "offset": {
                        "type": "integer",
                        "description": "起始字符下标，默认 0"
                    },
                    "limit": {
                        "type": "integer",
                        "description": "最多读多少字，默认 4000"
                    }
                }
            }),
        )
        .describe("读回草稿的一段。改之前先读，不要凭印象改。"),
        ToolSpec::new(
            DRAFT_DONE_TOOL,
            json!({
                "type": "object",
                "properties": {},
                "description": "声明压缩草稿已写完。之后由执行器做覆盖率校验并决定是否提交。"
            }),
        )
        .describe("声明草稿完成。草稿没有定稿之前不要调用它。"),
    ]
}

// ---------------------------------------------------------------------------
// 覆盖率校验（宽松版）
// ---------------------------------------------------------------------------

pub use crate::facts::{FactKind as RequireKind, Severity};

/// 一条"摘要必须能回答"的要求（就是一条硬事实，见 [`crate::facts`]）。
pub type Requirement = crate::facts::Fact;

/// 覆盖率结果。
///
/// 硬项（`required` / `missing`）决定能不能提交；软项（`soft` / `soft_missing`）
/// 只记一笔、只提示，不拦。为什么这样分见 [`crate::facts`] 的模块注释。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct CoverageReport {
    /// 从线上内容里抽出来的硬事实（去重后）。
    pub required: Vec<Requirement>,
    /// 草稿里没出现的硬事实——**非空就拒绝提交**。
    pub missing: Vec<Requirement>,
    /// 软事实（普通数字、未完成标记）。
    pub soft: Vec<Requirement>,
    /// 草稿里没出现的软事实（不拦提交）。
    pub soft_missing: Vec<Requirement>,
    /// 参与校验的消息条数。
    pub checked: usize,
    /// 一条事实都抽不出来的消息条数。
    pub skipped: usize,
    /// 草稿是空的（或只有空白）。
    ///
    /// 为什么要单独记（2026-11-26 验出来的）：`is_complete` 原来只看"硬事实缺没缺"，
    /// 而一段**没有硬事实**的历史配上**空草稿**，缺的列表是空的 → 被判成"压过了"。
    /// 真端点实测过模型回空串（第二次压缩 0 字），那条路会把整段上下文换成"（空）"。
    pub blank: bool,
}

impl CoverageReport {
    pub fn is_complete(&self) -> bool {
        // 空草稿永远不算压过：那不是"压得干净"，是"什么都没了"。
        !self.blank && self.missing.is_empty()
    }

    /// 给模型看的一句话。
    pub fn summary(&self) -> String {
        if self.blank {
            return "草稿是空的：要写一段摘要，不是留空".to_string();
        }
        // 缺的是**哪几项**要说出来（2026-11-26 验出来的）：只写"缺 1 项"，
        // 模型下一轮只能瞎猜，而它猜的那一项常常不是我们查的那一项。
        let missing_keys: Vec<&str> = self
            .missing
            .iter()
            .take(3)
            .map(|fact| fact.key.as_str())
            .collect();
        let base = if self.required.is_empty() {
            format!("没有硬事实要校验（跳过 {} 条）", self.skipped)
        } else if missing_keys.is_empty() {
            format!(
                "硬事实 {}/{} 项覆盖；跳过 {} 条",
                self.required.len() - self.missing.len(),
                self.required.len(),
                self.skipped
            )
        } else {
            format!(
                "硬事实 {}/{} 项覆盖，缺：{}；跳过 {} 条",
                self.required.len() - self.missing.len(),
                self.required.len(),
                missing_keys.join("、"),
                self.skipped
            )
        };
        if self.soft.is_empty() {
            return base;
        }
        format!(
            "{base}；软事实 {} 项（缺 {} 项，不阻塞）",
            self.soft.len(),
            self.soft_missing.len()
        )
    }
}

/// 从一条消息里挑最有辨识度的硬事实。抽不出来返回 `None`。
///
/// 真正的规则在 [`crate::facts`]；这里留着是为了让调用方不用同时认两个模块。
pub fn pick_key(text: &str) -> Option<(String, RequireKind)> {
    crate::facts::best_key(text)
}

/// 覆盖率校验：抽线上窗口的硬事实，拿草稿比一遍。
///
/// 软项（普通数字、未完成标记）缺失不拦提交——理由见 [`crate::facts`] 的模块注释。
pub fn check_coverage(above: &[AtomicUnit], draft: &str) -> CoverageReport {
    let facts = crate::facts::scan(above);
    let verdict = crate::facts::verify(&facts, draft);

    let mut checked = 0usize;
    let mut skipped = 0usize;
    for unit in above {
        for message in &unit.messages {
            if message.role == Role::Tool {
                continue;
            }
            checked += 1;
            if crate::facts::extract(message).is_empty() {
                skipped += 1;
            }
        }
    }

    let hard = facts
        .iter()
        .filter(|fact| fact.severity == Severity::Hard)
        .cloned()
        .collect();
    let soft = facts
        .iter()
        .filter(|fact| fact.severity == Severity::Soft)
        .cloned()
        .collect();

    CoverageReport {
        required: hard,
        missing: verdict.hard_missing,
        soft,
        soft_missing: verdict.soft_missing,
        checked,
        skipped,
        blank: draft.trim().is_empty(),
    }
}

// ---------------------------------------------------------------------------
// 执行器
// ---------------------------------------------------------------------------

/// 任务状态机。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum JobState {
    /// 模型正在写草稿。
    Collecting,
    /// 收到 `done`，等执行器校验。
    Done,
    /// 覆盖率不合格，已退回，模型可以继续补。
    Rejected,
    /// 提交完成。
    Committed,
    /// 走了确定性兜底；或者退回次数已用尽、只剩兜底这条路。
    Forced,
}

/// 一次草稿操作的记录。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OpRecord {
    pub index: u32,
    pub tool: String,
    pub ok: bool,
    pub chars: usize,
    pub note: Option<String>,
}

/// 压缩全过程留痕。事后判断"这次压缩好不好"全靠它。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CompressionTrace {
    pub cut_after_seq: u64,
    pub units_above: usize,
    pub messages_above: usize,
    pub ops: Vec<OpRecord>,
    pub draft_bytes: usize,
    pub draft_chars: usize,
    pub draft_tokens: u32,
    pub coverage: CoverageReport,
    pub rounds: u32,
    pub forced: bool,
    pub started_at: i64,
    pub finished_at: i64,
}

/// 提交结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CompressionOutcome {
    pub divider: Divider,
    /// 草稿正文（模型写的那份，不含摘录）。
    pub summary: String,
    /// **真正进上下文的那份**：`summary` + 摘录块（`[原文节选]`）。
    /// 归档里的内容、注入消息用的都是它——两边必须是同一份，否则重启前后看到的东西不一样。
    pub injected: String,
    pub summary_ref: ArchiveRef,
    /// 线上每条被归档消息的引用（原文一条没删）。
    pub archived: Vec<ArchiveRef>,
    /// 与 `archived` 一一对应的条目本身。
    ///
    /// 为什么留一份：平台侧要把"归档 + 分界线 + 摘要"写进**一个事务**（D45），
    /// 那就得拿到条目，不能只拿 ref 再回头查一遍。
    pub entries: Vec<ArchiveEntry>,
    pub summary_entry: ArchiveEntry,
    pub archived_tokens: u64,
    pub coverage: CoverageReport,
    pub trace: CompressionTrace,
    /// 是否是确定性兜底的产物（`true` 时摘要没有经过模型）。
    pub forced: bool,
}

impl CompressionOutcome {
    /// 组上下文用：把摘要装成一条注入消息，放在窗口最前面。
    ///
    /// 全文形态（F1）——摘要本身就是内容，不需要再指向归档；
    /// `summary_ref` 单独留在 outcome 上，回灌与审计都用它。
    pub fn summary_injection(&self, id: MessageId, clock: LogicalClock) -> Message {
        // D594：摘要装成合成历史（assistant 调 `read_context`，结果在同一个工具块里），
        // 不是一条 user 发言。工具不实现、不执行。
        let mut message = Message::text(
            id,
            Role::Assistant,
            SourceTag::InstructionInjection,
            String::new(),
            estimate_tokens(&self.injected),
            self.divider.created_at,
            clock,
        );
        let call_id = crate::divider::summary_call_id(self.divider.id.as_str());
        message.set_tool_calls(vec![crate::message::OutgoingToolCall::new(
            call_id.clone(),
            crate::divider::SUMMARY_TOOL,
            "{\"scope\":\"compressed\"}",
        )]);
        message.set_tool_output(
            &call_id,
            self.injected.clone(),
            crate::message::ToolStatus::Ok,
        );
        message
    }
}

/// 切点怎么选（D534）。
///
/// 两档不是"参数不同"，是**判据不同**：自动那条线要问"该不该压"（窗口没满就别动），
/// 手动那条线不问（用户已经说了要压）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CutMode {
    /// 自动：按保留预算 + 窗口形状挑切点；装得下就报 `NothingToCompress`。
    Budget,
    /// 手动：保留最后一条单元，其余全部移走。
    KeepLast,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum CompressError {
    #[error("全部内容都在保留预算内，不需要压缩")]
    NothingToCompress,
    #[error("切点不合法：{0}")]
    Divider(#[from] DividerError),
    #[error("线上没有可压缩的消息")]
    EmptyWindow,
    #[error("会话不一致：切点属于 {expected}，传入的是 {got}")]
    SessionMismatch { expected: SessionId, got: SessionId },
    #[error("草稿还没定稿：先调用 {DRAFT_DONE_TOOL}")]
    NotDone,
    #[error("摘要太长：{tokens} token，上限 {limit}——先压短再提交")]
    TooLong { tokens: u32, limit: u32 },
    #[error("覆盖率不足（还可退回 {rounds_left} 次）：{summary}")]
    Coverage { summary: String, rounds_left: u32 },
    #[error("退回次数已用尽（{max} 次），只能走确定性兜底")]
    TooManyRounds { max: u32 },
    #[error("归档失败：{0}")]
    Archive(#[from] ArchiveError),
    #[error("模型调用失败：{0}")]
    Model(String),
    #[error("工具往返次数用尽（{max} 次），这一轮没压缩成")]
    TooManyExchanges { max: u32 },
    #[error("{0}")]
    Draft(#[from] DraftError),
}

impl CompressError {
    /// 喂回模型的文字：说清哪里不对、下一步该做什么。
    pub fn tool_text(&self) -> String {
        match self {
            CompressError::Coverage { summary, rounds_left } => format!(
                "拒绝提交：{summary}。把缺的项补进草稿再调用 {DRAFT_DONE_TOOL}（还可退回 {rounds_left} 次）。"
            ),
            CompressError::TooManyRounds { max } => {
                format!("退回次数已用尽（{max} 次），执行器将走确定性兜底。")
            }
            CompressError::NotDone => {
                format!("草稿还没定稿：先调用 {DRAFT_DONE_TOOL}，再由执行器校验。")
            }
            other => other.to_string(),
        }
    }
}

/// 回给模型的工具返回。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ToolReply {
    pub text: String,
    /// `true` 表示草稿定稿（`compress_draft_done`）。
    pub done: bool,
}

/// 一次压缩任务。持有**冻结快照**：切点与线上单元在 `start` 那一刻定死，
/// 之后会话怎么长都不影响这次校验。
#[derive(Debug, Clone)]
pub struct CompressionJob {
    session: SessionId,
    cut_after_seq: u64,
    above: Vec<AtomicUnit>,
    /// 窗口（线下）的冻结快照。摘录只从这里取，所以二次压缩天然是替换而不是叠加（D143）。
    below: Vec<AtomicUnit>,
    draft: Draft,
    state: JobState,
    rounds: u32,
    max_rounds: u32,
    started_at: i64,
    ops: Vec<OpRecord>,
    /// 这一段用到的会话文件（D296）：`/tmp` 与 `/chat` 两个根。
    ///
    /// 由调用方给（`session.rs` 从历史实现里取）；不给就不写这一节——
    /// 没有根却把 `/tmp/x` 写进摘要，等于让模型去别处找。
    file_roots: files::FileRoots,
    /// 摘要 / 摘录 / 文件那一节 / 兜底列表这几道闸用哪一套口径（D500）。
    ///
    /// 默认 [`Count::Approx`]（字符近似）；调用方手里有这一轮的词表时用
    /// [`CompressionJob::with_count`] 换掉。切点走的是另一条（`start_with` 的计数闭包），
    /// 两条**必须**同源，否则"留多少"和"摘要能多长"按两套尺子量。
    count: Count,
}

impl CompressionJob {
    /// 开一个压缩任务：按预算挑切点、冻结线上快照。
    ///
    /// 预算按**库里存着的** `tokens`（L0）算。调用方手里有估算器时该走 [`Self::start_with`]。
    pub fn start(
        session: SessionId,
        units: &[AtomicUnit],
        keep_recent_tokens: u32,
        now: i64,
        limits: CompressionLimits,
    ) -> Result<Self, CompressError> {
        Self::start_with(session, units, keep_recent_tokens, now, limits, &|unit| {
            u64::from(unit.token_total())
        })
    }

    /// 带外部计数的版本（D494）：`keep_recent` 按调用方那一档的口径算。
    ///
    /// 压缩判据（`session.rs` 里那次 `used`）与上下文面板都已经按估算器（L1/L2）算，
    /// 只有切点还在按库里存的 L0 值算——三处口径不一致时，用户看到的"留 8192"
    /// 和实际留下的不是同一个数，而两个数各自都像是对的。
    pub fn start_with(
        session: SessionId,
        units: &[AtomicUnit],
        keep_recent_tokens: u32,
        now: i64,
        limits: CompressionLimits,
        cost: &dyn Fn(&AtomicUnit) -> u64,
    ) -> Result<Self, CompressError> {
        Self::start_with_mode(
            session,
            units,
            keep_recent_tokens,
            now,
            limits,
            cost,
            CutMode::Budget,
        )
    }

    /// 手动压缩：**不看保留预算**（D534）。
    ///
    /// 用户点的是"压"，不是"看看该不该压"。保留预算那套判据是给**自动**那条线用的
    /// （窗口还没满、内容都装得进 `keep_recent` 时不该动），拿它去拦一个明确的手动请求，
    /// 结果就是截图上那句"全部内容都在保留预算内，不需要压缩"——用户按了按钮，什么也没发生。
    ///
    /// 手动这一档的切点：**保留最后一条**（当前这一轮的用户消息），其余全部移走。
    /// 一条都不留是不行的：摘要要有一个"放回窗口最前面"的位置，而窗口后面总得接着现在。
    /// 只有一条单元时也没得压（那是"这一轮刚开始"），仍然报 `NothingToCompress`——
    /// 那才是真的没东西可压。
    pub fn start_manual(
        session: SessionId,
        units: &[AtomicUnit],
        keep_recent_tokens: u32,
        now: i64,
        limits: CompressionLimits,
    ) -> Result<Self, CompressError> {
        // 老路（不带估算器）按库里存着的 L0 值算——与 `start` 那条老路同一个口径。
        let cost = |unit: &AtomicUnit| u64::from(unit.token_total());
        Self::start_manual_with(session, units, keep_recent_tokens, now, limits, &cost)
    }

    /// 带估算器的版本（与 [`Self::start_with`] 对称）：切点按真词表算。
    ///
    /// `cost` 手动这一档其实用不上（切点固定在倒数第二条之后），但**调用点必须与自动那条
    /// 同形**——两处签名不一样，下一次改判据时就会有人只改一边。
    pub fn start_manual_with(
        session: SessionId,
        units: &[AtomicUnit],
        keep_recent_tokens: u32,
        now: i64,
        limits: CompressionLimits,
        cost: &dyn Fn(&AtomicUnit) -> u64,
    ) -> Result<Self, CompressError> {
        Self::start_with_mode(
            session,
            units,
            keep_recent_tokens,
            now,
            limits,
            cost,
            CutMode::KeepLast,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn start_with_mode(
        session: SessionId,
        units: &[AtomicUnit],
        keep_recent_tokens: u32,
        now: i64,
        limits: CompressionLimits,
        cost: &dyn Fn(&AtomicUnit) -> u64,
        mode: CutMode,
    ) -> Result<Self, CompressError> {
        if let Some(first) = units.first() {
            let owner = first.first_message().id.session();
            if owner != session {
                return Err(CompressError::SessionMismatch {
                    expected: owner,
                    got: session,
                });
            }
        }
        let cut = match mode {
            CutMode::Budget => divider::choose_cut_for_window_shape_with(
                units,
                keep_recent_tokens,
                MIN_HIDDEN_TURNS,
                cost,
            ),
            // 手动：切在**倒数第二条**之后，也就是只留最后一条单元。
            CutMode::KeepLast => units
                .len()
                .checked_sub(2)
                .map(|index| units[index].last_message().id.seq()),
        }
        .ok_or(CompressError::NothingToCompress)?;
        divider::validate_position(units, cut)?;
        let above: Vec<AtomicUnit> = divider::units_above(units, cut).to_vec();
        if above.is_empty() {
            return Err(CompressError::EmptyWindow);
        }
        let below: Vec<AtomicUnit> = match divider::split_index(units, cut) {
            Ok(index) => units[index..].to_vec(),
            Err(error) => return Err(CompressError::Divider(error)),
        };
        Ok(Self {
            session,
            cut_after_seq: cut,
            above,
            below,
            draft: Draft::new(limits.draft),
            state: JobState::Collecting,
            rounds: 0,
            max_rounds: limits.max_rounds,
            started_at: now,
            ops: Vec::new(),
            file_roots: files::FileRoots::default(),
            count: Count::Approx,
        })
    }

    /// 这一段用到的会话文件从哪儿找（D296）。不给就写不出那一节。
    /// 这一轮的数 token 口径（D500）。
    pub fn count(&self) -> Count {
        self.count
    }

    /// 换掉长度闸的口径（D500）：摘要上限、摘录预算、文件节、兜底列表都用它。
    pub fn with_count(mut self, count: Count) -> Self {
        self.count = count;
        self
    }

    pub fn with_file_roots(mut self, roots: files::FileRoots) -> Self {
        self.file_roots = roots;
        self
    }

    pub fn state(&self) -> JobState {
        self.state
    }

    pub fn cut_after_seq(&self) -> u64 {
        self.cut_after_seq
    }

    pub fn draft(&self) -> &Draft {
        &self.draft
    }

    pub fn rounds(&self) -> u32 {
        self.rounds
    }

    pub fn max_rounds(&self) -> u32 {
        self.max_rounds
    }

    pub fn above(&self) -> &[AtomicUnit] {
        &self.above
    }

    pub fn tool_specs(&self) -> Vec<ToolSpec> {
        tool_specs(self.draft.limits())
    }

    fn record(&mut self, tool: &str, ok: bool, chars: usize, note: Option<String>) {
        self.ops.push(OpRecord {
            index: self.ops.len() as u32,
            tool: tool.to_string(),
            ok,
            chars,
            note,
        });
    }

    /// 处理一次草稿工具调用。失败也用 `Err` 返回，由调用方用 [`CompressError::tool_text`]
    /// 变成工具结果喂回模型——**不要因此结束本轮对话**。
    pub fn handle(&mut self, name: &str, arguments: &str) -> Result<ToolReply, CompressError> {
        if matches!(
            self.state,
            JobState::Committed | JobState::Forced | JobState::Done
        ) {
            self.record(name, false, 0, Some("already_done".into()));
            return Err(DraftError::AlreadyDone.into());
        }
        let command = match parse_command(name, arguments, self.draft.limits()) {
            Ok(command) => command,
            Err(err) => {
                self.record(name, false, 0, Some(err.to_string()));
                return Err(err.into());
            }
        };
        match command {
            DraftCommand::Append { text } => match self.draft.append(&text) {
                Ok(report) => {
                    self.record(name, true, report.chars, None);
                    Ok(ToolReply {
                        text: format!(
                            "已追加 {} 字节｜草稿 {} 字节 / {} 字｜操作 {}/{}",
                            report.added_bytes,
                            report.bytes,
                            report.chars,
                            report.ops,
                            self.draft.limits().max_ops
                        ),
                        done: false,
                    })
                }
                Err(err) => {
                    self.record(name, false, text.chars().count(), Some(err.to_string()));
                    Err(err.into())
                }
            },
            DraftCommand::Edit { find, replace } => match self.draft.edit(&find, &replace) {
                Ok(report) => {
                    self.record(name, true, report.chars, None);
                    Ok(ToolReply {
                        text: format!(
                            "替换 1 处｜草稿 {} 字节 / {} 字｜操作 {}/{}",
                            report.bytes,
                            report.chars,
                            report.ops,
                            self.draft.limits().max_ops
                        ),
                        done: false,
                    })
                }
                Err(err) => {
                    self.record(name, false, self.draft.len_chars(), Some(err.to_string()));
                    Err(err.into())
                }
            },
            DraftCommand::Read { offset, limit } => match self.draft.read(offset, limit) {
                Ok(slice) => {
                    self.record(name, true, slice.text.chars().count(), None);
                    Ok(ToolReply {
                        text: format!(
                            "[草稿 第 {}–{} 字，共 {} 字]\n{}",
                            slice.start, slice.end, slice.total, slice.text
                        ),
                        done: false,
                    })
                }
                Err(err) => {
                    self.record(name, false, 0, Some(err.to_string()));
                    Err(err.into())
                }
            },
            DraftCommand::Done => {
                if self.draft.is_empty() {
                    self.record(name, false, 0, Some("empty_draft".into()));
                    return Err(DraftError::EmptyText.into());
                }
                self.state = JobState::Done;
                self.record(name, true, self.draft.len_chars(), None);
                Ok(ToolReply {
                    text: format!(
                        "草稿已定稿：{} 字 / {} 字节。等待执行器做覆盖率校验。",
                        self.draft.len_chars(),
                        self.draft.len_bytes()
                    ),
                    done: true,
                })
            }
        }
    }

    /// 提交：先校验，不合格就退回去。
    pub fn commit<S: ArchiveStore>(
        &mut self,
        archive: &mut S,
        now: i64,
    ) -> Result<CompressionOutcome, CompressError> {
        if self.state != JobState::Done {
            return Err(CompressError::NotDone);
        }
        // 先查长度再查覆盖率：反过来的话，模型为了补覆盖率只会写得更长（D144 硬上限）。
        let draft_tokens = self.count.of(self.draft.text());
        if draft_tokens > excerpt::SUMMARY_MAX_TOKENS {
            self.rounds += 1;
            if self.rounds > self.max_rounds {
                self.state = JobState::Forced;
                return Err(CompressError::TooManyRounds {
                    max: self.max_rounds,
                });
            }
            self.state = JobState::Rejected;
            return Err(CompressError::TooLong {
                tokens: draft_tokens,
                limit: excerpt::SUMMARY_MAX_TOKENS,
            });
        }
        let coverage = check_coverage(&self.above, self.draft.text());
        if !coverage.is_complete() {
            self.rounds += 1;
            if self.rounds > self.max_rounds {
                // 退回次数用尽：这个任务只剩确定性兜底一条路，工具调用一律拒绝。
                self.state = JobState::Forced;
                return Err(CompressError::TooManyRounds {
                    max: self.max_rounds,
                });
            }
            self.state = JobState::Rejected;
            return Err(CompressError::Coverage {
                summary: coverage.summary(),
                rounds_left: self.max_rounds - self.rounds + 1,
            });
        }
        let summary = files::append_section(
            self.draft.text(),
            &self.file_roots.collect(&self.above),
            excerpt::SUMMARY_MAX_TOKENS,
            self.count,
        );
        self.finish(archive, now, summary, coverage, false)
    }

    /// 确定性兜底：模型不守协议（超轮次 / 草稿空 / 主动放弃）时走这里。
    ///
    /// 摘要由每条线上消息的归档指针拼成——难看，但准确、可回灌、零模型参与。
    pub fn commit_fallback<S: ArchiveStore>(
        &mut self,
        archive: &mut S,
        now: i64,
    ) -> Result<CompressionOutcome, CompressError> {
        let mut lines = Vec::new();
        let mut total = 0usize;
        let mut listed_tokens: u32 = 0;
        // 兜底摘要也得受长度闸管：条目太多时只列前一半预算，剩下的写一行"没列出"。
        // 归档一条都不能少——列不列进摘要不影响回灌，摘要短了反而离预算线更远。
        let mut dropped = 0usize;
        for unit in &self.above {
            for message in &unit.messages {
                let text = message.full_text();
                if text.trim().is_empty() {
                    continue;
                }
                total += 1;
                let entry = archive.put(self.archive_entry(message, 1, now, &text))?;
                let line = format!("[{} | {} | {} tok]", entry, message.source, message.tokens);
                let cost = self.count.of(&line);
                if listed_tokens.saturating_add(cost) <= FALLBACK_LIST_TOKENS {
                    listed_tokens += cost;
                    lines.push(line);
                } else {
                    dropped += 1;
                }
            }
        }
        // 上面已经写过一遍归档（幂等），`finish` 会再写一次同样的内容拿到同一批 ref。
        let tail = if dropped == 0 {
            String::new()
        } else {
            format!("\n（其余 {dropped} 条未列出，原文都在归档里，可按 ref 回灌）")
        };
        let summary = format!(
            "[压缩兜底：共 {total} 条消息已归档，原文可回灌；下列 {} 条]\n{}{tail}",
            lines.len(),
            lines.join("\n")
        );
        let summary = files::append_section(
            &summary,
            &self.file_roots.collect(&self.above),
            excerpt::SUMMARY_MAX_TOKENS,
            self.count,
        );
        let coverage = check_coverage(&self.above, &summary);
        self.finish(archive, now, summary, coverage, true)
    }

    fn archive_entry(&self, message: &Message, turn: u32, now: i64, text: &str) -> ArchiveEntry {
        ArchiveEntry::capture(
            text,
            message.source,
            Origin::new(self.session, message.id.clone(), turn),
            self.count.of(text),
            now,
        )
        .0
        .with_protected(message.protected)
    }

    fn finish<S: ArchiveStore>(
        &mut self,
        archive: &mut S,
        now: i64,
        summary: String,
        coverage: CoverageReport,
        forced: bool,
    ) -> Result<CompressionOutcome, CompressError> {
        let mut archived = Vec::new();
        let mut entries: Vec<ArchiveEntry> = Vec::new();
        let mut archived_tokens: u64 = 0;
        let mut messages_above = 0usize;
        for (index, unit) in self.above.iter().enumerate() {
            for message in &unit.messages {
                messages_above += 1;
                // 折行（D258）之后工具结果在 `Part::Tool.output` 里，`content()` 只剩正文。
                // 只读 `content()` 会把整段工具结果丢出归档（D594 补）。
                let text = message.full_text();
                if text.trim().is_empty() {
                    continue;
                }
                let entry = self.archive_entry(message, index as u32 + 1, now, &text);
                archived_tokens += u64::from(entry.tokens);
                archived.push(archive.put(entry.clone())?);
                entries.push(entry);
            }
        }

        // 摘要 + 摘录：真正进上下文的是这一份（D143）。
        // 摘录只从窗口里取，所以二次压缩是替换——旧摘录只活在摘要正文里，不会再抄一遍。
        let picked = excerpt::pick(&self.below, self.count);
        let injected = match excerpt::render(&picked) {
            Some(block) => format!("{summary}\n\n{block}"),
            None => summary.clone(),
        };
        let summary_tokens = self.count.of(&injected);
        let anchor = self
            .above
            .last()
            .map(|unit| unit.last_message().id.clone())
            .unwrap_or_else(|| MessageId::new(self.session, self.cut_after_seq));
        let summary_entry = ArchiveEntry::capture(
            &injected,
            SourceTag::InstructionInjection,
            Origin::new(self.session, anchor, 0),
            summary_tokens,
            now,
        )
        .0;
        let summary_ref = archive.put(summary_entry.clone())?;

        let divider = Divider::compression(
            self.session,
            self.cut_after_seq,
            format!(
                "{summary_ref} | 压缩 {} 单元 / 摘录 {} 条 → {} 字",
                self.above.len(),
                picked.len(),
                injected.chars().count()
            ),
            now,
        );

        let trace = CompressionTrace {
            cut_after_seq: self.cut_after_seq,
            units_above: self.above.len(),
            messages_above,
            ops: self.ops.clone(),
            draft_bytes: self.draft.len_bytes(),
            draft_chars: self.draft.len_chars(),
            draft_tokens: self.count.of(self.draft.text()),
            coverage: coverage.clone(),
            rounds: self.rounds,
            forced,
            started_at: self.started_at,
            finished_at: now,
        };

        self.state = if forced {
            JobState::Forced
        } else {
            JobState::Committed
        };

        Ok(CompressionOutcome {
            divider,
            summary,
            injected,
            summary_ref,
            archived,
            entries,
            summary_entry,
            archived_tokens,
            coverage,
            trace,
            forced,
        })
    }
}

/// 分界线是不是压缩画的（UI 用来决定图标与人话）。
pub fn is_compression_divider(divider: &Divider) -> bool {
    divider.kind == DividerKind::Compression
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::archive::MemoryArchive;
    use crate::ids::UnitId;

    const PATH_KEY: &str = "crates/core/src/runtime.rs";

    fn turn(
        session: SessionId,
        seq: u64,
        role: Role,
        source: SourceTag,
        text: &str,
        tokens: u32,
    ) -> AtomicUnit {
        let id = MessageId::new(session, seq);
        let message = Message::text(id, role, source, text, tokens, 0, LogicalClock::new(seq));
        AtomicUnit::turn(message).unwrap()
    }

    /// 2026-11-26：真端点（test1）实测出来的两件事，一条被闸拦住、一条是**缺口**。
    ///
    /// **拦住的**：模型会把硬事实（这里是一条路径 + 一个绑定地址）顺手省掉。
    /// `check_coverage` 认这个，缺了就把草稿退回去重写。
    ///
    /// 以前记成"已知缺口"的那一半（IPv4 不算硬事实，实测那版摘要写的是
    /// "端口 8790 处于监听状态"，而"只听本机"和"对外"是两件事）现在补上了：
    /// `facts::extract` 认 `FactKind::Address`（D492）。所以这条测试的判据也跟着变——
    /// 只补路径、不补地址，现在**过不去**。
    #[test]
    fn a_summary_that_drops_a_path_or_an_address_is_refused() {
        let session = SessionId::new();
        let above = vec![turn(
            session,
            1,
            Role::Assistant,
            SourceTag::History,
            "LISTEN 127.0.0.1:8790 pid 4182，`/v1/chat/completions` 返回 200，/health 返回 404",
            120,
        )];
        // 实测那一版摘要：路径都在，但把绑定地址省了。
        let dropped = "store.py 已在运行：端口 8790 处于监听状态，/health 返回 404。";
        let report = check_coverage(&above, dropped);
        assert!(!report.is_complete(), "路径丢了就该拒：{report:?}");
        assert!(
            report.summary().contains("/v1/chat/completions"),
            "退回时要说清缺哪一条：{}",
            report.summary()
        );

        // 只补路径、不补地址：**还是拒**（这一条就是补缺口之后新增的判据）。
        let path_only =
            "store.py 在 8790 上监听；`/v1/chat/completions` 返回 200，/health 返回 404。";
        let report = check_coverage(&above, path_only);
        assert!(
            !report.is_complete(),
            "地址也是硬事实，省掉它不该算过：{report:?}"
        );
        assert!(
            report.summary().contains("127.0.0.1"),
            "退回时要点名缺的那个地址：{}",
            report.summary()
        );

        // 两样都补上才算过（长度与软事实不拦）。
        let fixed =
            "store.py 在 127.0.0.1:8790 上监听；`/v1/chat/completions` 返回 200，/health 返回 404。";
        assert!(
            check_coverage(&above, fixed).is_complete(),
            "补上硬事实就该过：{:?}",
            check_coverage(&above, fixed)
        );
    }

    /// 空草稿不是摘要：它会把整段上下文变成"（空）"。
    #[test]
    fn an_empty_draft_is_never_a_valid_summary() {
        let session = SessionId::new();
        let above = vec![turn(
            session,
            1,
            Role::Assistant,
            SourceTag::History,
            "端口 8790，pid 4182",
            40,
        )];
        assert!(!check_coverage(&above, "").is_complete(), "空串不算压过");
        assert!(
            !check_coverage(&above, "   \n  ").is_complete(),
            "只有空白也不算"
        );
    }

    fn history() -> (SessionId, Vec<AtomicUnit>) {
        let session = SessionId::new();
        let units = vec![
            turn(
                session,
                1,
                Role::User,
                SourceTag::History,
                &format!("帮我改一下 {PATH_KEY} 里的重试逻辑"),
                200,
            ),
            turn(
                session,
                2,
                Role::Assistant,
                SourceTag::History,
                "看完了，改成了先校验头部再开 socket。",
                200,
            ),
            turn(
                session,
                3,
                Role::User,
                SourceTag::History,
                "跑 cargo test 看看",
                200,
            ),
            turn(
                session,
                4,
                Role::Assistant,
                SourceTag::History,
                "全绿。",
                200,
            ),
        ];
        (session, units)
    }

    /// 手动压缩（D534）：**不看保留预算**。
    ///
    /// 四条单元每条约 200 token，`keep_recent = 8192` 全都装得下——自动那条线会报
    /// `NothingToCompress`（那是它的判据：窗口没满就别动）。手动那条线不该被它拦住：
    /// 用户按了按钮，就该压。
    #[test]
    fn manual_compression_ignores_the_keep_budget() {
        let (session, units) = history();
        assert_eq!(units.len(), 4);
        // 自动：装得下，不压
        assert_eq!(
            CompressionJob::start(session, &units, 8_192, 10, CompressionLimits::default())
                .unwrap_err(),
            CompressError::NothingToCompress
        );
        // 手动：压，并且**只留最后一条**
        let job =
            CompressionJob::start_manual(session, &units, 8_192, 10, CompressionLimits::default())
                .unwrap();
        assert_eq!(job.above().len(), 3, "前三条移走");
        // `below` 没有访问器——用"总数减掉移走的"算出留了几条，判据一样硬。
        assert_eq!(units.len() - job.above().len(), 1, "留最后一条");
        assert_eq!(job.cut_after_seq(), units[2].last_message().id.seq());
    }

    /// 手动也有一条底线：只有一条单元时没得压（那是"这一轮刚开始"）。
    #[test]
    fn manual_compression_still_needs_something_to_move() {
        let session = SessionId::new();
        let units = vec![turn(
            session,
            1,
            Role::User,
            SourceTag::History,
            "只有一句话",
            200,
        )];
        assert_eq!(
            CompressionJob::start_manual(session, &units, 8_192, 10, CompressionLimits::default())
                .unwrap_err(),
            CompressError::NothingToCompress
        );
    }

    #[test]
    fn draft_append_counts_bytes_and_chars() {
        let mut draft = Draft::new(DraftLimits::default());
        let report = draft.append("第一段").unwrap();
        assert_eq!(report.chars, 3);
        let report = draft.append("第二段").unwrap();
        // 分隔换行只占字节，不占字
        assert_eq!(report.chars, 7);
        assert_eq!(report.bytes, "第一段\n第二段".len());
    }

    #[test]
    fn draft_rejects_oversized_append_and_too_many_ops() {
        let limits = DraftLimits {
            max_bytes: 64,
            max_bytes_per_append: 8,
            max_ops: 2,
            read_chars: 10,
        };
        let mut draft = Draft::new(limits);
        assert!(matches!(
            draft.append("一二三四五六七八九"),
            Err(DraftError::AppendTooLarge { .. })
        ));
        draft.append("aaa").unwrap();
        draft.append("bbb").unwrap();
        assert_eq!(draft.append("ccc"), Err(DraftError::TooManyOps { max: 2 }));
    }

    #[test]
    fn draft_edit_requires_unique_match() {
        let mut draft = Draft::new(DraftLimits::default());
        draft.append("a b a").unwrap();
        assert!(matches!(
            draft.edit("a", "z"),
            Err(DraftError::FindAmbiguous { count: 2, .. })
        ));
        assert!(matches!(
            draft.edit("nope", "z"),
            Err(DraftError::FindMissing { .. })
        ));
        draft.edit("a b", "z b").unwrap();
        assert_eq!(draft.text(), "z b a");
    }

    #[test]
    fn draft_read_uses_char_offsets() {
        let mut draft = Draft::new(DraftLimits::default());
        draft.append("喵喵喵喵喵").unwrap();
        let slice = draft.read(1, 2).unwrap();
        assert_eq!(slice.text, "喵喵");
        assert_eq!((slice.start, slice.end, slice.total), (1, 3, 5));
        assert!(matches!(
            draft.read(9, 2),
            Err(DraftError::ReadRange { .. })
        ));
    }

    #[test]
    fn parse_command_covers_all_four_tools() {
        let limits = DraftLimits::default();
        assert_eq!(
            parse_command(DRAFT_APPEND_TOOL, r#"{"text":"hi"}"#, limits).unwrap(),
            DraftCommand::Append { text: "hi".into() }
        );
        assert_eq!(
            parse_command(DRAFT_EDIT_TOOL, r#"{"find":"a","replace":"b"}"#, limits).unwrap(),
            DraftCommand::Edit {
                find: "a".into(),
                replace: "b".into()
            }
        );
        assert_eq!(
            parse_command(DRAFT_READ_TOOL, "{}", limits).unwrap(),
            DraftCommand::Read {
                offset: 0,
                limit: limits.read_chars
            }
        );
        assert_eq!(
            parse_command(DRAFT_DONE_TOOL, "", limits).unwrap(),
            DraftCommand::Done
        );
        assert!(matches!(
            parse_command("nope", "{}", limits),
            Err(DraftError::UnknownTool { .. })
        ));
        assert!(matches!(
            parse_command(DRAFT_APPEND_TOOL, r#"{"text":1}"#, limits),
            Err(DraftError::BadArguments { .. })
        ));
    }

    #[test]
    fn tool_specs_cover_every_draft_tool() {
        let specs = tool_specs(DraftLimits::default());
        // 从 `DRAFT_TOOLS` 取，不写死条数（D544）：加一个草稿工具不该改这里。
        assert_eq!(specs.len(), DRAFT_TOOLS.len());
        for name in DRAFT_TOOLS {
            assert!(specs.iter().any(|spec| spec.name == name), "{name}");
        }
        let append = &specs[0];
        assert_eq!(append.parameters["required"][0], "text");
        assert!(append.description.is_some());
    }

    #[test]
    fn pick_key_prefers_paths_over_identifiers() {
        assert_eq!(
            pick_key("改 crates/core/src/runtime.rs 里的 retry_policy 吧"),
            Some((PATH_KEY.to_string(), RequireKind::Path))
        );
        assert_eq!(pick_key("继续吧"), None);
        assert_eq!(
            pick_key("先 cargo test"),
            Some(("cargo".into(), RequireKind::Command))
        );
        assert_eq!(
            pick_key("报 INVALID_ARGUMENT 了"),
            Some(("invalid_argument".into(), RequireKind::Code))
        );
    }

    #[test]
    fn coverage_flags_missing_path_but_skips_chitchat() {
        let (_, units) = history();
        let above = &units[..2];
        let report = check_coverage(above, "改好了重试逻辑。");
        assert!(!report.is_complete());
        assert_eq!(report.missing.len(), 1);
        assert_eq!(report.missing[0].key, PATH_KEY);

        let report = check_coverage(above, &format!("改了 {PATH_KEY} 的重试逻辑"));
        assert!(report.is_complete());
        assert_eq!(report.required.len(), 1, "同一关键字去重");
    }

    #[test]
    fn start_picks_cut_and_freezes_snapshot() {
        let (session, units) = history();
        let job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        assert_eq!(job.cut_after_seq(), 2);
        assert_eq!(job.above().len(), 2);
        assert_eq!(job.state(), JobState::Collecting);
    }

    #[test]
    fn start_reports_nothing_to_compress_when_everything_fits() {
        let (session, units) = history();
        let err = CompressionJob::start(session, &units, 100_000, 0, CompressionLimits::default())
            .unwrap_err();
        assert_eq!(err, CompressError::NothingToCompress);
    }

    /// 切点按调用方的口径算（D494）。
    ///
    /// `history()` 里每个单元存的是 200 token，`keep_recent = 400` 时默认口径会切（见
    /// `start_picks_cut_and_freezes_snapshot`）。换成 50/单元，同一条预算就装得下全部——
    /// 这时候必须报 `NothingToCompress`，而不是照旧切一刀。
    /// 长度闸跟着词表走（D500）。
    ///
    /// 同一份草稿、同一条 `SUMMARY_MAX_TOKENS`：字符近似下超，真词表下不超。
    /// 中文上 L0 高估近一倍，于是"摘要不超过 2048"实际只放得下一千出头，
    /// 而模型是照着真词表在写——这条钉住的是"闸换尺子了"。
    ///
    /// 草稿要**先满足覆盖率**（`history()` 里那两条用户消息的关键字），
    /// 否则先撞上的是 `Coverage` 而不是长度闸，测的就不是这件事了。
    #[test]
    fn the_summary_length_gate_follows_the_vocabulary() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 10, CompressionLimits::default()).unwrap();
        // 分两次追加：单次上限 8 KiB，5000 个汉字有 15 KB。
        let head = format!(
            "改 {PATH_KEY} 的重试逻辑，跑 cargo test。{}",
            "摘要".repeat(1_200)
        );
        let tail = "摘要".repeat(1_300);
        job.handle(DRAFT_APPEND_TOOL, &format!(r#"{{"text":"{head}"}}"#))
            .unwrap();
        job.handle(DRAFT_APPEND_TOOL, &format!(r#"{{"text":"{tail}"}}"#))
            .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();

        // 字符近似：五千多个汉字 → 五千多 token，超 2048。
        let mut approx = job.clone().with_count(Count::Approx);
        assert!(matches!(
            approx.commit(&mut MemoryArchive::new(), 20),
            Err(CompressError::TooLong { tokens, limit })
                if tokens > limit && limit == excerpt::SUMMARY_MAX_TOKENS
        ));

        // 同一份草稿，换一份把"摘要摘要"合成一个 token 的词表：四字一 token，远低于上限。
        // `Count::Exact` 存的是 `&'static`（生产里来自 `hf::cache()` 的进程级单例）。
        // 测试里没有那个单例，就泄漏一份：进程结束就回收，而这条测的是口径不是生命周期。
        let tokenizer: &'static crate::tokens::hf::HfTokenizer = Box::leak(Box::new(
            crate::tokens::hf::HfTokenizer::from_json(
                r#"{
                    "added_tokens": [],
                    "normalizer": null,
                    "pre_tokenizer": null,
                    "model": {
                        "type": "BPE",
                        "vocab": {"摘":0,"要":1,"摘要":2,"摘要摘要":3},
                        "merges": ["摘 要", "摘要 摘要"]
                    }
                }"#,
            )
            .expect("小词表"),
        ));
        let mut exact = job.clone().with_count(Count::Exact(tokenizer));
        let outcome = exact
            .commit(&mut MemoryArchive::new(), 20)
            .expect("按词表数不该超");
        assert!(
            outcome.trace.draft_tokens < 1_500,
            "四字一 token，五千字不该到 1500：{}",
            outcome.trace.draft_tokens
        );
        // 与近似口径差着一个量级——这就是"两把尺子"的证据。
        assert!(
            u64::from(outcome.trace.draft_tokens) * 2
                < u64::from(estimate_tokens(&head) + estimate_tokens(&tail)),
            "词表口径 {} 应当明显小于字符近似 {}",
            outcome.trace.draft_tokens,
            estimate_tokens(&head) + estimate_tokens(&tail)
        );
    }

    #[test]
    fn start_with_counts_by_the_callers_estimator() {
        let (session, units) = history();

        let cheap = |_: &AtomicUnit| 50;
        let err = CompressionJob::start_with(
            session,
            &units,
            400,
            0,
            CompressionLimits::default(),
            &cheap,
        )
        .unwrap_err();
        assert_eq!(err, CompressError::NothingToCompress, "4 × 50 装得下 400");
    }

    /// D258 折行之后工具结果在 `Part::Tool.output` 里，`content()` 只剩正文。
    /// 压缩材料、归档、兜底清单都只读 `content()` 的话，工具结果整段丢掉（D594 补）。
    #[test]
    fn tool_output_survives_material_and_archive() {
        let session = SessionId::new();
        let user = turn(
            session,
            1,
            Role::User,
            SourceTag::History,
            "帮我读一下 crates/core/src/runtime.rs 的重试逻辑",
            200,
        );
        let mut call = Message::tool_call_message(
            MessageId::new(session, 2),
            vec![crate::message::OutgoingToolCall::new(
                "c1",
                "read_file",
                r#"{"path":"crates/core/src/runtime.rs"}"#,
            )],
            200,
            0,
            LogicalClock::new(2),
        );
        call.set_tool_output(
            "c1",
            "E0282 类型推断失败，重试三次",
            crate::message::ToolStatus::Ok,
        );
        let pair = AtomicUnit::tool_pair(call).unwrap();
        let tail = turn(session, 3, Role::User, SourceTag::History, "继续", 200);
        let units = vec![user, pair, tail];
        let job =
            CompressionJob::start(session, &units, 200, 10, CompressionLimits::default()).unwrap();
        assert_eq!(job.above().len(), 2, "线上是 user + 工具对");

        let text = crate::compress::runner::material(&job);
        assert!(text.contains("E0282"), "压缩材料里要有工具结果：{text}");

        let mut archive = MemoryArchive::new();
        let mut job = job;
        let outcome = job.commit_fallback(&mut archive, 20).unwrap();
        assert_eq!(
            outcome.archived.len(),
            2,
            "工具对（正文为空、结果在块里）也要进归档"
        );
        let all: String = outcome
            .archived
            .iter()
            .map(|rf| archive.fetch(rf).unwrap().content)
            .collect::<Vec<_>>()
            .join("\n");
        assert!(all.contains("E0282"), "归档里要有工具结果原文：{all}");
    }

    #[test]
    fn end_to_end_commit_archives_original_and_draws_divider() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 10, CompressionLimits::default()).unwrap();
        job.handle(
            DRAFT_APPEND_TOOL,
            &format!(r#"{{"text":"任务：改 {PATH_KEY} 的重试逻辑，已完成。"}}"#),
        )
        .unwrap();
        let reply = job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        assert!(reply.done);

        let mut archive = MemoryArchive::new();
        let outcome = job.commit(&mut archive, 20).unwrap();
        assert_eq!(job.state(), JobState::Committed);
        assert_eq!(outcome.divider.kind, DividerKind::Compression);
        assert_eq!(outcome.divider.after_seq, 2);
        assert!(!outcome.forced);
        assert!(outcome.coverage.is_complete());
        // 线上两条消息原文都在归档里，一条没删
        assert_eq!(outcome.archived.len(), 2);
        for rf in &outcome.archived {
            assert!(!archive.fetch(rf).unwrap().content.is_empty());
        }
        // 归档里存的是**注入份**（摘要 + 摘录），不是草稿本身；两者必须能在重启后对得上（D143）
        assert_eq!(
            archive.fetch(&outcome.summary_ref).unwrap().content,
            outcome.injected
        );
        assert!(
            outcome.injected.starts_with(&outcome.summary),
            "注入份必须以草稿摘要开头"
        );
        assert!(
            outcome.injected.contains("[原文节选"),
            "窗口里有原话时必须带摘录块"
        );
        assert_eq!(outcome.trace.draft_chars, outcome.summary.chars().count());
        assert_eq!(outcome.trace.units_above, 2);
        // 注入消息：来源是运行时指令，内容是注入份
        let injection = outcome.summary_injection(MessageId::new(session, 5), LogicalClock::new(5));
        assert_eq!(injection.source, SourceTag::InstructionInjection);
        assert_eq!(injection.role, Role::Assistant);
        assert_eq!(injection.tool_calls()[0].output, outcome.injected);
    }

    #[test]
    fn fallback_summary_respects_length_gate() {
        // 造一段"很多条短消息"的历史：兜底摘要逐条列指针会撑爆，闸必须把它压住。
        let session = SessionId::new();
        let mut units = Vec::new();
        for seq in 1..=300u64 {
            let role = if seq % 2 == 0 {
                Role::User
            } else {
                Role::Assistant
            };
            let message = Message::text(
                MessageId::new(session, seq),
                role,
                SourceTag::History,
                format!("第 {seq} 条消息，正文略长一点好让指针行也长一点：{seq}{seq}{seq}"),
                40,
                0,
                LogicalClock::new(seq),
            );
            units.push(AtomicUnit::turn(message).unwrap());
        }
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let mut archive = MemoryArchive::new();
        let outcome = job.commit_fallback(&mut archive, 10).unwrap();
        assert!(outcome.forced);
        assert!(
            estimate_tokens(&outcome.summary) <= excerpt::SUMMARY_MAX_TOKENS,
            "兜底摘要也得受长度闸管，实际 {} token",
            estimate_tokens(&outcome.summary)
        );
        assert!(
            outcome.summary.contains("未列出"),
            "被压掉的条目要说出来，不能假装都列了"
        );
        assert!(
            outcome.summary.contains('共'),
            "总数要在，否则看不出漏了多少"
        );
    }

    #[test]
    fn commit_rejects_overlong_summary() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let long = "字".repeat(excerpt::SUMMARY_MAX_TOKENS as usize + 200);
        job.handle(DRAFT_APPEND_TOOL, &format!(r#"{{"text":"{long}"}}"#))
            .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        let mut archive = MemoryArchive::new();
        match job.commit(&mut archive, 20).unwrap_err() {
            CompressError::TooLong { tokens, limit } => {
                assert_eq!(limit, excerpt::SUMMARY_MAX_TOKENS);
                assert!(tokens > limit, "报的 token 数要真的超了上限");
            }
            other => panic!("期望 TooLong，得到 {other:?}"),
        }
        assert_eq!(job.state(), JobState::Rejected, "超长应当退回而不是硬提交");
    }

    #[test]
    fn overlong_summary_burns_rounds_then_forces() {
        let (session, units) = history();
        let limits = CompressionLimits::default();
        let mut job = CompressionJob::start(session, &units, 400, 0, limits).unwrap();
        let long = "字".repeat(excerpt::SUMMARY_MAX_TOKENS as usize + 200);
        job.handle(DRAFT_APPEND_TOOL, &format!(r#"{{"text":"{long}"}}"#))
            .unwrap();
        let mut archive = MemoryArchive::new();
        // 第 1..=max_rounds 次退回，第 max_rounds+1 次转 Forced
        for _ in 0..limits.max_rounds {
            job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
            assert!(matches!(
                job.commit(&mut archive, 20).unwrap_err(),
                CompressError::TooLong { .. }
            ));
        }
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        assert!(matches!(
            job.commit(&mut archive, 20).unwrap_err(),
            CompressError::TooManyRounds { .. }
        ));
        assert_eq!(job.state(), JobState::Forced);
    }

    #[test]
    fn commit_requires_done_first() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let mut archive = MemoryArchive::new();
        assert_eq!(job.commit(&mut archive, 0), Err(CompressError::NotDone));
    }

    #[test]
    fn rejection_returns_missing_items_and_allows_fix() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        job.handle(DRAFT_APPEND_TOOL, r#"{"text":"改好了重试逻辑。"}"#)
            .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();

        let mut archive = MemoryArchive::new();
        let err = job.commit(&mut archive, 0).unwrap_err();
        match &err {
            CompressError::Coverage {
                summary,
                rounds_left,
            } => {
                assert!(summary.contains('1'), "说了缺几项：{summary}");
                assert_eq!(*rounds_left, 2);
            }
            other => panic!("期望覆盖率不足，实际 {other:?}"),
        }
        assert!(err.tool_text().contains(DRAFT_DONE_TOOL));
        assert_eq!(job.state(), JobState::Rejected);
        assert!(archive.is_empty(), "拒绝提交时不该落任何归档");

        // 模型补上缺失项，重新定稿
        job.handle(
            DRAFT_EDIT_TOOL,
            &format!(r#"{{"find":"改好了","replace":"已按 {PATH_KEY} 改好了"}}"#),
        )
        .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        let outcome = job.commit(&mut archive, 5).unwrap();
        assert!(outcome.coverage.is_complete());
        assert_eq!(outcome.trace.rounds, 1);
    }

    #[test]
    fn too_many_rounds_ends_collection_and_allows_fallback() {
        let (session, units) = history();
        let limits = CompressionLimits {
            max_rounds: 1,
            ..CompressionLimits::default()
        };
        let mut job = CompressionJob::start(session, &units, 400, 0, limits).unwrap();
        let mut archive = MemoryArchive::new();

        job.handle(DRAFT_APPEND_TOOL, r#"{"text":"一句话。"}"#)
            .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        assert!(matches!(
            job.commit(&mut archive, 0),
            Err(CompressError::Coverage { rounds_left: 1, .. })
        ));

        job.handle(DRAFT_APPEND_TOOL, r#"{"text":"一句话。"}"#)
            .unwrap();
        job.handle(DRAFT_DONE_TOOL, "{}").unwrap();
        assert_eq!(
            job.commit(&mut archive, 0),
            Err(CompressError::TooManyRounds { max: 1 })
        );
        assert_eq!(job.state(), JobState::Forced);

        // 次数用尽后不再收草稿操作
        assert!(matches!(
            job.handle(DRAFT_APPEND_TOOL, r#"{"text":"再来。"}"#),
            Err(CompressError::Draft(DraftError::AlreadyDone))
        ));

        // 兜底照样能提交
        let outcome = job.commit_fallback(&mut archive, 1).unwrap();
        assert!(outcome.forced);
        assert_eq!(job.state(), JobState::Forced);
    }

    #[test]
    fn fallback_builds_pointer_summary_without_model() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let mut archive = MemoryArchive::new();
        let outcome = job.commit_fallback(&mut archive, 7).unwrap();
        assert!(outcome.forced);
        assert_eq!(job.state(), JobState::Forced);
        assert_eq!(outcome.divider.kind, DividerKind::Compression);
        assert!(outcome.summary.contains("压缩兜底"));
        assert!(outcome.summary.contains(&outcome.archived[0].to_string()));
        assert!(outcome.trace.forced);
        // 兜底也要归档原文
        assert_eq!(archive.stat().unwrap().entries, 3, "两条消息 + 摘要");
    }

    #[test]
    fn tools_are_refused_after_commit() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let mut archive = MemoryArchive::new();
        job.commit_fallback(&mut archive, 0).unwrap();
        assert!(matches!(
            job.handle(DRAFT_APPEND_TOOL, r#"{"text":"晚了"}"#),
            Err(CompressError::Draft(DraftError::AlreadyDone))
        ));
    }

    #[test]
    fn empty_draft_cannot_be_declared_done() {
        let (session, units) = history();
        let mut job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        assert!(matches!(
            job.handle(DRAFT_DONE_TOOL, "{}"),
            Err(CompressError::Draft(DraftError::EmptyText))
        ));
        assert_eq!(job.state(), JobState::Collecting);
    }

    #[test]
    fn session_mismatch_is_reported() {
        let (_, units) = history();
        let err = CompressionJob::start(
            SessionId::new(),
            &units,
            400,
            0,
            CompressionLimits::default(),
        )
        .unwrap_err();
        assert!(matches!(err, CompressError::SessionMismatch { .. }));
    }

    #[test]
    fn unit_id_of_frozen_snapshot_is_stable() {
        // 冻结快照不随外部改动变化：改外面的列表，job 里的单元数不变。
        let (session, mut units) = history();
        let job =
            CompressionJob::start(session, &units, 400, 0, CompressionLimits::default()).unwrap();
        let before = job.above().len();
        units.truncate(1);
        assert_eq!(job.above().len(), before);
        assert_eq!(job.above()[0].id, UnitId::new(session, 1));
    }
}
