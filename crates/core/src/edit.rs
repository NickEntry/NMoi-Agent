//! 块级编辑（用户需求：长按思考块 / 工具调用块直接改内容）。
//!
//! 三种锁是正交的（notes/decisions.md D11）：
//!
//! | 标记 | 谁设 | 挡住什么 | 不挡什么 |
//! |---|---|---|---|
//! | `protected` | 系统（失败/错误/异常） | 一切压缩 | — |
//! | `pinned` | 用户/策略 | 重排 | 编辑、压缩 |
//! | `locked` | 用户 | **内容编辑、重排** | **压缩、丢弃、回灌** |
//!
//! Q7 结论（D11）：`locked` 连位置一起锁。要动位置先问 `pinned || locked`。
//!
//! 编辑不是"直接改字符串"：每次编辑都要重算 token、递增 revision、
//! 留下前后哈希，否则 undo 与同步冲突判断都没有依据。

use sha2::{Digest, Sha256};

use crate::ids::{MessageId, UnitId};
use crate::message::{AtomicUnit, Message, Part, Role, UnitError};
use crate::tokens::estimate_tokens;

/// 一块内容的上限。**这是防呆，不是防攻击**：真被塞进 200 KB 的思考块，
/// 下一次请求的预算会被它吃掉一大半，而用户在界面上根本翻不到底。
///
/// 放在 core 而不是 FFI：手动编辑（`nmoi_storage_apply_block_edit_json`）与模型改消息
/// （`edit_message`）都受这一条约束，两处各写一个数字迟早对不上。
pub const MAX_BLOCK_BYTES: usize = 200_000;

/// 可选中的块。长按 UI 上的哪个区域，就落到哪个选择器。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BlockSelector {
    /// 正文：assistant 回复、用户输入、工具结果原文。
    Output,
    /// 思考块（`reasoning`）。
    Thinking,
    /// 第 `index` 个工具调用的参数（tool_calls[index].arguments）。
    ToolCall { index: usize },
    /// 按 part id 定位（D257）：`part:p3` 改这一块的主字段（正文 / 思考 / 工具参数），
    /// `part:p3:out` 改工具块的输出。
    ///
    /// 为什么要有这一条：序号轴（`tool:<i>`）删掉一个调用，后面的全错位；
    /// 而 part id 是写进库里的、删了也不复用（`next_part_id` 取 max+1）。
    Part { id: String, output: bool },
    /// 第 `index` 个工具调用的**结果**（`role = Tool` 那条消息的 `content`）。
    ///
    /// 与 [`BlockSelector::ToolCall`] 分开命名（0.15f / D188）：结果在**另一条消息**上，
    /// 把两者混成一个 `output`，模型说"改第 0 个工具的结果"就会落到调用消息的正文上。
    ToolResult { index: usize },
}

impl BlockSelector {
    /// 一条消息最多能有几个工具调用块（与 FFI 手动编辑那套 `tool:<index>` 同一上限）。
    pub const MAX_TOOL_INDEX: usize = 64;

    /// 从 `output` / `thinking` / `tool:<index>` 解析。
    ///
    /// **不猜**：猜错就是把内容写到另一列上，而"点思考卡、结果正文变了"这种故障
    /// 在界面上看着像灵异事件。手动编辑的 FFI 入口与模型的 `edit_message` 都走这一份。
    pub fn parse(text: &str) -> Result<Self, String> {
        match text {
            "output" => Ok(BlockSelector::Output),
            "thinking" => Ok(BlockSelector::Thinking),
            other => {
                // `tool:` = 调用参数，`tool_result:` = 结果正文（0.15f）。两者前缀不同，
                // 不能共用一个 strip：`tool_result:0` 会被 `tool:` 那条抢先认成"参数第 0 个"。
                if let Some(tail) = other.strip_prefix("part:") {
                    let (id, output) = match tail.strip_suffix(":out") {
                        Some(id) => (id, true),
                        None => (tail, false),
                    };
                    if id.is_empty() || !id.starts_with('p') {
                        return Err(format!(
                            "`{other}` 里的 part id 要写成 `p3` 这样（收到 `{id}`）"
                        ));
                    }
                    return Ok(BlockSelector::Part {
                        id: id.to_string(),
                        output,
                    });
                }
                let (which, tail) = if let Some(tail) = other.strip_prefix("tool_result:") {
                    ("工具结果", tail)
                } else if let Some(tail) = other.strip_prefix("tool:") {
                    ("工具参数", tail)
                } else {
                    return Err(format!(
                        "块只能是 output / thinking / tool:<index> / tool_result:<index>，收到 `{other}`"
                    ));
                };
                let index = tail.parse::<usize>().map_err(|_| {
                    format!(
                        "`{other}` 的 index 必须是 0–{} 的整数",
                        Self::MAX_TOOL_INDEX - 1
                    )
                })?;
                if index >= Self::MAX_TOOL_INDEX {
                    return Err(format!(
                        "`{other}` 的 index 必须是 0–{} 的整数",
                        Self::MAX_TOOL_INDEX - 1
                    ));
                }
                if which == "工具结果" {
                    Ok(BlockSelector::ToolResult { index })
                } else {
                    Ok(BlockSelector::ToolCall { index })
                }
            }
        }
    }

    pub fn as_str(&self) -> String {
        match self {
            BlockSelector::Output => "output".into(),
            BlockSelector::Thinking => "thinking".into(),
            BlockSelector::ToolCall { index } => format!("tool_call:{index}"),
            BlockSelector::ToolResult { index } => format!("tool_result:{index}"),
            BlockSelector::Part { id, output } => {
                if *output {
                    format!("part:{id}:out")
                } else {
                    format!("part:{id}")
                }
            }
        }
    }

