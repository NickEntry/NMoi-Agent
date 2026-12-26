//! 同步面的 C ABI（D617）：拉日志、播种、接管、开关、状态。
//!
//! 五条入口，全部走存储句柄（`with_storage`）：
//!
//! - `nmoi_sync_pull_json(handle, dir)`：读别的设备的日志、应用、返回一份账；
//! - `nmoi_sync_export_json(handle, dir)`：把还没导过的会话整份导进日志；
//! - `nmoi_sync_handover_json(handle, session, to, dir)`：把这条会话的写权交给另一台设备
//!   （写进日志 + 本地也应用，不然本机看到的还是旧 owner）；
//! - `nmoi_sync_set_json(handle, config)`：`{"dir": "…"|null, "on": true|false}`；
//! - `nmoi_sync_status_json(handle)`：`{on, dir, exported, conversations}`。
//!
//! 共享目录由界面选（SAF 树 → 真实路径），这里只认路径。

use std::ffi::c_char;
use std::path::PathBuf;

use serde_json::{json, Value};

use crate::handles::with_storage;
use crate::json::{read_str, run_json, FfiError};

fn storage_error(error: impl std::fmt::Display) -> FfiError {
    FfiError::new("storage", error.to_string())
}

fn parse_session(text: &str) -> Result<nmoi_core::ids::SessionId, FfiError> {
    text.parse::<nmoi_core::ids::SessionId>()
        .map_err(|error| FfiError::new("id", format!("会话 id 不合法：{error}")))
}

/// 读别的设备的日志并应用。`dir` 是共享目录（不存在就当没有对端，返回全零的账）。
#[no_mangle]
pub extern "C" fn nmoi_sync_pull_json(handle: u64, dir: *const c_char) -> *mut c_char {
    run_json(|| {
        let dir_text = read_str(dir, "dir")?;
        let dir = PathBuf::from(dir_text);
        with_storage(handle, |storage| {
            let report = storage.sync_pull(&dir).map_err(storage_error)?;
            Ok(json!({
                "files": report.files,
                "lines": report.lines,
                "applied": report.applied,
                "duplicates": report.duplicates,
                "skipped": report.skipped,
                "bad": report.bad,
                "partial": report.partial,
                "notes": report.notes,
            }))
        })
    })
}

/// 把还没导过的会话整份导进日志。返回导了几条。
#[no_mangle]
pub extern "C" fn nmoi_sync_export_json(handle: u64, dir: *const c_char) -> *mut c_char {
    run_json(|| {
        let dir_text = read_str(dir, "dir")?;
        let dir = PathBuf::from(dir_text);
        with_storage(handle, |storage| {
            let exported = storage.sync_export_all(&dir).map_err(storage_error)?;
            Ok(json!({ "exported": exported }))
        })
    })
}

/// 接管：把 `session` 的写权交给 `to`（设备 id）。
///
/// 三件事一起做：生成 op → 追加进日志 → 本地也应用一遍（改 `device_origin`）。
/// 少最后一步的话，本机看到的 owner 还是自己，界面上不会变成"已交给对方"。
#[no_mangle]
pub extern "C" fn nmoi_sync_handover_json(
    handle: u64,
    session: *const c_char,
    to: *const c_char,
    dir: *const c_char,
) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let to_text = read_str(to, "to")?;
        let dir_text = read_str(dir, "dir")?;
        let session_id = parse_session(session_text)?;
        let dir = PathBuf::from(dir_text);
        with_storage(handle, |storage| {
            let op = storage
                .sync_handover_op(session_id, to_text)
                .map_err(storage_error)?;
            let line = op.line();
            nmoi_storage::sync::append_ops(&dir, storage.device_id(), &[op])
                .map_err(storage_error)?;
            let applied = storage.sync_apply_line(&line).map_err(storage_error)?;
            Ok(json!({
                "applied": match applied {
                    nmoi_storage::sync::Applied::New => "new",
                    nmoi_storage::sync::Applied::Duplicate => "duplicate",
                    nmoi_storage::sync::Applied::Skipped(_) => "skipped",
                },
                "owner": to_text,
            }))
        })
    })
}

/// 开/关同步。`config` 是 `{"dir": "…"|null, "on": true|false}`。
///
/// `dir` 给 null 就是"不写日志"（关掉之后新写的消息不再进日志，但库里已有的不动）。
#[no_mangle]
pub extern "C" fn nmoi_sync_set_json(handle: u64, config: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(config, "config")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_json", format!("配置不是合法 JSON: {error}")))?;
        let dir = root
            .get("dir")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|dir| !dir.is_empty())
            .map(PathBuf::from);
        let on = root.get("on").and_then(Value::as_bool).unwrap_or(false);
        with_storage(handle, |storage| {
            storage.set_sync_dir(dir.clone());
            storage.set_sync_on(on && dir.is_some());
            Ok(json!({
                "on": storage.sync_on(),
                "dir": storage.sync_dir().map(|path| path.display().to_string()),
            }))
        })
    })
}

