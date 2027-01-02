//! JNI 桥（Android 侧，P6.8）。
//!
//! **默认关**：`Cargo.toml` 里的 `jni` feature 才是开关。原因只有一个——
//! `jni` / `jni-sys` 的 MSRV 都 ≥ 1.76，而工作区 MSRV 是 1.75（D10），
//! 默认开会把 `cargo check --workspace` 在 1.75 上直接打死。
//! 于是这一层只在 Android 构建（stable 工具链）里编译。
//!
//! 形状：**不另造一套契约**。每个函数转手去调本 crate 的 C ABI（D24），
//! 拿回来的 JSON 原样交给 Kotlin——`ok` 在第一个键、失败也是 JSON（D55），
//! 所以 Kotlin 侧只有一个分支要看。
//!
//! # 符号名
//!
//! 没有 `RegisterNatives`，靠 JVM 的默认名字查找：`Java_com_nmoi_agent_ui_NativeBridge_<方法>`，
//! 包里的 `.` 变 `_`。Kotlin 侧是 `object NativeBridge`，这些是**实例方法**，
//! 所以第二个参数是 `JObject`（不是 `JClass`）——类型写错了 JVM 不会提醒你，
//! 只会在调用时把 `this` 当成别的东西。
//!
//! **这一段是踩过的**：第一版符号名写成 `Java_com_nmoi_agent_Native_*`（少了 `ui_`、
//! 类名写成 `Native`），`.so` 打进包、`loadLibrary` 也成功，但一调用就
//! `No implementation found for ...`。class / package 一改，符号名就变——所以有
//! `scripts/check_jni_symbols.sh` 在 CI 里对账，不靠人记。
//!
//! # panic
//!
//! 边界内 panic 与 C ABI 一样不许外传：兜底成 `{"ok":false,...}`，
//! 而不是让 `extern "system"` 里 unwind 出去（那是未定义行为）。

use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jlong, jstring};
use jni::JNIEnv;

/// 兜底信封。与 `json::emit` 里的那一条同形：返回**合法 JSON**，绝不返回 null。
const FALLBACK: &str =
    r#"{"ok":false,"error":{"kind":"panic","message":"JNI 边界内 panic，已拦下"}}"#;

/// 把 C ABI 返回的字符串搬成 `String`，并把所有权还回去。
fn take_json(ptr: *mut c_char) -> String {
    if ptr.is_null() {
        return r#"{"ok":false,"error":{"kind":"null","message":"C ABI 返回了空指针"}}"#
            .to_string();
    }
    // SAFETY: 指针来自本 crate 的 `emit()`（`CString::into_raw`），
    // 在 `take_json` 里是它唯一的所有者，读完立刻归还——`nmoi_string_free` 的
    // 契约正是"只能归还一次、必须来自 *_json 的返回值"。
    let text = unsafe { CStr::from_ptr(ptr) }
        .to_string_lossy()
        .into_owned();
    unsafe { crate::nmoi_string_free(ptr) };
    text
}

/// 读一个 Kotlin 传进来的 `String`。`None` 表示它不是合法字符串（JVM 那边已经报了错）。
fn read_string(env: &mut JNIEnv<'_>, arg: &JString<'_>) -> Option<String> {
    env.get_string(arg).ok().map(|text| text.into())
}

/// 把 `String` 交给 JVM。失败只能返回 null——此时 JVM 里已经挂着 OutOfMemoryError。
fn to_jstring(env: &mut JNIEnv<'_>, text: String) -> jstring {
    match env.new_string(text) {
        Ok(string) => string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// 某个参数不是合法 JVM 字符串（JVM 那边已经挂了异常）。与 `openStorageJson` 里那条同形。
fn bad_string() -> String {
    take_json(crate::json::err_json("bad_argument", "参数不是合法字符串"))
}

/// `String` → `CString`。含 NUL 说明数据本身坏了：**报回去，不去掉 NUL 硬塞**。
/// 截断之后 `key` 会变成另一个 key，写进去的东西读的时候找不到，比失败更难查。
fn c_string(text: String, field: &str) -> Result<CString, String> {
    CString::new(text).map_err(|_| format!("参数 `{field}` 含 NUL 字节"))
}

/// panic 护栏。与 C ABI 的 `guarded` 同一个意思，只是返回 `String` 而不是错误码。
fn guarded<F: FnOnce() -> String>(body: F) -> String {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or_else(|_| FALLBACK.to_string())
}

fn open_storage(path: String) -> String {
    let Ok(c_path) = CString::new(path) else {
        // 路径里有 NUL：C ABI 也接不住，直接说清楚，别让它以"库打不开"的形式出现。
        return r#"{"ok":false,"error":{"kind":"bad_argument","message":"路径含 NUL 字节"}}"#
            .to_string();
    };
    take_json(crate::storage::nmoi_storage_open_json(c_path.as_ptr()))
}

/// `Native.versionJson()`：版本与 ABI，用来确认"装上的这包到底连没连上原生层"。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_versionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| {
        take_json(crate::json::ok_json(serde_json::json!({
            "product": nmoi_core::PRODUCT_NAME,
            "version": nmoi_core::VERSION,
            "abi": crate::ABI_VERSION,
        })))
    });
    to_jstring(&mut env, text)
}

/// `Native.openStorageJson(path)`：开库，成功时给 `handle`（整数 id，永不复用，D54）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_openStorageJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jstring {
    // 先读完再进护栏：`get_string` 要借 `env`，而 `to_jstring` 也要借，不能同时在闭包里。
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => open_storage(path),
        None => r#"{"ok":false,"error":{"kind":"bad_argument","message":"path 不是合法字符串"}}"#
            .to_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.openStorageForcedJson(path)`：看过了、继续（D452）。
///
/// 与 `openStorageJson` 的差别只在"结构级校验报了阻塞也照样给句柄"。
/// 界面点「继续」之后走这一条——不是自动修，原文一个字节都不动。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_openStorageForcedJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => {
            let Ok(c_path) = CString::new(path) else {
                return r#"{"ok":false,"error":{"kind":"bad_argument","message":"路径含 NUL 字节"}}"#
                    .to_string();
            };
            take_json(crate::storage::nmoi_storage_open_forced_json(
                c_path.as_ptr(),
            ))
        }
        None => r#"{"ok":false,"error":{"kind":"bad_argument","message":"path 不是合法字符串"}}"#
            .to_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.closeStorageJson(handle)`：幂等，重复关闭返回 `closed:false` 而不是报错。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_closeStorageJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let text = guarded(move || take_json(crate::storage::nmoi_storage_close_json(handle as u64)));
    to_jstring(&mut env, text)
}

