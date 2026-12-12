//! 密钥句柄与保管（P7.5 第 1 步，D548）。
//!
//! # 这一层解决什么
//!
//! 容器里跑的代码（装依赖、跑 build、执行仓库里的脚本）**不可信**——它与 App 同 UID，
//! 看得见 App 私有目录里的一切。所以"把密钥藏好"这个目标本身就是错的；
//! 正确的目标是：**让不可信代码即使拿到它能看见的一切，也拿不到能长期滥用的凭据**。
//!
//! 这一层只做其中最基础的一件：**让明文只在一个地方存在，而且那个地方不会被
//! 顺手打印出来**。它不解决交付（那是 `broker` 的事，P7.5 第 3 步）。
//!
//! # 三条判据
//!
//! ```text
//! ① Debug / Display 任何一条路径都不出明文   —— 日志、panic、错误链都会打印它
//! ② 内存里的字节在 drop 时清零               —— core dump 与换页都不会留下明文
//! ③ 要明文必须显式调用 `expose()`           —— 调用点在代码里数得出来
//! ```
//!
//! 第 ① 条最要紧：`#[derive(Debug)]` 会把它带进任何 `{:?}`，而 `{:?}` 出现在
//! 日志、断言失败、`unwrap()` 的 panic 消息里。一次都躲不过。
//!
//! # 为什么不在这里做加密
//!
//! 加密是**平台**的事：Android 走 Keystore（`Vault.kt` 已经在做），桌面走 keyring 或
//! Argon2id 口令派生。core 不认识那些 API，也不该认识。所以这里的 [`Vault`] 是一个
//! **trait**，平台实现它；[`MemoryVault`] 是给测试与"这一轮不需要持久化"用的。
//!
//! # 与 `redact` 的分工
//!
//! `redact` 管**已经流出去的文字**（工具输出、归档）——它做的是事后补救，因为
//! 那些文字已经不由我们控制。这一层管**还没流出去的东西**：从源头就不给它变成
//! 字符串的机会。两者不重叠，也不能互相替代。

use std::collections::BTreeMap;
use std::fmt;

use zeroize::Zeroize;

/// 一份明文密钥。
///
/// # 为什么不是 `String`
///
/// `String` 会被 `Debug` 原样打印、会被 `Clone` 悄悄复制好几份、会在 `drop` 时
/// 把内存还给分配器而不清零。这三件事在这里都是缺陷。
///
/// 所以：
///
/// - 自己实现 `Debug` / `Display`，只输出长度与指纹；
/// - **不实现 `Clone`**（要复制就再走一次 `Vault::get`，那一次会被审计）；
/// - `Drop` 时用 `zeroize` 把字节清零。
pub struct SecretHandle {
    /// 明文。只在 `expose()` 与 `Drop` 里被读。
    bytes: Vec<u8>,
    /// 它在保管层里的名字（`provider:default` 这类）。**不是明文**，可以打印。
    name: String,
}

impl SecretHandle {
    /// 包一份明文。
    ///
    /// 只在 `Vault` 实现里调用——别的地方拿到明文时它已经是 `SecretHandle` 了。
    pub fn new(name: impl Into<String>, plain: impl Into<Vec<u8>>) -> Self {
        Self {
            bytes: plain.into(),
            name: name.into(),
        }
    }

    /// 它的名字（不含明文）。
    pub fn name(&self) -> &str {
        &self.name
    }

    /// 长度。**这个数可以打印**：它说明"配没配、大概多长"，
    /// 而长度本身不是可用的凭据（与"记住密码是 32 位"同级别）。
    pub fn len(&self) -> usize {
        self.bytes.len()
    }

    pub fn is_empty(&self) -> bool {
        self.bytes.is_empty()
    }

    /// 前 6 个字符的指纹，用来在审计与日志里认出"是不是同一把钥匙"。
    ///
    /// 为什么是 6：够区分同一个人手里的几把钥匙，又短到不足以还原。
    /// 与 `notes/secrets.md` §4「交付给 git 的令牌不进日志，只记指纹（前 6 位 + 长度）」
    /// 是同一个约定。
    ///
    /// 非 UTF-8 的字节按 `?` 处理：这一层不该因为密钥里有二进制就 panic。
    pub fn fingerprint(&self) -> String {
        let head: String = self
            .bytes
            .iter()
            .take(6)
            .map(|byte| {
                if byte.is_ascii_graphic() {
                    *byte as char
                } else {
                    '?'
                }
            })
            .collect();
        if self.bytes.len() > 6 {
            format!("{head}…")
        } else {
            head
        }
    }

