//! `GitHub` / `Codeberg` 两个工具（D549）：**带着用户的令牌，替模型调平台 API**。
//!
//! # 为什么是工具，不是"让容器里的 git 带凭据"
//!
//! 用户 2026-12-10 的原话：*"让核心适配到 GitHub 和 Codeberg 相关的全部能力……提供核心
//! 延伸出两套工具……工具提示一定要说明'请优先使用此工具，此工具有鉴权加密安全保护'"*。
//!
//! 这条路比"把令牌交给容器"省掉一整套东西：令牌只在 App 进程里活一次，容器里
//! **连密文都看不到**。代价是容器里手敲的 `git push` 仍然不行——那件事由
//! [`crate::forge_gateway`] 那条路补（容器里的 `git` 连本机明文端点，App 转发时注入）。
//!
//! 两者分工：
//!
//! ```text
//! 网关   容器里的 git clone / fetch / push —— 不需要模型知道任何凭据
//! 工具   建仓 / 开 PR / 看 issue / 发评论 —— 不需要容器，App 直接调 API
//! ```
//!
//! # 为什么两个工具而不是一个带 `platform` 参数
//!
//! 用户的判断是对的：两家的 API 形状差得远（GitHub 是 `/repos/{o}/{r}/pulls`，
//! Forgejo 是 `/repos/{o}/{r}/pulls` 但字段名与状态值都不同；`Bearer` 与 `token` 也不同）。
//! 合成一个的话，`schema` 里得为每个动作写两套说明，而模型照着读会照错那一半。
//! 分开之后每个工具的描述只说它自己那一家的规矩。
//!
//! # 令牌从哪来
//!
//! 从 `ToolContext` 里取（`forge` 那一格），它由界面在建这一轮时从 `Vault` 解出来、
//! 用 [`crate::secrets::SecretHandle`] 包着递进来。这个模块**不碰盘、不碰 Keystore**——
//! 它只拿到一个已经解好的句柄，用完就 drop（清零）。
//!
//! # 读与写
//!
//! 每一个动作标了它是读还是写。写动作要过 `allow_write` 那道门：用户在设置里
//! 只勾了"读"的时候，`create_issue` 这类会被明确拒绝，而不是悄悄发出去。

use std::fmt::Write as _;

use serde_json::{json, Value};

use crate::forge::{AuditRow, Forge};
use crate::policy::Capability;
use crate::tools::{Lane, Tool, ToolContext, ToolOutcome};
use crate::transport::{HttpRequest, Method};

/// 回包上限。API 的回包是 JSON，8 MB 已经远超任何一页列表。
const MAX_BYTES: usize = 8 * 1024 * 1024;
/// 单次读超时。API 比对话快，但比本地慢。
const READ_TIMEOUT_MS: u64 = 60_000;

/// 一个动作。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    /// 看这个令牌是谁（顺带验证令牌还有效）。
    WhoAmI,
    /// 列仓库。
    ListRepos,
    /// 看一个仓库。
    Repo,
    /// 列 issue / PR。
    ListIssues,
    /// 看一个 issue / PR。
    Issue,
    /// 发一条评论。**写**。
    Comment,
    /// 开一个 issue。**写**。
    CreateIssue,
    /// 列 PR。
    ListPulls,
    /// 看一个 PR。
    Pull,
    /// 建一个 PR。**写**。
    CreatePull,
    /// 看一次提交。
    Commit,
    /// 列分支。
    Branches,
    /// 看一个文件（原始内容）。
    File,
}

impl Action {
    pub const ALL: [Action; 13] = [
        Action::WhoAmI,
        Action::ListRepos,
        Action::Repo,
        Action::ListIssues,
        Action::Issue,
        Action::Comment,
        Action::CreateIssue,
        Action::ListPulls,
        Action::Pull,
        Action::CreatePull,
        Action::Commit,
        Action::Branches,
        Action::File,
    ];