/// 这条会话归谁写（D618）：`{owner, me, sync_on, writable}`。
///
/// `owner` 给空串（不是 null）：Kotlin 的 `JSONObject.optString` 对 JSON null 会回 "null"，
/// 那串字会被当成一个设备 id 画到界面上。
#[no_mangle]
pub extern "C" fn nmoi_sync_session_json(handle: u64, session: *const c_char) -> *mut c_char {
    run_json(|| {
        let session_text = read_str(session, "session")?;
        let session_id = parse_session(session_text)?;
        with_storage(handle, |storage| {
            let owner = storage
                .conversation_owner(session_id)
                .map_err(storage_error)?
                .unwrap_or_default();
            let me = storage.device_id().to_string();
            let writable = !storage.sync_on() || owner == me;
            Ok(json!({
                "owner": owner,
                "me": me,
                "sync_on": storage.sync_on(),
                "writable": writable,
            }))
        })
    })
}

/// 同步页要的那几个数。
#[no_mangle]
pub extern "C" fn nmoi_sync_status_json(handle: u64) -> *mut c_char {
    run_json(|| {
        with_storage(handle, |storage| {
            let (exported, total) = storage.sync_summary().map_err(storage_error)?;
            Ok(json!({
                "on": storage.sync_on(),
                "dir": storage.sync_dir().map(|path| path.display().to_string()),
                "exported": exported,
                "conversations": total,
                "device": storage.device_id(),
            }))
        })
    })
}

/// 清共享目录里没人引用的 blob（D623）：回 `{kept, removed, bytes}`。
#[no_mangle]
pub extern "C" fn nmoi_sync_sweep_json(handle: u64, dir: *const c_char) -> *mut c_char {
    run_json(|| {
        let dir_text = read_str(dir, "dir")?;
        let dir = PathBuf::from(dir_text);
        with_storage(handle, |storage| {
            let report = storage.sync_sweep_blobs(&dir).map_err(storage_error)?;
            Ok(json!({
                "kept": report.kept,
                "removed": report.removed,
                "bytes": report.bytes,
            }))
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    fn call(pointer: *mut c_char) -> Value {
        let text = unsafe { std::ffi::CStr::from_ptr(pointer) }
            .to_str()
            .unwrap()
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        serde_json::from_str(&text).unwrap()
    }

    fn open_storage(dir: &std::path::Path) -> u64 {
        let path = dir.join("test.db");
        let text = CString::new(path.to_str().unwrap()).unwrap();
        let opened = call(crate::storage::nmoi_storage_open_json(text.as_ptr()));
        assert_eq!(opened["ok"], json!(true), "{opened}");
        opened["handle"].as_u64().expect("handle")
    }

    #[test]
    fn set_status_pull_and_export_round_trip() {
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let shared = tempfile::tempdir().unwrap();
        let handle_a = open_storage(dir_a.path());
        let handle_b = open_storage(dir_b.path());

        let config = CString::new(
            json!({"dir": shared.path().display().to_string(), "on": true}).to_string(),
        )
        .unwrap();
        let set = call(nmoi_sync_set_json(handle_a, config.as_ptr()));
        assert_eq!(set["ok"], json!(true), "{set}");
        assert_eq!(set["on"], json!(true));

        let status = call(nmoi_sync_status_json(handle_a));
        assert_eq!(status["on"], json!(true));
        assert_eq!(status["conversations"], json!(0));

        // 建一条会话 + 发一句（走存储自己的接口，钩子会写日志）
        let session = {
            let title = CString::new("同步页").unwrap();
            let assistant = CString::new("default").unwrap();
            let created = call(crate::storage::nmoi_storage_create_conversation_json(
                handle_a,
                title.as_ptr(),
                assistant.as_ptr(),
            ));
            assert_eq!(created["ok"], json!(true), "{created}");
            created["session"].as_str().unwrap().to_string()
        };
        let _ = session;

        let dir_c = CString::new(shared.path().display().to_string()).unwrap();
        let pulled = call(nmoi_sync_pull_json(handle_b, dir_c.as_ptr()));
        assert_eq!(pulled["ok"], json!(true), "{pulled}");

        let exported = call(nmoi_sync_export_json(handle_a, dir_c.as_ptr()));
        assert_eq!(exported["ok"], json!(true), "{exported}");

        let after = call(nmoi_sync_status_json(handle_a));
        assert_eq!(after["exported"], json!(1), "{after}");
    }
}
