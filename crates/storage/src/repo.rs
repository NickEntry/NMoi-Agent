//! 仓储层：消息 / 原子单元 / 归档的读写。
//!
//! 写入纪律：
//! - 单元写库后**重新读出来比对**，不一致就回滚——防止"写进去的是 A，读出来是 B"；
//! - 归档按 ref 幂等，重复写入不覆盖；
//! - 每次 append 检查逻辑时钟单调（§5.1、R7）。

use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use nmoi_core::archive::{ArchiveEntry, ArchiveStat, ArchiveStore, Origin};
use nmoi_core::clock::LogicalClock;
use nmoi_core::compress::CompressionOutcome;
use nmoi_core::divider::{self, ContextWindow, Divider, DividerId, DividerKind};
use nmoi_core::edit::EditOutcome;
use nmoi_core::edit::{apply_edit, BlockSelector, EditRequest};
use nmoi_core::ids::{ArchiveRef, MessageId, SessionId, UnitId};
use nmoi_core::message::{AtomicUnit, ContentForm, Message, Role, UnitError, UnitKind};
use nmoi_core::search::MessageHit;
use nmoi_core::source::SourceTag;

use crate::sync::{Op, OpBody};
use crate::Storage;

#[derive(Debug, thiserror::Error)]
pub enum StorageError {
    #[error("SQLite 错误: {0}")]
    Sqlite(#[from] rusqlite::Error),
    #[error("单元结构非法: {0}")]
    Unit(#[from] UnitError),
    #[error("归档错误: {0}")]
    Archive(#[from] nmoi_core::archive::ArchiveError),
    #[error("数据不一致: {0}")]
    Inconsistent(String),
    #[error("IO 错误: {0}")]
    Io(#[from] std::io::Error),
}

/// 这个会话欠着什么（D323）。
///
/// 两种中断分开数：摘要是"下次请求会先补"的东西，消息生成是"这一条还没说完"。
/// 界面上它们的位置、清掉的方式都不一样，所以不能合成一个数。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SessionInterrupts {
    /// 还没有索引的归档条数。
    pub summaries: usize,
    /// 没说完的那些消息（按 seq 升序）。
    pub incomplete: Vec<MessageId>,
}

/// 单张图片的上限（D208）。挡的是"手滑选了原图"：8 MB 的字节编成 base64 是 11 MB，
/// 一轮请求体再大就没有意义了（上游普遍 20 MB 起，但那是整包上限）。
pub const MAX_ATTACHMENT_BYTES: usize = 8 * 1024 * 1024;

/// 单个文件附件的上限（D337）。比图片松一档：文件不编 base64 再进请求体，
/// 它只落盘；真正的限制是界面那一步读进内存的量。16 MB 够覆盖常见文档与代码包。
pub const MAX_FILE_BYTES: usize = 16 * 1024 * 1024;

/// 用户发来的文件在会话 `chat/` 里的那一层（D423）。
///
/// 排这一层是为了让\"谁的\"在盘上就分得开：`chat/attachments/` 是用户发来的，
/// 其余（AI 写的那些）是输出。界面上的两个页签因此有了比\"名字像不像\"更硬的判据。
/// **老的平铺文件不迁移**：`attachments.path` 里已经写好的老路径照旧算数。
pub const CHAT_ATTACHMENTS_DIR: &str = "attachments";

/// 落盘用的文件名（D337）：只留可见字符，路径分隔符与控制字符一律换掉。
///
/// 不做这一步的话，一个叫 `../../evil` 的文件会把字节写到会话目录之外——
/// 名字从输入法/文件选择器来，不能假设它干净。空名字兜底成 `file`。
pub(crate) fn sanitize_file_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or(name).trim();
    let mut out = String::with_capacity(base.len().min(120));
    for ch in base.chars() {
        if out.chars().count() >= 120 {
            break;
        }
        let keep =
            !ch.is_control() && !matches!(ch, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|');
        out.push(if keep { ch } else { '_' });
    }
    let trimmed = out.trim_matches('.').trim();
    if trimmed.is_empty() {
        "file".to_string()
    } else {
        trimmed.to_string()
    }
}

/// `attachments.path` 那条绝对路径在会话 `chat/` 里的相对路径（D423）。
///
/// 老的平铺行算出裸文件名，新的 `attachments/` 行算出 `attachments/<名>`——模型读的是
/// `/chat/<相对>`，所以两种形状都得算对。分隔符统一成 `/`（盘上是 `/`，但 Windows 上不是）。
fn chat_relative(root: &std::path::Path, full: &std::path::Path) -> Option<String> {
    let rest = full.strip_prefix(root).ok()?;
    let parts: Vec<String> = rest
        .components()
        .filter_map(|part| match part {
            std::path::Component::Normal(part) => Some(part.to_string_lossy().to_string()),
            _ => None,
        })
        .collect();
    if parts.is_empty() {
        None
    } else {
        Some(parts.join("/"))
    }
}

/// 会话私有目录的纯函数版（D490）：`<库目录>/sessions/<会话>/chat/`。
///
/// 与 [`Storage::chat_dir`] 是**同一个落点**：导入附件那条路已经在一个事务里、
/// 手上没有 `&mut Storage`，但落点必须跟"用户自己发的文件"一致，否则
/// 文件页与存储页都翻不到它。
pub(crate) fn chat_dir_at(root: &std::path::Path, session: SessionId) -> std::path::PathBuf {
    session_dir_at(root, session).join("chat")
}

/// `<库目录>/sessions/<会话>/`。
pub(crate) fn session_dir_at(root: &std::path::Path, session: SessionId) -> std::path::PathBuf {
    root.join("sessions").join(session.to_string())
}

/// 图片扩展名：只用于文件名，读的时候不靠它判断类型（类型看 `mime` 列）。
///
/// 认不出的 `image/*` 用子类型本身（`image/avif` → `avif`），不再一律落成 `.bin`：
/// `.bin` 在界面上像"坏文件"，模型看见也不会去调 `View-Media`。
pub(crate) fn extension_for(mime: &str) -> String {
    match mime {
        "image/jpeg" | "image/jpg" => "jpg".to_string(),
        "image/png" => "png".to_string(),
        "image/webp" => "webp".to_string(),
        "image/gif" => "gif".to_string(),
        "image/heic" => "heic".to_string(),
        "image/heif" => "heif".to_string(),
        "image/bmp" => "bmp".to_string(),
        other => {
            let sub = other.strip_prefix("image/").unwrap_or("");
            let clean: String = sub
                .chars()
                .filter(|ch| ch.is_ascii_alphanumeric())
                .take(8)
                .collect();
            if clean.is_empty() {
                "bin".to_string()
            } else {
                clean
            }
        }
    }
}

pub fn sha256_hex(content: &str) -> String {
    sha256_hex_bytes(content.as_bytes())
}

/// 同一把哈希，输入是字节（附件要按内容寻址，D622）。
pub fn sha256_hex_bytes(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

/// 一条附件的元数据（D208）：**不带字节**。列表用它，别把几十 MB 拖进界面。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AttachmentInfo {
    pub id: String,
    pub message: MessageId,
    pub name: String,
    pub mime: String,
    pub size: u64,
    /// `image` / `file`（D337）。老行是 `image`。
    pub kind: String,
    /// 盘上那一份的绝对路径（D423）。老的 BLOB 行与还没落盘的行是 `None`——
    /// 界面按它判\"这个文件是用户发来的还是 AI 写的\"，读不到就算判不出来，不猜。
    pub path: Option<String>,
}

/// 存储管理页用的一条附件（D216）：带会话标题与盘上路径。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoredAttachment {
    pub id: String,
    pub conversation: String,
    pub conversation_title: String,
    pub message: String,
    pub name: String,
    pub mime: String,
    pub size: u64,
    pub path: Option<String>,
    pub kind: String,
}

/// 一条文件附件的落点（D337）：文件工具按 `/chat/<相对路径>` 读它。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileAttachment {
    pub id: String,
    pub name: String,
    pub mime: String,
    pub size: u64,
    /// 相对会话 `chat/` 的文件名。
    pub relative: String,
}

/// 列表页里的一条会话（D61）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConversationSummary {
    pub id: SessionId,
    pub title: String,
    pub created_at: i64,
    /// 每次 `append_unit` 都会刷新，所以它能当"最近动过"用。
    pub updated_at: i64,
    pub messages: usize,
    /// 消息表里 `tokens` 的和（粗估），UI 拿来画一行"这轮吃掉多少上下文"。
    pub tokens: u64,
    /// 带 `incomplete` 的消息条数——列表上要能一眼看出"这个会话上次没说完"。
    pub incomplete: usize,
    pub last_seq: Option<u64>,
    pub last_role: Option<String>,
    /// 最后一条消息的预览，**已截断**；`last_text_truncated` 说明它不完整。
    pub last_text: Option<String>,
    pub last_text_truncated: bool,
    /// 最近一次用的模型（D101）。`None` = 这个会话还没跑过，不是"空模型名"。
    pub model: Option<String>,
    /// 归属的助手（D174）。列表按它过滤，界面上也要能说出来"这句是谁的会话"。
    pub assistant_id: String,
    /// 这条会话是谁建的（D619）：同步开着时，别的设备建的会话在本机只读。
    pub device_origin: String,
}

/// 一页会话。`has_more` 比总数便宜，也正好是 UI 唯一用得上的东西。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConversationPage {
    pub items: Vec<ConversationSummary>,
    pub has_more: bool,
}

/// 预览截断：200 字符（不是字节——按字节切会把中文劈成半个字）。
fn preview_of(text: Option<String>) -> (Option<String>, bool) {
    const PREVIEW_CHARS: usize = 200;
    match text {
        None => (None, false),
        Some(text) => {
            let mut preview: String = text.chars().take(PREVIEW_CHARS).collect();
            let truncated = text.chars().count() > PREVIEW_CHARS;
            if truncated {
                preview.push('…');
            }
            (Some(preview), truncated)
        }
    }
}

/// 分叉的结果（D512）：新会话 id、它的标题、复制过去的单元数。
///
/// 标题一起交回来是因为界面**马上要拿它开一页**（`Route.Chat(title, id)`）；
/// 让界面自己拼一遍默认标题，两处的写法迟早分叉。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BranchOutcome {
    pub session: SessionId,
    pub title: String,
    /// 复制过去的单元数（"这一支有多少轮"）。界面拿它说一句"带过来 N 条"。
    pub units: usize,
}

/// 复制哪些东西（D552）。
///
/// 三种范围对应界面上三个动作，判据各不相同：
///
/// | 范围 | 界面上的入口 | 结果是 |
/// |---|---|---|
/// | [`CopyScope::All`] | 抽屉「复制会话」 | 一整条副本 |
/// | [`CopyScope::Upto`] | 消息「更多 → 创建分支」 | 到某条为止的一支 |
/// | [`CopyScope::Only`] | 多选「复制到新会话」 | **只有选中的那几条** |
///
/// 为什么后两种要分成两个范围而不是一个"切点"：分叉是"从这里往前都算"，
/// 多选是"就这几条，中间隔着的不要"。用一个切点表达不了后者——用户选第 2、
/// 第 7 条，中间那 5 条不该跟着过去。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CopyScope {
    /// 整条会话。
    All,
    /// 到这条消息（含）为止——按单元切。
    Upto(MessageId),
    /// 只要这几条（按给定顺序）。给出的顺序就是副本里的顺序。
    Only(Vec<MessageId>),
}