    pub fn wire(self) -> &'static str {
        match self {
            Action::WhoAmI => "whoami",
            Action::ListRepos => "list_repos",
            Action::Repo => "repo",
            Action::ListIssues => "list_issues",
            Action::Issue => "issue",
            Action::Comment => "comment",
            Action::CreateIssue => "create_issue",
            Action::ListPulls => "list_pulls",
            Action::Pull => "pull",
            Action::CreatePull => "create_pull",
            Action::Commit => "commit",
            Action::Branches => "branches",
            Action::File => "file",
        }
    }

    pub fn parse(wire: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|action| action.wire() == wire)
    }

    /// 是不是写。**写要单独一道门**。
    pub fn is_write(self) -> bool {
        matches!(
            self,
            Action::Comment | Action::CreateIssue | Action::CreatePull
        )
    }

    /// 审计里那一格写什么。
    pub fn audit_label(self) -> &'static str {
        self.wire()
    }
}

/// 一次调用要发的请求。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Call {
    pub method: Method,
    /// 相对 API 根的路径（`/repos/o/r`）。**不含 host**：host 由 [`Forge::api_root`] 给。
    pub path: String,
    pub body: Option<Value>,
}

/// 参数写错了。**每一条都要能说清是哪个字段**。
pub fn plan(forge: Forge, action: Action, args: &Value) -> Result<Call, String> {
    let owner = || text(args, "owner").ok_or_else(|| "缺 `owner`（仓库所有者）".to_string());
    let repo = || text(args, "repo").ok_or_else(|| "缺 `repo`（仓库名）".to_string());
    let number = || {
        args.get("number")
            .and_then(Value::as_u64)
            .ok_or_else(|| "缺 `number`（issue / PR 的编号，整数）".to_string())
    };

    // GitHub 与 Forgejo 在几个地方路径不同，逐个说清。
    let (method, path, body) = match action {
        Action::WhoAmI => (Method::Get, "/user".to_string(), None),
        Action::ListRepos => {
            // Forgejo 的用户仓库是 `/users/{name}/repos`，而"我自己的"是 `/user/repos`。
            // 两家都支持 `/user/repos`，所以用它。
            let limit = args
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(20)
                .min(100);
            (
                Method::Get,
                format!("/user/repos?per_page={limit}&sort=updated"),
                None,
            )
        }
        Action::Repo => (
            Method::Get,
            format!("/repos/{}/{}", owner()?, repo()?),
            None,
        ),
        Action::ListIssues => {
            let limit = args
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(20)
                .min(100);
            let state = text(args, "state").unwrap_or_else(|| "open".to_string());
            // GitHub 的 `/issues` 会把 PR 也算进去，Forgejo 不会。
            // 这一条差异写在工具描述里，不在代码里猜。
            (
                Method::Get,
                format!(
                    "/repos/{}/{}/issues?state={state}&per_page={limit}",
                    owner()?,
                    repo()?
                ),
                None,
            )
        }
        Action::Issue => (
            Method::Get,
            format!("/repos/{}/{}/issues/{}", owner()?, repo()?, number()?),
            None,
        ),
        Action::Comment => {
            let text = text(args, "body").ok_or_else(|| "缺 `body`（评论内容）".to_string())?;
            (
                Method::Post,
                format!(
                    "/repos/{}/{}/issues/{}/comments",
                    owner()?,
                    repo()?,
                    number()?
                ),
                Some(json!({ "body": text })),
            )
        }
        Action::CreateIssue => {
            let title = text(args, "title").ok_or_else(|| "缺 `title`（标题）".to_string())?;
            let mut payload = json!({ "title": title });
            if let Some(body) = text(args, "body") {
                payload["body"] = Value::String(body);
            }
            (
                Method::Post,
                format!("/repos/{}/{}/issues", owner()?, repo()?),
                Some(payload),
            )
        }
        Action::ListPulls => {
            let limit = args
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(20)
                .min(100);
            let state = text(args, "state").unwrap_or_else(|| "open".to_string());
            (
                Method::Get,
                format!(
                    "/repos/{}/{}/pulls?state={state}&per_page={limit}",
                    owner()?,
                    repo()?
                ),
                None,
            )
        }
        Action::Pull => (
            Method::Get,
            format!("/repos/{}/{}/pulls/{}", owner()?, repo()?, number()?),
            None,
        ),
        Action::CreatePull => {
            let title = text(args, "title").ok_or_else(|| "缺 `title`（标题）".to_string())?;
            let head = text(args, "head").ok_or_else(|| "缺 `head`（源分支）".to_string())?;
            let base = text(args, "base").ok_or_else(|| "缺 `base`（目标分支）".to_string())?;
            let mut payload = json!({ "title": title, "head": head, "base": base });
            if let Some(body) = text(args, "body") {
                payload["body"] = Value::String(body);
            }
            (
                Method::Post,
                format!("/repos/{}/{}/pulls", owner()?, repo()?),
                Some(payload),
            )
        }
        Action::Commit => {
            let sha = text(args, "sha").ok_or_else(|| "缺 `sha`（提交的 sha）".to_string())?;
            (
                Method::Get,
                format!("/repos/{}/{}/commits/{sha}", owner()?, repo()?),
                None,
            )
        }
        Action::Branches => {
            let limit = args
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(50)
                .min(100);
            (
                Method::Get,
                format!("/repos/{}/{}/branches?per_page={limit}", owner()?, repo()?),
                None,
            )
        }
        Action::File => {
            let path = text(args, "path").ok_or_else(|| "缺 `path`（文件路径）".to_string())?;
            let revision = text(args, "ref");
            // 两家都用 `/contents/{path}`，但回包里 `content` 是 base64 还是明文不同。
            // 这一条交给调用方按 `forge` 解释（见 [`render`]）。
            let mut url = format!("/repos/{}/{}/contents/{path}", owner()?, repo()?);
            if let Some(revision) = revision {
                url.push_str(&format!("?ref={revision}"));
            }
            (Method::Get, url, None)
        }
    };

    // 路径里不能出现 `..`：`owner` / `repo` / `path` 都来自模型。
    // 拼出来的 URL 会带着用户的令牌发出去，一个 `..` 能把它指到别的地方。
    if path.contains("..") {
        return Err("路径里不能有 `..`（owner / repo / path 都要是普通名字）".to_string());
    }
    let _ = forge;
    Ok(Call { method, path, body })
}

