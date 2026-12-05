//! MCP 的 C ABI（D505）：连上 → 列工具 / 调一个工具。
//!
//! 两条函数，各自一次完整的会话（`initialize` → 要做的那一件事 → 收尾）：
//!
//! - `nmoi_mcp_probe_json`：连一次，把 `tools/list` 的结果交回界面（列表/编辑页的「测试连接」）；
//! - `nmoi_mcp_call_json`：连一次，`tools/call`，把文本化结果交回来。
//!
//! # 为什么每次重连
//!
//! 一个常驻连接要跨 FFI 持有：HTTP 是无状态的（没有东西可留），SSE 与 STDIO 要留住一个
//! reader 与一个子进程，而这个边界上只有 `*mut c_char` 与句柄表。句柄表是有的（`handles.rs`），
//! 但把"已连接的 MCP 会话"塞进那张表，等于让界面去管生命周期——那正是 `pty` 踩过的坑。
//!
//! 重连的代价是每次都多一轮 `initialize`。对 STDIO 尤其明显（起一个进程）。
//! 这一版接受它：工具清单在界面上是缓存着的，真正频繁发生的是 `tools/call`，
//! 而一次调用的开销本来就由对面决定。
//!
//! # 输入的形状
//!
//! ```json
//! {
//!   "id": "fs",
//!   "transport": "http" | "sse" | "stdio",
//!   "url": "https://host/mcp",
//!   "headers": { "Authorization": "Bearer …" },
//!   "command": "npx", "args": ["-y", "server-fs"],
//!   "cwd": "/data/…/workspace",          // 系统 shell：宿主机路径
//!   "env": { "K": "V" },
//!   "shell": "system" | "container",
//!   "envir": { …五个路径… },              // container 必填
//!   "workspace": "/data/…/workspace",     // container 必填（绑到 /workspace）
//!   "timeout_ms": 120000,                 // 可选：等对面回话的上限（0 = 默认 120 s）
//!   "tool": "read", "arguments": { }      // 只有 call 用
//! }
//! ```
//!
//! `error.kind` 的稳定词表：`bad_argument` / `mcp_connect` / `mcp_protocol` /
//! `mcp_server`（对面明确说这次调用失败）/ `mcp_offline`（锁屏、进程没了这一类）。

use std::collections::BTreeMap;
use std::ffi::c_char;
use std::path::Path;
use std::time::Instant;

use nmoi_core::mcp::{
    McpClient, McpError, McpRegistration, McpServer, McpShell, McpToolEntry, McpTransport,
};
use serde_json::{json, Value};

use crate::json::{read_str, run_json, FfiError};

/// 系统 shell 要摘掉的两个变量（D502）。
///
/// 装过隔离环境之后它们可能指向 rootfs 里的 glibc，而 `/system/bin/sh` 是 bionic 编的
/// ——一 `execve` 就 `CANNOT LINK EXECUTABLE`，而且只在那台装过容器的机器上出现。
///
/// **只在 Android 上摘**：桌面上这两个变量是用户环境的正常组成部分，摘掉会弄坏
/// 别人自己的 `ld.so` 配置，而且桌面没有 bionic 这个问题。
const SYSTEM_ENV_REMOVE: [&str; 2] = ["LD_PRELOAD", "LD_LIBRARY_PATH"];

fn text_of(root: &Value, name: &str) -> String {
    root.get(name)
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string()
}

fn non_empty(root: &Value, name: &str) -> Option<String> {
    let text = text_of(root, name);
    if text.is_empty() {
        None
    } else {
        Some(text)
    }
}

fn string_list(value: Option<&Value>) -> Result<Vec<String>, FfiError> {
    let Some(value) = value else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let rows = value
        .as_array()
        .ok_or_else(|| FfiError::new("bad_argument", "`args` 要是字符串数组"))?;
    let mut out = Vec::with_capacity(rows.len());
    for row in rows {
        let text = row
            .as_str()
            .ok_or_else(|| FfiError::new("bad_argument", "`args` 里每一项都要是字符串"))?;
        out.push(text.to_string());
    }
    Ok(out)
}

