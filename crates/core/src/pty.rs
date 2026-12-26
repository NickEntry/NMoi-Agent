//! 持久 PTY（D477）：一个真终端，不是「一行命令跑一次」。
//!
//! # 为什么必须换掉 D395 那一套
//!
//! D395 是「`sh -c 命令` → 收两个流 → 进程结束」：一行一条，做完就完了。
//! 它跑不了三类东西，而这三类正是用户要的（2026-11-30「反正是做成 termux 那种交互」）：
//!
//! 1. **要输入的**：`read`、`sudo` 的密码、`ssh` 的确认——stdin 是管道，
//!    只有控制字节能进去，"打的字"进不去；
//! 2. **要 TTY 的**：`vim` `top` `htop` 这类全屏程序，非 TTY 时它们直接报错或者换降级模式；
//! 3. **要持续状态的**：`cd` 换个目录、`export` 一个变量——每条命令一个进程，`cd` 完就没了。
//!
//! # 这一层做什么
//!
//! - `forkpty` 开主/从设备，子进程把从设备当 0/1/2，然后 `execve` 真 shell；
//! - 一个读线程把主设备的字节**原样**收进环形缓冲（不解释——解释是界面那边的事）；
//! - 写入、改窗口大小（`TIOCSWINSZ`）、关闭（先 SIGHUP 再 SIGKILL 进程组）。
//!
//! # 这一层**不**做什么
//!
//! 不解释转义序列。`\x1b[31m` 就是一串字节，原样交出去。把 VT 解析放在界面侧
//! （Kotlin）是因为那是"画面"的一部分：同一个字节流，不同的窗口大小要重排、
//! 要能滚回历史、要能选中复制——那些都是视图的事。
//!
//! # 子进程那一侧的三条纪律
//!
//! `fork` 之后只有**异步信号安全**的函数能调。这个进程是多线程的（读线程、别的会话），
//! 在子进程里 `malloc` 会跟别的线程抢一把可能已被持有的锁，然后卡死在那儿。
//! 所以：argv / envp / cwd 全在 `fork` **之前**拼好，子进程里只调
//! `chdir` / `execve` / `_exit` —— 三个都是异步信号安全的，且都不分配内存。

use std::collections::BTreeMap;
use std::ffi::CString;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use serde::{Deserialize, Serialize};

/// 环形缓冲最多留多少字节。
///
/// 256 KiB 是一个够用的上限：一屏 xterm 全屏重画约 2 KB，256 KiB 相当于
/// 一百多屏的历史。再多的部分**丢掉**并如实告诉调用方（`dropped`），
/// 而不是无声截断——界面据此决定"从头重画"还是"接着画"。
pub const MAX_BUFFER: usize = 256 * 1024;

#[derive(Debug, thiserror::Error)]
pub enum PtyError {
    #[error("起不了终端：{0}")]
    Spawn(String),
    #[error("没有这个会话：{0}")]
    Missing(String),
    #[error("写不进去：{0}")]
    Io(String),
    #[error("参数不对：{0}")]
    Bad(String),
}

/// 开一扇终端要什么。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PtySpec {
    /// 工作目录。子进程起来之后先 `chdir` 到这里。
    pub cwd: String,
    /// 程序 + 参数。**第一个是程序本身**（绝对路径最稳）。
    ///
    /// 为什么不是一条 shell 命令串：`forkpty` 之后只做 `execve`，不再过一层 shell。
    /// 想过 shell 就让调用方自己写 `["sh", "-lc", "命令"]`——那样"到底谁在解释这条命令"
    /// 是可见的，而 `sh -c` 悄悄包一层会让引号与通配符的行为对不上。
    pub argv: Vec<String>,
    /// 额外的环境变量（覆盖同名）。`TERM` 至少要是 `xterm-256color`，
    /// 否则 `vim` 与 `opencode` 这类程序会关掉颜色、甚至走降级渲染。
    #[serde(default)]
    pub env: BTreeMap<String, String>,
    /// 要从继承来的环境里**摘掉**的变量名（D502）。
    ///
    /// 为什么需要它、而不是把值覆盖成空串：`LD_PRELOAD` / `LD_LIBRARY_PATH` 指向
    /// rootfs 里的 glibc 时，bionic 编的 `/system/bin/sh` 会在 `execve` 那一刻
    /// `CANNOT LINK EXECUTABLE`——而"设置成空串"仍然算定义了，动态链接器照读不误。
    /// 系统 shell 与 root / Shizuku 两档都要摘掉这几个，否则它们只在容器装过之后才坏。
    #[serde(default)]
    pub env_remove: Vec<String>,
    /// 列数（字符）。`0` = 80。
    #[serde(default)]
    pub cols: u16,
    /// 行数。`0` = 24。
    #[serde(default)]
    pub rows: u16,
}

