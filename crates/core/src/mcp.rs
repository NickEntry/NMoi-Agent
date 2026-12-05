//! MCP 客户端（D504）：Model Context Protocol 的三条传输。
//!
//! 用户 2026-12-03：「MCP 肯定接，我记得按计划的话是做三种类型，HTTP、SSE、然后 STDIO，
//! 都要做。STDIO 安卓计划要给选项（后面做 linux 端也要给，记一下），就是该配置使用的
//! shell 是哪个 shell（系统 shell 还是容器 shell）」。
//!
//! # 三条不是同一件事的三种写法
//!
//! | 传输 | 对面是什么 | 用在哪 |
//! |---|---|---|
//! | HTTP | 一个无状态的 JSON-RPC 端点 | 远端服务、网关 |
//! | SSE | 先 GET 事件流拿 `endpoint`，再往那个地址 POST | 老版 MCP（现在仍很常见） |
//! | STDIO | 本机起一个进程，用它的 stdin/stdout 收发 | 文件系统、git 这类本地 server |
//!
//! 前两条要网络，第三条要**一个 shell**——Android 上有两种（系统 / 容器），
//! 所以配置里有一格 `shell`，由界面给。容器那一档的 proot 参数由调用方算好传进来，
//! 这一层不认识 proot。
//!
//! # 边界
//!
//! - 只实现 `initialize` / `tools/list` / `tools/call`。prompts / resources 这一版用不到。
//! - 一次一个请求，不并发：并发会让 `id` 与响应错配这类问题变得很难查。
//! - `notifications/initialized` 发出去就不管结果：有的实现根本不处理它。

use std::collections::BTreeMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::process::{Child, ChildStderr, Command, Stdio};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::sse::SseReader;
use crate::transport::{HttpRequest, ResponseBody, Transport};

/// 我们报给对端的协议版本。对端回别的版本时不强行继续——版本不同，字段就可能不同。
pub const PROTOCOL_VERSION: &str = "2024-11-05";

/// 单次请求的读超时。`tools/call` 可能是慢操作（读目录、跑命令）。
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(120);

/// 允许的最短超时。比这更短的话，正常的一次往返都会被判成超时（HTTP 那一档尤其）。
pub const MIN_TIMEOUT: Duration = Duration::from_millis(100);

/// `timeout_ms` → 真正用的超时。`0` = 用默认；比 [`MIN_TIMEOUT`] 短的抬到下限。
///
/// 下限存在的理由：一次正常的 HTTP 往返在慢网下也要几百毫秒，给 10 ms 的话
/// 每一次 probe 都会"超时"，而用户只会以为服务器坏了。
pub fn timeout_of_ms(ms: u64) -> Duration {
    if ms == 0 {
        DEFAULT_TIMEOUT
    } else {
        Duration::from_millis(ms).max(MIN_TIMEOUT)
    }
}

/// 三条传输。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpTransport {
    /// 直接 POST 一个 JSON-RPC 请求，回包是 JSON（个别实现回一条 SSE 帧）。
    Http,
    /// 老版 MCP：先 GET 事件流拿 `endpoint`，再往那个地址 POST。
    Sse,
    /// 本机进程：stdin 写、stdout 读，一行一个 JSON。
    Stdio,
}

impl McpTransport {
    pub fn parse(text: &str) -> Option<Self> {
        match text.trim().to_ascii_lowercase().as_str() {
            "http" => Some(Self::Http),
            "sse" => Some(Self::Sse),
            "stdio" => Some(Self::Stdio),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Http => "http",
            Self::Sse => "sse",
            Self::Stdio => "stdio",
        }
    }
}

/// STDIO 用哪种 shell 起。
///
/// Android 上两档都要（用户 2026-12-03 点名）：系统 shell 跑在宿主，
/// 容器那一档进 rootfs。**Linux 端也要给**（同一格配置，界面不必分平台两套）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpShell {
    System,
    Container,
}

impl McpShell {
    pub fn parse(text: &str) -> Option<Self> {
        match text.trim().to_ascii_lowercase().as_str() {
            "" | "system" => Some(Self::System),
            "container" => Some(Self::Container),
            _ => None,
        }
    }
}

/// 一个 MCP 服务器。**界面那一侧的镜像**：这一层不落库，配置由调用方给。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct McpServer {
    /// 标识（界面的 id）。工具名里会带它，所以要短、要稳。
    pub id: String,
    pub transport: McpTransport,
    /// HTTP / SSE 用：完整地址。
    pub url: String,
    /// 自定义请求头（`Authorization` 这类）。
    pub headers: Vec<(String, String)>,
    /// STDIO 用。
    pub command: String,
    pub args: Vec<String>,
    pub cwd: Option<String>,
    pub env: BTreeMap<String, String>,
    pub shell: McpShell,
    /// 容器那一档的前缀（`proot -r … -b …`）。系统 shell 时为空。
    pub argv_prefix: Vec<String>,
    /// 继承环境里要摘掉的变量名（系统 shell 要摘 `LD_PRELOAD` 那几个，见 D502）。
    pub env_remove: Vec<String>,
    /// 等对面回话的上限（D509）。`tools/call` 可能是慢操作，所以默认给 120 s；
    /// 但**必须有个上限**：一个卡住的 server 会让整轮对话停在那儿，而界面上
    /// 看起来只是"没反应"。
    pub timeout: Duration,
}

