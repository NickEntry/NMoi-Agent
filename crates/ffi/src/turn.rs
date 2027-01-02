//! turn 面：跑一整轮对话（P6.1 F2，D58–D60）。
//!
//! 一次调用做完整条链：用户消息落库 → 模型（可能要调几轮工具）→ 工具对成对落库 →
//! 正文落库 → 算压缩判据。**同步阻塞**，调用方自己在工作线程上调。
//!
//! # 入参是一个 JSON 对象
//!
//! 字段多，摊成十个标量参数之后调用方会开始记位置（然后就记错）。形状见
//! `nmoi.h` 与 `notes/PLAN.md` §3.11 的 F2 小节；解析失败会指明**哪个字段**。
//!
//! # 这条边界上故意不做的事（D59）
//!
//! - **不注入系统提示词**：系统提示是会话的一部分，要能看见、能改、能被压缩带走。
//!   调用方先 `nmoi_storage_append_text_json(role="system")` 落库。
//! - **不替用户挑档位**：助手页给了就用它，没给（`auto`）才落到模型编辑页的
//!   「默认级别」，两边都没有就一个字段都不注。模型勾了「支持的级别」时，
//!   别的档位**当场报错并点名**——悄悄改成最近的一档等于替用户做决定（D37 / D201）。
//! - **`api_key` 只进不出**：返回体、错误信息里都没有它。
//!
//! # 取消（D58）
//!
//! `nmoi_turn_cancel_json(session)` 置一个标志，`run_turn` 在每次模型调用之前、
//! 每个工具调用之前看它一眼。所以：正在飞的那次往返不会被打断（最坏等一次往返），
//! 已经执行完的工具照常落库，这一轮标 `cancelled` + 库里那条消息带 `incomplete`。
//!
//! 取消**只对正在跑的轮次生效**：没在跑就是空操作。不做"预存一个取消请求等着下一轮"——
//! UI 上误触一次会静默吃掉后面某一轮，而用户看到的是"我发了消息它没反应"。

use std::collections::{BTreeMap, VecDeque};
use std::ffi::c_char;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use nmoi_core::agent::{Cancellation, TurnConfig};
use nmoi_core::budget::{Budget, CompressAction, CompressionTrigger, TriggerPolicy};
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::Role;
use nmoi_core::policy::{AssistantPolicy, WorkspaceBinding};
use nmoi_core::provider::{
    ProviderConfig, ProviderKind, SpeedField, SpeedSetting, SpeedTier, ThinkingEffort,
    ThinkingField,
};
use nmoi_core::retry::RetryPolicy;
use nmoi_core::runtime::ChatRequest;
use nmoi_core::session::{
    regenerate_turn, run_session_turn_with_attachments, SessionConfig, SessionError, SessionTurn,
};
use nmoi_core::shell::EnvirSpec;
use nmoi_core::shellguard::GuardConfig;
use nmoi_core::tools::ToolRegistry;
use nmoi_core::vars::SubAgentEntry;
use nmoi_core::workspace::Workspace;
use nmoi_storage::Storage;
use serde_json::{json, Value};
use std::path::PathBuf;

use crate::handles::{storage_path, with_workspace};
use crate::json::{read_str, run_json, FfiError, FfiResult};

/// 压缩触发线（D90：0.45 / 0.55）。**不在这儿抄数字**——不传就用 core 的默认值，
/// 抄一份的结果是改了默认值之后 FFI 那条路还按旧数走。
///
/// 用户能改之后（D274）由界面传 `budget.suggest` / `budget.absolute`：
/// 两个都是"占可用预算的百分比"（0–1）。绝对线不许低于建议线——反过来的话
/// 建议线永远轮不到，等于把"提前压"这条线悄悄关掉。
fn trigger(suggest: Option<f64>, absolute: Option<f64>) -> TriggerPolicy {
    let mut policy = TriggerPolicy::default();
    if let Some(value) = suggest {
        policy.suggest = nmoi_core::budget::Threshold::percent(value);
    }
    if let Some(value) = absolute {
        let floor = policy.suggest.percent_of(1);
        policy.absolute = nmoi_core::budget::Threshold::percent(value.max(floor));
    }
    policy
}

// ---------------------------------------------------------------------------
// 取消登记表：按会话 id 存一个可被别的线程置位的标志
// ---------------------------------------------------------------------------

/// 一轮的取消状态：`stop` = 停在这一次请求回来之后；`hard` = 急停（下一个事件就断，D588）。
#[derive(Debug, Default)]
struct CancelState {
    stop: AtomicBool,
    hard: AtomicBool,
}

fn registry() -> &'static Mutex<BTreeMap<String, Arc<CancelState>>> {
    static TABLE: OnceLock<Mutex<BTreeMap<String, Arc<CancelState>>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(BTreeMap::new()))
}

fn registry_lock() -> MutexGuard<'static, BTreeMap<String, Arc<CancelState>>> {
    registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// 这一轮**正在说的话**（0.15n）。和取消标志分开一张表：
/// 那张表只放 `Arc<AtomicBool>`，混进来的话每处都要多解一层。
///
/// 上限 deliberately 粗：一轮正文最多留 50 000 字（再多也不是"边写边看"了），
/// 取出时再截到**尾部 8 KiB**——界面要的是"现在写到哪儿"，不是整篇。
fn partials() -> &'static Mutex<BTreeMap<String, PartialText>> {
    static TABLE: OnceLock<Mutex<BTreeMap<String, PartialText>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(BTreeMap::new()))
}

fn partials_lock() -> MutexGuard<'static, BTreeMap<String, PartialText>> {
    partials()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// 一轮正在生成的正文/思考（尾部）。`text_len` 是**总量**，界面用它判断有没有被截。
#[derive(Debug, Default, Clone)]
struct PartialText {
    text: String,
    reasoning: String,
    /// 第几次模型请求（从 1 起）。工具往返之后会 +1，界面据此清掉上一轮那截。
    round: u32,
    /// 这一轮**累计**写了多少个字（D624）：缓冲区砍头之后总量还得接着涨，
    /// 不然界面拿"总量 - 已有"算出来永远是 0，正文卡在 50 KB 不动。
    text_total: u64,
    reasoning_total: u64,
    /// 正在重试第几次 / 最多几次（D648）。`None` = 没在重试。
    retry: Option<(u32, u32)>,
}

const PARTIAL_KEEP: usize = 50_000;
const PARTIAL_TAIL: usize = 8_192;

fn partial_reset(session: &str) {
    partials_lock().remove(session);
}

/// 换轮：清空正文/思考，但**留住轮号**（界面靠它判断该不该重画）。
fn partial_new_round(session: &str) {
    let mut table = partials_lock();
    let slot = table.entry(session.to_string()).or_default();
    slot.round += 1;
    slot.text.clear();
    slot.reasoning.clear();
    slot.text_total = 0;
    slot.reasoning_total = 0;
    slot.retry = None;
}

/// 正在重试（D648）：界面在消息底部写「正在重试（1/4）」。
fn partial_set_retry(session: &str, attempt: u32, max: u32) {
    let mut table = partials_lock();
    let slot = table.entry(session.to_string()).or_default();
    slot.retry = if attempt == 0 {
        None
    } else {
        Some((attempt, max))
    };
}

fn partial_retry(session: &str) -> Option<(u32, u32)> {
    partials_lock().get(session).and_then(|slot| slot.retry)
}

fn partial_append(session: &str, text: &str, reasoning: &str) {
    if text.is_empty() && reasoning.is_empty() {
        return;
    }
    let mut table = partials_lock();
    let slot = table.entry(session.to_string()).or_default();
    slot.text_total += text.chars().count() as u64;
    slot.reasoning_total += reasoning.chars().count() as u64;
    slot.text.push_str(text);
    slot.reasoning.push_str(reasoning);
    // 太长就砍头：留着后面那截，界面反正只看尾部。
    for buffer in [&mut slot.text, &mut slot.reasoning] {
        if buffer.len() > PARTIAL_KEEP {
            let mut cut = buffer.len() - PARTIAL_KEEP;
            while cut < buffer.len() && !buffer.is_char_boundary(cut) {
                cut += 1;
            }
            *buffer = buffer[cut..].to_string();
        }
    }
}

// ---- 上下文 / 请求两条日志通道（D573 / 审查第 7 条）------------------------
//
// 为什么用缓冲 + 轮询，而不是 JNI 反向回调：与 partial 那套同一个理由。
// 反向回调要从 Rust 侧 Attach 到 JVM、拿到类与方法 id，还要在"回调里再崩一次"
// 时有说法；而轮询只多一次读表，出错面小得多。
//
// 缓冲是**进程级**的，不按会话分：日志本来就该落在同一个文件里，
// 按会话分反而要在 Kotlin 侧再拼回去。

/// 攒起来的一条日志：通道 + 标签 + 正文 + 时间。
#[derive(Debug, Clone)]
struct LogRow {
    channel: &'static str,
    tag: String,
    message: String,
    at_ms: i64,
}

/// 缓冲上限。日志是给人看的，攒太多没有意义；取走就清空。
const LOG_BUFFER_MAX: usize = 512;

fn log_rows() -> &'static Mutex<VecDeque<LogRow>> {
    static ROWS: OnceLock<Mutex<VecDeque<LogRow>>> = OnceLock::new();
    ROWS.get_or_init(|| Mutex::new(VecDeque::new()))
}

fn log_rows_lock() -> MutexGuard<'static, VecDeque<LogRow>> {
    log_rows()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// core 的日志钩子：把一条塞进缓冲。
///
/// 满了就丢**最旧**的那条：日志的价值在"最近发生了什么"，
/// 而丢掉最新的会让"刚才那次为什么失败"直接看不见。
fn push_log(channel: nmoi_core::eventlog::Channel, tag: &str, message: &str) {
    let mut rows = log_rows_lock();
    if rows.len() >= LOG_BUFFER_MAX {
        rows.pop_front();
    }
    rows.push_back(LogRow {
        channel: channel.as_str(),
        tag: tag.to_string(),
        message: message.to_string(),
        at_ms: nmoi_core::engine::now_ms(),
    });
}

/// 尾部快照：`(text_for_ui, text_len, reasoning_for_ui, reasoning_len)`。
fn partial_tail(session: &str) -> (String, usize, String, usize) {
    let table = partials_lock();
    let Some(slot) = table.get(session) else {
        return (String::new(), 0, String::new(), 0);
    };
    (
        tail(&slot.text),
        slot.text_total as usize,
        tail(&slot.reasoning),
        slot.reasoning_total as usize,
    )
}

/// 现在是第几轮（没开跑就是 0）。
fn partial_round(session: &str) -> u32 {
    partials_lock()
        .get(session)
        .map(|slot| slot.round)
        .unwrap_or(0)
}

/// 续话的第一段增量：把「原正文 + 连接符」垫在前面（0.15av）。
///
/// 与落库用的是**同一个** [`nmoi_core::session::join_continuation`]——界面拿到的流
/// 和最后写进库里的那份，连接符必然一致。不这么做就得在 Kotlin 里再实现一遍
/// "中文不加空格、英文加一个"，两份规则迟早分叉。
fn seeded_delta(prefix: &str, text: &str) -> String {
    if prefix.is_empty() {
        text.to_string()
    } else {
        nmoi_core::session::join_continuation(prefix, text)
    }
}

fn tail(text: &str) -> String {
    if text.len() <= PARTIAL_TAIL {
        return text.to_string();
    }
    let mut cut = text.len() - PARTIAL_TAIL;
    while cut < text.len() && !text.is_char_boundary(cut) {
        cut += 1;
    }
    text[cut..].to_string()
}

#[derive(Debug)]
pub(crate) struct CancelFlag(Arc<CancelState>);

impl Cancellation for CancelFlag {
    fn is_cancelled(&self) -> bool {
        self.0.stop.load(Ordering::SeqCst)
    }

    fn is_hard_cancelled(&self) -> bool {
        self.0.hard.load(Ordering::SeqCst)
    }
}

/// 开跑前登记。同一会话同时只允许一轮——`busy` 那一层也挡，但这里是更早、更准的一道：
/// 两个 turn 抢同一个 flag 的话，取消会取消到别人头上。
#[derive(Debug)]
pub(crate) struct Registration {
    session: String,
}

impl Registration {
    pub(crate) fn new(session: &str) -> FfiResult<(Self, CancelFlag)> {
        let mut table = registry_lock();
        if table.contains_key(session) {
            // 忙的时候**不能**清缓冲（D624）：这一句只是来试一下，清掉的话
            // 正在跑的那一轮的正文会被抹掉。
            return Err(FfiError::new(
                "busy",
                format!("会话 {session} 已经有一轮在跑了"),
            ));
        }
        // 新一轮开始：把上一轮留在缓冲里的残字清掉，否则界面会先闪一下旧内容。
        partial_reset(session);
        let flag = Arc::new(CancelState::default());
        table.insert(session.to_string(), flag.clone());
        Ok((
            Registration {
                session: session.to_string(),
            },
            CancelFlag(flag),
        ))
    }
}

impl Drop for Registration {
    fn drop(&mut self) {
        registry_lock().remove(&self.session);
    }
}

// ---------------------------------------------------------------------------
// 配置解析：每个错都指明字段
// ---------------------------------------------------------------------------

#[derive(Debug)]
struct TurnInput {
    storage: u64,
    session: SessionId,
    workspace: Option<u64>,
    read_only: bool,
    provider_id: String,
    provider_kind: ProviderKind,
    base_url: String,
    /// 自定义 API 路径（D644）。空 = 按 kind 的默认值。
    api_path: Option<String>,
    /// Vertex AI 的项目 / 区域（D644）。
    project: Option<String>,
    region: Option<String>,
    api_key: Option<String>,
    model: String,
    user_text: String,
    now_ms: i64,
    max_rounds: u32,
    /// 上下文里四类媒体各自的上限（D248 / D526）。`0` = 用该类默认
    /// （图 20，视频 / 音频 / 文档各 4）。
    media_limits: nmoi_core::images::MediaLimits,
    /// 图片模式（D270）：`inline`（默认，直发）/ `path`（只给路径，让模型自己挑）。
    image_mode: nmoi_core::agent::ImageMode,
    /// 图片清单满了之后还能临时多留几张（D272）：`0` = 关。
    image_temp_limit: u32,
    /// 多媒体上下文总占用上限（MB，0 = 不限制，D652）。
    media_total_mb: u32,
    /// 阻塞当前会话访问无关会话的文件（D652）：默认开。
    block_unrelated_sessions: bool,
    /// 允不允许把远程图片链接直接发出去（D552，模型编辑页那一格）。默认关。
    remote_images: bool,
    /// 工具描述发不发给模型（D577）。只有三态里的"启用"是 `true`。
    ///
    /// 禁用与"仅自己可见"都是 `false`——两者对请求的影响相同，
    /// 区别只在生成那一侧（禁用不生成新的）。
    tool_notes: bool,
    /// 回传加密思维链（D592）：模型输出的签名 / 密文要不要原样带回去。
    /// 默认开；模型编辑页「推理」里能关。
    replay_encrypted: bool,
    /// 发送历史思考（D593）：关掉之后历史里的思考块在发送前清掉。默认开。
    send_history_reasoning: bool,
    /// 上下文管理档位（D576）：`full` / `rule` / `mark` / `ash`（或 `1`–`4`）。
    /// 默认 `full` = 什么都不做（与普通 AI 客户端一样）。
    context_mode: nmoi_core::message::ContextMode,
    /// 世界书（D279 / D281）：整份 JSON 解析后**合并成一册**再往下走。
    /// 多册与单册在这一层看不出差别，`plan` 只认条目。
    lorebook: Option<nmoi_core::lorebook::LorebookData>,
    /// 作者注释与示例消息（D472）：整份 JSON，缺省 = 没配。
    ///
    /// 解析失败**点名报错**（与世界书同一条理由）：静默当成没配的话，
    /// 用户配好的那一段话不进请求，而他改的是"内容"、不是"开关"。
    annotations: Option<nmoi_core::annotations::Annotations>,
    /// 预设对话信息（D640）：整份 JSON（数组），缺省 = 没配。
    preset_messages: Option<nmoi_core::preset_messages::PresetMessages>,
    /// 每条用户消息末尾追加的那一段（D642，发送时刻）。缺省 = 不加。
    user_time_suffix: Option<String>,
    /// 内容形态阈值（D275）：小 / 大 / 超大 + 头尾保留量。
    router: nmoi_core::router::RouterConfig,
    /// 索引摘要用哪个模型（D322）。`None` = 这一轮不写摘要，降级之后标记就只是一行标记。
    summary: Option<nmoi_core::summary::SummaryTarget>,
    max_tokens: Option<u32>,
    temperature: Option<f32>,
    budget: Option<Budget>,
    /// 压缩触发线（D274）：`budget.suggest` / `budget.absolute`，0–1 的百分比。
    suggest_line: Option<f64>,
    absolute_line: Option<f64>,
    avg_per_turn: Option<u64>,
    /// 原生命令（`System-Shell`）这一轮开不开。**默认关**：它是这个 App 能跑的最危险的一把。
    native_shell: bool,
    /// 跨会话只读（`Session-Files`，D295）。**默认关**：关着时这个工具不声明。
    cross_session: bool,
    /// 命令执行前询问（D329）。**缺省开**：开关一开就全放行，是这一条要堵的洞。
    shell_ask: bool,
    /// 用户自己加的命令名（设置 → 安全 → 规则组里的子项）。命中也先问一句。
    shell_extra: Vec<String>,
    /// 黑名单模式（D329）：只问命中规则的。缺省开。
    shell_blacklist: bool,
    /// 被关掉的规则组。空 = 十组全问。
    shell_off_groups: Vec<String>,
    /// 唱歌（0.17b）：开关开着也还要有引擎，缺一样 `Sing` 都不声明。
    sing: bool,
    /// 面板上被关掉的工具（0.17e）：这一轮不声明它们。空 = 一个都没关。
    tools_off: Vec<String>,
    /// 这个模型支不支持**结构化**工具声明（D537）。三态，`None` = 没数据。
    ///
    /// 只有明确 `false` 才换文本协议：`None` 是"不知道"，不知道就按老路发 `tools`——
    /// 擅自换成文本，等于把对方可能认的结构化声明撤掉，而"撤掉"不会报错，只会变成
    /// "模型这次不调工具了"，没人能追回来。
    supports_tools: Option<bool>,
    /// 供应商侧自带的那类工具（`builtin_tools`，D552）：联网搜索之类。
    ///
    /// 三态在界面那一层（`null` = 不知道 → 不发字段），到这里只剩一位。
    /// 只有 `Some(true)` 才往请求里加那一项——不知道就按老路走，别替用户开一个会花钱的东西。
    builtin_tools: bool,
    /// 技能根目录（D379）：`/skills` 前缀映射到它，可写。`None` = 这一轮没装技能。
    skills_root: Option<PathBuf>,
    /// 语音现状（0.17c）：选中的 TTS / ASR 与唱歌能不能用。
    /// **不传 = 没配或总开关关着**，`Voice-Caps` 不声明。
    voice: Option<nmoi_core::voicecaps::VoiceCaps>,
    /// 思考强度：`auto`（不注字段）/ `off` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max` / `ultra`。
    thinking: Option<String>,
    /// 速度档位（D402）：`flex` / `standard` / `priority` / `ultrafast` / `fast`。空 = 不发。
    speed: Option<String>,
    /// 隔离环境的坐标（D172）。给了这一块 = 这一轮可以用 `WorkSpace-EnvirShell`。
    /// 五个路径全是**宿主机**上的绝对路径，由调用方（Kotlin）现取现传。
    envir: Option<EnvirSpec>,
    /// 这一轮的系统提示词。**已经在库里存过的那种不算**——这条是刚组装出来的，
    /// 所以占位符替换在这里做（D176）。
    system: Option<String>,
    /// 可被调用的子助手名单（D176）。空 = 没有，占位符替换成一句人话。
    sub_agents: Vec<SubAgentEntry>,
    /// 同一份名单的完整形状（D645）：带会话模式与模型覆盖，宿主靠它派遣。
    sub_agent_specs: Vec<crate::subagent::SubAgentSpec>,
    /// 随包的预设原文（D178 / 0.14t）。平台侧从 APK 的 `assets/presets/` 读出来。
    /// 空 = 这一轮不注入任何预设（老客户端、或者还没接线）。
    presets: Vec<nmoi_core::preset::AssetPreset>,
    /// 模型编辑页「高级」里的自定义 Header（D201 第四片）。鉴权头仍由核心拼，
    /// 这里只加**额外的**那些；保留字（host / content-length 之类）在解析处就拒。
    headers: Vec<(String, String)>,
    /// 模型级的 body 覆盖：一个 JSON 对象，排在软件默认值之后、屏蔽之前
    /// （`build_body` 里那条顺序）。几把"改了就没法解析"的键在解析处拒掉。
    body: Option<Value>,
    /// 推理方言：思考这一档注到哪个字段族。`None` = 按供应商类型推（老行为）。
    thinking_field: Option<ThinkingField>,
    /// 这个模型接受的档位。空 = 没数据（不限制）——**不要**拿空表当成"一档都不支持"。
    thinking_efforts: Vec<ThinkingEffort>,
    /// 能不能显式关闭思考。`None` = 不知道（沿用老行为：可以）。
    thinking_allow_disable: Option<bool>,
    /// 助手页没指定档位（`auto`）时用这一档。
    thinking_default: Option<ThinkingEffort>,
    /// 这一轮托管令牌（D543）：界面在发之前生成、发进盘、原样回传。
    ///
    /// core 只是**带过去再带回来**——它不解释这个值，也不存它。
    /// 为什么要带：同一会话前后两轮各自清各自的 in-flight 标记，先结束的那一轮
    /// 不能把后一轮的清掉。空串 = 这一轮不是托管发的。
    watch_token: String,
    /// 这一轮是**程序替用户发的**（D546）：托管或定时任务。
    ///
    /// 与 `watch_token` 分开：那个是崩溃对账用的令牌（只有托管那一支有），
    /// 这个是**来源标记**——定时任务也要置它，而它没有令牌。
    programmatic_user: bool,
    /// 这次发送的请求 id（D632）：界面生成，core 落用户消息时记下来，
    /// 失败之后按它查"这一轮那句话落库没有"。空 = 调用方没给。
    request_id: String,
    /// 代码托管平台的凭据（D549）：`[{forge, token, allow_write}]`。
    ///
    /// **令牌明文在这里出现一次**——这是它从 Keystore 解出来之后的唯一落脚点，
    /// 紧接着就被包进 `SecretHandle`，`TurnInput` 里存的是包好的那一份。
    /// 空表 = 这一轮没配任何一家。
    forge_credentials: Vec<nmoi_core::forge::ForgeCredential>,
    /// 每一档的整段 JSON 覆盖（D540）：`{"off":{…},"none":{…},"high":{…}}`。
    ///
    /// 键是档位的 wire 值；值是**并进请求体**的一段 JSON（在常规字段之后叠）。
    /// 空表 = 一个都没配。
    thinking_tiers: std::collections::BTreeMap<String, Value>,
}

/// 解析 `envir`（D172）。**五个字段缺一不可**：少一个就是一条拼不起来的命令行，
/// 与其让它在 proot 那边变成一个看不懂的报错，不如在这里点名。
pub(crate) fn parse_envir(root: &Value) -> FfiResult<Option<EnvirSpec>> {
    let Some(value) = field(root, "envir") else {
        return Ok(None);
    };
    if !value.is_object() {
        return Err(bad(
            "envir",
            "必须是对象（proot / loader / lib_dir / rootfs / tmp）",
        ));
    }
    let mut paths = Vec::with_capacity(5);
    for name in ["proot", "loader", "lib_dir", "rootfs", "tmp"] {
        paths.push(PathBuf::from(envir_path(value, name)?));
    }
    // `resolv` 是**可选**的（D173）：设备当前没有 DNS 时调用方就不给，
    // 这时容器照跑，只是解析不出域名。给了就得是个非空字符串——空串会让 proot
    // 收到 `-b :/etc/resolv.conf`，报错信息里看不出是谁的问题。
    let resolv = match value.get("resolv") {
        None | Some(Value::Null) => None,
        Some(_) => Some(PathBuf::from(envir_path(value, "resolv")?)),
    };
    // 会话自己的 `/chat`（D234）：同样是可选的。给了 `chat` 才看 `chat_images`——
    // 没有 `/chat` 的话，`/chat/images` 这条绑定在 guest 里没有落脚点。
    let chat = match value.get("chat") {
        None | Some(Value::Null) => None,
        Some(_) => Some(PathBuf::from(envir_path(value, "chat")?)),
    };
    let chat_images = match value.get("chat_images") {
        None | Some(Value::Null) => None,
        Some(_) if chat.is_none() => None,
        Some(_) => Some(PathBuf::from(envir_path(value, "chat_images")?)),
    };
    // 会话自己的 `/tmp`（D294）：可选。给了才绑——没给时容器用 rootfs 自己那份，
    // 与文件工具的 `/tmp` 就不是同一份了（老版本发上来的配置正是这种）。
    let session_tmp = match value.get("session_tmp") {
        None | Some(Value::Null) => None,
        Some(_) => Some(PathBuf::from(envir_path(value, "session_tmp")?)),
    };
    // 归档（D317）：可选。给了才绑 `/archive`——标记行里那个路径要在容器里读得到。
    let archive = match value.get("archive") {
        None | Some(Value::Null) => None,
        Some(_) => Some(PathBuf::from(envir_path(value, "archive")?)),
    };
    Ok(Some(EnvirSpec {
        proot: paths[0].clone(),
        loader: paths[1].clone(),
        lib_dir: paths[2].clone(),
        rootfs: paths[3].clone(),
        tmp: paths[4].clone(),
        resolv,
        chat,
        chat_images,
        session_tmp,
        archive,
    }))
}

