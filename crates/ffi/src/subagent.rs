//! 子 AGENT 宿主（D645）：core 的 `sub_agent` 三个工具在这一层落地。
//!
//! 为什么在 FFI 而不是 core：跑一轮子会话要存储、模型配置、传输层——那三样只有这一层有。
//! core 只认 [`nmoi_core::subagent::SubAgentHost`] 这个接口。
//!
//! 三条硬规矩：
//!
//! - **深度只到 1**：子会话的 `SessionConfig.sub_agent = None`，工具面只有只读文件工具
//!   （`ToolRegistry::read_only_files`）——它派不出下一个子 AGENT，也写不了盘、跑不了命令。
//! - **注入只作用于这一次**：`injections` 拼成一册临时世界书递进去，不进子会话的库。
//! - **后台任务完成要看得见**：往父会话写一条 `SourceTag::Watch` 的消息（界面照「程序替用户说的」
//!   画竖线），下一轮请求里它也在上下文里。

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use nmoi_core::agent::TurnConfig;
use nmoi_core::clock::LogicalClock;
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::{AtomicUnit, Message, Role};
use nmoi_core::policy::AssistantPolicy;
use nmoi_core::provider::ProviderConfig;
use nmoi_core::session::{run_session_turn_with_attachments, SessionConfig};
use nmoi_core::source::SourceTag;
use nmoi_core::subagent::{
    BackgroundReply, BlockingReply, DispatchOutcome, DispatchRequest, Injection, MessageBody,
    MessageRow, SubAgentHost,
};
use nmoi_core::tools::ToolRegistry;
use nmoi_core::vars::SubAgentEntry;
use nmoi_core::workspace::Workspace;
use nmoi_storage::Storage;
use serde_json::Value;

/// 一个后台子助手最多跑多久（秒）：跑不完就标失败，别让线程挂在那儿。
/// 这里只用来写进 notice，不主动杀线程（取消走现有 kills 机制，下一轮再接）。
const MAX_BACKGROUND: usize = 2;

/// 读正文时单条最多给多少字（超了截断并标明）。
const READ_LIMIT_CHARS: usize = 4_000;

/// 一行子助手的配置（Kotlin 那边 `AssistantRepository` 的 `sub_agent` 那一块）。
#[derive(Debug, Clone)]
pub(crate) struct SubAgentSpec {
    pub entry: SubAgentEntry,
    /// `new`（默认）/ `reuse` / `conversation:<id>`。
    pub session: String,
    /// 子助手自己锁定的模型（`provider` + `model` 都有才算数）。
    pub provider: Option<ProviderConfig>,
    pub api_key: Option<String>,
    pub model: Option<String>,
}

impl SubAgentSpec {
    /// 有没有自己锁定的模型（两个都填才算）。
    fn has_own_model(&self) -> bool {
        self.provider.is_some() && self.model.is_some()
    }
}