/// `NativeBridge.promptsJson()`：提示词清单（D514）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_promptsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::prompts::nmoi_prompts_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.branchConversationJson(handle, spec)`：从某条消息分叉（D512）。
///
/// `spec` 是 `{"session":"…","message":"…","title":"可选"}`；返回值与 C ABI 那条同一份形状
/// （`{session,title,copied}`）。这一层只做转发。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_branchConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_branch_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.copyMessagesJson(handle, spec)`：只把选中的几条复制到新会话（D552）。
///
/// `spec` 是 `{"session":"…","messages":["…"],"title":"可选"}`；返回值与 C ABI 那条
/// 同一份形状（`{session,title,copied,source}`）。这一层只做转发。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_copyMessagesJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_copy_messages_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageSearchJson(handle, spec)`：会话搜索（D510）。
///
/// `spec` 是 `{"query":"…","limit":50}`；返回值与 C ABI 那条同一份形状
/// （`{query,count,hits:[…]}`）。这一层只做转发。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageSearchJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_search_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.listConversationsJson(handle, limit, offset, assistant)`：UI 第一屏的数据源（P6.2 / D61）。
///
/// `assistant`（D174）**必填**：列表永远属于某一个助手。C 那一层留了"传 NULL = 不过滤"
/// 的口子给导出/核对用，JNI 这边不接——界面传 null 就意味着"看全部"，
/// 那正是切换助手之后最不该发生的事。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_listConversationsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    limit: jlong,
    offset: jlong,
    assistant: JString<'local>,
) -> jstring {
    let assistant = read_string(&mut env, &assistant);
    let text = guarded(move || match assistant {
        Some(assistant) => {
            let Ok(c_assistant) = CString::new(assistant) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `assistant` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_list_conversations_json(
                handle as u64,
                limit,
                offset,
                c_assistant.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.listAllConversationsJson(handle, limit, offset)`：**不过滤助手**的会话列表。
///
/// 存储页的「会话文件」按会话列目录，它不属于任何一个助手——按助手过滤会把别人的会话
/// 藏起来，那正是铁律②要挡的"存了但看不见"。C 那一层本来就有"NULL = 不过滤"的口子
/// （`nmoi_storage_list_conversations_json` 的注释里写明是给导出/核对用的），
/// 这里只是把那个口子接到 Kotlin：**传空指针**，不是传空串（空串是一次过滤，
/// 只会得到 0 条，而那个错看起来像"库里没有会话"）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_listAllConversationsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    limit: jlong,
    offset: jlong,
) -> jstring {
    let text = guarded(move || {
        take_json(crate::storage::nmoi_storage_list_conversations_json(
            handle as u64,
            limit,
            offset,
            std::ptr::null(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `Native.storageIssuesJson(handle, blocks, session)`：按块列库里的问题（D451）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageIssuesJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    blocks: JString<'local>,
    session: JString<'local>,
) -> jstring {
    let blocks = read_string(&mut env, &blocks);
    let session = read_string(&mut env, &session);
    let text = guarded(move || {
        let Ok(c_blocks) = CString::new(blocks.unwrap_or_default()) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数 `blocks` 含 NUL 字节",
            ));
        };
        let Ok(c_session) = CString::new(session.unwrap_or_default()) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数 `session` 含 NUL 字节",
            ));
        };
        take_json(crate::storage::nmoi_storage_issues_json(
            handle as u64,
            c_blocks.as_ptr(),
            c_session.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `Native.repairBlockJson(handle, spec)`：清掉某一块的坏数据（D451）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_repairBlockJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match CString::new(spec) {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_repair_block_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(_) => take_json(crate::json::err_json(
                "bad_argument",
                "参数 `spec` 含 NUL 字节",
            )),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.detachAttachmentJson(handle, id)`：只摘掉库里那一行，不动盘上的文件（D446）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_detachAttachmentJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    attachment: JString<'local>,
) -> jstring {
    let attachment = read_string(&mut env, &attachment);
    let text = guarded(move || match attachment {
        Some(id) => match CString::new(id) {
            Ok(c_id) => take_json(crate::storage::nmoi_storage_detach_attachment_json(
                handle as u64,
                c_id.as_ptr(),
            )),
            Err(_) => take_json(crate::json::err_json(
                "bad_argument",
                "参数 `attachment` 含 NUL 字节",
            )),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.insertDividerJson(handle, spec)`：在某条消息之后插一条用户分界线（D445）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_insertDividerJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match CString::new(spec) {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_insert_divider_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(_) => take_json(crate::json::err_json(
                "bad_argument",
                "参数 `spec` 含 NUL 字节",
            )),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.skillsListJson(root)`：扫一遍技能目录。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_skillsListJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
) -> jstring {
    let root = read_string(&mut env, &root);
    let text = guarded(move || match root {
        Some(root) => match CString::new(root) {
            Ok(c_root) => take_json(crate::tools::nmoi_skills_list_json(c_root.as_ptr())),
            Err(_) => take_json(crate::json::err_json(
                "bad_argument",
                "参数 `root` 含 NUL 字节",
            )),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.skillsBlockJson(input)`：这一轮要进上下文的技能块（只有 name + description）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_skillsBlockJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    input: JString<'local>,
) -> jstring {
    let input = read_string(&mut env, &input);
    let text = guarded(move || match input {
        Some(input) => match CString::new(input) {
            Ok(c_input) => take_json(crate::tools::nmoi_skills_block_json(c_input.as_ptr())),
            Err(_) => take_json(crate::json::err_json(
                "bad_argument",
                "参数 `input` 含 NUL 字节",
            )),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.lorebookExportJson(input)`：把世界书导成三种外部格式之一（D464）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_lorebookExportJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    input: JString<'local>,
) -> jstring {
    let text = read_string(&mut env, &input);
    let body = guarded(move || match text {
        Some(text) => match c_string(text, "input") {
            Ok(c_input) => take_json(crate::tools::nmoi_lorebook_export_json(c_input.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, body)
}

/// `Native.contextBreakdownJson(handle, session, extra)`：上下文管理面板的八行用量。
///
/// `extra` 是**库里没有的那几行**（系统提示词 / 技能 / 世界书 / 工作区 / 草稿 /
/// 工具声明），由 Kotlin 侧算好递进来——库看不见编排层拼了什么，猜一个数只会更糟。
/// 空串 = 只算库里有的。
///
/// 出参里 `level` 是这一批数字的来源（`l1` = 本地词表 + 校准，`l0` = 字符近似），
/// `estimated: true` 恒为真：这些数不是端点的账单。界面据此标（预估）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_contextBreakdownJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    extra: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let extra = read_string(&mut env, &extra);
    let text = guarded(move || {
        let Some(session) = session else {
            return bad_string();
        };
        let Ok(c_session) = CString::new(session) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数 `session` 含 NUL 字节",
            ));
        };
        let extra = extra.unwrap_or_default();
        let Ok(c_extra) = CString::new(extra) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数 `extra` 含 NUL 字节",
            ));
        };
        take_json(crate::storage::nmoi_context_breakdown_json(
            handle as u64,
            c_session.as_ptr(),
            c_extra.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `Native.toolDefinitionTokensJson(workspaceHandle)`：工具声明占多少 token。
///
/// 面板上「内置工具 / MCP 工具」那两行要它。`workspace_handle` 传 0 = 没绑工作区
/// （那时要盘的工具不声明，数会小一截——与真实请求一致，不是估算偏差）。
///
/// 返回 `[{name, tokens}]`：名字要给出去，因为 MCP 与内置是按名字前缀分的
/// （`mcp__` / `mcp.`），在 Kotlin 里再判一遍就会长出两套规矩。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolDefinitionTokensJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    workspace_handle: jlong,
) -> jstring {
    let text = guarded(move || {
        take_json(crate::tools::nmoi_tool_definition_tokens_json(
            workspace_handle as u64,
        ))
    });
    to_jstring(&mut env, text)
}

/// 这个会话欠着什么（D323）：索引待补几条、哪几条消息没说完。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageInterruptsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_interrupts_json(
                handle as u64,
                c_session.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// 这个 request_id 对应的用户消息还在不在（D632）：发送失败之后界面拿它判。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageRequestSavedJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    request: JString<'local>,
) -> jstring {
    let request = read_string(&mut env, &request);
    let text = guarded(move || match request {
        Some(request) => {
            let Ok(c_request) = CString::new(request) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `request` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_request_saved_json(
                handle as u64,
                c_request.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---- 设置面（D86）--------------------------------------------------------
//
// 四个动词照着 C ABI 抄，**scope 是参数而不是函数名**：在 Kotlin 侧再包一层
// `settingsAssistantGet` 之类，等于把 core 的四类文档在客户端复制一遍，
// 以后加第五类时两边一定对不上。
//
// `doc` 是 Kotlin 那边 `JSONObject.toString()` 的结果，这里原样转手；
// 「必须是对象」由 C ABI 挡（`bad_argument`），这儿不重复判——判两遍就有两份规矩，
// 改一个忘一个的时候，写进去的和读出来的不一样。

fn settings_put(handle: u64, scope: String, key: String, doc: String, now_ms: i64) -> String {
    let (scope, key, doc) = match (
        c_string(scope, "scope"),
        c_string(key, "key"),
        c_string(doc, "doc"),
    ) {
        (Ok(scope), Ok(key), Ok(doc)) => (scope, key, doc),
        (Err(message), _, _) | (_, Err(message), _) | (_, _, Err(message)) => {
            return take_json(crate::json::err_json("bad_argument", &message))
        }
    };
    take_json(crate::settings::nmoi_settings_put_json(
        handle,
        scope.as_ptr(),
        key.as_ptr(),
        doc.as_ptr(),
        now_ms,
    ))
}

fn settings_get(handle: u64, scope: String, key: String, now_ms: i64) -> String {
    let (scope, key) = match (c_string(scope, "scope"), c_string(key, "key")) {
        (Ok(scope), Ok(key)) => (scope, key),
        (Err(message), _) | (_, Err(message)) => {
            return take_json(crate::json::err_json("bad_argument", &message))
        }
    };
    take_json(crate::settings::nmoi_settings_get_json(
        handle,
        scope.as_ptr(),
        key.as_ptr(),
        now_ms,
    ))
}

fn settings_list(handle: u64, scope: String, limit: i64) -> String {
    let scope = match c_string(scope, "scope") {
        Ok(scope) => scope,
        Err(message) => return take_json(crate::json::err_json("bad_argument", &message)),
    };
    take_json(crate::settings::nmoi_settings_list_json(
        handle,
        scope.as_ptr(),
        limit,
    ))
}

fn settings_delete(handle: u64, scope: String, key: String) -> String {
    let (scope, key) = match (c_string(scope, "scope"), c_string(key, "key")) {
        (Ok(scope), Ok(key)) => (scope, key),
        (Err(message), _) | (_, Err(message)) => {
            return take_json(crate::json::err_json("bad_argument", &message))
        }
    };
    take_json(crate::settings::nmoi_settings_delete_json(
        handle,
        scope.as_ptr(),
        key.as_ptr(),
    ))
}

/// `Native.putSettingsJson(handle, scope, key, doc, nowMs)`：写一份设置文档。
///
/// `nowMs` 由 Kotlin 传系统时钟——与 C ABI 一致，这里不自己取时间：
/// 客户端和核心各取一次，同一次写入就会有两个时间戳。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_putSettingsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    scope: JString<'local>,
    key: JString<'local>,
    doc: JString<'local>,
    now_ms: jlong,
) -> jstring {
    // 三个字符串**先**读完再进护栏：`read_string` 借 `env`，`to_jstring` 也借，
    // 不能同时待在闭包里。
    let scope = read_string(&mut env, &scope);
    let key = read_string(&mut env, &key);
    let doc = read_string(&mut env, &doc);
    let text = guarded(move || match (scope, key, doc) {
        (Some(scope), Some(key), Some(doc)) => settings_put(handle as u64, scope, key, doc, now_ms),
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.getSettingsJson(handle, scope, key, nowMs)`：三态在 JSON 里
/// （`ready` / `missing` / `reset`），**这里的 Kotlin 侧不要自己判"没有就是空文档"**。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_getSettingsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    scope: JString<'local>,
    key: JString<'local>,
    now_ms: jlong,
) -> jstring {
    let scope = read_string(&mut env, &scope);
    let key = read_string(&mut env, &key);
    let text = guarded(move || match (scope, key) {
        (Some(scope), Some(key)) => settings_get(handle as u64, scope, key, now_ms),
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.listSettingsJson(handle, scope, limit)`：limit ≤ 0 = 默认（C ABI 里上限 200）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_listSettingsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    scope: JString<'local>,
    limit: jlong,
) -> jstring {
    let scope = read_string(&mut env, &scope);
    let text = guarded(move || match scope {
        Some(scope) => settings_list(handle as u64, scope, limit),
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.deleteSettingsJson(handle, scope, key)`：幂等，删不存在的返回 `deleted:false`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteSettingsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    scope: JString<'local>,
    key: JString<'local>,
) -> jstring {
    let scope = read_string(&mut env, &scope);
    let key = read_string(&mut env, &key);
    let text = guarded(move || match (scope, key) {
        (Some(scope), Some(key)) => settings_delete(handle as u64, scope, key),
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.deleteDividerJson(handle, divider)`：删一条分界线（D324）。
///
/// 为什么界面需要它：压缩**只画线、不删原文**，所以删线就是还原。这条 C ABI 早就有
/// （`nmoi_storage_delete_divider_json`），但一直没有 JNI 那一跳——手写的这一层漏一个，
/// 编译期一声不响，运行期只在真机上报 `No implementation found`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteDividerJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    divider: JString<'local>,
) -> jstring {
    let divider = read_string(&mut env, &divider);
    let text = guarded(move || match divider {
        Some(divider) => {
            let Ok(c_divider) = CString::new(divider) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `divider` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_delete_divider_json(
                handle as u64,
                c_divider.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.loadUnitsJson(handle, session, limit)`：读会话的原子单元（消息区的数据源）。
///
/// 这一层不解释单元里有什么：`kind`（`turn` / `tool_pair`）、`source`
/// （`model_thinking` / `tool_call` / `tool_result` …）、`broken` 都是 core 与 storage
/// 已经定好的词，Kotlin 侧照词渲染即可。**在客户端再判一次"什么算思考"只会多一套规矩。**
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_loadUnitsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    limit: jlong,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_load_units_json(
                handle as u64,
                c_session.as_ptr(),
                limit,
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// 读一页单元（D355）：`before` <= 0 = 最新一页。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_loadUnitsPageJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    before: jlong,
    limit: jlong,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_load_units_page_json(
                handle as u64,
                c_session.as_ptr(),
                before,
                limit,
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.loadUnitsAfterJson(handle, session, after, limit)`：往下翻一页（D365）。
///
/// `after <= 0` 是"从头读一页"——位置键的"真正最上方"用它。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_loadUnitsAfterJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    after: jlong,
    limit: jlong,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_load_units_after_json(
                handle as u64,
                c_session.as_ptr(),
                after,
                limit,
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.loadTurnAroundJson(handle, session, message)`：整轮编辑窗口（D650）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_loadTurnAroundJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    message: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let message = read_string(&mut env, &message);
    let text = guarded(move || match (session, message) {
        (Some(session), Some(message)) => {
            let (Ok(c_session), Ok(c_message)) = (CString::new(session), CString::new(message))
            else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` / `message` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_load_turn_around_json(
                handle as u64,
                c_session.as_ptr(),
                c_message.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.roleCountsJson(handle, session)`：按角色计数（D650）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_roleCountsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_role_counts_json(
                handle as u64,
                c_session.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.unitPreviewsJson(handle, session)`：迷你地图那一份（D365）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_unitPreviewsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => {
            let Ok(c_session) = CString::new(session) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `session` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_unit_previews_json(
                handle as u64,
                c_session.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.appendTextJson(handle, session, role, text, nowMs)`：把一句话存成一条消息（不发模型）。
///
/// 这是 UI 唯一的**写入口**：在接入 `turn_run` 之前，没有它就造不出内容，
/// 消息区在真机上永远验不了（"验证步骤要先有桌面工具造库"是上一轮的真缺口）。
///
/// `role` 只收 `user` / `assistant` / `system`——词表由 C ABI 挡，这里不重复判。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_appendTextJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    role: JString<'local>,
    text: JString<'local>,
    now_ms: jlong,
) -> jstring {
    let session = read_string(&mut env, &session);
    let role = read_string(&mut env, &role);
    let text = read_string(&mut env, &text);
    let guarded_text = guarded(move || match (session, role, text) {
        (Some(session), Some(role), Some(text)) => {
            let (Ok(c_session), Ok(c_role), Ok(c_text)) = (
                CString::new(session),
                CString::new(role),
                CString::new(text),
            ) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_append_text_json(
                handle as u64,
                c_session.as_ptr(),
                c_role.as_ptr(),
                c_text.as_ptr(),
                now_ms,
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, guarded_text)
}

/// `Native.createConversationJson(handle, title)`：新建一个会话，回 `{"session":"<id>"}`。
///
/// 没有它，全新安装的列表永远是空的：没有会话就没有入口，消息区连"空会话"都进不去。
/// 标题由 UI 给（现在是"新会话"，以后可以按首句生成）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_createConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    title: JString<'local>,
    assistant: JString<'local>,
) -> jstring {
    let title = read_string(&mut env, &title);
    let assistant = read_string(&mut env, &assistant);
    let text = guarded(move || match title {
        Some(title) => {
            let Ok(c_title) = CString::new(title) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `title` 含 NUL 字节",
                ));
            };
            let Some(assistant) = assistant else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `assistant` 不是合法字符串",
                ));
            };
            let Ok(c_assistant) = CString::new(assistant) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `assistant` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_create_conversation_json(
                handle as u64,
                c_title.as_ptr(),
                c_assistant.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.validateVarsJson(list)`：校验子助手名单（D176）。
///
/// 不需要句柄：它读的是调用方刚填的那几个字段，和库无关。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_validateVarsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    list: JString<'local>,
) -> jstring {
    let list = read_string(&mut env, &list);
    let text = guarded(move || match list {
        Some(list) => {
            let Ok(c_list) = CString::new(list) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `list` 含 NUL 字节",
                ));
            };
            take_json(crate::turn::nmoi_vars_validate_json(c_list.as_ptr()))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.moveConversationJson(handle, session, assistant)`：把会话移到另一个助手（D174）。
///
/// 改会话标题（0.15d）：只动 `conversations.title`，不搬消息、不刷 `updated_at`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_renameConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    title: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let title = read_string(&mut env, &title);
    let text = guarded(move || {
        let (Some(session_id), Some(title)) = (session_id, title) else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_title)) = (CString::new(session_id), CString::new(title)) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / title）",
            ));
        };
        take_json(crate::storage::nmoi_storage_rename_conversation_json(
            handle as u64,
            c_session.as_ptr(),
            c_title.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 这条会话自己绑的工作区（D271）。回 `{"session","workspace":null|"w123"}`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_conversationWorkspaceJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let text = guarded(move || {
        let Some(session_id) = session_id else {
            return bad_string();
        };
        let Ok(c_session) = CString::new(session_id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session）",
            ));
        };
        take_json(crate::storage::nmoi_storage_conversation_workspace_json(
            handle as u64,
            c_session.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 改这条会话自己的工作区（D271）。空串 = 跟助手。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_setConversationWorkspaceJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    workspace: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let workspace = read_string(&mut env, &workspace);
    let text = guarded(move || {
        let (Some(session_id), Some(workspace)) = (session_id, workspace) else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_workspace)) = (CString::new(session_id), CString::new(workspace))
        else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / workspace）",
            ));
        };
        take_json(
            crate::storage::nmoi_storage_set_conversation_workspace_json(
                handle as u64,
                c_session.as_ptr(),
                c_workspace.as_ptr(),
            ),
        )
    });
    to_jstring(&mut env, text)
}

/// 删会话（0.15d）：消息/版本/分界线/审计靠外键跟着走，archive 与 events 在这里手删。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let text = guarded(move || {
        let Some(session_id) = session_id else {
            return bad_string();
        };
        let Ok(c_session) = CString::new(session_id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session）",
            ));
        };
        take_json(crate::storage::nmoi_storage_delete_conversation_json(
            handle as u64,
            c_session.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 删一批会话（D354）：一次开库、一次事务。`sessions` 是 id 数组的 JSON 文本。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteConversationsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    sessions: JString<'local>,
) -> jstring {
    let sessions = read_string(&mut env, &sessions);
    let text = guarded(move || {
        let Some(sessions) = sessions else {
            return bad_string();
        };
        let Ok(c_sessions) = CString::new(sessions) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（sessions）",
            ));
        };
        take_json(crate::storage::nmoi_storage_delete_conversations_json(
            handle as u64,
            c_sessions.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 复制会话（0.15d / D207）：消息整份拷到新会话，原件不动。
/// `title` 空串 = 用默认的「原标题 副本」。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_copyConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    title: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let title = read_string(&mut env, &title);
    let text = guarded(move || {
        let (Some(session_id), Some(title)) = (session_id, title) else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_title)) = (CString::new(session_id), CString::new(title)) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / title）",
            ));
        };
        take_json(crate::storage::nmoi_storage_copy_conversation_json(
            handle as u64,
            c_session.as_ptr(),
            c_title.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 存一张图片（D208）：`data` 是 base64。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_putAttachmentJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    message: JString<'local>,
    mime: JString<'local>,
    data: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let message = read_string(&mut env, &message);
    let mime = read_string(&mut env, &mime);
    let data = read_string(&mut env, &data);
    let text = guarded(move || {
        let (Some(session_id), Some(message), Some(mime), Some(data)) =
            (session_id, message, mime, data)
        else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_message), Ok(c_mime), Ok(c_data)) = (
            CString::new(session_id),
            CString::new(message),
            CString::new(mime),
            CString::new(data),
        ) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / message / mime / data）",
            ));
        };
        take_json(crate::storage::nmoi_storage_put_attachment_json(
            handle as u64,
            c_session.as_ptr(),
            c_message.as_ptr(),
            c_mime.as_ptr(),
            c_data.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 取一张图片（D208）：回 base64。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_attachmentJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    attachment: JString<'local>,
) -> jstring {
    let id = read_string(&mut env, &attachment);
    let text = guarded(move || {
        let Some(id) = id else {
            return bad_string();
        };
        let Ok(c_id) = CString::new(id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（attachment）",
            ));
        };
        take_json(crate::storage::nmoi_storage_attachment_json(
            handle as u64,
            c_id.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 一个会话的附件清单（D208）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_listAttachmentsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let text = guarded(move || {
        let Some(session_id) = session_id else {
            return bad_string();
        };
        let Ok(c_session) = CString::new(session_id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session）",
            ));
        };
        take_json(crate::storage::nmoi_storage_list_attachments_json(
            handle as u64,
            c_session.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 全部附件（D216）：存储管理页。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_listAllAttachmentsJson<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let text = guarded(move || {
        take_json(crate::storage::nmoi_storage_list_all_attachments_json(
            handle as u64,
        ))
    });
    // 这一条没有字符串参数，直接转。
    let mut env = _env;
    to_jstring(&mut env, text)
}

/// 「已读」（D648）：删掉这条消息上的报错块。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_dismissErrorJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
) -> jstring {
    let id = read_string(&mut env, &message);
    let text = guarded(move || {
        let Some(id) = id else {
            return bad_string();
        };
        let Ok(c_id) = CString::new(id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（message）",
            ));
        };
        take_json(crate::storage::nmoi_storage_dismiss_error_json(
            handle as u64,
            c_id.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 删一张附件（D216）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteAttachmentJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    attachment: JString<'local>,
) -> jstring {
    let id = read_string(&mut env, &attachment);
    let text = guarded(move || {
        let Some(id) = id else {
            return bad_string();
        };
        let Ok(c_id) = CString::new(id) else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（attachment）",
            ));
        };
        take_json(crate::storage::nmoi_storage_delete_attachment_json(
            handle as u64,
            c_id.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// 只改归属：消息、版本、摘要一个字节都不搬（搬就会有两份"同一个会话"）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_moveConversationJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    assistant: JString<'local>,
) -> jstring {
    let session_id = read_string(&mut env, &session);
    let assistant = read_string(&mut env, &assistant);
    let text = guarded(move || {
        let (Some(session_id), Some(assistant)) = (session_id, assistant) else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_assistant)) = (CString::new(session_id), CString::new(assistant))
        else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / assistant）",
            ));
        };
        take_json(crate::storage::nmoi_storage_move_conversation_json(
            handle as u64,
            c_session.as_ptr(),
            c_assistant.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `Native.countConversationsOfJson(handle, assistant)`：这个助手底下有几个会话（D174）。
///
/// 删助手之前必须先问这一句：有会话就不许直接删（要么先移走，要么明确选"一起移到 default"）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_countConversationsOfJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    assistant: JString<'local>,
) -> jstring {
    let assistant = read_string(&mut env, &assistant);
    let text = guarded(move || match assistant {
        Some(assistant) => {
            let Ok(c_assistant) = CString::new(assistant) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `assistant` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_count_conversations_of_json(
                handle as u64,
                c_assistant.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.versionsJson(handle, message)`：列出一条消息的所有版本。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_versionsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = guarded(move || match message {
        Some(message) => {
            let Ok(c_message) = CString::new(message) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `message` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_versions_json(
                handle as u64,
                c_message.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.switchVersionJson(handle, message, versionNo, view)`：切版本 / 切原文-编辑。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_switchVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    version_no: jlong,
    view: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let view = read_string(&mut env, &view);
    let text = guarded(move || match (message, view) {
        (Some(message), Some(view)) => {
            let (Ok(c_message), Ok(c_view)) = (CString::new(message), CString::new(view)) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_switch_version_json(
                handle as u64,
                c_message.as_ptr(),
                version_no,
                c_view.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.deleteVersionJson(handle, message, versionNo)`：删一版（0 = 删除所有版本）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    version_no: jlong,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = guarded(move || match message {
        Some(message) => {
            let Ok(c_message) = CString::new(message) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `message` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_delete_version_json(
                handle as u64,
                c_message.as_ptr(),
                version_no,
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.deleteMessageJson(handle, message)`：删掉这条消息本身（连正文带版本，D152）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_deleteMessageJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = guarded(move || match message {
        Some(message) => {
            let Ok(c_message) = CString::new(message) else {
                return take_json(crate::json::err_json(
                    "bad_argument",
                    "参数 `message` 含 NUL 字节",
                ));
            };
            take_json(crate::storage::nmoi_storage_delete_message_json(
                handle as u64,
                c_message.as_ptr(),
            ))
        }
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `Native.saveVersionJson(handle, message, text)`：把这段文本记成该消息的新一版。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_saveVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    text: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = read_string(&mut env, &text);
    let result = guarded(move || match (message, text) {
        (Some(message), Some(text)) => {
            let (Ok(c_message), Ok(c_text)) = (CString::new(message), CString::new(text)) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_save_version_json(
                handle as u64,
                c_message.as_ptr(),
                c_text.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, result)
}

/// `Native.toolEditVersionJson(handle, message, versionNo, text)`：**工具编辑**（临时探针）。
///
/// 跟 `editVersionJson` 的区别是这条会置 `edited_by_tool`，也就是让数字变蓝/红（D148）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolEditVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    version_no: jlong,
    text: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = read_string(&mut env, &text);
    let result = guarded(move || match (message, text) {
        (Some(message), Some(text)) => {
            let (Ok(c_message), Ok(c_text)) = (CString::new(message), CString::new(text)) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_tool_edit_version_json(
                handle as u64,
                c_message.as_ptr(),
                version_no,
                c_text.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, result)
}

/// `Native.editVersionJson(handle, message, versionNo, text)`：写入"编辑后"正文并切到它。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_editVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    version_no: jlong,
    text: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let text = read_string(&mut env, &text);
    let result = guarded(move || match (message, text) {
        (Some(message), Some(text)) => {
            let (Ok(c_message), Ok(c_text)) = (CString::new(message), CString::new(text)) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_edit_version_json(
                handle as u64,
                c_message.as_ptr(),
                version_no,
                c_text.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, result)
}

// ---------------------------------------------------------------------------
// 发请求：一轮会话（D157 之后 UI 真的能发了）
// ---------------------------------------------------------------------------

/// `NativeBridge.turnRunJson(config)`：跑一轮会话。**阻塞**，必须在 IO 线程上调。
///
/// 这一层只搬字符串，不碰字段：字段名与校验都在 `crate::turn::parse_config` 里，
/// 在 Kotlin 那边再拼一遍就会有两份口径，迟早对不上。
///
/// config 的字段（一个 JSON 对象）：
/// `storage`（open 拿到的句柄）/ `session` / `provider{id,kind,base_url,api_key}` /
/// `model` / `user_text` / `now_ms` / 可选 `max_tokens` / `temperature` / `max_rounds`。
///
/// 返回 `turn_json` 的信封；失败是 `ok:false` 的 JSON（kind 有 `turn` / `busy` /
/// `compaction_required` / `storage` / `bad_argument`）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_turnRunJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::turn::nmoi_turn_run_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---------------------------------------------------------------------------
// 上下文压缩（D305）
// ---------------------------------------------------------------------------

/// `NativeBridge.compressPlanJson(config)`：只算切点，不调模型。
///
/// 这一层只搬字符串：字段名与校验都在 `crate::compress` 里，Kotlin 那边不再拼一遍。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_compressPlanJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::compress::nmoi_compress_plan_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.compressRunJson(config)`：真的压一轮。**阻塞**，只能在 IO 线程上调。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_compressRunJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::compress::nmoi_compress_run_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.turnCancelJson(session)`：给正在跑的那一轮置取消标志。
///
/// 没在跑就是空操作（`{"cancelled":false,"running":false}`），不是错误——
/// 用户点"停止"晚了一拍不该看到一条红色报错。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_turnCancelJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::turn::nmoi_turn_cancel_json(c_session.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.turnBusyJson(session)`：这个会话现在有没有一轮在跑（0.15c）。
///
/// 界面上的「正在生成…」要能在切走再切回来之后恢复，所以它得有一个**共用的**真相源。
/// 页面里的 state 只是缓存，这一条才是准的。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_turnBusyJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::turn::nmoi_turn_busy_json(c_session.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.turnBusySinceJson(session, doneFrom)`：同 `turnBusyJson`，
/// 但 `done` 只给从第 `doneFrom` 条起的新条目（D626）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_turnBusySinceJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    session: JString<'local>,
    done_from: jlong,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::turn::nmoi_turn_busy_since_json(
                c_session.as_ptr(),
                done_from,
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.notesFillJson(config)`：给工具块补描述（D577）。
///
/// 手动触发、隔离请求。入参出参见 `crate::turn::nmoi_notes_fill_json` 的头上。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_notesFillJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(config) => take_json(crate::turn::nmoi_notes_fill_json(config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.noteSetJson(config)`：改一条工具块的描述（D577）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_noteSetJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(config) => take_json(crate::turn::nmoi_note_set_json(config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.logDrainJson()`：取走攒下来的上下文 / 请求日志（D573 / 审查第 7 条）。
///
/// 没有入参。回 `{"ok":true,"rows":[...]}`，**取走即清空**。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_logDrainJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::turn::nmoi_log_drain_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.toolCancelJson(config)`：关掉一条正在跑的工具调用（0.15ak / D246）。
///
/// `config` = `{"session":"...","call_id":"..."}`。回 `{"cancelled":bool,"found":bool}`，
/// 字段的权威解释在 `crate::tools::nmoi_tool_cancel_json` 的头上。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolCancelJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::tools::nmoi_tool_cancel_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.toolAnswerJson(config)`：回答一条"这条命令要不要跑"（D329）。
///
/// `config` = `{"session":"...","call_id":"...","verdict":"allow_once|allow_rule|deny"}`。
/// 回 `{"answered":bool,"verdict":"..."}`，字段的权威解释在
/// `crate::tools::nmoi_tool_answer_json` 的头上。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolAnswerJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::tools::nmoi_tool_answer_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.shellRulesJson()`：内置命令规则清单（D329）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_shellRulesJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::tools::nmoi_shell_rules_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.imagesJson(session)`：这一轮的上下文图片清单（D248）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_imagesJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::images::nmoi_images_json(c_session.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.imageRemoveJson(config)`：把一张图移出上下文（`{"session","id"}`）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_imageRemoveJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::images::nmoi_images_remove_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.imageClearJson(session)`：清空这一轮的上下文图片。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_imageClearJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::images::nmoi_images_clear_json(c_session.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---------------------------------------------------------------------------
// 发请求：重试 / 续话（0.15h / D185）
// ---------------------------------------------------------------------------
/// `NativeBridge.turnRegenJson(config)`：前缀重发（重试 / 续话）。**阻塞**，IO 线程上调。
///
/// config 与 `turnRunJson` 是**同一份**（同一个 `parse_config`），多三个字段：
/// `up_to`（必填，发出去的最后一条消息 id）/ `target`（可选，结果落成哪条助手消息的新版本）/
/// `allow_new_version`（可选，关着时覆盖那一版）。
/// 字段的权威解释在 `crate::turn::nmoi_turn_regen_json` 的文档里——这一层只搬字符串，
/// 不再解释第二遍（解释两遍迟早对不上）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_turnRegenJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::turn::nmoi_turn_regen_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---------------------------------------------------------------------------
// 增强编辑（D158）：一次性补全 + 块级编辑
// ---------------------------------------------------------------------------
/// `NativeBridge.completeJson(config)`：一次性补全，**不用 storage 句柄**。
///
/// 没有句柄是有意的：这条路上一个字节都不落库。要落库的（改哪一块、写成哪一份正文）
/// 由调用方在拿到结果之后自己决定，一次一个动作。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_completeJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::turn::nmoi_complete_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.applyBlockEditJson(handle, message, block, content)`：改消息的某一块。
///
/// 目前只有增强编辑用它：正文走版本那条路（红/蓝），思考和工具参数走这一条。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_applyBlockEditJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    message: JString<'local>,
    block: JString<'local>,
    content: JString<'local>,
) -> jstring {
    let message = read_string(&mut env, &message);
    let block = read_string(&mut env, &block);
    let content = read_string(&mut env, &content);
    let text = guarded(move || match (message, block, content) {
        (Some(message), Some(block), Some(content)) => {
            let (Ok(c_message), Ok(c_block), Ok(c_content)) = (
                CString::new(message),
                CString::new(block),
                CString::new(content),
            ) else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::storage::nmoi_storage_apply_block_edit_json(
                handle as u64,
                c_message.as_ptr(),
                c_block.as_ptr(),
                c_content.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.applyUnitEditsJson(handle, spec)`：一次改几块（0.15f / D188）。
///
/// `spec` = `{"message_id":"<具体 id>","ops":[…]}`，与模型的 `edit_unit` 共用一份解析：
/// 界面上能改的东西和模型能改的东西不该长成两套。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_applyUnitEditsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || {
        let Some(spec) = spec else {
            return bad_string();
        };
        let Ok(c_spec) = CString::new(spec) else {
            return take_json(crate::json::err_json("bad_argument", "spec 含 NUL 字节"));
        };
        take_json(crate::storage::nmoi_storage_apply_unit_edits_json(
            handle as u64,
            c_spec.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.undoLogJson(handle, session)`：一个会话的 undo 日志（原文，可导出）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_undoLogJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || {
        let Some(session) = session else {
            return bad_string();
        };
        let Ok(c_session) = CString::new(session) else {
            return take_json(crate::json::err_json("bad_argument", "session 含 NUL 字节"));
        };
        take_json(crate::storage::nmoi_storage_undo_log_json(
            handle as u64,
            c_session.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.toolNamesJson()`：注册表里的全部工具名（0.17e）。
///
/// 面板上的逐项开关按它渲染：清单在 Rust 那一份，界面不在 Kotlin 里另数一遍——
/// 两份清单迟早只改一份，然后"新工具没有开关"这件事没人发现。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolNamesJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::tools::nmoi_tool_names_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageTodoJson(handle, session)`：一条会话的待办清单（D541）。只读。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageTodoJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::storage::nmoi_storage_todo_json(
                handle as u64,
                c_session.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.toolSpecsJson()`：注册表里每个工具的默认说明（D536）。
///
/// 内置册的「工具说明」那一层要用它显示「应用默认」。这里传 `0, 0`——不绑工作区、
/// 不过滤：界面要展示的是**应用默认**，与当前有没有绑工作区、是不是只读无关。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_toolSpecsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::tools::nmoi_tool_specs_json(0, 0)));
    to_jstring(&mut env, text)
}

/// `NativeBridge.forgeGatewayStartJson(spec)`：起代码托管网关（D549）。
///
/// 返回 `{port, prefix, gitconfig, hosts}`——`gitconfig` 是**直接写进容器
/// `/etc/gitconfig` 的那一段**，界面不要自己拼。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_forgeGatewayStartJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || {
        let Some(spec) = spec else {
            return bad_string();
        };
        let Ok(c_spec) = CString::new(spec) else {
            return take_json(crate::json::err_json("bad_argument", "spec 含 NUL 字节"));
        };
        take_json(crate::forge::nmoi_forge_gateway_start_json(c_spec.as_ptr()))
    });
    env.new_string(text)
        .map(|text| text.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// `NativeBridge.forgeGatewayUpdateJson(spec)`：就地换凭据（D558）。端口与前缀都不变。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_forgeGatewayUpdateJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || {
        let Some(spec) = spec else {
            return bad_string();
        };
        let Ok(c_spec) = CString::new(spec) else {
            return take_json(crate::json::err_json("bad_argument", "spec 含 NUL 字节"));
        };
        take_json(crate::forge::nmoi_forge_gateway_update_json(
            c_spec.as_ptr(),
        ))
    });
    env.new_string(text)
        .map(|text| text.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// `NativeBridge.forgeGatewayStopJson()`：停网关（D549）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_forgeGatewayStopJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::forge::nmoi_forge_gateway_stop_json(std::ptr::null())));
    env.new_string(text)
        .map(|text| text.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// `NativeBridge.forgeAuditJson()`：读审计（D549）。**不含令牌**。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_forgeAuditJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::forge::nmoi_forge_audit_json(std::ptr::null())));
    env.new_string(text)
        .map(|text| text.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// `NativeBridge.presetsJson(handle, assets)`：预设列表 + 四态（D178 / 0.14t）。
///
/// `assets` 是平台侧从 APK 的 `assets/presets/` 读出来拼好的 JSON——
/// core 不认识文件系统，预设原文只能这么进来。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_presetsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    assets: JString<'local>,
) -> jstring {
    let assets = read_string(&mut env, &assets);
    let text = guarded(move || {
        let Some(assets) = assets else {
            return bad_string();
        };
        let Ok(c_assets) = CString::new(assets) else {
            return take_json(crate::json::err_json("bad_argument", "assets 含 NUL 字节"));
        };
        take_json(crate::preset::nmoi_presets_json(
            handle as u64,
            c_assets.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.presetsInjectJson(handle, assets, declared)`：这一轮注入了哪几条。
///
/// 只在需要"先看一眼会注入什么"的地方用（界面/自检）；真正跑一轮时 `turn_run`
/// 自己在里面算同一份，两边不会各算各的。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_presetsInjectJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    assets: JString<'local>,
    declared: JString<'local>,
) -> jstring {
    let assets = read_string(&mut env, &assets);
    let declared = read_string(&mut env, &declared);
    let text = guarded(move || match (assets, declared) {
        (Some(assets), Some(declared)) => {
            let (Ok(c_assets), Ok(c_declared)) = (CString::new(assets), CString::new(declared))
            else {
                return take_json(crate::json::err_json("bad_argument", "参数含 NUL 字节"));
            };
            take_json(crate::preset::nmoi_presets_inject_json(
                handle as u64,
                c_assets.as_ptr(),
                c_declared.as_ptr(),
            ))
        }
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---------------------------------------------------------------------------
// 工作区（D159）：`System-Shell` 要有起点，六个文件工具也要先绑一个根
// ---------------------------------------------------------------------------

/// `NativeBridge.openWorkspaceJson(root)`：把 App 私有目录绑成工作区，回 `{id}`。
///
/// 路径由 Kotlin 给（`filesDir/workspace`）。**不传 `/sdcard`**：那要额外权限，
/// 而且用户 2026-10-27 明确要求走 `/data/user/...` 这种 App 私有位置。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_openWorkspaceJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
) -> jstring {
    let root = read_string(&mut env, &root);
    let text = guarded(move || match root {
        Some(root) => match c_string(root, "root") {
            Ok(c_root) => take_json(crate::workspace::nmoi_workspace_open_json(c_root.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.closeWorkspaceJson(id)`：解绑。幂等。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_closeWorkspaceJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let text = guarded(|| take_json(crate::workspace::nmoi_workspace_close_json(handle as u64)));
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceListJson(handle, path, depth, max, includeHidden)`：列目录。
///
/// 界面上的工作区列表、文件预览页的目录、对话文件面板的「工作区」页签都走这一条——
/// 三处共用一份实现，排序与隐藏规则才不会各写一套。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceListJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
    depth: jlong,
    max_entries: jlong,
    include_hidden: jboolean,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::workspace::nmoi_workspace_list_json(
                handle as u64,
                c_path.as_ptr(),
                depth.max(0) as u64,
                max_entries.max(0) as u64,
                include_hidden as i32,
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceReadJson(handle, path, startLine, maxLines, forceFull)`：读一页文本。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceReadJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
    start_line: jlong,
    max_lines: jlong,
    force_full: jboolean,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::workspace::nmoi_workspace_read_json(
                handle as u64,
                c_path.as_ptr(),
                start_line.max(0) as u64,
                max_lines.max(0) as u64,
                force_full as i32,
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceMkdirJson(handle, path)`：建目录。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceMkdirJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::workspace::nmoi_workspace_mkdir_json(
                handle as u64,
                c_path.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceRenameJson(handle, path, to)`：改名 / 移动。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceRenameJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
    to: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let to = read_string(&mut env, &to);
    let text = guarded(move || match (path, to) {
        (Some(path), Some(to)) => match (c_string(path, "path"), c_string(to, "to")) {
            (Ok(c_path), Ok(c_to)) => take_json(crate::workspace::nmoi_workspace_rename_json(
                handle as u64,
                c_path.as_ptr(),
                c_to.as_ptr(),
            )),
            (Err(message), _) | (_, Err(message)) => {
                take_json(crate::json::err_json("bad_argument", &message))
            }
        },
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceDeleteJson(handle, path)`：删文件或整棵目录。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceDeleteJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::workspace::nmoi_workspace_delete_json(
                handle as u64,
                c_path.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceStatJson(handle, path)`：单个路径的大小与修改时间。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceStatJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::workspace::nmoi_workspace_stat_json(
                handle as u64,
                c_path.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.workspaceWriteJson(handle, path, content)`：整篇写入（父目录会被创建）。
/// 界面上"新建一个空文件"也走这一条：空串是合法内容，不是"没给内容"。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_workspaceWriteJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    path: JString<'local>,
    content: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let content = read_string(&mut env, &content);
    let text = guarded(move || match (path, content) {
        (Some(path), Some(content)) => match (c_string(path, "path"), c_string(content, "content"))
        {
            (Ok(c_path), Ok(c_content)) => take_json(crate::workspace::nmoi_workspace_write_json(
                handle as u64,
                c_path.as_ptr(),
                c_content.as_ptr(),
            )),
            (Err(message), _) | (_, Err(message)) => {
                take_json(crate::json::err_json("bad_argument", &message))
            }
        },
        _ => bad_string(),
    });
    to_jstring(&mut env, text)
}

// ---------------------------------------------------------------------------
// 网络代理（0.15ar / D226）
// ---------------------------------------------------------------------------

/// `NativeBridge.proxyApplyJson(config)`：应用一份代理配置（`{"proxy": null}` = 关）。
/// 热句柄，下一次请求生效。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_proxyApplyJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::proxy::nmoi_proxy_apply_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.proxyStatusJson()`：现在生效的那一份（不回密码）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_proxyStatusJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::proxy::nmoi_proxy_status_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.proxyProbeJson(config)`：用表单里这一份探一次，不落库。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_proxyProbeJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::proxy::nmoi_proxy_probe_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.proxyServerStartJson(config)`：起本地端点（给容器垫片用）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_proxyServerStartJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::proxy::nmoi_proxy_server_start_json(
                c_config.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.proxyServerStopJson()`：停本地端点（幂等）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_proxyServerStopJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let text = guarded(|| take_json(crate::proxy::nmoi_proxy_server_stop_json()));
    to_jstring(&mut env, text)
}

/// `NativeBridge.speakJson(config)`：用户点「朗读」那一下（D503）。
///
/// 与工具循环里的 `Speak` 共用同一条实现（`nmoi_speak_json`），区别只在谁发起：
/// 那边过能力开关，这边是用户自己按的按钮。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_speakJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::tools::nmoi_speak_json(c_config.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.svsInitJson(path)`：告诉 `ort` 去哪儿找 `libonnxruntime.so`（D637）。
///
/// 与 C ABI 的 `nmoi_svs_init_json` 同一份实现；启动时调用一次，失败会带出那句原因。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_svsInitJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jstring {
    let path = read_string(&mut env, &path);
    let text = guarded(move || match path {
        Some(path) => match c_string(path, "path") {
            Ok(c_path) => take_json(crate::tools::nmoi_svs_init_json(c_path.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.svsRenderJson(spec)`：直接把一份谱渲染成 wav（D637）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_svsRenderJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::tools::nmoi_svs_render_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.mcpProbeJson(spec)`：连一个 MCP 服务器，把工具清单交回界面（D505）。
///
/// 与 C ABI 的 `nmoi_mcp_probe_json` 是同一份实现。这一层只做转发——
/// 传输、握手、JSON-RPC 的 id 对账都在 `nmoi_core::mcp` 里。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_mcpProbeJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::mcp::nmoi_mcp_probe_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.mcpCallJson(spec)`：调一个 MCP 工具（D505）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_mcpCallJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::mcp::nmoi_mcp_call_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.sevenzWriteJson(spec)`：把一组文件打成一份 7z（D425）。
///
/// 形状与其它 JSON 函数一致：参数是一个 JSON 文本，返回也是 JSON 文本。
/// 打包本身在 `nmoi_core::sevenz` 里（与 `7z` 命令行逐字节对过），这一层只做转发。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_sevenzWriteJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::sevenz::nmoi_sevenz_write_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.sevenzListJson(spec)`：只读清单（D470）。
///
/// 三个解包动词形状一样（一个 JSON 文本进出），所以这里只做转发；
/// 真正判断"能解什么"的是 `nmoi_core::sevenz::read`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_sevenzListJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::sevenz::nmoi_sevenz_list_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.sevenzReadJson(spec)`：读包里一条条目的文本（D470）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_sevenzReadJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::sevenz::nmoi_sevenz_read_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.sevenzExtractJson(spec)`：整份解到目录（D470）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_sevenzExtractJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::sevenz::nmoi_sevenz_extract_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyOpenJson(spec)`：开一扇持久终端（D477）。
///
/// 六个动词形状一样（一个 JSON 文本进出），这里只做转发；
/// 真正的 PTY 在 `nmoi_core::pty`（`forkpty` + 读线程 + `TIOCSWINSZ`）。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyOpenJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_open_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyReadJson(spec)`：读增量（`since` 之后的新字节）。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyReadJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_read_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyWriteJson(spec)`：把按键原样送进去。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyWriteJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_write_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyResizeJson(spec)`：改窗口大小（全屏程序靠它重排）。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyResizeJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_resize_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyCloseJson(spec)`：关掉（幂等）。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyCloseJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_close_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyAliveJson(spec)`：子进程还活着吗。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyAliveJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_alive_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.ptyContainerArgvJson(spec)`：容器终端的启动命令行（D486）。
///
/// 那一长串 `-b` 绑定只在 `nmoi_core::shell::EnvirSpec` 里写一遍，界面不自己拼——
/// 拼两处迟早一边绑了 `/workspace`、另一边没绑。
#[no_mangle]
#[cfg(unix)]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_ptyContainerArgvJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::pty::nmoi_pty_container_argv_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageKelivoPlanJson(spec)`：读 Kelivo 备份，产出四类数据的计划（D481）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageKelivoPlanJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_kelivo_plan_json(
                c_spec.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.importConversationsJson(handle, spec)`：批量导入会话（D483）。
///
/// 一次开库、一个事务。上一版是每条消息开一次库（本机一次约 530 ms）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_importConversationsJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_import_conversations_json(
                handle as u64,
                c_spec.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageMergeJson(spec)`：合并导入（D479）。
///
/// 一个 JSON 文本进出：`{base?, src, dest}` → `MergeReport`。
/// 三个路径都是字符串，但只有一个参数——JNI 签名跟着参数个数变，
/// 每加一个字段就要两边同时改，而漏一边是 `UnsatisfiedLinkError`（编译期看不出来）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageMergeJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_merge_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageSnapshotJson(spec)`：一致快照（D596）。
///
/// `{src, dest}` → `{path, verified, problems, digest, bytes}`。换库前留旧库的完整副本。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageSnapshotJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    spec: JString<'local>,
) -> jstring {
    let spec = read_string(&mut env, &spec);
    let text = guarded(move || match spec {
        Some(spec) => match c_string(spec, "spec") {
            Ok(c_spec) => take_json(crate::storage::nmoi_storage_snapshot_json(c_spec.as_ptr())),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.storageBackupJson(handle, dest)`：备份到 `dest`，验证通过才发布（D48）。
///
/// 提速的判据在 `crates/storage/src/backup.rs`（D424）：步长与 `journal_mode` 两处，
/// 246 MB 的库 14.6 s → 2.3 s。这一层只是转发，不参与参数选择。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_storageBackupJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    dest: JString<'local>,
) -> jstring {
    let dest = read_string(&mut env, &dest);
    let text = guarded(move || match dest {
        Some(dest) => match c_string(dest, "dest") {
            Ok(c_dest) => take_json(crate::storage::nmoi_storage_backup_json(
                handle as u64,
                c_dest.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncPullJson(handle, dir)`：读别的设备的日志并应用（D617）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncPullJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    dir: JString<'local>,
) -> jstring {
    let dir = read_string(&mut env, &dir);
    let text = guarded(move || match dir {
        Some(dir) => match c_string(dir, "dir") {
            Ok(c_dir) => take_json(crate::sync::nmoi_sync_pull_json(
                handle as u64,
                c_dir.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncExportJson(handle, dir)`：把还没导过的会话整份导进日志。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncExportJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    dir: JString<'local>,
) -> jstring {
    let dir = read_string(&mut env, &dir);
    let text = guarded(move || match dir {
        Some(dir) => match c_string(dir, "dir") {
            Ok(c_dir) => take_json(crate::sync::nmoi_sync_export_json(
                handle as u64,
                c_dir.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncSweepJson(handle, dir)`：清共享目录里没人引用的 blob（D623）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncSweepJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    dir: JString<'local>,
) -> jstring {
    let dir = read_string(&mut env, &dir);
    let text = guarded(move || match dir {
        Some(dir) => match c_string(dir, "dir") {
            Ok(c_dir) => take_json(crate::sync::nmoi_sync_sweep_json(
                handle as u64,
                c_dir.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncHandoverJson(handle, session, to, dir)`：把写权交给另一台设备。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncHandoverJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
    to: JString<'local>,
    dir: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let to = read_string(&mut env, &to);
    let dir = read_string(&mut env, &dir);
    let text = guarded(move || {
        let (Some(session), Some(to), Some(dir)) = (session, to, dir) else {
            return bad_string();
        };
        let (Ok(c_session), Ok(c_to), Ok(c_dir)) =
            (CString::new(session), CString::new(to), CString::new(dir))
        else {
            return take_json(crate::json::err_json(
                "bad_argument",
                "参数里有 NUL 字节（session / to / dir）",
            ));
        };
        take_json(crate::sync::nmoi_sync_handover_json(
            handle as u64,
            c_session.as_ptr(),
            c_to.as_ptr(),
            c_dir.as_ptr(),
        ))
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncSetJson(handle, config)`：`{"dir": …|null, "on": true|false}`。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncSetJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    config: JString<'local>,
) -> jstring {
    let config = read_string(&mut env, &config);
    let text = guarded(move || match config {
        Some(config) => match c_string(config, "config") {
            Ok(c_config) => take_json(crate::sync::nmoi_sync_set_json(
                handle as u64,
                c_config.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncStatusJson(handle)`：同步页要的那几个数。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncStatusJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    let text = guarded(move || take_json(crate::sync::nmoi_sync_status_json(handle as u64)));
    to_jstring(&mut env, text)
}

/// `NativeBridge.syncSessionJson(handle, session)`：这条会话归谁写（D618）。
#[no_mangle]
pub extern "system" fn Java_com_nmoi_agent_ui_NativeBridge_syncSessionJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    session: JString<'local>,
) -> jstring {
    let session = read_string(&mut env, &session);
    let text = guarded(move || match session {
        Some(session) => match c_string(session, "session") {
            Ok(c_session) => take_json(crate::sync::nmoi_sync_session_json(
                handle as u64,
                c_session.as_ptr(),
            )),
            Err(message) => take_json(crate::json::err_json("bad_argument", &message)),
        },
        None => bad_string(),
    });
    to_jstring(&mut env, text)
}
