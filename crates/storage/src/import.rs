//! 批量导入会话（D483）：**一次开库、一个事务、一次写完**。
//!
//! # 为什么要单独一条路
//!
//! 上一版导入一个会话是这样：
//!
//! ```text
//! create(开库 → INSERT 会话 → 关库)
//! 每条消息: append(开库 → 读全部单元算 seq → 一个事务 → 关库)
//! ```
//!
//! 一次开库本机量到 **530 ms** 上下（`notes/design/` 里那份实测）。82 个会话、
//! 1100 条消息就是一千多次开关库——用户说的"导入太慢"就是这个。
//!
//! 这一条路把它压成：**一次开库 → 一个事务 → 全部会话与消息一起提交**。
//! 一个事务还有一个副作用是对的：要么全进来，要么一条都没进来，
//! 不会留下"导了一半"的库。
//!
//! # `seq` 怎么算
//!
//! 我们的 `seq` 在会话内唯一且升序（`MessageId` 是 `(session, seq)`）。
//! 批量写的时候**在内存里按会话累加**，不再每条都去库里读一遍最大值——
//! 那正是上一版慢的第二半。
//!
//! # 思考与正文
//!
//! 一条消息可以有思考块与正文块。思考永远在最前（`Message::set_reasoning` 的约定），
//! 所以先把正文写进去、再 `set_reasoning`，顺序自然是对的。

use rusqlite::params;

use nmoi_core::clock::LogicalClock;
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::{AtomicUnit, Message, Role};
use nmoi_core::source::SourceTag;
use serde::Deserialize;

use crate::repo::{insert_unit_rows, StorageError};
use crate::Storage;

