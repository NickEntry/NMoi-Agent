//! Provider 运行时（P2）：真正把一次对话发出去，并把回复流翻译成事件。
//!
//! 三块拼起来：请求构造（[`build_body`]）→ 传输（[`crate::transport`]）→ 流式解析
//! （[`crate::sse`] + [`crate::stream`]）。UI 只看到 [`StreamEvent`]。
//!
//! ## 三条硬约束（都是踩过的）
//!
//! 1. **不要相信上游的窗口和错误码。** 实测：标称 131072 的别名接受了 949,485 token，
//!    而三种不同的溢出失败返回同一个 HTTP 400 + `upstream_rejected`。
//!    所以这里只给"疑似超窗"的**线索**（[`OverflowHint`]），真正的预算由客户端自己维护。
//! 2. **断流不能当成正常结束。** 没等到终止事件的流会补一条 [`StreamEvent::Interrupted`]，
//!    上层据此把消息标 `incomplete`（D21）。
//! 3. **密钥不进 Debug。** [`ApiKey`] 的 `Debug`/`Display` 都是打码的，
//!    [`ChatRequest`] 的 `Debug` 也只印头部名字不印值——日志里漏 key 是低级事故。
//!
//! ## 本轮的范围
//!
//! - 只做**流式**。`stream: false` 会明确报 [`ChatError::Unsupported`]，不假装支持。
//! - 消息只支持纯文本 + 思考回放。带工具调用 / 工具结果 / 归档指针的消息会**报错**，
//!   不静默丢弃——静默丢工具块会把一轮工具循环改写成另一种对话。

use std::collections::{HashMap, VecDeque};
use std::fmt;
use std::thread::sleep;
use std::time::Duration;

use serde_json::{json, Value};

use crate::agent::Cancellation;
use crate::budget::Usage;
use crate::message::{Message, Role};
use crate::provider::{ProviderConfig, ProviderKind, SpeedSetting, ThinkingSetting};
use crate::retry::{wait, Attempt, Decision, Entropy, GiveUpReason, RetryPolicy, WaitOutcome};
use crate::sse::{SseError, SseReader};
use crate::stream::{Completion, FinishReason, StreamEvent, StreamParseError, StreamParser};
use crate::transport::{HttpRequest, HttpResponse, ResponseBody, Transport, TransportError};

/// Anthropic 的 `max_tokens` 是必填字段。没给的时候用它兜底。
///
/// 16k 是权衡：实测思考能吃掉一万多 token，给太小会"思考吃完、正文为空"
/// （`finish_reason: length`，见 `docs/design/context-experiments-report.md` §1.6）。
/// 这不是"推荐值"，是"别把回复饿死"的下限，UI 应当按模型覆盖它。
pub const FALLBACK_MAX_TOKENS: u32 = 16_384;

/// 默认的单次读超时（SSE 两帧之间的静默上限）。
const DEFAULT_READ_TIMEOUT: Duration = Duration::from_secs(120);

/// API 密钥。**故意不给 `Debug`/`Display` 印明文**。
#[derive(Clone, PartialEq, Eq)]
pub struct ApiKey(String);

impl ApiKey {
    pub fn new(value: impl Into<String>) -> Self {
        Self(value.into())
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

impl fmt::Debug for ApiKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ApiKey(***)")
    }
}

impl fmt::Display for ApiKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("***")
    }
}

/// 思考内容回放策略（D20 的三态）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ReasoningReplay {
    /// 按 provider 能力位决定：要求回放的就必须回放，否则丢弃。
    #[default]
    Auto,
    Always,
    Never,
}

/// 一个可调用的工具（不绑定任何端口形状）。
///
/// `parameters` 用 JSON Schema 写；到各端口时按各家形状装进容器。
/// Gemini 要求的是 OpenAPI 子集（`type` 要大写），这一支还没做转换，见 D41。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ToolSpec {
    pub name: String,
    pub description: Option<String>,
    pub parameters: Value,
}

impl ToolSpec {
    pub fn new(name: impl Into<String>, parameters: Value) -> Self {
        Self {
            name: name.into(),
            description: None,
            parameters,
        }
    }

    pub fn describe(mut self, description: impl Into<String>) -> Self {
        self.description = Some(description.into());
        self
    }
}

/// 一次对话请求。
#[derive(Clone)]
pub struct ChatRequest {
    pub provider: ProviderConfig,
    pub model: String,
    pub messages: Vec<Message>,
    pub thinking: ThinkingSetting,
    /// 速度档位（D402）：与思考强度是两根轴。默认不发。
    pub speed: SpeedSetting,
    /// 期望的回复形态。`chat()` 只吃 `true`，`complete()` 只吃 `false`——
    /// 模式由方法决定，不由这个字段偷偷决定。
    pub stream: bool,
    pub max_tokens: Option<u32>,
    pub temperature: Option<f32>,
    pub top_p: Option<f32>,
    pub stop: Vec<String>,
    pub tools: Vec<ToolSpec>,
    /// 模型不支持工具调用时**改走文本协议**（D522）。
    ///
    /// `true` 时：工具说明已经由调用方渲染进提示词，`tools` 本该是空的；
    /// 历史里的工具块在这一层降级成正文（`<tool name="x">{json}</tool>` + 结果段），
    /// 请求里不会出现 `tools` 字段。库里仍然是工具块——变的只有发出去的那一份。
    pub text_tools: bool,
    /// 每条消息带的图片（D208）。按消息 id 索引，`build_body` 时按 id 取。
    ///
    /// 为什么不塞进 `Message`：那会让 `Message` 多一份"字节存在别处"的字段，
    /// 而历史消息本身不该背着几 MB base64（库、版本、压缩全都跟着变重）。
    pub images: Vec<(crate::ids::MessageId, Vec<crate::message::ImagePart>)>,
    pub reasoning_replay: ReasoningReplay,
    /// 回传加密思维链（D592）：模型输出的签名 / 密文（Claude signature、
    /// Responses encrypted_content、Gemini thoughtSignature）要不要原样带回去。
    /// 默认开；关掉之后这些签名一个都不发。
    pub replay_encrypted: bool,
    /// 发送历史思考（D593）：关掉之后，历史里所有思考块在发送前被清掉
    /// （长线任务里旧思考会干扰新判断）。默认开。
    pub send_history_reasoning: bool,
    pub api_key: Option<ApiKey>,
    /// 单次读超时。SSE 两帧之间的静默上限，不是整轮上限。
    pub read_timeout: Option<Duration>,
    /// 供应商侧自带的那类工具（`builtin_tools`，D552）：联网搜索之类。
    ///
    /// **默认关**。三态在界面那边（`null` = 不知道 → 不发），到这里只剩一位：
    /// 只有用户明确开了，才往请求里加那一项。
    ///
    /// 三家形状不一样，而且**能力也不一样**：
    ///
    /// | 端口 | 加什么 | 能不能与自定义工具并存 |
    /// |---|---|---|
    /// | OpenAI 兼容 | `web_search_options: {}` | 能，但这个字段只有 search 系模型认 |
    /// | Responses | `tools` 里加 `{"type":"web_search"}` | 能 |
    /// | Anthropic | `tools` 里加 `{"type":"web_search_20250305","name":"web_search"}` | 能 |
    /// | Gemini | `tools` 里加 `{"google_search":{}}` | **不能**，与 `functionDeclarations` 同发 400 |
    pub builtin_tools: bool,
    /// 工具描述（D577）发不发给模型。
    ///
    /// 三态里只有"启用"是 `true`：
    /// - 禁用 → `false`（不发给模型；也**不再生成**新的，那是生成那一侧的事）；
    /// - 仅自己可见 → `false`（只在界面上显示）；
    /// - 启用 → `true`。
    ///
    /// 关着的时候请求体里**一个字节都不变**——不删库里的 note，只是不发。
    /// 这是用户原话："禁用的时候不会被 UI 读到，且不会生成这种字段，
    /// 但是不会影响到已生成的字段的相关数据"。
    pub tool_notes: bool,
}

impl ChatRequest {
    pub fn new(provider: ProviderConfig, model: impl Into<String>) -> Self {
        Self {
            provider,
            model: model.into(),
            messages: Vec::new(),
            thinking: ThinkingSetting::disabled(),
            speed: SpeedSetting::disabled(),
            stream: true,
            max_tokens: None,
            temperature: None,
            top_p: None,
            stop: Vec::new(),
            tools: Vec::new(),
            text_tools: false,
            images: Vec::new(),
            reasoning_replay: ReasoningReplay::Auto,
            replay_encrypted: true,
            send_history_reasoning: true,
            api_key: None,
            read_timeout: None,
            builtin_tools: false,
            tool_notes: false,
        }
    }

    /// 切成非流式。`complete()` 要求这个开关是 `false`。
    pub fn without_stream(mut self) -> Self {
        self.stream = false;
        self
    }

    pub fn tools(mut self, tools: Vec<ToolSpec>) -> Self {
        self.tools = tools;
        self
    }

    /// 直接用"几轮文本"建请求，不经过会话历史。
    ///
    /// 五类模型角色（P3）走这条路：这些消息**不进历史、不占预算**，也不需要 id 有意义。
    /// 但 `build_body` 只认 [`Message`]，所以这里用一次性会话 id 造出形状合法的消息——
    /// 造假只发生在这一处，别的地方不用再拼。
    pub fn from_turns(
        provider: ProviderConfig,
        model: impl Into<String>,
        turns: &[(Role, &str)],
    ) -> Self {
        use crate::clock::LogicalClock;
        use crate::ids::{MessageId, SessionId};
        use crate::source::SourceTag;

        let session = SessionId::new();
        let created_at = crate::engine::now_ms();
        let messages = turns
            .iter()
            .enumerate()
            .map(|(index, (role, text))| {
                let seq = index as u64 + 1;
                Message::text(
                    MessageId::new(session, seq),
                    *role,
                    if *role == Role::System {
                        SourceTag::InstructionInjection
                    } else {
                        SourceTag::History
                    },
                    *text,
                    crate::tokens::estimate_tokens(text),
                    created_at,
                    LogicalClock::new(seq),
                )
            })
            .collect();

        let mut request = Self::new(provider, model);
        request.messages = messages;
        request
    }

    pub fn messages(mut self, messages: Vec<Message>) -> Self {
        self.messages = messages;
        self
    }

    pub fn thinking(mut self, thinking: ThinkingSetting) -> Self {
        self.thinking = thinking;
        self
    }

    /// 速度档位（D402）。与 `thinking` 是两根轴：一个决定想多深，一个决定出字多快。
    pub fn speed(mut self, speed: SpeedSetting) -> Self {
        self.speed = speed;
        self
    }

    pub fn api_key(mut self, key: impl Into<String>) -> Self {
        self.api_key = Some(ApiKey::new(key));
        self
    }

    pub fn max_tokens(mut self, tokens: u32) -> Self {
        self.max_tokens = Some(tokens);
        self
    }

    pub fn temperature(mut self, temperature: f32) -> Self {
        self.temperature = Some(temperature);
        self
    }

    /// 三态策略落到实际行为。`Auto` 看 provider 的能力位。
    pub fn effective_replay(&self) -> ReasoningReplay {
        match self.reasoning_replay {
            ReasoningReplay::Auto => {
                if self.provider.capabilities.reasoning_replay_required {
                    ReasoningReplay::Always
                } else {
                    ReasoningReplay::Never
                }
            }
            other => other,
        }
    }
}

impl fmt::Debug for ChatRequest {
    /// 只印头部名字不印值：`ProviderConfig.extra_headers` 里很容易混进密钥。
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ChatRequest")
            .field("provider", &self.provider.id)
            .field("kind", &self.provider.kind)
            .field("model", &self.model)
            .field("messages", &self.messages.len())
            .field("thinking", &self.thinking.field)
            .field("stream", &self.stream)
            .field("max_tokens", &self.max_tokens)
            .field("replay", &self.effective_replay())
            .field("api_key", &self.api_key)
            .finish()
    }
}

/// "上游说超窗了"的可信度。**只当线索，不要当判据。**
///
/// 实测三种不同的溢出失败返回的措辞毫不相干，其中两种完全没有"上下文"字样。
/// 客户端必须自己维护窗口预算（实验报告结论 4）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OverflowHint {
    None,
    /// 措辞直接指向上下文长度。
    Likely(&'static str),
    /// 措辞和超窗**可能**有关，但也完全可能是别的参数错。
    /// `"the param is invalid"` 这类就属于这种——实测它确实可能是溢出，
    /// 但拿它当判据会误伤所有参数错误。
    Unreliable(&'static str),
}

impl OverflowHint {
    pub fn is_some(&self) -> bool {
        !matches!(self, OverflowHint::None)
    }

    pub fn matched(&self) -> Option<&'static str> {
        match self {
            OverflowHint::None => None,
            OverflowHint::Likely(text) | OverflowHint::Unreliable(text) => Some(text),
        }
    }
}

const OVERFLOW_UNRELIABLE: &[&str] = &["the param is invalid", "all models failed"];

/// 判定交给 `overflow` 模块（D335）：它分 `Sure` / `Maybe`，只有 `Sure` 才允许动手。
/// 这一层只把三档映射回原有的 `OverflowHint`，界面与日志的措辞不变。
fn classify_overflow(
    status: u16,
    code: Option<&str>,
    error_type: Option<&str>,
    message: &str,
    raw: &str,
) -> OverflowHint {
    match crate::overflow::classify(status, code, error_type, message) {
        crate::overflow::Overflow::Sure(why) => OverflowHint::Likely(why),
        crate::overflow::Overflow::Maybe(why) => OverflowHint::Unreliable(why),
        crate::overflow::Overflow::No => {
            // 结构化字段里读不出东西（HTML、纯文本）：退回整段的弱匹配。
            let lowered = raw.to_lowercase();
            for pattern in OVERFLOW_UNRELIABLE {
                if lowered.contains(pattern) {
                    return OverflowHint::Unreliable(pattern);
                }
            }
            OverflowHint::None
        }
    }
}

/// 上游拒绝的细节。字段名各家不同，能读到的都收进来。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HttpErrorBody {
    pub status: u16,
    /// `error.code`，例如 `upstream_rejected`、`invalid_api_key`。
    pub code: Option<String>,
    /// `error.type`，例如 `invalid_request_error`、`overloaded_error`。
    pub error_type: Option<String>,
    pub message: String,
    /// 原始 body（截断）。解析不出结构时它就是唯一的线索。
    pub raw: String,
    pub overflow: OverflowHint,
    pub retry_after: Option<Duration>,
}

impl fmt::Display for HttpErrorBody {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "HTTP {} ", self.status)?;
        if let Some(code) = &self.code {
            write!(f, "[{code}] ")?;
        }
        write!(f, "{}", self.message)?;
        if self.overflow.is_some() {
            write!(f, "（疑似超窗: {}）", self.overflow.matched().unwrap_or(""))?;
        }
        Ok(())
    }
}

