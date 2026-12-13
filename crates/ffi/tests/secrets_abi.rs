//! 明文凭据那一块的 C ABI 端到端测试（D553，P7.5 第 8 步）。
//!
//! storage 里已经有扫描与脱敏的测试，这里再走一遍是因为**真机上出事的地方
//! 往往不是 SQL，是信封**：块名对不对、`issues` 里有没有那一条、按块修之后
//! 再查一遍是不是干净了、撤销能不能把原文拿回来。
//!
//! 顺序照界面真实的调用：open → create_conversation → append_text →
//! 手工塞一个令牌进块里 → issues(secrets) → repair_block(secrets) →
//! issues(secrets) 再查 → undo。

use std::ffi::{CStr, CString};

use serde_json::Value;

/// 把 `*mut c_char` 收回来：取值 + 释放。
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

#[test]
fn a_plaintext_token_is_reported_and_redacted_through_c_abi() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("app.db");
    let path_c = c(path.to_str().unwrap());

    let opened = take(nmoi_ffi::storage::nmoi_storage_open_json(path_c.as_ptr()));
    assert_eq!(opened["ok"], Value::Bool(true), "open 失败：{opened}");
    assert_eq!(opened["state"], "ready", "库没过校验：{opened}");
    let handle = opened["handle"].as_u64().unwrap();

    let title = c("凭据 ABI 测试");
    let assistant = c("default");
    let created = take(nmoi_ffi::storage::nmoi_storage_create_conversation_json(
        handle,
        title.as_ptr(),
        assistant.as_ptr(),
    ));
    assert_eq!(created["ok"], Value::Bool(true), "建会话失败：{created}");
    let session = created["session"].as_str().unwrap().to_string();
    let session_c = c(&session);

    // 一条用户消息，正文里夹着一个 GitHub 令牌。
    //
    // 用 `append_text` 而不是直接写库：这条路会把正文落进 `message_parts`，
    // 而 `message_parts` 正是扫描要查的地方（`messages` 上早没有正文列了）。
    let token = "ghp_ZYXWVUTSRQPONMLKJIHGFEDCBA9876";
    let role = c("user");
    let text = c(&format!("帮我查一下，这是令牌 {token}，别弄丢了。"));
    let appended = take(nmoi_ffi::storage::nmoi_storage_append_text_json(
        handle,
        session_c.as_ptr(),
        role.as_ptr(),
        text.as_ptr(),
        1_700_000_000_000,
    ));
    assert_eq!(appended["ok"], Value::Bool(true), "追加失败：{appended}");

    // ① 只查 secrets 那一块：要报出来，而且块行说得出"可修"。
    let empty = c("");
    let only = c("secrets");
    let issues = take(nmoi_ffi::storage::nmoi_storage_issues_json(
        handle,
        only.as_ptr(),
        empty.as_ptr(),
    ));
    assert_eq!(issues["ok"], Value::Bool(true), "{issues}");
    let blocks = issues["blocks"].as_array().expect("blocks 是数组");
    assert_eq!(blocks.len(), 1, "只要了一块：{issues}");
    assert_eq!(blocks[0]["key"], Value::String("secrets".into()));
    assert_eq!(blocks[0]["label"], Value::String("明文凭据".into()));
    assert_eq!(blocks[0]["issues"], Value::from(1), "要报一条：{issues}");
    assert_eq!(blocks[0]["repairable"], Value::Bool(true));

    let listed = issues["issues"].as_array().expect("issues 是数组");
    assert_eq!(listed.len(), 1, "{issues}");
    assert_eq!(listed[0]["code"], Value::String("plaintext_secret".into()));
    assert_eq!(listed[0]["table"], Value::String("message_parts".into()));
    assert_eq!(listed[0]["severity"], Value::String("warning".into()));
    // **报告里不能出现原文**：它自己也会被导出、被截图。
    let detail = listed[0]["detail"].as_str().unwrap();
    assert!(!detail.contains(token), "报告里带了原文：{detail}");
    assert!(detail.contains("github_token"), "要说清是哪一类：{detail}");

    // ② 按块修：走的是界面那一颗按钮的路。
    let spec = c(r#"{"block":"secrets"}"#);
    let repaired = take(nmoi_ffi::storage::nmoi_storage_repair_block_json(
        handle,
        spec.as_ptr(),
    ));
    assert_eq!(repaired["ok"], Value::Bool(true), "{repaired}");
    assert_eq!(
        repaired["recovered"],
        Value::from(1),
        "要修掉一条：{repaired}"
    );

    // ③ 再查一遍：那一块干净了。
    let again = take(nmoi_ffi::storage::nmoi_storage_issues_json(
        handle,
        only.as_ptr(),
        empty.as_ptr(),
    ));
    assert_eq!(
        again["blocks"][0]["issues"],
        Value::from(0),
        "修完还报：{again}"
    );

    // ④ 消息还在、其余文字没被改掉。
    let units = take(nmoi_ffi::storage::nmoi_storage_load_units_json(
        handle,
        session_c.as_ptr(),
        80,
    ));
    assert_eq!(units["ok"], Value::Bool(true), "{units}");
    let dumped = units.to_string();
    assert!(!dumped.contains(token), "令牌必须没了：{dumped}");
    assert!(dumped.contains("[REDACTED:github_token]"), "{dumped}");
    assert!(
        dumped.contains("帮我查一下") && dumped.contains("别弄丢了"),
        "同一行里别的字一个不动：{dumped}"
    );

    // 撤销这一层**没有 C ABI 入口**（`heal::undo_last` 只被 storage 自己的测试用），
    // 所以这里到"按块修完、再查干净"为止。撤销那条路由
    // `crates/storage/src/lib.rs` 的 `plaintext_secrets_are_found_and_redacted_in_place` 钉着
    // ——它在同一份隔离区上验过"原文拿得回来"。

    take(nmoi_ffi::storage::nmoi_storage_close_json(handle));
}
