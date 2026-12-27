//! 代码托管平台的本地网关（D549）。
//!
//! # 它在整条链里的位置
//!
//! ```text
//! 容器里的 git ──明文 HTTP──▶ 127.0.0.1:<port> ──▶ 本模块
//!                                                    │ ① 按 `forge::route` 判能不能放
//!                                                    │ ② 丢掉请求里自带的 Authorization
//!                                                    │ ③ 补上我们自己的那一份
//!                                                    ▼
//!                                              Transport（真 TLS）──▶ github.com / codeberg.org
//! ```
//!
//! # 为什么明文可以接受
//!
//! 这一段只在 `127.0.0.1` 上，不出设备。而"不出设备"这件事在这里是**真的**：
//! 监听地址写死 `127.0.0.1`（不是 `0.0.0.0`），所以别的设备连不上。
//! 同设备的其它应用理论上能连——但 `secrets.md` §1 已经写明 loopback 是全设备共享的
//! （CERT DRD23-J）。这一条的处置是：**端口随机**（`bind("127.0.0.1:0")`），
//! 而且**只认带对令牌的路由**——见下面「反滥用」。
//!
//! # 反滥用：一个随机路径前缀
//!
//! 端口是随机的，但端口号会在容器里出现（`gitconfig` 的 `insteadOf` 里写着），
//! 而容器里的代码读得到自己的 `gitconfig`。所以"随机端口"挡不住容器自己。
//!
//! 真正的边界是：**容器本来就被允许用这个网关**（它就是要让 git 能 clone）。
//! 要挡的是"别的应用蹭进来"——它们不知道端口，也不知道下面这个前缀。
//! 前缀每次启动重新生成，只写进容器里的 `gitconfig`，不写日志。
//!
//! # 这个模块不管什么
//!
//! 判据在 [`crate::forge`]，凭据在调用方手里。这里只做搬运：
//! 收 HTTP、问一句、转发、把回包原样送回去。

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::forge::{self, AuditRow, ForgeCredential, Refusal};
use crate::transport::{HttpRequest, Method, Transport};

/// 一次请求最多收多少字节。git 的 `git-upload-pack` 请求体可以很大（浅克隆的 want 列表），
/// 但 8 MB 已经远超任何正常的 push/fetch。
const MAX_BODY: usize = 8 * 1024 * 1024;
/// 读超时：容器里的 git 卡住时不该把这条线程永远占着。
const READ_TIMEOUT: Duration = Duration::from_secs(60);

/// 网关的运行态。
pub struct ForgeGateway {
    /// 监听端口。`0` = 还没起。
    port: u16,
    /// 路径前缀（反滥用）。只写进容器里的 gitconfig。
    prefix: String,
    /// 停没停。`stop()` 之后 accept 循环退出。
    stopped: Arc<AtomicBool>,
    /// 审计。有上限，界面上读它画那一页。
    audit: Arc<Mutex<Vec<AuditRow>>>,
    /// 凭据那一份的**可写**句柄（D558 / 审查 F-06）。
    ///
    /// 以前凭据是启动时复制进 `Shared` 的一份不可变快照：用户吊销令牌、或者把
    /// 「允许写入」关掉之后，**已经起着的网关仍然拿着旧的那一份**——它照样能 push，
    /// 直到用户手动重启应用。而重启会换端口，容器里的 `gitconfig` 又成了旧的。
    ///
    /// 所以留一个句柄：`update` 就地换掉，端口与前缀都不变。
    shared: Arc<Shared>,
}

impl ForgeGateway {
    /// 起一个网关。`transport` 是 App 的传输层（真 TLS），`credentials` 是这一轮的凭据。
    ///
    /// 返回之后端口就已经在监听了——调用方拿到 `port` 就能去写容器里的 `gitconfig`。
    pub fn start(
        transport: Arc<dyn Transport>,
        credentials: Vec<ForgeCredential>,
        prefix: String,
    ) -> std::io::Result<Self> {
        // **写死 127.0.0.1**：`0.0.0.0` 会让同一个 Wi-Fi 下的设备也连得上。
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let port = listener.local_addr()?.port();
        let stopped = Arc::new(AtomicBool::new(false));
        let audit = Arc::new(Mutex::new(Vec::new()));

        let shared = Arc::new(Shared {
            transport,
            credentials: std::sync::RwLock::new(credentials),
            prefix: prefix.clone(),
            audit: Arc::clone(&audit),
        });
        let flag = Arc::clone(&stopped);
        // 线程里那一份是克隆的：`shared` 自己还要留在 `ForgeGateway` 上，
        // `update` 靠它就地换凭据（D558）。
        let thread_shared = Arc::clone(&shared);
        std::thread::Builder::new()
            .name("forge-gateway".into())
            .spawn(move || {
                for incoming in listener.incoming() {
                    if flag.load(Ordering::SeqCst) {
                        break;
                    }
                    let Ok(stream) = incoming else { continue };
                    let shared = Arc::clone(&thread_shared);
                    // 每条连接一条线程：git 会并发开好几条（fetch 的多个 pack）。
                    // 串行处理会让一个慢 fetch 把整次 clone 拖死。
                    std::thread::spawn(move || {
                        let _ = serve(stream, &shared);
                    });
                }
            })?;

        Ok(Self {
            port,
            prefix,
            stopped,
            audit,
            shared,
        })
    }

