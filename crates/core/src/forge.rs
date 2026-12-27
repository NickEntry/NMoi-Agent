//! 代码托管平台的凭据网关（D549）。
//!
//! # 为什么是"网关"而不是"把令牌交给容器里的 git"
//!
//! `notes/secrets.md` 原定的三条交付路径（A credential helper / B 透明 TLS 代理 /
//! C SSH agent）都是为了"让容器里的 git 拿到凭据"。三条各有代价：
//!
//! ```text
//! A  令牌会进容器进程内存 —— 仓库里一个恶意 build.sh 就能读走
//! B  要在容器里装我们的 CA、终结 TLS —— 证书固定的工具会失败，rustls 系直接不通
//! C  只覆盖走 SSH 的 git
//! ```
//!
//! 这里换一个更省的前提：**git 的智能 HTTP 协议本来就可以走明文 HTTP**。
//! 所以让容器里的 git 连本机的一个明文端点，由 App 在转发时补上 `Authorization`：
//!
//! ```text
//! 容器里 git  →  http://127.0.0.1:<port>/github.com/owner/repo.git   （明文，不出设备）
//!                          ↓  App 补 Authorization: Basic …
//!             https://github.com/owner/repo.git                     （真 TLS，App 发）
//! ```
//!
//! 好处是三条一起消掉：**令牌不进容器**（容器只看到自己的 git 进程，里面没有令牌）、
//! **不用装 CA**（明文端点不涉及证书）、**不用改模型的使用习惯**（`insteadOf` 一配，
//! 它照常敲 `git clone https://github.com/…`）。
//!
//! # 这个模块管什么
//!
//! 只做**判据**：这个请求该不该放行、属于哪一类、要不要带凭据。真正的转发在
//! [`crate::forge_gateway`]。分开是为了让判据能单测——网关那一层要开 socket，
//! 混在一起测一个"路径白名单"都得先架一个服务器。
//!
//! # 三条硬规矩
//!
//! ```text
//! ① 只放行白名单里的 host，且只放行 git 智能 HTTP 的那几个路径
//! ② 请求里带的凭据一律丢弃，只认我们自己注入的那一份
//! ③ 每一次请求都记一条审计（host / 方法 / 归类 / 放行与否），不记令牌
//! ```
//!
//! 第 ② 条是防"容器里自己塞了一个 Authorization"：那一份要么是假的（`gh` 的占位令牌），
//! 要么是偷来的。两种情况都不该被透传。

use std::fmt;

use crate::secrets::SecretHandle;

/// 支持哪几家。
///
/// 加一家要同时加它的 host 列表与 API 根 —— 两者分开放的话，
/// "网关放行了 api 域名但工具不知道往哪发"这种错会拖很久。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Forge {
    GitHub,
    /// Codeberg 跑的是 Forgejo，API 形状与 GitHub 不同（见 [`Self::api_root`]）。
    Codeberg,
}

impl Forge {
    pub const ALL: [Forge; 2] = [Forge::GitHub, Forge::Codeberg];

