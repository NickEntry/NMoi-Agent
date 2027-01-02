//! 工具面的 C ABI：声明表 + 直接调用。
//!
//! 两件事分开：`nmoi_tool_specs_json` 发请求前要裁多少（D50 的三层里最外面那层），
//! `nmoi_tool_invoke_json` 是**真的执行**——所以后者要工作区句柄 + 策略。
//!
//! # 失败也是结果
//!
//! 未知工具、坏 JSON、越界、匹配不唯一，全部是 `ok:true` + `status:"failed"`。
//! 这不是"我们宽容"，是工具层本来的语义：模型看到失败信息才知道换个办法，
//! 而 UI 看到 `status` 才知道该显示红字还是正常输出。`error` 只留给 ABI 级问题。

use std::ffi::c_char;

use nmoi_core::policy::{AssistantPolicy, WorkspaceBinding};
use nmoi_core::tools::{ToolContext, ToolOutcome, ToolRegistry};
use serde_json::{json, Value};

use crate::handles::with_workspace;
use crate::json::{read_str, run_json, FfiError};

/// 策略只看两件事：有没有绑工作区、是不是只读。其余四类能力（容器 / 原生命令 /
/// 网络 / 凭据代理）在这一层**故意不给开关**：F1 里没有实现，给了开关就是骗人。
fn policy_for(workspace_handle: u64, read_only: i32) -> AssistantPolicy {
    if workspace_handle == 0 {
        return AssistantPolicy::locked_down();
    }
    let binding = if read_only != 0 {
        WorkspaceBinding::read_only("ffi-workspace")
    } else {
        WorkspaceBinding::read_write("ffi-workspace")
    };
    AssistantPolicy::locked_down().with_binding(binding)
}

fn outcome_json(outcome: ToolOutcome) -> Value {
    match outcome {
        ToolOutcome::Ok { text, truncated } => json!({
            "status": "ok",
            "text": text,
            "truncated": truncated,
            "bytes": text.len(),
        }),
        ToolOutcome::Denied { capability, reason } => json!({
            "status": "denied",
            "capability": capability.as_str(),
            "reason": reason.as_str(),
            "explain": reason.explain(),
        }),
        ToolOutcome::Failed { message } => json!({
            "status": "failed",
            "message": message,
        }),
    }
}

/// 全部工具名（不看策略），外加"哪些要工作区"。
///
/// `workspace` 那一列由注册表自己算（`Capability::needs_workspace`）：界面按它决定
/// 一个开关摆在「本地工具」还是「工作区」那一组。**不在 Kotlin 里另抄一份**——
/// 抄一份的下场是新增工具时只改一边，表现是"在工作区里关掉了一个跟工作区无关的工具"，
/// 用户以为生效了，其实它压根不在那一批里（D419）。
#[no_mangle]
pub extern "C" fn nmoi_tool_names_json() -> *mut c_char {
    run_json(|| {
        let registry = ToolRegistry::workspace_defaults();
        let workspace: Vec<&str> = registry
            .names()
            .into_iter()
            .filter(|name| {
                registry
                    .capability_of(name)
                    .map(|capability| capability.needs_workspace())
                    .unwrap_or(false)
            })
            .collect();
        Ok(json!({
            "names": registry.names(),
            "count": registry.len(),
            "workspace": workspace,
        }))
    })
}

/// 按策略裁过的工具声明表。发给模型的就是这一份。
///
/// `workspace_handle` 传 0 表示没绑工作区（这时候所有要盘的工具都不会出现）；
/// `read_only != 0` 只发读类工具。
#[no_mangle]
pub extern "C" fn nmoi_tool_specs_json(workspace_handle: u64, read_only: i32) -> *mut c_char {
    run_json(|| {
        let policy = policy_for(workspace_handle, read_only);
        let registry = ToolRegistry::workspace_defaults();
        let specs: Vec<Value> = registry
            .specs_for(&policy)
            .into_iter()
            .map(|spec| {
                json!({
                    "name": spec.name,
                    "description": spec.description,
                    "parameters": spec.parameters,
                })
            })
            .collect();
        let allowed: Vec<&str> = policy.allowed().iter().map(|cap| cap.as_str()).collect();
        Ok(json!({
            "specs": specs,
            "count": specs.len(),
            "allowed_capabilities": allowed,
            "workspace_bound": workspace_handle != 0,
        }))
    })
}

