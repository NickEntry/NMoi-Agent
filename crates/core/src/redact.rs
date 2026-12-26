//! 写入时刻脱敏（设计文档 §5.6）。
//!
//! 归档层是新的泄露面：工具输出会混入凭据，一旦进归档就同时存在于上下文、磁盘、
//! 索引、undo 日志与导出包。事后清理一定漏，所以脱敏必须在写入时刻做。
//!
//! 导出时再扫一次（`contains_secret`），默认剔除归档原文，只留指针与描述。

use std::sync::OnceLock;

use regex::Regex;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RedactionKind {
    GithubToken,
    /// 代码托管平台那些 `glpat-` / `forgejo` 之类（D553）：`glpat-`、`gldt-`、`glrt-`、`gloas-`。
    GitlabToken,
    /// Codeberg / Forgejo 的令牌。它**没有固定前缀**，靠 `Authorization: token <40 hex>` 这种上下文认。
    ForgejoToken,
    /// Slack：`xoxb-` / `xoxp-` / `xoxa-` / `xoxr-` / `xoxs-`。
    SlackToken,
    /// Google API key：`AIza` 开头 39 位。
    GoogleApiKey,
    /// Stripe：`sk_live_` / `rk_live_`（测试态的 `_test_` 不算凭据，但一起收）。
    StripeKey,
    /// 任意 `Bearer <长串>` 头。
    BearerToken,
    ApiKey,
    AwsAccessKeyId,
    PrivateKeyBlock,
    UrlCredentials,
    Jwt,
}

impl RedactionKind {
    pub fn placeholder(self) -> &'static str {
        match self {
            RedactionKind::GithubToken => "[REDACTED:github_token]",
            RedactionKind::GitlabToken => "[REDACTED:gitlab_token]",
            RedactionKind::ForgejoToken => "[REDACTED:forgejo_token]",
            RedactionKind::SlackToken => "[REDACTED:slack_token]",
            RedactionKind::GoogleApiKey => "[REDACTED:google_api_key]",
            RedactionKind::StripeKey => "[REDACTED:stripe_key]",
            RedactionKind::BearerToken => "[REDACTED:bearer_token]",
            RedactionKind::ApiKey => "[REDACTED:api_key]",
            RedactionKind::AwsAccessKeyId => "[REDACTED:aws_access_key_id]",
            RedactionKind::PrivateKeyBlock => "[REDACTED:private_key]",
            RedactionKind::UrlCredentials => "[REDACTED:url_credentials]",
            RedactionKind::Jwt => "[REDACTED:jwt]",
        }
    }
}

/// 一次脱敏的结果。`hits` 只记录类型与命中长度，不保留原文片段。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Redaction {
    pub text: String,
    pub hits: Vec<RedactionHit>,
}

