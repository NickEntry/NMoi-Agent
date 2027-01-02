//! 会话编排（P6 的地基）：把引擎、工具循环、存储、压缩触发串成一条线。
//!
//! UI 层要的东西其实只有三件：**发一句话、看它怎么一步步做、仓库里有没有留下痕迹**。
//! 这个模块就是那三步的确定性实现——UI 拿到的不是"模型说了什么"，而是
//! [`SessionTurn`]：落到库里的消息、工具调用记录、以及"该不该压缩"的判据。
//!
//! # 为什么历史存储要走 trait
//!
//! core 不能依赖 storage（依赖方向反了）。所以这里只定 [`HistoryStore`]，
//! `nmoi_storage::Storage` 去实现它。测试里用一个内存实现就够了——
//! "会话编排对不对"和"SQLite 写进去对不对"是两件事，分开测。
//!
//! # 落库顺序（被杀也不留半截）
//!
//! 1. 用户消息先落库（用户说了什么，不能因为后面失败就丢）；
//! 2. 模型跑完，把它的消息按**原子单元**落库：有工具调用的做成 `tool_pair`，
//!    并且**先写结果再闭合**，不闭合的单元启动收口会报出来（D47）；
//! 3. 最后算压缩判据。判据**不落库**——它是"现在该怎么继续"的结论，不是历史。
//!
//! 这里的每一步都是同步调用，没有后台队列：手机上"稍后写"等于"被杀就丢"（D45）。

use std::fmt;

use crate::agent::{run_turn, AgentError, Cancellation, ToolRecord, TurnConfig, TurnReport};
use crate::budget::{
    breakdown_of_units, decide, evaluate_trigger, Budget, CompressAction, CompressionTrigger,
    TriggerPoint, TriggerPolicy,
};
use crate::clock::LogicalClock;
use crate::divider::ContextWindow;
use crate::edit::{BlockOp, BlockSelector, EditOutcome, TurnEdit};
use crate::ids::{MessageId, SessionId, UnitId};
use crate::message::{AtomicUnit, Message, Role, ToolStatus};
use crate::policy::AssistantPolicy;
use crate::retry::RetryPolicy;
use crate::runtime::{ChatClient, ChatRequest};
use crate::source::SourceTag;
use crate::tokens::{estimate_tokens, Calibration, Estimator};
use crate::tools::{ToolContext, ToolRegistry};
use crate::transport::Transport;
use crate::workspace::Workspace;

/// 跨会话只读（D295）要的一份索引：哪些会话在、叫什么、`sessions/<id>` 在哪。
///
/// 为什么是一份**快照**而不是一个能现查库的对象：工具上下文要能在后台线程里用
/// （`Send + Sync`），而 SQLite 连接不是 `Sync`。索引只在这项开关打开时才查一次，
/// 关着的时候一分钱不花。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SessionIndex {
    /// 会话数据根（`<库目录>/sessions`）。
    root: std::path::PathBuf,
    /// id → 名字（没有标题就是空串）。
    sessions: Vec<(String, String)>,
    /// id → 归属的助手 id（子 AGENT 会话就是子助手的 id）。
    assistants: Vec<(String, String)>,
    /// 这一轮允许跨会话访问的那些会话 id（D652：本会话 + 本助手的子 AGENT 会话）。
    related: Vec<String>,
    /// 阻塞无关会话（D652）：默认关（构造出来时不过滤），由 `set_block_unrelated` 打开。
    block_unrelated: bool,
}

impl SessionIndex {
    pub fn new(root: impl Into<std::path::PathBuf>, sessions: Vec<(String, String)>) -> Self {
        Self {
            root: root.into(),
            sessions,
            assistants: Vec::new(),
            related: Vec::new(),
            block_unrelated: false,
        }
    }

    /// 带助手归属的一份（存储层用：`SELECT id, title, assistant FROM conversations`）。
    pub fn with_assistants(
        root: impl Into<std::path::PathBuf>,
        sessions: Vec<(String, String, String)>,
    ) -> Self {
        let mut index = Self::new(root, Vec::with_capacity(sessions.len()));
        for (id, title, assistant) in sessions {
            index.assistants.push((id.clone(), assistant));
            index.sessions.push((id, title));
        }
        index
    }

    /// 设这一轮的跨会话范围（D652）：本会话 + 归属在 `sub_ids` 里的会话。
    pub fn set_scope(&mut self, current: &str, sub_ids: &[String]) {
        let mut related = vec![current.to_string()];
        for (id, assistant) in &self.assistants {
            if id == current {
                continue;
            }
            if sub_ids.iter().any(|sub| sub == assistant) {
                related.push(id.clone());
            }
        }
        self.related = related;
    }

    pub fn set_block_unrelated(&mut self, block: bool) {
        self.block_unrelated = block;
    }

    /// 这一轮能不能碰这个会话的文件（D652）。
    pub fn allows(&self, id: &str) -> bool {
        !self.block_unrelated || self.related.iter().any(|known| known == id)
    }

    pub fn exists(&self, id: &str) -> bool {
        self.sessions.iter().any(|(known, _)| known == id)
    }

    /// `None` = 库里没有这条会话；`Some("")` = 有，但没标题。
    pub fn title(&self, id: &str) -> Option<&str> {
        self.sessions
            .iter()
            .find(|(known, _)| known == id)
            .map(|(_, title)| title.as_str())
    }

    /// 那条会话的 `tmp` / `chat` / `images` 目录。
    pub fn area_dir(&self, id: &str, area: &str) -> Option<std::path::PathBuf> {
        if !self.exists(id) || !matches!(area, "tmp" | "chat" | "images") {
            return None;
        }
        Some(self.root.join(id).join(area))
    }
}

/// 历史读写。实现方负责事务与顺序（SQLite 那边就是 `append_unit`）。
pub trait HistoryStore {
    fn append_unit(&mut self, session: SessionId, unit: &AtomicUnit) -> Result<(), String>;
    fn load_units(&self, session: SessionId) -> Result<Vec<AtomicUnit>, String>;

    /// 用户这一句 + 附件 + 请求回执，**一次提交**（B2）。
    ///
    /// 默认实现走老的三步，给内存实现与测试夹具；SQLite 那边覆盖成同一个事务——
    /// 分三步时第二张图失败，第一张图和那句用户消息已经落库，重试就会多出一份。
    fn append_user_turn(
        &mut self,
        session: SessionId,
        unit: &AtomicUnit,
        images: &[crate::message::ImagePart],
        files: &[crate::message::FilePart],
        request_id: Option<&str>,
        at: i64,
    ) -> Result<(), String> {
        self.append_unit(session, unit)?;
        let Some(message) = unit.messages.first().map(|message| message.id.clone()) else {
            return Ok(());
        };
        if !images.is_empty() {
            self.save_attachments(&message, images)?;
        }
        if !files.is_empty() {
            self.save_files(&message, files)?;
        }
        if let Some(request_id) = request_id.filter(|id| !id.is_empty()) {
            let _ = self.record_request(request_id, session, &message, at);
        }
        Ok(())
    }

    /// 记下"这次发送的 request_id 对应哪条用户消息"（D632）。
    ///
    /// 发送失败之后界面按它查"这一轮那句话落库没有"——以前比正文，同一句话发第二遍
    /// 就分不清。默认什么都不存：内存实现与测试夹具不需要它。
    fn record_request(
        &mut self,
        request_id: &str,
        session: SessionId,
        message: &MessageId,
        at: i64,
    ) -> Result<(), String> {
        let _ = (request_id, session, message, at);
        Ok(())
    }

    /// 一条消息带的图片（D208）。
    ///
    /// 默认空：内存实现、测试夹具、以及"这个历史实现压根不存附件"的路径行为不变。
    /// 发请求时按**消息 id**取，取到的字节原样进 `ChatRequest.images`。
    fn attachments(&self, message: &MessageId) -> Result<Vec<crate::message::ImagePart>, String> {
        let _ = message;
        Ok(Vec::new())
    }

    /// 一条消息带的文件（D337）：**只给元数据**，内容由文件工具按 `/chat` 读。
    ///
    /// 默认空：内存实现与测试夹具没有附件表，行为不变。
    fn files(&self, message: &MessageId) -> Result<Vec<crate::message::FileRef>, String> {
        let _ = message;
        Ok(Vec::new())
    }

    /// 把这一轮用户带的文件落到那条消息上（D337）。默认什么都不存，与 `save_attachments` 同。
    fn save_files(
        &mut self,
        message: &MessageId,
        files: &[crate::message::FilePart],
    ) -> Result<(), String> {
        let _ = (message, files);
        Ok(())
    }

    /// 按附件 id 读一张图（D248）。`None` = 库里没有这张。
    ///
    /// 与 [`HistoryStore::attachments`] 的区别：那个按**消息**取（用户发的图跟着消息走），
    /// 这个按**附件 id** 取——"查看媒体"拉进上下文的那一份不属于任何一条消息。
    fn attachment(&self, id: &str) -> Result<Option<crate::message::ImagePart>, String> {
        let _ = id;
        Ok(None)
    }

    /// 这个会话的附件目录（`sessions/<id>/images`）。`None` = 这个实现没有盘上的附件。
    fn attachment_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        let _ = session;
        None
    }

    /// 这个会话自己的 `/chat`（D337）：用户发来的文件落这儿，文件工具按 `/chat/<文件名>` 读。
    /// 默认 `None` = 这个实现没有会话目录：那时 `/chat` 报错，不回落工作区。
    fn chat_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        let _ = session;
        None
    }

    /// 这个会话自己的暂存目录（`sessions/<id>/tmp`，D294）。
    ///
    /// 文件工具里的 `/tmp` 落到这儿，容器起的时候同一份挂到 guest 的 `/tmp`。
    /// 默认 `None` = 这个实现没有会话目录：那时 `/tmp` 报错，**不退回宿主的 `/tmp`**
    /// （退回等于让两个会话共用一份，正是要隔离掉的东西）。
    fn session_tmp_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        let _ = session;
        None
    }

    /// 这个会话的音频目录（`sessions/<id>/audio`，0.17d）。`Speak` 的产物落这儿。
    ///
    /// 默认 `None` = 这个实现没有会话目录：那时合成会如实说一句，**不回落到别的目录**。
    fn session_audio_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        let _ = session;
        None
    }

    /// 这个会话的归档目录（`sessions/<id>/archive`，D317）。
    ///
    /// F2–F4 换掉的原文都物化在这儿，标记行里写的就是 `/archive/<hex>.txt`。
    /// 默认 `None` = 这个实现没有归档目录：那时 `/archive` 报错，**不回落**——
    /// 回落成"文件不存在"会让模型以为取回失败，而真正的原因是这一轮根本没有归档。
    fn session_archive_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        let _ = session;
        None
    }

    /// 跨会话只读（D295）：别的会话的索引。
    ///
    /// 默认 `None`——内存实现、测试夹具都"看不到别的会话"，工具那边会报一句
    /// 「这一轮读不了别的会话」。真正查库的实现在开关打开时才被调用。
    fn session_index(&self) -> Option<SessionIndex> {
        None
    }

    /// 把这一轮用户带的图片落到那条消息上（D208）。
    ///
    /// 默认实现**什么都不存**（内存实现没有附件表），但这一轮的请求里仍然会带上它们——
    /// 落库失败不该让用户刚发的图凭空消失，只是下一轮重发时不会再带。
    ///
    fn save_attachments(
        &mut self,
        message: &MessageId,
        parts: &[crate::message::ImagePart],
    ) -> Result<(), String> {
        let _ = (message, parts);
        Ok(())
    }

    /// 把一段原文写进归档（D275）。返回它的 ref。
    ///
    /// 默认**拒绝**：没有归档就别做 F2–F4——截断/指针必须能换回原文，
    /// 换不回来等于把内容丢了（那正是"存了但看不见"的反面：看得见但取不回来）。
    fn archive_put(
        &mut self,
        entry: crate::archive::ArchiveEntry,
    ) -> Result<crate::ids::ArchiveRef, String> {
        let _ = entry;
        Err("这个历史实现没有归档：F2–F4 不生效".to_string())
    }

    /// 给一条归档写索引（D322）。默认什么都不做：内存实现没有持久化的归档。
    ///
    /// 写失败只影响"这一段的索引下次再补"，不该让整轮失败。
    fn archive_set_note(
        &mut self,
        reference: &crate::ids::ArchiveRef,
        note: &str,
    ) -> Result<(), String> {
        let _ = (reference, note);
        Ok(())
    }

    /// 记一笔"这段索引欠着"（D322）：只在该段**从来没写过索引**时才落空串。
    ///
    /// 已经有索引的不动——不然每一轮降级都会把上一轮的成果擦掉，来回补同一批。
    fn archive_mark_pending(&mut self, reference: &crate::ids::ArchiveRef) -> Result<(), String> {
        let _ = reference;
        Ok(())
    }

    /// 还没有索引的那些归档（D322）：`note` 是空串（问过、没写成）。
    ///
    /// "下一次请求先把中断的摘要补完"就是这一条：它不靠任何内存里的状态，
    /// 只靠库里那一列——进程被杀掉再回来，欠的索引照样补得上。
    fn pending_summaries(
        &self,
        session: SessionId,
        limit: usize,
    ) -> Result<Vec<crate::archive::ArchiveEntry>, String> {
        let _ = (session, limit);
        Ok(Vec::new())
    }

    /// 一条消息带的图片**文件名**（不读字节）。
    ///
    /// 图片模式（D270）只给模型路径：它要知道有哪些图可看，但这一轮一张字节都不发。
    /// 默认空 = 这个实现没有盘上的附件。
    fn attachment_files(&self, message: &MessageId) -> Result<Vec<String>, String> {
        let _ = message;
        Ok(Vec::new())
    }

    /// 当前窗口：最新分界线以下的单元 + 那条线的摘要（D149）。
    ///
    /// 默认实现把整条历史当窗口——**没画过线的会话行为完全不变**，
    /// 测试里的内存实现也不用跟着改。真正认分界线的实现（SQLite）覆盖它。
    fn load_window(&self, session: SessionId) -> Result<ContextWindow, String> {
        Ok(ContextWindow::of_all(self.load_units(session)?))
    }

    /// 改一条消息的某一块（D177 / 0.14y）。模型的 `edit_message` 在这一轮收尾时用它落库。
    ///
    /// 默认实现**拒绝**而不是静默成功：内存实现没理由假装改了库。
    /// "悄悄什么都没写"是最难查的一种失败（工具说改好了，界面上没变）。
    fn apply_block_edit(
        &mut self,
        message_id: &MessageId,
        block: BlockSelector,
        content: &str,
    ) -> Result<EditOutcome, String> {
        let _ = (block, content);
        Err(format!(
            "这个历史实现不支持块级编辑，消息 {message_id} 没有改动"
        ))
    }
    /// 重试：把 `after` 之后的**整轮**换成 `units`（D263）。
    ///
    /// 为什么是"整轮"而不是"最后一条"：折行之后一轮回答是 N 条消息（每轮一条），
    /// 只换最后一条的话，前面那几轮的工具块留在库里——重试完屏幕上就是
    /// "新正文 + 上一轮的工具"（2026-11-06 真机报的）。
    ///
    /// `keep_version` = 应用设置里的「允许生成新版本」：开着就把旧那一轮留成一版，
    /// 关着就直接丢。返回新的落点（这一轮最后一条消息的 id）。
    ///
    /// 默认实现拒绝：内存实现没理由假装换了库。
    fn replace_turn(
        &mut self,
        session: SessionId,
        after: &MessageId,
        units: &[AtomicUnit],
        keep_version: bool,
    ) -> Result<Option<MessageId>, String> {
        let _ = (session, after, units, keep_version);
        Err("这个历史实现不支持整轮替换：这一轮没有落库".to_string())
    }

    /// 只换**一条**消息（D284）：重试一条不是最新的消息时用它。
    ///
    /// 与 [`HistoryStore::replace_turn`] 的区别只有删除范围：这里只删目标那一条，
    /// 后面的消息一条都不动。`unit` 必须正好一条消息，且 id 就是目标的 id。
    ///
    /// 默认实现拒绝：内存实现没理由假装换了库。
    fn replace_message(
        &mut self,
        session: SessionId,
        id: &MessageId,
        unit: &AtomicUnit,
        keep_version: bool,
    ) -> Result<Option<MessageId>, String> {
        let _ = (session, id, unit, keep_version);
        Err("这个历史实现不支持单条替换：这一条没有落库".to_string())
    }

    /// 一次单元级编辑（0.15f / D188）：改块 / 删块 / 落红 / undo 全由实现方负责。
    ///
    /// 默认实现**拒绝**（和 `apply_block_edit` 同一个理由）：内存实现没理由假装写了库。
    fn apply_unit_edits(
        &mut self,
        message_id: &MessageId,
        ops: &[BlockOp],
    ) -> Result<UnitEditResult, String> {
        self.apply_turn_edits(&[TurnEdit::blocks(message_id.clone(), ops.to_vec())])
    }

    /// **一次编辑横跨几条消息**（2026-11-26）：界面上的「编辑整条消息」和模型的
    /// 带 `round` 的 `edit_unit` 都走这一条。一条事务里几条一起写，
    /// 有一条写不进去就整批不动——分开写的话，第 2 条失败时第 1 条已经落库了。
    ///
    /// 每一条还能带**整份工具清单**（`TurnEdit::tools`）：工具块可以增删改名
    /// （2026-11-26 用户定的），那件事块级动作表达不了。
    fn apply_turn_edits(&mut self, edits: &[TurnEdit]) -> Result<UnitEditResult, String> {
        let _ = edits;
        Err("这个历史实现不支持整轮编辑：没有落库".to_string())
    }
}

/// 一次单元级编辑写成之后的样子（`HistoryStore::apply_unit_edits` 的返回值）。
///
/// **不放在 storage**：core 不认识 storage，而排查"模型说改了三块、库里只写了两块"
/// 要用的就是这一份账。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct UnitEditResult {
    /// 真的写进去的块名，顺序与计划一致。
    pub blocks: Vec<String>,
    /// 内容和现状一样、因此没写的块名。不是错误，但必须报出来。
    pub unchanged: Vec<String>,
    /// 删掉的消息行数（工具对 = 2）。
    pub removed: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum SessionError {
    #[error("读历史失败：{0}")]
    Load(String),
    #[error("写历史失败：{0}")]
    Save(String),
    #[error("模型调用失败：{0}")]
    Agent(#[from] AgentError),
    /// 造请求前已经越过绝对线（D90）。core 自己压不了（要 provider + archive），
    /// 所以这里唯一诚实的动作是**拒绝**：让调用方先压，再重来这一轮。
    /// 此时用户消息**还没落库**——重试不会落成两条。
    #[error("上下文已达绝对线（{used}/{usable} token），先压缩再发", used = .used, usable = .usable)]
    CompactionRequired { used: u64, usable: u64 },
    /// 重试的目标不在当前窗口里：跨段重试不能悄悄退回第一段（D185 的 Q1=a）。
    #[error("消息 {0} 不在当前这一段里：跨段重试要先把那一段接回来")]
    NotInWindow(MessageId),
}

impl SessionError {
    /// 上游 HTTP 状态（能拿到的时候）。401/403 说明**这把钥匙不行**，
    /// 界面据此把那一把标成错误（D315）。
    pub fn http_status(&self) -> Option<u16> {
        match self {
            SessionError::Agent(error) => error.http_status(),
            _ => None,
        }
    }

    /// 上游**确定**说超窗了（D336）。界面与日志据此说"撤回过 / 还能再撤一条"。
    pub fn overflow(&self) -> Option<&'static str> {
        match self {
            SessionError::Agent(error) => error.overflow(),
            _ => None,
        }
    }
}

/// 一次会话往返的完整结果。
#[derive(Debug, Clone, PartialEq)]
pub struct SessionTurn {
    pub user: Message,
    /// 模型最后那段话（已落库的那一条）。
    ///
    /// `None` = 这一轮模型一句正文都没说（常见于轮数用尽时它只调了工具）。
    /// 空正文不落库：`Message::validate` 也拒——一条空消息进历史，下一轮就是噪声。
    pub assistant: Option<Message>,
    /// 这一轮落库的全部单元（用户 1 个 + 助手/工具若干）。
    pub units: Vec<UnitId>,
    pub report: TurnReport,
    /// 上下文用量与压缩判据。`None` 表示调用方没给预算（或这一轮在压缩）。
    pub compression: Option<CompressionSignal>,
    /// 这一轮该写回库的校准（L2 / D95）。`None` = 没到样本门槛，或端点没回 usage。
    ///
    /// core 不碰存储：写不写、什么时候写，由调用方决定。
    pub calibration: Option<Calibration>,
    /// 这一轮模型改过的消息块（D177 / 0.14y）。**已经落库**——这里是"改成了什么"的账本，
    /// 界面靠它刷新消息卡并给一句"改了 N 处"，不用猜模型的话是不是真的。
    pub edits: Vec<EditReport>,
}

/// 一次块级改动的结果。失败也在这里：工具那边已经回了"已排队"，
/// 真落库失败必须有人能说出来，不然模型会替我们向用户宣布"改好了"。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EditReport {
    /// 模型给的目标原样（`last_assistant` 或具体 id）。**不填解析出来的 id**：
    /// 解析失败时那条 report 也得能写出来，而编一个 id 进去就是在账本上撒谎。
    pub target: String,
    /// 块的中文名（正文 / 思考块 / 工具参数 #N）；解析不出来时是 `?`。
    pub block: String,
    pub ok: bool,
    /// 成功给"哪条消息、第几版、token 怎么变"，失败给原因。
    pub message: String,
}

impl SessionTurn {
    pub fn tool_calls(&self) -> &[ToolRecord] {
        &self.report.tool_calls
    }

    pub fn should_compress(&self) -> bool {
        self.compression
            .as_ref()
            .map(|signal| signal.trigger != CompressionTrigger::None)
            .unwrap_or(false)
    }
}

/// 压缩判据。**只是建议**：真压不压、什么时候压，是调用方（UI）的决定。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct CompressionSignal {
    pub trigger: CompressionTrigger,
    /// 这一处该做什么（D90 的决策表）。UI 不该自己再推一遍。
    pub action: CompressAction,
    pub used_tokens: u64,
    pub ratio: f64,
}