/// `envir` 里的一个路径。**报错带上前缀**（`envir.loader`）：
/// 只说 `loader` 的话，日志里看不出是顶层字段还是这一块里的。
fn envir_path(parent: &Value, name: &str) -> FfiResult<String> {
    match parent.get(name) {
        Some(Value::String(text)) if !text.trim().is_empty() => Ok(text.clone()),
        Some(Value::String(_)) => Err(bad(&format!("envir.{name}"), "不能是空字符串")),
        Some(_) => Err(bad(&format!("envir.{name}"), "必须是字符串")),
        None => Err(bad(&format!("envir.{name}"), "是必填的")),
    }
}

fn bad(field: &str, expected: &str) -> FfiError {
    FfiError::new("bad_argument", format!("配置字段 `{field}` {expected}"))
}

fn field<'a>(root: &'a Value, key: &str) -> Option<&'a Value> {
    root.get(key).filter(|value| !value.is_null())
}

fn required_str(root: &Value, field_name: &str) -> FfiResult<String> {
    match field(root, field_name) {
        Some(Value::String(text)) => Ok(text.clone()),
        Some(_) => Err(bad(field_name, "必须是字符串")),
        None => Err(bad(field_name, "是必填的")),
    }
}

fn optional_str(root: &Value, field_name: &str) -> FfiResult<Option<String>> {
    match field(root, field_name) {
        Some(Value::String(text)) => Ok(Some(text.clone())),
        Some(_) => Err(bad(field_name, "必须是字符串")),
        None => Ok(None),
    }
}

/// 必填的非负整数。缺了就说"是必填的"，类型不对就说"必须是非负整数"——
/// 两种错分开报，调用方才知道是漏传了还是传错了。
fn required_u64(root: &Value, field_name: &str) -> FfiResult<u64> {
    optional_u64(root, field_name)?.ok_or_else(|| bad(field_name, "是必填的"))
}

fn optional_u64(root: &Value, field_name: &str) -> FfiResult<Option<u64>> {
    match field(root, field_name) {
        Some(Value::Number(number)) => number
            .as_u64()
            .map(Some)
            .ok_or_else(|| bad(field_name, "必须是非负整数")),
        Some(_) => Err(bad(field_name, "必须是非负整数")),
        None => Ok(None),
    }
}

fn optional_i64(root: &Value, field_name: &str) -> FfiResult<Option<i64>> {
    match field(root, field_name) {
        Some(Value::Number(number)) => number
            .as_i64()
            .map(Some)
            .ok_or_else(|| bad(field_name, "必须是整数")),
        Some(_) => Err(bad(field_name, "必须是整数")),
        None => Ok(None),
    }
}

/// 内容形态阈值（D275）：`router: {small, large, huge, head, tail}`。
///
/// 三个阈值必须**递增**（小 < 大 < 超大）：不递增的话后面两条规则永远轮不到，
/// 而界面上看不出这件事——所以这里直接夹平，并在文档里写清。
fn parse_router(root: &Value) -> FfiResult<nmoi_core::router::RouterConfig> {
    use nmoi_core::router::RouterConfig;
    let mut config = RouterConfig::default();
    let Some(value) = field(root, "router") else {
        return Ok(config);
    };
    if !value.is_object() {
        return Err(bad("router", "必须是对象"));
    }
    if let Some(v) = optional_u64(value, "small")? {
        config.small_threshold = v as u32;
    }
    if let Some(v) = optional_u64(value, "large")? {
        config.large_threshold = v as u32;
    }
    if let Some(v) = optional_u64(value, "huge")? {
        config.huge_threshold = v as u32;
    }
    if let Some(v) = optional_u64(value, "head")? {
        config.truncate_head = v as u32;
    }
    if let Some(v) = optional_u64(value, "tail")? {
        config.truncate_tail = v as u32;
    }
    config.large_threshold = config.large_threshold.max(config.small_threshold);
    config.huge_threshold = config.huge_threshold.max(config.large_threshold);
    Ok(config)
}

/// 0–1 的百分比（D274）：两条压缩线用它。超出范围夹住，NaN 当没给。
fn optional_f64(root: &Value, field_name: &str) -> FfiResult<Option<f64>> {
    match field(root, field_name) {
        Some(Value::Number(number)) => match number.as_f64() {
            Some(value) if value.is_finite() => Ok(Some(value.clamp(0.0, 1.0))),
            _ => Err(bad(field_name, "必须是数字")),
        },
        Some(_) => Err(bad(field_name, "必须是数字")),
        None => Ok(None),
    }
}

fn optional_f32(root: &Value, field_name: &str) -> FfiResult<Option<f32>> {
    match field(root, field_name) {
        Some(Value::Number(number)) => number
            .as_f64()
            .map(|value| Some(value as f32))
            .ok_or_else(|| bad(field_name, "必须是数字")),
        Some(_) => Err(bad(field_name, "必须是数字")),
        None => Ok(None),
    }
}

fn optional_bool(root: &Value, field_name: &str) -> FfiResult<Option<bool>> {
    match field(root, field_name) {
        Some(Value::Bool(value)) => Ok(Some(*value)),
        Some(_) => Err(bad(field_name, "必须是布尔值")),
        None => Ok(None),
    }
}

pub(crate) fn parse_provider_kind(text: &str) -> FfiResult<ProviderKind> {
    match text {
        "openai_compatible" => Ok(ProviderKind::OpenAiCompatible),
        "openai_responses" => Ok(ProviderKind::OpenAiResponses),
        "anthropic" => Ok(ProviderKind::Anthropic),
        "gemini" => Ok(ProviderKind::Gemini),
        "vertex" => Ok(ProviderKind::Vertex),
        other => Err(bad(
            "provider.kind",
            &format!(
                "只能是 openai_compatible / openai_responses / anthropic / gemini / vertex，收到 `{other}`"
            ),
        )),
    }
}

fn parse_config(text: &str) -> FfiResult<TurnInput> {
    let root: Value = serde_json::from_str(text)
        .map_err(|error| FfiError::new("bad_argument", format!("配置不是合法 JSON：{error}")))?;
    if !root.is_object() {
        return Err(bad("config", "必须是一个 JSON 对象"));
    }

    let storage = optional_u64(&root, "storage")?.ok_or_else(|| bad("storage", "是必填的"))?;
    let session_text = required_str(&root, "session")?;
    let session = session_text
        .parse::<SessionId>()
        .map_err(|error| FfiError::new("id", format!("session 不合法：{error}")))?;

    let provider = field(&root, "provider").ok_or_else(|| bad("provider", "是必填的"))?;
    if !provider.is_object() {
        return Err(bad("provider", "必须是对象"));
    }
    let provider_id = optional_str(provider, "id")?.unwrap_or_else(|| "ffi".to_string());
    let kind_text = required_str(provider, "kind")?;
    let provider_kind = parse_provider_kind(&kind_text)?;
    let base_url = required_str(provider, "base_url")?;
    let api_path = optional_str(provider, "api_path")?;
    let project = optional_str(provider, "project")?;
    let region = optional_str(provider, "region")?;
    let api_key = optional_str(provider, "api_key")?;

    let model = required_str(&root, "model")?;
    // `user_text` 只有 `turn_run` 需要（重试/续话走 `up_to`，不发新消息）。
    // 以前这里一律必填，于是"重试"在真机上永远是
    // `bad_argument：配置字段 user_text 是必填的`——两条 FFI 共用一份解析的代价。
    let user_text = optional_str(&root, "user_text")?.unwrap_or_default();
    let now_ms = optional_i64(&root, "now_ms")?.unwrap_or(0);

    // 0 = 不限制（D245）。以前这里把 0 当非法值、默认 12——那个 12 是早期拍的安全阀，
    // 撞上会把话截断。真正的边界是绝对线（`budget`）与取消。
    let max_rounds = optional_u64(&root, "max_rounds")?.unwrap_or(0);

    let mut suggest_line = None;
    let mut absolute_line = None;
    let budget = match field(&root, "budget") {
        None => None,
        Some(value) => {
            if !value.is_object() {
                return Err(bad("budget", "必须是对象"));
            }
            let window =
                optional_u64(value, "window")?.ok_or_else(|| bad("budget.window", "是必填的"))?;
            let reserve = optional_u64(value, "reserve_output")?.unwrap_or(0);
            // 两条线（D274）：`0.45` / `0.55` 这种百分比。给了才覆盖默认值——
            // 没给就还是 core 的默认，旧调用方一个字都不用改。
            suggest_line = optional_f64(value, "suggest")?.filter(|v| *v > 0.0);
            absolute_line = optional_f64(value, "absolute")?.filter(|v| *v > 0.0);
            Some(Budget::new(window, window, reserve))
        }
    };

    // 系统提示词与子助手名单（D176）。**占位符替换放在这里解析完就做**：
    // 组装请求时只剩下"拿去用"，不再有一处能改它的地方。
    let system = optional_str(&root, "system")?.filter(|text| !text.trim().is_empty());
    let sub_agent_specs = crate::subagent::parse_sub_agents(&root)?;
    let sub_agents: Vec<SubAgentEntry> = sub_agent_specs
        .iter()
        .map(|spec| spec.entry.clone())
        .collect();
    // 预设有自己那一份解析（`preset::parse_assets`）：形状不对要能点名是哪一份。
    let presets = match optional_str(&root, "presets")? {
        Some(text) if !text.trim().is_empty() => crate::preset::parse_assets(&text)?,
        _ => Vec::new(),
    };

    Ok(TurnInput {
        storage,
        session,
        workspace: optional_u64(&root, "workspace")?.filter(|id| *id != 0),
        read_only: optional_bool(&root, "read_only_workspace")?.unwrap_or(false),
        provider_id,
        provider_kind,
        base_url,
        api_path,
        project,
        region,
        api_key,
        model,
        user_text,
        now_ms,
        max_rounds: max_rounds as u32,
        media_limits: nmoi_core::images::MediaLimits::of(
            optional_u64(&root, "image_limit")?.unwrap_or(0) as u32,
            optional_u64(&root, "video_limit")?.unwrap_or(0) as u32,
            optional_u64(&root, "audio_limit")?.unwrap_or(0) as u32,
            optional_u64(&root, "document_limit")?.unwrap_or(0) as u32,
        ),
        image_mode: nmoi_core::agent::ImageMode::parse(
            &optional_str(&root, "image_mode")?.unwrap_or_default(),
        ),
        image_temp_limit: optional_u64(&root, "image_temp_limit")?.unwrap_or(0) as u32,
        media_total_mb: optional_u64(&root, "media_total_mb")?.unwrap_or(0) as u32,
        block_unrelated_sessions: optional_bool(&root, "block_unrelated_sessions")?.unwrap_or(true),
        remote_images: optional_bool(&root, "remote_images")?.unwrap_or(false),
        tool_notes: optional_bool(&root, "tool_notes")?.unwrap_or(false),
        replay_encrypted: optional_bool(&root, "replay_encrypted")?.unwrap_or(true),
        send_history_reasoning: optional_bool(&root, "send_history_reasoning")?.unwrap_or(true),
        context_mode: nmoi_core::message::ContextMode::parse(
            &optional_str(&root, "context_mode")?.unwrap_or_default(),
        ),
        // 世界书：解析失败**点名报错**，不静默跳过——用户会以为设定生效了。
        // 多册（`{"books":[…]}`）与老的单册在这里都收；多册只合并启用册的条目。
        lorebook: match optional_str(&root, "lorebook")? {
            Some(text) if !text.trim().is_empty() => Some(
                nmoi_core::lorebook::Library::import(&text)
                    .map_err(|error| bad("lorebook", &error.to_string()))?
                    .merged(),
            ),
            _ => None,
        },
        annotations: match optional_str(&root, "annotations")? {
            Some(text) if !text.trim().is_empty() => Some(
                serde_json::from_str(&text)
                    .map_err(|error| bad("annotations", &format!("读不出来：{error}")))?,
            ),
            _ => None,
        },
        user_time_suffix: optional_str(&root, "user_time_suffix")?
            .filter(|text| !text.trim().is_empty()),
        // 预设对话信息（D640）：字符串（数组的 JSON）或直接数组都收；坏字段点名。
        preset_messages: match root.get("preset_messages") {
            None | Some(Value::Null) => None,
            Some(Value::String(text)) if text.trim().is_empty() => None,
            Some(Value::String(text)) => Some(
                nmoi_core::preset_messages::PresetMessages::from_json(text)
                    .map_err(|error| bad("preset_messages", &error))?,
            ),
            Some(value) if value.is_array() => Some(
                nmoi_core::preset_messages::PresetMessages::from_value(value)
                    .map_err(|error| bad("preset_messages", &error))?,
            ),
            Some(_) => return Err(bad("preset_messages", "要是数组或数组的 JSON 字符串")),
        },
        router: parse_router(&root)?,
        summary: parse_summary(&root)?,
        max_tokens: optional_u64(&root, "max_tokens")?.map(|value| value as u32),
        temperature: optional_f32(&root, "temperature")?,
        budget,
        suggest_line,
        absolute_line,
        avg_per_turn: optional_u64(&root, "avg_per_turn")?,
        native_shell: optional_bool(&root, "native_shell")?.unwrap_or(false),
        cross_session: optional_bool(&root, "cross_session")?.unwrap_or(false),
        shell_ask: optional_bool(&root, "shell_ask")?.unwrap_or(true),
        shell_blacklist: optional_bool(&root, "shell_blacklist")?.unwrap_or(true),
        shell_off_groups: parse_str_list(&root, "shell_off_groups")?,
        shell_extra: parse_str_list(&root, "shell_extra")?,
        sing: optional_bool(&root, "sing")?.unwrap_or(false),
        voice: parse_voice(&root)?,
        tools_off: parse_str_list(&root, "tools_off")?,
        supports_tools: optional_bool(&root, "supports_tools")?,
        builtin_tools: optional_bool(&root, "builtin_tools")?.unwrap_or(false),
        skills_root: match root.get("skills_root") {
            None | Some(Value::Null) => None,
            Some(_) => Some(PathBuf::from(envir_path(&root, "skills_root")?)),
        },
        thinking: optional_str(&root, "thinking")?.filter(|text| !text.trim().is_empty()),
        speed: optional_str(&root, "speed")?.filter(|text| !text.trim().is_empty()),
        envir: parse_envir(&root)?,
        system,
        sub_agents,
        sub_agent_specs,
        presets,
        headers: parse_headers(&root)?,
        body: parse_body(&root)?,
        thinking_field: parse_thinking_field(&root)?,
        thinking_efforts: parse_thinking_efforts(&root)?,
        thinking_allow_disable: optional_bool(&root, "thinking_allow_disable")?,
        thinking_default: parse_thinking_default(&root)?,
        thinking_tiers: parse_thinking_tiers(&root)?,
        watch_token: optional_str(&root, "watch_token")?.unwrap_or_default(),
        // 代码托管凭据（D549）：解出来之后立刻包进 `SecretHandle`。
        forge_credentials: parse_forge(&root)?,
        // 来源标记（D546）：没传就是 `false`（普通用户消息）。
        programmatic_user: root
            .get("programmatic_user")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        // 请求 id（D632）：没传就是空串（测试、老客户端）。
        request_id: optional_str(&root, "request_id")?.unwrap_or_default(),
    })
}

/// 自定义 Header（D201 第四片）：`[{"name":"X-Foo","value":"bar"}]`。
///
/// 三条界限都在这个解析里定死：
/// - **保留字不许覆盖**：`host` / `content-length` / `content-type` / `accept` 这些是核心
///   自己拼的，让用户改等于让他把协议改坏（症状是"上游回了一段读不懂的话"）。
/// - **名字里不许有冒号/空格/换行**：那是头部注入的形状，不是"用户手滑"。
/// - **值里不许有换行**：同上。
fn parse_headers(root: &Value) -> FfiResult<Vec<(String, String)>> {
    let Some(value) = field(root, "headers") else {
        return Ok(Vec::new());
    };
    let Some(items) = value.as_array() else {
        return Err(bad("headers", "必须是数组"));
    };
    if items.len() > 32 {
        return Err(bad("headers", "最多 32 条：再多就该查是不是填错了"));
    }
    let mut out: Vec<(String, String)> = Vec::with_capacity(items.len());
    for (index, item) in items.iter().enumerate() {
        if !item.is_object() {
            return Err(bad(&format!("headers[{index}]"), "必须是对象"));
        }
        let name = optional_str(item, "name")?
            .unwrap_or_default()
            .trim()
            .to_string();
        // 空名 = 用户点了「添加一行」还没填。**忽略，不报错**：那不是配置错误，
        // 是他正在打字（保存时界面已经拦过一次，这里只是兜底）。
        if name.is_empty() {
            continue;
        }
        let name_field = format!("headers[{index}].name");
        if name.contains(':') || name.contains(' ') || name.contains('\n') || name.contains('\r') {
            return Err(bad(&name_field, "里不能有冒号、空格或换行"));
        }
        if name.len() > 64 {
            return Err(bad(&name_field, "太长了（上限 64）"));
        }
        let lower = name.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "host"
                | "content-length"
                | "content-type"
                | "accept"
                | "transfer-encoding"
                | "connection"
        ) {
            return Err(bad(
                &name_field,
                &format!("`{name}` 由核心自己写，自定义 Header 不能覆盖它"),
            ));
        }
        if out
            .iter()
            .any(|(existing, _)| existing.eq_ignore_ascii_case(&name))
        {
            return Err(bad(&name_field, &format!("`{name}` 重复了")));
        }
        let header_value = optional_str(item, "value")?.unwrap_or_default();
        if header_value.contains('\n') || header_value.contains('\r') {
            return Err(bad(&format!("headers[{index}].value"), "里不能有换行"));
        }
        out.push((name, header_value));
    }
    Ok(out)
}

/// 模型级 body 覆盖（D201 第四片）：一个 JSON 对象。
///
/// 四把键由核心写，这里拒掉：`messages`（内容是会话）、`model`（内容是模型 id）、
/// `stream`（核心按这次调用的方式定，改成 `false` 会让流式解析拿到一整个 JSON）、
/// `tools`（声明表来自这一轮的工具门控）。放开任何一把，症状都是"请求发出去了、
/// 回的东西对不上"，而原因离现场很远。
fn parse_body(root: &Value) -> FfiResult<Option<Value>> {
    let Some(text) = optional_str(root, "body")?.filter(|text| !text.trim().is_empty()) else {
        return Ok(None);
    };
    let value: Value = serde_json::from_str(&text)
        .map_err(|error| bad("body", &format!("不是合法 JSON：{error}")))?;
    let Some(object) = value.as_object() else {
        return Err(bad("body", "必须是一个 JSON 对象"));
    };
    for key in ["messages", "model", "stream", "tools"] {
        if object.contains_key(key) {
            return Err(bad("body", &format!("`{key}` 由核心写，不能在这里覆盖")));
        }
    }
    Ok(Some(value))
}

/// 推理方言（D201 第四片）：`thinking` 这一档注到哪个字段族上。
///
/// wire 名与 `ThinkingField` 的 serde 序列化结果逐字一致（`open_ai_effort` 不是
/// `openai_effort`）——两份名字漂移的话，这里会静默落回"按供应商类型推"。
fn parse_thinking_field(root: &Value) -> FfiResult<Option<ThinkingField>> {
    let Some(text) = optional_str(root, "thinking_field")?.filter(|text| !text.trim().is_empty())
    else {
        return Ok(None);
    };
    let normalized = text.trim().to_ascii_lowercase();
    let field = match normalized.as_str() {
        "none" => ThinkingField::None,
        "open_ai_effort" => ThinkingField::OpenAiEffort,
        "responses_reasoning" => ThinkingField::ResponsesReasoning,
        "anthropic_effort" => ThinkingField::AnthropicEffort,
        "anthropic_thinking" => ThinkingField::AnthropicThinking,
        "gemini_thinking_config" => ThinkingField::GeminiThinkingConfig,
        // D540：方言选成自定义时，这一档的字段**完全由 `thinking_tiers` 决定**。
        // 单看 `ThinkingField::Custom` 的 `apply` 是空操作——真正的活由 tier 干。
        "custom" => ThinkingField::Custom,
        other => {
            return Err(bad(
                "thinking_field",
                &format!(
                    "只能是 none / open_ai_effort / responses_reasoning / anthropic_effort / \
                     anthropic_thinking / gemini_thinking_config / custom，收到 `{other}`"
                ),
            ))
        }
    };
    Ok(Some(field))
}

/// 这个模型支持的档位。空数组 = **没数据**（不限制），不是"一档都不支持"。
/// 每一档的整段 JSON 覆盖（D540）：`{"none":{…},"high":{…}}`。
///
/// 三条界限都在这里定死：
///
/// - **必须是对象**：值不是对象的整条不认，点名报错——静默丢掉的话，用户配了没生效
///   而界面上看不出区别（那一档照样按常规字段发，看起来"能用"，只是少了他要的那半个）。
/// - **键必须认得出**：`off` / `auto` 之外必须是 `ThinkingEffort::parse` 认得的档位。
///   拼错的键（`hgih`）留在表里永远匹配不上，属于最难查的一类。
/// - **空对象等于没配**：用户把输入框清空是"不要这一段"，不是"要发一个空对象"。
fn parse_thinking_tiers(root: &Value) -> FfiResult<std::collections::BTreeMap<String, Value>> {
    let mut out = std::collections::BTreeMap::new();
    let Some(value) = field(root, "thinking_tiers") else {
        return Ok(out);
    };
    if value.is_null() {
        return Ok(out);
    }
    let Some(rows) = value.as_object() else {
        return Err(bad("thinking_tiers", "必须是对象：{ 档位: JSON }"));
    };
    for (key, body) in rows {
        let key = key.trim().to_ascii_lowercase();
        if key != "off" && key != "auto" && ThinkingEffort::parse(&key).is_none() {
            return Err(bad(
                "thinking_tiers",
                &format!(
                    "键 `{key}` 认不出：只能是 off / auto / none / minimal / low / medium / high / xhigh / max / ultra"
                ),
            ));
        }
        let Some(object) = body.as_object() else {
            return Err(bad(
                &format!("thinking_tiers.{key}"),
                "必须是一个 JSON 对象（这一段会被并进请求体）",
            ));
        };
        if object.is_empty() {
            continue;
        }
        out.insert(key, body.clone());
    }
    Ok(out)
}

fn parse_thinking_efforts(root: &Value) -> FfiResult<Vec<ThinkingEffort>> {
    let Some(value) = field(root, "thinking_efforts") else {
        return Ok(Vec::new());
    };
    let Some(items) = value.as_array() else {
        return Err(bad("thinking_efforts", "必须是数组"));
    };
    let mut out: Vec<ThinkingEffort> = Vec::with_capacity(items.len());
    for (index, item) in items.iter().enumerate() {
        let Some(text) = item.as_str() else {
            return Err(bad(&format!("thinking_efforts[{index}]"), "必须是字符串"));
        };
        let effort = ThinkingEffort::parse(text).ok_or_else(|| {
            bad(
                &format!("thinking_efforts[{index}]"),
                &format!(
                    "只能是 none / minimal / low / medium / high / xhigh / max / ultra，收到 `{text}`"
                ),
            )
        })?;
        if !out.contains(&effort) {
            out.push(effort);
        }
    }
    Ok(out)
}

/// 助手页没指定档位时用的那一档。
fn parse_thinking_default(root: &Value) -> FfiResult<Option<ThinkingEffort>> {
    let Some(text) = optional_str(root, "thinking_default")?.filter(|text| !text.trim().is_empty())
    else {
        return Ok(None);
    };
    ThinkingEffort::parse(&text).map(Some).ok_or_else(|| {
        bad(
            "thinking_default",
            &format!("只能是 minimal / low / medium / high / xhigh / max，收到 `{text}`"),
        )
    })
}