impl Redaction {
    pub fn is_clean(&self) -> bool {
        self.hits.is_empty()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RedactionHit {
    pub kind: RedactionKind,
    pub matched_len: usize,
}

struct Patterns {
    github: Regex,
    gitlab: Regex,
    forgejo: Regex,
    slack: Regex,
    google: Regex,
    stripe: Regex,
    bearer: Regex,
    api_key: Regex,
    aws: Regex,
    pem: Regex,
    url_creds: Regex,
    jwt: Regex,
}

fn patterns() -> &'static Patterns {
    static PATTERNS: OnceLock<Patterns> = OnceLock::new();
    PATTERNS.get_or_init(|| Patterns {
        // GitHub 有四代前缀：`ghp_`（经典 PAT）、`gho_`（OAuth）、`ghu_`（用户）、`ghs_`（服务）、
        // `ghr_`（refresh）。只认 `ghp_` 的话，其余四种会原样漏过去。
        github: Regex::new(r"gh[pousr]_[A-Za-z0-9]{20,}").expect("github token regex"),
        // GitLab：`glpat-`（PAT）、`gldt-`（部署令牌）、`glrt-`（runner）、`gloas-`（OAuth）。
        gitlab: Regex::new(r"gl(?:pat|dt|rt|oas)-[A-Za-z0-9_\-]{16,}")
            .expect("gitlab token regex"),
        // Codeberg / Forgejo 的令牌没有固定前缀，只能靠**上下文**认：
        // `Authorization: token <40 hex>`、`?token=<40 hex>`、`--token <40 hex>`。
        // 单独一串 40 hex 不当凭据（commit sha 也是这个形状）。
        forgejo: Regex::new(
            r"(?i)(?:authorization\s*:\s*token|--token[= ]|access_token=|token=)\s*[A-Za-z0-9_\-]{20,}",
        )
        .expect("forgejo token regex"),
        slack: Regex::new(r"xox[abprs]-[A-Za-z0-9\-]{10,}").expect("slack token regex"),
        google: Regex::new(r"AIza[0-9A-Za-z_\-]{35}").expect("google api key regex"),
        stripe: Regex::new(r"(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}").expect("stripe key regex"),
        // `Bearer <长串>`：JWT 那一类会先被 jwt 收掉，这里收的是其余不透明令牌。
        // 长度门槛 20 是为了不把 `Bearer abc` 这种示例也当成凭据。
        bearer: Regex::new(r"(?i)bearer\s+[A-Za-z0-9._\-]{20,}").expect("bearer regex"),
        api_key: Regex::new(r"sk-[A-Za-z0-9_\-]{16,}").expect("api key regex"),
        aws: Regex::new(r"AKIA[0-9A-Z]{16}").expect("aws key regex"),
        pem: Regex::new(
            r"(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----",
        )
        .expect("pem regex"),
        url_creds: Regex::new(r"([a-zA-Z][a-zA-Z0-9+.\-]*://)[^/\s:@]+:[^/\s@]*@")
            .expect("url credentials regex"),
        jwt: Regex::new(r"eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}")
            .expect("jwt regex"),
    })
}

/// 脱敏。按固定顺序逐类替换，返回替换后的文本与命中记录。
pub fn redact(input: &str) -> Redaction {
    let patterns = patterns();
    let mut text = input.to_string();
    let mut hits = Vec::new();

    // URL 凭据先处理：它的 userinfo 里可能又含 token，先摘掉整段更稳。
    let mut hit_len = 0;
    text = patterns
        .url_creds
        .replace_all(&text, |caps: &regex::Captures<'_>| {
            hit_len += caps.get(0).map(|m| m.as_str().len()).unwrap_or(0);
            format!("{}[REDACTED:url_credentials]@", &caps[1])
        })
        .into_owned();
    if hit_len > 0 {
        hits.push(RedactionHit {
            kind: RedactionKind::UrlCredentials,
            matched_len: hit_len,
        });
    }

    for (kind, regex) in [
        (RedactionKind::PrivateKeyBlock, &patterns.pem),
        (RedactionKind::GithubToken, &patterns.github),
        (RedactionKind::GitlabToken, &patterns.gitlab),
        (RedactionKind::SlackToken, &patterns.slack),
        (RedactionKind::GoogleApiKey, &patterns.google),
        (RedactionKind::StripeKey, &patterns.stripe),
        (RedactionKind::AwsAccessKeyId, &patterns.aws),
        (RedactionKind::ApiKey, &patterns.api_key),
        (RedactionKind::Jwt, &patterns.jwt),
        // 顺序有讲究：`Bearer` 放最后，前面那几类先被各自的规则收走，
        // 剩下的不透明令牌才归它。反过来的话，一个 `Bearer ghp_xxx` 会被整段吞成
        // `[REDACTED:bearer_token]`，丢掉"这是 GitHub 令牌"这条更有用的信息。
        (RedactionKind::BearerToken, &patterns.bearer),
        // Forgejo 那条要放在最后：它匹配的是整段 `Authorization: token xxx`，
        // 放在前面会把上面几类能认出来的也一并吞掉。
        (RedactionKind::ForgejoToken, &patterns.forgejo),
    ] {
        let mut matched = 0usize;
        let replaced = regex.replace_all(&text, |caps: &regex::Captures<'_>| {
            matched += caps.get(0).map(|m| m.as_str().len()).unwrap_or(0);
            kind.placeholder().to_string()
        });
        if matched > 0 {
            hits.push(RedactionHit {
                kind,
                matched_len: matched,
            });
            text = replaced.into_owned();
        }
    }

    Redaction { text, hits }
}