/// 一个工具（`tools/list` 的一条）。只留用得到的三个字段。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct McpTool {
    pub name: String,
    pub description: String,
    pub input_schema: Value,
}

#[derive(Debug, Clone, PartialEq, thiserror::Error)]
pub enum McpError {
    #[error("连不上：{0}")]
    Connect(String),
    #[error("协议错误：{0}")]
    Protocol(String),
    #[error("{0}")]
    Server(String),
    #[error("这次没人接：{0}")]
    Offline(String),
}

/// 连上之后怎么收发。三档各自的形态不一样，所以不是"一个 trait + 三个实现"——
/// 它们是三种资源所有权（一个 reader、一对管道、什么都没有），硬抽会多两层泛型。
enum Link<'a> {
    Http,
    Sse {
        endpoint: String,
        stream: SseReader<BufReader<Box<dyn ResponseBody + 'a>>>,
    },
    Stdio {
        child: Child,
        /// 一行一条的通道，由一条读线程喂（D509）。**为什么不是直接读 `Stdout`**：
        /// `read_line` 没有超时，一个卡住的 server 会把整轮对话挂在那儿；
        /// 换个线程读、这边 `recv_timeout`，超时才收得住。
        rx: Receiver<Result<String, String>>,
        /// 子进程的 stderr。**只在出错时读**：正常路径不碰它——一边读一边写的人
        /// 迟早会在"对面往 stderr 打日志、把管道写满"的时候卡死。
        err: Option<ChildStderr>,
    },
}

/// 手写 `Debug`：`Link` 里有一个 reader 和一个子进程，derive 不出来，
/// 而测试里 `expect_err` 要它（`Result<T, E>` 的 `T` 也得能格式化）。
impl std::fmt::Debug for McpClient<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("McpClient")
            .field("id", &self.server.id)
            .field("transport", &self.server.transport)
            .field("protocol", &self.protocol)
            .finish()
    }
}

/// 一个连上的会话。用完 `close()`（STDIO 要收子进程）。
pub struct McpClient<'a> {
    server: &'a McpServer,
    transport: &'a dyn Transport,
    link: Link<'a>,
    seq: u64,
    /// 对端报的版本（`initialize` 的回包里）。
    pub protocol: String,
    /// 对端自称的名字，诊断用。
    pub server_info: String,
}

impl<'a> McpClient<'a> {
    /// 连上并握手（`initialize` + `notifications/initialized`）。
    pub fn connect(server: &'a McpServer, transport: &'a dyn Transport) -> Result<Self, McpError> {
        let link = match server.transport {
            McpTransport::Http => Link::Http,
            McpTransport::Sse => Self::open_sse(server, transport)?,
            McpTransport::Stdio => Self::start_stdio(server)?,
        };
        let mut client = Self {
            server,
            transport,
            link,
            seq: 0,
            protocol: String::new(),
            server_info: String::new(),
        };
        client.handshake()?;
        Ok(client)
    }

    /// 收尾：STDIO 要杀掉子进程（不然 App 退出之后它还挂着）。
    pub fn close(&mut self) {
        if let Link::Stdio { child, .. } = &mut self.link {
            let _ = child.kill();
            let _ = child.wait();
        }
    }

    /// 列工具。
    pub fn tools(&mut self) -> Result<Vec<McpTool>, McpError> {
        let result = self.request("tools/list", json!({}))?;
        let list = result
            .get("tools")
            .and_then(Value::as_array)
            .ok_or_else(|| McpError::Protocol("tools/list 的回包里没有 tools 数组".into()))?;
        let mut out = Vec::with_capacity(list.len());
        for item in list {
            let name = item
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            if name.is_empty() {
                continue;
            }
            out.push(McpTool {
                name: name.to_string(),
                description: item
                    .get("description")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string(),
                input_schema: item
                    .get("inputSchema")
                    .cloned()
                    .unwrap_or_else(|| json!({ "type": "object", "properties": {} })),
            });
        }
        Ok(out)
    }

    /// 调一个工具，返回**文本化**的结果。
    ///
    /// MCP 的 `content` 是一组块，我们只认 `text`；别的类型如实写一句"这一块是什么"，
    /// 不静默丢——模型需要知道"这里还有一张图"，而不是以为结果就这么点。
    pub fn call(&mut self, tool: &str, arguments: Value) -> Result<String, McpError> {
        let result = self.request(
            "tools/call",
            json!({ "name": tool, "arguments": arguments }),
        )?;
        if result.get("isError").and_then(Value::as_bool) == Some(true) {
            return Err(McpError::Server(text_of(&result)));
        }
        Ok(text_of(&result))
    }

    // ---- 内部 ----

    fn next_id(&mut self) -> u64 {
        self.seq += 1;
        self.seq
    }

