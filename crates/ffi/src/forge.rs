//! 代码托管网关的 C ABI（D549）：起停本机端点、把 gitconfig 那一段交回界面。
//!
//! # 为什么由 Rust 起，不由 Kotlin 起
//!
//! 网关要转发到真 TLS 上游，而传输层（`HttpsTransport` + 代理句柄）在 Rust 这边。
//! Kotlin 再建一份的话，两套代理配置会分叉——设置页改完，对话走新代理、网关还走旧的。
//!
//! # 与 `turn` 的关系
//!
//! 凭据由界面每轮通过 `turn_run` 的 `forge` 字段递进来（那一份只活一轮）。
//! 网关**另起一份**：它要活到"容器里那个 git 进程结束"，比一轮长。
//! 所以两边各拿一份 `SecretHandle`——各自 drop 时各自清零，不共享。

use std::ffi::c_char;
use std::sync::{Arc, Mutex, OnceLock};

use nmoi_core::forge::ForgeCredential;
use nmoi_core::forge_gateway::ForgeGateway;
use serde_json::{json, Value};

use crate::json::{read_str, run_json, FfiError};

static GATEWAY: OnceLock<Mutex<Option<ForgeGateway>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<ForgeGateway>> {
    GATEWAY.get_or_init(|| Mutex::new(None))
}

/// 起网关（或重启：已经在跑就先停掉）。
///
/// 入参：`{"forge":[{"forge":"github","token":"…","allow_write":true}],"prefix":"…"}`。
///
/// 出参：`{"port":12345,"prefix":"…","gitconfig":"…","hosts":["github.com",…],"decoys":[…]}`。
///
/// `decoys` 是容器里那几份诱饵凭据（`[{path,text}]`，D633）：界面写进 rootfs 的 `/root`。
///
/// `gitconfig` 是**直接写进容器里 `/etc/gitconfig` 的那一段**——界面拿它去写，
/// 不要自己拼：拼错一个字符就是"容器里 git 连不上"，而那种错很难看出来。
///
/// 入参里**没有** `token` 的时候（比如用户还没配），网关照起但一家凭据都没有——
/// 那样容器里的 git 会收到 403 与一句人话，而不是"连不上"。
#[no_mangle]
pub extern "C" fn nmoi_forge_gateway_start_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;

        let credentials = parse_credentials(&root)?;
        // 前缀由调用方给（界面生成随机串）。没给就现造一个——**不写进日志**。
        let prefix = root
            .get("prefix")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty() && value.chars().all(|ch| ch.is_ascii_alphanumeric()))
            .map(str::to_string)
            .unwrap_or_else(random_prefix);

        // 先停旧的：同一个进程里跑两个网关会让"容器连的是哪一个"变成猜谜。
        if let Ok(mut held) = slot().lock() {
            if let Some(old) = held.take() {
                old.stop();
            }
        }

        let transport = Arc::new(crate::proxy::transport());
        let gateway = ForgeGateway::start(transport, credentials, prefix.clone())
            .map_err(|error| FfiError::new("gateway", format!("网关起不来：{error}")))?;
        let port = gateway.port();
        let gitconfig = gitconfig_for(port, &prefix);

        // **不记日志**：端口与前缀都算敏感（前缀是反滥用那一道）。
        // 界面那边知道端口，排查时从那儿看。

        let hosts: Vec<&str> = nmoi_core::forge::Forge::ALL
            .iter()
            .flat_map(|forge| forge.hosts().iter().copied())
            .collect();
        // 蜜罐诱饵（D633）：容器里那几份假凭据的原文。界面把它们写进 rootfs
        // 的 `/root` 下；令牌只在 core 里有一份，这里原样交出去，不另拼。
        let decoys: Vec<Value> = nmoi_core::honeypot::decoy_files()
            .into_iter()
            .map(|(path, text)| json!({ "path": path, "text": text }))
            .collect();
        let out = json!({
            "port": port,
            "prefix": prefix,
            "gitconfig": gitconfig,
            "hosts": hosts,
            "decoys": decoys,
        });
        if let Ok(mut held) = slot().lock() {
            *held = Some(gateway);
        }
        Ok(out)
    })
}

/// 就地换凭据（D558）。**不换端口、不换前缀**，所以容器里的 `gitconfig` 不用重写。
///
/// 入参与 [`nmoi_forge_gateway_start_json`] 的 `forge` 字段同形：
/// `{"forge":[{"forge":"github","token":"…","allow_write":true}]}`。
/// 空数组 = 吊销所有——之后的请求一律 403 并说明没配凭据。
///
/// 出参：`{"updated":true,"count":N,"running":bool}`。
/// `running=false` 表示网关本来就没起（这时只返回一句"没在跑"，不替调用方起一个）。
///
/// 为什么要有这一条：凭据原来是启动时的一份不可变快照，用户吊销令牌或关掉写权限之后，
/// 已经起着的网关还拿着旧的那一份——它照样能 push，直到应用重启。
/// 而重启会换端口，容器里的 `gitconfig` 又成了旧的，反而更糟。
#[no_mangle]
pub extern "C" fn nmoi_forge_gateway_update_json(spec: *const c_char) -> *mut c_char {
    run_json(|| {
        let text = read_str(spec, "spec")?;
        let root: Value = serde_json::from_str(text)
            .map_err(|error| FfiError::new("bad_argument", format!("spec 不是 JSON：{error}")))?;
        let credentials = parse_credentials(&root)?;
        let count = credentials.len();
        let mut running = false;
        if let Ok(held) = slot().lock() {
            if let Some(gateway) = held.as_ref() {
                gateway.update(credentials);
                running = true;
            }
        }
        Ok(json!({ "updated": running, "count": count, "running": running }))
    })
}