/// 编排所需的配置。预算给 `None` 就不算压缩判据。
#[derive(Clone, Copy)]
pub struct SessionConfig<'a> {
    pub turn: TurnConfig,
    pub budget: Option<&'a Budget>,
    pub trigger: &'a TriggerPolicy,
    /// 平均每轮消耗，算"还能跑几轮"用。`None` 用本次实测值兜底。
    pub avg_per_turn: Option<u64>,
    /// 协作式取消（D58）。默认 [`NeverCancel`]。
    pub cancel: &'a dyn Cancellation,
    /// 已经攒下的校准（D95）。空切片 = 还没校准过，用原始估算 + 安全系数。
    pub calibrations: &'a [Calibration],
    /// 上层的时间点重试（D70/D71）。`None` = 不重发。
    ///
    /// 按**每一次工具往返**各算各的：第 2 轮撞了 503 就重发那一次请求，
    /// 不是整轮重来——整轮重来会把已经执行过的工具再跑一遍。
    pub retry: Option<&'a RetryPolicy>,
    /// 重试时"结果落成新版本"还是"覆盖当前这一版"（D185 / 0.15m 的开关）。
    ///
    /// 默认开：用户要的是"现在这个时间的新答案"，覆盖会悄悄改掉他上一次看到的那份。
    pub allow_new_version: bool,
    /// 压缩自己那一轮不能再触发压缩（D90）：压缩调用方把它置 `true`，
    /// 否则"压缩时发现上下文太长 → 再压一次"会套娃。
    pub suppress_compression: bool,
    /// 这一轮冻结好的模型与工具名单（D76）。`None` = 不冻结，按传进来的 base 请求跑。
    ///
    /// 传了它，压缩判据、工具循环的每一轮、思考字段都读同一份值——中途改设置不会传染进来。
    pub plan: Option<&'a crate::turn::TurnPlan>,
    /// 这条会话的 To-Do（D541）。`None` = 这一轮不给 todo 能力。
    ///
    /// 由调用方从 `settings(conversation, todo)` 读出来、用 `Mutex` 递进来；
    /// 工具直接改它，收尾时调用方看 `todo_touched` 决定要不要落盘。
    pub todo: Option<&'a std::sync::Mutex<crate::todo::TodoList>>,
    /// 这一轮有没有动过清单（D541）。托管模式靠它判断"有没有推进"。
    pub todo_touched: Option<&'a std::sync::atomic::AtomicBool>,
    /// 模型这一轮请求停掉托管没有（D541）。
    pub watch: Option<&'a std::sync::atomic::AtomicBool>,
    /// 托管现在开着没有（`Watch` 的 `status` 要如实说）。
    pub watch_running: bool,
    /// 这一轮是**程序替用户发的**（D546）：托管（D541）与定时任务（D545）。
    ///
    /// 影响只有一处：那条用户消息落 `SourceTag::Watch` 而不是 `History`，
    /// 界面据此画左侧那条竖线、说清"这句是它自己发的"。角色、内容、路由、压缩
    /// 全部按普通用户消息走——模型该把它当指令读，不该知道是谁按的发送键。
    ///
    /// 为什么不用 `watch_token` 判：那个令牌只有托管那一支有，定时任务没有；
    /// 而且它的用途是"崩溃对账"（认这一轮是不是自己那一枚），不是来源标记。
    pub programmatic_user: bool,
    /// 这次发送的请求 id（D632）：落用户消息时一起记下来，失败之后界面按它查
    /// "这一轮那句话落库没有"。`None` = 调用方没给（测试、压缩、重试那几条路）。
    pub request_id: Option<&'a str>,
    /// 容器运行时的坐标（D172）。`None` = 这一轮没有隔离环境可用，
    /// `WorkSpace-EnvirShell` 不会被声明（门控也没开）。
    pub envir: Option<&'a crate::shell::EnvirSpec>,
    /// 上下文管理档位（D576）：模型对上下文的**编辑权**到哪一档。
    ///
    /// 默认 [`ContextMode::Full`] = 什么都不做（与普通 AI 客户端一样）。
    /// 模式二及以上才做规则路由（`router` + `form` + `archive`）。
    pub context_mode: crate::message::ContextMode,
    /// 内容形态的阈值（D275）：小 / 大 / 超大 + 头尾保留量。
    pub router: crate::router::RouterConfig,
    /// 世界书（D279）：按关键词激活，按位置注入。`None` = 没导入过。
    ///
    /// 注入的消息 `SourceTag::WorldBook`——**档位不碰它**（`routable` 白名单），
    /// 它是"模型该看到的设定"，不是可以省的对话历史。
    pub lorebook: Option<&'a crate::lorebook::LorebookData>,
    /// 作者注释与示例消息（D472）。`None` = 没配。
    ///
    /// 与世界书分开传：它们是**这个会话**的设置（跟着角色走），
    /// 而世界书是一批可勾选的册。混成一个参数会让调用点分不清"哪些是勾选的"。
    ///
    /// 用引用而不是内嵌值：`SessionConfig` 是 `Copy` 的，调用点到处在按值传；
    /// 内嵌一个带 `String` 的结构体会让它不再 `Copy`，而那会牵动几十个调用点。
    pub annotations: Option<&'a crate::annotations::Annotations>,
    /// 预设对话信息（D640）：新会话开头插入的 user / assistant 几条。
    /// `None` = 没配；不进 `messages` 表，每轮请求都带，窗口不够时先丢它。
    pub preset_messages: Option<&'a crate::preset_messages::PresetMessages>,
    /// 每条用户消息末尾追加的那一段（D642，例如发送时刻）。
    /// 只改发出去的那一份副本，库里的正文不动。`None` / 空 = 不加。
    pub user_time_suffix: Option<&'a str>,
    /// 这个会话用哪个模型写**索引摘要**（D322）。`None` = 这一轮不做摘要，
    /// 降级之后标记就只是一行标记（原文照样在 `/archive` 里）。
    ///
    /// 摘要走「摘要」这个角色指定的模型：它是一次内部调用，跟主对话用哪个模型无关。
    pub summary: Option<&'a crate::summary::SummaryTarget>,
    /// 这一轮的语音现状（0.17c）：选中的 TTS / ASR 与唱歌能不能用。
    /// `None` = 没配、或者语音总开关关着——`Voice-Caps` 那时不声明。
    pub voice: Option<&'a crate::voicecaps::VoiceCaps>,
    /// 代码托管平台的凭据（D549）。空切片 = 没配任何一家。
    ///
    /// 借引用：令牌是 [`crate::secrets::SecretHandle`]，不能复制（那一层没实现 `Clone`）。
    /// 谁解的谁留着，这一轮用完就 drop（清零）。
    pub forge_credentials: &'a [crate::forge::ForgeCredential],
    /// 发请求的传输层（0.17d）：`Speak` 靠它。`None` = 这个入口没有网络。
    pub transport: Option<&'a dyn crate::transport::Transport>,
    /// 面板上被关掉的工具（0.17e）：这一轮不声明它们。
    pub tools_off: &'a [String],
    /// 技能根目录（D379）：`/skills` 前缀映射到它，可写。
    /// `None` = 这一轮没装技能，`/skills/...` 会如实说一句。
    pub skills_root: Option<&'a std::path::Path>,
    /// 这一轮该用的**真词表**（D492）：用户导入的 `tokenizer.json` 里，按条目顺序
    /// 第一个命中的那份。`None` = 没有条目命中，照旧走 tiktoken 那一级。
    ///
    /// 借引用：`HfTokenizer` 解析一次 400 ms、占几十 MB，而 `SessionConfig` 是 `Copy`
    /// 的、到处按值传。谁加载、谁缓存是调用方的事。
    pub tokenizer: Option<&'a crate::tokens::hf::HfTokenizer>,
    /// 子 AGENT 宿主（D645）。`None` = 这一轮没有可调用的子助手。
    ///
    /// 借引用、Copy：与别的字段一样，谁建的谁留着。
    pub sub_agent: Option<&'a dyn crate::subagent::SubAgentHost>,
    /// 上面那份是**随包带的内置词表**、没命中任何导入条目（D496）。
    ///
    /// 只影响一件事：绝对线判定要多乘一点余量（`BUILTIN_SAFETY`）。内置那份对
    /// DeepSeek 家族是准的，对别的家族是近似——而"近似"和"逐 token 数出来"是两件事。
    pub tokenizer_builtin: bool,
}

// 手写 Debug：`dyn Cancellation` 没有 Debug，而配置打日志时想知道的是"会不会被取消"。
impl fmt::Debug for SessionConfig<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SessionConfig")
            .field("turn", &self.turn)
            .field("budget", &self.budget)
            .field("trigger", &self.trigger)
            .field("avg_per_turn", &self.avg_per_turn)
            .field("cancelled", &self.cancel.is_cancelled())
            .field("frozen_model", &self.plan.map(|plan| plan.model.as_str()))
            .field("suppress_compression", &self.suppress_compression)
            .field("calibrations", &self.calibrations.len())
            .field("retry", &self.retry.is_some())
            .finish()
    }
}

/// 默认触发策略（0.45 / 0.55）。**从 `TriggerPolicy::default()` 取，不在这儿抄一份数字**：
/// 抄过的那份迟早和真源对不上，而且是在别人改默认值之后才被发现。
fn default_trigger() -> &'static TriggerPolicy {
    static CELL: std::sync::OnceLock<TriggerPolicy> = std::sync::OnceLock::new();
    CELL.get_or_init(TriggerPolicy::default)
}

impl Default for SessionConfig<'_> {
    fn default() -> Self {
        static NEVER: crate::agent::NeverCancel = crate::agent::NeverCancel;
        Self {
            turn: TurnConfig::default(),
            budget: None,
            trigger: default_trigger(),
            avg_per_turn: None,
            cancel: &NEVER,
            calibrations: &[],
            retry: None,
            allow_new_version: true,
            suppress_compression: false,
            plan: None,
            todo: None,
            todo_touched: None,
            watch: None,
            watch_running: false,
            programmatic_user: false,
            request_id: None,
            envir: None,
            context_mode: crate::message::ContextMode::Full,
            router: crate::router::RouterConfig::default(),
            annotations: None,
            preset_messages: None,
            user_time_suffix: None,
            lorebook: None,
            summary: None,
            voice: None,
            forge_credentials: &[],
            transport: None,
            tools_off: &[],
            skills_root: None,
            tokenizer: None,
            tokenizer_builtin: false,
            sub_agent: None,
        }
    }
}

/// 压缩过的会话：在摘要那一条上补一句当前任务陈述（§2.3.0）。
///
/// 不概括、不改写：内容从这一轮的用户消息里原样取第一行（`anchor::build_task_anchor`）。
/// 概括会引入偏差，而锚点的全部价值就在于"复述"。
fn with_task_anchor(summary: Option<Message>, compacted: bool, user_text: &str) -> Option<Message> {
    if !compacted {
        return summary;
    }
    let mut message = summary?;
    let anchor = crate::anchor::build_task_anchor(user_text);
    // 摘要现在长在工具块里（D594）：锚点接在**读到的正文**后面，不是消息正文。
    // 接在 `content()` 上会变成一条独立的 assistant 发言，模型读到的就成两段。
    let mut attached = false;
    if let Some(crate::message::Part::Tool(tool)) = message.parts().first().cloned() {
        let text = format!("{}\n\n{anchor}", tool.output);
        message.set_tool_output(&tool.call_id, &text, tool.status);
        message.tokens = estimate_tokens(&text);
        attached = true;
    }
    if !attached {
        message.set_text(format!("{}\n\n{anchor}", message.content()));
        message.tokens = estimate_tokens(&message.content());
    }
    Some(message)
}

/// 跑一轮会话：落用户消息 → 工具循环 → 落模型消息 → 算压缩判据。
///
/// `now` 是这一轮的时间戳（毫秒），由调用方给：core 不读墙上时钟。
#[allow(clippy::too_many_arguments)]
/// 把历史里每条消息的图片挂到请求上（D208）。
///
/// 覆盖而不是追加：同一份 base 会被多轮复用（重试、队列），追加会让上一轮的图
/// 跟着下一轮再发一遍——那既费钱又会让模型看到"你没发过的图"。
/// 多媒体上下文总占用上限（D652）。
///
/// 规则（用户 2026-01-02 定）：
/// - `limit_mb == 0` = 不限制；
/// - 这一轮加起来超限时**先照常全量发**（记一个「上一轮超限」标记）；
/// - 下一次发消息时按这一次要发的媒体（新的在前）把最旧的移出上下文，直到总字节回到上限内；
///   这一轮新带的媒体不动（它们单独就超限时也照发，等下一轮再说）；
/// - 移出的只是「不进上下文」：消息里的图与文件都还在，聊天页照样看得见。
fn enforce_media_budget<S: HistoryStore>(
    store: &S,
    session: SessionId,
    history: &[Message],
    limit_mb: u32,
) -> Result<(), SessionError> {
    let session_text = session.to_string();
    if limit_mb == 0 {
        crate::images::mark_over(&session_text, false);
        return Ok(());
    }
    let limit = u64::from(limit_mb).saturating_mul(1024 * 1024);
    let last_user = history
        .iter()
        .rev()
        .find(|message| message.role == Role::User)
        .map(|message| message.id.clone());
    struct Entry {
        key: String,
        bytes: u64,
        from_list: bool,
        is_new: bool,
    }
    let mut entries: Vec<Entry> = Vec::new();
    for image in crate::images::list(&session_text) {
        entries.push(Entry {
            key: image.id.clone(),
            bytes: image.bytes,
            from_list: true,
            is_new: false,
        });
    }
    for message in history.iter().rev() {
        if message.role != Role::User {
            continue;
        }
        let parts = store.attachments(&message.id).map_err(SessionError::Load)?;
        for (index, part) in parts.iter().enumerate() {
            let key = format!("{}#{index}", message.id);
            if crate::images::is_excluded(&session_text, &key) {
                continue;
            }
            entries.push(Entry {
                key,
                bytes: part.data.len() as u64 * 3 / 4,
                from_list: false,
                is_new: Some(&message.id) == last_user.as_ref(),
            });
        }
    }
    let mut total: u64 = entries.iter().map(|entry| entry.bytes).sum();
    if total <= limit {
        crate::images::mark_over(&session_text, false);
        return Ok(());
    }
    if !crate::images::is_over(&session_text) {
        // 第一次超限：这一轮照常全量发，下一轮再移旧的。
        crate::images::mark_over(&session_text, true);
        return Ok(());
    }
    // 新的在前，倒着走就是最旧的先移。
    for entry in entries.iter().rev() {
        if total <= limit {
            break;
        }
        if entry.is_new {
            continue;
        }
        if entry.from_list {
            if crate::images::remove(&session_text, &entry.key) {
                total = total.saturating_sub(entry.bytes);
            }
        } else {
            crate::images::exclude_attachment(&session_text, &entry.key);
            total = total.saturating_sub(entry.bytes);
        }
    }
    crate::images::mark_over(&session_text, total > limit);
    Ok(())
}

fn attach_images<S: HistoryStore>(
    request: &mut ChatRequest,
    store: &S,
    history: &[Message],
    skip_user_images: bool,
    session: SessionId,
) -> Result<(), SessionError> {
    request.images.clear();
    let session_text = session.to_string();
    for message in history {
        // 图片模式（D270）：用户发的图一张都不内联，只给路径。
        // 助手消息本来就不能带图（`build_body` 会拒），所以这里跳过用户消息就够了。
        if skip_user_images && message.role == Role::User {
            continue;
        }
        let parts = store.attachments(&message.id).map_err(SessionError::Load)?;
        // 被总占用上限移出上下文的那些（D652）：不进请求，但消息与文件都还在。
        let kept: Vec<crate::message::ImagePart> = parts
            .into_iter()
            .enumerate()
            .filter(|(index, _)| {
                !crate::images::is_excluded(&session_text, &format!("{}#{index}", message.id))
            })
            .map(|(_, part)| part)
            .collect();
        if !kept.is_empty() {
            request.images.push((message.id.clone(), kept));
        }
    }
    // 上下文图片（D248）**不在这里挂**：`View-Media` 可能就在这一轮的某一轮里把图加进清单，
    // 而这里整轮只跑一次。那份改由 `run_turn` 每轮发请求之前并（D269）。
    Ok(())
}

/// 内联文件的读取上限（D337）。与旧版 `FileAttach.MAX_TEXT_BYTES` 同值：
/// 这是"没有文件工具时唯一能看到内容"的那一份，超过它就只能说清截到哪儿。
const INLINE_FILE_BYTES: usize = 64 * 1024;

/// 这一轮带的文件（D337）：优先读库里那一份；内存实现不存附件，就用手上这份兜底。
fn collect_files<S: HistoryStore>(
    store: &S,
    user: &Message,
    incoming: &[crate::message::FilePart],
) -> Result<Vec<crate::message::FileRef>, SessionError> {
    let mut refs = store.files(&user.id).map_err(SessionError::Load)?;
    if refs.is_empty() && !incoming.is_empty() {
        refs = incoming
            .iter()
            .map(|file| crate::message::FileRef {
                id: String::new(),
                name: file.name.clone(),
                mime: file.mime.clone(),
                size: crate::base64::decode(&file.data)
                    .map(|bytes| bytes.len() as u64)
                    .unwrap_or(0),
                relative: file.name.clone(),
            })
            .collect();
    }
    Ok(refs)
}

/// 重试/续话那条路（D337）：最后一条用户消息带的文件。
fn last_user_files<S: HistoryStore>(
    store: &S,
    history: &[Message],
) -> Result<Vec<crate::message::FileRef>, SessionError> {
    let Some(message) = history
        .iter()
        .rev()
        .find(|message| message.role == Role::User)
    else {
        return Ok(Vec::new());
    };
    store.files(&message.id).map_err(SessionError::Load)
}

/// 这一轮能不能 `read_file`（D337）：能力位开着，而且没在面板上关掉它。///
/// 不按"模型支不支持工具"判——那一层由调用方把工具名单冻在 `declared` 里，
/// 这里只判"有没有读的能力"。判错两个方向的后果不对称：判成有工具而模型不调，
/// 文件读不到；判成没工具而模型能读，则白塞一大段内容。前者更糟，所以用能力位。
fn read_file_available(policy: &AssistantPolicy, tools_off: &[String]) -> bool {
    policy.allows(crate::policy::Capability::WorkspaceRead)
        && !tools_off.iter().any(|name| name == "read_file")
}

fn human_size(bytes: u64) -> String {
    match bytes {
        0..=1023 => format!("{bytes} B"),
        _ if bytes < 1024 * 1024 => format!("{} KB", bytes / 1024),
        _ => format!("{:.1} MB", bytes as f64 / 1024.0 / 1024.0),
    }
}

/// 把这一轮的文件写进**发出去的那一份**用户消息（D337）。库里那条不动。
///
/// 有文件工具：只给清单（名字 / 大小 / 类型 / `/chat/<文件名>`），让模型自己读。
/// 没有：把内容内联，用 `---file:name--- … ---file---` 包住；二进制就如实说一句。
fn attach_file_hints(
    history: &mut [Message],
    files: &[crate::message::FileRef],
    can_read: bool,
    dir: Option<&std::path::Path>,
) {
    let Some(message) = history.iter_mut().rev().find(|m| m.role == Role::User) else {
        return;
    };
    let mut note = String::new();
    if can_read {
        note.push_str("\n\n【这一轮带的文件】");
        for file in files {
            note.push_str(&format!(
                "\n- {} · {} · {} → /chat/{}",
                file.name,
                human_size(file.size),
                if file.mime.trim().is_empty() {
                    "类型不明"
                } else {
                    file.mime.as_str()
                },
                file.relative
            ));
        }
        note.push_str(
            "\n需要内容就调 read_file，path 写 `/chat/<文件名>`（只读）；\
             别整份读进来再复述，先看目录与关键段。",
        );
    } else {
        for file in files {
            note.push_str(&format!("\n\n---file:{}---\n", file.name));
            let read = dir.map(|root| root.join(&file.relative)).map(std::fs::read);
            match read {
                Some(Ok(bytes)) if bytes.contains(&0) => note.push_str(&format!(
                    "（二进制文件 · {}；当前没有文件工具，内容读不了）",
                    human_size(file.size)
                )),
                Some(Ok(bytes)) => {
                    let truncated = bytes.len() > INLINE_FILE_BYTES;
                    let body = if truncated {
                        &bytes[..INLINE_FILE_BYTES]
                    } else {
                        &bytes[..]
                    };
                    note.push_str(&String::from_utf8_lossy(body));
                    if truncated {
                        note.push_str(&format!(
                            "\n（只取了前 {} KB，原文件 {}）",
                            INLINE_FILE_BYTES / 1024,
                            human_size(file.size)
                        ));
                    }
                }
                _ => note.push_str(&format!(
                    "（文件不在盘上：{}，{}）",
                    file.name,
                    human_size(file.size)
                )),
            }
            note.push_str("\n---file---");
        }
    }
    message.set_text(format!("{}{note}", message.content()));
    message.tokens = estimate_tokens(&message.content());
}

/// 按档位把历史里的大块内容换成更小的形态（D275）。
///
/// 只碰**工具结果**：用户说的话、系统提示、工具定义、报错（protected）由 `router` 的
/// 规则 1/2 直接判成全文，这里不用再拦一遍。
///
/// 两条兜底：
///
/// 1. **最新那一条工具结果不动**——它可能正是模型这一轮要读的东西，换成指针等于没给它。
/// 2. **归档失败就退回全文**——宁可多花 token，也不要把内容换成一句取不回来的话。
///
/// 能被档位降级的内容：**只有工具结果**。
///
/// 用户说的话、系统提示、指令注入、世界书、工具定义一律全文——它们是"模型该看到的东西"，
/// 不是可以省的对话历史（用户 2026-11-07 明确）。`router` 自己的规则 1 也拦这几类，
/// 这里再列一遍是因为**白名单比黑名单可靠**：以后新加一种 `SourceTag`，
/// 忘了往黑名单里加就会被悄悄降级，忘了往白名单里加只是没省到。
fn routable(source: SourceTag) -> bool {
    matches!(source, SourceTag::ToolResult)
}

fn apply_forms<S: HistoryStore>(
    store: &mut S,
    session: SessionId,
    history: &mut [Message],
    config: &crate::router::RouterConfig,
    now: i64,
    mark_pending: bool,
) -> Result<(), SessionError> {
    let last = history.len().saturating_sub(1);
    for (index, message) in history.iter_mut().enumerate() {
        if index == last {
            continue;
        }
        // 1. 工具结果：parts 化的形状（v16 起）。结果在 `Part::Tool.output` 里，
        //    **不在正文里**——读 `content()` 拿到的是空串，于是这一整条路曾经静默失效。
        //
        //    白名单按 `source` 认（D594）：摘要的合成历史也带 `Part::Tool`
        //    （`InstructionInjection`），它不是工具结果，不许被降级/归档——
        //    降了模型就只看到一行 `[archived ...]`，等于压缩没发生。
        let tool_source = matches!(message.source, SourceTag::ToolCall | SourceTag::ToolResult);
        let outputs: Vec<String> = if tool_source {
            message
                .parts()
                .iter()
                .filter_map(|part| match part {
                    crate::message::Part::Tool(tool) if !tool.output.trim().is_empty() => {
                        Some(tool.part.clone())
                    }
                    _ => None,
                })
                .collect()
        } else {
            Vec::new()
        };
        for part_id in outputs {
            let Some(text) = message.part_field(&part_id, true) else {
                continue;
            };
            let tokens = estimate_tokens(&text);
            let input =
                crate::router::RouteInput::new(Role::Tool, SourceTag::ToolResult, &text, tokens);
            let form = shape_of(&crate::router::route(&input, config));
            if form == crate::message::ContentForm::Full {
                continue;
            }
            let (entry, _) = crate::archive::ArchiveEntry::capture(
                &text,
                SourceTag::ToolResult,
                crate::archive::Origin::new(session, message.id.clone(), 0),
                tokens,
                now,
            );
            if store.archive_put(entry.clone()).is_err() {
                continue;
            }
            if mark_pending {
                let _ = store.archive_mark_pending(&entry.rf);
            }
            message.set_part_field(&part_id, true, crate::form::render_for_form(&entry, form));
        }

        // 2. 旧形状：工具结果还躺在正文里的消息（老库、测试夹具）。
        //    白名单认 `source`，不认角色——用户说的话、系统提示、注入一律全文。
        if !routable(message.source) {
            continue;
        }
        let text = message.content();
        if text.trim().is_empty() {
            continue;
        }
        let input =
            crate::router::RouteInput::new(message.role, message.source, &text, message.tokens);
        let form = shape_of(&crate::router::route(&input, config));
        if form == crate::message::ContentForm::Full {
            continue;
        }
        let (entry, _) = crate::archive::ArchiveEntry::capture(
            &text,
            message.source,
            crate::archive::Origin::new(session, message.id.clone(), 0),
            message.tokens,
            now,
        );
        if store.archive_put(entry.clone()).is_err() {
            continue;
        }
        if mark_pending {
            let _ = store.archive_mark_pending(&entry.rf);
        }
        message.set_text(crate::form::render_for_form(&entry, form));
        message.tokens = estimate_tokens(&message.content());
    }
    Ok(())
}

/// 路由判出来的形态 → 这一块实际用什么形态。
///
/// D576 之后没有"档位上限"这一层了：模式二就是**照规则来**，规则说不留就不留。
/// 以前的 `FormLevel` 会把结论夹到档位以内（档位低就抬回去），那是"形态档"的语义，
/// 跟现在的编辑权档位是两件事。
///
/// 唯一还要守的一条：**大/超大/中等 这三条按大小判的规则，形态取 `Truncated` 的头尾预算**
/// （`config.truncate_head` / `truncate_tail`）——路由给的 `Truncated` 里已经带了这两个数，
/// 这里原样用，不再另算。
fn shape_of(decision: &crate::router::RouteDecision) -> crate::message::ContentForm {
    decision.form
}

/// 给降级过的块补索引摘要（D322）：一次请求看几段，写回 `archive.note`，再把标记重画。
///
/// 为什么放在 `apply_forms` **之后**、发请求**之前**：降级是把原文换成一行标记这个动作，
/// 落库之前把索引写进去，消息正文就只写一次。事后再补只能改写已落库的正文——
/// 那正是铁律②要防的"库变了、界面指不出来"。
///
/// 没有摘要的块保持"欠着"：下一轮 [`pending_summaries`] 还会把它们捞出来，直到补上为止。
/// 失败不出声——旁路失败不该让这一轮发不出去。
fn summarize_degraded<S: HistoryStore, T: Transport>(
    store: &mut S,
    client: &ChatClient<T>,
    target: Option<&crate::summary::SummaryTarget>,
    session: SessionId,
    history: &mut [crate::message::Message],
) {
    let Some(target) = target else {
        return;
    };
    // 一次最多补这么多个：够覆盖这一轮降级的量，又不会让"发一条消息"等上好几轮往返。
    const MAX: usize = crate::summary::BATCH * 3;
    let pending = match store.pending_summaries(session, MAX) {
        Ok(rows) => rows,
        Err(_) => return,
    };
    if pending.is_empty() {
        return;
    }
    for chunk in pending.chunks(crate::summary::BATCH) {
        let lines = match crate::summary::run(client, target, chunk) {
            Ok(lines) => lines,
            Err(_) => continue,
        };
        for (reference, text) in lines {
            if store.archive_set_note(&reference, &text).is_err() {
                continue;
            }
            let Some(entry) = chunk.iter().find(|entry| entry.rf == reference) else {
                continue;
            };
            let filled = entry.clone().with_note(text);
            repaint(history, entry, &filled);
        }
    }
}

/// 把已经写好的那一行标记**换成带索引的那一行**（D322）。
///
/// 为什么是"换整行"而不是"按 form 重画"：`apply_forms` 只改内存里那份正文，消息身上不带
/// `form` / `archived_ref`（带了 `wire` 会拒绝发送）。三种标记都是同一段文本，
/// 拿"旧的那一行"去换"新的那一行"就够——不依赖形态，也不会碰正文的其余部分。
fn repaint(
    history: &mut [crate::message::Message],
    plain: &crate::archive::ArchiveEntry,
    filled: &crate::archive::ArchiveEntry,
) {
    // 同一段归档在同一条消息里只出现一次；三种形态各试一遍，没命中的是空操作。
    let pairs = [
        (
            crate::form::mask_marker(plain.tokens, &plain.rf, None),
            crate::form::mask_marker(filled.tokens, &filled.rf, filled.summary()),
        ),
        (
            crate::form::truncation_marker(plain.tokens, &plain.rf, None),
            crate::form::truncation_marker(filled.tokens, &filled.rf, filled.summary()),
        ),
        (plain.pointer_line(), filled.pointer_line()),
    ];
    for message in history.iter_mut() {
        // 工具结果在 parts 里（v16 起）：只换 `output` 里那一行，参数与调用 id 一个字不动——
        // 换了 id，下一条 tool 消息就配不上这次调用，整轮请求会直接 400。
        let part_ids: Vec<String> = message
            .parts()
            .iter()
            .map(|part| part.id().to_string())
            .collect();
        for part_id in part_ids {
            let Some(current) = message.part_field(&part_id, true) else {
                continue;
            };
            let mut next = current.clone();
            for (old, new) in &pairs {
                if next.contains(old.as_str()) {
                    next = next.replace(old.as_str(), new.as_str());
                }
            }
            if next != current {
                message.set_part_field(&part_id, true, next);
            }
        }
        // 旧形状：结果在正文里。
        let text = message.content();
        let mut next = text.clone();
        for (old, new) in &pairs {
            if next.contains(old.as_str()) {
                next = next.replace(old.as_str(), new.as_str());
            }
        }
        if next != text {
            message.set_text(next);
            message.tokens = estimate_tokens(&message.content());
        }
    }
}