    /// 给人看的名字。
    pub fn label(self) -> &'static str {
        match self {
            Forge::GitHub => "GitHub",
            Forge::Codeberg => "Codeberg",
        }
    }

    /// 网关会放行的 host（**只**这些）。
    ///
    /// 列表与 `notes/secrets.md` §4 的白名单一致，另加两个 git 用得到的：
    /// `codeload`（tarball 下载）与 `objects`（LFS）。多一个 host 就多一条泄露面，
    /// 所以这一份要短，而且每一行都得说得出"git 或 gh 真的会连它"。
    pub fn hosts(self) -> &'static [&'static str] {
        match self {
            Forge::GitHub => &[
                "github.com",
                "api.github.com",
                "codeload.github.com",
                "raw.githubusercontent.com",
                "objects.githubusercontent.com",
                "gist.github.com",
                "uploads.github.com",
            ],
            Forge::Codeberg => &["codeberg.org", "api.codeberg.org"],
        }
    }

    /// 从 host 反查是哪一家。认不出就是 `None`（网关据此拒绝）。
    pub fn from_host(host: &str) -> Option<Self> {
        let host = host.trim().trim_end_matches('.').to_ascii_lowercase();
        // 端口要去掉：`github.com:443` 与 `github.com` 是同一个。
        let host = host.split(':').next().unwrap_or(&host);
        Self::ALL
            .into_iter()
            .find(|forge| forge.hosts().contains(&host))
    }

    /// API 根。两家形状不同，工具拼 URL 时按它走。
    pub fn api_root(self) -> &'static str {
        match self {
            Forge::GitHub => "https://api.github.com",
            // Forgejo 的 API 在 `/api/v1` 下面，而 GitHub 的根就是 `/`。
            Forge::Codeberg => "https://codeberg.org/api/v1",
        }
    }

    /// git 远端的主机名（`git clone` 用的那个）。
    pub fn git_host(self) -> &'static str {
        match self {
            Forge::GitHub => "github.com",
            Forge::Codeberg => "codeberg.org",
        }
    }

    /// 令牌在 `Authorization` 头里怎么拼。
    ///
    /// - GitHub：`Basic base64("<user>:<token>")`。用户名可以随便填，但**不能空**——
    ///   空用户名的 Basic 头会被 GitHub 拒。用 `x-access-token`（官方文档里给 App 用的那个）。
    /// - Codeberg（Forgejo）：`token <token>`，不是 Basic。写成 Basic 会 401。
    pub fn auth_header(self, token: &str) -> String {
        match self {
            Forge::GitHub => format!("Basic {}", base64_of(&format!("x-access-token:{token}"))),
            Forge::Codeberg => format!("token {token}"),
        }
    }
}

impl fmt::Display for Forge {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.label())
    }
}

/// 标准 base64（带 padding）。自己写是因为 core 里那份 [`crate::base64`] 的接口
/// 是给图片用的（解码为主），而这里只要编码一个短串。
///
/// 不用 `data-encoding` 之类的 crate：一个 Basic 头不值得多一个依赖。
fn base64_of(text: &str) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let bytes = text.as_bytes();
    // `div_ceil` 在 1.73 就稳定了，MSRV 1.75 用得上；手写反而会被 clippy 的
    // `manual_div_ceil` 拦下（那一档在 CI 上是阻塞的）。
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = u32::from(chunk[0]);
        let b1 = chunk.get(1).copied().map(u32::from).unwrap_or(0);
        let b2 = chunk.get(2).copied().map(u32::from).unwrap_or(0);
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[(triple >> 18) as usize & 63] as char);
        out.push(TABLE[(triple >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            TABLE[(triple >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[triple as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

/// 一条 git 智能 HTTP 请求属于哪一类。
///
/// 这三类是 git 的协议本身，不是我们的约定：`info/refs` 拿引用清单，
/// `git-upload-pack` 是读（clone / fetch），`git-receive-pack` 是写（push）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GitOp {
    /// 拉引用清单。**读**：`GET …/info/refs?service=git-upload-pack`。
    InfoRefs,
    /// 读（clone / fetch）。**读**：`POST …/git-upload-pack`。
    UploadPack,
    /// 写（push）。**写**：`POST …/git-receive-pack`。
    ReceivePack,
}

impl GitOp {
    pub fn as_str(self) -> &'static str {
        match self {
            GitOp::InfoRefs => "info-refs",
            GitOp::UploadPack => "upload-pack",
            GitOp::ReceivePack => "receive-pack",
        }
    }

    /// 是不是写操作。**写要单独一道门**：读放行不等于写放行。
    pub fn is_write(self) -> bool {
        matches!(self, GitOp::ReceivePack)
    }
}

/// 网关收到的一条请求，归类之后的样子。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Routed {
    pub forge: Forge,
    /// 目标主机（已去掉端口、转小写）。
    pub host: String,
    /// 转发时用的完整 URL（`https://`）。
    pub url: String,
    /// git 那一类；`None` = 不是 git 协议（比如 tarball 下载）。
    pub git: Option<GitOp>,
}

/// 拒绝的原因。**每一条都要能说人话**：拒绝之后那句话会回到模型的工具结果里。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Refusal {
    /// host 不在任何一家的白名单里。
    UnknownHost(String),
    /// 路径不是 git 智能 HTTP 的那三种形状。
    NotGitProtocol(String),
    /// 要写，但这个会话只被授权读。
    WriteNotAllowed,
    /// 这一家没配令牌。
    NoCredential(Forge),
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Refusal::UnknownHost(host) => write!(
                f,
                "`{host}` 不在允许的代码托管平台里（只有 GitHub 与 Codeberg）"
            ),
            Refusal::NotGitProtocol(path) => write!(
                f,
                "`{path}` 不是 git 的协议路径：这里只转 clone / fetch / push"
            ),
            Refusal::WriteNotAllowed => {
                f.write_str("这个会话只被授权读：push 要在设置里打开「允许推送」")
            }
            Refusal::NoCredential(forge) => write!(
                f,
                "还没配 {} 的令牌：设置 → 代码托管 → {}",
                forge.label(),
                forge.label()
            ),
        }
    }
}