/// 读一段的结果。
#[derive(Debug, Clone, Serialize)]
pub struct PtyChunk {
    /// 从 `since` 到现在的字节。**原样**，可能是半个 UTF-8 字符、可能是转义序列的开头。
    #[serde(skip)]
    pub bytes: Vec<u8>,
    /// 下一次该从哪儿读。调用方**必须**用它，不能用自己算的偏移。
    pub next: u64,
    /// 有没有因为缓冲上限丢过字节。丢了的话界面要**整屏重画**，不能接着画。
    pub dropped: bool,
    /// 子进程走了没有。走了之后还能把剩下的读完一次。
    pub closed: bool,
}

/// 一条终端会话。
struct Session {
    master: std::os::unix::io::RawFd,
    pid: libc::pid_t,
    buffer: Arc<Mutex<Buffer>>,
    closed: Arc<AtomicBool>,
    /// 已经写出去多少字节（只给日志/诊断用）。
    written: AtomicU64,
}

struct Buffer {
    /// 环形的实现很朴素：一个 `Vec<u8>` + 起点，超了就从头砍。
    /// 真正的环形（`VecDeque`）在"读一个连续切片"这一步上要多一次拷贝，
    /// 而这里读的频率是 20 Hz 量级，一次拷贝比一次交叉索引便宜。
    data: Vec<u8>,
    /// 已经丢掉的字节数（绝对偏移）。
    dropped: u64,
    /// 数据末尾的绝对偏移。
    end: u64,
}

impl Buffer {
    fn new() -> Self {
        Self {
            data: Vec::with_capacity(8 * 1024),
            dropped: 0,
            end: 0,
        }
    }

    fn push(&mut self, bytes: &[u8]) {
        self.data.extend_from_slice(bytes);
        self.end += bytes.len() as u64;
        if self.data.len() > MAX_BUFFER {
            let cut = self.data.len() - MAX_BUFFER;
            self.data.drain(..cut);
            self.dropped += cut as u64;
        }
    }

    /// 从绝对偏移 `since` 取到末尾。`since` 早于还留着的部分时，从能给的起点开始，
    /// 并报 `dropped`——那一段内容是**真的没了**，界面不能当它不存在。
    fn since(&self, since: u64) -> (Vec<u8>, u64, bool) {
        let start = since.max(self.dropped);
        let from = (start - self.dropped) as usize;
        let dropped = start > since;
        (
            self.data.get(from..).unwrap_or(&[]).to_vec(),
            self.end,
            dropped,
        )
    }
}

/// 全局会话表。键是调用方给的 id（界面侧用会话 id）。
fn sessions() -> &'static Mutex<BTreeMap<String, Arc<Session>>> {
    static TABLE: OnceLock<Mutex<BTreeMap<String, Arc<Session>>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(BTreeMap::new()))
}