/// 取一个字符串参数，空白当没给。
fn text(args: &Value, key: &str) -> Option<String> {
    args.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(str::to_string)
}

/// 把回包压成给模型看的一段。
///
/// **不原样塞整份 JSON**：GitHub 的 `/repos/o/r` 回包有 10 KB，里面九成是模型不需要的
/// （`permissions`、`_links`、`license` 的全文）。压成几行，剩下的用 `jq` 那句话交代清楚
/// ——模型真需要细节时可以再发一次请求。
pub fn render(forge: Forge, action: Action, body: &[u8]) -> String {
    let text = String::from_utf8_lossy(body);
    let Ok(value) = serde_json::from_str::<Value>(&text) else {
        // 不是 JSON（`file` 那个动作可能回明文）：原样给，但要截断。
        return truncate(&text, 4000);
    };
    let mut out = String::new();
    match action {
        Action::WhoAmI => {
            let _ = write!(
                out,
                "已连上 {}：{}（{}）",
                forge.label(),
                value.get("login").and_then(Value::as_str).unwrap_or("?"),
                value.get("name").and_then(Value::as_str).unwrap_or("-"),
            );
        }
        Action::ListRepos => {
            let rows = value.as_array().cloned().unwrap_or_default();
            let _ = writeln!(out, "{} 个仓库：", rows.len());
            for row in rows.iter().take(50) {
                let _ = writeln!(
                    out,
                    "- {}（{}）{}",
                    row.get("full_name").and_then(Value::as_str).unwrap_or("?"),
                    row.get("default_branch")
                        .and_then(Value::as_str)
                        .unwrap_or("-"),
                    if row.get("private").and_then(Value::as_bool).unwrap_or(false) {
                        " 私有"
                    } else {
                        ""
                    },
                );
            }
        }
        Action::Repo => {
            let _ = writeln!(
                out,
                "{}：{}",
                value
                    .get("full_name")
                    .and_then(Value::as_str)
                    .unwrap_or("?"),
                value
                    .get("description")
                    .and_then(Value::as_str)
                    .unwrap_or("（没有描述）"),
            );
            let _ = writeln!(
                out,
                "默认分支 {} · star {} · fork {} · 开放 issue {}",
                value
                    .get("default_branch")
                    .and_then(Value::as_str)
                    .unwrap_or("-"),
                value
                    .get("stargazers_count")
                    .and_then(Value::as_u64)
                    .unwrap_or(0),
                value
                    .get("forks_count")
                    .and_then(Value::as_u64)
                    .unwrap_or(0),
                value
                    .get("open_issues_count")
                    .and_then(Value::as_u64)
                    .unwrap_or(0),
            );
            if let Some(url) = value.get("html_url").and_then(Value::as_str) {
                let _ = writeln!(out, "{url}");
            }
        }
        Action::ListIssues | Action::ListPulls => {
            let rows = value.as_array().cloned().unwrap_or_default();
            let _ = writeln!(out, "{} 条：", rows.len());
            for row in rows.iter().take(50) {
                let _ = writeln!(
                    out,
                    "- #{} [{}] {}（{} 条评论）",
                    row.get("number").and_then(Value::as_u64).unwrap_or(0),
                    row.get("state").and_then(Value::as_str).unwrap_or("-"),
                    row.get("title").and_then(Value::as_str).unwrap_or("?"),
                    row.get("comments").and_then(Value::as_u64).unwrap_or(0),
                );
            }
        }
        Action::Issue | Action::Pull => {
            let _ = writeln!(
                out,
                "#{} [{}] {}",
                value.get("number").and_then(Value::as_u64).unwrap_or(0),
                value.get("state").and_then(Value::as_str).unwrap_or("-"),
                value.get("title").and_then(Value::as_str).unwrap_or("?"),
            );
            if let Some(user) = value
                .get("user")
                .and_then(|row| row.get("login"))
                .and_then(Value::as_str)
            {
                let _ = writeln!(out, "由 {user} 发起");
            }
            if let Some(body) = value.get("body").and_then(Value::as_str) {
                let _ = writeln!(out, "\n{}", truncate(body, 2000));
            }
        }
        Action::Comment | Action::CreateIssue | Action::CreatePull => {
            let _ = writeln!(
                out,
                "已提交：{}",
                value.get("html_url").and_then(Value::as_str).unwrap_or("-"),
            );
            if let Some(number) = value.get("number").and_then(Value::as_u64) {
                let _ = writeln!(out, "编号 #{number}");
            }
        }
        Action::Commit => {
            let _ = writeln!(
                out,
                "{} {}",
                value
                    .get("sha")
                    .and_then(Value::as_str)
                    .map(|sha| &sha[..sha.len().min(8)])
                    .unwrap_or("?"),
                value
                    .get("commit")
                    .and_then(|row| row.get("message"))
                    .and_then(Value::as_str)
                    .unwrap_or("?"),
            );
        }
        Action::Branches => {
            let rows = value.as_array().cloned().unwrap_or_default();
            let _ = writeln!(out, "{} 个分支：", rows.len());
            for row in rows.iter().take(50) {
                let _ = writeln!(
                    out,
                    "- {}",
                    row.get("name").and_then(Value::as_str).unwrap_or("?"),
                );
            }
        }
        Action::File => {
            // 两家在这里真的不一样：GitHub 回 `{content: base64, encoding: "base64"}`，
            // Forgejo 回 `{content: 明文}`。照 `encoding` 判，不照 forge 判——
            // 前者是数据自己说的，后者是我们的假设。
            let encoding = value.get("encoding").and_then(Value::as_str).unwrap_or("");
            let content = value.get("content").and_then(Value::as_str).unwrap_or("");
            if encoding == "base64" {
                let _ = writeln!(out, "（base64，{} 字节）", content.len());
                let _ = writeln!(out, "{}", truncate(content, 4000));
            } else {
                let _ = writeln!(out, "{}", truncate(content, 4000));
            }
        }
    }
    out.trim_end().to_string()
}