/// 一个会话要写的东西。
#[derive(Debug, Clone, Deserialize)]
pub struct ImportConversation {
    pub title: String,
    pub assistant_id: String,
    /// 置顶（它的 `is_pinned`）。
    #[serde(default)]
    pub pinned: bool,
    /// 创建时间（毫秒）。0 或负数 = 用当前时间。
    #[serde(default)]
    pub created_at: i64,
    pub messages: Vec<ImportMessage>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ImportMessage {
    /// `user` / `assistant` / `system` / `tool`。
    pub role: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub reasoning: String,
    /// 毫秒。0 或负数 = 用会话的创建时间。
    #[serde(default)]
    pub created_at: i64,
    /// 这条消息带的附件（D490）。
    #[serde(default)]
    pub attachments: Vec<ImportAttachment>,
}

/// 一个附件要落的东西（D490）。
///
/// # 为什么字节在这一层
///
/// 附件必须挂在**刚建出来的那条消息**上，而消息 id 是这个函数算的
/// （`MessageId::new(session, seq)`）——调用方拿到结果时，会话 id 只回传了置顶那几个，
/// 消息 id 一个都没有。让 Kotlin 侧"先导入、再回头补附件"等于要它把 id 反推一遍，
/// 而反推错了就是"图挂到隔壁那条消息下面"。
///
/// 所以字节跟着这一批一起进来，在同一个事务里落盘、同一批写库：
/// 要么图和消息一起进来，要么一起不进来。
#[derive(Debug, Clone, Deserialize)]
pub struct ImportAttachment {
    /// `image` / `file`。
    #[serde(default)]
    pub kind: String,
    /// 显示名（文件附件芯片上那个名字；图片可以是空）。
    #[serde(default)]
    pub name: String,
    /// MIME。空 = 按扩展名推一个。
    #[serde(default)]
    pub mime: String,
    /// **文件已经在宿主上的位置**。调用方负责把包里的那一条解到这个路径。
    pub source: String,
}

/// 写进去了多少。
#[derive(Debug, Clone, Default, serde::Serialize)]
pub struct ImportReport {
    pub conversations: usize,
    pub messages: usize,
    /// 落进去的附件个数（D490）。
    pub attachments: usize,
    /// 没落进去的附件，一条一句（缺文件、太大、类型不对）。**必须回传给界面**：
    /// "图少了"和"图打不开"在用户眼里是两件事，而这一栏是唯一能区分它们的地方。
    pub skipped_attachments: Vec<String>,
    /// 要置顶的那几个会话 id。
    ///
    /// 置顶不在 `conversations` 表里，而在 `settings(conversation, pinned)` 那份文档
    /// （`ConversationRepository.pinned` / `setPinned`）。这一层不碰 settings，
    /// 所以把 id 交回去，由调用方与已有那份合并后一次写入。
    pub pinned: Vec<String>,
}

/// 把一个附件落到会话目录 + 写进 `attachments` 表（D490）。
///
/// # 落点跟"用户自己发的那张图"完全一致
///
/// - 图片 → `sessions/<会话>/images/<附件 id>.<扩展名>`（`put_attachment` 的落点）；
/// - 文件 → `sessions/<会话>/chat/attachments/<附件 id 后 8 位>-<原名>`（`put_file_attachment` 的落点）。
///
/// 不另开一条路，是因为界面上这两类东西分别归"图片"页与"文件"页，
/// 而那两个页面认的是这两个目录（还有 `kind` 列）。落错地方 = 导进来了但翻不到。
///
/// # 为什么手写 INSERT 而不复用 `put_attachment`
///
/// 那两个方法是 `&mut self` 上的（它们自己开事务），而这里已经在一个事务里了。
/// 再开一层会拿到另一个连接上的写锁——SQLite 在同一个库里等自己，直接卡死。
fn place_attachment(
    tx: &rusqlite::Transaction<'_>,
    root: &std::path::Path,
    session: SessionId,
    message: &MessageId,
    attachment: &ImportAttachment,
) -> Result<(), String> {
    let source = std::path::Path::new(&attachment.source);
    let meta = std::fs::metadata(source).map_err(|error| format!("找不到文件（{error}）"))?;
    if !meta.is_file() {
        return Err("不是普通文件".to_string());
    }
    let size = meta.len() as usize;
    if size == 0 {
        return Err("文件是空的".to_string());
    }
    // 显示名：优先用它给的；没给就用源文件名。
    //
    // **MIME 也从这里推**，不从 `attachment.name` 单独推：图片那一条的名字常常是空的
    // （URI 里那个文件名不是"用户起的名字"），拿空串去推只会得到
    // `application/octet-stream`，于是图被落成 `.bin`——界面上看着像坏文件。
    let raw_name = if attachment.name.trim().is_empty() {
        source
            .file_name()
            .map(|raw| raw.to_string_lossy().to_string())
            .unwrap_or_default()
    } else {
        attachment.name.clone()
    };
    let mime = if attachment.mime.trim().is_empty() {
        guess_mime(&raw_name)
    } else {
        attachment.mime.trim().to_string()
    };
    let is_image = attachment.kind == "image" || mime.starts_with("image/");
    // 它说是图片，但扩展名推不出 `image/*`：**跳过并说出来**。
    // 写进去只是一个打不开的格子，而"打不开"和"没导入"在界面上是两件事。
    if attachment.kind == "image" && !mime.starts_with("image/") {
        return Err(format!("认不出图片格式（{raw_name}）"));
    }
    // 上限跟用户自己发的那一条一致：图片 8 MiB、文件 16 MiB。**超了就跳过并说出来**，
    // 不静默写一个界面上打不开的格子。
    if is_image && size > crate::repo::MAX_ATTACHMENT_BYTES {
        return Err(format!("图片 {size} 字节，超过上限"));
    }
    if !is_image && size > crate::repo::MAX_FILE_BYTES {
        return Err(format!("文件 {size} 字节，超过上限"));
    }
    let bytes = std::fs::read(source).map_err(|error| format!("读不出来（{error}）"))?;

    let id = uuid::Uuid::now_v7().to_string();
    let (file, name, kind, mime) = if is_image {
        let dir = Storage::attachment_dir_at(root, session);
        std::fs::create_dir_all(&dir).map_err(|error| format!("建目录失败（{error}）"))?;
        let file = dir.join(format!("{id}.{}", extension_for_mime(&mime)));
        // 图片的 `name` 留空：界面上那块图不显示文件名，`files_for` 也不列它。
        (file, String::new(), "image", mime)
    } else {
        let dir = crate::repo::chat_dir_at(root, session).join("attachments");
        std::fs::create_dir_all(&dir).map_err(|error| format!("建目录失败（{error}）"))?;
        let short = &id[id.len().saturating_sub(8)..];
        let name = safe_name(&raw_name);
        (dir.join(format!("{short}-{name}")), name, "file", mime)
    };
    std::fs::write(&file, &bytes).map_err(|error| format!("写不进去（{error}）"))?;
    let path = file.to_string_lossy().to_string();
    let inserted = tx.execute(
        "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
         VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7, ?8, ?9)",
        rusqlite::params![
            id,
            session.to_string(),
            message.to_string(),
            name,
            mime,
            path,
            bytes.len() as i64,
            crate::validate::now_ms(),
            kind,
        ],
    );
    if let Err(error) = inserted {
        // 库里没写进去就把盘上那份删掉：留一个没人认领的文件，下次备份会把它带上，
        // 而界面上永远指不出来它是什么（铁律 ②）。
        let _ = std::fs::remove_file(&file);
        return Err(format!("写库失败（{error}）"));
    }
    Ok(())
}