/// 开一扇终端。同 id 再开一次会先把旧的那扇关掉——**不静默复用**：
/// 复用的话旧 shell 里的 `cd` 与变量会带到新的一屏，而那与用户点"新开"的意图相反。
pub fn open(id: &str, spec: &PtySpec) -> Result<u64, PtyError> {
    if id.trim().is_empty() {
        return Err(PtyError::Bad("会话 id 不能是空的".into()));
    }
    if spec.argv.is_empty() {
        return Err(PtyError::Bad("argv 至少要有一个程序名".into()));
    }
    close(id);

    let cols = if spec.cols == 0 { 80 } else { spec.cols };
    let rows = if spec.rows == 0 { 24 } else { spec.rows };

    // ---- fork 之前把所有要分配的东西做完 ----
    //
    // **`execve` 不查 PATH**（查 PATH 的是 `execvp`）。在子进程里调 `execvp` 不行：
    // 它会 `malloc`，而多线程 fork 出来的子进程里 malloc 可能死锁。
    // 所以路径在这一侧先解析成绝对的，子进程只做一次 `execve`。
    let program = resolve_program(&spec.argv[0])?;
    let mut argv: Vec<CString> = Vec::with_capacity(spec.argv.len());
    for item in &spec.argv {
        argv.push(
            CString::new(item.as_str())
                .map_err(|_| PtyError::Bad(format!("argv 里有 NUL：{item}")))?,
        );
    }
    let mut argv_ptr: Vec<*const libc::c_char> = argv.iter().map(|item| item.as_ptr()).collect();
    argv_ptr.push(std::ptr::null());

    // 继承当前进程的环境，再叠上调用方给的那几项。
    let mut env: Vec<CString> = Vec::new();
    for (key, value) in std::env::vars() {
        if spec.env_remove.iter().any(|drop| drop == &key) {
            continue;
        }
        let entry = format!("{key}={value}");
        if let Ok(text) = CString::new(entry) {
            env.push(text);
        }
    }
    for (key, value) in &spec.env {
        let entry = CString::new(format!("{key}={value}"))
            .map_err(|_| PtyError::Bad(format!("环境变量 {key} 里有 NUL")))?;
        // 同名的先删掉：`execve` 收 dup 的键时行为按平台而定，而我们只要最后一个生效。
        env.retain(|item| {
            item.to_str()
                .map(|text| !text.starts_with(&format!("{key}=")))
                .unwrap_or(true)
        });
        env.push(entry);
    }
    let mut env_ptr: Vec<*const libc::c_char> = env.iter().map(|item| item.as_ptr()).collect();
    env_ptr.push(std::ptr::null());

    let cwd = CString::new(spec.cwd.as_str()).map_err(|_| PtyError::Bad("cwd 里有 NUL".into()))?;

    let winsize = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    let mut master: libc::c_int = -1;
    // fork 之前取一次：子进程里要靠它判断"父进程是不是已经没了"。
    let parent_pid = unsafe { libc::getpid() };

    // `forkpty` 一次做完 openpty + fork + setsid + 把从设备设成控制终端。
    // 自己拼这些步骤只会多三处可以写错的地方。
    let pid = unsafe {
        libc::forkpty(
            &mut master,
            std::ptr::null_mut(),
            std::ptr::null(),
            &winsize,
        )
    };
    if pid < 0 {
        return Err(PtyError::Spawn(format!(
            "forkpty 失败：{}",
            std::io::Error::last_os_error()
        )));
    }
    if pid == 0 {
        // ---- 这里是子进程：只准调异步信号安全的函数 ----
        unsafe {
            // 父进程死了就把自己带走（计划 §B.5 的孤儿问题）。不做的话：App 被系统
            // 杀掉之后这个 shell 还挂在 init 下面跑着，用户下次打开看不到它，
            // `ps` 里却还在——"存了但看不见"。
            //
            // 两点要说清：
            // 1. `prctl` 只有 Linux / Android 有（macOS 是另一套），所以要门控；
            // 2. 这个信号跟着**发起 fork 的那个线程**走，不是跟着进程走。调用点
            //    在 IO 调度器的常驻线程上，所以实践中等于跟着进程。
            #[cfg(any(target_os = "linux", target_os = "android"))]
            {
                libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL);
                // fork 与 prctl 之间父进程可能已经没了：那一瞬间信号不会补发，
                // 所以再对一次父 pid。
                if libc::getppid() != parent_pid {
                    libc::_exit(1);
                }
            }
            #[cfg(not(any(target_os = "linux", target_os = "android")))]
            {
                let _ = parent_pid;
            }
            libc::chdir(cwd.as_ptr());
            libc::execve(program.as_ptr(), argv_ptr.as_ptr(), env_ptr.as_ptr());
            // execve 回来说明失败了。`_exit` 而不是 `exit`：后者会跑 atexit 与刷缓冲，
            // 而那两样在多线程 fork 出来的子进程里都可能死锁。
            libc::_exit(127);
        }
    }

    // ---- 父进程 ----
    // 主设备设成非阻塞：读线程靠 `read` 返回 EAGAIN 来判断"现在没有"，
    // 而不是卡在那儿——卡住的话 `close` 之后这个线程永远退不出去。
    unsafe {
        let flags = libc::fcntl(master, libc::F_GETFL);
        libc::fcntl(master, libc::F_SETFL, flags | libc::O_NONBLOCK);
    }

    let buffer = Arc::new(Mutex::new(Buffer::new()));
    let closed = Arc::new(AtomicBool::new(false));
    {
        let buffer = Arc::clone(&buffer);
        let closed = Arc::clone(&closed);
        std::thread::Builder::new()
            .name(format!("pty-{id}"))
            .spawn(move || read_loop(master, buffer, closed))
            .map_err(|error| PtyError::Spawn(format!("起不了读线程：{error}")))?;
    }

    let session = Arc::new(Session {
        master,
        pid,
        buffer,
        closed,
        written: AtomicU64::new(0),
    });
    sessions()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .insert(id.to_string(), session);
    Ok(pid as u64)
}