    /// 工具调用序号（参数块与结果块共用同一个序号轴）。
    pub fn tool_index(&self) -> Option<usize> {
        match self {
            BlockSelector::ToolCall { index } | BlockSelector::ToolResult { index } => Some(*index),
            BlockSelector::Part { .. } => None,
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EditRequest {
    pub unit_id: UnitId,
    /// 单元里有多条消息时（工具对）用它指定目标；`None` 表示首条。
    pub message_id: Option<MessageId>,
    pub block: BlockSelector,
    pub content: String,
}

impl EditRequest {
    pub fn new(unit_id: UnitId, block: BlockSelector, content: impl Into<String>) -> Self {
        Self {
            unit_id,
            message_id: None,
            block,
            content: content.into(),
        }
    }

    pub fn on_message(mut self, message_id: MessageId) -> Self {
        self.message_id = Some(message_id);
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EditOutcome {
    pub message_id: MessageId,
    pub block: String,
    pub before_hash: String,
    pub after_hash: String,
    pub tokens_before: u32,
    pub tokens_after: u32,
    pub revision: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum EditError {
    #[error("请求的单元 {requested} 与实际单元 {actual} 不一致")]
    UnitMismatch { requested: UnitId, actual: UnitId },
    #[error("消息 {0} 不在该单元里")]
    MessageNotFound(MessageId),
    #[error("消息 {0} 被用户锁定，不能编辑内容（压缩不受影响）")]
    Locked(MessageId),
    #[error("消息 {0} 没有思考块")]
    NoThinking(MessageId),
    #[error("消息 {message} 没有第 {index} 个工具调用")]
    NoSuchToolCall { message: MessageId, index: usize },
    #[error("内容没有变化")]
    NoChange,
    #[error("编辑后单元结构非法: {0}")]
    Invalid(#[from] UnitError),
    /// 单消息的 `apply_edit` 到不了工具结果（它在另一条消息上）。
    #[error("工具结果块要用单元级编辑（edit_unit）：结果在另一条消息里，单块编辑到不了")]
    NeedsUnit,
    /// 未闭合的单元不许编辑（D184 的编辑纪律第一条）：改完也没法验证配对。
    #[error("单元 {0} 还没闭合（有工具调用没拿到结果），不能编辑")]
    UnitOpen(UnitId),
    /// 工具块只能成对删。
    #[error("工具块是成对的（第 {index} 个调用 + 它的结果）：删除要两边一起删，这次只删了{side}")]
    UnpairedDelete { index: usize, side: &'static str },
    /// 一条消息带多个调用时，删单个会把它跟结果的关系撕开。
    ///
    /// 同一轮并行几个调用时这条会经常出现（D253 起它们装在一个单元里），所以话要说全：
    /// 不能只删一个，但整条删是有路的（长按那条消息 → 删除，按单元删）。
    #[error(
        "这条消息里一次发了 {count} 个工具调用，不能只删其中一个：\
         要删就整条删（长按那条消息 → 删除），或者别删"
    )]
    ManyCalls { message: MessageId, count: usize },
    #[error("同一次调用里把「{0}」写了两遍：落库按顺序来，后一遍会盖掉前一遍")]
    Duplicate(String),
    #[error("正文不能删：删掉正文等于把这条消息变成空壳（要清空就改用 set，别用 delete）")]
    CannotDeleteOutput,
    #[error("消息 {message} 里没有 `{part}` 这一块")]
    NoSuchPart { message: MessageId, part: String },
    #[error("消息 {message} 的 `{part}` 是工具参数，不是 JSON 对象：参数会原样发给上游，坏了下一次请求直接 400")]
    MalformedToolArguments { message: MessageId, part: String },
    #[error("第 {index} 项是工具结果，但消息 {message} 没有第 {index} 个工具调用")]
    NoSuchToolResult { message: MessageId, index: usize },
    #[error("没有给任何改动：要改就指明改哪一块")]
    NoOps,
    /// D184 第 5 条：删除类先过覆盖率，硬事实缺失就拒绝执行。
    #[error(
        "删掉「{block}」会丢掉「{fact}」——这段内容的别处没有它。要删就先把那句话写进正文，或者别删"
    )]
    WouldLoseFact { fact: String, block: String },
}

/// 应用一次块级编辑。
pub fn apply_edit(unit: &mut AtomicUnit, request: &EditRequest) -> Result<EditOutcome, EditError> {
    if unit.id != request.unit_id {
        return Err(EditError::UnitMismatch {
            requested: request.unit_id.clone(),
            actual: unit.id.clone(),
        });
    }

    let index = match &request.message_id {
        Some(message_id) => unit
            .messages
            .iter()
            .position(|message| &message.id == message_id)
            .ok_or_else(|| EditError::MessageNotFound(message_id.clone()))?,
        None => 0,
    };

    if unit.messages[index].locked {
        return Err(EditError::Locked(unit.messages[index].id.clone()));
    }

    let outcome = {
        let message = &mut unit.messages[index];
        let tokens_before = message.tokens;
        let (before, after) = match request.block {
            BlockSelector::Output => {
                let before = message.content().clone();
                message.set_text(request.content.clone());
                (before, message.content().clone())
            }
            BlockSelector::Thinking => {
                let before = message.reasoning().clone().unwrap_or_default();
                if request.content.trim().is_empty() {
                    message.set_reasoning(None);
                } else {
                    message.set_reasoning(Some(request.content.clone()));
                }
                (before, message.reasoning().clone().unwrap_or_default())
            }
            BlockSelector::ToolCall { index: call_index } => {
                let before =
                    message
                        .tool_argument(call_index)
                        .ok_or_else(|| EditError::NoSuchToolCall {
                            message: message.id.clone(),
                            index: call_index,
                        })?;
                message.set_tool_argument(call_index, request.content.clone());
                (before, request.content.clone())
            }
            BlockSelector::Part { ref id, output } => {
                let before =
                    message
                        .part_field(id, output)
                        .ok_or_else(|| EditError::NoSuchPart {
                            message: message.id.clone(),
                            part: id.clone(),
                        })?;
                if !message.set_part_field(id, output, request.content.clone()) {
                    return Err(EditError::NoSuchPart {
                        message: message.id.clone(),
                        part: id.clone(),
                    });
                }
                (before, request.content.clone())
            }
            // 工具结果在**另一条消息**上：单消息的 `apply_edit` 到不了那儿。
            // 报出来而不是悄悄改成调用参数——"点结果卡、参数变了"是最难查的一种。
            BlockSelector::ToolResult { .. } => return Err(EditError::NeedsUnit),
        };

        if before == after {
            return Err(EditError::NoChange);
        }

        message.tokens = message_tokens(message);
        message.revision = message.revision.saturating_add(1);

        EditOutcome {
            message_id: message.id.clone(),
            block: request.block.as_str(),
            before_hash: digest(&before),
            after_hash: digest(&after),
            tokens_before,
            tokens_after: message.tokens,
            revision: message.revision,
        }
    };

    // 编辑可能把结构改坏（例如清空正文又删掉思考），校验一次再交给上层。
    unit.validate()?;
    Ok(outcome)
}

/// 用户锁定 / 解锁。锁定本身不算内容编辑，不加 revision。
///
/// 返回改动前的状态。
pub fn set_locked(
    unit: &mut AtomicUnit,
    message_id: &MessageId,
    locked: bool,
) -> Result<bool, EditError> {
    let message = unit
        .messages
        .iter_mut()
        .find(|message| &message.id == message_id)
        .ok_or_else(|| EditError::MessageNotFound(message_id.clone()))?;
    let previous = message.locked;
    message.locked = locked;
    Ok(previous)
}

// ---------------------------------------------------------------------------
// 0.15f / D188：一次调用里改多块（`edit_unit` 的纯逻辑）
// ---------------------------------------------------------------------------

/// 块的中文名。给模型看的那句话、给用户看的报告都用它，一处一个说法就够了。
pub fn block_label(block: BlockSelector) -> String {
    match block {
        BlockSelector::Output => "正文".into(),
        BlockSelector::Thinking => "思考块".into(),
        BlockSelector::ToolCall { index } => format!("工具参数 #{index}"),
        BlockSelector::ToolResult { index } => format!("工具结果 #{index}"),
        BlockSelector::Part { id, output } => {
            if output {
                format!("{id} 的输出")
            } else {
                id
            }
        }
    }
}

/// 一条消息里的一块：`(第几段, 块选择器)`。
///
/// 为什么要有它（2026-11-26）：折行（D258）之后**一轮回答是几条消息**（每轮一条），
/// 而用户在界面上看到的是一个整体（工具卡 + 正文），他长按那条正文点「编辑」时，
/// 想改的是**屏幕上那一片**。以前编辑只落在那一条消息上，于是红框里两段工具、
/// 一段思考全都改不到——"编辑整条消息"名不副实。
///
/// 界面上有 id，直接按消息分组（`Storage::apply_turn_edits`）；
/// 模型看不见 id，只能按"这一轮里的第几条"定位，于是 `round` 那一栏是给它的。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TurnOp {
    /// 这一轮里的第几条消息（0 起）。`None` = 按块找（见 `edit::resolve_op_round`）。
    pub round: Option<usize>,
    pub op: BlockOp,
}

impl TurnOp {
    pub fn on(op: BlockOp) -> Self {
        Self { round: None, op }
    }

    pub fn at(round: usize, op: BlockOp) -> Self {
        Self {
            round: Some(round),
            op,
        }
    }

    pub fn block(&self) -> BlockSelector {
        self.op.block()
    }
}

/// 一条工具调用的三样东西：名字、参数、结果。
///
/// 为什么工具块要单独一条路（2026-11-26）：块级动作（`BlockOp`）只能"改这一块的某个字段"，
/// 表达不了"多一条调用""少一条""换个名字"。而用户说得很清楚——**工具块能增删是设计，
/// 不是限制**。一条消息里的工具清单本来就可以整份重写。
///
/// `call_id` 不在这里：它是配对用的内部编号，按**位置**沿用旧的，多出来的现生成。
/// 让用户/模型去写一串 uuid 只会写错。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ToolSpec {
    pub name: String,
    pub arguments: String,
    pub output: String,
    /// 描述（D577）。`None` = 清空/没写过——**整份替换时它也是整份替换的**：
    /// 界面提交的那一份里有什么就写什么，与其它字段同一条规矩。
    pub note: Option<String>,
}

/// 一条消息上要写的东西：块级动作 +（可选）**整份**工具清单。
///
/// `tools = None` 表示"不动工具块"；`Some(vec![])` 表示"全删掉"。
/// 两者必须分开——`None` 当成空数组的话，改一次正文就会把工具卡全清掉。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TurnEdit {
    pub message: MessageId,
    pub ops: Vec<BlockOp>,
    pub tools: Option<Vec<ToolSpec>>,
}

impl TurnEdit {
    /// 只改块，不动工具清单（模型那条路就是这么用的）。
    pub fn blocks(message: MessageId, ops: Vec<BlockOp>) -> Self {
        Self {
            message,
            ops,
            tools: None,
        }
    }
}

/// 一次调用里的一个动作。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BlockOp {
    /// 写入 / 替换一块内容。思考块给空串等于删掉它（沿用 0.14x 的语义）。
    Set {
        block: BlockSelector,
        content: String,
    },
    /// 删掉一块（或一对工具块）。只有思考块与工具对允许删。
    Delete { block: BlockSelector },
}

