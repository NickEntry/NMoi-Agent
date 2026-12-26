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

/// stdio 里**单行**最多多少字节（D559 / 审查 F-07）。
///
/// `BufReader::read_line` 会一直往 `String` 里追加到遇见换行——一个坏掉或者恶意的
/// server 只要输出一行不换行的垃圾，内存就能涨到 OOM。1 MiB 已经远超任何正常的
/// `tools/list` / `tools/call` 回包（那两者是 JSON 一行，实测几 KB 到几百 KB）。
pub const MAX_STDIO_LINE: usize = 1024 * 1024;

/// stdio 读线程最多排多少行（D559）。
///
/// 通道原来是无界的：server 持续写 stdout 时读线程不断入队，而请求方只取自己那一行，
/// 剩下的全留在内存里。256 行够覆盖"一次请求期间 server 顺手吐的日志"，
/// 再多就说明对面不是按协议在说话。
pub const MAX_STDIO_QUEUE: usize = 256;

/// 一次请求里最多容忍多少行"不是 JSON"的噪音（D559）。
///
/// 很多 server 会往 stdout 打启动横幅，所以几行是正常的；但一直打就说明
/// 它没在按 MCP 说话——那种时候报"对面不是 MCP server"比报超时有用。
pub const MAX_STDIO_JUNK: usize = 200;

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
    ///
    /// **杀整棵进程树**（D559 / 审查 F-07）：`child.kill()` 只杀直接子进程，
    /// 而用户填的命令很可能是 `sh -c "npx ..."`——`sh` 死了，`npx` 与它下面的
    /// `node` 还活着，继续占着 stdout 管道，下一次连接就会读到上一次的残渣。
    ///
    /// 做法：起进程时把它放进**自己的进程组**（`setsid`），收尾时按组杀。
    pub fn close(&mut self) {
        if let Link::Stdio { child, .. } = &mut self.link {
            kill_tree(child);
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
    /// 调一个工具，返回**整份结果**（含图片块）。`call` 是它的文本版。
    pub fn call_raw(&mut self, tool: &str, arguments: Value) -> Result<Value, McpError> {
        let result = self.request(
            "tools/call",
            json!({ "name": tool, "arguments": arguments }),
        )?;
        if result.get("isError").and_then(Value::as_bool) == Some(true) {
            return Err(McpError::Server(text_of(&result)));
        }
        Ok(result)
    }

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
        // 同样按进程组杀（D559）：这一条是"出错收尾"，`sh -c` 下面的孙进程
        // 不收掉的话会一直占着 stderr 管道，下面那 500 ms 的读也会读到它的残渣。
        kill_tree(child);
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
        // 自己的进程组（D559）：收尾时按组杀，`sh -c` 下面的孙进程才收得掉。
        #[cfg(unix)]
        {
            use std::os::unix::process::CommandExt;
            // `setsid` 是 async-signal-safe 的，在 fork 与 exec 之间调它是安全的。
            unsafe {
                cmd.pre_exec(|| {
                    libc::setsid();
                    Ok(())
                });
            }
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
        //
        // 三条上限（D559 / 审查 F-07）：
        // - 单行 1 MiB：超了当协议错误，不把内存交给对面；
        // - 队列 256 行：满了就丢，而不是让读线程一直往内存里堆；
        // - 读的是 `take(MAX_STDIO_LINE + 1)`，所以"没有换行的无限输出"也会停。
        let (tx, rx) = mpsc::sync_channel(MAX_STDIO_QUEUE);
        std::thread::Builder::new()
            .name(format!("mcp-stdio-{}", server.id))
            .spawn(move || {
                let mut reader = BufReader::new(out);
                loop {
                    // `take` 给的是一个上限，读到就停：对面写一行 10 MB 时
                    // 我们只读 1 MiB 就判它坏了，而不是把 10 MB 收进来再判。
                    let mut line = String::new();
                    let read = (&mut reader)
                        .take((MAX_STDIO_LINE + 1) as u64)
                        .read_line(&mut line);
                    match read {
                        Ok(0) => break,
                        Ok(_) => {
                            if line.len() > MAX_STDIO_LINE {
                                let _ = tx.send(Err(format!(
                                    "server 输出了一行超过 {MAX_STDIO_LINE} 字节的内容，\
                                     不像 MCP 协议（这一行没有换行？）"
                                )));
                                break;
                            }
                            // `send` 在队列满时**阻塞**，而 `sync_channel` 的阻塞
                            // 会把这个线程按住——那正是我们要的：不再往内存里堆。
                            // 接收端被丢掉时 send 返回 Err，于是退出。
                            if tx.send(Ok(line)).is_err() {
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
                    endpoint: resolve(&server.url, frame.data.trim())?,
                    stream,
                });
            }
        }
    }
}

/// 杀掉一棵进程树（D559）。
///
/// 前提是 [`start_stdio`] 里用 `setsid` 把它放进了自己的进程组——那样
/// `killpg(-pgid)` 能一次收掉 `sh -c` 下面那一串。
///
/// 顺序：先 `SIGTERM`（让 server 有机会清自己的临时文件），给 200 ms，
/// 再 `SIGKILL`。最后一定要 `wait()`：不 wait 的话子进程会变成僵尸。
///
/// 非 Unix（Windows）没有进程组这一套，退回只杀直接子进程——
/// 这一条在 `notes/todo.md` 里记着，那条路上孙进程仍会存活。
fn kill_tree(child: &mut Child) {
    #[cfg(unix)]
    {
        let pid = child.id() as i32;
        if pid > 0 {
            // 负号 = 按进程组发。`setsid` 之后 pgid == pid。
            unsafe {
                libc::kill(-pid, libc::SIGTERM);
            }
            std::thread::sleep(std::time::Duration::from_millis(200));
            unsafe {
                libc::kill(-pid, libc::SIGKILL);
            }
        }
    }
    // 直接子进程也杀一次：万一 `setsid` 没生效（非 Unix、或者启动就失败了），
    // 至少这一层是干净的。
    let _ = child.kill();
    let _ = child.wait();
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
    // **总时限，不是每一行的时限**（D559 / 审查 F-07）。
    //
    // 以前每一轮循环都 `recv_timeout(timeout)`，收到任意一行非匹配行之后重新计时——
    // 于是一个持续吐心跳或垃圾行的 server 能让这次请求**永不超时**。
    // 现在记一个 deadline，每次按**剩余时间**等。
    let deadline = std::time::Instant::now() + timeout;
    let mut junk = 0usize;
    loop {
        let left = deadline.saturating_duration_since(std::time::Instant::now());
        if left.is_zero() {
            return Err(McpError::Offline(format!(
                "等对面回话超时（{} ms，其中 {junk} 行不是我们要的那条）",
                timeout.as_millis()
            )));
        }
        let line = match rx.recv_timeout(left) {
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
            // 但要数着：一直跳下去就是"对面不在按协议说话"，那条错误比超时更说得清。
            junk += 1;
            if junk > MAX_STDIO_JUNK {
                return Err(McpError::Protocol(format!(
                    "对面连续 {junk} 行都不是 JSON：不像 MCP server（看 stderr 里有没有报错）"
                )));
            }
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
/// 把 SSE 帧里的 `endpoint` 拼成真正要 POST 的地址（D560 / 审查 F-08）。
///
/// **绝对地址只允许同源**。以前这里对 `http://` / `https://` 开头的 endpoint 原样返回，
/// 而 `sse_post` 会把 `server.headers`（用户可能配了 `Authorization`）一起带过去——
/// 于是一个被劫持、或者配置错误的 SSE server 只要在 `endpoint` 帧里写一个自己的域名，
/// 就能让 App 把鉴权头发到第三方。那是个 SSRF + 凭据外泄的组合。
///
/// 判据：scheme + host + port 必须与配置里的 `base` 完全一致，否则拒绝。
/// 相对路径照旧拼到 origin 上——那是这个协议本来的用法。
fn resolve(base: &str, endpoint: &str) -> Result<String, McpError> {
    let endpoint = endpoint.trim();
    if endpoint.is_empty() {
        return Err(McpError::Protocol("SSE 的 endpoint 帧是空的".into()));
    }
    let origin = origin_of(base);
    if endpoint.starts_with("http://") || endpoint.starts_with("https://") {
        if origin_of(endpoint) != origin {
            return Err(McpError::Protocol(format!(
                "SSE 的 endpoint 指向了另一个来源（{endpoint}），配置的是 {base}：\
                 拒绝把请求头（可能含 Authorization）发过去"
            )));
        }
        return Ok(endpoint.to_string());
    }
    if endpoint.starts_with('/') {
        Ok(format!("{origin}{endpoint}"))
    } else {
        Ok(format!("{origin}/{endpoint}"))
    }
}

/// `scheme://host:port`（不含路径）。端口缺省时按 scheme 补 80 / 443——
/// 不补的话 `http://a.com/x` 与 `http://a.com:80/y` 会被判成不同来源。
fn origin_of(url: &str) -> String {
    let Some(at) = url.find("://") else {
        return url.to_string();
    };
    let scheme = &url[..at];
    let rest = &url[at + 3..];
    let authority = rest.split('/').next().unwrap_or(rest);
    // 用户信息（`user:pass@host`）不属于来源，去掉再比。
    let authority = authority.rsplit('@').next().unwrap_or(authority);
    if authority.contains(':') {
        format!("{scheme}://{authority}")
    } else {
        let port = if scheme.eq_ignore_ascii_case("https") {
            443
        } else {
            80
        };
        format!("{scheme}://{authority}:{port}")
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
///
/// **图片块不在这里落地**——它由 [`images_of`] 单独取出来交给上下文清单。
/// 这里对图片只说一句"还有一张图"，因为调用方（`McpToolAdapter`）会把它换成
/// "已加入上下文（第 N 份）"那一句更准确的话。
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
            // 图片：这里只留一个占位。真正的那一句由调用方按"加进去了没有"来写。
            "image" => out.push(IMAGE_PLACEHOLDER.to_string()),
            // `resource_link` 指着一份客户端可以自己取的东西。这一版不主动取
            // （取它要再发一次 `resources/read`，而那一层还没接），但**要说清**
            // 它是什么——模型据此决定值不值得让人去开。
            "resource_link" => {
                let name = item.get("name").and_then(Value::as_str).unwrap_or("");
                let mime = item.get("mimeType").and_then(Value::as_str).unwrap_or("");
                let uri = item.get("uri").and_then(Value::as_str).unwrap_or("");
                out.push(format!(
                    "[资源链接：{}{}{}]",
                    if name.is_empty() { "未命名" } else { name },
                    if mime.is_empty() {
                        String::new()
                    } else {
                        format!("（{mime}）")
                    },
                    if uri.is_empty() {
                        String::new()
                    } else {
                        format!(" {uri}")
                    },
                ));
            }
            other => out.push(format!(
                "[{} 块：这一版只显示文本]",
                if other.is_empty() { "未知" } else { other }
            )),
        }
    }
    out.join("\n")
}

/// 图片块在 `text_of` 里的占位。调用方拿到 [`images_of`] 之后把它替换掉。
pub const IMAGE_PLACEHOLDER: &str = "[图片]";

/// MCP 结果里的一张图。
///
/// # 协议形状（核对过，2026-12-12）
///
/// ```json
/// { "type": "image", "data": "<裸 base64>", "mimeType": "image/png" }
/// ```
///
/// 两个坑：
///
/// - `data` 是**裸 base64**，不是 `data:image/png;base64,…`。带了前缀的会在
///   客户端那一步校验失败（"Invalid tools/call result"）。
/// - `mimeType` 是**必填**。缺了不会默认成 PNG，而是整个块不合法。
///
/// 但这两条是**服务端**该守的规矩。我们这边是客户端，对面写错的时候要能容错：
/// 前缀剥掉、`mimeType` 缺了就按字节头猜（PNG/JPEG/WebP/GIF 四个魔数）。
/// 容错不是纵容——猜不出来就**不登记**，并说清"这一块看起来是图但认不出格式"。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct McpImage {
    /// 声明的 mime（可能是猜出来的）。
    pub mime: String,
    /// 原始字节。**已经解过 base64**。走链接那一份是空的。
    pub bytes: Vec<u8>,
    /// 这一块原本有没有 `mimeType`。没写的话回执里要提一句。
    pub declared_mime: bool,
    /// 这一块给的是**地址**而不是字节（D552）：`resource_link` 里的 `http(s)` uri，
    /// 或者 `image` 块里写了 `url` 而不是 `data` 的那些实现。
    ///
    /// 有值时 `bytes` 是空的。用不用它由 `remote_images` 决定：允许就直接把地址发出去，
    /// 不允许就下载下来转成字节（这一步在平台侧，core 不发网络请求）。
    pub url: Option<String>,
}

impl McpImage {
    /// 这一份是不是"只有地址"。
    pub fn is_link(&self) -> bool {
        self.url.is_some() && self.bytes.is_empty()
    }
}

/// 取出结果里所有的图片块。
///
/// 解不出来、或者认不出格式的那几块**跳过**（并计数）——一个坏块不该让整次调用失败，
/// 但也不能假装它不存在。调用方拿 `skipped` 说一句话。
///
/// **三种形状都认**（D552）：
///
/// | 块 | 取什么 |
/// |---|---|
/// | `{"type":"image","data":"<base64>"}` | 字节 |
/// | `{"type":"image","url":"https://…"}` | 地址 |
/// | `{"type":"resource_link","uri":"https://…","mimeType":"image/png"}` | 地址 |
///
/// 第三种是 MCP 里"这份东西客户端自己去取"的写法。以前它只被写成一行文字，
/// 模型看得见地址、看不见图——`remote_images` 那个开关就是为它准备的。
pub fn images_of(result: &Value) -> (Vec<McpImage>, usize) {
    let Some(items) = result.get("content").and_then(Value::as_array) else {
        return (Vec::new(), 0);
    };
    let mut images = Vec::new();
    let mut skipped = 0usize;
    for item in items {
        let kind = item.get("type").and_then(Value::as_str).unwrap_or("");
        // `resource_link` 只有在 mime 明确是图片时才算一张图；别的链接留给 `text_of`
        // 写那一行文字（PDF 之类，发不出去也不该悄悄消失）。
        let is_link_block = kind == "resource_link";
        if kind != "image" && !is_link_block {
            continue;
        }
        let declared = item
            .get("mimeType")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty());
        if is_link_block {
            let is_image = declared
                .map(|value| value.to_ascii_lowercase().starts_with("image/"))
                .unwrap_or(false);
            let uri = item
                .get("uri")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("");
            if !is_image || !is_fetchable(uri) {
                // 不是图片，或者不是我们能取的地址：留给 `text_of` 那一行。
                continue;
            }
            images.push(McpImage {
                mime: declared.unwrap_or("image/png").to_string(),
                bytes: Vec::new(),
                declared_mime: true,
                url: Some(uri.to_string()),
            });
            continue;
        }
        // 先看有没有 `url`（有的实现用这个字段给地址，而不是 `data`）。
        let linked = item
            .get("url")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| is_fetchable(value));
        if let Some(url) = linked {
            if item
                .get("data")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("")
                .is_empty()
            {
                images.push(McpImage {
                    mime: declared.unwrap_or("image/png").to_string(),
                    bytes: Vec::new(),
                    declared_mime: declared.is_some(),
                    url: Some(url.to_string()),
                });
                continue;
            }
        }
        let Some(raw) = item.get("data").and_then(Value::as_str) else {
            skipped += 1;
            continue;
        };
        // 容错一：剥掉 `data:…;base64,` 前缀。对面写成数据 URL 的不少。
        let bare = match raw.split_once(";base64,") {
            Some((_, tail)) => tail,
            None => raw,
        };
        // 空白与换行不该让解码失败（有的实现按 76 列折行）。
        let cleaned: String = bare.chars().filter(|ch| !ch.is_whitespace()).collect();
        let Some(bytes) = crate::base64::decode(&cleaned) else {
            skipped += 1;
            continue;
        };
        if bytes.is_empty() {
            skipped += 1;
            continue;
        }
        // 容错二：`mimeType` 缺了或者明显不对时按魔数猜。
        let mime = match declared {
            // 声明了就用它，但要它确实是 `image/*`：`application/octet-stream`
            // 那种在请求体里会被端点拒掉。
            Some(value) if value.to_ascii_lowercase().starts_with("image/") => value.to_string(),
            _ => match sniff_image_mime(&bytes) {
                Some(guessed) => guessed.to_string(),
                None => {
                    skipped += 1;
                    continue;
                }
            },
        };
        images.push(McpImage {
            mime,
            bytes,
            declared_mime: declared.is_some(),
            url: None,
        });
    }
    (images, skipped)
}

/// 这个地址能不能直接交给上游（D552）。
///
/// 只认 `http(s)`：`file:` 与 `data:` 不是"远程链接"，把它们当链接发出去，
/// 上游那边要么拒、要么把它当成一段普通文本。
fn is_fetchable(uri: &str) -> bool {
    let lower = uri.trim().to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

/// 按魔数认格式。只认我们后面真会发出去的那四种。
///
/// 不认 SVG：它是文本、能带脚本，而端点那边对 `image/svg+xml` 的支持参差不齐。
fn sniff_image_mime(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(&[0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a]) {
        return Some("image/png");
    }
    if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        return Some("image/jpeg");
    }
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some("image/webp");
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return Some("image/gif");
    }
    None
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
        // 拿**整份结果**，不是文本：图片块要单独取出来落进上下文（D550）。
        let called = client.call_raw(&self.tool.name, arguments.clone());
        client.close();
        let result = match called {
            Ok(result) => result,
            Err(error) => return ToolOutcome::failed(format!("{}：{error}", self.tool.name)),
        };
        let mut text = text_of(&result);
        let (images, skipped) = images_of(&result);
        if images.is_empty() {
            // 没有图：把跳过的那几块说清楚，别让模型以为结果就这么点。
            if skipped > 0 {
                text.push_str(&format!(
                    "\n（另外 {skipped} 块图片没能取出来：数据不是合法 base64，或者格式认不出）"
                ));
            }
            return ToolOutcome::ok(text);
        }
        // 有图：逐张落盘并登记。**一张失败不拦其余**——工具已经跑完了，
        // 把能用的那几张给出去比整次失败有用。
        let Some(dir) = ctx.chat_images else {
            return ToolOutcome::ok(format!(
                "{text}\n\n（这个会话没有附件目录，{n} 张图没进上下文）",
                n = images.len()
            ));
        };
        let Some(session) = ctx.call_session else {
            return ToolOutcome::ok(format!(
                "{text}\n\n（没有会话上下文，{n} 张图没进上下文）",
                n = images.len()
            ));
        };
        let limits = ctx.media_limits;
        let room = crate::images::room_of(ctx.image_temp_limit);
        // 这一批的批次号：**同一会话里每次调用都要换**，否则第二次调用会生成
        // 又一个 `mcp-…-1.png`，把上一轮那张覆盖掉（清单里两条指同一个文件）。
        let batch = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|span| span.subsec_millis() ^ ((span.as_secs() as u32) << 8))
            .unwrap_or(0);
        let mut lines: Vec<String> = Vec::new();
        for (index, image) in images.iter().enumerate() {
            // 链接形态（D552）：字节在别人的服务器上，我们手上只有地址。
            //
            // 分两种走法，判据是用户那一格 `remote_images`：
            // - **开**：按链接登记进清单，发请求时 `image_url` 直接给地址。
            //   不下载、不 base64——那本来就是这条路的全部意义。
            // - **关**：**不登记**，只在回执里说一句。静默丢掉会让模型以为它看过那张图；
            //   悄悄下载下来又违背了用户"不发远程链接"的意思（下载也是一次对外请求）。
            if image.is_link() {
                let url = image.url.clone().unwrap_or_default();
                if !ctx.remote_images {
                    lines.push(format!(
                        "第 {} 张没进上下文：这一份是远程链接（{url}），\
                         而「远程图片链接」那一格是关着的。\
                         要用它：到模型编辑页打开那一格，或者让它把字节直接发过来。",
                        index + 1
                    ));
                    continue;
                }
                match crate::view_media::adopt_link(crate::view_media::AdoptLink {
                    session,
                    mime: &image.mime,
                    url: &url,
                    index: index + 1,
                    batch,
                    limits,
                    room,
                    media: ctx.media,
                }) {
                    Ok(adopted) => lines.push(format!(
                        "第 {} 张（{}）：{}",
                        index + 1,
                        image.mime,
                        adopted.note()
                    )),
                    Err(message) => lines.push(format!("第 {} 张没进上下文：{message}", index + 1)),
                }
                continue;
            }
            // **落盘之前**过一遍尺寸处理（D550）：平台侧按用户的设置压。
            //
            // 为什么在落盘前：清单里只有文件名，发请求时按名字读字节。
            // 落盘之后才压的话，压过的字节和盘上那份就不一致了——
            // 而"盘上那份"才是真正发出去的东西。
            //
            // 钩子返回 `None`（没装、解码失败、压完更大）就照原样用。
            let (mime, bytes) = match crate::image_shrink::apply(&image.mime, &image.bytes) {
                Some((mime, bytes)) => (mime, bytes),
                None => (image.mime.clone(), image.bytes.clone()),
            };
            match crate::view_media::adopt(crate::view_media::Adopt {
                session,
                dir,
                mime: &mime,
                bytes: &bytes,
                index: index + 1,
                batch,
                limits,
                room,
                media: ctx.media,
            }) {
                Ok(adopted) => {
                    let mut line =
                        format!("第 {} 张（{}）：{}", index + 1, image.mime, adopted.note());
                    // 对面没写 `mimeType` 的话说一句：我们自己猜的，猜错了要能看出来。
                    if !image.declared_mime {
                        line.push_str("\n（这一块没写 mimeType，格式是按字节头猜的）");
                    }
                    lines.push(line);
                }
                Err(message) => lines.push(format!("第 {} 张没进上下文：{message}", index + 1)),
            }
        }
        if skipped > 0 {
            lines.push(format!(
                "另外 {skipped} 块图片没能取出来（不是合法 base64，或格式认不出）"
            ));
        }
        // 把 `text_of` 里那几个占位换成"这一张的下场"。
        let mut replaced = 0usize;
        while replaced < lines.len() && text.contains(IMAGE_PLACEHOLDER) {
            text = text.replacen(IMAGE_PLACEHOLDER, &lines[replaced], 1);
            replaced += 1;
        }
        // 剩下的占位（图比占位多，或者文字里本来没有占位）统一追加在末尾。
        if replaced < lines.len() {
            let rest: Vec<&str> = lines[replaced..].iter().map(String::as_str).collect();
            if !text.is_empty() {
                text.push_str("\n\n");
            }
            text.push_str(&rest.join("\n"));
        }
        ToolOutcome::ok(text)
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

    // ---- D559：stdio 的三条上限与进程树（审查 F-07）----

    /// 一个往 stdout 打指定内容的 stdio server（用 `sh -c` 起，模拟用户的真实配法）。
    fn stdio_server(script: &str) -> McpServer {
        let mut server = server(McpTransport::Stdio);
        server.command = "sh".into();
        server.args = vec!["-c".into(), script.into()];
        server.timeout = Duration::from_millis(600);
        server
    }

    #[test]
    fn an_endless_line_is_rejected_instead_of_eaten() {
        // 一行 4 MiB、没有换行：以前 `read_line` 会一直收，内存跟着涨。
        //
        // 直接测 `start_stdio`：握手要求对面回一句像样的 `initialize`，
        // 而这几种"坏 server"本来就不按协议说话——走 `connect` 会在握手那一步
        // 就因为别的原因失败，测不到这一条。
        let server = stdio_server("head -c 4000000 /dev/zero | tr '\\0' 'x'");
        let link = McpClient::start_stdio(&server).expect("进程该起来");
        let Link::Stdio { rx, .. } = link else {
            panic!("该是 stdio");
        };
        let error = read_stdio_until(&rx, 1, Duration::from_secs(5)).expect_err("超长单行必须报错");
        let text = error.to_string();
        assert!(
            text.contains("超过") || text.contains("不像 MCP"),
            "错误要说清是行长问题：{text}"
        );
    }

    #[test]
    fn junk_lines_do_not_extend_the_deadline_forever() {
        // 一直吐非 JSON 的行：以前每一行都会把超时重新计时，这次请求永不超时。
        // 现在按**总时限**等——判据是它真的在 5 秒内收住（时限 1 秒）。
        let server = stdio_server("while true; do echo 'not json'; sleep 0.01; done");
        let link = McpClient::start_stdio(&server).expect("进程该起来");
        let Link::Stdio { mut child, rx, .. } = link else {
            panic!("该是 stdio");
        };
        let started = std::time::Instant::now();
        let error =
            read_stdio_until(&rx, 1, Duration::from_millis(1000)).expect_err("不该拿到结果");
        let elapsed = started.elapsed();
        kill_tree(&mut child);
        assert!(
            elapsed < Duration::from_secs(5),
            "这一次用了 {elapsed:?}，说明时限被逐行重置了"
        );
        let text = error.to_string();
        assert!(
            text.contains("超时") || text.contains("不像 MCP"),
            "错误要说清原因：{text}"
        );
    }

    #[cfg(unix)]
    #[test]
    fn closing_kills_the_whole_process_group() {
        // `sh -c` 下面再起一个孙进程；收尾之后它必须也没了。
        // 以前只 kill 直接子进程，`sleep` 会活下来继续占着管道。
        let dir = tempfile::tempdir().unwrap();
        let pid_file = dir.path().join("grandchild.pid");
        let script = format!("sleep 30 & echo $! > {}; wait", pid_file.display());
        let server = stdio_server(&script);
        let link = McpClient::start_stdio(&server).expect("进程该起来");
        let Link::Stdio { mut child, .. } = link else {
            panic!("该是 stdio");
        };

        // 等孙进程把 pid 写出来。
        let mut pid = String::new();
        for _ in 0..50 {
            if let Ok(text) = std::fs::read_to_string(&pid_file) {
                if !text.trim().is_empty() {
                    pid = text.trim().to_string();
                    break;
                }
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        let pid: i32 = pid.parse().expect("孙进程该写出 pid");
        assert!(
            unsafe { libc::kill(pid, 0) == 0 },
            "孙进程 {pid} 该是先活着的"
        );

        kill_tree(&mut child);
        // SIGKILL 之后进程可能还在僵尸态一小会儿，给一点时间再判。
        std::thread::sleep(Duration::from_millis(300));
        let alive = unsafe { libc::kill(pid, 0) == 0 };
        let state = std::fs::read_to_string(format!("/proc/{pid}/stat"))
            .ok()
            .and_then(|text| text.split_whitespace().nth(2).map(str::to_string));
        assert!(
            !alive || state.as_deref() == Some("Z"),
            "孙进程 {pid} 还活着（state={state:?}）——进程组没被杀掉"
        );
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
        // 图片块留一个占位（D550）：真正那一句由适配器按"加进去了没有"来写，
        // 而 `call` 这条纯文本的路只说"这里有一张图"。
        assert!(text.contains(IMAGE_PLACEHOLDER), "{text}");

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
            resolve("http://127.0.0.1:3000/sse", "/messages?sessionId=abc").unwrap(),
            "http://127.0.0.1:3000/messages?sessionId=abc"
        );
        // 相对路径没有前导斜杠时也能拼。
        assert_eq!(resolve("http://a:1", "m").unwrap(), "http://a:1/m");
    }

    // ---- D560：endpoint 只许同源（审查 F-08）----
    //
    // 以前绝对地址原样返回，而 `sse_post` 会把 `server.headers`（可能含
    // `Authorization`）一起带过去。一个被劫持或配置错误的 SSE server 只要在
    // `endpoint` 帧里写自己的域名，就能让 App 把鉴权头发到第三方。

    #[test]
    fn an_absolute_endpoint_on_another_origin_is_refused() {
        let error = resolve("http://a/sse", "https://b/messages").expect_err("跨源绝对地址必须拒");
        assert!(
            error.to_string().contains("另一个来源"),
            "错误要说清原因：{error}"
        );
    }

    #[test]
    fn an_absolute_endpoint_on_the_same_origin_is_allowed() {
        // 同源（含默认端口）照旧可用：那是协议允许的写法，不少 server 就这么回。
        assert_eq!(
            resolve(
                "http://127.0.0.1:3000/sse",
                "http://127.0.0.1:3000/messages"
            )
            .unwrap(),
            "http://127.0.0.1:3000/messages"
        );
        // 端口缺省按 scheme 补：`https://a.com` 与 `https://a.com:443` 是同一个来源。
        assert_eq!(
            resolve("https://a.com/sse", "https://a.com:443/m").unwrap(),
            "https://a.com:443/m"
        );
    }

    #[test]
    fn an_empty_endpoint_is_a_protocol_error() {
        assert!(resolve("http://a/sse", "   ").is_err());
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

#[cfg(test)]
mod image_tests {
    use super::*;

    /// 一张真的 1×1 PNG（67 字节）。用它而不是随便几个字节：
    /// 魔数要能认出来，`adopt` 那条路也真的会写盘。
    const PNG: &[u8] = &[
        0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f,
        0x15, 0xc4, 0x89, 0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63, 0x00,
        0x01, 0x00, 0x00, 0x05, 0x00, 0x01, 0x0d, 0x0a, 0x2d, 0xb4, 0x00, 0x00, 0x00, 0x00, 0x49,
        0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
    ];

    fn b64(bytes: &[u8]) -> String {
        crate::base64::encode(bytes)
    }

    fn result(blocks: Value) -> Value {
        json!({ "content": blocks })
    }

    // ---- 取图 ----

    #[test]
    fn an_image_block_is_decoded() {
        let value = result(json!([
            { "type": "image", "data": b64(PNG), "mimeType": "image/png" },
            { "type": "text", "text": "看这张" }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images.len(), 1);
        assert_eq!(images[0].mime, "image/png");
        assert_eq!(images[0].bytes, PNG);
        assert!(images[0].declared_mime);
    }

    #[test]
    fn two_images_keep_their_order() {
        // WinMCP 的 screenshot 会返回两张（主图 + 放大图）。顺序不能乱：
        // 回执里"第 1 张是完整画面、第 2 张是放大图"这句话靠的就是它。
        let value = result(json!([
            { "type": "image", "data": b64(PNG), "mimeType": "image/png" },
            { "type": "image", "data": b64(PNG), "mimeType": "image/png" },
            { "type": "text", "text": "第 2 张是放大图" }
        ]));
        let (images, _) = images_of(&value);
        assert_eq!(images.len(), 2);
    }

    #[test]
    fn a_data_url_prefix_is_tolerated() {
        // 服务端写成 `data:image/png;base64,…` 是常见错误（协议要裸 base64）。
        // 我们是客户端：能解就解，不为对端的笔误让用户丢一张图。
        let value = result(json!([
            { "type": "image", "data": format!("data:image/png;base64,{}", b64(PNG)), "mimeType": "image/png" }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images[0].bytes, PNG);
    }

    #[test]
    fn wrapped_base64_is_tolerated() {
        // 有的实现按 76 列折行。换行不该让解码失败。
        let encoded = b64(PNG);
        let mut wrapped = String::new();
        for chunk in encoded.as_bytes().chunks(20) {
            wrapped.push_str(std::str::from_utf8(chunk).expect("base64 是 ASCII"));
            wrapped.push('\n');
        }
        let value = result(json!([
            { "type": "image", "data": wrapped, "mimeType": "image/png" }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images[0].bytes, PNG);
    }

    #[test]
    fn a_missing_mime_is_guessed_from_the_magic() {
        // `mimeType` 是必填字段，但对面漏了的时候不能整块丢掉。
        let value = result(json!([{ "type": "image", "data": b64(PNG) }]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images[0].mime, "image/png");
        assert!(!images[0].declared_mime, "要记下这是猜的");
    }

    #[test]
    fn a_bogus_mime_falls_back_to_the_magic() {
        // `application/octet-stream` 在请求体里会被端点拒掉。
        let value = result(json!([
            { "type": "image", "data": b64(PNG), "mimeType": "application/octet-stream" }
        ]));
        let (images, _) = images_of(&value);
        assert_eq!(images[0].mime, "image/png");
    }

    #[test]
    fn jpeg_is_sniffed() {
        let jpeg = [0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46];
        let value = result(json!([{ "type": "image", "data": b64(&jpeg) }]));
        let (images, _) = images_of(&value);
        assert_eq!(images[0].mime, "image/jpeg");
    }

    #[test]
    fn webp_is_sniffed() {
        let mut webp = b"RIFF".to_vec();
        webp.extend_from_slice(&[0, 0, 0, 0]);
        webp.extend_from_slice(b"WEBP");
        let value = result(json!([{ "type": "image", "data": b64(&webp) }]));
        let (images, _) = images_of(&value);
        assert_eq!(images[0].mime, "image/webp");
    }

    #[test]
    fn garbage_is_skipped_and_counted() {
        // 协议不校验字节是不是真图。认不出的要跳过并计数——不能假装没有。
        let value = result(json!([
            { "type": "image", "data": b64(b"not an image at all") },
            { "type": "image", "data": b64(PNG), "mimeType": "image/png" }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 1);
        assert_eq!(images.len(), 1, "好的那一张照样要拿到");
    }

    #[test]
    fn bad_base64_is_skipped() {
        let value = result(json!([{ "type": "image", "data": "!!!!" }]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 1);
        assert!(images.is_empty());
    }

    #[test]
    fn an_empty_payload_is_skipped() {
        let value = result(json!([{ "type": "image", "data": "", "mimeType": "image/png" }]));
        let (_, skipped) = images_of(&value);
        assert_eq!(skipped, 1);
    }

    #[test]
    fn text_and_links_still_come_through() {
        let value = result(json!([
            { "type": "text", "text": "一句说明" },
            { "type": "resource_link", "uri": "chart://x", "name": "c.png", "mimeType": "image/png" }
        ]));
        let text = text_of(&value);
        assert!(text.contains("一句说明"), "{text}");
        assert!(text.contains("资源链接"), "{text}");
        assert!(text.contains("c.png"), "{text}");
    }

    #[test]
    fn the_placeholder_is_left_for_the_caller() {
        // `text_of` 只留占位；"加进去了没有"那句话由适配器写。
        let value = result(json!([
            { "type": "image", "data": b64(PNG), "mimeType": "image/png" }
        ]));
        assert_eq!(text_of(&value), IMAGE_PLACEHOLDER);
    }

    // ---- 链接形态的图（D552） ----

    /// `resource_link` 指着图片：以前只写成一行文字，现在要能被认出来是一张图。
    #[test]
    fn a_resource_link_to_an_image_is_a_link_image() {
        let value = result(json!([
            {
                "type": "resource_link",
                "uri": "https://cdn.example/chart.png",
                "name": "chart.png",
                "mimeType": "image/png"
            }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images.len(), 1, "{images:?}");
        assert!(images[0].is_link());
        assert_eq!(
            images[0].url.as_deref(),
            Some("https://cdn.example/chart.png")
        );
        assert_eq!(images[0].mime, "image/png");
        assert!(images[0].bytes.is_empty(), "链接形态不带字节");
    }

    /// 不是图片的 `resource_link` 不算一张图：它该留给 `text_of` 写成一行文字。
    #[test]
    fn a_resource_link_to_a_pdf_is_not_an_image() {
        let value = result(json!([
            { "type": "resource_link", "uri": "https://x/a.pdf", "mimeType": "application/pdf" }
        ]));
        let (images, _) = images_of(&value);
        assert!(images.is_empty(), "{images:?}");
        // 文字那一支仍然写得出它是什么。
        assert!(text_of(&value).contains("a.pdf"));
    }

    /// `file:` / `data:` 不是"远程链接"：发出去上游要么拒、要么当普通文本。
    #[test]
    fn a_non_http_uri_is_not_taken_as_a_link() {
        let value = result(json!([
            { "type": "resource_link", "uri": "file:///etc/passwd", "mimeType": "image/png" }
        ]));
        let (images, _) = images_of(&value);
        assert!(images.is_empty(), "{images:?}");
    }

    /// 有的实现在 `image` 块里用 `url` 而不是 `data`。那也是链接形态。
    #[test]
    fn an_image_block_with_a_url_and_no_data_is_a_link() {
        let value = result(json!([
            { "type": "image", "url": "https://cdn.example/b.jpg", "mimeType": "image/jpeg" }
        ]));
        let (images, skipped) = images_of(&value);
        assert_eq!(skipped, 0);
        assert_eq!(images.len(), 1, "{images:?}");
        assert!(images[0].is_link());
        assert_eq!(images[0].url.as_deref(), Some("https://cdn.example/b.jpg"));
    }

    /// `data` 与 `url` 同时有时**优先 data**：字节在手，没有理由再走一次网络。
    #[test]
    fn bytes_win_when_a_block_has_both_data_and_url() {
        let value = result(json!([
            {
                "type": "image",
                "data": b64(PNG),
                "url": "https://cdn.example/c.png",
                "mimeType": "image/png"
            }
        ]));
        let (images, _) = images_of(&value);
        assert_eq!(images.len(), 1);
        assert!(!images[0].is_link());
        assert_eq!(images[0].bytes, PNG);
        assert!(images[0].url.is_none());
    }
}

/// 适配器**整条路**的测试（D550）：假的 MCP 服务器回一张图，走完
/// `invoke` → 解码 → 落盘 → 进上下文清单 → 回执。
#[cfg(test)]
mod adapter_image_tests {
    use super::*;
    use crate::provider::ProviderCapabilities;
    use crate::tools::{Tool, ToolContext};

    const PNG: &[u8] = &[
        0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f,
        0x15, 0xc4, 0x89, 0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63, 0x00,
        0x01, 0x00, 0x00, 0x05, 0x00, 0x01, 0x0d, 0x0a, 0x2d, 0xb4, 0x00, 0x00, 0x00, 0x00, 0x49,
        0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
    ];

    /// 一个按顺序回话的假传输。
    struct Scripted {
        replies: std::sync::Mutex<std::collections::VecDeque<String>>,
    }

    impl Transport for Scripted {
        fn execute(
            &self,
            _request: HttpRequest,
        ) -> Result<crate::transport::HttpResponse, crate::transport::TransportError> {
            let body = self
                .replies
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| "{}".to_string());
            Ok(crate::transport::HttpResponse {
                status: 200,
                headers: vec![("Content-Type".into(), "application/json".into())],
                body: Box::new(std::io::Cursor::new(body.into_bytes())),
            })
        }
    }

    fn server_row() -> McpRegistration {
        McpRegistration {
            server: McpServer {
                id: "shot".into(),
                transport: McpTransport::Http,
                url: "http://127.0.0.1:9/mcp".into(),
                headers: Vec::new(),
                command: String::new(),
                args: Vec::new(),
                cwd: None,
                env: BTreeMap::new(),
                shell: McpShell::System,
                argv_prefix: Vec::new(),
                env_remove: Vec::new(),
                timeout: Duration::from_secs(5),
            },
            tools: vec![McpToolEntry {
                name: "screenshot".into(),
                description: "截一张图".into(),
                input_schema: json!({ "type": "object", "properties": {} }),
            }],
        }
    }

    /// 一次完整连接的三个回包：`initialize`（id 1）→ 通知（无回包，给一包空的）→ `tools/call`（id 2）。
    ///
    /// 适配器每次调用都会**重新连一次**（`McpClient::connect`），所以这三步每次都要给。
    /// id 必须对上：客户端按 id 对回包，错一个就报"可能是另一条请求的响应"。
    /// 注意 `connect` 只做 handshake，**不列工具**——清单是界面 probe 回来的那一份。
    fn replies(content: Value) -> Scripted {
        let handshake = json!({
            "jsonrpc": "2.0", "id": 1,
            "result": { "protocolVersion": "2024-11-05", "serverInfo": { "name": "fake" } }
        });
        // 通知**不占 id**（它没有回包），所以 `tools/call` 是 2。
        let called = json!({
            "jsonrpc": "2.0", "id": 2,
            "result": { "content": content }
        });
        Scripted {
            replies: std::sync::Mutex::new(
                vec![handshake.to_string(), String::new(), called.to_string()].into(),
            ),
        }
    }

    fn capabilities() -> ProviderCapabilities {
        ProviderCapabilities {
            images: true,
            ..ProviderCapabilities::openai_like()
        }
    }

    #[test]
    fn an_image_from_a_tool_lands_in_the_context() {
        let fake = replies(json!([
            { "type": "image", "data": crate::base64::encode(PNG), "mimeType": "image/png" },
            { "type": "text", "text": "本图 1920x1080" }
        ]));
        let row = server_row();
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        let dir = tempfile::tempdir().expect("临时目录");
        let policy = crate::policy::AssistantPolicy::locked_down();
        let caps = capabilities();
        let ctx = ToolContext::new(&policy, None)
            .with_transport(Some(&fake))
            .with_images(Some(dir.path()), crate::images::MediaLimits::default())
            .with_call_session("mcp-image-session")
            .with_media(Some(&caps));
        crate::images::clear("mcp-image-session");

        let outcome = adapter.invoke(&json!({}), &ctx);
        let text = match outcome {
            crate::tools::ToolOutcome::Ok { text, .. } => text,
            other => panic!("该成：{other:?}"),
        };
        // 回执里既要有工具自己那段文字，也要说清图的下场。
        assert!(text.contains("1920x1080"), "{text}");
        assert!(text.contains("已加入上下文"), "{text}");
        // 清单里有一份，而且**盘上真的有那个文件**。
        //
        // 文件名带批次（`mcp-<批次>-<序号>`，D551），所以这里从清单里取名字，
        // 不硬编码——硬编码的话每换一次命名规则这条测试就红一次，而它想验的
        // 是"清单里的每一项都读得到字节"。
        let listed = crate::images::list("mcp-image-session");
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].mime, "image/png");
        assert_eq!(
            std::fs::read(dir.path().join(&listed[0].file)).expect("盘上该有"),
            PNG
        );
        crate::images::clear("mcp-image-session");
    }

    #[test]
    fn a_model_that_cannot_take_images_still_gets_the_text() {
        let fake = replies(json!([
            { "type": "image", "data": crate::base64::encode(PNG), "mimeType": "image/png" },
            { "type": "text", "text": "本图 800x600" }
        ]));
        let row = server_row();
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        let dir = tempfile::tempdir().expect("临时目录");
        let policy = crate::policy::AssistantPolicy::locked_down();
        let caps = ProviderCapabilities {
            images: false,
            ..ProviderCapabilities::openai_like()
        };
        let ctx = ToolContext::new(&policy, None)
            .with_transport(Some(&fake))
            .with_images(Some(dir.path()), crate::images::MediaLimits::default())
            .with_call_session("mcp-no-image")
            .with_media(Some(&caps));
        crate::images::clear("mcp-no-image");

        let outcome = adapter.invoke(&json!({}), &ctx);
        let text = match outcome {
            crate::tools::ToolOutcome::Ok { text, .. } => text,
            other => panic!("该成：{other:?}"),
        };
        // 工具跑完了，文字照样要给；图进不去要说清为什么。
        assert!(text.contains("800x600"), "{text}");
        assert!(text.contains("收不了图片"), "{text}");
        assert!(crate::images::list("mcp-no-image").is_empty());
    }

    #[test]
    fn a_result_without_images_is_unchanged() {
        let fake = replies(json!([{ "type": "text", "text": "只有文字" }]));
        let row = server_row();
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        let policy = crate::policy::AssistantPolicy::locked_down();
        let ctx = ToolContext::new(&policy, None).with_transport(Some(&fake));
        let outcome = adapter.invoke(&json!({}), &ctx);
        let text = match outcome {
            crate::tools::ToolOutcome::Ok { text, .. } => text,
            other => panic!("该成：{other:?}"),
        };
        assert_eq!(text, "只有文字");
    }

    /// 链接形态（D552）：`remote_images` 关着时**不进清单**，只在回执里说一句。
    ///
    /// 判据是"用户那一格"而不是"我们能不能下载"：下载也是一次对外请求，
    /// 关着的意思就是"别替我发这个请求"。
    #[test]
    fn a_link_is_refused_when_remote_images_is_off() {
        let fake = replies(json!([
            { "type": "resource_link", "uri": "https://cdn.example/a.png", "mimeType": "image/png" }
        ]));
        let row = server_row();
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        let dir = tempfile::tempdir().expect("临时目录");
        let policy = crate::policy::AssistantPolicy::locked_down();
        let caps = capabilities();
        let ctx = ToolContext::new(&policy, None)
            .with_transport(Some(&fake))
            .with_images(Some(dir.path()), crate::images::MediaLimits::default())
            .with_call_session("mcp-link-off")
            .with_media(Some(&caps));
        crate::images::clear("mcp-link-off");

        let outcome = adapter.invoke(&json!({}), &ctx);
        let text = match outcome {
            crate::tools::ToolOutcome::Ok { text, .. } => text,
            other => panic!("该成：{other:?}"),
        };
        assert!(text.contains("没进上下文"), "{text}");
        assert!(text.contains("远程图片链接"), "要说清是哪一格: {text}");
        assert!(text.contains("https://cdn.example/a.png"), "{text}");
        assert!(
            crate::images::list("mcp-link-off").is_empty(),
            "关着时一份都不该登记"
        );
        assert!(
            std::fs::read_dir(dir.path())
                .map(|mut d| d.next().is_none())
                .unwrap_or(false),
            "关着时也不该往盘上写东西"
        );
    }

    /// 开着时：进清单，而且是**链接形态**（没有落盘、没有字节）。
    #[test]
    fn a_link_lands_as_a_link_when_remote_images_is_on() {
        let fake = replies(json!([
            { "type": "resource_link", "uri": "https://cdn.example/b.png", "mimeType": "image/png" }
        ]));
        let row = server_row();
        let adapter = McpToolAdapter::new(&row, &row.tools[0]);
        let dir = tempfile::tempdir().expect("临时目录");
        let policy = crate::policy::AssistantPolicy::locked_down();
        let caps = capabilities();
        let ctx = ToolContext::new(&policy, None)
            .with_transport(Some(&fake))
            .with_images(Some(dir.path()), crate::images::MediaLimits::default())
            .with_call_session("mcp-link-on")
            .with_media(Some(&caps))
            .with_remote_images(true);
        crate::images::clear("mcp-link-on");

        let outcome = adapter.invoke(&json!({}), &ctx);
        let text = match outcome {
            crate::tools::ToolOutcome::Ok { text, .. } => text,
            other => panic!("该成：{other:?}"),
        };
        assert!(text.contains("已加入上下文"), "{text}");

        let listed = crate::images::list("mcp-link-on");
        assert_eq!(listed.len(), 1, "{listed:?}");
        assert_eq!(listed[0].url.as_deref(), Some("https://cdn.example/b.png"));
        assert_eq!(listed[0].bytes, 0, "链接形态没有字节数");
        assert!(
            std::fs::read_dir(dir.path())
                .map(|mut d| d.next().is_none())
                .unwrap_or(false),
            "链接形态不落盘"
        );
        crate::images::clear("mcp-link-on");
    }
}