impl Storage {
    /// 新建会话。`device` 写进 `device_origin`，同步时用来判断来源设备；
    /// `assistant` 写进 `assistant_id`（D174）——列表按它过滤，所以不能省。
    ///
    /// 参数顺序是\"会话是什么 → 属于谁\"：`title`、`device` 是描述会话本身的，
    /// `assistant` 是归属。调用方几乎总是先有标题再想起归属，反着放容易传反。
    pub fn create_conversation(
        &mut self,
        title: &str,
        device: &str,
        assistant: &str,
    ) -> Result<SessionId, StorageError> {
        let session = SessionId::new();
        let now = crate::validate::now_ms();
        self.conn.execute(
            "INSERT INTO conversations(id, title, created_at, updated_at, schema_version,
                                       device_origin, assistant_id)
             VALUES (?1, ?2, ?3, ?3, ?4, ?5, ?6)",
            params![
                session.to_string(),
                title,
                now,
                crate::migrate::SCHEMA_VERSION,
                device,
                assistant
            ],
        )?;
        if self.sync_dir.is_some() {
            let conv = crate::sync::ConversationRow {
                id: session.to_string(),
                title: title.to_string(),
                created_at: now,
                updated_at: now,
                device_origin: device.to_string(),
                assistant_id: assistant.to_string(),
                workspace_id: None,
                model: None,
            };
            self.emit_op(Op::new(&self.device, OpBody::ConvCreate { conv }));
        }
        Ok(session)
    }

    /// 一条消息**现在显示的正文**（`messages.content`）。
    ///
    /// 给续话的流式垫字用（0.15av）：落库那份是"原正文 + 续文"，而流里只有续文那一截，
    /// 所以要在开跑前拿到原正文。走 `content` 而不是某一版：用户接的是他看见的那一段
    /// （铁律①），和 `regenerate_turn` 里 `append` 取的是同一处。
    pub fn message_content(&self, message: &MessageId) -> Result<String, StorageError> {
        self.conn
            .query_row(
                "SELECT COALESCE(
                     (SELECT json_extract(p.body, '$.text') FROM message_parts p
                       WHERE p.message_id = m.id AND p.kind = 'text' ORDER BY p.ord LIMIT 1),
                     '')
                   FROM messages m WHERE m.id = ?1",
                [message.to_string()],
                |row| row.get(0),
            )
            .map_err(|_| StorageError::Inconsistent(format!("消息 {message} 不存在")))
    }

    /// 改会话标题（0.15d）。**不动 `updated_at`**：改名不是"会话有活动"，
    /// 让它在列表里跳到最上面，用户会以为多了新消息。
    pub fn rename_conversation(&self, session: SessionId, title: &str) -> Result<(), StorageError> {
        self.ensure_writable(session)?;
        let title = title.trim();
        if title.is_empty() {
            return Err(StorageError::Inconsistent("标题不能是空的".to_string()));
        }
        let changed = self.conn.execute(
            "UPDATE conversations SET title = ?1 WHERE id = ?2",
            params![title, session.to_string()],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
        }
        if self.sync_dir.is_some() {
            self.emit_op(Op::new(
                &self.device,
                OpBody::ConvRename {
                    session: session.to_string(),
                    title: title.to_string(),
                },
            ));
        }
        Ok(())
    }

    /// 删一个会话（0.15d）。
    ///
    /// 消息、版本、分界线、编辑审计都靠外键 `ON DELETE CASCADE` 跟着走；
    /// **`archive` 与 `events` 没有外键**，得自己删——不然库里会留下
    /// "指不出来的东西"（铁律 ②），备份也会越带越大。
    ///
    /// 返回 `false` = 本来就没有这个会话（不算错：两个入口同时点的情况真实存在）。
    pub fn delete_conversation(&mut self, session: SessionId) -> Result<bool, StorageError> {
        Ok(self
            .delete_conversations(&[session])?
            .pop()
            .unwrap_or(false))
    }

    /// 一批会话一起删（D354）：**一次事务**，库里要么全改、要么一条没动。
    ///
    /// 为什么要有它：界面上一次多选删十个，挨个调 `delete_conversation` 会让每个会话
    /// 各付一次 `open` 的代价（`quick_check` + L3 全表扫）。15.8 MB 的库上那是
    /// 每个约 500 ms，十个五秒；真正删数据的部分一个只要几十毫秒。
    ///
    /// 目录（`sessions/<会话 id>/`）在**提交之后**才删：事务里删盘上文件的话，
    /// 回滚了库里还在、图没了——那正是"消息还在、图没了"的老账。
    pub fn delete_conversations(
        &mut self,
        sessions: &[SessionId],
    ) -> Result<Vec<bool>, StorageError> {
        if sessions.is_empty() {
            return Ok(Vec::new());
        }
        for session in sessions {
            self.ensure_writable(*session)?;
        }
        let tx = self.conn.unchecked_transaction()?;
        let mut deleted = Vec::with_capacity(sessions.len());
        for session in sessions {
            deleted.push(delete_conversation_rows(&tx, *session)?);
        }
        tx.commit()?;
        for (session, removed) in sessions.iter().zip(deleted.iter()) {
            if *removed {
                // 附件 / 文件 / 暂存 / 归档目录跟着会话走（D216 / D294 / D317）：
                // 库里删干净了，盘上也不该留孤儿。
                let _ = std::fs::remove_dir_all(self.session_dir(*session));
                if self.sync_dir.is_some() {
                    self.emit_op(Op::new(
                        &self.device,
                        OpBody::ConvDelete {
                            session: session.to_string(),
                        },
                    ));
                }
            }
        }
        Ok(deleted)
    }

    /// 复制一个会话（0.15d / D207）：新建一个会话，把消息按原顺序整份拷过去。
    ///
    /// 为什么走 `load_units` → 按新会话重赋 id → `append_unit`，而不是一条
    /// `INSERT ... SELECT`：单元是"调用 + 结果成对闭合"的整体，直接抄 SQL 会绕过
    /// `validate()` 与 `append_unit` 自带的写后读回比对；抄漏一行就是铁律 ② 里的
    /// "不可见消息"。
    ///
    /// **不复制**的东西，理由各自不同：
    /// - 分界线：`summary_ref` 指向原会话压出来的摘要，搬过去就悬空（`load_window` 会直接报错）；
    /// - 置顶位：那是"我怎么看这个列表"，不是会话本身的事实；
    /// - 草稿：根本不在库里（`DraftStore` 走 SharedPreferences）。
    ///
    /// **附件跟着走**（D552）：`sessions/<会话>/images/` 与 `chat/attachments/` 里那份字节
    /// 也要在副本目录下落一份。不搬的话副本里那条消息还在、图没了——库里指着一份不存在的东西，
    /// 正是铁律 ② 要挡的那种"界面上指不出来"。
    ///
    /// 标题：调用方给了非空就用它，否则「原标题 副本」。给这个默认值是因为
    /// 列表里两条同名会话根本分不出哪条是新的。
    pub fn copy_conversation(
        &mut self,
        session: SessionId,
        title: Option<&str>,
    ) -> Result<SessionId, StorageError> {
        self.copy_with_scope(session, CopyScope::All, title, "副本")
            .map(|outcome| outcome.session)
    }

    /// 只把选中的那几条消息复制到一条新会话（D552，界面上的「复制到新会话」）。
    ///
    /// 与「分支」的区别是判据不同：分支是"从这条往前都算"，这里是"就这几条，
    /// 中间隔着的不要"。所以 `seq` 与 `logical_clock` 都要**重排成 1..N**——
    /// 原样留着会跳号（选第 2、第 7 条），而 `seq` 是消息 id 的一部分，
    /// 跳号的库读出来是对的、只是难认；重排之后副本自己是一条干净的会话。
    ///
    /// 顺序按 `ids` 给的顺序：界面传进来时已经按 `seq` 排过（用户看到的就是那个顺序）。
    /// 同一条重复给只算一次。
    pub fn copy_messages(
        &mut self,
        session: SessionId,
        ids: Vec<MessageId>,
        title: Option<&str>,
    ) -> Result<BranchOutcome, StorageError> {
        if ids.is_empty() {
            return Err(StorageError::Inconsistent(
                "没有选中任何消息：先勾一条".to_string(),
            ));
        }
        self.copy_with_scope(session, CopyScope::Only(ids), title, "节选")
    }

    /// 从某条消息**分叉**（D512）：把这条消息（含）之前的单元整份复制到一条新会话。
    ///
    /// 为什么是"复制"而不是"引用"：分支之后两边会各自往下长，引用的话改一边另一边跟着变
    /// ——那不是分支，是同一个会话的两个视图。`copy_conversation` 早就是这么做的（D207），
    /// 这里只多一个"到哪条为止"。
    ///
    /// 切点按**单元**算，不按消息：一个单元是"一轮"，从中间切开会让那一轮的工具结果
    /// 与正文分家（`unit_closed` 也会对不上）。用户点的那条消息属于哪个单元，就切到那个单元。
    pub fn branch_conversation(
        &mut self,
        session: SessionId,
        upto: MessageId,
        title: Option<&str>,
    ) -> Result<BranchOutcome, StorageError> {
        self.copy_with_scope(session, CopyScope::Upto(upto), title, "分支")
    }

    fn copy_with_scope(
        &mut self,
        session: SessionId,
        scope: CopyScope,
        title: Option<&str>,
        suffix: &str,
    ) -> Result<BranchOutcome, StorageError> {
        let found: Option<(String, String, String, Option<String>)> = self
            .conn
            .query_row(
                "SELECT title, device_origin, assistant_id, model FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
            )
            .optional()?;
        let (source_title, device, assistant, model) =
            found.ok_or_else(|| StorageError::Inconsistent(format!("会话 {session} 不存在")))?;

        let all_units = self.load_units(session)?;
        let mut units = all_units.clone();
        // 只有「节选」要重排号：另外两种是"整条的前缀"，原号留着才对得上。
        let mut renumber = false;
        match &scope {
            CopyScope::All => {}
            CopyScope::Upto(upto) => {
                if upto.session() != session {
                    return Err(StorageError::Inconsistent(format!(
                        "消息 {upto} 不属于会话 {session}"
                    )));
                }
                // 切点：这条消息所在单元的 seq。找不到就是库不一致——不猜一个位置切下去。
                let cutoff: Option<i64> = self
                    .conn
                    .query_row(
                        "SELECT seq FROM messages WHERE id = ?1",
                        [upto.to_string()],
                        |row| row.get(0),
                    )
                    .optional()?;
                let cutoff = cutoff.ok_or_else(|| {
                    StorageError::Inconsistent(format!("消息 {upto} 不存在：分不清切在哪儿"))
                })?;
                units.retain(|unit| unit.id.seq() as i64 <= cutoff);
                if units.is_empty() {
                    return Err(StorageError::Inconsistent(format!(
                        "消息 {upto} 之前没有任何单元：分不出一个分支"
                    )));
                }
            }
            CopyScope::Only(ids) => {
                renumber = true;
                let mut picked: Vec<AtomicUnit> = Vec::new();
                for id in ids {
                    if id.session() != session {
                        return Err(StorageError::Inconsistent(format!(
                            "消息 {id} 不属于会话 {session}"
                        )));
                    }
                    let unit = all_units
                        .iter()
                        .find(|unit| unit.messages.iter().any(|message| &message.id == id))
                        .ok_or_else(|| {
                            StorageError::Inconsistent(format!(
                                "消息 {id} 不在会话 {session} 里：勾中的那条可能已经被删了"
                            ))
                        })?;
                    // 同一条给两次只算一次（界面那边是多选，理论上不会重复，这里不赌）。
                    if picked.iter().any(|kept| kept.id == unit.id) {
                        continue;
                    }
                    // 带着没结果的调用进库会被 `append_unit` 拦下，但那时报的是单元 id；
                    // 这里点名是哪条消息——用户勾的是一条消息，不是单元。
                    if let Some(call) = unit.pending_calls().first() {
                        return Err(StorageError::Inconsistent(format!(
                            "消息 {id} 的调用 {call} 还没有结果，不能复制：只存结束，不存进行时"
                        )));
                    }
                    picked.push(unit.clone());
                }
                if picked.is_empty() {
                    return Err(StorageError::Inconsistent(
                        "没有选中任何消息：先勾一条".to_string(),
                    ));
                }
                units = picked;
            }
        }
        let copy_title = match title.map(str::trim) {
            Some(given) if !given.is_empty() => given.to_string(),
            _ => format!("{source_title} {suffix}"),
        };
        let target = self.create_conversation(&copy_title, &device, &assistant)?;
        // 旧 id → 新 id：搬附件时按这张表挂到副本的那条消息上。
        let mut renamed: Vec<(MessageId, MessageId)> = Vec::new();
        // 重排用的游标：按**消息**走。单元 id 的 seq 必须等于它首条消息的 seq
        // （`MessageId::unit()` 就是这么算的），所以先给消息排号，再拿第一条的号当单元号。
        let mut next = 0u64;
        for unit in &units {
            let mut copy = unit.clone();
            let mut seqs: Vec<u64> = Vec::with_capacity(copy.messages.len());
            for message in copy.messages.iter_mut() {
                let message_seq = if renumber {
                    next += 1;
                    next
                } else {
                    message.id.seq()
                };
                seqs.push(message_seq);
                message.id = MessageId::new(target, message_seq);
                if renumber {
                    message.logical_clock = LogicalClock::new(message_seq);
                }
            }
            let first = seqs.first().copied().unwrap_or(unit.id.seq());
            let new_unit = UnitId::new(target, first);
            copy.id = new_unit.clone();
            // 单元的时钟跟着**首条消息**走：`validate()` 要求单元内严格递增，
            // 而首条就是下界。重排时消息已经各就各位，这里只把单元那一格对齐。
            copy.logical_clock = LogicalClock::new(first);
            for message in copy.messages.iter_mut() {
                message.unit_id = new_unit.clone();
            }
            renamed.extend(
                unit.messages
                    .iter()
                    .map(|message| message.id.clone())
                    .zip(copy.messages.iter().map(|message| message.id.clone())),
            );
            self.append_unit(target, &copy)?;
        }
        // 附件（D552）：字节在盘上、库里只有路径，所以两边都要落一份。
        self.clone_attachments(target, &renamed)?;
        // 归档（D317）：副本里的标记行写着 `/archive/<hex>.txt`，那条文件在这个会话的
        // 目录下也得有一份。ref 是内容寻址的全局主键，内容本来就还在库里，照抄一份即可——
        // 不抄的话，副本里每一处"已归档"都会变成"取不到了"。
        let refs: Vec<String> = {
            let mut stmt = self.conn.prepare(
                "SELECT DISTINCT archived_ref FROM messages
                 WHERE conv_id = ?1 AND archived_ref IS NOT NULL",
            )?;
            let rows = stmt.query_map([target.to_string()], |row| row.get::<_, String>(0))?;
            let mut out = Vec::new();
            for row in rows {
                out.push(row?);
            }
            out
        };
        for text in refs {
            let Ok(reference) = text.parse::<ArchiveRef>() else {
                continue;
            };
            if let Ok(entry) = self.fetch_archive(&reference) {
                self.materialize_archive(target, &entry)?;
            }
        }
        // 模型跟着走：副本第一次发消息时用的是"原来那个"，而不是供应商的第一个模型（D205）。
        if let Some(model) = model {
            self.set_conversation_model(target, &model)?;
        }
        Ok(BranchOutcome {
            session: target,
            title: copy_title,
            units: units.len(),
        })
    }

    /// 把 `pairs`（旧消息 id → 新消息 id）上挂着的附件照抄一份到 `target` 的目录下（D552）。
    ///
    /// 为什么不复用 `put_attachment` / `put_file_attachment`：那两个是**收新东西**的入口，
    /// 会重新校验 mime 与大小。这里的字节已经在库里通过过一次校验了，再挡一道只会让
    /// "一张能看见的图复制不过去"。落点仍然用同一套目录函数，所以文件页与存储页照旧翻得到。
    ///
    /// 读字节优先走 `path`（D216 之后的正常形状），老库的 BLOB 行读 `bytes`。
    /// 库写入失败就把刚落下的文件删掉——不留没人认领的字节。
    fn clone_attachments(
        &mut self,
        target: SessionId,
        pairs: &[(MessageId, MessageId)],
    ) -> Result<usize, StorageError> {
        let mut copied = 0;
        for (old, new) in pairs {
            type Row = (
                String,
                String,
                String,
                i64,
                Option<Vec<u8>>,
                Option<String>,
                String,
            );
            let rows: Vec<Row> = {
                let mut stmt = self.conn.prepare(
                    "SELECT id, COALESCE(name, ''), mime, size, bytes, path, kind
                       FROM attachments WHERE message_id = ?1 ORDER BY created_at ASC, id ASC",
                )?;
                let mapped = stmt.query_map([old.to_string()], |row| {
                    Ok((
                        row.get(0)?,
                        row.get(1)?,
                        row.get(2)?,
                        row.get(3)?,
                        row.get(4)?,
                        row.get(5)?,
                        row.get(6)?,
                    ))
                })?;
                let mut out = Vec::new();
                for row in mapped {
                    out.push(row?);
                }
                out
            };
            for (_old_id, name, mime, size, bytes, path, kind) in rows {
                let data = match (&path, &bytes) {
                    (Some(path), _) => std::fs::read(path).map_err(|error| {
                        StorageError::Inconsistent(format!(
                            "附件 {_old_id} 的文件读不出来（{path}）：{error}"
                        ))
                    })?,
                    (None, Some(bytes)) => bytes.clone(),
                    (None, None) => {
                        return Err(StorageError::Inconsistent(format!(
                            "附件 {_old_id} 既没有路径也没有字节"
                        )))
                    }
                };
                let id = Uuid::now_v7().to_string();
                let file = if kind == "file" {
                    let short = &id[id.len().saturating_sub(8)..];
                    let dir = self.chat_dir(target).join(CHAT_ATTACHMENTS_DIR);
                    std::fs::create_dir_all(&dir)?;
                    dir.join(format!("{short}-{name}"))
                } else {
                    let dir = self.attachment_dir(target);
                    std::fs::create_dir_all(&dir)?;
                    dir.join(format!("{id}.{}", extension_for(&mime)))
                };
                std::fs::write(&file, &data)?;
                let written = file.to_string_lossy().to_string();
                let inserted = self.conn.execute(
                    "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
                     VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7, ?8, ?9)",
                    params![
                        id,
                        target.to_string(),
                        new.to_string(),
                        name,
                        mime,
                        written,
                        size,
                        crate::validate::now_ms(),
                        kind,
                    ],
                );
                if let Err(error) = inserted {
                    let _ = std::fs::remove_file(&file);
                    return Err(error.into());
                }
                copied += 1;
            }
        }
        Ok(copied)
    }

    /// 存一张图片（D208 / D216）。返回附件 id。
    ///
    /// **字节落到会话私有目录**（`<库目录>/sessions/<会话>/images/<id>.<ext>`），
    /// 库里只留路径：工作区的文件工具能直接读它，备份也只需要带上这个目录。
    ///
    /// 校验三样：`mime` 必须是 `image/…`、字节非空且不超上限、消息真的属于这个会话。
    /// 第三条不能省——写进去一条挂在不存在的消息上的附件，就是"界面上指不出来的数据"（铁律 ②）。
    pub fn put_attachment(
        &mut self,
        session: SessionId,
        message: &MessageId,
        mime: &str,
        bytes: &[u8],
    ) -> Result<String, StorageError> {
        let mime = mime.trim();
        if message.session() != session {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message} 不属于会话 {session}"
            )));
        }
        let owned: Option<i64> = self
            .conn
            .query_row(
                "SELECT 1 FROM messages WHERE id = ?1 AND conv_id = ?2",
                params![message.to_string(), session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        if owned.is_none() {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message} 不在会话 {session} 里，图片没地方挂"
            )));
        }

        let (id, path) = self.stage_image_file(session, mime, bytes)?;

        let created_at = crate::validate::now_ms();
        let inserted = self.conn.execute(
            "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
             VALUES (?1, ?2, ?3, '', ?4, NULL, ?5, ?6, ?7, 'image')",
            params![
                id,
                session.to_string(),
                message.to_string(),
                mime,
                path,
                bytes.len() as i64,
                created_at,
            ],
        );
        if let Err(error) = inserted {
            // 库里没写进去就把盘上那份删掉，别留一个没人认领的文件。
            let _ = std::fs::remove_file(&path);
            return Err(error.into());
        }
        self.emit_blob_add(
            session,
            &id,
            message,
            "",
            mime,
            "image",
            bytes.len() as i64,
            created_at,
            bytes,
        );
        Ok(id)
    }

    /// 存一份文件（D337）：落到会话自己的 `chat/attachments/`（D423），库里只留文件名与路径。
    ///
    /// **原文件名要留**：界面上那块芯片显示的是用户认得出的名字，模型按
    /// `/chat/attachments/<落盘名>` 读的也是它。落盘的名字前面加一段附件 id 防重名，
    /// 后面保留原名的可见部分（去掉路径分隔符与控制字符——文件名里带 `/`
    /// 会写进别的目录，那是这一层唯一的安全边界）。
    pub fn put_file_attachment(
        &mut self,
        session: SessionId,
        message: &MessageId,
        name: &str,
        mime: &str,
        bytes: &[u8],
    ) -> Result<String, StorageError> {
        let mime = mime.trim();
        if message.session() != session {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message} 不属于会话 {session}"
            )));
        }
        let owned: Option<i64> = self
            .conn
            .query_row(
                "SELECT 1 FROM messages WHERE id = ?1 AND conv_id = ?2",
                params![message.to_string(), session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        if owned.is_none() {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message} 不在会话 {session} 里，文件没地方挂"
            )));
        }

        let (id, name, path) = self.stage_file_file(session, name, bytes)?;

        let created_at = crate::validate::now_ms();
        let inserted = self.conn.execute(
            "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7, ?8, 'file')",
            params![
                id,
                session.to_string(),
                message.to_string(),
                name,
                mime,
                path,
                bytes.len() as i64,
                created_at,
            ],
        );
        if let Err(error) = inserted {
            let _ = std::fs::remove_file(&path);
            return Err(error.into());
        }
        self.emit_blob_add(
            session,
            &id,
            message,
            &name,
            mime,
            "file",
            bytes.len() as i64,
            created_at,
            bytes,
        );
        Ok(id)
    }

    /// 一条消息带的文件（D337）：只给元数据，内容由文件工具按 `/chat` 读。
    ///
    /// `relative` 是**相对会话 `chat/` 的整段路径**（D423）：新附件算出 `attachments/<名>`，
    /// 老的平铺行算出裸文件名。两种都认，所以不必迁库、也不必改历史正文。
    pub fn files_for(&self, message: &MessageId) -> Result<Vec<FileAttachment>, StorageError> {
        let root = self.chat_dir(message.session());
        let mut stmt = self.conn.prepare(
            "SELECT id, COALESCE(name, ''), mime, size, path FROM attachments
             WHERE message_id = ?1 AND kind = 'file'
             ORDER BY created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([message.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i64>(3)?,
                row.get::<_, Option<String>>(4)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, name, mime, size, path) = row?;
            let relative = path
                .as_deref()
                .and_then(|full| chat_relative(&root, std::path::Path::new(full)))
                .unwrap_or_else(|| name.clone());
            out.push(FileAttachment {
                id,
                name,
                mime,
                size: size as u64,
                relative,
            });
        }
        Ok(out)
    }

    /// 一个会话里所有附件的元数据（不带字节）：消息区画缩略图前先知道"哪条有几个"。
    pub fn attachments_of(&self, session: SessionId) -> Result<Vec<AttachmentInfo>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, message_id, COALESCE(name, ''), mime, size, kind, path FROM attachments
             WHERE conv_id = ?1 ORDER BY created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([session.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
                row.get::<_, String>(5)?,
                row.get::<_, Option<String>>(6)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, message, name, mime, size, kind, path) = row?;
            out.push(AttachmentInfo {
                id,
                message: MessageId::from_str_value(&message).map_err(StorageError::Inconsistent)?,
                name,
                mime,
                size: size as u64,
                kind,
                path,
            });
        }
        Ok(out)
    }

    /// **一条消息**的附件（D446）：删消息之前要先记下它们的路径。
    ///
    /// 为什么不复用 `attachments_of(session)` 再过滤：那个按会话查全部附件，
    /// 一条消息一条地删时会变成"每删一条扫一遍全表"。这一条走 `message_id` 索引。
    pub fn attachments_of_message(
        &self,
        message: &MessageId,
    ) -> Result<Vec<AttachmentInfo>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, message_id, COALESCE(name, ''), mime, size, kind, path FROM attachments
             WHERE message_id = ?1 ORDER BY created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([message.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
                row.get::<_, String>(5)?,
                row.get::<_, Option<String>>(6)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, message_text, name, mime, size, kind, path) = row?;
            out.push(AttachmentInfo {
                id,
                message: MessageId::from_str_value(&message_text)
                    .map_err(StorageError::Inconsistent)?,
                name,
                mime,
                size: size as u64,
                kind,
                path,
            });
        }
        Ok(out)
    }

    /// 全部附件（带会话标题）：存储管理页用（D216）。
    pub fn all_attachments(&self) -> Result<Vec<StoredAttachment>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT a.id, a.conv_id, a.message_id, COALESCE(a.name, ''), a.mime, a.size, a.path,
                    COALESCE(c.title, ''), a.kind
             FROM attachments a
             LEFT JOIN conversations c ON c.id = a.conv_id
             ORDER BY a.created_at DESC, a.id DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(StoredAttachment {
                id: row.get(0)?,
                conversation: row.get(1)?,
                conversation_title: row.get(7)?,
                message: row.get(2)?,
                name: row.get(3)?,
                mime: row.get(4)?,
                size: row.get::<_, i64>(5)? as u64,
                path: row.get(6)?,
                kind: row.get(8)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    /// 取一张图片的字节（D208）。找不到就报错，不返回空图——
    /// 空图在界面上是一块灰，比报错更难查。
    ///
    /// 老数据（v10 及以前）把字节存在库里：这里顺手搬到盘上并清空 BLOB（D216），
    /// 搬不动也照常返回——读图不该因为"整理"失败而失败。
    /// 这条附件在不在（D248）。`View-Media` 的清单里可能留着一张已经被删掉的图——
    /// 那不是错误，跳过就行；用一句话去匹配 `Inconsistent` 的文案才是错误。
    pub fn has_attachment(&self, id: &str) -> Result<bool, StorageError> {
        let found: Option<i64> = self
            .conn
            .query_row("SELECT 1 FROM attachments WHERE id = ?1", [id], |row| {
                row.get(0)
            })
            .optional()?;
        Ok(found.is_some())
    }

    pub fn attachment(&self, id: &str) -> Result<(String, Vec<u8>), StorageError> {
        type Row = (String, Option<Vec<u8>>, Option<String>, String);
        let found: Option<Row> = self
            .conn
            .query_row(
                "SELECT mime, bytes, path, conv_id FROM attachments WHERE id = ?1",
                [id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
            )
            .optional()?;
        let (mime, bytes, path, conv) =
            found.ok_or_else(|| StorageError::Inconsistent(format!("附件 {id} 不存在")))?;
        if let Some(path) = path {
            let data = std::fs::read(&path).map_err(|error| {
                StorageError::Inconsistent(format!("附件 {id} 的文件读不出来（{path}）：{error}"))
            })?;
            return Ok((mime, data));
        }
        let data = bytes
            .ok_or_else(|| StorageError::Inconsistent(format!("附件 {id} 既没有路径也没有字节")))?;
        self.adopt_blob(id, &conv, &mime, &data);
        Ok((mime, data))
    }

    /// 把一条老数据从 BLOB 搬到盘上（D216）。失败就算了——下一次读还会再试。
    fn adopt_blob(&self, id: &str, conv: &str, mime: &str, data: &[u8]) {
        let Ok(session) = conv.parse::<SessionId>() else {
            return;
        };
        let dir = self.attachment_dir(session);
        if std::fs::create_dir_all(&dir).is_err() {
            return;
        }
        let file = dir.join(format!("{id}.{}", extension_for(mime)));
        if std::fs::write(&file, data).is_err() {
            return;
        }
        let path = file.to_string_lossy().to_string();
        let _ = self.conn.execute(
            "UPDATE attachments SET path = ?1, bytes = NULL WHERE id = ?2",
            params![path, id],
        );
    }

    /// 删一张附件（存储管理页）：行与文件一起删。
    pub fn delete_attachment(&mut self, id: &str) -> Result<bool, StorageError> {
        let found: Option<Option<String>> = self
            .conn
            .query_row("SELECT path FROM attachments WHERE id = ?1", [id], |row| {
                row.get(0)
            })
            .optional()?;
        let Some(path) = found else {
            return Ok(false);
        };
        // **行先删**：它才是"这个附件还在不在"的真源。盘上那份可能早就没了
        // （工作区模式下模型可以用工具直接清掉文件），那一行留着就成了
        // "界面上有芯片、点开什么都没有"——正是铁律②要挡的那种。
        self.conn
            .execute("DELETE FROM attachments WHERE id = ?1", [id])?;
        if let Some(path) = path {
            // 盘上那份**先看再删**（D446）：不存在就不调 `remove_file`。
            // 不存在有两种来路，都正常：模型用工作区工具删过；或者这个会话
            // 从没落过盘（老库的 BLOB 行）。这两种情况下"删一个不存在的文件"
            // 不是错误，但**也不该被算成删掉了什么**。
            remove_file_if_exists(&path);
        }
        Ok(true)
    }

    /// **只摘掉库里那一行，不动盘上的文件**（D446）。
    ///
    /// 为什么需要这一支：`allow_new_version` 开着时，编辑消息会**留一个旧版本**，
    /// 而旧版本仍然引用着这份附件。这时把文件删掉，切回旧版本就会看到
    /// "芯片在、点开什么都没有"——那比不删更糟。
    ///
    /// 所以两种语义分开：
    ///
    /// | `allow_new_version` | 调用 | 结果 |
    /// |---|---|---|
    /// | 开 | 本函数 | 行没了（这一版不再带它），文件还在（旧版本还能用） |
    /// | 关 | [`Storage::delete_attachment`] | 行与文件一起没（真的删掉了） |
    ///
    /// 返回是否真的删掉了一行。
    pub fn detach_attachment(&mut self, id: &str) -> Result<bool, StorageError> {
        let changed = self
            .conn
            .execute("DELETE FROM attachments WHERE id = ?1", [id])?;
        Ok(changed > 0)
    }

    /// 一条消息的图片（base64），发请求时用。
    pub fn attachments_for(
        &self,
        message: &MessageId,
    ) -> Result<Vec<(String, String)>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, mime FROM attachments WHERE message_id = ?1 AND kind = 'image'
             ORDER BY created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([message.to_string()], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        let mut ids = Vec::new();
        for row in rows {
            ids.push(row?);
        }
        let mut out = Vec::new();
        for (id, _) in ids {
            let (mime, bytes) = self.attachment(&id)?;
            out.push((mime, nmoi_core::base64::encode(&bytes)));
        }
        Ok(out)
    }

    /// 会话私有目录：`<库目录>/sessions/<会话 id>/images/`。
    ///
    /// 与库同级是刻意的：备份/导出只要带上库和这个目录就齐了；
    /// 会话删掉时整目录一起删（见 `delete_conversation`）。
    pub fn attachment_dir(&self, session: SessionId) -> std::path::PathBuf {
        Self::attachment_dir_at(&self.data_root(), session)
    }

    /// 会话私有目录的**纯函数版**（D490）：`<库目录>/sessions/<会话>/images/`。
    ///
    /// 抽出来是为了让"已经在一个事务里、但手上没有 `&mut Storage`"的调用点
    /// （导入附件那条路）算出**同一个**落点。两处各拼一遍路径，迟早一处漏改，
    /// 而那种错表现为"图导进来了、图片页里没有"。
    pub(crate) fn attachment_dir_at(
        root: &std::path::Path,
        session: SessionId,
    ) -> std::path::PathBuf {
        session_dir_at(root, session).join("images")
    }

    /// 会话自己的 `/chat`（D337）：用户发来的文件落 `attachments/` 那一层（D423），
    /// 模型能写的输出落这一层下面的别处；文件工具按 `/chat/<相对路径>` 读写。
    ///
    /// 与 `images` 同级，删会话时整目录一起删。
    pub fn chat_dir(&self, session: SessionId) -> std::path::PathBuf {
        chat_dir_at(&self.data_root(), session)
    }

    /// 会话自己的暂存目录：`<库目录>/sessions/<会话 id>/tmp/`（D294）。
    ///
    /// 文件工具里的 `/tmp` 落到这儿，容器里的 `/tmp` 挂的也是它；与 `images` 同级，
    /// 删会话时整目录一起删。
    pub fn session_tmp_dir(&self, session: SessionId) -> std::path::PathBuf {
        self.session_dir(session).join("tmp")
    }

    /// 会话的归档目录：`<库目录>/sessions/<会话 id>/archive/`（D317）。
    ///
    /// 文件工具里的 `/archive` 与容器里的 `/archive` 都是它；删会话时整目录一起删。
    pub fn session_archive_dir(&self, session: SessionId) -> std::path::PathBuf {
        self.session_dir(session).join("archive")
    }

    /// 会话的音频目录：`<库目录>/sessions/<会话 id>/audio/`（0.17d）。
    ///
    /// `Speak` 的产物落这儿；与 `images` / `tmp` / `archive` 同级，删会话时整目录一起删。
    pub fn session_audio_dir(&self, session: SessionId) -> std::path::PathBuf {
        self.session_dir(session).join("audio")
    }

    /// 一条归档物化之后落在哪儿：`…/archive/<hex>.txt`。
    ///
    /// 名字由 `ArchiveRef::file_name` 定（去掉 `ref#`），与标记行里那个路径是同一份拼法。
    pub fn archive_file(&self, session: SessionId, reference: &ArchiveRef) -> std::path::PathBuf {
        self.session_archive_dir(session)
            .join(reference.file_name())
    }

    fn session_dir(&self, session: SessionId) -> std::path::PathBuf {
        self.data_root().join("sessions").join(session.to_string())
    }

    /// 这个会话欠着什么（D323）：两种中断都从库里现读，不靠内存标记。
    ///
    /// `summaries` = `archive.note` 还是空串的条数（问过、没写成）。
    /// `incomplete` = 上一轮没说完的消息 id（`messages.incomplete = 1`），按 seq 升序。
    ///
    /// 两样都**不进上下文**：一个是归档列，一个是消息列，`wire` 展开时不看它们。
    pub fn interrupts(&self, session: SessionId) -> Result<SessionInterrupts, StorageError> {
        let summaries: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM archive WHERE conv_id = ?1 AND note = ''",
            [session.to_string()],
            |row| row.get(0),
        )?;
        let mut statement = self.conn.prepare(
            "SELECT id FROM messages WHERE conv_id = ?1 AND incomplete = 1 ORDER BY seq ASC",
        )?;
        let rows = statement.query_map([session.to_string()], |row| row.get::<_, String>(0))?;
        let mut incomplete = Vec::new();
        for row in rows {
            let text = row?;
            if let Ok(id) = MessageId::from_str_value(&text) {
                incomplete.push(id);
            }
        }
        Ok(SessionInterrupts {
            summaries: summaries.max(0) as usize,
            incomplete,
        })
    }

    /// 跨会话只读（D295）要的索引：全部会话的 id 与名字，外加 `sessions/` 这个根。
    ///
    /// 只查两列，不碰消息表——这份索引只在那项开关打开时用一次，几十条会话足够轻。
    pub fn session_index(&self) -> Result<nmoi_core::session::SessionIndex, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, COALESCE(title, ''), COALESCE(assistant, '') FROM conversations",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
            ))
        })?;
        let mut sessions = Vec::new();
        for row in rows {
            sessions.push(row?);
        }
        Ok(nmoi_core::session::SessionIndex::with_assistants(
            self.data_root().join("sessions"),
            sessions,
        ))
    }

    pub(crate) fn data_root(&self) -> std::path::PathBuf {
        self.path
            .parent()
            .map(|parent| parent.to_path_buf())
            .unwrap_or_else(|| std::path::PathBuf::from("."))
    }

    /// 这个会话最近一次用的模型（D101）。`None` = 还没跑过一轮。
    ///
    /// 与"模型叫空串"分开：面板上"未知"和"用了一个没名字的模型"不该显示成一个样子。
    pub fn conversation_model(&self, session: SessionId) -> Result<Option<String>, StorageError> {
        let found: Option<Option<String>> = self
            .conn
            .query_row(
                "SELECT model FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        match found {
            Some(model) => Ok(model),
            None => Err(StorageError::Inconsistent(format!("会话 {session} 不存在"))),
        }
    }

    /// 记下"这个会话现在用哪个模型"。
    ///
    /// 不改 `updated_at`：换模型不是会话活动，列表不该因为它跳到最上面。
    pub fn set_conversation_model(
        &self,
        session: SessionId,
        model: &str,
    ) -> Result<(), StorageError> {
        let changed = self.conn.execute(
            "UPDATE conversations SET model = ?1 WHERE id = ?2",
            params![model, session.to_string()],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
        }
        Ok(())
    }

    /// 记下"这次发送的 request_id 对应哪条用户消息"（D632）。
    ///
    /// `INSERT OR REPLACE`：同一个 id 再落一次（重发同一份请求）以最后一次为准。
    pub fn record_turn_request(
        &self,
        request_id: &str,
        session: SessionId,
        message: &MessageId,
        at: i64,
    ) -> Result<(), StorageError> {
        self.conn.execute(
            "INSERT OR REPLACE INTO turn_requests(request_id, conv_id, message_id, at)
             VALUES (?1, ?2, ?3, ?4)",
            params![request_id, session.to_string(), message.to_string(), at],
        )?;
        Ok(())
    }

    /// 这个 request_id 对应的用户消息还在不在（D632）。
    ///
    /// 连 `messages` 一起查：那条消息被删掉（用户删、撤回、压缩归档）就不算"在"。
    pub fn turn_request_saved(&self, request_id: &str) -> Result<bool, StorageError> {
        let found: Option<i64> = self
            .conn
            .query_row(
                "SELECT 1 FROM turn_requests r
                 JOIN messages m ON m.id = r.message_id
                 WHERE r.request_id = ?1
                 LIMIT 1",
                [request_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    }

    /// 这条会话自己绑的工作区（D271）。`None` = 跟助手。
    pub fn conversation_workspace(
        &self,
        session: SessionId,
    ) -> Result<Option<String>, StorageError> {
        let found: Option<Option<String>> = self
            .conn
            .query_row(
                "SELECT workspace_id FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        found.ok_or_else(|| StorageError::Inconsistent(format!("会话 {session} 不存在")))
    }

    /// 改这条会话自己的工作区（D271）。`None` = 改回跟助手。
    ///
    /// 空串按参数错误拒绝：这一列只有"有"和"没有"两种状态，空串会把它们混成第三种。
    pub fn set_conversation_workspace(
        &self,
        session: SessionId,
        workspace: Option<&str>,
    ) -> Result<(), StorageError> {
        if let Some(id) = workspace {
            if id.trim().is_empty() {
                return Err(StorageError::Inconsistent(
                    "工作区 id 不能是空串：要跟助手就传 None".to_string(),
                ));
            }
        }
        let changed = self.conn.execute(
            "UPDATE conversations SET workspace_id = ?1 WHERE id = ?2",
            params![workspace, session.to_string()],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
        }
        Ok(())
    }

    /// 会话列表（P6.2 / D61）：UI 第一屏要的就是这一页。
    ///
    /// 排序 `updated_at DESC, id DESC`——第二键让同一毫秒建的两个会话也有**确定**顺序
    /// （确定 ≠ 等于创建顺序：UUIDv7 的毫秒内部分是随机的）。
    /// 分页给 `has_more` 而不是总数：多取一行就够判断"还能不能翻"，不用为列表跑一次
    /// 全表 `COUNT(*)`。
    ///
    /// `assistant`（D174）：`Some(id)` = 只看这个助手的会话；`None` = 全都要
    /// （导出、备份、迁移核对这类"不属于某一个助手"的读取用）。
    /// **不给默认值、不偷偷返回全部**：界面忘了传就会当场看见所有会话，
    /// 而不是安静地只显示一半。
    pub fn list_conversations(
        &self,
        assistant: Option<&str>,
        limit: usize,
        offset: usize,
    ) -> Result<ConversationPage, StorageError> {
        let want = limit.max(1);
        let mut stmt = self.conn.prepare(
            "SELECT c.id, c.title, c.created_at, c.updated_at,
                    (SELECT COUNT(*) FROM messages WHERE conv_id = c.id) AS messages,
                    (SELECT COALESCE(SUM(tokens), 0) FROM messages WHERE conv_id = c.id) AS tokens,
                    (SELECT COUNT(*) FROM messages WHERE conv_id = c.id AND incomplete = 1) AS incomplete,
                    (SELECT seq FROM messages WHERE conv_id = c.id ORDER BY seq DESC LIMIT 1) AS last_seq,
                    (SELECT role FROM messages WHERE conv_id = c.id ORDER BY seq DESC LIMIT 1) AS last_role,
                    (SELECT json_extract(p.body, '$.text') FROM message_parts p
                      WHERE p.message_id = (SELECT id FROM messages WHERE conv_id = c.id
                                             ORDER BY seq DESC LIMIT 1)
                      ORDER BY p.ord LIMIT 1) AS last_text,
                    c.model,
                    c.assistant_id,
                    c.device_origin
             FROM conversations c
             WHERE (?3 IS NULL OR c.assistant_id = ?3)
             ORDER BY c.updated_at DESC, c.id DESC
             LIMIT ?1 OFFSET ?2",
        )?;
        let rows = stmt.query_map(
            params![(want + 1) as i64, offset as i64, assistant],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, i64>(5)?,
                    row.get::<_, i64>(6)?,
                    row.get::<_, Option<i64>>(7)?,
                    row.get::<_, Option<String>>(8)?,
                    row.get::<_, Option<String>>(9)?,
                    row.get::<_, Option<String>>(10)?,
                    row.get::<_, String>(11)?,
                    row.get::<_, String>(12)?,
                ))
            },
        )?;

        let mut items = Vec::new();
        for row in rows {
            let (
                id,
                title,
                created_at,
                updated_at,
                messages,
                tokens,
                incomplete,
                last_seq,
                last_role,
                last_text,
                model,
                assistant_id,
                device_origin,
            ) = row?;
            let session = id.parse::<SessionId>().map_err(|error| {
                StorageError::Inconsistent(format!("会话 {id} id 非法：{error}"))
            })?;
            let (preview, truncated) = preview_of(last_text);
            items.push(ConversationSummary {
                id: session,
                title,
                created_at,
                updated_at,
                messages: messages as usize,
                tokens: tokens.max(0) as u64,
                incomplete: incomplete as usize,
                last_seq: last_seq.map(|seq| seq.max(0) as u64),
                last_role,
                last_text: preview,
                last_text_truncated: truncated,
                model,
                assistant_id,
                device_origin,
            });
        }

        let has_more = items.len() > want;
        items.truncate(want);
        Ok(ConversationPage { items, has_more })
    }

    /// 移动会话到另一个助手（D174）：**改归属，不复制**。
    ///
    /// 复制会立刻出现两份"同一个会话"，之后用户改哪一份都说不清哪份才算数；
    /// 而且消息、版本、摘要全要跟着搬，搬漏一条就是"不可见消息"。
    ///
    /// **不动 `updated_at`**：那是"最近说过话"的时间，挪个文件夹不该让它跳到现在。
    /// 代价是到了新助手那边它按原来的时间排在列表里——这正是想要的效果
    /// （用户找的是那条会话，不是"刚挪过来的那条"）。
    pub fn move_conversation(
        &mut self,
        session: SessionId,
        assistant: &str,
    ) -> Result<(), StorageError> {
        if assistant.trim().is_empty() {
            return Err(StorageError::Inconsistent("目标助手的 id 是空的".into()));
        }
        let changed = self.conn.execute(
            "UPDATE conversations SET assistant_id = ?1 WHERE id = ?2",
            params![assistant, session.to_string()],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
        }
        Ok(())
    }

    /// 这个会话属于哪个助手（D174）。会话不在就报错，不返回 `"default"`——
    /// "查不到"和"归在 default"是两件事，混起来会让移动/删除的判断悄悄走错一边。
    pub fn conversation_assistant(&self, session: SessionId) -> Result<String, StorageError> {
        self.conn
            .query_row(
                "SELECT assistant_id FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| row.get::<_, String>(0),
            )
            .optional()?
            .ok_or_else(|| StorageError::Inconsistent(format!("会话 {session} 不存在")))
    }

    /// 某个助手底下有多少个会话（D174：删助手前的闸）。
    ///
    /// 用 `COUNT(*)` 而不是 `list_conversations(Some(id), 1, 0).has_more`：
    /// 界面上要说的是"还有 3 个会话"，不是"不止一个"。
    pub fn count_conversations_of(&self, assistant: &str) -> Result<u64, StorageError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM conversations WHERE assistant_id = ?1",
            [assistant],
            |row| row.get(0),
        )?;
        Ok(count.max(0) as u64)
    }

    pub fn conversation_exists(&self, session: SessionId) -> Result<bool, StorageError> {
        let found: Option<i64> = self
            .conn
            .query_row(
                "SELECT 1 FROM conversations WHERE id = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    }

    /// 追加（或补全）一个原子单元。
    pub fn append_unit(
        &mut self,
        session: SessionId,
        unit: &AtomicUnit,
    ) -> Result<(), StorageError> {
        self.ensure_writable(session)?;
        unit.validate()?;
        // 只存结束（D252）：带着没结果的调用进库，等于把"进行时"存下来了。
        if let Some(call) = unit.pending_calls().first() {
            return Err(StorageError::Inconsistent(format!(
                "单元 {} 的调用 {call} 还没有结果：只存结束，不存进行时",
                unit.id
            )));
        }
        if unit.id.session() != session {
            return Err(StorageError::Inconsistent(format!(
                "单元 {} 不属于会话 {}",
                unit.id, session
            )));
        }

        let tx = self.conn.transaction()?;
        if !conversation_exists_in(&tx, session)? {
            return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
        }

        insert_unit_rows(&tx, session, unit)?;
        tx.execute(
            "UPDATE conversations SET updated_at = ?1 WHERE id = ?2",
            params![crate::validate::now_ms(), session.to_string()],
        )?;

        // 写后读回比对：内容必须与调用方给的一致。
        let reloaded = load_unit_in(&tx, &unit.id)?;
        if &reloaded != unit {
            return Err(StorageError::Inconsistent(format!(
                "单元 {} 写入后读回不一致",
                unit.id
            )));
        }
        tx.commit()?;
        if self.sync_dir.is_some() {
            self.emit_op(Op::new(
                &self.device,
                OpBody::UnitAppend {
                    session: session.to_string(),
                    unit: unit.clone(),
                },
            ));
        }
        Ok(())
    }

    /// 用户这一句 + 附件 + 请求回执，**一个事务**（B2）。
    ///
    /// 顺序是：先把附件字节解出来落盘（事务外，解不开就整批失败），再一个事务里写
    /// 单元、附件行、请求回执；事务失败就把刚落的文件删掉，库里一个字节都没动。
    /// 同一个 `request_id` 已经落过时不再插第二份用户消息——重发拿到的是同一份历史。
    pub fn append_user_turn_with_assets(
        &mut self,
        session: SessionId,
        unit: &AtomicUnit,
        images: &[nmoi_core::message::ImagePart],
        files: &[nmoi_core::message::FilePart],
        request_id: Option<&str>,
        at: i64,
    ) -> Result<(), StorageError> {
        self.ensure_writable(session)?;
        unit.validate()?;
        if let Some(call) = unit.pending_calls().first() {
            return Err(StorageError::Inconsistent(format!(
                "单元 {} 的调用 {call} 还没有结果：只存结束，不存进行时",
                unit.id
            )));
        }
        if unit.id.session() != session {
            return Err(StorageError::Inconsistent(format!(
                "单元 {} 不属于会话 {}",
                unit.id, session
            )));
        }
        let message = unit
            .messages
            .first()
            .map(|message| message.id.clone())
            .ok_or_else(|| StorageError::Inconsistent("用户单元里没有消息".to_string()))?;
        let request_id = request_id.map(str::trim).filter(|id| !id.is_empty());
        if let Some(id) = request_id {
            let saved = self.turn_request_saved(id)?;
            if saved {
                return Ok(());
            }
        }

        struct Staged {
            id: String,
            name: String,
            mime: String,
            kind: &'static str,
            path: String,
            size: i64,
            bytes: Vec<u8>,
        }
        let mut staged: Vec<Staged> = Vec::new();
        let mut written: Vec<String> = Vec::new();
        let created_at = crate::validate::now_ms();
        let stage_result: Result<(), StorageError> = (|| {
            for part in images {
                let bytes = nmoi_core::base64::decode(&part.data).ok_or_else(|| {
                    StorageError::Inconsistent(format!("附件 base64 解不开（消息 {message}）"))
                })?;
                let (id, path) = self.stage_image_file(session, &part.mime, &bytes)?;
                written.push(path.clone());
                staged.push(Staged {
                    id,
                    name: String::new(),
                    mime: part.mime.trim().to_string(),
                    kind: "image",
                    path,
                    size: bytes.len() as i64,
                    bytes,
                });
            }
            for file in files {
                let bytes = nmoi_core::base64::decode(&file.data)
                    .ok_or_else(|| format!("文件 base64 解不开（{}）", file.name))
                    .map_err(StorageError::Inconsistent)?;
                let (id, name, path) = self.stage_file_file(session, &file.name, &bytes)?;
                written.push(path.clone());
                staged.push(Staged {
                    id,
                    name,
                    mime: file.mime.trim().to_string(),
                    kind: "file",
                    path,
                    size: bytes.len() as i64,
                    bytes,
                });
            }
            Ok(())
        })();
        if let Err(error) = stage_result {
            for path in &written {
                let _ = std::fs::remove_file(path);
            }
            return Err(error);
        }

        let write_result: Result<(), StorageError> = (|| {
            let tx = self.conn.transaction()?;
            if !conversation_exists_in(&tx, session)? {
                return Err(StorageError::Inconsistent(format!("会话 {session} 不存在")));
            }
            insert_unit_rows(&tx, session, unit)?;
            for item in &staged {
                tx.execute(
                    "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
                     VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7, ?8, ?9)",
                    params![
                        item.id,
                        session.to_string(),
                        message.to_string(),
                        item.name,
                        item.mime,
                        item.path,
                        item.size,
                        created_at,
                        item.kind,
                    ],
                )?;
            }
            if let Some(id) = request_id {
                tx.execute(
                    "INSERT OR REPLACE INTO turn_requests(request_id, conv_id, message_id, at)
                     VALUES (?1, ?2, ?3, ?4)",
                    params![id, session.to_string(), message.to_string(), at],
                )?;
            }
            tx.execute(
                "UPDATE conversations SET updated_at = ?1 WHERE id = ?2",
                params![crate::validate::now_ms(), session.to_string()],
            )?;
            let reloaded = load_unit_in(&tx, &unit.id)?;
            if &reloaded != unit {
                return Err(StorageError::Inconsistent(format!(
                    "单元 {} 写入后读回不一致",
                    unit.id
                )));
            }
            tx.commit()?;
            Ok(())
        })();
        if let Err(error) = write_result {
            for path in &written {
                let _ = std::fs::remove_file(path);
            }
            return Err(error);
        }

        if self.sync_dir.is_some() {
            self.emit_op(Op::new(
                &self.device,
                OpBody::UnitAppend {
                    session: session.to_string(),
                    unit: unit.clone(),
                },
            ));
        }
        for item in &staged {
            self.emit_blob_add(
                session,
                &item.id,
                &message,
                &item.name,
                &item.mime,
                item.kind,
                item.size,
                created_at,
                &item.bytes,
            );
        }
        Ok(())
    }

    /// 把一张图片写到会话私有目录（B2）：校验 + 落盘，返回 `(附件 id, 路径)`。
    fn stage_image_file(
        &self,
        session: SessionId,
        mime: &str,
        bytes: &[u8],
    ) -> Result<(String, String), StorageError> {
        let mime = mime.trim();
        if !mime.starts_with("image/") {
            return Err(StorageError::Inconsistent(format!(
                "附件只收图片，给的是 {mime:?}"
            )));
        }
        if bytes.is_empty() {
            return Err(StorageError::Inconsistent("图片是空的".to_string()));
        }
        if bytes.len() > MAX_ATTACHMENT_BYTES {
            return Err(StorageError::Inconsistent(format!(
                "图片 {} 字节，超过上限 {}",
                bytes.len(),
                MAX_ATTACHMENT_BYTES
            )));
        }
        let id = Uuid::now_v7().to_string();
        let dir = self.attachment_dir(session);
        std::fs::create_dir_all(&dir)?;
        let file = dir.join(format!("{id}.{}", extension_for(mime)));
        std::fs::write(&file, bytes)?;
        Ok((id, file.to_string_lossy().to_string()))
    }

    /// 把一份文件写到会话自己的 `chat/attachments/`（B2），返回 `(附件 id, 落库名, 路径)`。
    fn stage_file_file(
        &self,
        session: SessionId,
        name: &str,
        bytes: &[u8],
    ) -> Result<(String, String, String), StorageError> {
        let name = sanitize_file_name(name);
        if bytes.is_empty() {
            return Err(StorageError::Inconsistent("文件是空的".to_string()));
        }
        if bytes.len() > MAX_FILE_BYTES {
            return Err(StorageError::Inconsistent(format!(
                "文件 {} 字节，超过上限 {}",
                bytes.len(),
                MAX_FILE_BYTES
            )));
        }
        let id = Uuid::now_v7().to_string();
        let short = &id[id.len().saturating_sub(8)..];
        let relative = format!("{short}-{name}");
        let dir = self.chat_dir(session).join(CHAT_ATTACHMENTS_DIR);
        std::fs::create_dir_all(&dir)?;
        let file = dir.join(relative);
        std::fs::write(&file, bytes)?;
        Ok((id, name, file.to_string_lossy().to_string()))
    }

    /// 追加一条只带报错块的助手消息（D648）：这一轮失败时挂在会话末尾。
    ///
    /// 报错块不进上下文（`wire.rs` 跳过它），界面上点「已读」就整条删掉。
    pub fn append_error_message(
        &mut self,
        session: SessionId,
        code: &str,
        text: &str,
        at: i64,
    ) -> Result<MessageId, StorageError> {
        let last: i64 = self.conn.query_row(
            "SELECT COALESCE(MAX(seq), 0) FROM messages WHERE conv_id = ?1",
            [session.to_string()],
            |row| row.get(0),
        )?;
        let seq = last.max(0) as u64 + 1;
        let id = MessageId::new(session, seq);
        let mut message = Message::text(
            id.clone(),
            Role::Assistant,
            SourceTag::Watch,
            "",
            0,
            at,
            LogicalClock::new(seq),
        );
        message.push_error(code, text, at);
        let unit = AtomicUnit::turn(message)
            .map_err(|error| StorageError::Inconsistent(error.to_string()))?;
        self.append_unit(session, &unit)?;
        Ok(id)
    }

    /// 「已读」（D648）：删掉这条消息上的报错块；整条只剩报错块就连消息一起删。
    pub fn dismiss_error(&mut self, message: &MessageId) -> Result<bool, StorageError> {
        let (unit_text,): (String,) = match self
            .conn
            .query_row(
                "SELECT unit_id FROM messages WHERE id = ?1",
                [message.to_string()],
                |row| Ok((row.get(0)?,)),
            )
            .optional()?
        {
            Some(row) => row,
            None => return Ok(false),
        };
        let unit_id = unit_text
            .parse::<UnitId>()
            .map_err(|error| StorageError::Inconsistent(format!("单元 id 不合法：{error}")))?;
        let unit = self.load_unit(&unit_id)?;
        let Some(original) = unit.messages.iter().find(|row| &row.id == message) else {
            return Ok(false);
        };
        let mut message_row = original.clone();
        let before = message_row.parts().len();
        message_row.remove_parts_by_kind("error");
        if message_row.parts().len() == before {
            return Ok(false);
        }
        let tx = self.conn.transaction()?;
        if message_row.parts().is_empty() {
            tx.execute(
                "DELETE FROM message_versions WHERE message_id = ?1",
                [message.to_string()],
            )?;
            tx.execute(
                "DELETE FROM edits WHERE message_id = ?1",
                [message.to_string()],
            )?;
            tx.execute(
                "DELETE FROM messages WHERE id = ?1 AND conv_id = ?2",
                params![message.to_string(), message.session().to_string()],
            )?;
        } else {
            message_row.revision = message_row.revision.saturating_add(1);
            tx.execute(
                "UPDATE messages SET revision = ?1 WHERE id = ?2",
                params![message_row.revision, message.to_string()],
            )?;
            crate::parts::write_parts(&tx, &message_row)?;
        }
        tx.commit()?;
        Ok(true)
    }

    pub fn load_units(&self, session: SessionId) -> Result<Vec<AtomicUnit>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, unit_id, unit_kind, unit_closed, seq, role, source,
                    form, tokens, created_at, logical_clock, archived_ref, protected, pinned,
                    locked, revision, tool_call_id, incomplete, changes_json,
                    usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning
             FROM messages WHERE conv_id = ?1 ORDER BY seq ASC",
        )?;
        let rows = stmt.query_map([session.to_string()], row_to_message)?;
        let mut messages: Vec<Message> = Vec::new();
        for row in rows {
            messages.push(row?);
        }
        drop(stmt);
        let parts = crate::parts::read_parts(
            &mut self.conn.prepare(
                "SELECT p.message_id, p.part_id, p.kind, p.body
                   FROM message_parts p JOIN messages m ON m.id = p.message_id
                  WHERE m.conv_id = ?1 ORDER BY p.message_id, p.ord",
            )?,
            &session.to_string(),
        )?;
        for message in &mut messages {
            if let Some(list) = parts.get(&message.id.to_string()) {
                message.set_parts(list.clone());
            }
        }
        let mut units: Vec<AtomicUnit> = Vec::new();
        for message in messages {
            match units.last_mut() {
                Some(unit) if unit.id == message.unit_id => unit.messages.push(message),
                _ => {
                    let kind = unit_kind_for(&self.conn, &message.unit_id)?;
                    let unit = AtomicUnit {
                        id: message.unit_id.clone(),
                        kind,
                        created_at: message.created_at,
                        logical_clock: message.logical_clock,
                        messages: vec![message],
                    };
                    units.push(unit);
                }
            }
        }
        for unit in &units {
            unit.validate()?;
        }
        Ok(units)
    }

    pub fn load_unit(&self, unit_id: &UnitId) -> Result<AtomicUnit, StorageError> {
        load_unit_in(&self.conn, unit_id)
    }

    /// 一页单元（D355）：`before` 之前（不含）**最后** `limit` 个单元，按 seq 升序给出。
    ///
    /// `before = None` 就是"最新一页"（首屏）。`next_before` 交给下一次调用，往上翻。
    ///
    /// 为什么要有它：`load_units` 一次把整条历史读进内存，界面再 `take` 最后 80 个——
    /// 800 条消息的会话在桌面量到 219 ms，手机上更慢，而首屏真正要画的只有一屏。
    ///
    /// 单元是**连续**的（`append_unit` 按 seq 依次写），所以"最后 N 个单元"等同于
    /// 一个 seq 区间：按 `MIN(seq)` 分组取 N 个 unit_id，再取这些单元的全部行。
    /// 整条会话的迷你地图（D365）：一条单元一行，不带正文。
    ///
    /// 读的是 `messages.preview`（写入时算好的那一列），所以几千条也只有几十 KB；
    /// 正文一百多 KB 的那种消息不会在这里被碰。
    pub fn unit_previews(&self, session: SessionId) -> Result<Vec<UnitPreview>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT unit_id, role, created_at, preview, seq FROM messages
              WHERE conv_id = ?1 ORDER BY seq ASC",
        )?;
        let rows = stmt.query_map([session.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
            ))
        })?;
        let mut out: Vec<UnitPreview> = Vec::new();
        for row in rows {
            let (unit, role, at, preview, seq) = row?;
            match out.last_mut() {
                Some(last) if last.unit == unit => {
                    // 工具单元的第一条往往没有正文：谁先有正文，就用谁的开头。
                    if last.preview.is_empty() {
                        last.preview = preview;
                    }
                }
                _ => out.push(UnitPreview {
                    unit,
                    role,
                    at,
                    preview,
                    first_seq: seq,
                }),
            }
        }
        Ok(out)
    }

    /// 一页单元：`before` 是"比这个 seq 更早"，返回**最后 `limit` 个**（新的在后）。
    pub fn load_units_page(
        &self,
        session: SessionId,
        before: Option<i64>,
        limit: usize,
    ) -> Result<UnitPage, StorageError> {
        self.load_units_window(session, before, limit, false)
    }

    /// 一页单元：`after` 是"比这个 seq 更晚"，返回**最先 `limit` 个**（D365）。
    ///
    /// `after = None` 就是"从头读一页"——位置键的"真正最上方"用它，**一次查询**，
    /// 不逐页往上翻（那是 N 次 open，长会话里要好几秒）。
    pub fn load_units_after(
        &self,
        session: SessionId,
        after: Option<i64>,
        limit: usize,
    ) -> Result<UnitPage, StorageError> {
        self.load_units_window(session, after, limit, true)
    }

    /// 两种翻页的唯一实现：`forward` 只决定"选哪一头、按哪个方向排"。
    fn load_units_window(
        &self,
        session: SessionId,
        cursor: Option<i64>,
        limit: usize,
        forward: bool,
    ) -> Result<UnitPage, StorageError> {
        let session_text = session.to_string();
        let take = limit.max(1) as i64;
        let total_units: i64 = self.conn.query_row(
            "SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?1",
            [&session_text],
            |row| row.get(0),
        )?;

        // 游标是**单元**的序号（那一页最后一个单元的首条 seq），所以过滤必须落在单元上：
        // 先按消息过滤再分组，会把游标那个单元的后几条又捞回来，它带着整个单元重复出现（B5）。
        let units_cte = "WITH units AS (
                SELECT unit_id, MIN(seq) AS first_seq, MAX(seq) AS last_seq
                  FROM messages WHERE conv_id = ?1 GROUP BY unit_id
             )";
        let order = if forward { "ASC" } else { "DESC" };
        let compare = if forward { ">" } else { "<" };
        let bounds = format!(
            "{units_cte}
             SELECT MIN(first_seq), MAX(first_seq), MAX(last_seq) FROM (
                 SELECT first_seq, last_seq FROM units
                  WHERE (?2 IS NULL OR first_seq {compare} ?2)
                  ORDER BY first_seq {order}
                  LIMIT ?3
             )"
        );
        let (first, last_first, last_seq): (Option<i64>, Option<i64>, Option<i64>) = self
            .conn
            .query_row(&bounds, params![session_text, cursor, take], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })?;
        let Some(first) = first else {
            return Ok(UnitPage {
                units: Vec::new(),
                has_more: false,
                next_before: None,
                has_newer: false,
                next_after: None,
                total_units: total_units.max(0) as usize,
                start_index: total_units.max(0) as usize,
            });
        };
        let last = last_first.unwrap_or(first);
        let last_seq = last_seq.unwrap_or(last);

        let page = format!(
            "{units_cte},
             page AS (
                 SELECT unit_id FROM (
                     SELECT unit_id, first_seq FROM units
                      WHERE (?2 IS NULL OR first_seq {compare} ?2)
                      ORDER BY first_seq {order}
                      LIMIT ?3
                 ) ORDER BY first_seq ASC
             )"
        );

        let mut stmt = self.conn.prepare(&format!(
            "{page}
             SELECT m.id, m.unit_id, m.unit_kind, m.unit_closed, m.seq, m.role, m.source,
                    m.form, m.tokens, m.created_at, m.logical_clock, m.archived_ref,
                    m.protected, m.pinned, m.locked, m.revision, m.tool_call_id, m.incomplete,
                    m.changes_json, m.usage_prompt, m.usage_completion, m.usage_cached, m.usage_end,
                    m.usage_reasoning
               FROM messages m JOIN page p ON p.unit_id = m.unit_id
              WHERE m.conv_id = ?1 ORDER BY m.seq ASC"
        ))?;
        let rows = stmt.query_map(params![session_text, cursor, take], |row| {
            // 第 3 列（下标 2）是 `unit_kind`：`row_to_message` 不读它（消息本身不带类型），
            // 这里顺手取出来，省掉"每个单元一条 `unit_kind_for`"的 N+1。
            let message = row_to_message(row)?;
            let kind: String = row.get(2)?;
            Ok((message, kind))
        })?;
        let mut messages: Vec<Message> = Vec::new();
        let mut kinds: std::collections::HashMap<String, UnitKind> =
            std::collections::HashMap::new();
        for row in rows {
            let (message, kind) = row?;
            kinds
                .entry(message.unit_id.to_string())
                .or_insert(UnitKind::parse(&kind).map_err(StorageError::Unit)?);
            messages.push(message);
        }
        drop(stmt);

        let mut parts_stmt = self.conn.prepare(&format!(
            "{page}
             SELECT p.message_id, p.part_id, p.kind, p.body
               FROM message_parts p
               JOIN messages m ON m.id = p.message_id
               JOIN page g ON g.unit_id = m.unit_id
              WHERE m.conv_id = ?1 ORDER BY p.message_id, p.ord"
        ))?;
        let part_rows = parts_stmt.query_map(params![session_text, cursor, take], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?;
        let mut parts: std::collections::HashMap<String, Vec<nmoi_core::message::Part>> =
            std::collections::HashMap::new();
        for row in part_rows {
            let (message, part_id, kind, body) = row?;
            let part = nmoi_core::message::Part::from_body(part_id, &kind, &body)
                .map_err(StorageError::Inconsistent)?;
            parts.entry(message).or_default().push(part);
        }
        drop(parts_stmt);

        for message in &mut messages {
            if let Some(list) = parts.get(&message.id.to_string()) {
                message.set_parts(list.clone());
            }
        }

        let mut units: Vec<AtomicUnit> = Vec::new();
        for message in messages {
            match units.last_mut() {
                Some(unit) if unit.id == message.unit_id => unit.messages.push(message),
                _ => {
                    let kind = kinds
                        .get(&message.unit_id.to_string())
                        .copied()
                        .ok_or_else(|| {
                            StorageError::Inconsistent(format!("单元 {} 没有类型", message.unit_id))
                        })?;
                    let unit = AtomicUnit {
                        id: message.unit_id.clone(),
                        kind,
                        created_at: message.created_at,
                        logical_clock: message.logical_clock,
                        messages: vec![message],
                    };
                    units.push(unit);
                }
            }
        }
        for unit in &units {
            unit.validate()?;
        }

        // 两侧都要报（D365）：一页既可能上面还有更早的，也可能下面还有更新的。
        let has_more: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM messages WHERE conv_id = ?1 AND seq < ?2)",
            params![session_text, first],
            |row| row.get(0),
        )?;
        let has_newer: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM messages WHERE conv_id = ?1 AND seq > ?2)",
            params![session_text, last_seq],
            |row| row.get(0),
        )?;
        let older: i64 = self.conn.query_row(
            "SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?1 AND seq < ?2",
            params![session_text, first],
            |row| row.get(0),
        )?;
        Ok(UnitPage {
            units,
            has_more,
            next_before: Some(first),
            has_newer,
            next_after: Some(last),
            total_units: total_units.max(0) as usize,
            start_index: older.max(0) as usize,
        })
    }

    /// 生效的压缩线**和它盖住几个单元**（D355）。
    ///
    /// 分页之后界面手里只有一页，`effective_divider(&units, …)` 找不到上面那条线，
    /// 「已移走 N 条」就会静默消失。这里用一次计数把它算在库这一层：
    /// `covered` = 首条 seq ≤ `after_seq` 的单元个数，跟 `split_index` 的定义一致。
    pub fn divider_state(
        &self,
        session: SessionId,
    ) -> Result<Option<(Divider, usize)>, StorageError> {
        let lines = self.load_dividers(session)?;
        let Some(best) = lines.iter().max_by_key(|line| line.after_seq) else {
            return Ok(None);
        };
        let covered: i64 = self.conn.query_row(
            "SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?1 AND seq <= ?2",
            params![session.to_string(), best.after_seq as i64],
            |row| row.get(0),
        )?;
        Ok(Some((best.clone(), covered.max(0) as usize)))
    }

    /// 某条消息所在的**整轮**（S1 剩处 / D650）：按「最后一条用户消息」切。
    ///
    /// 返回的 `units` 已按 seq 升序，`messages` 里带全部 parts / 版本 / 附件元数据。
    /// 目标消息不在这个会话里 → `Ok(None)`。
    ///
    /// 为什么要有：`MessageEditScreen` 以前只读尾部 400 单元，更早的消息报「读不到」。
    /// 这里按 seq 直接定位，不翻页、不整条读。
    pub fn load_turn_around(
        &self,
        session: SessionId,
        message: &MessageId,
    ) -> Result<Option<UnitPage>, StorageError> {
        let session_text = session.to_string();
        let (target_seq, target_role): (i64, String) = match self.conn.query_row(
            "SELECT seq, role FROM messages WHERE id = ?1 AND conv_id = ?2",
            params![message.to_string(), session_text],
            |row| Ok((row.get(0)?, row.get(1)?)),
        ) {
            Ok(found) => found,
            Err(rusqlite::Error::QueryReturnedNoRows) => return Ok(None),
            Err(error) => return Err(error.into()),
        };
        // 目标是用户消息：只取它自己（与 Kotlin 的 `turnAround` 同口径）。
        // 否则：从它之前最后一条用户消息起，到下一条用户消息之前（不含）的全部单元。
        let (start_seq, end_seq): (i64, i64) = if target_role == "user" {
            (target_seq, target_seq)
        } else {
            let last_user: i64 = self.conn.query_row(
                "SELECT COALESCE(MAX(seq), 0) FROM messages
                  WHERE conv_id = ?1 AND role = 'user' AND seq <= ?2",
                params![session_text, target_seq],
                |row| row.get(0),
            )?;
            let next_user: Option<i64> = self.conn.query_row(
                "SELECT MIN(seq) FROM messages WHERE conv_id = ?1 AND role = 'user' AND seq > ?2",
                params![session_text, last_user.max(0)],
                |row| row.get(0),
            )?;
            (last_user, next_user.map(|seq| seq - 1).unwrap_or(i64::MAX))
        };
        let units_cte = "WITH units AS (
                SELECT unit_id, MIN(seq) AS first_seq, MAX(seq) AS last_seq
                  FROM messages WHERE conv_id = ?1 GROUP BY unit_id
             )";
        // 这一轮涉及的单元：首条 seq 落在 [start_seq, end_seq] 里；
        // 目标用户消息那一条（end_seq == start_seq）只取它自己那个单元。
        let page = format!(
            "{units_cte},
             page AS (
                 SELECT unit_id FROM units
                  WHERE first_seq >= ?2 AND first_seq <= ?3
                  ORDER BY first_seq ASC
             )"
        );
        let mut stmt = self.conn.prepare(&format!(
            "{page}
             SELECT m.id, m.unit_id, m.unit_kind, m.unit_closed, m.seq, m.role, m.source,
                    m.form, m.tokens, m.created_at, m.logical_clock, m.archived_ref,
                    m.protected, m.pinned, m.locked, m.revision, m.tool_call_id, m.incomplete,
                    m.changes_json, m.usage_prompt, m.usage_completion, m.usage_cached, m.usage_end,
                    m.usage_reasoning
               FROM messages m JOIN page p ON p.unit_id = m.unit_id
              WHERE m.conv_id = ?1 ORDER BY m.seq ASC"
        ))?;
        let rows = stmt.query_map(params![session_text, start_seq, end_seq], |row| {
            let message = row_to_message(row)?;
            let kind: String = row.get(2)?;
            Ok((message, kind))
        })?;
        let mut messages: Vec<Message> = Vec::new();
        let mut kinds: std::collections::HashMap<String, UnitKind> =
            std::collections::HashMap::new();
        for row in rows {
            let (message, kind) = row?;
            kinds
                .entry(message.unit_id.to_string())
                .or_insert(UnitKind::parse(&kind).map_err(StorageError::Unit)?);
            messages.push(message);
        }
        drop(stmt);
        let mut parts_stmt = self.conn.prepare(&format!(
            "{page}
             SELECT p.message_id, p.part_id, p.kind, p.body
               FROM message_parts p
               JOIN messages m ON m.id = p.message_id
               JOIN page g ON g.unit_id = m.unit_id
              WHERE m.conv_id = ?1 ORDER BY p.message_id, p.ord"
        ))?;
        let part_rows = parts_stmt.query_map(params![session_text, start_seq, end_seq], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?;
        let mut parts: std::collections::HashMap<String, Vec<nmoi_core::message::Part>> =
            std::collections::HashMap::new();
        for row in part_rows {
            let (message, part_id, kind, body) = row?;
            let part = nmoi_core::message::Part::from_body(part_id, &kind, &body)
                .map_err(StorageError::Inconsistent)?;
            parts.entry(message).or_default().push(part);
        }
        drop(parts_stmt);
        for message in &mut messages {
            if let Some(list) = parts.get(&message.id.to_string()) {
                message.set_parts(list.clone());
            }
        }
        let mut units: Vec<AtomicUnit> = Vec::new();
        for message in messages {
            match units.last_mut() {
                Some(unit) if unit.id == message.unit_id => unit.messages.push(message),
                _ => {
                    let kind = kinds
                        .get(&message.unit_id.to_string())
                        .copied()
                        .ok_or_else(|| {
                            StorageError::Inconsistent(format!("单元 {} 没有类型", message.unit_id))
                        })?;
                    let unit = AtomicUnit {
                        id: message.unit_id.clone(),
                        kind,
                        created_at: message.created_at,
                        logical_clock: message.logical_clock,
                        messages: vec![message],
                    };
                    units.push(unit);
                }
            }
        }
        for unit in &units {
            unit.validate()?;
        }
        let total_units: i64 = self.conn.query_row(
            "SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?1",
            [&session_text],
            |row| row.get(0),
        )?;
        let first = units.first().map(|unit| unit.messages[0].id.seq() as i64);
        Ok(Some(UnitPage {
            units,
            has_more: false,
            next_before: first,
            has_newer: false,
            next_after: None,
            total_units: total_units.max(0) as usize,
            start_index: 0,
        }))
    }

    /// 一条会话按角色数（S1 剩处）：`SELECT role, COUNT(*) GROUP BY role`。
    ///
    /// 返回 `(unit 数, 各角色消息数)`；`tool` 行只在老库里存在（折行之后工具结果长在调用块上），
    /// 界面把它单列，不并进助手。
    pub fn role_counts(
        &self,
        session: SessionId,
    ) -> Result<(usize, Vec<(String, usize)>), StorageError> {
        let session_text = session.to_string();
        let units: i64 = self.conn.query_row(
            "SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?1",
            [&session_text],
            |row| row.get(0),
        )?;
        let mut stmt = self.conn.prepare(
            "SELECT role, COUNT(*) FROM messages WHERE conv_id = ?1 GROUP BY role ORDER BY role",
        )?;
        let rows = stmt.query_map([&session_text], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })?;
        let mut counts = Vec::new();
        for row in rows {
            let (role, count) = row?;
            counts.push((role, count.max(0) as usize));
        }
        Ok((units.max(0) as usize, counts))
    }

    pub fn message_count(&self, session: SessionId) -> Result<usize, StorageError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE conv_id = ?1",
            [session.to_string()],
            |row| row.get(0),
        )?;
        Ok(count as usize)
    }

    /// 归档写入。按 ref 幂等；同一 ref 的内容若不同（哈希碰撞或被篡改）直接报错。
    pub fn put_archive(
        &mut self,
        session: SessionId,
        entry: ArchiveEntry,
    ) -> Result<ArchiveRef, StorageError> {
        if entry.origin.session != session {
            return Err(StorageError::Inconsistent(format!(
                "归档条目 {} 的来源会话 {} 与目标会话 {} 不一致",
                entry.rf, entry.origin.session, session
            )));
        }
        match self.fetch_archive(&entry.rf) {
            Ok(found) => {
                if found.content != entry.content {
                    return Err(StorageError::Inconsistent(format!(
                        "归档 {} 已存在且内容不同，拒绝覆盖",
                        entry.rf
                    )));
                }
                // 库里已经有了，文件可能被删过（清盘、迁移）——补回来再走。
                // 顺序是"先落文件再认成功"：物化失败就不算这条归档可用，
                // 调用方（`apply_forms`）会退回全文，而不是把内容换成一句取不回来的话。
                self.materialize_archive(session, &entry)?;
                return Ok(entry.rf);
            }
            Err(StorageError::Archive(nmoi_core::archive::ArchiveError::NotFound { .. })) => {}
            Err(err) => return Err(err),
        }

        self.materialize_archive(session, &entry)?;
        self.conn.execute(
            "INSERT INTO archive(ref, conv_id, content, tokens, source, descriptor, protected,
                                  origin_session, origin_message, origin_turn, content_hash,
                                  created_at, note)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
            params![
                entry.rf.to_string(),
                session.to_string(),
                entry.content,
                entry.tokens,
                entry.source.as_str(),
                entry.descriptor,
                if entry.protected { 1 } else { 0 },
                entry.origin.session.to_string(),
                entry.origin.message.to_string(),
                entry.origin.turn,
                entry.content_hash,
                entry.created_at,
                entry.note,
            ],
        )?;
        Ok(entry.rf)
    }

    /// 把一条归档写成文件（D317）：`sessions/<id>/archive/<hex>.txt`，内容逐字节照抄。
    ///
    /// 为什么要有这一步：库里那份只有 core 内部读得到，模型手上只有一行标记。
    /// 物化之后 `read_file` / `grep` / 容器里的 `cat` 都能把它取回来——
    /// 取回不通，F3 的占位符就是"内容被删了，只留一个编号"。
    ///
    /// 失败往上抛：物化失败而库里写着"已归档"，是最坏的一种不一致。
    fn materialize_archive(
        &self,
        session: SessionId,
        entry: &ArchiveEntry,
    ) -> Result<(), StorageError> {
        let path = self.archive_file(session, &entry.rf);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&path, entry.content.as_bytes())?;
        Ok(())
    }

    /// 确定性取回。不做模糊匹配。
    pub fn fetch_archive(&self, reference: &ArchiveRef) -> Result<ArchiveEntry, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT ref, content, tokens, source, descriptor, protected, origin_session,
                    origin_message, origin_turn, content_hash, created_at, note
             FROM archive WHERE ref = ?1",
        )?;
        let mut rows = stmt.query([reference.to_string()])?;
        match rows.next()? {
            Some(row) => Ok(row_to_archive(row)?),
            None => Err(nmoi_core::archive::ArchiveError::NotFound {
                reference: reference.clone(),
            }
            .into()),
        }
    }

    pub fn search_archive(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<ArchiveEntry>, StorageError> {
        let pattern = format!("%{}%", escape_like(query));
        let mut stmt = self.conn.prepare(
            "SELECT ref, content, tokens, source, descriptor, protected, origin_session,
                    origin_message, origin_turn, content_hash, created_at, note
             FROM archive
             WHERE descriptor LIKE ?1 ESCAPE '\\' OR content LIKE ?1 ESCAPE '\\'
             ORDER BY created_at DESC, ref ASC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![pattern, limit as i64], row_to_archive)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    /// 会话搜索（D510）：在**当前版本的正文**里找，返回命中那一条的上下文一段。
    ///
    /// 四件事故意这么定：
    ///
    /// 1. **只搜 `message_parts` 里 `kind='text'` 的那些**（v15 起正文不在 `messages` 上了）。
    ///    思考、工具参数、归档原文都不搜：用户搜的是"我记得我说过那句话"，
    ///    那说的是屏幕上那一份（铁律①）。
    /// 2. **一条消息只出一条命中**。一条消息可能有多个 text 块（工具往返之后又写了一段），
    ///    逐个上报会让同一行在结果里出现好几次，点进去还都是同一处。
    /// 3. **空查询返回空**，不是"全部"：搜索框里一个字都没输时给一屏结果，
    ///    与列表没有区别，用户会以为搜索没生效。
    /// 4. **`LIKE` + 转义**，与 `search_archive` 同一套：中文没有大小写问题，
    ///    英文只有 ASCII 部分不敏感（SQLite 的 `LIKE` 就是这样）。
    ///    上 FTS5 是另一件事，等"搜得慢"真的发生再说。
    pub fn search_messages(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<MessageHit>, StorageError> {
        self.search_messages_in(query, limit, None)
    }

    /// 按助手收窄的会话搜索（S1）：过滤在 SQL 的 `LIMIT` **之前**。
    ///
    /// 以前是先全局取 50 个命中、再拿这 50 条的会话 id 去筛助手——
    /// 另一个助手占满最近 50 条时，当前助手一条都搜不出来。
    pub fn search_messages_in(
        &self,
        query: &str,
        limit: usize,
        assistant: Option<&str>,
    ) -> Result<Vec<MessageHit>, StorageError> {
        let needle = query.trim();
        if needle.is_empty() || limit == 0 {
            return Ok(Vec::new());
        }
        let assistant = assistant.map(str::trim).filter(|id| !id.is_empty());
        let pattern = format!("%{}%", escape_like(needle));
        let mut stmt = self.conn.prepare(
            "SELECT m.conv_id, c.title, m.id, m.seq, m.role,
                    json_extract(p.body, '$.text'), m.created_at
             FROM message_parts p
             JOIN messages m ON m.id = p.message_id
             JOIN conversations c ON c.id = m.conv_id
             WHERE p.kind = 'text'
               AND json_valid(p.body)
               AND json_extract(p.body, '$.text') LIKE ?1 ESCAPE '\\'
               AND (?3 IS NULL OR c.assistant_id = ?3)
             ORDER BY m.created_at DESC, m.seq DESC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![pattern, (limit * 4) as i64, assistant], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i64>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, String>(5)?,
                row.get::<_, i64>(6)?,
            ))
        })?;
        let mut out: Vec<MessageHit> = Vec::new();
        let mut seen: Vec<String> = Vec::new();
        for row in rows {
            let (session, title, id, seq, role, content, at) = row?;
            // 同一条消息的第二个 text 块：已经在结果里了，跳过。
            if seen.iter().any(|known| known == &id) {
                continue;
            }
            let session = session.parse::<SessionId>().map_err(|error| {
                StorageError::Inconsistent(format!("会话 id 不合法（{session}）：{error}"))
            })?;
            let message = id.parse::<MessageId>().map_err(|error| {
                StorageError::Inconsistent(format!("消息 id 不合法（{id}）：{error}"))
            })?;
            seen.push(id);
            out.push(MessageHit {
                session,
                title,
                message,
                seq,
                role,
                snippet: nmoi_core::search::snippet_around(
                    &content,
                    needle,
                    nmoi_core::search::SNIPPET_BEFORE,
                    nmoi_core::search::SNIPPET_AFTER,
                ),
                at,
            });
            if out.len() >= limit {
                break;
            }
        }
        Ok(out)
    }

    pub fn archive_stat(&self) -> Result<ArchiveStat, StorageError> {
        let (entries, total): (i64, i64) = self.conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(tokens), 0) FROM archive",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        let largest = self
            .conn
            .query_row(
                "SELECT ref, tokens FROM archive ORDER BY tokens DESC, ref ASC LIMIT 1",
                [],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?)),
            )
            .optional()?;
        let (largest_ref, largest_tokens) = match largest {
            Some((rf, tokens)) => (
                Some(
                    ArchiveRef::parse(&rf)
                        .map_err(|e| StorageError::Inconsistent(e.to_string()))?,
                ),
                tokens as u32,
            ),
            None => (None, 0),
        };
        Ok(ArchiveStat {
            entries: entries as usize,
            total_tokens: total as u64,
            largest_ref,
            largest_tokens,
        })
    }

    pub fn archive_len(&self) -> Result<usize, StorageError> {
        let count: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM archive", [], |row| row.get(0))?;
        Ok(count as usize)
    }

    pub fn log_event(
        &mut self,
        session: SessionId,
        kind: &str,
        payload: &[u8],
    ) -> Result<(), StorageError> {
        self.conn.execute(
            "INSERT INTO events(conv_id, kind, payload, at) VALUES (?1, ?2, ?3, ?4)",
            params![
                session.to_string(),
                kind,
                payload,
                crate::validate::now_ms()
            ],
        )?;
        Ok(())
    }

    /// 保存一次块级编辑：更新消息行 + 写审计记录，同一事务。
    /// 给一块工具写描述（D577）。**只改那一块的 `note`**，不碰别的字段。
    ///
    /// 为什么不走 [`Self::save_message_edit`]：那是"用户改了消息内容"的审计路径，
    /// 要写 `edits` 表、要 `EditOutcome`。补描述改的是一个附注字段，不是内容——
    /// 写进编辑历史会让"这条消息被改过几次"这个数虚高。
    ///
    /// 做法：读那一块的 body → 改 `note` → 写回。**整块重写而不是局部更新**：
    /// `body` 是一份 JSON，SQLite 没有 `json_set` 之外的干净写法，
    /// 而整块写回还能顺手保住字段顺序。
    pub fn set_tool_note(
        &mut self,
        session: SessionId,
        message: MessageId,
        part_id: &str,
        note: Option<&str>,
    ) -> Result<bool, StorageError> {
        let body: Option<String> = self
            .conn
            .query_row(
                // 带上 `conv_id`：写之前先确认这一块真的属于这条会话。
                // 少了它，一个拼错的 message id 会改到别的会话上去，
                // 而那个会话的用户只会看到"这条工具突然多了一句描述"。
                "SELECT p.body FROM message_parts p
                 JOIN messages m ON m.id = p.message_id
                 WHERE p.message_id = ?1 AND p.part_id = ?2 AND p.kind = 'tool'
                   AND m.conv_id = ?3",
                params![message.to_string(), part_id, session.to_string()],
                |row| row.get(0),
            )
            .optional()?;
        let Some(body) = body else {
            return Ok(false);
        };
        let mut value: serde_json::Value = serde_json::from_str(&body).map_err(|error| {
            StorageError::Inconsistent(format!("块 {part_id} 的 body 不是 JSON：{error}"))
        })?;
        let Some(object) = value.as_object_mut() else {
            return Ok(false);
        };
        match note.map(str::trim).filter(|text| !text.is_empty()) {
            Some(text) => {
                object.insert("note".into(), serde_json::json!(text));
            }
            // 清空 = 把键删掉，而不是写一个空串：`None` 与"写了个空的"要分得开
            // （判据只有"有没有这个键"，见 `Part::from_body`）。
            None => {
                object.remove("note");
            }
        }
        let text = serde_json::to_string(&value)
            .map_err(|error| StorageError::Inconsistent(error.to_string()))?;
        self.conn.execute(
            "UPDATE message_parts SET body = ?1 WHERE message_id = ?2 AND part_id = ?3",
            params![text, message.to_string(), part_id],
        )?;
        // 不进 `edits` 表：那不是内容编辑，"这条消息被改过几次"不该因为
        // 补了一条描述就多一次。
        Ok(true)
    }

    pub fn save_message_edit(
        &mut self,
        session: SessionId,
        unit: &AtomicUnit,
        outcome: &EditOutcome,
    ) -> Result<(), StorageError> {
        self.ensure_writable(session)?;
        let message = unit
            .messages
            .iter()
            .find(|message| message.id == outcome.message_id)
            .ok_or_else(|| StorageError::Inconsistent("编辑后的消息不在单元里".into()))?;
        let tx = self.conn.transaction()?;
        let changed = tx.execute(
            "UPDATE messages
             SET tokens = ?1, revision = ?2
             WHERE id = ?3 AND conv_id = ?4",
            params![
                message.tokens,
                message.revision,
                message.id.to_string(),
                session.to_string(),
            ],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!(
                "消息 {} 不存在或不属于会话 {}",
                message.id, session
            )));
        }
        crate::parts::write_parts(&tx, message)?;
        tx.execute(
            "INSERT INTO edits(id, conv_id, unit_id, message_id, block, before_hash, after_hash,
                               tokens_before, tokens_after, revision, at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
            params![
                Uuid::now_v7().to_string(),
                session.to_string(),
                unit.id.to_string(),
                message.id.to_string(),
                outcome.block,
                outcome.before_hash,
                outcome.after_hash,
                outcome.tokens_before,
                outcome.tokens_after,
                outcome.revision,
                crate::validate::now_ms(),
            ],
        )?;
        tx.commit()?;
        // 编辑也要让对方看见（D620）：同一条 `unit_append` 再发一次——
        // 应用方是 upsert（`insert_unit_rows` 会换掉这条消息的全部块），
        // 所以"改过的那一版"会盖掉对方手里那份旧的。
        if self.sync_dir.is_some() {
            self.emit_op(Op::new(
                &self.device,
                OpBody::UnitAppend {
                    session: session.to_string(),
                    unit: unit.clone(),
                },
            ));
        }
        Ok(())
    }

    /// 持久化用户锁定状态。锁定不经 `apply_edit`，所以不写 edits 表。
    pub fn set_message_locked(
        &mut self,
        message_id: &MessageId,
        locked: bool,
    ) -> Result<(), StorageError> {
        let changed = self.conn.execute(
            "UPDATE messages SET locked = ?1 WHERE id = ?2",
            params![if locked { 1 } else { 0 }, message_id.to_string()],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message_id} 不存在"
            )));
        }
        Ok(())
    }

    /// 块级编辑（D158）：改某条消息的**正文 / 思考 / 第 N 个工具调用的参数**。
    ///
    /// 为什么不用"整段正文"这一条路把它做完：三块存在不同的列里（`content` /
    /// `reasoning` / `tool_calls`），"要改哪一块"必须由调用方说清。选错了不是报错，
    /// 是**改到别的地方去**——用户在界面上点的是思考卡，结果正文变了，最难查。
    ///
    /// 写回走 [`Storage::save_message_edit`]：那一行与 `edits` 审计表在同一个事务里，
    /// 所以"改了但没记账"这种半截状态不会出现。
    ///
    /// **工具调用只允许改参数**：名字与 `call_id` 不在 `apply_edit` 的射程里——
    /// 名字决定了下一轮怎么解释这一块，`call_id` 决定它跟哪条结果配对。
    /// 让编辑改这两样，等于让一条"历史"变成另一条历史。
    pub fn apply_block_edit(
        &mut self,
        message_id: &MessageId,
        block: BlockSelector,
        content: &str,
    ) -> Result<EditOutcome, StorageError> {
        let (unit_text, session_text): (String, String) = self
            .conn
            .query_row(
                "SELECT unit_id, conv_id FROM messages WHERE id = ?1",
                [message_id.to_string()],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .map_err(|_| {
                StorageError::Inconsistent(format!("消息 {message_id} 不存在，没法编辑"))
            })?;
        let session = session_text
            .parse::<SessionId>()
            .map_err(|error| StorageError::Inconsistent(format!("会话 id 不合法：{error}")))?;
        let unit_id = unit_text
            .parse::<UnitId>()
            .map_err(|error| StorageError::Inconsistent(format!("单元 id 不合法：{error}")))?;

        let mut unit = self.load_unit(&unit_id)?;
        let request = EditRequest::new(unit_id, block, content).on_message(message_id.clone());
        let outcome = apply_edit(&mut unit, &request)
            .map_err(|error| StorageError::Inconsistent(error.to_string()))?;
        self.save_message_edit(session, &unit, &outcome)?;
        Ok(outcome)
    }

    /// 某个会话的编辑次数（审计面板与测试用）。
    pub fn edit_count(&self, session: SessionId) -> Result<usize, StorageError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM edits WHERE conv_id = ?1",
            [session.to_string()],
            |row| row.get(0),
        )?;
        Ok(count as usize)
    }

    /// 一次压缩的落库：归档条目 + 摘要 + 分界线，**一个事务**（D45）。
    ///
    /// 为什么必须一个事务：这三样单独写会留下两种残局——
    /// 归档写了、线没插（下次启动看起来没压缩过，但归档已经占着 ref）；
    /// 线插了、摘要没落（窗口里凭空少一段，原文还有，但用户看到的是"内容丢了"）。
    /// 进程可能在任意两条 SQL 之间被杀，所以在 SQLite 里只有"全做"这一种安全答案。
    pub fn commit_compression(
        &mut self,
        session: SessionId,
        outcome: &CompressionOutcome,
    ) -> Result<(), StorageError> {
        if outcome.divider.session != session {
            return Err(StorageError::Inconsistent(format!(
                "分界线属于 {}，传入的是 {session}",
                outcome.divider.session
            )));
        }
        let tx = self.conn.transaction()?;
        for entry in outcome
            .entries
            .iter()
            .chain(std::iter::once(&outcome.summary_entry))
        {
            if entry.origin.session != session {
                return Err(StorageError::Inconsistent(format!(
                    "归档条目 {} 的来源会话与目标会话不一致",
                    entry.rf
                )));
            }
            // 幂等：同一 ref 已有内容就跳过，内容不同则是真冲突
            let existing: Option<(String, String)> = tx
                .query_row(
                    "SELECT content, content_hash FROM archive WHERE ref = ?1",
                    [entry.rf.to_string()],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .optional()?;
            if let Some((content, hash)) = existing {
                if content != entry.content || hash != entry.content_hash {
                    return Err(StorageError::Inconsistent(format!(
                        "归档 {} 已存在且内容不同，拒绝覆盖",
                        entry.rf
                    )));
                }
                continue;
            }
            tx.execute(
                "INSERT INTO archive(ref, conv_id, content, tokens, source, descriptor, protected,
                                      origin_session, origin_message, origin_turn, content_hash,
                                      created_at, note)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
                params![
                    entry.rf.to_string(),
                    session.to_string(),
                    entry.content,
                    entry.tokens,
                    entry.source.as_str(),
                    entry.descriptor,
                    if entry.protected { 1 } else { 0 },
                    entry.origin.session.to_string(),
                    entry.origin.message.to_string(),
                    entry.origin.turn,
                    entry.content_hash,
                    entry.created_at,
                    entry.note,
                ],
            )?;
        }
        // OR IGNORE：同一个 outcome 重放（崩溃后重试）必须是幂等的，
        // 分界线 id 是 UUIDv7、每次压缩唯一，重复出现只可能是同一次提交。
        tx.execute(
            "INSERT OR IGNORE INTO dividers(id, conv_id, after_seq, kind, note, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                outcome.divider.id.as_str(),
                session.to_string(),
                outcome.divider.after_seq as i64,
                outcome.divider.kind.as_str(),
                outcome.divider.note,
                outcome.divider.created_at,
            ],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn insert_divider(&mut self, divider: &Divider) -> Result<(), StorageError> {
        self.ensure_writable(divider.session)?;
        self.conn.execute(
            "INSERT INTO dividers(id, conv_id, after_seq, kind, note, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                divider.id.as_str(),
                divider.session.to_string(),
                divider.after_seq as i64,
                divider.kind.as_str(),
                divider.note,
                divider.created_at,
            ],
        )?;
        Ok(())
    }

    /// 删除分界线。返回是否真的删掉了一条。
    pub fn delete_divider(&mut self, id: &DividerId) -> Result<bool, StorageError> {
        let changed = self
            .conn
            .execute("DELETE FROM dividers WHERE id = ?1", [id.as_str()])?;
        Ok(changed > 0)
    }

    /// 分界线盖住了几个单元（D624）：最后一个消息的 seq ≤ `after_seq` 的单元数。
    ///
    /// 以前在 FFI 那边是 `load_units(session)` 整条读出来再数——分页白做了。
    pub fn count_units_upto(
        &self,
        session: SessionId,
        after_seq: i64,
    ) -> Result<usize, StorageError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM (
                 SELECT unit_id, MAX(seq) AS last FROM messages
                  WHERE conv_id = ?1 GROUP BY unit_id
             ) WHERE last <= ?2",
            params![session.to_string(), after_seq],
            |row| row.get(0),
        )?;
        Ok(count.max(0) as usize)
    }

    pub fn load_dividers(&self, session: SessionId) -> Result<Vec<Divider>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, after_seq, kind, note, created_at FROM dividers
             WHERE conv_id = ?1 ORDER BY after_seq ASC, created_at ASC",
        )?;
        let rows = stmt.query_map([session.to_string()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, i64>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, Option<String>>(3)?,
                row.get::<_, i64>(4)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, after_seq, kind, note, created_at) = row?;
            let kind = DividerKind::parse(&kind)
                .ok_or_else(|| StorageError::Inconsistent(format!("未知分界线类型: {kind}")))?;
            out.push(Divider {
                id: DividerId::parse(id),
                session,
                after_seq: after_seq as u64,
                kind,
                note,
                created_at,
            });
        }
        Ok(out)
    }

    /// 当前窗口（D149）：最新一条分界线**以下**的单元，加上那条线压出来的摘要。
    ///
    /// 摘要不在 `messages` 表里，所以它得从线的 `note` 首段拿 `ArchiveRef`，再到 `archive` 读。
    /// **读不到就报错**，不返回"没有摘要"：那会让调用方以为这个会话没压过，
    /// 然后把已经压掉的原文整段当历史发出去——用户看到的是"它突然失忆，还把我拉回旧话题"。
    pub fn load_window(&self, session: SessionId) -> Result<ContextWindow, StorageError> {
        let units = self.load_units(session)?;
        let dividers = self.load_dividers(session)?;
        let Some((divider, start)) = divider::effective_divider(&units, &dividers) else {
            return Ok(ContextWindow::of_all(units));
        };
        let summary = match divider.summary_ref() {
            None => None,
            Some(reference) => {
                let content: Option<String> = self
                    .conn
                    .query_row(
                        "SELECT content FROM archive WHERE ref = ?1 AND conv_id = ?2",
                        params![reference.as_str(), session.to_string()],
                        |row| row.get(0),
                    )
                    .optional()?;
                Some(content.ok_or_else(|| {
                    StorageError::Inconsistent(format!(
                        "压缩线 {} 指向的摘要 {reference} 不在归档里",
                        divider.id
                    ))
                })?)
            }
        };
        Ok(ContextWindow {
            divider: Some(divider.clone()),
            summary,
            units: units[start..].to_vec(),
        })
    }
}