impl BlockOp {
    pub fn block(&self) -> BlockSelector {
        match self {
            BlockOp::Set { block, .. } | BlockOp::Delete { block } => block.clone(),
        }
    }

    pub fn is_delete(&self) -> bool {
        matches!(self, BlockOp::Delete { .. })
    }
}

/// 计划里的一条：**已经落到具体消息上**，storage 照着写就行。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlannedOp {
    pub message: MessageId,
    pub block: BlockSelector,
    /// 中文名（正文 / 思考块 / 工具参数 #N / 工具结果 #N）。
    pub label: String,
    pub before: String,
    /// `None` = 这一块被删掉。
    pub after: Option<String>,
    pub before_hash: String,
    pub after_hash: String,
    /// 正文改写要落红（写 `tooledit_message`，原文留蓝）。
    pub red: bool,
}

/// 一次单元级编辑的执行计划。
///
/// core 只算不写：`(scope, key) → JSON` 的 undo 日志、版本表那两列、删行时的级联，
/// 都在 storage 那边一个事务里做。这一份是"要写什么"的唯一说法。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnitPlan {
    pub unit: UnitId,
    pub ops: Vec<PlannedOp>,
    /// 内容和现状一样、因此没有写进去的块（中文名）。**不是错误**：模型原样重发很常见，
    /// 但工具必须把它报出来，否则"改了 3 处"和"实际写了 2 处"对不上。
    pub unchanged: Vec<String>,
    /// 要整块删掉的 part id（工具块是调用 + 结果同一块，删一次就没了）。
    pub remove_parts: Vec<String>,
}