#[derive(Debug, Clone, PartialEq, thiserror::Error)]
pub enum ChatError {
    #[error(transparent)]
    Transport(#[from] TransportError),
    #[error("{0}")]
    Http(Box<HttpErrorBody>),
    #[error(transparent)]
    Sse(#[from] SseError),
    #[error(transparent)]
    Stream(#[from] StreamParseError),
    /// 请求里出现了这一层还表示不了的东西。**明确报错**，不静默丢。
    #[error("暂不支持: {0}")]
    Unsupported(String),
    /// 鉴权这一步失败（D646）：服务账号 JSON 换 access token 没换成。
    ///
    /// 与 `Http` 分开：这条还没发到模型端点，状态码不是上游的。
    #[error("鉴权失败: {0}")]
    Auth(String),
    /// 上游在**流内**报的错（HTTP 200，错误在 body 里）。
    ///
    /// 和 [`ChatError::Http`] 分开：那条是"一个字节都没开始"，这条是"跑到一半"。
    /// 两者的重试语义不同——这条**不重发**（重发会把前半段和后半段拼成一条不存在的回复，D40）。
    #[error("上游在流里报错: {0}")]
    Provider(String),
}

impl ChatError {
    /// 上游回的 HTTP 状态（能拿到的时候）。
    ///
    /// 为什么单拎出来：`401/403` 不只是"这次失败"，它说明**这把钥匙不行**。
    /// 界面要能把那一把标成错误，光有一句自然语言是做不到的（在文案里找数字等于猜）。
    /// 上游**确定**说超窗了（D335）。`None` = 不是超窗，或者只是"也许"。
    ///
    /// 单独一个方法而不是让调用方读 `HttpErrorBody`：这一层往后就只剩 `ChatError`，
    /// 类型信息在边界上丢一次，后面每一层都只能猜（401 那条教训）。
    pub fn overflow_hint(&self) -> Option<&'static str> {
        match self {
            ChatError::Http(body) if matches!(body.overflow, OverflowHint::Likely(_)) => {
                body.overflow.matched()
            }
            // 流内报错（HTTP 200）：没有状态码可用，只认代码与整句。
            ChatError::Sse(error) => crate::overflow::classify_text(&error.to_string()).matched(),
            ChatError::Stream(error) => {
                crate::overflow::classify_text(&error.to_string()).matched()
            }
            _ => None,
        }
    }

    pub fn http_status(&self) -> Option<u16> {
        match self {
            ChatError::Http(body) => Some(body.status),
            _ => None,
        }
    }

    /// 网络层错误（连不上、超时、被重置）：没有状态码可判，重不重试看那个开关（D648）。
    pub fn is_network(&self) -> bool {
        matches!(self, ChatError::Transport(_))
    }

    /// 整轮失败时值不值得重发一次。语义错误（400/401/404）不值得。
    pub fn is_retryable(&self) -> bool {
        match self {
            ChatError::Transport(error) => error.is_retryable(),
            ChatError::Http(body) => is_retryable_status(body.status),
            _ => false,
        }
    }
}

fn is_retryable_status(status: u16) -> bool {
    matches!(status, 408 | 409 | 425 | 429 | 500 | 502 | 503 | 504)
}

/// 立刻重连策略（D40）。只在**一个字节都还没收到**的阶段生效——流已经开始就不可能重发，
/// 那会把前半段和后半段拼成一条不存在的回复。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReconnectPolicy {
    pub max_attempts: u32,
    pub base_delay: Duration,
    pub max_delay: Duration,
}

impl Default for ReconnectPolicy {
    fn default() -> Self {
        Self {
            max_attempts: 3,
            base_delay: Duration::from_millis(600),
            max_delay: Duration::from_secs(8),
        }
    }
}

impl ReconnectPolicy {
    /// 不重试。
    pub fn off() -> Self {
        Self {
            max_attempts: 1,
            base_delay: Duration::ZERO,
            max_delay: Duration::ZERO,
        }
    }

    fn delay(&self, attempt: u32, retry_after: Option<Duration>) -> Duration {
        if let Some(after) = retry_after {
            return after.min(self.max_delay);
        }
        let shift = attempt.saturating_sub(1).min(16);
        let backoff = self.base_delay.saturating_mul(1u32 << shift);
        backoff.min(self.max_delay)
    }
}

/// 上层的重试把错误交给 UI 时要两样东西：原始错误（用户看懂发生了什么）
/// 和停止原因（UI 说清楚为什么不再试了）。
#[derive(Debug, Clone, PartialEq)]
pub struct RetryError {
    pub error: ChatError,
    pub reason: GiveUpReason,
}

impl fmt::Display for RetryError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}（不再重试：{:?}）", self.error, self.reason)
    }
}

impl std::error::Error for RetryError {}

/// 把请求发出去，拿到一条事件流。
pub struct ChatClient<T: Transport> {
    transport: T,
    retry: ReconnectPolicy,
}

impl<T: Transport> ChatClient<T> {
    pub fn new(transport: T) -> Self {
        Self {
            transport,
            retry: ReconnectPolicy::default(),
        }
    }

    pub fn with_retry(mut self, retry: ReconnectPolicy) -> Self {
        self.retry = retry;
        self
    }

    pub fn transport(&self) -> &T {
        &self.transport
    }

    /// 发起一次**流式**对话。
    ///
    /// 返回时**响应头已经拿到**：HTTP 层错误在这一步就报出来（带上"疑似超窗"的线索），
    /// 流内的错误则在迭代事件时才出现。
    pub fn chat(&self, request: &ChatRequest) -> Result<ChatStream, ChatError> {
        if !request.stream {
            return Err(ChatError::Unsupported(
                "chat() 只做流式；要非流式回复请用 complete()（request.without_stream()）".into(),
            ));
        }
        let response = self.send(request, "text/event-stream")?;
        Ok(ChatStream::new(request.provider.kind, response.body))
    }

    /// 发起一次**非流式**对话，拿到整段结果。
    ///
    /// 五类模型角色（P3）走这条：标题、摘要、翻译都只要最终文本。
    /// 一次就要把整段读完，所以响应体有 8 MiB 上限（流式那条路没有）。
    pub fn complete(&self, request: &ChatRequest) -> Result<Completion, ChatError> {
        if request.stream {
            return Err(ChatError::Unsupported(
                "complete() 只做非流式；要流式请用 chat()，或先 .without_stream()".into(),
            ));
        }
        let mut response = self.send(request, "application/json")?;
        let text = response.read_to_string()?;
        let value: Value = serde_json::from_str(&text).map_err(|error| {
            ChatError::Unsupported(format!(
                "非流式回复不是 JSON: {error}（前 200 字符: {}）",
                truncate(&text, 200)
            ))
        })?;
        Ok(crate::stream::parse_complete(
            request.provider.kind,
            &value,
        )?)
    }

    /// 带**时间点**重试的非流式调用（D70 / D71 / §3.19）。
    ///
    /// 和 [`ReconnectPolicy`](Self::with_retry) 不是一层：那一层是"一个字节都没收到时
    /// 立刻重连"，这一层是"隔 1.3 秒再来一轮"。两层不叠次数——底层那几次跑完之后
    /// 失败才会进到这里计时，否则用户填的"等 2 秒"和他实际等的时间对不上。
    pub fn complete_retrying(
        &self,
        request: &ChatRequest,
        policy: &RetryPolicy,
        cancel: &dyn Cancellation,
    ) -> Result<Completion, RetryError> {
        self.retrying(policy, cancel, |client| client.complete(request))
    }

    /// 带时间点重试的**流式**调用（D648）：只重发"一个字节都没收到"的那一段。
    ///
    /// 以前只有非流式那条路会重试——开着流式时第一次 429 就直接报错，
    /// 设置里的"失败自动重试"等于没生效。
    pub fn chat_retrying(
        &self,
        request: &ChatRequest,
        policy: &RetryPolicy,
        cancel: &dyn Cancellation,
    ) -> Result<ChatStream, RetryError> {
        self.retrying(policy, cancel, |client| client.chat(request))
    }

    /// 两条路共用的重试循环：`send` 成功就交回去，失败就按编排等一会儿再来。
    fn retrying<R>(
        &self,
        policy: &RetryPolicy,
        cancel: &dyn Cancellation,
        send: impl Fn(&Self) -> Result<R, ChatError>,
    ) -> Result<R, RetryError> {
        let mut entropy = Entropy::default();
        let mut index = 0usize;
        let mut spent_ms = 0u64;
        let mut prev_ms = 0u64;
        let mut first_ms = 0u64;
        loop {
            match send(self) {
                Ok(done) => {
                    // 重试成功：那行「正在重试」要立刻收掉（D648）。
                    crate::progress::retry(0, 0);
                    return Ok(done);
                }
                Err(error) => {
                    // 到了这里一定是"零字节"：流还没开始，重发不会拼出两条半截回复。
                    let mut rng = || entropy.next_f64();
                    let decision = policy.plan(
                        Attempt {
                            status: error.http_status(),
                            error_text: &error.to_string(),
                            index,
                            written_any: false,
                            spent_ms,
                            prev_ms,
                            first_ms,
                            network: error.is_network(),
                        },
                        &mut rng,
                    );
                    match decision {
                        Decision::GiveUp { reason } => return Err(RetryError { error, reason }),
                        Decision::Retry { wait_ms } => {
                            // 重试进度（D648）：界面在正在输出的消息底部写「正在重试（n/m）」。
                            crate::progress::retry(index as u32 + 1, policy.mode.max_retries());
                            if wait(Duration::from_millis(wait_ms), cancel)
                                == WaitOutcome::Cancelled
                            {
                                return Err(RetryError {
                                    error,
                                    reason: GiveUpReason::Cancelled,
                                });
                            }
                            spent_ms = spent_ms.saturating_add(wait_ms);
                            if index == 0 {
                                first_ms = wait_ms;
                            }
                            prev_ms = wait_ms;
                            index += 1;
                        }
                    }
                }
            }
        }
    }

    /// 建请求 + 重试，直到拿到一个 2xx 响应（或把重试次数用完）。
    ///
    /// 重试只在**一个字节都还没读**的阶段发生：流已经开始就不可能重发，
    /// 那会把前半段和后半段拼成一条不存在的回复。
    /// 这一次请求要带的鉴权头（D646）。
    ///
    /// Vertex AI 的 KEY 填的是**服务账号 JSON**（以 `{` 开头）时，先换一个 access token
    /// （带缓存，过期前 60 秒才换新的）再走 `Authorization: Bearer`；手填的 token 照旧直发。
    fn auth_headers(&self, request: &ChatRequest) -> Result<Vec<(String, String)>, ChatError> {
        if request.provider.kind == ProviderKind::Vertex {
            if let Some(key) = request.api_key.as_ref().filter(|key| !key.is_empty()) {
                let text = key.as_str();
                if crate::vertex::looks_like_service_account(text) {
                    let now = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|elapsed| elapsed.as_secs() as i64)
                        .unwrap_or(0);
                    let token = crate::vertex::access_token(&self.transport, text, now)
                        .map_err(ChatError::Auth)?;
                    return Ok(vec![("authorization".into(), format!("Bearer {token}"))]);
                }
            }
        }
        Ok(auth_headers(request))
    }

    fn send(&self, request: &ChatRequest, accept: &str) -> Result<HttpResponse, ChatError> {
        let body = build_body(request)?;
        let url = endpoint(request);
        // 日志要用它（`post_json` 会把 `url` 拿走），所以留一份脱敏后的副本。
        let url_for_log = redact_url_for_log(&url);
        let mut http = HttpRequest::post_json(
            url,
            serde_json::to_vec(&body)
                .map_err(|error| ChatError::Unsupported(format!("请求体序列化失败: {error}")))?,
        )
        .header("accept", accept);
        let auth = self.auth_headers(request)?;
        for (name, value) in auth.into_iter().chain(
            request
                .provider
                .extra_headers
                .iter()
                .map(|(name, value)| (name.clone(), value.clone())),
        ) {
            http = http.header(name, value);
        }
        if let Some(timeout) = request.read_timeout {
            http = http.with_read_timeout(timeout);
        } else {
            http = http.with_read_timeout(DEFAULT_READ_TIMEOUT);
        }

        let attempts = self.retry.max_attempts.max(1);
        let mut last_error = None;
        for attempt in 1..=attempts {
            // 请求通道（D573 / 审查第 7 条）：设置页承诺了
            // "HTTP：URL、状态码、耗时、重试；header 脱敏"。
            //
            // **只记主机 + 路径、状态码、耗时、第几次**。不记 header、不记 body：
            // header 里有 `Authorization`，body 里有用户的原话。这一层不做脱敏，
            // 是因为最省事的脱敏就是不记——按模式猜哪里是凭据，猜漏一次就落盘了。
            let started = std::time::Instant::now();
            let outcome = self.transport.execute(http.clone());
            let elapsed = started.elapsed();
            match outcome {
                Ok(response) if response.is_success() => {
                    crate::eventlog::request(
                        "Http",
                        &format!(
                            "{} {} → {} · {}ms · 第 {attempt} 次",
                            http.method.as_str(),
                            url_for_log,
                            response.status,
                            elapsed.as_millis()
                        ),
                    );
                    return Ok(response);
                }
                Ok(response) => {
                    // 状态码要在 `http_error` 拿走 `response` 之前记下来。
                    let status = response.status;
                    let error = http_error(response);
                    let retryable = error.is_retryable();
                    let retry_after = match &error {
                        ChatError::Http(body) => body.retry_after,
                        _ => None,
                    };
                    crate::eventlog::request(
                        "Http",
                        &format!(
                            "{} {} → {} · {}ms · 第 {attempt} 次{}",
                            http.method.as_str(),
                            url_for_log,
                            status,
                            elapsed.as_millis(),
                            if retryable {
                                "，将重试"
                            } else {
                                "，不重试"
                            }
                        ),
                    );
                    last_error = Some(error);
                    if !retryable || attempt == attempts {
                        break;
                    }
                    sleep(self.retry.delay(attempt, retry_after));
                }
                Err(error) => {
                    let retryable = error.is_retryable();
                    crate::eventlog::request(
                        "Http",
                        &format!(
                            "{} {} → 连不上（{}）· {}ms · 第 {attempt} 次{}",
                            http.method.as_str(),
                            url_for_log,
                            error,
                            elapsed.as_millis(),
                            if retryable {
                                "，将重试"
                            } else {
                                "，不重试"
                            }
                        ),
                    );
                    last_error = Some(ChatError::Transport(error));
                    if !retryable || attempt == attempts {
                        break;
                    }
                    sleep(self.retry.delay(attempt, None));
                }
            }
        }

        Err(last_error
            .unwrap_or_else(|| ChatError::Unsupported("重试策略没有允许任何一次尝试".into())))
    }
}

/// 日志里能写出去的 URL：**丢掉查询串与用户信息**。
///
/// 查询串里可能有 `?key=` 这类东西，用户信息（`https://user:pass@host`）更直接。
/// 这一层只留"发到哪台机器的哪个路径"——那是排查需要的那一半。
fn redact_url_for_log(url: &str) -> String {
    let without_query = url.split(['?', '#']).next().unwrap_or(url);
    // 去掉 `scheme://user:pass@` 里的 user:pass。
    match without_query.split_once("://") {
        Some((scheme, rest)) => {
            let host_and_path = match rest.split_once('@') {
                Some((_, after)) => after,
                None => rest,
            };
            format!("{scheme}://{host_and_path}")
        }
        None => without_query.to_string(),
    }
}

/// 流式回复。按事件迭代，事件已经是归一过的形状。
pub struct ChatStream {
    reader: SseReader<Box<dyn ResponseBody>>,
    parser: StreamParser,
    pending: VecDeque<StreamEvent>,
    done: bool,
}

impl ChatStream {
    fn new(kind: ProviderKind, body: Box<dyn ResponseBody>) -> Self {
        Self {
            reader: SseReader::new(body),
            parser: StreamParser::new(kind),
            pending: VecDeque::new(),
            done: false,
        }
    }