/// 扫一遍技能目录：`{skills:[{name, description, version, path, enabled}], count}`。
///
/// 界面要的只有 name + description（进上下文的就是这两样），但 `path` 也要给出去——
/// 用户点一行会想知道"这是哪个目录里的"。
///
/// `enabled` 在这里**恒为 true**：启用与否是助手/会话那一级的设置（`SkillSelection`），
/// 技能目录本身没有这个状态。给一个假的 false 会让界面出现一个改不动的开关。
///
/// 目录不存在给空表，不报错：技能是可选的。
#[no_mangle]
pub extern "C" fn nmoi_skills_list_json(root: *const c_char) -> *mut c_char {
    run_json(|| {
        let root = read_str(root, "root")?;
        let registry = nmoi_core::skills::SkillRegistry::discover(root)
            .map_err(|error| FfiError::new("skills", error.to_string()))?;
        let rows: Vec<Value> = registry
            .all()
            .into_iter()
            .map(|skill| {
                json!({
                    "name": skill.name,
                    "description": skill.description,
                    "version": skill.version,
                    "path": skill.relative_path,
                })
            })
            .collect();
        Ok(json!({ "skills": rows, "count": rows.len(), "root": root }))
    })
}

/// 这一轮要进上下文的技能块：**只有 name + description**。
///
/// 入参 `{"root":"…","use_all":bool,"names":["…"],"description_chars":N}`，
/// 回 `{"text":"## 可用技能…","count":N}`。
/// `description_chars` 省略或 `0` = **不截断**（D554 的默认档）。
/// `text` 为空串 = 这一轮没有技能进上下文（一个都没勾 / 目录里没有）。
///
/// 为什么由 core 拼而不是界面拼：这一段的措辞与"要读 SKILL.md 全文"那句提醒
/// 必须与 `context_block` 同一份，界面另拼一遍迟早两边不一样。
#[no_mangle]
pub extern "C" fn nmoi_skills_block_json(input: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(input, "input")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("input 不是合法 JSON：{error}"))
        })?;
        let root_dir = root
            .get("root")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 root"))?;
        let use_all = root
            .get("use_all")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let names: Vec<String> = root
            .get("names")
            .and_then(Value::as_array)
            .map(|list| {
                list.iter()
                    .filter_map(Value::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let registry = nmoi_core::skills::SkillRegistry::discover(root_dir)
            .map_err(|error| FfiError::new("skills", error.to_string()))?;
        let selection = nmoi_core::settings::SkillSelection { use_all, names };
        let visible = nmoi_core::gate::visible_skills(registry.all(), &selection);
        if visible.is_empty() {
            return Ok(json!({ "text": "", "count": 0 }));
        }
        // 描述长度上限（D554）：`0` 或缺失 = 不截断。默认不截断，界面上那个数可调。
        //
        // 这一项**由界面递进来**，不在这里读设置：core 不认识 Android 的
        // SharedPreferences，而"哪台机器上的偏好"不该由协议层决定。
        let description_chars = root
            .get("description_chars")
            .and_then(Value::as_u64)
            .map(|value| value as usize)
            .unwrap_or(nmoi_core::skills::DEFAULT_DESCRIPTION_CHARS);
        // `context_block` 用的是 registry 里"已启用"的那一批，而这里的可见集合是
        // 按助手/会话的勾选算出来的——所以自己拼，但格式照抄它（同一份措辞）。
        let mut out = String::from("## 可用技能\n\n");
        for skill in &visible {
            let description =
                nmoi_core::skills::clip_description(&skill.description, description_chars);
            out.push_str(&format!("- **{}**：{}\n", skill.name, description));
        }
        out.push_str("\n以上只是技能索引：需要用到某个技能时，先读取它的 SKILL.md 全文再动手。\n");
        out.push_str(&format!(
            "技能目录在 `{}/<技能名>/SKILL.md`。\n",
            root_dir.trim_end_matches('/')
        ));
        Ok(json!({ "text": out, "count": visible.len() }))
    })
}