/// 解析 `sub_agents`（D176 / D645）：`[{"id":"coder","description":"…","session":"new",
/// "provider":{…},"model":"…"}, …]`。
///
/// 这里只做"这一轮能不能安全地用"这一档检查：形状对、不重名。**"和谁撞了"那种
/// 面向人的报错在保存时做**（`vars::validate` 带 owner），因为那一刻才知道是哪个助手。
pub(crate) fn parse_sub_agents(root: &Value) -> Result<Vec<SubAgentSpec>, crate::json::FfiError> {
    use crate::json::FfiError;
    let Some(value) = root.get("sub_agents") else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let Some(items) = value.as_array() else {
        return Err(FfiError::new("bad_argument", "sub_agents 必须是数组"));
    };
    let mut out: Vec<SubAgentSpec> = Vec::with_capacity(items.len());
    for (index, item) in items.iter().enumerate() {
        if !item.is_object() {
            return Err(FfiError::new(
                "bad_argument",
                format!("sub_agents[{index}] 必须是对象"),
            ));
        }
        let id = item
            .get("id")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("")
            .to_string();
        if id.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                format!("sub_agents[{index}].id 不能是空的"),
            ));
        }
        if !nmoi_core::vars::is_valid_id(&id) {
            return Err(FfiError::new(
                "bad_argument",
                format!(
                    "sub_agents[{index}].id「{id}」不合法：只能用小写字母、数字和下划线，1–32 个字符"
                ),
            ));
        }
        if out.iter().any(|spec| spec.entry.id == id) {
            return Err(FfiError::new(
                "bad_argument",
                format!("sub_agents 里 id「{id}」重复了：主 AGENT 拿到重名会随机调一个"),
            ));
        }
        let description = item
            .get("description")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let session = item
            .get("session")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .unwrap_or("new")
            .to_string();
        if session != "new" && session != "reuse" && !session.starts_with("conversation:") {
            return Err(FfiError::new(
                "bad_argument",
                format!(
                    "sub_agents[{index}].session「{session}」不认：只能是 new / reuse / conversation:<会话 id>"
                ),
            ));
        }
        // 模型覆盖（D645）：子助手自己锁了模型就带一份完整的 provider 进来；
        // 没带就跟着父这一轮用同一个模型。
        let mut provider = None;
        let mut api_key = None;
        let mut model = None;
        if let Some(row) = item.get("provider").filter(|value| value.is_object()) {
            let kind_text = row
                .get("kind")
                .and_then(Value::as_str)
                .unwrap_or("openai_compatible");
            let kind = crate::turn::parse_provider_kind(kind_text)?;
            let base = row
                .get("base_url")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("");
            if base.is_empty() {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("sub_agents[{index}].provider.base_url 不能是空的"),
                ));
            }
            let mut config = ProviderConfig::new(
                row.get("id").and_then(Value::as_str).unwrap_or(&id),
                kind,
                base,
            );
            config.api_path = row
                .get("api_path")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(str::to_string);
            config.project = row
                .get("project")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(str::to_string);
            config.region = row
                .get("region")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(str::to_string);
            api_key = row
                .get("api_key")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(str::to_string);
            provider = Some(config);
        }
        if let Some(text) = item
            .get("model")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
        {
            model = Some(text.to_string());
        }
        out.push(SubAgentSpec {
            entry: SubAgentEntry { id, description },
            session,
            provider,
            api_key,
            model,
        });
    }
    Ok(out)
}

/// 一个后台任务的状态。
#[derive(Debug, Clone)]
struct JobRow {
    parent: String,
    status: String,
    /// 失败 / 被停时的原因（D648）。成功时是空串。
    reason: String,
}

fn jobs() -> &'static Mutex<HashMap<String, JobRow>> {
    static JOBS: OnceLock<Mutex<HashMap<String, JobRow>>> = OnceLock::new();
    JOBS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn running_jobs(parent: &str) -> usize {
    jobs()
        .lock()
        .map(|table| {
            table
                .values()
                .filter(|row| row.parent == parent && row.status == "running")
                .count()
        })
        .unwrap_or(0)
}

fn new_job_id() -> String {
    static SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    format!("job-{}-{seq}", nmoi_core::engine::now_ms())
}

/// 宿主：这一轮的子助手名单 + 跑子会话要用的那几样。
#[derive(Clone)]
pub(crate) struct SubAgentHostImpl {
    pub db_path: PathBuf,
    pub parent_session: String,
    pub provider: ProviderConfig,
    pub model: String,
    pub api_key: Option<String>,
    pub policy: AssistantPolicy,
    pub workspace: Option<Workspace>,
    pub specs: Vec<SubAgentSpec>,
}

impl SubAgentHostImpl {
    fn spec_of(&self, assistant_id: &str) -> Option<&SubAgentSpec> {
        self.specs.iter().find(|spec| spec.entry.id == assistant_id)
    }

    /// 子会话落在哪一条：`conversation:<id>` 直接认；`reuse` 拿这个子助手最近一条；
    /// 其余（`new` / 空）新建一条。
    fn child_session(
        &self,
        storage: &mut Storage,
        spec: &SubAgentSpec,
        requested: &str,
    ) -> Result<SessionId, String> {
        let mode = if requested.is_empty() {
            spec.session.as_str()
        } else {
            requested
        };
        if let Some(rest) = mode.strip_prefix("conversation:") {
            let session: SessionId = rest
                .trim()
                .parse()
                .map_err(|_| format!("会话 id「{rest}」不合法"))?;
            let exists = storage
                .conversation_exists(session)
                .map_err(|error| error.to_string())?;
            if !exists {
                return Err(format!("子会话 {rest} 不存在"));
            }
            return Ok(session);
        }
        if mode == "reuse" {
            let page = storage
                .list_conversations(Some(&spec.entry.id), 1, 0)
                .map_err(|error| error.to_string())?;
            if let Some(row) = page.items.first() {
                return Ok(row.id);
            }
        }
        let title = format!("子助手 · {}", spec.entry.id);
        let device = storage.device_id().to_string();
        storage
            .create_conversation(&title, &device, &spec.entry.id)
            .map_err(|error| error.to_string())
    }