    /// **唯一**能拿到明文的入口。
    ///
    /// 名字故意取得难听：调用点出现在 `grep` 结果里时，读的人立刻知道
    /// "这里明文露出来了"，而那一处要能解释清楚为什么非露不可。
    ///
    /// 返回值是借用而不是 `String`：交给调用方一份 owned 的 `String` 等于
    /// 明文又多了一份不受这一层管的副本。
    pub fn expose(&self) -> &[u8] {
        &self.bytes
    }

    /// 明文当 UTF-8 读。不是合法 UTF-8 就返回 `None`——不猜、不替换。
    pub fn expose_str(&self) -> Option<&str> {
        std::str::from_utf8(&self.bytes).ok()
    }
}

/// `Debug` 只给名字、长度与指纹。
///
/// 这一条是整套设计的**主要防线**：`{:?}` 出现在日志、断言失败、`unwrap()` 的
/// panic 消息里，任何一处漏掉都会把明文写进日志文件（而日志会被导出、被贴进 issue）。
impl fmt::Debug for SecretHandle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SecretHandle")
            .field("name", &self.name)
            .field("len", &self.bytes.len())
            .field("fingerprint", &self.fingerprint())
            .finish()
    }
}

/// `Display` 同 `Debug`：`format!("{handle}")` 也不该出明文。
impl fmt::Display for SecretHandle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "SecretHandle({}, {} 字节, {})",
            self.name,
            self.bytes.len(),
            self.fingerprint()
        )
    }
}

/// drop 时清零。
///
/// `zeroize` 用的是"编译器不容易优化掉"的写法（`volatile` 语义 + 内存屏障）。
/// 手写 `for byte in &mut self.bytes { *byte = 0 }` 会被 LLVM 判定为死存储删掉——
/// 而那正好发生在"这个值马上就要被释放"的时候。
impl Drop for SecretHandle {
    fn drop(&mut self) {
        self.bytes.zeroize();
        // 名字不是明文，但它可能带"哪个供应商"，一起清掉不亏。
        self.name.zeroize();
    }
}

/// 保管层。平台各实现一份。
///
/// # 为什么是同步 trait
///
/// Android 的 Keystore 调用是同步的（一次几毫秒），桌面 keyring 也是。
/// 做成 `async` 会逼着每个实现包一层 `block_on`，而调用点本来就在 IO 线程上。
pub trait Vault {
    /// 读一份。没有就是 `None`（**不是错误**：没配过是正常状态）。
    fn get(&self, name: &str) -> Option<SecretHandle>;

    /// 写一份。覆盖旧的。
    fn put(&mut self, name: &str, secret: SecretHandle) -> Result<(), VaultError>;

    /// 删一份。删不存在的不算错（幂等）。
    fn remove(&mut self, name: &str) -> Result<(), VaultError>;

    /// 有哪几份。**只给名字**，不给内容，也不给长度。
    fn names(&self) -> Vec<String>;

    /// 有没有这一份。默认实现走 [`Self::get`]——但平台实现应该覆盖它：
    /// "只看在不在"不该触发一次解密（`Vault.kt` 里那条注释是同一个理由）。
    fn has(&self, name: &str) -> bool {
        self.get(name).is_some()
    }
}

/// 保管层出错的原因。
///
/// 分开而不是一个 `String`：调用点要能分清"没有这一份"（正常）与"解不开"（要用户重填）。
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum VaultError {
    /// 平台层的加密/解密失败（Keystore 换了、设备重置、密文坏了）。
    #[error("保管层打不开：{0}")]
    Unavailable(String),
    /// 写不进去（磁盘满、权限）。
    #[error("写不进保管层：{0}")]
    WriteFailed(String),
    /// 名字不合法。**路径穿越要在这里挡住**：名字会被平台拿去拼文件名。
    #[error("名字不合法：{0}")]
    BadName(String),
}