/// 这一轮的供应商配置：把「模型编辑页」里那三样接进来（D201 第四片）。
///
/// 位置固定在这里而不是散在两个入口里：`turn_run` 与 `turn_regen` 各拼一遍的话，
/// 迟早一边加了 header、另一边忘了——而症状是"重试时行为不一样"，最难查。
/// 这一轮带的图片（D208）：`[{"mime":"image/png","data":"<base64>"}]`。
///
/// 在这里把能挡的都挡掉（不是图片、base64 坏了、太大、太多）：等上游 400 的时候，
/// 用户看到的是"请求失败"，而真正的原因是他选了一张 HEIC。
fn parse_images(text: &str) -> FfiResult<Vec<nmoi_core::message::ImagePart>> {
    let root: Value = serde_json::from_str(text)
        .map_err(|error| FfiError::new("bad_argument", format!("配置不是合法 JSON: {error}")))?;
    // 两个键都读：`images` 是老的（发消息带图），`audio` 是听觉覆盖新加的。
    // 落到同一条 `request.images` 上——它们本来就是"不通过正文传的附件"同一簇，
    // 块形状由 `kind` 决定（`runtime::media_block`）。
    let mut out = Vec::new();
    for key in ["images", "audio"] {
        let Some(list) = root.get(key) else {
            continue;
        };
        let list = list
            .as_array()
            .ok_or_else(|| FfiError::new("bad_argument", format!("`{key}` 必须是数组")))?;
        for item in list {
            let mime = item.get("mime").and_then(Value::as_str).ok_or_else(|| {
                FfiError::new("bad_argument", format!("`{key}` 里有附件缺 `mime`"))
            })?;
            if !supported_media(mime) {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("`{key}` 里的 mime 不在支持范围（image/* / video/* / audio/* / application/pdf）：{mime}"),
                ));
            }
            let data = item.get("data").and_then(Value::as_str).ok_or_else(|| {
                FfiError::new("bad_argument", format!("`{key}` 里有附件缺 `data`"))
            })?;
            let bytes = nmoi_core::base64::decode(data).ok_or_else(|| {
                FfiError::new("bad_argument", format!("`{key}` 里有一份 base64 解不开"))
            })?;
            if bytes.is_empty() {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("`{key}` 里有一个空附件"),
                ));
            }
            if bytes.len() > nmoi_storage::repo::MAX_ATTACHMENT_BYTES {
                return Err(FfiError::new(
                    "bad_argument",
                    format!(
                        "`{key}` 里有一份 {} 字节，超过上限 {}",
                        bytes.len(),
                        nmoi_storage::repo::MAX_ATTACHMENT_BYTES
                    ),
                ));
            }
            let name = item
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .to_string();
            out.push(nmoi_core::message::ImagePart::new(mime, data).named(name));
        }
    }
    // 一轮最多 4 个：三家端点的单请求上限最弱是 Anthropic 的 100 张，
    // 但那是图；视频/音频按"每条消息 4 个"卡住更省事，也够用。
    if out.len() > 4 {
        return Err(FfiError::new(
            "bad_argument",
            format!("一条消息最多带 4 个附件，给了 {}", out.len()),
        ));
    }
    Ok(out)
}

/// 能进请求体当"其他模态"的几种：图片、视频、音频、PDF。
/// 其余（文本、压缩包、office 文档）走文件芯片那条路（D337），不进这里。
fn supported_media(mime: &str) -> bool {
    let lowered = mime.trim().to_ascii_lowercase();
    lowered.starts_with("image/")
        || lowered.starts_with("video/")
        || lowered.starts_with("audio/")
        || lowered == "application/pdf"
}

/// 这一轮带的文件（D337）：`[{"name":"报告.md","mime":"text/markdown","data":"<base64>"}]`。
///
/// 在这一层挡掉的是"界面能拦住但 native 不能假设"的那几样：名字为空、base64 坏了、
/// 太大、太多。mime 允许空（有些文件选择器给不出类型），那时按 `application/octet-stream` 存。
fn parse_files(text: &str) -> FfiResult<Vec<nmoi_core::message::FilePart>> {
    let root: Value = serde_json::from_str(text)
        .map_err(|error| FfiError::new("bad_argument", format!("配置不是合法 JSON: {error}")))?;
    let Some(list) = root.get("files") else {
        return Ok(Vec::new());
    };
    let list = list
        .as_array()
        .ok_or_else(|| FfiError::new("bad_argument", "`files` 必须是数组"))?;
    if list.len() > 4 {
        return Err(FfiError::new(
            "bad_argument",
            format!("一轮最多带 4 个文件，给了 {} 个", list.len()),
        ));
    }
    let mut out = Vec::with_capacity(list.len());
    for (index, item) in list.iter().enumerate() {
        let name = item
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .ok_or_else(|| {
                FfiError::new(
                    "bad_argument",
                    format!("第 {index} 个文件缺 `name`（或它是空的）"),
                )
            })?;
        if name.chars().count() > 200 {
            return Err(FfiError::new(
                "bad_argument",
                format!("第 {index} 个文件的名字太长（超过 200 字）：{name}"),
            ));
        }
        let mime = item
            .get("mime")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|mime| !mime.is_empty())
            .unwrap_or("application/octet-stream");
        let data = item
            .get("data")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", format!("第 {index} 个文件缺 `data`")))?;
        let bytes = nmoi_core::base64::decode(data).ok_or_else(|| {
            FfiError::new(
                "bad_argument",
                format!("第 {index} 个文件（{name}）的 base64 解不开"),
            )
        })?;
        if bytes.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                format!("第 {index} 个文件（{name}）是空的"),
            ));
        }
        if bytes.len() > nmoi_storage::repo::MAX_FILE_BYTES {
            return Err(FfiError::new(
                "bad_argument",
                format!(
                    "第 {index} 个文件（{name}）{} 字节，超过上限 {}",
                    bytes.len(),
                    nmoi_storage::repo::MAX_FILE_BYTES
                ),
            ));
        }
        out.push(nmoi_core::message::FilePart {
            name: name.to_string(),
            mime: mime.to_string(),
            data: data.to_string(),
        });
    }
    Ok(out)
}

fn provider_config(input: &TurnInput) -> ProviderConfig {
    let mut provider =
        ProviderConfig::new(&input.provider_id, input.provider_kind, &input.base_url);
    provider.api_path = input.api_path.clone();
    provider.project = input.project.clone();
    provider.region = input.region.clone();
    if !input.headers.is_empty() {
        provider.extra_headers = input.headers.clone();
    }
    if let Some(body) = input.body.as_ref() {
        provider.overrides.model = Some(body.clone());
    }
    // D538：DeepSeek 系带 tools 时，末尾那条 assistant 必须带 `reasoning_content`
    // （空串也算数）。模型目录里有这一位，但界面从来不会把能力位递进来——
    // 这一层按模型名补上，否则真机上一开工具就 400。
    if matches!(input.provider_kind, ProviderKind::OpenAiCompatible)
        && input.model.to_ascii_lowercase().contains("deepseek")
    {
        provider.capabilities.reasoning_content_required = true;
    }
    provider
}

/// 思考强度（D162）。`auto` = **不注任何字段**，让模型自己决定。
///
/// 字段族由 `default_thinking_field` 按 (provider, 模型风味) 选：OpenAI 系是 `reasoning_effort`，
/// Anthropic / Gemini 是预算式字段。所以这里只填 `effort`，不自己拼 JSON——
/// 拼错一个键，模型会当没看见，用户看到的是"我选了 max 它没反应"。
fn apply_thinking(request: ChatRequest, input: &TurnInput) -> FfiResult<ChatRequest> {
    use nmoi_core::config::{default_thinking_field, ModelFlavor, ThinkingContext};
    use nmoi_core::provider::ThinkingSetting;

    // 档位的来源有两处，优先级写死在这里：**助手页这一次要的** > 模型编辑页的「默认级别」>
    // 什么都不注。`auto` 等于"助手没说"，所以它也落到默认级别上。
    let requested = input
        .thinking
        .as_deref()
        .map(str::trim)
        .filter(|text| !text.is_empty() && !text.eq_ignore_ascii_case("auto"));
    let level = match requested {
        Some(level) => level.to_ascii_lowercase(),
        None => match input.thinking_default {
            Some(effort) => effort.as_str().to_string(),
            None => return Ok(request),
        },
    };

    if level == "off" {
        // 「允许关闭」明确是 `false` 时才拦：`None`（不知道）沿用老行为，否则老配置
        // 会突然发不出去——那不是"更严谨"，是"没打招呼就改了规矩"。
        if input.thinking_allow_disable == Some(false) {
            return Err(FfiError::new(
                "bad_argument",
                "这个模型不允许关闭思考（模型编辑页 → 推理 → 允许关闭 = 不能关）；\n请换一档，或把那一项改成「不知道 / 可以关」",
            ));
        }
        // 关掉 = 一个字段都不注（老行为，别改成 `type: disabled`：那在 OpenAI 兼容系是未知字段）。
        //
        // **除非用户在 `off` 那一格配了 JSON**（D540）：那正是"我知道这家怎么关"的表达，
        // 比如 DeepSeek 要 `{"thinking":{"type":"disabled"},"reasoning_effort":"none"}`。
        // 常规字段表达不了那个形状，只有这一格能。
        let setting = match input.thinking_tiers.get("off") {
            Some(tier) => ThinkingSetting {
                tier: Some(tier.clone()),
                ..ThinkingSetting::default()
            },
            None => ThinkingSetting::disabled(),
        };
        return Ok(request.thinking(setting));
    }

    let effort = ThinkingEffort::parse(&level).ok_or_else(|| {
        FfiError::new(
            "bad_argument",
            format!("thinking 只能是 auto / off / minimal / low / medium / high / xhigh / max / ultra，收到 `{level}`"),
        )
    })?;
    if !input.thinking_efforts.is_empty() && !input.thinking_efforts.contains(&effort) {
        let allowed = input
            .thinking_efforts
            .iter()
            .map(|effort| effort.as_str())
            .collect::<Vec<_>>()
            .join(" / ");
        return Err(FfiError::new(
            "bad_argument",
            format!("这个模型不支持 `{level}` 这一档；模型编辑页里勾的支持档位是 {allowed}",),
        ));
    }

    let field = match input.thinking_field {
        Some(field) => field,
        None => default_thinking_field(&ThinkingContext::new(
            input.provider_kind,
            ModelFlavor::Other,
        )),
    };
    // 这一档配了整段 JSON 就一起带上（D540）：它在常规字段之后叠，
    // 所以用户写的东西永远在最后。
    let tier = input.thinking_tiers.get(effort.as_str()).cloned();
    Ok(request.thinking(ThinkingSetting {
        field,
        effort: Some(effort),
        tier,
        ..ThinkingSetting::default()
    }))
}

/// 速度字段族（D402）：**按模型名判**，端口只决定字段写在哪。
///
/// 名字含 `gpt` → `service_tier`（挂在 Anthropic 端口上就什么都不写）；
/// 名字含 `claude` → `speed`；其余家族（DeepSeek / Gemini / Qwen…）→ `None`。
///
/// 为什么不再"OpenAI 兼容端口就给 service_tier"：中转上挂的多是别的家族，
/// 它们没有这个字段。按端口判，用户选了一档、对面不认，表现就是"选了没反应"。
fn speed_field_for(kind: ProviderKind, model: &str) -> SpeedField {
    let family = model.to_ascii_lowercase();
    if family.contains("claude") {
        return SpeedField::AnthropicSpeed;
    }
    if family.contains("gpt") {
        return match kind {
            ProviderKind::OpenAiCompatible | ProviderKind::OpenAiResponses => {
                SpeedField::ServiceTier
            }
            _ => SpeedField::None,
        };
    }
    SpeedField::None
}

/// 速度档位（D402 / D418）。空 / `auto` = 一个字段都不注（老行为）。
///
/// 判据：
/// 1. 档位不认识 → 报错点名（静默忽略等于"选了没反应"，而这是界面自己发错了）；
/// 2. 这个模型没有这根轴、或者档位在这个字段族上没有对应值 → **什么都不注，照常发**。
///    这两条都是"换了模型、旧设置还留着"的路径，不该让整轮请求失败。
fn apply_speed(request: ChatRequest, input: &TurnInput) -> FfiResult<ChatRequest> {
    let Some(raw) = input
        .speed
        .as_deref()
        .map(str::trim)
        .filter(|text| !text.is_empty() && !text.eq_ignore_ascii_case("auto"))
    else {
        return Ok(request);
    };
    let field = speed_field_for(input.provider_kind, &request.model);
    if field == SpeedField::None {
        return Ok(request);
    }
    let tier = SpeedTier::parse(raw).ok_or_else(|| {
        FfiError::new(
            "bad_argument",
            format!("speed 只能是 flex / standard / priority / ultrafast / fast，收到 `{raw}`"),
        )
    })?;
    let setting = SpeedSetting::new(field, tier);
    if setting.unsupported().is_some() {
        return Ok(request);
    }
    Ok(request.speed(setting))
}

fn parse_str_list(root: &Value, key: &str) -> Result<Vec<String>, crate::json::FfiError> {
    let Some(value) = root.get(key) else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let Some(items) = value.as_array() else {
        return Err(crate::json::FfiError::new(
            "bad_argument",
            format!("{key} 必须是字符串数组"),
        ));
    };
    let mut out = Vec::with_capacity(items.len());
    for item in items {
        match item.as_str() {
            Some(text) => out.push(text.to_string()),
            None => {
                return Err(crate::json::FfiError::new(
                    "bad_argument",
                    format!("{key} 里有一项不是字符串"),
                ))
            }
        }
    }
    Ok(out)
}

/// 代码托管凭据（D549）：`[{"forge":"github","token":"…","allow_write":true}]`。
///
/// **认不出的 forge 整条跳过**，不是报错：一家配坏了不该让另一家也不能用。
/// 但 `token` 为空的那一条也跳过——它进 core 只会让工具回一句"令牌是空的"，
/// 不如在门口就不给。
fn parse_forge(root: &Value) -> FfiResult<Vec<nmoi_core::forge::ForgeCredential>> {
    use nmoi_core::forge::{Forge, ForgeCredential};
    use nmoi_core::secrets::SecretHandle;

    let Some(rows) = root.get("forge").and_then(Value::as_array) else {
        return Ok(Vec::new());
    };
    let mut out = Vec::new();
    for row in rows {
        let name = row.get("forge").and_then(Value::as_str).unwrap_or("");
        let forge = match name.to_ascii_lowercase().as_str() {
            "github" => Forge::GitHub,
            "codeberg" => Forge::Codeberg,
            _ => continue,
        };
        let token = row
            .get("token")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim();
        if token.is_empty() {
            continue;
        }
        let allow_write = row
            .get("allow_write")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        out.push(ForgeCredential::new(
            forge,
            SecretHandle::new(format!("forge:{}", forge.label()), token),
            allow_write,
        ));
    }
    Ok(out)
}

/// 语音现状（0.17c）。只读快照，**不含密钥**：`has_key` 只说有没有。
fn parse_voice(root: &Value) -> FfiResult<Option<nmoi_core::voicecaps::VoiceCaps>> {
    let Some(value) = field(root, "voice") else {
        return Ok(None);
    };
    if value.is_null() {
        return Ok(None);
    }
    let caps =
        nmoi_core::voicecaps::VoiceCaps::from_json(value).map_err(|error| bad("voice", &error))?;
    Ok(Some(caps))
}

/// 这一轮该用的 tokenizer 词表（D492）。
///
/// `tokenizer` 是**用户导入的 `tokenizer.json` 的绝对路径**（界面那边已经按条目顺序
/// 匹配好了，这里不再判规则——两处各判一次迟早不一致）。
///
/// 给不出就返回 `None`：**不因为词表加载失败让这一轮失败**。词表是"算得更准"，
/// 不是"能跑起来"的前提；拿不到就退回 tiktoken 那一级，界面上该显示的数仍然有，
/// 只是级别是 L1 而不是 L2。
/// 这一轮给的是不是**随包带的内置词表**（D496）。
///
/// 界面那边知道自己是"命中了条目"还是"落到兜底"，core 不知道——所以由它传一位过来。
/// 缺省 `false`：旧客户端没这一位，按"导入的那份"算（也就是不留余量）。
pub(crate) fn tokenizer_is_builtin(root: &Value) -> bool {
    root.get("tokenizer_builtin")
        .and_then(Value::as_bool)
        .unwrap_or(false)
}

pub(crate) fn parse_tokenizer(root: &Value) -> Option<&'static nmoi_core::tokens::hf::HfTokenizer> {
    let path = root.get("tokenizer")?.as_str()?.trim();
    if path.is_empty() {
        return None;
    }
    match nmoi_core::tokens::hf::cache().load(std::path::Path::new(path)) {
        Ok(borrowed) => Some(borrowed),
        Err(reason) => {
            // 说清是哪一份、为什么没用上，但**不中断这一轮**。
            eprintln!("[tokenizer] 这一轮不用导入的词表：{reason}");
            None
        }
    }
}

fn policy_for(input: &TurnInput) -> AssistantPolicy {
    // 容器要有 rootfs 才能开（D172）：没有坐标就只是"界面看着能开"。
    let container = input.envir.is_some();
    let mut policy = match input.workspace {
        // 没有工作区就没有可跑的目录：读/写类工具 `check` 会回 no_workspace；
        // 原生命令是本地工具（D652），开关照旧由 `native_shell` 说。
        None => AssistantPolicy::locked_down()
            .enable_native_shell(input.native_shell)
            .enable_cross_session(input.cross_session),
        Some(_) if input.read_only => AssistantPolicy::locked_down()
            .with_binding(WorkspaceBinding::read_only("ffi-workspace"))
            .enable_native_shell(input.native_shell)
            .enable_container(container)
            .enable_cross_session(input.cross_session),
        Some(_) => AssistantPolicy::locked_down()
            .with_binding(WorkspaceBinding::read_write("ffi-workspace"))
            .enable_native_shell(input.native_shell)
            .enable_container(container)
            .enable_cross_session(input.cross_session),
    };
    policy.sing_enabled = input.sing;
    // 子 AGENT（D645）：这一轮带了启用中的子助手名单才开这一位。
    policy.sub_agent_enabled = !input.sub_agent_specs.is_empty();
    // 语音（0.17c）：配了东西才开这一位。开着却没有条目时 `Voice-Caps` 只会回一句"没配"。
    policy.voice_enabled = input
        .voice
        .as_ref()
        .map(|voice| voice.any())
        .unwrap_or(false);
    policy.shell_guard = GuardConfig {
        ask: input.shell_ask,
        blacklist: input.shell_blacklist,
        off_groups: input.shell_off_groups.iter().cloned().collect(),
        off_rules: Default::default(),
        extra: input
            .shell_extra
            .iter()
            .map(|name| name.trim().to_lowercase())
            .filter(|name| !name.is_empty())
            .collect(),
    };
    policy
}

fn action_json(action: CompressAction) -> &'static str {
    match action {
        CompressAction::Proceed => "proceed",
        CompressAction::ProceedThenCompact => "proceed_then_compact",
        CompressAction::CompactThenProceed => "compact_then_proceed",
        CompressAction::TruncateThenCompact => "truncate_then_compact",
        CompressAction::CompactAfterPersist => "compact_after_persist",
    }
}

fn trigger_json(trigger: CompressionTrigger) -> Value {
    match trigger {
        CompressionTrigger::None => json!({ "kind": "none" }),
        CompressionTrigger::Soft {
            remaining_turns,
            payback_turns,
        } => json!({
            "kind": "soft",
            "remaining_turns": remaining_turns,
            "payback_turns": payback_turns,
        }),
        CompressionTrigger::Suggest { ratio } => json!({ "kind": "suggest", "ratio": ratio }),
        CompressionTrigger::Absolute { ratio } => json!({ "kind": "absolute", "ratio": ratio }),
    }
}

fn turn_json(turn: &SessionTurn, presets: &Value) -> Value {
    let tool_calls: Vec<Value> = turn
        .report
        .tool_calls
        .iter()
        .map(|record| {
            json!({
                "name": record.name,
                "call_id": record.call_id,
                "arguments": record.arguments,
                "ok": record.ok,
                "outcome": record.outcome,
            })
        })
        .collect();

    json!({
        "session": turn.user.id.session().to_string(),
        "user": {
            "id": turn.user.id.to_string(),
            "seq": turn.user.id.seq(),
            "tokens": turn.user.tokens,
        },
        "assistant": turn.assistant.as_ref().map(|message| json!({
            "id": message.id.to_string(),
            "seq": message.id.seq(),
            "content": message.content(),
            "incomplete": message.incomplete,
            "tokens": message.tokens,
            // 思考也带出来（D175）：界面不必为了"这一轮有没有思考"再读一次库。
            "reasoning": message.reasoning(),
        })),
        "units": turn.units.iter().map(|unit| unit.to_string()).collect::<Vec<_>>(),
        // 这一轮的真实用量（D542）：无限托管的 token 上限靠它累计。
        //
        // 以前这个数只在 `nmoi_complete_json` 里给过，`turn_run` 一个字段都没有——
        // 于是"到多少 token 就停"这件事在界面上根本无从判断。
        "usage": {
            "prompt": turn.report.usage.prompt_tokens,
            "completion": turn.report.usage.completion_tokens,
            "cached": turn.report.usage.cached_tokens,
            "reasoning": turn.report.usage.reasoning_tokens,
            "total": turn.report.usage.total(),
        },
        // 模型改消息（D177 / 0.14y）：已经落库的那几块。界面靠它刷新消息卡、
        // 并在提示行说一句"改了 N 处"——用户不必等下一轮才看见变化。
        "edits": turn.edits.iter().map(|edit| json!({
            "target": edit.target,
            "block": edit.block,
            "ok": edit.ok,
            "message": edit.message,
        })).collect::<Vec<_>>(),
        "report": {
            "text": turn.report.text,
            "rounds": turn.report.rounds,
            "finished": turn.report.finished,
            "cancelled": turn.report.cancelled,
            // 轮数用尽（D541）：与"取消"、"断流"分开给，托管模式要按它判能不能继续。
            "exhausted": turn.report.exhausted,
            "truncated": turn.report.truncated,
            // 超窗撤回（D336）：这一轮撤了一条工具结果、重发过一次。界面要能说出口。
            "shrunk": turn.report.shrunk.as_ref().map(|entry| json!({
                "kind": entry.kind.as_str(),
                "bytes": entry.bytes,
                "tokens": entry.tokens,
                "path": entry.path,
                "name": entry.name.clone(),
            })),
            "overflow": turn.report.overflow,
            // 断在哪儿（D327）：和 `truncated` 分开。断流也置 `truncated`（"没说完"的老判据不变），
            // 但界面上要说的是"连接断了、可以续话"，不是"上下文到了绝对线"。
            "cut": turn.report.cut,
            // 退化检测（D597）：这一轮思考里命中了连续重复、重复段已截掉。
            // `null` = 没命中。界面/日志据此说"这一轮被判为退化、截掉了重复段"。
            "degenerate": turn.report.degenerate.as_ref().map(|repeat| json!({
                "start": repeat.start,
                "ngram_len": repeat.ngram_len,
                "repeats": repeat.repeats,
                "ngram": repeat.ngram,
            })),
            "ok_count": turn.report.ok_count(),
            "failed_count": turn.report.failed_count(),
            "finish": turn.report.finish.as_ref().map(|finish| finish.as_str().to_string()),
            "tool_calls": tool_calls,
            // 这一轮改过的文件（D372）：按路径 A–Z，界面不再排一次。
            // `diff` 可能为 `null`（二进制 / 太大）——那时界面标「无法预览」，
            // 不假装有差异。
            "changes": turn.report.changes.iter().map(|change| json!({
                "path": change.path,
                "kind": change.kind.as_str(),
                "added": change.added,
                "removed": change.removed,
                "lines": change.lines,
                "bytes": change.bytes,
                "diff": change.diff,
            })).collect::<Vec<_>>(),
        },
        "compression": turn.compression.map(|signal| json!({
            "trigger": trigger_json(signal.trigger),
            "action": action_json(signal.action),
            "used_tokens": signal.used_tokens,
            "ratio": signal.ratio,
        })),
        // 预设（D178）：这一轮真的注入了哪几条。用户要的位置是**请求日志**，
        // 所以这份数据只为日志而给——它不进消息区，也不进库。
        "presets": presets,
    })
}

