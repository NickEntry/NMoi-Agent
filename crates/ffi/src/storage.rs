//! 存储面的 C ABI：打开 / 体检 / 收口 / 落消息 / 读会话 / 备份。
//!
//! # `open` 的三种结局都写在 JSON 里（D57）
//!
//! `Ready` 给句柄；`Blocked`（L3 语义损坏，等用户选恢复方式）**不给句柄**，只给问题清单；
//! 真失败给 `error`。把前两种压成"成功/失败"会让 UI 少一条路——用户看到"打开失败"
//! 却不知道其实可以恢复。
//!
//! # 这里不做压缩、不做模型调用
//!
//! 这个文件里全是"用户/编排层说要存什么就存什么"。压缩的提交（`commit_compression`）
//! 是事务级操作，等 F2 的 turn 面一起接，免得现在开一个半截的口子。

use std::ffi::c_char;
use std::str::FromStr;

use nmoi_core::budget::Segment;
use nmoi_core::clock::LogicalClock;
use nmoi_core::estimate_tokens;
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::{AtomicUnit, Message, Role};
use nmoi_core::source::SourceTag;
use nmoi_core::{Estimator, Level};
use nmoi_storage::versions::VersionView;
use nmoi_storage::{OpenOutcome, Storage};
use serde_json::{json, Value};

use crate::handles::{insert_storage_counted, remove_storage, reuse_storage_by_path, with_storage};
use crate::json::{read_opt_str, read_str, run_json, FfiError, FfiResult};

fn storage_error(error: impl std::fmt::Display) -> FfiError {
    FfiError::new("storage", error.to_string())
}

fn parse_session(text: &str) -> FfiResult<SessionId> {
    SessionId::from_str(text)
        .map_err(|error| FfiError::new("id", format!("会话 id 不合法：{error}")))
}

fn parse_message(text: &str) -> FfiResult<MessageId> {
    MessageId::from_str(text)
        .map_err(|error| FfiError::new("id", format!("消息 id 不合法：{error}")))
}

fn parse_role(text: &str) -> FfiResult<Role> {
    match text {
        "user" => Ok(Role::User),
        "assistant" => Ok(Role::Assistant),
        "system" => Ok(Role::System),
        other => Err(FfiError::new(
            "bad_argument",
            format!("role 只能是 user / assistant / system，收到 `{other}`"),
        )),
    }
}

/// 打开（必要时新建并迁移）一个库。
///
/// 入参：`path` —— 库文件路径，父目录会被创建（SQLite 自己建文件）。
/// 出参：`{"ok":true,"state":"ready","handle":7,"path":"…","device_id":"…"}`
/// 或 `{"ok":true,"state":"blocked","issues":3,"report":{…}}`
/// 或 `{"ok":false,"error":{"kind":"storage",…}}`
#[no_mangle]
pub extern "C" fn nmoi_storage_open_json(path: *const c_char) -> *mut c_char {
    run_json(|| {
        let path = read_str(path, "path")?;
        // 这个库已经开着：直接复用（D624）。以前是先 `Storage::open`（quick_check +
        // 结构扫描）再查有没有同路径的句柄——最贵的那一步每次都白跑。
        if let Some(handle) = reuse_storage_by_path(path) {
            let device = with_storage(handle, |storage| Ok(storage.device_id().to_string()))?;
            return Ok(json!({
                "state": "ready",
                "handle": handle,
                "path": path,
                "device_id": device,
                "shared": true,
            }));
        }
        match Storage::open(path) {
            Ok(OpenOutcome::Ready(storage)) => {
                let device = storage.device_id().to_string();
                // D539：同一路径已经开着就复用（`shared: true`），不再新开一条连接。
                // 开一次库 500 ms 上下，而进一个会话要读十几次。
                let (handle, shared) = insert_storage_counted(storage);
                Ok(json!({
                    "state": "ready",
                    "handle": handle,
                    "path": path,
                    "device_id": device,
                    "shared": shared,
                }))
            }
            Ok(OpenOutcome::Blocked(blocked)) => Ok(json!({
                "state": "blocked",
                "path": blocked.path().display().to_string(),
                "issues": blocked.report().issues.len(),
                "report": serde_json::to_value(blocked.report()).unwrap_or(Value::Null),
                "hint": "库没通过 L3 语义校验，没有给出句柄；恢复方式由用户选，不自动修",
            })),
            Err(error) => Err(storage_error(error)),
        }
    })
}

/// 带着"看过了、继续"开库（D452）。
///
/// 与 [`nmoi_storage_open_json`] 的唯一区别：结构级校验报了阻塞也**照样给句柄**。
/// 存在的理由：一条陈年坏记录不该让整个应用打不开。界面把问题摆出来，用户点「继续」
/// 之后走这里。**不修数据**——原文一个字节都不动（要修走 `nmoi_storage_repair_block_json`）。
///
/// 出参：`{"ok":true,"state":"ready","handle":9,"forced":true,"issues":2,"report":{…}}`
#[no_mangle]
pub extern "C" fn nmoi_storage_open_forced_json(path: *const c_char) -> *mut c_char {
    run_json(|| {
        let path = read_str(path, "path")?;
        match Storage::open(path) {
            Ok(OpenOutcome::Ready(storage)) => {
                let device = storage.device_id().to_string();
                let (handle, shared) = insert_storage_counted(storage);
                Ok(json!({
                    "state": "ready",
                    "handle": handle,
                    "path": path,
                    "device_id": device,
                    "shared": shared,
                    "forced": false,
                    "issues": 0,
                }))
            }
            Ok(OpenOutcome::Blocked(blocked)) => {
                // 报告要在 `accept` 之前取：那个动作把 `Blocked` 拆成 `Storage` 与报告。
                let report = serde_json::to_value(blocked.report()).unwrap_or(Value::Null);
                let issues = blocked.report().issues.len();
                let (storage, _) = blocked.accept();
                let device = storage.device_id().to_string();
                let (handle, shared) = insert_storage_counted(storage);
                Ok(json!({
                    "state": "ready",
                    "handle": handle,
                    "path": path,
                    "device_id": device,
                    "shared": shared,
                    // `forced:true` = 这个库是在"没通过校验"的状态下被打开的。
                    // 界面拿它去标一条常驻提示，不是一次性 toast。
                    "forced": true,
                    "issues": issues,
                    "report": report,
                }))
            }
            Err(error) => Err(storage_error(error)),
        }
    })
}

/// 关掉句柄。幂等：重复关闭返回 `{"closed":false}` 而不是报错。
#[no_mangle]
pub extern "C" fn nmoi_storage_close_json(handle: u64) -> *mut c_char {
    run_json(|| Ok(json!({ "closed": remove_storage(handle) })))
}

/// 重新体检：完整性 + 语义 + 隔离区计数（`HealthReport` 原样摊平）。
#[no_mangle]
pub extern "C" fn nmoi_storage_health_json(handle: u64) -> *mut c_char {
    run_json(|| {
        let report = with_storage(handle, |storage| storage.health().map_err(storage_error))?;
        Ok(serde_json::to_value(report).unwrap_or(Value::Null))
    })
}

/// 库体检：**按块**列问题（D451）。界面「库错误」那一页用它。
///
/// 入参：`blocks` 逗号分隔的块名（`settings,sessions,dividers,archive,attachments,secrets`），
/// 空串 = 全部。`session` 可选（只查某一条会话）。
///
/// 出参：
/// ```json
/// {"ok":true,"blocks":[{"key":"settings","label":"设置项","issues":3,"repairable":true}],
///  "issues":[{"id":"broken_setting:settings:provider/p1","block":"settings",
///             "code":"broken_setting","severity":"warning","table":"settings",
///             "row_key":"provider/p1","detail":"…","repair":"quarantine_row"}],
///  "total":3}
/// ```
///
/// 为什么按块：用户要的是"点『设置项』只清设置项"——一块一块修，
/// 别为了修一个坏供应商把所有会话都隔离掉。
#[no_mangle]
pub extern "C" fn nmoi_storage_issues_json(
    handle: u64,
    blocks: *const c_char,
    session: *const c_char,
) -> *mut c_char {
    use nmoi_storage::validate::Block;
    run_json(|| {
        let wanted: Vec<Block> = match read_opt_str(blocks, "blocks")? {
            None | Some("") => Block::ALL.to_vec(),
            Some(text) => {
                let mut out = Vec::new();
                for part in text.split(',') {
                    let name = part.trim();
                    if name.is_empty() {
                        continue;
                    }
                    let block = Block::ALL
                        .into_iter()
                        .find(|block| block.as_str() == name)
                        .ok_or_else(|| {
                            FfiError::new(
                                "bad_argument",
                                format!(
                                    "认不出的块 `{name}`；只收 {}",
                                    Block::ALL.map(|b| b.as_str()).join(" / ")
                                ),
                            )
                        })?;
                    out.push(block);
                }
                out
            }
        };
        let session_id = match read_opt_str(session, "session")? {
            None | Some("") => None,
            Some(text) => Some(parse_session(text)?),
        };
        // 先把 id 转成字符串再借出去：`Scope::Session` 借的是 `&str`，
        // 直接写 `&id.to_string()` 会借到一个当场就释放的临时值。
        let session_text = session_id.map(|id| id.to_string());
        with_storage(handle, |storage| {
            let scope = match session_text.as_deref() {
                Some(text) => nmoi_storage::validate::Scope::Session(text),
                None => nmoi_storage::validate::Scope::All,
            };
            let report = storage.scan_blocks(scope, &wanted).map_err(storage_error)?;
            // 按块汇总：界面上一行一块，点开才是逐条。
            let rows: Vec<Value> = wanted
                .iter()
                .map(|block| {
                    let count = report.issues.iter().filter(|i| i.block == *block).count();
                    json!({
                        "key": block.as_str(),
                        "label": block.label(),
                        "issues": count,
                        "repairable": block.repairable(),
                    })
                })
                .collect();
            Ok(json!({
                "blocks": rows,
                "issues": serde_json::to_value(&report.issues).unwrap_or(Value::Null),
                "total": report.issues.len(),
                "scanned": report.scanned,
            }))
        })
    })
}

/// 清掉某一块的坏数据（D451）。**按块**，不是全库。
///
/// 入参：`{"block":"settings"}`。出参：`{"recovered":N,"undone":false}`。
///
/// 与 `restore_defaults` 的关系：那个修"全部阻塞项"，这个只修一块。
/// 判据：清完之后**再查那一块**应该是干净的；别的块一个都没动。
///
/// # 设置项的重置
///
/// `settings` 那一块走的是 `Repair::QuarantineRow`——**删掉那一行**等于回到默认。
/// 原值进隔离区（`settings_repair` 只记哈希，`heal` 的隔离表存原文），
/// 所以能撤销。别的文档一个不动。
#[no_mangle]
pub extern "C" fn nmoi_storage_repair_block_json(handle: u64, spec: *const c_char) -> *mut c_char {
    use nmoi_storage::validate::Block;
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("spec 不是合法 JSON：{error}"))
        })?;
        let name = root
            .get("block")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 block"))?;
        let block = Block::ALL
            .into_iter()
            .find(|block| block.as_str() == name)
            .ok_or_else(|| {
                FfiError::new(
                    "bad_argument",
                    format!(
                        "认不出的块 `{name}`；只收 {}",
                        Block::ALL.map(|b| b.as_str()).join(" / ")
                    ),
                )
            })?;
        with_storage(handle, |storage| {
            let report = storage
                .scan_blocks(nmoi_storage::validate::Scope::All, &[block])
                .map_err(storage_error)?;
            if report.issues.is_empty() {
                return Ok(json!({ "recovered": 0, "block": block.as_str() }));
            }
            let outcome = storage.repair_issues(&report).map_err(storage_error)?;
            Ok(json!({
                "block": block.as_str(),
                "recovered": outcome.recovered_count(),
            }))
        })
    })
}