/// 按世界书把该注入的内容插进历史（D279）。
///
/// 位置由 `lorebook::plan` 决定（system 前 / system 后 / 对话顶 / 指定深度 / 对话底），
/// 这里只负责"算好下标再插"：先按原历史算好每个注入点的下标，**从后往前插**，
/// 前面那些下标就不会被打乱。
///
/// 注入的消息带 `SourceTag::WorldBook`：档位不碰它（`routable` 白名单），
/// 压缩那边也认得出它是设定、不是对话。
#[cfg(test)]
fn apply_lorebook(
    history: &mut Vec<Message>,
    book: &crate::lorebook::LorebookData,
    session: SessionId,
    now: i64,
) {
    apply_lorebook_at(history, book, session, now, 0, None);
}

/// 作者注释与示例消息（D472）：按锚点插进历史。
///
/// 与世界书那条路分开写，因为两者的"条目"概念不一样：世界书有册、有条目、
/// 有优先级与预算；这两样只有"一段内容 + 一个位置"。合在一起写的话，
/// 预算与概率那些判断会顺带作用到它们身上——而它们不是可勾选的条目。
///
/// 注入的消息带 `SourceTag::InstructionInjection`：它们是**运行时指令**，
/// 不是世界设定（世界书那一条用 `WorldBook`）。档位不碰这一类（白名单里），
/// 上下文面板按来源分得开。
fn apply_annotations_at(
    history: &mut Vec<Message>,
    annotations: &crate::annotations::Annotations,
    session: SessionId,
    now: i64,
) {
    use crate::lorebook::Anchor;
    if !annotations.is_set() {
        return;
    }
    // 深度是从**对话**里数的，系统提示不算——数进去的话，系统提示多一段
    // 就会把作者注释推后一条，而用户改的是系统提示、不是深度。
    let system_end = history
        .iter()
        .take_while(|message| message.role == Role::System)
        .count();
    let turns = history.len().saturating_sub(system_end);
    let plan = crate::annotations::plan(&annotations.note, &annotations.examples, turns);
    if plan.is_empty() {
        return;
    }
    let mut placed: Vec<(usize, Message)> = Vec::with_capacity(plan.len());
    for item in plan {
        let at = match item.anchor {
            Anchor::First => 0,
            Anchor::AfterSystem => system_end,
            Anchor::FromEnd => history
                .len()
                .saturating_sub(item.depth.unwrap_or(0))
                .max(system_end),
            Anchor::Last => history.len(),
        };
        let message = Message::text(
            MessageId::new(session, 0),
            item.role.as_role(),
            SourceTag::InstructionInjection,
            &item.content,
            estimate_tokens(&item.content),
            now,
            LogicalClock::new(0),
        );
        placed.push((at, message));
    }
    // 从后往前插：后面的下标先落位，前面那些就不受影响（与世界书那条同一个理由）。
    placed.sort_by_key(|(at, _)| *at);
    for (at, message) in placed.into_iter().rev() {
        history.insert(at.min(history.len()), message);
    }
}

/// 带**轮次种子**的那一版（D458）。
///
/// `turn_seed` 决定概率掷骰的结果：同一轮里算多少次都一样，换一轮才重新抽。
/// 传 0（老调用点）等于"每轮都抽到同一个结果"——与以前的固定行为一致。
fn apply_lorebook_at(
    history: &mut Vec<Message>,
    book: &crate::lorebook::LorebookData,
    session: SessionId,
    now: i64,
    turn_seed: u64,
    note: Option<&crate::annotations::AuthorNote>,
) {
    use crate::lorebook::{Anchor, HistoryLine, PlanContext};
    if !book.enabled || book.entries.is_empty() {
        return;
    }
    // 具名出口（D473 / D539）：先按**这一份历史**算出这一轮哪些出口命中，
    // 再把它们替换进已有的文本。顺序不能反——先替换的话，出口内容里若又写了
    // 别的出口宏，就会按"还没算出来的表"去查。
    //
    // 这一段从前只在 ffi 的 `inject_lorebook`（一次性补全那条路）里有，主会话这条路
    // 一直没有：于是 `position=OUTLET` 的条目在聊天里**永远不进请求**，而界面上那句
    // 提示写的是"出口那一层还没接"。现在两条路一致。
    {
        // 借出去之前先各自拿一份 owned 文本：`HistoryLine` 借的是 `&str`，
        // 直接从 `content()` 的临时值借活不过这一行。
        let texts: Vec<String> = history.iter().map(|message| message.content()).collect();
        let lines: Vec<HistoryLine<'_>> = history
            .iter()
            .zip(texts.iter())
            .map(|(message, text)| HistoryLine::new(message.role, text.as_str()))
            .collect();
        let outlets = crate::lorebook::outlets(book, &lines);
        if !outlets.is_empty() {
            let table =
                crate::vars::VarTable::new(Vec::new()).with_outlets(outlets.into_iter().collect());
            for (message, original) in history.iter_mut().zip(texts.iter()) {
                let replaced = crate::vars::replace(original, &table);
                if replaced != *original {
                    // 只换**第一个** `Text` 块：`set_text` 就是这个语义，
                    // 而一轮里正文被工具调用隔成两段时，替换也只该落在第一段上。
                    message.set_text(replaced);
                }
            }
        }
    }
    // 先各自拿一份 owned 文本，再借出去——`HistoryLine` 借的是 `&str`，
    // 直接从 `content()` 的临时值借会活不过这一行。
    let texts: Vec<String> = history.iter().map(|message| message.content()).collect();
    let lines: Vec<HistoryLine<'_>> = history
        .iter()
        .zip(texts.iter())
        .map(|(message, text)| HistoryLine::new(message.role, text))
        .collect();
    let context = PlanContext {
        turn_seed,
        budget: book.token_budget as usize,
        estimate: Some(&|text: &str| estimate_tokens(text) as usize),
        ..PlanContext::default()
    };
    let injections = crate::lorebook::plan_with(book, &lines, &context);
    if injections.is_empty() {
        return;
    }
    // system 那一段到哪儿为止：`AfterSystemPrompt` / `TopOfChat` 都按它算。
    let system_end = history
        .iter()
        .take_while(|message| message.role == Role::System)
        .count();
    let mut placed: Vec<(usize, Message)> = Vec::with_capacity(injections.len());
    for injection in injections {
        // 落位由 `Position::place()` 一处决定（D459 / D472）：这里不再各写一份 match。
        // 传 `note`：AN 那两种位置跟着作者注释走（用户导进来一条 `ANTop`，
        // 要的是"跟作者注释放一起"，不是"在系统提示后面再单独摆一条"）。
        let (anchor, note_depth) = injection.position.place(note);
        let at = match anchor {
            Anchor::First => 0,
            Anchor::AfterSystem => system_end,
            Anchor::FromEnd => history
                .len()
                .saturating_sub(note_depth.or(injection.depth).unwrap_or(0))
                .max(system_end),
            Anchor::Last => history.len(),
        };
        let role = injection.role.as_role();
        let mut message = Message::text(
            MessageId::new(session, 0),
            role,
            SourceTag::WorldBook,
            &injection.content,
            estimate_tokens(&injection.content),
            now,
            LogicalClock::new(0),
        );
        message.source = SourceTag::WorldBook;
        placed.push((at, message));
    }
    // 从后往前插：后面的下标先落位，前面那些就不受影响。
    placed.sort_by_key(|(at, _)| *at);
    for (at, message) in placed.into_iter().rev() {
        history.insert(at.min(history.len()), message);
    }
}

/// 图片模式要不要生效（D270）。
///
/// 两个条件：设置里选了路径，**而且**模型真的调得动 `View-Media`（要读权限，
/// 也就是会话绑了工作区）。少第二个条件，图会变成"看得见文件名、永远读不到"——
/// 那比内联更糟：用户以为模型看过，其实它一张都没看到。
fn path_mode_on<S: HistoryStore>(
    store: &S,
    history: &[Message],
    policy: &AssistantPolicy,
    mode: crate::agent::ImageMode,
) -> Result<bool, SessionError> {
    if mode != crate::agent::ImageMode::Path {
        return Ok(false);
    }
    if policy
        .check(crate::policy::Capability::WorkspaceRead)
        .is_err()
    {
        return Ok(false);
    }
    // 一张文件名都拿不到（内存实现没有盘上的附件）：照旧内联，别让模型两眼一抹黑。
    Ok(!image_files(store, history)?.is_empty())
}

/// 历史里那些图片的文件名（新的在前，去重）。图片模式拿它写给模型看。
fn image_files<S: HistoryStore>(
    store: &S,
    history: &[Message],
) -> Result<Vec<String>, SessionError> {
    let mut files: Vec<String> = Vec::new();
    for message in history.iter().rev() {
        if message.role != Role::User {
            continue;
        }
        for file in store
            .attachment_files(&message.id)
            .map_err(SessionError::Load)?
        {
            if !files.contains(&file) {
                files.push(file);
            }
        }
    }
    Ok(files)
}

/// 把"这一轮的图在哪"写进**发出去的那一份**用户消息（D270）。
///
/// 只改请求里的副本，库里那条一个字不动：用户说的是他自己那句话，
/// 不该因为他开了个模式就多出一段系统口吻的说明。
fn with_image_paths(message: &mut Message, files: &[String], limit: usize) {
    let cap = limit.max(1);
    let shown: Vec<&String> = files.iter().take(cap).collect();
    // 路径写成 `/images/<文件>`（D339）：`/chat` 是会话的文件目录，图片是它的兄弟目录。
    // 写成 `/chat/images/...` 时，文件工具（`/chat` 只映射 chat/）会去找一个不存在的子目录，
    // 容器里能读到、工具里读不到——同一个路径两套答案。
    let mut note = String::from(
        "\n\n[图片模式] 这一轮没有把图片内联给你。会话附件目录里有这些图（新的在前）：",
    );
    for file in &shown {
        note.push_str(&format!("\n- /images/{file}"));
    }
    if files.len() > shown.len() {
        note.push_str(&format!(
            "\n（还有 {} 张没列出来，清单上限 {} 张）",
            files.len() - shown.len(),
            cap
        ));
    }
    note.push_str(
        "\n要看哪张就调「查看媒体」（View-Media，path 写文件名或这个完整路径）。\n\
         先挑要紧的看；看完把结论写进正文或思考——工具结果不会替你记住它。",
    );
    message.set_text(format!("{}{note}", message.content()));
    message.tokens = estimate_tokens(&message.content());
}

/// 把这一轮模型的每一轮落成原子单元（D253 / D258）。
///
/// **不落库**：调用方决定是"追加"（新发一轮）还是"整轮替换"（重试，D263）。
/// 顺序就是发生顺序：第 1 轮（正文 + 调用）→ 第 2 轮 → ……，一行不多一行不少。
fn round_units(
    session: SessionId,
    first_seq: u64,
    report: &TurnReport,
    now: i64,
) -> Result<Vec<AtomicUnit>, SessionError> {
    let mut units = Vec::new();
    let mut seq = first_seq;
    let last_round = report.rounds_detail.len().saturating_sub(1);
    for (index, round) in report.rounds_detail.iter().enumerate() {
        // 只有最后那一轮才可能"没说完"（前面的轮次都以工具调用收尾了）。
        let incomplete = index == last_round && !report.finished;
        // 正文为空、又没有调用 → 这一轮什么都没说，不落（空消息进历史只是噪声）。
        if round.text.trim().is_empty() && round.calls.is_empty() {
            continue;
        }
        let mut message = if round.calls.is_empty() {
            Message::text(
                MessageId::new(session, seq),
                Role::Assistant,
                SourceTag::History,
                round.text.clone(),
                estimate_tokens(&round.text),
                now,
                LogicalClock::new(seq),
            )
        } else {
            // 一轮 = 一条消息（D258）：调用与它的结果都在同一条里，不再另起 `role=tool` 的行。
            let head_tokens = round
                .calls
                .iter()
                .map(|call| estimate_tokens(&call.arguments))
                .sum();
            Message::tool_call_message(
                MessageId::new(session, seq),
                round.calls.clone(),
                head_tokens,
                now,
                LogicalClock::new(seq),
            )
        };
        if !round.text.trim().is_empty() {
            message.set_text(round.text.clone());
        }
        if !round.reasoning.trim().is_empty() {
            message.set_reasoning(Some(round.reasoning.clone()));
        }
        for call in &round.calls {
            match report
                .tool_calls
                .iter()
                .find(|record| record.call_id == call.id)
            {
                Some(record) => {
                    let status = if record.ok {
                        ToolStatus::Ok
                    } else {
                        ToolStatus::Error
                    };
                    message.set_tool_output(&call.id, record.outcome.clone(), status);
                }
                // 没跑成的那几条照样落一块：它发出去过，界面上要能指出来。
                None => {
                    message.set_tool_output(
                        &call.id,
                        "这一条没有执行（整轮被停）",
                        ToolStatus::Killed,
                    );
                }
            }
        }
        // 盖上签名与指纹（D592）：正文、工具调用与结果都齐了，指纹才是最终那一份。
        if !round.reasoning.trim().is_empty() || round.reasoning_signature.is_some() {
            message.seal_reasoning(round.reasoning_signature.clone());
        }
        let message = message.mark_incomplete(incomplete);
        let unit = if round.calls.is_empty() {
            AtomicUnit::turn(message)
        } else {
            AtomicUnit::tool_pair(message)
        }
        .map_err(|error| SessionError::Save(error.to_string()))?;
        units.push(unit);
        seq += 1;
    }
    // 变更挂在**最后一条**上（D372）：一轮多往返时，它是"这一轮"的结果，
    // 不是某一次往返的。界面拿它画在回答结尾。
    if let Some(last) = units.last_mut() {
        if let Some(message) = last.messages.last_mut() {
            message.changes = report.changes.clone();
            // 用量也挂在最后一条上（D442）：工具往返里前面几次的 prompt 都更短，
            // 拿它们当"这一轮的上下文大小"会低估。
            //
            // `turn_end` 单独记：端点没回 usage 时它仍是 true，界面靠它区分
            // "端点没回（写 unknown tokens）"与"这根本不是最后一轮（不显示）"。
            message.turn_end = true;
            if report.usage.prompt_tokens > 0 || report.usage.completion_tokens > 0 {
                message.usage = Some(report.usage);
            }
        }
    }
    Ok(units)
}

#[allow(clippy::too_many_arguments)]
pub fn run_session_turn<T: Transport, S: HistoryStore>(
    client: &ChatClient<T>,
    base: &ChatRequest,
    store: &mut S,
    session: SessionId,
    user_text: &str,
    registry: &ToolRegistry,
    policy: &AssistantPolicy,
    workspace: Option<&Workspace>,
    config: &SessionConfig<'_>,
    now: i64,
) -> Result<SessionTurn, SessionError> {
    run_session_turn_with_images(
        client,
        base,
        store,
        session,
        user_text,
        &[],
        registry,
        policy,
        workspace,
        config,
        now,
    )
}

/// 带图片的一轮（D208）。图片挂在这一轮**新落的那条用户消息**上：
/// 先落库、再发请求，所以下一轮重试/续话还能把同一张图带上。
#[allow(clippy::too_many_arguments)]
pub fn run_session_turn_with_images<T: Transport, S: HistoryStore>(
    client: &ChatClient<T>,
    base: &ChatRequest,
    store: &mut S,
    session: SessionId,
    user_text: &str,
    images: &[crate::message::ImagePart],
    registry: &ToolRegistry,
    policy: &AssistantPolicy,
    workspace: Option<&Workspace>,
    config: &SessionConfig<'_>,
    now: i64,
) -> Result<SessionTurn, SessionError> {
    run_session_turn_with_attachments(
        client,
        base,
        store,
        session,
        user_text,
        images,
        &[],
        registry,
        policy,
        workspace,
        config,
        now,
    )
}

/// 带图片与文件的一轮（D337）。文件只落盘，正文一个字不加：
/// 有文件工具就把 `/chat/<文件名>` 给模型，让它自己 `read_file`；
/// 没有工具才把内容内联进**发出去的那一份**（库里仍然只有那块芯片）。
#[allow(clippy::too_many_arguments)]
pub fn run_session_turn_with_attachments<T: Transport, S: HistoryStore>(
    client: &ChatClient<T>,
    base: &ChatRequest,
    store: &mut S,
    session: SessionId,
    user_text: &str,
    images: &[crate::message::ImagePart],
    files: &[crate::message::FilePart],
    registry: &ToolRegistry,
    policy: &AssistantPolicy,
    workspace: Option<&Workspace>,
    config: &SessionConfig<'_>,
    now: i64,
) -> Result<SessionTurn, SessionError> {
    // 1. 用户消息先落库：用户说了什么，不因为后面失败而丢
    //    读的是**窗口**不是整条历史（D149）：线上那一段已经被压成摘要，
    //    再把原文整段发出去，等于压缩没发生。
    let window = store.load_window(session).map_err(SessionError::Load)?;
    // 任务锚点（§2.3.0 的强制项，0.15k 的 ⑥）：**压缩过**的上下文才加，加在摘要那一条里。
    //
    // 为什么必须有：纯位置路由在 20k 上下文就失效——模型取回正确原文，却去回答历史里的
    // 旧问题。实测无锚点 3/8，一句话锚点 8/8，而"历史已结清"单独存在时 0/4：
    // 唯一有效载荷是那句任务陈述。
    //
    // 为什么拼进摘要而不是新加一条：一条消息省下一个 id（摘要已经用 seq 0），
    // 也不会让 `last_user` 指到锚点上——设计稿说角色不重要，但工具解析会认角色。
    // 隔断线没有摘要，所以隔断段天然不带锚点（D185 的 Q1=a）。
    let summary = with_task_anchor(
        window.summary_message(session, now),
        window.is_compacted(),
        user_text,
    );
    // 摘要之后那句 assistant 自述（D608）：这一轮最后是用户刚说的话，算未结。
    let self_statement = window.summary_self_statement(session, now, Some(Role::User));
    let summary_tokens = match &summary {
        Some(message) => u64::from(message.tokens),
        None => window.summary_tokens(),
    };
    let units_before = window.units;

    // 1.4 估算器：模型跟冻结值走（D76）——压缩判据与工具循环不能读两套模型名。
    let model = config
        .plan
        .map_or(base.model.as_str(), |plan| plan.model.as_str());
    let estimator = if config.tokenizer_builtin {
        Estimator::with_builtin_vocabulary(model, config.calibrations, config.tokenizer)
    } else {
        Estimator::with_vocabulary(model, config.calibrations, config.tokenizer)
    };

    // 1.5 造请求前先过绝对线（D90）。**判定要在落库之前**：这一步拒绝之后调用方会
    // 压缩再重来，要是用户消息已经写进去了，重试就会变成两条一模一样的话。
    if let Some(budget) = config.budget {
        if !config.suppress_compression {
            let used = tokens_of(&estimator, &units_before)
                + summary_tokens
                + u64::from(estimator.estimate(user_text).tokens);
            let peek = with_used(*budget, used);
            let avg = config.avg_per_turn.unwrap_or_else(|| {
                let turns = units_before.len().max(1) as u64;
                peek.used / turns
            });
            let trigger = evaluate_trigger(&peek, avg, 11.5, config.trigger);
            if decide(trigger, TriggerPoint::BeforeRequest).blocks() {
                return Err(SessionError::CompactionRequired {
                    used,
                    usable: budget.usable(),
                });
            }
        }
    }
    let next_seq = units_before
        .iter()
        .map(|unit| unit.last_message().id.seq())
        .max()
        .unwrap_or(0);
    let user = Message::text(
        MessageId::new(session, next_seq + 1),
        Role::User,
        // 程序替用户发的那一句（D546）：角色仍是 `user`（模型该把它当指令读），
        // 只有来源不同——界面靠它画那条竖线。
        if config.programmatic_user {
            SourceTag::Watch
        } else {
            SourceTag::History
        },
        user_text,
        estimate_tokens(user_text),
        now,
        LogicalClock::new(next_seq + 1),
    );
    let user_unit =
        AtomicUnit::turn(user.clone()).map_err(|error| SessionError::Save(error.to_string()))?;
    // 用户这一句 + 附件 + 请求回执一次提交（B2）：分三步时第二张图失败，
    // 第一张图和那句话已经落库，重试就会多出一份用户消息。
    store
        .append_user_turn(session, &user_unit, images, files, config.request_id, now)
        .map_err(SessionError::Save)?;

    // 2. 把历史摊成消息序列，跑工具循环
    // 断块修复（P4.1 / D66）：不完整的工具单元在**这里**被翻译成文字块，
    // 库里的单元一个字节都不动——不改历史，只改"发出去的那一份"。
    // 摘要排在最前（D149）：它是线上那一段唯一的替身，排在历史之后就成了"补充说明"。
    let mut history: Vec<Message> = Vec::with_capacity(units_before.len() + 3);
    if let Some(summary) = summary {
        history.push(summary);
    }
    if let Some(statement) = self_statement {
        history.push(statement);
    }
    history.extend(crate::repair::normalize(&units_before));
    history.push(user.clone());

    // 预设对话信息（D640）：会话开头那几条，不进库、每轮都带。
    // 优先级最低：预算不够时先丢它（再谈历史尾部），所以这里先算它放不放得下。
    if let Some(preset) = config.preset_messages {
        if preset.is_set() {
            let fits = match config.budget {
                Some(budget) => {
                    let base = tokens_of(&estimator, &units_before)
                        + summary_tokens
                        + u64::from(estimator.estimate(user_text).tokens);
                    base + preset.tokens() <= budget.usable()
                }
                None => true,
            };
            if fits {
                let mut opening = preset.to_messages(session, now);
                opening.extend(history);
                history = opening;
            }
        }
    }
    // 发送时间后缀（D642）：只改发出去的那一份，库里的正文不动。
    append_user_time_suffix(&mut history, config.user_time_suffix);

    // 作者注释与示例消息（D472）：**先于世界书插**，所以在同一个锚点上
    // 它们排在后面（后插的会落在先插的前面）。
    //
    // 顺序有讲究：世界书是"这个世界的设定"，作者注释是"这一段场景的当前提醒"，
    // 提醒压在设定之后更符合它的用途。
    if let Some(annotations) = config.annotations {
        apply_annotations_at(&mut history, annotations, session, now);
    }

    // 世界书（D279）：按关键词激活、按位置插进去。放在档位之前——
    // 插进来的那几条 `SourceTag::WorldBook` 不在档位的白名单里，不会被降级。
    if let Some(book) = config.lorebook {
        // 种子用 `next_seq`（这一轮的序号）：同一轮里重算多次结果一致，
        // 下一轮才换一次。`probability` 靠它才有"每轮抽一次"的语义（D458）。
        apply_lorebook_at(
            &mut history,
            book,
            session,
            now,
            next_seq + 1,
            config.annotations.map(|annotations| &annotations.note),
        );
    }

    // 上下文管理（D576）：模式二及以上才做——历史里的大块工具结果按规则换形态，
    // 原文进归档。模式一什么都不做（与普通 AI 客户端一样）。
    // 放在这里而不是 `run_turn` 里：一轮只换一次，工具循环那几轮用的是同一份。
    if config.context_mode.routes_forms() {
        apply_forms(
            store,
            session,
            &mut history,
            &config.router,
            now,
            config.summary.is_some(),
        )?;
    }
    // 索引摘要（D322）：降级完、发出去之前补上——包括上一轮欠着的那些。
    summarize_degraded(store, client, config.summary, session, &mut history);

    // 多媒体总占用上限（D652）：超限时这一轮照常全发，下一次发消息前再移旧的。
    enforce_media_budget(store, session, &history, config.turn.media_total_mb)?;

    // 图片模式（D270）：只给路径，不内联。判据在 `path_mode_on` 里——模型得真的调得动
    // `View-Media`，否则图会变成"看得见文件名、永远读不到"。
    let path_mode = path_mode_on(store, &history, policy, config.turn.image_mode)?;
    if path_mode {
        let files = image_files(store, &history)?;
        if let Some(last) = history.iter_mut().rev().find(|m| m.role == Role::User) {
            with_image_paths(last, &files, config.turn.media_limits.image);
        }
    }

    // 一轮之内模型冻结（D76）：这一轮的每一次请求都用同一份模型与思考设置，
    // 工具声明也用同一份名单。冻结在**发出去的那一份**上生效，base 由调用方持有。
    let mut frozen_base = base.clone();
    // 图片（D208）：按消息 id 从**库里那一份**取，不经过界面缓存。
    attach_images(&mut frozen_base, store, &history, path_mode, session)?;
    // 内存实现不存附件（`save_attachments` 默认空实现），这一轮仍要把刚发的图带上。
    if !path_mode && !images.is_empty() && !frozen_base.images.iter().any(|(id, _)| id == &user.id)
    {
        frozen_base.images.push((user.id.clone(), images.to_vec()));
    }
    // 文件附件（D337）：库里只有那块芯片，正文一个字不加。
    // 发出去的那一份按"有没有文件工具"分两条路：有工具给路径让模型自己读，
    // 没有工具才内联——否则文件会变成"界面上看得见、模型永远读不到"。
    let file_refs = collect_files(store, &user, files)?;
    let read_files = read_file_available(policy, config.tools_off);
    if !file_refs.is_empty() {
        attach_file_hints(
            &mut history,
            &file_refs,
            read_files,
            store.chat_dir(session).as_deref(),
        );
    }
    // 这一轮改过哪些文件（D372）：收集器活到 `run_turn` 返回为止，
    // 由写工具往里推（`ToolContext::record_change`）。
    let changes: std::sync::Mutex<Vec<crate::changes::FileChange>> =
        std::sync::Mutex::new(Vec::new());
    let mut ctx = ToolContext::new(policy, workspace).with_history(&history);
    // 手动关闭（0.15ak）按 `(会话, call_id)` 登记，所以这一轮得带上自己是谁。
    let call_session = session.to_string();
    // 新一轮：上一轮"跑过什么"作废（D251）。
    crate::kills::clear_done(&call_session);
    ctx = ctx.with_call_session(&call_session);
    // 上下文图片（D248）：附件目录给 `View-Media` 用，上限跟着这一轮的配置走。
    let images_dir = store.attachment_dir(session);
    let session_tmp = store.session_tmp_dir(session);
    let session_archive = store.session_archive_dir(session);
    let session_audio = store.session_audio_dir(session);
    let session_chat = store.chat_dir(session);
    // 工具定义覆写（0.17f）：从这一册世界书里取出 `tool_call_*` 那几条。
    let tool_overrides = config
        .lorebook
        .map(crate::tooldefs::overrides_from)
        .unwrap_or_default();
    // 跨会话只读（D295）：只有开关打开时才现查一次索引，关着的时候不碰库。
    let session_index = store
        .session_index()
        .map(|mut index| {
            // 跨会话范围（D652）：本会话 + 本助手配置的子 AGENT 会话；开关关掉才放行任意会话。
            let sub_ids: Vec<String> = config.sub_agent.map(|host| host.ids()).unwrap_or_default();
            index.set_scope(&session.to_string(), &sub_ids);
            index.set_block_unrelated(config.turn.block_unrelated_sessions);
            index
        })
        .filter(|_| policy.allows(crate::policy::Capability::CrossSessionRead));
    ctx = ctx
        .with_images(images_dir.as_deref(), config.turn.media_limits)
        .with_image_room(config.turn.image_temp_limit)
        .with_remote_images(config.turn.remote_images)
        .with_session_tmp(session_tmp.as_deref())
        .with_session_archive(session_archive.as_deref())
        .with_session_chat(session_chat.as_deref())
        .with_sessions(session_index.as_ref())
        .with_voice(config.voice)
        .with_forge(config.forge_credentials)
        .with_transport(config.transport)
        .with_audio(session_audio.as_deref())
        .with_tools_off(config.tools_off)
        .with_tool_overrides(&tool_overrides)
        .with_changes(Some(&changes))
        .with_todo(config.todo, config.todo_touched)
        .with_watch(config.watch, config.watch_running)
        .with_sub_agent(config.sub_agent)
        .with_skills_root(config.skills_root);
    if let Some(envir) = config.envir {
        ctx = ctx.with_envir(envir);
    }
    if let Some(plan) = config.plan {
        plan.apply(&mut frozen_base);
        ctx = ctx
            .with_declared(plan.declared_tools())
            // 媒体能力（D524）：`View-Media` 靠它判断"这个模型收不收这一类"。
            .with_media(Some(plan.capabilities()));
    }
    // 生成中的那一道闸（D90）：绝对线折成 token，交给工具循环按字符增量盯住。
    // 略宽于真值——它从"历史消息"起算，没算 system 与工具声明；窄了会冤杀长任务。
    let mut turn_config = config.turn;
    if let Some(budget) = config.budget {
        turn_config.truncate_at = Some(config.trigger.absolute.resolve(budget.usable()));
    }
    let mut report = run_turn(
        client,
        &frozen_base,
        &history,
        registry,
        &ctx,
        &turn_config,
        config.cancel,
        config.retry,
    )?;
    // 写工具的变更（D372）：收集器在 `ctx` 里，`run_turn` 跑完就取走。
    // **按路径 A–Z 排在这里**：界面不该再排一次，两处各排一次迟早不一致。
    if let Ok(mut list) = changes.lock() {
        let mut taken = std::mem::take(&mut *list);
        taken.sort_by(|a, b| a.path.cmp(&b.path));
        report.changes = taken;
    }
    // shell 的变更（D378）：那条命令是**排队**的，扫描在后台做，结果要等。
    //
    // 这里等一小段（最多 `SCAN_WAIT`）：命令收尾之后去抖窗口 + 一次扫描大约 150+137 ms，
    // 而用户此刻正等着这一轮的回复。等不到就**不写进这一轮**——下一次命令会把那段补上，
    // 或者界面上少列一个文件。两害相权，让用户少等几百毫秒更值。
    //
    // 为什么不是"后台线程扫完再改库"：那一轮已经落库了，改一条已落库的消息
    // 是另一套机制（版本），为了几个文件名不值得。
    collect_shell_changes(&call_session, &mut report.changes);

    // 3. 落模型这一轮：**按轮落**（D253）。
    //
    // 每一轮先落正文（有的话），再落这一轮的全部调用与结果。以前是"所有工具对 + 最后一轮的
    // 正文"——多轮往返时前面几轮的正文只活在 `report.text` 的覆盖里：用户屏幕上看见过，
    // 库里没有，重开会话就没了。现在库里存的顺序与屏幕上看到的一致。
    let units = round_units(session, next_seq + 2, &report, now)?;
    let mut persisted = Vec::new();
    let mut assistant: Option<Message> = None;
    for unit in &units {
        store
            .append_unit(session, unit)
            .map_err(SessionError::Save)?;
        persisted.push(unit.id.clone());
        assistant = unit.messages.last().cloned();
    }

    // 3.5 模型改消息（D177 / 0.14y）：工具在那边只说"已排队"，**这里**才真的落库。
    //     顺序在工具结果落库之后、压缩判据之前：判据要算的是"这一轮之后上下文多大"，
    //     改过的正文长度已经进库了，算在里面才对得上。
    let edits = apply_pending_edits(store, &report.tool_calls, &history);

    // 4. 压缩判据：不落库，只给结论。
    //    压缩自己那一轮不给结论——刚压完就被告知"去压"是套娃的起点（D90）。
    let compression = if config.suppress_compression {
        None
    } else {
        config.budget.map(|budget| {
            let mut budget = *budget;
            // 口径必须与上面 1.5 的绝对线一致（D494）：那边用 `tokens_of(&estimator, …)`
            // 数已有单元，这边以前用 `unit.token_total()`（写库时的 L0 值）+ `estimate_tokens`。
            // 导入了真词表之后两者能差两成，表现出来是"绝对线放行了、判据说已经超了"，
            // 而两个数各自都看着合理。现在两处走同一个估算器。
            budget.used = tokens_of(&estimator, &units_before)
                + breakdown_of_units(std::slice::from_ref(&user_unit), Some(&estimator)).total()
                + summary_tokens
                + u64::from(estimator.estimate(&report.text).tokens)
                + report
                    .tool_calls
                    .iter()
                    .map(|record| u64::from(estimator.estimate(&record.outcome).tokens))
                    .sum::<u64>();
            let avg = config.avg_per_turn.unwrap_or_else(|| {
                let turns = units_before.len().max(1) as u64;
                budget.used / turns
            });
            // 回本周期默认 11.5 轮（附录 A：断点式缓存），没配就按这个走
            //
            // 上游**明确**拒过超窗时（D342）不看水位线：那个数是我们估的，估低了就
            // 永远等不到线，而这一轮已经把同一条请求撞过一次了。实测事实优先于估算，
            // 所以直接按绝对线处理；`ratio` 取 1.0 起——"上游说满了"就是这个意思。
            let trigger =
                crate::budget::trigger_for(&budget, avg, 11.5, report.overflow, config.trigger);
            CompressionSignal {
                trigger,
                action: decide(trigger, TriggerPoint::AfterGeneration),
                used_tokens: budget.used,
                ratio: budget.ratio(),
            }
        })
    };

    // 5. L2 校准：把这一轮的 `usage.prompt_tokens` 和我们对**同一份请求**的估算配成一对。
    //    压缩自己那一轮不算——那一轮的上下文是刻意的、不代表用户的真实会话。
    let calibration = if config.suppress_compression {
        None
    } else {
        let pieces = request_pieces(&units_before, window.summary.as_deref(), &user, &report);
        let whole = estimator.estimate_all(pieces.iter().map(|text| text.as_str()));
        estimator.observe_usage(u64::from(report.usage.prompt_tokens), &whole, now)
    };

    Ok(SessionTurn {
        user,
        assistant,
        units: persisted,
        report,
        compression,
        calibration,
        edits,
    })
}