    pub fn kind(&self) -> ProviderKind {
        self.parser.kind()
    }

    /// 累积用量（快照）。流结束后拿去记账 / 落库。
    pub fn usage(&self) -> Usage {
        self.parser.usage()
    }

    /// 下一个事件。`Ok(None)` = 流结束（干净或不干净，看有没有出过
    /// [`StreamEvent::Interrupted`]）。
    pub fn next_event(&mut self) -> Result<Option<StreamEvent>, ChatError> {
        loop {
            if let Some(event) = self.pending.pop_front() {
                if matches!(event, StreamEvent::Done) {
                    // `[DONE]` 之后有的网关不关连接。等到读超时才发现"流结束"，
                    // 会让一轮正常的回复看起来像卡死，所以在这里就收工。
                    self.done = true;
                }
                return Ok(Some(event));
            }
            if self.done {
                return Ok(None);
            }

            match self.reader.next_frame() {
                Ok(Some(frame)) => match self.parser.push_frame(&frame) {
                    Ok(events) => self.pending.extend(events),
                    Err(error) => {
                        // 已经吐出去的正文留着（上层照常收），只是这一轮到此为止
                        self.done = true;
                        return Err(ChatError::Stream(error));
                    }
                },
                Ok(None) => {
                    let tail = self.parser.end_of_stream();
                    if tail.is_empty() {
                        self.done = true;
                        return Ok(None);
                    }
                    self.pending.extend(tail);
                }
                Err(error) => {
                    self.done = true;
                    return Err(ChatError::Sse(error));
                }
            }
        }
    }
}

/// 一条流读干之后的样子（0.15n）。
pub struct Collected {
    /// 与 [`ChatClient::complete`] 同形的整段结果。
    pub completion: Completion,
    /// 非空 = 没等到终止信号就断了（正文照留，落库按"不完整"处理，D21）。
    pub interrupted: Option<String>,
}

impl ChatStream {
    /// 把这条流读干：正文/思考增量**边到边**交给 `on_delta`，最后拼成与
    /// [`ChatClient::complete`] 同形的 [`Completion`]。
    ///
    /// 三件事只在这一处做，别在别处再拼一遍：
    /// - **工具调用的参数是分片过来的**（按 `index` 分组），拼装只此一份；
    /// - `Usage` 是**快照**不是增量，直接覆盖；
    /// - 没等到终止信号就断 → 正文留着、`interrupted` 里给一句原因，**不当作失败**：
    ///   已经生成的那一段是用户的，丢掉才是失败。
    ///
    /// 流内报错（`ProviderError`）返回 [`ChatError::Provider`]：那一段正文也丢了，
    /// 因为这一层说不清"上游说到哪儿算数"——上层要留残文就自己接 `on_delta`。
    pub fn collect_all<F>(&mut self, on_delta: F) -> Result<Collected, ChatError>
    where
        F: FnMut(&str, &str),
    {
        self.collect_all_cancellable(on_delta, &crate::agent::NeverCancel)
    }

    /// 同 [`ChatStream::collect_all`]，但每收到一个事件前检查一次急停（D588）。
    ///
    /// 只认 `is_hard_cancelled`：普通停止是"等这一次请求回来"，急停是"下一个事件就断"。
    /// 已经收到的正文照常留在 `completion` 里，由上层按断流收尾。
    pub fn collect_all_cancellable<F>(
        &mut self,
        mut on_delta: F,
        cancel: &dyn crate::agent::Cancellation,
    ) -> Result<Collected, ChatError>
    where
        F: FnMut(&str, &str),
    {
        let mut text = String::new();
        let mut reasoning = String::new();
        let mut reasoning_signature: Option<String> = None;
        let mut id: Option<String> = None;
        let mut model: Option<String> = None;
        let mut usage = Usage::default();
        let mut finish: Option<FinishReason> = None;
        let mut interrupted: Option<String> = None;
        // `index` → (id, name, arguments)。BTreeMap：工具调用的顺序要跟 index 一致。
        let mut calls: std::collections::BTreeMap<u32, (Option<String>, Option<String>, String)> =
            std::collections::BTreeMap::new();

        while let Some(event) = self.next_event()? {
            if cancel.is_hard_cancelled() {
                interrupted = Some("用户急停".to_string());
                break;
            }
            match event {
                StreamEvent::Meta {
                    id: meta_id,
                    model: meta_model,
                } => {
                    if id.is_none() {
                        id = meta_id;
                    }
                    if model.is_none() {
                        model = meta_model;
                    }
                }
                StreamEvent::Text(delta) => {
                    text.push_str(&delta);
                    on_delta(&delta, "");
                }
                StreamEvent::Reasoning(delta) => {
                    reasoning.push_str(&delta);
                    on_delta("", &delta);
                }
                StreamEvent::ReasoningSignature(sig) => {
                    reasoning_signature = Some(sig);
                }
                StreamEvent::ToolCallDelta {
                    index,
                    id: call_id,
                    name,
                    arguments,
                } => {
                    let slot = calls.entry(index).or_default();
                    if call_id.is_some() {
                        slot.0 = call_id;
                    }
                    // 工具名（D251）：**不能"后到的覆盖先到的"**。
                    //
                    // 2026-11-04 真机：模型一直在说"the tool name keeps being lost"，然后反复重试
                    // 同一次调用——因为中转在最后又发了一帧 `{"name": ""}`，把前面那个真名字抹掉了，
                    // 我们于是回一句"工具名是空的（上游没给 name）"，模型再试，再被抹。
                    //
                    // 三种形状都要认：
                    // - 空串：忽略（就是上面那个坑）；
                    // - 累计式（`read` → `read_file`）：换成长的那个；
                    // - 分片式（`read` + `_file`）：接起来；
                    // - 重复发同一个：原样。
                    if let Some(name) = name {
                        if !name.is_empty() {
                            slot.1 = Some(match slot.1.take() {
                                None => name,
                                Some(existing) if existing == name => existing,
                                Some(existing) if name.starts_with(existing.as_str()) => name,
                                Some(existing) if existing.starts_with(name.as_str()) => existing,
                                Some(existing) => format!("{existing}{name}"),
                            });
                        }
                    }
                    slot.2.push_str(&arguments);
                }
                StreamEvent::Usage(snapshot) => usage = snapshot,
                StreamEvent::Finish(reason) => finish = Some(reason),
                StreamEvent::Done => {}
                StreamEvent::Interrupted(reason) => interrupted = Some(reason),
                StreamEvent::ProviderError { code, message } => {
                    let code = code.unwrap_or_else(|| "错误".into());
                    return Err(ChatError::Provider(format!("{code}：{message}")));
                }
            }
        }

        let tool_calls = calls
            .into_iter()
            .map(|(index, (id, name, arguments))| crate::stream::ToolCall {
                index,
                id,
                name: name.unwrap_or_default(),
                arguments,
            })
            .collect::<Vec<_>>();
        // 有工具调用就是 ToolCalls，没等到终止信号就是 Unknown("interrupted")——
        // 后者和"上游说不认识哪个词"共用一个变体，别假装它是 Stop。
        let finish = match (finish, interrupted.as_ref(), tool_calls.is_empty()) {
            (Some(reason), _, _) => reason,
            (None, Some(_), _) => FinishReason::Unknown("interrupted".into()),
            (None, None, true) => FinishReason::Stop,
            (None, None, false) => FinishReason::ToolCalls,
        };

        Ok(Collected {
            completion: Completion {
                text,
                reasoning,
                reasoning_signature,
                tool_calls,
                finish,
                usage,
                model,
                id,
            },
            interrupted,
        })
    }
}

impl fmt::Debug for ChatStream {
    /// 响应体是流，印不出来也没意义；印出身份和当前用量就够定位问题了。
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ChatStream")
            .field("kind", &self.parser.kind())
            .field("usage", &self.parser.usage())
            .field("pending", &self.pending.len())
            .field("done", &self.done)
            .finish()
    }
}

impl Iterator for ChatStream {
    type Item = Result<StreamEvent, ChatError>;

    fn next(&mut self) -> Option<Self::Item> {
        match self.next_event() {
            Ok(Some(event)) => Some(Ok(event)),
            Ok(None) => None,
            Err(error) => Some(Err(error)),
        }
    }
}

fn http_error(mut response: HttpResponse) -> ChatError {
    let status = response.status;
    let text = response.read_to_string().unwrap_or_default();
    let retry_after = response
        .header("retry-after")
        .and_then(|value| value.trim().parse::<u64>().ok())
        .map(Duration::from_secs);
    ChatError::Http(Box::new(parse_error_body(status, &text, retry_after)))
}

/// 各家错误体的形状不一样，能读到的字段都读，读不到就把原文留着。
pub fn parse_error_body(status: u16, text: &str, retry_after: Option<Duration>) -> HttpErrorBody {
    let parsed: Option<Value> = serde_json::from_str(text).ok();
    let mut code = None;
    let mut error_type = None;
    let mut message = None;

    if let Some(value) = &parsed {
        // OpenAI / Anthropic 风格：{"error": {...}}；Anthropic 外层还有 type=error
        let error = value.get("error").unwrap_or(value);
        code = error
            .get("code")
            .or_else(|| value.get("code"))
            .map(|code| match code {
                Value::String(text) => text.clone(),
                other => other.to_string(),
            });
        error_type = error
            .get("type")
            .and_then(|value| value.as_str())
            .map(str::to_string);
        message = error
            .get("message")
            .or_else(|| error.get("msg"))
            .or_else(|| value.get("msg"))
            .or_else(|| value.get("message"))
            .and_then(|value| value.as_str())
            .map(str::to_string);
    }

    let message = message.unwrap_or_else(|| {
        if text.trim().is_empty() {
            "上游没有给错误内容".to_string()
        } else {
            truncate(text.trim(), 400)
        }
    });

    let overflow = classify_overflow(
        status,
        code.as_deref(),
        error_type.as_deref(),
        &message,
        text,
    );
    HttpErrorBody {
        status,
        code,
        error_type,
        message,
        raw: truncate(text, 2000),
        overflow,
        retry_after,
    }
}

/// 流式端点。只有 Gemini 走不同路径（`:streamGenerateContent?alt=sse`）。
fn endpoint(request: &ChatRequest) -> String {
    if request.stream {
        request.provider.chat_url_stream(&request.model)
    } else {
        request.provider.chat_url(&request.model)
    }
}

/// 鉴权头部。密钥为空时**一个都不发**：发个空 key 会被上游当成"认证失败"，
/// 而本地端点（llama.cpp / 本机代理）本来就什么都不需要。
fn auth_headers(request: &ChatRequest) -> Vec<(String, String)> {
    let Some(key) = request.api_key.as_ref().filter(|key| !key.is_empty()) else {
        return Vec::new();
    };
    match request.provider.kind {
        ProviderKind::OpenAiCompatible | ProviderKind::OpenAiResponses => {
            vec![("authorization".into(), format!("Bearer {}", key.as_str()))]
        }
        ProviderKind::Anthropic => vec![
            ("x-api-key".into(), key.as_str().to_string()),
            ("anthropic-version".into(), "2023-06-01".into()),
        ],
        ProviderKind::Gemini => vec![("x-goog-api-key".into(), key.as_str().to_string())],
        // Vertex AI 的凭据是 OAuth 的 Access Token（D644）：走 Bearer，不是 query 里的 key。
        ProviderKind::Vertex => {
            vec![("authorization".into(), format!("Bearer {}", key.as_str()))]
        }
    }
}

/// 请求体：软件默认值 →（provider / model 自定义）→ 屏蔽。
///
/// 思考字段先落进默认值，所以自定义 body 能覆盖它，最后的屏蔽也能删掉它
/// （D18 的顺序：屏蔽必须最后执行）。
pub fn build_body(request: &ChatRequest) -> Result<Value, ChatError> {
    if request.messages.is_empty() {
        // 空 messages 上游会拒；与其等一个语义不明的 400，不如在这里说清楚
        // （实测：本机代理把空 messages 包成 HTTP 400 / upstream_rejected）
        return Err(ChatError::Unsupported(
            "messages 是空的：至少要有一条消息，否则上游只会回一个看不出原因的 400".into(),
        ));
    }
    // 媒体块（D208 / D524 第 2 步）：四个端口各一套形状，收不了的那一类**明确报错并点名**。
    // 静默把一份媒体丢掉，用户会以为模型没看懂，其实是没发出去。
    //
    // 这一道是"端口形状"的闸，与"模型能力"那道（`View-Media` 登记前判的）不是同一件事：
    // OpenAI 兼容端口收不了视频，哪怕某个模型号称收，这条路上也发不出去。
    if let Some(problem) = media_problem(request) {
        return Err(ChatError::Unsupported(problem));
    }
    // 展开只做一次（D258）：库里一条消息可能发成 N 条，四个端口不再各猜一遍。
    // 文本协议（D522）只改这一层：工具块降级成正文，其余一个字不动。
    let wire = crate::wire::expand_for(
        &request.messages,
        request.text_tools,
        request.tool_notes,
        request.send_history_reasoning,
    )?;
    let mut body = match request.provider.kind {
        ProviderKind::OpenAiCompatible => openai_body(request, &wire)?,
        ProviderKind::OpenAiResponses => responses_body(request, &wire)?,
        ProviderKind::Anthropic => anthropic_body(request, &wire)?,
        ProviderKind::Gemini | ProviderKind::Vertex => gemini_body(request, &wire)?,
    };
    request.thinking.apply(&mut body);
    // 速度（D402）：写不进去时**不改请求**，也不静默吞掉——`unsupported` 留给界面说原因。
    // 顺序放在 overrides 之前：用户自己在「自定义 Body」里写了 `service_tier` 时，
    // 他那份优先（`overrides.apply` 在最后）。
    request.speed.apply(&mut body);
    Ok(request.provider.overrides.apply(body))
}

/// 这一轮的媒体在这个端口上有没有发不出去的。
///
/// 先看**端口形状**（`media_wire::block_for` 会不会拒），报错时把"带了什么"一起说清：
/// 一句"不支持"没法让人判断是换模型、还是先转写。
fn media_problem(request: &ChatRequest) -> Option<String> {
    let kind = request.provider.kind;
    for (_, parts) in &request.images {
        for part in parts {
            if let Err(reason) = crate::media_wire::block_for(kind, part) {
                return Some(format!(
                    "{} 端口发不出这一轮的附件（{}）：{reason}",
                    kind.as_str(),
                    crate::media_wire::tally(parts)
                ));
            }
        }
    }
    None
}

fn apply_sampling(body: &mut Value, request: &ChatRequest) {
    let Some(object) = body.as_object_mut() else {
        return;
    };
    let max_field = request.provider.kind.max_tokens_field();
    if let Some(max_tokens) = request.max_tokens {
        object.insert(max_field.into(), Value::from(max_tokens));
    }
    if let Some(temperature) = request.temperature {
        object.insert("temperature".into(), Value::from(temperature));
    }
    if let Some(top_p) = request.top_p {
        object.insert("top_p".into(), Value::from(top_p));
    }
    // 停止词不在这里：Anthropic 叫 `stop_sequences`、Gemini 在 generationConfig 里、
    // Responses 压根没有这个参数。按端口各写各的，别用一个通用名糊过去。
}