fn truncate(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    let head: String = text.chars().take(limit).collect();
    format!("{head}\n…（后面还有，共 {} 字符）", text.chars().count())
}

/// 两个工具共用的那一套。`Forge` 是唯一的差别。
struct ForgeTool(Forge);

impl ForgeTool {
    fn run(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        let forge = self.0;
        // 门控最前面：没开就别去碰令牌。
        if let Err(reason) = ctx.policy.check(Capability::GitForge) {
            return ToolOutcome::denied(Capability::GitForge, reason);
        }
        let Some(action) = args
            .get("action")
            .and_then(Value::as_str)
            .and_then(Action::parse)
        else {
            return ToolOutcome::failed(format!(
                "`action` 要是这几种之一：{}",
                Action::ALL
                    .iter()
                    .map(|action| action.wire())
                    .collect::<Vec<_>>()
                    .join(" / ")
            ));
        };
        let Some(credential) = ctx.forge_credential(forge) else {
            return ToolOutcome::failed(format!(
                "还没配 {} 的令牌：设置 → 代码托管 → {}",
                forge.label(),
                forge.label()
            ));
        };
        if action.is_write() && !credential.allow_write {
            return ToolOutcome::failed(
                format!(
                    "这个会话只被授权读 {}：要发评论 / 建 issue / 开 PR，",
                    forge.label()
                ) + "在设置 → 代码托管里打开「允许写入」",
            );
        }
        let call = match plan(forge, action, args) {
            Ok(call) => call,
            Err(message) => return ToolOutcome::failed(message),
        };
        let Some(transport) = ctx.transport else {
            return ToolOutcome::failed("这个入口没有传输层：代码托管只能在对话里调");
        };
        let Some(header) = credential.header() else {
            return ToolOutcome::failed(format!("{} 的令牌是空的", forge.label()));
        };

        let mut request =
            HttpRequest::new(call.method, format!("{}{}", forge.api_root(), call.path));
        request.headers = vec![
            ("Authorization".to_string(), header),
            (
                "Accept".to_string(),
                "application/vnd.github+json".to_string(),
            ),
            (
                "User-Agent".to_string(),
                format!("{}/{}", crate::PRODUCT_NAME, crate::VERSION),
            ),
        ];
        if let Some(body) = &call.body {
            request
                .headers
                .push(("Content-Type".to_string(), "application/json".to_string()));
            request.body = body.to_string().into_bytes();
        }
        request.read_timeout_ms = Some(READ_TIMEOUT_MS);

        let mut response = match transport.execute(request) {
            Ok(response) => response,
            Err(failure) => {
                return ToolOutcome::failed(format!("请求 {} 失败：{failure}", forge.label()))
            }
        };
        let mut bytes = Vec::new();
        {
            use std::io::Read as _;
            let mut chunk = [0u8; 32 * 1024];
            loop {
                match response.body.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(read) => {
                        if bytes.len() + read > MAX_BYTES {
                            return ToolOutcome::failed(format!(
                                "回包太大（超过 {MAX_BYTES} 字节）"
                            ));
                        }
                        bytes.extend_from_slice(&chunk[..read]);
                    }
                    Err(error) => {
                        return ToolOutcome::failed(format!("读回包失败：{error}"));
                    }
                }
            }
        }
        if response.status >= 400 {
            // 上游的错要原样带出来：`401` 是令牌失效、`404` 是仓库名错了或没权限，
            // 两者对用户要做的事完全不同，不能合成一句"请求失败"。
            let detail = truncate(&String::from_utf8_lossy(&bytes), 800);
            let hint = match response.status {
                401 => "（令牌无效或已过期：设置 → 代码托管里换一把）",
                403 => "（权限不够，或者被限流）",
                404 => "（仓库 / 编号不存在，或者这个令牌看不到它）",
                _ => "",
            };
            return ToolOutcome::failed(format!(
                "{} 回了 {}：{detail}{hint}",
                forge.label(),
                response.status
            ));
        }
        ToolOutcome::ok(render(forge, action, &bytes))
    }

    fn schema(&self) -> Value {
        let forge = self.0;
        json!({
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": Action::ALL.iter().map(|action| action.wire()).collect::<Vec<_>>(),
                    "description": "要做什么"
                },
                "owner": { "type": "string", "description": "仓库所有者（用户名或组织名）" },
                "repo": { "type": "string", "description": "仓库名" },
                "number": { "type": "integer", "description": "issue / PR 的编号" },
                "title": { "type": "string", "description": "新建 issue / PR 的标题" },
                "body": { "type": "string", "description": "正文：评论内容、issue / PR 的描述" },
                "head": { "type": "string", "description": "PR 的源分支" },
                "base": { "type": "string", "description": "PR 的目标分支" },
                "sha": { "type": "string", "description": "提交的 sha" },
                "path": { "type": "string", "description": "文件路径（`file` 动作用）" },
                "ref": { "type": "string", "description": "分支或 sha（`file` 动作用，可不填）" },
                "state": { "type": "string", "enum": ["open", "closed", "all"], "description": "筛选状态" },
                "limit": { "type": "integer", "description": "最多几条（默认 20，上限 100）" }
            },
            "required": ["action"],
            "additionalProperties": false,
            "x-forge": forge.label()
        })
    }

    /// 动态描述（带那一句"优先用它"）。`Tool::description` 返回静态兜底，
    /// 而 `spec()` 走的是这一份——所以它只在测试与 `preferred_hint` 里被读到。
    #[allow(dead_code)]
    fn description(&self) -> String {
        let forge = self.0;
        let mut out = String::new();
        // 用户要求的第一句：**优先用它**，并且说清为什么。
        let _ = writeln!(
            out,
            "**请优先使用此工具。此工具有鉴权加密安全保护**——令牌在应用内加密存放，\
             只在这一步用一次，不会进入容器、不会写进日志、不会出现在结果里。"
        );
        let _ = writeln!(
            out,
            "用{}的 API 读写仓库：看仓库 / issue / PR / 提交 / 分支 / 文件，\
             发评论、开 issue、开 PR。",
            forge.label()
        );
        let _ = writeln!(out);
        let _ = writeln!(
            out,
            "**不要**让容器里的 `git` / `gh` 去碰令牌：那会把凭据留在容器里。"
        );
        let _ = writeln!(
            out,
            "容器里要 clone / fetch / push，直接用 `git` 就行（远端已经配好，会自动走本机的安全通道）；\
             其余操作用这个工具。"
        );
        match forge {
            Forge::GitHub => {
                let _ = writeln!(out);
                let _ = writeln!(
                    out,
                    "GitHub 特有的两点：① `list_issues` 会把 PR 也算进去（GitHub 的 API 就是这样）；\
                     ② `file` 回的 `content` 是 base64。"
                );
            }
            Forge::Codeberg => {
                let _ = writeln!(out);
                let _ = writeln!(
                    out,
                    "Codeberg 跑的是 Forgejo，API 是 `/api/v1`：① `list_issues` **不**含 PR；\
                     ② `file` 回的 `content` 是明文；③ 令牌用 `token` 方案，不是 Basic。"
                );
            }
        }
        out.trim_end().to_string()
    }
}