/// 把一个块落到具体消息上。
///
/// 工具结果**按 `call_id` 配对**，不按"下一条消息"：并行调用时结果的先后不保证，
/// 按下标去猜就会把第 0 个调用的结果认成第 1 个的。
fn block_message(
    unit: &AtomicUnit,
    anchor: &MessageId,
    block: BlockSelector,
) -> Result<MessageId, EditError> {
    let message = unit
        .messages
        .iter()
        .find(|message| &message.id == anchor)
        .ok_or_else(|| EditError::MessageNotFound(anchor.clone()))?;
    match block {
        BlockSelector::ToolCall { index } => {
            message
                .tool_calls()
                .get(index)
                .ok_or_else(|| EditError::NoSuchToolCall {
                    message: anchor.clone(),
                    index,
                })?;
            Ok(anchor.clone())
        }
        BlockSelector::ToolResult { index } => {
            // 结果长在调用块上（D258）：同一个 part，只是取的是 `output` 那一栏。
            // 这里仍然检查序号，为的是"改第 3 个工具"在不存在的第 3 个上照样报错，不静默落空。
            message
                .tool_calls()
                .get(index)
                .ok_or_else(|| EditError::NoSuchToolResult {
                    message: anchor.clone(),
                    index,
                })?;
            Ok(anchor.clone())
        }
        _ => Ok(anchor.clone()),
    }
}

/// 一个块选择器指向哪个 part（删除时按它摘块）。
pub fn part_of(block: &BlockSelector, message: &Message) -> Option<String> {
    match block {
        BlockSelector::ToolCall { index } | BlockSelector::ToolResult { index } => message
            .tool_calls()
            .get(*index)
            .map(|call| call.part.clone()),
        BlockSelector::Part { id, .. } => Some(id.clone()),
        _ => None,
    }
}

/// 一项动作落到"这一轮里的哪一条消息"。
///
/// 模型看不见 id（id 不随请求发出去），只看得见内容，所以它指位置用的是
/// `round`（这一轮里的第几条）。不带 `round` 时按块找——老形状必须一字不差地工作：
///
/// - 工具块：**带工具调用的那一条**（一轮里只可能有一条，否则它就不是一轮）；
/// - 正文 / 思考：锚点那条（0.15f 起"一轮一条消息"的假设，也是老行为的原样）。
///
/// 判据是"这一轮"= 锚点往前到**最后一条用户消息**之后。用户在界面上看到的那一片
/// （红框）正好是这个范围，所以两边说的是同一个东西。
pub fn resolve_op_round(
    history: &[Message],
    anchor: &MessageId,
    op: &crate::edit::TurnOp,
) -> Result<MessageId, String> {
    let at = history
        .iter()
        .position(|message| &message.id == anchor)
        .ok_or_else(|| format!("这次会话里没有消息 {anchor}"))?;
    // 这一轮的范围：往前找到最后一条用户消息之后。
    let mut start = at;
    while start > 0 && history[start - 1].role != Role::User {
        start -= 1;
    }
    let mut end = at + 1;
    while end < history.len() && history[end].role != Role::User {
        end += 1;
    }
    let round: &[Message] = &history[start..end];
    if round.is_empty() {
        return Err(format!("消息 {anchor} 这一轮是空的"));
    }

    if let Some(index) = op.round {
        return round
            .get(index)
            .map(|message| message.id.clone())
            .ok_or_else(|| {
                format!(
                    "这一轮只有 {} 条消息（0 起），没有第 {index} 条",
                    round.len()
                )
            });
    }

    // 不带 round：按块找。工具块只可能长在带调用的那一条上。
    if op.block().tool_index().is_some() {
        return round
            .iter()
            .find(|message| !message.tool_calls().is_empty())
            .map(|message| message.id.clone())
            .ok_or_else(|| format!("消息 {anchor} 这一轮里没有任何工具调用，改不了工具块"));
    }
    Ok(anchor.clone())
}

/// 提示行里那句"（哪几条消息）"：一条就写它，几条就写范围。
pub(crate) fn describe_targets(targets: &[(MessageId, usize)]) -> String {
    let mut seqs: Vec<u64> = targets.iter().map(|(id, _)| id.seq()).collect();
    seqs.sort_unstable();
    seqs.dedup();
    match seqs.as_slice() {
        [one] => format!("消息 #{one}"),
        [first, .., last] => format!("消息 #{first}–#{last}（{} 条）", seqs.len()),
        [] => "没有消息".to_string(),
    }
}