    fn handshake(&mut self) -> Result<(), McpError> {
        let result = self.request(
            "initialize",
            json!({
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": { "name": "NMoi", "version": env!("CARGO_PKG_VERSION") },
            }),
        )?;
        let version = result
            .get("protocolVersion")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        if version.is_empty() {
            return Err(McpError::Protocol(
                "initialize 的回包里没有 protocolVersion：对面可能不是 MCP 服务".into(),
            ));
        }
        self.protocol = version;
        self.server_info = result
            .get("serverInfo")
            .and_then(|info| info.get("name"))
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        // 通知没有回包。失败不拦后面的 tools/list——不少实现根本不处理它。
        let _ = self.notify("notifications/initialized");
        Ok(())
    }

    /// 一次完整的请求：发出去、等 `id` 相同的那个响应。
    fn request(&mut self, method: &str, params: Value) -> Result<Value, McpError> {
        let id = self.next_id();
        let message = json!({ "jsonrpc": "2.0", "id": id, "method": method, "params": params });
        // 分两步：先把要用的东西借出来，再调别的方法。
        // 直接 `match &mut self.link { … self.http_round() … }` 会同时借 `self` 两次（E0499）。
        let response = match self.server.transport {
            McpTransport::Http => self.http_round(&message, id)?,
            McpTransport::Sse => {
                let endpoint = match &self.link {
                    Link::Sse { endpoint, .. } => endpoint.clone(),
                    _ => return Err(McpError::Offline("SSE 的连接状态丢了".into())),
                };
                self.sse_post(endpoint, &message)?;
                match &mut self.link {
                    Link::Sse { stream, .. } => read_sse_until(stream, id)?,
                    _ => return Err(McpError::Offline("SSE 的事件流没了".into())),
                }
            }
            McpTransport::Stdio => {
                // 借用先结束（`self.link` 只借一次），失败再回头读 stderr。
                let timeout = self.server.timeout;
                let round = match &mut self.link {
                    Link::Stdio { child, rx, .. } => {
                        write_line(child, &message).and_then(|_| read_stdio_until(rx, id, timeout))
                    }
                    _ => return Err(McpError::Offline("STDIO 的子进程没了".into())),
                };
                match round {
                    Ok(value) => value,
                    Err(error) => return Err(self.with_stdio_stderr(error)),
                }
            }
        };
        if let Some(error) = response.get("error") {
            let text = error
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("对面没说原因");
            return Err(McpError::Server(format!("{method}：{text}")));
        }
        Ok(response.get("result").cloned().unwrap_or(Value::Null))
    }

    fn notify(&mut self, method: &str) -> Result<(), McpError> {
        let message = json!({ "jsonrpc": "2.0", "method": method });
        match self.server.transport {
            // 无 id 的通知：HTTP 那一档照发，回包不读（有的实现回 202 空 body）。
            McpTransport::Http => {
                let _ = self.post(self.server.url.clone(), &message)?;
                Ok(())
            }
            McpTransport::Sse => {
                let endpoint = match &self.link {
                    Link::Sse { endpoint, .. } => endpoint.clone(),
                    _ => return Err(McpError::Offline("SSE 的连接状态丢了".into())),
                };
                self.sse_post(endpoint, &message)
            }
            McpTransport::Stdio => match &mut self.link {
                Link::Stdio { child, .. } => write_line(child, &message),
                _ => Err(McpError::Offline("STDIO 的子进程没了".into())),
            },
        }
    }