    /// 跑一轮子会话。返回（会话 id、回执）。
    fn run_child(
        &self,
        spec: &SubAgentSpec,
        session: SessionId,
        request: &DispatchRequest,
    ) -> Result<BlockingReply, String> {
        let mut storage = Storage::attach(&self.db_path).map_err(|error| error.to_string())?;
        let (provider, api_key, model) = if spec.has_own_model() {
            (
                spec.provider
                    .clone()
                    .unwrap_or_else(|| self.provider.clone()),
                spec.api_key.clone(),
                spec.model.clone().unwrap_or_else(|| self.model.clone()),
            )
        } else {
            (
                self.provider.clone(),
                self.api_key.clone(),
                self.model.clone(),
            )
        };
        let mut base = nmoi_core::runtime::ChatRequest::new(provider, model);
        if let Some(key) = api_key.as_deref().filter(|key| !key.trim().is_empty()) {
            base = base.api_key(key);
        }
        // 注入只作用于这一次（D645）：拼成一册临时世界书，不落子会话的库。
        let book = if request.injections.is_empty() {
            None
        } else {
            Some(Injection::book(&request.injections))
        };
        // 子会话：深度 1，工具面只有只读文件工具。
        let registry = ToolRegistry::read_only_files();
        let policy = self.policy.clone().enable_sub_agent(false);
        // 取消（D646）：子会话登记进同一张取消表——对那条子会话调 `turn_cancel`
        // 就能把它停下来（界面上的停止键走的就是这一条）。
        let (_guard, cancel) =
            crate::turn::Registration::new(&session.to_string()).map_err(|error| error.message)?;
        let config = SessionConfig {
            turn: TurnConfig {
                max_rounds: 0,
                stream: false,
                ..TurnConfig::default()
            },
            lorebook: book.as_ref(),
            transport: None,
            sub_agent: None,
            cancel: &cancel,
            ..SessionConfig::default()
        };
        let client = crate::proxy::client();
        let turn = run_session_turn_with_attachments(
            &client,
            &base,
            &mut storage,
            session,
            &request.instruction,
            &[],
            &[],
            &registry,
            &policy,
            self.workspace.as_ref(),
            &config,
            nmoi_core::engine::now_ms(),
        )
        .map_err(|error| format!("子会话跑失败：{error}"))?;
        let tokens: u64 = turn
            .units
            .iter()
            .filter_map(|unit_id| {
                // 只算这一轮落库的消息 token 和（粗估，够回执用）。
                storage.load_unit(unit_id).ok()
            })
            .flat_map(|unit| unit.messages)
            .map(|message| u64::from(message.tokens))
            .sum();
        let reply = turn.report.text.trim().to_string();
        Ok(BlockingReply {
            conversation_id: session.to_string(),
            rounds: turn.report.rounds,
            tokens,
            truncated: turn.report.truncated,
            cancelled: turn.report.cancelled,
            reply: clip(&reply, 2_000),
            changes: turn
                .report
                .changes
                .iter()
                .map(|change| change.path.clone())
                .collect(),
        })
    }
}

fn clip(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    let mut out: String = text.chars().take(limit).collect();
    out.push('…');
    out
}

fn head_of(text: &str, chars: usize) -> String {
    text.chars().take(chars).collect()
}

fn tail_of(text: &str, chars: usize) -> String {
    let count = text.chars().count();
    if count <= chars {
        return text.to_string();
    }
    text.chars().skip(count - chars).collect()
}

/// 往父会话写一条可见的 notice（`SourceTag::Watch`：界面画竖线，下一轮请求里也在）。
fn append_notice(storage: &mut Storage, session: SessionId, text: &str) -> Result<(), String> {
    let window = storage
        .load_window(session)
        .map_err(|error| error.to_string())?;
    let next_seq = window
        .units
        .iter()
        .map(|unit| unit.last_message().id.seq())
        .max()
        .unwrap_or(0)
        + 1;
    let id = MessageId::new(session, next_seq);
    let message = Message::text(
        id,
        Role::User,
        SourceTag::Watch,
        text,
        0,
        nmoi_core::engine::now_ms(),
        LogicalClock::new(next_seq),
    );
    let unit = AtomicUnit::turn(message).map_err(|error| error.to_string())?;
    storage
        .append_unit(session, &unit)
        .map_err(|error| error.to_string())
}

impl SubAgentHost for SubAgentHostImpl {
    fn ids(&self) -> Vec<String> {
        self.specs
            .iter()
            .map(|spec| spec.entry.id.clone())
            .collect()
    }