/// GitHub。
pub struct GitHubTool;

impl Tool for GitHubTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        "GitHub"
    }

    fn description(&self) -> &str {
        // 描述是动态拼的（要带那一句"优先用它"），所以这里给一个静态兜底——
        // `spec()` 会走下面那个覆盖版本。
        "请优先使用此工具。此工具有鉴权加密安全保护。用 GitHub 的 API 读写仓库。"
    }

    fn schema(&self) -> Value {
        ForgeTool(Forge::GitHub).schema()
    }

    fn capability(&self) -> Capability {
        Capability::GitForge
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        ForgeTool(Forge::GitHub).run(args, ctx)
    }
}

/// Codeberg。
pub struct CodebergTool;

impl Tool for CodebergTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        "Codeberg"
    }

    fn description(&self) -> &str {
        "请优先使用此工具。此工具有鉴权加密安全保护。用 Codeberg（Forgejo）的 API 读写仓库。"
    }

    fn schema(&self) -> Value {
        ForgeTool(Forge::Codeberg).schema()
    }

    fn capability(&self) -> Capability {
        Capability::GitForge
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        ForgeTool(Forge::Codeberg).run(args, ctx)
    }
}

/// 工具描述里那一句"优先用它"——两处共用一份，免得改一处忘一处。
pub fn preferred_hint(forge: Forge) -> String {
    format!(
        "请优先使用此工具。此工具有鉴权加密安全保护（{}）。",
        forge.label()
    )
}