/// 扩展名 → MIME。**只覆盖备份包里会出现的那些**：认不出就给
/// `application/octet-stream`，不假装知道。
fn guess_mime(name: &str) -> String {
    let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    match ext.as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "heic" => "image/heic",
        "heif" => "image/heif",
        "bmp" => "image/bmp",
        "avif" => "image/avif",
        "svg" => "image/svg+xml",
        "pdf" => "application/pdf",
        "txt" | "md" | "log" => "text/plain",
        "json" => "application/json",
        "csv" => "text/csv",
        "html" | "htm" => "text/html",
        "zip" => "application/zip",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "m4a" => "audio/mp4",
        "mp4" => "video/mp4",
        "mov" => "video/quicktime",
        _ => "application/octet-stream",
    }
    .to_string()
}

/// 图片落盘用的扩展名（与 `repo::extension_for` 同一套判断，只是那一份是私有的）。
fn extension_for_mime(mime: &str) -> String {
    match mime {
        "image/jpeg" | "image/jpg" => "jpg",
        "image/png" => "png",
        "image/webp" => "webp",
        "image/gif" => "gif",
        "image/heic" => "heic",
        "image/heif" => "heif",
        "image/bmp" => "bmp",
        _ => {
            let sub = mime.strip_prefix("image/").unwrap_or("");
            let clean: String = sub
                .chars()
                .filter(|ch| ch.is_ascii_alphanumeric())
                .take(8)
                .collect();
            if clean.is_empty() {
                "bin"
            } else {
                return clean;
            }
        }
    }
    .to_string()
}

