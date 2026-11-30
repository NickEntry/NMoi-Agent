//! 持久 PTY 的 C ABI（D477）。
//!
//! 六个动词，形状都是"一个 JSON 文本进出"：开 / 读 / 写 / 改大小 / 关 / 还活着吗。
//!
//! # 为什么读是"给偏移、拿增量"
//!
//! 终端每秒要刷二十次。让界面每次拿全量的话，一段 `vim` 重画就是几十 KB 来回拷；
//! 而"从上次的偏移往后取"只传新到的那一段。
//!
//! 偏移由**这边**给（`next`），界面不许自己加：丢字节的时候（缓冲超上限）
//! 真实起点会跳，界面按自己算的数字去读就会错位——那种错位的表现是
//! "屏幕上偶尔出现半条乱码"，最难查。
//!
//! # 为什么字节走 base64
//!
//! 终端里什么都可能出现：半个 UTF-8 字符、`\x00`、`\x1b`。JSON 字符串装不下
//! 任意字节序列（`\u0000` 会被截断），所以这一层统一 base64。

use std::ffi::c_char;

use serde_json::{json, Value};

use crate::json::{read_str, run_json, FfiError};

fn pty_error(error: nmoi_core::pty::PtyError) -> FfiError {
    // 起不来的原因是"这台设备上没有那个程序"或者"路径不对"，那是使用者要看见的，
    // 所以 kind 用 `pty`、message 原样带出去（里面已经写清了程序名与 PATH）。
    FfiError::new("pty", error.to_string())
}

fn base64_decode(text: &str) -> Result<Vec<u8>, FfiError> {
    // 用仓库自己那一份（`nmoi_core::base64`）：它已经过一轮测试，引进一个新的 crate
    // 只为解 base64 不划算。
    nmoi_core::base64::decode(text)
        .ok_or_else(|| FfiError::new("bad_argument", "data 不是合法的 base64"))
}

fn base64_encode(bytes: &[u8]) -> String {
    nmoi_core::base64::encode(bytes)
}

fn field<'a>(value: &'a Value, name: &str) -> Result<&'a str, FfiError> {
    value
        .get(name)
        .and_then(Value::as_str)
        .ok_or_else(|| FfiError::new("bad_argument", format!("缺 {name}")))
}

/// 开一扇终端。
///
/// 入参：`{ "id": "t:1", "spec": { "cwd": …, "argv": […], "env": {…}, "cols": 40, "rows": 24 } }`
///
/// 出参：`{ "id", "pid", "cols", "rows" }`。`cols` / `rows` 是**实际用的**——
/// 传 0 会被补成 80×24，而界面要拿这个真值去算字号与网格。
#[no_mangle]
pub extern "C" fn nmoi_pty_open_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        let raw = root
            .get("spec")
            .ok_or_else(|| FfiError::new("bad_argument", "缺 spec"))?;
        let parsed: nmoi_core::pty::PtySpec = serde_json::from_value(raw.clone())
            .map_err(|error| FfiError::new("bad_argument", format!("spec 读不出来：{error}")))?;
        let cols = if parsed.cols == 0 { 80 } else { parsed.cols };
        let rows = if parsed.rows == 0 { 24 } else { parsed.rows };
        let pid = nmoi_core::pty::open(id, &parsed).map_err(pty_error)?;
        Ok(json!({ "id": id, "pid": pid, "cols": cols, "rows": rows }))
    })
}

/// 读增量：`{ "id": …, "since": 0 }` → `{ "data": "<base64>", "next": 123, "dropped": false, "closed": false }`。
///
/// `dropped = true` 表示**中间有一段没了**（缓冲超上限）。界面这时必须整屏重画，
/// 不能把这一段接在旧画面上——接上去就是错位。
#[no_mangle]
pub extern "C" fn nmoi_pty_read_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        let since = root.get("since").and_then(Value::as_u64).unwrap_or(0);
        let chunk = nmoi_core::pty::read(id, since).map_err(pty_error)?;
        Ok(json!({
            "id": id,
            "data": base64_encode(&chunk.bytes),
            "next": chunk.next,
            "dropped": chunk.dropped,
            "closed": chunk.closed,
        }))
    })
}

/// 写字节：`{ "id": …, "data": "<base64>" }` → `{ "written": 3 }`。
///
/// `written` 可能小于 `data` 的长度（主设备缓冲满）。调用方要把剩下来的再送一次。
#[no_mangle]
pub extern "C" fn nmoi_pty_write_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        let data = base64_decode(field(&root, "data")?)?;
        let written = nmoi_core::pty::write(id, &data).map_err(pty_error)?;
        Ok(json!({ "id": id, "written": written }))
    })
}

/// 改窗口大小：`{ "id": …, "cols": 40, "rows": 24 }`。
///
/// **必须调**：全屏程序靠它知道自己该按多宽排。不给的话它们按 80×24 画，
/// 而手机竖屏是四十来列，画出来右边会被切掉一条。
#[no_mangle]
pub extern "C" fn nmoi_pty_resize_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        let cols = root
            .get("cols")
            .and_then(Value::as_u64)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 cols"))? as u16;
        let rows = root
            .get("rows")
            .and_then(Value::as_u64)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 rows"))? as u16;
        nmoi_core::pty::resize(id, cols, rows).map_err(pty_error)?;
        Ok(json!({ "id": id, "cols": cols, "rows": rows }))
    })
}

/// 关掉：`{ "id": … }` → `{ "closed": true }`。**幂等**，没有这一扇也回 `ok`。
#[no_mangle]
pub extern "C" fn nmoi_pty_close_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        Ok(json!({ "id": id, "closed": nmoi_core::pty::close(id) }))
    })
}

/// 还开着吗：`{ "id": … }` → `{ "alive": false }`。
///
/// 子进程自己退出之后 `alive` 会变成 false，但缓冲里可能还有没读完的输出——
/// 所以判据不是"它活着吗"，而是"还有没有新东西"。界面两边都要看。
#[no_mangle]
pub extern "C" fn nmoi_pty_alive_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let id = field(&root, "id")?;
        Ok(json!({ "id": id, "alive": nmoi_core::pty::alive(id) }))
    })
}