/// 这一轮要不要自动重试（D513）。
///
/// 入参是**一个布尔**：`true` = 用出厂的那张阈值表（408/429/5xx + 一组关键词，
/// 最多等 180 秒），`false` / 没给 = 一次就一次。阈值表本身可调（`RetryPolicy` 里那几张
/// 清单），但那是设置面的另一件事——先让"要不要重试"这一颗开关有落点。
///
/// 为什么默认关：重试会**在用户看不到的地方等**（最长三分钟）。默认开的话，
/// 一次 429 会表现为"点了发送没反应"，而这类误判很难解释。
/// 会话层的失败 → FFI 错误。两条路（run / regen）共用一份。
fn map_turn_error(error: SessionError) -> FfiError {
    match error {
        // 过绝对线不是"失败"，是"先压再发"（D90）。
        SessionError::CompactionRequired { used, usable } => FfiError::new(
            "compaction_required",
            format!("上下文已达绝对线（{used}/{usable} token），先压缩再发"),
        ),
        other => FfiError::new("turn", other.to_string())
            .with_status(other.http_status())
            .with_overflow(other.overflow()),
    }
}

fn retry_policy(root: &Value) -> Option<RetryPolicy> {
    match root.get("retry") {
        // 老形状（D513）：一个布尔，`true` 用出厂表。
        Some(Value::Bool(true)) => Some(RetryPolicy::default()),
        Some(Value::Bool(false)) | None | Some(Value::Null) => None,
        Some(Value::Object(map)) => {
            if !map.get("enabled").and_then(Value::as_bool).unwrap_or(true) {
                return None;
            }
            let mut policy = RetryPolicy::default();
            if let Some(on) = map.get("on_network").and_then(Value::as_bool) {
                policy.retry_on_network = on;
            }
            let mode = map
                .get("mode")
                .and_then(Value::as_str)
                .unwrap_or("interval");
            policy.mode = if mode == "schedule" {
                let mut moments: Vec<u64> = map
                    .get("moments_ms")
                    .and_then(Value::as_array)
                    .map(|list| {
                        list.iter()
                            .filter_map(Value::as_u64)
                            .filter(|ms| *ms <= nmoi_core::retry::MAX_SCHEDULE_MS)
                            .collect()
                    })
                    .unwrap_or_default();
                moments.sort_unstable();
                moments.dedup();
                nmoi_core::retry::RetryMode::Schedule {
                    moments_ms: moments,
                }
            } else {
                nmoi_core::retry::RetryMode::Interval {
                    max_retries: map
                        .get("max_retries")
                        .and_then(Value::as_u64)
                        .unwrap_or(3)
                        .min(50) as u32,
                    first_min_ms: map
                        .get("first_min_ms")
                        .and_then(Value::as_u64)
                        .unwrap_or(1000),
                    first_max_ms: map
                        .get("first_max_ms")
                        .and_then(Value::as_u64)
                        .unwrap_or(2000),
                    formula: map
                        .get("formula")
                        .and_then(Value::as_str)
                        .unwrap_or("*2")
                        .to_string(),
                    max_delay_ms: map
                        .get("max_delay_ms")
                        .and_then(Value::as_u64)
                        .unwrap_or(8000),
                    jitter_pct: map
                        .get("jitter_pct")
                        .and_then(Value::as_u64)
                        .unwrap_or(0)
                        .min(100) as u32,
                }
            };
            if let Some(list) = map.get("codes").and_then(Value::as_array) {
                policy.retry_codes.items = list
                    .iter()
                    .filter_map(Value::as_u64)
                    .filter(|code| *code <= u16::MAX as u64)
                    .map(|code| code as u16)
                    .collect();
            }
            if let Some(list) = map.get("stop_codes").and_then(Value::as_array) {
                policy.stop_codes.items = list
                    .iter()
                    .filter_map(Value::as_u64)
                    .filter(|code| *code <= u16::MAX as u64)
                    .map(|code| code as u16)
                    .collect();
            }
            if let Some(list) = map.get("keywords").and_then(Value::as_array) {
                policy.retry_keywords.items = list
                    .iter()
                    .filter_map(Value::as_str)
                    .map(str::trim)
                    .filter(|word| !word.is_empty())
                    .map(str::to_string)
                    .collect();
            }
            if let Some(list) = map.get("stop_keywords").and_then(Value::as_array) {
                policy.stop_keywords.items = list
                    .iter()
                    .filter_map(Value::as_str)
                    .map(str::trim)
                    .filter(|word| !word.is_empty())
                    .map(str::to_string)
                    .collect();
            }
            Some(policy)
        }
        _ => None,
    }
}

/// 这条会话的 To-Do（D541）。读不出来就是空表——**不报错**：
///
/// 清单是一份辅助状态，读坏了不该让整轮发不出去。读坏了的下场是"托管模式看不到清单"，
/// 那是"不继续"，比"发不出去"轻得多。
/// 托管现在开着没有（D541）。读坏了当"没开"——
/// 猜成"开着"会让模型以为它会一直被推着走，于是它不叫停。
fn watch_running(storage: &Storage, session: nmoi_core::ids::SessionId) -> bool {
    let Ok(Some(doc)) = storage.get_doc(
        nmoi_storage::settings::Scope::Conversation,
        &format!("watch/{session}"),
    ) else {
        return false;
    };
    let Ok(value) = serde_json::from_str::<Value>(&doc.payload) else {
        return false;
    };
    let mode = value.get("mode").and_then(Value::as_str).unwrap_or("");
    let paused = value
        .get("paused_why")
        .and_then(Value::as_str)
        .map(|why| !why.trim().is_empty())
        .unwrap_or(false);
    !mode.is_empty() && !paused
}

fn load_todo(storage: &Storage, session: nmoi_core::ids::SessionId) -> nmoi_core::todo::TodoList {
    let Ok(Some(doc)) = storage.get_doc(
        nmoi_storage::settings::Scope::Conversation,
        &format!("todo/{}", session),
    ) else {
        return nmoi_core::todo::TodoList::default();
    };
    serde_json::from_str(&doc.payload).unwrap_or_default()
}

/// 把清单写回去（D541）。**只在真的动过时写**：`touched` 为假就跳过，
/// 免得每轮都写一遍同一份文档（那会让 `updated_at` 一直涨，也会让备份里多出无意义的变更）。
fn save_todo(
    storage: &mut Storage,
    session: nmoi_core::ids::SessionId,
    list: &nmoi_core::todo::TodoList,
    touched: bool,
    now: i64,
) {
    if !touched {
        return;
    }
    let _ = storage.put_setting(
        nmoi_storage::settings::Scope::Conversation,
        &format!("todo/{}", session),
        list,
        now,
    );
}

/// 这一轮的工具表：内置那些 + 请求里带的 MCP（D506）。
///
/// 抽成函数是因为 `turn_run` 与 `regenerate` 都要用：两处各拼一遍的话，
/// "重试那一轮少了 MCP 工具"这种差异会一直藏着，直到有人发现重试和首发不一样。
///
/// MCP 的名字都带 `mcp__` 前缀，撞不上任何本地工具；会互相顶掉的只有"同一个 id 的两台
/// 服务器"，那由界面保证唯一（标识那一格会挡）。
fn registry_with_mcp(root: &Value) -> Result<ToolRegistry, FfiError> {
    let mut registry = ToolRegistry::workspace_defaults();
    registry.register_mcp(&crate::mcp::registrations_of(root)?);
    Ok(registry)
}

/// 文本协议（D522 / D537）：模型不收结构化工具声明时，把工具说明拼进系统提示词。
///
/// 出参 `(新的 system, 要不要按文本协议发)`。
///
/// **判据只有一位**：`supports_tools == Some(false)`。`true` 与 `None`（没数据）都走老路
/// ——不知道就别擅自换协议，换了不会报错，只会表现为"模型这次不调工具了"。
///
/// 说明来源与结构化那一支同一处：`specs_excluding` 按能力与面板开关过滤，再套
/// `tooldefs::instructions`（里面吃世界书的 `tool_call_*` 覆写）。两处各拼一遍的话，
/// "改了内置册、换模型就失效"这种事会再发生一次——搬到这里就是为了不再有第二份。
///
/// 一个工具都没有时仍然按文本协议发（`text_tools = true`）：那是"这个模型收不了 `tools`
/// 字段"这件事，与"这一轮有没有工具"无关。给不认这个字段的上游发一个空数组，有的会 400。
fn text_protocol_system(
    system: Option<String>,
    input: &TurnInput,
    registry: &ToolRegistry,
    policy: &AssistantPolicy,
) -> (Option<String>, bool) {
    if input.supports_tools != Some(false) {
        return (system, false);
    }
    let specs = registry.specs_excluding(policy, &input.tools_off);
    let overrides = input
        .lorebook
        .as_ref()
        .map(nmoi_core::tooldefs::overrides_from)
        .unwrap_or_default();
    let mut specs = nmoi_core::tooldefs::apply(specs, &overrides);
    nmoi_core::tools::with_note_param(&mut specs, input.tool_notes);
    let instructions = nmoi_core::tooldefs::instructions(specs, &[]);
    if instructions.is_empty() {
        return (system, true);
    }
    let next = match system {
        Some(base) if !base.trim().is_empty() => format!("{base}\n\n{instructions}"),
        _ => instructions,
    };
    (Some(next), true)
}

/// 跑一轮会话。**同步阻塞**——在 UI 的工作线程上调，别在主线程。
///
/// 返回体里有 `report.cancelled` / `report.finished`：
/// `finished=false` + `cancelled=false` 是"轮数用尽，模型还没收尾"，
/// 两者都 `false` 之外的情况 UI 该说的话不一样，所以分开给。
#[no_mangle]
pub extern "C" fn nmoi_turn_run_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let input = parse_config(text)?;
        // 这一条只有 `turn_run` 要：重试/续话不发新消息，所以那边不填也合法。
        if input.user_text.trim().is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "配置字段 `user_text` 不能是空串：要发新消息就得有内容",
            ));
        }
        // 流式（0.15n）：默认关。开着时这一轮真的走 SSE，增量经 progress 钩子进 partial 表。
        // `parse_config` 内部自己解析那份 JSON，`root` 在这一层没有；
        // 为了一个布尔再解一遍不值当，但也不改 `parse_config` 的签名（它被 regen 共用）。
        // 图片（D208）：和 `stream` 一样从原始 JSON 里取——`parse_config` 被 regen 共用，
        // 为了一个可选数组改它的签名不值当。
        let images = parse_images(text)?;
        let files = parse_files(text)?;
        // 这一份配置这一轮要用三处（MCP、流式、词表），解一次就够。
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("配置不是 JSON：{error}")))?;
        let stream = root.get("stream").and_then(Value::as_bool).unwrap_or(false);

        // 顺序有讲究：先登记取消（可能因为"同一会话已有一轮"直接失败），
        // 再取出 storage——反过来的话失败路径还得把 storage 放回去。
        let (_registration, cancel) = Registration::new(&input.session.to_string())?;
        // 这一轮开自己的连接（D89）：句柄留在表里，别的会话照常刷列表、读文件。
        // 同一个会话的第二轮仍然会被上面的 Registration 挡成 `busy`。
        let mut storage = Storage::attach(storage_path(input.storage)?)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;

        let workspace: Option<Workspace> = match input.workspace {
            None => None,
            Some(id) => Some(with_workspace(id, |workspace| Ok(workspace.clone()))?),
        };
        let policy = policy_for(&input);
        let retry = retry_policy(&root);
        // 内置工具 + 请求里带的 MCP（D506）。清单是界面 probe 回来的那一份——
        // 这一层不连、只接：声明时连一次会让"声明出去了、其实连不上"变成常态。
        let registry = registry_with_mcp(&root)?;

        let provider = provider_config(&input);
        // 子 AGENT 宿主（D645）：这一轮带了启用中的子助手名单才建。
        let sub_host: Option<crate::subagent::SubAgentHostImpl> =
            if input.sub_agent_specs.is_empty() {
                None
            } else {
                Some(crate::subagent::SubAgentHostImpl {
                    db_path: storage_path(input.storage)?,
                    parent_session: input.session.to_string(),
                    provider: provider.clone(),
                    model: input.model.clone(),
                    api_key: input.api_key.clone(),
                    policy: policy.clone(),
                    workspace: workspace.clone(),
                    specs: input.sub_agent_specs.clone(),
                })
            };
        // 系统提示词里的占位符在这里替换（D176）：名单是**这一轮**的，
        // 所以不能在建会话时替换一次了事。
        let system = input.system.as_deref().map(|text| {
            nmoi_core::vars::replace(
                text,
                &nmoi_core::vars::VarTable::new(input.sub_agents.clone()),
            )
        });
        // 预设（D178 / 0.14t）：按**这一轮真的声明出去的工具**过滤。
        // 声明表用 `specs_for(policy)` 现算——与 `run_turn` 里没冻结时的那一条同源，
        // 所以"预设里提到 read_file、这一轮却没声明它"这件事不可能发生。
        let declared: Vec<String> = registry
            .specs_for(&policy)
            .into_iter()
            .map(|spec| spec.name)
            .collect();
        let injected = crate::preset::inject_json(&storage, &input.presets, &declared);
        let preset_text = injected
            .get("text")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        // 接在**替换完占位符之后**：预设正文里可能会出现 `<var>` 字样，
        // 那不该被当成占位符再替换一次（它属于用户自己写的内容）。
        let system = if preset_text.is_empty() {
            system
        } else {
            Some(match system {
                Some(base) => format!("{base}\n\n{preset_text}"),
                None => preset_text,
            })
        };
        // 文本协议（D537）：这一位决定"要不要发 tools 字段"，与 system 拼在一起定。
        let (system, text_tools) = text_protocol_system(system, &input, &registry, &policy);
        let mut request = match system.as_deref() {
            Some(system) => {
                ChatRequest::from_turns(provider, &input.model, &[(Role::System, system)])
            }
            None => ChatRequest::new(provider, &input.model),
        };
        request.text_tools = text_tools;
        // 内置工具（D552）：两位一起给。`text_tools` 是"这个模型收不了结构化声明"，
        // `builtin_tools` 是"用户开了供应商侧那一类工具"——两件事，但都要在发请求前定下来。
        request.builtin_tools = input.builtin_tools;
        // 工具描述（D577）：三态在界面那一侧判完，到这里只剩一位。
        request.tool_notes = input.tool_notes;
        // 加密思维链（D592）：默认开，模型编辑页能关。
        request.replay_encrypted = input.replay_encrypted;
        // 发送历史思考（D593）：默认开，关掉之后历史思考在发送前清掉。
        request.send_history_reasoning = input.send_history_reasoning;
        if let Some(key) = input.api_key.as_deref() {
            if !key.trim().is_empty() {
                request = request.api_key(key);
            }
        }
        if let Some(tokens) = input.max_tokens {
            request = request.max_tokens(tokens);
        }
        if let Some(temperature) = input.temperature {
            request = request.temperature(temperature);
        }
        // 思考档位**总是**走一遍：助手页的档位、模型的默认档位、方言与允许关闭
        // 都在 apply_thinking 里合起来判定（省掉这一步 = 那些格子只是摆设）。
        request = apply_thinking(request, &input)?;
        request = apply_speed(request, &input)?;

        // 校准按模型取：换模型就是另一套口径（D95 的键里有模型）。
        let calibrations = storage
            .calibrations(&input.model, input.now_ms)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;

        // 语音合成（0.17d）：与 `client` 共用同一份代理句柄，但走二进制回包那条路。
        let voice_transport = crate::proxy::transport();
        // 这一轮用哪份词表（D492）：界面按条目顺序挑好，这里只负责加载（带缓存）。
        let tokenizer = parse_tokenizer(&root);
        // 待办清单（D541）：读出来、递给工具，跑完看有没有动过再写回。
        let todo_list = std::sync::Mutex::new(load_todo(&storage, input.session));
        let todo_touched = std::sync::atomic::AtomicBool::new(false);
        // 托管叫停（D541）：模型调 `Watch action=stop` 就置这一位，收尾时交给界面。
        let watch_stop = std::sync::atomic::AtomicBool::new(false);
        let watch_running = watch_running(&storage, input.session);
        let session_config = SessionConfig {
            calibrations: &calibrations,
            tokenizer,
            tokenizer_builtin: tokenizer_is_builtin(&root),
            retry: retry.as_ref(),
            suppress_compression: false,
            todo: Some(&todo_list),
            todo_touched: Some(&todo_touched),
            watch: Some(&watch_stop),
            watch_running,
            programmatic_user: input.programmatic_user,
            request_id: Some(input.request_id.as_str()).filter(|id| !id.is_empty()),
            forge_credentials: &input.forge_credentials,
            turn: TurnConfig {
                max_rounds: input.max_rounds,
                stream,
                media_limits: input.media_limits,
                image_mode: input.image_mode,
                image_temp_limit: input.image_temp_limit,
                remote_images: input.remote_images,
                media_total_mb: input.media_total_mb,
                block_unrelated_sessions: input.block_unrelated_sessions,
                ..TurnConfig::default()
            },
            // 这条路只跑新的一轮，不涉及"重试落成哪一版"；重试走 `regenerate_turn`。
            allow_new_version: true,
            context_mode: input.context_mode,
            router: input.router,
            lorebook: input.lorebook.as_ref(),
            annotations: input.annotations.as_ref(),
            preset_messages: input.preset_messages.as_ref(),
            user_time_suffix: input.user_time_suffix.as_deref(),
            summary: input.summary.as_ref(),
            voice: input.voice.as_ref(),
            transport: Some(&voice_transport),
            tools_off: &input.tools_off,
            // 技能根（D379）：`/skills` 可写。没配就 `None`，那条前缀会如实说一句。
            skills_root: input.skills_root.as_deref(),
            sub_agent: sub_host
                .as_ref()
                .map(|host| host as &dyn nmoi_core::subagent::SubAgentHost),
            budget: input.budget.as_ref(),
            trigger: &trigger(input.suggest_line, input.absolute_line),
            avg_per_turn: input.avg_per_turn,
            cancel: &cancel,
            // FFI 这条路径还没有设置面，冻结等 `nmoi_turn_*` 接上设置之后再做。
            plan: None,
            envir: input.envir.as_ref(),
        };

        let client = crate::proxy::client();
        // 会话记住这一轮用的模型（D101）：上下文面板靠它选词表、按模型取校准。
        // 写失败不让这一轮失败——为了一个显示用的列把用户刚说的话丢掉不值（同 D98 的校准写回）。
        let _ = storage.set_conversation_model(input.session, &input.model);
        let session_key = input.session.to_string();
        // 流式：把增量写进 partial 表（界面轮询 `turn_busy` 拿尾部）。
        // 钩子是作用域内的——这一轮结束（含出错）自动撤掉，不会串到下一轮。
        // 换轮（0.15ah）：工具往返之后清空缓冲并 +1，界面据此重画而不是把两轮拼起来。
        let (sink, round_hook): (
            Option<nmoi_core::progress::Sink>,
            Option<nmoi_core::progress::RoundHook>,
        ) = if stream {
            let key = session_key.clone();
            let round_key = session_key.clone();
            (
                Some(std::rc::Rc::new(move |text: &str, reasoning: &str| {
                    partial_append(&key, text, reasoning);
                })),
                Some(std::rc::Rc::new(move || partial_new_round(&round_key))),
            )
        } else {
            (None, None)
        };

        let call = || {
            run_session_turn_with_attachments(
                &client,
                &request,
                &mut storage,
                input.session,
                &input.user_text,
                &images,
                &files,
                &registry,
                &policy,
                workspace.as_ref(),
                &session_config,
                input.now_ms,
            )
        };
        // 上下文 / 请求两条日志通道（D573 / 审查第 7 条）：**总是**装钩子。
        //
        // 与 progress 不同，这里不按 `stream` 开关分支——日志是给排查用的，
        // 非流式那一轮同样需要知道"发了什么、回了什么状态码"。
        // 用户关掉某个通道时，Kotlin 侧读到之后自己丢弃（`NLog` 已经那样做了），
        // 这一层不做判断：在这里判的话，开关一改就要重新装钩子。
        let log_sink: nmoi_core::eventlog::Sink = std::rc::Rc::new(push_log);
        let retry_key = session_key.clone();
        let retry_hook: nmoi_core::progress::RetryHook =
            std::rc::Rc::new(move |attempt: u32, max: u32| {
                partial_set_retry(&retry_key, attempt, max);
            });
        let turn_result = nmoi_core::eventlog::scope(log_sink, || match (sink, round_hook) {
            (Some(sink), Some(round)) => {
                nmoi_core::progress::scope_with_retry(sink, round, retry_hook, call)
            }
            _ => nmoi_core::progress::scope_with_retry(
                std::rc::Rc::new(|_: &str, _: &str| {}),
                std::rc::Rc::new(|| {}),
                retry_hook,
                call,
            ),
        });
        let turn = match turn_result {
            Ok(turn) => turn,
            Err(error) => {
                // 这一轮真的停了：把最后一次报错挂成一条报错块（D648）。
                // 只有"不再重试"的失败才走到这里——重试中的那几次在 core 内部消化掉了。
                let message = match &error {
                    SessionError::Agent(inner) => inner.to_string(),
                    other => other.to_string(),
                };
                if !crate::errorblock::is_cancel(&message) {
                    let (code, text) = crate::errorblock::classify(&message, error.http_status());
                    let _ = storage.append_error_message(input.session, &code, &text, input.now_ms);
                }
                return Err(map_turn_error(error));
            }
        };

        // L2 校准：这一轮的真实用量反推出来的因子，落库给下一轮用（D95）。
        // 写不进去也不该让已经跑完的这一轮失败——用户的话已经落库了。
        if let Some(calibration) = turn.calibration.as_ref() {
            storage
                .put_calibration(calibration, input.now_ms)
                .map_err(|error| FfiError::new("storage", error.to_string()))?;
        }

        // 待办清单（D541）：这一轮真的动过才写回。写不进去也不让这一轮失败——
        // 清单是辅助状态，丢一次更新比丢掉用户这句话轻得多。
        let touched = todo_touched.load(Ordering::SeqCst);
        if let Ok(list) = todo_list.lock() {
            save_todo(&mut storage, input.session, &list, touched, input.now_ms);
        }

        // 连接随作用域结束自动关；句柄一直在表里，不用还。
        drop(storage);
        let mut body = turn_json(&turn, &injected);
        if let Some(object) = body.as_object_mut() {
            // 这一轮动过清单没有：托管模式靠它判"有没有推进"（D541）。
            object.insert("todo_touched".into(), Value::Bool(touched));
            // 模型请求停掉托管没有（D541）。真正关由界面做——core 不碰设置。
            object.insert(
                "watch_stop".into(),
                Value::Bool(watch_stop.load(Ordering::SeqCst)),
            );
            // 令牌原样带回去（D543）：界面靠它认出"这一轮是我发的那一轮"。
            object.insert(
                "watch_token".into(),
                Value::String(input.watch_token.clone()),
            );
        }
        Ok(body)
    })
}

/// 取消正在跑的那一轮。
///
/// 没在跑就是空操作：`{"cancelled":false,"running":false}`。
/// `cancelled=true` 只表示"标志已经置上"，不代表模型已经停下——见 D58 那条代价。
///
/// **顺带把这一轮正在跑的工具调用一起置上**（0.15ak）：只停模型不停命令的话，
/// 一条 `timeout_ms: "inf"` 的命令会在"用户已经按了停止"之后继续跑下去，
/// 而屏幕上那一行还写着"正在跑"。`calls_cancelled` 是这条顺手做的事的计数。
#[no_mangle]
pub extern "C" fn nmoi_turn_cancel_json(session: *const c_char) -> *mut c_char {
    run_json(|| {
        let session = read_str(session, "session")?;
        let table = registry_lock();
        match table.get(session) {
            Some(state) => {
                // 第一次 = 停在这一次请求回来之后；第二次（已经请求过停止）= 急停（D588）。
                let already = state.stop.swap(true, Ordering::SeqCst);
                let hard = already;
                if hard {
                    state.hard.store(true, Ordering::SeqCst);
                }
                drop(table);
                let calls = nmoi_core::kills::cancel_all(session);
                Ok(json!({
                    "cancelled": true,
                    "running": true,
                    "hard": hard,
                    "calls_cancelled": calls,
                }))
            }
            None => Ok(json!({ "cancelled": false, "running": false, "hard": false })),
        }
    })
}