/// 让 `ArchiveStore` 也能直接在存储层用。
impl ArchiveStore for Storage {
    fn put(&mut self, entry: ArchiveEntry) -> Result<ArchiveRef, nmoi_core::archive::ArchiveError> {
        let session = entry.origin.session;
        Storage::put_archive(self, session, entry).map_err(|e| match e {
            StorageError::Archive(err) => err,
            other => nmoi_core::archive::ArchiveError::Backend(other.to_string()),
        })
    }

    fn fetch(
        &self,
        reference: &ArchiveRef,
    ) -> Result<ArchiveEntry, nmoi_core::archive::ArchiveError> {
        Storage::fetch_archive(self, reference).map_err(|e| match e {
            StorageError::Archive(err) => err,
            other => nmoi_core::archive::ArchiveError::Backend(other.to_string()),
        })
    }

    fn search(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<ArchiveEntry>, nmoi_core::archive::ArchiveError> {
        Storage::search_archive(self, query, limit).map_err(|e| match e {
            StorageError::Archive(err) => err,
            other => nmoi_core::archive::ArchiveError::Backend(other.to_string()),
        })
    }

    fn stat(&self) -> Result<ArchiveStat, nmoi_core::archive::ArchiveError> {
        Storage::archive_stat(self).map_err(|e| match e {
            StorageError::Archive(err) => err,
            other => nmoi_core::archive::ArchiveError::Backend(other.to_string()),
        })
    }
}

pub(crate) fn conversation_exists_in(
    conn: &Connection,
    session: SessionId,
) -> Result<bool, rusqlite::Error> {
    let found: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM conversations WHERE id = ?1",
            [session.to_string()],
            |row| row.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

fn unit_kind_for(conn: &Connection, unit_id: &UnitId) -> Result<UnitKind, StorageError> {
    let kind: String = conn.query_row(
        "SELECT unit_kind FROM messages WHERE unit_id = ?1 LIMIT 1",
        [unit_id.to_string()],
        |row| row.get(0),
    )?;
    UnitKind::parse(&kind).map_err(StorageError::Unit)
}

/// 写一个单元的全部行（消息 + 块）。调用方负责事务与"写后读回比对"。
///
/// 抽出来是为了让整轮替换（D263）与追加走同一条写入路径：两份 INSERT 迟早有一份忘了
/// 写块、或者忘了同步 `unit_closed`。
pub(crate) fn insert_unit_rows(
    tx: &rusqlite::Transaction<'_>,
    session: SessionId,
    unit: &AtomicUnit,
) -> Result<(), StorageError> {
    for message in &unit.messages {
        tx.execute(
            "INSERT INTO messages(
                 id, conv_id, unit_id, unit_kind, unit_closed, seq, role, source,
                 form, tokens, created_at, logical_clock, archived_ref,
                 protected, pinned, locked, revision, incomplete, changes_json,
                 usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21, ?22, ?23, ?24)
             ON CONFLICT(id) DO UPDATE SET
                 form = excluded.form,
                 tokens = excluded.tokens,
                 logical_clock = excluded.logical_clock,
                 archived_ref = excluded.archived_ref,
                 protected = excluded.protected,
                 pinned = excluded.pinned,
                 locked = excluded.locked,
                 revision = excluded.revision,
                 incomplete = excluded.incomplete,
                 usage_prompt = excluded.usage_prompt,
                 usage_completion = excluded.usage_completion,
                 usage_cached = excluded.usage_cached,
                 usage_end = excluded.usage_end,
                 unit_closed = excluded.unit_closed",
            params![
                message.id.to_string(),
                session.to_string(),
                unit.id.to_string(),
                unit.kind.as_str(),
                if unit.is_closed() { 1 } else { 0 },
                message.id.seq() as i64,
                message.role.as_str(),
                message.source.as_str(),
                message.form.to_string(),
                message.tokens,
                message.created_at,
                message.logical_clock.value() as i64,
                message.archived_ref.as_ref().map(|r| r.to_string()),
                if message.protected { 1 } else { 0 },
                if message.pinned { 1 } else { 0 },
                if message.locked { 1 } else { 0 },
                message.revision,
                if message.incomplete { 1 } else { 0 },
                // 变更（D372）：空列表写成空串，不写 `[]`——
                // 空串是"没有"，`[]` 是"有但是空的"，读的那一侧少一个分支。
                if message.changes.is_empty() {
                    String::new()
                } else {
                    serde_json::to_string(&message.changes).unwrap_or_default()
                },
                // 用量（D442）：NULL 有含义（端点没回），不是 0。
                message.usage.map(|usage| usage.prompt_tokens as i64),
                message.usage.map(|usage| usage.completion_tokens as i64),
                message.usage.map(|usage| usage.cached_tokens as i64),
                if message.turn_end { 1 } else { 0 },
                message.usage.map(|usage| usage.reasoning_tokens as i64),
            ],
        )?;
        crate::parts::write_parts(tx, message)?;
    }
    // 同一单元的所有行统一闭合状态。
    tx.execute(
        "UPDATE messages SET unit_closed = ?1 WHERE unit_id = ?2",
        params![if unit.is_closed() { 1 } else { 0 }, unit.id.to_string()],
    )?;
    Ok(())
}

/// `after_seq` 之后的全部消息（含块），按 seq 升序。
///
/// 整轮替换（D263）与版本快照都用它：一轮回答在库里就是"最后一条用户消息之后的全部行"。
pub(crate) fn load_tail_messages(
    tx: &rusqlite::Transaction<'_>,
    session: SessionId,
    after_seq: u64,
) -> Result<Vec<Message>, StorageError> {
    let mut stmt = tx.prepare(
        "SELECT id, unit_id, unit_kind, unit_closed, seq, role, source,
                form, tokens, created_at, logical_clock, archived_ref, protected, pinned,
                locked, revision, tool_call_id, incomplete, changes_json,
                usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning
         FROM messages WHERE conv_id = ?1 AND seq > ?2 ORDER BY seq ASC",
    )?;
    let rows = stmt.query_map(
        params![session.to_string(), after_seq as i64],
        row_to_message,
    )?;
    let mut messages = Vec::new();
    for row in rows {
        messages.push(row?);
    }
    drop(stmt);

    let mut parts: std::collections::HashMap<String, Vec<nmoi_core::message::Part>> =
        std::collections::HashMap::new();
    let mut parts_stmt = tx.prepare(
        "SELECT p.message_id, p.part_id, p.kind, p.body
           FROM message_parts p JOIN messages m ON m.id = p.message_id
          WHERE m.conv_id = ?1 AND m.seq > ?2 ORDER BY p.message_id, p.ord",
    )?;
    let part_rows =
        parts_stmt.query_map(params![session.to_string(), after_seq as i64], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?;
    for row in part_rows {
        let (message, part_id, kind, body) = row?;
        parts.entry(message).or_default().push(
            nmoi_core::message::Part::from_body(part_id, &kind, &body)
                .map_err(StorageError::Inconsistent)?,
        );
    }
    for message in &mut messages {
        if let Some(list) = parts.get(&message.id.to_string()) {
            message.set_parts(list.clone());
        }
    }
    Ok(messages)
}

/// 盘上那份还在就删，不在就当已经删过（D446）。
///
/// 为什么要有这一步：工作区模式下模型可以用工具把附件文件直接删掉，
/// 而库里那一行还在。此时再 `remove_file` 会得到一个 `NotFound`——
/// 那**不是错误**，但把它当成"删掉了"就是在说谎（界面上会写"已删掉 N 个"）。
///
/// 返回 `true` = 真的删掉了一个文件。调用方可以据此数出"实际删了几个"。
pub fn remove_file_if_exists(path: &str) -> bool {
    let file = std::path::Path::new(path);
    // `is_file()` 而不是 `exists()`：路径变成目录时不该走删除（那会失败并且看着像 bug）。
    if !file.is_file() {
        return false;
    }
    std::fs::remove_file(file).is_ok()
}

fn row_to_message(row: &rusqlite::Row<'_>) -> Result<Message, rusqlite::Error> {
    let id_text: String = row.get(0)?;
    let unit_text: String = row.get(1)?;
    let role_text: String = row.get(5)?;
    let source_text: String = row.get(6)?;
    let form_text: String = row.get(7)?;
    let ref_text: Option<String> = row.get(11)?;

    let parse_err = |what: &str, value: String| {
        rusqlite::Error::FromSqlConversionFailure(
            0,
            rusqlite::types::Type::Text,
            Box::new(StorageError::Inconsistent(format!(
                "{what} 解析失败: {value}"
            ))),
        )
    };

    let id = MessageId::from_str_value(&id_text).map_err(|_| parse_err("message_id", id_text))?;
    let unit_id =
        UnitId::from_str_value(&unit_text).map_err(|_| parse_err("unit_id", unit_text))?;
    let role = role_text
        .parse::<Role>()
        .map_err(|_| parse_err("role", role_text))?;
    let source = source_text
        .parse::<SourceTag>()
        .map_err(|_| parse_err("source", source_text))?;
    let form = form_text
        .parse::<ContentForm>()
        .map_err(|_| parse_err("form", form_text))?;
    let archived_ref = match ref_text {
        Some(text) => Some(ArchiveRef::parse(&text).map_err(|_| parse_err("archive_ref", text))?),
        None => None,
    };
    // parts 由调用方一次批量查出来再挂上（`parts_of_*`）：一条消息一次查询就是 N+1，
    // 滚动会话时会一顿一顿的。
    let mut message = Message::text(
        id,
        role,
        source,
        String::new(),
        row.get::<_, i64>(8)? as u32,
        row.get(9)?,
        LogicalClock::new(row.get::<_, i64>(10)? as u64),
    )
    .with_unit(unit_id);
    message.form = form;
    message.archived_ref = archived_ref;
    message.protected = row.get::<_, i64>(12)? != 0;
    message.pinned = row.get::<_, i64>(13)? != 0;
    message.locked = row.get::<_, i64>(14)? != 0;
    message.revision = row.get::<_, i64>(15)? as u32;
    // 第 16 列是 `tool_call_id`：折行之后不再有 `role=tool` 的行，这一列只留给旧库。
    message.incomplete = row.get::<_, i64>(17)? != 0;
    // 第 18 列是变更（D372）。空串 = 没改文件；坏 JSON 也按"没改"处理——
    // 一条读不出来的变更列表不该让整条会话打不开（`changes_json` 是本客户端自己写的，
    // 真坏了也只丢那一轮的文件名）。
    let changes_text: String = row.get(18)?;
    if !changes_text.is_empty() {
        message.changes = serde_json::from_str(&changes_text).unwrap_or_else(|_| Vec::new());
    }
    // 第 19..21 列是用量（D442）。三列都可空，**NULL 有含义**（端点没回 usage），
    // 所以只有 prompt 那一列非空才算"这一轮有真实用量"——补 0 会把 unknown 变成 0。
    message.turn_end = row.get::<_, i64>(22)? != 0;
    let usage_prompt: Option<i64> = row.get(19)?;
    if let Some(prompt) = usage_prompt {
        message.usage = Some(nmoi_core::budget::Usage {
            prompt_tokens: prompt.max(0) as u32,
            completion_tokens: row.get::<_, Option<i64>>(20)?.unwrap_or(0).max(0) as u32,
            cached_tokens: row.get::<_, Option<i64>>(21)?.unwrap_or(0).max(0) as u32,
            reasoning_tokens: row.get::<_, Option<i64>>(23)?.unwrap_or(0).max(0) as u32,
        });
    }
    Ok(message)
}

fn row_to_archive(row: &rusqlite::Row<'_>) -> Result<ArchiveEntry, rusqlite::Error> {
    let ref_text: String = row.get(0)?;
    let source_text: String = row.get(3)?;
    let origin_session: String = row.get(6)?;
    let origin_message: String = row.get(7)?;

    let parse_err = |what: &str, value: String| {
        rusqlite::Error::FromSqlConversionFailure(
            0,
            rusqlite::types::Type::Text,
            Box::new(StorageError::Inconsistent(format!(
                "{what} 解析失败: {value}"
            ))),
        )
    };

    Ok(ArchiveEntry {
        rf: ArchiveRef::parse(&ref_text).map_err(|_| parse_err("archive_ref", ref_text))?,
        content: row.get(1)?,
        tokens: row.get::<_, i64>(2)? as u32,
        source: source_text
            .parse::<SourceTag>()
            .map_err(|_| parse_err("source", source_text))?,
        descriptor: row.get(4)?,
        protected: row.get::<_, i64>(5)? != 0,
        origin: Origin {
            session: SessionId::from_str_value(&origin_session)
                .map_err(|_| parse_err("origin_session", origin_session))?,
            message: MessageId::from_str_value(&origin_message)
                .map_err(|_| parse_err("origin_message", origin_message))?,
            turn: row.get::<_, i64>(8)? as u32,
        },
        content_hash: row.get(9)?,
        created_at: row.get(10)?,
        note: row.get(11)?,
    })
}

fn load_unit_in(conn: &Connection, unit_id: &UnitId) -> Result<AtomicUnit, StorageError> {
    let mut stmt = conn.prepare(
        "SELECT id, unit_id, unit_kind, unit_closed, seq, role, source,
                form, tokens, created_at, logical_clock, archived_ref, protected, pinned,
                locked, revision, tool_call_id, incomplete, changes_json,
                usage_prompt, usage_completion, usage_cached, usage_end, usage_reasoning
         FROM messages WHERE unit_id = ?1 ORDER BY seq ASC",
    )?;
    let rows = stmt.query_map([unit_id.to_string()], row_to_message)?;
    let mut messages = Vec::new();
    for row in rows {
        messages.push(row?);
    }
    drop(stmt);
    let parts = crate::parts::read_parts(
        &mut conn.prepare(
            "SELECT p.message_id, p.part_id, p.kind, p.body
               FROM message_parts p JOIN messages m ON m.id = p.message_id
              WHERE m.unit_id = ?1 ORDER BY p.message_id, p.ord",
        )?,
        &unit_id.to_string(),
    )?;
    for message in &mut messages {
        if let Some(list) = parts.get(&message.id.to_string()) {
            message.set_parts(list.clone());
        }
    }
    if messages.is_empty() {
        return Err(StorageError::Inconsistent(format!("单元 {unit_id} 不存在")));
    }
    let kind = unit_kind_for(conn, unit_id)?;
    let unit = AtomicUnit {
        id: unit_id.clone(),
        kind,
        created_at: messages[0].created_at,
        logical_clock: messages[0].logical_clock,
        messages,
    };
    unit.validate()?;
    Ok(unit)
}

fn escape_like(query: &str) -> String {
    query
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
}

/// 小工具：把字符串解析成 ID，避免在调用点写 `use std::str::FromStr`。
trait FromStrValue: Sized {
    fn from_str_value(value: &str) -> Result<Self, String>;
}

impl FromStrValue for MessageId {
    fn from_str_value(value: &str) -> Result<Self, String> {
        value
            .parse()
            .map_err(|e: nmoi_core::ids::IdError| e.to_string())
    }
}

impl FromStrValue for UnitId {
    fn from_str_value(value: &str) -> Result<Self, String> {
        value
            .parse()
            .map_err(|e: nmoi_core::ids::IdError| e.to_string())
    }
}

impl FromStrValue for SessionId {
    fn from_str_value(value: &str) -> Result<Self, String> {
        value
            .parse()
            .map_err(|e: nmoi_core::ids::IdError| e.to_string())
    }
}

/// core 的会话编排只认 trait，SQLite 这边把现有的两个方法接上去。
///
/// 错误转成 `String` 是这一层的刻意选择：`HistoryStore` 的使用者是编排逻辑，
/// 它要的是"能不能继续"，不是 `StorageError` 的每一种变体。真正的错误类型留给
/// 直接调 `Storage` 的平台代码。
impl nmoi_core::session::HistoryStore for Storage {
    fn append_unit(&mut self, session: SessionId, unit: &AtomicUnit) -> Result<(), String> {
        Storage::append_unit(self, session, unit).map_err(|error| error.to_string())
    }

    /// 用户这一句 + 附件 + 请求回执一个事务（B2）。
    fn append_user_turn(
        &mut self,
        session: SessionId,
        unit: &AtomicUnit,
        images: &[nmoi_core::message::ImagePart],
        files: &[nmoi_core::message::FilePart],
        request_id: Option<&str>,
        at: i64,
    ) -> Result<(), String> {
        Storage::append_user_turn_with_assets(self, session, unit, images, files, request_id, at)
            .map_err(|error| error.to_string())
    }

    /// 请求 id 与用户消息的对应（D632）：`wasUserTextSaved` 那条路的判据。
    fn record_request(
        &mut self,
        request_id: &str,
        session: SessionId,
        message: &MessageId,
        at: i64,
    ) -> Result<(), String> {
        Storage::record_turn_request(self, request_id, session, message, at)
            .map_err(|error| error.to_string())
    }

    fn load_units(&self, session: SessionId) -> Result<Vec<AtomicUnit>, String> {
        Storage::load_units(self, session).map_err(|error| error.to_string())
    }

    /// 图片（D208）：发请求前按消息 id 取 base64。取不出来就报错——
    /// 静默少一张图，用户会以为模型没看懂。
    fn attachments(
        &self,
        message: &MessageId,
    ) -> Result<Vec<nmoi_core::message::ImagePart>, String> {
        let parts = Storage::attachments_for(self, message).map_err(|error| error.to_string())?;
        Ok(parts
            .into_iter()
            .map(|(mime, data)| nmoi_core::message::ImagePart::new(mime, data))
            .collect())
    }

    /// 按附件 id 读一张图（D248）：`View-Media` 拉进上下文的那张不属于任何消息。
    /// 不在了就返回 `None`——清单里留着一个已经不存在的 id 不是错误，跳过它就好。
    fn attachment(&self, id: &str) -> Result<Option<nmoi_core::message::ImagePart>, String> {
        if !Storage::has_attachment(self, id).map_err(|error| error.to_string())? {
            return Ok(None);
        }
        let (mime, bytes) = Storage::attachment(self, id).map_err(|error| error.to_string())?;
        Ok(Some(nmoi_core::message::ImagePart::new(
            mime,
            nmoi_core::base64::encode(&bytes),
        )))
    }

    /// 这个会话的附件目录（D248）：`View-Media` 只认这里面的文件。
    fn attachment_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        Some(Storage::attachment_dir(self, session))
    }

    /// 一条消息带的文件（D337）：只给元数据，内容不走内存。
    fn files(&self, message: &MessageId) -> Result<Vec<nmoi_core::message::FileRef>, String> {
        let rows = Storage::files_for(self, message).map_err(|error| error.to_string())?;
        Ok(rows
            .into_iter()
            .map(|row| nmoi_core::message::FileRef {
                id: row.id,
                name: row.name,
                mime: row.mime,
                size: row.size,
                relative: row.relative,
            })
            .collect())
    }

    /// 这一轮刚发的文件（D337）：解码后逐个落盘。解不开就报错——
    /// 悄悄少存一个，下一轮重试时模型就找不到那个文件了。
    fn save_files(
        &mut self,
        message: &MessageId,
        files: &[nmoi_core::message::FilePart],
    ) -> Result<(), String> {
        for file in files {
            let bytes = nmoi_core::base64::decode(&file.data)
                .ok_or_else(|| format!("文件 base64 解不开（{}）", file.name))?;
            Storage::put_file_attachment(
                self,
                message.session(),
                message,
                &file.name,
                &file.mime,
                &bytes,
            )
            .map_err(|error| error.to_string())?;
        }
        Ok(())
    }

    /// 这个会话自己的 `/chat`（D337）：文件工具按它解析 `/chat/...`。
    fn chat_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        Some(Storage::chat_dir(self, session))
    }