impl std::error::Error for Refusal {}

/// 把网关收到的请求（host + 路径 + 方法）归成一条 [`Routed`]。
///
/// 路径的两种形状：
///
/// ```text
/// /github.com/owner/repo.git/info/refs?service=git-upload-pack
/// /github.com/owner/repo.git/git-receive-pack
/// ```
///
/// 第一段永远是 host——这样同一个端口就能服务所有白名单域名，
/// 而容器里的 `insteadOf` 只需要把 `https://github.com/` 换成
/// `http://127.0.0.1:<port>/github.com/`。
pub fn route(method: &str, path_and_query: &str, allow_write: bool) -> Result<Routed, Refusal> {
    let (path, query) = match path_and_query.split_once('?') {
        Some((path, query)) => (path, Some(query)),
        None => (path_and_query, None),
    };
    // 去掉前导 `/`，再切第一段当 host。
    let rest = path.trim_start_matches('/');
    let (host, tail) = match rest.split_once('/') {
        Some((host, tail)) => (host, tail),
        None => (rest, ""),
    };
    let forge = Forge::from_host(host).ok_or_else(|| Refusal::UnknownHost(host.to_string()))?;
    let host = host.split(':').next().unwrap_or(host).to_ascii_lowercase();

    // 归类：git 的三个端点之外一律拒。
    //
    // 为什么收得这么紧：这个端点带凭据，放行 `/anything` 就等于给容器一个
    // "用用户令牌访问 github 任意 API" 的后门。API 那一侧走工具，不走这里。
    let (op, canonical_tail) = if tail.ends_with("/info/refs") {
        // `service` 决定这是读还是写：`git-receive-pack` 的那一次 info/refs 也是写。
        let service = query
            .unwrap_or_default()
            .split('&')
            .find_map(|pair| pair.strip_prefix("service="))
            .unwrap_or("");
        let op = if service == "git-receive-pack" {
            GitOp::ReceivePack
        } else {
            GitOp::InfoRefs
        };
        (Some(op), tail)
    } else if tail.ends_with("/git-upload-pack") {
        (Some(GitOp::UploadPack), tail)
    } else if tail.ends_with("/git-receive-pack") {
        (Some(GitOp::ReceivePack), tail)
    } else {
        return Err(Refusal::NotGitProtocol(path.to_string()));
    };

    // 方法也要对：`info/refs` 是 GET，两个 pack 是 POST。
    // 不检查的话，一个 GET 到 `git-receive-pack` 会被当成读放行。
    //
    // **顺序**：先判"这是不是写"，再判方法。反过来的话，push 第一步
    // `GET info/refs?service=git-receive-pack` 会先撞上"GET 只配 info-refs"那条，
    // 报出来是"不是 git 协议路径"——而真实原因是"你没被授权写"。
    // 报错说的不是那个原因，排查就会往错的方向走。
    if let Some(op) = op {
        if op.is_write() && !allow_write {
            return Err(Refusal::WriteNotAllowed);
        }
    }

    let method_ok = match op {
        Some(GitOp::InfoRefs) => method.eq_ignore_ascii_case("GET"),
        Some(_) => method.eq_ignore_ascii_case("POST"),
        None => false,
    };
    if !method_ok {
        return Err(Refusal::NotGitProtocol(format!("{method} {path}")));
    }

    let mut url = format!("https://{host}/{canonical_tail}");
    if let Some(query) = query {
        url.push('?');
        url.push_str(query);
    }
    Ok(Routed {
        forge,
        host,
        url,
        git: op,
    })
}

