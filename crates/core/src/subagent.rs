//! 子 AGENT 工具（D645）：模型通过**工具调用**派一个子会话，不是界面上的表单。
//!
//! 三个工具：
//!
//! - `sub_agent`：派遣（`blocking` / `background`），可带 `injections`；
//! - `sub_agent_list`：列子会话里的消息状态（id / 角色 / 字数 / 首尾预览）；
//! - `sub_agent_read`：按消息 id 读正文。
//!
//! 这一层只做**形状与校验**：真正跑一轮、读写库、起线程都是 [`SubAgentHost`] 的事
//! （实现在 FFI 那一层，因为只有它拿得到存储、模型配置与传输层）。
//! 这样 core 不碰存储，三条工具的逻辑能在内存里单测。

use serde_json::{json, Value};

use crate::lorebook::{InjectionRole, LorebookData, LorebookEntry, Position};
use crate::policy::Capability;
use crate::tools::{required_str, Lane, Tool, ToolContext, ToolOutcome};

pub const TOOL_DISPATCH: &str = "sub_agent";
pub const TOOL_LIST: &str = "sub_agent_list";
pub const TOOL_READ: &str = "sub_agent_read";
pub const TOOL_STATUS: &str = "sub_agent_status";
pub const TOOL_MEDIA: &str = "sub_agent_media";

/// 这几个工具的名字（`agent` 按名单过滤声明表时用）。
pub fn is_subagent_tool(name: &str) -> bool {
    matches!(
        name,
        TOOL_DISPATCH | TOOL_LIST | TOOL_READ | TOOL_STATUS | TOOL_MEDIA
    )
}

/// 一次派遣里注入的一条（D645）。
///
/// 位置复用世界书的 [`Position`]：`after_system`（系统提示词后）/ `before_chat`（对话顶部）/
/// `depth`（从末尾数第 N 条前）/ `before_end`（对话底部）。
/// **只作用于这一次派遣**，不进子会话的库——落进去的话，下一次 reuse 还会再看到它。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Injection {
    pub position: Position,
    pub role: InjectionRole,
    pub depth: usize,
    pub content: String,
}

impl Injection {
    /// `position` 的四个词 → [`Position`]；别的词一律不认（`None`）。
    pub fn parse_position(text: &str) -> Option<Position> {
        match text.trim().to_ascii_lowercase().as_str() {
            "after_system" => Some(Position::AfterSystemPrompt),
            "before_chat" => Some(Position::TopOfChat),
            "depth" => Some(Position::AtDepth),
            "before_end" => Some(Position::BottomOfChat),
            _ => None,
        }
    }

    /// 拼成一次派遣用的世界书（只含这几条常驻条目）。
    ///
    /// 为什么不另开一条注入通道：世界书那套已经处理好了位置、角色、`AtDepth` 深度，
    /// 而且它**天生不落库**（只是这一轮的配置）。再写一套等于把同一件事写两遍。
    pub fn book(injections: &[Injection]) -> LorebookData {
        let mut book = LorebookData::blank();
        book.enabled = true;
        book.entries = injections
            .iter()
            .enumerate()
            .map(|(index, injection)| LorebookEntry {
                id: format!("sub-agent-{index}"),
                name: String::new(),
                enabled: true,
                priority: index as i32,
                position: injection.position,
                content: injection.content.clone(),
                inject_depth: injection.depth,
                role: injection.role,
                constant_active: true,
                ..LorebookEntry::blank()
            })
            .collect();
        book
    }
}

/// 派遣请求（工具参数解析完的形状）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DispatchRequest {
    pub assistant_id: String,
    pub instruction: String,
    /// `true` = 后台：立刻回执，跑完往父会话写一条可见 notice。
    pub background: bool,
    /// 空 = 按助手配置；`new` / `reuse` / `conversation:<id>`。
    pub session: String,
    pub injections: Vec<Injection>,
    /// 父会话 id（后台任务完成时往它写 notice、并发上限按它算）。
    pub parent_session: String,
}

/// 阻塞派遣的回执（D373 契约：全文留在子会话，主上下文只多一段摘要 + 变更清单）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BlockingReply {
    pub conversation_id: String,
    pub rounds: u32,
    pub tokens: u64,
    pub truncated: bool,
    /// 这一轮是被停掉的（用户对子会话按了停止，D646）。
    pub cancelled: bool,
    pub reply: String,
    pub changes: Vec<String>,
}

/// 后台派遣的回执：立刻返回。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackgroundReply {
    pub job_id: String,
    pub conversation_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DispatchOutcome {
    Blocking(BlockingReply),
    Background(BackgroundReply),
}