/// 请求头：对象 `{k: v}`。写成对象而不是数组，是因为同一个头不该出现两次
/// ——重复的头在这里没有语义，只会让对面挑一个。
fn parse_headers(value: Option<&Value>) -> Result<Vec<(String, String)>, FfiError> {
    let Some(value) = value else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let object = value
        .as_object()
        .ok_or_else(|| FfiError::new("bad_argument", "`headers` 要是对象 `{名称: 值}`"))?;
    let mut out = Vec::with_capacity(object.len());
    for (key, value) in object {
        let name = key.trim();
        if name.is_empty() {
            return Err(FfiError::new("bad_argument", "`headers` 里有空的名字"));
        }
        let text = value
            .as_str()
            .ok_or_else(|| FfiError::new("bad_argument", format!("`headers.{name}` 不是字符串")))?;
        out.push((name.to_string(), text.to_string()));
    }
    Ok(out)
}

fn parse_env(value: Option<&Value>) -> Result<BTreeMap<String, String>, FfiError> {
    let Some(value) = value else {
        return Ok(BTreeMap::new());
    };
    if value.is_null() {
        return Ok(BTreeMap::new());
    }
    let object = value
        .as_object()
        .ok_or_else(|| FfiError::new("bad_argument", "`env` 要是对象 `{名称: 值}`"))?;
    let mut out = BTreeMap::new();
    for (key, value) in object {
        let name = key.trim();
        if name.is_empty() || name.contains('=') {
            return Err(FfiError::new(
                "bad_argument",
                format!("`env` 里的名字不合法：`{key}`"),
            ));
        }
        let text = value
            .as_str()
            .ok_or_else(|| FfiError::new("bad_argument", format!("`env.{name}` 不是字符串")))?;
        out.insert(name.to_string(), text.to_string());
    }
    Ok(out)
}

/// 容器里的起始目录：**相对 `/workspace`**，只做词法检查（与 `WorkSpace-EnvirShell` 同一套）。
fn guest_cwd_of(root: &Value) -> Result<Option<String>, FfiError> {
    let Some(text) = non_empty(root, "cwd") else {
        return Ok(None);
    };
    if text.starts_with('/') {
        return Err(FfiError::new(
            "bad_argument",
            "容器那一档的 `cwd` 要写相对 `/workspace` 的路径，不写绝对路径",
        ));
    }
    if text.split('/').any(|part| part == "..") {
        return Err(FfiError::new(
            "bad_argument",
            "容器那一档的 `cwd` 里不能有 `..`",
        ));
    }
    Ok(Some(text))
}