/// 把世界书导成三种外部格式之一（D464）。
///
/// 入参：`{"library":"<我们的多册 JSON 原文>","format":"kelivo"|"rikkahub"|"st",
///        "books":["b1","b2"]}`。`books` 空 = 全部非内置册。
///
/// 出参：`{"format":"…","files":[{"name":"…json","text":"…"}],"skipped":[…]}`。
///
/// # 为什么是"文件列表"而不是一个字符串
///
/// ST 一个文件只有一册（它的 `entries` 是对象，装不下多册）。所以多册导出 ST
/// 必然是**多个文件**。把这件事放在这一层说清楚，界面就不用自己判断"这种格式
/// 能不能装多册"——那种判断写两遍，第二遍一定写错。
///
/// `skipped` 是"这次没导出去的册"及原因（内置册、或者 ST 装不下的其余册）。
/// 不静默丢：用户勾了五册、只拿到一个文件，那种事他事后才发现。
#[no_mangle]
pub extern "C" fn nmoi_lorebook_export_json(input: *const c_char) -> *mut c_char {
    use nmoi_core::lorebook::{format, Library};

    run_json(|| {
        let text = read_str(input, "input")?;
        let root: Value = serde_json::from_str(text).map_err(|error| {
            FfiError::new("bad_argument", format!("input 不是合法 JSON：{error}"))
        })?;
        let library_text = root
            .get("library")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 library"))?;
        let format_name = root
            .get("format")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺少 format"))?;
        let wanted: Vec<String> = root
            .get("books")
            .and_then(Value::as_array)
            .map(|list| {
                list.iter()
                    .filter_map(Value::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default();

        let library = Library::import(library_text).map_err(|error| {
            FfiError::new("lorebook", format!("世界书读不出来：{}", error.message))
        })?;

        // 内置册不是一个"可以导出去的册"：它的条目来自预设包，导出去之后
        // 再导回来会变成一册普通世界书，与内置那几条重复。
        let picked: Vec<&nmoi_core::lorebook::LorebookData> = library
            .books
            .iter()
            .filter(|book| !book.id.eq_ignore_ascii_case("builtin"))
            .filter(|book| wanted.is_empty() || wanted.contains(&book.id))
            .collect();
        if picked.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "没有可导出的册（内置册不能导出）",
            ));
        }

        let file_name = |book: &nmoi_core::lorebook::LorebookData| {
            let name = book.name.trim();
            format!("{}.json", if name.is_empty() { "lorebook" } else { name })
        };

        // `skipped` 现在恒空（内置册在筛的时候就已经排掉了，其余都能导）。
        // 留着这个字段是因为 ST 多册那条路以后可能要报"这几册装不下"。
        let (files, skipped): (Vec<Value>, Vec<String>) = match format_name {
            "kelivo" | "rikkahub" => {
                let lowercase = format_name == "rikkahub";
                if picked.len() == 1 {
                    let book = picked[0];
                    (
                        vec![json!({
                            "name": file_name(book),
                            "text": format::kelivo_export(book, lowercase).to_string(),
                        })],
                        Vec::new(),
                    )
                } else {
                    // 多册：装进我们的多册壳（`{"books":[…]}`）。
                    // 这不是 Kelivo 的标准形状，但它那边读单册、读多册都能认
                    // （`Library::import` 也是按形状认的）。所以多册这一条
                    // 只能用我们自己的壳，界面上要说清。
                    let books: Vec<Value> = picked
                        .iter()
                        .map(|book| format::kelivo_export(book, lowercase))
                        .map(|value| value.get("data").cloned().unwrap_or(Value::Null))
                        .collect();
                    (
                        vec![json!({
                            "name": format!("世界书-{}册.json", picked.len()),
                            "text": json!({
                                "version": 2,
                                "type": "lorebooks",
                                "books": books,
                            })
                            .to_string(),
                        })],
                        Vec::new(),
                    )
                }
            }
            "st" => {
                // ST 一个文件一册：逐册导出。
                let files: Vec<Value> = picked
                    .iter()
                    .map(|book| {
                        json!({
                            "name": file_name(book),
                            "text": format::st_export(book).to_string(),
                        })
                    })
                    .collect();
                (files, Vec::new())
            }
            other => {
                return Err(FfiError::new(
                    "bad_argument",
                    format!("认不出的格式 `{other}`；只收 kelivo / rikkahub / st"),
                ))
            }
        };

        Ok(json!({
            "format": format_name,
            "files": files,
            "skipped": skipped,
            "books": picked.len(),
        }))
    })
}

/// 工具声明占多少 token：`[{name, tokens}]`。
///
/// 面板上「内置工具 / MCP 工具」那两行要它。**按与真实请求同一份声明算**——
/// 拿工具名列表自己估一遍，估出来的数与发出去的差一截，而面板上那个数就是
/// "这一轮到底送了多少"，差一截等于说谎。
///
/// `workspace_handle` 传 0 = 没绑工作区：那时要盘的工具不声明，数会小一截，
/// 这与真实请求一致（不是估算偏差）。
#[no_mangle]
pub extern "C" fn nmoi_tool_definition_tokens_json(workspace_handle: u64) -> *mut c_char {
    run_json(|| {
        let policy = policy_for(workspace_handle, 0);
        let registry = ToolRegistry::workspace_defaults();
        let rows: Vec<Value> = registry
            .specs_for(&policy)
            .into_iter()
            .map(|spec| {
                // 声明 = 名字 + 描述 + 参数 schema 的 JSON 文本。
                // 用同一个序列化形态算，与发出去的那一份对齐。
                let body = serde_json::json!({
                    "name": spec.name,
                    "description": spec.description,
                    "parameters": spec.parameters,
                })
                .to_string();
                json!({
                    "name": spec.name,
                    "tokens": nmoi_core::tokens::estimate_tokens(&body),
                })
            })
            .collect();
        Ok(json!({ "tools": rows, "count": rows.len() }))
    })
}