/// 名字的合法形状：字母、数字、`-`、`_`、`:`、`.`，1–64 个字符。
///
/// 为什么要管：平台实现会把名字拼进文件名（`vault/provider-<id>.bin`）。
/// 库里读出来的一个 `../..` 就能写到别处去——而这一层的输入里，
/// 名字**来自配置**，配置来自用户手改的导出文件。
pub fn valid_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 64
        && name
            .chars()
            .all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_' | ':' | '.'))
        // `..` 单独挡：上面那几个字符允许 `.`，所以 `../x` 能通过字符集检查。
        && !name.contains("..")
}

/// 内存里的保管层。**只给测试与"这一轮不需要跨重启"的场景用**。
///
/// 它的明文就在进程堆上（只是被 `SecretHandle` 包着）。真机上不要用它：
/// 进程被 dump 的时候，这一层什么都挡不住。
#[derive(Default)]
pub struct MemoryVault {
    rows: BTreeMap<String, SecretHandle>,
}

impl MemoryVault {
    pub fn new() -> Self {
        Self::default()
    }

    /// 有几份。测试与审计用。
    pub fn len(&self) -> usize {
        self.rows.len()
    }

    pub fn is_empty(&self) -> bool {
        self.rows.is_empty()
    }
}

impl Vault for MemoryVault {
    fn get(&self, name: &str) -> Option<SecretHandle> {
        // 复制一份给调用方：`SecretHandle` 不实现 `Clone`，所以这里得重新包一次。
        // 这不是"多一份明文"——保管层里那一份与交出去那一份都归 `SecretHandle` 管，
        // 各自 drop 时各自清零。
        self.rows
            .get(name)
            .map(|held| SecretHandle::new(held.name.clone(), held.expose().to_vec()))
    }

    fn put(&mut self, name: &str, secret: SecretHandle) -> Result<(), VaultError> {
        if !valid_name(name) {
            return Err(VaultError::BadName(name.to_string()));
        }
        self.rows.insert(name.to_string(), secret);
        Ok(())
    }

    fn remove(&mut self, name: &str) -> Result<(), VaultError> {
        // 删掉就是 drop，`SecretHandle::drop` 会清零。
        self.rows.remove(name);
        Ok(())
    }

    fn names(&self) -> Vec<String> {
        self.rows.keys().cloned().collect()
    }

