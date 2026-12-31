//! NMoi-Agent 核心 crate。
//!
//! 边界（计划 §3.2）：这里只有无头引擎与事件流，不含任何 UI 状态。
//! UI 通过 [`events::EventStream`] 订阅，通过 [`engine::Engine`] 提交输入。

pub mod agent;
pub mod anchor;
pub mod annotations;
pub mod archive;
pub mod attribution;
pub mod audio;
pub mod base64;
pub mod budget;
pub mod changes;
pub mod clock;
pub mod compress;
pub mod config;
pub mod degenerate;
pub mod divider;
pub mod edit;
pub mod editmsg;
pub mod engine;
pub mod eventlog;
pub mod events;
pub mod facts;
pub mod forge;
pub mod forge_gateway;
pub mod forge_tools;
pub mod form;
pub mod gate;
/// 蜜罐诱饵（D633）：容器里那份用不了的凭据，被用到网关就记一条告警。
pub mod honeypot;
pub mod iconpack;
pub mod icons;
pub mod ids;
pub mod image_shrink;
pub mod images;
pub mod kills;
/// 本地推理的预留扩展位（D634）：只定形状，这一版不带运行时。
pub mod local;
pub mod lorebook;
pub mod mcp;
pub mod media_frames;
pub mod media_inspect;
pub mod media_tokens;
pub mod media_wire;
pub mod message;
pub mod model;
pub mod note;
pub mod overflow;
pub mod policy;
pub mod preset;
pub mod preset_messages;
pub mod progress;
pub mod prompts;
pub mod provider;
pub mod proxy;
pub mod proxy_server;
/// 持久 PTY（D477）。**只在 unix 上有**：`forkpty` / `TIOCSWINSZ` 都是 POSIX 的东西，
/// Windows 那一侧没有对应物（ConPTY 是另一套 API）。CI 在 windows 上编 core，
/// 不门控的话整条测试线都编不过。
#[cfg(unix)]
pub mod pty;
pub mod redact;
pub mod repair;
pub mod retry;
pub mod roles;
pub mod router;
pub mod runtime;
pub mod scanner;
pub mod search;
pub mod secrets;
pub mod session;
pub mod settings;
pub mod settle;
pub mod sevenz;
pub mod shell;
pub mod shellask;
pub mod shellguard;
pub mod skills;
pub mod source;
pub mod speak;
pub mod speech;
pub mod sse;
pub mod stream;
/// 唱歌引擎（DiffSinger）的确定性那一半（D636）：配置、音素表、帧数与采样参数。
pub mod subagent;
pub mod summary;
pub mod svs;
/// 唱歌引擎的 ONNX 那一半（D637）：语言 → 方差 → 声学 → 声码器。
pub mod svs_onnx;
pub mod thinkparse;
pub mod todo;
pub mod todo_tool;
pub mod tokens;
pub mod tooldefs;
pub mod toolparse;
pub mod tools;
pub mod transcribe;
pub mod transport;
pub mod turn;
pub mod vars;
pub mod vertex;
pub mod view_media;
pub mod vision;
pub mod voice;
pub mod voicecaps;
pub mod watch_tool;
pub mod wire;
pub mod workspace;
pub mod zip;