/// 关掉一条正在跑的工具调用（0.15ak / D246）。
///
/// 入参 `{"session": "...", "call_id": "..."}`，回 `{"cancelled": bool, "found": bool}`。
///
/// - `found:false` = 那条调用已经结束了。**不是错误**：用户点晚了一拍，
///   界面上该写"已经结束了"，不该弹一条红字。
/// - 只置标志，杀进程由等待循环那一侧做（超时与关闭在同一处，才分得清是谁停的）。
/// - 行数/条数这类闸不在这里加：一次能关几条由调用方决定。
#[no_mangle]
pub extern "C" fn nmoi_tool_cancel_json(input: *const c_char) -> *mut c_char {
    run_json(|| {
        let raw = read_str(input, "input")?;
        let value: Value = serde_json::from_str(raw)
            .map_err(|error| crate::json::FfiError::new("bad_json", error.to_string()))?;
        let session = value
            .get("session")
            .and_then(Value::as_str)
            .ok_or_else(|| crate::json::FfiError::new("bad_argument", "缺 session"))?;
        let call_id = value
            .get("call_id")
            .and_then(Value::as_str)
            .ok_or_else(|| crate::json::FfiError::new("bad_argument", "缺 call_id"))?;
        let found = nmoi_core::kills::cancel(session, call_id);
        Ok(json!({ "cancelled": found, "found": found }))
    })
}

/// 回答一条"命令要不要跑"的询问（D329）。
///
/// 入参 `{"session":"...","call_id":"...","verdict":"allow_once|allow_rule|deny"}`，
/// 回 `{"answered":bool,"verdict":"..."}`。
///
/// `answered:false` = 那条询问已经不在等了（超时了、被停了、或者用户点晚了一拍）。
/// **不是错误**：界面据此写"这条已经结束了"，不该弹红字。
#[no_mangle]
pub extern "C" fn nmoi_tool_answer_json(input: *const c_char) -> *mut c_char {
    run_json(|| {
        let raw = read_str(input, "input")?;
        let value: Value = serde_json::from_str(raw)
            .map_err(|error| crate::json::FfiError::new("bad_json", error.to_string()))?;
        let session = value
            .get("session")
            .and_then(Value::as_str)
            .ok_or_else(|| crate::json::FfiError::new("bad_argument", "缺 session"))?;
        let call_id = value
            .get("call_id")
            .and_then(Value::as_str)
            .ok_or_else(|| crate::json::FfiError::new("bad_argument", "缺 call_id"))?;
        let raw_verdict = value
            .get("verdict")
            .and_then(Value::as_str)
            .ok_or_else(|| crate::json::FfiError::new("bad_argument", "缺 verdict"))?;
        let verdict = nmoi_core::shellask::Answer::parse(raw_verdict).ok_or_else(|| {
            crate::json::FfiError::new(
                "bad_argument",
                format!("verdict 只认 allow_once / allow_rule / deny，拿到的是 {raw_verdict}"),
            )
        })?;
        let answered = nmoi_core::shellask::answer(session, call_id, verdict);
        Ok(json!({
            "answered": answered,
            "verdict": verdict.as_str(),
        }))
    })
}

/// 内置命令规则的清单：十组、每组的项、哪几项不能关（`deny`）。
///
/// 设置页拿它渲染分组开关；**拒绝项也在里面**——闸一旦隐形，
/// 撞上时用户看到的是"事情做了一半就停了"，而他什么都没做错。
#[no_mangle]
pub extern "C" fn nmoi_shell_rules_json() -> *mut c_char {
    run_json(|| Ok(nmoi_core::shellguard::Rules::builtin().catalog()))
}

/// 直接调一个工具。
///
/// `arguments` 是**工具自己的 JSON**（比如 `{"path":"a.txt"}`），原样交给工具层。
/// `workspace_handle` 传 0 时工具层会因为没有工作区而被门控挡住——那正是我们要的答案，
/// 不需要在 FFI 里提前判断。
#[no_mangle]
pub extern "C" fn nmoi_tool_invoke_json(
    workspace_handle: u64,
    name: *const c_char,
    arguments: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let name = read_str(name, "name")?;
        let arguments = read_str(arguments, "arguments")?;
        let policy = policy_for(workspace_handle, 0);
        let registry = ToolRegistry::workspace_defaults();
        let outcome = if workspace_handle == 0 {
            let context = ToolContext::new(&policy, None);
            outcome_json(registry.invoke(name, arguments, &context))
        } else {
            with_workspace(workspace_handle, |workspace| {
                let context = ToolContext::new(&policy, Some(workspace));
                Ok(outcome_json(registry.invoke(name, arguments, &context)))
            })?
        };
        Ok(outcome)
    })
}