/// 启动收口：**只报告，不猜**（D47）。
///
/// 报三类：以 user/tool 结尾、没等到回复的会话；未闭合的工具单元；已有 `incomplete` 计数。
/// 不补假 `tool_result`、不自动删——修只由用户显式选择（`abandon`）来做。
#[no_mangle]
pub extern "C" fn nmoi_storage_reconcile_json(handle: u64) -> *mut c_char {
    run_json(|| {
        let report = with_storage(handle, |storage| storage.reconcile().map_err(storage_error))?;
        let pending: Vec<Value> = report
            .pending_turns
            .iter()
            .map(|turn| {
                json!({
                    "session": turn.session.to_string(),
                    "last_seq": turn.last_seq,
                    "last_role": turn.last_role.as_str(),
                    "last_at": turn.last_at,
                })
            })
            .collect();
        let open: Vec<Value> = report
            .open_units
            .iter()
            .map(|unit| {
                json!({
                    "session": unit.session.to_string(),
                    "unit": unit.unit_id.to_string(),
                    "first_seq": unit.first_seq,
                    "pending_calls": unit
                        .pending_calls
                        .iter()
                        .map(|(id, name)| json!({ "call_id": id, "name": name }))
                        .collect::<Vec<_>>(),
                    "last_at": unit.last_at,
                })
            })
            .collect();
        Ok(json!({
            "clean": report.is_clean(),
            "needs_attention": report.needs_attention(),
            "summary": report.summary(),
            "conversations": report.conversations,
            "units": report.units,
            "incomplete_messages": report.incomplete_messages,
            "pending_turns": pending,
            "open_units": open,
        }))
    })
}

/// 新建会话，返回 `{"session":"<uuidv7>","assistant":"<id>"}`。
///
/// `assistant`（D174）是**必填**的：会话落在哪个助手的列表里由它决定，
/// 没有"默认那个助手"这种隐式回退——界面上看到的是哪个助手，建出来的就该归哪个，
/// 否则用户会在切换助手之后发现自己的新会话不见了。
#[no_mangle]
pub extern "C" fn nmoi_storage_create_conversation_json(
    handle: u64,
    title: *const c_char,
    assistant: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let title = read_str(title, "title")?;
        let assistant = read_str(assistant, "assistant")?;
        if assistant.trim().is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "`assistant` 不能是空串：会话必须归到某个助手",
            ));
        }
        with_storage(handle, |storage| {
            let device = storage.device_id().to_string();
            let session = storage
                .create_conversation(title, &device, assistant)
                .map_err(storage_error)?;
            Ok(json!({ "session": session.to_string(), "assistant": assistant }))
        })
    })
}

/// 记下"这个会话现在用哪个模型"（D101）。
/// 改会话标题（0.15d）。出参：`{renamed: true}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_rename_conversation_json(
    handle: u64,
    session: *const c_char,
    title: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let title = read_str(title, "title")?;
        with_storage(handle, |storage| {
            storage
                .rename_conversation(session_id, title)
                .map_err(storage_error)
        })?;
        Ok(json!({ "renamed": true }))
    })
}

/// 这个会话欠着什么（D323）：`{"summaries":N,"incomplete":["<消息 id>",…]}`。
///
/// 两样都**不进上下文**——一个是归档列、一个是消息列，展开请求时都不看它们。
/// 界面拿它画两种标记：索引待补（下次请求会先补上）、这一条没说完（续话才清）。
#[no_mangle]
pub extern "C" fn nmoi_storage_interrupts_json(handle: u64, session: *const c_char) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let interrupts = with_storage(handle, |storage| {
            storage.interrupts(session_id).map_err(storage_error)
        })?;
        Ok(json!({
            "summaries": interrupts.summaries,
            "incomplete": interrupts
                .incomplete
                .iter()
                .map(|id| id.to_string())
                .collect::<Vec<_>>(),
        }))
    })
}

/// 这个 request_id 对应的用户消息还在不在（D632）。
///
/// 出参：`{"saved":true}`。发送失败之后界面拿它判"这一轮那句话到底落库没有"——
/// 以前比最后一条用户消息的正文，同一句话发第二遍就分不清。
#[no_mangle]
pub extern "C" fn nmoi_storage_request_saved_json(
    handle: u64,
    request: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let text = read_str(request, "request")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("request 不是合法 JSON：{error}"))
        })?;
        let request_id = root
            .get("request_id")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|id| !id.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 request_id"))?;
        let saved = with_storage(handle, |storage| {
            storage
                .turn_request_saved(request_id)
                .map_err(storage_error)
        })?;
        Ok(json!({ "saved": saved }))
    })
}

/// 读一条会话的待办清单（D541）。只读。
///
/// 出参：`{"revision":12,"items":[{id,text,state,created_at,updated_at,note?}],"pending":3}`。
///
/// 界面靠它画那个 todo 面板。**`read` 这条路不加 revision**——它是给人看的，
/// 不是模型动过；托管模式的"有没有推进"只认工具调用那一条路。
#[no_mangle]
pub extern "C" fn nmoi_storage_todo_json(handle: u64, session: *const c_char) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let list = with_storage(handle, |storage| {
            let doc = storage
                .get_doc(
                    nmoi_storage::settings::Scope::Conversation,
                    &format!("todo/{session_id}"),
                )
                .map_err(storage_error)?;
            Ok(doc
                .and_then(|doc| {
                    serde_json::from_str::<nmoi_core::todo::TodoList>(&doc.payload).ok()
                })
                .unwrap_or_default())
        })?;
        Ok(json!({
            "revision": list.revision,
            "pending": list.pending().len(),
            "items": list.items.iter().map(|item| json!({
                "id": item.id,
                "text": item.text,
                "state": item.state.as_str(),
                "created_at": item.created_at,
                "updated_at": item.updated_at,
                "note": item.note,
            })).collect::<Vec<_>>(),
        }))
    })
}

/// 从某条消息分叉（D512）：把这条消息（含）之前的单元复制到一条新会话。
///
/// 入参 `{"session":"…","message":"<消息 id>","title":"可选"}`；
/// 出参 `{"session":"<新会话 id>","title":"…","copied":N}`。
///
/// 切点按**单元**算（一个单元是一轮），从中间切开会让那一轮的工具结果与正文分家。
#[no_mangle]
pub extern "C" fn nmoi_storage_branch_json(handle: u64, spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let session = parse_session(
            root.get("session")
                .and_then(Value::as_str)
                .ok_or_else(|| FfiError::new("bad_argument", "缺 `session`：从哪条会话分叉"))?,
        )?;
        let message = parse_message(
            root.get("message")
                .and_then(Value::as_str)
                .ok_or_else(|| FfiError::new("bad_argument", "缺 `message`：切在哪一条消息上"))?,
        )?;
        let title = root.get("title").and_then(Value::as_str);
        let outcome = with_storage(handle, |storage| {
            storage
                .branch_conversation(session, message, title)
                .map_err(storage_error)
        })?;
        Ok(json!({
            "session": outcome.session.to_string(),
            "title": outcome.title,
            "copied": outcome.units,
        }))
    })
}

/// 列表里默认给几条。搜索结果是"翻一翻"的东西，50 条足够；
/// 真要多，界面那一层自己加"再搜 200 条"。
const DEFAULT_SEARCH_LIMIT: usize = 50;
/// 一次最多给几条。**这是上限不是目标**：再多就不该在一屏里翻，而该收窄关键词。
const MAX_SEARCH_LIMIT: usize = 200;

/// 会话搜索（D510）。
///
/// 入参 `{"query":"…","limit":50}`；`limit` 缺省 50、超过 200 按 200 算。
/// 出参 `{"query","count","hits":[{session,title,message,seq,role,snippet,at}]}`。
///
/// 空 `query` 返回 `count=0`（不是全部）：搜索框里一个字都没输时给一屏结果，
/// 与列表没有区别，用户会以为搜索没生效。
#[no_mangle]
pub extern "C" fn nmoi_storage_search_json(handle: u64, spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let query = root
            .get("query")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_string();
        let limit = root
            .get("limit")
            .and_then(Value::as_u64)
            .unwrap_or(DEFAULT_SEARCH_LIMIT as u64)
            .clamp(1, MAX_SEARCH_LIMIT as u64) as usize;
        let assistant = root
            .get("assistant")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|id| !id.is_empty());
        let hits = with_storage(handle, |storage| {
            storage
                .search_messages_in(&query, limit, assistant)
                .map_err(storage_error)
        })?;
        Ok(json!({
            "query": query,
            "count": hits.len(),
            "hits": hits
                .iter()
                .map(|hit| json!({
                    "session": hit.session.to_string(),
                    "title": hit.title,
                    "message": hit.message.to_string(),
                    "seq": hit.seq,
                    "role": hit.role,
                    "snippet": hit.snippet,
                    "at": hit.at,
                }))
                .collect::<Vec<_>>(),
        }))
    })
}

/// 「已读」（D648）：删掉这条消息上的报错块，整条只剩报错块就连消息一起删。
///
/// 出参：`{dismissed: bool}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_dismiss_error_json(
    handle: u64,
    message: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let text = read_str(message, "message")?;
        let id = parse_message(text)?;
        with_storage(handle, |storage| {
            let dismissed = storage.dismiss_error(&id).map_err(storage_error)?;
            Ok(json!({ "dismissed": dismissed }))
        })
    })
}

/// 删一个会话（0.15d）。出参：`{deleted: bool}`。
///
/// `deleted=false` 不算失败：两个入口（长按菜单、多选删除）同时点到同一条是真会发生的。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_conversation_json(
    handle: u64,
    session: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let deleted = with_storage(handle, |storage| {
            storage
                .delete_conversation(session_id)
                .map_err(storage_error)
        })?;
        Ok(json!({ "deleted": deleted }))
    })
}

/// 删一批会话（D354）：`sessions` 是 JSON 数组的会话 id。
///
/// 出参：`{deleted: <删掉的个数>, results: [bool…]}`——`results` 与入参一一对应，
/// `false` = 那一条本来就不在（两个入口同时点到同一条是真会发生的，不算失败）。
///
/// **一次开库、一次事务**：多选删十个会话，开库那一步（quick_check + L3 全表扫）
/// 只付一次，而不是十次。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_conversations_json(
    handle: u64,
    sessions: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let raw = read_str(sessions, "sessions")?;
        let parsed: Value = serde_json::from_str(raw).map_err(|error| {
            FfiError::new("bad_argument", format!("sessions 不是 JSON 数组：{error}"))
        })?;
        let items = parsed.as_array().ok_or_else(|| {
            FfiError::new("bad_argument", "sessions 必须是会话 id 数组".to_string())
        })?;
        let mut ids = Vec::with_capacity(items.len());
        for item in items {
            let text = item.as_str().ok_or_else(|| {
                FfiError::new("bad_argument", "sessions 里每一项都要是字符串".to_string())
            })?;
            ids.push(parse_session(text)?);
        }
        let results = with_storage(handle, |storage| {
            storage.delete_conversations(&ids).map_err(storage_error)
        })?;
        let deleted = results.iter().filter(|removed| **removed).count();
        Ok(json!({ "deleted": deleted, "results": results }))
    })
}

/// 复制一个会话（0.15d / D207）：新建一条，把消息整份拷过去。
///
/// `title` 空串 = 用默认的「原标题 副本」；给出非空串就用它。
/// 返回 `{"session":"<新会话 id>","copied":<消息条数>,"source":"<原会话 id>"}`——
/// 界面要能立刻说"复制了几条"，而不是只回一个 ok（那种页面上用户只能靠翻列表确认）。
#[no_mangle]
pub extern "C" fn nmoi_storage_copy_conversation_json(
    handle: u64,
    session: *const c_char,
    title: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let title = read_str(title, "title")?;
        let title = if title.trim().is_empty() {
            None
        } else {
            Some(title)
        };
        with_storage(handle, |storage| {
            let copied = storage
                .copy_conversation(session_id, title)
                .map_err(storage_error)?;
            let messages = storage.message_count(copied).map_err(storage_error)?;
            Ok(json!({
                "session": copied.to_string(),
                "copied": messages,
                "source": session_id.to_string(),
            }))
        })
    })
}