    /// 这个会话自己的暂存目录（D294）：文件工具的 `/tmp` 落到它。
    fn session_tmp_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        Some(Storage::session_tmp_dir(self, session))
    }

    fn session_archive_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        Some(Storage::session_archive_dir(self, session))
    }

    /// 这个会话的音频目录（0.17d）：`Speak` 的产物落它。
    fn session_audio_dir(&self, session: SessionId) -> Option<std::path::PathBuf> {
        Some(Storage::session_audio_dir(self, session))
    }

    /// 跨会话只读（D295）：别的会话的索引。查不出来就当"看不到"，不编。
    fn session_index(&self) -> Option<nmoi_core::session::SessionIndex> {
        Storage::session_index(self).ok()
    }

    /// 这一轮刚发的图片（D208）：解码后逐张落库。解不开就报错——
    /// 悄悄少存一张，下一轮重试时那张图就没了。
    fn save_attachments(
        &mut self,
        message: &MessageId,
        parts: &[nmoi_core::message::ImagePart],
    ) -> Result<(), String> {
        for part in parts {
            let bytes = nmoi_core::base64::decode(&part.data)
                .ok_or_else(|| format!("附件 base64 解不开（消息 {message}）"))?;
            Storage::put_attachment(self, message.session(), message, &part.mime, &bytes)
                .map_err(|error| error.to_string())?;
        }
        Ok(())
    }

    /// 写归档（D275）：F2–F4 换掉的原文都在这儿，模型要能取回来。
    fn archive_put(
        &mut self,
        entry: nmoi_core::archive::ArchiveEntry,
    ) -> Result<nmoi_core::ids::ArchiveRef, String> {
        let session = entry.origin.session;
        Storage::put_archive(self, session, entry).map_err(|error| error.to_string())
    }

    /// 给一条归档写索引摘要（D322）。
    ///
    /// 只改 `note` 一列：索引是"这段里有什么"的一句话，不是内容本身，
    /// 所以它不许碰 `content`（那是唯一真相）。
    fn archive_set_note(&mut self, reference: &ArchiveRef, note: &str) -> Result<(), String> {
        let changed = self
            .conn
            .execute(
                "UPDATE archive SET note = ?1 WHERE ref = ?2",
                params![note, reference.to_string()],
            )
            .map_err(|error| error.to_string())?;
        if changed == 0 {
            return Err(format!("没有这条归档：{reference}"));
        }
        Ok(())
    }

    /// 记一笔"这段索引欠着"（D322）：只在 `note` 本来就没有时才落空串。
    ///
    /// 为什么是空串而不是另开一列：`note` 本来就有三种状态——`NULL`（没问过）、
    /// 空串（问过、没写成）、有字（写成了）。三种都只在一列里，读写就不会出现
    /// "标记说有、索引里没有"那种两处对不上。
    fn archive_mark_pending(&mut self, reference: &ArchiveRef) -> Result<(), String> {
        self.conn
            .execute(
                "UPDATE archive SET note = '' WHERE ref = ?1 AND note IS NULL",
                params![reference.to_string()],
            )
            .map_err(|error| error.to_string())?;
        Ok(())
    }

    /// 还没有索引的那些归档（D322）：`note` 是空串。
    ///
    /// 判据落在**库**上，不落在任何内存状态上——进程被杀掉再回来，欠着的索引照样补得上。
    fn pending_summaries(
        &self,
        session: SessionId,
        limit: usize,
    ) -> Result<Vec<ArchiveEntry>, String> {
        let mut statement = self
            .conn
            .prepare(
                "SELECT ref, content, tokens, source, descriptor, protected, origin_session,
                        origin_message, origin_turn, content_hash, created_at, note
                 FROM archive
                 WHERE conv_id = ?1 AND note = ''
                 ORDER BY created_at ASC, ref ASC
                 LIMIT ?2",
            )
            .map_err(|error| error.to_string())?;
        let rows = statement
            .query_map(params![session.to_string(), limit as i64], row_to_archive)
            .map_err(|error| error.to_string())?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.map_err(|error| error.to_string())?);
        }
        Ok(out)
    }

    /// 一条消息带的图片文件名（D270）：盘上的名字就是 `<附件 id>.<扩展名>`。
    fn attachment_files(&self, message: &MessageId) -> Result<Vec<String>, String> {
        let mut statement = self
            .conn
            .prepare("SELECT id, mime FROM attachments WHERE message_id = ?1 ORDER BY rowid")
            .map_err(|error| error.to_string())?;
        let rows = statement
            .query_map([message.to_string()], |row| {
                let id: String = row.get(0)?;
                let mime: String = row.get(1)?;
                Ok(format!("{id}.{}", extension_for(&mime)))
            })
            .map_err(|error| error.to_string())?;
        let mut files = Vec::new();
        for row in rows {
            files.push(row.map_err(|error| error.to_string())?);
        }
        Ok(files)
    }

    /// 认分界线的实现走 SQLite 那份（D149）：编排层只看到"窗口"，
    /// 不用自己知道 `archive` 里躺着摘要。
    fn load_window(&self, session: SessionId) -> Result<ContextWindow, String> {
        Storage::load_window(self, session).map_err(|error| error.to_string())
    }

    /// 模型改消息（D177 / 0.14y）。落库走的还是用户手动编辑那条路（`apply_block_edit`）：
    /// 审计、revision、token 重算、`tooledit_message` 的存在性全在同一处处理。
    fn apply_block_edit(
        &mut self,
        message_id: &MessageId,
        block: BlockSelector,
        content: &str,
    ) -> Result<EditOutcome, String> {
        Storage::apply_block_edit(self, message_id, block, content)
            .map_err(|error| error.to_string())
    }

    /// 重试：整轮替换（D263）。
    fn replace_turn(
        &mut self,
        session: SessionId,
        after: &MessageId,
        units: &[AtomicUnit],
        keep_version: bool,
    ) -> Result<Option<MessageId>, String> {
        Storage::replace_turn(self, session, after, units, keep_version)
            .map_err(|error| error.to_string())
    }

    /// 只换一条消息（D284）：删一条、写一条，后面的行一个都不动。
    fn replace_message(
        &mut self,
        session: SessionId,
        id: &MessageId,
        unit: &AtomicUnit,
        keep_version: bool,
    ) -> Result<Option<MessageId>, String> {
        Storage::replace_message(self, session, id, unit, keep_version)
            .map_err(|error| error.to_string())
    }

    /// 单元级编辑（0.15f / D188）：落红、成对删、undo 日志都在 `blockedit` 那边。
    ///
    /// 与 `apply_block_edit` 的分工：那条是"用户手动改一块"的老路（就地改列），
    /// 这条是"模型一次改几块"的新路（正文落红 + 全程记账 + 每会话封顶）。
    fn apply_unit_edits(
        &mut self,
        message_id: &MessageId,
        ops: &[nmoi_core::edit::BlockOp],
    ) -> Result<nmoi_core::session::UnitEditResult, String> {
        Storage::apply_unit_edits(self, message_id, ops)
            .map(|outcome| nmoi_core::session::UnitEditResult {
                blocks: outcome.blocks,
                unchanged: outcome.unchanged,
                removed: outcome.removed,
            })
            .map_err(|error| error.to_string())
    }
}