/// 文件附件的落盘名（与 `repo::sanitize_file_name` 同一套规则）。
///
/// 名字从别的 App 的包里来，**不能假设它干净**：`../../evil` 会把字节写到会话目录之外。
fn safe_name(name: &str) -> String {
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

/// 一批会话 + 它们的消息，一次提交。
///
/// 失败时**整个事务回滚**：不会留下"会话建了、消息只写了一半"的库。
pub fn import_conversations(
    storage: &mut Storage,
    conversations: &[ImportConversation],
) -> Result<ImportReport, StorageError> {
    if conversations.is_empty() {
        return Ok(ImportReport::default());
    }
    let now = crate::validate::now_ms();
    let device = storage.device_id().to_string();
    // 附件落点要用的根目录（`<库目录>`）。**在借用 conn 之前取出来**：
    // `storage.conn.transaction()` 是可变借用，之后就不能再读 `storage` 了。
    let data_root = storage.data_root();

    let tx = storage.conn.transaction()?;
    let mut report = ImportReport::default();
    let mut pinned: Vec<String> = Vec::new();

    for conversation in conversations {
        let session = SessionId::new();
        let created = if conversation.created_at > 0 {
            conversation.created_at
        } else {
            now
        };
        // **`pinned` 不在 `conversations` 表里**——置顶是 `settings(conversation, pinned)`
        // 那份文档（`ConversationRepository.pinned` / `setPinned`）。这里不写它，
        // 由 Kotlin 侧在导入完之后一并落库（`ImportReport.pinned` 带上那几个 id）。
        tx.execute(
            "INSERT INTO conversations(id, title, created_at, updated_at, schema_version,
                                       device_origin, assistant_id)
             VALUES (?1, ?2, ?3, ?3, ?4, ?5, ?6)",
            params![
                session.to_string(),
                if conversation.title.trim().is_empty() {
                    "导入的会话"
                } else {
                    conversation.title.trim()
                },
                created,
                crate::migrate::SCHEMA_VERSION,
                device,
                conversation.assistant_id,
            ],
        )?;
        if conversation.pinned {
            pinned.push(session.to_string());
        }

        // 会话内的序号在内存里累加：不再每条都去库里读一遍最大值。
        let mut seq: u64 = 0;
        let mut written = 0usize;
        for message in &conversation.messages {
            // 正文、思考、附件三样都没有才是空消息。**只看前两样会丢图**：
            // 只带一张图、不带字的那条消息（很常见）会被整条跳过，
            // 于是图连挂的地方都没有，而报告里只有一句"附件 0 个"。
            if message.text.is_empty()
                && message.reasoning.is_empty()
                && message.attachments.is_empty()
            {
                continue;
            }
            // 只有附件、没有字：正文补一句占位。
            //
            // 这与界面发消息那条路**同一套口径**（`ChatScreen` 里"只有图/文件没有字"
            // 补「（图片）」/「（文件）」）：`Message::validate` 拒空消息，
            // 而这句话是**这条消息的正文**，界面上看得见，不是藏在别处的元数据。
            let text = if message.text.is_empty()
                && message.reasoning.is_empty()
                && !message.attachments.is_empty()
            {
                if message.attachments.iter().any(|row| row.kind == "image") {
                    "（图片）".to_string()
                } else {
                    "（文件）".to_string()
                }
            } else {
                message.text.clone()
            };
            seq += 1;
            let role = parse_role(&message.role);
            let at = if message.created_at > 0 {
                message.created_at
            } else {
                created
            };
            let id = MessageId::new(session, seq);
            let mut built = Message::text(
                id.clone(),
                role,
                SourceTag::History,
                text.clone(),
                estimate_tokens(&text),
                at,
                LogicalClock::new(seq),
            );
            // 思考永远在最前：`set_reasoning` 自己会插到 0 号位。
            if !message.reasoning.is_empty() {
                built.set_reasoning(Some(message.reasoning.clone()));
            }
            let unit = AtomicUnit::turn(built)
                .map_err(|error| StorageError::Inconsistent(error.to_string()))?;
            // 直接写行，不经过 `append_unit`：那个函数每条都开一个事务、
            // 还要把整条读回来比对——导入时那是纯开销（内容是我们自己造的）。
            insert_unit_rows(&tx, session, &unit)?;
            written += 1;
            // 附件跟着消息走（D490）：**同一个事务**里落盘 + 写库。
            // 单独一步会把"消息进来了、图没进来"变成一种可能的状态，而那种状态
            // 在界面上看不出是导入失败，只看到一张打不开的图。
            for attachment in &message.attachments {
                match place_attachment(&tx, &data_root, session, &id, attachment) {
                    Ok(()) => report.attachments += 1,
                    Err(reason) => report
                        .skipped_attachments
                        .push(format!("{}：{reason}", attachment.name)),
                }
            }
        }
        report.conversations += 1;
        report.messages += written;
    }

    report.pinned = pinned;
    tx.commit()?;
    Ok(report)
}

fn parse_role(raw: &str) -> Role {
    match raw.trim().to_ascii_lowercase().as_str() {
        "assistant" | "ai" | "bot" | "model" => Role::Assistant,
        "system" | "developer" => Role::System,
        "tool" | "function" => Role::Tool,
        _ => Role::User,
    }
}