/// `sub_agent_list` 的一行：消息状态 + 首尾预览（不读全文）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageRow {
    pub id: String,
    pub role: String,
    pub status: String,
    pub chars: usize,
    pub head: String,
    pub tail: String,
}

/// `sub_agent_read` 的一条正文。太长会截断并标明（[`MessageBody::truncated`]）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageBody {
    pub id: String,
    pub role: String,
    pub text: String,
    pub truncated: bool,
}

/// 宿主：真正干活的那一头（FFI 实现）。
///
/// `Send + Sync`：工具在工具循环的线程池里被调用（`run_turn` 按车道并行）。
pub trait SubAgentHost: Send + Sync {
    /// 这一轮可调用的子助手 id（报错时列出来）。
    fn ids(&self) -> Vec<String>;

    fn dispatch(&self, request: &DispatchRequest) -> Result<DispatchOutcome, String>;

    fn list(
        &self,
        assistant_id: &str,
        conversation_id: &str,
        before: Option<u64>,
        limit: usize,
    ) -> Result<Vec<MessageRow>, String>;

    fn read(
        &self,
        assistant_id: &str,
        conversation_id: &str,
        ids: &[String],
    ) -> Result<Vec<MessageBody>, String>;

    /// 一个后台任务现在什么样（D648）：`running` / `done` / `failed` / `cancelled`。
    fn status(&self, job_id: &str) -> Result<JobStatus, String>;

    /// 这个子会话的图片目录（`sessions/<id>/images`，D652）：主会话把媒体复制进去用。
    fn media_dir(&self, conversation_id: &str) -> Result<std::path::PathBuf, String>;
}

/// 后台任务的状态回执（D648）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct JobStatus {
    pub state: String,
    /// 失败 / 被停时的原因；成功时是空串。
    pub reason: String,
}

/// 解析 `injections` 参数。每一条都要能点名——写错位置不该静默丢掉。
pub fn parse_injections(value: Option<&Value>) -> Result<Vec<Injection>, String> {
    let Some(value) = value else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let rows = value
        .as_array()
        .ok_or_else(|| "injections 必须是数组".to_string())?;
    let mut out = Vec::with_capacity(rows.len());
    for (index, row) in rows.iter().enumerate() {
        let which = index + 1;
        let object = row
            .as_object()
            .ok_or_else(|| format!("injections 第 {which} 条必须是对象"))?;
        let position_text = object
            .get("position")
            .and_then(Value::as_str)
            .unwrap_or("after_system");
        let position = Injection::parse_position(position_text).ok_or_else(|| {
            format!(
                "injections 第 {which} 条的 position「{position_text}」不认：只能是 after_system / before_chat / depth / before_end"
            )
        })?;
        let role_text = object
            .get("role")
            .and_then(Value::as_str)
            .unwrap_or("system")
            .trim()
            .to_ascii_lowercase();
        let role = match role_text.as_str() {
            "system" => InjectionRole::System,
            "user" => InjectionRole::User,
            "assistant" => InjectionRole::Assistant,
            other => {
                return Err(format!(
                "injections 第 {which} 条的 role「{other}」不认：只能是 system / user / assistant"
            ))
            }
        };
        let depth = object.get("depth").and_then(Value::as_u64).unwrap_or(0) as usize;
        if position == Position::AtDepth && depth == 0 {
            return Err(format!(
                "injections 第 {which} 条 position=depth 时 depth 要从 1 起（从末尾往前数第几条）"
            ));
        }
        let content = object
            .get("content")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if content.is_empty() {
            return Err(format!("injections 第 {which} 条的 content 不能是空的"));
        }
        out.push(Injection {
            position,
            role,
            depth,
            content: content.to_string(),
        });
    }
    Ok(out)
}

fn host_of<'a>(ctx: &'a ToolContext<'_>) -> Result<&'a dyn SubAgentHost, ToolOutcome> {
    ctx.sub_agent.ok_or_else(|| {
        ToolOutcome::failed(
            "这一轮没有可调用的子助手（助手编辑页里「子 AGENT」没启用，或者这个入口没有宿主）",
        )
    })
}

/// 派遣一个子助手。
pub struct SubAgentTool;

