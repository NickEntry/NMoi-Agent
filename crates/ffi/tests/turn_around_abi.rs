//! 整轮编辑窗口与按角色计数的 C ABI 端到端测试（S1 剩处 / D650）。
//!
//! 钉的是信封：`nmoi_storage_load_turn_around_json` 的 `found` / `anchor` / `items`，
//! 以及 `nmoi_storage_role_counts_json` 的 `roles` 四个键。

use std::ffi::{CStr, CString};

use serde_json::{json, Value};

fn take(pointer: *mut std::os::raw::c_char) -> Value {
    assert!(!pointer.is_null(), "JSON 函数不允许返回 null（D55）");
    let text = unsafe { CStr::from_ptr(pointer) }
        .to_str()
        .expect("返回的 JSON 是 UTF-8")
        .to_string();
    unsafe { nmoi_ffi::nmoi_string_free(pointer) };
    serde_json::from_str(&text).expect("返回值必须是合法 JSON")
}

fn c(text: &str) -> CString {
    CString::new(text).expect("测试文本不含 NUL")
}

fn append(handle: u64, session: &str, role: &str, text: &str, now_ms: i64) -> String {
    let session_c = c(session);
    let role_c = c(role);
    let body = c(text);
    let appended = take(nmoi_ffi::storage::nmoi_storage_append_text_json(
        handle,
        session_c.as_ptr(),
        role_c.as_ptr(),
        body.as_ptr(),
        now_ms,
    ));
    assert_eq!(appended["ok"], Value::Bool(true), "{appended}");
    let seq = appended["seq"].as_u64().unwrap();
    format!("{session}:{seq}")
}

#[test]
fn turn_around_returns_the_whole_turn_and_reports_missing() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("app.db");
    let path_c = c(path.to_str().unwrap());
    let opened = take(nmoi_ffi::storage::nmoi_storage_open_json(path_c.as_ptr()));
    assert_eq!(opened["state"], "ready", "库没过校验：{opened}");
    let handle = opened["handle"].as_u64().unwrap();

    let title = c("整轮 ABI");
    let assistant = c("default");
    let created = take(nmoi_ffi::storage::nmoi_storage_create_conversation_json(
        handle,
        title.as_ptr(),
        assistant.as_ptr(),
    ));
    let session = created["session"].as_str().unwrap().to_string();

    // 两轮：用户 1 → 助手 1 → 用户 2 → 助手 2
    let u1 = append(handle, &session, "user", "第一问", 1_700_000_000_001);
    let a1 = append(handle, &session, "assistant", "第一答", 1_700_000_000_002);
    let u2 = append(handle, &session, "user", "第二问", 1_700_000_000_003);
    let a2 = append(handle, &session, "assistant", "第二答", 1_700_000_000_004);

    let session_c = c(&session);
    let a1_c = c(&a1);
    let around = take(nmoi_ffi::storage::nmoi_storage_load_turn_around_json(
        handle,
        session_c.as_ptr(),
        a1_c.as_ptr(),
    ));
    assert_eq!(around["found"], Value::Bool(true), "{around}");
    // `anchor` 是目标所在的**单元 id**（`u:<session>:<seq>`），不是消息 id。
    let anchor = format!("u:{a1}");
    assert_eq!(around["anchor"].as_str(), Some(anchor.as_str()));
    let items = around["items"].as_array().unwrap();
    let ids: Vec<&str> = items
        .iter()
        .map(|unit| unit["messages"][0]["id"].as_str().unwrap())
        .collect();
    assert_eq!(ids, vec![u1.as_str(), a1.as_str()], "第一轮只有这两条");

    // 目标是用户消息：只取它自己。
    let u2_c = c(&u2);
    let around = take(nmoi_ffi::storage::nmoi_storage_load_turn_around_json(
        handle,
        session_c.as_ptr(),
        u2_c.as_ptr(),
    ));
    assert_eq!(around["found"], Value::Bool(true), "{around}");
    let items = around["items"].as_array().unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0]["messages"][0]["id"].as_str(), Some(u2.as_str()));

    // 不在这个会话里的消息：found=false，不是错误。
    let missing = c(&format!("{session}:9999"));
    let around = take(nmoi_ffi::storage::nmoi_storage_load_turn_around_json(
        handle,
        session_c.as_ptr(),
        missing.as_ptr(),
    ));
    assert_eq!(around["ok"], Value::Bool(true), "{around}");
    assert_eq!(around["found"], Value::Bool(false), "{around}");

    // 按角色计数：2 用户 / 2 助手 / 4 单元。
    let counts = take(nmoi_ffi::storage::nmoi_storage_role_counts_json(
        handle,
        session_c.as_ptr(),
    ));
    assert_eq!(counts["units"], json!(4), "{counts}");
    assert_eq!(counts["messages"], json!(4), "{counts}");
    assert_eq!(counts["roles"]["user"], json!(2), "{counts}");
    assert_eq!(counts["roles"]["assistant"], json!(2), "{counts}");
    assert_eq!(counts["roles"]["tool"], json!(0), "{counts}");

    let _ = a2;
}