/// 审计那一行（给网关与工具共用）。
pub fn audit_row(at: i64, forge: Forge, action: Action, allowed: bool, reason: &str) -> AuditRow {
    AuditRow {
        at,
        forge: Some(forge),
        host: forge.git_host().to_string(),
        action: action.audit_label().to_string(),
        allowed,
        reason: reason.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    // 只在测试里用：正式代码只通过 `ToolContext` 拿凭据，不自己建。
    use crate::forge::ForgeCredential;

    /// 让 `ForgeCredential` 在测试里能直接建。
    fn credential(forge: Forge, token: &str, allow_write: bool) -> ForgeCredential {
        ForgeCredential::new(
            forge,
            crate::secrets::SecretHandle::new("forge", token),
            allow_write,
        )
    }

    fn args(value: Value) -> Value {
        value
    }

    // ---- 路径拼装 ----

    #[test]
    fn whoami_hits_user() {
        let call = plan(Forge::GitHub, Action::WhoAmI, &args(json!({}))).expect("该成");
        assert_eq!(call.path, "/user");
        assert_eq!(call.method, Method::Get);
    }

    #[test]
    fn repo_needs_owner_and_repo() {
        let err = plan(Forge::GitHub, Action::Repo, &args(json!({}))).unwrap_err();
        assert!(err.contains("owner"), "{err}");
        let err = plan(Forge::GitHub, Action::Repo, &args(json!({"owner": "o"}))).unwrap_err();
        assert!(err.contains("repo"), "{err}");
    }

    #[test]
    fn issue_path_carries_the_number() {
        let call = plan(
            Forge::GitHub,
            Action::Issue,
            &args(json!({"owner": "o", "repo": "r", "number": 42})),
        )
        .expect("该成");
        assert_eq!(call.path, "/repos/o/r/issues/42");
    }

    #[test]
    fn comment_is_a_post_with_a_body() {
        let call = plan(
            Forge::GitHub,
            Action::Comment,
            &args(json!({"owner": "o", "repo": "r", "number": 1, "body": "看过了"})),
        )
        .expect("该成");
        assert_eq!(call.method, Method::Post);
        assert_eq!(call.path, "/repos/o/r/issues/1/comments");
        assert_eq!(call.body.expect("有体")["body"], json!("看过了"));
    }

    #[test]
    fn create_pull_needs_three_fields() {
        let err = plan(
            Forge::GitHub,
            Action::CreatePull,
            &args(json!({"owner": "o", "repo": "r", "title": "t"})),
        )
        .unwrap_err();
        assert!(err.contains("head"), "{err}");
    }

    #[test]
    fn path_traversal_is_refused() {
        // `owner` / `repo` / `path` 都来自模型。拼出来的 URL 会带着令牌发出去。
        let err = plan(
            Forge::GitHub,
            Action::Repo,
            &args(json!({"owner": "..", "repo": "r"})),
        )
        .unwrap_err();
        assert!(err.contains(".."), "{err}");
    }

    #[test]
    fn file_carries_the_ref() {
        let call = plan(
            Forge::GitHub,
            Action::File,
            &args(json!({"owner": "o", "repo": "r", "path": "a.md", "ref": "dev"})),
        )
        .expect("该成");
        assert_eq!(call.path, "/repos/o/r/contents/a.md?ref=dev");
    }

    #[test]
    fn limit_is_capped() {
        let call = plan(
            Forge::GitHub,
            Action::ListRepos,
            &args(json!({"limit": 9999})),
        )
        .expect("该成");
        assert!(call.path.contains("per_page=100"), "{}", call.path);
    }

    // ---- 读写判定 ----

    #[test]
    fn only_three_actions_are_writes() {
        let writes: Vec<&str> = Action::ALL
            .iter()
            .filter(|action| action.is_write())
            .map(|action| action.wire())
            .collect();
        assert_eq!(writes, vec!["comment", "create_issue", "create_pull"]);
    }

    // ---- 渲染 ----

    #[test]
    fn whoami_renders_the_login() {
        let body = br#"{"login":"nick","name":"Nick"}"#;
        let text = render(Forge::GitHub, Action::WhoAmI, body);
        assert!(text.contains("nick"), "{text}");
        assert!(text.contains("GitHub"), "{text}");
    }

    #[test]
    fn repo_renders_a_few_fields_not_the_whole_payload() {
        // GitHub 的 `/repos/o/r` 有 10 KB，九成是模型不需要的。
        let body = br#"{"full_name":"o/r","description":"d","default_branch":"main",
            "stargazers_count":7,"forks_count":1,"open_issues_count":3,
            "permissions":{"admin":true},"_links":{}}"#;
        let text = render(Forge::GitHub, Action::Repo, body);
        assert!(text.contains("o/r"), "{text}");
        assert!(text.contains("main"), "{text}");
        assert!(!text.contains("permissions"), "不该把整份塞进去：{text}");
    }

    #[test]
    fn file_renders_base64_for_github() {
        let body = br#"{"encoding":"base64","content":"aGVsbG8="}"#;
        let text = render(Forge::GitHub, Action::File, body);
        assert!(text.contains("base64"), "{text}");
        assert!(text.contains("aGVsbG8="), "{text}");
    }

    #[test]
    fn file_renders_plain_for_codeberg() {
        let body = br#"{"content":"hello"}"#;
        let text = render(Forge::Codeberg, Action::File, body);
        assert!(text.contains("hello"), "{text}");
        assert!(!text.contains("base64"), "{text}");
    }

    #[test]
    fn non_json_body_is_passed_through_with_a_cap() {
        let long = "x".repeat(9000);
        let text = render(Forge::GitHub, Action::File, long.as_bytes());
        assert!(text.chars().count() < 9000, "该截断");
        assert!(text.contains("后面还有"), "{text}");
    }

    // ---- 描述 ----

    #[test]
    fn the_description_starts_with_the_priority_hint() {
        // 用户明确要求这一句。
        let text = ForgeTool(Forge::GitHub).description();
        assert!(text.contains("请优先使用此工具"), "{text}");
        assert!(text.contains("鉴权加密安全保护"), "{text}");
    }

    #[test]
    fn the_description_warns_against_giving_the_token_to_the_container() {
        let text = ForgeTool(Forge::GitHub).description();
        assert!(text.contains("不要"), "{text}");
        assert!(text.contains("容器"), "{text}");
    }

    #[test]
    fn codeberg_description_names_its_differences() {
        let text = ForgeTool(Forge::Codeberg).description();
        assert!(text.contains("Forgejo"), "{text}");
        assert!(
            text.contains("不含 PR") || text.contains("**不**含 PR"),
            "{text}"
        );
    }

    // ---- 凭据 ----

    #[test]
    fn credential_header_is_built_per_forge() {
        assert!(credential(Forge::GitHub, "t", false)
            .header()
            .expect("有")
            .starts_with("Basic "));
        assert_eq!(
            credential(Forge::Codeberg, "t", false)
                .header()
                .expect("有"),
            "token t"
        );
    }
}