    /// 子进程这一趟失败时，把它 stderr 上那几行接进错误里。
    ///
    /// 为什么是"失败时才读"：正常跑着的 server 会一直往 stderr 写日志，边读边写的人
    /// 迟早会在管道写满时卡死。失败之后先杀掉子进程，管道随之关闭，这时候读到结尾是安全的。
    ///
    /// 读到的内容**原样带上**（只截长度）：`cannot find module 'x'` 这种话，
    /// 比我这边能编的任何解释都准。
    fn with_stdio_stderr(&mut self, error: McpError) -> McpError {
        let Link::Stdio { child, err, .. } = &mut self.link else {
            return error;
        };
        let _ = child.kill();
        let _ = child.wait();
        let Some(pipe) = err.take() else {
            return error;
        };
        // 读 stderr 也必须带上限：被 kill 的是 shell 本身，它派生的孙进程还握着管道的写端
        // ——`sh -c 'sleep 5'` 就是这样，直接读到 EOF 会陪着孙进程一起等满 5 秒。
        // 所以交给一条线程读、这边只等 500 ms：拿得到就带上，拿不到就不带（诊断信息
        // 不该比故障本身更贵）。
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let mut text = String::new();
            let _ = pipe.take(4096).read_to_string(&mut text);
            let _ = tx.send(text);
        });
        let Ok(raw) = rx.recv_timeout(Duration::from_millis(500)) else {
            return error;
        };
        let text = raw.trim();
        if text.is_empty() {
            return error;
        }
        McpError::Server(format!("{error}（对面 stderr：{text}）"))
    }

    fn http_round(&mut self, message: &Value, id: u64) -> Result<Value, McpError> {
        let url = self.server.url.clone();
        let mut response = self.post(url, message)?;
        if !response.is_success() {
            let status = response.status;
            let text = response.read_to_string_limit(2048).unwrap_or_default();
            return Err(McpError::Server(format!("HTTP {status}：{text}")));
        }
        let text = response
            .read_to_string_limit(16 * 1024 * 1024)
            .map_err(|error| McpError::Connect(format!("读回包失败：{error}")))?;
        parse_message(&text, id)
    }

    fn sse_post(&mut self, endpoint: String, message: &Value) -> Result<(), McpError> {
        // POST 的回包本身不带结果（202 Accepted），结果从事件流来。
        let _ = self.post(endpoint, message)?;
        Ok(())
    }

    fn post(
        &self,
        url: String,
        message: &Value,
    ) -> Result<crate::transport::HttpResponse, McpError> {
        let mut request =
            HttpRequest::post_json(url, message.to_string()).with_read_timeout(self.server.timeout);
        request.headers.push((
            "accept".into(),
            "application/json, text/event-stream".into(),
        ));
        for (key, value) in &self.server.headers {
            request = request.header(key.clone(), value.clone());
        }
        self.transport
            .execute(request)
            .map_err(|error| McpError::Connect(error.to_string()))
    }

    fn start_stdio(server: &'a McpServer) -> Result<Link<'a>, McpError> {
        let command = server.command.trim();
        if command.is_empty() {
            return Err(McpError::Connect("STDIO 没填命令".into()));
        }
        // 程序 = 前缀（容器那一档是 proot 那一串）+ 命令本身，参数跟在后面。
        let mut program = server.argv_prefix.clone();
        program.push(command.to_string());
        program.extend(server.args.iter().cloned());
        let mut cmd = Command::new(&program[0]);
        cmd.args(&program[1..]);
        cmd.stdin(Stdio::piped())
            .stdout(Stdio::piped())
            // stderr 不丢：server 起不来时（`cannot find module` 这类）那句话**就在这儿**，
            // 丢掉的后果是界面只能说"server 关掉了 stdout"——一句什么也说明不了的话。
            .stderr(Stdio::piped());
        if let Some(cwd) = server.cwd.as_deref().filter(|text| !text.is_empty()) {
            cmd.current_dir(cwd);
        }
        for (key, value) in &server.env {
            cmd.env(key, value);
        }
        for key in &server.env_remove {
            cmd.env_remove(key);
        }
        let mut child = cmd
            .spawn()
            .map_err(|error| McpError::Connect(format!("起不来 `{}`：{error}", program[0])))?;
        let out = child
            .stdout
            .take()
            .ok_or_else(|| McpError::Offline("拿不到 stdout".into()))?;
        let err = child.stderr.take();
        // 读线程：把 stdout 的每一行送过来，本线程只管"等多久"（D509）。
        // 它随 stdout 关闭而退出（`cat` 被 kill、server 退出都是这条路），
        // 也随接收端被丢掉而退出（`send` 失败就 break），所以不需要别的方式收尾。
        let (tx, rx) = mpsc::channel();
        std::thread::Builder::new()
            .name(format!("mcp-stdio-{}", server.id))
            .spawn(move || {
                let mut reader = BufReader::new(out);
                let mut line = String::new();
                loop {
                    line.clear();
                    match reader.read_line(&mut line) {
                        Ok(0) => break,
                        Ok(_) => {
                            if tx.send(Ok(line.clone())).is_err() {
                                break;
                            }
                        }
                        Err(error) => {
                            let _ = tx.send(Err(error.to_string()));
                            break;
                        }
                    }
                }
            })
            .map_err(|error| McpError::Connect(format!("起不了读线程：{error}")))?;
        Ok(Link::Stdio { child, rx, err })
    }

    fn open_sse(server: &'a McpServer, transport: &'a dyn Transport) -> Result<Link<'a>, McpError> {
        let mut request = HttpRequest::new(crate::transport::Method::Get, server.url.clone())
            .with_read_timeout(server.timeout);
        request
            .headers
            .push(("accept".into(), "text/event-stream".into()));
        for (key, value) in &server.headers {
            request = request.header(key.clone(), value.clone());
        }
        let response = transport
            .execute(request)
            .map_err(|error| McpError::Connect(error.to_string()))?;
        if !response.is_success() {
            let status = response.status;
            return Err(McpError::Connect(format!("事件流回了 HTTP {status}")));
        }
        let mut stream = SseReader::new(BufReader::new(response.body));
        // 第一帧必须是 `endpoint`：那是 POST 的目标。
        loop {
            let frame = stream
                .next_frame()
                .map_err(|error| McpError::Protocol(error.to_string()))?
                .ok_or_else(|| McpError::Protocol("事件流一开始就断了".into()))?;
            if frame.event.as_deref() == Some("endpoint") {
                return Ok(Link::Sse {
                    endpoint: resolve(&server.url, frame.data.trim()),
                    stream,
                });
            }
        }
    }
}