/// 把程序名解析成绝对路径。
///
/// 带 `/` 的当路径用（相对路径先 `canonicalize`）；不带 `/` 的按 `PATH` 找。
/// 找不到就报错——**不要**让它走到子进程里再 `_exit(127)`：那样父进程只知道
/// "进程退得很快、什么都没输出"，而真实原因（这个程序不在这台设备上）看不到。
fn resolve_program(name: &str) -> Result<CString, PtyError> {
    let direct = std::path::Path::new(name);
    if name.contains('/') {
        let path = std::fs::canonicalize(direct)
            .map_err(|error| PtyError::Spawn(format!("找不到程序 {name}：{error}")))?;
        return CString::new(path.to_string_lossy().into_owned())
            .map_err(|_| PtyError::Bad(format!("程序路径里有 NUL：{name}")));
    }
    let path_var = std::env::var("PATH").unwrap_or_else(|_| {
        // Android 上 `PATH` 一定有；这里只是兜底，免得在没有它的环境里静默失败。
        "/system/bin:/system/xbin:/vendor/bin".to_string()
    });
    for dir in path_var.split(':') {
        if dir.is_empty() {
            continue;
        }
        let candidate = std::path::Path::new(dir).join(name);
        if let Ok(meta) = std::fs::metadata(&candidate) {
            if meta.is_file() {
                return CString::new(candidate.to_string_lossy().into_owned())
                    .map_err(|_| PtyError::Bad(format!("程序路径里有 NUL：{name}")));
            }
        }
    }
    Err(PtyError::Spawn(format!(
        "在 PATH 里找不到 {name}（PATH={path_var}）"
    )))
}