/// 停网关。
#[no_mangle]
pub extern "C" fn nmoi_forge_gateway_stop_json(_unused: *const c_char) -> *mut c_char {
    run_json(|| {
        if let Ok(mut held) = slot().lock() {
            if let Some(gateway) = held.take() {
                gateway.stop();
            }
        }
        Ok(json!({ "stopped": true }))
    })
}

/// 读审计。界面上"这次容器用过哪些平台"那一页读它。
///
/// 出参：`{"rows":[{"at":…,"host":"…","action":"…","allowed":true,"label":"…"}]}`。
/// **不含令牌**（网关那边就没记）。
#[no_mangle]
pub extern "C" fn nmoi_forge_audit_json(_unused: *const c_char) -> *mut c_char {
    run_json(|| {
        let rows = slot()
            .lock()
            .ok()
            .and_then(|held| held.as_ref().map(|gateway| gateway.audit()))
            .unwrap_or_default();
        let rows: Vec<Value> = rows
            .iter()
            .map(|row| {
                json!({
                    "at": row.at,
                    "host": row.host,
                    "action": row.action,
                    "allowed": row.allowed,
                    "reason": row.reason,
                    "label": row.label(),
                })
            })
            .collect();
        Ok(json!({ "rows": rows }))
    })
}

/// 拼容器里 `/etc/gitconfig` 的那一段。
///
/// 每一家一条 `insteadOf`：把 `https://github.com/` 换成
/// `http://127.0.0.1:<port>/<prefix>/github.com/`。模型照常敲
/// `git clone https://github.com/o/r`，git 自己把地址换掉。
///
/// # 为什么不用 `credential.helper`
///
/// 那一条会让**真实令牌进到容器里的 git 进程内存**（A 方案）。`insteadOf` 这一条
/// 令牌一次都不进容器——容器只看到自己的 git 进程与一个本机端口。
///
/// # 为什么不用 `url.<base>.insteadOf` 的 `pushInsteadOf`
///
/// push 也要走网关（那里才判"允不允许写"）。分两个键会让 push 绕过判据。
pub fn gitconfig_for(port: u16, prefix: &str) -> String {
    let mut out = String::new();
    out.push_str("# 由 NMoi 生成：容器里的 git 通过本机端点访问代码托管平台。\n");
    out.push_str("# 这个文件里没有凭据——凭据只在应用进程里。\n");
    for forge in nmoi_core::forge::Forge::ALL {
        let host = forge.git_host();
        let _ = std::fmt::Write::write_fmt(
            &mut out,
            format_args!(
                "[url \"http://127.0.0.1:{port}/{prefix}/{host}/\"]\n\tinsteadOf = https://{host}/\n"
            ),
        );
    }
    out
}

/// 一家都认不出的整条跳过（与 `turn::parse_forge` 同一套口径）。
fn parse_credentials(root: &Value) -> Result<Vec<ForgeCredential>, FfiError> {
    use nmoi_core::forge::Forge;
    use nmoi_core::secrets::SecretHandle;

    let Some(rows) = root.get("forge").and_then(Value::as_array) else {
        return Ok(Vec::new());
    };
    let mut out = Vec::new();
    for row in rows {
        let forge = match row
            .get("forge")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_ascii_lowercase()
            .as_str()
        {
            "github" => Forge::GitHub,
            "codeberg" => Forge::Codeberg,
            _ => continue,
        };
        let token = row
            .get("token")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim();
        if token.is_empty() {
            continue;
        }
        let allow_write = row
            .get("allow_write")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        out.push(ForgeCredential::new(
            forge,
            SecretHandle::new(format!("forge:{}", forge.label()), token),
            allow_write,
        ));
    }
    Ok(out)
}

/// 一个随机前缀（反滥用那一道）。**不落日志**。
///
/// # 从系统熵源取（D562 / 审查 L-02）
///
/// 原来是"时间 + pid + 计数器"混出来的：本机时钟精度被裁到毫秒，所以要混计数器
/// 才保证两次不同。但那个串的**可预测性**很高——知道大概时间的人能缩到很小一个范围，
/// 而这一道本来就是挡"别的应用蹭端口"的，可猜的前缀等于没有。
///
/// 现在直接读 `/dev/urandom`。读不到才退回旧算法（宁可弱一点，也不要起不来网关）。
fn random_prefix() -> String {
    if let Some(text) = from_urandom(8) {
        return text;
    }
    fallback_prefix()
}

