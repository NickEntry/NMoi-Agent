//! 退化检测（设计文档 §3.4.1.1）。
//!
//! 清理退化思考不是省 token，是**打断一个自我强化的回路**：上下文里的模式会成为
//! 下一次生成的先验。留着一轮不清理，下一轮就多一分继续空转的概率。
//!
//! 这里只实现机械可测的那部分：n-gram 连续重复、词汇多样性、跨轮相似度代理。
//! 语义卡死需要语义信号（连续几轮说同一件事、无新实体），属于策略层输入，
//! 不由这一层断言。
//!
//! # 词化（D597）
//!
//! 中文没有空格：`split_whitespace` 会把一整段中文算成 1 个"词"，于是
//! `min_words` 永远够不着、`find_repeat` 永远找不到。所以词化按字符类别切：
//! - CJK 表意文字：一个字一个词；
//! - 连续的字母数字：一串一个词；
//! - 空白与标点：分隔符，丢掉。
//!
//! 规则只看字符本身、不看切块方式，所以流式（按增量喂）与整段判断一致。

use std::collections::{HashMap, HashSet, VecDeque};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DegenerateConfig {
    /// n-gram 长度（词计）。
    pub n: usize,
    /// 同一 n-gram 连续出现多少次算退化（§3.9 默认 20）。
    pub min_repeats: usize,
    /// 文本短于此长度不做判定（§3.9 默认 2k token，这里用词数近似）。
    pub min_words: usize,
}