impl Tool for SubAgentTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        TOOL_DISPATCH
    }

    fn description(&self) -> &str {
        concat!(
            "派一个子助手去做一件事（它有自己的会话与上下文，你看不到它的中间过程）。\n",
            "assistant_id 是子助手的调用 ID（见系统提示词里的名单）。\n",
            "mode=blocking（默认）等它跑完，回执里有会话 id、轮数、token、是否截断、回复摘要与变更清单；\n",
            "mode=background 立刻返回 job_id，跑完会往这条会话写一条 notice。\n",
            "session 可选：new（默认）/ reuse（复用这个子助手最近一条会话）/ conversation:<id>。\n",
            "injections 可选：这一次派遣临时加进去的几条（position: after_system / before_chat / depth / before_end），\n",
            "只作用于这一次，不进子会话的库。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "assistant_id": {
                    "type": "string",
                    "description": "子助手的调用 ID（系统提示词名单里的 id:xxx）"
                },
                "instruction": {
                    "type": "string",
                    "description": "要它做的事（它看不到你这边聊了什么，写清楚）"
                },
                "mode": {
                    "type": "string",
                    "enum": ["blocking", "background"],
                    "description": "blocking（默认）等它跑完；background 立刻返回"
                },
                "session": {
                    "type": "string",
                    "description": "new（默认）/ reuse / conversation:<会话 id>"
                },
                "injections": {
                    "type": "array",
                    "description": "这一次临时注入的几条（不落子会话的库）",
                    "items": {
                        "type": "object",
                        "properties": {
                            "position": {
                                "type": "string",
                                "enum": ["after_system", "before_chat", "depth", "before_end"]
                            },
                            "role": {
                                "type": "string",
                                "enum": ["system", "user", "assistant"]
                            },
                            "depth": { "type": "integer" },
                            "content": { "type": "string" }
                        },
                        "required": ["position", "content"],
                        "additionalProperties": false
                    }
                }
            },
            "required": ["assistant_id", "instruction"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::SubAgent
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let host = match host_of(ctx) {
            Ok(host) => host,
            Err(outcome) => return outcome,
        };
        let assistant_id = match required_str(args, "assistant_id") {
            Ok(value) if !value.trim().is_empty() => value.trim().to_string(),
            Ok(_) => return ToolOutcome::failed("assistant_id 不能是空的"),
            Err(outcome) => return outcome,
        };
        let instruction = match required_str(args, "instruction") {
            Ok(value) if !value.trim().is_empty() => value.trim().to_string(),
            Ok(_) => return ToolOutcome::failed("instruction 不能是空的"),
            Err(outcome) => return outcome,
        };
        let known = host.ids();
        if !known.iter().any(|id| id == &assistant_id) {
            let list = if known.is_empty() {
                "（这一轮一个子助手都没有）".to_string()
            } else {
                known.join(" / ")
            };
            return ToolOutcome::failed(format!(
                "没有这个子助手「{assistant_id}」：可用的 id 是 {list}"
            ));
        }
        let mode = args
            .get("mode")
            .and_then(Value::as_str)
            .unwrap_or("blocking")
            .trim()
            .to_ascii_lowercase();
        let background = match mode.as_str() {
            "" | "blocking" => false,
            "background" => true,
            other => {
                return ToolOutcome::failed(format!(
                    "mode「{other}」不认：只能是 blocking 或 background"
                ))
            }
        };
        let session = args
            .get("session")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("")
            .to_string();
        if !session.is_empty()
            && session != "new"
            && session != "reuse"
            && !session.starts_with("conversation:")
        {
            return ToolOutcome::failed(format!(
                "session「{session}」不认：只能是 new / reuse / conversation:<会话 id>"
            ));
        }
        let injections = match parse_injections(args.get("injections")) {
            Ok(list) => list,
            Err(message) => return ToolOutcome::failed(message),
        };
        let request = DispatchRequest {
            assistant_id,
            instruction,
            background,
            session,
            injections,
            parent_session: ctx.call_session.unwrap_or("").to_string(),
        };
        match host.dispatch(&request) {
            Err(message) => ToolOutcome::failed(message),
            Ok(DispatchOutcome::Blocking(reply)) => ToolOutcome::ok(
                json!({
                    "status": if reply.cancelled { "cancelled" } else { "done" },
                    "conversation_id": reply.conversation_id,
                    "rounds": reply.rounds,
                    "tokens": reply.tokens,
                    "truncated": reply.truncated,
                    "cancelled": reply.cancelled,
                    "reply": reply.reply,
                    "changes": reply.changes,
                })
                .to_string(),
            ),
            Ok(DispatchOutcome::Background(reply)) => ToolOutcome::ok(
                json!({
                    "status": "running",
                    "job_id": reply.job_id,
                    "conversation_id": reply.conversation_id,
                })
                .to_string(),
            ),
        }
    }
}