/// 只把选中的几条消息复制到一条新会话（D552，界面上的「复制到新会话」）。
///
/// 入参 `{"session":"…","messages":["<消息 id>",…],"title":"可选"}`；
/// 出参 `{"session":"<新会话 id>","title":"…","copied":N,"source":"<原会话 id>"}`。
///
/// 与 `nmoi_storage_branch_json` 的区别是**判据**：那条是"从这条往前都算"，
/// 这条是"就这几条，中间隔着的不要"。两条各一个动词，界面上也是两个入口
/// （消息「更多 → 创建分支」与多选顶栏「复制到新会话」）。
#[no_mangle]
pub extern "C" fn nmoi_storage_copy_messages_json(handle: u64, spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let session = parse_session(
            root.get("session")
                .and_then(Value::as_str)
                .ok_or_else(|| FfiError::new("bad_argument", "缺 `session`：从哪条会话里挑"))?,
        )?;
        let items = root
            .get("messages")
            .and_then(Value::as_array)
            .ok_or_else(|| {
                FfiError::new(
                    "bad_argument",
                    "缺 `messages`：要复制哪几条（消息 id 的数组）",
                )
            })?;
        if items.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "`messages` 是空的：先勾一条".to_string(),
            ));
        }
        let mut ids = Vec::with_capacity(items.len());
        for item in items {
            let raw = item.as_str().ok_or_else(|| {
                FfiError::new("bad_argument", "messages 里每一项都要是消息 id 字符串")
            })?;
            ids.push(parse_message(raw)?);
        }
        let title = root.get("title").and_then(Value::as_str);
        let outcome = with_storage(handle, |storage| {
            storage
                .copy_messages(session, ids, title)
                .map_err(storage_error)
        })?;
        Ok(json!({
            "session": outcome.session.to_string(),
            "title": outcome.title,
            "copied": outcome.units,
            "source": session.to_string(),
        }))
    })
}

/// 存一张图片（D208）。`data` 是 base64（Kotlin 侧 `Base64.encodeToString` 会带换行，
/// 解码时去掉）。出参 `{"id","message","mime","size"}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_put_attachment_json(
    handle: u64,
    session: *const c_char,
    message: *const c_char,
    mime: *const c_char,
    data: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let message_id = parse_message(read_str(message, "message")?)?;
        let mime = read_str(mime, "mime")?;
        let encoded = read_str(data, "data")?;
        let bytes = nmoi_core::base64::decode(encoded)
            .ok_or_else(|| FfiError::new("bad_argument", "`data` 不是合法 base64"))?;
        with_storage(handle, |storage| {
            let id = storage
                .put_attachment(session_id, &message_id, mime, &bytes)
                .map_err(storage_error)?;
            Ok(json!({
                "id": id,
                "message": message_id.to_string(),
                "mime": mime,
                "size": bytes.len(),
            }))
        })
    })
}

/// 取一张图片（D208）：出参 `{"id","mime","data"}`，`data` 是 base64。
#[no_mangle]
pub extern "C" fn nmoi_storage_attachment_json(
    handle: u64,
    attachment: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let id = read_str(attachment, "attachment")?;
        with_storage(handle, |storage| {
            let (mime, bytes) = storage.attachment(id).map_err(storage_error)?;
            Ok(json!({
                "id": id,
                "mime": mime,
                "data": nmoi_core::base64::encode(&bytes),
            }))
        })
    })
}

/// 一个会话的附件清单（D208）：`{"items":[{"id","message","mime","size"}]}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_list_attachments_json(
    handle: u64,
    session: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        with_storage(handle, |storage| {
            let items: Vec<Value> = storage
                .attachments_of(session_id)
                .map_err(storage_error)?
                .into_iter()
                .map(|info| {
                    json!({
                        "id": info.id,
                        "message": info.message.to_string(),
                        "name": info.name,
                        "mime": info.mime,
                        "size": info.size,
                        "kind": info.kind,
                        // D423：界面按这条路径判"用户发来的还是 AI 写的"。没落盘的行是 null。
                        "path": info.path,
                    })
                })
                .collect();
            Ok(json!({ "session": session_id.to_string(), "items": items }))
        })
    })
}

/// 全部附件（D216）：存储管理页用，带会话标题与盘上路径。
#[no_mangle]
pub extern "C" fn nmoi_storage_list_all_attachments_json(handle: u64) -> *mut c_char {
    run_json(|| {
        with_storage(handle, |storage| {
            let items: Vec<Value> = storage
                .all_attachments()
                .map_err(storage_error)?
                .into_iter()
                .map(|item| {
                    json!({
                        "id": item.id,
                        "conversation": item.conversation,
                        "title": item.conversation_title,
                        "message": item.message,
                        "name": item.name,
                        "mime": item.mime,
                        "size": item.size,
                        "path": item.path,
                        "kind": item.kind,
                    })
                })
                .collect();
            Ok(json!({ "items": items }))
        })
    })
}

/// 删一张附件（D216）：行与文件一起删。`deleted=false` = 本来就没有。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_attachment_json(
    handle: u64,
    attachment: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let id = read_str(attachment, "attachment")?;
        let deleted = with_storage(handle, |storage| {
            storage.delete_attachment(id).map_err(storage_error)
        })?;
        Ok(json!({ "deleted": deleted }))
    })
}

/// 只摘掉库里那一行，**不动盘上的文件**（D446）。
///
/// 用在"编辑消息时删附件"这条路：`allow_new_version` 开着时旧版本还引用着这份文件，
/// 删了它切回旧版本就是"芯片在、点开什么都没有"。关掉时才走
/// `nmoi_storage_delete_attachment_json`（行与文件一起没）。
#[no_mangle]
pub extern "C" fn nmoi_storage_detach_attachment_json(
    handle: u64,
    attachment: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let id = read_str(attachment, "attachment")?;
        let detached = with_storage(handle, |storage| {
            storage.detach_attachment(id).map_err(storage_error)
        })?;
        Ok(json!({ "detached": detached }))
    })
}

/// 单独一条而不是塞进 `create_conversation`：用户常常先建会话、再挑模型，
/// 而 `create` 的签名一动，C 侧所有调用点都得跟着改。
///
/// 空串按参数错误拒绝——`NULL` 才代表"不知道"，空串是调用方的 bug。
/// 返回 `{"ok":true,"session":"…","model":"…"}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_set_conversation_model_json(
    handle: u64,
    session: *const c_char,
    model: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let model = read_str(model, "model")?;
        if model.trim().is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "`model` 不能是空串：不知道就别调这条",
            ));
        }
        with_storage(handle, |storage| {
            storage
                .set_conversation_model(session_id, model)
                .map_err(storage_error)?;
            Ok(json!({ "session": session_id.to_string(), "model": model }))
        })
    })
}

/// 把会话移到另一个助手（D174）：**改归属，不复制**。
///
/// 为什么必须是"改"而不是"复制"：复制会立刻出现两份"同一个会话"，之后用户改哪份
/// 都说不清哪份才算数；消息、版本、摘要全要跟着搬，搬漏一条就是"不可见消息"（铁律 ②）。
///
/// 返回 `{"ok":true,"session":"…","assistant":"…"}`。会话不存在、目标 id 是空串都是
/// `bad_argument` / 数据不一致，不静默成功。
#[no_mangle]
pub extern "C" fn nmoi_storage_move_conversation_json(
    handle: u64,
    session: *const c_char,
    assistant: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let assistant = read_str(assistant, "assistant")?;
        if assistant.trim().is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "`assistant` 不能是空串：移过去也要有个归属",
            ));
        }
        with_storage(handle, |storage| {
            storage
                .move_conversation(session_id, assistant)
                .map_err(storage_error)?;
            Ok(json!({ "session": session_id.to_string(), "assistant": assistant }))
        })
    })
}

/// 这条会话自己绑的工作区（D271）。`null` = 跟助手。
///
/// 返回 `{"session":"…","workspace":null|"w123"}`。会话不存在是数据不一致，不静默回 null——
/// "这条会话没了"和"它没绑工作区"是两件事，混成一句会让界面显示"跟随助手"。
#[no_mangle]
pub extern "C" fn nmoi_storage_conversation_workspace_json(
    handle: u64,
    session: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        with_storage(handle, |storage| {
            let workspace = storage
                .conversation_workspace(session_id)
                .map_err(storage_error)?;
            Ok(json!({ "session": session_id.to_string(), "workspace": workspace }))
        })
    })
}

/// 改这条会话自己的工作区（D271）。**空串 = 跟助手**。
///
/// 这里的空串是有意义的，和 `set_conversation_model` 那条相反：那条空串是调用方的 bug
/// （"没有模型"不能靠空串表达），而这一列本来就有"没有"这个状态。
#[no_mangle]
pub extern "C" fn nmoi_storage_set_conversation_workspace_json(
    handle: u64,
    session: *const c_char,
    workspace: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_id = parse_session(read_str(session, "session")?)?;
        let raw = read_str(workspace, "workspace")?;
        let target = if raw.trim().is_empty() {
            None
        } else {
            Some(raw.trim())
        };
        with_storage(handle, |storage| {
            storage
                .set_conversation_workspace(session_id, target)
                .map_err(storage_error)?;
            Ok(json!({ "session": session_id.to_string(), "workspace": target }))
        })
    })
}

/// 某个助手底下有几个会话（D174）：删助手之前那道闸要靠它。
///
/// 界面要说的是"还有 3 个会话，先决定移到哪儿"，所以给的是**数**，不是"不止一个"。
/// 返回 `{"assistant":"…","count":3}`。
#[no_mangle]
pub extern "C" fn nmoi_storage_count_conversations_of_json(
    handle: u64,
    assistant: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let assistant = read_str(assistant, "assistant")?;
        with_storage(handle, |storage| {
            let count = storage
                .count_conversations_of(assistant)
                .map_err(storage_error)?;
            Ok(json!({ "assistant": assistant, "count": count }))
        })
    })
}

/// 追加一条纯文本消息（单元 B）。
/// 这条路给"用户自己写一条 / 导入一段历史 / C 侧测试往返"用，**不经过模型**。
/// 模型跑一轮要走 F2 的 `nmoi_turn_run`——那边会按原子单元成对落库。
///
/// `role` 只收 `user` / `assistant` / `system`；`tool` 必须带 `tool_call_id`，
/// 走工具那一套形状，这里故意不给口子。
#[no_mangle]
pub extern "C" fn nmoi_storage_append_text_json(
    handle: u64,
    session: *const c_char,
    role: *const c_char,
    text: *const c_char,
    now_ms: i64,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let role_text = read_str(role, "role")?;
        let text = read_str(text, "text")?;
        let session_id = parse_session(session_text)?;
        let role = parse_role(role_text)?;
        with_storage(handle, |storage| {
            let units = storage.load_units(session_id).map_err(storage_error)?;
            let next_seq = units
                .iter()
                .map(|unit| unit.last_message().id.seq())
                .max()
                .unwrap_or(0);
            let seq = next_seq + 1;
            let message = Message::text(
                MessageId::new(session_id, seq),
                role,
                SourceTag::History,
                text,
                estimate_tokens(text),
                now_ms,
                LogicalClock::new(seq),
            );
            let unit = AtomicUnit::turn(message)
                .map_err(|error| FfiError::new("bad_argument", error.to_string()))?;
            storage
                .append_unit(session_id, &unit)
                .map_err(storage_error)?;
            Ok(json!({
                "session": session_id.to_string(),
                "unit": unit.id.to_string(),
                "seq": seq,
                "tokens": estimate_tokens(text),
            }))
        })
    })
}

/// 记一版**新生成的**回复（重新生成时用；开关关着时不要调它）。
///
/// 出参：`{"ok":true,"message":"…","version_no":3,"count":3}`
///
/// 现在 UI 还没有真正的"重新生成"（`turn_run` 未接），所以这一条先被
/// 「更多 → 复制为新版本（临时探针）」用来验 D137 那一整套；接上 turn_run 之后，
/// 探针删掉，这个动词留着给它用。
#[no_mangle]
pub extern "C" fn nmoi_storage_save_version_json(
    handle: u64,
    message: *const c_char,
    text: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let text = read_str(text, "text")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            // 这条 C ABI 是"存一版正文"用的（界面手动存/工具存），没有思考可带（D250）。
            let (version_no, count) = storage
                .save_generated_version(&message_id, text)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "version_no": version_no,
                "count": count,
            }))
        })
    })
}