    fn dispatch(&self, request: &DispatchRequest) -> Result<DispatchOutcome, String> {
        let Some(spec) = self.spec_of(&request.assistant_id) else {
            return Err(format!(
                "没有这个子助手「{}」：这一轮可用的 id 是 {}",
                request.assistant_id,
                self.ids().join(" / ")
            ));
        };
        let mut storage = Storage::attach(&self.db_path).map_err(|error| error.to_string())?;
        let session = self.child_session(&mut storage, spec, &request.session)?;
        if !request.background {
            let reply = self.run_child(spec, session, request)?;
            return Ok(DispatchOutcome::Blocking(reply));
        }
        // 后台（D645）：立刻回执，线程跑完往父会话写一条可见 notice。
        let running = running_jobs(&self.parent_session);
        if running >= MAX_BACKGROUND {
            return Err(format!(
                "这个会话已经有 {running} 个后台子助手在跑（上限 {MAX_BACKGROUND}），等一个跑完再派"
            ));
        }
        let job_id = new_job_id();
        if let Ok(mut table) = jobs().lock() {
            table.insert(
                job_id.clone(),
                JobRow {
                    parent: self.parent_session.clone(),
                    status: "running".to_string(),
                    reason: String::new(),
                },
            );
        }
        let host = self.clone();
        let request = request.clone();
        let job = job_id.clone();
        let spec = spec.clone();
        std::thread::spawn(move || {
            let outcome = host.run_child(&spec, session, &request);
            let (status, notice) = match outcome {
                Ok(reply) if reply.cancelled => (
                    "cancelled",
                    format!(
                        "后台子助手「{}」被停掉了（会话 {}）",
                        request.assistant_id, reply.conversation_id
                    ),
                ),
                Ok(reply) => (
                    "done",
                    format!(
                        "后台子助手「{}」跑完了（会话 {}）：{}",
                        request.assistant_id,
                        reply.conversation_id,
                        clip(&reply.reply, 400)
                    ),
                ),
                Err(message) => (
                    "failed",
                    format!("后台子助手「{}」没跑成：{message}", request.assistant_id),
                ),
            };
            if let Ok(mut storage) = Storage::attach(&host.db_path) {
                if let Ok(parent) = host.parent_session.parse::<SessionId>() {
                    // 写不进去也要把状态留在 job 表里（sub_agent_list 能查到）。
                    let _ = append_notice(&mut storage, parent, &notice);
                }
            }
            if let Ok(mut table) = jobs().lock() {
                if let Some(row) = table.get_mut(&job) {
                    row.status = status.to_string();
                    row.reason = match status {
                        "done" => String::new(),
                        _ => notice.clone(),
                    };
                }
            }
        });
        Ok(DispatchOutcome::Background(BackgroundReply {
            job_id,
            conversation_id: session.to_string(),
        }))
    }

    fn status(&self, job_id: &str) -> Result<nmoi_core::subagent::JobStatus, String> {
        let table = jobs().lock().map_err(|_| "job 表锁坏了".to_string())?;
        let Some(row) = table.get(job_id) else {
            return Err(format!("没有这个后台任务：{job_id}"));
        };
        Ok(nmoi_core::subagent::JobStatus {
            state: row.status.clone(),
            reason: row.reason.clone(),
        })
    }

    fn list(
        &self,
        assistant_id: &str,
        conversation_id: &str,
        before: Option<u64>,
        limit: usize,
    ) -> Result<Vec<MessageRow>, String> {
        let spec = self
            .spec_of(assistant_id)
            .ok_or_else(|| format!("没有这个子助手「{assistant_id}」"))?;
        let _ = spec;
        let session: SessionId = conversation_id
            .trim()
            .parse()
            .map_err(|_| format!("会话 id「{conversation_id}」不合法"))?;
        let storage = Storage::attach(&self.db_path).map_err(|error| error.to_string())?;
        if !storage
            .conversation_exists(session)
            .map_err(|error| error.to_string())?
        {
            return Err(format!("子会话 {conversation_id} 不存在"));
        }
        let page = storage
            .load_units_page(session, before.map(|value| value as i64), limit)
            .map_err(|error| error.to_string())?;
        let mut rows = Vec::new();
        for unit in &page.units {
            for message in &unit.messages {
                let text = message.content();
                let chars = text.chars().count();
                rows.push(MessageRow {
                    id: message.id.to_string(),
                    role: format!("{:?}", message.role).to_lowercase(),
                    status: if message.incomplete {
                        "incomplete"
                    } else {
                        "ok"
                    }
                    .to_string(),
                    chars,
                    head: head_of(&text, 40),
                    tail: tail_of(&text, 40),
                });
            }
        }
        Ok(rows)
    }