pub use agent::{
    ensure_non_empty, run_turn, system_message as agent_system_message, AgentError, ToolRecord,
    TurnConfig, TurnReport, DEFAULT_SYSTEM,
};
pub use archive::{ArchiveEntry, ArchiveError, ArchiveStat, ArchiveStore, MemoryArchive, Origin};
pub use budget::{
    breakdown_of_units, decide, is_mcp_tool, segment_of, Breakdown, BreakdownRow, Budget,
    CacheProfile, CacheScope, CompressAction, CompressionTrigger, Segment, Threshold,
    ThresholdMode, TriggerPoint, TriggerPolicy, Usage,
};
pub use clock::{ClockError, LogicalClock};
pub use compress::runner::{
    drive as drive_compression, material as compress_material, scaffold as compress_scaffold,
    LoopConfig, LoopReport, SCAFFOLD,
};
pub use compress::{
    check_coverage, parse_command as parse_compress_command, pick_key,
    tool_specs as compress_tools, AppendReport, CompressError, CompressionJob, CompressionLimits,
    CompressionOutcome, CompressionTrace, CoverageReport, Draft, DraftCommand, DraftError,
    DraftLimits, JobState, OpRecord, ReadSlice, RequireKind, Requirement, ToolReply,
    DRAFT_APPEND_TOOL, DRAFT_DONE_TOOL, DRAFT_EDIT_TOOL, DRAFT_READ_TOOL, DRAFT_TOOLS,
};
pub use config::{
    default_thinking_field, Mark, ModelFlavor, ModelOverrides, OverrideState, ThinkingChoice,
    ThinkingContext,
};
pub use divider::{ContextWindow, Divider, DividerError, DividerId, DividerKind};
pub use edit::{apply_edit, set_locked, BlockSelector, EditError, EditOutcome, EditRequest};
pub use events::{Event, EventBus, EventEnvelope, EventStream, StreamError};
pub use facts::{
    best_key, extract as extract_facts, scan as scan_facts, Fact, FactKind, Severity, Verdict,
};
pub use gate::{
    gate_instructions, gate_world_books, mcp_server_of, plan_tools, visible_skills, ToolDrop,
    ToolPlan, WorldBookGate,
};
pub use ids::{ArchiveRef, MessageId, SessionId, SnapshotId, UnitId};
pub use lorebook::{Injection, InjectionRole, Lorebook, LorebookData, LorebookEntry, Position};
pub use message::{AtomicUnit, ContentForm, Message, OutgoingToolCall, Role, UnitError, UnitKind};
pub use model::{parse_model_name, MatchSource, ModelProfile, ModelRegistry, ResolvedModel};
pub use policy::{AssistantPolicy, Capability, DenyReason, WorkspaceBinding};
pub use provider::{
    BodyOverrides, ProviderCapabilities, ProviderConfig, ProviderKind, ThinkingEffort,
    ThinkingField, ThinkingSetting,
};
pub use retry::{
    wait, Attempt, CodeList, Decision, Entropy, GiveUpReason, KeywordList, PartialDecision,
    RetryList, RetryMode, RetryPolicy, WaitOutcome,
};
pub use roles::{
    run as run_role, sanitize_title, ModelRole, RoleCall, RoleConfig, RoleMeter, RoleOutcome,
    RolePrompt, RoleRun, RoleSet, RoleStatus, RoleUsage,
};
pub use runtime::{
    ApiKey, ChatClient, ChatError, ChatRequest, ChatStream, HttpErrorBody, OverflowHint,
    ReasoningReplay, ReconnectPolicy, ToolSpec,
};
pub use session::{
    conversation_of, run_session_turn, CompressionSignal, EditReport, HistoryStore, SessionConfig,
    SessionError, SessionTurn,
};
pub use settings::{
    AssistantModel, AssistantSettings, ChatSettings, ConversationSettings, SkillSelection,
    ToolSwitches, DOC_VERSION,
};
pub use skills::{ContainerMount, SkillMeta, SkillRegistry};
pub use source::SourceTag;
pub use speech::{AsrEngine, SpeechConfig, TtsEngine};
pub use sse::{SseError, SseFrame, SseReader};
pub use stream::{Completion, FinishReason, StreamEvent, StreamParseError, StreamParser, ToolCall};
pub use tokens::{
    estimate_tokens, format_k, Calibration, Class, Count, Estimate, Estimator, Level,
};
pub use tools::{Tool, ToolContext, ToolOutcome, ToolRegistry};
pub use transport::{
    HttpRequest, HttpResponse, Method, PlainHttpTransport, ResponseBody, Transport, TransportError,
    Url,
};
pub use workspace::{ReadOptions, ReadResult, Workspace, WorkspaceError};

/// 客户端对外名称。所有导出给 UI / FFI 的版本串都用它。
pub const PRODUCT_NAME: &str = "NMoi-Agent";

/// 与 `Cargo.toml` 同步的 crate 版本。
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// 测试用的全局串行锁。
///
/// 为什么要有：`settle` / `scanner` / `attribution` 的状态都是**进程级**的
/// （生产里多条会话共用一份），而 `cargo test` 默认并行跑。一个测试的 `clear()`
/// 会把另一个的队列清掉，表现是"单跑绿、全跑红"——那种红最容易被当成测试写错。
///
/// 只给 `#[cfg(test)]` 用，不进发布包。
#[cfg(test)]
pub mod test_lock {
    use std::sync::{Mutex, MutexGuard, OnceLock};

    /// 拿住它，这一整段测试就是串行的。
    pub fn serial() -> MutexGuard<'static, ()> {
        static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
        LOCK.get_or_init(|| Mutex::new(()))
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}