/// **用户**改某一版的正文（UI 的「编辑」走这一条，D148）。
///
/// 只写用户编辑层（`user_text` + `user_edit_of`），**不会**把这一版标成"AI 改过"——
/// 用户改字不该让数字变红/蓝。颜色语义见 D148：红蓝只表示"被工具改过"。
#[no_mangle]
pub extern "C" fn nmoi_storage_edit_version_json(
    handle: u64,
    message: *const c_char,
    version_no: i64,
    text: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let text = read_str(text, "text")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            let content = storage
                .user_edit_version(&message_id, version_no, text)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "version_no": version_no,
                "view": "user",
                "content": content,
            }))
        })
    })
}

/// **工具/AI** 改某一版的正文（会置 `edited_by_tool`，于是数字变成蓝/红）。
///
/// 现在是**临时探针**：`turn_run` 与 `core::edit::apply_edit` 都还没接，
/// 但"红蓝到底怎么来的"必须先有办法在真机上造出来。接上真正的工具编辑后删掉它。
#[no_mangle]
pub extern "C" fn nmoi_storage_tool_edit_version_json(
    handle: u64,
    message: *const c_char,
    version_no: i64,
    text: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let text = read_str(text, "text")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            storage
                .mark_version_edited(&message_id, version_no, text)
                .map_err(storage_error)?;
            let content = storage
                .switch_message_version(&message_id, version_no, VersionView::Edited)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "version_no": version_no,
                "view": "edited",
                "content": content,
            }))
        })
    })
}

/// 列出某条消息的所有版本。
///
/// 出参：`{"ok":true,"message":"…","count":3,"active":2,"versions":[
///   {"no":1,"active":false,"edited":false,"view":"raw","created_at":1792825006739}, …]}`
///
/// `edited` 决定 UI 上那个 `n/n` 的颜色：false = 白，true + view raw = 蓝，true + view edited = 红。
#[no_mangle]
pub extern "C" fn nmoi_storage_versions_json(handle: u64, message: *const c_char) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            let list = storage
                .list_message_versions(&message_id)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "count": list.count,
                "active": list.active,
                // 当前版当前视图该显示的正文。界面「编辑」预填用它——
                // 预填与屏幕上那份必须同源，不然就是"看着改后、编辑框里是原文"（2026-10-26 报）。
                "shown": list.shown,
                "versions": list
                    .versions
                    .iter()
                    .map(|version| json!({
                        "no": version.version_no,
                        "active": version.active,
                        "edited": version.edited_by_tool,
                        "view": version.view.as_str(),
                        "created_at": version.created_at,
                    }))
                    .collect::<Vec<_>>(),
            }))
        })
    })
}

/// 切到某一版的某一组正文，回**切换后应该显示的正文**。
///
/// 入参：`view` 只收 `raw` / `edited`；对没被编辑过的版本传 `edited` 会被降级成 `raw`
/// （界面上的"点数字切换"本来就只在蓝/红两态有效，为这个报错没意义）。
#[no_mangle]
pub extern "C" fn nmoi_storage_switch_version_json(
    handle: u64,
    message: *const c_char,
    version_no: i64,
    view: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let view_text = read_str(view, "view")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            // `keep` = 沿用这一版自己记住的视图（UI 上按 < / > 翻版本时用）。
            if view_text == "keep" {
                let content = storage
                    .switch_message_version_remembered(&message_id, version_no)
                    .map_err(storage_error)?;
                return Ok(json!({
                    "message": message_id.to_string(),
                    "version_no": version_no,
                    "view": "keep",
                    "content": content,
                }));
            }
            let parsed = VersionView::parse(view_text).ok_or_else(|| {
                FfiError::new(
                    "bad_argument",
                    format!("view 只能是 raw / edited / keep，收到 `{view_text}`"),
                )
            })?;
            let content = storage
                .switch_message_version(&message_id, version_no, parsed)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "version_no": version_no,
                "view": parsed.as_str(),
                "content": content,
            }))
        })
    })
}

/// 删版本。`version_no > 0` 删这一版；`version_no == 0` **清空这条消息的全部版本记录**
/// （连当前版一起，正文保持现在显示的那一份，D151）。
///
/// 删单版时只剩一版就拒绝：删到零版等于删消息，而那组动词还没有（D130）。
/// 清空不受这条限制——它不动消息，只撤销"版本"这件事。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_version_json(
    handle: u64,
    message: *const c_char,
    version_no: i64,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            let (count, active, content) = storage
                .delete_message_version(&message_id, version_no)
                .map_err(storage_error)?;
            Ok(json!({
                "message": message_id.to_string(),
                "count": count,
                "active": active,
                "content": content,
            }))
        })
    })
}

/// 删掉这条消息本身（D152）：正文、版本记录、编辑审计一起没。
///
/// 界面上的「删除这条消息（含所有版本）」走这一条。删的是**单元**：工具往返是
/// `assistant(tool_calls) + 全部 tool_result` 的整体，所以 `removed` 会 > 1。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_message_json(
    handle: u64,
    message: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            // 删消息**连附件文件一起删**（D446）：库里那一行有 `ON DELETE CASCADE`
            // 会跟着走，但盘上那份不会——不主动删就会留下没人认领的文件，
            // 而它在存储页里会被算进「图片 / 文件」，用户看不出它已经没有主人了。
            //
            // 先记下路径再删库：删完就查不到这条消息的附件了。
            let orphans = attachment_paths_of(storage, &message_id).unwrap_or_default();
            let removed = storage.delete_message(&message_id).map_err(storage_error)?;
            // 盘上那份**先看再删**：工作区模式下模型可能已经用工具清掉了，
            // 那时"删一个不存在的文件"不该被算成删掉了什么（D446）。
            let files = orphans
                .iter()
                .filter(|path| nmoi_storage::repo::remove_file_if_exists(path))
                .count();
            Ok(json!({
                "message": message_id.to_string(),
                "deleted": true,
                "removed": removed,
                // 真的从盘上删掉了几个文件（不存在的不算）。
                "files": files,
            }))
        })
    })
}

/// 一条消息的附件在盘上的绝对路径（D446）。删消息之前先记下来。
///
/// 只取 `Some(path)` 的：老库的 BLOB 行与还没落盘的行没有路径，
/// 它们的字节在库里，`ON DELETE CASCADE` 会一起走。
fn attachment_paths_of(storage: &Storage, message: &MessageId) -> Option<Vec<String>> {
    let rows = storage.attachments_of_message(message).ok()?;
    Some(rows.into_iter().filter_map(|info| info.path).collect())
}

/// 一条压缩线在界面上要的字段（D324 / D355）。
///
/// 两条路（整段读 / 分页读）共用它：`covered` 一处由 `split_index` 算、一处由库里点数，
/// 字段名与含义必须一模一样，否则界面上那两个数字会打架。
fn divider_json(
    divider: &nmoi_core::divider::Divider,
    covered: usize,
    summary_tokens: u32,
) -> Value {
    json!({
        "id": divider.id.as_str(),
        "after_seq": divider.after_seq,
        "kind": divider.kind.as_str(),
        // 线上有几个单元：界面那一行写"已移走 N 条"就用它，不自己数。
        "covered": covered,
        // 摘要本身也占上下文（每轮都要发），界面算占用率时要加进去。
        "summary_tokens": summary_tokens,
        "created_at": divider.created_at,
    })
}