/// 一页单元（D355）：界面一次只拿这几页，不再"读全量再裁"。
#[derive(Debug, Clone)]
pub struct UnitPage {
    /// 按 seq 升序（老的在前），正好可以直接拼在已加载的那一段前面。
    pub units: Vec<AtomicUnit>,
    /// 还有更早的没有读。
    pub has_more: bool,
    /// 下一次往上的游标（这一页最老那个单元的 `MIN(seq)`）；`None` = 已经到头。
    pub next_before: Option<i64>,
    /// 还有更新的没有读（D365）：位置键往下翻、以及"已经在最新一页了"都看它。
    pub has_newer: bool,
    /// 下一次往下的游标（这一页最新那个单元的 `MAX(seq)`）；`None` = 没有下一页。
    pub next_after: Option<i64>,
    /// 这条会话一共有多少单元（界面上写"上面还有 N 个"用它，不自己数）。
    pub total_units: usize,
    /// 这一页第一个单元在整条会话里的下标（第几个）。压缩线的"线上几条"靠它判断。
    pub start_index: usize,
}

/// 迷你地图的一行（D365）：一条单元一行，**只有前面那 24 个字**，不带正文。
#[derive(Debug, Clone)]
pub struct UnitPreview {
    pub unit: String,
    /// 这一单元第一条消息的角色（`user` / `assistant` / `tool`）——气泡靠左还是靠右看它。
    pub role: String,
    pub at: i64,
    /// 单元里第一条有正文的消息的开头；工具单元可能整条都是空的。
    pub preview: String,
    /// 这一单元的**第一个 seq**。
    ///
    /// 迷你地图点一行要跳到那里，而翻页游标是 seq、不是 unit_id（`load_units_after`
    /// 收的是 `seq > 游标`）。少这一格，面板就只能"看见但点不动"。
    pub first_seq: i64,
}