    fn has(&self, name: &str) -> bool {
        self.rows.contains_key(name)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn handle() -> SecretHandle {
        SecretHandle::new("provider:default", "sk-live-abcdef0123456789")
    }

    // ---- 判据 ①：任何打印路径都不出明文 ----

    #[test]
    fn debug_never_prints_the_secret() {
        let text = format!("{:?}", handle());
        assert!(!text.contains("abcdef"), "{text}");
        assert!(text.contains("provider:default"), "{text}");
        assert!(text.contains("24"), "长度要露出来：{text}");
    }

    #[test]
    fn display_never_prints_the_secret() {
        let text = format!("{}", handle());
        assert!(!text.contains("abcdef"), "{text}");
    }

    #[test]
    fn debug_works_inside_a_container() {
        // 最容易被忽略的一种：`{:?}` 打印一个**装着它的结构体**。
        // 只要 `SecretHandle` 自己的 Debug 是对的，这一层就自动安全。
        let pair = ("令牌", handle());
        let text = format!("{pair:?}");
        assert!(!text.contains("abcdef"), "{text}");
    }

    #[test]
    fn panic_message_does_not_leak() {
        // `unwrap()` 失败时 `Debug` 会被塞进 panic 消息，而 panic 消息会进日志。
        let outcome: Result<(), SecretHandle> = Err(handle());
        let text = format!("{:?}", outcome);
        assert!(!text.contains("abcdef"), "{text}");
    }

    // ---- 指纹 ----

    #[test]
    fn fingerprint_is_six_chars_then_ellipsis() {
        // 与 `notes/secrets.md` §4 的约定一致：前 6 位 + 长度。
        assert_eq!(handle().fingerprint(), "sk-liv…");
    }

    #[test]
    fn short_secret_has_no_ellipsis() {
        let short = SecretHandle::new("x", "abc");
        assert_eq!(short.fingerprint(), "abc");
    }

    #[test]
    fn fingerprint_of_binary_bytes_does_not_panic() {
        // 密钥不一定是文本：这一层不该因为一个字节不是可打印字符就崩。
        let binary = SecretHandle::new("x", vec![0xff, 0x00, 0x41]);
        assert_eq!(binary.fingerprint(), "??A");
    }

    // ---- 判据 ③：要明文必须显式 ----

    #[test]
    fn expose_returns_the_original_bytes() {
        assert_eq!(handle().expose(), b"sk-live-abcdef0123456789");
        assert_eq!(handle().expose_str(), Some("sk-live-abcdef0123456789"));
    }

    #[test]
    fn non_utf8_has_no_string_view() {
        let binary = SecretHandle::new("x", vec![0xff, 0xfe]);
        assert_eq!(binary.expose_str(), None);
    }

    #[test]
    fn empty_secret_is_reported_as_empty() {
        let empty = SecretHandle::new("x", "");
        assert!(empty.is_empty());
        assert_eq!(empty.len(), 0);
        assert_eq!(empty.fingerprint(), "");
    }

    // ---- Vault ----

    #[test]
    fn put_then_get_round_trips() {
        let mut vault = MemoryVault::new();
        vault.put("provider:default", handle()).expect("写得进");
        let back = vault.get("provider:default").expect("读得出");
        assert_eq!(back.expose(), b"sk-live-abcdef0123456789");
        assert_eq!(back.name(), "provider:default");
    }

    #[test]
    fn missing_key_is_none_not_an_error() {
        // 没配过是正常状态：调用点靠 `None` 决定"要不要问用户填"，
        // 而不是靠一个错误字符串去猜。
        let vault = MemoryVault::new();
        assert!(vault.get("nope").is_none());
        assert!(!vault.has("nope"));
    }

    #[test]
    fn put_overwrites() {
        let mut vault = MemoryVault::new();
        vault
            .put("k", SecretHandle::new("k", "old"))
            .expect("写得进");
        vault
            .put("k", SecretHandle::new("k", "new"))
            .expect("写得进");
        assert_eq!(vault.len(), 1);
        assert_eq!(vault.get("k").expect("读得出").expose(), b"new");
    }

    #[test]
    fn remove_is_idempotent() {
        // 删不存在的不算错：用户连点两下删除不该看到一句报错。
        let mut vault = MemoryVault::new();
        vault.put("k", SecretHandle::new("k", "v")).expect("写得进");
        vault.remove("k").expect("第一次删");
        vault.remove("k").expect("第二次删也不报错");
        assert!(vault.is_empty());
    }

    #[test]
    fn names_are_listed_without_content() {
        let mut vault = MemoryVault::new();
        vault
            .put("a", SecretHandle::new("a", "one"))
            .expect("写得进");
        vault
            .put("b", SecretHandle::new("b", "two"))
            .expect("写得进");
        assert_eq!(vault.names(), vec!["a".to_string(), "b".to_string()]);
    }

    // ---- 名字校验：路径穿越 ----

    #[test]
    fn name_rejects_path_traversal() {
        // 名字会被平台拿去拼文件名。库里读出来的一个 `../..` 就能写到别处去。
        assert!(!valid_name("../etc/passwd"));
        assert!(!valid_name("a/../../b"));
        assert!(!valid_name("a/b"));
        assert!(!valid_name("a\\b"));
    }

    #[test]
    fn name_rejects_empty_and_overlong() {
        assert!(!valid_name(""));
        assert!(!valid_name(&"x".repeat(65)));
    }

    #[test]
    fn name_accepts_the_shapes_we_generate() {
        // 我们自己生成的那几种：`provider:default`、`provider-<id>`、`git:github`。
        assert!(valid_name("provider:default"));
        assert!(valid_name("provider-p1x9abcd"));
        assert!(valid_name("git:github.com"));
        assert!(valid_name("a_b-c.d:e"));
    }

    #[test]
    fn bad_name_is_refused_by_the_vault() {
        let mut vault = MemoryVault::new();
        let outcome = vault.put("../escape", SecretHandle::new("../escape", "x"));
        assert_eq!(outcome, Err(VaultError::BadName("../escape".to_string())));
        assert!(vault.is_empty());
    }
}