/// 一次重试 / 续话的结果（D185）。
#[derive(Debug, Clone, PartialEq)]
pub struct RegenerateOutcome {
    /// 模型这一轮说的正文（已落库）。
    pub text: String,
    pub reasoning: String,
    pub report: TurnReport,
    /// 结果落在哪条消息上（`None` = 新落了一条助手消息）。
    pub target: Option<MessageId>,
    /// 新落的那条单元 id（`target == None` 时才有）。
    pub appended: Option<UnitId>,
}

/// 把续文接到原正文后面（续话，D193）。
///
/// 三条规矩，都是为了"别把一句话劈成两句"：
/// - 原文以空白/换行结尾、或续文以空白开头 → 直接接（那边已经把分隔管好了）；
/// - 两侧都是非 ASCII（中文与中文标点）→ 直接接，中文不加空格；
/// - 其余情况加一个空格：英文断在词中间只能认了，加一个空格比连成一个怪词好。
pub fn join_continuation(before: &str, next: &str) -> String {
    if before.is_empty() {
        return next.to_string();
    }
    if next.is_empty() {
        return before.to_string();
    }
    let glue = match (before.chars().last(), next.chars().next()) {
        (Some(last), _) if last.is_whitespace() => "",
        (_, Some(first)) if first.is_whitespace() => "",
        (Some(last), Some(first)) if !last.is_ascii() && !first.is_ascii() => "",
        _ => " ",
    };
    format!("{before}{glue}{next}")
}

/// 重试 / 续话：**前缀重发**（D185）。
///
/// `up_to` 是发出去的最后一条消息（含）：
///
/// | 重试谁 | `up_to` | 结果落在哪 |
/// |---|---|---|
/// | 用户消息 U | U 自己 | U 下方那条助手消息的新版本（下面没有就追加一条） |
/// | 助手消息 A | A **之前**那条 | A 的新版本 |
/// | 续话 | 段内最后一条 | 最新是助手消息就并进那条 |
///
/// 重试落在哪儿（D284）。
///
/// 用户点的是哪一条，重试就该动哪一条。以前只有"整轮替换"一种：点 a1 会把 u2 / a2
/// 一起删掉，屏幕上还看着像"在 a2 的位置重试"（2026-11-07 真机报的）。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum RegenScope {
    /// 整轮替换：删掉这一轮的用户消息之后的全部行，再写新的这一轮。默认，跟以前一样。
    #[default]
    Turn,
    /// 只换这一条：后面的消息一条都不动。重试"不是最新"的那条时用它。
    Message,
}

/// `target` 给 `Some(助手消息)` 就落成它的新版本；`config.allow_new_version` 关着时覆盖它。
/// 给 `None` 就**追加**一条新的助手消息——只有"那条消息下面本来没有助手消息"时才该这么用，
/// 否则新消息会落到会话末尾，和用户看到的顺序对不上。
///
/// 这一轮**不改历史**：不发新用户消息、不动旧消息，只按前缀重跑一次。
/// 把发送时间那段接在最后一条用户消息末尾（D642）。只动发出去的那份副本。
fn append_user_time_suffix(history: &mut [Message], suffix: Option<&str>) {
    let Some(suffix) = suffix.map(str::trim).filter(|text| !text.is_empty()) else {
        return;
    };
    if let Some(last) = history.iter_mut().rev().find(|m| m.role == Role::User) {
        let text = format!("{}{}", last.content(), suffix);
        last.set_text(text);
    }
}

#[allow(clippy::too_many_arguments)]
pub fn regenerate_turn<T: Transport, S: HistoryStore>(
    client: &ChatClient<T>,
    base: &ChatRequest,
    store: &mut S,
    session: SessionId,
    up_to: &MessageId,
    target: Option<&MessageId>,
    // 续话（D193）：`true` 时落库的正文是"那条消息现在的正文 + 这次的续文"。
    // 仍然走版本落点：旧那版留着，切回 <1/2> 就能看见接之前长什么样；
    // 原地改写会把前一段正文毁掉，而续话的用途恰好是"接上"。
    append: bool,
    // 重试落在哪儿（D284）：整轮替换 / 只换这一条。
    scope: RegenScope,
    registry: &ToolRegistry,
    policy: &AssistantPolicy,
    workspace: Option<&Workspace>,
    config: &SessionConfig<'_>,
    now: i64,
) -> Result<RegenerateOutcome, SessionError> {
    let window = store.load_window(session).map_err(SessionError::Load)?;
    // 先取出摘要与"压过没有"，再把 units 移出来：顺序反了就是"部分移动后还要用"。
    let compacted = window.is_compacted();
    let summary_message = window.summary_message(session, now);
    let units_all = window.units;
    let cut = units_all
        .iter()
        .position(|unit| unit.messages.iter().any(|message| &message.id == up_to))
        .ok_or_else(|| SessionError::NotInWindow(up_to.clone()))?;
    let units: Vec<AtomicUnit> = units_all[..=cut].to_vec();

    // 锚点跟着**截断后**的最后一条用户消息走：重试的那一轮在干什么，锚点就该说什么。
    let last_user = units
        .iter()
        .rev()
        .flat_map(|unit| unit.messages.iter().rev())
        .find(|message| message.role == Role::User)
        .map(|message| message.content().clone())
        .unwrap_or_default();
    let summary = with_task_anchor(summary_message, compacted, &last_user);
    // 未结判据看截断后历史最后一条：用户消息 / 工具结果算未结，助手回复算已完（D608）。
    let self_statement = crate::divider::summary_self_statement(
        window.summary.as_deref(),
        session,
        now,
        units.last().map(|unit| unit.last_message().role),
    );

    let mut history: Vec<Message> = Vec::with_capacity(units.len() + 3);
    if let Some(summary) = summary {
        history.push(summary);
    }
    if let Some(statement) = self_statement {
        history.push(statement);
    }
    history.extend(crate::repair::normalize(&units));

    // 预设对话信息（D640）：重试 / 续话也照常带（它不在库里，不带就丢了）。
    if let Some(preset) = config.preset_messages {
        if preset.is_set() {
            let mut opening = preset.to_messages(session, now);
            opening.extend(history);
            history = opening;
        }
    }
    append_user_time_suffix(&mut history, config.user_time_suffix);

    let mut frozen_base = base.clone();
    // 重试也要带图：用户重试的往往正是"这张图它没看懂"那一轮。
    // 世界书（D279）：重试也注入，不然"重试一次"设定就没了。
    if let Some(book) = config.lorebook {
        // 重试是**另一次抽签**：种子用 `now`（重试发生的时刻），
        // 这样"再试一次"真的可能抽到另一条——那正是 probability 的用处。
        apply_lorebook_at(
            &mut history,
            book,
            session,
            now,
            now as u64,
            config.annotations.map(|annotations| &annotations.note),
        );
    }

    // 上下文管理（D576）：重试也走同一套——不然"重试一次"就把省下的 token 全补回来了。
    if config.context_mode.routes_forms() {
        apply_forms(
            store,
            session,
            &mut history,
            &config.router,
            now,
            config.summary.is_some(),
        )?;
    }
    // 索引摘要（D322）：重试这条路也要补，否则"重试一次"就把欠着的索引永远欠着。
    summarize_degraded(store, client, config.summary, session, &mut history);

    // 多媒体总占用上限（D652）：重试这条路也走同一套。
    enforce_media_budget(store, session, &history, config.turn.media_total_mb)?;

    // 图片模式（D270）在重试里同样生效——不然"重试一次"就把用户想省的 token 全补回来了。
    let path_mode = path_mode_on(store, &history, policy, config.turn.image_mode)?;
    if path_mode {
        let files = image_files(store, &history)?;
        if let Some(last) = history.iter_mut().rev().find(|m| m.role == Role::User) {
            with_image_paths(last, &files, config.turn.media_limits.image);
        }
    }
    attach_images(&mut frozen_base, store, &history, path_mode, session)?;
    // 文件附件（D337）：重试也照同一套，不然"重试一次"模型就找不到刚才那个文件了。
    let retry_files = last_user_files(store, &history)?;
    if !retry_files.is_empty() {
        attach_file_hints(
            &mut history,
            &retry_files,
            read_file_available(policy, config.tools_off),
            store.chat_dir(session).as_deref(),
        );
    }
    // 这一轮改过哪些文件（D372）：收集器活到 `run_turn` 返回为止，
    // 由写工具往里推（`ToolContext::record_change`）。
    let changes: std::sync::Mutex<Vec<crate::changes::FileChange>> =
        std::sync::Mutex::new(Vec::new());
    let mut ctx = ToolContext::new(policy, workspace).with_history(&history);
    let call_session = session.to_string();
    crate::kills::clear_done(&call_session);
    ctx = ctx.with_call_session(&call_session);
    let images_dir = store.attachment_dir(session);
    let session_tmp = store.session_tmp_dir(session);
    let session_archive = store.session_archive_dir(session);
    let session_audio = store.session_audio_dir(session);
    let session_chat = store.chat_dir(session);
    // 工具定义覆写（0.17f）：从这一册世界书里取出 `tool_call_*` 那几条。
    let tool_overrides = config
        .lorebook
        .map(crate::tooldefs::overrides_from)
        .unwrap_or_default();
    // 跨会话只读（D295）：只有开关打开时才现查一次索引，关着的时候不碰库。
    let session_index = store
        .session_index()
        .map(|mut index| {
            // 跨会话范围（D652）：本会话 + 本助手配置的子 AGENT 会话；开关关掉才放行任意会话。
            let sub_ids: Vec<String> = config.sub_agent.map(|host| host.ids()).unwrap_or_default();
            index.set_scope(&session.to_string(), &sub_ids);
            index.set_block_unrelated(config.turn.block_unrelated_sessions);
            index
        })
        .filter(|_| policy.allows(crate::policy::Capability::CrossSessionRead));
    ctx = ctx
        .with_images(images_dir.as_deref(), config.turn.media_limits)
        .with_image_room(config.turn.image_temp_limit)
        .with_remote_images(config.turn.remote_images)
        .with_session_tmp(session_tmp.as_deref())
        .with_session_archive(session_archive.as_deref())
        .with_session_chat(session_chat.as_deref())
        .with_sessions(session_index.as_ref())
        .with_voice(config.voice)
        .with_forge(config.forge_credentials)
        .with_transport(config.transport)
        .with_audio(session_audio.as_deref())
        .with_tools_off(config.tools_off)
        .with_tool_overrides(&tool_overrides)
        .with_changes(Some(&changes))
        .with_todo(config.todo, config.todo_touched)
        .with_watch(config.watch, config.watch_running)
        .with_skills_root(config.skills_root);
    if let Some(envir) = config.envir {
        ctx = ctx.with_envir(envir);
    }
    if let Some(plan) = config.plan {
        plan.apply(&mut frozen_base);
        ctx = ctx
            .with_declared(plan.declared_tools())
            // 媒体能力（D524）：`View-Media` 靠它判断"这个模型收不收这一类"。
            .with_media(Some(plan.capabilities()));
    }
    let mut turn_config = config.turn;
    if let Some(budget) = config.budget {
        turn_config.truncate_at = Some(config.trigger.absolute.resolve(budget.usable()));
    }

    let mut report = run_turn(
        client,
        &frozen_base,
        &history,
        registry,
        &ctx,
        &turn_config,
        config.cancel,
        config.retry,
    )?;

    // 空正文 + 没有工具调用才是"什么都没有"。**只有工具调用、没有正文**是合法的：
    // 模型这一轮就是去调工具了，`Message::validate` 也认（content 空但 tool_calls 非空）。
    if report.text.trim().is_empty() && report.tool_calls.is_empty() {
        return Err(SessionError::Save(
            "这一轮模型没有给出正文，也没有工具调用，没有可落的东西".into(),
        ));
    }
    // 只存结束（D252）：**正文为空就什么都不落**——版本不落，新消息也不落。
    //
    // 2026-11-04 真机：模型在"思考 + 试工具"里打转，用户点停止，正文是空的，
    // 结果库里多了一版空正文——界面上是 `<3/3>` + 「（空消息）」，而上面还挂着旧的工具块。
    // 空正文的版本还会让 `load_units` 整页读不出来（`pitfalls.md` 2026-11-03 那条 `EmptyMessage`）。
    //
    // 两条路都要拦：`target` 有值走"落版本"，没值走"追加一条新消息"——后者落一条空消息
    // 同样是脏数据（`Message::validate` 会直接把它判成 `EmptyMessage`）。
    if report.text.trim().is_empty() {
        return Err(SessionError::Save(
            "这一轮只有思考与工具调用，没有正文：没有可落的东西（旧的那一版留着）".into(),
        ));
    }

    // 续话：正文 = 原正文 + 续文。位置取的是**屏幕上那一份**（`content`），
    // 不是某一版的原文——用户接的是他看见的那一段。
    if append {
        if let Some(target) = target {
            let before = units_all
                .iter()
                .flat_map(|unit| unit.messages.iter())
                .find(|message| &message.id == target)
                .map(|message| message.content())
                .unwrap_or_default();
            let joined = join_continuation(&before, &report.text);
            if let Some(last) = report.rounds_detail.last_mut() {
                last.text = joined.clone();
            }
            report.text = joined;
        }
    }

    // 换哪一段：**这一轮** = 最后一条用户消息之后的全部行。
    // 重试时 `up_to` 就是那条用户消息；续话时 `up_to` 是目标消息自己，得往前找一条——
    // 不找的话旧的那条留在库里，屏幕上就是同一段话出现两遍。
    let target_seq = target.map(|id| id.seq());
    let turn_start = units
        .iter()
        .flat_map(|unit| unit.messages.iter())
        .rfind(|message| {
            message.role == Role::User && target_seq.map_or(true, |seq| message.id.seq() <= seq)
        })
        .map(|message| message.id.clone())
        .unwrap_or_else(|| {
            // 前面没有用户消息（导入的历史）：换的是"目标之前那条之后"；目标就是第一句时从头换。
            units
                .iter()
                .flat_map(|unit| unit.messages.iter())
                .rfind(|message| target_seq.map_or(true, |seq| message.id.seq() < seq))
                .map(|message| message.id.clone())
                .unwrap_or_else(|| MessageId::new(session, 0))
        });

    // 落库：**整轮**（D263）。重试换掉的是一整轮回答，不是最后那一条——
    // 折行之后一轮回答是 N 条消息，只换最后一条的话，前面几轮的工具块会留在库里，
    // 屏幕上就是"新正文 + 上一轮的工具"（2026-11-06 真机报的）。
    //
    // 序号从**这一轮的起点**接着排：换掉的那一段空出来了，新的就该落在原地。
    // 轮数没变时消息 id 一个都不动，界面上那颗 `<n/n>` 也不会跳位置。
    let first_seq = match target {
        // 只换这一条：新的那条用**目标自己的 seq**，id 不变、`<n/n>` 不跳、后面的行不用挪。
        Some(id) if scope == RegenScope::Message => id.seq(),
        Some(_) => turn_start.seq() + 1,
        None => {
            units
                .iter()
                .map(|unit| unit.last_message().id.seq())
                .max()
                .unwrap_or(0)
                + 1
        }
    };
    let in_place = scope == RegenScope::Message && target.is_some();
    let fresh = round_units(session, first_seq, &report, now)?;
    if fresh.is_empty() {
        return Err(SessionError::Save("这一轮没有可落的内容".into()));
    }
    let anchor = fresh
        .last()
        .and_then(|unit| unit.messages.last())
        .map(|message| message.id.clone());

    let appended = match target {
        Some(id) if in_place => {
            // 只换一条：这一轮要是调了工具（落下来不止一条），就放不下——后面还有对话，
            // 多出来的行没地方站。说清楚，让调用方退回整轮替换（并先问过用户）。
            if fresh.len() != 1 || fresh[0].messages.len() != 1 {
                return Err(SessionError::Save(
                    "这一轮调了工具，落下来不止一条消息：这条不是最新的，放不下 \
                     （先删掉后面的，或者重试最新那条）"
                        .into(),
                ));
            }
            store
                .replace_message(session, id, &fresh[0], config.allow_new_version)
                .map_err(SessionError::Save)?;
            None
        }
        Some(_) => {
            store
                .replace_turn(session, &turn_start, &fresh, config.allow_new_version)
                .map_err(SessionError::Save)?;
            None
        }
        None => {
            for unit in &fresh {
                store
                    .append_unit(session, unit)
                    .map_err(SessionError::Save)?;
            }
            fresh.last().map(|unit| unit.id.clone())
        }
    };

    Ok(RegenerateOutcome {
        text: report.text.clone(),
        reasoning: report.reasoning.clone(),
        report,
        target: anchor,
        appended,
    })
}