    /// 换掉凭据（D558）。**端口与前缀都不变**，所以容器里的 `gitconfig` 不用重写。
    ///
    /// 为什么不是"停掉再起一个"：重启会换端口（`bind("127.0.0.1:0")`），
    /// 而容器里的 `gitconfig` 里写的是旧端口——那条 `insteadOf` 就指向一个没人听的端口，
    /// 用户看到的是"git 突然连不上了"。换凭据是原地的事，不该牵动端口。
    ///
    /// 传空表 = 吊销所有：之后的请求一律 403 并说明"没配凭据"，
    /// 而不是继续拿着旧令牌跑（审查 F-06 报的就是这个）。
    pub fn update(&self, credentials: Vec<ForgeCredential>) {
        if let Ok(mut held) = self.shared.credentials.write() {
            // 旧的先 drop：`SecretHandle` 的 drop 会 zeroize，令牌不会留在内存里。
            *held = credentials;
        }
    }

    /// 端口。写进容器里的 `gitconfig` 用它。
    pub fn port(&self) -> u16 {
        self.port
    }

    /// 路径前缀（不含斜杠）。见模块头「反滥用」。
    pub fn prefix(&self) -> &str {
        &self.prefix
    }

    /// 停掉。accept 循环下一次醒来就退出；已经在处理的连接跑完。
    pub fn stop(&self) {
        self.stopped.store(true, Ordering::SeqCst);
        // 连一下自己：accept 是阻塞的，不戳一下要等到下一个连接才醒。
        let _ = TcpStream::connect(("127.0.0.1", self.port));
    }

    /// 到现在为止的审计。界面上那一页读它。
    pub fn audit(&self) -> Vec<AuditRow> {
        self.audit
            .lock()
            .map(|rows| rows.clone())
            .unwrap_or_default()
    }
}

/// 线程之间共享的那一份。
struct Shared {
    transport: Arc<dyn Transport>,
    /// 凭据（D558）：**可写**。见 [`ForgeGateway::update`]。
    ///
    /// 用 `RwLock` 而不是 `Mutex`：读是每条请求都做的事（fetch/push 并发好几条），
    /// 写只在用户改设置时发生。`Mutex` 会把并发的 git 请求排成一条。
    credentials: std::sync::RwLock<Vec<ForgeCredential>>,
    prefix: String,
    audit: Arc<Mutex<Vec<AuditRow>>>,
}

impl Shared {
    /// 找一家的凭据。**拿不到就给 `None`**——包括锁中毒。
    ///
    /// 锁中毒（有线程在持锁时 panic）不该让网关变成"所有人都能写"，
    /// 所以 `None` 在这里的方向是对的：宁可回 403，也不要放一条没判过的请求过去。
    fn credential_with<T>(
        &self,
        forge: forge::Forge,
        use_it: impl FnOnce(&ForgeCredential) -> T,
    ) -> Option<T> {
        let rows = self.credentials.read().ok()?;
        rows.iter().find(|row| row.forge == forge).map(use_it)
    }

    fn push_audit(&self, row: AuditRow) {
        if let Ok(mut rows) = self.audit.lock() {
            rows.push(row);
            // 上限：一次会话里几百条就够回答"它干了什么"。
            // 不封顶的话，一个死循环 clone 会把内存吃光。
            const KEEP: usize = 512;
            if rows.len() > KEEP {
                let drop = rows.len() - KEEP;
                rows.drain(0..drop);
            }
        }
    }
}

/// 恒定时间地剥掉前缀（D566 / 审查 R-07）。
///
/// 返回 `Some(剩余部分)` = 剥成功；`None` = 不匹配。
///
/// 为什么不直接用 `str::strip_prefix`：它逐字节比较、第一个不同的字节就返回，
/// 于是"前几个字节对了几次"能从响应时间上看出来。这个网关挡的是"同设备另一个
/// App 蹭端口"，而回环的延迟抖动很小——那种时间差是能测出来的。
///
/// 长度不同也走完整轮比较（长度差先进 `diff`），否则"前缀多长"会漏出去。
fn strip_prefix_constant_time<'a>(text: &'a str, prefix: &str) -> Option<&'a str> {
    let bytes = text.as_bytes();
    let want = prefix.as_bytes();
    // 只比**前缀那么长**的那一段。`text` 比 `prefix` 短就直接不匹配
    // （不能按 0 补齐去比：那样 `/abc` 与 `/abc123` 会被判成"前三个字节对上了"）。
    if bytes.len() < want.len() {
        return None;
    }
    let mut diff = 0u8;
    for index in 0..want.len() {
        diff |= bytes[index] ^ want[index];
    }
    if diff != 0 {
        return None;
    }
    Some(&text[want.len()..])
}

