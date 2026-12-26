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

/// 容器终端的启动命令行（D486）：`{ "envir": {…}, "workspace": "<宿主目录>", "guest": ["/bin/sh"] }`
/// → `{ "argv": ["<proot>", "--link2symlink", …], "env": {…} }`。
///
/// # 为什么这条要单独过 FFI
///
/// 进容器那一长串 `-b` 绑定**只能有一处**（`EnvirSpec::proot_prefix`）。界面自己拼一遍，
/// 迟早与 `WorkSpace-EnvirShell` 分叉：一边绑了 `/workspace`、另一边没绑，
/// 表现是"模型能用容器、用户进终端看不见自己的文件"——两个都对，就是不在一处。
///
/// `envir` 的形状与 `turn_run` 里那一块**完全一样**（`proot` / `loader` / `lib_dir` /
/// `rootfs` / `tmp` 必填，其余可选），所以界面那边只有一份拼法。
///
/// 缺 `envir` 时报错而不是退回系统 shell：调用方只在"容器装好了"之后才问这一条，
/// 没给就是它自己的 bug，静默降级会让用户以为自己在容器里而其实在宿主上。
#[no_mangle]
pub extern "C" fn nmoi_pty_container_argv_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let envir = crate::turn::parse_envir(&root)?.ok_or_else(|| {
            FfiError::new(
                "bad_argument",
                "缺 envir：容器终端要 proot / loader / lib_dir / rootfs / tmp 五个路径",
            )
        })?;
        let workspace = field(&root, "workspace")?;
        let mut guest: Vec<String> = root
            .get("guest")
            .and_then(Value::as_array)
            .map(|rows| {
                rows.iter()
                    .filter_map(|row| row.as_str().map(str::to_string))
                    .collect()
            })
            .unwrap_or_default();
        if guest.is_empty() {
            guest.push("/bin/sh".to_string());
        }
        let argv = envir.terminal_argv(std::path::Path::new(workspace), &guest);
        let mut env = serde_json::Map::new();
        for (key, value) in envir.proot_env() {
            env.insert(key.to_string(), Value::String(value));
        }
        Ok(json!({ "argv": argv, "env": env }))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CStr;

    /// 把 `*mut c_char` 收回来：既取值又释放。
    fn take(pointer: *mut c_char) -> Value {
        assert!(!pointer.is_null(), "JSON 函数不允许返回 null（D55）");
        let text = unsafe { CStr::from_ptr(pointer) }
            .to_str()
            .expect("JSON 是 UTF-8")
            .to_string();
        unsafe { crate::nmoi_string_free(pointer) };
        serde_json::from_str(&text).expect("返回值必须是合法 JSON")
    }

    fn with_c_str<T>(text: &str, body: impl FnOnce(*const c_char) -> T) -> T {
        let cstring = std::ffi::CString::new(text).expect("测试文本不含 NUL");
        body(cstring.as_ptr())
    }

    /// 容器终端（D486）：给了五个必填路径就能拿到一条完整命令行。
    ///
    /// 判据是**形状**，不是"能不能跑"（真机才知道）：proot 在最前、两个开关跟在后面、
    /// 结尾是程序本身、环境变量里那三样都在。拼错一个字符，真机上就是一句
    /// `proot error: execve("/bin/sh")`。
    #[test]
    fn container_argv_comes_out_whole() {
        let spec = serde_json::json!({
            "envir": {
                "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
                "rootfs": "/a/rootfs", "tmp": "/a/tmp"
            },
            "workspace": "/a/ws",
            "guest": ["/bin/sh"]
        })
        .to_string();
        let value = with_c_str(&spec, |ptr| take(nmoi_pty_container_argv_json(ptr)));
        assert_eq!(value["ok"], true, "{value}");
        let argv: Vec<String> = value["argv"]
            .as_array()
            .expect("要有 argv")
            .iter()
            .map(|row| row.as_str().unwrap_or_default().to_string())
            .collect();
        assert_eq!(argv[0], "/a/proot", "{argv:?}");
        assert_eq!(argv[1], "--link2symlink", "{argv:?}");
        assert_eq!(argv[2], "--kill-on-exit", "{argv:?}");
        assert_eq!(argv.last().map(String::as_str), Some("/bin/sh"), "{argv:?}");
        assert!(
            argv.iter().any(|arg| arg == "/a/ws:/workspace"),
            "工作区要绑到 /workspace：{argv:?}"
        );
        assert_eq!(
            value["env"]["PATH"].as_str(),
            Some("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"),
            "{value}"
        );
        assert_eq!(value["env"]["PROOT_LOADER"], "/a/loader", "{value}");
    }

    /// `guest` 缺省时补 `/bin/sh`，而且**不去猜别的程序**。
    #[test]
    fn container_argv_defaults_to_sh() {
        let spec = serde_json::json!({
            "envir": {
                "proot": "/a/proot", "loader": "/a/loader", "lib_dir": "/a/lib",
                "rootfs": "/a/rootfs", "tmp": "/a/tmp"
            },
            "workspace": "/a/ws"
        })
        .to_string();
        let value = with_c_str(&spec, |ptr| take(nmoi_pty_container_argv_json(ptr)));
        assert_eq!(value["ok"], true, "{value}");
        assert_eq!(value["argv"].as_array().unwrap().last().unwrap(), "/bin/sh");
    }

    /// 缺 `envir` 要**报错**，不许静默退回系统 shell。
    ///
    /// 静默降级的表现是"用户以为自己在容器里，`pwd` 出来是宿主的 `/data/…`"——
    /// 两个都对，就是不在一处。调用方只在装好之后才问这一条，没给就是它自己的 bug。
    #[test]
    fn container_argv_refuses_without_envir() {
        let spec = serde_json::json!({ "workspace": "/a/ws" }).to_string();
        let value = with_c_str(&spec, |ptr| take(nmoi_pty_container_argv_json(ptr)));
        assert_eq!(value["ok"], false, "{value}");
        let message = value["error"]["message"].as_str().unwrap_or_default();
        assert!(
            message.contains("envir"),
            "报错要点名缺的是 envir：{message}"
        );
    }

    /// 五个路径缺一个就点名缺的是哪个（与 `turn_run` 那一块同一个解析器）。
    #[test]
    fn container_argv_names_the_missing_path() {
        let spec = serde_json::json!({
            "envir": { "proot": "/a/proot" },
            "workspace": "/a/ws"
        })
        .to_string();
        let value = with_c_str(&spec, |ptr| take(nmoi_pty_container_argv_json(ptr)));
        assert_eq!(value["ok"], false, "{value}");
        let message = value["error"]["message"].as_str().unwrap_or_default();
        assert!(
            message.contains("envir.loader"),
            "报错要点名 envir.loader：{message}"
        );
    }
}