/// 删一个会话的**行**（不含盘上目录）。调用方负责事务与目录（D354）。
///
/// 抽出来是为了让 `delete_conversations` 能在一个事务里连着删多个：
/// `Connection::transaction()` 不能嵌套，而"每个会话开一个事务"会让批量删除
/// 变成 N 次 fsync。
pub(crate) fn delete_conversation_rows(
    tx: &rusqlite::Transaction<'_>,
    session: SessionId,
) -> Result<bool, StorageError> {
    let id = session.to_string();
    // 归档按 ref 全局唯一（内容寻址），副本会继续指着原会话写下的那一行。
    // 所以只删"没有别人还在引用"的：否则删掉原件，副本里的 `archived_ref` 就悬空了。
    tx.execute(
        "DELETE FROM archive WHERE conv_id = ?1
           AND ref NOT IN (
               SELECT archived_ref FROM messages
               WHERE conv_id <> ?1 AND archived_ref IS NOT NULL
           )",
        params![id],
    )?;
    tx.execute("DELETE FROM events WHERE conv_id = ?1", params![id])?;
    let changed = tx.execute("DELETE FROM conversations WHERE id = ?1", params![id])?;
    Ok(changed > 0)
}

#[cfg(test)]
mod conversation_admin_tests {
    use super::*;