/// **全部**分界线，带"线上有几个单元"（D445）。
///
/// 与 `effective_divider` 的区别：那个只给"生效的那一条"（最后一条），
/// 而用户可能插了好几条——界面要能画每一条、也要能单独删某一条。
fn dividers_of(storage: &Storage, session: SessionId) -> FfiResult<Vec<Value>> {
    let lines = storage.load_dividers(session).map_err(storage_error)?;
    // 没有分界线就什么都不读（D624）：以前这里先 `load_units` 整条会话读一遍，
    // 分页读 200 条、这里又把 5000 条拖回来。
    if lines.is_empty() {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(lines.len());
    for line in &lines {
        let covered = storage
            .count_units_upto(session, line.after_seq as i64)
            .map_err(storage_error)?;
        out.push(divider_json(line, covered, 0));
    }
    Ok(out)
}

/// 把一段单元序列化成界面那一份 JSON（正文 / 思考 / 工具 / 版本 / 附件都在这里）。
///
/// `start_abs` 是这段在整条会话里的起点（第几个单元），`window_start` 是压缩线位置：
/// 两个都是**绝对**下标，分页拿到的任意一页都能正确标出"线上那几条"。
#[allow(clippy::too_many_arguments)]
fn units_envelope(
    storage: &Storage,
    session: SessionId,
    units: &[AtomicUnit],
    start_abs: usize,
    total: usize,
    window_start: usize,
    summary: Option<String>,
    divider: Option<Value>,
    has_more: bool,
    next_before: Option<i64>,
    has_newer: bool,
    next_after: Option<i64>,
    // **全部**分界线（D445）：界面要能画每一条、也要能单独删某一条。
    dividers: Vec<Value>,
) -> FfiResult<Value> {
    // 版本概要一次查完（不是每条消息一次：那是 N+1，滚动会顿）。
    let versions = storage.version_index(session).map_err(storage_error)?;
    // 图片元数据一次查完（D208）：每条约一次是 N+1，滚动会顿；
    // 字节不在这里带——80 条消息乘几 MB base64 会把首屏拖死。
    let mut images_by_message: std::collections::HashMap<String, Vec<Value>> =
        std::collections::HashMap::new();
    // 文件（D337）：与图片分开。两者都挂消息，但界面上是两种东西——
    // 混进 `images` 会让一张 PDF 被画成缩略图（然后画不出来）。
    let mut files_by_message: std::collections::HashMap<String, Vec<Value>> =
        std::collections::HashMap::new();
    for info in storage.attachments_of(session).map_err(storage_error)? {
        let key = info.message.to_string();
        if info.kind == "file" {
            files_by_message.entry(key).or_default().push(json!({
                "id": info.id,
                "name": info.name,
                "mime": info.mime,
                "size": info.size,
            }));
        } else {
            images_by_message.entry(key).or_default().push(json!({
                "id": info.id,
                "mime": info.mime,
                "size": info.size,
            }));
        }
    }
    let items: Vec<Value> = units
        .iter()
        .enumerate()
        .map(|(offset, unit)| {
            let compacted = start_abs + offset < window_start;
            let messages: Vec<Value> = unit
                .messages
                .iter()
                .map(|message| {
                    let brief = versions.get(&message.id.to_string());
                    json!({
                        "id": message.id.to_string(),
                        "seq": message.id.seq(),
                        "role": message.role.as_str(),
                        "source": message.source.as_str(),
                        "content": message.content(),
                        // 思考块（D158）：以前只存不发，界面上根本看不到它——
                        // "存了但看不见"正是用户最反感的那种。这里带出去。
                        "reasoning": message.reasoning(),
                        // 报错块（D648）：挂在助手消息末尾，不进上下文。
                        "error": message.parts().iter().find_map(|part| match part {
                            nmoi_core::message::Part::Error { id, code, text, at } => Some(json!({
                                "id": id,
                                "code": code,
                                "text": text,
                                "at": at,
                            })),
                            _ => None,
                        }),
                        // 块清单（D257）：编辑按 `part:p3` 定位，删一个调用不会
                        // 让后面的块错位。只给 id 与种类，内容还在上面那几个字段里。
                        "parts": message
                            .parts()
                            .iter()
                            .map(|part| json!({
                                "id": part.id(),
                                "kind": part.kind(),
                            }))
                            .collect::<Vec<_>>(),
                        // 工具调用的参数原文：增强编辑要能在界面上指出"改的是哪一块"，
                        // 只给个数是不够的。
                        "tool_call_args": message
                            .tool_calls()
                            .iter()
                            .map(|call| json!({
                                "call_id": call.call_id,
                                "part": call.part,
                                "name": call.name,
                                "arguments": call.arguments,
                                // 结果长在调用块上（D258）：界面那一行就是读这两个字段。
                                "output": call.output,
                                "status": call.status.as_str(),
                            }))
                            .collect::<Vec<_>>(),
                        "tokens": message.tokens,
                        // 端点报回来的用量（D442）：`null` = 端点没回（界面写 unknown tokens），
                        // 与"回了 0"分开。只挂在整轮最后那条助手消息上。
                        "usage": message.usage.map(|usage| json!({
                            "prompt": usage.prompt_tokens,
                            "completion": usage.completion_tokens,
                            "cached": usage.cached_tokens,
                        })),
                        // 这一条是不是这一轮的最后一条（D442）。它跟 `usage` 是两件事：
                        // `usage` 说"端点回了什么"，这一位说"该不该显示那一行"。
                        // 两者合起来才分得清 `unknown tokens` 与"这条不该有"。
                        "turn_end": message.turn_end,
                        "created_at": message.created_at,
                        "incomplete": message.incomplete,
                        "locked": message.locked,
                        "pinned": message.pinned,
                        "protected": message.protected,
                        "revision": message.revision,
                        "tool_calls": message.tool_calls().len(),
                        // 版本（D137）：`version_count <= 1` 时 UI 不显示切换控件。
                        // `version_edited` 决定那个数字的颜色：白 / 蓝 / 红。
                        "version_count": brief.map(|b| b.count).unwrap_or(0),
                        "version_active": brief.map(|b| b.active).unwrap_or(0),
                        "version_view": brief.map(|b| b.view.as_str()).unwrap_or("raw"),
                        "version_edited": brief.map(|b| b.edited_by_tool).unwrap_or(false),
                        // 图片（D208）：只给元数据，字节走 `attachment` 按需取。
                        "images": images_by_message
                            .get(&message.id.to_string())
                            .cloned()
                            .unwrap_or_default(),
                        // 文件（D337）：芯片上写名字与大小，内容不进列表。
                        "files": files_by_message
                            .get(&message.id.to_string())
                            .cloned()
                            .unwrap_or_default(),
                        // 这一轮改过的文件（D372）。只有整轮最后一条上有；
                        // 其余是空数组——界面据此决定画不画变更卡片。
                        "changes": message.changes.iter().map(|change| json!({
                            "path": change.path,
                            "kind": change.kind.as_str(),
                            "added": change.added,
                            "removed": change.removed,
                            "lines": change.lines,
                            "bytes": change.bytes,
                            "diff": change.diff,
                        })).collect::<Vec<_>>(),
                    })
                })
                .collect();
            json!({
                "id": unit.id.to_string(),
                "kind": unit.kind.as_str(),
                "closed": unit.is_closed(),
                "created_at": unit.created_at,
                // 线上那几条：仍在库里、仍能编辑，只是不再进请求（D324）。
                "compacted": compacted,
                "messages": messages,
                // 断块（P4.1 / D67）：UI 的折叠卡标题就用这个声明行，
                // 不用自己去拼"ID+块类+原因"——那种拼法迟早某个平台少个字段。
                "broken": nmoi_core::repair::diagnose(unit).map(|block| json!({
                    "id": block.id,
                    "kind": block.kind.label(),
                    "reason": block.reason.label(),
                    "declaration": block.declaration(),
                })),
            })
        })
        .collect();
    Ok(json!({
        "session": session.to_string(),
        "units_total": total,
        "returned": items.len(),
        "truncated": has_more || start_abs > 0,
        "items": items,
        // 压缩线（D324）：`compacted` 是"这条会话压过没有"，`window_start` 是线下从第几条开始，
        // `summary` 是线上那段的摘要原文（取不到就是 null，不假装还在）。
        "compacted": window_start > 0,
        "window_start": window_start,
        "summary": summary,
        "divider": divider,
        // **全部**分界线（D445）：界面要能画每一条、也要能单独删某一条。
        // `divider` 只给"生效的那一条"（最后一条），而用户可能插了好几条。
        "dividers": dividers,
        // 分页（D355 / D365）：两个方向各一对。老的接口（整条读）给 false/null。
        "has_more": has_more,
        "next_before": next_before,
        "has_newer": has_newer,
        "next_after": next_after,
    }))
}

/// 读一个会话的原子单元。
///
/// `limit`：> 0 时只取最后 N 个单元（UI 首屏），`<= 0` 全给。`truncated` 告诉调用方
/// "库里有更多"，别自己数。
///
/// **一次读整条会话**——长会话在新接口 `load_units_page_json` 上（D355）。
#[no_mangle]
pub extern "C" fn nmoi_storage_load_units_json(
    handle: u64,
    session: *const c_char,
    limit: i64,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let units = storage.load_units(session_id).map_err(storage_error)?;
            let total = units.len();
            let take = if limit <= 0 {
                total
            } else {
                (limit as usize).min(total)
            };
            let start = total - take;
            // 压缩线（D324）：界面要能指出"线上那几条去哪了、摘要是什么"。
            let lines = storage.load_dividers(session_id).map_err(storage_error)?;
            let line = nmoi_core::divider::effective_divider(&units, &lines);
            let window_start = line.as_ref().map(|(_, at)| *at).unwrap_or(0);
            let summary = line.as_ref().and_then(|(divider, _)| {
                let reference = divider.summary_ref()?;
                storage
                    .fetch_archive(&reference)
                    .ok()
                    .map(|entry| entry.content)
            });
            let tokens = summary
                .as_deref()
                .map(nmoi_core::estimate_tokens)
                .unwrap_or(0);
            let divider = line
                .as_ref()
                .map(|(divider, at)| divider_json(divider, *at, tokens));
            units_envelope(
                storage,
                session_id,
                &units[start..],
                start,
                total,
                window_start,
                summary,
                divider,
                start > 0,
                None,
                false,
                None,
                dividers_of(storage, session_id)?,
            )
        })
    })
}

/// 读**一页**单元（D355）：`before` 是上一次拿到的 `next_before`（`<= 0` = 最新一页）。
///
/// 首屏只读一页，往上翻再要上一页——库这一层不再"整条会话读进内存再裁"。
/// `has_more` / `next_before` 由库算，界面不自己数。
#[no_mangle]
pub extern "C" fn nmoi_storage_load_units_page_json(
    handle: u64,
    session: *const c_char,
    before: i64,
    limit: i64,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let cursor = if before <= 0 { None } else { Some(before) };
            let size = if limit <= 0 {
                40
            } else {
                (limit as usize).min(200)
            };
            let page = storage
                .load_units_page(session_id, cursor, size)
                .map_err(storage_error)?;
            // 压缩线用**库里数出来的**位置：这一页里可能根本没有线上那几条。
            let mut window_start = 0usize;
            let mut summary = None;
            let mut divider = None;
            if let Some((line, covered)) =
                storage.divider_state(session_id).map_err(storage_error)?
            {
                window_start = covered;
                summary = line
                    .summary_ref()
                    .and_then(|reference| storage.fetch_archive(&reference).ok())
                    .map(|entry| entry.content);
                let tokens = summary
                    .as_deref()
                    .map(nmoi_core::estimate_tokens)
                    .unwrap_or(0);
                divider = Some(divider_json(&line, covered, tokens));
            }
            units_envelope(
                storage,
                session_id,
                &page.units,
                page.start_index,
                page.total_units,
                window_start,
                summary,
                divider,
                page.has_more,
                page.next_before,
                page.has_newer,
                page.next_after,
                dividers_of(storage, session_id)?,
            )
        })
    })
}

/// 往下翻一页（D365）：`after` 是"比这个 seq 更晚"，`after <= 0` = **从头读一页**。
///
/// 位置键的"真正最上方"用它：一次查询就到头，不逐页往上翻（那是 N 次 open）。
#[no_mangle]
pub extern "C" fn nmoi_storage_load_units_after_json(
    handle: u64,
    session: *const c_char,
    after: i64,
    limit: i64,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let cursor = if after <= 0 { None } else { Some(after) };
            let size = if limit <= 0 {
                40
            } else {
                (limit as usize).min(200)
            };
            let page = storage
                .load_units_after(session_id, cursor, size)
                .map_err(storage_error)?;
            let mut window_start = 0usize;
            let mut summary = None;
            let mut divider = None;
            if let Some((line, covered)) =
                storage.divider_state(session_id).map_err(storage_error)?
            {
                window_start = covered;
                summary = line
                    .summary_ref()
                    .and_then(|reference| storage.fetch_archive(&reference).ok())
                    .map(|entry| entry.content);
                let tokens = summary
                    .as_deref()
                    .map(nmoi_core::estimate_tokens)
                    .unwrap_or(0);
                divider = Some(divider_json(&line, covered, tokens));
            }
            units_envelope(
                storage,
                session_id,
                &page.units,
                page.start_index,
                page.total_units,
                window_start,
                summary,
                divider,
                page.has_more,
                page.next_before,
                page.has_newer,
                page.next_after,
                dividers_of(storage, session_id)?,
            )
        })
    })
}

/// 整轮编辑窗口（S1 剩处 / D650）：某条消息所在的整轮（按最后一条用户消息切）。
///
/// 入参：`handle`、`session`、`message`（消息 id）。
/// 出参：与 `load_units_page_json` 同一个信封（`items` / `units_total` / `truncated` …），
/// 外加 `found`（目标在不在这个会话里）与 `anchor`（目标所在单元 id）。
/// 目标不在 → `found:false`（不是错误）；库读不了才走 `error`。
#[no_mangle]
pub extern "C" fn nmoi_storage_load_turn_around_json(
    handle: u64,
    session: *const c_char,
    message: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        let message_text = read_str(message, "message")?;
        let message_id = parse_message(message_text)?;
        with_storage(handle, |storage| {
            let page = storage
                .load_turn_around(session_id, &message_id)
                .map_err(storage_error)?;
            let Some(page) = page else {
                return Ok(json!({
                    "session": session_text,
                    "found": false,
                    "units_total": 0,
                    "returned": 0,
                    "truncated": false,
                    "items": [],
                }));
            };
            let anchor = page
                .units
                .iter()
                .find(|unit| unit.messages.iter().any(|m| m.id == message_id))
                .map(|unit| unit.id.to_string());
            let mut body = units_envelope(
                storage,
                session_id,
                &page.units,
                page.start_index,
                page.total_units,
                0,
                None,
                None,
                page.has_more,
                page.next_before,
                page.has_newer,
                page.next_after,
                Vec::new(),
            )?;
            if let Some(object) = body.as_object_mut() {
                object.insert("found".into(), Value::Bool(true));
                object.insert("anchor".into(), json!(anchor));
                object.insert("turn_units".into(), json!(page.units.len()));
            }
            Ok(body)
        })
    })
}

/// 一条会话按角色计数（S1 剩处 / D650）：`SELECT role, COUNT(*) GROUP BY role` + 单元总数。
///
/// 入参：`handle`、`session`。出参：`{session, units, messages, roles:{user, assistant, tool, system}}`。
/// 界面不用再遍历最后 10,000 单元去数。
#[no_mangle]
pub extern "C" fn nmoi_storage_role_counts_json(
    handle: u64,
    session: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let (units, counts) = storage.role_counts(session_id).map_err(storage_error)?;
            let mut roles = serde_json::Map::new();
            let mut messages = 0usize;
            for (role, count) in counts {
                messages += count;
                roles.insert(role, json!(count));
            }
            let get = |name: &str| roles.get(name).and_then(Value::as_u64).unwrap_or(0) as usize;
            Ok(json!({
                "session": session_text,
                "units": units,
                "messages": messages,
                "roles": {
                    "user": get("user"),
                    "assistant": get("assistant"),
                    "tool": get("tool"),
                    "system": get("system"),
                },
            }))
        })
    })
}