    fn media_dir(&self, conversation_id: &str) -> Result<PathBuf, String> {
        let session: SessionId = conversation_id
            .trim()
            .parse()
            .map_err(|_| format!("会话 id「{conversation_id}」不合法"))?;
        let storage = Storage::attach(&self.db_path).map_err(|error| error.to_string())?;
        if !storage
            .conversation_exists(session)
            .map_err(|error| error.to_string())?
        {
            return Err(format!("子会话 {conversation_id} 不存在"));
        }
        let dir = storage.attachment_dir(session);
        std::fs::create_dir_all(&dir)
            .map_err(|error| format!("建不了子会话的图片目录：{error}"))?;
        Ok(dir)
    }

    fn read(
        &self,
        assistant_id: &str,
        conversation_id: &str,
        ids: &[String],
    ) -> Result<Vec<MessageBody>, String> {
        if self.spec_of(assistant_id).is_none() {
            return Err(format!("没有这个子助手「{assistant_id}」"));
        }
        let session: SessionId = conversation_id
            .trim()
            .parse()
            .map_err(|_| format!("会话 id「{conversation_id}」不合法"))?;
        let storage = Storage::attach(&self.db_path).map_err(|error| error.to_string())?;
        let units = storage
            .load_units(session)
            .map_err(|error| error.to_string())?;
        let mut out = Vec::new();
        for id in ids {
            let mut found = None;
            for unit in &units {
                if let Some(message) = unit.messages.iter().find(|m| m.id.to_string() == *id) {
                    let text = message.content();
                    let truncated = text.chars().count() > READ_LIMIT_CHARS;
                    found = Some(MessageBody {
                        id: id.clone(),
                        role: format!("{:?}", message.role).to_lowercase(),
                        text: clip(&text, READ_LIMIT_CHARS),
                        truncated,
                    });
                    break;
                }
            }
            if let Some(body) = found {
                out.push(body);
            }
        }
        if out.is_empty() {
            return Err(format!(
                "这几条 id 在子会话 {conversation_id} 里都找不到：{}",
                ids.join(" / ")
            ));
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// 名单解析（D645）：会话模式与模型覆盖都要认；写错的点名拒绝。
    #[test]
    fn specs_carry_session_and_model_override() {
        let specs = parse_sub_agents(&json!({
            "sub_agents": [
                {"id": "coder", "description": "写代码", "session": "reuse"},
                {
                    "id": "reader",
                    "description": "读文档",
                    "provider": {
                        "id": "p2",
                        "kind": "anthropic",
                        "base_url": "https://api.anthropic.com/v1",
                        "api_path": "/messages",
                        "api_key": "sk-x"
                    },
                    "model": "claude-opus-5"
                }
            ]
        }))
        .expect("该解析得过");
        assert_eq!(specs.len(), 2);
        assert_eq!(specs[0].session, "reuse");
        assert!(!specs[0].has_own_model());
        assert_eq!(specs[1].session, "new");
        assert!(specs[1].has_own_model());
        assert_eq!(specs[1].model.as_deref(), Some("claude-opus-5"));
        let provider = specs[1].provider.as_ref().unwrap();
        assert_eq!(provider.kind, nmoi_core::provider::ProviderKind::Anthropic);
        assert_eq!(provider.api_path.as_deref(), Some("/messages"));
        assert_eq!(specs[1].api_key.as_deref(), Some("sk-x"));

        // 空 / 没这一格 = 空名单
        assert!(parse_sub_agents(&json!({})).unwrap().is_empty());
        assert!(parse_sub_agents(&json!({"sub_agents": []}))
            .unwrap()
            .is_empty());

        // 会话模式写错：点名
        let bad = parse_sub_agents(&json!({
            "sub_agents": [{"id": "coder", "description": "x", "session": "forever"}]
        }))
        .unwrap_err();
        assert!(bad.message.contains("forever"), "{}", bad.message);

        // 重名：点名
        let dup = parse_sub_agents(&json!({
            "sub_agents": [
                {"id": "coder", "description": "a"},
                {"id": "coder", "description": "b"}
            ]
        }))
        .unwrap_err();
        assert!(dup.message.contains("coder"), "{}", dup.message);
    }
}
