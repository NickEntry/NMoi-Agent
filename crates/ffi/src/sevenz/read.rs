//! 7z 解包的 C ABI（D470）。
//!
//! 写的那一半在 [`crate::sevenz`]，读的在 `nmoi_core::sevenz::read`。这一层只做三件事：
//! 把路径变成文件句柄、把 `EntryInfo` 变成 JSON、把"解到哪儿"这件事按原子规则落地。
//!
//! # 为什么解包也走 core
//!
//! 备份导入的判据是"用户换机之后真的能用"。解包器与打包器分在两处写，就会出现
//! "我们打的包我们自己解不开"或者"别人打的包我们解错一格"——两种都只在用户手里暴露。
//!
//! # 三个动词
//!
//! - `nmoi_sevenz_list_json`：只读清单（不解压）。导入前先看包里有什么。
//! - `nmoi_sevenz_read_json`：读**一条**条目的文本（上限 1 MiB）。导入要先读 `backup.json`。
//! - `nmoi_sevenz_extract_json`：整份解到目录。中途失败时**已解出来的留着**，
//!   返回里写明解到第几条——那一半是有用的，删掉等于让用户再等一遍。

use std::ffi::c_char;

use serde_json::{json, Value};

use crate::json::{read_str, run_json, FfiError};

/// 单条文本读出来的上限。`backup.json` 是几 KB，1 MiB 是"明显不对"的那条线
/// （有人把一整个 `nmoi.db` 当文本读会撞上它，而不是把几百 MB 塞进字符串）。
const MAX_TEXT_BYTES: u64 = 1 << 20;

fn open_error(path: &str, error: impl std::fmt::Display) -> FfiError {
    FfiError::new("sevenz", format!("打不开 {path}：{error}"))
}

fn entry_json(entry: &nmoi_core::sevenz::EntryInfo) -> Value {
    json!({
        "name": entry.name,
        "is_dir": entry.is_dir,
        "size": entry.size,
    })
}

/// 读清单：`{ "src": "/…/x.7z" }` → `{ entries: [...], count, bytes }`。
///
/// `bytes` 是包文件本身的大小，`count` 是条目数（含目录）。两样都给：
/// 界面上要写"这个包里有 312 项、48 MB"，而不是只写一句"能读"。
#[no_mangle]
pub extern "C" fn nmoi_sevenz_list_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let value: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let src = value
            .get("src")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 src"))?;
        let mut file = std::fs::File::open(src).map_err(|error| open_error(src, error))?;
        let bytes = file.metadata().map(|meta| meta.len()).unwrap_or(0);
        let entries = nmoi_core::sevenz::list(&mut file)
            .map_err(|error| FfiError::new("sevenz", error.to_string()))?;
        Ok(json!({
            "src": src,
            "bytes": bytes,
            "count": entries.len(),
            "entries": entries.iter().map(entry_json).collect::<Vec<_>>(),
        }))
    })
}

/// 读一条条目的文本：`{ "src": …, "entry": "backup.json" }` → `{ name, text, bytes }`。
///
/// 找不到那一条时回 `missing`（而不是空串）：调用方据此判断"这不是本应用的备份包"。
#[no_mangle]
pub extern "C" fn nmoi_sevenz_read_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let value: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let src = value
            .get("src")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 src"))?;
        let want = value
            .get("entry")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 entry"))?;
        let mut file = std::fs::File::open(src).map_err(|error| open_error(src, error))?;
        let mut found: Option<Vec<u8>> = None;
        let mut too_big = false;
        let walked = nmoi_core::sevenz::extract(&mut file, &mut |_index, entry, reader| {
            if found.is_some() || entry.name != want {
                return Ok(());
            }
            if entry.size > MAX_TEXT_BYTES {
                // 一整个 `nmoi.db` 被当成文本读会撞上这里。回一个专门的 kind，
                // 界面就能说"这条太大，不是文本"而不是"包坏了"。
                too_big = true;
                return Err(nmoi_core::sevenz::SevenZError::Bad(format!(
                    "{} 有 {} 字节，超过单条文本上限 {MAX_TEXT_BYTES}",
                    entry.name, entry.size
                )));
            }
            let mut body = Vec::with_capacity(entry.size as usize);
            std::io::Read::read_to_end(reader, &mut body).map_err(|error| {
                nmoi_core::sevenz::SevenZError::Io(format!("读 {} 失败：{error}", entry.name))
            })?;
            found = Some(body);
            Ok(())
        });
        if let Err(error) = walked {
            let kind = if too_big { "too_big" } else { "sevenz" };
            return Err(FfiError::new(kind, error.to_string()));
        }
        let Some(body) = found else {
            return Err(FfiError::new("missing", format!("包里没有 {want}")));
        };
        let text = String::from_utf8(body)
            .map_err(|_| FfiError::new("sevenz", format!("{want} 不是 UTF-8 文本")))?;
        Ok(json!({ "name": want, "text": text, "bytes": text.len() }))
    })
}

/// 整份解到目录：`{ "src": …, "dest": "/…/dir" }` → `{ dest, count, entries }`。
///
/// 名字里的 `..` 与绝对路径由 core 拒绝（`check_name`）——包内路径解开之后就是盘上路径，
/// 这一层不重新判断一遍，判断只该有一处。
#[no_mangle]
pub extern "C" fn nmoi_sevenz_extract_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let value: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let src = value
            .get("src")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 src"))?;
        let dest = value
            .get("dest")
            .and_then(Value::as_str)
            .ok_or_else(|| FfiError::new("bad_argument", "缺 dest"))?;
        let dest = std::path::PathBuf::from(dest);
        std::fs::create_dir_all(&dest)
            .map_err(|error| FfiError::new("io", format!("建 {} 失败：{error}", dest.display())))?;
        if !dest.is_dir() {
            return Err(FfiError::new(
                "io",
                format!("{} 不是目录（同名文件占着？）", dest.display()),
            ));
        }
        // 走并行那条（D484）：它按 folder 并行，上限 8 个线程。
        // 收的是路径而不是句柄——每个线程要自己 open 一份，共享句柄上的 seek 要加锁。
        let entries = nmoi_core::sevenz::extract_file_to_path(std::path::Path::new(src), &dest)
            .map_err(|error| FfiError::new("sevenz", error.to_string()))?;
        Ok(json!({
            "dest": dest.display().to_string(),
            "count": entries.len(),
            "entries": entries.iter().map(entry_json).collect::<Vec<_>>(),
        }))
    })
}