/// 一次交付的审计记录。
///
/// **不记令牌**，也不记完整路径里的查询串（里面可能有 `service=` 之外的东西）。
/// 记的是"哪一家、什么操作、放行没有、为什么"——这四样够回答
/// "容器到底用它干了什么"。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuditRow {
    pub at: i64,
    pub forge: Option<Forge>,
    pub host: String,
    /// `info-refs` / `upload-pack` / `receive-pack` / `api` / `denied`。
    pub action: String,
    pub allowed: bool,
    /// 拒绝时那一句人话；放行时为空。
    pub reason: String,
}

impl AuditRow {
    pub fn allowed(at: i64, routed: &Routed) -> Self {
        Self {
            at,
            forge: Some(routed.forge),
            host: routed.host.clone(),
            action: routed
                .git
                .map(|op| op.as_str().to_string())
                .unwrap_or_else(|| "other".to_string()),
            allowed: true,
            reason: String::new(),
        }
    }

    pub fn denied(at: i64, host: &str, refusal: &Refusal) -> Self {
        Self {
            at,
            forge: Forge::from_host(host),
            host: host.to_string(),
            action: "denied".to_string(),
            allowed: false,
            reason: refusal.to_string(),
        }
    }

    /// 蜜罐命中（D633）：容器里那份诱饵令牌被拿到了网关。
    ///
    /// `where_` 是它出现在哪儿（`Authorization` / `url`）：排查时要知道
    /// "是 git 自己带出来的"还是"有人手拼的请求"。
    pub fn honeypot(at: i64, where_: &str) -> Self {
        Self {
            at,
            forge: None,
            host: where_.to_string(),
            action: "honeypot".to_string(),
            allowed: false,
            reason: format!("容器里的诱饵令牌被用到了网关（{where_}）：有人在找凭据"),
        }
    }

    /// 界面上那一行怎么写。
    pub fn label(&self) -> String {
        if self.action == "honeypot" {
            return format!("⚠ {}", self.reason);
        }
        let who = self.forge.map(|forge| forge.label()).unwrap_or("未知");
        if self.allowed {
            format!("{who} · {}", self.action)
        } else {
            format!("{who} · 拒绝：{}", self.reason)
        }
    }
}

/// 一家的凭据：令牌 + 这个会话允不允许写。
///
/// 令牌用 [`SecretHandle`] 包着：这个结构体会被存进网关，而网关会打日志、
/// 会在 panic 消息里被 `{:?}`——包着才安全。
pub struct ForgeCredential {
    pub forge: Forge,
    pub token: SecretHandle,
    /// 这个会话允不允许 push。读永远允许（只要能连上）。
    pub allow_write: bool,
}

impl fmt::Debug for ForgeCredential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // 手写 `Debug`：`SecretHandle` 自己的已经脱敏，但 `Forge` 与布尔也要看得见。
        f.debug_struct("ForgeCredential")
            .field("forge", &self.forge)
            .field("token", &self.token)
            .field("allow_write", &self.allow_write)
            .finish()
    }
}

impl ForgeCredential {
    pub fn new(forge: Forge, token: SecretHandle, allow_write: bool) -> Self {
        Self {
            forge,
            token,
            allow_write,
        }
    }