/// 终端里跑一条命令（D395）：用户自己敲的，不过能力门控。
///
/// 与 `nmoi_tool_invoke_json("System-Shell", …)` 的区别只在"谁发起的"：
/// 那条是模型发起的，要过能力开关与命令询问；这里锁住只会得到一个需要反复解锁的界面。
///
/// 入参：`{"root":"…","command":"…","session":"t:1","timeout_ms":600000}`。
/// - `session` 是**终端会话 id**（`t:<序号>`），用来登记可停的凭据；缺了就不登记，
///   也就是说这一条停不掉（但超时照旧生效）。
/// - `timeout_ms` 传 0 用默认（10 分钟）；要一直跑就写字符串 `"inf"`。
///
/// 出参：`{exit_code, stdout, stderr, truncated, timed_out, killed_by_user, duration_ms, changes}`，
/// 与 `System-Shell` 的工具结果同形——界面那边不必分辨来路。
///
/// # 改了的文件要说得出来（计划稿 §3.4）
///
/// 终端改的文件如果在界面上隐形，用户从终端改的东西就等于"存了但看不见"（铁律②）。
/// 这一条**同步**扫一次：命令前取基线、命令后比对，把变化的相对路径放进 `changes`。
///
/// 为什么不像模型那条路走去抖队列：那边要"一批合并 + 归属判断"（多个会话并发），
/// 而终端是一条命令一条结果、就在用户眼前，等 150 ms 去抖没有意义。
/// 代价是每一条命令多一次扫描（工作区规模下约 137 ms）——只在 `writes_maybe`
/// 为真时才扫，`ls` / `cat` 这类不付这个钱。
#[no_mangle]
pub extern "C" fn nmoi_terminal_run_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let value: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", error.to_string()))?;
        let root = value
            .get("root")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 root（工作区绝对路径）"))?;
        let command = value
            .get("command")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 command"))?;
        let session = value
            .get("session")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty());
        let timeout = match value.get("timeout_ms") {
            Some(Value::String(text)) if text.eq_ignore_ascii_case("inf") => None,
            Some(Value::Number(number)) => number.as_u64().map(std::time::Duration::from_millis),
            _ => Some(std::time::Duration::from_millis(
                nmoi_core::shell::TERMINAL_TIMEOUT_MS,
            )),
        };
        let cwd = std::path::Path::new(root);
        if !cwd.is_dir() {
            return Err(FfiError::new(
                "bad_argument",
                format!("工作目录不存在：{root}"),
            ));
        }

        // 命令**之前**取基线（D384 那条教训：在命令之后取，差异恒空）。
        let roots = vec![nmoi_core::scanner::Root::shared(cwd.to_path_buf())];
        let tracking = nmoi_core::settle::writes_maybe(command)
            .then(|| nmoi_core::settle::mark(&roots, nmoi_core::scanner::DEFAULT_LIMIT));

        // 可停凭据（D397）：按终端会话 id 登记，`nmoi_terminal_cancel_json` 用它置标志。
        // 每次调用换一个 `call_id`（`Instant` 微秒数），同一个会话里连跑两条不会互相顶掉。
        let call_id = format!(
            "term-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_micros())
                .unwrap_or(0)
        );
        let handle = session
            .map(|session| nmoi_core::kills::begin(session, &call_id, "Terminal", command, ""));

        let result = nmoi_core::shell::terminal_run(command, cwd, timeout, handle.as_ref());
        let mut out = result.map_err(|message| FfiError::new("shell", message))?;

        // 凭据由 `Drop` 注销（`CallHandle` 的规矩）：这里不显式收，
        // 否则两条路径各管一次注销，迟早有一处漏成"永远在跑"的灰行。
        drop(handle);

        if let Some(before) = tracking {
            let after = nmoi_core::scanner::refresh(&roots, nmoi_core::scanner::DEFAULT_LIMIT);
            let changed: Vec<Value> = nmoi_core::scanner::changed(&before, &after, &roots)
                .into_iter()
                .map(|change| {
                    let relative = change
                        .path
                        .strip_prefix(cwd)
                        .unwrap_or(&change.path)
                        .to_string_lossy()
                        .replace('\\', "/");
                    serde_json::json!({ "path": relative, "created": change.created })
                })
                .collect();
            out["changes"] = Value::Array(changed);
        } else {
            out["changes"] = Value::Array(Vec::new());
        }
        out["call_id"] = Value::String(call_id);
        Ok(out)
    })
}