/// 迷你地图（D365）：整条会话一条单元一行，只有前面 24 个字，**不带正文**。
///
/// 读的是写入时算好的 `messages.preview` 列：几千条也只有几十 KB，
/// 一百多 KB 的那种消息在这里不会被碰。
#[no_mangle]
pub extern "C" fn nmoi_storage_unit_previews_json(
    handle: u64,
    session: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let rows = storage.unit_previews(session_id).map_err(storage_error)?;
            let items: Vec<Value> = rows
                .iter()
                .map(|row| {
                    json!({
                        "unit": row.unit,
                        "role": row.role,
                        "at": row.at,
                        "preview": row.preview,
                        "seq": row.first_seq,
                    })
                })
                .collect();
            Ok(json!({ "items": items, "count": items.len() }))
        })
    })
}

/// 会话列表（P6.2 / D61）：UI 的第一屏。
///
/// `limit` 传 <= 0 用默认 50，硬上限 200；`offset` 传负数当 0。
/// 给 `has_more` 而不是总数——UI 只需要知道"还能不能往下翻"（D61）。
///
/// `assistant`（D174）：**空指针 = 不过滤**（导出/核对用）；给了就只看那个助手的会话。
/// 界面上永远传具体值——传 null 会拿到全部会话，那是给维护工具留的口子，不是给列表页的。
#[no_mangle]
pub extern "C" fn nmoi_storage_list_conversations_json(
    handle: u64,
    limit: i64,
    offset: i64,
    assistant: *const c_char,
) -> *mut c_char {
    run_json(|| {
        // 上限不是洁癖：UI 传个 1e9 不该把手机拖死。
        let limit = if limit <= 0 {
            50
        } else {
            (limit as usize).min(200)
        };
        let offset = offset.max(0) as usize;
        let assistant = read_opt_str(assistant, "assistant")?;
        with_storage(handle, |storage| {
            let page = storage
                .list_conversations(assistant, limit, offset)
                .map_err(storage_error)?;
            let items: Vec<Value> = page
                .items
                .iter()
                .map(|conversation| {
                    json!({
                        "id": conversation.id.to_string(),
                        "title": conversation.title,
                        "created_at": conversation.created_at,
                        "updated_at": conversation.updated_at,
                        "messages": conversation.messages,
                        "tokens": conversation.tokens,
                        "incomplete": conversation.incomplete,
                        "last_seq": conversation.last_seq,
                        "last_role": conversation.last_role,
                        "last_text": conversation.last_text,
                        "last_text_truncated": conversation.last_text_truncated,
                        "model": conversation.model,
                        "assistant_id": conversation.assistant_id,
                        "device_origin": conversation.device_origin,
                    })
                })
                .collect();
            Ok(json!({
                "items": items,
                "returned": page.items.len(),
                "has_more": page.has_more,
                "limit": limit,
                "offset": offset,
                // 这台设备自己的 id：界面拿它跟每条会话的 `device_origin` 比，
                // 分出"这条是别的设备建的"（D619）。
                "device": storage.device_id(),
            }))
        })
    })
}

// ---------------------------------------------------------------------------
// 上下文窗口面板的分段用量（P6.4 / §3.12）
// ---------------------------------------------------------------------------

/// 调用方额外告知的用量——**库里没有的那几行**。
///
/// 库只知道自己存了什么（历史、工具调用/结果）。系统提示词、技能、世界书、
/// 草稿是编排层在构造请求时拼进去的，库看不见。与其在这里猜一个数，
/// 不如让调用方把"我注入了多少"直接说出来。
///
/// `deny_unknown_fields` 是故意的：如果调用方把 `history` 也塞进来，
/// 那是它打算自己算——两边都算就会双倍。报错比默默多算一行好。
#[derive(Debug, Default, serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct BreakdownExtra {
    system_prompt: Option<u64>,
    skills: Option<u64>,
    world_book: Option<u64>,
    workspace: Option<u64>,
    draft: Option<u64>,
    /// **原文**（而不是数）：界面那边拿不到与 core 同一套词表，自己估一遍必然
    /// 与面板别的行不同口径。递文本进来，这里用同一个估算器算——一行数字只有一个来源。
    system_prompt_text: Option<String>,
    skills_text: Option<String>,
    world_book_text: Option<String>,
    workspace_text: Option<String>,
    draft_text: Option<String>,
    /// 直接进上下文的非文本（图片）占多少：字节数除以一个经验系数，或者界面直接给数。
    /// 图片的 token 与字节不成正比（与分辨率、模型有关），所以这里**收一个数**，
    /// 由界面按"每张图固定占多少"给——那种估法至少是可解释的。
    attachments: Option<u64>,
    /// 这一轮生效的世界书（**已经筛过**：只留助手勾了的那几册，且不含内置册）。
    ///
    /// 递 JSON 而不是数：哪几条生效要按关键词/常驻现算（用户 2026-11-26：
    /// 「生效的条目，意思是关键词/正则匹配上，或者常驻条目，才算做生效」），
    /// 而匹配用的是 `lorebook::plan`，界面那边没有同一份实现。
    lorebook: Option<String>,
    /// 技能块（name + description 那一段）的原文。空 = 这一轮没有技能进上下文。
    skills_block: Option<String>,
    /// 这一轮的上下文窗口（token）。给了才算「剩余空间」；不给就不出那一行。
    window: Option<u64>,
    /// 这一轮该用的词表路径（D492）。与 `turn_run` 的 `tokenizer` 同一个值。
    ///
    /// 面板与真实请求必须用**同一份**词表：两套口径会给出"面板说还剩 12k、
    /// 发出去却被拒"这种差，而两个数各自都看着合理。
    #[serde(default)]
    tokenizer: Option<String>,
    /// 上面那份是**随包带的内置词表**（D496）。与 `turn_run` 的那一位同源。
    ///
    /// 只影响绝对线的余量：内置那份对非 DeepSeek 家族只是近似，判定时多乘一点。
    /// 面板显示的数不变——它本来就是"按词表数"。
    #[serde(default)]
    tokenizer_builtin: bool,
    #[serde(default)]
    tool_definitions: Vec<ToolDefTokens>,
}

#[derive(Debug, serde::Deserialize)]
struct ToolDefTokens {
    name: String,
    tokens: u64,
}

/// 上下文里「附件路径」那几行占多少 token（D445）。
///
/// 用户 2026-11-26 的口径：附件那一行算的是**上下文里带的附件路径**
/// （`【这一轮带的文件】` 那一段里的 `/chat/<文件名>`），不是图片。
/// 它们本来算在历史里，现在单独一行。
///
/// 识别方式：历史里每一段的正文里，以 `- ` 开头且含 ` → /chat/` 的行
/// （`attach_file_hints` 生成的就是这个形状）。**认形状而不认整段**：
/// 整段里还有"需要内容就调 read_file"那句提示，它属于系统提示而不是附件。
///
/// `explicit` 给了就用它（调用方自己算好了），否则按形状算。
fn attachment_path_tokens(
    units: &[nmoi_core::message::AtomicUnit],
    explicit: Option<u64>,
) -> Option<u64> {
    if let Some(value) = explicit {
        return Some(value);
    }
    let mut total: u64 = 0;
    let mut found = false;
    for unit in units {
        for message in unit.messages.iter() {
            for line in message.content().lines() {
                let trimmed = line.trim();
                if trimmed.starts_with("- ") && trimmed.contains(" → /chat/") {
                    total += u64::from(nmoi_core::tokens::estimate_tokens(trimmed));
                    found = true;
                }
            }
        }
    }
    if found {
        Some(total)
    } else {
        None
    }
}

/// 这一轮**真正生效**的世界书占多少 token。
///
/// 用 `lorebook::plan` 现算（关键词/正则命中、常驻才算），而不是把整册正文加起来——
/// 后者会把"没命中的条目"也算进去，而用户看这一行是想知道"这一轮到底塞了多少设定"。
///
/// 历史行取自库里的单元（`plan` 按 `scan_depth` 只看最后几条），与真实注入同一份输入。
fn world_book_tokens(text: &str, units: &[nmoi_core::message::AtomicUnit]) -> Option<u64> {
    use nmoi_core::lorebook::{HistoryLine, Library};
    let library = Library::import(text).ok()?;
    let book = library.merged();
    if !book.enabled || book.entries.is_empty() {
        return Some(0);
    }
    // `HistoryLine` 借的是 `&str`，所以先把文本摊平成 owned 再借出去。
    let flattened: Vec<(nmoi_core::message::Role, String)> = units
        .iter()
        .flat_map(|unit| unit.messages.iter())
        .map(|message| {
            let mut body = message.content();
            if let Some(reasoning) = message.reasoning() {
                if !reasoning.is_empty() {
                    body.push('\n');
                    body.push_str(&reasoning);
                }
            }
            (message.role, body)
        })
        .collect();
    let lines: Vec<HistoryLine<'_>> = flattened
        .iter()
        .map(|(role, text)| HistoryLine::new(*role, text.as_str()))
        .collect();
    let injections = nmoi_core::lorebook::plan(&book, &lines);
    if injections.is_empty() {
        return Some(0);
    }
    let tokens: u64 = injections
        .iter()
        .map(|injection| u64::from(nmoi_core::tokens::estimate_tokens(&injection.content)))
        .sum();
    Some(tokens)
}

fn parse_breakdown_extra(text: Option<&str>) -> FfiResult<BreakdownExtra> {
    match text {
        None | Some("") => Ok(BreakdownExtra::default()),
        Some(text) => serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("extra 不是合法对象：{error}"))),
    }
}