fn write_line(child: &mut Child, message: &Value) -> Result<(), McpError> {
    let stdin = child
        .stdin
        .as_mut()
        .ok_or_else(|| McpError::Offline("STDIO 的 stdin 没了".into()))?;
    // **一行一个 JSON**：MCP 的 stdio 传输就是这样定的，不是 LSP 那种带长度头。
    writeln!(stdin, "{message}")
        .and_then(|_| stdin.flush())
        .map_err(|error| McpError::Offline(format!("写给 server 失败：{error}")))
}

fn read_stdio_until(
    rx: &Receiver<Result<String, String>>,
    id: u64,
    timeout: Duration,
) -> Result<Value, McpError> {
    loop {
        let line = match rx.recv_timeout(timeout) {
            Ok(Ok(line)) => line,
            Ok(Err(error)) => return Err(McpError::Offline(format!("读 server 失败：{error}"))),
            Err(RecvTimeoutError::Timeout) => {
                return Err(McpError::Offline(format!(
                    "等对面回话超时（{} ms）",
                    timeout.as_millis()
                )))
            }
            Err(RecvTimeoutError::Disconnected) => {
                return Err(McpError::Offline("server 关掉了 stdout".into()))
            }
        };
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let Ok(value) = serde_json::from_str::<Value>(trimmed) else {
            // 不是 JSON 的那一行（启动横幅、日志）跳过——很多 server 往 stdout 打字。
            continue;
        };
        if value.get("id").and_then(Value::as_u64) == Some(id) {
            return Ok(value);
        }
    }
}

fn read_sse_until(
    stream: &mut SseReader<BufReader<Box<dyn ResponseBody + '_>>>,
    id: u64,
) -> Result<Value, McpError> {
    // 有的实现把整条响应包在一帧 `data:` 里，有的每条消息一帧，所以按 `data:` 攒着判。
    let mut data = String::new();
    loop {
        let frame = stream
            .next_frame()
            .map_err(|error| McpError::Protocol(error.to_string()))?
            .ok_or_else(|| McpError::Offline("SSE 事件流断了".into()))?;
        if !frame.data.trim().is_empty() {
            data.push_str(&frame.data);
            if let Ok(value) = serde_json::from_str::<Value>(&data) {
                if value.get("id").and_then(Value::as_u64) == Some(id) {
                    return Ok(value);
                }
                // 不是我们要的那一条（通知、或上一条的迟到回包）：继续读。
                data.clear();
            }
        }
    }
}

/// `endpoint` 可能是相对地址（`/messages?sessionId=…`），也可能是绝对地址。
fn resolve(base: &str, endpoint: &str) -> String {
    if endpoint.starts_with("http://") || endpoint.starts_with("https://") {
        return endpoint.to_string();
    }
    // 只拼 origin：`base` 是 `http://host:port/sse` 这种，取到端口为止。
    let origin = match base.find("://") {
        Some(at) => {
            let rest = &base[at + 3..];
            match rest.find('/') {
                Some(slash) => format!("{}{}", &base[..at + 3], &rest[..slash]),
                None => base.to_string(),
            }
        }
        None => base.to_string(),
    };
    if endpoint.starts_with('/') {
        format!("{origin}{endpoint}")
    } else {
        format!("{origin}/{endpoint}")
    }
}

fn parse_message(text: &str, id: u64) -> Result<Value, McpError> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Err(McpError::Protocol("回包是空的".into()));
    }
    // 有的实现对 `Accept: application/json, text/event-stream` 回一条 SSE 帧。
    let body = if trimmed.starts_with("event:") || trimmed.starts_with("data:") {
        trimmed
            .lines()
            .filter_map(|line| line.strip_prefix("data:"))
            .map(str::trim)
            .collect::<String>()
    } else {
        trimmed.to_string()
    };
    let value: Value = serde_json::from_str(&body)
        .map_err(|error| McpError::Protocol(format!("回包不是 JSON：{error}")))?;
    if value.get("id").and_then(Value::as_u64) != Some(id) {
        return Err(McpError::Protocol(format!(
            "回包的 id 不是 {id}：可能是另一条请求的响应"
        )));
    }
    Ok(value)
}

/// 把 MCP 的 `content` 块拼成一段文字。
fn text_of(result: &Value) -> String {
    let Some(items) = result.get("content").and_then(Value::as_array) else {
        return String::new();
    };
    let mut out = Vec::new();
    for item in items {
        match item.get("type").and_then(Value::as_str).unwrap_or("") {
            "text" => {
                if let Some(text) = item.get("text").and_then(Value::as_str) {
                    out.push(text.to_string());
                }
            }
            other => out.push(format!(
                "[{} 块：这一版只显示文本]",
                if other.is_empty() { "未知" } else { other }
            )),
        }
    }
    out.join("\n")
}

// ---------------------------------------------------------------------------
// 接进工具表（D506）
// ---------------------------------------------------------------------------

/// 一条要声明给模型的 MCP 工具。
///
/// 名字是**对面给的那个**（`read_file`），不是 `mcp__…` 那个全名——
/// 全名由 [`McpRegistration::full_name`] 现拼，两处各存一份迟早对不上。
#[derive(Debug, Clone, PartialEq)]
pub struct McpToolEntry {
    pub name: String,
    pub description: String,
    /// 对面报的 `inputSchema`，原样转给模型。
    pub input_schema: Value,
}