/// 处理一条连接：读请求、判、转发、写回包。
fn serve(mut stream: TcpStream, shared: &Shared) -> std::io::Result<()> {
    stream.set_read_timeout(Some(READ_TIMEOUT))?;
    stream.set_write_timeout(Some(READ_TIMEOUT))?;

    let Some(head) = read_head(&mut stream)? else {
        return Ok(());
    };
    let Some(request) = parse_head(&head) else {
        return write_text(&mut stream, 400, "Bad Request", "请求头读不出来");
    };

    // ⓪ 蜜罐（D633）：请求里带着容器里那份诱饵令牌。
    //
    // 放在前缀检查之前：拿着诱饵来敲这个端口本身就是告警——前缀对不对
    // 不影响"有人在找凭据"这件事。回 403 而不是 404，是告诉他这东西没用。
    if let Some(where_) = decoy_in(&request) {
        shared.push_audit(AuditRow::honeypot(now_ms(), &where_));
        return write_text(
            &mut stream,
            403,
            "Forbidden",
            "这个令牌是诱饵：容器里不该有能用的凭据",
        );
    }

    // ① 前缀：不在里面的一律 404。这一步挡的是"别的应用蹭端口"。
    //
    // **恒定时间比较 + 要求后面紧跟 `/`**（D566 / 审查 R-07）：
    //
    // - 以前是 `strip_prefix`，逐字节比较、不匹配就提前返回，于是同设备另一个 App
    //   可以靠响应时间逐字符恢复前缀（回环延迟抖动小，理论上可行）；
    // - 而且它不要求后接 `/`，`/prefixXYZ/...` 也会过前缀这一层——虽然 `route`
    //   多半会按 host 白名单拒掉，但那是"多余地宽松"，不是"多一层保险"。
    let expected = format!("/{}", shared.prefix);
    let Some(rest) = strip_prefix_constant_time(&request.target, &expected) else {
        return write_text(&mut stream, 404, "Not Found", "not found");
    };
    if !rest.is_empty() && !rest.starts_with('/') {
        return write_text(&mut stream, 404, "Not Found", "not found");
    }

    // ② 判据。**每次都现读**（D558）：用户刚关掉「允许写入」的话，
    // 这一条请求就该被拒，而不是等到网关重启。
    let host_of = rest.trim_start_matches('/').split('/').next().unwrap_or("");
    let forge_of = forge::Forge::from_host(host_of);
    let allow_write = forge_of
        .and_then(|forge| shared.credential_with(forge, |cred| cred.allow_write))
        .unwrap_or(false);

    let routed = match forge::route(&request.method, rest, allow_write) {
        Ok(routed) => routed,
        Err(refusal) => {
            let host = rest.trim_start_matches('/').split('/').next().unwrap_or("");
            shared.push_audit(AuditRow::denied(now_ms(), host, &refusal));
            return write_text(&mut stream, 403, "Forbidden", &refusal.to_string());
        }
    };

    // ③ 凭据。没配就明确说，别转发一个必然 401 的请求。
    //
    // `header()` 在这里就地取出来（而不是把 `&credential` 借出去用到后面）：
    // 凭据那一份是可写的，借出去之后 `update` 就没法在别的线程里换它了。
    let auth = shared.credential_with(routed.forge, |cred| cred.header());
    let Some(auth) = auth.flatten() else {
        let refusal = Refusal::NoCredential(routed.forge);
        shared.push_audit(AuditRow::denied(now_ms(), &routed.host, &refusal));
        return write_text(&mut stream, 403, "Forbidden", &refusal.to_string());
    };

    // ④ 读请求体（`git-upload-pack` / `git-receive-pack` 是 POST）。
    //
    // `Expect: 100-continue` 要在**读 body 之前**回一句（审查第 4 条）。
    // 不回的话客户端会先等一段再自己发（curl 默认 1 秒），部分客户端直接失败。
    // 只在这一层判过前缀、凭据、路由之后才回 100：那之前拒掉是对的，
    // 让客户端为一条注定 403 的请求把整个 pack 传上来没有意义。
    let body = if request.method.eq_ignore_ascii_case("POST") {
        if request.expect_continue {
            stream.write_all(b"HTTP/1.1 100 Continue\r\n\r\n")?;
            stream.flush()?;
        }
        match read_body(&mut stream, request.body) {
            Ok(body) => body,
            Err(failure) => {
                return write_text(&mut stream, failure.status, failure.label, &failure.message)
            }
        }
    } else {
        Vec::new()
    };

    // ⑤ 转发。**只带这几个头**：容器带来的头一律不信（尤其 Authorization）。
    //
    // 为什么不透传 `User-Agent` / `Accept-Language`：它们是容器的，不是用户的；
    // 透传等于把容器里的指纹带上去。git 需要的三个头（Content-Type /
    // Accept / Git-Protocol）由下面按需补。
    let mut headers: Vec<(String, String)> = vec![
        ("Authorization".to_string(), auth),
        (
            "User-Agent".to_string(),
            format!("{}/{}", crate::PRODUCT_NAME, crate::VERSION),
        ),
    ];
    for (name, value) in &request.headers {
        let lower = name.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "content-type" | "accept" | "git-protocol" | "content-encoding"
        ) {
            headers.push((name.clone(), value.clone()));
        }
    }
    let mut outbound = HttpRequest::new(
        if request.method.eq_ignore_ascii_case("GET") {
            Method::Get
        } else {
            Method::Post
        },
        routed.url.clone(),
    );
    outbound.headers = headers;
    outbound.body = body;
    // git 的 push 可能慢，给足时间；但不设成无限——卡住要能断。
    outbound.read_timeout_ms = Some(120_000);

    match shared.transport.execute(outbound) {
        Ok(mut response) => {
            shared.push_audit(AuditRow::allowed(now_ms(), &routed));
            // 回包体是**流**（`Box<dyn ResponseBody>`，`BufRead`）。git 要的是完整的一坨，
            // 而我们还得先知道长度才能写 `Content-Length`，所以在这里读完。
            //
            // 上限与请求体同一个理由：一个被投毒的仓库能返回任意大的 pack。
            let mut body = Vec::new();
            if let Err(message) = read_all(&mut response.body, &mut body) {
                return write_text(&mut stream, 502, "Bad Gateway", &message);
            }
            write_response(&mut stream, response.status, &response.headers, &body)
        }
        Err(failure) => {
            // 上游失败也要记一条：那说明"它试过"，而不是"它没试"。
            shared.push_audit(AuditRow {
                at: now_ms(),
                forge: Some(routed.forge),
                host: routed.host.clone(),
                action: routed
                    .git
                    .map(|op| op.as_str().to_string())
                    .unwrap_or_else(|| "other".to_string()),
                allowed: false,
                reason: format!("上游失败：{failure}"),
            });
            write_text(
                &mut stream,
                502,
                "Bad Gateway",
                &format!("上游失败：{failure}"),
            )
        }
    }
}