/// 展开后的消息能不能被这一层表示。表示不了就报错——静默丢内容比报错糟得多。
fn ensure_representable(message: &crate::wire::WireMessage) -> Result<(), ChatError> {
    if message.role == Role::Tool && message.tool_call_id.is_none() {
        return Err(ChatError::Unsupported(format!(
            "工具结果 {} 没有 tool_call_id，对不上是哪次调用",
            message.id
        )));
    }
    if !message.tool_calls.is_empty() && message.role != Role::Assistant {
        return Err(ChatError::Unsupported(format!(
            "只有助手消息能带 tool_calls，{} 是 {}",
            message.id, message.role
        )));
    }
    Ok(())
}

fn tool_call_id(message: &crate::wire::WireMessage) -> Result<&str, ChatError> {
    message.tool_call_id.as_deref().ok_or_else(|| {
        ChatError::Unsupported(format!("工具结果消息 {} 没有 tool_call_id", message.id))
    })
}

/// OpenAI 系的工具参数是**字符串**；空串要给 `{}`，给 `""` 有个别网关不认。
fn json_arguments(call: &crate::message::OutgoingToolCall) -> String {
    if call.arguments.trim().is_empty() {
        "{}".to_string()
    } else {
        call.arguments.clone()
    }
}

fn tool_input(call: &crate::message::OutgoingToolCall) -> Result<Value, ChatError> {
    if call.arguments.trim().is_empty() {
        return Ok(json!({}));
    }
    match serde_json::from_str::<Value>(&call.arguments) {
        Ok(value @ Value::Object(_)) => Ok(value),
        Ok(_) => Err(ChatError::Unsupported(format!(
            "工具 {} 的参数必须是 JSON 对象，给的是非对象",
            call.name
        ))),
        Err(error) => Err(ChatError::Unsupported(format!(
            "工具 {} 的参数不是合法 JSON: {error}",
            call.name
        ))),
    }
}

/// 这一条消息上挂着的媒体（D524）。四个端口都从这里取，取法只有一份：
/// 按消息 id 找，找不到就是空——"没挂"与"挂了空列表"是同一件事，不必区分。
fn media_of<'a>(
    request: &'a ChatRequest,
    id: &crate::ids::MessageId,
) -> &'a [crate::message::ImagePart] {
    request
        .images
        .iter()
        .find(|(message, _)| message == id)
        .map(|(_, parts)| parts.as_slice())
        .unwrap_or(&[])
}

/// 末尾链上那个"必须带 `reasoning_content`"的下标（D538）。
///
/// 从末尾往回找第一条 assistant：末尾是 `assistant` 就是它自己，末尾是 `tool` 就跳过
/// 工具结果继续往回，末尾是 `user` 就**没有**（实测那种情况不检查）。
///
/// 为什么只看这一条而不是每条：实测 3 段工具往返里，只有最后那条带字段是 200，
/// 全都不带、或者只有第一条带，都是 400。要求"每条都带"会把上下文白涨一倍，
/// 而要求"一条都不带"根本过不去。
fn reasoning_tail(request: &ChatRequest, wire: &[crate::wire::WireMessage]) -> Option<usize> {
    // 三个前提缺一不可（每个都实测过）：
    // ① 这一轮真的发 `tools`（文本协议那一支不发，也就不检查）；
    // ② 模型有这个规矩；
    // ③ 思考没被显式关掉（`thinking.type=disabled` 时缺字段照样 200）。
    if request.tools.is_empty() || request.text_tools {
        return None;
    }
    if !request.provider.capabilities.reasoning_content_required {
        return None;
    }
    if !thinking_on(request) {
        return None;
    }
    if wire.last()?.role == Role::User {
        return None;
    }
    wire.iter()
        .rposition(|message| message.role == Role::Assistant)
}

/// 这一轮到底有没有开着思考（D538）。
///
/// 现在**恒为 true**，而且这是如实的，不是偷懒：`ThinkingSetting::disabled()` 是
/// `field: None` + `effort: None`，对 OpenAI 兼容端点等于一个思考字段都不发——
/// 而 DeepSeek 的默认是"开着、effort 默认 high"。所以从上游看，思考从来没有被关掉过。
///
/// 所以判据不能写成 `effort.is_some()`：那是"我们没指定"，不是"关掉了"。
/// 等哪天真发 `{"thinking":{"type":"disabled"}}`（见 D538 的欠账），这一行要改成读那个状态。
fn thinking_on(_request: &ChatRequest) -> bool {
    true
}

/// 内置工具那一项（D552）。三家形状不一样，所以分开写、分开测。
///
/// 为什么是一个纯函数：这四个 JSON 的形状是本轮查文档定下来的（见 [`ChatRequest::builtin_tools`]
/// 那张表），而写错了的表现是上游 400 加一句含糊的话。纯函数能一条一条钉住。
///
/// 返回 `None` 有两种意思，界面上说得清：这个端口没有这个能力（OpenAI 兼容的
/// `web_search_options` 只有 search 系模型认，所以那里给 `Some`），或者这一轮不该加。
pub fn builtin_tool_entry(kind: ProviderKind) -> Option<Value> {
    match kind {
        // chat/completions 的联网搜索不是 `tools` 里的一项，是一个顶层字段。
        // 所以这里给 `None`，由 `openai_body` 单独写那个字段。
        ProviderKind::OpenAiCompatible => None,
        ProviderKind::OpenAiResponses => Some(json!({"type": "web_search"})),
        // 带日期的那一版是"基础搜索"，不带动态过滤——那一种要 code execution 配合，
        // 而这一层不发 code execution 工具。
        ProviderKind::Anthropic => Some(json!({
            "type": "web_search_20250305",
            "name": "web_search",
        })),
        ProviderKind::Gemini | ProviderKind::Vertex => Some(json!({"google_search": {}})),
    }
}

/// 这个端口的内置工具能不能和自定义工具同发（D552）。
///
/// 只有 Gemini 说不能：`google_search` 与 `functionDeclarations` 放在同一个 `tools` 里，
/// 它直接回 400 `Built-in tools ({google_search}) and Custom tools (Function Calling)
/// cannot be combined in the same request`。
///
/// 所以那一支的判据是**二选一**，而且要让调用方知道选的是哪个——静默丢掉一边，
/// 用户看到的是"我开了搜索，它没搜"或者"工具不调了"，两样都追不回来。
pub fn builtin_coexists_with_custom(kind: ProviderKind) -> bool {
    !matches!(kind, ProviderKind::Gemini | ProviderKind::Vertex)
}

fn openai_body(
    request: &ChatRequest,
    wire: &[crate::wire::WireMessage],
) -> Result<Value, ChatError> {
    let replay = request.effective_replay();
    // 末尾链（D538）：带 tools 时，末尾那条 assistant 必须带 `reasoning_content`。
    // 判据是**位置**，不是内容——值是空串也算数（实测，见 ProviderCapabilities 那条注释）。
    let tail = reasoning_tail(request, wire);
    let mut messages = Vec::new();
    for (index, message) in wire.iter().enumerate() {
        ensure_representable(message)?;
        let images = media_of(request, &message.id);
        let mut item = openai_message(message, replay, images)?;
        if let Some(at) = tail {
            if at == index {
                // 有原文且这一档允许回传就用原文；否则空串。
                // **不是**"没有就不写"：缺这个字段本身就会 400。
                let value = match &message.reasoning {
                    Some(text) if replay == ReasoningReplay::Always => text.clone(),
                    _ => String::new(),
                };
                if item.get("reasoning_content").is_none() {
                    item["reasoning_content"] = Value::String(value);
                }
            }
        }
        messages.push(item);
    }

    let mut body = json!({
        "model": request.model,
        "messages": messages,
        "stream": request.stream,
    });
    // 流式 usage 要显式要：OpenAI 系默认不发，实测有的端点给、有的怎么逼都不给。
    // 非流式不需要它（usage 无条件带回来）。
    if request.stream && request.provider.capabilities.streaming_usage {
        body["stream_options"] = json!({"include_usage": true});
    }
    // 文本协议（D522）：工具说明已经在提示词里，请求里**一个 tools 字段都不发**。
    // 调用方本该把 `tools` 清空；这里再挡一道——发出去的话，模型会看到两份说明，
    // 而它并不支持结构化调用，那两份只会互相打架。
    if !request.tools.is_empty() && !request.text_tools {
        let tools: Vec<Value> = request
            .tools
            .iter()
            .map(|tool| {
                let mut function = json!({"name": tool.name, "parameters": tool.parameters});
                if let Some(description) = &tool.description {
                    function["description"] = Value::String(description.clone());
                }
                json!({"type": "function", "function": function})
            })
            .collect();
        body["tools"] = Value::Array(tools);
        // `tool_choice` 必须显式给 `auto`（2026-11-03 真机定位）。
        //
        // 回来的 `tool_calls` 第一片里 `name` 是正常的；我们不带，回来的 `name`
        // 从头到尾都是空串——模型照样"调"了，但名字丢了，一个工具也跑不起来。
        // 省略它按规范等于 auto，可这个网关显然不是这么实现的。
        body["tool_choice"] = Value::String("auto".into());
    }
    // 内置联网搜索（D552）：chat/completions 里它不是 `tools` 的一项，是一个**顶层字段**。
    // 只有 search 系模型（`gpt-4o-search-preview` 那一类）认它；别的模型收到这个字段
    // 会 400，所以它是用户显式打开才发，不是默认值。
    if request.builtin_tools {
        body["web_search_options"] = json!({});
    }
    if !request.stop.is_empty() {
        body["stop"] = json!(request.stop);
    }
    apply_sampling(&mut body, request);
    Ok(body)
}

fn openai_message(
    message: &crate::wire::WireMessage,
    replay: ReasoningReplay,
    images: &[crate::message::ImagePart],
) -> Result<Value, ChatError> {
    if message.role == Role::Tool {
        let id = tool_call_id(message)?;
        return Ok(json!({
            "role": "tool",
            "tool_call_id": id,
            "content": message.content,
        }));
    }

    let mut item = json!({"role": message.role.as_str(), "content": message.content});
    // 媒体块只在用户消息上发：助手/工具消息带图是另一套协议（编辑回传），现在不做。
    if !images.is_empty() {
        if message.role != Role::User {
            return Err(ChatError::Unsupported(format!(
                "只有用户消息能带附件，{} 是 {}",
                message.id, message.role
            )));
        }
        let mut parts = vec![json!({"type": "text", "text": message.content})];
        for media in images {
            parts.push(
                crate::media_wire::block_for(ProviderKind::OpenAiCompatible, media)
                    .map_err(ChatError::Unsupported)?,
            );
        }
        item["content"] = Value::Array(parts);
    }
    if message.role == Role::Assistant {
        if replay == ReasoningReplay::Always {
            if let Some(reasoning) = &message.reasoning {
                item["reasoning_content"] = Value::String(reasoning.clone());
            }
        }
        if !message.tool_calls.is_empty() {
            let calls: Vec<Value> = message
                .tool_calls
                .iter()
                .map(|call| {
                    json!({
                        "id": call.id,
                        "type": "function",
                        "function": {"name": call.name, "arguments": json_arguments(call)},
                    })
                })
                .collect();
            item["tool_calls"] = Value::Array(calls);
        }
    }
    Ok(item)
}

fn responses_body(
    request: &ChatRequest,
    wire: &[crate::wire::WireMessage],
) -> Result<Value, ChatError> {
    let mut input = Vec::new();
    let mut instructions: Option<String> = None;
    for message in wire {
        ensure_representable(message)?;
        match message.role {
            Role::System => push_paragraph(&mut instructions, &message.content),
            Role::User => {
                let mut content = vec![json!({"type": "input_text", "text": message.content})];
                for media in media_of(request, &message.id) {
                    content.push(
                        crate::media_wire::block_for(ProviderKind::OpenAiResponses, media)
                            .map_err(ChatError::Unsupported)?,
                    );
                }
                input.push(json!({"role": "user", "content": content}));
            }
            Role::Assistant => {
                // 加密思考（D592）：`reasoning` item 排在正文前面，密文原样带回去。
                if request.replay_encrypted {
                    if let Some(sig) = message.reasoning_signature.as_deref() {
                        input.push(json!({
                            "type": "reasoning",
                            "summary": [],
                            "encrypted_content": sig,
                        }));
                    }
                }
                if !message.content.is_empty() {
                    input.push(json!({
                        "role": "assistant",
                        "content": [{"type": "output_text", "text": message.content}],
                    }));
                }
                // 工具调用在这里是**顶层 item**，不是 message 里的字段
                for call in &message.tool_calls {
                    input.push(json!({
                        "type": "function_call",
                        "call_id": call.id,
                        "name": call.name,
                        "arguments": json_arguments(call),
                    }));
                }
            }
            Role::Tool => {
                let id = tool_call_id(message)?;
                input.push(json!({
                    "type": "function_call_output",
                    "call_id": id,
                    "output": message.content,
                }));
            }
        }
    }

    let mut body = json!({
        "model": request.model,
        "input": input,
        "stream": request.stream,
    });
    if let Some(instructions) = instructions {
        body["instructions"] = Value::String(instructions);
    }
    // 无状态端点要显式要加密思考（D592），否则响应里没有 encrypted_content 可存。
    if request.replay_encrypted {
        body["include"] = json!(["reasoning.encrypted_content"]);
    }
    if !request.tools.is_empty() && !request.text_tools {
        let tools: Vec<Value> = request
            .tools
            .iter()
            .map(|tool| {
                // Responses 的 function 是**扁平**的，没有 chat 那层 `function` 包裹
                let mut item =
                    json!({"type": "function", "name": tool.name, "parameters": tool.parameters});
                if let Some(description) = &tool.description {
                    item["description"] = Value::String(description.clone());
                }
                item
            })
            .collect();
        body["tools"] = Value::Array(tools);
    }
    // 内置联网搜索（D552）：Responses 里它是 `tools` 的一项，与 function 并列。
    if request.builtin_tools {
        if let Some(entry) = builtin_tool_entry(ProviderKind::OpenAiResponses) {
            match body["tools"].as_array_mut() {
                Some(list) => list.push(entry),
                None => body["tools"] = Value::Array(vec![entry]),
            }
        }
    }
    // Responses 没有 stop 参数：给了也发不出去（记在 docs 的未做项里）
    apply_sampling(&mut body, request);
    Ok(body)
}