/// 取走攒下来的上下文 / 请求日志（D573 / 审查第 7 条）。
///
/// 出参：`{"ok":true,"rows":[{"channel":"context","tag":"Assemble","message":"…","at_ms":0}]}`。
///
/// **取走即清空**：这一层不留历史，Kotlin 侧读完写进 `NLog` 的文件，
/// 文件那边自己有滚动上限。留着历史只会让下一次取走把同一条再写一遍。
///
/// 通道由 Kotlin 侧按 `channel` 分派到 `NLog.context` / `NLog.request`；
/// 用户关掉某个通道时，那一侧自己丢弃——这一层不做判断（见 `nmoi_turn_run_json`
/// 里装钩子那段注释）。
#[no_mangle]
pub extern "C" fn nmoi_log_drain_json() -> *mut c_char {
    run_json(|| {
        let rows: Vec<Value> = {
            let mut buffer = log_rows_lock();
            buffer
                .drain(..)
                .map(|row| {
                    json!({
                        "channel": row.channel,
                        "tag": row.tag,
                        "message": row.message,
                        "at_ms": row.at_ms,
                    })
                })
                .collect()
        };
        Ok(json!({ "rows": rows }))
    })
}

/// 这个会话现在有没有一轮在跑。
///
/// 出参：`{"session":"…","running":true,"cancelled":false}`。
///
/// 界面上的「正在生成…」不能只活在页面 state 里（0.15c）：切到别的会话再切回来，
/// 那一轮其实还在跑，而页面已经重组过一次。所以界面记一份、这里问一份，
/// 两边不一致时**以这里为准**——表是随 `Registration` 的 Drop 一起清掉的。
#[no_mangle]
pub extern "C" fn nmoi_turn_busy_json(session: *const c_char) -> *mut c_char {
    nmoi_turn_busy_since_json(session, 0)
}

/// 同 `nmoi_turn_busy_json`，但 `done` 只给**从第 `done_from` 条起**的新条目（D626）。
///
/// 以前每一拍（50 ms）都把整轮跑完的工具调用连同输出重发一遍——20 条 × 32 KiB
/// 就是 640 KiB 一拍的 JSON，界面只为了看"多了哪一条"。
#[no_mangle]
pub extern "C" fn nmoi_turn_busy_since_json(session: *const c_char, done_from: i64) -> *mut c_char {
    run_json(|| {
        let session = read_str(session, "session")?;
        let table = registry_lock();
        let running = table.contains_key(session);
        let cancelled = table
            .get(session)
            .map(|state| state.stop.load(Ordering::SeqCst))
            .unwrap_or(false);
        let hard_cancelled = table
            .get(session)
            .map(|state| state.hard.load(Ordering::SeqCst))
            .unwrap_or(false);
        drop(table);
        // 增量（0.15n）：只给**尾部**（≤8 KiB）+ 总量，界面拿它逐字画。
        // 轮号（0.15ah）：工具往返之后 +1，界面看到它变了就清掉上一轮那截。
        //
        // **没在跑就一律给空**（D236）：缓冲在上一轮结束后还留着上一份正文，
        // 而界面是在 `Started` 事件里就开始轮询的——那一瞬 native 这边还没登记，
        // 于是它读到的是上一轮的残字，屏幕上就成了"新消息里写着上一条的回答"。
        // 没有登记 = 没有"这一轮"，那几个字段就没有意义。
        let (text, text_len, reasoning, reasoning_len, round) = if running {
            let (text, text_len, reasoning, reasoning_len) = partial_tail(session);
            (
                text,
                text_len,
                reasoning,
                reasoning_len,
                partial_round(session),
            )
        } else {
            (String::new(), 0, String::new(), 0, 0)
        };
        // 正在跑的工具调用（0.15ak）：界面照这一份画"哪一条在跑、跑了多久"，
        // 「关闭」按钮点的就是这里的 `call_id`。没在跑就一律空——同 D236 那条口径。
        // 这一轮**已经跑完**的调用（D251）：结果要等收尾才落库，中间这一段
        // 界面上要能看见"它跑过什么"，否则用户只看到模型在思考。
        let all_done = if running {
            nmoi_core::kills::done(session)
        } else {
            Vec::new()
        };
        let done_count = all_done.len();
        let done_from = done_from.max(0) as usize;
        let done: Vec<Value> = all_done
            .into_iter()
            .skip(done_from)
            .map(|call| {
                json!({
                    "call_id": call.call_id,
                    "name": call.name,
                    "note": call.note,
                    "arguments": call.arguments,
                    "output": call.output,
                    "ok": call.ok,
                    "summary": call.summary,
                })
            })
            .collect();
        let calls: Vec<Value> = if running {
            nmoi_core::kills::running(session)
                .into_iter()
                .map(|call| {
                    json!({
                        "call_id": call.call_id,
                        "name": call.name,
                        "note": call.note,
                        "arguments": call.arguments,
                        "elapsed_ms": call.elapsed_ms,
                        // 实时输出（D264）：弹窗里一边跑一边看，不用等结果回来。
                        // 两路**分开**：报错走 stderr，混在一起就分不清了。
                        "stdout": call.stdout,
                        "stderr": call.stderr,
                        "stdout_cut": call.stdout_cut,
                        "stderr_cut": call.stderr_cut,
                    })
                })
                .collect()
        } else {
            Vec::new()
        };
        let asks: Vec<Value> = if running {
            nmoi_core::shellask::pending(session)
                .into_iter()
                .map(|ask| {
                    json!({
                        "call_id": ask.call_id,
                        "command": ask.command,
                        "label": ask.label,
                        "group": ask.group,
                        "seconds_left": ask.seconds_left,
                    })
                })
                .collect()
        } else {
            Vec::new()
        };
        let retry = if running {
            partial_retry(session)
        } else {
            None
        };
        Ok(json!({
            "session": session,
            "running": running,
            "cancelled": cancelled,
            "hard_cancelled": hard_cancelled,
            "retry": retry.map(|(attempt, max)| json!({ "attempt": attempt, "max": max })),
            "asks": asks,
            "round": round,
            "text": text,
            "text_len": text_len,
            "reasoning": reasoning,
            "reasoning_len": reasoning_len,
            "calls": calls,
            "done": done,
            "done_count": done_count,
        }))
    })
}

/// 重试 / 续话：前缀重发（0.15h / D185）。
///
/// 配置与 [`nmoi_turn_run_json`] 是**同一份**（同一个 `parse_config`），多四个字段：
///
/// - `up_to`（必填）：发出去的最后一条消息 id（含）。用户消息重试就是它自己，
///   助手消息重试是它**之前**那条，续话是段内最后一条。
/// - `target`（可选）：结果落成哪条助手消息的新版本。给了就落版本；不给就追加一条新的
///   （只有"那条消息下面本来没有助手消息"时才该这么用）。
/// - `allow_new_version`（可选，默认 `true`）：关着时覆盖那一版，不新增。
/// - `append`（可选，默认 `false`）：**续话**（D193）——落库的正文接在 `target` 现在的正文后面。
/// - `stream`（可选，默认 `false`）：这一轮走 SSE，增量进 partial 表，界面轮询 `turn_busy`
///   把正文**就地**画在目标消息上（D227）。关着就是"空白到结果回来"。
///   续话（`append`）也走这条路：partial 缓冲里先垫上「原正文 + 连接符」，
///   所以界面看到的自始至终是"那一条消息的全文"，不必在 Kotlin 里重写拼接规则（0.15av）。
///
/// 出参：`{text, reasoning, target, appended, rounds, tool_calls, finished}`
///
/// 准备逻辑与 `nmoi_turn_run_json` 是重复的一段（storage / workspace / policy / 预设 /
/// 请求构建）。改动这两处时**要一起改**——抽公共函数会把 turn_run 那个已经很长的函数
/// 再拆一次，风险比这 40 行重复大。
#[no_mangle]
pub extern "C" fn nmoi_turn_regen_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let input = parse_config(text)?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("配置不是合法 JSON：{error}"))
        })?;
        let up_to_text = required_str(&root, "up_to")?;
        let up_to = up_to_text
            .parse::<MessageId>()
            .map_err(|_| FfiError::new("id", format!("up_to `{up_to_text}` 不是消息 id")))?;
        let target = match optional_str(&root, "target")? {
            Some(value) if !value.trim().is_empty() => Some(
                value
                    .parse::<MessageId>()
                    .map_err(|_| FfiError::new("id", format!("target `{value}` 不是消息 id")))?,
            ),
            _ => None,
        };
        let allow_new_version = root
            .get("allow_new_version")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        // 续话（D193）：`true` = 落库的正文接在原正文后面；默认 `false` = 重试（整段换掉）。
        let append = root.get("append").and_then(Value::as_bool).unwrap_or(false);
        // 重试落在哪儿（D284）：`message` = 只换点的那一条（后面的不动），其余 = 整轮替换。
        let regen_scope = match optional_str(&root, "regen_scope")?
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "message" | "one" | "in_place" => nmoi_core::session::RegenScope::Message,
            "" | "turn" | "last_turn" => nmoi_core::session::RegenScope::Turn,
            other => {
                return Err(FfiError::new(
                    "regen_scope",
                    format!("regen_scope 是「{other}」：只收 turn / message"),
                ))
            }
        };
        // 流式（D227）：重试也要"就地长"。默认关——老调用方（脚本、测试）行为一个字都不变；
        // 界面显式传 `true`，这样"边上屏边看"与"结果回来再换"是同一条路，不是两条。
        let stream = root.get("stream").and_then(Value::as_bool).unwrap_or(false);

        let (_registration, cancel) = Registration::new(&input.session.to_string())?;
        let mut storage = Storage::attach(storage_path(input.storage)?)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        let workspace: Option<Workspace> = match input.workspace {
            None => None,
            Some(id) => Some(with_workspace(id, |workspace| Ok(workspace.clone()))?),
        };
        let policy = policy_for(&input);
        let retry = retry_policy(&root);
        let registry = registry_with_mcp(&root)?;

        let provider = provider_config(&input);
        // 子 AGENT 宿主（D645）：这一轮带了启用中的子助手名单才建。
        let sub_host: Option<crate::subagent::SubAgentHostImpl> =
            if input.sub_agent_specs.is_empty() {
                None
            } else {
                Some(crate::subagent::SubAgentHostImpl {
                    db_path: storage_path(input.storage)?,
                    parent_session: input.session.to_string(),
                    provider: provider.clone(),
                    model: input.model.clone(),
                    api_key: input.api_key.clone(),
                    policy: policy.clone(),
                    workspace: workspace.clone(),
                    specs: input.sub_agent_specs.clone(),
                })
            };
        let system = input.system.as_deref().map(|text| {
            nmoi_core::vars::replace(
                text,
                &nmoi_core::vars::VarTable::new(input.sub_agents.clone()),
            )
        });
        let declared: Vec<String> = registry
            .specs_for(&policy)
            .into_iter()
            .map(|spec| spec.name)
            .collect();
        let injected = crate::preset::inject_json(&storage, &input.presets, &declared);
        let preset_text = injected
            .get("text")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        let system = if preset_text.is_empty() {
            system
        } else {
            Some(match system {
                Some(base) => format!("{base}\n\n{preset_text}"),
                None => preset_text,
            })
        };
        // 文本协议（D537）：与 `turn_run` 同一条判据，重试不该换协议。
        let (system, text_tools) = text_protocol_system(system, &input, &registry, &policy);
        let mut request = match system.as_deref() {
            Some(system) => {
                ChatRequest::from_turns(provider, &input.model, &[(Role::System, system)])
            }
            None => ChatRequest::new(provider, &input.model),
        };
        request.text_tools = text_tools;
        // 内置工具（D552）：两位一起给。`text_tools` 是"这个模型收不了结构化声明"，
        // `builtin_tools` 是"用户开了供应商侧那一类工具"——两件事，但都要在发请求前定下来。
        request.builtin_tools = input.builtin_tools;
        // 工具描述（D577）：三态在界面那一侧判完，到这里只剩一位。
        request.tool_notes = input.tool_notes;
        // 加密思维链（D592）：默认开，模型编辑页能关。
        request.replay_encrypted = input.replay_encrypted;
        // 发送历史思考（D593）：默认开，关掉之后历史思考在发送前清掉。
        request.send_history_reasoning = input.send_history_reasoning;
        if let Some(key) = input.api_key.as_deref() {
            if !key.trim().is_empty() {
                request = request.api_key(key);
            }
        }
        if let Some(tokens) = input.max_tokens {
            request = request.max_tokens(tokens);
        }
        if let Some(temperature) = input.temperature {
            request = request.temperature(temperature);
        }
        // 思考档位**总是**走一遍：助手页的档位、模型的默认档位、方言与允许关闭
        // 都在 apply_thinking 里合起来判定（省掉这一步 = 那些格子只是摆设）。
        request = apply_thinking(request, &input)?;
        request = apply_speed(request, &input)?;

        let calibrations = storage
            .calibrations(&input.model, input.now_ms)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        let voice_transport = crate::proxy::transport();
        let tokenizer_root = serde_json::from_str::<Value>(text).unwrap_or(Value::Null);
        let tokenizer = parse_tokenizer(&tokenizer_root);
        let todo_list = std::sync::Mutex::new(load_todo(&storage, input.session));
        let todo_touched = std::sync::atomic::AtomicBool::new(false);
        let watch_stop = std::sync::atomic::AtomicBool::new(false);
        let watch_running = watch_running(&storage, input.session);
        let session_config = SessionConfig {
            calibrations: &calibrations,
            tokenizer,
            tokenizer_builtin: tokenizer_is_builtin(&tokenizer_root),
            todo: Some(&todo_list),
            todo_touched: Some(&todo_touched),
            watch: Some(&watch_stop),
            watch_running,
            // 重试 / 续话这条路**不发新用户消息**（走 `up_to` 前缀重发），
            // 所以没有"程序替用户说"这回事——即使它是托管触发的重试也一样，
            // 那一条用户消息在更早那一轮就落过了，来源不该被改写。
            programmatic_user: false,
            // 重试 / 续话不发新用户消息（D632）：没有新的 request_id 可记。
            request_id: None,
            // 重试 / 续话这一条也要带凭据：用户可能只是重发一次，而那一轮里
            // 模型照样可能调 `GitHub`。不带的话会出现"第一次能调、重试不能"。
            forge_credentials: &input.forge_credentials,
            retry: retry.as_ref(),
            allow_new_version,
            suppress_compression: false,
            turn: TurnConfig {
                max_rounds: input.max_rounds,
                stream,
                media_limits: input.media_limits,
                image_mode: input.image_mode,
                image_temp_limit: input.image_temp_limit,
                remote_images: input.remote_images,
                media_total_mb: input.media_total_mb,
                block_unrelated_sessions: input.block_unrelated_sessions,
                ..TurnConfig::default()
            },
            budget: input.budget.as_ref(),
            trigger: &trigger(input.suggest_line, input.absolute_line),
            avg_per_turn: input.avg_per_turn,
            cancel: &cancel,
            plan: None,
            envir: input.envir.as_ref(),
            context_mode: input.context_mode,
            router: input.router,
            lorebook: input.lorebook.as_ref(),
            annotations: input.annotations.as_ref(),
            preset_messages: input.preset_messages.as_ref(),
            user_time_suffix: input.user_time_suffix.as_deref(),
            summary: input.summary.as_ref(),
            voice: input.voice.as_ref(),
            transport: Some(&voice_transport),
            tools_off: &input.tools_off,
            // 技能根（D379）：`/skills` 可写。没配就 `None`，那条前缀会如实说一句。
            skills_root: input.skills_root.as_deref(),
            sub_agent: sub_host
                .as_ref()
                .map(|host| host as &dyn nmoi_core::subagent::SubAgentHost),
        };

        let client = crate::proxy::client();
        let _ = storage.set_conversation_model(input.session, &input.model);
        // 增量进 partial 表（同 `turn_run`）：界面拿 `turn_busy` 的尾部 + 总量逐字画。
        // 钩子是作用域内的——这一轮结束（含出错）自动撤掉，不会串到下一轮。
        //
        // 续话（0.15av）：落库那份是"原正文 + 续文"，而流里只有续文那一截。所以这里把
        // **原正文 + 连接符**垫进缓冲（`seeded_delta`），界面那边把 `live.text` 预置成原正文，
        // 两边的字数才对得上（`growText` 靠总量差算新长出来多少）。
        // 连接符用的是 core 的 `join_continuation`——拼接规则只有一份，Kotlin 不重写。
        let append_prefix = if append && stream {
            match target.as_ref() {
                Some(id) => storage.message_content(id).unwrap_or_default(),
                None => String::new(),
            }
        } else {
            String::new()
        };
        let session_key = input.session.to_string();
        let (sink, round_hook) = if stream {
            let key = session_key.clone();
            let round_key = session_key;
            // 每轮的第一段增量要垫一次：工具往返之后缓冲被清掉，这一轮同样是从"原正文"接着写。
            let fresh = std::rc::Rc::new(std::cell::Cell::new(true));
            let fresh_sink = fresh.clone();
            let prefix = append_prefix.clone();
            (
                Some(std::rc::Rc::new(move |text: &str, reasoning: &str| {
                    if !text.is_empty() && fresh_sink.replace(false) {
                        partial_append(&key, &seeded_delta(&prefix, text), reasoning);
                    } else {
                        partial_append(&key, text, reasoning);
                    }
                }) as nmoi_core::progress::Sink),
                Some(std::rc::Rc::new(move || {
                    fresh.replace(true);
                    partial_new_round(&round_key);
                }) as nmoi_core::progress::RoundHook),
            )
        } else {
            (None, None)
        };
        let call = || {
            regenerate_turn(
                &client,
                &request,
                &mut storage,
                input.session,
                &up_to,
                target.as_ref(),
                append,
                regen_scope,
                &registry,
                &policy,
                workspace.as_ref(),
                &session_config,
                input.now_ms,
            )
        };
        let retry_key = input.session.to_string();
        let retry_hook: nmoi_core::progress::RetryHook =
            std::rc::Rc::new(move |attempt: u32, max: u32| {
                partial_set_retry(&retry_key, attempt, max);
            });
        let outcome = match (sink, round_hook) {
            (Some(sink), Some(round)) => {
                nmoi_core::progress::scope_with_retry(sink, round, retry_hook, call)
            }
            _ => nmoi_core::progress::scope_with_retry(
                std::rc::Rc::new(|_: &str, _: &str| {}),
                std::rc::Rc::new(|| {}),
                retry_hook,
                call,
            ),
        }
        .map_err(map_turn_error)?;

        // 待办清单（D541）：与 `turn_run` 同一条口径——动过才写回。
        let touched = todo_touched.load(Ordering::SeqCst);
        if let Ok(list) = todo_list.lock() {
            save_todo(&mut storage, input.session, &list, touched, input.now_ms);
        }

        Ok(json!({
            "text": outcome.text,
            "reasoning": outcome.reasoning,
            "target": outcome.target.map(|id| id.to_string()),
            "appended": outcome.appended.map(|id| id.to_string()),
            "rounds": outcome.report.rounds,
            "tool_calls": outcome.report.tool_calls.len(),
            "todo_touched": touched,
            "watch_stop": watch_stop.load(Ordering::SeqCst),
            "watch_token": input.watch_token,
            "exhausted": outcome.report.exhausted,
            // 重试/续话也可能改文件（比如"把这一段改回来"），所以这里也给一份。
            "changes": outcome.report.changes.iter().map(|change| json!({
                "path": change.path,
                "kind": change.kind.as_str(),
                "added": change.added,
                "removed": change.removed,
                "lines": change.lines,
                "bytes": change.bytes,
                "diff": change.diff,
            })).collect::<Vec<_>>(),
            "finished": outcome.report.finished,
            // 两种"没做完"要分开说（D245）：用户按了停止 / 上下文到了绝对线 / （设了）轮数上限。
            // 以前这两个字段没进包，界面只能把 `finished=false` 一律读成"到了轮数上限"——
            // 用户明明是自己停的，却被告知"到了上限"（2026-11-04 真机就是这么报的）。
            "cancelled": outcome.report.cancelled,
            "truncated": outcome.report.truncated,
            "cut": outcome.report.cut,
            // 退化检测（D597）：这一轮思考里命中了连续重复、重复段已截掉。
            "degenerate": outcome.report.degenerate.as_ref().map(|repeat| json!({
                "start": repeat.start,
                "ngram_len": repeat.ngram_len,
                "repeats": repeat.repeats,
                "ngram": repeat.ngram,
            })),
            "shrunk": outcome.report.shrunk.as_ref().map(|entry| json!({
                "kind": entry.kind.as_str(),
                "bytes": entry.bytes,
                "tokens": entry.tokens,
                "path": entry.path,
                "name": entry.name.clone(),
            })),
            "overflow": outcome.report.overflow,
        }))
    })
}

/// 一次性补全（D158）：**不发进会话历史，也不落库**。
///
/// 增强编辑要的是"拿一段文字回来"。用 `turn_run` 做这件事，会在历史里留下
/// "用户让我改一条消息"和"模型回了新正文"这两条假对话——下一次压缩、下一次上下文
/// 都会把它们当成真的。
///
/// 入参：`{provider{id,kind,base_url,api_key?}, model, prompt, system?, max_tokens?, temperature?,
/// thinking?, lorebook?, images?}`。`images` 与 `turn_run` 同形（`[{mime,data}]`，最多 4 张）——视觉覆盖那条旁路靠它：
/// 拿一张图 + 一段固定提示词，换回一段文字。
///
/// `thinking`（D313）与 `turn_run` 同一套档位；`lorebook`（D313）是**已按角色勾选筛过**的
/// 世界书库 JSON，按位置注入到 `system` / `prompt` 之间。
/// 出参：`{text, reasoning, finish, usage{prompt, completion}}`
///
/// 思考内容单独给（`reasoning`），不混进 `text`：围栏解析在 `text` 上做，
/// 掺进去的思考会被当成正文的一部分。
/// 一次性补全里的世界书注入（D313）。
///
/// 位置语义照 `session::apply_lorebook`：先按现有那几条算出下标，再从后往前插，
/// 前面那些下标就不会被打乱。区别只有一个——这里没有"轮次"，
/// `AtDepth` / `BottomOfChat` 都落在最后那条用户消息之后。
///
/// `text` 是**已经按勾选筛过**的库（界面那边过一遍 `LorebookStore.filterBy`），
/// 这里只做合并与匹配，不再关心哪几册被勾了。
fn inject_lorebook(
    mut turns: Vec<(Role, String)>,
    text: &str,
    table: &nmoi_core::vars::VarTable,
) -> FfiResult<Vec<(Role, String)>> {
    use nmoi_core::lorebook::{Anchor, HistoryLine, Library};

    let library = Library::import(text).map_err(|error| {
        FfiError::new(
            "bad_argument",
            format!(
                "lorebook 读不出来：{}（第 {} 册）",
                error.message,
                error.index + 1
            ),
        )
    })?;
    let book = library.merged();
    if !book.enabled || book.entries.is_empty() {
        return Ok(turns);
    }
    let lines: Vec<HistoryLine<'_>> = turns
        .iter()
        .map(|(role, text)| HistoryLine::new(*role, text.as_str()))
        .collect();
    // 具名出口（D473）：先按**这一份历史**算出这一轮哪些出口命中，
    // 再把它们替换进已有的文本。顺序不能反——先替换的话，出口内容里
    // 若又写了别的出口宏，就会按"还没算出来的表"去查。
    let outlets = nmoi_core::lorebook::outlets(&book, &lines);
    if !outlets.is_empty() {
        let table = table.clone().with_outlets(outlets.into_iter().collect());
        for (_, text) in turns.iter_mut() {
            *text = nmoi_core::vars::replace(text, &table);
        }
    }
    // 替换之后再摊一次历史：注入的判定要用替换后的文本（出口可能改了关键词）。
    let lines: Vec<HistoryLine<'_>> = turns
        .iter()
        .map(|(role, text)| HistoryLine::new(*role, text.as_str()))
        .collect();
    let injections = nmoi_core::lorebook::plan(&book, &lines);
    if injections.is_empty() {
        return Ok(turns);
    }
    let system_end = turns
        .iter()
        .take_while(|(role, _)| *role == Role::System)
        .count();
    let mut placed: Vec<(usize, (Role, String))> = Vec::with_capacity(injections.len());
    for injection in injections {
        // 锚点由 `Position::anchor()` 一处决定（D459）：这里不再各写一份 match。
        let at = match injection.position.anchor() {
            Anchor::First => 0,
            Anchor::AfterSystem => system_end,
            Anchor::FromEnd => turns
                .len()
                .saturating_sub(injection.depth.unwrap_or(0))
                .max(system_end),
            Anchor::Last => turns.len(),
        };
        placed.push((at, (injection.role.as_role(), injection.content)));
    }
    placed.sort_by_key(|(at, _)| *at);
    for (at, turn) in placed.into_iter().rev() {
        let at = at.min(turns.len());
        turns.insert(at, turn);
    }
    Ok(turns)
}