/// 查一个后台子助手的生成状态（D648）：`running` / `done` / `failed` / `cancelled`。
pub struct SubAgentStatusTool;

impl Tool for SubAgentStatusTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        TOOL_STATUS
    }

    fn description(&self) -> &str {
        concat!(
            "查一个后台子助手跑到哪了：回 running / done / failed / cancelled。\n",
            "失败或被停时带原因（reason）。job_id 是 sub_agent 后台派遣回执里给的那个。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "job_id": { "type": "string", "description": "后台派遣回执里的 job_id" }
            },
            "required": ["job_id"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::SubAgent
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let host = match host_of(ctx) {
            Ok(host) => host,
            Err(outcome) => return outcome,
        };
        let job_id = match required_str(args, "job_id") {
            Ok(value) => value.trim().to_string(),
            Err(outcome) => return outcome,
        };
        if job_id.is_empty() {
            return ToolOutcome::failed("job_id 不能是空的");
        }
        match host.status(&job_id) {
            Err(message) => ToolOutcome::failed(message),
            Ok(row) => ToolOutcome::ok(
                json!({
                    "job_id": job_id,
                    "status": row.state,
                    "reason": row.reason,
                })
                .to_string(),
            ),
        }
    }
}

/// 列一个子会话里的消息状态（ID、角色、字数、首尾预览）。
pub struct SubAgentListTool;

impl Tool for SubAgentListTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        TOOL_LIST
    }

    fn description(&self) -> &str {
        concat!(
            "列一个子会话里的消息（每条给 id、角色、状态、字数、开头与结尾预览）。\n",
            "要读正文再用 sub_agent_read 传消息 id 列表。\n",
            "before 是「比这个序号更早」，limit 默认 20。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "assistant_id": { "type": "string", "description": "子助手的调用 ID" },
                "conversation_id": { "type": "string", "description": "子会话 id" },
                "before": { "type": "integer", "description": "比这个序号更早（可选）" },
                "limit": { "type": "integer", "description": "最多几条，默认 20" }
            },
            "required": ["assistant_id", "conversation_id"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::SubAgent
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let host = match host_of(ctx) {
            Ok(host) => host,
            Err(outcome) => return outcome,
        };
        let assistant_id = match required_str(args, "assistant_id") {
            Ok(value) => value.trim().to_string(),
            Err(outcome) => return outcome,
        };
        let conversation_id = match required_str(args, "conversation_id") {
            Ok(value) => value.trim().to_string(),
            Err(outcome) => return outcome,
        };
        if assistant_id.is_empty() || conversation_id.is_empty() {
            return ToolOutcome::failed("assistant_id 与 conversation_id 都不能是空的");
        }
        let before = args.get("before").and_then(Value::as_u64);
        let limit = args
            .get("limit")
            .and_then(Value::as_u64)
            .map(|value| value.clamp(1, 100) as usize)
            .unwrap_or(20);
        match host.list(&assistant_id, &conversation_id, before, limit) {
            Err(message) => ToolOutcome::failed(message),
            Ok(rows) => ToolOutcome::ok(
                json!({
                    "messages": rows
                        .iter()
                        .map(|row| json!({
                            "id": row.id,
                            "role": row.role,
                            "status": row.status,
                            "chars": row.chars,
                            "head": row.head,
                            "tail": row.tail,
                        }))
                        .collect::<Vec<_>>(),
                })
                .to_string(),
            ),
        }
    }
}

/// 按消息 id 读子会话的正文。
pub struct SubAgentReadTool;