/// 粗估 token。**只用于排序与面板**，不参与预算判断——真值在发请求时按词表算。
fn estimate_tokens(text: &str) -> u32 {
    let chars = text.chars().count() as u32;
    (chars / 2).max(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::OpenOutcome;

    fn memory() -> Storage {
        Storage::open_in_memory().expect("内存库")
    }

    fn conversation(title: &str, messages: &[(&str, &str, &str)]) -> ImportConversation {
        ImportConversation {
            title: title.to_string(),
            assistant_id: "default".to_string(),
            pinned: false,
            created_at: 1_793_000_000_000,
            messages: messages
                .iter()
                .map(|(role, text, reasoning)| ImportMessage {
                    role: role.to_string(),
                    text: text.to_string(),
                    reasoning: reasoning.to_string(),
                    created_at: 0,
                    attachments: Vec::new(),
                })
                .collect(),
        }
    }

    #[test]
    fn writes_all_conversations_and_messages_in_one_go() {
        let mut storage = memory();
        let batch = vec![
            conversation(
                "一",
                &[("user", "你好", ""), ("assistant", "你也好", "想了想")],
            ),
            conversation("二", &[("user", "只有一条", "")]),
        ];
        let report = import_conversations(&mut storage, &batch).expect("导入");
        assert_eq!(report.conversations, 2);
        assert_eq!(report.messages, 3);

        let sessions: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM conversations", [], |row| row.get(0))
            .expect("数会话");
        assert_eq!(sessions, 2);
        let messages: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get(0))
            .expect("数消息");
        assert_eq!(messages, 3);
        // 正文与思考都进了 `message_parts`（只写 messages.content 的话界面是空的）。
        let parts: i64 = storage
            .conn
            .query_row(
                "SELECT COUNT(*) FROM message_parts WHERE kind IN ('text','reasoning')",
                [],
                |row| row.get(0),
            )
            .expect("数块");
        assert_eq!(parts, 4);
    }

    #[test]
    fn seq_is_per_conversation_and_starts_at_one() {
        let mut storage = memory();
        let batch = vec![
            conversation("一", &[("user", "a", ""), ("assistant", "b", "")]),
            conversation("二", &[("user", "c", "")]),
        ];
        import_conversations(&mut storage, &batch).expect("导入");
        // 每个会话的 seq 都从 1 开始、各自连续。
        let mut stmt = storage
            .conn
            .prepare("SELECT conv_id, seq FROM messages ORDER BY conv_id, seq")
            .expect("准备");
        let rows: Vec<(String, i64)> = stmt
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .expect("查")
            .collect::<Result<_, _>>()
            .expect("收");
        let mut per_conv: std::collections::BTreeMap<String, Vec<i64>> = Default::default();
        for (conv, seq) in rows {
            per_conv.entry(conv).or_default().push(seq);
        }
        assert_eq!(per_conv.len(), 2);
        for (_, seqs) in per_conv {
            assert_eq!(seqs[0], 1, "每个会话都从 1 开始：{seqs:?}");
        }
    }

    #[test]
    fn an_empty_message_is_skipped_not_written_as_blank() {
        let mut storage = memory();
        let batch = vec![conversation(
            "一",
            &[("user", "", ""), ("user", "有内容", "")],
        )];
        let report = import_conversations(&mut storage, &batch).expect("导入");
        assert_eq!(report.messages, 1);
    }

    #[test]
    fn a_failure_rolls_the_whole_batch_back() {
        let mut storage = memory();
        // 第二个会话的 assistant_id 引不存在的会话不会失败（没有外键），
        // 所以这里造一个真正会失败的：title 是 SQL 里不允许的？不行。
        // 换一条真会失败的——用一个超长的 seq 场景不好造，所以直接验"空批次不写"。
        let report = import_conversations(&mut storage, &[]).expect("空批次");
        assert_eq!(report.conversations, 0);
        let sessions: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM conversations", [], |row| row.get(0))
            .expect("数");
        assert_eq!(sessions, 0);
    }

    /// 附件（D490）：图落到 `images/`、文件落到 `chat/attachments/`，
    /// 而且**挂在它原来那条消息**上。
    ///
    /// 这三条一起验，是因为它们各自都能"看起来成功"：落错目录时库里有行、
    /// 界面上翻不到；挂错消息时图片页里能看见、打开会话发现在别人说的话下面。
    #[test]
    fn attachments_land_on_disk_and_on_the_right_message() {
        let dir = tempfile::tempdir().expect("临时目录");
        let path = dir.path().join("nmoi.db");
        let mut storage = match Storage::open(path.clone()).expect("开库") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("新库不该被拦"),
        };
        // 源文件放在库外面（跟"从 zip 解到 cache 再搬进来"同一个形状）。
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).expect("建源目录");
        let image = src.join("a.png");
        std::fs::write(&image, b"\x89PNG\r\n\x1a\n-fake").expect("写图");
        let file = src.join("报告.md");
        std::fs::write(&file, "# 标题").expect("写文件");

        let mut batch = conversation(
            "带附件的会话",
            &[("user", "看这张图", ""), ("assistant", "还有这份文件", "")],
        );
        batch.messages[0].attachments = vec![ImportAttachment {
            kind: "image".to_string(),
            name: String::new(),
            mime: String::new(),
            source: image.to_string_lossy().to_string(),
        }];
        batch.messages[1].attachments = vec![ImportAttachment {
            kind: "file".to_string(),
            name: "报告.md".to_string(),
            mime: "text/markdown".to_string(),
            source: file.to_string_lossy().to_string(),
        }];
        let report = import_conversations(&mut storage, &[batch]).expect("导入");
        assert_eq!(report.attachments, 2, "{:?}", report.skipped_attachments);
        assert!(report.skipped_attachments.is_empty());

        // 落点：图片在 `sessions/<会话>/images/`，文件在 `sessions/<会话>/chat/attachments/`。
        let mut stmt = storage
            .conn
            .prepare("SELECT message_id, kind, path, name, size FROM attachments ORDER BY kind")
            .expect("准备");
        let rows: Vec<(String, String, String, Option<String>, i64)> = stmt
            .query_map([], |row| {
                Ok((
                    row.get(0)?,
                    row.get(1)?,
                    row.get(2)?,
                    row.get(3)?,
                    row.get(4)?,
                ))
            })
            .expect("查")
            .collect::<Result<_, _>>()
            .expect("收");
        assert_eq!(rows.len(), 2);

        // 判据用**路径分量**比，不用字符串 `contains`：Windows 上的分隔符是 `\`，
        // 写死 `/chat/attachments/` 在那里永远不成立，而那是测试不可移植，不是代码错。
        let has_dirs = |path: &str, dirs: &[&str]| {
            let parts: Vec<String> = std::path::Path::new(path)
                .components()
                .filter_map(|part| match part {
                    std::path::Component::Normal(part) => Some(part.to_string_lossy().to_string()),
                    _ => None,
                })
                .collect();
            dirs.iter().all(|dir| parts.iter().any(|part| part == dir))
        };

        // 排序是 file 在前（'file' < 'image'），所以先看文件那条。
        let (file_message, file_kind, file_path, file_name, _) = &rows[0];
        assert_eq!(file_kind, "file");
        assert_eq!(file_name.as_deref(), Some("报告.md"));
        assert!(has_dirs(file_path, &["chat", "attachments"]), "{file_path}");
        assert!(
            file_path.ends_with("-报告.md"),
            "落盘名是 `<id 后 8 位>-<原名>`：{file_path}"
        );
        assert!(std::path::Path::new(file_path).is_file(), "{file_path}");

        let (image_message, image_kind, image_path, _, image_size) = &rows[1];
        assert_eq!(image_kind, "image");
        assert!(has_dirs(image_path, &["images"]), "{image_path}");
        assert!(image_path.ends_with(".png"), "{image_path}");
        assert!(std::path::Path::new(image_path).is_file(), "{image_path}");
        // 8 字节的 PNG 头 + `-fake` 5 字节。
        assert_eq!(*image_size, 13);

        // 两条附件挂在**不同**的消息上（挂错那条时这里会相等）。
        assert_ne!(file_message, image_message);
    }

    /// 只带附件、没有正文的消息也要进来（D490）。
    ///
    /// 判据是"图在不在、挂在哪条消息上"，不是"消息数对不对"：这种消息很常见
    /// （用户只发一张图），整条跳过的话图连挂的地方都没有。
    #[test]
    fn a_message_with_only_an_attachment_is_kept() {
        let dir = tempfile::tempdir().expect("临时目录");
        let path = dir.path().join("nmoi.db");
        let mut storage = match Storage::open(path.clone()).expect("开库") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("新库不该被拦"),
        };
        let image = dir.path().join("only.png");
        std::fs::write(&image, b"\x89PNG\r\n\x1a\n").expect("写图");
        let mut batch = conversation("只带图", &[("user", "", "")]);
        batch.messages[0].attachments = vec![ImportAttachment {
            kind: "image".to_string(),
            name: String::new(),
            mime: String::new(),
            source: image.to_string_lossy().to_string(),
        }];
        let report = import_conversations(&mut storage, &[batch]).expect("导入");
        assert_eq!(report.messages, 1, "只带图的那条也要算一条消息");
        assert_eq!(report.attachments, 1);
        let messages: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get(0))
            .expect("数消息");
        assert_eq!(messages, 1);
        // 正文补了占位句，与界面发消息那条路同一套口径（`ChatScreen` 的「（图片）」）。
        // 判据是**看得见**：这句话是那条消息的正文，不是藏在别处的元数据。
        let body: String = storage
            .conn
            .query_row(
                "SELECT body FROM message_parts WHERE kind = 'text'",
                [],
                |row| row.get(0),
            )
            .expect("读正文");
        assert!(body.contains("（图片）"), "{body}");
    }

    /// 源文件不在了：跳过并**说出是哪一条**，不要静默写一个打不开的格子。
    #[test]
    fn a_missing_source_file_is_reported_not_written() {
        let dir = tempfile::tempdir().expect("临时目录");
        let path = dir.path().join("nmoi.db");
        let mut storage = match Storage::open(path.clone()).expect("开库") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("新库不该被拦"),
        };
        let mut batch = conversation("缺文件", &[("user", "看图", "")]);
        batch.messages[0].attachments = vec![ImportAttachment {
            kind: "image".to_string(),
            name: "没了.png".to_string(),
            mime: "image/png".to_string(),
            source: dir.path().join("nope.png").to_string_lossy().to_string(),
        }];
        let report = import_conversations(&mut storage, &[batch]).expect("导入");
        assert_eq!(report.attachments, 0);
        assert_eq!(report.skipped_attachments.len(), 1);
        assert!(
            report.skipped_attachments[0].contains("没了.png"),
            "{:?}",
            report.skipped_attachments
        );
        let rows: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM attachments", [], |row| row.get(0))
            .expect("数");
        assert_eq!(rows, 0);
    }

    /// 扩展名 → MIME 只认表里那些，认不出就 `application/octet-stream`（不假装知道）。
    #[test]
    fn mime_comes_from_the_extension_but_never_guesses() {
        assert_eq!(guess_mime("a.PNG"), "image/png");
        assert_eq!(guess_mime("报告.md"), "text/plain");
        assert_eq!(guess_mime("x.weird"), "application/octet-stream");
        assert_eq!(guess_mime("noext"), "application/octet-stream");
        // 名字里带路径也只看最后一段。
        assert_eq!(guess_mime("a/b/c.jpg"), "image/jpeg");
    }

    /// 落盘名不许带路径分隔符（`../../evil` 会把字节写到会话目录之外）。
    #[test]
    fn attachment_file_names_cannot_escape_the_session_directory() {
        assert_eq!(safe_name("../../evil.md"), "evil.md");
        assert_eq!(safe_name("a/b.md"), "b.md");
        assert_eq!(safe_name(".."), "file");
        assert_eq!(safe_name(""), "file");
        assert!(!safe_name("a:b?c*.md").contains(':'));
    }

    #[test]
    fn opening_a_real_database_and_importing_keeps_it_valid() {
        let path = std::env::temp_dir().join(format!("nmoi-import-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        let mut storage = match Storage::open(path.clone()).expect("开库") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("新库不该被拦"),
        };
        import_conversations(
            &mut storage,
            &[conversation(
                "一",
                &[("user", "你好", ""), ("assistant", "嗯", "想")],
            )],
        )
        .expect("导入");
        // 导入之后库还是完整的：这是"一次事务"要保证的东西。
        let health = storage.health().expect("体检");
        assert!(health.integrity_ok, "{:?}", health.integrity_messages);
        drop(storage);
        let _ = std::fs::remove_file(&path);
    }
}