/// 一次性补全的思考强度（D313）。档位与 `apply_thinking` 同一套，`auto` = 一个字段都不注。
///
/// 这边没有"这个模型支持哪些档位"（那份名单在模型编辑页，`complete` 拿不到），
/// 所以写什么发什么——角色配置是用户自己拨的，档位选错时上游会说，不会悄悄不生效。
/// 档位字符串 → `ThinkingSetting`。**只有这一处**做这个翻译：
/// 一次性补全（`nmoi_complete_json`）与索引摘要（D322）走同一份规矩。
fn thinking_setting(
    kind: ProviderKind,
    level: &str,
) -> FfiResult<nmoi_core::provider::ThinkingSetting> {
    use nmoi_core::config::{default_thinking_field, ModelFlavor, ThinkingContext};
    use nmoi_core::provider::ThinkingSetting;

    if level.is_empty() || level.eq_ignore_ascii_case("auto") {
        return Ok(ThinkingSetting::disabled());
    }
    let lowered = level.to_ascii_lowercase();
    if lowered == "off" {
        return Ok(ThinkingSetting::disabled());
    }
    let effort = ThinkingEffort::parse(&lowered).ok_or_else(|| {
        bad(
            "thinking",
            &format!(
                "只能是 auto / off / minimal / low / medium / high / xhigh / max / ultra，收到 `{level}`"
            ),
        )
    })?;
    let field = default_thinking_field(&ThinkingContext::new(kind, ModelFlavor::Other));
    Ok(ThinkingSetting {
        field,
        effort: Some(effort),
        budget_tokens: None,
        custom: None,
        tier: None,
    })
}

fn apply_complete_thinking(
    request: ChatRequest,
    kind: ProviderKind,
    level: &str,
) -> FfiResult<ChatRequest> {
    Ok(request.thinking(thinking_setting(kind, level)?))
}

/// 索引摘要那一段配置（D322）：`{provider:{id,kind,base_url,api_key?}, model, thinking?}`。
///
/// 没有这一块 = 这一轮不写摘要。**给了却缺字段就报错**：静默降级成"不写"会让用户以为
/// 摘要坏了，而真正的原因是他那边没传全。
fn parse_summary(root: &Value) -> FfiResult<Option<nmoi_core::summary::SummaryTarget>> {
    let Some(row) = field(root, "summary") else {
        return Ok(None);
    };
    let (provider, model, api_key, thinking, system) = parse_model_target(row, "summary")?;
    Ok(Some(nmoi_core::summary::SummaryTarget {
        provider,
        model,
        api_key,
        thinking,
        system,
    }))
}

/// 补描述那一段配置（D577）：与 `summary` 同形，多一个 `language`。
///
/// 没有这一块 = 这一轮不补描述。**给了却缺字段就报错**——与摘要同一条理由：
/// 静默降级成"不补"会让用户以为功能坏了，而真正的原因是他那边没传全。
fn parse_note_target(root: &Value) -> FfiResult<Option<nmoi_core::note::NoteTarget>> {
    let Some(row) = field(root, "note") else {
        return Ok(None);
    };
    let (provider, model, api_key, thinking, _system) = parse_model_target(row, "note")?;
    // 语言只影响提示词里那一句。没给就用中文——用户眼下的唯一选择。
    let language = row
        .get("language")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .unwrap_or(nmoi_core::note::NoteTarget::DEFAULT_LANGUAGE)
        .to_string();
    Ok(Some(nmoi_core::note::NoteTarget {
        provider,
        model,
        api_key,
        thinking,
        language,
    }))
}

/// 一次旁路请求要用的模型配置：provider / model / key / thinking / system。
///
/// 五元组写成 `type`：`clippy::type_complexity` 在 `-D warnings` 下会红，
/// 而拆成一个结构体反而多一层要跟着改的东西。
type ModelTarget = (
    ProviderConfig,
    String,
    Option<nmoi_core::runtime::ApiKey>,
    nmoi_core::provider::ThinkingSetting,
    Option<String>,
);

/// `summary` 与 `note` 共用的那一半：provider / model / key / thinking / system。
///
/// 抽出来是因为两处字段**一字不差**。各写一遍的话，加一个字段就得记得改两处，
/// 而漏掉的那一处不会报错——它只是静默地不生效。
fn parse_model_target(row: &Value, key: &str) -> FfiResult<ModelTarget> {
    let provider = row
        .get("provider")
        .ok_or_else(|| bad(&format!("{key}.provider"), "是必填的"))?;
    let id = provider
        .get("id")
        .and_then(Value::as_str)
        .unwrap_or("summary");
    let kind = parse_provider_kind(
        provider
            .get("kind")
            .and_then(Value::as_str)
            .unwrap_or("openai_compatible"),
    )?;
    let base = provider
        .get("base_url")
        .and_then(Value::as_str)
        .unwrap_or("");
    if base.trim().is_empty() {
        return Err(bad(&format!("{key}.provider.base_url"), "不能是空的"));
    }
    let model = row
        .get("model")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim();
    if model.is_empty() {
        return Err(bad(&format!("{key}.model"), "是必填的"));
    }
    let api_key = provider
        .get("api_key")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|key| !key.is_empty())
        .map(|key| nmoi_core::runtime::ApiKey::new(key.to_string()));
    // API 路径与 Vertex 的项目 / 区域（D644）：模型级自定义也走这一条。
    let mut config = ProviderConfig::new(id, kind, base);
    config.api_path = provider
        .get("api_path")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_string);
    config.project = provider
        .get("project")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_string);
    config.region = provider
        .get("region")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_string);
    let thinking = thinking_setting(
        kind,
        row.get("thinking").and_then(Value::as_str).unwrap_or(""),
    )?;
    // 全局系统提示词（D318）：摘要是"所有角色共用"那一层的使用者之一。
    let system = row
        .get("system")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_string);
    Ok((config, model.to_string(), api_key, thinking, system))
}

/// 补工具描述（D577）。**手动触发、隔离请求**。
///
/// 入参：`{storage, session, note:{provider:{…},model,thinking?,language?}, limit?}`。
///
/// 出参：`{filled:[{message,part,note}], remaining, considered}`。
/// 调用方据此说"补了 N 条、还剩 M 条"——只说"完成了"的话，
/// 用户没法判断它是补完了一批还是只补了一条。
///
/// # 三个判据
///
/// 1. **从新到旧**：用户定的"从最新的工具请求开始补"。最新的那几条最可能
///    被马上看到，先补它们，用户不用等一整轮。
/// 2. **补到上下文断点为止**：断点以上的块不在当前上下文里，补了也没人看。
/// 3. **跳过已经有描述的块**：用户可能手改过，重跑不该覆盖。
///
/// # 为什么是隔离请求
///
/// 用户 2026-12-15：「补描述过程的上下文不会落到实际聊天中」。
/// 这里只发一次 `complete()`：不建消息、不进历史、不占预算，
/// 写回的只有那些块的 `note` 字段。
#[no_mangle]
pub extern "C" fn nmoi_notes_fill_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("配置不是合法 JSON：{error}"))
        })?;
        let storage_id = required_u64(&root, "storage")?;
        let session_text = required_str(&root, "session")?;
        let session = session_text
            .parse::<nmoi_core::ids::SessionId>()
            .map_err(|_| FfiError::new("id", format!("session `{session_text}` 不是会话 id")))?;
        let Some(target) = parse_note_target(&root)? else {
            return Err(FfiError::new(
                "bad_argument",
                "缺 `note`：补描述要指定用哪个模型（与摘要同一套形状）",
            ));
        };
        // 一次最多补几条。默认就是 `BATCH`——界面不传时按标准批大小走。
        let limit = root
            .get("limit")
            .and_then(Value::as_u64)
            .map(|value| value as usize)
            .filter(|value| *value > 0)
            .unwrap_or(nmoi_core::note::BATCH);

        let mut storage = Storage::attach(storage_path(storage_id)?)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        let units = storage
            .load_units(session)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        let dividers = storage
            .load_dividers(session)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        // 断点位置是 **unit 索引**；先按它切，再摊成消息——两边索引天然对齐。
        // 直接拿 unit 索引去切消息列表的话，一个 unit 多条消息时会切错地方。
        let floor = nmoi_core::divider::window_start(&units, &dividers);
        let history = nmoi_core::repair::normalize(&units[floor.min(units.len())..]);
        let pending = nmoi_core::note::pending_notes(&history, 0);
        let considered = pending.len();
        if pending.is_empty() {
            return Ok(json!({ "filled": [], "remaining": 0, "considered": 0 }));
        }

        let client = crate::proxy::client();
        let picked: Vec<nmoi_core::note::Candidate> = pending.iter().take(limit).cloned().collect();
        let lines = nmoi_core::note::run(&client, &target, &picked)
            .map_err(|message| FfiError::new("note", message))?;

        let mut filled = Vec::new();
        for (index, note) in lines {
            let Some(candidate) = picked.get(index.saturating_sub(1)) else {
                continue;
            };
            match storage.set_tool_note(
                session,
                candidate.message.clone(),
                &candidate.part,
                Some(&note),
            ) {
                Ok(true) => filled.push(json!({
                    "message": candidate.message.to_string(),
                    "part": candidate.part,
                    "note": note,
                })),
                // 找不到那一块（并发删了会话之类）：跳过，不报错——
                // 一条补不上不该让整批失败。
                Ok(false) => {}
                Err(error) => {
                    return Err(FfiError::new("storage", error.to_string()));
                }
            }
        }
        let remaining = considered.saturating_sub(filled.len());
        Ok(json!({
            "filled": filled,
            "remaining": remaining,
            "considered": considered,
        }))
    })
}

/// 改一条工具块的描述（D577）。界面手动编辑走这里。
///
/// 入参：`{storage, session, message, part, note}`。`note` 为空串 = 清空。
/// 出参：`{changed:bool}`。
#[no_mangle]
pub extern "C" fn nmoi_note_set_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("配置不是合法 JSON：{error}"))
        })?;
        let storage_id = required_u64(&root, "storage")?;
        let session_text = required_str(&root, "session")?;
        let session = session_text
            .parse::<nmoi_core::ids::SessionId>()
            .map_err(|_| FfiError::new("id", format!("session `{session_text}` 不是会话 id")))?;
        let message_text = required_str(&root, "message")?;
        let message = message_text
            .parse::<nmoi_core::ids::MessageId>()
            .map_err(|_| FfiError::new("id", format!("message `{message_text}` 不是消息 id")))?;
        let part = required_str(&root, "part")?;
        let note = root.get("note").and_then(Value::as_str).unwrap_or("");

        let mut storage = Storage::attach(storage_path(storage_id)?)
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        let changed = storage
            .set_tool_note(session, message, &part, Some(note))
            .map_err(|error| FfiError::new("storage", error.to_string()))?;
        Ok(json!({ "changed": changed }))
    })
}

#[no_mangle]
pub extern "C" fn nmoi_complete_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("配置不是合法 JSON：{error}"))
        })?;
        if !root.is_object() {
            return Err(bad("config", "必须是一个 JSON 对象"));
        }
        let provider = field(&root, "provider").ok_or_else(|| bad("provider", "是必填的"))?;
        if !provider.is_object() {
            return Err(bad("provider", "必须是对象"));
        }
        let provider_id = optional_str(provider, "id")?.unwrap_or_else(|| "ffi".to_string());
        let kind = parse_provider_kind(&required_str(provider, "kind")?)?;
        let base_url = required_str(provider, "base_url")?;
        let api_key = optional_str(provider, "api_key")?;
        let model = required_str(&root, "model")?;
        let prompt = required_str(&root, "prompt")?;
        if prompt.trim().is_empty() {
            return Err(bad("prompt", "不能是空串"));
        }
        let system = optional_str(&root, "system")?;
        let max_tokens = optional_u64(&root, "max_tokens")?.map(|value| value as u32);
        let temperature = optional_f32(&root, "temperature")?;

        let mut turns: Vec<(Role, String)> = Vec::with_capacity(2);
        if let Some(system) = system.as_deref() {
            turns.push((Role::System, system.to_string()));
        }
        turns.push((Role::User, prompt.clone()));
        // 这个角色自己的世界书（D313）：界面已经按勾选筛过一遍，这里只按位置注入。
        if let Some(text) = optional_str(&root, "lorebook")?.filter(|text| !text.trim().is_empty())
        {
            turns = inject_lorebook(turns, &text, &nmoi_core::vars::VarTable::new(Vec::new()))?;
        }
        let turns: Vec<(Role, &str)> = turns
            .iter()
            .map(|(role, text)| (*role, text.as_str()))
            .collect();

        let api_path = optional_str(provider, "api_path")?;
        let project = optional_str(provider, "project")?;
        let region = optional_str(provider, "region")?;
        let mut provider = ProviderConfig::new(provider_id, kind, base_url);
        provider.api_path = api_path;
        provider.project = project;
        provider.region = region;
        let mut request = ChatRequest::from_turns(provider, model, &turns).without_stream();
        if let Some(key) = api_key.as_deref() {
            if !key.trim().is_empty() {
                request = request.api_key(key);
            }
        }
        if let Some(tokens) = max_tokens {
            request = request.max_tokens(tokens);
        }
        if let Some(temperature) = temperature {
            request = request.temperature(temperature);
        }
        // 思考强度（D313）：跟 turn 那边同一套档位，只是没有"这个模型支持哪些"的白名单
        // ——角色的模型没在这一次调用里带过来，写了的档位就照发。
        if let Some(level) = optional_str(&root, "thinking")? {
            request = apply_complete_thinking(request, kind, level.trim())?;
        }
        // 图片挂在那条用户消息上（`images` 按消息 id 索引）。视觉覆盖要用它：
        // 一张图 + 一段固定提示词 → 一段文字。
        let images = parse_images(text)?;
        if !images.is_empty() {
            let target = request
                .messages
                .iter()
                .rev()
                .find(|message| message.role == Role::User)
                .map(|message| message.id.clone());
            if let Some(id) = target {
                request.images.push((id, images));
            }
        }

        let client = crate::proxy::client();
        let done = client.complete(&request).map_err(|error| {
            FfiError::new("complete", error.to_string()).with_status(error.http_status())
        })?;
        Ok(json!({
            "text": done.text,
            "reasoning": done.reasoning,
            "finish": done.finish.as_str(),
            "usage": {
                "prompt": done.usage.prompt_tokens,
                "completion": done.usage.completion_tokens,
            },
        }))
    })
}