    /// 改标题 / 删会话（0.15d）：这两条都不动消息，容易在"删了但列表还在"上翻车。
    #[test]
    fn rename_then_delete_is_idempotent() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("旧标题", "dev", "default")
            .expect("建会话");

        storage
            .rename_conversation(session, " 新标题 ")
            .expect("改名");
        assert!(storage.conversation_exists(session).expect("查"));

        // 空标题当场拒绝：列表里一行没有名字，用户就再也认不出它。
        assert!(storage.rename_conversation(session, "   ").is_err());

        assert!(storage.delete_conversation(session).expect("删"));
        assert!(!storage.conversation_exists(session).expect("查"));
        // 再删一次：返回 false，不报错（两个入口同时点到是真会发生的）。
        assert!(!storage.delete_conversation(session).expect("再删"));
    }

    /// 批量删（D354）：一个事务里删好几条，结果与逐条删一致；
    /// 不存在的那些给 `false`，不能把别人的行带走。
    #[test]
    fn delete_many_is_one_transaction_and_reports_each() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let first = storage
            .create_conversation("一", "dev", "default")
            .expect("建会话");
        let second = storage
            .create_conversation("二", "dev", "default")
            .expect("建会话");
        let kept = storage
            .create_conversation("留下", "dev", "default")
            .expect("建会话");

        let flags = storage
            .delete_conversations(&[first, second, first])
            .expect("批量删");
        // 第三次是同一个 id：事务里第二次执行就是"本来没有"，给 false。
        assert_eq!(flags, vec![true, true, false]);
        assert!(!storage.conversation_exists(first).expect("查一"));
        assert!(!storage.conversation_exists(second).expect("查二"));
        assert!(storage.conversation_exists(kept).expect("查留下的"));

        // 空列表：什么都不做，也不报错。
        assert!(storage.delete_conversations(&[]).expect("空批").is_empty());
    }
}