/// 上下文窗口面板的九行用量。
///
/// 入参：`session` **可以为空**（空串 = 还没落库的新会话：历史算 0，其余照算）；`extra` 可选（NULL 或空串 = 只算库里有的）。
///
/// 为什么新会话也要能算（D453）：还没发第一句的时候，窗口里已经有系统提示词、
/// 工具声明、世界书、技能、草稿了——那不是 0。以前这里把 `session` 当必填，
/// 于是新会话面板打不开、顶栏百分比只能显示 0。
///
/// 出参：`{"ok":true,"session":"…","model":"…"|null,"level":"l1"|"l0","estimated":true,"total":1234,"rows":[…]}`，
/// `rows` 恒为 9 行，顺序固定，含 0 行——色块与图例位置不该随数据跳动。
///
/// `level` 是这一批线上数字的来源：`l1` = 本地 BPE + 校准过的因子，`l0` = 字符近似。
/// 会话没有模型名（还没跑过）或二进制没编 `bpe` 时都是 `l0`，面板该据此说"这是粗估"。
/// 两种口径的数**不能**混着比——同一段中文它们差 1.5 倍以上（D94）。
///
/// `tokens` 是 `estimate_tokens` 的估算，不是端点的真实 tokenizer，所以给
/// `estimated: true`：面板上那个数不该被当成账单。
#[no_mangle]
pub extern "C" fn nmoi_context_breakdown_json(
    handle: u64,
    session: *const c_char,
    extra: *const c_char,
) -> *mut c_char {
    run_json(|| {
        // 空串 = 还没落库的新会话（D453）：历史算 0，其余那几行照算。
        let session_text = read_str(session, "session")?;
        let session_id = if session_text.is_empty() {
            None
        } else {
            Some(parse_session(session_text)?)
        };
        let extra = parse_breakdown_extra(read_opt_str(extra, "extra")?)?;
        with_storage(handle, |storage| {
            let units = match session_id {
                Some(id) => storage.load_units(id).map_err(storage_error)?,
                None => Vec::new(),
            };
            // 会话最近用过的模型（D101）。有它才谈得上按词表 + 校准算 L1；
            // 没有（这个会话还没跑过一轮，或者根本还没有会话）就退回 L0，
            // 并且把这个事实写进 `level`，让面板能说"这是粗估"而不是把两个口径的数混着显示。
            let model = match session_id {
                Some(id) => storage.conversation_model(id).map_err(storage_error)?,
                None => None,
            };
            let calibrations = match model.as_deref() {
                Some(model) => storage
                    .calibrations(model, nmoi_core::engine::now_ms())
                    .map_err(storage_error)?,
                None => Vec::new(),
            };
            let tokenizer = extra
                .tokenizer
                .as_deref()
                .map(str::trim)
                .filter(|path| !path.is_empty())
                .and_then(|path| {
                    // 读不到就不带：面板退回 tiktoken 那一级，`level` 会如实写 l1。
                    nmoi_core::tokens::hf::cache()
                        .load(std::path::Path::new(path))
                        .map_err(|reason| {
                            eprintln!("[tokenizer] 面板这一轮不用导入的词表：{reason}");
                        })
                        .ok()
                });
            let estimator = model.as_deref().map(|model| {
                if extra.tokenizer_builtin {
                    Estimator::with_builtin_vocabulary(model, &calibrations, tokenizer)
                } else {
                    Estimator::with_vocabulary(model, &calibrations, tokenizer)
                }
            });
            let level = estimator.as_ref().map_or(Level::L0, |it| it.level());
            let mut breakdown = nmoi_core::budget::breakdown_of_units(&units, estimator.as_ref());
            // 附件路径那几行已经从历史里挪到「附件」了，这里把它的 token 扣掉——
            // 不扣的话同一段内容算两次，而两个数都会看起来合理（D445）。
            let moved = attachment_path_tokens(&units, None).unwrap_or(0);
            if moved > 0 {
                let history = breakdown.tokens_of(Segment::History);
                breakdown.set_segment(Segment::History, history.saturating_sub(moved));
            }

            // 库里没有的那几行，只认调用方给的数。`Some(0)` 也算一条：
            // "注入了但因为开关关着是 0"和"没注入"在面板上不是一回事。
            // 数直接给就用数；只给了原文就用**同一个估算器**算——两处各估一遍，
            // 面板上就会出现"同一页里两种口径"的数字。
            let estimate = |text: &Option<String>| -> Option<u64> {
                text.as_deref()
                    .filter(|it| !it.is_empty())
                    .map(|it| u64::from(estimate_tokens(it)))
            };
            let mut add = |segment: Segment, tokens: Option<u64>| {
                if let Some(tokens) = tokens {
                    breakdown.add_segment(segment, tokens, 1);
                }
            };
            add(
                Segment::SystemPrompt,
                extra
                    .system_prompt
                    .or_else(|| estimate(&extra.system_prompt_text)),
            );
            add(
                Segment::Skills,
                extra
                    .skills
                    .or_else(|| estimate(&extra.skills_block))
                    .or_else(|| estimate(&extra.skills_text)),
            );
            // 世界书：**只有生效的那几条**（关键词/正则命中，或者常驻）。
            // 用 core 的 `lorebook::plan` 现算——在界面里另写一遍匹配，迟早与真实
            // 注入的那几条不一致，而"面板说 18k、实际注入了 40k"这种差看不出来。
            let world_book = match extra.world_book {
                Some(value) => Some(value),
                None => match extra.lorebook.as_deref().filter(|text| !text.is_empty()) {
                    Some(text) => world_book_tokens(text, &units),
                    None => estimate(&extra.world_book_text),
                },
            };
            add(Segment::WorldBook, world_book);
            add(
                Segment::Workspace,
                extra.workspace.or_else(|| estimate(&extra.workspace_text)),
            );
            // 附件（D445）：**上下文里带的附件路径**那几行（`/chat/<文件名>` 那种），
            // 不是图片。它们本来算在历史里，现在挪出来单独一行。
            //
            // 算法：把历史里每一段的"附件路径段"取出来算 token，同时从历史那一行扣掉。
            // 不扣的话同一个东西被算两次，而两个数都会看起来"合理"。
            let attachments = attachment_path_tokens(&units, extra.attachments);
            add(Segment::Attachments, attachments.filter(|value| *value > 0));
            add(
                Segment::Draft,
                extra.draft.or_else(|| estimate(&extra.draft_text)),
            );
            for def in &extra.tool_definitions {
                breakdown.add_tool(&def.name, def.tokens);
            }

            let rows: Vec<Value> = breakdown
                .rows()
                .iter()
                .map(|row| {
                    json!({
                        "key": row.segment.as_str(),
                        "label": row.segment.label(),
                        "tokens": row.tokens,
                        "items": row.items,
                        "share": breakdown.share(row.segment),
                    })
                })
                .collect();
            // 剩余空间：窗口减去已用。窗口从**这一轮的请求**来（界面递 `window`），
            // 没给就不出这一行——猜一个窗口比不显示更糟（用户会按错的数去压缩）。
            let used = breakdown.total();
            let remaining = extra
                .window
                .filter(|window| *window > used)
                .map(|window| window - used);
            Ok(json!({
                "session": session_id.map(|id| id.to_string()),
                "model": model.as_deref(),
                "level": level.as_str(),
                "estimated": true,
                "total": used,
                "window": extra.window,
                "remaining": remaining,
                "rows": rows,
            }))
        })
    })
}

/// 在**某条消息之后**插一条用户分界线（D445）。
///
/// 入参 `{"session":"…","after_seq":N}`，回 `{divider:{id,after_seq,kind,created_at}}`。
///
/// 这是「清空上下文」那个动作：它不删原文、不调模型，只画一条线——
/// 线上面的不再进请求。与压缩的区别只有一个：压缩会把上面那段换成摘要，它不会。
/// 所以它比压缩快得多，也不花钱。
///
/// **同一个位置只留一条**：连点两次不该叠出两条线（叠了之后删一条还剩一条，
/// 用户会以为"删不掉"）。已有一条就原样返回它。
#[no_mangle]
pub extern "C" fn nmoi_storage_insert_divider_json(
    handle: u64,
    spec: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("spec 不是合法 JSON：{error}"))
        })?;
        let session = parse_session(
            root.get("session")
                .and_then(Value::as_str)
                .ok_or_else(|| FfiError::new("bad_argument", "缺少 session"))?,
        )?;
        let after_seq = root
            .get("after_seq")
            .and_then(Value::as_u64)
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 after_seq"))?;
        with_storage(handle, |storage| {
            let existing = storage.load_dividers(session).map_err(storage_error)?;
            if let Some(line) = existing.iter().find(|line| {
                line.after_seq == after_seq && line.kind == nmoi_core::divider::DividerKind::User
            }) {
                return Ok(json!({
                    "divider": divider_json(line, after_seq as usize, 0),
                    "created": false,
                }));
            }
            let line =
                nmoi_core::divider::Divider::user(session, after_seq, nmoi_core::engine::now_ms());
            storage.insert_divider(&line).map_err(storage_error)?;
            Ok(json!({
                "divider": divider_json(&line, after_seq as usize, 0),
                "created": true,
            }))
        })
    })
}

/// 备份到 `dest`，验证通过才发布（D48：`.tmp` → 验证 → rename）。
#[no_mangle]
pub extern "C" fn nmoi_storage_backup_json(handle: u64, dest: *const c_char) -> *mut c_char {
    run_json(|| {
        let dest = read_str(dest, "dest")?;
        with_storage(handle, |storage| {
            let report = storage.backup(dest).map_err(storage_error)?;
            Ok(json!({
                "path": report.path.display().to_string(),
                "verified": report.verified,
                "problems": report.problems,
            }))
        })
    })
}

/// 合并导入（D479）：`{base?, src, dest}` → `MergeReport`。
///
/// `base` 是**现有库**（合并模式给，完全覆盖给空）；`src` 是备份里的库；
/// `dest` 是合并结果。`base` 与 `src` 都只读，`dest` 是这一层新造的文件。
///
/// **校验不过也回 `ok`**：`problems` 非空就代表这份结果不能用，界面据此
/// 一个字节都不换。把它当错误抛出去会让"哪一条不过"丢掉。
#[no_mangle]
pub extern "C" fn nmoi_storage_merge_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let src = root
            .get("src")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 src"))?;
        let dest = root
            .get("dest")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 dest"))?;
        let base = root.get("base").and_then(Value::as_str);
        let report = nmoi_storage::merge::merge(
            base.map(std::path::Path::new),
            std::path::Path::new(src),
            std::path::Path::new(dest),
        )
        .map_err(storage_error)?;
        serde_json::to_value(report)
            .map_err(|error| FfiError::new("storage", format!("报告序列化失败：{error}")))
    })
}

/// 一致快照（D596）：`{src, dest}` → `SnapshotReport`。
///
/// 换库前留一份旧库的完整副本（含 WAL 里已提交的页）。只读打开 `src`，
/// 不迁移、不跑 L3；`dest` 走 `.tmp` → 校验 → rename。
#[no_mangle]
pub extern "C" fn nmoi_storage_snapshot_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let src = root
            .get("src")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 src"))?;
        let dest = root
            .get("dest")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 dest"))?;
        let report =
            nmoi_storage::backup::snapshot(std::path::Path::new(src), std::path::Path::new(dest))
                .map_err(storage_error)?;
        serde_json::to_value(report)
            .map_err(|error| FfiError::new("storage", format!("报告序列化失败：{error}")))
    })
}

/// 读一份 Kelivo 备份里的库，产出四类数据的计划（D481）。
///
/// 入参 `{db}`（解到 cache 里的那份 `kelivo.db`）。出参是 `KelivoPlan`：
/// 供应商 / 助手 / 世界书 / 会话，外加"没搬什么"与"缺什么"。
///
/// **只读**：这一层一个字节都不写。写库在 Kotlin 侧——它要用 `Vault`（Android
/// Keystore）存 key、用现成的 `ProviderRepository` / `LorebookStore` 写入点。
/// 在这里另写一份写入点，等于让同一个东西有两套存法。
///
/// 用户 2026-11-30 定的范围：供应商与助手只取**类型 / 端点 / key / 模型**；
/// 详细参数（思考强度、温度、上下文条数）不带——「kelivo 本身这块的数据不够可靠」。
#[no_mangle]
pub extern "C" fn nmoi_storage_kelivo_plan_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let db = root
            .get("db")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 db"))?;
        let plan =
            nmoi_storage::kelivo_import::plan(std::path::Path::new(db)).map_err(storage_error)?;
        serde_json::to_value(plan)
            .map_err(|error| FfiError::new("storage", format!("计划序列化失败：{error}")))
    })
}

/// 批量导入会话（D483）：`{conversations:[{title, assistant_id, pinned, created_at, messages:[…]}]}`
///
/// **一次开库、一个事务、一次写完**。上一版是"每条消息开一次库"，一次开库本机
/// 量到 530 ms 上下——82 个会话、1100 条消息就是一千多次开关库。这一条把它压成一次。
///
/// 一个事务还有一个副作用是对的：要么全进来，要么一条都没进来。
///
/// 出参：`{conversations, messages, pinned:[会话 id]}`。置顶不在 `conversations` 表里
/// （那是 `settings(conversation, pinned)` 的一份文档），所以把 id 交回去，
/// 由调用方与已有那份合并后写。
#[no_mangle]
pub extern "C" fn nmoi_storage_import_conversations_json(
    handle: u64,
    spec: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let batch: Vec<nmoi_storage::import::ImportConversation> = serde_json::from_value(
            root.get("conversations")
                .cloned()
                .unwrap_or(Value::Array(vec![])),
        )
        .map_err(|error| {
            FfiError::new("bad_argument", format!("conversations 读不出来：{error}"))
        })?;
        with_storage(handle, |storage| {
            let report = nmoi_storage::import::import_conversations(storage, &batch)
                .map_err(storage_error)?;
            serde_json::to_value(report)
                .map_err(|error| FfiError::new("storage", format!("报告序列化失败：{error}")))
        })
    })
}

/// 只读诊断一个库（不动主文件），给"备份坏了先看看"用。
#[no_mangle]
pub extern "C" fn nmoi_storage_diagnose_json(path: *const c_char) -> *mut c_char {
    run_json(|| {
        let path = read_str(path, "path")?;
        let report = Storage::diagnose_readonly(path).map_err(storage_error)?;
        Ok(serde_json::to_value(report).unwrap_or(Value::Null))
    })
}

// ---------------------------------------------------------------------------
// 块级编辑（D158）：增强编辑落地的最后一段
// ---------------------------------------------------------------------------

/// 一块内容的上限。真源在 core（`edit::MAX_BLOCK_BYTES`）：模型改消息那条路也受同一条约束，
/// 两处各写一个数字迟早对不上。
const MAX_BLOCK_BYTES: usize = nmoi_core::edit::MAX_BLOCK_BYTES;