/// 读线程：把主设备上的字节搬进缓冲。
///
/// 非阻塞 + 2 ms 一觉：`poll(2)` 会更省，但这里要同时在"读到东西"和"会话被关掉"
/// 两件事上醒来，而 2 ms 的空转成本在这个量级上可以忽略（一秒 500 次 `read` 返回 EAGAIN）。
fn read_loop(master: libc::c_int, buffer: Arc<Mutex<Buffer>>, closed: Arc<AtomicBool>) {
    let mut chunk = [0u8; 8192];
    loop {
        if closed.load(Ordering::Relaxed) {
            break;
        }
        let read = unsafe { libc::read(master, chunk.as_mut_ptr().cast(), chunk.len()) };
        if read > 0 {
            buffer
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .push(&chunk[..read as usize]);
            continue;
        }
        if read == 0 {
            // 主设备读到 0 = 从设备那一头全关了 = shell 走了。
            break;
        }
        let error = std::io::Error::last_os_error();
        match error.raw_os_error() {
            // 现在没有：睡一下再来。
            Some(libc::EAGAIN) => std::thread::sleep(std::time::Duration::from_millis(2)),
            // 被信号打断：直接重试。
            Some(libc::EINTR) => {}
            // 主设备已经关了（我们自己 close 的）。
            _ => break,
        }
    }
    closed.store(true, Ordering::Relaxed);
}

/// 从 `since` 读到末尾。
pub fn read(id: &str, since: u64) -> Result<PtyChunk, PtyError> {
    let session = lookup(id)?;
    let (bytes, next, dropped) = session
        .buffer
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .since(since);
    Ok(PtyChunk {
        bytes,
        next,
        dropped,
        closed: session.closed.load(Ordering::Relaxed),
    })
}

/// 往终端里送字节。**原样**：`\r` 就是回车，`\x1b[A` 就是上键。
///
/// 返回写进去多少。写不完（缓冲满）时返回的实际数可能小于 `bytes.len()`，
/// 调用方要把剩下的再送一次——丢一段按键比慢一拍难受得多。
pub fn write(id: &str, bytes: &[u8]) -> Result<usize, PtyError> {
    let session = lookup(id)?;
    if bytes.is_empty() {
        return Ok(0);
    }
    let written = unsafe {
        libc::write(
            session.master,
            bytes.as_ptr().cast(),
            bytes.len() as libc::size_t,
        )
    };
    if written < 0 {
        let error = std::io::Error::last_os_error();
        // EAGAIN：主设备缓冲满。不是错误，返回 0 让调用方下一拍再送。
        if error.raw_os_error() == Some(libc::EAGAIN) {
            return Ok(0);
        }
        return Err(PtyError::Io(error.to_string()));
    }
    session.written.fetch_add(written as u64, Ordering::Relaxed);
    Ok(written as usize)
}

/// 改窗口大小。
///
/// **必须调**：`vim` / `opencode` 这类程序靠 `SIGWINCH` 知道该重排，
/// 不给它大小它们就按 80×24 画，而手机竖屏是 40 列上下——画出来会从右边切掉。
pub fn resize(id: &str, cols: u16, rows: u16) -> Result<(), PtyError> {
    let session = lookup(id)?;
    if cols == 0 || rows == 0 {
        return Err(PtyError::Bad("行列不能是 0".into()));
    }
    let winsize = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    let result = unsafe { libc::ioctl(session.master, libc::TIOCSWINSZ, &winsize) };
    if result != 0 {
        return Err(PtyError::Io(std::io::Error::last_os_error().to_string()));
    }
    Ok(())
}