fn anthropic_body(
    request: &ChatRequest,
    wire: &[crate::wire::WireMessage],
) -> Result<Value, ChatError> {
    let replay = request.effective_replay();
    let mut system: Option<String> = None;
    let mut messages: Vec<Value> = Vec::new();
    for message in wire {
        ensure_representable(message)?;
        match message.role {
            Role::System => push_paragraph(&mut system, &message.content),
            Role::User => {
                let mut blocks = vec![json!({"type": "text", "text": message.content})];
                for media in media_of(request, &message.id) {
                    blocks.push(
                        crate::media_wire::block_for(ProviderKind::Anthropic, media)
                            .map_err(ChatError::Unsupported)?,
                    );
                }
                push_anthropic_blocks(&mut messages, "user", blocks);
            }
            Role::Assistant => {
                let mut blocks = Vec::new();
                // 加密思考（D592）：thinking 块必须带签名，而且要排在正文 / 工具前面。
                if request.replay_encrypted {
                    if let Some(sig) = message.reasoning_signature.as_deref() {
                        let thinking = message.reasoning.clone().unwrap_or_default();
                        if thinking.is_empty() {
                            // redacted_thinking：整块就是密文。
                            blocks.push(json!({"type": "redacted_thinking", "data": sig}));
                        } else {
                            blocks.push(json!({
                                "type": "thinking",
                                "thinking": thinking,
                                "signature": sig,
                            }));
                        }
                    }
                }
                if replay == ReasoningReplay::Always
                    && message.reasoning.is_some()
                    && message.reasoning_signature.is_none()
                {
                    // 要回放却没有签名：宁可报错，也不发一个无签名块去换 400。
                    return Err(ChatError::Unsupported(format!(
                        "Anthropic 的思考回放需要 signature，消息 {} 没有签名",
                        message.id
                    )));
                }
                if !message.content.is_empty() {
                    blocks.push(json!({"type": "text", "text": message.content}));
                }
                for call in &message.tool_calls {
                    // `input` 在这边必须是**对象**
                    blocks.push(json!({
                        "type": "tool_use",
                        "id": call.id,
                        "name": call.name,
                        "input": tool_input(call)?,
                    }));
                }
                if blocks.is_empty() {
                    return Err(ChatError::Unsupported(format!(
                        "助手消息 {} 既没有正文也没有工具调用，发出去是非法请求",
                        message.id
                    )));
                }
                push_anthropic_blocks(&mut messages, "assistant", blocks);
            }
            Role::Tool => {
                let id = tool_call_id(message)?;
                // 工具结果在 Anthropic 侧是 **user 轮里的 tool_result 块**，不是新角色
                push_anthropic_blocks(
                    &mut messages,
                    "user",
                    vec![json!({
                        "type": "tool_result",
                        "tool_use_id": id,
                        "content": message.content,
                    })],
                );
            }
        }
    }

    let mut body = json!({
        "model": request.model,
        // max_tokens 在 Anthropic 是必填，没给也得给一个
        "max_tokens": request.max_tokens.unwrap_or(FALLBACK_MAX_TOKENS),
        "messages": messages,
        "stream": request.stream,
    });
    if let Some(system) = system {
        body["system"] = Value::String(system);
    }
    if !request.tools.is_empty() && !request.text_tools {
        let tools: Vec<Value> = request
            .tools
            .iter()
            .map(|tool| {
                let mut item = json!({"name": tool.name, "input_schema": tool.parameters});
                if let Some(description) = &tool.description {
                    item["description"] = Value::String(description.clone());
                }
                item
            })
            .collect();
        body["tools"] = Value::Array(tools);
    }
    // 内置联网搜索（D552）：Anthropic 的 server tool 与 user-defined 工具同一个数组，
    // 所以这里只是往那份列表里再推一项。`web_search_20250305` 是基础版：
    // 带日期的新版本要 code execution 配合做动态过滤，而这一层不发那个工具。
    if request.builtin_tools {
        if let Some(entry) = builtin_tool_entry(ProviderKind::Anthropic) {
            match body["tools"].as_array_mut() {
                Some(list) => list.push(entry),
                None => body["tools"] = Value::Array(vec![entry]),
            }
        }
    }
    if !request.stop.is_empty() {
        body["stop_sequences"] = json!(request.stop);
    }
    apply_sampling(&mut body, request);
    Ok(body)
}

/// 连续同角色的块并进同一条消息。Anthropic 要求 user / assistant 交替，
/// 与其指望上游帮我合并，不如自己先合干净。
fn push_anthropic_blocks(messages: &mut Vec<Value>, role: &str, blocks: Vec<Value>) {
    if let Some(last) = messages.last_mut() {
        if last["role"] == json!(role) {
            if let Some(content) = last["content"].as_array_mut() {
                content.extend(blocks);
                return;
            }
        }
    }
    messages.push(json!({"role": role, "content": blocks}));
}

fn gemini_body(
    request: &ChatRequest,
    wire: &[crate::wire::WireMessage],
) -> Result<Value, ChatError> {
    if !request.tools.is_empty() && !request.text_tools {
        // 不做"看起来像那么回事"的转换：Gemini 要 OpenAPI 子集（type 大写、
        // 不支持 $ref/oneOf/anyOf），静默改写 schema 会让模型按错的形状出参数。
        return Err(ChatError::Unsupported(
            "Gemini 的工具声明要 OpenAPI 子集（type 大写、无 $ref/oneOf），转换还没做（D41）"
                .into(),
        ));
    }

    // Gemini 的 functionResponse 只认**函数名**，不认 call id。
    // 结果消息里存的是 id，所以先从历史里把 id→name 建起来。
    let mut names: HashMap<&str, &str> = HashMap::new();
    let all_calls: Vec<crate::message::OutgoingToolCall> = wire
        .iter()
        .flat_map(|message| message.tool_calls.clone())
        .collect();
    for call in &all_calls {
        names.insert(call.id.as_str(), call.name.as_str());
    }

    let mut contents: Vec<Value> = Vec::new();
    let mut system: Option<String> = None;
    for message in wire {
        ensure_representable(message)?;
        match message.role {
            Role::System => push_paragraph(&mut system, &message.content),
            Role::User => {
                let mut parts = vec![json!({"text": message.content})];
                for media in media_of(request, &message.id) {
                    parts.push(
                        crate::media_wire::gemini_part(media).map_err(ChatError::Unsupported)?,
                    );
                }
                push_gemini_parts(&mut contents, "user", parts);
            }
            Role::Assistant => {
                let mut parts = Vec::new();
                // 加密思考（D592）：thoughtSignature 跟这个 part 一起回去。
                if request.replay_encrypted {
                    if let Some(sig) = message.reasoning_signature.as_deref() {
                        let thinking = message.reasoning.clone().unwrap_or_default();
                        if thinking.is_empty() {
                            parts.push(json!({"thought": true, "thoughtSignature": sig}));
                        } else {
                            parts.push(json!({
                                "thought": true,
                                "text": thinking,
                                "thoughtSignature": sig,
                            }));
                        }
                    }
                }
                if !message.content.is_empty() {
                    parts.push(json!({"text": message.content}));
                }
                for call in &message.tool_calls {
                    parts.push(json!({
                        "functionCall": {"name": call.name, "args": tool_input(call)?},
                    }));
                }
                if parts.is_empty() {
                    continue;
                }
                push_gemini_parts(&mut contents, "model", parts);
            }
            Role::Tool => {
                let id = tool_call_id(message)?;
                let name = names.get(id).copied().ok_or_else(|| {
                    ChatError::Unsupported(format!(
                        "Gemini 的工具结果要函数名，但历史里找不到 id={id} 的那次调用"
                    ))
                })?;
                // 文档里 role 有 `user` 与 `function` 两种写法（生成式语言 API 的示例
                // 用 function，Vertex 的 REST 示例用 user）。这里走 user，见 D41。
                push_gemini_parts(
                    &mut contents,
                    "user",
                    vec![json!({
                        "functionResponse": {
                            "name": name,
                            "response": tool_response(message),
                        },
                    })],
                );
            }
        }
    }

    let mut generation = serde_json::Map::new();
    if let Some(max_tokens) = request.max_tokens {
        generation.insert("maxOutputTokens".into(), Value::from(max_tokens));
    }
    if let Some(temperature) = request.temperature {
        generation.insert("temperature".into(), Value::from(temperature));
    }
    if let Some(top_p) = request.top_p {
        generation.insert("topP".into(), Value::from(top_p));
    }
    if !request.stop.is_empty() {
        generation.insert("stopSequences".into(), json!(request.stop));
    }

    let mut body = json!({
        "contents": contents,
    });
    if let Some(system) = system {
        body["systemInstruction"] = json!({"parts": [{"text": system}]});
    }
    // 即使为空也留着 generationConfig：思考字段要往里写（ThinkingSetting 会自己建，
    // 但显式给一个空对象能让"我们确实想设生成参数"这件事在日志里看得出来）
    body["generationConfig"] = Value::Object(generation);
    // 内置联网搜索（D552）：Gemini 的 `google_search` 与自定义 function declaration
    // **不能同发**——同一个 `tools` 里两样都有时它回 400 `Built-in tools ({google_search})
    // and Custom tools (Function Calling) cannot be combined in the same request`。
    //
    // 而这一支上面已经因为"要 OpenAPI 子集、转换还没做"把自定义工具拒掉了（D41），
    // 所以这里能到的都是"没有自定义工具"的情形，加进去不冲突。
    //
    // 反过来，等哪天 D41 做完了（自定义工具也能发），这一行必须先看
    // `builtin_coexists_with_custom` 再决定——那时候是二选一，不是叠加。
    if request.builtin_tools {
        if let Some(entry) = builtin_tool_entry(ProviderKind::Gemini) {
            body["tools"] = Value::Array(vec![entry]);
        }
    }
    Ok(body)
}

/// 连续同角色的 part 并成一条 content。Gemini 要求"多个并行调用的结果放在同一轮里"。
fn push_gemini_parts(contents: &mut Vec<Value>, role: &str, parts: Vec<Value>) {
    if let Some(last) = contents.last_mut() {
        if last["role"] == json!(role) {
            if let Some(existing) = last["parts"].as_array_mut() {
                existing.extend(parts);
                return;
            }
        }
    }
    contents.push(json!({"role": role, "parts": parts}));
}

/// `functionResponse.response` 必须是**对象**。工具结果是字符串时：
/// 能解析成对象就用它，否则包一层 `{"result": ...}`——直接塞字符串会被上游拒。
fn tool_response(message: &crate::wire::WireMessage) -> Value {
    match serde_json::from_str::<Value>(&message.content) {
        Ok(value @ Value::Object(_)) => value,
        Ok(other) => json!({"result": other}),
        Err(_) => json!({"result": message.content}),
    }
}

fn push_paragraph(slot: &mut Option<String>, text: &str) {
    match slot {
        Some(existing) => {
            existing.push_str("\n\n");
            existing.push_str(text);
        }
        None => *slot = Some(text.to_string()),
    }
}