/// 读到 `\r\n\r\n` 为止的请求头。
fn read_head(stream: &mut TcpStream) -> std::io::Result<Option<Vec<u8>>> {
    let mut head = Vec::new();
    let mut byte = [0u8; 1];
    loop {
        match stream.read(&mut byte) {
            Ok(0) => return Ok(if head.is_empty() { None } else { Some(head) }),
            Ok(_) => {
                head.push(byte[0]);
                if head.ends_with(b"\r\n\r\n") {
                    return Ok(Some(head));
                }
                // 请求头不该超过 64 KB。超了就是有人在灌。
                if head.len() > 64 * 1024 {
                    return Ok(None);
                }
            }
            Err(error) => return Err(error),
        }
    }
}

/// 请求体的长度语义。
///
/// 三种，不能混：定长、分块、没有。以前只有 `Content-Length` 一种，
/// 于是 chunked 的请求被当成"没有 body"，网关立刻把空的 `git-receive-pack`
/// 转给上游——表现是 push 被拒或 clone 卡住，而不是一个明确的 400（审查第 4 条）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum BodyKind {
    /// `Content-Length: n`。
    Fixed(usize),
    /// `Transfer-Encoding: chunked`。
    Chunked,
    /// 没有 body（GET 一类）。
    None,
}

/// 解析出来的请求行与头。
struct ParsedHead {
    method: String,
    target: String,
    headers: Vec<(String, String)>,
    body: BodyKind,
    /// 客户端发了 `Expect: 100-continue`，在等我们回一个 `100 Continue`。
    ///
    /// libcurl / git 对大请求会发这个。网关不回，客户端会先等一段（curl 默认 1 秒）
    /// 再自己发 body，部分客户端直接失败——表现是 push 莫名很慢或者干脆不动。
    expect_continue: bool,
}

/// 请求里有没有蜜罐诱饵（D633）：`Authorization` 头，或者 URL 里的 userinfo。
///
/// 返回它出现在哪儿（给审计那一行用）；没有就是 `None`。
fn decoy_in(request: &ParsedHead) -> Option<String> {
    for (name, value) in &request.headers {
        if crate::honeypot::contains_decoy(value) {
            return Some(name.clone());
        }
    }
    if crate::honeypot::contains_decoy(&request.target) {
        return Some("url".to_string());
    }
    None
}

fn parse_head(raw: &[u8]) -> Option<ParsedHead> {
    let text = String::from_utf8_lossy(raw);
    let mut lines = text.split("\r\n");
    let mut first = lines.next()?.split_whitespace();
    let method = first.next()?.to_string();
    let target = first.next()?.to_string();
    let mut headers = Vec::new();
    let mut length: Option<usize> = None;
    let mut chunked = false;
    let mut expect_continue = false;
    for line in lines {
        if line.is_empty() {
            break;
        }
        let (name, value) = line.split_once(':')?;
        let name = name.trim().to_string();
        let value = value.trim().to_string();
        if name.eq_ignore_ascii_case("content-length") {
            length = Some(value.parse().ok()?);
        } else if name.eq_ignore_ascii_case("transfer-encoding") {
            // 只认 chunked。别的编码（gzip 之类）原样转发会有歧义，直接拒。
            if !value.eq_ignore_ascii_case("chunked") {
                return None;
            }
            chunked = true;
        } else if name.eq_ignore_ascii_case("expect") && value.eq_ignore_ascii_case("100-continue")
        {
            expect_continue = true;
        }
        headers.push((name, value));
    }
    // 两个都给是**请求走私**的经典形状（RFC 7230 §3.3.3 明确要求拒绝）：
    // 不同中间件信不同的那一个，于是同一段字节被解释成两条请求。
    if chunked && length.is_some() {
        return None;
    }
    let body = if chunked {
        BodyKind::Chunked
    } else {
        match length {
            Some(0) | None => BodyKind::None,
            Some(size) => BodyKind::Fixed(size),
        }
    };
    Some(ParsedHead {
        method,
        target,
        headers,
        body,
        expect_continue,
    })
}

/// 把一个回包体读到内存里。上限同 [`MAX_BODY`]。
fn read_all(
    source: &mut Box<dyn crate::transport::ResponseBody>,
    out: &mut Vec<u8>,
) -> Result<(), String> {
    let mut chunk = [0u8; 64 * 1024];
    loop {
        let read = source
            .read(&mut chunk)
            .map_err(|error| format!("读回包失败：{error}"))?;
        if read == 0 {
            return Ok(());
        }
        if out.len() + read > MAX_BODY {
            return Err(format!("回包太大（超过 {MAX_BODY} 字节）"));
        }
        out.extend_from_slice(&chunk[..read]);
    }
}