/// 关掉一扇终端。**幂等**：没有这个会话也算成功。
///
/// 顺序是死的：先 `SIGHUP`（shell 自己去收尾、把子进程带走），等一小会儿，
/// 还没走就 `SIGKILL` 整个进程组。反过来直接 `SIGKILL` 会留下
/// `vim` 的 `.swp`、`git` 的 `index.lock`——那些东西下一次会挡路。
pub fn close(id: &str) -> bool {
    let session = sessions()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .remove(id);
    let Some(session) = session else {
        return false;
    };
    session.closed.store(true, Ordering::Relaxed);

    // 进程组：`forkpty` 出来的子进程是会话首进程，它自己就是组长。
    unsafe {
        libc::kill(-session.pid, libc::SIGHUP);
    }
    for _ in 0..50 {
        let mut status: libc::c_int = 0;
        let reaped = unsafe { libc::waitpid(session.pid, &mut status, libc::WNOHANG) };
        if reaped == session.pid || reaped == -1 {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    unsafe {
        libc::kill(-session.pid, libc::SIGKILL);
        libc::close(session.master);
    }
    true
}

/// 这一扇还开着吗（子进程还在不在）。
pub fn alive(id: &str) -> bool {
    match lookup(id) {
        Ok(session) => !session.closed.load(Ordering::Relaxed),
        Err(_) => false,
    }
}

fn lookup(id: &str) -> Result<Arc<Session>, PtyError> {
    sessions()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .get(id)
        .cloned()
        .ok_or_else(|| PtyError::Missing(id.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sh(script: &str) -> PtySpec {
        PtySpec {
            cwd: std::env::temp_dir().display().to_string(),
            argv: vec!["sh".into(), "-c".into(), script.into()],
            env: BTreeMap::new(),
            env_remove: Vec::new(),
            cols: 80,
            rows: 24,
        }
    }

    /// `env_remove` 要真的把变量摘掉（D502）。
    ///
    /// 系统 shell 靠它活命：`LD_PRELOAD` / `LD_LIBRARY_PATH` 指向 rootfs 里的 glibc 时，
    /// bionic 的 `/system/bin/sh` 会在 `execve` 那一刻 `CANNOT LINK EXECUTABLE`。
    /// 覆盖成空串**不管用**——空串也算"定义过"，动态链接器照读不误。
    #[test]
    fn env_remove_drops_the_variable_instead_of_blanking_it() {
        // 先在自己的进程里种一个，子进程才可能"继承"到它。
        std::env::set_var("NMOI_PTY_DROP_ME", "leaked");
        std::env::set_var("NMOI_PTY_KEEP_ME", "kept");
        let mut spec =
            sh("printf '%s|%s' \"${NMOI_PTY_DROP_ME-unset}\" \"${NMOI_PTY_KEEP_ME-unset}\"");
        spec.env_remove = vec!["NMOI_PTY_DROP_ME".into()];
        let id = format!("env-remove-{}", std::process::id());
        open(&id, &spec).expect("开得起来");
        let text = drain(&id, 5_000);
        close(&id);
        std::env::remove_var("NMOI_PTY_DROP_ME");
        std::env::remove_var("NMOI_PTY_KEEP_ME");
        assert!(
            text.contains("unset|kept"),
            "摘掉的那个应当是 unset：{text}"
        );
    }

    /// 把缓冲读到子进程退出为止（最多等 `ms` 毫秒）。
    fn drain(id: &str, ms: u64) -> String {
        let mut out = Vec::new();
        let mut offset = 0u64;
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(ms);
        while std::time::Instant::now() < deadline {
            let chunk = read(id, offset).expect("读得到");
            offset = chunk.next;
            out.extend_from_slice(&chunk.bytes);
            if chunk.closed {
                // 收尾：再读一次把最后那点拿干净。
                let chunk = read(id, offset).expect("读得到");
                out.extend_from_slice(&chunk.bytes);
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        String::from_utf8_lossy(&out).into_owned()
    }

    #[test]
    fn pty_runs_a_command_and_hands_back_its_output() {
        let id = "t-echo";
        open(id, &sh("echo 你好，终端")).expect("开得起来");
        let text = drain(id, 3_000);
        assert!(text.contains("你好，终端"), "实际：{text:?}");
        close(id);
    }

    /// 这一条是用户报的那个问题的判据：`read` 要能**等到输入**，而不是立刻 EOF。
    ///
    /// D395 那套里 `read` 拿到的是管道、没人往里写，于是要么永远挂着、要么立刻返回。
    /// 现在 stdin 是真终端，写什么它就读到什么。
    #[test]
    fn read_waits_for_input_then_echoes_it() {
        let id = "t-read";
        open(id, &sh("read x; echo 收到:$x")).expect("开得起来");
        // 先等它把提示符/读状态建起来。
        std::thread::sleep(std::time::Duration::from_millis(150));
        let before = drain(id, 200);
        assert!(
            !before.contains("收到:"),
            "还没输入就不该有结果：{before:?}"
        );

        write(id, b"hello\n").expect("写得进去");
        let text = drain(id, 3_000);
        assert!(text.contains("收到:hello"), "实际：{text:?}");
        close(id);
    }

    /// `tty` 认得出来：这是真 TTY，不是管道。全屏程序靠这一条才肯画。
    #[test]
    fn child_sees_a_real_tty() {
        let id = "t-tty";
        open(
            id,
            &sh("tty; test -t 0 && echo stdin是tty; test -t 1 && echo stdout是tty"),
        )
        .expect("开得起来");
        let text = drain(id, 3_000);
        assert!(text.contains("stdin是tty"), "实际：{text:?}");
        assert!(text.contains("stdout是tty"), "实际：{text:?}");
        close(id);
    }

    /// 关掉之后再读：会话没了，`read` 报 Missing 而不是卡住。
    #[test]
    fn closed_session_is_gone() {
        let id = "t-close";
        open(id, &sh("sleep 5")).expect("开得起来");
        assert!(alive(id));
        close(id);
        assert!(!alive(id));
        assert!(matches!(read(id, 0), Err(PtyError::Missing(_))));
        // 幂等：再关一次不 panic、也不报错。
        assert!(!close(id));
    }

    /// 同 id 再开一次：旧的那扇先关掉，不静默复用。
    #[test]
    fn reopening_the_same_id_closes_the_old_one() {
        let id = "t-reopen";
        open(id, &sh("sleep 5")).expect("开得起来");
        let first = read(id, 0).expect("读得到").next;
        open(id, &sh("echo 第二个")).expect("开得起来");
        // 新的那扇从 0 开始 —— 旧缓冲没有跟过来。
        let text = drain(id, 3_000);
        assert!(text.contains("第二个"), "实际：{text:?}");
        let _ = first;
        close(id);
    }

    /// 丢字节要**明确报出来**，不能无声截断。
    ///
    /// 这一条**不能边跑边读**：读得快的话缓冲永远不超上限，测的就变成"读得够快"。
    /// CI 上第一次就是这么挂的（本机慢、每次读得多，恰好触发；CI 快、每次读得少，
    /// 一次都没触发）。所以先让它吐满、**等它退出**，再一次性从 0 读。
    #[test]
    fn overflow_is_reported_and_older_bytes_are_dropped() {
        let id = "t-overflow";
        open(id, &sh("head -c 1048576 /dev/zero | tr '\\0' 'x'")).expect("开得起来");
        for _ in 0..600 {
            if read(id, 0).expect("读得到").closed {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        let chunk = read(id, 0).expect("读得到");
        assert!(chunk.dropped, "超上限时该报 dropped");
        assert!(
            chunk.bytes.len() <= MAX_BUFFER,
            "留下的不该超过上限：{}",
            chunk.bytes.len()
        );
        close(id);
    }

    /// `resize` 之后子进程读到的窗口大小跟着变。
    #[test]
    fn resize_reaches_the_child() {
        let id = "t-resize";
        open(id, &sh("sleep 1; stty size")).expect("开得起来");
        resize(id, 100, 40).expect("改得了");
        let text = drain(id, 4_000);
        assert!(text.contains("40 100"), "实际：{text:?}");
        close(id);
    }

    #[test]
    fn empty_id_and_empty_argv_are_refused() {
        let spec = sh("true");
        assert!(matches!(open("", &spec), Err(PtyError::Bad(_))));
        let empty = PtySpec {
            argv: Vec::new(),
            ..spec
        };
        assert!(matches!(open("t-empty", &empty), Err(PtyError::Bad(_))));
    }
}