/// 一台服务器 + 它的工具清单。
///
/// **连接已经发生过了**：清单是界面 probe 回来的那一份。这里不再连一次——
/// 一轮开始时连一次、把清单交进来，比"声明时连、调用时再连"少一轮往返，
/// 也避免了"声明出去了、其实连不上"那种最坏的情况。
#[derive(Debug, Clone, PartialEq)]
pub struct McpRegistration {
    pub server: McpServer,
    pub tools: Vec<McpToolEntry>,
}

impl McpRegistration {
    /// 工具在注册表里的名字：`mcp__<服务器 id>__<对面给的名字>`。
    ///
    /// 这个形状是**契约**：`budget::is_mcp_tool` 认前缀、`gate::mcp_server_of` 切服务器、
    /// 面板上关掉的那一条也按这个名字存。改它等于换一套工具名。
    pub fn full_name(&self, tool: &str) -> String {
        format!("mcp__{}__{}", self.server.id, tool)
    }
}

/// 一条 MCP 工具接到 [`crate::tools::ToolRegistry`] 上的适配器（D506）。
///
/// 它自己不带连接：每次 `invoke` 起一次会话（HTTP 无状态、STDIO 一个进程），
/// 用完 `close()`。理由与 FFI 那两条一样——常驻会话要跨调用持有 reader 与子进程，
/// 而 `Tool` 是 `Send + Sync` 的、活在一轮的注册表里，不该带这种东西。
pub struct McpToolAdapter {
    full_name: String,
    server: McpServer,
    tool: McpToolEntry,
}

impl McpToolAdapter {
    pub fn new(registration: &McpRegistration, tool: &McpToolEntry) -> Self {
        Self {
            full_name: registration.full_name(&tool.name),
            server: registration.server.clone(),
            tool: tool.clone(),
        }
    }
}

impl std::fmt::Debug for McpToolAdapter {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("McpToolAdapter")
            .field("name", &self.full_name)
            .field("transport", &self.server.transport)
            .finish()
    }
}

impl crate::tools::Tool for McpToolAdapter {
    fn name(&self) -> &str {
        &self.full_name
    }

    fn description(&self) -> &str {
        &self.tool.description
    }

    fn schema(&self) -> Value {
        self.tool.input_schema.clone()
    }

    /// 给界面与预算层的一个标注，**不是**这一层真正的门。
    ///
    /// 真正的门在"这台服务器要不要参与"那一级（界面上的开关 + `gate::plan_tools` 的
    /// 两级门）。这里写 `Network` / `NativeShell`，是为了让工具面板能说清
    /// "这一条要联网" / "这一条要起本机进程"。
    fn capability(&self) -> crate::policy::Capability {
        match self.server.transport {
            McpTransport::Stdio => crate::policy::Capability::NativeShell,
            McpTransport::Http | McpTransport::Sse => crate::policy::Capability::Network,
        }
    }