    /// 这一份能给出 `Authorization` 头吗。
    ///
    /// 令牌是空的就当没有：`auth_header("")` 会拼出一个"看起来配了"的头，
    /// 而上游回 401 之后用户只会以为令牌错了。
    pub fn header(&self) -> Option<String> {
        let token = self.token.expose_str()?;
        if token.trim().is_empty() {
            return None;
        }
        Some(self.forge.auth_header(token.trim()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cred(forge: Forge, token: &str, allow_write: bool) -> ForgeCredential {
        ForgeCredential::new(forge, SecretHandle::new("forge", token), allow_write)
    }

    // ---- host 反查 ----

    #[test]
    fn hosts_map_back_to_their_forge() {
        assert_eq!(Forge::from_host("github.com"), Some(Forge::GitHub));
        assert_eq!(Forge::from_host("api.github.com"), Some(Forge::GitHub));
        assert_eq!(Forge::from_host("codeberg.org"), Some(Forge::Codeberg));
    }

    #[test]
    fn host_lookup_ignores_case_port_and_trailing_dot() {
        // 容器里的 git 可能写成 `GitHub.com:443`，而拒绝它是没道理的。
        assert_eq!(Forge::from_host("GitHub.COM"), Some(Forge::GitHub));
        assert_eq!(Forge::from_host("github.com:443"), Some(Forge::GitHub));
        assert_eq!(Forge::from_host("github.com."), Some(Forge::GitHub));
    }

    #[test]
    fn unknown_host_is_none() {
        assert_eq!(Forge::from_host("gitlab.com"), None);
        assert_eq!(Forge::from_host("evil.example"), None);
        // 子域名不算：`github.com.evil.tld` 必须被拒。
        assert_eq!(Forge::from_host("github.com.evil.tld"), None);
    }

    // ---- 路由 ----

    #[test]
    fn routes_a_clone() {
        let routed = route(
            "GET",
            "/github.com/o/r.git/info/refs?service=git-upload-pack",
            false,
        )
        .expect("该放行");
        assert_eq!(routed.forge, Forge::GitHub);
        assert_eq!(routed.host, "github.com");
        assert_eq!(routed.git, Some(GitOp::InfoRefs));
        assert_eq!(
            routed.url,
            "https://github.com/o/r.git/info/refs?service=git-upload-pack"
        );
    }

    #[test]
    fn routes_a_fetch_post() {
        let routed = route("POST", "/github.com/o/r.git/git-upload-pack", false).expect("该放行");
        assert_eq!(routed.git, Some(GitOp::UploadPack));
        assert!(!routed.git.expect("有").is_write());
    }

    #[test]
    fn push_needs_write_permission() {
        let denied = route("POST", "/github.com/o/r.git/git-receive-pack", false);
        assert_eq!(denied, Err(Refusal::WriteNotAllowed));
        let allowed = route("POST", "/github.com/o/r.git/git-receive-pack", true).expect("该放行");
        assert!(allowed.git.expect("有").is_write());
    }

    #[test]
    fn the_push_info_refs_also_needs_write_permission() {
        // push 的第一步是 `GET info/refs?service=git-receive-pack`。
        // 只看"是不是 GET"会把它当成读放行，于是写被挡住了、读却漏了。
        let denied = route(
            "GET",
            "/github.com/o/r.git/info/refs?service=git-receive-pack",
            false,
        );
        assert_eq!(denied, Err(Refusal::WriteNotAllowed));
    }

    #[test]
    fn unknown_host_is_refused() {
        let denied = route(
            "GET",
            "/gitlab.com/o/r.git/info/refs?service=git-upload-pack",
            true,
        );
        assert_eq!(denied, Err(Refusal::UnknownHost("gitlab.com".to_string())));
    }

    #[test]
    fn non_git_paths_are_refused() {
        // 放行任意路径等于给容器一个"用用户令牌访问任意 API"的后门。
        for path in [
            "/github.com/user/repo",
            "/github.com/repos/o/r/pulls",
            "/github.com/o/r.git",
            "/github.com/",
        ] {
            let denied = route("GET", path, true);
            assert!(
                matches!(denied, Err(Refusal::NotGitProtocol(_))),
                "{path} 该被拒"
            );
        }
    }

    #[test]
    fn wrong_method_is_refused() {
        // GET 到 `git-receive-pack` 不该被当成读放行。
        let denied = route("GET", "/github.com/o/r.git/git-receive-pack", true);
        assert!(matches!(denied, Err(Refusal::NotGitProtocol(_))));
        // POST 到 `info/refs` 同理。
        let denied = route(
            "POST",
            "/github.com/o/r.git/info/refs?service=git-upload-pack",
            true,
        );
        assert!(matches!(denied, Err(Refusal::NotGitProtocol(_))));
    }

    #[test]
    fn codeberg_routes_too() {
        let routed = route("POST", "/codeberg.org/o/r.git/git-upload-pack", false).expect("该放行");
        assert_eq!(routed.forge, Forge::Codeberg);
        assert_eq!(routed.url, "https://codeberg.org/o/r.git/git-upload-pack");
    }

    #[test]
    fn path_traversal_in_the_host_segment_is_refused() {
        // `..` 当 host 认不出，会走到 UnknownHost。这一条钉住"别让它被当成路径"。
        let denied = route(
            "GET",
            "/../etc/passwd/info/refs?service=git-upload-pack",
            true,
        );
        assert!(matches!(denied, Err(Refusal::UnknownHost(_))));
    }

    // ---- 凭据头 ----

    #[test]
    fn github_uses_basic_with_x_access_token() {
        // GitHub 的 Basic 用户名不能空。`x-access-token` 是官方给 App 用的那个。
        let header = cred(Forge::GitHub, "ghp_abc", false).header().expect("有");
        assert!(header.starts_with("Basic "), "{header}");
        let encoded = header.trim_start_matches("Basic ");
        // `x-access-token:ghp_abc` 的 base64。
        assert_eq!(encoded, "eC1hY2Nlc3MtdG9rZW46Z2hwX2FiYw==");
    }

    #[test]
    fn codeberg_uses_the_token_scheme() {
        // Forgejo 认 `token <t>`，写成 Basic 会 401。
        let header = cred(Forge::Codeberg, "abc123", false).header().expect("有");
        assert_eq!(header, "token abc123");
    }

    #[test]
    fn empty_token_gives_no_header() {
        // 拼出一个"看起来配了"的头，上游回 401 之后用户只会以为令牌错了。
        assert_eq!(cred(Forge::GitHub, "", false).header(), None);
        assert_eq!(cred(Forge::GitHub, "   ", false).header(), None);
    }

    #[test]
    fn credential_debug_does_not_leak_the_token() {
        let text = format!("{:?}", cred(Forge::GitHub, "ghp_secret_value", true));
        assert!(!text.contains("ghp_secret_value"), "{text}");
        assert!(text.contains("GitHub"), "{text}");
    }

    // ---- base64 ----

    #[test]
    fn base64_matches_known_vectors() {
        assert_eq!(base64_of(""), "");
        assert_eq!(base64_of("f"), "Zg==");
        assert_eq!(base64_of("fo"), "Zm8=");
        assert_eq!(base64_of("foo"), "Zm9v");
        assert_eq!(base64_of("foob"), "Zm9vYg==");
        assert_eq!(base64_of("fooba"), "Zm9vYmE=");
        assert_eq!(base64_of("foobar"), "Zm9vYmFy");
    }

    // ---- 审计 ----

    #[test]
    fn audit_of_an_allowed_request_names_the_action() {
        let routed = route("POST", "/github.com/o/r.git/git-upload-pack", false).expect("该放行");
        let row = AuditRow::allowed(1_700_000_000, &routed);
        assert!(row.allowed);
        assert_eq!(row.action, "upload-pack");
        assert_eq!(row.label(), "GitHub · upload-pack");
    }

    #[test]
    fn audit_of_a_denied_request_keeps_the_reason() {
        let refusal = Refusal::UnknownHost("gitlab.com".to_string());
        let row = AuditRow::denied(1_700_000_000, "gitlab.com", &refusal);
        assert!(!row.allowed);
        assert!(row.label().contains("拒绝"));
        assert!(row.label().contains("gitlab.com"));
    }

    #[test]
    fn audit_never_contains_a_token() {
        // 审计会被写进日志、被导出。它里面不该有任何能当凭据用的东西。
        let routed = route("POST", "/github.com/o/r.git/git-receive-pack", true).expect("该放行");
        let row = AuditRow::allowed(1, &routed);
        let text = format!("{row:?} {}", row.label());
        assert!(!text.contains("ghp_"), "{text}");
    }
}