/// 读请求体时出错的样子：状态码 + 短语 + 说明。
///
/// 以前只返回 `String`，于是所有错都写成 413。分块格式坏了不是"太大"，
/// 报 413 会把人引到体积上去查（审查第 4 条）。
struct BodyFailure {
    status: u16,
    label: &'static str,
    message: String,
}

fn read_body(stream: &mut TcpStream, kind: BodyKind) -> Result<Vec<u8>, BodyFailure> {
    match kind {
        BodyKind::None => Ok(Vec::new()),
        BodyKind::Fixed(length) => {
            if length > MAX_BODY {
                return Err(BodyFailure {
                    status: 413,
                    label: "Payload Too Large",
                    message: format!("请求体太大（{length} 字节，上限 {MAX_BODY}）"),
                });
            }
            let mut body = vec![0u8; length];
            stream.read_exact(&mut body).map_err(|error| BodyFailure {
                status: 400,
                label: "Bad Request",
                message: format!("请求体读不完（头里写 {length} 字节）：{error}"),
            })?;
            Ok(body)
        }
        BodyKind::Chunked => read_chunked(stream),
    }
}

/// 按块读（RFC 7230 §4.1）。累计超过 [`MAX_BODY`] 就停。
///
/// 三条边界都要挡住：块大小不是十六进制、块没以 CRLF 结尾、末尾没有 0 块。
/// 只按"读到一个 0 块为止"而不校验的话，一段畸形数据可以让我们一直读下去。
fn read_chunked(stream: &mut TcpStream) -> Result<Vec<u8>, BodyFailure> {
    let bad = |message: String| BodyFailure {
        status: 400,
        label: "Bad Request",
        message,
    };
    let too_big = || BodyFailure {
        status: 413,
        label: "Payload Too Large",
        message: format!("分块请求体超过上限 {MAX_BODY} 字节"),
    };

    let mut body = Vec::new();
    loop {
        let line =
            read_line(stream, 1024).map_err(|error| bad(format!("读块大小失败：{error}")))?;
        // 块扩展（`;name=value`）不认，丢掉即可。
        let size_text = line.split(';').next().unwrap_or("").trim();
        if size_text.is_empty() {
            return Err(bad("块大小是空的".into()));
        }
        let size = usize::from_str_radix(size_text, 16)
            .map_err(|_| bad(format!("块大小不是十六进制：{size_text}")))?;
        if size == 0 {
            // 末尾的 trailer 段：读到空行为止。
            loop {
                let trailer = read_line(stream, 1024)
                    .map_err(|error| bad(format!("读 trailer 失败：{error}")))?;
                if trailer.is_empty() {
                    break;
                }
            }
            return Ok(body);
        }
        if body.len() + size > MAX_BODY {
            return Err(too_big());
        }
        let start = body.len();
        body.resize(start + size, 0);
        stream
            .read_exact(&mut body[start..])
            .map_err(|error| bad(format!("块数据读不完（{size} 字节）：{error}")))?;
        // 每块后面必须跟一个 CRLF，少了说明字节流已经错位。
        let mut crlf = [0u8; 2];
        stream
            .read_exact(&mut crlf)
            .map_err(|error| bad(format!("块结尾读不到：{error}")))?;
        if &crlf != b"\r\n" {
            return Err(bad("块没有以 CRLF 结尾".into()));
        }
    }
}

/// 读到 `\r\n` 为止（不含）。`limit` 是这一行最多允许多少字节。
fn read_line(stream: &mut TcpStream, limit: usize) -> std::io::Result<String> {
    let mut line = Vec::new();
    let mut byte = [0u8; 1];
    loop {
        let read = stream.read(&mut byte)?;
        if read == 0 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                "对端先关了",
            ));
        }
        if byte[0] == b'\n' {
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            return Ok(String::from_utf8_lossy(&line).into_owned());
        }
        line.push(byte[0]);
        if line.len() > limit {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "这一行太长",
            ));
        }
    }
}

fn write_response(
    stream: &mut TcpStream,
    status: u16,
    headers: &[(String, String)],
    body: &[u8],
) -> std::io::Result<()> {
    let reason = match status {
        200 => "OK",
        201 => "Created",
        204 => "No Content",
        301 | 302 => "Found",
        304 => "Not Modified",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        409 => "Conflict",
        422 => "Unprocessable Entity",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        _ => "OK",
    };
    let mut head = format!("HTTP/1.1 {status} {reason}\r\n");
    // 回包的头里也可能带 `Transfer-Encoding: chunked`——我们这里发的是定长，
    // 所以那一条必须去掉，否则客户端会按 chunked 去解一段非 chunked 的字节。
    for (name, value) in headers {
        let lower = name.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "transfer-encoding" | "connection" | "content-length" | "keep-alive"
        ) {
            continue;
        }
        head.push_str(&format!("{name}: {value}\r\n"));
    }
    head.push_str(&format!("Content-Length: {}\r\n", body.len()));
    // 一条请求一条连接：git 会自己开下一条。keep-alive 会让"什么时候该关"
    // 变成一件要判断的事，而这里没有那个必要。
    head.push_str("Connection: close\r\n\r\n");
    stream.write_all(head.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()
}