    fn invoke(
        &self,
        arguments: &Value,
        ctx: &crate::tools::ToolContext<'_>,
    ) -> crate::tools::ToolOutcome {
        use crate::tools::ToolOutcome;
        let Some(transport) = ctx.transport else {
            return ToolOutcome::failed("这一轮没有网络层：MCP 工具调不了（入口没带 transport）");
        };
        let mut client = match McpClient::connect(&self.server, transport) {
            Ok(client) => client,
            Err(error) => {
                return ToolOutcome::failed(format!("连不上「{}」：{error}", self.server.id))
            }
        };
        let called = client.call(&self.tool.name, arguments.clone());
        client.close();
        match called {
            Ok(text) => ToolOutcome::ok(text),
            Err(error) => ToolOutcome::failed(format!("{}：{error}", self.tool.name)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::io::Cursor;
    use std::sync::Mutex;

    /// 一个按顺序回话的假传输：每次 `execute` 取出队列里下一份回包。
    struct Scripted {
        replies: Mutex<VecDeque<(u16, String)>>,
        seen: Mutex<Vec<String>>,
    }

    impl Scripted {
        fn new(replies: Vec<(u16, String)>) -> Self {
            Self {
                replies: Mutex::new(replies.into()),
                seen: Mutex::new(Vec::new()),
            }
        }
    }

    impl Transport for Scripted {
        fn execute(
            &self,
            request: HttpRequest,
        ) -> Result<crate::transport::HttpResponse, crate::transport::TransportError> {
            self.seen
                .lock()
                .unwrap()
                .push(format!("{} {}", request.method.as_str(), request.url));
            let (status, body) = self
                .replies
                .lock()
                .unwrap()
                .pop_front()
                .ok_or_else(|| crate::transport::TransportError::Io("没有更多回包".into()))?;
            Ok(crate::transport::HttpResponse {
                status,
                headers: Vec::new(),
                body: Box::new(Cursor::new(body.into_bytes())),
            })
        }
    }

    fn server(transport: McpTransport) -> McpServer {
        McpServer {
            id: "t".into(),
            transport,
            url: "http://127.0.0.1:3000/mcp".into(),
            headers: Vec::new(),
            command: String::new(),
            args: Vec::new(),
            cwd: None,
            env: BTreeMap::new(),
            shell: McpShell::System,
            argv_prefix: Vec::new(),
            env_remove: Vec::new(),
            timeout: DEFAULT_TIMEOUT,
        }
    }

    fn handshake_reply(id: u64) -> String {
        json!({
            "jsonrpc": "2.0",
            "id": id,
            "result": { "protocolVersion": "2024-11-05", "serverInfo": { "name": "fake" } }
        })
        .to_string()
    }

    /// HTTP：握手 + 列工具 + 调工具，三次往返，请求发的是 POST。
    #[test]
    fn http_round_trips_handshake_and_tools() {
        let fake = Scripted::new(vec![
            (200, handshake_reply(1)),
            // 通知没有回包，但假传输还是要给一份（真实实现回 202 空 body）
            (202, String::new()),
            (
                200,
                json!({
                    "jsonrpc": "2.0",
                    "id": 2,
                    "result": { "tools": [
                        { "name": "read", "description": "读文件", "inputSchema": { "type": "object" } },
                        { "description": "没有名字的那种要跳过" }
                    ] }
                })
                .to_string(),
            ),
            (
                200,
                json!({
                    "jsonrpc": "2.0",
                    "id": 3,
                    "result": { "content": [
                        { "type": "text", "text": "文件内容" },
                        { "type": "image", "data": "…" }
                    ] }
                })
                .to_string(),
            ),
        ]);
        let server = server(McpTransport::Http);
        let mut client = McpClient::connect(&server, &fake).expect("连得上");
        assert_eq!(client.protocol, "2024-11-05");
        assert_eq!(client.server_info, "fake");

        let tools = client.tools().expect("列得出工具");
        assert_eq!(tools.len(), 1, "没有名字的那一条跳过");
        assert_eq!(tools[0].name, "read");

        let text = client
            .call("read", json!({ "path": "a.txt" }))
            .expect("调得通");
        assert!(text.contains("文件内容"));
        // 非文本块要如实说出来，不静默丢。
        assert!(text.contains("image"), "{text}");

        let seen = fake.seen.lock().unwrap();
        assert!(
            seen.iter().all(|line| line.starts_with("POST ")),
            "{seen:?}"
        );
    }

    /// 回包的 id 不是我们发的那个：必须报错，不能把别人的响应当成自己的。
    #[test]
    fn a_reply_with_the_wrong_id_is_refused() {
        let fake = Scripted::new(vec![(200, handshake_reply(99))]);
        let server = server(McpTransport::Http);
        let error = McpClient::connect(&server, &fake).expect_err("id 对不上要报错");
        assert!(error.to_string().contains("id"), "{error}");
    }

    /// JSON-RPC 的 `error` 要变成一条人话，而不是"成功但结果为空"。
    #[test]
    fn a_jsonrpc_error_becomes_a_message() {
        let fake = Scripted::new(vec![(
            200,
            json!({
                "jsonrpc": "2.0",
                "id": 1,
                "error": { "code": -32601, "message": "Method not found" }
            })
            .to_string(),
        )]);
        let server = server(McpTransport::Http);
        let error = McpClient::connect(&server, &fake).expect_err("要报错");
        assert!(error.to_string().contains("Method not found"), "{error}");
    }

    /// 有的实现对 `Accept: application/json, text/event-stream` 回的是一条 SSE 帧。
    #[test]
    fn an_sse_framed_body_is_accepted() {
        let body = format!("event: message\ndata: {}\n\n", handshake_reply(1));
        let fake = Scripted::new(vec![(200, body)]);
        let server = server(McpTransport::Http);
        let client = McpClient::connect(&server, &fake).expect("SSE 帧也认");
        assert_eq!(client.protocol, "2024-11-05");
    }

    /// `endpoint` 是相对地址时要拼到 origin 上（`/messages?sessionId=…`）。
    #[test]
    fn a_relative_endpoint_is_resolved_against_the_origin() {
        assert_eq!(
            resolve("http://127.0.0.1:3000/sse", "/messages?sessionId=abc"),
            "http://127.0.0.1:3000/messages?sessionId=abc"
        );
        // 绝对地址原样用。
        assert_eq!(
            resolve("http://a/sse", "https://b/messages"),
            "https://b/messages"
        );
        // base 没有路径时也能拼。
        assert_eq!(resolve("http://a:1", "/m"), "http://a:1/m");
    }

    /// STDIO：真起一个进程（`sh -c 'cat'` 会把 stdin 原样吐回来，等于一个回声 server）。
    #[test]
    fn stdio_talks_to_a_real_process() {
        let mut config = server(McpTransport::Stdio);
        config.command = "sh".into();
        config.args = vec!["-c".into(), "cat".into()];
        let fake = Scripted::new(Vec::new());
        // 回声 server 把 `initialize` 原样吐回来：id 对得上、但没有 `result`，
        // 所以握手应当**失败在协议这一层**——这恰好证明"进程起来了、写了、读回来了"。
        // 反过来写 `expect("握手成功")` 会永远等不到（cat 不会关 stdout）。
        let error = McpClient::connect(&config, &fake).expect_err("回声 server 不是 MCP");
        assert!(
            error.to_string().contains("protocolVersion"),
            "要报在协议那一层：{error}"
        );
    }

    /// 一个一直不回话的 server：必须在超时那一刻收住，不能把整轮对话挂住。
    ///
    /// 判据两条：错误里写着"超时"，而且**真的没等满 5 秒**——只断言前者的话，
    /// 一个"从不等超时、只是恰好进程退出了"的实现也能过。
    #[test]
    fn a_silent_stdio_server_times_out_instead_of_hanging() {
        let mut config = server(McpTransport::Stdio);
        config.command = "sh".into();
        config.args = vec!["-c".into(), "sleep 5".into()];
        config.timeout = Duration::from_millis(300);
        let fake = Scripted::new(Vec::new());
        let started = std::time::Instant::now();
        let error = McpClient::connect(&config, &fake).expect_err("要超时");
        assert!(error.to_string().contains("超时"), "{error}");
        assert!(
            started.elapsed() < Duration::from_secs(3),
            "真的等满了：{:?}",
            started.elapsed()
        );
    }

    #[test]
    fn timeout_ms_zero_means_default_and_tiny_values_are_raised() {
        assert_eq!(timeout_of_ms(0), DEFAULT_TIMEOUT);
        assert_eq!(timeout_of_ms(5), MIN_TIMEOUT);
        assert_eq!(timeout_of_ms(5000), Duration::from_millis(5000));
    }

    /// 起不来的 server：它 stderr 上那句才是真正的原因。
    ///
    /// 判据不是"报错了"，而是**那句话在**——丢掉 stderr 的版本只会说
    /// "server 关掉了 stdout"，用户拿那句话猜不出任何东西。
    #[test]
    fn a_crashed_stdio_server_shows_its_stderr() {
        let mut config = server(McpTransport::Stdio);
        config.command = "sh".into();
        config.args = vec![
            "-c".into(),
            "echo \"cannot find module 'x'\" >&2; exit 1".into(),
        ];
        let fake = Scripted::new(Vec::new());
        let error = McpClient::connect(&config, &fake).expect_err("要报错");
        assert!(
            error.to_string().contains("cannot find module"),
            "要把 stderr 带出来：{error}"
        );
    }

    // ---- 接进工具表（D506）----

    fn registration(transport: McpTransport, tools: &[&str]) -> McpRegistration {
        McpRegistration {
            server: server(transport),
            tools: tools
                .iter()
                .map(|name| McpToolEntry {
                    name: (*name).to_string(),
                    description: format!("{name} 的说明"),
                    input_schema: json!({ "type": "object", "properties": {} }),
                })
                .collect(),
        }
    }

    /// 全名是契约：`mcp__<服务器>__<工具>`。预算、门控、面板上关掉的那一条都认这个形状。
    #[test]
    fn adapter_takes_the_contract_name_and_the_remote_schema() {
        let row = registration(McpTransport::Http, &["read"]);
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        use crate::tools::Tool;
        assert_eq!(adapter.name(), "mcp__t__read");
        assert_eq!(adapter.description(), "read 的说明");
        assert_eq!(adapter.schema()["type"], "object");
        assert_eq!(adapter.capability(), crate::policy::Capability::Network);

        let local = registration(McpTransport::Stdio, &["read"]);
        assert_eq!(
            McpToolAdapter::new(&local, &local.tools[0]).capability(),
            crate::policy::Capability::NativeShell,
            "STDIO 那一档要起本机进程"
        );
    }

    /// 注册之后**真的进声明表**，而且不受"网络 / 本机命令"那两个开关的影响——
    /// MCP 的门在服务器那一级，用户不会想到 `System-Shell` 的开关管着 MCP。
    #[test]
    fn registered_tools_are_declared_even_when_the_policy_locks_everything_down() {
        let row = registration(McpTransport::Http, &["read", "write"]);
        let mut registry = crate::tools::ToolRegistry::new();
        let connected = registry.register_mcp(std::slice::from_ref(&row));
        assert_eq!(connected, vec!["t".to_string()]);

        let policy = crate::policy::AssistantPolicy::locked_down();
        let specs = registry.specs_excluding(&policy, &[]);
        assert_eq!(specs.len(), 2);
        assert_eq!(specs[0].name, "mcp__t__read");

        // 面板上关掉的那一条不声明（`tools_off` 是这条路唯一的门）。
        let kept = registry.specs_excluding(&policy, &["mcp__t__write".to_string()]);
        assert_eq!(kept.len(), 1);
        assert_eq!(kept[0].name, "mcp__t__read");
    }

    /// 连上了但一个工具都没有：不进 `connected`——那一栏说的是"有工具可声明"。
    #[test]
    fn a_server_without_tools_is_not_counted_as_connected() {
        let row = registration(McpTransport::Http, &[]);
        let mut registry = crate::tools::ToolRegistry::new();
        assert!(registry.register_mcp(std::slice::from_ref(&row)).is_empty());
        assert!(registry.is_empty());
    }
}