/// 校验一份子助手名单（D176）：`[{owner, id, description}, …]` → `{ok, problems:[{kind, message}]}`。
///
/// 为什么单独给一条而不是塞进 `turn_run` 的解析里：**保存时就要拦住重名**，
/// 而保存那一刻没有请求、也没有工作区，只需要一条纯检查。
/// `owner` 是填了这个 ID 的助手 id，用来把"和谁撞了"说出来——
/// 只说"id 重复"的话，用户得自己一条条翻。
#[no_mangle]
pub extern "C" fn nmoi_vars_validate_json(list: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(list, "list")?;
        let value: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("名单不是合法 JSON：{error}"))
        })?;
        let Some(items) = value.as_array() else {
            return Err(FfiError::new("bad_argument", "名单必须是数组"));
        };
        let mut entries: Vec<(String, nmoi_core::vars::SubAgentEntry)> =
            Vec::with_capacity(items.len());
        for (index, item) in items.iter().enumerate() {
            if !item.is_object() {
                return Err(bad(&format!("list[{index}]"), "必须是对象"));
            }
            entries.push((
                required_str(item, "owner")?,
                nmoi_core::vars::SubAgentEntry {
                    id: required_str(item, "id")?,
                    description: required_str(item, "description")?,
                },
            ));
        }
        let problems = nmoi_core::vars::validate(&entries);
        Ok(json!({
            "ok": problems.is_empty(),
            "problems": problems
                .iter()
                .map(|problem| json!({
                    "kind": match problem {
                        nmoi_core::vars::Problem::BadId(_) => "bad_id",
                        nmoi_core::vars::Problem::Duplicate { .. } => "duplicate",
                        nmoi_core::vars::Problem::EmptyDescription(_) => "empty_description",
                    },
                    "message": problem.describe(),
                }))
                .collect::<Vec<Value>>(),
        }))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    // ---- D573：日志缓冲的取走语义（审查第 7 条）----------------------------

    /// 取走即清空：同一批不会被写两遍。
    #[test]
    fn draining_the_log_buffer_empties_it() {
        push_log(nmoi_core::eventlog::Channel::Context, "Assemble", "第一批");
        let first = nmoi_log_drain_json();
        let text = unsafe { std::ffi::CStr::from_ptr(first) }
            .to_string_lossy()
            .to_string();
        unsafe { drop(std::ffi::CString::from_raw(first)) };
        assert!(text.contains("第一批"), "{text}");

        // 再取一次：那一批已经没了。
        let second = nmoi_log_drain_json();
        let again = unsafe { std::ffi::CStr::from_ptr(second) }
            .to_string_lossy()
            .to_string();
        unsafe { drop(std::ffi::CString::from_raw(second)) };
        assert!(!again.contains("第一批"), "取走之后不该还在：{again}");
        assert!(again.contains("\"rows\":[]"), "{again}");
    }

    /// 满了丢最旧的：丢掉最新的会让"刚才那次为什么失败"直接看不见。
    #[test]
    fn the_buffer_drops_the_oldest_row_when_full() {
        // 先清干净（别的测试可能留了东西）。
        let _ = nmoi_log_drain_json();
        for index in 0..(LOG_BUFFER_MAX + 3) {
            push_log(
                nmoi_core::eventlog::Channel::Request,
                "Http",
                &format!("第 {index} 条"),
            );
        }
        let rows = log_rows_lock();
        assert_eq!(rows.len(), LOG_BUFFER_MAX, "缓冲不该超过上限");
        assert!(
            rows.front()
                .map(|row| row.message.contains("第 3 条"))
                .unwrap_or(false),
            "最旧的三条该被丢掉，实际第一条是：{:?}",
            rows.front().map(|row| &row.message)
        );
        assert!(
            rows.back()
                .map(|row| row
                    .message
                    .contains(&format!("第 {} 条", LOG_BUFFER_MAX + 2)))
                .unwrap_or(false),
            "最新的那条必须还在"
        );
    }

    /// 两条通道各自带着自己的名字出去——Kotlin 侧按它分派到不同的文件。
    #[test]
    fn both_channels_come_out_with_their_own_names() {
        let _ = nmoi_log_drain_json();
        push_log(nmoi_core::eventlog::Channel::Context, "Assemble", "组装");
        push_log(nmoi_core::eventlog::Channel::Request, "Http", "请求");

        let raw = nmoi_log_drain_json();
        let text = unsafe { std::ffi::CStr::from_ptr(raw) }
            .to_string_lossy()
            .to_string();
        unsafe { drop(std::ffi::CString::from_raw(raw)) };
        assert!(text.contains("\"channel\":\"context\""), "{text}");
        assert!(text.contains("\"channel\":\"request\""), "{text}");
    }
    use std::ffi::{c_char, CStr, CString};
    use std::ptr;

    /// D540：按档位的 JSON 覆盖，三件事——认得的键留下、空对象丢掉、写歪的点名。
    #[test]
    fn thinking_tiers_are_parsed_and_checked() {
        use serde_json::json;

        let ok = parse_thinking_tiers(&json!({
            "thinking_tiers": {
                "none": {"thinking": {"type": "disabled"}, "reasoning_effort": "none"},
                "off": {"a": 1},
                "HIGH": {"b": 2},
                "low": {}
            }
        }))
        .expect("认得的键不该报错");
        assert_eq!(ok.len(), 3, "空对象要丢掉：{ok:?}");
        assert!(ok.contains_key("none"));
        assert!(ok.contains_key("off"));
        assert!(ok.contains_key("high"), "键统一小写");

        // 没有这一格 = 空表，不报错
        assert!(parse_thinking_tiers(&json!({})).unwrap().is_empty());
        assert!(parse_thinking_tiers(&json!({"thinking_tiers": null}))
            .unwrap()
            .is_empty());

        // 拼错的键：点名报错，别留着永远匹配不上
        let bad_key = parse_thinking_tiers(&json!({"thinking_tiers": {"hgih": {"a": 1}}}))
            .expect_err("拼错的键要报错");
        assert!(bad_key.message.contains("hgih"), "{bad_key:?}");

        // 值不是对象：也报错
        let bad_value = parse_thinking_tiers(&json!({"thinking_tiers": {"high": "high"}}))
            .expect_err("值不是对象要报错");
        assert!(bad_value.message.contains("high"), "{bad_value:?}");
    }

    /// 取回 `*mut c_char`：断言非 null、解析成 Value、释放。
    fn read_json(pointer: *mut c_char) -> Value {
        assert!(!pointer.is_null(), "JSON 函数不允许返回 null");
        let text = unsafe { CStr::from_ptr(pointer) }
            .to_str()
            .expect("JSON 是 UTF-8")
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        serde_json::from_str(&text).expect("返回值必须是合法 JSON")
    }

    fn parse(text: &str) -> FfiResult<TurnInput> {
        parse_config(text)
    }

    /// 两条压缩线（D274）：给了就覆盖默认；绝对线不许低于建议线。
    #[test]
    fn the_two_compression_lines_come_from_the_input() {
        // 不传 = core 的默认（0.45 / 0.55），旧调用方一个字都不用改。
        let defaults = trigger(None, None);
        assert!((defaults.suggest.percent_of(1) - 0.45).abs() < 1e-9);
        assert!((defaults.absolute.percent_of(1) - 0.55).abs() < 1e-9);

        let custom = trigger(Some(0.6), Some(0.85));
        assert!((custom.suggest.percent_of(1) - 0.6).abs() < 1e-9);
        assert!((custom.absolute.percent_of(1) - 0.85).abs() < 1e-9);

        // 绝对线写低了：抬到建议线，不然建议线永远轮不到。
        let inverted = trigger(Some(0.8), Some(0.5));
        assert!((inverted.absolute.percent_of(1) - 0.8).abs() < 1e-9);
    }

    /// `envir` 要五个路径，缺一个就点名（D172）。这条不是洁癖：
    /// 少一个字段拼出来的命令行会让 proot 在真机上给一句看不懂的错。
    #[test]
    fn envir_needs_all_five_paths() {
        let full = json!({"envir": {
            "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
            "rootfs": "/a/rootfs", "tmp": "/a/tmp"
        }});
        let spec = parse_envir(&full)
            .expect("五个都在应当解析出来")
            .expect("Some");
        assert_eq!(spec.proot.to_string_lossy(), "/a/proot");
        assert_eq!(spec.rootfs.to_string_lossy(), "/a/rootfs");

        assert!(parse_envir(&json!({})).expect("没有就不管").is_none());

        let missing = json!({"envir": {"proot": "/a/proot"}});
        let error = parse_envir(&missing).expect_err("缺字段要报错");
        assert!(
            error.message.contains("envir.loader"),
            "报错要点名缺的是哪个：{}",
            error.message
        );
        assert!(spec.resolv.is_none(), "没写 resolv 就是没有（D173）");
    }

    /// `resolv` 可选，但给了就不能是空串或非字符串（D173）：
    /// 空串会让 proot 收到 `-b :/etc/resolv.conf`，那条报错里看不出是谁的问题。
    #[test]
    fn resolv_is_optional_but_not_garbage() {
        let base = json!({
            "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
            "rootfs": "/a/rootfs", "tmp": "/a/tmp",
            "resolv": "/a/envir/resolv.conf"
        });
        let spec = parse_envir(&json!({ "envir": base }))
            .expect("给了就解析")
            .expect("Some");
        assert_eq!(
            spec.resolv
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            Some("/a/envir/resolv.conf".to_string())
        );

        for broken in [json!(""), json!(42)] {
            let mut value = json!({
                "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
                "rootfs": "/a/rootfs", "tmp": "/a/tmp"
            });
            value["resolv"] = broken.clone();
            let error = parse_envir(&json!({ "envir": value })).expect_err("要报错");
            assert!(
                error.message.contains("envir.resolv"),
                "报错要点名 envir.resolv：{}",
                error.message
            );
        }
    }

    /// 系统提示词里的名单占位符（D176）：解析完就该能替出来，而且不需要联网。
    #[test]
    fn sub_agents_fill_the_placeholder_in_the_system_prompt() {
        let mut config: Value = serde_json::from_str(&minimal()).unwrap();
        config["system"] = json!("你可以调用这些子助手：\n<var><sub_agent_info></var>");
        config["sub_agents"] = json!([
            {"id": "test_agent", "description": "test"},
            {"id": "test_agent2", "description": "test"}
        ]);
        let input = parse(&config.to_string()).expect("应当解析出来");
        assert_eq!(input.sub_agents.len(), 2);
        let table = nmoi_core::vars::VarTable::new(input.sub_agents.clone());
        let text = nmoi_core::vars::replace(input.system.as_deref().expect("system 在"), &table);
        assert!(
            text.starts_with("你可以调用这些子助手：\n{\n---\nid:test_agent"),
            "{text}"
        );
        assert!(text.contains("id:test_agent2"), "{text}");
        // 没有登记过占位符的文本原样保留（这是绝大多数情况）。
        assert_eq!(nmoi_core::vars::replace("普通一句", &table), "普通一句");
    }

    /// 名单本身的两类错要在解析时就拦：形状不对、重名（重名 = 主 AGENT 会随机调一个）。
    #[test]
    fn bad_sub_agent_entries_are_rejected_at_parse_time() {
        let mut bad_shape: Value = serde_json::from_str(&minimal()).unwrap();
        bad_shape["sub_agents"] = json!([{"id": "Test_Agent", "description": "x"}]);
        let error = parse(&bad_shape.to_string()).expect_err("大写 id 不行");
        assert!(error.message.contains("Test_Agent"), "{}", error.message);

        let mut duplicated: Value = serde_json::from_str(&minimal()).unwrap();
        duplicated["sub_agents"] = json!([
            {"id": "writer", "description": "a"},
            {"id": "writer", "description": "b"}
        ]);
        let error = parse(&duplicated.to_string()).expect_err("重名要报错");
        assert!(error.message.contains("重复"), "{}", error.message);

        let mut not_array: Value = serde_json::from_str(&minimal()).unwrap();
        not_array["sub_agents"] = json!("writer");
        let error = parse(&not_array.to_string()).expect_err("必须是数组");
        assert!(error.message.contains("数组"), "{}", error.message);
    }

    /// 语音现状（0.17c）：这一段错了要点名到具体那一格，别让人猜。
    #[test]
    fn voice_parsing_names_the_bad_field() {
        let bad = json!({
            "voice": { "tts": { "name": "x", "provider": "openai", "model": 5 } }
        });
        let error = parse_voice(&bad).expect_err("model 不是字符串要报错");
        assert!(
            error.message.contains("voice.tts.model"),
            "{}",
            error.message
        );

        let absent = parse_voice(&json!({})).expect("没这一段就不管");
        assert!(absent.is_none());
        let nulled = parse_voice(&json!({ "voice": null })).expect("null 与没给一样");
        assert!(nulled.is_none());
    }

    /// 词表路径（D492）：给了且能读，返回那一份；不给、给空串、读不到，一律 `None`。
    ///
    /// 判据是"**不因为词表坏了让这一轮失败**"：它是"算得更准"，不是"能不能跑"。
    #[test]
    fn tokenizer_path_is_optional_and_never_fatal() {
        // 没给 / 给空串：`None`，不报错。
        assert!(parse_tokenizer(&json!({})).is_none());
        assert!(parse_tokenizer(&json!({ "tokenizer": "" })).is_none());
        assert!(parse_tokenizer(&json!({ "tokenizer": "   " })).is_none());
        // 不是字符串：也当没给（配置是界面拼的，类型错不该中断一轮对话）。
        assert!(parse_tokenizer(&json!({ "tokenizer": 42 })).is_none());
        // 路径不存在：仍然 `None`，不是 panic 也不是 Err。
        assert!(parse_tokenizer(&json!({ "tokenizer": "/nonexistent/x.json" })).is_none());

        // 真给一份能解析的：拿到的就是这个文件。
        let dir = std::env::temp_dir().join(format!("nmoi-tok-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("建临时目录");
        let path = dir.join("t.json");
        std::fs::write(
            &path,
            r#"{"added_tokens":[],"normalizer":null,
                "pre_tokenizer":{"type":"ByteLevel","add_prefix_space":false,"use_regex":true},
                "model":{"type":"BPE","vocab":{"h":0,"e":1,"l":2,"o":3,"hello":4},
                         "merges":["h e","he ll","hell o"]}}"#,
        )
        .expect("写词表");
        let loaded = parse_tokenizer(&json!({ "tokenizer": path.to_str().unwrap() }))
            .expect("这份词表该能用");
        // 判据是"它真的在数"，不是"数出某个特定值"：这一份是手写的小词表，
        // 具体的切法由合并表决定，钉死一个数字只会让这条测试变成"我上次数了几"。
        assert!(loaded.count("hello") > 0);
        // 再取一次：走缓存，拿到的是同一个地址（按路径 + 大小 + mtime 命中）。
        let again = parse_tokenizer(&json!({ "tokenizer": path.to_str().unwrap() }))
            .expect("第二次也该能用");
        assert!(
            std::ptr::eq(loaded, again),
            "同一份文件必须命中缓存，而不是再解析一遍"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// 面板上关掉的工具名只认字符串，写错一个类型就要点名（0.17e）。
    #[test]
    fn tools_off_is_a_list_of_names() {
        let input = with_extra(json!({ "tools_off": ["read_file", "Speak"] }));
        assert_eq!(
            input.tools_off,
            vec!["read_file".to_string(), "Speak".to_string()]
        );

        let mut broken: Value = serde_json::from_str(&minimal()).unwrap();
        broken["tools_off"] = json!([1, 2]);
        let error = parse(&broken.to_string()).expect_err("不是字符串要报错");
        assert!(error.message.contains("tools_off"), "{}", error.message);

        let empty = with_extra(json!({}));
        assert!(empty.tools_off.is_empty());
    }

    /// 配了东西才开 `Voice` 这一位；没配时 `Voice-Caps` 连声明都不该出现。
    #[test]
    fn voice_capability_follows_the_configured_entries() {
        let off = with_extra(json!({}));
        assert!(!policy_for(&off).allows(nmoi_core::policy::Capability::Voice));

        let on = with_extra(json!({
            "voice": { "tts": { "name": "本机", "provider": "system", "voice": "跟随系统" } }
        }));
        assert!(policy_for(&on).allows(nmoi_core::policy::Capability::Voice));

        // 只装了声库、没有引擎：唱不了，也不该占用一个声明位。
        let sing_only = with_extra(json!({
            "voice": { "sing": { "ready": false, "bank": "EcklDaTiger", "reason": "引擎还没接" } }
        }));
        assert!(!policy_for(&sing_only).allows(nmoi_core::policy::Capability::Voice));
    }

    fn minimal() -> String {
        json!({
            "storage": 1,
            "session": "018f0000-0000-7000-8000-000000000000",
            "provider": {"kind": "openai_compatible", "base_url": "http://127.0.0.1:1/v1"},
            "model": "test-model",
            "user_text": "在吗",
        })
        .to_string()
    }

    /// 往 `minimal()` 上叠一块 `annotations`（D472）。
    fn with_annotations(annotations: &str) -> String {
        let mut root: Value = serde_json::from_str(&minimal()).unwrap();
        root["annotations"] = Value::String(annotations.to_string());
        root.to_string()
    }

    /// 作者注释与示例消息（D472）：那一份 JSON 要真的解析出来。
    ///
    /// 只验"解析成功"不够——解析出来忘了往下传，症状是"配了但不生效"，
    /// 而那与"没配"在界面上长得一模一样。往下传那一段由 core 的
    /// `author_note_lands_after_the_system_prompt` 那组用例钉住。
    #[test]
    fn annotations_reach_the_request() {
        let raw = with_annotations(
            &serde_json::json!({
                "note": {"content": "记得保持语气", "at_top": true},
                "examples": {"messages": [
                    {"from_user": true, "text": "你好"},
                    {"from_user": false, "text": "你好呀"}
                ]}
            })
            .to_string(),
        );
        let input = parse(&raw).expect("该解析得过");
        let annotations = input.annotations.as_ref().expect("annotations 该在");
        assert!(annotations.is_set());
        assert_eq!(annotations.note.content, "记得保持语气");
        assert_eq!(annotations.examples.messages.len(), 2);
    }

    /// 没传 `annotations`：老客户端行为不变（`None`，一条都不插）。
    #[test]
    fn missing_annotations_is_none() {
        let input = parse(&minimal()).expect("该解析得过");
        assert!(input.annotations.is_none());
    }

    /// 坏 JSON 要点名报错，不静默当成"没配"。
    ///
    /// `kind` 与别的字段解析错一样是 `bad_argument`（那是绑定层 switch 的稳定词表）；
    /// **字段名在 message 里**——用户看到的是一句人话，不是"配置不对"。
    /// 预设对话信息（D640）：字符串与数组都收；坏 role 点名报错。
    #[test]
    fn preset_messages_parse_from_string_or_array() {
        let mut as_string: Value = serde_json::from_str(&minimal()).unwrap();
        as_string["preset_messages"] = json!(r#"[{"role":"user","text":"开场白"}]"#);
        let input = parse(&as_string.to_string()).expect("字符串该过");
        assert_eq!(input.preset_messages.as_ref().unwrap().messages.len(), 1);

        let mut as_array: Value = serde_json::from_str(&minimal()).unwrap();
        as_array["preset_messages"] = json!([{"role": "assistant", "text": "你好"}]);
        let input = parse(&as_array.to_string()).expect("数组该过");
        assert_eq!(
            input.preset_messages.as_ref().unwrap().messages[0].role,
            "assistant"
        );

        let mut bad: Value = serde_json::from_str(&minimal()).unwrap();
        bad["preset_messages"] = json!(r#"[{"role":"system","text":"x"}]"#);
        let error = parse(&bad.to_string()).expect_err("坏 role 该被拒");
        assert_eq!(error.kind, "bad_argument");
        assert!(
            error.message.contains("preset_messages"),
            "{}",
            error.message
        );

        let input = parse(&minimal()).expect("没传就是 None");
        assert!(input.preset_messages.is_none());
    }

    /// 发送时间后缀（D642）：给了就带、空串当没给。
    #[test]
    fn user_time_suffix_is_optional() {
        let mut root: Value = serde_json::from_str(&minimal()).unwrap();
        root["user_time_suffix"] = json!("\n[发送时间：2026-12-29 09:46]");
        let input = parse(&root.to_string()).expect("该过");
        assert_eq!(
            input.user_time_suffix.as_deref(),
            Some("\n[发送时间：2026-12-29 09:46]")
        );
        let mut blank: Value = serde_json::from_str(&minimal()).unwrap();
        blank["user_time_suffix"] = json!("  ");
        let input = parse(&blank.to_string()).expect("空串当没给");
        assert!(input.user_time_suffix.is_none());
    }

    /// 自定义 API 路径与 Vertex（D644）：三个字段要一路传到 `ProviderConfig` 上。
    #[test]
    fn api_path_and_vertex_fields_reach_the_provider() {
        let mut root: Value = serde_json::from_str(&minimal()).unwrap();
        root["provider"] = json!({
            "id": "p1",
            "kind": "vertex",
            "base_url": "https://us-central1-aiplatform.googleapis.com/v1",
            "api_path": "/projects/{project}/locations/{region}/publishers/google/models/{model}:generateContent",
            "project": "proj",
            "region": "us-central1",
            "api_key": "ya29.token",
        });
        let input = parse(&root.to_string()).expect("vertex 该认");
        assert_eq!(input.provider_kind, ProviderKind::Vertex);
        let provider = provider_config(&input);
        assert_eq!(
            provider.api_path.as_deref(),
            Some("/projects/{project}/locations/{region}/publishers/google/models/{model}:generateContent")
        );
        assert_eq!(provider.project.as_deref(), Some("proj"));
        assert_eq!(provider.region.as_deref(), Some("us-central1"));
        assert_eq!(
            provider.chat_url("gemini-2.5-pro"),
            "https://us-central1-aiplatform.googleapis.com/v1/projects/proj/locations/us-central1/publishers/google/models/gemini-2.5-pro:generateContent"
        );
        assert_eq!(
            provider.chat_url_stream("gemini-2.5-pro"),
            "https://us-central1-aiplatform.googleapis.com/v1/projects/proj/locations/us-central1/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse"
        );

        // 单端点自定义路径：原样透传，不填就没有
        let mut plain: Value = serde_json::from_str(&minimal()).unwrap();
        plain["provider"]["api_path"] = json!("/custom/chat");
        let input = parse(&plain.to_string()).expect("该过");
        assert_eq!(
            provider_config(&input).api_path.as_deref(),
            Some("/custom/chat")
        );
        let bare = parse(&minimal()).expect("该过");
        assert!(provider_config(&bare).api_path.is_none());
    }

    #[test]
    fn broken_annotations_are_refused_by_name() {
        let error = parse(&with_annotations("{不是 JSON")).expect_err("坏 JSON 该被拒");
        assert_eq!(error.kind, "bad_argument");
        assert!(error.message.contains("annotations"), "{}", error.message);
    }

    /// 配置解析的错必须**指明字段**：UI 那边拿到的是一句人话，不是"配置不对"。
    #[test]
    fn missing_fields_name_themselves() {
        let broken = minimal().replace("\"model\":\"test-model\",", "");
        let error = parse(&broken).unwrap_err();
        assert_eq!(error.kind, "bad_argument");
        assert!(error.message.contains("`model`"), "{}", error.message);
    }

    /// 在最小配置上打几个字段，得到一个 TurnInput。
    fn with_extra(patch: Value) -> TurnInput {
        let mut value: Value = serde_json::from_str(&minimal()).unwrap();
        if let Some(object) = patch.as_object() {
            for (key, item) in object {
                value[key] = item.clone();
            }
        }
        parse(&value.to_string()).unwrap()
    }

    /// D577：文本协议那一段也要带 `title` 参数（三态里只有"启用"给）。
    #[test]
    fn text_protocol_system_carries_the_note_param() {
        let registry = ToolRegistry::workspace_defaults();
        let off = with_extra(json!({
            "workspace": 1,
            "supports_tools": false,
            "tool_notes": false,
        }));
        let policy = policy_for(&off);
        let (system, text_tools) = text_protocol_system(None, &off, &registry, &policy);
        assert!(text_tools);
        let body = system.expect("文本协议要有说明");
        assert!(!body.contains("\"title\""), "{body}");

        let on = with_extra(json!({
            "workspace": 1,
            "supports_tools": false,
            "tool_notes": true,
        }));
        let policy = policy_for(&on);
        let (system, _) = text_protocol_system(None, &on, &registry, &policy);
        let body = system.expect("文本协议要有说明");
        assert!(body.contains("\"title\""), "{body}");
        assert!(body.contains(nmoi_core::tools::NOTE_HINT), "{body}");
    }

    fn thinking_of(input: &TurnInput) -> FfiResult<ChatRequest> {
        apply_thinking(
            ChatRequest::new(
                ProviderConfig::new("p", input.provider_kind, "http://127.0.0.1:1/v1"),
                "m",
            ),
            input,
        )
    }

    /// `auto` = 一个字段都不注；给了档位 = 真的落到 `thinking.effort` 上。
    #[test]
    fn thinking_levels_land_on_the_request() {
        let auto = with_extra(json!({ "thinking": "auto" }));
        assert_eq!(thinking_of(&auto).unwrap().thinking.effort, None);

        let high = with_extra(json!({ "thinking": "high" }));
        let request = thinking_of(&high).unwrap();
        assert_eq!(request.thinking.effort, Some(ThinkingEffort::High));
        // 没填方言：按供应商类型推（兼容系 = `reasoning_effort`）。
        assert_eq!(request.thinking.field, ThinkingField::OpenAiEffort);

        let off = with_extra(json!({ "thinking": "off" }));
        assert_eq!(thinking_of(&off).unwrap().thinking.effort, None);

        let broken = with_extra(json!({ "thinking": "超高" }));
        assert!(thinking_of(&broken).is_err());
    }

    /// 方言与默认档（D201 第四片）：方言改字段族，`auto` 落到模型的默认档上。
    #[test]
    fn dialect_and_default_effort_are_wired() {
        let custom = with_extra(json!({
            "thinking": "auto",
            "thinking_field": "anthropic_effort",
            "thinking_default": "medium",
        }));
        let request = thinking_of(&custom).unwrap();
        assert_eq!(request.thinking.field, ThinkingField::AnthropicEffort);
        assert_eq!(request.thinking.effort, Some(ThinkingEffort::Medium));

        // 助手页明确要的那一档优先于模型默认档。
        let explicit = with_extra(json!({
            "thinking": "low",
            "thinking_default": "medium",
        }));
        assert_eq!(
            thinking_of(&explicit).unwrap().thinking.effort,
            Some(ThinkingEffort::Low)
        );
    }

    /// 模型勾了"支持的级别"之后，别的档位要**当场报错并点名**，不许悄悄改成最近的一档。
    #[test]
    fn unsupported_effort_names_the_allowed_set() {
        let input = with_extra(json!({
            "thinking": "high",
            "thinking_efforts": ["low", "medium"],
        }));
        let error = thinking_of(&input).unwrap_err();
        assert!(error.message.contains("high"), "{}", error.message);
        assert!(error.message.contains("low"), "{}", error.message);
        assert!(error.message.contains("medium"), "{}", error.message);

        let ok = with_extra(json!({
            "thinking": "medium",
            "thinking_efforts": ["low", "medium"],
        }));
        assert!(thinking_of(&ok).is_ok());

        // 空数组 = 没数据 = 不限制（不是"一档都不支持"）。
        let unconstrained = with_extra(json!({ "thinking": "max", "thinking_efforts": [] }));
        assert_eq!(
            thinking_of(&unconstrained).unwrap().thinking.effort,
            Some(ThinkingEffort::Max)
        );
    }

    /// 「允许关闭 = 不能关」时，显式 `off` 要拦住；`null`（不知道）沿用老行为。
    #[test]
    fn closing_thinking_can_be_refused_by_the_model() {
        let refused = with_extra(json!({
            "thinking": "off",
            "thinking_allow_disable": false,
        }));
        let error = thinking_of(&refused).unwrap_err();
        assert!(error.message.contains("不允许关闭"), "{}", error.message);

        let unknown = with_extra(json!({ "thinking": "off" }));
        assert!(thinking_of(&unknown).is_ok());
    }

    /// 自定义 Header：保留字、重名、换行都在解析处拦住；空名当"还没填"直接忽略。
    #[test]
    fn headers_are_guarded() {
        let good = parse_headers(&json!({
            "headers": [
                {"name": "X-Foo", "value": "bar"},
                {"name": "", "value": "还没填名字"},
            ]
        }))
        .unwrap();
        assert_eq!(good, vec![("X-Foo".to_string(), "bar".to_string())]);

        for broken in [
            json!({"headers": [{"name": "Host", "value": "evil"}]}),
            json!({"headers": [{"name": "X-A", "value": "1"}, {"name": "x-a", "value": "2"}]}),
            json!({"headers": [{"name": "X A", "value": "1"}]}),
            json!({"headers": [{"name": "X-A", "value": "1\nX-B: 2"}]}),
            json!({"headers": "X-A"}),
        ] {
            assert!(parse_headers(&broken).is_err(), "这条应当被拦住：{broken}");
        }
    }

    /// 自定义 Body：核心自己写的那几把键不许覆盖（覆盖了症状会离现场很远）。
    #[test]
    fn body_override_refuses_the_keys_core_owns() {
        assert!(parse_body(&json!({ "body": "{\"top_k\": 42}" }))
            .unwrap()
            .is_some());
        assert!(parse_body(&json!({ "body": "   " })).unwrap().is_none());

        for broken in [
            json!({ "body": "[1,2,3]" }),
            json!({ "body": "不是 JSON" }),
            json!({ "body": "{\"stream\": false}" }),
            json!({ "body": "{\"messages\": []}" }),
            json!({ "body": "{\"model\": \"x\"}" }),
            json!({ "body": "{\"tools\": []}" }),
        ] {
            assert!(parse_body(&broken).is_err(), "这条应当被拦住：{broken}");
        }
    }

    /// 端到端（不到网络）：配置里的 header 与 body 真的落到这次请求上。
    ///
    /// 这条是两个入口共用的证据：`provider_config` 只有一份，`turn_run` 与
    /// `turn_regen` 都从它拿——所以"重试时行为不一样"这种毛病不会从这里长出来。
    #[test]
    fn model_headers_and_body_reach_the_request() {
        let input = with_extra(json!({
            "headers": [{"name": "X-Relay-Tag", "value": "nmoi"}],
            "body": "{\"top_k\": 42}",
        }));

        let provider = provider_config(&input);
        assert_eq!(
            provider.extra_headers,
            vec![("X-Relay-Tag".to_string(), "nmoi".to_string())]
        );
        assert_eq!(
            provider.overrides.model,
            Some(json!({ "top_k": 42 })),
            "模型级 body 要进 overrides.model"
        );

        let request = ChatRequest::from_turns(provider, "m", &[(Role::User, "在吗")]);
        let body = nmoi_core::runtime::build_body(&request).unwrap();
        assert_eq!(body["top_k"], json!(42), "自定义 body 没并进请求体");
        assert_eq!(body["model"], json!("m"), "核心自己的字段要留着");
        assert_eq!(body["stream"], json!(true), "stream 由核心定");
    }

    #[test]
    fn unknown_provider_kind_lists_the_options() {
        let broken = minimal().replace("openai_compatible", "openai_but_wrong");
        let error = parse(&broken).unwrap_err();
        assert!(error.message.contains("provider.kind"), "{}", error.message);
        assert!(error.message.contains("anthropic"), "{}", error.message);
    }

    /// 续话垫字（0.15av）：第一段增量必须带着原正文 + **与落库同一个**连接符。
    ///
    /// 这三条正好盖住三种接法：中文直接接、英文加一个空格、原文以空白结尾就不再加。
    /// 判据是"界面上看到的那份"与"最后写进库里的那份"逐字一致。
    #[test]
    fn the_first_continuation_delta_carries_the_original_text() {
        assert_eq!(seeded_delta("今天天气", "很好"), "今天天气很好");
        assert_eq!(seeded_delta("hello", "world"), "hello world");
        assert_eq!(seeded_delta("hello ", "world"), "hello world");
        // 没有原正文（不是续话）：一个字都不该多。
        assert_eq!(seeded_delta("", "world"), "world");
    }

    /// `user_text` 只在 `turn_run` 必填：重试/续话走 `up_to`，解析层不能再拦它。
    /// 真机上那句 `重试失败：bad_argument：配置字段 user_text 是必填的` 就是这里来的。
    #[test]
    fn user_text_is_optional_for_regen_and_checked_by_turn_run() {
        let blank = minimal().replace("\"在吗\"", "\"   \"");
        let parsed = parse(&blank).expect("解析层不该因为 user_text 为空就拒");
        assert_eq!(parsed.user_text.trim(), "");

        // 少了这个键也一样能解析（重试那条根本不带它）。
        let mut value: Value = serde_json::from_str(&minimal()).unwrap();
        value.as_object_mut().unwrap().remove("user_text");
        assert!(parse(&value.to_string()).is_ok());
    }

    #[test]
    fn budget_needs_a_window() {
        let mut value: Value = serde_json::from_str(&minimal()).unwrap();
        value["budget"] = json!({"reserve_output": 1024});
        let error = parse(&value.to_string()).unwrap_err();
        assert!(error.message.contains("budget.window"), "{}", error.message);
    }

    #[test]
    fn no_budget_means_no_compression_signal() {
        let input = parse(&minimal()).unwrap();
        assert!(input.budget.is_none());
        assert_eq!(input.max_rounds, 0, "默认不限制轮数（D245）");
        assert!(!input.read_only);
    }

    /// 同一会话同时只允许一轮：两个 turn 抢同一个取消标志的话，取消会取消到别人头上。
    #[test]
    fn busy_reports_the_registration_table() {
        let session = CString::new("018f0000-0000-7000-8000-0000000000aa").unwrap();

        // 没跑：running=false。
        let idle = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(idle["running"], json!(false), "{idle}");

        let (registration, _flag) =
            Registration::new("018f0000-0000-7000-8000-0000000000aa").unwrap();
        let running = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(running["running"], json!(true), "{running}");
        assert_eq!(running["cancelled"], json!(false), "{running}");

        // 取消之后仍然是"在跑"，但 cancelled 为真：界面据此把按钮换成"正在停下"。
        let cancelled = read_json(nmoi_turn_cancel_json(session.as_ptr()));
        assert_eq!(cancelled["running"], json!(true), "{cancelled}");
        let stopping = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(stopping["cancelled"], json!(true), "{stopping}");

        // drop 之后回到 false。
        drop(registration);
        let again = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(again["running"], json!(false), "{again}");
    }

    /// 正在跑的工具调用（0.15ak）：`turn_busy` 要能说清"哪一条在跑、跑了多久"，
    /// 界面上的「关闭」才有东西可指。
    ///
    /// 没在跑时这一项必须是空数组——同 D236 那条口径：没有这一轮就没有"这一轮在调什么"。
    #[test]
    fn busy_lists_the_calls_that_are_running() {
        let name = "018f0000-0000-7000-8000-0000000000cc";
        let session = CString::new(name).unwrap();
        let (registration, _flag) = Registration::new(name).unwrap();

        let idle = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(idle["calls"], json!([]), "{idle}");

        let handle = nmoi_core::kills::begin(
            name,
            "call_1",
            "System-Shell",
            r#"{"command":"sleep 600"}"#,
            "",
        );
        let running = read_json(nmoi_turn_busy_json(session.as_ptr()));
        let calls = running["calls"].as_array().expect("calls 是数组");
        assert_eq!(calls.len(), 1, "{running}");
        assert_eq!(calls[0]["call_id"], json!("call_1"), "{running}");
        assert_eq!(calls[0]["name"], json!("System-Shell"), "{running}");
        // 参数要跟着来：弹窗里得说清"它到底在跑什么"，光有名字没法判断该不该关。
        assert_eq!(
            calls[0]["arguments"],
            json!(r#"{"command":"sleep 600"}"#),
            "{running}"
        );
        assert!(calls[0]["elapsed_ms"].is_u64(), "{running}");

        drop(handle);
        let after = read_json(nmoi_turn_busy_json(session.as_ptr()));
        assert_eq!(
            after["calls"],
            json!([]),
            "结果回来了就不该再算在跑：{after}"
        );
        drop(registration);
    }

    #[test]
    fn a_second_turn_for_the_same_session_is_busy() {
        let (_first, _flag) = Registration::new("session-a").unwrap();
        let error = Registration::new("session-a").unwrap_err();
        assert_eq!(error.kind, "busy");
        // 换个会话不受影响
        let (_other, _) = Registration::new("session-b").unwrap();
        // 第一轮 drop 之后又能开
        drop(_first);
        let (_again, _) = Registration::new("session-a").unwrap();
    }

    #[test]
    fn cancel_while_nothing_runs_is_a_no_op() {
        let session = CString::new("018f0000-0000-7000-8000-0000000000ff").unwrap();
        let pointer = nmoi_turn_cancel_json(session.as_ptr());
        assert!(!pointer.is_null());
        let text = unsafe { CStr::from_ptr(pointer) }
            .to_str()
            .unwrap()
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        let value: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(value["ok"], json!(true));
        assert_eq!(value["cancelled"], json!(false));
        assert_eq!(value["running"], json!(false));
    }

    #[test]
    fn null_config_is_a_clean_error() {
        let pointer = nmoi_turn_run_json(ptr::null());
        assert!(!pointer.is_null(), "JSON 函数不允许返回 null");
        let text = unsafe { CStr::from_ptr(pointer) }
            .to_str()
            .unwrap()
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        let value: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(value["error"]["kind"], json!("null_argument"));
    }

    /// 端到端取消：真 socket、真线程、真第二次往返。
    ///
    /// 假服务器第一轮给 `tool_calls`，第二轮**拖 1 秒**再回；主线程在这段窗口里按停止。
    /// 期望：第二轮回来后、执行它的工具之前就停下，所以 `tool_calls` 最多 1 条。
    ///
    /// 时间留得很松（拖 1s / 200ms 后按）：这不是测性能，是测那条检查点真的在。
    #[test]
    fn cancel_stops_the_turn_at_a_round_boundary_over_a_real_socket() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::time::Duration;

        /// 读完整条请求（头 + `content-length` 指定的正文）。
        ///
        /// 只读到 `\r\n\r\n` 就回包、然后关连接，在 Windows 上会让还在写正文的客户端
        /// 撞上 RST——第一轮就此失败，第二轮永远不会来（2026-11-02 CI 上就是这么红的）。
        fn read_request(stream: &mut std::net::TcpStream) {
            let mut buffer = Vec::new();
            let mut chunk = [0u8; 1024];
            while !buffer.windows(4).any(|window| window == b"\r\n\r\n") {
                match stream.read(&mut chunk) {
                    Ok(0) => return,
                    Ok(read) => buffer.extend_from_slice(&chunk[..read]),
                    Err(_) => return,
                }
            }
            let head_end = buffer
                .windows(4)
                .position(|window| window == b"\r\n\r\n")
                .map(|at| at + 4)
                .unwrap_or(buffer.len());
            let head = String::from_utf8_lossy(&buffer[..head_end]).to_ascii_lowercase();
            let length = head
                .lines()
                .find_map(|line| line.strip_prefix("content-length:"))
                .and_then(|value| value.trim().parse::<usize>().ok())
                .unwrap_or(0);
            let mut body = buffer.len().saturating_sub(head_end);
            while body < length {
                match stream.read(&mut chunk) {
                    Ok(0) => return,
                    Ok(read) => body += read,
                    Err(_) => return,
                }
            }
        }

        fn write_body(stream: &mut std::net::TcpStream, body: &str) {
            let response = format!(
                "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = stream.write_all(response.as_bytes());
            let _ = stream.flush();
        }

        fn tool_call_body() -> String {
            "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"\",\
             \"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\
             \"function\":{\"name\":\"list_dir\",\"arguments\":\"{}\"}}]},\
             \"finish_reason\":\"tool_calls\"}]}"
                .to_string()
        }

        // 时序不靠 sleep 猜：第二轮请求一到就举手（`2`），然后**卡在这里**等主线程放行（`3`）。
        // 于是"有一轮在跑"这件事必然成立，慢 runner 上也不会自己先跑完。
        //
        // 原来这里是 `sleep(200ms)` 然后断言 running：Windows 上 200ms 可能还没走进登记（断言太早），
        // 也可能整轮已经跑完（断言太晚）。两头都是竞态，只有让被测方自己报进度才稳。
        use std::sync::{Arc, Condvar, Mutex};
        let gate: Arc<(Mutex<u8>, Condvar)> = Arc::new((Mutex::new(0), Condvar::new()));
        let server_gate = gate.clone();

        let listener = TcpListener::bind("127.0.0.1:0").expect("起监听");
        let port = listener.local_addr().expect("取端口").port();
        let server = std::thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                read_request(&mut stream);
                write_body(&mut stream, &tool_call_body());
            }
            if let Ok((mut stream, _)) = listener.accept() {
                read_request(&mut stream);
                let (lock, ready) = &*server_gate;
                let mut step = lock.lock().expect("gate");
                *step = 2;
                ready.notify_all();
                while *step < 3 {
                    step = ready.wait(step).expect("gate");
                }
                drop(step);
                write_body(&mut stream, &tool_call_body());
            }
        });

        // 用一个真的库：这一层要验的就是"整条链一起动"。
        let dir = tempfile::tempdir().unwrap();
        let db = dir.path().join("turn.db");
        let db_text = CString::new(db.to_string_lossy().to_string()).unwrap();
        let opened = read_json(crate::storage::nmoi_storage_open_json(db_text.as_ptr()));
        let handle = opened["handle"].as_u64().expect("storage handle");

        let title = CString::new("cancel").unwrap();
        let assistant = CString::new("default").unwrap();
        let created = read_json(crate::storage::nmoi_storage_create_conversation_json(
            handle,
            title.as_ptr(),
            assistant.as_ptr(),
        ));
        let session = created["session"].as_str().expect("session").to_string();

        let config = json!({
            "storage": handle,
            "session": session,
            "provider": {"kind": "openai_compatible",
                          "base_url": format!("http://127.0.0.1:{port}/v1")},
            "model": "test-model",
            "user_text": "跑一轮",
            "now_ms": 1_700_000_000_000i64,
        })
        .to_string();
        let config = CString::new(config).unwrap();
        let config_address = config.as_ptr() as usize;

        // turn 在自己的线程上跑（UI 就是这么用的：主线程不能被它挡住）
        let runner = std::thread::spawn(move || {
            let pointer = nmoi_turn_run_json(config_address as *const c_char);
            read_json(pointer)
        });

        // 等"第二轮已经在飞"这个事实，最多 10 秒（不看墙钟、不猜）。
        {
            let (lock, ready) = &*gate;
            let mut step = lock.lock().expect("gate");
            while *step < 2 {
                let (again, waited) = ready
                    .wait_timeout(step, Duration::from_secs(10))
                    .expect("gate");
                step = again;
                if waited.timed_out() && *step < 2 {
                    panic!("10 秒内没等到第二轮请求，说明这一轮根本没跑起来");
                }
            }
        }

        let session_c = CString::new(session.clone()).unwrap();
        let cancelled = read_json(nmoi_turn_cancel_json(session_c.as_ptr()));
        assert_eq!(cancelled["running"], json!(true), "这会儿应该真有一轮在跑");

        // 放行第二轮，让工具循环走到取消检查点。
        {
            let (lock, ready) = &*gate;
            let mut step = lock.lock().expect("gate");
            *step = 3;
            ready.notify_all();
        }

        let value = runner.join().expect("turn 线程");
        server.join().expect("服务器线程");

        assert_eq!(value["ok"], json!(true), "{value}");
        assert_eq!(value["report"]["cancelled"], json!(true), "{value}");
        assert_eq!(value["report"]["finished"], json!(false));
        let calls = value["report"]["tool_calls"]
            .as_array()
            .expect("tool_calls");
        assert!(calls.len() <= 1, "第二轮的工具不该被执行：{value}");
    }

    /// 取消标志真的能被别的线程置上，并且 `Cancellation` 看得到（UI 就是这么用的）。
    #[test]
    fn cancel_flag_is_visible_to_the_core() {
        let (_registration, cancel) = Registration::new("session-c").unwrap();
        assert!(!cancel.is_cancelled());
        let text = CString::new("session-c").unwrap();
        let pointer: *mut c_char = nmoi_turn_cancel_json(text.as_ptr());
        unsafe { crate::nmoi_string_free(pointer) };
        assert!(cancel.is_cancelled());
    }

    /// 保存时的查重（D176）：撞名要说出是哪两个助手，不用联网。
    #[test]
    fn validate_reports_duplicates_with_owners() {
        let list = CString::new(
            json!([
                {"owner": "assistant-a", "id": "writer", "description": "改文案"},
                {"owner": "assistant-b", "id": "writer", "description": "也是改文案"},
                {"owner": "assistant-c", "id": "Bad Id", "description": "  "}
            ])
            .to_string(),
        )
        .unwrap();
        let out = read_json(nmoi_vars_validate_json(list.as_ptr()));
        assert_eq!(out["ok"], Value::Bool(false), "{out}");
        let problems = out["problems"].as_array().unwrap();
        // 重名一条 + 形状一条 + 空描述一条
        assert_eq!(problems.len(), 3, "{out}");
        let kinds: Vec<&str> = problems
            .iter()
            .map(|p| p["kind"].as_str().unwrap())
            .collect();
        assert!(kinds.contains(&"duplicate"), "{kinds:?}");
        assert!(kinds.contains(&"bad_id"), "{kinds:?}");
        assert!(kinds.contains(&"empty_description"), "{kinds:?}");
        let duplicate = problems.iter().find(|p| p["kind"] == "duplicate").unwrap();
        let text = duplicate["message"].as_str().unwrap();
        assert!(
            text.contains("assistant-a") && text.contains("assistant-b"),
            "{text}"
        );
    }

    #[test]
    fn validate_passes_a_clean_list() {
        let list = CString::new(
            json!([{"owner": "a", "id": "writer", "description": "改文案"}]).to_string(),
        )
        .unwrap();
        let out = read_json(nmoi_vars_validate_json(list.as_ptr()));
        assert_eq!(out["ok"], Value::Bool(true), "{out}");
        assert_eq!(out["problems"].as_array().unwrap().len(), 0);
    }
}

#[cfg(test)]
mod partial_tests {
    use super::*;

    #[test]
    fn append_and_tail_keep_the_end_and_count_the_whole() {
        let key = "partial-test-a";
        partial_reset(key);
        partial_append(key, "你", "");
        partial_append(key, "好", "想");
        let (text, len, reasoning, rlen) = partial_tail(key);
        assert_eq!(text, "你好");
        assert_eq!(len, 2);
        assert_eq!(reasoning, "想");
        assert_eq!(rlen, 1);

        // 超过 8 KiB 只给尾部，但 `text_len` 是**总量**——界面靠它判断被截了没有。
        let chunk = "字".repeat(3_000);
        partial_append(key, &chunk, "");
        let (tail_text, total, _, _) = partial_tail(key);
        assert!(
            tail_text.len() <= PARTIAL_TAIL,
            "尾部窗口 {}B",
            tail_text.len()
        );
        assert_eq!(total, 3_002);
        assert!(tail_text.ends_with('字'), "砍掉的应该是头不是尾");
        partial_reset(key);
        assert_eq!(partial_tail(key), (String::new(), 0, String::new(), 0));
    }

    #[test]
    fn the_total_keeps_counting_after_the_buffer_is_trimmed() {
        let key = "partial-test-d";
        partial_reset(key);
        let chunk = "a".repeat(20_000);
        for _ in 0..4 {
            partial_append(key, &chunk, "");
        }
        let (tail_text, total, _, _) = partial_tail(key);
        assert_eq!(total, 80_000, "缓冲区砍头之后总量继续涨");
        assert!(
            tail_text.len() <= PARTIAL_TAIL,
            "尾部窗口 {}B",
            tail_text.len()
        );
        partial_reset(key);
    }

    #[test]
    fn opening_a_turn_clears_the_previous_leftovers() {
        let key = "partial-test-b";
        partial_append(key, "上一轮留下的", "");
        // `Registration::new` 里会 reset，这里直接验那个函数的行为。
        partial_reset(key);
        let (text, len, _, _) = partial_tail(key);
        assert!(text.is_empty() && len == 0);
    }

    #[test]
    fn a_new_round_clears_the_text_but_keeps_counting() {
        let key = "partial-test-c";
        partial_reset(key);
        assert_eq!(partial_round(key), 0, "没开跑就没有轮号");
        partial_new_round(key);
        partial_append(key, "第一轮", "");
        assert_eq!(partial_round(key), 1);
        // 工具往返之后换轮：正文清掉，轮号 +1（界面靠它重画）。
        partial_new_round(key);
        assert_eq!(partial_round(key), 2);
        let (text, len, _, _) = partial_tail(key);
        assert!(text.is_empty() && len == 0, "上一轮那段话不该留在这一轮里");
        partial_append(key, "第二轮", "");
        assert_eq!(partial_tail(key).0, "第二轮");
        partial_reset(key);
        assert_eq!(partial_round(key), 0);
    }

    /// 图片参数（D208）：能挡的都在这里挡掉，别等上游 400 才让用户猜。
    #[test]
    fn parse_images_checks_mime_base64_and_size() {
        let ok = parse_images(r#"{"images":[{"mime":"image/png","data":"aGVsbG8="}]}"#)
            .expect("合法图片应当通过");
        assert_eq!(ok.len(), 1);
        assert_eq!(ok[0].mime, "image/png");

        // 没写 images：空，不是错。
        assert!(parse_images(r#"{"user_text":"hi"}"#).unwrap().is_empty());

        let not_image = parse_images(r#"{"images":[{"mime":"text/plain","data":"aGVsbG8="}]}"#);
        assert!(not_image.is_err());

        let broken = parse_images(r#"{"images":[{"mime":"image/png","data":"aGVsbG8"}]}"#);
        assert!(broken.is_err(), "长度不是 4 的倍数");

        let empty = parse_images(r#"{"images":[{"mime":"image/png","data":""}]}"#);
        assert!(empty.is_err());

        let too_many = format!(
            r#"{{"images":[{}]}}"#,
            (0..5)
                .map(|_| r#"{"mime":"image/png","data":"aGVsbG8="}"#)
                .collect::<Vec<_>>()
                .join(",")
        );
        assert!(parse_images(&too_many).is_err(), "一轮最多 4 张");
    }

    /// 文件参数（D337）：名字不能空、base64 要能解、大小与数量都要挡。
    #[test]
    fn parse_files_checks_name_base64_and_size() {
        let ok = parse_files(
            r#"{"files":[{"name":"报告.md","mime":"text/markdown","data":"aGVsbG8="}]}"#,
        )
        .expect("合法文件应当通过");
        assert_eq!(ok.len(), 1);
        assert_eq!(ok[0].name, "报告.md");
        assert_eq!(ok[0].mime, "text/markdown");

        // 没写 files：空，不是错。
        assert!(parse_files(r#"{"user_text":"hi"}"#).unwrap().is_empty());

        // mime 空：按二进制存，不报错——有些文件选择器给不出类型。
        let no_mime = parse_files(r#"{"files":[{"name":"a.bin","data":"aGVsbG8="}]}"#).unwrap();
        assert_eq!(no_mime[0].mime, "application/octet-stream");

        assert!(parse_files(r#"{"files":[{"name":"","data":"aGVsbG8="}]}"#).is_err());
        assert!(parse_files(r#"{"files":[{"name":"a.txt","data":"aGVsbG8"}]}"#).is_err());
        assert!(parse_files(r#"{"files":[{"name":"a.txt","data":""}]}"#).is_err());

        let too_many = format!(
            r#"{{"files":[{}]}}"#,
            (0..5)
                .map(|_| r#"{"name":"a.txt","data":"aGVsbG8="}"#)
                .collect::<Vec<_>>()
                .join(",")
        );
        assert!(parse_files(&too_many).is_err(), "一轮最多 4 个");
    }

    /// 角色自己的世界书（D313）：位置照 `apply_lorebook`，一次性补全没有"轮次"。
    /// 没有出口、没有子助手的一张空表（老测试用）。
    fn empty_table() -> nmoi_core::vars::VarTable {
        nmoi_core::vars::VarTable::new(Vec::new())
    }

    fn book(entries: &str) -> String {
        format!(
            r#"{{"version":2,"type":"lorebooks","books":[{{"id":"b1","name":"一册","enabled":true,"entries":[{entries}]}}]}}"#
        )
    }

    fn entry(position: &str, role: &str, keywords: &str, content: &str) -> String {
        format!(
            r#"{{"id":"e1","name":"一条","enabled":true,"position":"{position}","role":"{role}","keywords":[{keywords}],"content":"{content}"}}"#
        )
    }

    /// 具名出口（D473）：`<var><outlet::名字></var>` 在一次性补全这条路上也要换掉。
    ///
    /// 这一条钉的是"出口真的进了文本"，不是"`outlets()` 算得对"——
    /// 后者由 core 的 `outlets_are_not_injected_but_can_be_looked_up` 管。
    #[test]
    fn complete_replaces_outlet_macros() {
        let turns = vec![
            (
                Role::System,
                "开场设定：<var><outlet::天气></var>".to_string(),
            ),
            (Role::User, "码头上有什么事".to_string()),
        ];
        let text = book(
            // `constant_active` 必须有：出口条目也是条目，没关键词又不常驻就**不激活**，
            // 于是 `outlets()` 里没有它、宏也就取不到。ST 里出口条目通常是常驻或有关键词的。
            r#"{"id":"e1","name":"天气","enabled":true,"position":"OUTLET","role":"SYSTEM",
                "constantActive":true,"content":"今天下雨，风不小。","outletName":"天气"}"#,
        );
        let out = inject_lorebook(turns, &text, &nmoi_core::vars::VarTable::new(Vec::new()))
            .expect("注入应当成功");
        let system = &out[0].1;
        assert!(
            system.contains("今天下雨，风不小。"),
            "出口该被换进去：{system}"
        );
        assert!(!system.contains("outlet::"), "宏不该留在文本里：{system}");
    }

    #[test]
    fn complete_lorebook_injects_after_system_on_keyword() {
        let turns = vec![
            (Role::System, "你是助手".to_string()),
            (Role::User, "码头上有什么事".to_string()),
        ];
        let text = book(&entry(
            "AFTER_SYSTEM_PROMPT",
            "SYSTEM",
            "\"码头\"",
            "港口的规矩",
        ));
        let out = inject_lorebook(turns, &text, &empty_table()).expect("注入应当成功");
        assert_eq!(out.len(), 3, "命中一条就多一条");
        assert_eq!(out[0].0, Role::System);
        assert_eq!(out[1].1, "港口的规矩", "排在系统提示之后");
        assert_eq!(out[2].0, Role::User);
    }

    #[test]
    fn complete_lorebook_without_hit_changes_nothing() {
        let turns = vec![
            (Role::System, "你是助手".to_string()),
            (Role::User, "今天天气".to_string()),
        ];
        let text = book(&entry(
            "AFTER_SYSTEM_PROMPT",
            "SYSTEM",
            "\"码头\"",
            "港口的规矩",
        ));
        let out = inject_lorebook(turns, &text, &empty_table()).expect("没命中也是成功");
        assert_eq!(out.len(), 2);
        assert_eq!(out[1].1, "今天天气");
    }

    #[test]
    fn complete_lorebook_before_system_stays_first() {
        let turns = vec![
            (Role::System, "你是助手".to_string()),
            (Role::User, "码头".to_string()),
        ];
        let text = book(&entry(
            "BEFORE_SYSTEM_PROMPT",
            "SYSTEM",
            "\"码头\"",
            "先说的",
        ));
        let out = inject_lorebook(turns, &text, &empty_table()).unwrap();
        assert_eq!(out[0].1, "先说的");
        assert_eq!(out[0].0, Role::System);
        assert_eq!(out[1].1, "你是助手");
    }

    #[test]
    fn complete_lorebook_rejects_broken_json() {
        let turns = vec![(Role::User, "码头".to_string())];
        let error = inject_lorebook(turns, "{ 不是 JSON", &empty_table()).unwrap_err();
        assert_eq!(error.kind, "bad_argument");
    }

    /// 思考强度（D313）：`auto` 一个字段都不注，`off` 走 disabled，乱写点名报错。
    #[test]
    fn complete_thinking_maps_levels() {
        use nmoi_core::provider::ThinkingSetting;
        let base = || {
            ChatRequest::from_turns(
                ProviderConfig::new(
                    "p",
                    ProviderKind::OpenAiCompatible,
                    "https://example.com/v1",
                ),
                "vendor/model-a",
                &[(Role::User, "hi")],
            )
            .without_stream()
        };

        let auto = apply_complete_thinking(base(), ProviderKind::OpenAiCompatible, "auto").unwrap();
        assert_eq!(auto.thinking, ThinkingSetting::disabled());

        let high = apply_complete_thinking(base(), ProviderKind::OpenAiCompatible, "high").unwrap();
        assert_eq!(high.thinking.effort, Some(ThinkingEffort::High));

        let off = apply_complete_thinking(base(), ProviderKind::OpenAiCompatible, "off").unwrap();
        assert_eq!(off.thinking, ThinkingSetting::disabled());

        assert!(apply_complete_thinking(base(), ProviderKind::OpenAiCompatible, "特别高").is_err());
    }
}

#[cfg(test)]
mod retry_wiring_tests {
    use super::*;

    /// 默认关：没给 / `false` 都不重试。重试会在用户看不到的地方等，默认开会把
    /// "一次 429"表现成"点了发送没反应"。
    #[test]
    fn retry_is_off_unless_asked_for() {
        assert!(retry_policy(&json!({})).is_none());
        assert!(retry_policy(&json!({ "retry": false })).is_none());
        assert!(retry_policy(&json!({ "retry": "true" })).is_none());
    }

    /// 给了就是出厂那张表：可重试的状态码在里面，停止表也在（顺序那条判据靠它）。
    #[test]
    fn asking_for_retry_gets_the_default_policy() {
        let policy = retry_policy(&json!({ "retry": true })).expect("要有策略");
        assert!(policy.enabled);
        assert!(policy.retry_codes.items.contains(&429));
        assert!(policy.stop_codes.items.contains(&400));
        assert!(policy.is_enabled(), "出厂那份编排要能用");
    }

    /// 新形状（D648）：两种编排 + 网络开关 + 清单都能读进来。
    #[test]
    fn retry_spec_reads_both_modes() {
        let schedule = retry_policy(&json!({
            "retry": { "enabled": true, "mode": "schedule", "moments_ms": [15000, 0, 60000] }
        }))
        .expect("要有策略");
        match schedule.mode {
            nmoi_core::retry::RetryMode::Schedule { moments_ms } => {
                assert_eq!(moments_ms, vec![0, 15000, 60000]);
            }
            other => panic!("{other:?}"),
        }
        let interval = retry_policy(&json!({
            "retry": {
                "enabled": true, "mode": "interval", "max_retries": 2,
                "first_min_ms": 500, "first_max_ms": 500, "formula": "*3",
                "max_delay_ms": 5000, "jitter_pct": 10, "on_network": false,
                "codes": [429], "stop_codes": [400], "keywords": ["x"], "stop_keywords": ["y"]
            }
        }))
        .expect("要有策略");
        assert!(!interval.retry_on_network);
        assert_eq!(interval.retry_codes.items, vec![429]);
        assert_eq!(interval.stop_keywords.items, vec!["y".to_string()]);
        assert!(!retry_policy(&json!({
            "retry": { "enabled": true, "mode": "schedule", "moments_ms": [] }
        }))
        .expect("空时刻表")
        .is_enabled());
    }
}
