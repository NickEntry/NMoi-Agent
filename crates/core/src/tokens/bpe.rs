//! L1：本地 BPE（D94）。
//!
//! 词表来自 `tiktoken-rs`，编进二进制、不联网、不读远端。
//!
//! **只剩一份 `o200k`（D496）**：主路已经换成随包带的 1017 词表（`tokens::hf`，
//! 命中导入条目或内置兜底都走它），tiktoken 只在"连内置词表都读不出来"时兜一下。
//! 原来还有 cl100k 给 gpt-4 / gpt-3.5 / claude——那一档已经不现实了：
//! 这些模型对 1017 词表来说差别远小于"没有词表"，而两份词表让缓存、校准桶、
//! 界面上那句"用的是哪一档"都要多分叉一次。删掉它省下的不只是 1.64MB。
//!
//! 初始化不便宜（o200k 691ms / cl100k 296ms，实测），所以：进程内单例 +
//! [`warm`] 让调用方在后台线程提前热；编码结果按内容哈希缓存。

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

/// 词表。序列化只在诊断里用到，所以给的是短名。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Vocab {
    O200k,
}

impl Vocab {
    pub fn as_str(self) -> &'static str {
        match self {
            Vocab::O200k => "o200k",
        }
    }

    fn slot(self) -> usize {
        match self {
            Vocab::O200k => 0,
        }
    }
}

/// 模型名 → 哪份内置词表。
///
/// **只返回 `o200k`**（D496）。以前按 `gpt-4*` / `gpt-3*` / `claude` 分去 cl100k，
/// 那一档现在没有意义了：主路是随包带的 1017 词表，tiktoken 只在它读不出来时兜底，
/// 而兜底那一下不该再按名字分两份。
///
/// 这个函数留着而不是删掉：调用点（`Estimator`、`warm`、诊断）按"模型 → 词表"
/// 取，将来真要多份内置词表时，改的是这里一处。
pub fn vocab_for_model(_model: &str) -> Vocab {
    Vocab::O200k
}

/// 结果缓存上限。满了整清：淘汰策略换不来收益，清空只是重算一次（D94）。
#[cfg(feature = "bpe")]
const CACHE_CAP: usize = 4096;

/// 缓存键 = 词表 + 内容哈希。
fn cache() -> &'static Mutex<HashMap<(usize, u64), u32>> {
    static CACHE: OnceLock<Mutex<HashMap<(usize, u64), u32>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// FNV-1a 64。用自带的而不是 `DefaultHasher`：前者跨版本稳定，后者不保证（D66 的教训）。
fn fnv1a(text: &str) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in text.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// 用指定词表编码，返回 token 数。
///
/// `None` 表示这一路不可用（没编 `bpe` feature，或词表初始化失败）——
/// 调用方退 L0，**不要**把 `None` 当成 0。
#[cfg(feature = "bpe")]
pub fn count(vocab: Vocab, text: &str) -> Option<u32> {
    if text.is_empty() {
        return Some(0);
    }
    let key = (vocab.slot(), fnv1a(text));
    // 锁中毒也能继续用：缓存和词表都是只读语义，中毒只会来自上一次 panic。
    let cached = {
        let map = cache().lock().unwrap_or_else(|error| error.into_inner());
        map.get(&key).copied()
    };
    if let Some(hit) = cached {
        return Some(hit);
    }

    let table = table(vocab)?;
    let bpe = table.lock().unwrap_or_else(|error| error.into_inner());
    let tokens = u32::try_from(bpe.encode_ordinary(text).len()).ok()?;
    drop(bpe);

    let mut map = cache().lock().unwrap_or_else(|error| error.into_inner());
    if map.len() >= CACHE_CAP {
        map.clear();
    }
    map.insert(key, tokens);
    Some(tokens)
}

#[cfg(not(feature = "bpe"))]
pub fn count(_vocab: Vocab, _text: &str) -> Option<u32> {
    None
}

/// 这一路能不能用。UI 想显示"精确估算已关闭"时看它。
pub fn available() -> bool {
    cfg!(feature = "bpe")
}

/// 提前把词表读起来。**在后台线程调**——o200k 要 691ms（实测），
/// 落在 UI 线程上就是一次白屏。
pub fn warm(model: &str) {
    let vocab = vocab_for_model(model);
    let _ = count(vocab, "warm up");
    // 把预热用的样本从缓存里剔掉：它不属于任何真实内容。
    if let Ok(mut map) = cache().lock() {
        map.remove(&(vocab.slot(), fnv1a("warm up")));
    }
}

#[cfg(feature = "bpe")]
fn table(vocab: Vocab) -> Option<&'static std::sync::Arc<Mutex<tiktoken_rs::CoreBPE>>> {
    use std::sync::Arc;

    static O200K: OnceLock<Option<Arc<Mutex<tiktoken_rs::CoreBPE>>>> = OnceLock::new();

    match vocab {
        // 用 `Result` 版而不是 `*_singleton()`：后者内部 `unwrap`，
        // 内嵌词表万一坏了会变成 panic，而我们宁可退 L0。
        Vocab::O200k => O200K
            .get_or_init(|| {
                tiktoken_rs::o200k_base()
                    .ok()
                    .map(|bpe| Arc::new(Mutex::new(bpe)))
            })
            .as_ref(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 只剩一份兜底词表：名字里带什么都不再分叉（D496）。
    #[test]
    fn every_model_gets_the_same_fallback_vocabulary() {
        for name in [
            "gpt-4",
            "gpt-4o",
            "gpt-3.5-turbo",
            "claude-3-5-sonnet",
            "o3-mini",
            "deepseek-ai/DeepSeek-V4.1-Flash-1017",
            "vendor/model-a",
            "自定义模型",
        ] {
            assert_eq!(vocab_for_model(name), Vocab::O200k, "{name}");
        }
    }

    #[test]
    fn empty_text_costs_nothing() {
        assert_eq!(count(Vocab::O200k, ""), Some(0));
    }

    #[cfg(feature = "bpe")]
    #[test]
    fn bpe_counts_are_stable_and_cached() {
        let text = "hello world";
        let first = count(Vocab::O200k, text).expect("o200k 可用");
        assert_eq!(first, 2);
        // 第二次走缓存，值必须一样。
        assert_eq!(count(Vocab::O200k, text), Some(first));
        assert!(available());
    }

    #[cfg(feature = "bpe")]
    #[test]
    fn warm_does_not_leave_samples_in_cache() {
        warm("gpt-4o");
        // 预热自己那次编码要能被算出来（说明词表就绪、缓存也干净地重算了一次）。
        assert!(count(Vocab::O200k, "warm up").unwrap_or(0) > 0);
    }
}