#[cfg(test)]
mod paging_tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::source::SourceTag;

    fn seed(storage: &mut Storage, count: u64) -> SessionId {
        let session = storage
            .create_conversation("分页", "dev", "default")
            .expect("建会话");
        for seq in 1..=count {
            let message = Message::text(
                MessageId::new(session, seq),
                Role::User,
                SourceTag::History,
                format!("第 {seq} 条"),
                3,
                1_700_000_000_000 + seq as i64,
                LogicalClock::new(seq),
            );
            storage
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .expect("写单元");
        }
        session
    }

    /// 用量（D442）：只挂在整轮最后那条上，NULL 表示"端点没回"而不是 0。
    ///
    /// 这条钉两件事：
    /// 1. 一次带工具往返的回答，只有**最后一条**带 usage；
    /// 2. 没有 usage 的消息读回来仍是 `None`（不是 `Some(0)`）——界面靠它区分
    ///    "unknown tokens" 与"真的 0"。
    #[test]
    fn usage_only_on_the_last_message_and_null_stays_null() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("用量", "dev", "default")
            .expect("建会话");
        let first = Message::text(
            MessageId::new(session, 1),
            Role::Assistant,
            SourceTag::History,
            "先调一个工具",
            3,
            1_700_000_000_000,
            LogicalClock::new(1),
        );
        storage
            .append_unit(session, &AtomicUnit::turn(first).unwrap())
            .expect("写第一条");

        let mut last = Message::text(
            MessageId::new(session, 2),
            Role::Assistant,
            SourceTag::History,
            "收尾",
            3,
            1_700_000_000_001,
            LogicalClock::new(2),
        );
        last.turn_end = true;
        last.usage = Some(nmoi_core::budget::Usage {
            prompt_tokens: 641_642,
            completion_tokens: 120,
            cached_tokens: 600_000,
            reasoning_tokens: 7,
        });
        storage
            .append_unit(session, &AtomicUnit::turn(last).unwrap())
            .expect("写第二条");

        let units = storage.load_units(session).expect("读回来");
        let messages: Vec<_> = units
            .iter()
            .flat_map(|unit| unit.messages.clone())
            .collect();
        assert_eq!(messages.len(), 2);
        assert!(messages[0].usage.is_none(), "第一条没有用量");
        assert!(!messages[0].turn_end, "第一条不是这一轮的最后一条");
        assert!(messages[1].turn_end, "第二条是这一轮的最后一条");
        let usage = messages[1].usage.expect("第二条有用量");
        assert_eq!(usage.prompt_tokens, 641_642);
        assert_eq!(usage.completion_tokens, 120);
        assert_eq!(usage.cached_tokens, 600_000);
        assert_eq!(usage.reasoning_tokens, 7, "思考用量要能原样读回");
    }

    fn seqs(page: &UnitPage) -> Vec<u64> {
        page.units
            .iter()
            .map(|unit| unit.messages[0].id.seq())
            .collect()
    }

    /// 第一页是最新的那几个，游标往回走能一路走到第 1 条，不重不漏。
    #[test]
    fn page_walks_back_to_the_beginning_without_gaps() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = seed(&mut storage, 12);

        let mut page = storage.load_units_page(session, None, 5).expect("第一页");
        assert_eq!(seqs(&page), vec![8, 9, 10, 11, 12]);
        assert!(page.has_more);
        assert_eq!(page.total_units, 12);

        let mut seen = seqs(&page);
        while page.has_more {
            let before = page.next_before.expect("还有更早的就得给游标");
            page = storage
                .load_units_page(session, Some(before), 5)
                .expect("上一页");
            // 每一页都是升序，且整段接在前一页前面。
            let mut here = seqs(&page);
            assert!(here.windows(2).all(|pair| pair[0] < pair[1]), "页内要升序");
            here.extend(seen);
            seen = here;
        }
        assert_eq!(seen, (1..=12).collect::<Vec<_>>());
        assert!(page.next_before.is_some());

        // 再往上：空页 + 没有更多。
        let rest = storage
            .load_units_page(session, page.next_before, 5)
            .expect("到头");
        assert!(rest.units.is_empty());
        assert!(!rest.has_more);
    }

    /// 往下翻（D365）：`after = None` 就是**从头读一页**——位置键的"真正最上方"靠它。
    /// 一路往前走要能不重不漏地走到最后一条。
    #[test]
    fn forward_page_starts_at_the_head_and_walks_to_the_tail() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = seed(&mut storage, 12);

        let mut page = storage
            .load_units_after(session, None, 5)
            .expect("从头一页");
        assert_eq!(seqs(&page), vec![1, 2, 3, 4, 5]);
        assert!(page.has_newer);
        assert!(!page.has_more, "第一个单元上面不该还有东西");
        assert_eq!(page.start_index, 0);
        assert_eq!(page.next_after, Some(5));

        let mut seen = seqs(&page);
        while page.has_newer {
            let after = page.next_after.expect("还有更新的就得给游标");
            page = storage
                .load_units_after(session, Some(after), 5)
                .expect("下一页");
            let here = seqs(&page);
            assert!(here.windows(2).all(|pair| pair[0] < pair[1]), "页内要升序");
            // 往下翻：新的一页接在后面。
            seen.extend(here);
        }
        assert_eq!(seen, (1..=12).collect::<Vec<_>>());
        assert!(!page.has_newer);
        assert!(page.has_more);

        // 再往下：空页。
        let rest = storage
            .load_units_after(session, page.next_after, 5)
            .expect("到底");
        assert!(rest.units.is_empty());
        assert!(!rest.has_newer);
    }

    /// 空会话 / limit 为 0：不炸，也不编出一页空单元。
    #[test]
    fn empty_session_and_zero_limit() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("空", "dev", "default")
            .expect("建会话");
        let page = storage.load_units_page(session, None, 5).expect("空会话");
        assert!(page.units.is_empty());
        assert!(!page.has_more);
        assert_eq!(page.total_units, 0);

        let other = seed(&mut storage, 3);
        // limit=0 按 1 处理：宁可多给一页，也不要返回一页空的让界面以为到头了。
        let page = storage.load_units_page(other, None, 0).expect("limit 0");
        assert_eq!(seqs(&page), vec![3]);
    }

    /// 压缩线：分页之后界面手里只有一页，`covered` 由库这边数出来（D355）。
    #[test]
    fn divider_state_counts_units_above_the_line() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = seed(&mut storage, 6);
        let line = Divider {
            id: DividerId::new(),
            session,
            after_seq: 4,
            kind: DividerKind::Compression,
            note: Some("摘要".to_string()),
            created_at: 1_700_000_000_000,
        };
        storage.insert_divider(&line).expect("加线");
        let (found, covered) = storage
            .divider_state(session)
            .expect("读线")
            .expect("有生效的线");
        assert_eq!(found.id.as_str(), line.id.as_str());
        assert_eq!(found.after_seq, 4);
        assert_eq!(covered, 4);
    }
}

#[cfg(test)]
mod preview_tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::source::SourceTag;

    fn push(storage: &mut Storage, session: SessionId, seq: u64, role: Role, text: &str) {
        let message = Message::text(
            MessageId::new(session, seq),
            role,
            SourceTag::History,
            text,
            3,
            1_700_000_000_000 + seq as i64,
            LogicalClock::new(seq),
        );
        storage
            .append_unit(session, &AtomicUnit::turn(message).unwrap())
            .expect("写单元");
    }

    /// 迷你地图那一列（D365）：写入时算好，查询时只读这一列。
    #[test]
    fn previews_are_written_with_the_body() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("预览", "dev", "default")
            .expect("建会话");
        push(&mut storage, session, 1, Role::User, "第一句话");
        push(
            &mut storage,
            session,
            2,
            Role::Assistant,
            "这是很长的一段正文\n换行也算空白  连着好几个空格\n再多写一点让它超过二十四个字",
        );

        let rows = storage.unit_previews(session).expect("迷你地图");
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].role, "user");
        assert_eq!(rows[0].preview, "第一句话");
        assert_eq!(rows[1].role, "assistant");
        // 换行与连续空格都折成一个空格，长度按**字符**算，不超过 24。
        assert_eq!(rows[1].preview.chars().count(), 24);
        assert!(!rows[1].preview.contains('\n'));
        assert!(!rows[1].preview.contains("  "));
        assert!(rows[1]
            .preview
            .starts_with("这是很长的一段正文 换行也算空白"));
    }

    /// 迷你地图要能**跳过去**：每一行得带这一单元的第一个 seq。
    ///
    /// 翻页游标是 seq（`load_units_after` 收的是 `seq > 游标`），而这一列以前只有
    /// `unit_id`——面板能列出来，点了却没地方可跳。判据两头各试一次：
    /// 第一个单元是这一会话最小的 seq，最后一个单元是最大的 seq。
    #[test]
    fn previews_carry_the_first_seq_of_each_unit() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("跳转", "dev", "default")
            .expect("建会话");
        push(&mut storage, session, 7, Role::User, "第一句");
        push(&mut storage, session, 8, Role::Assistant, "第二句");
        push(&mut storage, session, 9, Role::User, "第三句");

        let rows = storage.unit_previews(session).expect("迷你地图");
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0].first_seq, 7);
        assert_eq!(rows[1].first_seq, 8);
        assert_eq!(rows[2].first_seq, 9);

        // 一个单元里有多条消息时，取的是**第一条**的 seq，不是最后一条。
        //
        // 这种单元在库里存在（工具往返、续写都会往同一个 unit 里追加），但造它要
        // 同时写 `message_parts`（v15 起正文搬去那儿了），单测里手写两个 INSERT
        // 只证明 SQL 拼得对。所以这里验的是**判据**本身：`first_seq` 跟着写入顺序走、
        // 严格递增，并且 `preview` 的合并逻辑不会把它带偏。
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("递增", "dev", "default")
            .expect("建会话");
        push(&mut storage, session, 11, Role::User, "甲");
        push(&mut storage, session, 12, Role::Assistant, "乙");
        push(&mut storage, session, 13, Role::User, "丙");

        let rows = storage.unit_previews(session).expect("迷你地图");
        assert_eq!(rows.len(), 3);
        let seqs: Vec<i64> = rows.iter().map(|row| row.first_seq).collect();
        assert_eq!(seqs, vec![11, 12, 13], "每一行的 seq 必须与写入顺序一致");
        assert!(
            seqs.windows(2).all(|pair| pair[0] < pair[1]),
            "必须是严格递增：跳转靠它定位，相等或倒序会让两行指到同一个地方"
        );
    }
}

#[cfg(test)]
mod search_tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::source::SourceTag;

    fn seed(storage: &mut Storage, title: &str, lines: &[&str]) -> SessionId {
        let session = storage
            .create_conversation(title, "dev", "default")
            .expect("建会话");
        for (index, text) in lines.iter().enumerate() {
            let seq = index as u64 + 1;
            let message = Message::text(
                MessageId::new(session, seq),
                Role::User,
                SourceTag::History,
                (*text).to_string(),
                3,
                1_700_000_000_000 + seq as i64,
                LogicalClock::new(seq),
            );
            storage
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .expect("写单元");
        }
        session
    }

    #[test]
    fn finds_the_message_and_carries_its_conversation() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = seed(
            &mut storage,
            "聊天记录",
            &["前面都是铺垫", "我想要的是会话搜索这个功能", "后面还有一句"],
        );

        let hits = storage.search_messages("会话搜索", 20).expect("搜");
        assert_eq!(hits.len(), 1, "{hits:?}");
        assert_eq!(hits[0].session, session);
        assert_eq!(hits[0].title, "聊天记录");
        assert_eq!(hits[0].seq, 2);
        assert!(
            hits[0].snippet.contains("会话搜索"),
            "{:?}",
            hits[0].snippet
        );
    }

    /// 空查询是空，不是"全部"：搜索框里一个字都没输时给一屏结果，与列表没有区别。
    #[test]
    fn an_empty_query_returns_nothing() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        seed(&mut storage, "t", &["有一句话"]);
        assert!(storage.search_messages("", 20).expect("搜").is_empty());
        assert!(storage.search_messages("   ", 20).expect("搜").is_empty());
    }

    /// `%` 与 `_` 是 SQL 的通配符：用户输进搜索框的是**字面量**，不能变成"匹配一切"。
    #[test]
    fn wildcards_are_literal() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        seed(&mut storage, "t", &["百分之百不是通配符", "a_b 也不是"]);
        assert!(storage.search_messages("%", 20).expect("搜").is_empty());
        // `_` 在 SQL 里是"任意一个字符"：不转义的话这一句会命中**每一条**消息。
        // 转义之后它只命中真的写了 `_` 的那一条（`a_b`）。
        let hits = storage.search_messages("_", 20).expect("搜");
        assert_eq!(hits.len(), 1, "{hits:?}");
        assert_eq!(storage.search_messages("a_b", 20).expect("搜").len(), 1);
    }

    #[test]
    fn limit_is_respected_and_newest_first() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        seed(&mut storage, "t", &["关键词 一", "关键词 二", "关键词 三"]);
        let hits = storage.search_messages("关键词", 2).expect("搜");
        assert_eq!(hits.len(), 2);
        assert!(hits[0].at >= hits[1].at, "按时间倒序：新的在上面");
    }

    /// 两条会话里都有同一句话：结果要能分开说清各自是哪一条会话。
    #[test]
    fn hits_carry_their_own_conversation() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let first = seed(&mut storage, "第一个", &["同一句话在这里"]);
        let second = seed(&mut storage, "第二个", &["同一句话也在这里"]);
        let hits = storage.search_messages("同一句话", 20).expect("搜");
        assert_eq!(hits.len(), 2);
        let sessions: Vec<SessionId> = hits.iter().map(|hit| hit.session).collect();
        assert!(sessions.contains(&first) && sessions.contains(&second));
    }
}

#[cfg(test)]
mod branch_tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::source::SourceTag;

    fn seed(storage: &mut Storage, title: &str, lines: &[&str]) -> (SessionId, Vec<MessageId>) {
        let session = storage
            .create_conversation(title, "dev", "default")
            .expect("建会话");
        let mut ids = Vec::new();
        for (index, text) in lines.iter().enumerate() {
            let seq = index as u64 + 1;
            let id = MessageId::new(session, seq);
            let message = Message::text(
                id.clone(),
                Role::User,
                SourceTag::History,
                (*text).to_string(),
                3,
                1_700_000_000_000 + seq as i64,
                LogicalClock::new(seq),
            );
            storage
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .expect("写单元");
            ids.push(id);
        }
        (session, ids)
    }

    /// 分叉到第二条：新会话里是前两条，原会话一条不少。
    #[test]
    fn a_branch_keeps_the_prefix_and_leaves_the_original_alone() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let (session, ids) = seed(&mut storage, "原会话", &["一", "二", "三"]);

        let outcome = storage
            .branch_conversation(session, ids[1].clone(), None)
            .expect("分叉");
        let branch = outcome.session;
        assert_ne!(branch, session);
        assert_eq!(outcome.units, 2, "切在第二条：带过来两个单元");
        assert_eq!(outcome.title, "原会话 分支");

        let units = storage.load_units(branch).expect("读分支");
        assert_eq!(units.len(), 2, "切在第二条：只带前两条");
        let texts: Vec<String> = units
            .iter()
            .flat_map(|unit| unit.messages.iter().map(|message| message.content()))
            .collect();
        assert_eq!(texts, vec!["一".to_string(), "二".to_string()]);

        // 分支里的消息属于**新会话**（id 重新分配），原会话不受影响。
        for unit in &units {
            assert_eq!(unit.id.session(), branch);
            for message in &unit.messages {
                assert_eq!(message.id.session(), branch);
            }
        }
        assert_eq!(storage.load_units(session).expect("读原会话").len(), 3);
    }

    /// S1（D650）：整轮编辑窗口——第 401 个倒序单元也能按 seq 直接取到，
    /// 跨边界的工具轮完整，目标是用户消息时只取它自己。
    #[test]
    fn turn_around_finds_old_turns_and_keeps_tool_pairs_whole() {
        use nmoi_core::message::OutgoingToolCall;
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("整轮", "dev", "default")
            .expect("建会话");
        // 401 个单元：偶数用户、奇数助手（工具轮）
        for seq in 1..=401u64 {
            if seq % 2 == 1 {
                let message = Message::text(
                    MessageId::new(session, seq),
                    Role::User,
                    SourceTag::History,
                    format!("问 {seq}"),
                    3,
                    1_700_000_000_000 + seq as i64,
                    LogicalClock::new(seq),
                );
                storage
                    .append_unit(session, &AtomicUnit::turn(message).unwrap())
                    .expect("写用户");
            } else {
                let head = Message::tool_call_message(
                    MessageId::new(session, seq),
                    vec![OutgoingToolCall::new("c1", "read_file", "{}")],
                    5,
                    1_700_000_000_000 + seq as i64,
                    LogicalClock::new(seq),
                );
                let mut unit = AtomicUnit::tool_pair(head).unwrap();
                unit.set_output("c1", "内容", nmoi_core::message::ToolStatus::Ok)
                    .unwrap();
                storage.append_unit(session, &unit).expect("写工具轮");
            }
        }
        // 第 1 条（最老的用户消息）：只取它自己。
        let first = MessageId::new(session, 1);
        let page = storage
            .load_turn_around(session, &first)
            .expect("读整轮")
            .expect("找得到");
        assert_eq!(page.units.len(), 1);
        assert_eq!(page.units[0].messages.len(), 1);
        assert_eq!(page.units[0].messages[0].content(), "问 1");

        // 第 2 条（工具轮）：从它之前最后一条用户消息（1）起，到下一条用户消息（3）之前。
        let tool = MessageId::new(session, 2);
        let page = storage
            .load_turn_around(session, &tool)
            .expect("读整轮")
            .expect("找得到");
        let seqs: Vec<u64> = page
            .units
            .iter()
            .flat_map(|unit| unit.messages.iter().map(|m| m.id.seq()))
            .collect();
        assert_eq!(seqs, vec![1, 2]);
        // 工具轮是闭合的，结果还在。
        assert!(page.units[1].is_closed());
        assert_eq!(page.units[1].messages[0].tool_output(0), Some("内容"));

        // 第 401 条：401 个单元里最老的那一条之前——它自己。
        let last = MessageId::new(session, 401);
        let page = storage
            .load_turn_around(session, &last)
            .expect("读整轮")
            .expect("找得到");
        assert_eq!(page.units.len(), 1);
        assert_eq!(page.units[0].messages[0].id.seq(), 401);

        // 不在这个会话里的 id：None，不报错。
        let other = MessageId::new(session, 9999);
        assert!(storage
            .load_turn_around(session, &other)
            .expect("读")
            .is_none());
    }

    /// S1（D650）：会话信息计数按角色 GROUP BY，不看最后 10,000 单元。
    #[test]
    fn role_counts_cover_the_whole_session() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let session = storage
            .create_conversation("计数", "dev", "default")
            .expect("建会话");
        for seq in 1..=5u64 {
            let role = if seq % 2 == 1 {
                Role::User
            } else {
                Role::Assistant
            };
            let message = Message::text(
                MessageId::new(session, seq),
                role,
                SourceTag::History,
                format!("第 {seq} 条"),
                3,
                1_700_000_000_000 + seq as i64,
                LogicalClock::new(seq),
            );
            storage
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .expect("写单元");
        }
        let (units, counts) = storage.role_counts(session).expect("计数");
        assert_eq!(units, 5);
        let map: std::collections::HashMap<&str, usize> = counts
            .iter()
            .map(|(role, count)| (role.as_str(), *count))
            .collect();
        assert_eq!(map.get("user"), Some(&3));
        assert_eq!(map.get("assistant"), Some(&2));
    }

    /// 给标题就用给的：用户从菜单里改过名，不该被默认后缀盖掉。
    #[test]
    fn an_explicit_title_wins() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let (session, ids) = seed(&mut storage, "原会话", &["一", "二"]);
        let outcome = storage
            .branch_conversation(session, ids[0].clone(), Some("  另一个走向  "))
            .expect("分叉");
        assert_eq!(outcome.title, "另一个走向");
        assert_eq!(outcome.units, 1);
    }

    /// 消息不属于这条会话：报错，不猜一个位置切下去。
    #[test]
    fn a_message_from_another_conversation_is_refused() {
        let mut storage = Storage::open_in_memory().expect("内存库");
        let (session, _) = seed(&mut storage, "甲", &["一"]);
        let (other, other_ids) = seed(&mut storage, "乙", &["一"]);
        assert_ne!(session, other);
        assert!(storage
            .branch_conversation(session, other_ids[0].clone(), None)
            .is_err());
    }
}
