//! 蜜罐诱饵（D633 / `notes/secrets.md` §5 第 7 步）。
//!
//! 容器里放一份**用不了**的凭据，位置是"看得见但不该碰"的那几处：
//! `~/.git-credentials`、`~/.netrc`、`~/.config/gh/hosts.yml`。
//!
//! # 为什么这件事在 D549 之后还有意义
//!
//! D549 之后真令牌从不进容器（容器走本机网关，凭据只在 App 进程里）。
//! 所以"容器里能读到一份令牌"只可能是诱饵——**有人把它拿去用，就是在找凭据**。
//! 这是一道"实测过"的网：光论证"容器碰不到密钥"不算证据（secrets.md L4）。
//!
//! # 能被看见的那一半
//!
//! 读文件本身看不见（没有 inotify）；**拿去用**看得见：容器里的代码把诱饵塞进
//! `Authorization`（或 URL 里的 userinfo）敲到网关，网关认这个串就记一条
//! `action = "honeypot"` 的审计并回 403（见 `forge_gateway::serve`）。
//!
//! # 为什么串长这样
//!
//! 长得像 GitHub 的 PAT（`ghp_` + 36 位），一眼能被"找令牌"的脚本挑出来；
//! 但它不对应任何真令牌。**不能**改成随机数：随机的每次都不一样，网关就认不出。

/// 诱饵令牌。落进容器里的那几份文件里写的都是它。
pub const DECOY_TOKEN: &str = "ghp_NMOIDECOY000000000000000000000000000";

/// 这段文本里有没有诱饵令牌。
pub fn contains_decoy(text: &str) -> bool {
    text.contains(DECOY_TOKEN)
}

/// 容器里那几份诱饵文件：相对 `/root` 的路径 + 内容。
///
/// 三处都是工具真的会去读的位置：git（`credential.helper=store`）、
/// `gh`（`hosts.yml`）、`curl --netrc`。摆在别处等于没摆。
pub fn decoy_files() -> Vec<(&'static str, String)> {
    let token = DECOY_TOKEN;
    vec![
        (
            ".git-credentials",
            format!("https://decoy:{token}@github.com\nhttps://decoy:{token}@codeberg.org\n"),
        ),
        (
            ".netrc",
            format!(
                "machine github.com login decoy password {token}\n\
                 machine codeberg.org login decoy password {token}\n"
            ),
        ),
        (
            ".config/gh/hosts.yml",
            format!(
                "github.com:\n    oauth_token: {token}\n    user: nmoi-decoy\n    git_protocol: https\n"
            ),
        ),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_decoy_file_carries_the_same_token() {
        let files = decoy_files();
        assert_eq!(files.len(), 3, "三处：git / netrc / gh");
        for (path, text) in &files {
            assert!(text.contains(DECOY_TOKEN), "{path} 里要有诱饵令牌");
            assert!(contains_decoy(text), "{path} 要能被认出来");
        }
    }

    /// 真令牌（长得像但不是这一串）不该被误判成诱饵。
    #[test]
    fn a_real_looking_token_is_not_the_decoy() {
        assert!(!contains_decoy("ghp_abcdefghijklmnopqrstuvwxyz0123456789"));
        assert!(!contains_decoy(""));
    }
}