fn truncate(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    let head: String = text.chars().take(limit).collect();
    format!("{head}…")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::LogicalClock;
    use crate::ids::{MessageId, SessionId};
    use crate::provider::{BodyOverrides, ProviderCapabilities};
    use std::io::Cursor;
    use std::sync::Mutex;

    /// 流式（0.15n）：增量按顺序交出去，拼出来的 `Completion` 与 `complete()` 同形。
    #[test]
    fn collect_folds_a_stream_into_a_completion() {
        // 用 serde_json 搭帧：手写转义在工具参数那一帧上极容易少一个括号，
        // 而那种错会伪装成"解析器坏了"。
        let frames = [
            json!({"id":"chatcmpl-1","model":"m-1","choices":[{"index":0,"delta":{"content":"你"}}]}),
            json!({"choices":[{"index":0,"delta":{"content":"好"}}]}),
            json!({"choices":[{"index":0,"delta":{"reasoning_content":"想一想"}}]}),
            json!({"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"{\"path\":"}}]}}]}),
            json!({"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"a\"}"}}]},"finish_reason":"tool_calls"}]}),
            json!({"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}),
        ];
        let mut raw = String::new();
        for frame in &frames {
            raw.push_str("data: ");
            raw.push_str(&frame.to_string());
            raw.push_str("\n\n");
        }
        raw.push_str("data: [DONE]\n\n");
        let mut stream = ChatStream::new(
            ProviderKind::OpenAiCompatible,
            Box::new(std::io::Cursor::new(raw.as_bytes().to_vec())),
        );

        let mut deltas: Vec<String> = Vec::new();
        let collected = stream
            .collect_all(|text, thinking| {
                if !text.is_empty() {
                    deltas.push(format!("T{text}"));
                }
                if !thinking.is_empty() {
                    deltas.push(format!("R{thinking}"));
                }
            })
            .unwrap();

        // 增量按到达顺序交给调用方（界面就是靠这个逐字画的）。
        assert_eq!(deltas, vec!["T你", "T好", "R想一想"], "{deltas:?}");
        assert_eq!(collected.completion.text, "你好");
        assert_eq!(collected.completion.reasoning, "想一想");
        assert_eq!(collected.completion.finish, FinishReason::ToolCalls);
        assert_eq!(collected.completion.usage.prompt_tokens, 10);
        assert_eq!(collected.completion.usage.completion_tokens, 5);
        assert_eq!(collected.completion.model.as_deref(), Some("m-1"));
        assert!(collected.interrupted.is_none());
        // 工具参数是**分片**来的：拼装只在这条路上做一次。
        assert_eq!(collected.completion.tool_calls.len(), 1);
        assert_eq!(collected.completion.tool_calls[0].name, "read_file");
        assert_eq!(
            collected.completion.tool_calls[0].arguments,
            "{\"path\":\"a\"}"
        );
    }

    /// 流断了（没等到终止信号）：正文留着，`interrupted` 说明原因——**不当作失败**。
    #[test]
    fn collect_keeps_the_text_when_the_stream_breaks_early() {
        let raw = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"说到一半\"}}]}\n\n";
        let mut stream = ChatStream::new(
            ProviderKind::OpenAiCompatible,
            Box::new(std::io::Cursor::new(raw.as_bytes().to_vec())),
        );
        let collected = stream.collect_all(|_, _| {}).unwrap();
        assert_eq!(collected.completion.text, "说到一半");
        assert!(collected.interrupted.is_some(), "断流要能看出来");
        assert_eq!(
            collected.completion.finish,
            FinishReason::Unknown("interrupted".into()),
            "断流不许假装正常结束"
        );
    }

    fn message(session: SessionId, seq: u64, role: Role, text: &str) -> Message {
        Message::text(
            MessageId::new(session, seq),
            role,
            crate::source::SourceTag::History,
            text,
            1,
            crate::engine::now_ms(),
            LogicalClock::new(seq),
        )
    }

    fn tool_call_message(
        session: SessionId,
        seq: u64,
        id: &str,
        name: &str,
        arguments: &str,
    ) -> Message {
        Message::tool_call_message(
            MessageId::new(session, seq),
            vec![crate::message::OutgoingToolCall::new(id, name, arguments)],
            1,
            crate::engine::now_ms(),
            LogicalClock::new(seq),
        )
    }

    /// 一轮：调用与它的结果在同一条消息里（D258 折行后的形状）。
    fn tool_call_with_output(
        session: SessionId,
        seq: u64,
        id: &str,
        name: &str,
        arguments: &str,
        output: &str,
    ) -> Message {
        let mut message = tool_call_message(session, seq, id, name, arguments);
        message.set_tool_output(id, output, crate::message::ToolStatus::Ok);
        message
    }

    fn request_with(kind: ProviderKind, base: &str) -> ChatRequest {
        let mut provider = ProviderConfig::new("p", kind, base);
        provider.capabilities = match kind {
            ProviderKind::OpenAiCompatible => ProviderCapabilities::openai_like(),
            _ => ProviderCapabilities::conservative(),
        };
        ChatRequest::new(provider, "test-model")
    }

    // ---- 请求体 ----

    #[test]
    fn empty_messages_are_refused_before_hitting_the_wire() {
        // 实测：本机代理对空 messages 回 HTTP 400 / upstream_rejected，
        // 那条错误里没有任何能定位到"你忘了放消息"的信息
        let request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1");
        let error = build_body(&request).unwrap_err();
        assert!(matches!(error, ChatError::Unsupported(_)));
        assert!(error.to_string().contains("messages 是空的"));
    }

    /// D538：带 `tools` 时，末尾那条 assistant 必须带 `reasoning_content` 字段。
    ///
    /// 判据来自实测（2026-12-10，DeepSeek 官方端点）：末尾是 `user` 时缺字段照样 200；
    /// 末尾是 `assistant`（续话）或 `tool`（工具往返）时缺字段 400，而**值给空串就过**。
    #[test]
    fn deepseek_needs_reasoning_content_on_the_tail_assistant() {
        let session = SessionId::new();
        let mut provider = ProviderConfig::new("p", ProviderKind::OpenAiCompatible, "https://x/v1");
        provider.capabilities = ProviderCapabilities {
            reasoning_content_required: true,
            ..ProviderCapabilities::openai_like()
        };
        let spec =
            crate::runtime::ToolSpec::new("get_date", json!({"type": "object", "properties": {}}));

        // ① 工具往返：末尾是 tool → 它前面那条 assistant 要有字段（空串）
        let call = tool_call_with_output(session, 2, "c1", "get_date", "{}", "2026-12-10");
        let request = ChatRequest::new(provider.clone(), "test-model")
            .messages(vec![message(session, 1, Role::User, "今天几号"), call])
            .tools(vec![spec.clone()]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert_eq!(messages[0]["role"], json!("user"));
        assert_eq!(
            messages[1]["reasoning_content"],
            json!(""),
            "末尾是 tool，它前面那条 assistant 必须带空串：{body}"
        );

        // ② 续话：末尾就是 assistant，而且它**不是**这个端点生成的（没有原文）
        let request = ChatRequest::new(provider.clone(), "test-model")
            .messages(vec![
                message(session, 1, Role::User, "写个开头"),
                message(session, 2, Role::Assistant, "猫坐在窗台上"),
            ])
            .tools(vec![spec.clone()]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert_eq!(messages[1]["reasoning_content"], json!(""), "{body}");

        // ③ 末尾是 user：**不加**（实测那种情况不检查，加了只是白占上下文）
        let request = ChatRequest::new(provider.clone(), "test-model")
            .messages(vec![
                message(session, 1, Role::Assistant, "猫坐在窗台上"),
                message(session, 2, Role::User, "继续"),
            ])
            .tools(vec![spec.clone()]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert!(
            messages[0].get("reasoning_content").is_none(),
            "末尾是 user 时不该补：{body}"
        );

        // ④ 这一轮不带 tools：不加（文本协议也一样）
        let request = ChatRequest::new(provider.clone(), "test-model").messages(vec![
            message(session, 1, Role::User, "写个开头"),
            message(session, 2, Role::Assistant, "猫坐在窗台上"),
        ]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert!(
            messages[1].get("reasoning_content").is_none(),
            "不带 tools 时不检查：{body}"
        );

        // ⑤ 模型没有这个规矩：不加
        let plain = ProviderConfig::new("p", ProviderKind::OpenAiCompatible, "https://x/v1");
        let request = ChatRequest::new(plain, "test-model")
            .messages(vec![
                message(session, 1, Role::User, "写个开头"),
                message(session, 2, Role::Assistant, "猫坐在窗台上"),
            ])
            .tools(vec![spec]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert!(
            messages[1].get("reasoning_content").is_none(),
            "没这个规矩的模型不该被塞字段：{body}"
        );
    }

    #[test]
    fn openai_body_asks_for_stream_and_streaming_usage() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1")
            .messages(vec![
                message(session, 1, Role::System, "你是猫娘"),
                message(session, 2, Role::User, "你好"),
            ])
            .max_tokens(1024)
            .temperature(0.7);

        let body = build_body(&request).unwrap();
        assert_eq!(body["model"], json!("test-model"));
        assert_eq!(body["stream"], json!(true));
        assert_eq!(body["stream_options"]["include_usage"], json!(true));
        assert_eq!(body["max_tokens"], json!(1024));
        assert_eq!(body["messages"][0]["role"], json!("system"));
        assert_eq!(body["messages"][1]["role"], json!("user"));
        assert_eq!(body["messages"][1]["content"], json!("你好"));
    }

    #[test]
    fn thinking_is_written_before_overrides_so_mask_can_remove_it() {
        use crate::provider::{ThinkingEffort, ThinkingField};

        let session = SessionId::new();
        let mut request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1")
            .messages(vec![message(session, 1, Role::User, "hi")])
            .thinking(
                ThinkingSetting::with_field(ThinkingField::OpenAiEffort)
                    .effort(ThinkingEffort::High),
            );
        assert_eq!(
            build_body(&request).unwrap()["reasoning_effort"],
            json!("high")
        );

        // 用户屏蔽掉这个字段（比如网关不认）→ 必须真的不见
        request.provider.overrides = BodyOverrides {
            provider: Some(json!({"reasoning_effort": "low"})),
            model: None,
            mask: vec!["reasoning_effort".into()],
        };
        let body = build_body(&request).unwrap();
        assert!(body.get("reasoning_effort").is_none(), "{body}");
    }

    #[test]
    fn anthropic_body_keeps_system_out_of_messages_and_fills_max_tokens() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![
                message(session, 1, Role::System, "规则一"),
                message(session, 2, Role::System, "规则二"),
                message(session, 3, Role::User, "问题"),
            ]);

        let body = build_body(&request).unwrap();
        assert_eq!(body["system"], json!("规则一\n\n规则二"));
        assert_eq!(body["messages"].as_array().unwrap().len(), 1);
        assert_eq!(body["messages"][0]["role"], json!("user"));
        assert_eq!(body["messages"][0]["content"][0]["type"], json!("text"));
        // max_tokens 是必填；没给就用兜底值，不能省
        assert_eq!(body["max_tokens"], json!(FALLBACK_MAX_TOKENS));
    }

    #[test]
    fn anthropic_merges_consecutive_same_role_messages() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![
                message(session, 1, Role::User, "一"),
                message(session, 2, Role::User, "二"),
                message(session, 3, Role::Assistant, "答"),
            ]);
        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert_eq!(messages.len(), 2, "{body}");
        assert_eq!(messages[0]["content"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn gemini_body_uses_model_role_and_system_instruction() {
        let session = SessionId::new();
        let mut request = request_with(
            ProviderKind::Gemini,
            "https://generativelanguage.googleapis.com/v1beta",
        )
        .messages(vec![
            message(session, 1, Role::System, "你是猫娘"),
            message(session, 2, Role::User, "你好"),
            message(session, 3, Role::Assistant, "喵"),
        ])
        .max_tokens(2048);
        request.thinking =
            ThinkingSetting::with_field(crate::provider::ThinkingField::GeminiThinkingConfig)
                .budget(1024);

        let body = build_body(&request).unwrap();
        assert_eq!(body["contents"][0]["role"], json!("user"));
        assert_eq!(body["contents"][1]["role"], json!("model"));
        assert_eq!(
            body["systemInstruction"]["parts"][0]["text"],
            json!("你是猫娘")
        );
        assert_eq!(body["generationConfig"]["maxOutputTokens"], json!(2048));
        assert_eq!(
            body["generationConfig"]["thinkingConfig"]["thinkingBudget"],
            json!(1024)
        );
    }

    #[test]
    fn responses_body_uses_input_items_and_instructions() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::OpenAiResponses, "https://api.example/v1")
            .messages(vec![
                message(session, 1, Role::System, "规则"),
                message(session, 2, Role::User, "问题"),
            ])
            .max_tokens(512);

        let body = build_body(&request).unwrap();
        assert_eq!(body["instructions"], json!("规则"));
        assert_eq!(body["input"][0]["content"][0]["type"], json!("input_text"));
        // Responses 不吃 max_tokens
        assert_eq!(body["max_output_tokens"], json!(512));
        assert!(body.get("max_tokens").is_none());
    }

    #[test]
    fn openai_wires_tool_calls_and_results() {
        let session = SessionId::new();
        let mut request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1")
            .messages(vec![
                message(session, 1, Role::User, "读一下 a.md"),
                tool_call_with_output(
                    session,
                    2,
                    "call_1",
                    "read_file",
                    "{\"path\":\"a.md\"}",
                    "文件内容",
                ),
            ]);
        request.stop = vec!["STOP".into()];

        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert_eq!(messages[1]["tool_calls"][0]["id"], json!("call_1"));
        assert_eq!(
            messages[1]["tool_calls"][0]["function"]["name"],
            json!("read_file")
        );
        // 参数在 OpenAI 系是**字符串**
        assert_eq!(
            messages[1]["tool_calls"][0]["function"]["arguments"],
            json!("{\"path\":\"a.md\"}")
        );
        assert_eq!(messages[2]["role"], json!("tool"));
        assert_eq!(messages[2]["tool_call_id"], json!("call_1"));
        assert_eq!(messages[2]["content"], json!("文件内容"));
        assert_eq!(body["stop"], json!(["STOP"]));
    }

    #[test]
    fn anthropic_puts_tool_result_in_a_user_turn_with_an_object_input() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![
                message(session, 1, Role::User, "读一下 a.md"),
                tool_call_with_output(
                    session,
                    2,
                    "toolu_1",
                    "read_file",
                    "{\"path\":\"a.md\"}",
                    "文件内容",
                ),
            ]);

        let body = build_body(&request).unwrap();
        let messages = body["messages"].as_array().unwrap();
        assert_eq!(messages.len(), 3, "user / assistant / user: {body}");
        let tool_use = &messages[1]["content"][0];
        assert_eq!(tool_use["type"], json!("tool_use"));
        assert_eq!(tool_use["id"], json!("toolu_1"));
        // `input` 必须是对象，不是字符串
        assert_eq!(tool_use["input"]["path"], json!("a.md"));
        let tool_result = &messages[2]["content"][0];
        assert_eq!(messages[2]["role"], json!("user"));
        assert_eq!(tool_result["type"], json!("tool_result"));
        assert_eq!(tool_result["tool_use_id"], json!("toolu_1"));
    }

    #[test]
    fn responses_uses_function_call_items_not_message_fields() {
        let session = SessionId::new();
        let request = request_with(ProviderKind::OpenAiResponses, "https://api.example/v1")
            .messages(vec![
                message(session, 1, Role::User, "查一下"),
                tool_call_with_output(
                    session,
                    2,
                    "call_1",
                    "get_weather",
                    "{\"city\":\"Paris\"}",
                    "{\"temp\":21}",
                ),
            ]);

        let body = build_body(&request).unwrap();
        let input = body["input"].as_array().unwrap();
        let call = input
            .iter()
            .find(|item| item["type"] == json!("function_call"))
            .expect("缺 function_call item");
        assert_eq!(call["call_id"], json!("call_1"));
        assert_eq!(call["name"], json!("get_weather"));
        // 结果要能按 call_id 对上
        let output = input
            .iter()
            .find(|item| item["type"] == json!("function_call_output"))
            .expect("缺 function_call_output item");
        assert_eq!(output["call_id"], json!("call_1"));
        assert_eq!(output["output"], json!("{\"temp\":21}"));
    }

    #[test]
    fn gemini_resolves_the_function_name_from_history() {
        let session = SessionId::new();
        let request = request_with(
            ProviderKind::Gemini,
            "https://generativelanguage.googleapis.com/v1beta",
        )
        .messages(vec![
            message(session, 1, Role::User, "读一下 a.md"),
            // 工具结果是纯文本，不是 JSON
            tool_call_with_output(
                session,
                2,
                "call_1",
                "read_file",
                "{\"path\":\"a.md\"}",
                "文件内容",
            ),
        ]);

        let body = build_body(&request).unwrap();
        let contents = body["contents"].as_array().unwrap();
        assert_eq!(contents[1]["role"], json!("model"));
        assert_eq!(
            contents[1]["parts"][0]["functionCall"]["name"],
            json!("read_file")
        );
        assert_eq!(
            contents[1]["parts"][0]["functionCall"]["args"]["path"],
            json!("a.md")
        );
        // functionResponse 只认名字；名字是从历史里查出来的
        let response = &contents[2]["parts"][0]["functionResponse"];
        assert_eq!(response["name"], json!("read_file"));
        // response 必须是对象：纯文本要包一层
        assert_eq!(response["response"]["result"], json!("文件内容"));
    }

    #[test]
    fn an_unfinished_tool_block_is_refused_instead_of_sent() {
        // 折行之后"结果指向不存在的调用"结构上不会出现；能出现的是"调用还没有结果"。
        let session = SessionId::new();
        let request = request_with(ProviderKind::OpenAiCompatible, "https://x/v1").messages(vec![
            message(session, 1, Role::User, "x"),
            tool_call_message(session, 2, "call_1", "read_file", "{}"),
        ]);
        let error = build_body(&request).unwrap_err();
        assert!(error.to_string().contains("还没结果"), "{error}");
    }

    #[test]
    fn an_old_role_tool_row_is_refused_instead_of_guessed() {
        let session = SessionId::new();
        let orphan = message(session, 1, Role::Tool, "结果");
        let request = request_with(ProviderKind::OpenAiCompatible, "https://x/v1")
            .messages(vec![message(session, 2, Role::User, "x"), orphan]);
        let error = build_body(&request).unwrap_err();
        assert!(error.to_string().contains("v16"), "{error}");
    }

    #[test]
    fn tool_declarations_are_shaped_per_port() {
        let tool = ToolSpec::new(
            "read_file",
            json!({"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}),
        )
        .describe("读文件");

        let session = SessionId::new();
        let base =
            || {
                request_with(ProviderKind::OpenAiCompatible, "https://x/v1")
                    .messages(vec![message(session, 1, Role::User, "x")])
            };

        // OpenAI 兼容：function 包一层
        let body = build_body(&base().tools(vec![tool.clone()])).unwrap();
        assert_eq!(body["tools"][0]["type"], json!("function"));
        assert_eq!(body["tools"][0]["function"]["name"], json!("read_file"));
        assert_eq!(body["tools"][0]["function"]["description"], json!("读文件"));

        // Responses：扁平
        let mut responses = base().tools(vec![tool.clone()]);
        responses.provider.kind = ProviderKind::OpenAiResponses;
        let body = build_body(&responses).unwrap();
        assert_eq!(body["tools"][0]["type"], json!("function"));
        assert_eq!(body["tools"][0]["name"], json!("read_file"));
        assert!(
            body["tools"][0].get("function").is_none(),
            "Responses 没有这层包裹"
        );

        // Anthropic：input_schema
        let mut anthropic = base().tools(vec![tool.clone()]);
        anthropic.provider.kind = ProviderKind::Anthropic;
        let body = build_body(&anthropic).unwrap();
        assert_eq!(body["tools"][0]["name"], json!("read_file"));
        assert_eq!(
            body["tools"][0]["input_schema"]["required"][0],
            json!("path")
        );

        // Gemini：还没做 schema 转换 → 明确报错，不硬发一个会被拒的 schema
        let mut gemini = base().tools(vec![tool]);
        gemini.provider.kind = ProviderKind::Gemini;
        let error = build_body(&gemini).unwrap_err();
        assert!(error.to_string().contains("OpenAPI"), "{error}");
    }

    #[test]
    fn body_stream_flag_follows_the_request() {
        let session = SessionId::new();
        let streaming = request_with(ProviderKind::OpenAiCompatible, "https://x/v1")
            .messages(vec![message(session, 1, Role::User, "x")]);
        let body = build_body(&streaming).unwrap();
        assert_eq!(body["stream"], json!(true));
        assert_eq!(body["stream_options"]["include_usage"], json!(true));

        let whole = streaming.clone().without_stream();
        let body = build_body(&whole).unwrap();
        assert_eq!(body["stream"], json!(false));
        assert!(
            body.get("stream_options").is_none(),
            "非流式不该要 stream_options"
        );
    }

    #[test]
    fn complete_parses_a_whole_body_end_to_end() {
        let transport = MockTransport::new(vec![Ok(json_response(
            r#"{"id":"chatcmpl-1","model":"DeepSeek-V4.1-Flash","choices":[{"index":0,"message":{"role":"assistant","content":"喵喵","reasoning_content":"想想"},"finish_reason":"stop"}],"usage":{"prompt_tokens":40,"completion_tokens":60,"completion_tokens_details":{"reasoning_tokens":57}}}"#,
        ))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let request = chat_request().without_stream();
        let completion = client.complete(&request).unwrap();

        assert_eq!(completion.text, "喵喵");
        assert_eq!(completion.reasoning, "想想");
        assert_eq!(completion.usage.reasoning_tokens, 57);
        assert_eq!(completion.finish, crate::stream::FinishReason::Stop);

        let sent = client.transport().last_request();
        let body: Value = serde_json::from_slice(&sent.body).unwrap();
        assert_eq!(body["stream"], json!(false));
        // 非流式要的是整段 JSON，不是事件流
        assert!(sent
            .headers
            .iter()
            .any(|(name, value)| name == "accept" && value == "application/json"));
    }

    #[test]
    fn complete_and_chat_refuse_the_wrong_mode() {
        let transport = MockTransport::new(vec![]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());

        let error = client.complete(&chat_request()).unwrap_err();
        assert!(error.to_string().contains("非流式"), "{error}");

        let error = client.chat(&chat_request().without_stream()).unwrap_err();
        assert!(error.to_string().contains("流式"), "{error}");
    }

    #[test]
    fn complete_rejects_a_body_that_is_not_json() {
        let transport = MockTransport::new(vec![Ok(HttpResponse {
            status: 200,
            headers: vec![("content-type".into(), "text/html".into())],
            body: Box::new(Cursor::new(b"<html>oops</html>".to_vec())),
        })]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let error = client
            .complete(&chat_request().without_stream())
            .unwrap_err();
        assert!(error.to_string().contains("不是 JSON"), "{error}");
        assert!(
            error.to_string().contains("oops"),
            "报错要带原文片段: {error}"
        );
    }

    #[test]
    fn archived_message_is_refused_with_a_pointer_to_the_reason() {
        let session = SessionId::new();
        let mut archived = message(session, 1, Role::User, "长文");
        archived = archived.with_archive(
            crate::message::ContentForm::Pointer,
            crate::ids::ArchiveRef::from_content("abcd"),
        );
        let request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1")
            .messages(vec![archived]);
        let error = build_body(&request).unwrap_err();
        assert!(error.to_string().contains("归档"), "{error}");
    }

    #[test]
    fn reasoning_replay_follows_capability_unless_forced() {
        let mut request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1");
        assert_eq!(request.effective_replay(), ReasoningReplay::Never);
        request.provider.capabilities.reasoning_replay_required = true;
        assert_eq!(request.effective_replay(), ReasoningReplay::Always);
        request.reasoning_replay = ReasoningReplay::Never;
        assert_eq!(request.effective_replay(), ReasoningReplay::Never);
    }

    #[test]
    fn anthropic_replay_without_signature_is_refused_not_faked() {
        let session = SessionId::new();
        let assistant = message(session, 2, Role::Assistant, "答").with_reasoning("想过了");
        let mut request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![message(session, 1, Role::User, "hi"), assistant]);
        request.reasoning_replay = ReasoningReplay::Always;
        let error = build_body(&request).unwrap_err();
        assert!(error.to_string().contains("signature"), "{error}");
    }

    #[test]
    fn encrypted_reasoning_replays_with_signature_until_the_message_changes() {
        let session = SessionId::new();
        let mut assistant = message(session, 2, Role::Assistant, "答").with_reasoning("想过了");
        assistant.seal_reasoning(Some("sig-1".into()));

        // Anthropic：thinking 块带签名，排在正文前面
        let request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![
                message(session, 1, Role::User, "hi"),
                assistant.clone(),
            ]);
        let body = build_body(&request).unwrap();
        let blocks = body["messages"][1]["content"].as_array().unwrap();
        assert_eq!(blocks[0]["type"], json!("thinking"));
        assert_eq!(blocks[0]["signature"], json!("sig-1"));

        // Responses：reasoning item + include
        let mut responses = request.clone();
        responses.provider.kind = ProviderKind::OpenAiResponses;
        let body = build_body(&responses).unwrap();
        assert_eq!(body["include"], json!(["reasoning.encrypted_content"]));
        let input = body["input"].as_array().unwrap();
        assert!(input.iter().any(|item| item["type"] == json!("reasoning")
            && item["encrypted_content"] == json!("sig-1")));

        // Gemini：thought part 带 thoughtSignature
        let mut gemini = request.clone();
        gemini.provider.kind = ProviderKind::Gemini;
        let body = build_body(&gemini).unwrap();
        let parts = body["contents"][1]["parts"].as_array().unwrap();
        assert_eq!(parts[0]["thoughtSignature"], json!("sig-1"));

        // 关掉开关：签名一个都不发
        let mut off = request.clone();
        off.replay_encrypted = false;
        let body = build_body(&off).unwrap();
        assert!(!body.to_string().contains("sig-1"), "{body}");

        // 消息被改过（指纹对不上）：签名同样不回传
        let mut edited = assistant;
        edited.set_text("改过的答案");
        let request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![message(session, 1, Role::User, "hi"), edited]);
        let body = build_body(&request).unwrap();
        assert!(!body.to_string().contains("sig-1"), "{body}");
    }

    #[test]
    fn history_reasoning_is_dropped_when_the_switch_is_off() {
        let session = SessionId::new();
        let assistant = message(session, 2, Role::Assistant, "答").with_reasoning("想过了");
        let mut request = request_with(ProviderKind::OpenAiCompatible, "https://x/v1")
            .messages(vec![message(session, 1, Role::User, "hi"), assistant]);
        request.reasoning_replay = ReasoningReplay::Always;
        let body = build_body(&request).unwrap();
        assert_eq!(body["messages"][1]["reasoning_content"], json!("想过了"));

        let mut off = request;
        off.send_history_reasoning = false;
        let body = build_body(&off).unwrap();
        assert!(
            body["messages"][1].get("reasoning_content").is_none(),
            "{body}"
        );
    }

    #[test]
    fn endpoints_differ_only_where_they_have_to() {
        let openai = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1");
        assert_eq!(endpoint(&openai), "https://api.example/v1/chat/completions");

        let gemini = request_with(
            ProviderKind::Gemini,
            "https://generativelanguage.googleapis.com/v1beta",
        );
        assert_eq!(
            endpoint(&gemini),
            "https://generativelanguage.googleapis.com/v1beta/models/test-model:streamGenerateContent?alt=sse"
        );
    }

    #[test]
    fn auth_headers_are_per_port_and_empty_keys_send_nothing() {
        let mut request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1");
        assert!(auth_headers(&request).is_empty(), "没给 key 就什么都不发");

        request.api_key = Some(ApiKey::new("sk-test"));
        let headers = auth_headers(&request);
        assert!(headers
            .iter()
            .any(|(name, value)| name == "x-api-key" && value == "sk-test"));
        assert!(headers
            .iter()
            .any(|(name, value)| name == "anthropic-version" && value == "2023-06-01"));

        let mut gemini = request_with(ProviderKind::Gemini, "https://x/v1beta");
        gemini.api_key = Some(ApiKey::new("k"));
        assert_eq!(auth_headers(&gemini)[0].0, "x-goog-api-key");

        let mut openai = request_with(ProviderKind::OpenAiCompatible, "https://x/v1");
        openai.api_key = Some(ApiKey::new("k"));
        assert_eq!(auth_headers(&openai)[0].1, "Bearer k");

        // 空串当成没给：本地端点不该收到一个空 key
        openai.api_key = Some(ApiKey::new(""));
        assert!(auth_headers(&openai).is_empty());

        // Vertex AI（D644）：Access Token 走 Bearer，不带 x-goog-api-key。
        let mut vertex = request_with(
            ProviderKind::Vertex,
            "https://us-central1-aiplatform.googleapis.com/v1",
        );
        vertex.api_key = Some(ApiKey::new("ya29.token"));
        let headers = auth_headers(&vertex);
        assert_eq!(headers.len(), 1);
        assert_eq!(headers[0].0, "authorization");
        assert_eq!(headers[0].1, "Bearer ya29.token");
    }

    /// Vertex AI 的流式端点与请求体（D644）：Gemini 同形，路径换成 projects/…/publishers/…。
    #[test]
    fn vertex_endpoint_uses_project_and_region_and_gemini_body() {
        let mut provider = ProviderConfig::new(
            "v",
            ProviderKind::Vertex,
            "https://us-central1-aiplatform.googleapis.com/v1",
        );
        provider.project = Some("proj".into());
        provider.region = Some("us-central1".into());
        let request = ChatRequest::new(provider, "gemini-2.5-pro");
        assert_eq!(
            endpoint(&request),
            "https://us-central1-aiplatform.googleapis.com/v1/projects/proj/locations/us-central1/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse"
        );
        let session = SessionId::new();
        let mut with_turn = request.clone();
        with_turn.messages = vec![message(session, 1, Role::User, "hi")];
        let body = build_body(&with_turn).expect("Vertex 用 Gemini 那一套请求体");
        assert!(
            body.get("contents").is_some(),
            "Gemini 形状的 contents 要在"
        );
        assert!(body.get("messages").is_none());
    }

    #[test]
    fn api_key_never_prints_itself() {
        let key = ApiKey::new("sk-super-secret");
        assert_eq!(format!("{key:?}"), "ApiKey(***)");
        assert_eq!(format!("{key}"), "***");
        let request =
            request_with(ProviderKind::OpenAiCompatible, "https://x/v1").api_key("sk-super-secret");
        assert!(!format!("{request:?}").contains("super-secret"));
    }

    // ---- 错误映射 ----

    #[test]
    fn the_three_measured_overflow_failures_all_leave_a_trace() {
        // 实测的三条（docs/design/context-experiments-report.md §1.4）：
        // 同一个 HTTP 400 + upstream_rejected，措辞毫不相干
        let likely = parse_error_body(
            400,
            r#"{"error":{"message":"your context length has exceeded the maximum limit","code":"upstream_rejected"}}"#,
            None,
        );
        assert!(matches!(likely.overflow, OverflowHint::Likely(_)));
        assert_eq!(likely.code.as_deref(), Some("upstream_rejected"));

        let unreliable = parse_error_body(
            400,
            r#"{"error":{"message":"the param is invalid. Please try with a valid param.","code":"upstream_rejected"}}"#,
            None,
        );
        assert!(
            matches!(unreliable.overflow, OverflowHint::Unreliable(_)),
            "这条措辞完全没提上下文，只能是弱信号"
        );

        let opaque = parse_error_body(
            400,
            r#"{"error":{"message":"all models failed","code":"upstream_rejected"}}"#,
            None,
        );
        assert!(matches!(opaque.overflow, OverflowHint::Unreliable(_)));
    }

    #[test]
    fn ordinary_bad_request_is_not_flagged_as_overflow() {
        let body = parse_error_body(
            400,
            r#"{"error":{"message":"invalid model id","type":"invalid_request_error"}}"#,
            None,
        );
        assert!(!body.overflow.is_some());
        assert_eq!(body.error_type.as_deref(), Some("invalid_request_error"));
    }

    #[test]
    fn error_body_survives_being_html_or_empty() {
        let html = parse_error_body(502, "<html>502 Bad Gateway</html>", None);
        assert_eq!(html.status, 502);
        assert!(html.message.contains("502 Bad Gateway"));
        assert!(html.code.is_none());

        let empty = parse_error_body(500, "", None);
        assert_eq!(empty.message, "上游没有给错误内容");
    }

    #[test]
    fn retry_after_header_is_respected_and_capped() {
        let policy = ReconnectPolicy::default();
        assert_eq!(
            policy.delay(1, Some(Duration::from_secs(3600))),
            policy.max_delay
        );
        assert_eq!(
            policy.delay(1, Some(Duration::from_secs(2))),
            Duration::from_secs(2)
        );
        assert_eq!(policy.delay(1, None), policy.base_delay);
        assert_eq!(policy.delay(2, None), policy.base_delay * 2);
        assert_eq!(policy.delay(30, None), policy.max_delay);
    }

    // ---- 带时间点的重试（D70/D71） ----

    /// 零等待的策略：测试里不该真的睡 1 到 2 秒。
    fn instant_retry() -> RetryPolicy {
        RetryPolicy {
            mode: crate::retry::RetryMode::Schedule {
                moments_ms: vec![0, 0],
            },
            ..RetryPolicy::default()
        }
    }

    fn completion_body(text: &str) -> String {
        format!(
            "{{\"choices\":[{{\"index\":0,\"message\":{{\"role\":\"assistant\",\
             \"content\":\"{text}\"}},\"finish_reason\":\"stop\"}}],\
             \"usage\":{{\"prompt_tokens\":12,\"completion_tokens\":2}}}}"
        )
    }

    #[test]
    fn retrying_survives_two_503s() {
        let transport = MockTransport::new(vec![
            Ok(error_response(
                503,
                "{\"error\":{\"message\":\"upstream unavailable\"}}",
            )),
            Ok(error_response(
                503,
                "{\"error\":{\"message\":\"upstream unavailable\"}}",
            )),
            Ok(json_response(&completion_body("终于好了"))),
        ]);
        // 底层立刻重连关掉：这一条要测的是上层的时间点重试，
        // 两层都开着的话，请求次数说不清是谁发的（D40 的"不叠次数"）。
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let done = client
            .complete_retrying(
                // `complete()` 只吃非流式：从流式请求上调用会被直接拒掉（那不是重试能救的）。
                &chat_request().without_stream(),
                &instant_retry(),
                &crate::agent::NeverCancel,
            )
            .expect("两次 503 之后应当拿到回复");
        assert_eq!(done.text, "终于好了");
        assert_eq!(client.transport().request_count(), 3);
    }

    #[test]
    fn quota_gives_up_without_sending_a_second_request() {
        // 429 + quota：停止关键词胜过可重试状态码。这条判据反了就是"余额空了还重试到天亮"。
        let transport = MockTransport::new(vec![Ok(error_response(
            429,
            "{\"error\":{\"message\":\"rate limit reached: quota exceeded\"}}",
        ))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let error = client
            .complete_retrying(
                &chat_request().without_stream(),
                &instant_retry(),
                &crate::agent::NeverCancel,
            )
            .expect_err("余额空了不该重试");
        assert!(
            matches!(error.reason, GiveUpReason::StopKeyword(ref word) if word == "quota"),
            "{:?}",
            error.reason
        );
        assert_eq!(
            client.transport().request_count(),
            1,
            "一次都不该重发（底层重连策略会自己重连，这里只验证上层没再发一轮）"
        );
    }

    #[test]
    fn cancellation_during_the_wait_stops_the_retry() {
        struct Cancelled;
        impl Cancellation for Cancelled {
            fn is_cancelled(&self) -> bool {
                true
            }
        }
        let transport = MockTransport::new(vec![
            Ok(error_response(503, "overloaded")),
            Ok(json_response(&completion_body("不该到这里"))),
        ]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let policy = RetryPolicy {
            // 一小时：要是没被取消，这个测试会挂住。
            mode: crate::retry::RetryMode::Schedule {
                moments_ms: vec![3_600_000],
            },
            ..RetryPolicy::default()
        };
        let started = std::time::Instant::now();
        let error = client
            .complete_retrying(&chat_request().without_stream(), &policy, &Cancelled)
            .expect_err("取消之后不该继续");
        assert_eq!(error.reason, GiveUpReason::Cancelled);
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    // ---- 端到端（假传输） ----

    struct MockTransport {
        responses: Mutex<VecDeque<Result<HttpResponse, TransportError>>>,
        seen: Mutex<Vec<HttpRequest>>,
    }

    impl MockTransport {
        fn new(responses: Vec<Result<HttpResponse, TransportError>>) -> Self {
            Self {
                responses: Mutex::new(responses.into()),
                seen: Mutex::new(Vec::new()),
            }
        }

        fn request_count(&self) -> usize {
            self.seen.lock().unwrap().len()
        }

        fn last_request(&self) -> HttpRequest {
            self.seen
                .lock()
                .unwrap()
                .last()
                .cloned()
                .expect("没有发过请求")
        }
    }

    impl Transport for MockTransport {
        fn execute(&self, request: HttpRequest) -> Result<HttpResponse, TransportError> {
            self.seen.lock().unwrap().push(request);
            self.responses
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| Err(TransportError::Io("预置响应已用尽".into())))
        }
    }

    fn sse_response(raw: &str) -> HttpResponse {
        HttpResponse {
            status: 200,
            headers: vec![("content-type".into(), "text/event-stream".into())],
            body: Box::new(Cursor::new(raw.as_bytes().to_vec())),
        }
    }

    fn json_response(raw: &str) -> HttpResponse {
        HttpResponse {
            status: 200,
            headers: vec![("content-type".into(), "application/json".into())],
            body: Box::new(Cursor::new(raw.as_bytes().to_vec())),
        }
    }

    fn error_response(status: u16, body: &str) -> HttpResponse {
        HttpResponse {
            status,
            headers: vec![("content-type".into(), "application/json".into())],
            body: Box::new(Cursor::new(body.as_bytes().to_vec())),
        }
    }

    fn chat_request() -> ChatRequest {
        let session = SessionId::new();
        request_with(ProviderKind::OpenAiCompatible, "http://127.0.0.1:8080/v1")
            .messages(vec![message(session, 1, Role::User, "1+1=?")])
            .api_key("sk-test")
    }

    #[test]
    fn streaming_call_turns_raw_sse_into_normalized_events() {
        // 逐字对齐真实端点的帧形状（含 content:"" 与 reasoning_content 并存）
        let raw = concat!(
            "data: {\"id\":\"c1\",\"model\":\"m-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}\n\n",
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"We\",\"content\":\"\"}}]}\n\n",
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"2\"}}]}\n\n",
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":31,\"completion_tokens\":8,\"completion_tokens_details\":{\"reasoning_tokens\":8}}}\n\n",
            "data: [DONE]\n\n",
        );
        let transport = MockTransport::new(vec![Ok(sse_response(raw))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let mut stream = client.chat(&chat_request()).unwrap();

        let mut events = Vec::new();
        while let Some(event) = stream.next_event().unwrap() {
            events.push(event);
        }

        assert!(events.iter().any(|event| matches!(
            event,
            StreamEvent::Meta { model: Some(model), .. } if model == "m-1"
        )));
        assert_eq!(
            events
                .iter()
                .filter_map(|event| match event {
                    StreamEvent::Text(text) => Some(text.as_str()),
                    _ => None,
                })
                .collect::<String>(),
            "2"
        );
        assert_eq!(
            events
                .iter()
                .filter_map(|event| match event {
                    StreamEvent::Reasoning(text) => Some(text.as_str()),
                    _ => None,
                })
                .collect::<String>(),
            "We"
        );
        assert!(events.contains(&StreamEvent::Finish(crate::stream::FinishReason::Stop)));
        assert!(events.contains(&StreamEvent::Done));
        assert_eq!(stream.usage().reasoning_tokens, 8);
        assert_eq!(stream.usage().prompt_tokens, 31);
        // [DONE] 之后不再等 socket 关闭
        assert!(stream.next_event().unwrap().is_none());

        let sent = client.transport().last_request();
        assert_eq!(sent.url, "http://127.0.0.1:8080/v1/chat/completions");
        assert!(sent
            .headers
            .iter()
            .any(|(name, value)| name == "authorization" && value == "Bearer sk-test"));
        assert!(sent
            .headers
            .iter()
            .any(|(name, value)| name == "accept" && value == "text/event-stream"));
        let body: Value = serde_json::from_slice(&sent.body).unwrap();
        assert_eq!(body["messages"][0]["content"], json!("1+1=?"));
    }

    #[test]
    fn truncated_stream_is_reported_as_interrupted_not_completed() {
        let raw = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"说到一半\"}}]}\n\n";
        let transport = MockTransport::new(vec![Ok(sse_response(raw))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let events: Vec<StreamEvent> = client
            .chat(&chat_request())
            .unwrap()
            .filter_map(Result::ok)
            .collect();
        assert!(matches!(events.last(), Some(StreamEvent::Interrupted(_))));
        assert!(!events.contains(&StreamEvent::Done));
    }

    #[test]
    fn a_400_is_not_retried_but_a_429_is() {
        let transport = MockTransport::new(vec![
            Ok(error_response(
                429,
                r#"{"error":{"message":"rate limited","code":"rate_limit"}}"#,
            )),
            Ok(sse_response("data: [DONE]\n\n")),
        ]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy {
            max_attempts: 3,
            base_delay: Duration::ZERO,
            max_delay: Duration::ZERO,
        });
        let mut stream = client.chat(&chat_request()).unwrap();
        assert!(matches!(
            stream.next_event().unwrap(),
            Some(StreamEvent::Done)
        ));
        assert_eq!(client.transport().request_count(), 2, "429 该重试");

        let transport = MockTransport::new(vec![Ok(error_response(
            400,
            r#"{"error":{"message":"invalid model id"}}"#,
        ))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy {
            max_attempts: 3,
            base_delay: Duration::ZERO,
            max_delay: Duration::ZERO,
        });
        let error = client.chat(&chat_request()).unwrap_err();
        assert!(!error.is_retryable());
        assert_eq!(client.transport().request_count(), 1, "400 不该重试");
        assert!(error.to_string().contains("invalid model id"));
    }

    #[test]
    fn transport_failure_is_retried_until_attempts_run_out() {
        let transport = MockTransport::new(vec![
            Err(TransportError::Connect {
                host: "127.0.0.1:1".into(),
                message: "connection refused".into(),
            }),
            Err(TransportError::Timeout("读超时".into())),
        ]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy {
            max_attempts: 2,
            base_delay: Duration::ZERO,
            max_delay: Duration::ZERO,
        });
        let error = client.chat(&chat_request()).unwrap_err();
        assert!(matches!(
            error,
            ChatError::Transport(TransportError::Timeout(_))
        ));
        assert_eq!(client.transport().request_count(), 2);
    }

    #[test]
    fn non_streaming_is_refused_with_an_explicit_message() {
        let transport = MockTransport::new(vec![]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        let mut request = chat_request();
        request.stream = false;
        let error = client.chat(&request).unwrap_err();
        assert!(matches!(error, ChatError::Unsupported(_)));
        assert!(error.to_string().contains("流式"));
    }

    /// 图片（D208）：用户消息的 `content` 变成多模态数组，顺序是"文字在前、图在后"。
    #[test]
    fn images_turn_a_user_message_into_multimodal_content() {
        use crate::message::ImagePart;
        let mut request = chat_request();
        request.messages = vec![Message::text(
            MessageId::new(SessionId::new(), 1),
            Role::User,
            crate::source::SourceTag::History,
            "这图里是什么",
            3,
            1,
            crate::clock::LogicalClock::new(1),
        )];
        let id = request.messages[0].id.clone();
        request
            .images
            .push((id, vec![ImagePart::new("image/png", "aGVsbG8=")]));
        let body = build_body(&request).unwrap();
        let content = &body["messages"][0]["content"];
        assert!(content.is_array(), "带图的消息必须是数组: {content}");
        assert_eq!(content[0]["type"], "text");
        assert_eq!(content[0]["text"], "这图里是什么");
        assert_eq!(content[1]["type"], "image_url");
        assert_eq!(
            content[1]["image_url"]["url"],
            "data:image/png;base64,aGVsbG8="
        );
    }

    /// 四个端口各一套形状（D524 第 2 步）：用户消息的 `content` 里文字在前、媒体在后。
    /// 这一条按端口逐个走一遍——写错的表现是上游 400 且原因含糊，单测是唯一便宜的闸。
    #[test]
    fn each_port_puts_media_into_its_own_shape() {
        use crate::message::ImagePart;

        // Anthropic：`image` 块，source 里带 media_type
        let mut anthropic = chat_request();
        anthropic.provider.kind = ProviderKind::Anthropic;
        let id = anthropic.messages[0].id.clone();
        anthropic
            .images
            .push((id, vec![ImagePart::new("image/png", "aGVsbG8=")]));
        let body = build_body(&anthropic).unwrap();
        let content = &body["messages"][0]["content"];
        assert_eq!(content[0]["type"], "text");
        assert_eq!(content[1]["type"], "image");
        assert_eq!(content[1]["source"]["media_type"], "image/png");
        assert_eq!(content[1]["source"]["data"], "aGVsbG8=");

        // Gemini：`inline_data`
        let mut gemini = chat_request();
        gemini.provider.kind = ProviderKind::Gemini;
        let id = gemini.messages[0].id.clone();
        gemini
            .images
            .push((id, vec![ImagePart::new("video/mp4", "aGVsbG8=")]));
        let body = build_body(&gemini).unwrap();
        let parts = &body["contents"][0]["parts"];
        assert_eq!(parts[0]["text"], "1+1=?");
        assert_eq!(parts[1]["inline_data"]["mime_type"], "video/mp4");

        // Responses：`input_image`
        let mut responses = chat_request();
        responses.provider.kind = ProviderKind::OpenAiResponses;
        let id = responses.messages[0].id.clone();
        responses
            .images
            .push((id, vec![ImagePart::new("image/jpeg", "aGVsbG8=")]));
        let body = build_body(&responses).unwrap();
        let content = &body["input"][0]["content"];
        assert_eq!(content[0]["type"], "input_text");
        assert_eq!(content[1]["type"], "input_image");
        assert_eq!(content[1]["image_url"], "data:image/jpeg;base64,aGVsbG8=");
    }

    /// 端口发不出的那一类必须**报错并点名**，不能静默丢掉——丢了模型答得像没看见过。
    #[test]
    fn media_the_port_cannot_carry_is_refused_by_name() {
        use crate::message::ImagePart;
        let mut request = chat_request();
        request.provider.kind = ProviderKind::OpenAiCompatible;
        let id = request.messages[0].id.clone();
        request
            .images
            .push((id, vec![ImagePart::new("video/mp4", "aGVsbG8=")]));
        let error = build_body(&request).unwrap_err();
        let text = format!("{error}");
        assert!(text.contains("不收视频"), "{text}");
        assert!(text.contains("1 段视频"), "要点名带了什么: {text}");
    }

    #[test]
    fn extra_headers_from_the_provider_are_sent() {
        let mut request = chat_request();
        request
            .provider
            .extra_headers
            .push(("x-trace".into(), "abc".into()));
        let transport = MockTransport::new(vec![Ok(sse_response("data: [DONE]\n\n"))]);
        let client = ChatClient::new(transport).with_retry(ReconnectPolicy::off());
        client.chat(&request).unwrap();
        assert!(client
            .transport()
            .last_request()
            .headers
            .iter()
            .any(|(name, value)| name == "x-trace" && value == "abc"));
    }

    // ---- 内置工具（D552） ----

    /// 四家形状各不一样，而且只有 Gemini 与自定义工具互斥。这一条钉的是形状本身：
    /// 四个 JSON 是查文档定下来的，写错了的表现是上游 400 加一句含糊的话。
    #[test]
    fn builtin_tool_entry_matches_each_provider() {
        // chat/completions 不是 `tools` 的一项，是顶层字段——所以这里给 None，
        // 由 `openai_body` 单独写。
        assert!(builtin_tool_entry(ProviderKind::OpenAiCompatible).is_none());

        let responses = builtin_tool_entry(ProviderKind::OpenAiResponses).unwrap();
        assert_eq!(responses["type"], json!("web_search"));

        let anthropic = builtin_tool_entry(ProviderKind::Anthropic).unwrap();
        assert_eq!(anthropic["type"], json!("web_search_20250305"));
        assert_eq!(anthropic["name"], json!("web_search"));

        let gemini = builtin_tool_entry(ProviderKind::Gemini).unwrap();
        assert_eq!(gemini["google_search"], json!({}));

        // 只有 Gemini 说不能与自定义工具同发。
        assert!(builtin_coexists_with_custom(ProviderKind::Anthropic));
        assert!(builtin_coexists_with_custom(ProviderKind::OpenAiResponses));
        assert!(!builtin_coexists_with_custom(ProviderKind::Gemini));
    }

    /// 开了内置搜索之后，三个端口的 `tools` 里各多一项；关着时一个字段都不多。
    ///
    /// 关着那一半同样重要：多发的字段会让上游 400，而用户什么都没点。
    #[test]
    fn builtin_tools_are_opt_in_and_land_in_the_right_place() {
        let session = SessionId::new();
        let spec = ToolSpec::new("get_date", json!({"type": "object", "properties": {}}));

        // Anthropic：与自定义工具同一个 `tools` 数组。
        let mut request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![message(session, 1, Role::User, "查一下")])
            .tools(vec![spec.clone()]);
        let off = build_body(&request).unwrap();
        assert_eq!(off["tools"].as_array().unwrap().len(), 1, "{off}");
        request.builtin_tools = true;
        let on = build_body(&request).unwrap();
        let tools = on["tools"].as_array().unwrap();
        assert_eq!(tools.len(), 2, "{on}");
        assert_eq!(tools[1]["type"], json!("web_search_20250305"));

        // Responses：同样是 `tools` 里多一项。
        let mut request = request_with(ProviderKind::OpenAiResponses, "https://api.openai.com/v1")
            .messages(vec![message(session, 1, Role::User, "查一下")])
            .tools(vec![spec.clone()]);
        request.builtin_tools = true;
        let body = build_body(&request).unwrap();
        let tools = body["tools"].as_array().unwrap();
        assert_eq!(tools.len(), 2, "{body}");
        assert_eq!(tools[1]["type"], json!("web_search"));

        // OpenAI 兼容：不是 `tools` 的一项，是顶层 `web_search_options`。
        let mut request = request_with(ProviderKind::OpenAiCompatible, "https://api.example/v1")
            .messages(vec![message(session, 1, Role::User, "查一下")])
            .tools(vec![spec.clone()]);
        let off = build_body(&request).unwrap();
        assert!(off.get("web_search_options").is_none(), "{off}");
        request.builtin_tools = true;
        let on = build_body(&request).unwrap();
        assert_eq!(on["web_search_options"], json!({}), "{on}");
        assert_eq!(
            on["tools"].as_array().unwrap().len(),
            1,
            "chat/completions 的搜索不进 tools：{on}"
        );
    }

    /// 一个工具都没有时也照样能开内置搜索：那是两件事。
    #[test]
    fn builtin_tools_work_without_any_custom_tool() {
        let session = SessionId::new();
        let mut request = request_with(ProviderKind::Anthropic, "https://api.anthropic.com/v1")
            .messages(vec![message(session, 1, Role::User, "今天有什么新闻")]);
        request.builtin_tools = true;
        let body = build_body(&request).unwrap();
        let tools = body["tools"].as_array().unwrap();
        assert_eq!(tools.len(), 1, "{body}");
        assert_eq!(tools[0]["name"], json!("web_search"));
    }
}