/// 校验一组块级动作，并算出一份可执行的计划。**不改 `unit`。**
///
/// 校验顺序是有意的：先"这一组动作本身站不站得住"（单元闭合、目标存在、锁定、重复、成对），
/// 再算内容。任何一条不过就整组不动——半批落库比整批拒绝难查得多。
pub fn plan_ops(
    unit: &AtomicUnit,
    anchor: &MessageId,
    ops: &[BlockOp],
) -> Result<UnitPlan, EditError> {
    if !unit.messages.iter().any(|message| &message.id == anchor) {
        return Err(EditError::MessageNotFound(anchor.clone()));
    }
    if !unit.is_closed() {
        return Err(EditError::UnitOpen(unit.id.clone()));
    }
    if ops.is_empty() {
        return Err(EditError::NoOps);
    }

    // 1. 逐个落到具体消息上；重复块与锁定在这里拦。
    let mut resolved: Vec<(MessageId, BlockSelector, &BlockOp)> = Vec::with_capacity(ops.len());
    for op in ops {
        let block = op.block();
        let target = block_message(unit, anchor, block.clone())?;
        if resolved
            .iter()
            .any(|(message, existing, _)| message == &target && *existing == block)
        {
            return Err(EditError::Duplicate(block_label(block)));
        }
        let locked = unit
            .messages
            .iter()
            .find(|message| message.id == target)
            .map(|message| message.locked)
            .unwrap_or(false);
        if locked {
            return Err(EditError::Locked(target));
        }
        // 正文没有"删掉"这一说：删了这条消息就是空壳（`Message::validate` 也拒）。
        if op.is_delete()
            && matches!(block, BlockSelector::Output)
            && unit
                .messages
                .iter()
                .find(|message| message.id == target)
                .map(|message| message.role != Role::Tool)
                .unwrap_or(false)
        {
            return Err(EditError::CannotDeleteOutput);
        }
        resolved.push((target, block, op));
    }

    // 2. 工具块是**一块**（D258）：删掉它就是这一次调用连同结果一起没了。
    //    以前"调用一条消息、结果另一条消息"时才需要成对删，现在单边根本不存在。

    let anchor_message = unit
        .messages
        .iter()
        .find(|message| &message.id == anchor)
        .expect("上面已经确认锚点消息存在");

    // 3. 算 before / after。
    let mut plan = UnitPlan {
        unit: unit.id.clone(),
        ops: Vec::with_capacity(resolved.len()),
        unchanged: Vec::new(),
        remove_parts: Vec::new(),
    };
    for (target, block, op) in resolved {
        let message = unit
            .messages
            .iter()
            .find(|message| message.id == target)
            .expect("block_message 已经确认过这条消息存在");
        let before = match block {
            BlockSelector::Thinking => message.reasoning().clone().unwrap_or_default(),
            BlockSelector::ToolCall { index } => message
                .tool_calls()
                .get(index)
                .map(|call| call.arguments.clone())
                .unwrap_or_default(),
            BlockSelector::ToolResult { index } => message
                .tool_calls()
                .get(index)
                .map(|call| call.output.clone())
                .unwrap_or_default(),
            BlockSelector::Output => message.content(),
            BlockSelector::Part { ref id, output } => {
                message.part_field(id, output).unwrap_or_default()
            }
        };
        let after = match op {
            BlockOp::Set { content, .. } => {
                // 按 part 改工具参数时也要过 JSON 校验（以前只有 `tool:<i>` 那条路查）：
                // 参数会原样发给上游，坏了下一次请求直接 400。
                if let BlockSelector::Part { id, output: false } = &block {
                    if let Some(Part::Tool(_)) = message.parts().iter().find(|part| part.id() == id)
                    {
                        let parsed = serde_json::from_str::<serde_json::Value>(content)
                            .ok()
                            .is_some_and(|value| value.is_object());
                        if !parsed {
                            return Err(EditError::MalformedToolArguments {
                                message: target.clone(),
                                part: id.clone(),
                            });
                        }
                    }
                }
                // 思考块：空串等于删掉块（与 0.14x 一致）。
                if block == BlockSelector::Thinking && content.trim().is_empty() {
                    None
                } else {
                    Some(content.clone())
                }
            }
            BlockOp::Delete { .. } => None,
        };
        if before == after.clone().unwrap_or_default() {
            plan.unchanged.push(block_label(block));
            continue;
        }
        // 只有正文落红：工具块有自己的卡，红蓝是"这条消息的正文被谁改过"。
        let red = block == BlockSelector::Output;
        plan.ops.push(PlannedOp {
            message: target,
            block: block.clone(),
            label: block_label(block),
            before_hash: digest(&before),
            after_hash: digest(after.as_deref().unwrap_or_default()),
            before,
            after,
            red,
        });
    }

    // 4. 删工具块 = 把这个 part 摘掉（同一块写两遍也只摘一次）。
    for op in &plan.ops {
        if op.after.is_some() {
            continue;
        }
        let Some(part) = part_of(&op.block, anchor_message) else {
            continue;
        };
        if !plan.remove_parts.contains(&part) {
            plan.remove_parts.push(part);
        }
    }

    // 5. 删除类先过覆盖率（D184 的 5）：被删块里的**硬事实**（路径 / 命令 / 标识符），
    //    必须在"这段单元剩下的文本"里还找得到。找不到就是删掉谁都拼不回来的东西——
    //    宁可让模型先把那句话写进正文，也别让它无声地删走一条路径。
    //
    //    判据用"出现次数"而不是"字符串替换后再查"：同一段文字可能在这一条消息里出现两次，
    //    替换一次就以为别处还有，那正好把该拦的放过。
    //
    //    **工具参数不查**：它是机器的输入（`{"path":"a"}`），自带的键名永远只出现在自己里面，
    //    照查的话每一对工具块都删不掉。参数的风险由"成对删"那条规则管，不留孤儿就够了。
    let deletes: Vec<&PlannedOp> = plan
        .ops
        .iter()
        .filter(|op| op.after.is_none() && !matches!(op.block, BlockSelector::ToolCall { .. }))
        .collect();
    if !deletes.is_empty() {
        let mut whole = String::new();
        for message in &unit.messages {
            whole.push_str(&message.content());
            whole.push('\n');
            if let Some(reasoning) = &message.reasoning() {
                whole.push_str(reasoning);
                whole.push('\n');
            }
            for call in &message.tool_calls() {
                whole.push_str(&call.arguments);
                whole.push('\n');
                whole.push_str(&call.output);
                whole.push('\n');
            }
        }
        for op in &deletes {
            for fact in crate::facts::extract_text(&op.before, true) {
                if fact.severity != crate::facts::Severity::Hard {
                    continue;
                }
                let everywhere = whole.matches(&fact.key).count();
                let in_block = op.before.matches(&fact.key).count();
                if everywhere <= in_block {
                    return Err(EditError::WouldLoseFact {
                        fact: fact.key,
                        block: op.label.clone(),
                    });
                }
            }
        }
    }

    Ok(plan)
}

/// 一条消息占用的 token：正文 + 思考 + 全部工具调用参数。
pub fn message_tokens(message: &Message) -> u32 {
    let mut total = estimate_tokens(&message.content());
    if let Some(reasoning) = &message.reasoning() {
        total = total.saturating_add(estimate_tokens(reasoning));
    }
    for call in &message.tool_calls() {
        total = total.saturating_add(estimate_tokens(&call.name));
        total = total.saturating_add(estimate_tokens(&call.arguments));
        total = total.saturating_add(estimate_tokens(&call.output));
    }
    total
}