impl Tool for SubAgentReadTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        TOOL_READ
    }

    fn description(&self) -> &str {
        concat!(
            "按消息 id 读子会话里的正文（先用 sub_agent_list 拿到 id）。\n",
            "单条太长会截断并标明 truncated。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "assistant_id": { "type": "string", "description": "子助手的调用 ID" },
                "conversation_id": { "type": "string", "description": "子会话 id" },
                "message_ids": {
                    "type": "array",
                    "items": { "type": "string" },
                    "description": "要读的消息 id（sub_agent_list 给的那一列）"
                }
            },
            "required": ["assistant_id", "conversation_id", "message_ids"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::SubAgent
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let host = match host_of(ctx) {
            Ok(host) => host,
            Err(outcome) => return outcome,
        };
        let assistant_id = match required_str(args, "assistant_id") {
            Ok(value) => value.trim().to_string(),
            Err(outcome) => return outcome,
        };
        let conversation_id = match required_str(args, "conversation_id") {
            Ok(value) => value.trim().to_string(),
            Err(outcome) => return outcome,
        };
        let ids: Vec<String> = args
            .get("message_ids")
            .and_then(Value::as_array)
            .map(|rows| {
                rows.iter()
                    .filter_map(Value::as_str)
                    .map(|text| text.trim().to_string())
                    .filter(|text| !text.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        if ids.is_empty() {
            return ToolOutcome::failed("message_ids 至少要给一个（先用 sub_agent_list 拿）");
        }
        match host.read(&assistant_id, &conversation_id, &ids) {
            Err(message) => ToolOutcome::failed(message),
            Ok(rows) => ToolOutcome::ok(
                json!({
                    "messages": rows
                        .iter()
                        .map(|row| json!({
                            "id": row.id,
                            "role": row.role,
                            "text": row.text,
                            "truncated": row.truncated,
                        }))
                        .collect::<Vec<_>>(),
                })
                .to_string(),
            ),
        }
    }
}

/// 管理一个子会话的多媒体上下文（D652）。
///
/// 主会话可以从**自己当前的多媒体上下文**里挑几份复制进子会话（`action=add`），
/// 也可以列 / 移出 / 清空子会话的清单。文件复制到子会话的 `images/` 目录，
/// 清单登记在 core 的进程级表里（按子会话 id 分桶）——子会话下一轮就会带上它们。
pub struct SubAgentMediaTool;

impl Tool for SubAgentMediaTool {
    fn lane(&self) -> Lane {
        Lane::Workspace
    }

    fn name(&self) -> &str {
        TOOL_MEDIA
    }

    fn description(&self) -> &str {
        concat!(
            "管理一个子会话的**多媒体上下文**（那一轮要带给子会话模型的图 / 音频 / 视频 / 文档）。\n",
            "action：list（默认，列子会话当前的多媒体上下文）/ add（从**当前会话的多媒体上下文**里\n",
            "挑几份复制进子会话）/ remove（移出）/ clear（清空）。\n",
            "add 与 remove 要带 ids：add 的 ids 是当前会话多媒体上下文里的 id，remove 的 ids 是子会话里的 id。\n",
            "复制过去之后子会话下一轮请求就会带上它们；移出只是不进上下文，文件还在。\n",
            "conversation_id 是子会话 id（派遣回执里的 conversation_id）。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "conversation_id": { "type": "string", "description": "子会话 id" },
                "action": {
                    "type": "string",
                    "description": "list（默认）/ add / remove / clear"
                },
                "ids": {
                    "type": "array",
                    "items": { "type": "string" },
                    "description": "add / remove 要处理的媒体 id 列表"
                }
            },
            "required": ["conversation_id"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::SubAgent
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let host = match host_of(ctx) {
            Ok(host) => host,
            Err(outcome) => return outcome,
        };
        let conversation_id = match required_str(args, "conversation_id") {
            Ok(value) if !value.trim().is_empty() => value.trim().to_string(),
            Ok(_) => return ToolOutcome::failed("conversation_id 不能是空的"),
            Err(outcome) => return outcome,
        };
        let action = args
            .get("action")
            .and_then(Value::as_str)
            .unwrap_or("list")
            .trim()
            .to_ascii_lowercase();
        let ids: Vec<String> = args
            .get("ids")
            .and_then(Value::as_array)
            .map(|rows| {
                rows.iter()
                    .filter_map(Value::as_str)
                    .map(|text| text.trim().to_string())
                    .filter(|text| !text.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        match action.as_str() {
            "" | "list" => {
                let listed = crate::images::list(&conversation_id);
                ToolOutcome::ok(
                    json!({
                        "conversation_id": conversation_id,
                        "media": listed
                            .iter()
                            .enumerate()
                            .map(|(index, image)| json!({
                                "order": index + 1,
                                "id": image.id,
                                "kind": crate::media_wire::kind_label(image.kind),
                                "file": image.file,
                                "mime": image.mime,
                                "bytes": image.bytes,
                            }))
                            .collect::<Vec<_>>(),
                    })
                    .to_string(),
                )
            }
            "add" => {
                if ids.is_empty() {
                    return ToolOutcome::failed(
                        "add 要给 ids：先用 list 看当前会话的多媒体上下文，挑出要复制进子会话的那几份。",
                    );
                }
                let Some(main_session) = ctx.call_session else {
                    return ToolOutcome::failed(
                        "没有当前会话上下文：没法从当前会话的多媒体上下文里取。",
                    );
                };
                let main_list = crate::images::list(main_session);
                let dir = match host.media_dir(&conversation_id) {
                    Ok(dir) => dir,
                    Err(message) => return ToolOutcome::failed(message),
                };
                let Some(main_dir) = ctx.chat_images else {
                    return ToolOutcome::failed("当前会话没有图片目录：没法复制文件。");
                };
                let room = crate::images::room_of(ctx.image_temp_limit);
                let mut added: Vec<String> = Vec::new();
                let mut missing: Vec<String> = Vec::new();
                let mut dropped: Vec<String> = Vec::new();
                for id in &ids {
                    let Some(image) = main_list.iter().find(|item| &item.id == id) else {
                        missing.push(id.clone());
                        continue;
                    };
                    if image.url.is_some() {
                        missing.push(format!("{id}（链接形态，没有本地文件可复制）"));
                        continue;
                    }
                    if let Err(error) =
                        std::fs::copy(main_dir.join(&image.file), dir.join(&image.file))
                    {
                        missing.push(format!("{id}（复制失败：{error}）"));
                        continue;
                    }
                    let (_, gone) =
                        crate::images::add(&conversation_id, image.clone(), ctx.media_limits, room);
                    added.push(id.clone());
                    for item in gone {
                        dropped.push(item.id);
                    }
                }
                ToolOutcome::ok(
                    json!({
                        "conversation_id": conversation_id,
                        "added": added,
                        "missing": missing,
                        "dropped": dropped,
                        "count": crate::images::list(&conversation_id).len(),
                    })
                    .to_string(),
                )
            }
            "remove" => {
                if ids.is_empty() {
                    return ToolOutcome::failed("remove 要给 ids（子会话清单里的 id）。");
                }
                let mut removed = Vec::new();
                for id in &ids {
                    if crate::images::remove(&conversation_id, id) {
                        removed.push(id.clone());
                    }
                }
                ToolOutcome::ok(
                    json!({
                        "conversation_id": conversation_id,
                        "removed": removed,
                        "count": crate::images::list(&conversation_id).len(),
                    })
                    .to_string(),
                )
            }
            "clear" => {
                let count = crate::images::clear(&conversation_id);
                ToolOutcome::ok(
                    json!({ "conversation_id": conversation_id, "cleared": count }).to_string(),
                )
            }
            other => ToolOutcome::failed(format!(
                "`action` 只认 `list` / `add` / `remove` / `clear`，收到的是 `{other}`。"
            )),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::policy::AssistantPolicy;
    use std::sync::Mutex;

    /// `sub_agent_list` 收到的那一次调用：`(assistant_id, conversation_id, before, limit)`。
    type ListCall = (String, String, Option<u64>, usize);

    #[derive(Default)]
    struct FakeHost {
        dispatched: Mutex<Vec<DispatchRequest>>,
        lists: Mutex<Vec<ListCall>>,
    }

    impl SubAgentHost for FakeHost {
        fn ids(&self) -> Vec<String> {
            vec!["coder".to_string()]
        }

        fn dispatch(&self, request: &DispatchRequest) -> Result<DispatchOutcome, String> {
            self.dispatched.lock().unwrap().push(request.clone());
            if request.background {
                Ok(DispatchOutcome::Background(BackgroundReply {
                    job_id: "job-1".into(),
                    conversation_id: "conv-1".into(),
                }))
            } else {
                Ok(DispatchOutcome::Blocking(BlockingReply {
                    conversation_id: "conv-1".into(),
                    rounds: 3,
                    tokens: 1200,
                    truncated: false,
                    cancelled: false,
                    reply: "做完了".into(),
                    changes: vec!["src/a.rs".into()],
                }))
            }
        }

        fn status(&self, job_id: &str) -> Result<JobStatus, String> {
            if job_id == "job-1" {
                Ok(JobStatus {
                    state: "done".into(),
                    reason: String::new(),
                })
            } else {
                Err(format!("没有这个后台任务：{job_id}"))
            }
        }

        fn list(
            &self,
            assistant_id: &str,
            conversation_id: &str,
            before: Option<u64>,
            limit: usize,
        ) -> Result<Vec<MessageRow>, String> {
            self.lists.lock().unwrap().push((
                assistant_id.to_string(),
                conversation_id.to_string(),
                before,
                limit,
            ));
            Ok(vec![MessageRow {
                id: "m1".into(),
                role: "assistant".into(),
                status: "ok".into(),
                chars: 42,
                head: "开头".into(),
                tail: "结尾".into(),
            }])
        }

        fn media_dir(&self, conversation_id: &str) -> Result<std::path::PathBuf, String> {
            Err(format!("测试里没有子会话目录：{conversation_id}"))
        }

        fn read(
            &self,
            _assistant_id: &str,
            _conversation_id: &str,
            ids: &[String],
        ) -> Result<Vec<MessageBody>, String> {
            Ok(ids
                .iter()
                .map(|id| MessageBody {
                    id: id.clone(),
                    role: "assistant".into(),
                    text: format!("正文 {id}"),
                    truncated: false,
                })
                .collect())
        }
    }

    fn policy() -> AssistantPolicy {
        AssistantPolicy::locked_down().enable_sub_agent(true)
    }

    fn call(
        tool: &dyn Tool,
        args: Value,
        host: Option<&FakeHost>,
        policy: &AssistantPolicy,
    ) -> ToolOutcome {
        let ctx = ToolContext::new(policy, None);
        match host {
            Some(host) => {
                let ctx = ctx.with_sub_agent(Some(host));
                tool.invoke(&args, &ctx)
            }
            None => tool.invoke(&args, &ctx),
        }
    }

    /// 阻塞派遣的回执形状（D373）：会话 id、轮数、token、截断位、回复、变更清单。
    #[test]
    fn blocking_dispatch_returns_the_contract_shape() {
        let host = FakeHost::default();
        let outcome = call(
            &SubAgentTool,
            json!({"assistant_id": "coder", "instruction": "把 A 改掉"}),
            Some(&host),
            &policy(),
        );
        let text = outcome.text();
        let value: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(value["status"], json!("done"));
        assert_eq!(value["conversation_id"], json!("conv-1"));
        assert_eq!(value["rounds"], json!(3));
        assert_eq!(value["tokens"], json!(1200));
        assert_eq!(value["truncated"], json!(false));
        assert_eq!(value["reply"], json!("做完了"));
        assert_eq!(value["changes"], json!(["src/a.rs"]));
        let sent = host.dispatched.lock().unwrap();
        assert_eq!(sent.len(), 1);
        assert!(!sent[0].background);
        assert_eq!(sent[0].session, "");
    }

    /// 后台派遣：立刻回 `job_id` 与 `status=running`。
    #[test]
    fn background_dispatch_returns_a_job_id() {
        let host = FakeHost::default();
        let outcome = call(
            &SubAgentTool,
            json!({"assistant_id": "coder", "instruction": "跑后台", "mode": "background"}),
            Some(&host),
            &policy(),
        );
        let value: Value = serde_json::from_str(&outcome.text()).unwrap();
        assert_eq!(value["status"], json!("running"));
        assert_eq!(value["job_id"], json!("job-1"));
        assert!(host.dispatched.lock().unwrap()[0].background);
    }

    /// 注入只带这一次：位置 / 角色 / 深度都要原样落到请求上，写错的点名拒绝。
    #[test]
    fn injections_parse_and_reject_by_name() {
        let host = FakeHost::default();
        let outcome = call(
            &SubAgentTool,
            json!({
                "assistant_id": "coder",
                "instruction": "看这个",
                "session": "reuse",
                "injections": [
                    {"position": "after_system", "role": "system", "content": "你是代码审查员"},
                    {"position": "depth", "depth": 2, "role": "user", "content": "只看这一段"},
                    {"position": "before_end", "content": "写完就停"}
                ]
            }),
            Some(&host),
            &policy(),
        );
        assert!(outcome.is_ok(), "{}", outcome.text());
        let sent = host.dispatched.lock().unwrap();
        assert_eq!(sent[0].session, "reuse");
        assert_eq!(sent[0].injections.len(), 3);
        assert_eq!(sent[0].injections[0].position, Position::AfterSystemPrompt);
        assert_eq!(sent[0].injections[1].position, Position::AtDepth);
        assert_eq!(sent[0].injections[1].depth, 2);
        assert_eq!(sent[0].injections[2].role, InjectionRole::System);

        let bad_position = call(
            &SubAgentTool,
            json!({
                "assistant_id": "coder",
                "instruction": "x",
                "injections": [{"position": "middle", "content": "x"}]
            }),
            Some(&host),
            &policy(),
        );
        assert!(!bad_position.is_ok());
        assert!(
            bad_position.text().contains("第 1 条"),
            "{}",
            bad_position.text()
        );

        let bad_depth = call(
            &SubAgentTool,
            json!({
                "assistant_id": "coder",
                "instruction": "x",
                "injections": [{"position": "depth", "content": "x"}]
            }),
            Some(&host),
            &policy(),
        );
        assert!(!bad_depth.is_ok());
        assert!(bad_depth.text().contains("depth"), "{}", bad_depth.text());
    }

    /// 注入拼成的那一册世界书：每条都是常驻激活，位置照填。
    #[test]
    fn injections_become_a_constant_lorebook() {
        let injections = vec![
            Injection {
                position: Position::TopOfChat,
                role: InjectionRole::User,
                depth: 0,
                content: "先读这个".into(),
            },
            Injection {
                position: Position::AtDepth,
                role: InjectionRole::System,
                depth: 3,
                content: "别忘了".into(),
            },
        ];
        let book = Injection::book(&injections);
        assert!(book.enabled);
        assert_eq!(book.entries.len(), 2);
        assert!(book.entries[0].constant_active);
        assert_eq!(book.entries[0].position, Position::TopOfChat);
        assert_eq!(book.entries[1].inject_depth, 3);
        assert_eq!(book.entries[1].role, InjectionRole::System);
    }

    /// 名单里没有的 id：点名拒绝，并列出可用的。
    #[test]
    fn unknown_assistant_id_names_the_available_ones() {
        let host = FakeHost::default();
        let outcome = call(
            &SubAgentTool,
            json!({"assistant_id": "nobody", "instruction": "x"}),
            Some(&host),
            &policy(),
        );
        assert!(!outcome.is_ok());
        assert!(outcome.text().contains("nobody"), "{}", outcome.text());
        assert!(outcome.text().contains("coder"), "{}", outcome.text());
    }

    /// 没宿主（这一轮没带子助手）：三个工具都明确说一句，不假装跑过。
    #[test]
    fn without_host_the_tools_say_so() {
        for tool in [
            &SubAgentTool as &dyn Tool,
            &SubAgentListTool,
            &SubAgentReadTool,
            &SubAgentStatusTool,
        ] {
            let outcome = call(
                tool,
                json!({"assistant_id": "coder", "instruction": "x", "conversation_id": "c", "message_ids": ["m"]}),
                None,
                &policy(),
            );
            assert!(!outcome.is_ok());
            assert!(
                outcome.text().contains("没有可调用的子助手"),
                "{}",
                outcome.text()
            );
        }
    }

    /// 能力位关着：Denied（不是"没有宿主"那句）。
    #[test]
    fn capability_off_denies_before_anything_else() {
        let host = FakeHost::default();
        let locked = AssistantPolicy::locked_down();
        let outcome = call(
            &SubAgentTool,
            json!({"assistant_id": "coder", "instruction": "x"}),
            Some(&host),
            &locked,
        );
        assert!(matches!(outcome, ToolOutcome::Denied { .. }));
        assert!(host.dispatched.lock().unwrap().is_empty());
    }

    /// list 与 read 的形状。
    #[test]
    fn list_and_read_shapes() {
        let host = FakeHost::default();
        let listed = call(
            &SubAgentListTool,
            json!({"assistant_id": "coder", "conversation_id": "conv-1", "limit": 5}),
            Some(&host),
            &policy(),
        );
        let value: Value = serde_json::from_str(&listed.text()).unwrap();
        assert_eq!(value["messages"][0]["id"], json!("m1"));
        assert_eq!(value["messages"][0]["chars"], json!(42));
        assert_eq!(value["messages"][0]["head"], json!("开头"));
        assert_eq!(value["messages"][0]["tail"], json!("结尾"));
        assert_eq!(host.lists.lock().unwrap()[0].3, 5);

        let read = call(
            &SubAgentReadTool,
            json!({"assistant_id": "coder", "conversation_id": "conv-1", "message_ids": ["m1", "m2"]}),
            Some(&host),
            &policy(),
        );
        let value: Value = serde_json::from_str(&read.text()).unwrap();
        assert_eq!(value["messages"].as_array().unwrap().len(), 2);
        assert_eq!(value["messages"][0]["text"], json!("正文 m1"));

        let empty = call(
            &SubAgentReadTool,
            json!({"assistant_id": "coder", "conversation_id": "conv-1", "message_ids": []}),
            Some(&host),
            &policy(),
        );
        assert!(!empty.is_ok());
    }

    #[test]
    fn tool_names_are_recognised() {
        assert!(is_subagent_tool("sub_agent"));
        assert!(is_subagent_tool("sub_agent_list"));
        assert!(is_subagent_tool("sub_agent_read"));
        assert!(!is_subagent_tool("read_file"));
    }
}