/// 界面那一份配置 → `McpServer`。
///
/// 这里承担的是"缺哪一格、斜在哪儿"的解释：命令起不来的时候，界面需要的不是
/// `McpError::Connect`，而是"stdio 这一档要 `command`"。
pub(crate) fn parse_server(root: &Value) -> Result<McpServer, FfiError> {
    let id = text_of(root, "id");
    if id.is_empty() {
        return Err(FfiError::new(
            "bad_argument",
            "缺 `id`：工具名按 `mcp__<服务器 id>__<工具>` 拼，这一格就是中间那段",
        ));
    }
    if id.contains("__") {
        return Err(FfiError::new(
            "bad_argument",
            "`id` 里不能有 `__`：那是工具名的分隔符，含了之后认不出这个工具属于哪个服务器",
        ));
    }

    let transport_text = text_of(root, "transport");
    let transport = McpTransport::parse(&transport_text).ok_or_else(|| {
        FfiError::new(
            "bad_argument",
            format!("不认识的 `transport`：`{transport_text}`（http / sse / stdio）"),
        )
    })?;

    let shell = match root.get("shell") {
        None | Some(Value::Null) => McpShell::System,
        Some(value) => {
            let text = value.as_str().ok_or_else(|| {
                FfiError::new("bad_argument", "`shell` 要是字符串（system / container）")
            })?;
            McpShell::parse(text).ok_or_else(|| {
                FfiError::new(
                    "bad_argument",
                    format!("不认识的 `shell`：`{text}`（system / container）"),
                )
            })?
        }
    };

    let headers = parse_headers(root.get("headers"))?;
    let url = text_of(root, "url");
    let mut command = String::new();
    let mut args = Vec::new();
    let mut cwd = None;
    let mut env = BTreeMap::new();
    let mut argv_prefix = Vec::new();
    let mut env_remove = Vec::new();

    if transport == McpTransport::Stdio {
        command = text_of(root, "command");
        if command.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "stdio 这一档要 `command`：那是要起的那个程序（例如 npx / node / python）",
            ));
        }
        args = string_list(root.get("args"))?;
        env = parse_env(root.get("env"))?;
        match shell {
            McpShell::System => {
                cwd = non_empty(root, "cwd");
                if cfg!(target_os = "android") {
                    env_remove = SYSTEM_ENV_REMOVE
                        .iter()
                        .map(|name| name.to_string())
                        .collect();
                }
            }
            McpShell::Container => {
                let envir = crate::turn::parse_envir(root)?.ok_or_else(|| {
                    FfiError::new(
                        "bad_argument",
                        "`shell` 是 container 时必须给 `envir`：proot / loader / lib_dir / rootfs / tmp 五个路径",
                    )
                })?;
                let workspace = non_empty(root, "workspace").ok_or_else(|| {
                    FfiError::new(
                        "bad_argument",
                        "`shell` 是 container 时要给 `workspace`：那个目录会绑到容器的 `/workspace`",
                    )
                })?;
                let guest_cwd = guest_cwd_of(root)?;
                argv_prefix =
                    envir.terminal_argv_in(Path::new(&workspace), guest_cwd.as_deref(), &[]);
                // proot 自己那三件套（`LD_LIBRARY_PATH` / `PROOT_LOADER` / `PROOT_TMP_DIR`）
                // 必须在，否则 proot 起不来；`PATH` / `HOME` 是给 guest 的。
                for (key, value) in envir.proot_env() {
                    env.insert(key.to_string(), value);
                }
                // 用户填的显式覆盖 proot 那几条：他自己写了就算他的（比如要给 guest 换 PATH）。
                for (key, value) in parse_env(root.get("env"))? {
                    env.insert(key, value);
                }
            }
        }
    } else if url.is_empty() {
        return Err(FfiError::new(
            "bad_argument",
            format!("{} 这一档要 `url`", transport.as_str()),
        ));
    }

    // 等对面回话的上限（D509）：没给就用默认；短于下限的抬到下限（见 `timeout_of_ms`）。
    let timeout =
        nmoi_core::mcp::timeout_of_ms(root.get("timeout_ms").and_then(Value::as_u64).unwrap_or(0));

    Ok(McpServer {
        id,
        transport,
        url,
        headers,
        command,
        args,
        cwd,
        env,
        shell,
        argv_prefix,
        env_remove,
        timeout,
    })
}

/// 一轮请求里带的 MCP 那一份（D506）：每台服务器一条，带它探到的工具清单。
///
/// 形状就是 probe 那条 spec 再加一个 `tools` 数组，所以界面把同一份配置原样递过来即可，
/// 不必在两处各解释一遍字段。
///
/// 没有 `mcp` 字段（或空数组）= 这一轮没有 MCP 工具。**不报错**：老客户端、
/// 以及"一台都没配"都是正常情况。
/// 直接吃一份已经解析好的配置（`turn_run` / `regenerate` 手上都是这一份）。
pub(crate) fn registrations_of(root: &Value) -> Result<Vec<McpRegistration>, FfiError> {
    let Some(value) = root.get("mcp") else {
        return Ok(Vec::new());
    };
    if value.is_null() {
        return Ok(Vec::new());
    }
    let rows = value
        .as_array()
        .ok_or_else(|| FfiError::new("bad_argument", "`mcp` 要是数组（每台服务器一条）"))?;
    let mut out = Vec::with_capacity(rows.len());
    for row in rows {
        let server = parse_server(row)?;
        let mut tools = Vec::new();
        if let Some(items) = row.get("tools").and_then(Value::as_array) {
            for item in items {
                let name = item
                    .get("name")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim();
                if name.is_empty() {
                    continue;
                }
                tools.push(McpToolEntry {
                    name: name.to_string(),
                    description: item
                        .get("description")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string(),
                    input_schema: item
                        .get("input_schema")
                        .cloned()
                        .unwrap_or_else(|| json!({ "type": "object", "properties": {} })),
                });
            }
        }
        out.push(McpRegistration { server, tools });
    }
    Ok(out)
}