/// 往终端里正在跑的那条命令送一段字节（D397）。
///
/// 入参：`{"session":"t:1","data":"<base64>"}`。
///
/// 为什么是 base64 而不是直接给字符串：控制字节（`\x03` Ctrl+C、`\x1b` ESC）不是
/// 合法 UTF-8，走字符串会被 JNI 那一层替换成 `?`。**字节原样过桥**是唯一不会出错的形状。
///
/// 出参：`{written: N}`。`0` 的三种情况（没有在跑的命令、stdin 已关、管道断了）都不算错误：
/// 用户按一下键没反应，比弹一条红字更接近真相——那条命令可能刚好结束了。
#[no_mangle]
pub extern "C" fn nmoi_terminal_write_json(input: *const c_char) -> *mut c_char {
    run_json(|| {
        let raw = read_str(input, "input")?;
        let value: Value = serde_json::from_str(raw)
            .map_err(|error| FfiError::new("bad_argument", error.to_string()))?;
        let session = value
            .get("session")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 session"))?;
        let data = value
            .get("data")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 data（base64）"))?;
        let bytes = nmoi_core::base64::decode(data)
            .ok_or_else(|| FfiError::new("bad_argument", "data 不是合法 base64"))?;
        let written = nmoi_core::kills::write_session_stdin(session, &bytes);
        Ok(json!({ "written": written }))
    })
}

/// 停掉终端里正在跑的那一条命令（D397）：`{"session":"t:1"}`。
///
/// 只置标志，杀进程由等待循环那一侧做（与 `nmoi_tool_cancel_json` 同一个分工）——
/// 这样"是用户停的"与"是闹钟停的"才分得开，结果里 `killed_by_user` 与 `timed_out`
/// 各说各的话。
///
/// `found:false` = 这个会话现在没有命令在跑。**不是错误**：用户可能点晚了一拍。
#[no_mangle]
pub extern "C" fn nmoi_terminal_cancel_json(input: *const c_char) -> *mut c_char {
    run_json(|| {
        let raw = read_str(input, "input")?;
        let value: Value = serde_json::from_str(raw)
            .map_err(|error| FfiError::new("bad_argument", error.to_string()))?;
        let session = value
            .get("session")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 session"))?;
        // 一个会话同一时刻只有一条在跑（界面那边一次只发一条），
        // 所以"这个会话名下有没有在跑的"就等于"这一条在不在跑"。
        let found = nmoi_core::kills::cancel_session(session);
        Ok(json!({ "cancelled": found, "found": found }))
    })
}

/// 用户点「朗读」那一下（D503）：把一段文字合成为音频文件。
///
/// 与 `nmoi_tool_invoke_json("Speak", …)` 的区别是**谁发起**：那条是模型在工具循环里调，
/// 要过能力开关；这一条是用户自己点的一颗按钮，与"用户自己敲的命令不过门控"同一条规矩。
///
/// 入参：`{ "text": "…", "voice": { "tts": {...} }, "dir": "/…/sessions/<id>/audio" }`。
/// `voice` 的形状与 `turn_run` 的 `voice` **同一份**（界面那边复用 `VoiceRepository.turnJson`），
/// 所以"朗读用哪一条"和"对话里 Speak 用哪一条"不会分叉。
///
/// 出参：`{ "path", "bytes", "duration_ms", "voice", "model", "cached" }`。
/// 同一段文字 + 同一个音色落同一个文件名，第二次点不再发请求（`cached: true`）。
#[no_mangle]
pub extern "C" fn nmoi_speak_json(config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("不是 JSON：{error}")))?;
        let spoken = root
            .get("text")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 text（要读的那段话）"))?;
        let dir = root
            .get("dir")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|dir| !dir.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 dir（这条会话的音频目录）"))?;
        let voice = root
            .get("voice")
            .ok_or_else(|| FfiError::new("bad_argument", "缺 voice（语音服务那一条）"))
            .and_then(|value| {
                nmoi_core::voicecaps::VoiceCaps::from_json(value)
                    .map_err(|error| FfiError::new("bad_argument", error))
            })?;
        let slot = voice.tts.as_ref().ok_or_else(|| {
            FfiError::new(
                "voice",
                "还没选文字转语音：设置 → 工具与工作区 → 语音 → 语音服务里加一条并选中它",
            )
        })?;
        let transport = crate::proxy::transport();
        nmoi_core::speak::speak_text(&transport, slot, spoken, std::path::Path::new(dir))
            .map_err(|error| FfiError::new("voice", error))
    })
}