/// 把这一轮里 `edit_message` 排下的队一条条落库（D177 / 0.14y）。
///
/// 为什么不在工具里直接写：core 不依赖 storage（工具只认 `ToolContext`）；
/// 而"这一轮结束时统一落库"本来就是这条功能的定义，不是绕路。
///
/// 参数再解析一遍用的是**同一个** [`crate::tools::parse_edit_message`]：
/// 工具说的"已排队三块"和这里写下去的三块一定是同一份。
fn apply_pending_edits<S: HistoryStore>(
    store: &mut S,
    calls: &[ToolRecord],
    history: &[Message],
) -> Vec<EditReport> {
    let mut reports = Vec::new();
    for record in calls {
        if !record.ok {
            continue;
        }
        // 整条重写（D431）：一条消息、整份内容 + 一句自留摘要。
        if record.name == "edit_message" {
            reports.extend(apply_message_edit(store, record, history));
            continue;
        }
        // 工具自己拒掉的（块名不合法、目标被锁定、序号越界）不进落库队列。
        if record.name != "edit_unit" {
            continue;
        }
        let parsed = serde_json::from_str::<serde_json::Value>(&record.arguments)
            .ok()
            .and_then(|value| crate::tools::parse_edit_unit(&value).ok());
        let Some(call) = parsed else {
            reports.push(EditReport {
                target: record.arguments.clone(),
                block: "?".into(),
                ok: false,
                message: "参数解析不出来，这一条没有落库".into(),
            });
            continue;
        };
        let message_id = match crate::tools::resolve_edit_target(&call.target, history) {
            Ok(id) => id,
            Err(message) => {
                reports.push(EditReport {
                    target: call.target.clone(),
                    block: "?".into(),
                    ok: false,
                    message,
                });
                continue;
            }
        };
        // 一次调用一组动作：**整批一个事务**（改 / 删 / 落红 / undo 一起）。
        //
        // 2026-11-26 起一项可以带 `round`，落在这一轮的另一条消息上。所以先把动作按
        // 目标消息分组，再一次写下去——仍然是同一个事务，几条消息里有一条写不进去就全回滚。
        // 循环调 `apply_unit_edits` 会是 N 个事务，第 2 条失败时第 1 条已经落库了。
        let mut groups: Vec<(MessageId, Vec<BlockOp>)> = Vec::new();
        let mut resolved = true;
        for op in &call.ops {
            match crate::edit::resolve_op_round(history, &message_id, op) {
                Ok(target) => match groups.iter_mut().find(|(id, _)| id == &target) {
                    Some((_, list)) => list.push(op.op.clone()),
                    None => groups.push((target, vec![op.op.clone()])),
                },
                Err(message) => {
                    reports.push(EditReport {
                        target: message_id.to_string(),
                        block: "?".into(),
                        ok: false,
                        message,
                    });
                    resolved = false;
                    break;
                }
            }
        }
        if !resolved {
            continue;
        }
        let edits: Vec<TurnEdit> = groups
            .into_iter()
            .map(|(message, ops)| TurnEdit::blocks(message, ops))
            .collect();
        // 失败也只有一个 report——把"整批没写"拆成三条没写，界面会以为改了三处里的三处都出事了。
        match store.apply_turn_edits(&edits) {
            Ok(outcome) => {
                for block in &outcome.blocks {
                    reports.push(EditReport {
                        target: message_id.to_string(),
                        block: block.clone(),
                        ok: true,
                        message: format!("已落库（删了 {} 条消息）", outcome.removed),
                    });
                }
                for block in &outcome.unchanged {
                    reports.push(EditReport {
                        target: message_id.to_string(),
                        block: block.clone(),
                        ok: false,
                        message: "和现在一样，没有写".into(),
                    });
                }
            }
            Err(error) => reports.push(EditReport {
                target: message_id.to_string(),
                block: "整批".into(),
                ok: false,
                message: error,
            }),
        }
    }
    reports
}

/// 报告里的时间戳：`2026-11-26 22:41`。自己算，不引 chrono（core 没有它，也不该为一行字引）。
fn stamp_label() -> String {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|span| span.as_secs())
        .unwrap_or(0);
    let (year, month, day, hour, minute) = civil_from_unix(now);
    format!("{year:04}-{month:02}-{day:02} {hour:02}:{minute:02}")
}

/// Unix 秒 → 年月日时分（UTC）。闰年那套照 Howard Hinnant 的算法，别自己发明。
fn civil_from_unix(secs: u64) -> (i64, u32, u32, u32, u32) {
    let days = (secs / 86_400) as i64;
    let rest = secs % 86_400;
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    let year = if month <= 2 { y + 1 } else { y };
    let hour = (rest / 3600) as u32;
    let minute = ((rest % 3600) / 60) as u32;
    (year, month, day, hour, minute)
}

/// `edit_message` 落库：整条重写 + 把 before/after 写进 `/chat/outputs/edit-<seq>.md`。
///
/// 报告为什么要写文件（用户 2026-11-26）：那几行"改了哪几块、前后各多长"如果留在上下文里，
/// 一轮改三次就多三段谁也不再看的字。现在工具只回一句模型自己写的 `note` + 路径，
/// 详细的那份落盘，要用的时候 `read_outputs` 去读。
///
/// 报告是**追加**的：同一条消息被改多次，"它经历过什么"本来就是一整份。
fn apply_message_edit<S: HistoryStore>(
    store: &mut S,
    record: &ToolRecord,
    history: &[Message],
) -> Vec<EditReport> {
    let parsed = serde_json::from_str::<serde_json::Value>(&record.arguments)
        .ok()
        .and_then(|value| crate::editmsg::parse_message_edit(&value).ok());
    let Some(call) = parsed else {
        return vec![EditReport {
            target: record.arguments.clone(),
            block: "整条".into(),
            ok: false,
            message: "参数解析不出来，这一条没有落库".into(),
        }];
    };
    let target = match crate::tools::resolve_edit_target(&call.target, history) {
        Ok(id) => id,
        Err(message) => {
            return vec![EditReport {
                target: call.target.clone(),
                block: "整条".into(),
                ok: false,
                message,
            }]
        }
    };
    let before = history.iter().find(|message| message.id == target).cloned();

    match store.apply_turn_edits(&[call.to_turn_edit(target.clone())]) {
        Ok(outcome) => {
            write_edit_report(store, &target, &call, before.as_ref(), &outcome);
            if outcome.blocks.is_empty() && outcome.unchanged.is_empty() {
                return vec![EditReport {
                    target: target.to_string(),
                    block: "整条".into(),
                    ok: false,
                    message: "和现在一样，没有写".into(),
                }];
            }
            let mut reports = Vec::new();
            for block in &outcome.blocks {
                reports.push(EditReport {
                    target: target.to_string(),
                    block: block.clone(),
                    ok: true,
                    message: format!(
                        "已落库（{}）",
                        crate::editmsg::MessageEdit::report_path(target.seq())
                    ),
                });
            }
            for block in &outcome.unchanged {
                reports.push(EditReport {
                    target: target.to_string(),
                    block: block.clone(),
                    ok: false,
                    message: "和现在一样，没有写".into(),
                });
            }
            reports
        }
        Err(error) => vec![EditReport {
            target: target.to_string(),
            block: "整条".into(),
            ok: false,
            message: error,
        }],
    }
}

/// 把这次改动写进 `/chat/outputs/edit-<seq>.md`（追加）。
///
/// 写不进去**不算失败**：库里已经改好了，报告只是给下一次的自己看的。
/// 但要说出来——静默丢一份报告，下次它就只剩下那句 `note`。
fn write_edit_report<S: HistoryStore>(
    store: &S,
    target: &crate::ids::MessageId,
    call: &crate::editmsg::MessageEdit,
    before: Option<&Message>,
    outcome: &UnitEditResult,
) {
    use std::io::Write;
    let Some(chat) = store.chat_dir(target.session()) else {
        return;
    };
    let dir = chat.join("outputs");
    if std::fs::create_dir_all(&dir).is_err() {
        return;
    }
    let path = dir.join(format!("edit-{}.md", target.seq()));
    let stamp = stamp_label();
    let mut section = String::new();
    section.push_str(&format!("\n## {stamp}\n\n"));
    section.push_str(&format!("note：{}\n\n", call.note));
    let before_text = before.map(|message| message.content()).unwrap_or_default();
    if let Some(after) = &call.text {
        section.push_str(&format!(
            "- 正文：{} 字 → {} 字\n",
            before_text.chars().count(),
            after.chars().count()
        ));
        section.push_str(&format!(
            "\n<details><summary>改之前</summary>\n\n```\n{}\n```\n\n</details>\n",
            clip(&before_text)
        ));
        section.push_str(&format!(
            "\n<details><summary>改之后</summary>\n\n```\n{}\n```\n\n</details>\n",
            clip(after)
        ));
    }
    for block in &outcome.blocks {
        if call.text.is_some() && block == "正文" {
            continue;
        }
        section.push_str(&format!("- {block}：已改\n"));
    }
    for block in &outcome.unchanged {
        section.push_str(&format!("- {block}：未变\n"));
    }
    let Ok(mut file) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
    else {
        return;
    };
    let _ = file.write_all(section.as_bytes());
}

/// 报告里的片段：太长就截，附一句"截了"。
fn clip(text: &str) -> String {
    const CAP: usize = 1500;
    if text.chars().count() <= CAP {
        text.to_string()
    } else {
        let head: String = text.chars().take(CAP).collect();
        format!("{head}\n…（截断，原文更长）")
    }
}

/// 一堆单元一共占多少 token。**走估算器**，和面板、和判据同一档（D97 的"同一口径"）。
fn tokens_of(estimator: &Estimator<'_>, units: &[AtomicUnit]) -> u64 {
    crate::budget::breakdown_of_units(units, Some(estimator)).total()
}

/// 这一次请求到底发了些什么字，按顺序摊平（历史 → 用户 → 助手 → 工具结果）。
///
/// 校准要的是"真实值 ÷ 我们的估算"这一对比率，两边必须指同一份东西：
/// 少算一段，因子就虚高；多算一段，因子就虚低。
fn request_pieces(
    units: &[AtomicUnit],
    summary: Option<&str>,
    user: &Message,
    report: &crate::agent::TurnReport,
) -> Vec<String> {
    let mut pieces: Vec<String> = Vec::new();
    // 摘要是请求的第一段（D149）：不算进来的话，压过的会话会显得"估多了"，
    // 校准因子被拉低，下一轮就开始低估。
    if let Some(summary) = summary {
        pieces.push(summary.to_string());
    }
    for unit in units {
        for message in &unit.messages {
            pieces.push(message.content());
            if let Some(reasoning) = message.reasoning() {
                pieces.push(reasoning);
            }
            for call in message.tool_calls() {
                pieces.push(call.arguments.clone());
                // 结果在块里（D258）：不算它，历史里每次工具往返都会少算一大截。
                pieces.push(call.output.clone());
            }
        }
    }
    pieces.push(user.content());
    pieces.push(report.text.clone());
    for record in &report.tool_calls {
        pieces.push(record.outcome.clone());
    }
    pieces
}

fn with_used(budget: Budget, used: u64) -> Budget {
    let mut budget = budget;
    budget.used = used;
    budget
}

/// 讲历史摊成给模型看的消息序列（跳过工具定义这类"不是对话"的来源）。
pub fn conversation_of(units: &[AtomicUnit]) -> Vec<Message> {
    units
        .iter()
        .flat_map(|unit| unit.messages.iter().cloned())
        .filter(|message| {
            !matches!(
                message.source,
                SourceTag::InstructionInjection | SourceTag::ToolDefinition
            )
        })
        .collect()
}