/// `McpError` → 稳定的 `kind`。文案会改，kind 不会。
fn mcp_error(error: McpError) -> FfiError {
    let kind = match &error {
        McpError::Connect(_) => "mcp_connect",
        McpError::Protocol(_) => "mcp_protocol",
        McpError::Server(_) => "mcp_server",
        McpError::Offline(_) => "mcp_offline",
    };
    FfiError::new(kind, error.to_string())
}

fn root_of(text: &str) -> Result<Value, FfiError> {
    serde_json::from_str(text)
        .map_err(|error| FfiError::new("bad_argument", format!("配置不是 JSON：{error}")))
}

/// 连一次，列工具。
///
/// 出参：`{"server","protocol","name","ms","tools":[{"name","description","input_schema"}]}`。
/// `name` 是对面自称的名字（诊断用）；`input_schema` 原样转交，界面拿去显示参数。
#[no_mangle]
pub extern "C" fn nmoi_mcp_probe_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root = root_of(text)?;
        let server = parse_server(&root)?;
        let transport = crate::proxy::transport();
        let started = Instant::now();
        let mut client = McpClient::connect(&server, &transport).map_err(mcp_error)?;
        let tools = client.tools();
        client.close();
        let tools = tools.map_err(mcp_error)?;
        let rows = serde_json::to_value(tools)
            .map_err(|error| FfiError::new("internal", format!("工具清单序列化失败：{error}")))?;
        Ok(json!({
            "server": server.id,
            "protocol": client.protocol,
            "name": client.server_info,
            "ms": started.elapsed().as_millis() as u64,
            "tools": rows,
        }))
    })
}