/// 告诉 `ort` 去哪儿找 ONNX 运行时（D637）。Android 上是 APK 的
/// `lib/arm64-v8a/libonnxruntime.so` 的绝对路径，启动时由界面调一次。
///
/// 入参：`path`（.so 的绝对路径）。出参：`{ "library": … }`；失败走 `error` 信封。
#[no_mangle]
pub extern "C" fn nmoi_svs_init_json(path: *const c_char) -> *mut c_char {
    run_json(|| {
        let library = read_str(path, "path")?;
        nmoi_core::svs_onnx::OrtRunner::init(library)
            .map(|_| json!({ "library": library }))
            .map_err(|error| FfiError::new("svs", error))
    })
}

/// 直接把一份谱渲染成 wav（D637）。`Speak` 的 `sing` 模式走的是同一份
/// `svs_onnx::render`；这一条给界面/脚本一个不经模型循环的入口。
///
/// 入参：`{ "bank_dir": "…", "out": "…", "score" | "notes", "bpm", "lang",
/// "steps", "depth", "seed" }`（`score` / `notes` 二选一，同 `voice::track_from_spec`）。
/// 出参：`{ "path", "bytes", "sample_rate", "duration_ms", "notes": [...] }`。
#[no_mangle]
pub extern "C" fn nmoi_svs_render_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("不是 JSON：{error}")))?;
        let bank_dir = root
            .get("bank_dir")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|dir| !dir.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 bank_dir（声库目录）"))?;
        let out = root
            .get("out")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|path| !path.is_empty())
            .ok_or_else(|| FfiError::new("bad_argument", "缺 out（写到哪个 wav）"))?;
        let steps = root.get("steps").and_then(Value::as_u64).unwrap_or(20);
        if !(1..=100).contains(&steps) {
            return Err(FfiError::new(
                "bad_argument",
                format!("steps {steps} 不在 1–100"),
            ));
        }
        let depth = root.get("depth").and_then(Value::as_f64).unwrap_or(1.0);
        if !(0.0..=1.0).contains(&depth) {
            return Err(FfiError::new(
                "bad_argument",
                format!("depth {depth} 不在 0–1"),
            ));
        }
        let seed = root.get("seed").and_then(Value::as_u64);
        let bank = std::path::Path::new(bank_dir);
        let track = nmoi_core::voice::track_from_spec(&root)
            .map_err(|error| FfiError::new("bad_argument", error))?;
        let config_path = bank.join("dsconfig.yaml");
        let config_text = std::fs::read_to_string(&config_path).map_err(|error| {
            FfiError::new(
                "svs",
                format!("读不了声库配置 {}：{error}", config_path.display()),
            )
        })?;
        let config = nmoi_core::svs::parse_dsconfig(&config_text);
        let notes = nmoi_core::voice::phonemize(&track, config.frame_ms() as f32)
            .map_err(|error| FfiError::new("bad_argument", error))?;
        let request = nmoi_core::svs::SvsRequest {
            bank_dir: bank.to_path_buf(),
            notes: notes.clone(),
            steps: steps as u32,
            depth,
            seed,
        };
        let rendered =
            nmoi_core::svs_onnx::render(nmoi_core::svs_onnx::OrtRunner::shared(), &request)
                .map_err(|error| FfiError::new("svs", error.to_string()))?;
        let mut wav = nmoi_core::audio::parse_wav(&rendered.wav)
            .map_err(|error| FfiError::new("svs", format!("渲染结果不是 WAV：{error}")))?;
        nmoi_core::audio::normalize(&mut wav, 0.95, true);
        nmoi_core::audio::fade(&mut wav, 8, 8);
        let bytes = nmoi_core::audio::encode_wav(&wav);
        let path = std::path::Path::new(out);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|error| {
                FfiError::new("io", format!("建不了目录 {}：{error}", parent.display()))
            })?;
        }
        let temp = path.with_extension("part");
        std::fs::write(&temp, &bytes)
            .map_err(|error| FfiError::new("io", format!("写不了 {}：{error}", temp.display())))?;
        std::fs::rename(&temp, path).map_err(|error| {
            FfiError::new("io", format!("改名到 {} 失败：{error}", path.display()))
        })?;
        let note_list: Vec<Value> = notes
            .iter()
            .map(|note| {
                json!({
                    "lyric": note.lyric,
                    "midi": note.midi,
                    "frames": note.frames,
                    "phonemes": note.phonemes,
                })
            })
            .collect();
        Ok(json!({
            "path": out,
            "bytes": bytes.len(),
            "sample_rate": rendered.sample_rate,
            "duration_ms": rendered.duration_ms,
            "notes": note_list,
        }))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::{CStr, CString};

    fn read(pointer: *mut c_char) -> Value {
        assert!(!pointer.is_null(), "返回数据的函数永不返回 null");
        // SAFETY: 这些指针来自 `run_json` 的 `CString::into_raw`，读一次再还回去。
        let text = unsafe { CStr::from_ptr(pointer) }
            .to_string_lossy()
            .into_owned();
        unsafe { drop(CString::from_raw(pointer)) };
        serde_json::from_str(&text).expect("必须是合法 JSON")
    }

    /// 工具名那一份要带 `workspace` 一列（D419）：界面按它决定开关摆哪一组。
    ///
    /// 判据不能只验"有没有这一列"——拿注册表自己再算一遍逐条对上，
    /// 否则这一列写成常量也能过。
    #[test]
    fn tool_names_carry_the_workspace_flag_from_capabilities() {
        let value = read(nmoi_tool_names_json());
        assert_eq!(value["ok"], json!(true), "{value}");
        let names: Vec<String> = value["names"]
            .as_array()
            .expect("names 必须是数组")
            .iter()
            .map(|item| item.as_str().unwrap().to_string())
            .collect();
        let flagged: Vec<String> = value["workspace"]
            .as_array()
            .expect("workspace 必须是数组")
            .iter()
            .map(|item| item.as_str().unwrap().to_string())
            .collect();

        let registry = ToolRegistry::workspace_defaults();
        let expected: Vec<String> = registry
            .names()
            .into_iter()
            .filter(|name| {
                registry
                    .capability_of(name)
                    .map(|capability| capability.needs_workspace())
                    .unwrap_or(false)
            })
            .map(str::to_string)
            .collect();
        assert_eq!(expected, flagged, "workspace 那一列要与能力判定逐条一致");
        assert!(names.contains(&"read_file".to_string()), "{names:?}");
        assert!(
            flagged.iter().any(|name| name == "read_file"),
            "{flagged:?}"
        );
        assert!(
            !flagged.iter().any(|name| name == "Voice-Caps"),
            "{flagged:?}"
        );
    }

    /// 关一条正在跑的调用：`found:true` + `cancelled:true`，且标志真的置上了。
    #[test]
    fn cancelling_a_running_call_sets_its_flag() {
        let handle = nmoi_core::kills::begin("s-ffi-cancel", "call_1", "System-Shell", "", "");
        let config = CString::new(r#"{"session":"s-ffi-cancel","call_id":"call_1"}"#).unwrap();
        let value = read(nmoi_tool_cancel_json(config.as_ptr()));
        assert_eq!(value["ok"], json!(true), "{value}");
        assert_eq!(value["found"], json!(true), "{value}");
        assert_eq!(value["cancelled"], json!(true), "{value}");
        assert!(handle.cancelled(), "标志要真的置上，不能只回一句 true");
    }

    /// 没在跑：`found:false`，**仍然是 `ok:true`**。用户点晚了一拍不是错误。
    #[test]
    fn cancelling_something_that_already_finished_is_not_an_error() {
        let config = CString::new(r#"{"session":"s-ffi-nobody","call_id":"call_9"}"#).unwrap();
        let value = read(nmoi_tool_cancel_json(config.as_ptr()));
        assert_eq!(value["ok"], json!(true), "{value}");
        assert_eq!(value["found"], json!(false), "{value}");
        assert_eq!(value["cancelled"], json!(false), "{value}");
    }

    #[test]
    fn a_missing_call_id_is_named() {
        let config = CString::new(r#"{"session":"s-ffi-nobody"}"#).unwrap();
        let value = read(nmoi_tool_cancel_json(config.as_ptr()));
        assert_eq!(value["ok"], json!(false), "{value}");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap()
                .contains("call_id"),
            "报错要点名缺的是哪一格：{value}"
        );
    }

    #[test]
    fn svs_init_names_a_missing_library() {
        let path = CString::new("/nonexistent/libonnxruntime.so").unwrap();
        let value = read(nmoi_svs_init_json(path.as_ptr()));
        assert_eq!(value["ok"], json!(false), "{value}");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap()
                .contains("libonnxruntime.so"),
            "报错要点名是哪个库：{value}"
        );
    }

    #[test]
    fn svs_render_names_the_missing_bank_dir() {
        let spec = CString::new(r#"{"out":"/tmp/x.wav","score":"lang en\nla C4 1"}"#).unwrap();
        let value = read(nmoi_svs_render_json(spec.as_ptr()));
        assert_eq!(value["ok"], json!(false), "{value}");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap()
                .contains("bank_dir"),
            "{value}"
        );
    }

    #[test]
    fn svs_render_refuses_bad_notes_before_touching_the_disk() {
        let spec = CString::new(
            r#"{"bank_dir":"/nonexistent","out":"/tmp/x.wav","lang":"en","notes":[{"lyric":"la","midi":300,"beats":1}]}"#,
        )
        .unwrap();
        let value = read(nmoi_svs_render_json(spec.as_ptr()));
        assert_eq!(value["ok"], json!(false), "{value}");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap()
                .contains("第 1 个"),
            "{value}"
        );
    }
}