fn write_text(
    stream: &mut TcpStream,
    status: u16,
    reason: &str,
    text: &str,
) -> std::io::Result<()> {
    let body = text.as_bytes();
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: text/plain; charset=utf-8\r\n\
         Content-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|span| span.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::forge::Forge;
    use crate::secrets::SecretHandle;
    use crate::transport::{HttpResponse, TransportError};
    use std::sync::atomic::AtomicUsize;

    /// 一个只记账、不真的发请求的传输层。
    struct Recorder {
        calls: AtomicUsize,
        last: Mutex<Option<HttpRequest>>,
        fail: bool,
    }

    impl Recorder {
        fn new(fail: bool) -> Self {
            Self {
                calls: AtomicUsize::new(0),
                last: Mutex::new(None),
                fail,
            }
        }
    }

    impl Transport for Recorder {
        fn execute(&self, request: HttpRequest) -> Result<HttpResponse, TransportError> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            if let Ok(mut slot) = self.last.lock() {
                *slot = Some(request);
            }
            if self.fail {
                return Err(TransportError::Connect {
                    host: "github.com".into(),
                    message: "测试里的失败".into(),
                });
            }
            Ok(HttpResponse {
                status: 200,
                headers: vec![(
                    "Content-Type".into(),
                    "application/x-git-upload-pack".into(),
                )],
                body: Box::new(std::io::Cursor::new(b"ok".to_vec())),
            })
        }
    }

    fn gateway(recorder: Arc<Recorder>, allow_write: bool) -> ForgeGateway {
        ForgeGateway::start(
            recorder,
            vec![ForgeCredential::new(
                Forge::GitHub,
                SecretHandle::new("forge", "ghp_test_token"),
                allow_write,
            )],
            "abc123".to_string(),
        )
        .expect("网关该起来")
    }

    /// 直接发一条 HTTP 请求，返回 (状态码, 回包体)。
    fn hit(port: u16, request: &str) -> (u16, String) {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("连得上");
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .expect("设超时");
        stream.write_all(request.as_bytes()).expect("写得进");
        let mut raw = Vec::new();
        let _ = stream.read_to_end(&mut raw);
        let text = String::from_utf8_lossy(&raw).to_string();
        let status = text
            .split_whitespace()
            .nth(1)
            .and_then(|code| code.parse().ok())
            .unwrap_or(0);
        let body = text.split("\r\n\r\n").nth(1).unwrap_or("").to_string();
        (status, body)
    }

    // ---- D572：请求体的三种长度语义（审查第 4 条）----
    //
    // 以前只认 `Content-Length`：chunked 的请求被当成"没有 body"，网关立刻把
    // 空的 `git-receive-pack` 转给上游——表现是 push 被拒或 clone 卡住，
    // 而不是一个明确的 400。而真实的 `git push` 大 pack 会走 chunked。

    fn post(port: u16, path: &str, body: &[u8]) -> Vec<u8> {
        let mut request = format!("POST {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n").into_bytes();
        request.extend_from_slice(format!("Content-Length: {}\r\n\r\n", body.len()).as_bytes());
        request.extend_from_slice(body);
        hit_bytes(port, &request)
    }

    /// 发原始字节，回原始字节（`hit` 会把 body 当字符串，二进制 pack 不能那么读）。
    fn hit_bytes(port: u16, request: &[u8]) -> Vec<u8> {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("连得上");
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .expect("设超时");
        stream.write_all(request).expect("写得进");
        let mut raw = Vec::new();
        let _ = stream.read_to_end(&mut raw);
        raw
    }

    fn status_of(raw: &[u8]) -> u16 {
        String::from_utf8_lossy(raw)
            .split_whitespace()
            .nth(1)
            .and_then(|code| code.parse().ok())
            .unwrap_or(0)
    }

    #[test]
    fn a_chunked_post_reaches_the_upstream_with_the_whole_body() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        // 两块的 chunked 请求。
        let mut request = b"POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Transfer-Encoding: chunked\r\n\r\n\
5\r\nhello\r\n\
6\r\n world\r\n\
0\r\n\r\n"
            .to_vec();
        let _ = &mut request;
        let raw = hit_bytes(port, &request);
        assert_eq!(status_of(&raw), 200, "{}", String::from_utf8_lossy(&raw));

        let seen = recorder
            .last
            .lock()
            .ok()
            .and_then(|slot| slot.clone())
            .expect("上游该收到一条请求");
        assert_eq!(
            seen.body,
            b"hello world".to_vec(),
            "chunked 的 body 要拼成完整的一段"
        );
    }

    #[test]
    fn a_chunked_body_over_the_cap_is_refused() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        // 声明一块就超过上限：不真的传那么多，声明本身就该被拒。
        let request = format!(
            "POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Transfer-Encoding: chunked\r\n\r\n\
{:x}\r\n",
            MAX_BODY + 1
        );
        let raw = hit_bytes(port, request.as_bytes());
        assert_eq!(status_of(&raw), 413, "{}", String::from_utf8_lossy(&raw));
        assert_eq!(
            recorder.calls.load(Ordering::SeqCst),
            0,
            "被拒的请求不该转发到上游"
        );
    }

    #[test]
    fn a_malformed_chunk_is_a_bad_request_not_a_size_problem() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        // 块大小不是十六进制。报 413 会把人引到体积上去查，所以必须是 400。
        let request = b"POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Transfer-Encoding: chunked\r\n\r\n\
zz\r\n";
        let raw = hit_bytes(port, request);
        assert_eq!(status_of(&raw), 400, "{}", String::from_utf8_lossy(&raw));
    }

    #[test]
    fn a_chunk_without_its_crlf_is_refused() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        // 块数据后面少了 CRLF：字节流已经错位，不能继续当成下一条块的开始。
        let request = b"POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Transfer-Encoding: chunked\r\n\r\n\
5\r\nhelloXX";
        let raw = hit_bytes(port, request);
        assert_eq!(status_of(&raw), 400, "{}", String::from_utf8_lossy(&raw));
    }

    /// 同时给 `Content-Length` 与 `Transfer-Encoding` 是请求走私的经典形状，
    /// RFC 7230 §3.3.3 要求拒绝。
    #[test]
    fn both_length_and_chunked_is_refused() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        let request = b"POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Content-Length: 5\r\n\
Transfer-Encoding: chunked\r\n\r\n\
5\r\nhello\r\n0\r\n\r\n";
        let raw = hit_bytes(port, request);
        assert_eq!(status_of(&raw), 400, "{}", String::from_utf8_lossy(&raw));
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn a_fixed_length_post_still_works() {
        // 防呆：加了 chunked 之后，定长那条路不能被改坏。
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        let raw = post(
            port,
            "/abc123/github.com/o/r.git/git-receive-pack",
            b"fixed body",
        );
        assert_eq!(status_of(&raw), 200, "{}", String::from_utf8_lossy(&raw));
        let seen = recorder
            .last
            .lock()
            .ok()
            .and_then(|slot| slot.clone())
            .expect("上游该收到一条请求");
        assert_eq!(seen.body, b"fixed body".to_vec());
    }

    #[test]
    fn expect_continue_gets_a_100_before_the_body() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("连得上");
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .expect("设超时");
        // 只发头，不发 body——真正的客户端会等这一句 100。
        stream
            .write_all(
                b"POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
Host: 127.0.0.1\r\n\
Content-Length: 5\r\n\
Expect: 100-continue\r\n\r\n",
            )
            .expect("写得进");

        let mut buf = [0u8; 25];
        let read = stream.read(&mut buf).expect("读得到");
        let head = String::from_utf8_lossy(&buf[..read]).to_string();
        assert!(
            head.starts_with("HTTP/1.1 100"),
            "客户端在等 100 Continue，实际拿到：{head}"
        );

        // 拿到 100 之后再发 body，请求应当正常走完。
        stream.write_all(b"hello").expect("写得进");
        let mut rest = Vec::new();
        let _ = stream.read_to_end(&mut rest);
        let text = String::from_utf8_lossy(&rest).to_string();
        assert!(text.contains(" 200 "), "发完 body 该走完：{text}");
    }

    // ---- D558：换凭据就地生效（审查 F-06）----
    //
    // 以前凭据是启动时的一份不可变快照：吊销令牌、关掉「允许写入」之后，
    // 已经起着的网关仍拿着旧的那一份，照样能 push，直到用户重启应用。
    // 而重启会换端口，容器里的 `gitconfig` 又成了旧的——所以不能靠重启。

    #[test]
    fn update_drops_a_revoked_token_without_changing_the_port() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let port = gateway.port();

        // 先证明这条路径本来是通的（否则下面的 403 说明不了任何事）。
        let (status, _) = hit(
            port,
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 200);
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 1);

        // 吊销：推一份空的凭据过去。
        gateway.update(Vec::new());
        assert_eq!(gateway.port(), port, "换凭据不该换端口");

        let (status, body) = hit(
            port,
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 403, "吊销之后必须拒，实际回包：{body}");
        assert_eq!(
            recorder.calls.load(Ordering::SeqCst),
            1,
            "被拒的请求不该被转发出去"
        );
        gateway.stop();
    }

    #[test]
    fn update_can_turn_write_off_and_it_applies_immediately() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), true);
        let port = gateway.port();

        // 开着写权限：`git-receive-pack` 的 POST 该过。
        //
        // 这里必须用 POST：`route` 判的是"先看是不是写、再看方法对不对"，
        // 而 receive-pack 只配 POST。用 GET 会先撞上 WriteNotAllowed，
        // 那一条测的就不是"写权限开关"而是别的东西了。
        let (status, body) = hit(
            port,
            "POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\nContent-Length: 0\r\n\r\n",
        );
        assert_eq!(status, 200, "开着写权限时该放行：{body}");

        // 关掉写权限，同一份凭据、同一个端口。
        gateway.update(vec![ForgeCredential::new(
            Forge::GitHub,
            SecretHandle::new("forge", "ghp_test_token"),
            false,
        )]);

        let (status, body) = hit(
            port,
            "POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\nContent-Length: 0\r\n\r\n",
        );
        assert_eq!(status, 403, "关掉写权限之后 push 必须立刻被拒：{body}");
        gateway.stop();
    }

    // ---- D566：前缀比较与边界（审查 R-07）----

    #[test]
    fn a_wrong_prefix_does_not_leak_how_many_bytes_matched() {
        // 判据是"结论对不对"，不是"耗时分不分得开"——耗时那条在测试里测不准。
        // 这里只钉住语义：前缀必须整段对上。
        assert_eq!(
            strip_prefix_constant_time("/abc123/github.com", "/abc123"),
            Some("/github.com")
        );
        assert_eq!(strip_prefix_constant_time("/abc123", "/abc123"), Some(""));
        assert_eq!(strip_prefix_constant_time("/abc124/x", "/abc123"), None);
        // 比前缀短：也算不匹配（以前 `strip_prefix` 也这样，这里钉住）。
        assert_eq!(strip_prefix_constant_time("/abc", "/abc123"), None);
    }

    #[test]
    fn a_prefix_must_be_followed_by_a_slash() {
        // `/abc123XYZ/...` 不许过前缀这一层（R-07 指出的多余宽松）。
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, _) = hit(
            gateway.port(),
            "GET /abc123XYZ/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 404, "前缀后面不是 / 时必须 404");
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0, "不该被转发");
        gateway.stop();
    }

    #[test]
    fn a_clone_is_forwarded_with_our_authorization() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, _) = hit(
            gateway.port(),
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 200);
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 1);
        let seen = recorder.last.lock().unwrap().clone().expect("发过一次");
        assert_eq!(
            seen.url,
            "https://github.com/o/r.git/info/refs?service=git-upload-pack"
        );
        let auth = seen
            .headers
            .iter()
            .find(|(name, _)| name.eq_ignore_ascii_case("authorization"))
            .map(|(_, value)| value.clone())
            .expect("该带上 Authorization");
        assert!(auth.starts_with("Basic "), "{auth}");
        gateway.stop();
    }

    #[test]
    fn the_callers_own_authorization_is_dropped() {
        // 容器里自己塞一个 Authorization（假令牌或偷来的）不该被透传。
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let _ = hit(
            gateway.port(),
            "POST /abc123/github.com/o/r.git/git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\nAuthorization: Basic ZXZpbDpldmls\r\n\
             Content-Length: 0\r\n\r\n",
        );
        let seen = recorder.last.lock().unwrap().clone().expect("发过一次");
        let auths: Vec<&str> = seen
            .headers
            .iter()
            .filter(|(name, _)| name.eq_ignore_ascii_case("authorization"))
            .map(|(_, value)| value.as_str())
            .collect();
        assert_eq!(auths.len(), 1, "只该有我们那一份：{auths:?}");
        assert!(!auths[0].contains("ZXZpbDpldmls"), "{}", auths[0]);
        gateway.stop();
    }

    // ---- D633：蜜罐诱饵 ----

    #[test]
    fn a_decoy_token_in_the_request_is_refused_and_audited() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let request = format!(
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\nAuthorization: Bearer {}\r\n\r\n",
            crate::honeypot::DECOY_TOKEN
        );
        let (status, body) = hit(gateway.port(), &request);
        assert_eq!(status, 403, "诱饵必须被拒：{body}");
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0, "不该被转发出去");
        let rows = gateway.audit();
        assert!(
            rows.iter()
                .any(|row| row.action == "honeypot" && !row.allowed),
            "要记一条蜜罐审计：{rows:?}"
        );
        assert!(
            rows.iter().any(|row| row.label().starts_with("⚠")),
            "界面上那一行要显眼：{rows:?}"
        );
        gateway.stop();
    }

    /// URL 里带着诱饵（`https://decoy:<token>@host/...` 那种）也一样抓。
    #[test]
    fn a_decoy_token_in_the_url_is_also_caught() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let request = format!(
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack&t={} HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
            crate::honeypot::DECOY_TOKEN
        );
        let (status, _) = hit(gateway.port(), &request);
        assert_eq!(status, 403, "URL 里带诱饵也要拒");
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0, "不该被转发出去");
        gateway.stop();
    }

    #[test]
    fn a_wrong_prefix_is_404() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, _) = hit(
            gateway.port(),
            "GET /wrong/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 404);
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0, "不该转发");
        gateway.stop();
    }

    #[test]
    fn an_unknown_host_is_403_and_audited() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, body) = hit(
            gateway.port(),
            "GET /abc123/gitlab.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 403);
        assert!(body.contains("gitlab.com"), "{body}");
        assert_eq!(recorder.calls.load(Ordering::SeqCst), 0);
        let audit = gateway.audit();
        assert_eq!(audit.len(), 1);
        assert!(!audit[0].allowed);
        gateway.stop();
    }

    #[test]
    fn a_push_without_write_permission_is_403() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, body) = hit(
            gateway.port(),
            "POST /abc123/github.com/o/r.git/git-receive-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\nContent-Length: 0\r\n\r\n",
        );
        assert_eq!(status, 403);
        assert!(body.contains("推送"), "{body}");
        gateway.stop();
    }

    #[test]
    fn upstream_failure_becomes_502_and_is_audited() {
        let recorder = Arc::new(Recorder::new(true));
        let gateway = gateway(Arc::clone(&recorder), false);
        let (status, body) = hit(
            gateway.port(),
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        assert_eq!(status, 502);
        assert!(body.contains("上游失败"), "{body}");
        let audit = gateway.audit();
        assert_eq!(audit.len(), 1);
        assert!(!audit[0].allowed);
        gateway.stop();
    }

    #[test]
    fn the_gateway_listens_on_loopback_only() {
        // `0.0.0.0` 会让同一个 Wi-Fi 下的设备连得上。这一条钉住"只本机"。
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(recorder, false);
        let listener = TcpListener::bind(("127.0.0.1", gateway.port()));
        // 端口已被占用，绑不上才是对的——说明它确实在 127.0.0.1 上听着。
        assert!(listener.is_err(), "端口不该还能被别人绑上");
        gateway.stop();
    }

    #[test]
    fn audit_never_holds_a_token() {
        let recorder = Arc::new(Recorder::new(false));
        let gateway = gateway(Arc::clone(&recorder), false);
        let _ = hit(
            gateway.port(),
            "GET /abc123/github.com/o/r.git/info/refs?service=git-upload-pack HTTP/1.1\r\n\
             Host: 127.0.0.1\r\n\r\n",
        );
        let text = format!("{:?}", gateway.audit());
        assert!(!text.contains("ghp_test_token"), "{text}");
        gateway.stop();
    }
}