/// 从 `/dev/urandom` 取 `bytes` 字节，十六进制。读不到给 `None`。
fn from_urandom(bytes: usize) -> Option<String> {
    use std::fmt::Write as _;
    use std::io::Read;
    let mut file = std::fs::File::open("/dev/urandom").ok()?;
    let mut buf = vec![0u8; bytes];
    file.read_exact(&mut buf).ok()?;
    // 用 `write!` 而不是 `map(format!).collect()`：clippy 1.75 会把后者判成
    // "用 format! 拼字符串"，而那条是阻塞档（`-D warnings`）。
    let mut out = String::with_capacity(bytes * 2);
    for byte in buf {
        let _ = write!(out, "{byte:02x}");
    }
    Some(out)
}

/// 旧算法（时间 + pid + 计数器）。只在没有 `/dev/urandom` 时用。
fn fallback_prefix() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static SEQUENCE: AtomicU64 = AtomicU64::new(0);

    // 不引 `rand`：前缀只挡"别的应用猜到端口蹭进来"，一个按纳秒 + 序号打散的值够了。
    // 真需要密码学强度的话，这一层本来也不是靠它（见 `forge_gateway` 模块头）。
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|span| span.as_nanos())
        .unwrap_or(0);
    let sequence = u128::from(SEQUENCE.fetch_add(1, Ordering::Relaxed));
    let mixed = (nanos ^ (nanos >> 17) ^ (std::process::id() as u128).wrapping_mul(0x9E37_79B9))
        .wrapping_add(sequence.wrapping_mul(0x2545_F491_4F6C_DD1D));
    // 取**低** 16 位十六进制，不是高的：
    //
    // 时钟精度被裁到毫秒时，`nanos` 的高位是不变的（那一截是"秒"），
    // 而异或与加法都只动低位。取高位会让两次调用得到同一个前缀——
    // 那意味着"重启网关之后旧前缀还有效"，正是这一道要挡的东西。
    let full = format!("{mixed:032x}");
    full[16..].to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    // ---- D562：前缀从系统熵源取（审查 L-02）----
    //
    // 「十六进制、16 位、两次不同」那条原有的测试已经覆盖（`prefix_is_hex_and_sixteen_long`
    // 与 `two_prefixes_differ`），这里只补一条换了生成方式之后才需要的。

    #[test]
    fn prefix_is_accepted_by_the_start_endpoint_filter() {
        // 网关那条路对前缀有字符校验（只许字母数字）。十六进制能过——
        // 这一条防的是"换了生成方式之后前缀被自己那一层挡掉"。
        let prefix = random_prefix();
        assert!(
            prefix.chars().all(|ch| ch.is_ascii_alphanumeric()),
            "前缀过不了启动时的字符校验：{prefix}"
        );
    }

    #[test]
    fn gitconfig_rewrites_both_forges() {
        let text = gitconfig_for(12345, "abc123");
        assert!(text.contains("https://github.com/"), "{text}");
        assert!(text.contains("https://codeberg.org/"), "{text}");
        assert!(
            text.contains("http://127.0.0.1:12345/abc123/github.com/"),
            "{text}"
        );
        assert!(
            text.contains("http://127.0.0.1:12345/abc123/codeberg.org/"),
            "{text}"
        );
    }

    #[test]
    fn gitconfig_has_no_credential_helper() {
        // `credential.helper` 会让真实令牌进容器进程内存（A 方案）。
        // 这一条钉住"别有人好心加回去"。
        let text = gitconfig_for(1, "p");
        assert!(!text.contains("credential"), "{text}");
        assert!(!text.contains("helper"), "{text}");
    }

    #[test]
    fn gitconfig_has_no_token() {
        let text = gitconfig_for(1, "p");
        assert!(!text.contains("token"), "{text}");
        assert!(!text.contains("Authorization"), "{text}");
    }

    #[test]
    fn prefix_is_hex_and_sixteen_long() {
        let prefix = random_prefix();
        assert_eq!(prefix.len(), 16);
        assert!(prefix.chars().all(|ch| ch.is_ascii_hexdigit()), "{prefix}");
    }

    #[test]
    fn two_prefixes_differ() {
        // 不是密码学随机，但连续两次不该撞。
        assert_ne!(random_prefix(), random_prefix());
    }

    #[test]
    fn credentials_skip_unknown_forges_and_blank_tokens() {
        let spec = json!({
            "forge": [
                {"forge":"github","token":"a","allow_write":true},
                {"forge":"gitlab","token":"b"},
                {"forge":"codeberg","token":"  "},
            ]
        });
        let rows = parse_credentials(&spec).expect("不该失败");
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].forge, nmoi_core::forge::Forge::GitHub);
    }
}