/// 连一次，调一个工具。
///
/// 出参：`{"server","tool","text","bytes","ms"}`。`text` 是把 `content` 拼起来的那一段
/// （非文本块会留下一句"这里有一块 image"），与模型看到的是同一份。
#[no_mangle]
pub extern "C" fn nmoi_mcp_call_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root = root_of(text)?;
        let server = parse_server(&root)?;
        let tool = text_of(&root, "tool");
        if tool.is_empty() {
            return Err(FfiError::new(
                "bad_argument",
                "缺 `tool`：要调的是哪一个工具（名字按 `tools/list` 回来的那个写）",
            ));
        }
        let arguments = match root.get("arguments") {
            None | Some(Value::Null) => json!({}),
            Some(value) if value.is_object() => value.clone(),
            Some(_) => {
                return Err(FfiError::new(
                    "bad_argument",
                    "`arguments` 要是对象：工具自己的参数就是一个 JSON 对象",
                ))
            }
        };
        let transport = crate::proxy::transport();
        let started = Instant::now();
        let mut client = McpClient::connect(&server, &transport).map_err(mcp_error)?;
        let called = client.call(&tool, arguments);
        client.close();
        let body = called.map_err(mcp_error)?;
        Ok(json!({
            "server": server.id,
            "tool": tool,
            "text": body,
            "bytes": body.len(),
            "ms": started.elapsed().as_millis() as u64,
        }))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(value: Value) -> Result<McpServer, FfiError> {
        parse_server(&value)
    }

    #[test]
    fn http_spec_carries_url_and_headers() {
        let server = parse(json!({
            "id": "fs",
            "transport": "http",
            "url": "https://host/mcp",
            "headers": { "Authorization": "Bearer x" }
        }))
        .expect("认得出");
        assert_eq!(server.id, "fs");
        assert_eq!(server.transport, McpTransport::Http);
        assert_eq!(server.url, "https://host/mcp");
        assert_eq!(
            server.headers,
            vec![("Authorization".to_string(), "Bearer x".to_string())]
        );
        assert!(server.argv_prefix.is_empty());
    }

    #[test]
    fn unknown_transport_names_the_three() {
        let error =
            parse(json!({ "id": "fs", "transport": "grpc", "url": "x" })).expect_err("要报错");
        let message = error.message;
        assert!(message.contains("http") && message.contains("sse") && message.contains("stdio"));
    }

    #[test]
    fn http_without_url_says_which_field() {
        let error = parse(json!({ "id": "fs", "transport": "sse" })).expect_err("要报错");
        assert_eq!(error.kind, "bad_argument");
        assert!(error.message.contains("url"), "{}", error.message);
    }

    #[test]
    fn stdio_without_command_says_which_field() {
        let error = parse(json!({ "id": "fs", "transport": "stdio" })).expect_err("要报错");
        assert!(error.message.contains("command"), "{}", error.message);
    }

    #[test]
    fn server_id_with_double_underscore_is_refused() {
        let error = parse(json!({
            "id": "file__system",
            "transport": "http",
            "url": "https://host/mcp"
        }))
        .expect_err("要报错");
        assert!(error.message.contains("__"), "{}", error.message);
    }

    #[test]
    fn container_without_envir_names_the_five_paths() {
        let error = parse(json!({
            "id": "fs",
            "transport": "stdio",
            "command": "npx",
            "shell": "container",
            "workspace": "/ws"
        }))
        .expect_err("要报错");
        assert_eq!(error.kind, "bad_argument");
        for name in ["proot", "loader", "lib_dir", "rootfs", "tmp"] {
            assert!(error.message.contains(name), "{}", error.message);
        }
    }

    /// 容器那一档：前缀是 proot、`-w` 落在 `/workspace/<相对路径>`、环境里三件套都在。
    #[test]
    fn container_mode_prefixes_proot_and_keeps_the_guest_cwd() {
        let server = parse(json!({
            "id": "fs",
            "transport": "stdio",
            "command": "node",
            "args": ["server.js"],
            "shell": "container",
            "cwd": "mcp/fs",
            "workspace": "/data/ws",
            "envir": {
                "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
                "rootfs": "/a/rootfs", "tmp": "/a/tmp"
            }
        }))
        .expect("认得出");
        assert_eq!(
            server.argv_prefix.first().map(String::as_str),
            Some("/a/proot")
        );
        assert!(
            server
                .argv_prefix
                .iter()
                .any(|arg| arg == "/data/ws:/workspace"),
            "{:?}",
            server.argv_prefix
        );
        assert_eq!(
            server.argv_prefix.last().map(String::as_str),
            Some("/workspace/mcp/fs")
        );
        assert!(server.cwd.is_none(), "容器里 cwd 由 proot 的 -w 决定");
        assert_eq!(
            server.env.get("PROOT_LOADER").map(String::as_str),
            Some("/a/loader")
        );
        assert!(
            server.env_remove.is_empty(),
            "容器要留着 LD_LIBRARY_PATH 给 proot"
        );
    }

    #[test]
    fn system_mode_strips_the_loader_variables() {
        let server = parse(json!({
            "id": "fs",
            "transport": "stdio",
            "command": "sh",
            "env": { "A": "1" }
        }))
        .expect("认得出");
        assert_eq!(server.env.get("A").map(String::as_str), Some("1"));
        if cfg!(target_os = "android") {
            assert!(server.env_remove.iter().any(|name| name == "LD_PRELOAD"));
        } else {
            assert!(server.env_remove.is_empty(), "桌面上别动别人的 ld.so 配置");
        }
    }

    /// 两条 C ABI 的入口也要有一组"参数不对"的判据：它们不联网，只走参数检查。
    ///
    /// 为什么专门测这个：界面第一次用就会撞上这两条（`tool` 空、`arguments` 给了数组），
    /// 而这时的错误必须点名是哪一格，不是一句"调不通"。
    fn call_abi(spec: &str) -> Value {
        let cstring = std::ffi::CString::new(spec).expect("测试文本不含 NUL");
        let pointer = nmoi_mcp_call_json(cstring.as_ptr());
        assert!(!pointer.is_null(), "JSON 函数不允许返回 null");
        let text = unsafe { std::ffi::CStr::from_ptr(pointer) }
            .to_str()
            .expect("JSON 是 UTF-8")
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        serde_json::from_str(&text).expect("返回值必须是合法 JSON")
    }

    #[test]
    fn call_without_a_tool_name_says_which_field() {
        let value = call_abi(
            &json!({ "id": "fs", "transport": "http", "url": "https://host/mcp" }).to_string(),
        );
        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["kind"], "bad_argument");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap_or_default()
                .contains("tool"),
            "{value}"
        );
    }

    #[test]
    fn call_with_non_object_arguments_is_refused() {
        let value = call_abi(
            &json!({
                "id": "fs",
                "transport": "http",
                "url": "https://host/mcp",
                "tool": "read",
                "arguments": [1, 2]
            })
            .to_string(),
        );
        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["kind"], "bad_argument");
        assert!(
            value["error"]["message"]
                .as_str()
                .unwrap_or_default()
                .contains("arguments"),
            "{value}"
        );
    }

    /// `timeout_ms` 要到得了 core；不给就是默认（D509）。
    #[test]
    fn timeout_ms_reaches_the_server() {
        let given = parse(json!({
            "id": "fs", "transport": "http", "url": "https://host/mcp", "timeout_ms": 5000
        }))
        .expect("认得");
        assert_eq!(given.timeout, std::time::Duration::from_millis(5000));

        let fallback = parse(json!({
            "id": "fs", "transport": "http", "url": "https://host/mcp"
        }))
        .expect("认得");
        assert_eq!(fallback.timeout, nmoi_core::mcp::DEFAULT_TIMEOUT);
    }

    /// 一轮请求里那一份：服务器 + 工具清单（D506）。
    #[test]
    fn registrations_carry_the_server_and_its_tools() {
        let root = json!({
            "mcp": [{
                "id": "fs",
                "transport": "http",
                "url": "https://host/mcp",
                "tools": [
                    { "name": "read", "description": "读", "input_schema": { "type": "object" } },
                    { "description": "没有名字的那一条要跳过" }
                ]
            }]
        });
        let rows = registrations_of(&root).expect("认得");
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].server.id, "fs");
        assert_eq!(rows[0].tools.len(), 1);
        assert_eq!(rows[0].full_name("read"), "mcp__fs__read");
        assert_eq!(rows[0].tools[0].input_schema["type"], "object");
    }

    /// 没有 `mcp` 字段 / 空数组都等于"这一轮没有 MCP 工具"，不是错。
    #[test]
    fn a_config_without_mcp_means_no_registrations() {
        assert!(registrations_of(&json!({ "session": "s" }))
            .expect("空就是空")
            .is_empty());
        assert!(registrations_of(&json!({ "mcp": [] }))
            .expect("空数组也是空")
            .is_empty());
    }

    #[test]
    fn guest_cwd_refuses_absolute_and_dotdot() {
        let base = json!({
            "id": "fs",
            "transport": "stdio",
            "command": "node",
            "shell": "container",
            "workspace": "/ws",
            "envir": {
                "proot": "/p", "loader": "/l", "lib_dir": "/d",
                "rootfs": "/r", "tmp": "/t"
            }
        });
        let mut absolute = base.clone();
        absolute["cwd"] = json!("/etc");
        assert!(parse(absolute)
            .expect_err("要报错")
            .message
            .contains("相对"));

        let mut upward = base;
        upward["cwd"] = json!("a/../../b");
        assert!(parse(upward).expect_err("要报错").message.contains(".."));
    }
}