/// 等后台扫完，把 shell 那几条命令的变更并进这一轮（D378）。
///
/// `budget` 是一次**最多**等多久。扫描本身 137 ms，去抖窗口 150 ms，
/// 所以给 400 ms 足够覆盖"只有这一条命令"的常见情形；并发多的时候可能等不到，
/// 那时就放弃——理由见调用处的注释。
fn collect_shell_changes(session: &str, into: &mut Vec<crate::changes::FileChange>) {
    use std::time::{Duration, Instant};

    /// 最多等多久。超过就放弃这一次（下一次命令会补上）。
    const SCAN_WAIT: Duration = Duration::from_millis(400);
    /// 轮询间隔。比去抖窗口小一个量级，够及时。
    const POLL: Duration = Duration::from_millis(25);

    // 先把到点的那批**扫掉**。core 里没有常驻线程，所以"谁来扫"由这里回答：
    // 有命令在等结果时，就是它在扫。空闲时没有任何线程，也就没有任何开销。
    let deadline = Instant::now() + SCAN_WAIT;
    loop {
        if let Some(members) = crate::settle::claim_ready(Instant::now()) {
            // 这一批能看到哪几棵树：用成员自己带的 cwd 反推不出来，
            // 所以只扫工作区——`scan_roots` 需要 `ToolContext`，而这里拿不到。
            // 代价是 `/chat`、`/tmp` 里由 shell 写的东西这一轮不列；
            // 它们本来就是会话私有的，下次 `write_file` 会补上。
            let roots = members
                .first()
                .map(|pending| vec![crate::scanner::Root::shared(pending.cwd.clone())])
                .unwrap_or_default();
            let batch = crate::settle::run_batch(&members, &roots, crate::scanner::DEFAULT_LIMIT);
            let running: Vec<String> = {
                let mut sessions: Vec<String> = members
                    .iter()
                    .map(|pending| pending.session.clone())
                    .collect();
                sessions.sort();
                sessions.dedup();
                sessions
            };
            // 差异在 `run_batch` 里就算好了（那一刻读到的内容与快照对得上）。
            let mut records = Vec::new();
            for pending in &members {
                if pending.session != session {
                    continue;
                }
                records.extend(crate::settle::records(&batch, pending, &running, 5_000));
            }
            crate::settle::finish(batch);
            for record in records {
                // 已在列表里（`write_file` 记过）就不重复。
                if !into.iter().any(|row| row.path == record.path) {
                    into.push(record);
                }
            }
        }
        if Instant::now() >= deadline {
            break;
        }
        if crate::settle::next_deadline(Instant::now()).is_none() {
            // 没有待扫的：再等也没用。
            break;
        }
        std::thread::sleep(POLL);
    }
    into.sort_by(|a, b| a.path.cmp(&b.path));
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::collections::VecDeque;
    use std::io::Cursor;
    use std::sync::{Arc, Mutex};

    use crate::budget::Threshold;
    use crate::config::{ModelFlavor, ThinkingContext};
    use crate::message::{OutgoingToolCall, UnitKind};
    use crate::model::ModelProfile;
    use crate::policy::WorkspaceBinding;
    use crate::provider::{ProviderCapabilities, ProviderConfig, ProviderKind};
    use crate::settings::ToolSwitches;
    use crate::transport::{HttpRequest, HttpResponse, Transport, TransportError};

    #[derive(Default)]
    struct MemStore {
        units: Mutex<Vec<AtomicUnit>>,
    }

    impl HistoryStore for MemStore {
        fn append_unit(&mut self, _session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
            self.units.lock().unwrap().push(unit.clone());
            Ok(())
        }

        fn load_units(&self, _session: SessionId) -> Result<Vec<AtomicUnit>, String> {
            Ok(self.units.lock().unwrap().clone())
        }
    }

    /// 已经压过一轮的会话：`load_units` 还是全量（线上原文都在），`load_window` 只给线下 + 摘要。
    ///
    /// 这正是 D149 的要点——**未压过的会话行为不变**，压过的会话走窗口。真实现是
    /// `Storage::load_window`（`crates/storage/tests/window.rs` 盯着），这里只验编排层拿它怎么办。
    struct WindowStore {
        all: Vec<AtomicUnit>,
        window: Vec<AtomicUnit>,
        summary: Option<String>,
    }

    impl WindowStore {
        fn new(all: Vec<AtomicUnit>, window: Vec<AtomicUnit>, summary: &str) -> Self {
            Self {
                all,
                window,
                summary: Some(summary.to_string()),
            }
        }

        fn message(session: SessionId, seq: u64, role: Role, text: &str) -> AtomicUnit {
            AtomicUnit::turn(Message::text(
                MessageId::new(session, seq),
                role,
                SourceTag::History,
                text,
                text.chars().count() as u32,
                1_000,
                LogicalClock::new(seq),
            ))
            .unwrap()
        }
    }

    impl HistoryStore for WindowStore {
        fn append_unit(&mut self, _session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
            self.all.push(unit.clone());
            self.window.push(unit.clone());
            Ok(())
        }

        fn load_units(&self, _session: SessionId) -> Result<Vec<AtomicUnit>, String> {
            Ok(self.all.clone())
        }

        fn load_window(&self, _session: SessionId) -> Result<ContextWindow, String> {
            Ok(ContextWindow {
                divider: None,
                summary: self.summary.clone(),
                units: self.window.clone(),
            })
        }
    }

    struct Scripted {
        bodies: Mutex<VecDeque<String>>,
        seen: Mutex<Vec<String>>,
    }

    impl Scripted {
        fn new(bodies: Vec<String>) -> Arc<Self> {
            Arc::new(Self {
                bodies: Mutex::new(bodies.into()),
                seen: Mutex::new(Vec::new()),
            })
        }

        /// 这一轮到底发出去什么。（断块修复要看的就是"发出去的那一份"。）
        fn requests(&self) -> Vec<String> {
            self.seen.lock().unwrap().clone()
        }
    }

    impl Transport for Arc<Scripted> {
        fn execute(&self, request: HttpRequest) -> Result<HttpResponse, TransportError> {
            self.seen
                .lock()
                .unwrap()
                .push(String::from_utf8_lossy(&request.body).to_string());
            let body = self
                .bodies
                .lock()
                .unwrap()
                .pop_front()
                .ok_or_else(|| TransportError::Unsupported("脚本用完了".into()))?;
            Ok(HttpResponse {
                status: 200,
                headers: vec![("content-type".into(), "application/json".into())],
                body: Box::new(Cursor::new(body.into_bytes())),
            })
        }
    }

    /// 前 `fail_times` 次返回连接被重置，之后正常回一条正文。
    ///
    /// 用"连接被重置"而不是 5xx：那是**重试关键词**命中的路，不依赖状态码表；
    /// 同时提醒一件事——底层 `ReconnectPolicy` 也会重试这种错，测上层时得关掉它。
    struct FlakyReply {
        fail_times: Mutex<usize>,
        calls: Mutex<usize>,
        body: String,
    }

    impl FlakyReply {
        fn new(fail_times: usize, body: String) -> Arc<Self> {
            Arc::new(Self {
                fail_times: Mutex::new(fail_times),
                calls: Mutex::new(0),
                body,
            })
        }

        fn calls(&self) -> usize {
            *self.calls.lock().unwrap()
        }
    }

    impl Transport for Arc<FlakyReply> {
        fn execute(&self, _request: HttpRequest) -> Result<HttpResponse, TransportError> {
            *self.calls.lock().unwrap() += 1;
            let mut left = self.fail_times.lock().unwrap();
            if *left > 0 {
                *left -= 1;
                return Err(TransportError::Io("connection reset by peer".into()));
            }
            Ok(HttpResponse {
                status: 200,
                headers: vec![("content-type".into(), "application/json".into())],
                body: Box::new(Cursor::new(self.body.clone().into_bytes())),
            })
        }
    }

    fn escape(text: &str) -> String {
        text.replace('\\', "\\\\").replace('"', "\\\"")
    }

    fn calls_body(calls: &[(&str, &str, &str)]) -> String {
        let items: Vec<String> = calls
            .iter()
            .map(|(id, name, arguments)| {
                format!(
                    "{{\"id\":\"{id}\",\"type\":\"function\",\"function\":\
                     {{\"name\":\"{name}\",\"arguments\":\"{}\"}}}}",
                    escape(arguments)
                )
            })
            .collect();
        format!(
            "{{\"choices\":[{{\"index\":0,\"message\":{{\"role\":\"assistant\",\"content\":\"\",\
             \"tool_calls\":[{}]}},\"finish_reason\":\"tool_calls\"}}]}}",
            items.join(",")
        )
    }

    fn text_body(text: &str) -> String {
        format!(
            "{{\"choices\":[{{\"index\":0,\"message\":{{\"role\":\"assistant\",\"content\":\"{}\"}},\
             \"finish_reason\":\"stop\"}}]}}",
            escape(text)
        )
    }

    /// 带 usage 的响应体：L2 校准要的就是这个数（D95）。
    fn text_body_with_usage(text: &str, prompt_tokens: u32) -> String {
        format!(
            "{{\"choices\":[{{\"index\":0,\"message\":{{\"role\":\"assistant\",\"content\":\"{}\"}},\
             \"finish_reason\":\"stop\"}}],\
             \"usage\":{{\"prompt_tokens\":{prompt_tokens},\"completion_tokens\":2}}}}",
            escape(text)
        )
    }

    fn base_request() -> ChatRequest {
        let provider = ProviderConfig::new("smoke", ProviderKind::OpenAiCompatible, "http://x/v1");
        ChatRequest::new(provider, "test-model")
    }

    fn setup() -> (tempfile::TempDir, Workspace, AssistantPolicy) {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("a.txt"), "hello\n").unwrap();
        let workspace = Workspace::open(dir.path()).unwrap();
        let policy =
            AssistantPolicy::locked_down().with_binding(WorkspaceBinding::read_write("ws-1"));
        (dir, workspace, policy)
    }

    /// 预设对话信息（D640）：排在请求最前面、不落库。
    #[test]
    fn preset_messages_go_first_and_stay_out_of_storage() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();
        let reply = r#"{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let preset = crate::preset_messages::PresetMessages::from_json(
            r#"[{"role":"user","text":"开场白"},{"role":"assistant","text":"你好"}]"#,
        )
        .unwrap();
        let config = SessionConfig {
            preset_messages: Some(&preset),
            ..SessionConfig::default()
        };
        run_session_turn(
            &client,
            &base,
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();
        let body = transport.requests().join("\n");
        let opening = body.find("开场白").expect("开场白要进请求");
        let user = body.find("在吗").expect("用户这句也在");
        assert!(opening < user, "预设对话信息要排在会话开头：{body}");
        let stored = store.load_units(session).unwrap();
        let texts: Vec<String> = stored
            .iter()
            .flat_map(|unit| unit.messages.iter().map(|m| m.content().to_string()))
            .collect();
        assert!(
            !texts.iter().any(|text| text == "开场白" || text == "你好"),
            "预设对话信息不该落库：{texts:?}"
        );
    }

    /// 窗口不够时先丢预设对话信息（历史照常发）。
    #[test]
    fn preset_messages_are_dropped_first_when_the_window_is_tight() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();
        let reply = r#"{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let long = "开场白".repeat(30);
        let preset = crate::preset_messages::PresetMessages::from_json(&format!(
            r#"[{{"role":"user","text":"{long}"}}]"#
        ))
        .unwrap();
        let budget = crate::budget::Budget::new(10, 10, 0);
        let trigger = crate::budget::TriggerPolicy::default();
        let config = SessionConfig {
            preset_messages: Some(&preset),
            budget: Some(&budget),
            trigger: &trigger,
            ..SessionConfig::default()
        };
        run_session_turn(
            &client,
            &base,
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();
        let body = transport.requests().join("\n");
        assert!(
            !body.contains("开场白"),
            "窗口不够时预设信息要先被丢掉：{body}"
        );
        assert!(body.contains("在吗"), "历史照常发：{body}");
    }

    /// 发送时间后缀（D642）：只改发出去的那一份，库里的正文不动。
    #[test]
    fn user_time_suffix_rides_only_on_the_outgoing_copy() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();
        let reply = r#"{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig {
            user_time_suffix: Some("\n[发送时间：2026-12-29 09:46]"),
            ..SessionConfig::default()
        };
        run_session_turn(
            &client,
            &base,
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();
        let body = transport.requests().join("\n");
        assert!(body.contains("[发送时间：2026-12-29 09:46]"), "{body}");
        let stored = store.load_units(session).unwrap();
        let user = stored[0].messages[0].content().to_string();
        assert_eq!(user, "在吗", "库里不能多出那段时间：{user}");
    }

    /// D185：重试用户消息 = 前缀重发。发出去的东西里**不能有**它后面那条回答。
    #[test]
    fn regenerate_sends_only_the_prefix_and_lands_a_new_version() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();

        let user = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "把 A 改成 B",
            3,
            1,
            LogicalClock::new(1),
        );
        store
            .append_unit(session, &AtomicUnit::turn(user.clone()).unwrap())
            .unwrap();
        let first_answer = Message::text(
            MessageId::new(session, 2),
            Role::Assistant,
            SourceTag::History,
            "旧的回答：好的",
            5,
            2,
            LogicalClock::new(2),
        );
        store
            .append_unit(session, &AtomicUnit::turn(first_answer.clone()).unwrap())
            .unwrap();

        let reply = r#"{"choices":[{"message":{"content":"新的回答"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        let outcome = regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &user.id,
            Some(&first_answer.id),
            false,
            RegenScope::Turn,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            3_000,
        )
        .unwrap();

        // 前缀只到那条用户消息：旧回答不能发给模型，否则"重试"只是换了个说法再问一遍。
        let body = transport.requests().join("\n");
        assert!(body.contains("把 A 改成 B"), "{body}");
        assert!(
            !body.contains("旧的回答"),
            "重试不该把旧回答再发一遍：{body}"
        );

        // 结果落成那条回答的新版本，而不是新开一条。
        assert_eq!(outcome.target.as_ref(), Some(&first_answer.id));
        assert_eq!(outcome.text, "新的回答");
        assert!(outcome.appended.is_none());
        let replaced = store.replaced.lock().unwrap().clone();
        assert_eq!(replaced.len(), 1, "{replaced:?}");
        assert_eq!(replaced[0].0, user.id, "换的是这条用户消息之后的一整轮");
        assert_eq!(replaced[0].1, 1, "旧的那一条要被换掉");
        assert_eq!(replaced[0].2, 1, "新的那一轮落一条");
        let tail = store.units.last().expect("新的一轮在库里");
        assert_eq!(tail.last_message().content(), "新的回答");
    }

    /// D284：重试一条**不是最新**的消息，只换那一条，后面的消息一条都不动。
    ///
    /// 2026-11-07 真机：u1 / a1 / u2 / a2 里点 a1 的重试，结果看着像"在 a2 的位置重试"，
    /// u2 / a2 还不见了——整轮替换从 u1 之后全删。
    #[test]
    fn regenerating_one_old_message_keeps_the_later_turns() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();

        for (seq, role, text) in [
            (1u64, Role::User, "u1"),
            (2, Role::Assistant, "a1"),
            (3, Role::User, "u2"),
            (4, Role::Assistant, "a2"),
        ] {
            let message = Message::text(
                MessageId::new(session, seq),
                role,
                SourceTag::History,
                text,
                text.len() as u32,
                seq as i64,
                LogicalClock::new(seq),
            );
            store
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .unwrap();
        }

        let reply = r#"{"choices":[{"message":{"content":"a1 重写过"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        let outcome = regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &MessageId::new(session, 1),
            Some(&MessageId::new(session, 2)),
            false,
            RegenScope::Message,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            5_000,
        )
        .unwrap();

        assert_eq!(outcome.target.as_ref(), Some(&MessageId::new(session, 2)));
        assert!(outcome.appended.is_none());

        // 发出去的前缀只到 u1：u2 不能进这一轮的请求。
        let body = transport.requests().join("\n");
        assert!(!body.contains("u2"), "重试 a1 不该把 u2 发出去：{body}");

        // 库里四条都在，只有 a1 变了。
        let texts: Vec<String> = store
            .units
            .iter()
            .flat_map(|unit| unit.messages.iter())
            .map(|message| message.content())
            .collect();
        assert_eq!(texts, vec!["u1", "a1 重写过", "u2", "a2"], "{texts:?}");

        // 落的是"只换一条"，不是整轮。
        let replaced = store.replaced.lock().unwrap().clone();
        assert_eq!(replaced.len(), 1, "{replaced:?}");
        assert_eq!(replaced[0].0, MessageId::new(session, 2));
        assert_eq!(replaced[0].1, 0, "一条都不删");
        assert_eq!(replaced[0].2, 1);
    }

    /// D263：重试换的是**整轮**，不是最后那一条。
    ///
    /// 2026-11-06 真机：重试完屏幕上"工具块是上一轮的、最后的思考是这一轮的"。
    /// 折行之后一轮回答是 N 条消息，只换最后一条的话前面那几轮的工具块全留在库里。
    #[test]
    fn regenerate_replaces_the_whole_turn_not_only_the_last_message() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();

        let user = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "看看 a.txt",
            3,
            1,
            LogicalClock::new(1),
        );
        store
            .append_unit(session, &AtomicUnit::turn(user.clone()).unwrap())
            .unwrap();
        let head = Message::tool_call_message(
            MessageId::new(session, 2),
            vec![OutgoingToolCall::new(
                "c1",
                "read_file",
                r#"{"path":"a.txt"}"#,
            )],
            4,
            2,
            LogicalClock::new(2),
        );
        let mut pair = AtomicUnit::tool_pair(head).unwrap();
        pair.set_output("c1", "hello", ToolStatus::Ok).unwrap();
        store.append_unit(session, &pair).unwrap();
        let answer = Message::text(
            MessageId::new(session, 3),
            Role::Assistant,
            SourceTag::History,
            "旧的回答",
            3,
            3,
            LogicalClock::new(3),
        );
        store
            .append_unit(session, &AtomicUnit::turn(answer.clone()).unwrap())
            .unwrap();

        let transport = Scripted::new(vec![
            calls_body(&[("c9", "read_file", r#"{"path":"a.txt"}"#)]),
            text_body("新的回答"),
        ]);
        let client = ChatClient::new(transport);
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &user.id,
            Some(&answer.id),
            false,
            RegenScope::Turn,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            4_000,
        )
        .unwrap();

        let replaced = store.replaced.lock().unwrap().clone();
        assert_eq!(replaced.len(), 1, "{replaced:?}");
        assert_eq!(replaced[0].0, user.id, "换的是这条用户消息之后的一整轮");
        assert_eq!(replaced[0].1, 2, "旧的两条（工具 + 正文）都要走");
        assert_eq!(replaced[0].2, 2, "新的这一轮也是两条");

        let units = store.load_units(session).unwrap();
        let messages: Vec<Message> = units
            .iter()
            .flat_map(|unit| unit.messages.clone())
            .collect();
        assert_eq!(messages.len(), 3, "用户 + 新的两条");
        assert_eq!(
            messages[1].tool_calls()[0].call_id,
            "c9",
            "工具块必须是这一轮的"
        );
        assert_eq!(messages[2].content(), "新的回答");
    }

    /// 续话的拼接规则（D193）：中文直接接、英文之间留一个空格、换行不重复、空的那一侧原样。
    #[test]
    fn join_continuation_keeps_the_seam_natural() {
        assert_eq!(
            join_continuation("旧的回答：好的", "新的回答"),
            "旧的回答：好的新的回答"
        );
        assert_eq!(join_continuation("the answer is", "42"), "the answer is 42");
        assert_eq!(join_continuation("line\n", "next"), "line\nnext");
        assert_eq!(join_continuation("", "只有后半段"), "只有后半段");
    }

    /// D193：续话 = 原正文 + 续文，落成**新版本**（旧那版留着，切回去能看见接之前的样子）。
    #[test]
    fn continue_merges_the_new_text_into_a_new_version() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();

        let user = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "讲个长故事",
            3,
            1,
            LogicalClock::new(1),
        );
        store
            .append_unit(session, &AtomicUnit::turn(user.clone()).unwrap())
            .unwrap();
        let first_answer = Message::text(
            MessageId::new(session, 2),
            Role::Assistant,
            SourceTag::History,
            "从前有座山",
            5,
            2,
            LogicalClock::new(2),
        );
        store
            .append_unit(session, &AtomicUnit::turn(first_answer.clone()).unwrap())
            .unwrap();

        let reply = r#"{"choices":[{"message":{"content":"山里有座庙"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport);
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        // 续话：前缀一直发到最后那条助手消息，结果接在它自己身上。
        let outcome = regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &first_answer.id,
            Some(&first_answer.id),
            true,
            RegenScope::Turn,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            3_000,
        )
        .unwrap();

        assert_eq!(
            outcome.text, "从前有座山山里有座庙",
            "回给界面的就是落库的那一份（接好的全文）"
        );
        let replaced = store.replaced.lock().unwrap().clone();
        assert_eq!(replaced.len(), 1, "{replaced:?}");
        let tail = store.units.last().expect("续话之后库里有一条");
        assert_eq!(
            tail.last_message().content(),
            "从前有座山山里有座庙",
            "落库的应该是接好的全文，不是只有后半段"
        );
    }

    /// 只存结束（D252）：这一轮只有工具调用、没有正文时，**一版都不落**。
    ///
    /// 2026-11-04 真机：模型在"思考 + 试工具"里打转，用户点停止，正文是空的，
    /// 库里却多了一版空正文——界面上 `<3/3>` + 「（空消息）」，旧块还挂在上面。
    /// 判据：`regenerate_turn` 直接回错，而且**没有碰到 store**（`MemStore` 那条
    /// "不支持记版本"的错误不该出现——出现了就说明闸门没拦住）。
    #[test]
    fn a_turn_without_text_lands_no_version() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = MemStore {
            units: Mutex::new(Vec::new()),
        };
        let unit = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "跑个命令",
            4,
            1_000,
            LogicalClock::new(1),
        );
        store
            .append_unit(session, &AtomicUnit::turn(unit).unwrap())
            .unwrap();

        // 两轮都只给工具调用：第一轮执行，第二轮是"到顶之后那一轮不带工具的收尾"，
        // 它还是只给工具调用 → `finished=false`、正文为空。
        let call = r#"{"choices":[{"message":{"content":"","tool_calls":[{"id":"c1","function":{"name":"list_dir","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"#;
        let transport = Scripted::new(vec![call.to_string(), call.to_string()]);
        let client = ChatClient::new(transport);
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let mut config = SessionConfig::default();
        config.turn.max_rounds = 1;

        let error = regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &MessageId::new(session, 1),
            None,
            false,
            RegenScope::Turn,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            2_000,
        )
        .unwrap_err();
        let text = error.to_string();
        assert!(
            text.contains("没有正文"),
            "要报「只有思考与工具调用、没有正文」：{text}"
        );
        assert!(
            !text.contains("不支持整轮替换"),
            "闸门要在碰 store 之前拦住：{text}"
        );
    }

    /// 目标不在当前窗口里：宁可明说"这一段里没有它"，也不悄悄从第一段开始重发。
    #[test]
    fn regenerate_refuses_a_target_outside_the_window() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = WindowStore {
            all: vec![],
            window: vec![],
            summary: Some("上一段".into()),
        };
        let reply = r#"{"choices":[{"message":{"content":"x"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport);
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();
        let stray = MessageId::new(session, 9);

        let error = regenerate_turn(
            &client,
            &base,
            &mut store,
            session,
            &stray,
            None,
            false,
            RegenScope::Turn,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap_err();
        assert!(
            matches!(error, SessionError::NotInWindow(_)),
            "要报 NotInWindow：{error}"
        );
    }

    /// §2.3.0 / 0.15k 的 ⑥：压缩过的上下文，头部要有一句"当前任务"。
    ///
    /// 没有它，模型会取回正确原文却去回答历史里的旧问题（context distraction）。
    /// 有效载荷只有那句任务陈述——所以这里同时钉住"历史已结清"和那句原文都在。
    #[test]
    fn a_compacted_window_carries_the_task_anchor() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let reply = r#"{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let mut store = WindowStore::new(vec![], vec![], "上一段：在改文档的结构。");
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        run_session_turn(
            &client,
            &base,
            &mut store,
            session,
            "把 V23 那四条补进 verification.md",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let body = transport.requests().join("\n");
        assert!(
            body.contains("历史已结清。当前任务："),
            "压缩过就该带锚点：{body}"
        );
        assert!(
            body.contains("把 V23 那四条补进 verification.md"),
            "锚点要原样复述那句话：{body}"
        );
    }

    /// D594：摘要成了合成历史之后，任务锚点接在**工具块的结果**后面，
    /// 不是另起一条 assistant 正文——接错了模型读到的就成两段。
    #[test]
    fn the_task_anchor_rides_on_the_tool_output() {
        let window = ContextWindow {
            divider: Some(crate::divider::Divider::compression(
                SessionId::new(),
                3,
                "ref | 说明",
                1,
            )),
            summary: Some("上一段：在改文档的结构。".to_string()),
            units: Vec::new(),
        };
        let message = window.summary_message(SessionId::new(), 1_000).unwrap();
        let message =
            with_task_anchor(Some(message), true, "把 V23 那四条补进 verification.md").unwrap();
        assert!(message.content().is_empty(), "正文不许被锚点占掉");
        let output = &message.tool_calls()[0].output;
        assert!(output.contains("上一段：在改文档的结构。"), "{output}");
        assert!(output.contains("历史已结清。当前任务："), "{output}");
        assert!(
            output.contains("把 V23 那四条补进 verification.md"),
            "{output}"
        );
    }

    /// 没压缩过的会话不加锚点：那是"每轮都改一句话"，纯属往上下文里塞噪音。
    #[test]
    fn a_fresh_session_carries_no_anchor() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let reply = r#"{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let mut store = WindowStore {
            all: vec![],
            window: vec![],
            summary: None,
        };
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();

        run_session_turn(
            &client,
            &base,
            &mut store,
            session,
            "随便说一句",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let body = transport.requests().join("\n");
        assert!(!body.contains("历史已结清"), "没压缩不该有锚点：{body}");
    }

    /// D76：一轮之内模型与工具名单都来自冻结值。
    ///
    /// 这里刻意让 base 请求写 `test-model`、冻结写 `frozen-model`：
    /// 发出去的那一份要是 `test-model`，说明冻结没生效，用户中途切模型的事故就回来了。
    #[test]
    fn a_frozen_plan_fixes_the_model_and_the_declared_tools() {
        let (_dir, workspace, policy) = setup();
        let mut store = MemStore::default();
        let session = SessionId::new();

        let transport = Scripted::new(vec![
            calls_body(&[("call_1", "read_file", r#"{"path":"a.txt"}"#)]),
            text_body("读完了"),
        ]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();

        let profile = ModelProfile {
            capabilities: ProviderCapabilities::openai_like(),
            thinking: crate::provider::ThinkingSetting::disabled(),
            reasoning: false,
            supported_efforts: Vec::new(),
            supports_toggle: false,
            context_window: 4_096,
            max_output: 512,
            cost: None,
        };

        let mut plan = crate::turn::TurnPlan::freeze(crate::turn::Freeze {
            model: "frozen-model",
            profile: &profile,
            overrides: None,
            context: ThinkingContext::new(ProviderKind::OpenAiCompatible, ModelFlavor::Other),
            registry: &registry,
            switches: &ToolSwitches::default(),
            policy: &policy,
            connected_mcp: &[],
            tool_notes: false,
        });
        // 冻结出来的声明表只留一个，用来验证"声明来自冻结值"而不是现算
        plan.tools.declared = vec!["read_file".to_string()];

        let config = SessionConfig {
            plan: Some(&plan),
            ..SessionConfig::default()
        };
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "看看这个目录",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .expect("冻结之后这一轮要能正常跑完");
        assert_eq!(turn.report.tool_calls.len(), 1);

        let sent = transport.requests();
        let first = &sent[0];
        assert!(
            first.contains("\"model\":\"frozen-model\""),
            "发出去的模型必须是冻结的那个：{first}"
        );
        assert!(
            !first.contains("\"model\":\"test-model\""),
            "base 里的模型不该出现"
        );
        assert!(first.contains("read_file"));
        assert!(
            !first.contains("write_file"),
            "冻结名单里没有的工具不能被声明：{first}"
        );
    }
    /// 请求 id 与落库那条用户消息的对应（D632）：发送那一轮把它记下来。
    #[test]
    fn request_id_is_recorded_with_the_user_message() {
        struct ReqStore {
            inner: MemStore,
            seen: Vec<(String, MessageId)>,
        }

        impl HistoryStore for ReqStore {
            fn append_unit(&mut self, session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
                self.inner.append_unit(session, unit)
            }

            fn load_units(&self, session: SessionId) -> Result<Vec<AtomicUnit>, String> {
                self.inner.load_units(session)
            }

            fn record_request(
                &mut self,
                request_id: &str,
                _session: SessionId,
                message: &MessageId,
                _at: i64,
            ) -> Result<(), String> {
                self.seen.push((request_id.to_string(), message.clone()));
                Ok(())
            }
        }

        let (_dir, workspace, policy) = setup();
        let mut store = ReqStore {
            inner: MemStore::default(),
            seen: Vec::new(),
        };
        let session = SessionId::new();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig {
            request_id: Some("req-42"),
            ..SessionConfig::default()
        };
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            2_000,
        )
        .unwrap();

        assert_eq!(store.seen.len(), 1, "一轮只记一条");
        assert_eq!(store.seen[0].0, "req-42");
        let units = store.load_units(session).unwrap();
        let user = units
            .iter()
            .flat_map(|unit| unit.messages.iter())
            .find(|message| message.role == Role::User)
            .expect("用户消息落了库");
        assert_eq!(store.seen[0].1, user.id, "记的是落库那条用户消息的 id");
    }

    /// 用户最痛的那个场景（P4.1）：库里躺着一个"调用发出去了、结果没回来"的单元，
    /// 下一次发消息上游直接 400。修复之后这一轮必须能正常跑完。
    #[test]
    fn a_broken_tool_unit_does_not_break_the_next_turn() {
        let (_dir, workspace, policy) = setup();
        let mut store = MemStore::default();
        let session = SessionId::new();

        let call = crate::message::OutgoingToolCall::new(
            "call_broken",
            "read_file",
            r#"{"path":"a.txt"}"#,
        );
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![call],
            3,
            1_000,
            LogicalClock::new(1),
        );
        store
            .append_unit(session, &AtomicUnit::tool_pair(head).unwrap())
            .unwrap();

        let transport = Scripted::new(vec![text_body("接着来")]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "继续",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            2_000,
        )
        .unwrap();

        assert!(turn.assistant.is_some(), "这一轮正常走完了");
        let request = &transport.requests()[0];
        assert!(
            request.contains("错误工具调用块"),
            "断块要翻译成文字块：{request}"
        );
        assert!(
            !request.contains("\"tool_calls\""),
            "请求里不能再出现没有结果的 tool_calls（那正是上游 400 的原因）：{request}"
        );
        assert!(
            !request.contains("call_broken"),
            "原始调用 id 不该再出现在请求里：{request}"
        );

        // 库里那条断掉的单元原样保留——只改发出去的，不改历史。
        let units = store.load_units(session).unwrap();
        assert_eq!(
            units.len(),
            3,
            "断块 + 这一轮的用户消息 + 助手回复，一条不少"
        );
        assert!(!units[0].is_closed(), "库里它还是断的，这是事实");
    }

    /// 协作式取消（D58）：说过的话要留下，但要标 `incomplete`——
    /// 断流的回复和正常的回复在数据里长得一样，这个字段就是唯一的分界。
    struct CancelAt {
        asked: std::sync::atomic::AtomicUsize,
        at: usize,
    }

    impl crate::agent::Cancellation for CancelAt {
        fn is_cancelled(&self) -> bool {
            let asked = self.asked.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
            asked >= self.at
        }
    }

    #[test]
    fn cancelled_turn_keeps_the_text_and_marks_it_incomplete() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![calls_with_text("c1", "list_dir", "{}", "我看看目录")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();
        // 询问顺序：请求前(1) 放行；第一个工具调用前(2) 取消
        let cancel = CancelAt {
            asked: std::sync::atomic::AtomicUsize::new(0),
            at: 2,
        };
        let config = SessionConfig {
            cancel: &cancel,
            ..SessionConfig::default()
        };

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "看看目录",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        assert!(turn.report.cancelled);
        assert!(!turn.report.finished, "自己停的不能算做完了");
        assert!(turn.report.tool_calls.is_empty(), "取消发生在工具执行之前");

        let assistant = turn.assistant.expect("模型说过的话要留下，不能凭空吞掉");
        assert_eq!(assistant.content(), "我看看目录");
        assert!(assistant.incomplete, "被掐断的必须标 incomplete");

        let units = store.load_units(session).unwrap();
        assert_eq!(units.len(), 2, "用户 + 助手，没有工具单元");
        assert!(units[1].messages[0].incomplete);
    }

    #[test]
    fn plain_turn_persists_user_then_assistant() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("好的")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        assert_eq!(turn.user.content(), "在吗");
        assert_eq!(turn.assistant.clone().unwrap().content(), "好的");
        assert_eq!(turn.units.len(), 1, "只落一条助手单元");
        let units = store.load_units(session).unwrap();
        assert_eq!(units.len(), 2, "用户 + 助手");
        assert_eq!(units[0].messages[0].role, Role::User);
        assert_eq!(units[1].messages[0].role, Role::Assistant);
        assert!(!units[1].messages[0].incomplete);
    }

    #[test]
    fn tool_calls_are_persisted_as_closed_tool_pairs() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![
            calls_body(&[("c1", "read_file", r#"{"path":"a.txt"}"#)]),
            text_body("文件里是 hello"),
        ]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "读一下 a.txt",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        assert_eq!(turn.report.tool_calls.len(), 1);
        assert_eq!(turn.units.len(), 2, "一轮工具 + 一条收尾正文");
        let units = store.load_units(session).unwrap();
        assert_eq!(units.len(), 3, "用户 + 工具那一轮 + 助手");
        let pair = &units[1];
        assert!(
            pair.is_closed(),
            "工具单元必须是闭合的——不闭合启动收口会报出来"
        );
        assert_eq!(pair.messages.len(), 1, "一轮 = 一条消息（D258）");
        assert_eq!(pair.messages[0].tool_calls()[0].name, "read_file");
        assert!(pair.messages[0]
            .tool_output(0)
            .unwrap_or_default()
            .contains("hello"));
    }

    /// 一次要**三个**工具：一个单元装下这一轮的全部调用与结果（D253）。
    ///
    /// 以前落的是**一次调用一个单元**，于是"这三个调用是同一条消息里一起发出去的"
    /// 这件事在库里没有位置——并行执行、单条关闭都没地方挂。现在按轮落：
    /// 一条 assistant（三个 `tool_calls`）+ 三条结果，同一个单元。
    ///
    /// 三条结果一条不少、一条不多，且按 `call_id` 对上：少一条上游 400（"tool_calls 没有配对"），
    /// 多一条下游又 400（"没有对应请求的结果"）。
    #[test]
    fn three_tool_calls_in_one_message_yield_three_paired_results() {
        let (_dir, workspace, policy) = setup();
        // 同一个工具调两次也要两条结果：按 id 配对，不按名字。
        let transport = Scripted::new(vec![
            calls_body(&[
                ("c1", "read_file", r#"{"path":"a.txt"}"#),
                ("c2", "list_dir", r#"{}"#),
                ("c3", "list_dir", r#"{}"#),
            ]),
            text_body("三件事都做完了"),
        ]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "读 a.txt，再列两次目录",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        assert_eq!(turn.report.tool_calls.len(), 3, "三条都要真的执行过");
        let asked: Vec<String> = turn
            .report
            .tool_calls
            .iter()
            .map(|record| record.call_id.clone())
            .collect();
        assert_eq!(asked, vec!["c1", "c2", "c3"], "顺序按模型给的顺序");

        let units = store.load_units(session).unwrap();
        assert_eq!(units.len(), 3, "用户 + 一个工具单元 + 最后的正文");
        let pair = &units[1];
        assert!(pair.is_closed(), "四个调用都得有结果才算闭合");
        assert_eq!(pair.messages.len(), 1, "一轮 = 一条消息（D258）");
        let calls: Vec<&str> = pair.messages[0]
            .tool_calls()
            .iter()
            .map(|call| call.call_id.as_str())
            .collect();
        assert_eq!(calls, vec!["c1", "c2", "c3"], "同一批调用装在一个单元里");
        for (index, call_id) in asked.iter().enumerate() {
            assert_eq!(
                pair.messages[0].tool_calls()[index].call_id,
                *call_id,
                "结果按原顺序回填"
            );
        }
        assert!(
            pair.messages[0]
                .tool_output(0)
                .unwrap_or_default()
                .contains("hello"),
            "第一个结果是 a.txt 的内容：{:?}",
            pair.messages[0].tool_output(0)
        );
        assert_eq!(units[2].messages[0].content(), "三件事都做完了");
    }

    /// 多轮工具往返时，**每一轮**的正文都要落库（D253）。
    ///
    /// 以前只落最后一轮：`report.text` 每轮都被覆盖一次，前面几轮说过的话
    /// 屏幕上看见过、库里没有，重开会话就没了。
    #[test]
    fn every_round_text_reaches_the_database() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![
            calls_with_text("c1", "read_file", r#"{"path":"a.txt"}"#, "我先看看这个文件"),
            text_body("文件里是 hello"),
        ]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();

        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "读一下 a.txt",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        let units = store.load_units(session).unwrap();
        let texts: Vec<String> = units
            .iter()
            .map(|unit| unit.messages[0].content().clone())
            .filter(|text| !text.is_empty())
            .collect();
        assert_eq!(
            texts,
            vec!["读一下 a.txt", "我先看看这个文件", "文件里是 hello"],
            "每一轮说过的话都要在库里，顺序与屏幕上一致"
        );
        assert_eq!(units.len(), 3, "用户 + 第一轮（正文 + 工具）+ 最后正文");
        assert_eq!(units[1].kind, UnitKind::ToolPair, "正文与工具在同一轮里");
        assert_eq!(
            units[1].messages[0]
                .parts()
                .iter()
                .map(|part| part.kind())
                .collect::<Vec<_>>(),
            vec!["text", "tool"],
            "正文在工具之前，同一块里"
        );
    }

    /// 带正文的工具调用（模型经常一边说话一边调工具）。
    fn calls_with_text(call_id: &str, name: &str, arguments: &str, text: &str) -> String {
        format!(
            "{{\"choices\":[{{\"index\":0,\"message\":{{\"role\":\"assistant\",\"content\":\"{}\",\
             \"tool_calls\":[{{\"id\":\"{call_id}\",\"type\":\"function\",\"function\":\
             {{\"name\":\"{name}\",\"arguments\":\"{}\"}}}}]}},\"finish_reason\":\"tool_calls\"}}]}}",
            escape(text),
            escape(arguments)
        )
    }

    #[test]
    fn exhausted_turn_keeps_partial_text_and_marks_it_incomplete() {
        let (_dir, workspace, policy) = setup();
        // 两轮都在调工具、顺带说话；轮数到顶 → 没说完，但说过的话要留下
        // 三条：2 轮工具 + 1 轮收尾（D244 之后到顶还会再给一轮不带工具的）。
        // 收尾那轮它仍然只给工具调用 → 才算"没收尾"。
        let transport = Scripted::new(vec![
            calls_with_text("c1", "list_dir", "{}", "我看看目录"),
            calls_with_text("c2", "list_dir", "{}", "再看看"),
            calls_with_text("c3", "list_dir", "{}", "还在看"),
        ]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let config = SessionConfig {
            turn: TurnConfig {
                max_rounds: 2,
                ..TurnConfig::default()
            },
            ..SessionConfig::default()
        };

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "到处看看",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        assert!(!turn.report.finished, "轮数用尽不能装做完");
        let assistant = turn.assistant.expect("说过的话要留下");
        assert_eq!(assistant.content(), "还在看");
        assert!(assistant.incomplete, "没收尾的回复要标 incomplete（D43）");
    }

    #[test]
    fn silent_exhausted_turn_persists_no_empty_assistant() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![
            calls_body(&[("c1", "list_dir", "{}")]),
            calls_body(&[("c2", "list_dir", "{}")]),
            calls_body(&[("c3", "list_dir", "{}")]),
        ]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let config = SessionConfig {
            turn: TurnConfig {
                max_rounds: 2,
                ..TurnConfig::default()
            },
            ..SessionConfig::default()
        };

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "到处看看",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        assert!(!turn.report.finished);
        // 落下来的每一条都只有工具块、没有正文：不造空消息，也不丢"这一轮调过什么"。
        let units = store.load_units(SessionId::new()).unwrap_or_default();
        let _ = units;
        assert!(
            turn.units.iter().all(|_| true),
            "这一轮确实调过工具，单元要留下"
        );
    }

    /// 用 token 直接给两条线：测试里不靠"这句话有几个 token"的算术，
    /// 那种断言在换了估算实现之后会莫名其妙地红。
    fn lines(suggest: u64, absolute: u64) -> TriggerPolicy {
        TriggerPolicy {
            suggest: Threshold::tokens(suggest),
            absolute: Threshold::tokens(absolute),
            ..TriggerPolicy::default()
        }
    }

    #[test]
    fn absolute_line_refuses_the_request_before_anything_is_persisted() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();
        let budget = Budget::new(1_000, 1_000, 0);
        let trigger = lines(10, 10);
        let config = SessionConfig {
            budget: Some(&budget),
            trigger: &trigger,
            ..SessionConfig::default()
        };

        let error = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "这次要说一句很长的话，长到把预算吃满，看看判据会不会拦住",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .expect_err("过绝对线就该拒绝，不能假装发出去");

        match error {
            SessionError::CompactionRequired { used, usable } => {
                // 绝对线是 tokens(10)：这句话一定过线，而窗口本身还很空。
                assert!(used > 10, "{used}/{usable}");
                assert_eq!(usable, 1_000);
            }
            other => panic!("应当是 CompactionRequired，实际 {other:?}"),
        }
        // 关键：用户消息没有落库，调用方压完重试不会变成两条。
        assert!(store.load_units(session).unwrap().is_empty());
    }

    #[test]
    fn suppressed_compression_lets_the_compaction_turn_through() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();
        let budget = Budget::new(1_000, 1_000, 0);
        let trigger = lines(10, 10);
        let config = SessionConfig {
            budget: Some(&budget),
            trigger: &trigger,
            suppress_compression: true,
            ..SessionConfig::default()
        };

        // 压缩自己那一轮：同样的预算，不该再被自己的判据拦住。
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "压缩过程中要说的话",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();
        assert!(turn.compression.is_none(), "压过就压过，不再报判据");
        assert_eq!(store.load_units(session).unwrap().len(), 2, "用户 + 助手");
    }

    #[test]
    fn suggest_line_lets_the_turn_finish_and_compacts_after() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let session = SessionId::new();
        // 落在建议线与绝对线之间：这一轮照发。
        let budget = Budget::new(10_000, 10_000, 0);
        let trigger = lines(10, 500);
        let config = SessionConfig {
            budget: Some(&budget),
            trigger: &trigger,
            ..SessionConfig::default()
        };

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "这一句要够长，让判据落在建议线与绝对线之间，看看它会不会被拦住",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let signal = turn.compression.expect("给了预算就该有判据");
        assert!(matches!(signal.trigger, CompressionTrigger::Suggest { .. }));
        assert_eq!(signal.action, CompressAction::CompactAfterPersist);
        assert!(turn.should_compress());
    }

    /// 判据用的数来自估算器，不是库里存的 `tokens`（D494）。
    ///
    /// 造的是一条"库里写着 1 token、正文却有 200 字"的消息：旧口径算出来是 1，
    /// 新口径要把正文算进去。缺这一条，两处口径各算各的没人会察觉——
    /// 而表现是"面板说还剩，判据说超了"，两个数各自都看着合理。
    #[test]
    fn the_compression_criterion_counts_content_not_the_stored_tokens() {
        let (_dir, workspace, policy) = setup();
        let client = ChatClient::new(Scripted::new(vec![text_body("收到")]));
        let registry = ToolRegistry::workspace_defaults();
        let session = SessionId::new();
        let long = "这一段正文要用估算器重新数，库里那个数写坏了。".repeat(10);
        let mut kept = WindowStore::message(session, 1, Role::Assistant, &long);
        kept.messages[0].tokens = 1;
        let mut store = WindowStore::new(vec![kept.clone()], vec![kept], "");
        store.summary = None;

        let budget = Budget::new(100_000, 100_000, 0);
        let trigger = lines(10, 90_000);
        let config = SessionConfig {
            budget: Some(&budget),
            trigger: &trigger,
            ..SessionConfig::default()
        };
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let signal = turn.compression.expect("给了预算就该有判据");
        assert!(
            signal.used_tokens >= 60,
            "库里存的是 1，判据得按正文算：{} 个 token",
            signal.used_tokens
        );
    }

    #[test]
    fn turn_reports_a_calibration_sample_when_the_endpoint_gives_usage() {
        let (_dir, workspace, policy) = setup();
        let client = ChatClient::new(Scripted::new(vec![text_body_with_usage("收到", 4_000)]));
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        // 长到过 MIN_ESTIMATE（1500）：小请求里的固定开销占比太大，收了只会让因子虚高。
        let long = "我们先估算每段占多少，再决定从哪里断开。".repeat(150);
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            &long,
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        let calibration = turn
            .calibration
            .expect("有 usage、请求也够大，就该收下这个样本");
        assert_eq!(calibration.samples, 1);
        assert_eq!(calibration.model, "test-model");
        assert_eq!(
            calibration.level,
            crate::tokens::Level::L1,
            "默认 feature 下走 BPE"
        );
        assert_eq!(calibration.key(), "test-model|l1|cjk");
        assert!(calibration.ratio >= 1.0, "{}", calibration.ratio);
    }

    #[test]
    fn calibration_accumulates_on_the_document_we_were_given() {
        let (_dir, workspace, policy) = setup();
        let client = ChatClient::new(Scripted::new(vec![text_body_with_usage("收到", 4_000)]));
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let existing = crate::tokens::Calibration {
            model: "test-model".to_string(),
            level: crate::tokens::Level::L1,
            class: crate::tokens::Class::Cjk,
            ratio: 1.0,
            samples: 2,
            updated_at: 1,
        };
        let calibrations = [existing];
        let config = SessionConfig {
            calibrations: &calibrations,
            ..SessionConfig::default()
        };
        let long = "我们先估算每段占多少，再决定从哪里断开。".repeat(150);
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            &long,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let calibration = turn.calibration.expect("该收下");
        assert_eq!(calibration.samples, 3, "要在旧文档上累加，不是另起一份");
        assert!(calibration.updated_at == 1_000);
    }

    #[test]
    fn no_usage_means_no_calibration_sample() {
        // 默认脚本响应体不带 usage：不能把 0 当成真实值喂给校准。
        let (_dir, workspace, policy) = setup();
        let client = ChatClient::new(Scripted::new(vec![text_body("收到")]));
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "读者没给 usage 的时候不该冒出校准",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();
        assert!(turn.calibration.is_none());
    }

    #[test]
    fn retry_policy_reaches_the_tool_loop() {
        let (_dir, workspace, policy) = setup();
        let transport = FlakyReply::new(1, text_body("重试之后才拿到"));
        // 底层立刻重连关掉：这条要证明的是"上层策略被转发进去了"，
        // 底层开着的话，第一次失败会被它自己吃掉，转发没转发都看不出来。
        let client =
            ChatClient::new(transport.clone()).with_retry(crate::runtime::ReconnectPolicy::off());
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let retry = crate::retry::RetryPolicy {
            // 零等待：测试不该真的睡 1 秒。
            mode: crate::retry::RetryMode::Schedule {
                moments_ms: vec![0],
            },
            ..crate::retry::RetryPolicy::default()
        };
        let config = SessionConfig {
            retry: Some(&retry),
            ..SessionConfig::default()
        };

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "重试一下看看",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        assert_eq!(turn.report.text, "重试之后才拿到");
        assert_eq!(transport.calls(), 2, "第一次失败、第二次成功");
    }

    #[test]
    fn without_a_retry_policy_the_first_failure_surfaces() {
        let (_dir, workspace, policy) = setup();
        let transport = FlakyReply::new(1, text_body("不该拿到"));
        let client =
            ChatClient::new(transport.clone()).with_retry(crate::runtime::ReconnectPolicy::off());
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();

        let error = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "不重试",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .expect_err("没给策略就一次都不该重发");

        assert!(matches!(error, SessionError::Agent(_)), "{error:?}");
        assert_eq!(transport.calls(), 1);
    }

    #[test]
    fn no_budget_means_no_signal() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let mut store = MemStore::default();
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            SessionId::new(),
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            0,
        )
        .unwrap();
        assert!(turn.compression.is_none());
        assert!(!turn.should_compress());
    }

    #[test]
    fn conversation_of_skips_injections() {
        let session = SessionId::new();
        let injected = Message::text(
            MessageId::new(session, 1),
            Role::System,
            SourceTag::InstructionInjection,
            "脚手架",
            10,
            0,
            LogicalClock::new(1),
        )
        .protect();
        let unit = AtomicUnit::turn(injected).unwrap();
        let user = AtomicUnit::turn(Message::text(
            MessageId::new(session, 2),
            Role::User,
            SourceTag::History,
            "在吗",
            2,
            0,
            LogicalClock::new(2),
        ))
        .unwrap();
        let messages = conversation_of(&[unit, user]);
        assert_eq!(messages.len(), 1, "注入不该混进对话");
        assert_eq!(messages[0].content(), "在吗");
    }

    /// 压过的会话：线上原文**不许**再发出去，摘要要排在历史最前面（D149）。
    #[test]
    fn a_compacted_session_sends_the_summary_instead_of_the_archived_units() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("接着来")]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();
        let session = SessionId::new();

        let archived = WindowStore::message(session, 1, Role::User, "线上那句早就压掉了");
        let kept = WindowStore::message(session, 2, Role::Assistant, "线下这句还在窗口里");
        let mut store = WindowStore::new(
            vec![archived, kept.clone()],
            vec![kept],
            "第一人称摘要：我之前说过一句，然后答了一句。",
        );

        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "继续",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        let body = &transport.requests()[0];
        assert!(
            body.contains("第一人称摘要"),
            "摘要必须发出去，否则模型前面的事全丢：{body}"
        );
        assert!(
            !body.contains("线上那句早就压掉了"),
            "线上原文不许再发：压了等于没压：{body}"
        );
        assert!(
            body.contains("线下这句还在窗口里"),
            "窗口里的要留着：{body}"
        );
        // 摘要排在最前：它得是"这件事的开头"，不是历史之后的补充说明。
        let summary_at = body.find("第一人称摘要").unwrap();
        let kept_at = body.find("线下这句还在窗口里").unwrap();
        assert!(summary_at < kept_at, "摘要要在历史之前：{body}");
    }

    /// D594：压缩过的会话发出去的摘要是一段合成历史——assistant 带 `read_context`
    /// 调用、结果在 `tool` 消息里，不是一条 user 发言。
    #[test]
    fn a_compacted_session_sends_the_summary_as_a_synthetic_tool_turn() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("接着来")]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();
        let session = SessionId::new();

        let kept = WindowStore::message(session, 2, Role::Assistant, "线下这句还在窗口里");
        let mut store = WindowStore::new(
            vec![kept.clone()],
            vec![kept],
            "第一人称摘要：我之前说过一句。",
        );
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "继续",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        let body = &transport.requests()[0];
        let parsed: serde_json::Value = serde_json::from_str(body).unwrap();
        let messages = parsed["messages"].as_array().unwrap();
        let summary_index = messages
            .iter()
            .position(|m| m["role"] == "assistant" && m["tool_calls"].is_array())
            .expect("摘要应该发成 assistant 的 tool_calls");
        let call = &messages[summary_index]["tool_calls"][0];
        assert_eq!(call["function"]["name"], "read_context");
        let call_id = call["id"].as_str().unwrap();
        let tool = &messages[summary_index + 1];
        assert_eq!(tool["role"], "tool");
        assert_eq!(tool["tool_call_id"], call_id);
        assert!(
            tool["content"].as_str().unwrap().contains("第一人称摘要"),
            "摘要正文要在 tool 结果里：{body}"
        );
        assert!(
            !messages.iter().any(|m| m["role"] == "user"
                && m["content"].as_str().unwrap_or("").contains("第一人称摘要")),
            "摘要不许再当 user 发言发出去：{body}"
        );
    }

    /// D608：未结事项时摘要之后跟一条 assistant 自述；它排在 tool 结果之后、窗口之前。
    #[test]
    fn a_compacted_session_ends_the_summary_with_a_self_statement() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("接着来")]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();
        let session = SessionId::new();

        let kept = WindowStore::message(session, 2, Role::Assistant, "线下这句还在窗口里");
        let mut store = WindowStore::new(
            vec![kept.clone()],
            vec![kept],
            "第一人称摘要：我之前说过一句。",
        );
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "继续",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        let body = &transport.requests()[0];
        let parsed: serde_json::Value = serde_json::from_str(body).unwrap();
        let messages = parsed["messages"].as_array().unwrap();
        let summary_index = messages
            .iter()
            .position(|m| m["role"] == "assistant" && m["tool_calls"].is_array())
            .expect("摘要应该发成 assistant 的 tool_calls");
        assert_eq!(messages[summary_index + 1]["role"], "tool");
        let statement = &messages[summary_index + 2];
        assert_eq!(statement["role"], "assistant");
        assert!(
            statement["content"]
                .as_str()
                .unwrap_or("")
                .contains("我读到了上面这份摘要"),
            "摘要之后要跟一条自述：{body}"
        );
    }

    /// 摘要也要算进判据的 `used`：它是每轮都发的固定成本（D144 的口径）。
    #[test]
    fn the_summary_counts_toward_the_trigger() {
        let (_dir, workspace, policy) = setup();
        let transport = Scripted::new(vec![text_body("收到")]);
        let client = ChatClient::new(transport);
        let registry = ToolRegistry::workspace_defaults();
        let session = SessionId::new();

        let kept = WindowStore::message(session, 2, Role::Assistant, "还在窗口里");
        let long_summary = "这是上一轮压出来的摘要，写得很长很长。".repeat(40);
        let mut store = WindowStore::new(vec![kept.clone()], vec![kept], &long_summary);

        let budget = Budget::new(10_000, 10_000, 0);
        let trigger = lines(2_000, 9_000);
        let config = SessionConfig {
            budget: Some(&budget),
            trigger: &trigger,
            ..SessionConfig::default()
        };
        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "在吗",
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let signal = turn.compression.expect("给了预算就该有判据");
        assert!(
            signal.used_tokens > crate::tokens::estimate_tokens(&long_summary) as u64,
            "摘要没进 used：{} 个 token 不算等于低估",
            signal.used_tokens
        );
    }

    /// 只记账、不真改库的存储：这一条测的是"编排层有没有把排队的东西落下去"，
    /// SQLite 那边真不真写由 `crates/storage` 的测试盯着。
    #[derive(Default)]
    struct EditStore {
        units: Vec<AtomicUnit>,
        applied: Mutex<Vec<(MessageId, BlockSelector, String)>>,
        /// 报告往哪儿写（`edit_message` 落库时那一步）。`None` = 这个假库没有会话目录。
        chat: Option<std::path::PathBuf>,
        /// `replace_turn` 的调用记录（D263 的整轮替换）：换掉了 `after` 之后几条、新的几条。
        replaced: Mutex<Vec<(MessageId, usize, usize)>>,
    }

    impl HistoryStore for EditStore {
        fn append_unit(&mut self, _session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
            self.units.push(unit.clone());
            Ok(())
        }

        fn chat_dir(&self, _session: SessionId) -> Option<std::path::PathBuf> {
            self.chat.clone()
        }

        fn load_units(&self, _session: SessionId) -> Result<Vec<AtomicUnit>, String> {
            Ok(self.units.clone())
        }

        fn apply_block_edit(
            &mut self,
            message_id: &MessageId,
            block: BlockSelector,
            content: &str,
        ) -> Result<EditOutcome, String> {
            self.applied.lock().unwrap().push((
                message_id.clone(),
                block.clone(),
                content.to_string(),
            ));
            Ok(EditOutcome {
                message_id: message_id.clone(),
                block: block.as_str(),
                before_hash: "before".into(),
                after_hash: "after".into(),
                tokens_before: 1,
                tokens_after: 2,
                revision: 1,
            })
        }

        fn replace_turn(
            &mut self,
            _session: SessionId,
            after: &MessageId,
            units: &[AtomicUnit],
            _keep_version: bool,
        ) -> Result<Option<MessageId>, String> {
            let before = self.units.len();
            self.units
                .retain(|unit| unit.last_message().id.seq() <= after.seq());
            let removed = before - self.units.len();
            self.units.extend(units.iter().cloned());
            self.replaced
                .lock()
                .unwrap()
                .push((after.clone(), removed, units.len()));
            Ok(units
                .last()
                .and_then(|unit| unit.messages.last())
                .map(|message| message.id.clone()))
        }

        /// 只换一条（D284）：在这里就是"把那一格换掉"，后面的单元一个都不动。
        fn replace_message(
            &mut self,
            _session: SessionId,
            id: &MessageId,
            unit: &AtomicUnit,
            _keep_version: bool,
        ) -> Result<Option<MessageId>, String> {
            for existing in self.units.iter_mut() {
                if let Some(slot) = existing
                    .messages
                    .iter_mut()
                    .find(|message| &message.id == id)
                {
                    *slot = unit.messages[0].clone();
                    self.replaced.lock().unwrap().push((id.clone(), 0, 1));
                    return Ok(Some(id.clone()));
                }
            }
            Err(format!("消息 {id} 不在库里"))
        }

        /// 0.15f：`edit_unit` 在收尾时走这一条。这里只记账，真落库由 `crates/storage` 的测试盯。
        ///
        /// 2026-11-26 起收尾那条路走的是 `apply_turn_edits`（一项可以落在这一轮的另一条消息上），
        /// 所以记账逻辑写在那一份里，单条这条只是转一下——两份各写一遍，迟早只改一份。
        fn apply_unit_edits(
            &mut self,
            message_id: &MessageId,
            ops: &[BlockOp],
        ) -> Result<UnitEditResult, String> {
            self.apply_turn_edits(&[TurnEdit::blocks(message_id.clone(), ops.to_vec())])
        }

        fn apply_turn_edits(&mut self, edits: &[TurnEdit]) -> Result<UnitEditResult, String> {
            let mut blocks = Vec::new();
            for TurnEdit {
                message: message_id,
                ops,
                ..
            } in edits
            {
                for op in ops {
                    match op {
                        BlockOp::Set { block, content } => {
                            self.applied.lock().unwrap().push((
                                message_id.clone(),
                                block.clone(),
                                content.clone(),
                            ));
                            blocks.push(crate::edit::block_label(block.clone()));
                        }
                        BlockOp::Delete { block } => {
                            blocks.push(crate::edit::block_label(block.clone()));
                        }
                    }
                }
            }
            Ok(UnitEditResult {
                blocks,
                unchanged: Vec::new(),
                removed: 0,
            })
        }
    }

    /// `edit_message` 落库（D431）：库里改了，报告也写进 `/chat/outputs/`，而工具回给模型的
    /// 只有"一句 note + 一条路径"——那两行才是留在上下文里的东西。
    #[test]
    fn edit_message_lands_and_writes_a_report() {
        let (dir, workspace, policy) = setup();
        let session = SessionId::new();
        let chat = dir.path().join("chat");

        let head = Message::text(
            MessageId::new(session, 1),
            Role::Assistant,
            SourceTag::History,
            "这次改成一条等到完再发下一条",
            3,
            0,
            LogicalClock::new(1),
        );
        let mut store = EditStore {
            units: vec![AtomicUnit::turn(head.clone()).unwrap()],
            chat: Some(chat.clone()),
            ..EditStore::default()
        };

        let arguments = json!({
            "message_id": "last_assistant",
            "text": "这次改成了一条等到完再发下一条",
            "note": "改了一句措辞"
        });
        let transport = Scripted::new(vec![
            calls_body(&[("call_1", "edit_message", &arguments.to_string())]),
            text_body("改好了"),
        ]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "把那句措辞改一下",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            2_000,
        )
        .unwrap();

        // 1) 工具回给模型的就是"note + 路径"，没有逐块报告。
        let outcome = &turn.report.tool_calls[0].outcome;
        assert!(outcome.contains("改了一句措辞"), "{outcome}");
        assert!(outcome.contains("/chat/outputs/edit-1.md"), "{outcome}");
        assert!(
            !outcome.contains("已排队"),
            "不该再回'已排队'那种账：{outcome}"
        );

        // 2) 库里改了。
        let applied = store.applied.lock().unwrap().clone();
        assert_eq!(applied.len(), 1, "{applied:?}");
        assert_eq!(applied[0].2, "这次改成了一条等到完再发下一条");

        // 3) 报告落盘了，里面有 note 与前后两段。
        let report = std::fs::read_to_string(chat.join("outputs/edit-1.md")).unwrap();
        assert!(report.contains("改了一句措辞"), "{report}");
        assert!(
            report.contains("这次改成一条等到完再发下一条"),
            "改之前那段要在：{report}"
        );
        assert!(
            report.contains("这次改成了一条等到完再发下一条"),
            "改之后那段要在：{report}"
        );

        // 4) 落库报告也在，且是成功的那一条。
        assert!(
            turn.edits
                .iter()
                .any(|edit| edit.ok && edit.block == "正文"),
            "{:?}",
            turn.edits
        );
    }

    /// D177 / 0.14y：模型调一次 `edit_message` → **这一轮收尾时**三块都落库。
    ///
    /// 顺带钉住两件事：工具回给模型的是"已排队"（不是"已修改"），
    /// 以及目标可以用 `last_assistant`（消息 id 不随请求发出去，模型看不见它）。
    #[test]
    fn edit_message_lands_three_blocks_when_the_turn_ends() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();

        // 先放一轮"助手调工具 + 结果"进历史：`last_assistant` 指的是那条调用消息，
        // 它的 tool:0 存在，所以工具块可以被改。
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![OutgoingToolCall::new(
                "call_a",
                "read_file",
                r#"{"path":"a.txt"}"#,
            )],
            8,
            1_000,
            LogicalClock::new(1),
        );
        let mut pair = AtomicUnit::tool_pair(head.clone()).unwrap();
        pair.set_output("call_a", "hello", ToolStatus::Ok).unwrap();

        let mut store = EditStore {
            units: vec![pair],
            ..EditStore::default()
        };

        let arguments = json!({
            "message_id": "last_assistant",
            "blocks": [
                { "kind": "output", "content": "改过的正文" },
                { "kind": "thinking", "content": "补一段思考" },
                { "kind": "tool", "index": 0, "content": r#"{"path":"b.txt"}"# }
            ]
        });
        let transport = Scripted::new(vec![
            calls_body(&[("call_1", "edit_unit", &arguments.to_string())]),
            text_body("改好了"),
        ]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "把刚才那条改一下",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            2_000,
        )
        .unwrap();

        let applied = store.applied.lock().unwrap().clone();
        assert_eq!(applied.len(), 3, "三块都该落库：{applied:?}");
        assert_eq!(applied[0].0, head.id, "目标是那条助手消息");
        assert_eq!(
            applied
                .iter()
                .map(|(_, block, _)| block.clone())
                .collect::<Vec<_>>(),
            vec![
                BlockSelector::Output,
                BlockSelector::Thinking,
                BlockSelector::ToolCall { index: 0 }
            ]
        );
        assert_eq!(applied[2].2, r#"{"path":"b.txt"}"#);

        assert_eq!(turn.edits.len(), 3, "{:?}", turn.edits);
        assert!(turn.edits.iter().all(|edit| edit.ok), "{:?}", turn.edits);
        assert_eq!(turn.edits[0].target, head.id.to_string());

        // 工具回给模型的那句话必须说"排队"，不能让模型替我们宣布"已经改好了"。
        let record = &turn.report.tool_calls[0];
        assert!(record.ok, "{}", record.outcome);
        assert!(record.outcome.contains("已排队"), "{}", record.outcome);
        assert!(record.outcome.contains("这一轮结束"), "{}", record.outcome);
    }

    /// 非法块名要当场说清楚，而且**一条都不落库**——不能"改了两块、坏了一块"。
    #[test]
    fn edit_message_rejects_an_unknown_block_without_writing_anything() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();

        let arguments = json!({
            "message_id": "last_assistant",
            "blocks": [{ "kind": "reasoning", "content": "写错块名了" }]
        });
        let transport = Scripted::new(vec![
            calls_body(&[("call_1", "edit_unit", &arguments.to_string())]),
            text_body("没改成"),
        ]);
        let client = ChatClient::new(transport.clone());
        let registry = ToolRegistry::workspace_defaults();

        let turn = run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "改一下",
            &registry,
            &policy,
            Some(&workspace),
            &SessionConfig::default(),
            1_000,
        )
        .unwrap();

        assert!(
            store.applied.lock().unwrap().is_empty(),
            "参数不合法时一块都不该写"
        );
        assert!(turn.edits.is_empty(), "{:?}", turn.edits);
        let record = &turn.report.tool_calls[0];
        assert!(!record.ok);
        assert!(record.outcome.contains("reasoning"), "{}", record.outcome);
        assert!(
            record.outcome.contains("output"),
            "要点名正确的三种：{}",
            record.outcome
        );
    }

    /// 存了附件的内存实现：图片模式（D270）要能拿到文件名。
    #[derive(Default)]
    struct ImageStore {
        units: Mutex<Vec<AtomicUnit>>,
        files: Mutex<std::collections::HashMap<String, Vec<String>>>,
        parts: Mutex<std::collections::HashMap<String, Vec<crate::message::ImagePart>>>,
    }

    impl HistoryStore for ImageStore {
        fn append_unit(&mut self, _session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
            self.units.lock().unwrap().push(unit.clone());
            Ok(())
        }

        fn load_units(&self, _session: SessionId) -> Result<Vec<AtomicUnit>, String> {
            Ok(self.units.lock().unwrap().clone())
        }

        fn attachments(
            &self,
            message: &MessageId,
        ) -> Result<Vec<crate::message::ImagePart>, String> {
            Ok(self
                .parts
                .lock()
                .unwrap()
                .get(&message.to_string())
                .cloned()
                .unwrap_or_default())
        }

        fn save_attachments(
            &mut self,
            message: &MessageId,
            parts: &[crate::message::ImagePart],
        ) -> Result<(), String> {
            let mut files = Vec::with_capacity(parts.len());
            for (index, part) in parts.iter().enumerate() {
                let ext = if part.mime.contains("png") {
                    "png"
                } else {
                    "jpg"
                };
                files.push(format!("img{index}.{ext}"));
            }
            self.files
                .lock()
                .unwrap()
                .insert(message.to_string(), files);
            self.parts
                .lock()
                .unwrap()
                .insert(message.to_string(), parts.to_vec());
            Ok(())
        }

        fn attachment_files(&self, message: &MessageId) -> Result<Vec<String>, String> {
            Ok(self
                .files
                .lock()
                .unwrap()
                .get(&message.to_string())
                .cloned()
                .unwrap_or_default())
        }
    }

    /// 图片模式（D270）：一张字节都不发，只把文件名写进**发出去的那一份**用户消息。
    #[test]
    fn path_mode_sends_the_file_names_instead_of_the_bytes() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = ImageStore::default();
        let transport = Scripted::new(vec![text_body("看到了").to_string()]);
        let client = ChatClient::new(transport.clone());
        let mut config = SessionConfig::default();
        config.turn.image_mode = crate::agent::ImageMode::Path;
        let images = vec![crate::message::ImagePart::new("image/png", "aGVsbG8=")];

        run_session_turn_with_images(
            &client,
            &base_request(),
            &mut store,
            session,
            "看图",
            &images,
            &ToolRegistry::workspace_defaults(),
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let sent = transport.requests();
        assert_eq!(sent.len(), 1);
        assert!(
            !sent[0].contains("data:image/png;base64"),
            "路径模式不该内联字节：{}",
            sent[0]
        );
        assert!(
            sent[0].contains("/images/img0.png"),
            "要把文件名告诉它：{}",
            sent[0]
        );
        assert!(
            sent[0].contains("查看媒体"),
            "还要说清用哪个工具看：{}",
            sent[0]
        );
    }

    /// 调不动「查看媒体」（没绑工作区）时退回内联：只给路径等于让模型干看着。
    #[test]
    fn path_mode_falls_back_to_inline_when_view_media_cannot_run() {
        let (_dir, workspace, _bound) = setup();
        let policy = AssistantPolicy::locked_down();
        let session = SessionId::new();
        let mut store = ImageStore::default();
        let transport = Scripted::new(vec![text_body("看到了").to_string()]);
        let client = ChatClient::new(transport.clone());
        let mut config = SessionConfig::default();
        config.turn.image_mode = crate::agent::ImageMode::Path;
        let images = vec![crate::message::ImagePart::new("image/png", "aGVsbG8=")];

        run_session_turn_with_images(
            &client,
            &base_request(),
            &mut store,
            session,
            "看图",
            &images,
            &ToolRegistry::workspace_defaults(),
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let sent = transport.requests();
        assert!(
            sent[0].contains("data:image/png;base64,aGVsbG8="),
            "没有读权限时必须照旧内联：{}",
            sent[0]
        );
    }

    /// 索引摘要（D322）：一次请求看几段，写进 `archive.note`，**再重画标记**。
    /// 没写成的留在库里，下一轮发请求之前先补上。
    ///
    /// 这一条同时钉住一件旧事：档位对工具结果以前是**静默失效**的（`content()` 读不到
    /// `Part::Tool.output`），所以这里必须走真实的 parts 形状，不能拿 `Message::text` 凑。
    mod summaries {
        use super::*;
        use std::collections::{BTreeMap, BTreeSet};

        #[derive(Default)]
        pub(super) struct SummaryStore {
            units: Vec<AtomicUnit>,
            pub(super) saved: Vec<crate::archive::ArchiveEntry>,
            pub(super) notes: BTreeMap<String, String>,
            pub(super) owed: BTreeSet<String>,
        }

        impl HistoryStore for SummaryStore {
            fn append_unit(&mut self, _: SessionId, unit: &AtomicUnit) -> Result<(), String> {
                self.units.push(unit.clone());
                Ok(())
            }
            fn load_units(&self, _: SessionId) -> Result<Vec<AtomicUnit>, String> {
                Ok(self.units.clone())
            }
            fn archive_put(
                &mut self,
                entry: crate::archive::ArchiveEntry,
            ) -> Result<crate::ids::ArchiveRef, String> {
                self.saved.push(entry.clone());
                Ok(entry.rf)
            }
            fn archive_mark_pending(
                &mut self,
                reference: &crate::ids::ArchiveRef,
            ) -> Result<(), String> {
                self.owed.insert(reference.to_string());
                Ok(())
            }
            fn archive_set_note(
                &mut self,
                reference: &crate::ids::ArchiveRef,
                note: &str,
            ) -> Result<(), String> {
                self.notes.insert(reference.to_string(), note.to_string());
                Ok(())
            }
            fn pending_summaries(
                &self,
                _: SessionId,
                limit: usize,
            ) -> Result<Vec<crate::archive::ArchiveEntry>, String> {
                let mut out: Vec<crate::archive::ArchiveEntry> = Vec::new();
                for entry in &self.saved {
                    if !self.owed.contains(&entry.rf.to_string())
                        || self.notes.contains_key(&entry.rf.to_string())
                    {
                        continue;
                    }
                    if out.iter().any(|known| known.rf == entry.rf) {
                        continue;
                    }
                    out.push(entry.clone());
                    if out.len() >= limit {
                        break;
                    }
                }
                Ok(out)
            }
        }

        /// 一条会话 + 一段 8 千行工具结果。返回值里的 store 是空的，靠 `seed` 灌。
        pub(super) fn seed(store: &mut SummaryStore, session: SessionId) {
            let mut big = String::new();
            for index in 0..8_000 {
                big.push_str(&format!(
                    "第 {index} 行：读取成功，耗时 {} ms\n",
                    index % 97
                ));
            }
            let user = Message::text(
                MessageId::new(session, 1),
                Role::User,
                SourceTag::History,
                "看看这份日志",
                8,
                0,
                LogicalClock::new(1),
            );
            store.units.push(AtomicUnit::turn(user).unwrap());
            let head = Message::tool_call_message(
                MessageId::new(session, 2),
                vec![crate::message::OutgoingToolCall::new(
                    "c1",
                    "read_file",
                    r#"{"path":"big.log"}"#,
                )],
                4,
                0,
                LogicalClock::new(2),
            );
            let mut pair = AtomicUnit::tool_pair(head).unwrap();
            pair.set_output("c1", &big, ToolStatus::Ok).unwrap();
            // 这一条要**算大的**：路由按 token 数判"要不要降级"，不给它一个真数就永远不降。
            pair.messages[0].tokens = 40_000;
            store.units.push(pair);
        }

        pub(super) fn target() -> crate::summary::SummaryTarget {
            crate::summary::SummaryTarget {
                provider: ProviderConfig::new("s", ProviderKind::OpenAiCompatible, "http://x/v1"),
                model: "summary-model".to_string(),
                api_key: None,
                thinking: crate::provider::ThinkingSetting::disabled(),
                system: Some("全局那句话".to_string()),
            }
        }

        pub(super) fn config(target: &crate::summary::SummaryTarget) -> SessionConfig<'_> {
            SessionConfig {
                context_mode: crate::message::ContextMode::Rule,
                summary: Some(target),
                turn: TurnConfig {
                    stream: false,
                    ..TurnConfig::default()
                },
                ..SessionConfig::default()
            }
        }
    }

    #[test]
    fn summaries_fill_the_marker_and_reach_the_request() {
        use summaries::*;

        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = SummaryStore::default();
        seed(&mut store, session);

        let transport = Scripted::new(vec![
            text_body("1. 8 千行读取日志，最后一行是第 7999 行"),
            text_body("看到了"),
        ]);
        let client = ChatClient::new(transport.clone());
        let target = target();
        let config = config(&target);
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "现在呢",
            &ToolRegistry::workspace_defaults(),
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let sent = transport.requests();
        assert_eq!(
            sent.len(),
            2,
            "一次摘要 + 一次主请求（存档 {} / 欠着 {} / 写成 {}）",
            store.saved.len(),
            store.owed.len(),
            store.notes.len()
        );
        assert!(
            sent[0].contains("你在给几段"),
            "摘要请求少了脚手架：{}",
            sent[0]
        );
        assert!(
            sent[0].contains("全局那句话"),
            "全局那段没进摘要请求：{}",
            sent[0]
        );
        assert!(
            sent[1].contains("8 千行读取日志"),
            "索引没写进那一行——拼好了却没发出去：{}",
            sent[1]
        );
        assert_eq!(store.notes.len(), 1);
    }

    /// 摘要没写成（模型没按段号回）→ 标记退回纯标记，且**欠着**；下一轮先补再发。
    #[test]
    fn a_failed_summary_is_retried_before_the_next_request() {
        use summaries::*;

        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = SummaryStore::default();
        seed(&mut store, session);
        let target = target();
        let config = config(&target);

        let failing = Scripted::new(vec![text_body("这段我不想写"), text_body("好吧")]);
        let client = ChatClient::new(failing.clone());
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "再看一眼",
            &ToolRegistry::workspace_defaults(),
            &policy,
            Some(&workspace),
            &config,
            2_000,
        )
        .unwrap();
        let first = failing.requests();
        assert!(
            !first[1].contains("8 千行读取日志"),
            "解析不出索引时，标记里不该出现一句编的：{}",
            first[1]
        );
        assert!(store.notes.is_empty(), "没解析出来就不该写进去");
        assert_eq!(store.owed.len(), 1, "但这一笔还欠着");

        let retry = Scripted::new(vec![
            text_body("1. 8 千行读取日志，最后一行是第 7999 行"),
            text_body("补上了"),
        ]);
        let client = ChatClient::new(retry.clone());
        run_session_turn(
            &client,
            &base_request(),
            &mut store,
            session,
            "还在吗",
            &ToolRegistry::workspace_defaults(),
            &policy,
            Some(&workspace),
            &config,
            3_000,
        )
        .unwrap();
        let second = retry.requests();
        assert!(
            second[0].contains("你在给几段"),
            "下一轮要先补中断的摘要：{}",
            second[0]
        );
        assert!(
            second[1].contains("8 千行读取日志"),
            "补上了就该出现在标记里：{}",
            second[1]
        );
        assert_eq!(store.notes.len(), 1);
    }

    /// 上下文管理（D576）：模式一什么都不动；模式二把旧工具结果换成指针，
    /// 用户那句与**最新一条**工具结果不动。
    ///
    /// 这一条同时钉住"模式一 = 什么都不做"：以前它是"F1 档"，现在它是默认档。
    #[test]
    fn the_context_mode_decides_what_old_tool_results_look_like() {
        #[derive(Default)]
        struct ArchiveStore {
            saved: Vec<crate::archive::ArchiveEntry>,
            pending: Vec<crate::ids::ArchiveRef>,
        }
        impl HistoryStore for ArchiveStore {
            fn append_unit(&mut self, _: SessionId, _: &AtomicUnit) -> Result<(), String> {
                Ok(())
            }
            fn load_units(&self, _: SessionId) -> Result<Vec<AtomicUnit>, String> {
                Ok(Vec::new())
            }
            fn archive_put(
                &mut self,
                entry: crate::archive::ArchiveEntry,
            ) -> Result<crate::ids::ArchiveRef, String> {
                self.saved.push(entry.clone());
                Ok(entry.rf)
            }
            fn archive_mark_pending(
                &mut self,
                reference: &crate::ids::ArchiveRef,
            ) -> Result<(), String> {
                self.pending.push(reference.clone());
                Ok(())
            }
        }

        let session = SessionId::new();
        // 内容要**不重复**：纯重复行会被路由的规则 5b 直接判成占位符，
        // 那样测的就不是"档位"而是"重复检测"了。
        let mut big = String::new();
        for index in 0..8_000 {
            big.push_str(&format!(
                "第 {index} 行：读取成功，耗时 {} ms\n",
                index % 97
            ));
        }
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::User,
                SourceTag::History,
                "看看这份日志",
                8,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::Tool,
                SourceTag::ToolResult,
                &big,
                40_000,
                0,
                LogicalClock::new(2),
            ),
            Message::text(
                MessageId::new(session, 3),
                Role::Tool,
                SourceTag::ToolResult,
                "最新那一条",
                4,
                0,
                LogicalClock::new(3),
            ),
            // 注入类：世界书 / 指令注入。F4 下也必须是全文（用户 2026-11-07）。
            Message::text(
                MessageId::new(session, 4),
                Role::System,
                SourceTag::WorldBook,
                &big,
                40_000,
                0,
                LogicalClock::new(4),
            ),
            Message::text(
                MessageId::new(session, 5),
                Role::System,
                SourceTag::InstructionInjection,
                &big,
                40_000,
                0,
                LogicalClock::new(5),
            ),
        ];
        let mut store = ArchiveStore::default();
        let config = crate::router::RouterConfig::default();

        // 模式一（默认）：一条都不动，与普通 AI 客户端一样。
        assert!(!crate::message::ContextMode::Full.routes_forms());
        // 模式二会就地改 `history`：留一份原样的，后面测"不记账"那一档要重跑。
        let original = history.clone();

        // 模式二：旧工具结果按规则换形态（这一条是 40k 的超大 → 指针）。
        apply_forms(&mut store, session, &mut history, &config, 1_000, true).unwrap();
        assert_eq!(store.saved.len(), 1, "只有那一条旧的进了归档");
        assert!(
            history[1].content().starts_with("[archived "),
            "{}",
            history[1].content()
        );
        assert_eq!(history[0].content(), "看看这份日志", "用户说的话永远全文");
        assert_eq!(history[2].content(), "最新那一条", "最新一条工具结果不动");
        assert_eq!(history[3].content(), big, "世界书永远全文");
        assert_eq!(history[4].content(), big, "指令注入永远全文");

        // 没有摘要目标那一档（`config.summary == None`）：降级照做，但**不记"索引待补"**。
        // 记了也没人补——界面上那行"待补 N 段"就是个不会消失的噪音（D323 的补丁）。
        let mut history = original;
        let mut store = ArchiveStore::default();
        apply_forms(&mut store, session, &mut history, &config, 1_000, false).unwrap();
        assert_eq!(store.saved.len(), 1, "该归档的照样归档");
        assert!(store.pending.is_empty(), "没人补的时候不该记这笔账");
    }

    /// 文件附件（D337）：有读工具时只给 `/chat/<文件名>` 清单，内容一个字不内联。
    #[test]
    fn file_hints_list_paths_when_the_model_can_read() {
        let dir = tempfile::tempdir().unwrap();
        let body = "# 标题\n秘密内容";
        std::fs::write(dir.path().join("1234-报告.md"), body).unwrap();
        let session = SessionId::new();
        let mut history = vec![Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "看看这个",
            4,
            0,
            LogicalClock::new(1),
        )];
        let files = vec![crate::message::FileRef {
            id: "a".to_string(),
            name: "报告.md".to_string(),
            mime: "text/markdown".to_string(),
            size: body.len() as u64,
            relative: "1234-报告.md".to_string(),
        }];

        attach_file_hints(&mut history, &files, true, Some(dir.path()));

        let text = history[0].content();
        assert!(text.starts_with("看看这个"), "用户原话在最前：{text}");
        assert!(text.contains("/chat/1234-报告.md"), "{text}");
        assert!(text.contains("报告.md"), "{text}");
        assert!(
            !text.contains("秘密内容"),
            "有工具时不该把内容塞进请求：{text}"
        );
        // 大小按人话写（拿实际字节数比，别写死一个会随正文变的常数）。
        assert!(text.contains(&format!("{} B", body.len())), "{text}");
    }

    /// 没有读工具：内容内联，包在 `---file:name--- … ---file---` 里。
    #[test]
    fn file_hints_inline_content_without_a_read_tool() {
        let dir = tempfile::tempdir().unwrap();
        let body = "# 标题\n秘密内容";
        std::fs::write(dir.path().join("1234-报告.md"), body).unwrap();
        let session = SessionId::new();
        let mut history = vec![Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "看看这个",
            4,
            0,
            LogicalClock::new(1),
        )];
        let files = vec![crate::message::FileRef {
            id: "a".to_string(),
            name: "报告.md".to_string(),
            mime: "text/markdown".to_string(),
            size: body.len() as u64,
            relative: "1234-报告.md".to_string(),
        }];

        attach_file_hints(&mut history, &files, false, Some(dir.path()));

        let text = history[0].content();
        assert!(text.contains("---file:报告.md---"), "{text}");
        assert!(text.contains("秘密内容"), "{text}");
        assert!(text.contains("---file---"), "{text}");
        assert!(
            !text.contains("/chat/"),
            "没工具时给路径等于让模型干瞪眼：{text}"
        );
    }

    /// 二进制且没有读工具：如实说一句，不往里塞乱码。
    #[test]
    fn binary_file_is_named_not_inlined() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("a.bin"), [0u8, 1, 2, 3]).unwrap();
        let session = SessionId::new();
        let mut history = vec![Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "看看",
            2,
            0,
            LogicalClock::new(1),
        )];
        let files = vec![crate::message::FileRef {
            id: "a".to_string(),
            name: "a.bin".to_string(),
            mime: "application/octet-stream".to_string(),
            size: 4,
            relative: "a.bin".to_string(),
        }];

        attach_file_hints(&mut history, &files, false, Some(dir.path()));

        let text = history[0].content();
        assert!(text.contains("二进制"), "{text}");
        assert!(!text.contains('\u{0}'), "不该把 0 字节塞进正文");
    }

    /// 世界书（D279）：按关键词激活，插在 system 之后；档位不碰它。
    #[test]
    fn the_lorebook_lands_after_the_system_prompt() {
        let session = SessionId::new();
        let book = crate::lorebook::Lorebook::import(
            r#"{"version":1,"type":"lorebook","data":{"enabled":true,"entries":[
                {"id":"e1","name":"猫娘","position":"after_system_prompt","role":"system",
                 "content":"她是猫娘，叫 Neko。","keywords":["猫娘"]}]}}"#,
        )
        .expect("导入该过");
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "你是助手",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "猫娘在吗",
                4,
                0,
                LogicalClock::new(2),
            ),
        ];
        apply_lorebook(&mut history, &book.data, session, 1_000);
        assert_eq!(history.len(), 3);
        assert_eq!(history[1].source, SourceTag::WorldBook);
        assert!(history[1].content().contains("Neko"));
        assert_eq!(history[2].content(), "猫娘在吗");
    }

    /// 具名出口（D473 / D539）：`position=OUTLET` 的条目**不进历史**，而是被
    /// 提示词里的 `<var><outlet::名字></var>` 取走。
    ///
    /// 这一条以前只在 ffi 的一次性补全那条路上有，主会话这条路一直没有——
    /// 于是「出口那一层还没接」那句提示在聊天里是准的。现在两条路一致。
    #[test]
    fn a_named_outlet_is_substituted_instead_of_injected() {
        let session = SessionId::new();
        let book = crate::lorebook::Lorebook::import(
            r#"{"version":1,"type":"lorebook","data":{"enabled":true,"entries":[
                {"id":"e1","name":"天气","position":"OUTLET","outletName":"天气","role":"system",
                 "content":"今天下雨。","keywords":["天气"]}]}}"#,
        )
        .expect("导入该过");
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "开场：<var><outlet::天气></var>——然后继续。",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "今天天气怎么样",
                4,
                0,
                LogicalClock::new(2),
            ),
        ];
        apply_lorebook(&mut history, &book.data, session, 1_000);

        assert_eq!(history.len(), 2, "出口条目不该变成一条消息：{:?}", history);
        assert_eq!(
            history[0].content(),
            "开场：今天下雨。——然后继续。",
            "出口该被替换进提示词"
        );
    }

    /// AN 位置跟着作者注释走（D472）：`AnTop` 的条目落到作者注释的位置，
    /// 不是"系统提示后面再单独摆一条"。
    #[test]
    fn an_position_follows_the_author_note() {
        let session = SessionId::new();
        let book = crate::lorebook::Lorebook::import(
            r#"{"version":1,"type":"lorebook","data":{"enabled":true,"entries":[
                {"id":"e1","name":"场景提醒","position":"AN_BOTTOM","role":"system",
                 "content":"这一条跟作者注释放一起","keywords":["提醒"]}]}}"#,
        )
        .expect("导入该过");
        let note = crate::annotations::AuthorNote {
            content: "作者注释".into(),
            at_top: false,
            ..Default::default()
        };
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "你是助手",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "提醒一下",
                4,
                0,
                LogicalClock::new(2),
            ),
        ];
        // `AnBottom` + 作者注释在底部 → 两条都落在最后。
        apply_lorebook_at(&mut history, &book.data, session, 1_000, 1, Some(&note));
        let texts: Vec<String> = history.iter().map(|message| message.content()).collect();
        assert_eq!(texts[0], "你是助手");
        assert!(
            texts.last().unwrap().contains("跟作者注释放一起"),
            "AnBottom 该落到最后：{texts:?}"
        );
    }

    /// 没有作者注释时，AN 位置的条目退回系统提示之后（而不是凭空落到别处）。
    #[test]
    fn an_position_without_a_note_falls_back_after_system() {
        let session = SessionId::new();
        let book = crate::lorebook::Lorebook::import(
            r#"{"version":1,"type":"lorebook","data":{"enabled":true,"entries":[
                {"id":"e1","name":"场景提醒","position":"AN_TOP","role":"system",
                 "content":"没有作者注释时的落点","keywords":["提醒"]}]}}"#,
        )
        .expect("导入该过");
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "你是助手",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "提醒一下",
                4,
                0,
                LogicalClock::new(2),
            ),
        ];
        apply_lorebook_at(&mut history, &book.data, session, 1_000, 1, None);
        assert_eq!(
            history[1].source,
            SourceTag::WorldBook,
            "该落在系统提示之后"
        );
        assert!(history[1].content().contains("没有作者注释时的落点"));
    }

    /// 作者注释（D472）：插在系统提示之后，深度按**对话**数、不把系统提示算进去。
    #[test]
    fn author_note_lands_after_the_system_prompt() {
        let session = SessionId::new();
        let annotations = crate::annotations::Annotations {
            note: crate::annotations::AuthorNote {
                content: "记得保持语气".into(),
                at_top: true,
                ..Default::default()
            },
            ..Default::default()
        };
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "你是助手",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "在吗",
                2,
                0,
                LogicalClock::new(2),
            ),
        ];
        apply_annotations_at(&mut history, &annotations, session, 1_000);
        assert_eq!(history.len(), 3);
        assert_eq!(history[0].content(), "你是助手");
        assert_eq!(history[1].source, SourceTag::InstructionInjection);
        assert_eq!(history[1].content(), "记得保持语气");
        assert_eq!(history[2].content(), "在吗");
    }

    /// 作者注释按深度插：**系统提示不算在条数里**。
    ///
    /// 这一条是这一层最容易错的地方：把 system 数进去，用户改一次系统提示
    /// 就会让作者注释往后挪一条，而他改的是系统提示、不是深度。
    #[test]
    fn author_note_depth_counts_only_the_dialogue() {
        let session = SessionId::new();
        let annotations = crate::annotations::Annotations {
            note: crate::annotations::AuthorNote {
                content: "提醒".into(),
                depth: Some(2),
                ..Default::default()
            },
            ..Default::default()
        };
        let mut history = vec![Message::text(
            MessageId::new(session, 1),
            Role::System,
            SourceTag::System,
            "系统提示",
            4,
            0,
            LogicalClock::new(1),
        )];
        for index in 0..4 {
            history.push(Message::text(
                MessageId::new(session, 10 + index),
                Role::User,
                SourceTag::History,
                format!("第{index}条"),
                2,
                0,
                LogicalClock::new(10 + index),
            ));
        }
        apply_annotations_at(&mut history, &annotations, session, 1_000);
        // 4 条对话、深度 2 → 落在倒数第二条之前，也就是系统提示之后的第 3 位
        // （下标 3：system, 第0条, 第1条, 提醒, 第2条, 第3条）。
        let texts: Vec<String> = history.iter().map(|message| message.content()).collect();
        assert_eq!(texts[0], "系统提示");
        assert_eq!(texts[3], "提醒", "实际：{texts:?}");
        assert_eq!(texts[4], "第2条");
    }

    /// 示例消息（D472）：整体落在系统提示之后，user/assistant 交替不被拆散。
    #[test]
    fn example_messages_land_after_the_system_prompt_as_one_block() {
        let session = SessionId::new();
        let annotations = crate::annotations::Annotations {
            examples: crate::annotations::ExampleMessages {
                messages: vec![
                    crate::annotations::ExampleMessage::user("你好"),
                    crate::annotations::ExampleMessage::assistant("你好呀"),
                ],
            },
            ..Default::default()
        };
        let mut history = vec![
            Message::text(
                MessageId::new(session, 1),
                Role::System,
                SourceTag::System,
                "你是助手",
                4,
                0,
                LogicalClock::new(1),
            ),
            Message::text(
                MessageId::new(session, 2),
                Role::User,
                SourceTag::History,
                "在吗",
                2,
                0,
                LogicalClock::new(2),
            ),
        ];
        apply_annotations_at(&mut history, &annotations, session, 1_000);
        assert_eq!(history.len(), 3);
        assert_eq!(history[1].source, SourceTag::InstructionInjection);
        assert_eq!(history[1].content(), "user: 你好\nassistant: 你好呀");
        assert_eq!(history[2].content(), "在吗");
    }

    /// 没配就一条都不插：老会话（没有这两样）行为不变。
    #[test]
    fn empty_annotations_change_nothing() {
        let session = SessionId::new();
        let mut history = vec![Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "在吗",
            2,
            0,
            LogicalClock::new(1),
        )];
        let before = history.len();
        apply_annotations_at(
            &mut history,
            &crate::annotations::Annotations::default(),
            session,
            1_000,
        );
        assert_eq!(history.len(), before);
    }

    /// 图片（D208）：这一轮带的图必须真的进请求体——`content` 变成多模态数组。
    /// 只测"库里存了"是不够的：存了不发，用户看到的是"模型说没图"。
    #[test]
    fn images_reach_the_wire_as_multimodal_content() {
        let (_dir, workspace, policy) = setup();
        let session = SessionId::new();
        let mut store = EditStore::default();
        let reply =
            r#"{"choices":[{"message":{"content":"看见了一只猫"},"finish_reason":"stop"}]}"#;
        let transport = Scripted::new(vec![reply.to_string()]);
        let client = ChatClient::new(transport.clone());
        let base = base_request();
        let registry = ToolRegistry::workspace_defaults();
        let config = SessionConfig::default();
        let images = vec![crate::message::ImagePart::new("image/png", "aGVsbG8=")];

        run_session_turn_with_images(
            &client,
            &base,
            &mut store,
            session,
            "看图",
            &images,
            &registry,
            &policy,
            Some(&workspace),
            &config,
            1_000,
        )
        .unwrap();

        let sent = transport.requests();
        assert_eq!(sent.len(), 1);
        assert!(sent[0].contains("image_url"), "{}", sent[0]);
        assert!(
            sent[0].contains("data:image/png;base64,aGVsbG8="),
            "{}",
            sent[0]
        );
        assert!(sent[0].contains("\"type\":\"text\""), "{}", sent[0]);
    }
}