/// `block` 只认三种串。**不猜**：猜错就是把内容写到另一列上，
/// 而"点思考卡结果正文变了"这种故障在界面上看着像灵异事件。
///
/// 解析本身在 core（`BlockSelector::parse`）：模型的 `edit_message` 用的是同一份。
/// `tools` 那一栏：`[{"name","arguments","output"},…]`。**整份替换**，顺序即顺序。
///
/// 参数会原样发给上游，所以必须是 JSON 对象——坏了下一次请求直接 400（D158 同一条理由）。
/// `output` 可以空（一条刚加进去、还没结果的调用），但那样它会以 `ok` 落库：
/// 历史里不该有"进行中"的调用（D258 的"只存结束"）。
fn parse_tool_specs(slot: &Value) -> Result<Vec<nmoi_core::edit::ToolSpec>, FfiError> {
    let list = slot.as_array().ok_or_else(|| {
        FfiError::new(
            "bad_argument",
            "`tools` 必须是数组（整份替换，空数组 = 全删）",
        )
    })?;
    let mut out = Vec::with_capacity(list.len());
    for (position, item) in list.iter().enumerate() {
        let which = position + 1;
        let name = item
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .ok_or_else(|| {
                FfiError::new("bad_argument", format!("第 {which} 个工具缺少 `name`"))
            })?;
        let arguments = item.get("arguments").and_then(Value::as_str).unwrap_or("");
        if !arguments.trim().is_empty() {
            let parsed = serde_json::from_str::<Value>(arguments)
                .ok()
                .is_some_and(|value| value.is_object());
            if !parsed {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("第 {which} 个工具（{name}）的参数不是 JSON 对象"),
                ));
            }
        }
        let output = item.get("output").and_then(Value::as_str).unwrap_or("");
        // 描述（D577）：没给这个键 = 沿用旧的（见 `replace_tools`），
        // 给了空串 = 清空。两种都表达得出来，所以这里保留 `Option` 而不是 `unwrap_or("")`。
        let note = item
            .get("note")
            .and_then(Value::as_str)
            .map(str::trim)
            .map(str::to_string);
        out.push(nmoi_core::edit::ToolSpec {
            name: name.to_string(),
            arguments: arguments.to_string(),
            output: output.to_string(),
            note,
        });
    }
    Ok(out)
}

/// 单元级编辑（0.15f / D188）：一次改几块，正文落红、思考 / 工具块就地改。
///
/// 入参：`handle` / `spec` —— `{"message_id":"<具体 id>","ops":[…]}`，
/// **或者** `{"edits":[{"message_id":…,"ops":[…]},…]}`（2026-11-26）。
///
/// 两种形状收在一个入口里，是因为它们做的事完全一样，只是范围不同：
/// 后者一次横跨几条消息，用于「编辑整条消息」——折行之后一轮回答是几条消息，
/// 而屏幕上那一片（工具卡 + 思考 + 正文）跨着好几条。前者是模型 `edit_unit` 的旧形状，
/// 界面上原来那条路也用它，不能因为加了新形状就断掉。
///
/// `ops` 的形状与模型的 `edit_unit` 工具**走同一份解析**（`parse_edit_unit`）：
/// 界面能做的事和模型能做的事不该长成两种。
///
/// 只收具体 id：这一层没有会话历史，`last_assistant` 这类别名解不出目标。
/// 界面点的是哪一条，它自己知道。
///
/// 出参：`{message, written, removed, blocks:[…], unchanged:[…]}`。
/// 多条时 `message` 是第一条（其余在 `messages` 里，界面上只用得到提示行）。
#[no_mangle]
pub extern "C" fn nmoi_storage_apply_unit_edits_json(
    handle: u64,
    spec: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let spec_text = read_str(spec, "spec")?;
        let value: Value = serde_json::from_str(spec_text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        // 两种形状：`edits`（多条）与 `ops`（单条）。`edits` 优先——它更具体。
        // 两种形状：`edits`（多条）与 `message_id + ops`（单条）。每条还能带**整份工具清单**
        // （`tools`，可以增删改名）。`tools` 缺席 = 不动工具块——当成空数组就会
        // "改一次正文把工具卡全清掉"，所以 `None` 与 `Some(vec![])` 必须分开。
        let mut resolved: Vec<nmoi_core::edit::TurnEdit> = Vec::new();
        let mut seen: Vec<String> = Vec::new();
        // 附件摘除（B1）：与块改动同一个事务。`keep_old_version` 开着 = 只摘行（旧版本还引用着文件）。
        let keep_old_version = value
            .get("keep_old_version")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let removals: Vec<nmoi_storage::blockedit::AttachmentRemoval> = match value.get("removals")
        {
            None => Vec::new(),
            Some(slot) => slot
                .as_array()
                .ok_or_else(|| FfiError::new("bad_argument", "`removals` 要是一个附件 id 数组"))?
                .iter()
                .map(|item| {
                    item.as_str()
                        .map(str::trim)
                        .filter(|text| !text.is_empty())
                        .map(|id| nmoi_storage::blockedit::AttachmentRemoval {
                            id: id.to_string(),
                            detach: keep_old_version,
                        })
                        .ok_or_else(|| {
                            FfiError::new(
                                "bad_argument",
                                "`removals` 里有一项不是非空字符串（要附件 id）",
                            )
                        })
                })
                .collect::<Result<Vec<_>, FfiError>>()?,
        };
        let entries: Vec<&Value> = match value.get("edits").and_then(Value::as_array) {
            Some(list) => {
                if list.is_empty() && removals.is_empty() {
                    return Err(FfiError::new(
                        "bad_argument",
                        "`edits` 是空的：要改就指明改哪条消息的哪几块",
                    ));
                }
                list.iter().collect()
            }
            None => {
                if removals.is_empty() {
                    vec![&value]
                } else {
                    Vec::new()
                }
            }
        };
        for (position, entry) in entries.into_iter().enumerate() {
            let which = position + 1;
            let target = entry
                .get("message_id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .ok_or_else(|| {
                    FfiError::new("bad_argument", format!("第 {which} 组缺少 `message_id`"))
                })?;
            if seen.iter().any(|known| known == target) {
                return Err(FfiError::new(
                    "bad_argument",
                    format!(
                        "第 {which} 组又把消息 {target} 写了一遍：一次编辑里每条消息只能有一组"
                    ),
                ));
            }
            seen.push(target.to_string());
            let message_id = parse_message(target)?;

            // `ops` 可以缺席——只换工具清单的那种编辑本来就没有块级动作。
            let ops = match entry.get("ops") {
                None => Vec::new(),
                Some(_) => nmoi_core::tools::parse_edit_unit(entry)
                    .map_err(|message| FfiError::new("bad_argument", message))?
                    .ops
                    .into_iter()
                    .map(|op| op.op)
                    .collect(),
            };
            let tools = match entry.get("tools") {
                None => None,
                Some(slot) => Some(parse_tool_specs(slot)?),
            };
            if ops.is_empty() && tools.is_none() {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("第 {which} 组既没有 `ops` 也没有 `tools`：没有东西要改"),
                ));
            }
            resolved.push(nmoi_core::edit::TurnEdit {
                message: message_id,
                ops,
                tools,
            });
        }
        let first = resolved
            .first()
            .map(|edit| edit.message.to_string())
            .unwrap_or_default();
        with_storage(handle, |storage| {
            let (outcome, cleanup) = storage
                .apply_turn_edits_with(&resolved, &removals)
                .map_err(storage_error)?;
            // 事务已经提交：盘上的文件这时候才能删。删不掉只影响磁盘占用，
            // 不改已经落库的结果（行已经摘了，界面以库为准）。
            let mut files_removed = 0usize;
            let mut files_left = 0usize;
            for path in &cleanup {
                if !std::path::Path::new(path).is_file() {
                    continue;
                }
                if std::fs::remove_file(path).is_ok() {
                    files_removed += 1;
                } else {
                    files_left += 1;
                }
            }
            Ok(json!({
                "message": first,
                "messages": resolved
                    .iter()
                    .map(|edit| edit.message.to_string())
                    .collect::<Vec<_>>(),
                "written": outcome.written,
                "removed": outcome.removed,
                "blocks": outcome.blocks,
                "unchanged": outcome.unchanged,
                "detached": outcome.detached,
                "files_removed": files_removed,
                "files_left": files_left,
            }))
        })
    })
}

/// 一个会话的 undo 日志，最近的在前。
///
/// 出参：`{count, entries:[{key, at, message, unit, block, before, after, deleted}]}`。
/// `before` / `after` 是**原文**（D184 的 3A），所以界面上的「导出」拿回来的是被改掉的那段字，
/// 不是一串哈希。
#[no_mangle]
pub extern "C" fn nmoi_storage_undo_log_json(handle: u64, session: *const c_char) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let entries = storage.undo_log(session_id).map_err(storage_error)?;
            let list: Vec<Value> = entries
                .into_iter()
                .map(|(key, record)| {
                    json!({
                        "key": key,
                        "at": record.at,
                        "message": record.message,
                        "unit": record.unit,
                        "block": record.block,
                        "before": record.before,
                        "after": record.after,
                        "deleted": record.deleted,
                    })
                })
                .collect();
            Ok(json!({ "count": list.len(), "entries": list }))
        })
    })
}

fn parse_block(text: &str) -> FfiResult<nmoi_core::edit::BlockSelector> {
    nmoi_core::edit::BlockSelector::parse(text)
        .map_err(|message| FfiError::new("bad_argument", message))
}

/// 改一条消息的某一块。
///
/// 入参：`handle` / `message` / `block`（`output` | `thinking` | `tool:<index>`）/ `content`。
/// 出参：`{message, block, revision, tokens_before, tokens_after, before_hash, after_hash}`。
///
/// 拒绝的情形（都是 `error`，不是"悄悄没改"）：
/// `storage`（消息不存在 / 被用户锁定 / 内容没变化 / 单元里没有第 N 个工具调用）。
#[no_mangle]
pub extern "C" fn nmoi_storage_apply_block_edit_json(
    handle: u64,
    message: *const c_char,
    block: *const c_char,
    content: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let message_text = read_str(message, "message")?;
        let message_id = parse_message(message_text)?;
        let block_text = read_str(block, "block")?;
        let selector = parse_block(block_text)?;
        let content_text = read_str(content, "content")?;
        if content_text.len() > MAX_BLOCK_BYTES {
            return Err(FfiError::new(
                "bad_argument",
                format!(
                    "content 太长（{} 字节，上限 {MAX_BLOCK_BYTES}）",
                    content_text.len()
                ),
            ));
        }
        with_storage(handle, |storage| {
            let outcome = storage
                .apply_block_edit(&message_id, selector, content_text)
                .map_err(storage_error)?;
            Ok(json!({
                "message": outcome.message_id.to_string(),
                "block": outcome.block,
                "revision": outcome.revision,
                "tokens_before": outcome.tokens_before,
                "tokens_after": outcome.tokens_after,
                "before_hash": outcome.before_hash,
                "after_hash": outcome.after_hash,
            }))
        })
    })
}

/// 删掉一条分界线（D324）：这是"压缩可撤销"的唯一入口。
///
/// 为什么必须有它：压缩只画线、不删原文（`compress.rs` 的第一条硬规则），所以删线就等于还原——
/// 但那句话在界面上一直是空头支票（`delete_divider` 只有定义和 storage 测试）。
/// 返回 `deleted`：线本来就不在时给 `false`，不报错——重开一次页面再点一下不该是失败。
#[no_mangle]
pub extern "C" fn nmoi_storage_delete_divider_json(
    handle: u64,
    divider: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let text = read_str(divider, "divider")?;
        let id = nmoi_core::divider::DividerId::parse(text);
        with_storage(handle, |storage| {
            let deleted = storage.delete_divider(&id).map_err(storage_error)?;
            Ok(json!({
                "divider": id.as_str(),
                "deleted": deleted,
            }))
        })
    })
}