impl Default for DegenerateConfig {
    fn default() -> Self {
        Self {
            n: 5,
            min_repeats: 20,
            min_words: 2_000,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Repeat {
    /// 起始词下标。
    pub start: usize,
    /// n-gram 长度。
    pub ngram_len: usize,
    /// 连续重复次数（2 表示同一串出现两次）。
    pub repeats: usize,
    pub ngram: Vec<String>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct DegenerateSignal {
    pub repeat: Repeat,
    pub words: usize,
    /// 不同 n-gram 数 / 总 n-gram 数。熵骤降的廉价代理。
    pub diversity: f64,
}

/// 是不是 CJK 表意文字（含扩展区）。
pub fn is_cjk(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2FFFF
    )
}

/// 每个词在原文里的字节区间。词化规则的**唯一**来源——`tokenize` 与
/// `strip_repeat` 都从这里来，免得两处各切一遍、下标对不上。
fn token_spans(text: &str) -> Vec<(usize, usize)> {
    let mut spans = Vec::new();
    let mut word_start: Option<usize> = None;
    for (offset, ch) in text.char_indices() {
        if is_cjk(ch) {
            if let Some(start) = word_start.take() {
                spans.push((start, offset));
            }
            spans.push((offset, offset + ch.len_utf8()));
        } else if ch.is_alphanumeric() {
            if word_start.is_none() {
                word_start = Some(offset);
            }
        } else if let Some(start) = word_start.take() {
            spans.push((start, offset));
        }
    }
    if let Some(start) = word_start {
        spans.push((start, text.len()));
    }
    spans
}

/// 把文本切成词（D597）。
///
/// CJK 一个字一个词；连续的字母数字一串一个词；空白与标点当分隔符。
/// 这样"让我想一想。"重复 2500 遍不再被算成 1 个词，`min_words` 与 n-gram
/// 都能对它生效。
pub fn tokenize(text: &str) -> Vec<String> {
    token_spans(text)
        .into_iter()
        .map(|(start, end)| text[start..end].to_string())
        .collect()
}

/// 流式切词器（D597）：增量进、完整词出。
///
/// 规则与 [`tokenize`] 同一份：CJK 一个字一个词；连续的字母数字一串一个词；
/// 空白与标点当分隔符。字母数字的词可能跨增量，先攒着，等分隔符或 [`finish`] 再交出去。
/// 这样流式怎么分块，切出来的词与整段 `tokenize` 一致。
#[derive(Debug, Default)]
pub struct StreamTokenizer {
    pending: String,
}

impl StreamTokenizer {
    pub fn new() -> Self {
        Self::default()
    }

    /// 喂一段增量，返回其中已经完整的词（不含末尾还没打完的字母数字词）。
    pub fn push(&mut self, delta: &str) -> Vec<String> {
        let mut out = Vec::new();
        for ch in delta.chars() {
            if is_cjk(ch) {
                self.flush(&mut out);
                out.push(ch.to_string());
            } else if ch.is_alphanumeric() {
                self.pending.push(ch);
            } else {
                self.flush(&mut out);
            }
        }
        out
    }

    /// 流结束：把最后那个没遇到分隔符的词交出去。
    pub fn finish(&mut self) -> Vec<String> {
        let mut out = Vec::new();
        self.flush(&mut out);
        out
    }

    fn flush(&mut self, out: &mut Vec<String>) {
        if !self.pending.is_empty() {
            out.push(std::mem::take(&mut self.pending));
        }
    }
}

/// 在整段文本里找第一处连续重复的 n-gram。
///
/// 比较的是**相距 n 个词**的窗口（不是相邻窗口）：`甲 乙 甲 乙 甲 乙` 里
/// `甲乙` 出现三次，`i` 每次只走 1 个词，所以 `i=0` 这一处就命中。
pub fn find_repeat(words: &[String], n: usize, min_repeats: usize) -> Option<Repeat> {
    if n == 0 || min_repeats < 2 || words.len() < n * 2 {
        return None;
    }
    let mut i = 0;
    while i + n * 2 <= words.len() {
        let mut repeats = 1;
        while i + (repeats + 1) * n <= words.len()
            && words[i..i + n] == words[i + repeats * n..i + (repeats + 1) * n]
        {
            repeats += 1;
        }
        if repeats >= min_repeats {
            return Some(Repeat {
                start: i,
                ngram_len: n,
                repeats,
                ngram: words[i..i + n].to_vec(),
            });
        }
        i += 1;
    }
    None
}

/// n-gram 多样性：不同 n-gram / 总数。
pub fn diversity(words: &[String], n: usize) -> f64 {
    if n == 0 || words.len() < n {
        return 1.0;
    }
    let total = words.len() - n + 1;
    let mut seen: HashSet<&[String]> = HashSet::new();
    for i in 0..total {
        seen.insert(&words[i..i + n]);
    }
    seen.len() as f64 / total as f64
}

/// 整段文本的退化判定。
pub fn inspect(text: &str, config: &DegenerateConfig) -> Option<DegenerateSignal> {
    let words = tokenize(text);
    if words.len() < config.min_words {
        return None;
    }
    let repeat = find_repeat(&words, config.n, config.min_repeats)?;
    Some(DegenerateSignal {
        repeat,
        words: words.len(),
        diversity: diversity(&words, config.n),
    })
}

/// 流式检测器：边生成边喂词，命中即返回信号（对应"事中止损"那一层）。
///
/// # 与整段检测同一判据（D597）
///
/// 以前这里比较的是**相邻**两个滑动窗口：`甲 乙 甲 乙 甲 乙` 里窗口在
/// `甲乙` 与 `乙甲` 之间交替，计数一直重置——整段 `find_repeat` 能找到、
/// 流式却永远不报。现在两边同一条判据：**相距 n 个词的窗口相等**才算一次重复。
/// 每次喂词后只数"以当前词结尾"的那一串 n-gram 连续重复了几次，与整段
/// `find_repeat` 的步长一致；窗口只留最近 `n * min_repeats` 个词，常数大小。
///
/// 同一处连续重复只报一次；被打断（当前词不再延续那一串）就清零，重新开始会再报。
/// 词数不到 `min_words` 时先存着，够了再补报（与整段 `inspect` 一致）。
#[derive(Debug, Clone)]
pub struct StreamMonitor {
    config: DegenerateConfig,
    /// 最近 `n * min_repeats` 个词。
    window: VecDeque<String>,
    /// 这一处重复已经报过没有。
    emitted: bool,
    /// 命中过但词数还不够 `min_words` 的那一处（D597）。
    ///
    /// 整段 `inspect` 是在总词数够门槛之后扫全文，早于门槛的重复它也能找到；
    /// 流式窗口只有常数大小，不留这一份的话，门槛之前的重复会随窗口滚走、永远漏报。
    pending: Option<Repeat>,
    /// 已经喂进来的词数（含被挤出窗口的）。
    words: usize,
}

impl StreamMonitor {
    pub fn new(config: DegenerateConfig) -> Self {
        let cap = cap_of(&config);
        Self {
            config,
            window: VecDeque::with_capacity(cap),
            emitted: false,
            pending: None,
            words: 0,
        }
    }

    /// 喂入一个词。命中退化时返回信号；同一次连续重复只报一次。
    pub fn push(&mut self, word: &str) -> Option<DegenerateSignal> {
        self.words += 1;
        self.window.push_back(word.to_string());
        let cap = cap_of(&self.config);
        while self.window.len() > cap {
            self.window.pop_front();
        }

        // 之前命中过、但词数还不够门槛：现在够了就补报一次。
        let due = if !self.emitted && self.words >= self.config.min_words {
            self.pending.take()
        } else {
            None
        };
        if let Some(repeat) = due {
            self.emitted = true;
            return Some(DegenerateSignal {
                repeat,
                words: self.words,
                diversity: 0.0,
            });
        }

        let n = self.config.n;
        if n == 0 || self.config.min_repeats < 2 || self.window.len() < n * 2 {
            self.emitted = false;
            return None;
        }
        let words = self.window.make_contiguous();
        let len = words.len();
        let last_start = len - n;
        // 从末尾往前数：以当前词结尾的 n-gram 连续重复了几次（步长 n）。
        let mut repeats = 1usize;
        let mut start = last_start;
        while start >= n && words[start - n..start] == words[last_start..len] {
            repeats += 1;
            start -= n;
        }
        if repeats < self.config.min_repeats {
            self.emitted = false;
            // 这一串断了：门槛前存的旧命中也不该再报。
            self.pending = None;
            return None;
        }
        if self.emitted {
            return None;
        }
        let repeat = Repeat {
            start: self.words - (len - start),
            ngram_len: n,
            repeats,
            ngram: words[last_start..len].to_vec(),
        };
        if self.words < self.config.min_words {
            self.pending.get_or_insert(repeat);
            return None;
        }
        self.pending = None;
        self.emitted = true;
        Some(DegenerateSignal {
            repeat,
            words: self.words,
            diversity: 0.0,
        })
    }

    pub fn words_seen(&self) -> usize {
        self.words
    }
}

fn cap_of(config: &DegenerateConfig) -> usize {
    config.n.max(1).saturating_mul(config.min_repeats.max(2))
}

/// 把一段文本里已经退化（连续重复）的部分截掉，返回命中点之前的那一段（D597）。
///
/// 生成链路上用它做"事中止损"：命中之后把重复段从思考里切掉再落库，
/// 免得下一轮上下文里还留着"模式先验"（§3.4.1.1 的退化传染）。
///
/// 按**原文**截（不是把词拼回去）：`token_spans` 记着每个词在原文里的字节位置，
/// 直接切前缀——空白、标点、换行原样留着。没命中返回原文。
pub fn strip_repeat(text: &str, config: &DegenerateConfig) -> String {
    let words = tokenize(text);
    let Some(repeat) = find_repeat(&words, config.n, config.min_repeats) else {
        return text.to_string();
    };
    if repeat.start == 0 {
        return String::new();
    }
    let spans = token_spans(text);
    let cut = spans
        .get(repeat.start)
        .map_or(text.len(), |(start, _)| *start);
    text[..cut].to_string()
}

/// 两个词袋的 Jaccard 相似度，用作"连续轮次语义相似度"的廉价代理。
///
/// 它能抓住"用词不同但内容原地打转"的一部分情况，但抓不住真正的语义卡死——
/// 那需要实体抽取或 embedding，见 §3.4.1.2。
pub fn word_overlap(a: &str, b: &str) -> f64 {
    let set_a: HashSet<String> = tokenize(a).into_iter().collect();
    let set_b: HashSet<String> = tokenize(b).into_iter().collect();
    if set_a.is_empty() && set_b.is_empty() {
        return 1.0;
    }
    let inter = set_a.intersection(&set_b).count();
    let union = set_a.union(&set_b).count();
    if union == 0 {
        0.0
    } else {
        inter as f64 / union as f64
    }
}

/// 词频表，供"新实体引入速率"这类指标使用。
pub fn word_frequencies(text: &str) -> HashMap<String, usize> {
    let mut map = HashMap::new();
    for word in tokenize(text) {
        *map.entry(word).or_insert(0) += 1;
    }
    map
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg(min_words: usize) -> DegenerateConfig {
        DegenerateConfig {
            n: 2,
            min_repeats: 3,
            min_words,
        }
    }

    #[test]
    fn detects_consecutive_ngram_repeat() {
        let words: Vec<String> = "a b a b a b a b"
            .split_whitespace()
            .map(String::from)
            .collect();
        let repeat = find_repeat(&words, 2, 3).unwrap();
        assert_eq!(repeat.ngram, vec!["a", "b"]);
        assert_eq!(repeat.repeats, 4);
    }

    #[test]
    fn ignores_short_text() {
        assert!(inspect("hmm hmm hmm", &cfg(100)).is_none());
    }

    #[test]
    fn flags_degenerate_thinking() {
        let short = "hmm hmm hmm";
        assert!(inspect(short, &cfg(3)).is_none());

        // 单词级退化：同一 n-gram（n=1）连续重复。
        let stuck = "Hmm ".repeat(40);
        let signal = inspect(
            &stuck,
            &DegenerateConfig {
                n: 1,
                min_repeats: 20,
                min_words: 10,
            },
        )
        .expect("连续 Hmm 必须被判为退化");
        assert_eq!(signal.repeat.ngram, vec!["Hmm"]);

        // 正常段落不应命中。
        let varied = "先读配置，再跑测试，最后把结果写进报告。端口 7411，日志前缀 ZX-。";
        assert!(inspect(varied, &cfg(3)).is_none());
    }

    #[test]
    fn stream_monitor_emits_once_per_run() {
        let mut monitor = StreamMonitor::new(cfg(0));
        let mut hits = 0;
        for _ in 0..10 {
            for word in ["hmm", "hmm"] {
                if monitor.push(word).is_some() {
                    hits += 1;
                }
            }
        }
        assert_eq!(hits, 1);
        assert!(monitor.words_seen() >= 10);
    }

    /// D597：没有空格的中文也要能判（以前 split_whitespace 把它算成 1 个词）。
    #[test]
    fn compact_chinese_is_tokenized_and_detected() {
        let cfg = DegenerateConfig::default();
        let compact = "让我想一想。".repeat(2500);
        let spaced = "让我想一想。 ".repeat(2500);
        assert_eq!(compact.split_whitespace().count(), 1);
        assert_eq!(spaced.split_whitespace().count(), 2500);
        assert!(inspect(&spaced, &cfg).is_some());
        assert!(
            inspect(&compact, &cfg).is_some(),
            "无空格中文长文也要被判为退化"
        );
        // 词化：CJK 一个字一个词，标点丢掉。
        assert!(tokenize(&compact).len() > 2000);
    }

    /// D597：正常中文长文不该误报（每段内容不同，没有连续重复的 n-gram）。
    #[test]
    fn normal_chinese_prose_is_not_flagged() {
        let cfg = DegenerateConfig::default();
        let mut prose = String::new();
        for index in 0..400 {
            prose.push_str(&format!("第{index}条记录讲的是不同的内容编号{index}。"));
        }
        assert!(inspect(&prose, &cfg).is_none());
    }

    /// D597：流式切词与整段 `tokenize` 同一份规则（逐字符喂与整段一致）。
    #[test]
    fn stream_tokenizer_matches_bulk_tokenization() {
        let text = "abc中文 def，ghi。jkl";
        let bulk = tokenize(text);
        let mut tokenizer = StreamTokenizer::new();
        let mut out = Vec::new();
        for ch in text.chars() {
            out.extend(tokenizer.push(&ch.to_string()));
        }
        out.extend(tokenizer.finish());
        assert_eq!(out, bulk);
    }

    /// D597：流式与整段对同一序列判断一致——多词重复（甲乙甲乙）也要命中。
    #[test]
    fn stream_and_bulk_agree_on_multi_word_repeats() {
        let config = DegenerateConfig {
            n: 2,
            min_repeats: 3,
            min_words: 0,
        };
        let words: Vec<String> = "甲 乙 甲 乙 甲 乙"
            .split_whitespace()
            .map(String::from)
            .collect();
        let bulk = find_repeat(&words, 2, 3).expect("整段该找到甲乙重复");
        assert_eq!(bulk.repeats, 3);

        let mut monitor = StreamMonitor::new(config);
        let mut hit = None;
        for word in &words {
            if let Some(signal) = monitor.push(word) {
                hit = Some(signal);
            }
        }
        let hit = hit.expect("流式也该找到，不能一直重置");
        assert_eq!(hit.repeat.ngram, vec!["甲", "乙"]);
        assert!(hit.repeat.repeats >= 3);
        assert_eq!(hit.repeat.start, 0, "首次命中位置该在开头");
    }

    /// D597：重复被打断之后重新开始，每段各报一次（不是只报第一次）。
    #[test]
    fn stream_reports_again_after_the_run_breaks() {
        let config = DegenerateConfig {
            n: 1,
            min_repeats: 3,
            min_words: 0,
        };
        let mut monitor = StreamMonitor::new(config);
        let mut hits = 0;
        // 第一段：hmm 连续 4 次 → 报一次。
        for _ in 0..4 {
            if monitor.push("hmm").is_some() {
                hits += 1;
            }
        }
        // 打断：几个不同的词（连喂几次，直到窗口里的旧重复被挤出去）。
        for word in ["甲", "乙", "丙", "丁"] {
            if monitor.push(word).is_some() {
                hits += 1;
            }
        }
        // 第二段：hmm 连续 3 次 → 再报一次。
        for _ in 0..3 {
            if monitor.push("hmm").is_some() {
                hits += 1;
            }
        }
        assert_eq!(hits, 2, "打断之后重新开始要能再报");
    }

    /// D597：打断只有一个词（窗口里旧重复还没滚走）时，新的一串也要能报。
    #[test]
    fn stream_reports_again_after_a_short_break() {
        let config = DegenerateConfig {
            n: 1,
            min_repeats: 3,
            min_words: 0,
        };
        let mut monitor = StreamMonitor::new(config);
        let mut hits = 0;
        for _ in 0..3 {
            if monitor.push("hmm").is_some() {
                hits += 1;
            }
        }
        assert!(monitor.push("甲").is_none());
        for _ in 0..3 {
            if monitor.push("hmm").is_some() {
                hits += 1;
            }
        }
        assert_eq!(hits, 2, "短打断之后重新开始也要能再报");
    }

    /// D597：同一段文本分成不同块喂进来，判断一致。
    #[test]
    fn stream_is_independent_of_chunking() {
        let config = DegenerateConfig {
            n: 2,
            min_repeats: 3,
            min_words: 0,
        };
        let text = "甲 乙 甲 乙 甲 乙";
        let words: Vec<String> = text.split_whitespace().map(String::from).collect();

        let mut whole = StreamMonitor::new(config);
        let mut whole_hit = false;
        for word in &words {
            if whole.push(word).is_some() {
                whole_hit = true;
            }
        }
        let mut split = StreamMonitor::new(config);
        let mut split_hit = false;
        for word in &words[..3] {
            if split.push(word).is_some() {
                split_hit = true;
            }
        }
        for word in &words[3..] {
            if split.push(word).is_some() {
                split_hit = true;
            }
        }
        assert_eq!(whole_hit, split_hit, "分块方式不该改变判断");
        assert!(whole_hit);
    }

    /// D597：命中的重复段被截掉，前缀按原文留着（不插空格）。
    #[test]
    fn strip_repeat_keeps_the_prefix_before_the_run() {
        let config = DegenerateConfig {
            n: 2,
            min_repeats: 3,
            min_words: 0,
        };
        let text = "开头 甲 乙 甲 乙 甲 乙";
        let kept = strip_repeat(text, &config);
        assert!(kept.starts_with("开头"), "前缀要留着：{kept}");
        assert!(!kept.contains("甲 乙 甲 乙"), "重复段要被截掉：{kept}");
    }

    /// D597：无空格中文截掉之后不插入空格。
    #[test]
    fn strip_repeat_keeps_compact_chinese_compact() {
        let config = DegenerateConfig {
            n: 5,
            min_repeats: 3,
            min_words: 0,
        };
        let text = "前置说明。让我想一想。让我想一想。让我想一想。";
        let kept = strip_repeat(text, &config);
        assert!(kept.starts_with("前置说明"), "{kept}");
        assert!(!kept.contains(' '), "中文不该被插空格：{kept}");
    }

    /// D597：没命中就原样返回。
    #[test]
    fn strip_repeat_leaves_normal_text_alone() {
        let config = DegenerateConfig::default();
        let text = "今天先读配置，再跑测试。";
        assert_eq!(strip_repeat(text, &config), text);
    }

    #[test]
    fn diversity_drops_for_repetition() {
        let repeated: Vec<String> = "a b a b a b a b a b"
            .split_whitespace()
            .map(String::from)
            .collect();
        let varied: Vec<String> = "a b c d e f g h i j"
            .split_whitespace()
            .map(String::from)
            .collect();
        assert!(diversity(&repeated, 2) < diversity(&varied, 2));
    }

    #[test]
    fn word_overlap_is_a_proxy_not_semantics() {
        assert!((word_overlap("a b c", "a b c") - 1.0).abs() < 1e-9);
        assert_eq!(word_overlap("a b", "c d"), 0.0);
        assert!(word_overlap("read the file", "read file the") > 0.9);
    }
}