/// 导出前的二次扫描：文本里是否还残留凭据特征。
pub fn contains_secret(text: &str) -> bool {
    let patterns = patterns();
    patterns.github.is_match(text)
        || patterns.gitlab.is_match(text)
        || patterns.slack.is_match(text)
        || patterns.google.is_match(text)
        || patterns.stripe.is_match(text)
        || patterns.bearer.is_match(text)
        || patterns.forgejo.is_match(text)
        || patterns.api_key.is_match(text)
        || patterns.aws.is_match(text)
        || patterns.pem.is_match(text)
        || patterns.url_creds.is_match(text)
        || patterns.jwt.is_match(text)
}

/// 只报**是哪一类**，不带原文（D553）。
///
/// 与 [`contains_secret`] 的区别：那个是布尔，给导出那一步用；这个给库体检用——
/// 用户要知道"这一行里有一份 GitHub 令牌"，而不是"有东西"。**不回传片段**：
/// 那等于把凭据又抄进报告，报告本身又要被导出、被截图。
pub fn secret_kinds(text: &str) -> Vec<RedactionKind> {
    let patterns = patterns();
    let mut kinds = Vec::new();
    for (kind, regex) in [
        (RedactionKind::PrivateKeyBlock, &patterns.pem),
        (RedactionKind::GithubToken, &patterns.github),
        (RedactionKind::GitlabToken, &patterns.gitlab),
        (RedactionKind::SlackToken, &patterns.slack),
        (RedactionKind::GoogleApiKey, &patterns.google),
        (RedactionKind::StripeKey, &patterns.stripe),
        (RedactionKind::AwsAccessKeyId, &patterns.aws),
        (RedactionKind::ApiKey, &patterns.api_key),
        (RedactionKind::Jwt, &patterns.jwt),
        (RedactionKind::UrlCredentials, &patterns.url_creds),
        (RedactionKind::BearerToken, &patterns.bearer),
        (RedactionKind::ForgejoToken, &patterns.forgejo),
    ] {
        if regex.is_match(text) && !kinds.contains(&kind) {
            kinds.push(kind);
        }
    }
    kinds
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redacts_github_token() {
        let result = redact("Authorization: token ghp_0123456789abcdefghijABCDEFGHIJ");
        assert!(result.text.contains("[REDACTED:github_token]"));
        assert!(!result.text.contains("ghp_"));
        assert_eq!(result.hits[0].kind, RedactionKind::GithubToken);
    }

    #[test]
    fn redacts_api_key_and_aws() {
        let result = redact("key=sk-abcdefghijklmnop1234567890 aws=AKIAIOSFODNN7EXAMPLE");
        assert!(result.text.contains("[REDACTED:api_key]"));
        assert!(result.text.contains("[REDACTED:aws_access_key_id]"));
        assert!(!contains_secret(&result.text));
    }

    #[test]
    fn redacts_pem_block() {
        let pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow...\n-----END RSA PRIVATE KEY-----";
        let result = redact(pem);
        assert_eq!(result.text, "[REDACTED:private_key]");
    }

    #[test]
    fn redacts_url_credentials_but_keeps_host() {
        let result = redact("clone https://user:s3cret@github.com/x/y.git");
        assert!(result
            .text
            .contains("https://[REDACTED:url_credentials]@github.com"));
        assert!(!result.text.contains("s3cret"));
    }

    #[test]
    fn redacts_jwt() {
        let jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVPmB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        let result = redact(jwt);
        assert!(result.text.contains("[REDACTED:jwt]"));
        assert!(!result.text.contains("eyJhbGciOiJIUzI1NiJ9"));
    }

    #[test]
    fn leaves_ordinary_text_alone() {
        let text = "端口是 7411，金额用整数分，日志前缀 ZX-。";
        let result = redact(text);
        assert_eq!(result.text, text);
        assert!(result.is_clean());
        assert!(!contains_secret(text));
    }

    #[test]
    fn redaction_is_idempotent() {
        let first = redact("sk-abcdefghijklmnop1234567890");
        let second = redact(&first.text);
        assert_eq!(first.text, second.text);
        assert!(second.is_clean());
    }
    // ---- 第 8 步新认的几类（D553） ----

    /// GitHub 有四代前缀。只认 `ghp_` 的话，另外四种会原样漏过去。
    #[test]
    fn all_github_token_prefixes_are_redacted() {
        for token in [
            "ghp_0123456789abcdefghijABCDEFGHIJ",
            "gho_0123456789abcdefghijABCDEFGHIJ",
            "ghu_0123456789abcdefghijABCDEFGHIJ",
            "ghs_0123456789abcdefghijABCDEFGHIJ",
            "ghr_0123456789abcdefghijABCDEFGHIJ",
        ] {
            let result = redact(token);
            assert!(
                result.text.contains("[REDACTED:github_token]"),
                "{token} 没被认出来：{}",
                result.text
            );
        }
    }

    #[test]
    fn gitlab_tokens_are_redacted() {
        for token in [
            "glpat-abcdefghij1234567890",
            "gldt-abcdefghij1234567890",
            "glrt-abcdefghij1234567890",
        ] {
            let result = redact(&format!("token: {token}"));
            assert!(
                result.text.contains("[REDACTED:gitlab_token]"),
                "{token} 没被认出来：{}",
                result.text
            );
        }
    }

    #[test]
    fn slack_google_and_stripe_are_redacted() {
        let cases = [
            ("xoxb-1234567890-abcdefghij", "[REDACTED:slack_token]"),
            (
                "AIzaSyA1234567890abcdefghijklmnopqrstuv",
                "[REDACTED:google_api_key]",
            ),
            ("sk_live_abcdefghij1234567890", "[REDACTED:stripe_key]"),
        ];
        for (token, placeholder) in cases {
            let result = redact(&format!("key={token}"));
            assert!(
                result.text.contains(placeholder),
                "{token} 没被认出来：{}",
                result.text
            );
            assert!(
                !result.text.contains(token),
                "{token} 还在：{}",
                result.text
            );
        }
    }

    /// `Bearer <长串>` 收得住；`Bearer abc` 这种示例不收。
    #[test]
    fn a_bearer_header_is_redacted_but_a_short_word_is_not() {
        let long = redact("Authorization: Bearer abcdefghij1234567890klmnop");
        assert!(
            long.text.contains("[REDACTED:bearer_token]"),
            "{}",
            long.text
        );
        assert!(
            !long.text.contains("abcdefghij1234567890klmnop"),
            "{}",
            long.text
        );

        let short = redact("Authorization: Bearer abc");
        assert!(short.is_clean(), "太短的不当凭据：{}", short.text);
    }

    /// Forgejo 的令牌没有固定前缀，靠上下文认；单独一串 40 位 hex 不认。
    #[test]
    fn a_forgejo_token_needs_context() {
        let with_context = redact("Authorization: token 0123456789abcdef0123456789abcdef01234567");
        assert!(
            with_context.text.contains("[REDACTED:forgejo_token]"),
            "{}",
            with_context.text
        );
        assert!(
            !with_context
                .text
                .contains("0123456789abcdef0123456789abcdef01234567"),
            "{}",
            with_context.text
        );

        // commit sha 也是 40 位 hex——不能当凭据。
        let sha = redact("commit 3f2a9c1e7b4d5a6f8e9d0c1b2a3f4e5d6c7b8a90");
        assert!(sha.is_clean(), "sha 不是凭据：{}", sha.text);
    }

    /// `Bearer ghp_xxx` 要报成 GitHub 令牌，不是"不透明 bearer"。
    #[test]
    fn a_specific_kind_wins_over_the_generic_bearer() {
        let result = redact("Authorization: Bearer ghp_0123456789abcdefghijABCDEFGHIJ");
        assert!(
            result.text.contains("[REDACTED:github_token]"),
            "{}",
            result.text
        );
        assert_eq!(result.hits[0].kind, RedactionKind::GithubToken);
    }

    /// `secret_kinds` 只报类型，**不带原文**。
    #[test]
    fn secret_kinds_names_types_without_the_text() {
        let text = "token=ghp_0123456789abcdefghijABCDEFGHIJ 和 sk-abcdefghijklmnop1234567890";
        let kinds = secret_kinds(text);
        assert!(kinds.contains(&RedactionKind::GithubToken), "{kinds:?}");
        assert!(kinds.contains(&RedactionKind::ApiKey), "{kinds:?}");
        // 占位符里没有原文的任何一段。
        for kind in &kinds {
            assert!(!kind.placeholder().contains("ghp_"), "{kind:?}");
        }
    }
}