pub fn digest(text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(text.as_bytes());
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::LogicalClock;
    use crate::ids::SessionId;
    use crate::message::{OutgoingToolCall, Role};
    use crate::source::SourceTag;

    fn turn() -> AtomicUnit {
        let session = SessionId::new();
        let id = MessageId::new(session, 1);
        let message = Message::text(
            id,
            Role::Assistant,
            SourceTag::History,
            "hello",
            1,
            0,
            LogicalClock::new(1),
        )
        .with_reasoning("先想想");
        AtomicUnit::turn(message).unwrap()
    }

    #[test]
    fn edits_output_and_bumps_revision() {
        let mut unit = turn();
        let request = EditRequest::new(unit.id.clone(), BlockSelector::Output, "world");
        let outcome = apply_edit(&mut unit, &request).unwrap();
        assert_eq!(unit.messages[0].content(), "world");
        assert_eq!(unit.messages[0].revision, 1);
        assert_eq!(outcome.revision, 1);
        assert_ne!(outcome.before_hash, outcome.after_hash);
    }

    #[test]
    fn edits_thinking_block() {
        let mut unit = turn();
        let request = EditRequest::new(unit.id.clone(), BlockSelector::Thinking, "换个思路");
        apply_edit(&mut unit, &request).unwrap();
        assert_eq!(unit.messages[0].reasoning().as_deref(), Some("换个思路"));
    }

    #[test]
    fn empty_thinking_removes_block() {
        let mut unit = turn();
        let request = EditRequest::new(unit.id.clone(), BlockSelector::Thinking, "   ");
        apply_edit(&mut unit, &request).unwrap();
        assert!(unit.messages[0].reasoning().is_none());
    }

    #[test]
    fn locked_message_rejects_edit() {
        let mut unit = turn();
        let id = unit.messages[0].id.clone();
        assert!(!set_locked(&mut unit, &id, true).unwrap());
        let request = EditRequest::new(unit.id.clone(), BlockSelector::Output, "x");
        let err = apply_edit(&mut unit, &request).unwrap_err();
        assert!(matches!(err, EditError::Locked(_)));

        // 解锁后可以编辑；锁定不需要"解锁权限"以外的条件。
        set_locked(&mut unit, &id, false).unwrap();
        apply_edit(&mut unit, &request).unwrap();
    }

    #[test]
    fn edits_tool_call_arguments() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}")],
            5,
            0,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output("c1", "内容", crate::message::ToolStatus::Ok)
            .unwrap();
        let request = EditRequest::new(
            unit.id.clone(),
            BlockSelector::ToolCall { index: 0 },
            "{\"path\":\"b\"}",
        );
        apply_edit(&mut unit, &request).unwrap();
        assert_eq!(
            unit.messages[0].tool_calls()[0].arguments,
            "{\"path\":\"b\"}"
        );

        let missing = EditRequest::new(unit.id.clone(), BlockSelector::ToolCall { index: 3 }, "x");
        assert!(matches!(
            apply_edit(&mut unit, &missing),
            Err(EditError::NoSuchToolCall { .. })
        ));
    }

    #[test]
    fn no_change_is_rejected() {
        let mut unit = turn();
        let request = EditRequest::new(unit.id.clone(), BlockSelector::Output, "hello");
        assert_eq!(apply_edit(&mut unit, &request), Err(EditError::NoChange));
    }

    /// `output` / `thinking` / `tool:<index>` 这一套词只有一处解析（手动编辑与模型改消息共用）。
    #[test]
    fn block_selector_parses_the_three_kinds_and_nothing_else() {
        assert_eq!(BlockSelector::parse("output"), Ok(BlockSelector::Output));
        assert_eq!(
            BlockSelector::parse("thinking"),
            Ok(BlockSelector::Thinking)
        );
        assert_eq!(
            BlockSelector::parse("tool:0"),
            Ok(BlockSelector::ToolCall { index: 0 })
        );
        assert_eq!(
            BlockSelector::parse("tool:63"),
            Ok(BlockSelector::ToolCall { index: 63 })
        );

        // 顺序反了、越界、负数、不带序号——一律点名，不猜。
        for bad in [
            "tool:64",
            "tool_result:64",
            "tool:",
            "tool:-1",
            "tool",
            "tool_result",
            "reasoning",
            "Output",
            "",
        ] {
            let error = BlockSelector::parse(bad).unwrap_err();
            assert!(
                error.contains("output") || error.contains("0–63"),
                "`{bad}` 的报错要指出合法值：{error}"
            );
        }
    }

    // ---- 0.15f / D188：一次调用改多块 ----

    /// 一条调用 + 它的结果（成对，已闭合）。
    fn pair_with_result() -> AtomicUnit {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}")],
            5,
            0,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output("c1", "内容 a", crate::message::ToolStatus::Ok)
            .unwrap();
        unit
    }

    #[test]
    fn plan_ops_maps_each_block_onto_the_message_that_holds_it() {
        let unit = pair_with_result();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[
                BlockOp::Set {
                    block: BlockSelector::ToolCall { index: 0 },
                    content: "{\"path\":\"b\"}".into(),
                },
                BlockOp::Set {
                    block: BlockSelector::ToolResult { index: 0 },
                    content: "新的结果".into(),
                },
            ],
        )
        .unwrap();

        assert_eq!(plan.ops.len(), 2);
        // 调用与结果在**同一块**上（D258）：认错了就会"改结果、参数变了"。
        assert_eq!(plan.ops[0].message, unit.messages[0].id);
        assert_eq!(plan.ops[1].message, unit.messages[0].id);
        assert_eq!(plan.ops[1].before, "内容 a");
        assert!(plan.ops.iter().all(|op| !op.red), "工具块就地改，不落红");
    }

    #[test]
    fn plan_ops_marks_output_rewrites_for_red() {
        let unit = turn();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Set {
                block: BlockSelector::Output,
                content: "world".into(),
            }],
        )
        .unwrap();

        assert_eq!(plan.ops.len(), 1);
        assert!(plan.ops[0].red, "正文改写要落红（原文留蓝）");
        assert_eq!(plan.ops[0].after.as_deref(), Some("world"));
        assert_ne!(plan.ops[0].before_hash, plan.ops[0].after_hash);
    }

    /// 工具块是一块（D258）：只点"删调用"也是把整块摘掉，不存在"留下孤儿结果"。
    #[test]
    fn deleting_one_side_removes_the_whole_tool_part() {
        let unit = pair_with_result();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Delete {
                block: BlockSelector::ToolCall { index: 0 },
            }],
        )
        .unwrap();
        assert_eq!(plan.remove_parts, vec!["p1".to_string()]);
        assert_eq!(plan.ops.len(), 1);
    }

    #[test]
    fn deleting_both_selectors_still_removes_the_tool_part_once() {
        let unit = pair_with_result();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[
                BlockOp::Delete {
                    block: BlockSelector::ToolCall { index: 0 },
                },
                BlockOp::Delete {
                    block: BlockSelector::ToolResult { index: 0 },
                },
            ],
        )
        .unwrap();

        assert!(plan.ops.iter().all(|op| op.after.is_none()));
        assert_eq!(plan.remove_parts, vec!["p1".to_string()], "同一块只摘一次");
    }

    /// 一条消息带两个调用时（D253 起同一轮的并行调用就是这样）：
    /// 删其中一个只摘那一块，另一个原样留着。
    #[test]
    fn deleting_one_call_out_of_a_batch_leaves_the_others_alone() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![
                OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}"),
                OutgoingToolCall::new("c2", "read_file", "{\"path\":\"b\"}"),
            ],
            8,
            0,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output("c1", "内容", crate::message::ToolStatus::Ok)
            .unwrap();
        unit.set_output("c2", "内容", crate::message::ToolStatus::Ok)
            .unwrap();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Delete {
                block: BlockSelector::ToolCall { index: 0 },
            }],
        )
        .unwrap();
        assert_eq!(plan.remove_parts.len(), 1);
        assert_eq!(plan.remove_parts[0], "p1");
    }

    /// 按 part id 改：删掉一个调用之后，另一个块的 id 不变，改的还是它（D257）。
    #[test]
    fn part_selector_survives_a_deleted_neighbour() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![
                OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}"),
                OutgoingToolCall::new("c2", "read_file", "{\"path\":\"b\"}"),
            ],
            8,
            0,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        for call in ["c1", "c2"] {
            unit.set_output(call, "内容", crate::message::ToolStatus::Ok)
                .unwrap();
        }
        let second = unit.messages[0].tool_calls()[1].part.clone();

        // 把第一个调用连同它的结果摘掉（模拟"删了一块"），第二个的 id 不变。
        let mut edited = unit.clone();
        edited.messages[0].set_tool_calls(vec![OutgoingToolCall::new(
            "c2",
            "read_file",
            "{\"path\":\"b\"}",
        )]);
        assert_eq!(
            edited.messages[0].tool_calls()[0].part,
            second,
            "留下的那一块 id 不该变"
        );

        let selector = BlockSelector::parse(&format!("part:{second}")).unwrap();
        assert_eq!(
            selector,
            BlockSelector::Part {
                id: second.clone(),
                output: false
            }
        );
        let request = EditRequest::new(
            edited.id.clone(),
            selector,
            String::from("{\"path\":\"c\"}"),
        );
        let outcome = apply_edit(&mut edited, &request).unwrap();
        assert_eq!(outcome.block, format!("part:{second}"));
        assert_eq!(
            edited.messages[0].tool_calls()[0].arguments,
            "{\"path\":\"c\"}"
        );
    }

    /// 找不到的 part id 要报出来，不能悄悄改到别的块上。
    #[test]
    fn part_selector_refuses_an_unknown_id() {
        let mut unit = pair_with_result();
        let request = EditRequest::new(
            unit.id.clone(),
            BlockSelector::Part {
                id: "p99".to_string(),
                output: false,
            },
            String::from("x"),
        );
        let error = apply_edit(&mut unit, &request).unwrap_err();
        assert!(matches!(error, EditError::NoSuchPart { .. }), "{error}");
        assert_eq!(
            unit.messages[0].tool_calls()[0].arguments,
            "{\"path\":\"a\"}"
        );
    }

    #[test]
    fn plan_ops_refuses_duplicate_blocks_before_writing_anything() {
        let unit = turn();
        let anchor = unit.messages[0].id.clone();
        let error = plan_ops(
            &unit,
            &anchor,
            &[
                BlockOp::Set {
                    block: BlockSelector::Output,
                    content: "a".into(),
                },
                BlockOp::Set {
                    block: BlockSelector::Output,
                    content: "b".into(),
                },
            ],
        )
        .unwrap_err();
        assert!(matches!(error, EditError::Duplicate(_)), "{error}");
    }

    #[test]
    fn plan_ops_reports_unchanged_blocks_instead_of_silently_skipping() {
        let unit = turn();
        let anchor = unit.messages[0].id.clone();
        let plan = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Set {
                block: BlockSelector::Output,
                content: "hello".into(),
            }],
        )
        .unwrap();

        assert!(plan.ops.is_empty(), "一样的正文不该写");
        assert_eq!(plan.unchanged, vec!["正文".to_string()], "但要说出来");
    }

    #[test]
    fn plan_ops_refuses_an_open_unit() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new("c1", "read_file", "{}")],
            1,
            0,
            LogicalClock::new(1),
        );
        let unit = AtomicUnit::tool_pair(head).unwrap();
        let anchor = unit.messages[0].id.clone();
        let error = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Set {
                block: BlockSelector::ToolCall { index: 0 },
                content: "{\"x\":1}".into(),
            }],
        )
        .unwrap_err();
        assert!(matches!(error, EditError::UnitOpen(_)), "{error}");
    }

    #[test]
    fn plan_ops_refuses_to_delete_output() {
        let unit = turn();
        let anchor = unit.messages[0].id.clone();
        let error = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Delete {
                block: BlockSelector::Output,
            }],
        )
        .unwrap_err();
        assert!(matches!(error, EditError::CannotDeleteOutput), "{error}");
    }

    /// 删掉唯一一份硬事实（这里是一条路径）要被拦住（D184 第 5 条）。
    #[test]
    fn delete_is_blocked_when_the_block_is_the_only_place_with_that_fact() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}")],
            5,
            0,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output(
            "c1",
            "读到 crates/core/src/runtime.rs 第 12 行",
            crate::message::ToolStatus::Ok,
        )
        .unwrap();

        let anchor = unit.messages[0].id.clone();
        let error = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Delete {
                block: BlockSelector::ToolResult { index: 0 },
            }],
        )
        .unwrap_err();
        assert!(
            matches!(error, EditError::WouldLoseFact { .. }),
            "删掉唯一一份路径要拦住：{error}"
        );
        assert!(error.to_string().contains("runtime.rs"), "{error}");
    }

    /// 同一个事实在别处还有，就不该拦——否则"删掉一条重复的结果"会被误伤。
    #[test]
    fn delete_is_allowed_when_the_fact_survives_elsewhere() {
        let session = SessionId::new();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}")],
            5,
            0,
            LogicalClock::new(1),
        )
        .with_reasoning("要看的是 crates/core/src/runtime.rs");
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output(
            "c1",
            "读到 crates/core/src/runtime.rs 第 12 行",
            crate::message::ToolStatus::Ok,
        )
        .unwrap();

        let anchor = unit.messages[0].id.clone();
        // 删的是思考块：同一个路径在工具结果里还留着，所以不该拦。
        let plan = plan_ops(
            &unit,
            &anchor,
            &[BlockOp::Delete {
                block: BlockSelector::Thinking,
            }],
        )
        .unwrap();
        assert_eq!(plan.ops.len(), 1);
    }

    #[test]
    fn tool_result_selector_is_parsed_and_never_confused_with_a_call() {
        assert_eq!(
            BlockSelector::parse("tool_result:0"),
            Ok(BlockSelector::ToolResult { index: 0 })
        );
        assert_eq!(
            BlockSelector::parse("tool:0"),
            Ok(BlockSelector::ToolCall { index: 0 })
        );
        assert_eq!(BlockSelector::ToolResult { index: 3 }.tool_index(), Some(3));
        assert_eq!(BlockSelector::Output.tool_index(), None);
    }

    // -----------------------------------------------------------------------
    // 2026-11-26：编辑要能横跨这一轮里的几条消息
    // -----------------------------------------------------------------------

    /// 造一轮：一条用户消息 + 工具那条 + 正文那条。
    fn round_with_tools() -> Vec<Message> {
        let session = SessionId::new();
        let user = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "跑一下",
            1,
            0,
            LogicalClock::new(1),
        );
        let mut call = Message::tool_call_message(
            MessageId::new(session, 2),
            vec![OutgoingToolCall::new("call_a", "System-Shell", "{}")],
            4,
            0,
            LogicalClock::new(2),
        );
        call.set_tool_output("call_a", "done", crate::message::ToolStatus::Ok);
        call.set_reasoning(Some("先跑一下".to_string()));
        let text = Message::text(
            MessageId::new(session, 3),
            Role::Assistant,
            SourceTag::History,
            "跑完了",
            2,
            0,
            LogicalClock::new(3),
        );
        vec![user, call, text]
    }

    /// 带 `round` 的那一项落在这一轮的另一条消息上——这是"编辑整条消息"的核心。
    ///
    /// 判据：`round=1` 的正文改到第 3 条（seq 3），锚点那条（seq 2）一个字不动。
    #[test]
    fn an_op_with_round_lands_on_another_message_of_the_same_round() {
        let history = round_with_tools();
        let anchor = history[1].id.clone();
        let op = TurnOp::at(
            1,
            BlockOp::Set {
                block: BlockSelector::Output,
                content: "改过的正文".into(),
            },
        );
        let target = resolve_op_round(&history, &anchor, &op).unwrap();
        assert_eq!(
            target, history[2].id,
            "round=1 是这一轮的第二条（正文那条）"
        );
        assert_ne!(target, anchor, "锚点那条不该被改");
    }

    /// 不带 `round` 的老形状：正文仍然落在锚点那条上（0.15f 的行为一字不差）。
    #[test]
    fn an_op_without_round_keeps_the_old_target() {
        let history = round_with_tools();
        let anchor = history[1].id.clone();
        let op = TurnOp::on(BlockOp::Set {
            block: BlockSelector::Output,
            content: "x".into(),
        });
        assert_eq!(resolve_op_round(&history, &anchor, &op).unwrap(), anchor);
    }

    /// 不带 `round` 的工具块：落到**带调用的那一条**，而不是锚点。
    ///
    /// 为什么必须这样：用户点正文那条进编辑器时，工具卡不在那条上；
    /// 按锚点找就会报"这条消息没有第 0 个工具调用"，而屏幕上明明看得见那张卡。
    #[test]
    fn a_tool_op_without_round_finds_the_message_that_has_the_calls() {
        let history = round_with_tools();
        let anchor = history[2].id.clone();
        let op = TurnOp::on(BlockOp::Set {
            block: BlockSelector::ToolCall { index: 0 },
            content: r#"{"command":"ls"}"#.into(),
        });
        assert_eq!(
            resolve_op_round(&history, &anchor, &op).unwrap(),
            history[1].id
        );
    }

    /// `round` 越界要报出来，不能静默落空。
    #[test]
    fn a_round_beyond_the_turn_is_refused() {
        let history = round_with_tools();
        let anchor = history[1].id.clone();
        let op = TurnOp::at(
            9,
            BlockOp::Set {
                block: BlockSelector::Output,
                content: "x".into(),
            },
        );
        let error = resolve_op_round(&history, &anchor, &op).unwrap_err();
        assert!(error.contains("只有 2 条消息"), "{error}");
    }

    /// 这一轮的边界是**最后一条用户消息**：它之后的都算这一轮，之前的都不算。
    #[test]
    fn the_round_stops_at_the_previous_user_message() {
        let mut history = round_with_tools();
        // 再加一条用户消息 + 一条回答：锚点落在最后那一轮里，不该看到前面那三条。
        let session = history[0].id.session();
        history.push(Message::text(
            MessageId::new(session, 4),
            Role::User,
            SourceTag::History,
            "再说一句",
            1,
            0,
            LogicalClock::new(4),
        ));
        history.push(Message::text(
            MessageId::new(session, 5),
            Role::Assistant,
            SourceTag::History,
            "回一句",
            1,
            0,
            LogicalClock::new(5),
        ));
        let anchor = history[4].id.clone();
        let op = TurnOp::at(
            0,
            BlockOp::Set {
                block: BlockSelector::Output,
                content: "x".into(),
            },
        );
        assert_eq!(
            resolve_op_round(&history, &anchor, &op).unwrap(),
            history[4].id,
            "round=0 是这一轮的第一条（就是它自己），不是整条会话的第一条"
        );
        let beyond = TurnOp::at(
            2,
            BlockOp::Set {
                block: BlockSelector::Output,
                content: "x".into(),
            },
        );
        assert!(
            resolve_op_round(&history, &anchor, &beyond).is_err(),
            "这一轮只有一条，round=2 必须报错"
        );
    }
}
