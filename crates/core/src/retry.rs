//! 自动重试（§3.19 / D70、D71；D648 换成两种编排）。
//!
//! 这一层的职责只有一个：**判断这次失败值不值得再来一轮，以及等多久**。
//! 它不发请求、不打日志、不 sleep——所以能穷举测试。
//! 重试逻辑最怕的就是"只有真出故障时才知道它对不对"。
//!
//! # 判据顺序（第一条命中就停）
//!
//! 1. 状态码在"停止表" → 不重试
//! 2. 错误文本命中"停止关键词" → 不重试
//! 3. 状态码在"可重试表" → 重试
//! 4. 错误文本命中"重试关键词" → 重试
//! 5. 网络层错误 → 看"网络错误时重试"那个开关
//! 6. 其余 → 不重试
//!
//! **停止项永远排在可重试项前面**：`429` 的响应体里经常同时写着 `quota`。
//! 顺序反了，就会在一张余额已空的卡上重试到天亮。
//!
//! # 两种编排（D648）
//!
//! - **时刻编排**：失败后第 N 毫秒各重试一次（`0s` / `15s` / `5:00` / `1:00:00`）。
//!   计时只算等待时间：重试请求进行时计时暂停，失败后再接着走。
//! - **间隔配置**：首次延迟区间、后续算式（`*2+3000`、(x+1000)*2 这种）、
//!   最大延迟、抖动百分比。算式不成立（空、语法错、除零）时，后续延迟直接取首次那一次的值。

use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::agent::Cancellation;

/// 关键词只扫错误文本的前这么多字节。
pub const KEYWORD_SCAN_BYTES: usize = 2048;

/// 等的时候每片多长。太粗了用户点停止要等半秒才有反应，太细了白烧 CPU。
const WAIT_SLICE: Duration = Duration::from_millis(50);

/// 时刻编排的最长时间：48 小时。
pub const MAX_SCHEDULE_MS: u64 = 48 * 60 * 60 * 1000;

/// 阈值表：一张"当前生效"的清单 + 一份"出厂值"。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RetryList<T> {
    pub items: Vec<T>,
    pub default: Vec<T>,
}

impl<T: Clone> RetryList<T> {
    pub fn new(items: Vec<T>) -> Self {
        Self {
            default: items.clone(),
            items,
        }
    }

    /// 用出厂值覆盖当前清单。
    pub fn restore(&mut self) {
        self.items = self.default.clone();
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn contains(&self, value: &T) -> bool
    where
        T: PartialEq,
    {
        self.items.contains(value)
    }
}

pub type CodeList = RetryList<u16>;
pub type KeywordList = RetryList<String>;

/// 重试怎么排（D648）。两种，二选一。
#[derive(Debug, Clone, PartialEq)]
pub enum RetryMode {
    /// 时刻编排：失败后第 N 毫秒各重试一次。空表 = 关。
    Schedule { moments_ms: Vec<u64> },
    /// 间隔配置：首次延迟区间 + 后续算式 + 最大延迟 + 抖动。
    Interval {
        max_retries: u32,
        first_min_ms: u64,
        first_max_ms: u64,
        formula: String,
        max_delay_ms: u64,
        jitter_pct: u32,
    },
}

impl RetryMode {
    /// 这份编排还能不能重试：空时刻表、0 次都算关。
    pub fn enabled(&self) -> bool {
        match self {
            RetryMode::Schedule { moments_ms } => !moments_ms.is_empty(),
            RetryMode::Interval { max_retries, .. } => *max_retries > 0,
        }
    }

    /// 最多重试几次（时刻编排就是时刻的条数）。
    pub fn max_retries(&self) -> u32 {
        match self {
            RetryMode::Schedule { moments_ms } => moments_ms.len() as u32,
            RetryMode::Interval { max_retries, .. } => *max_retries,
        }
    }
}

/// 为什么不再试了。每一种都对应 UI 上一句不同的话。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GiveUpReason {
    /// 用户在设置里关掉了自动重试，或者编排是空的。
    Disabled,
    /// 状态码在停止表里。
    StopCode(u16),
    /// 命中了停止关键词（原样带回来，UI 能说"因为响应里有 quota"）。
    StopKeyword(String),
    /// 状态码与文本都没给出任何信号。
    Unknown,
    /// 时间点 / 次数用完了。
    Exhausted,
    /// 总时长的预算用完了（D648 起不再产生，留着是为了老回执能读）。
    BudgetExhausted,
    /// 已经收到字节了：流开始了就不能重发。
    StreamStarted,
    /// 等的时候用户点了停止。**不算失败**：没发出去就是没发生。
    Cancelled,
}

/// 判定结果（纯函数产物，不含副作用）。
#[derive(Debug, Clone, PartialEq)]
pub enum Decision {
    Retry { wait_ms: u64 },
    GiveUp { reason: GiveUpReason },
}

/// 一次重试的完整输入。攒成一个结构体是因为参数一多，顺序错了两边都不报错。
#[derive(Debug, Clone, Copy)]
pub struct Attempt<'a> {
    pub status: Option<u16>,
    pub error_text: &'a str,
    /// 这是第几次重试（从 0 开始）。
    pub index: usize,
    /// 这一轮里是否已经收到过任何一个字节。
    pub written_any: bool,
    /// 从第一次失败到现在已经等掉多少毫秒（**只算等待**，不算请求时间）。
    pub spent_ms: u64,
    /// 上一次实际等了多少毫秒（间隔模式的算式基于它）。
    pub prev_ms: u64,
    /// 第一次实际等了多少毫秒（算式不成立时回落到它）。
    pub first_ms: u64,
    /// 这一次失败是不是网络层错误（没有状态码）。
    pub network: bool,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RetryPolicy {
    pub enabled: bool,
    pub retry_codes: CodeList,
    pub stop_codes: CodeList,
    pub retry_keywords: KeywordList,
    pub stop_keywords: KeywordList,
    /// 网络层错误（连不上、超时、被重置）要不要重试。
    pub retry_on_network: bool,
    pub mode: RetryMode,
}

impl Default for RetryPolicy {
    fn default() -> Self {
        Self {
            enabled: true,
            retry_codes: CodeList::new(vec![408, 409, 425, 429, 500, 502, 503, 504]),
            // 400/422 是"你发的东西不对"，重发一次还是不对；401/403/404 同理。
            // 413 是超窗——重试只会再超一次，该走压缩。
            stop_codes: CodeList::new(vec![400, 401, 403, 404, 413, 422]),
            retry_keywords: KeywordList::new(
                [
                    "rate limit",
                    "overloaded",
                    "temporarily unavailable",
                    "try again",
                    "timeout",
                    "timed out",
                    "connection reset",
                    "服务繁忙",
                    "限流",
                    "超时",
                ]
                .iter()
                .map(|word| (*word).to_string())
                .collect(),
            ),
            // 这些词出现在 429 的 body 里极其常见，而它们意味着"再试也没有用"。
            stop_keywords: KeywordList::new(
                [
                    "quota",
                    "insufficient",
                    "billing",
                    "credit",
                    "payment",
                    "invalid api key",
                    "unauthorized",
                    "余额",
                    "额度",
                    "欠费",
                ]
                .iter()
                .map(|word| (*word).to_string())
                .collect(),
            ),
            retry_on_network: true,
            mode: RetryMode::Interval {
                max_retries: 3,
                first_min_ms: 1000,
                first_max_ms: 2000,
                formula: "*2".to_string(),
                max_delay_ms: 8000,
                jitter_pct: 0,
            },
        }
    }
}

impl RetryPolicy {
    /// 关掉。
    pub fn disabled() -> Self {
        Self {
            enabled: false,
            ..Self::default()
        }
    }

    /// 开着 **并且** 编排里还有可用的时间点 / 次数。
    pub fn is_enabled(&self) -> bool {
        self.enabled && self.mode.enabled()
    }

    /// 纯判定：这一处该不该重试。**只看状态码与文本**，不看次数与预算。
    pub fn classify(
        &self,
        status: Option<u16>,
        error_text: &str,
        network: bool,
    ) -> PartialDecision {
        if !self.enabled {
            return PartialDecision::GiveUp(GiveUpReason::Disabled);
        }
        // 1. 停止表
        if let Some(code) = status {
            if self.stop_codes.contains(&code) {
                return PartialDecision::GiveUp(GiveUpReason::StopCode(code));
            }
        }
        // 2. 停止关键词
        if let Some(word) = self.first_keyword(&self.stop_keywords, error_text) {
            return PartialDecision::GiveUp(GiveUpReason::StopKeyword(word));
        }
        // 3. 可重试表
        if let Some(code) = status {
            if self.retry_codes.contains(&code) {
                return PartialDecision::MayRetry;
            }
        }
        // 4. 重试关键词
        if self
            .first_keyword(&self.retry_keywords, error_text)
            .is_some()
        {
            return PartialDecision::MayRetry;
        }
        // 5. 网络层错误：看那个开关
        if network && self.retry_on_network {
            return PartialDecision::MayRetry;
        }
        // 6. 没有信号
        PartialDecision::GiveUp(GiveUpReason::Unknown)
    }

    /// 完整判定：把次数、编排一起算进去。
    ///
    /// `rng` 是**注入**的（D71）：生产给系统熵，测试给固定序列。
    pub fn plan(&self, attempt: Attempt<'_>, rng: &mut dyn FnMut() -> f64) -> Decision {
        if !self.is_enabled() {
            return Decision::GiveUp {
                reason: GiveUpReason::Disabled,
            };
        }
        // 流已经开始就不能重发。
        if attempt.written_any {
            return Decision::GiveUp {
                reason: GiveUpReason::StreamStarted,
            };
        }
        match self.classify(attempt.status, attempt.error_text, attempt.network) {
            PartialDecision::GiveUp(reason) => Decision::GiveUp { reason },
            PartialDecision::MayRetry => match &self.mode {
                RetryMode::Schedule { moments_ms } => {
                    let mut moments = moments_ms.clone();
                    moments.sort_unstable();
                    let Some(&moment) = moments.get(attempt.index) else {
                        return Decision::GiveUp {
                            reason: GiveUpReason::Exhausted,
                        };
                    };
                    // 计时只算等待：已经等掉的从时刻里扣掉。
                    Decision::Retry {
                        wait_ms: moment.saturating_sub(attempt.spent_ms),
                    }
                }
                RetryMode::Interval {
                    max_retries,
                    first_min_ms,
                    first_max_ms,
                    formula,
                    max_delay_ms,
                    jitter_pct,
                } => {
                    if attempt.index as u32 >= *max_retries {
                        return Decision::GiveUp {
                            reason: GiveUpReason::Exhausted,
                        };
                    }
                    let base = if attempt.index == 0 {
                        let lo = (*first_min_ms).min(*first_max_ms) as f64;
                        let hi = (*first_min_ms).max(*first_max_ms) as f64;
                        lo + (hi - lo) * rng().clamp(0.0, 0.999_999)
                    } else {
                        let prev = attempt.prev_ms as f64;
                        let computed =
                            eval_formula(formula, prev).unwrap_or(attempt.first_ms as f64);
                        let capped = if *max_delay_ms > 0 {
                            computed.min(*max_delay_ms as f64)
                        } else {
                            computed
                        };
                        let pct = (*jitter_pct).min(100) as f64 / 100.0;
                        if pct > 0.0 {
                            let factor = 1.0 + (rng().clamp(0.0, 0.999_999) * 2.0 - 1.0) * pct;
                            (capped * factor).max(0.0)
                        } else {
                            capped
                        }
                    };
                    Decision::Retry {
                        wait_ms: base.round().max(0.0) as u64,
                    }
                }
            },
        }
    }

    /// 第一个命中的关键词。**只扫前 2 KiB**，并且两边都小写化。
    fn first_keyword(&self, list: &KeywordList, text: &str) -> Option<String> {
        if list.is_empty() {
            return None;
        }
        let head = head_bytes(text, KEYWORD_SCAN_BYTES).to_lowercase();
        for word in &list.items {
            let needle = word.to_lowercase();
            if !needle.is_empty() && head.contains(&needle) {
                return Some(word.clone());
            }
        }
        None
    }
}

/// `classify` 的中间结果：到这一步还不知道次数与编排，所以还不能给最终结论。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PartialDecision {
    MayRetry,
    GiveUp(GiveUpReason),
}

/// 后续延迟的算式：`x` 是上一次实际延迟（毫秒），支持 `+ - * / ( )` 与数字。
///
/// 开头就是运算符的话，前面补一个 `x`（`*2+3000` 等于 `x*2+3000`）。
/// 空串、语法错、除零、非有限值，一律 `None`——调用方回落到首次延迟。
pub fn eval_formula(text: &str, x: f64) -> Option<f64> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut src = trimmed.to_string();
    if src.starts_with('*') || src.starts_with('/') || src.starts_with('+') || src.starts_with('-')
    {
        src.insert(0, 'x');
    }
    let tokens = tokenize(&src)?;
    if tokens.is_empty() {
        return None;
    }
    let mut parser = Parser { tokens, pos: 0, x };
    let value = parser.expr()?;
    if parser.pos != parser.tokens.len() {
        return None;
    }
    if !value.is_finite() {
        return None;
    }
    Some(value.max(0.0))
}

#[derive(Debug, Clone, PartialEq)]
enum Token {
    Num(f64),
    X,
    Plus,
    Minus,
    Star,
    Slash,
    Open,
    Close,
}

fn tokenize(src: &str) -> Option<Vec<Token>> {
    let mut out = Vec::new();
    let bytes: Vec<char> = src.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        let c = bytes[i];
        if c.is_whitespace() {
            i += 1;
            continue;
        }
        match c {
            '+' => {
                out.push(Token::Plus);
                i += 1;
            }
            '-' => {
                out.push(Token::Minus);
                i += 1;
            }
            '*' | '×' => {
                out.push(Token::Star);
                i += 1;
            }
            '/' | '÷' => {
                out.push(Token::Slash);
                i += 1;
            }
            '(' | '（' => {
                out.push(Token::Open);
                i += 1;
            }
            ')' | '）' => {
                out.push(Token::Close);
                i += 1;
            }
            'x' | 'X' => {
                out.push(Token::X);
                i += 1;
            }
            c if c.is_ascii_digit() || c == '.' => {
                let start = i;
                while i < bytes.len() && (bytes[i].is_ascii_digit() || bytes[i] == '.') {
                    i += 1;
                }
                let text: String = bytes[start..i].iter().collect();
                let value: f64 = text.parse().ok()?;
                out.push(Token::Num(value));
            }
            _ => return None,
        }
    }
    Some(out)
}

struct Parser {
    tokens: Vec<Token>,
    pos: usize,
    x: f64,
}

impl Parser {
    fn peek(&self) -> Option<&Token> {
        self.tokens.get(self.pos)
    }

    fn expr(&mut self) -> Option<f64> {
        let mut value = self.term()?;
        loop {
            match self.peek() {
                Some(Token::Plus) => {
                    self.pos += 1;
                    value += self.term()?;
                }
                Some(Token::Minus) => {
                    self.pos += 1;
                    value -= self.term()?;
                }
                _ => return Some(value),
            }
        }
    }

    fn term(&mut self) -> Option<f64> {
        let mut value = self.factor()?;
        loop {
            match self.peek() {
                Some(Token::Star) => {
                    self.pos += 1;
                    value *= self.factor()?;
                }
                Some(Token::Slash) => {
                    self.pos += 1;
                    let divisor = self.factor()?;
                    if divisor == 0.0 {
                        return None;
                    }
                    value /= divisor;
                }
                _ => return Some(value),
            }
        }
    }

    fn factor(&mut self) -> Option<f64> {
        match self.peek()?.clone() {
            Token::Num(value) => {
                self.pos += 1;
                Some(value)
            }
            Token::X => {
                self.pos += 1;
                Some(self.x)
            }
            Token::Open => {
                self.pos += 1;
                let value = self.expr()?;
                match self.peek() {
                    Some(Token::Close) => {
                        self.pos += 1;
                        Some(value)
                    }
                    _ => None,
                }
            }
            Token::Minus => {
                self.pos += 1;
                Some(-self.factor()?)
            }
            Token::Plus => {
                self.pos += 1;
                self.factor()
            }
            _ => None,
        }
    }
}

/// 截到不超过 `max` 字节，且落在字符边界上。
fn head_bytes(text: &str, max: usize) -> &str {
    if text.len() <= max {
        return text;
    }
    let mut end = max;
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}

/// 可中断的等待：50ms 一片，每片问一次取消。
pub fn wait(duration: Duration, cancel: &dyn Cancellation) -> WaitOutcome {
    let deadline = Instant::now() + duration;
    loop {
        if cancel.is_cancelled() {
            return WaitOutcome::Cancelled;
        }
        let now = Instant::now();
        if now >= deadline {
            return WaitOutcome::Completed;
        }
        let slice = (deadline - now).min(WAIT_SLICE);
        std::thread::sleep(slice);
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WaitOutcome {
    Completed,
    /// 用户点了停止。**不算失败**——没发出去就是没发生。
    Cancelled,
}

/// 生产用的随机源。不引依赖，也不追求统计质量。
#[derive(Debug, Clone)]
pub struct Entropy {
    state: u64,
}

impl Default for Entropy {
    fn default() -> Self {
        Self::seeded(
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|since| since.as_nanos() as u64)
                .unwrap_or(0x9E37_79B9_7F4A_7C15),
        )
    }
}

impl Entropy {
    pub fn seeded(seed: u64) -> Self {
        Self {
            state: if seed == 0 {
                0x9E37_79B9_7F4A_7C15
            } else {
                seed
            },
        }
    }

    /// xorshift64*，返回 `[0, 1)`。
    pub fn next_f64(&mut self) -> f64 {
        let mut x = self.state;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.state = x;
        let value = x.wrapping_mul(0x2545_F491_4F6C_DD1D);
        ((value >> 11) as f64) / ((1u64 << 53) as f64)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixed(values: Vec<f64>) -> impl FnMut() -> f64 {
        let mut queue = values.into_iter();
        move || queue.next().unwrap_or(0.0)
    }

    fn policy() -> RetryPolicy {
        RetryPolicy::default()
    }

    fn attempt(status: Option<u16>, text: &str, index: usize) -> Attempt<'_> {
        Attempt {
            status,
            error_text: text,
            index,
            written_any: false,
            spent_ms: 0,
            prev_ms: 0,
            first_ms: 0,
            network: false,
        }
    }

    #[test]
    fn stop_beats_retry_even_on_429() {
        let decision =
            policy().classify(Some(429), "429 rate limit exceeded: quota exhausted", false);
        assert_eq!(
            decision,
            PartialDecision::GiveUp(GiveUpReason::StopKeyword("quota".into()))
        );
    }

    #[test]
    fn status_codes_are_read_before_keywords() {
        assert_eq!(
            policy().classify(Some(429), "too many requests", false),
            PartialDecision::MayRetry
        );
        assert_eq!(
            policy().classify(Some(400), "rate limit?", false),
            PartialDecision::GiveUp(GiveUpReason::StopCode(400))
        );
    }

    #[test]
    fn keyword_only_errors_still_work() {
        assert_eq!(
            policy().classify(None, "upstream overloaded, please retry", false),
            PartialDecision::MayRetry
        );
        assert_eq!(
            policy().classify(None, "something nobody has seen before", false),
            PartialDecision::GiveUp(GiveUpReason::Unknown)
        );
    }

    #[test]
    fn network_errors_follow_their_switch() {
        let mut policy = policy();
        assert_eq!(
            policy.classify(None, "connection refused", true),
            PartialDecision::MayRetry
        );
        policy.retry_on_network = false;
        assert_eq!(
            policy.classify(None, "connection refused", true),
            PartialDecision::GiveUp(GiveUpReason::Unknown)
        );
    }

    #[test]
    fn keyword_scan_stops_at_two_kib() {
        let mut text = "x".repeat(KEYWORD_SCAN_BYTES);
        text.push_str(" quota ");
        assert_eq!(
            policy().classify(Some(503), &text, false),
            PartialDecision::MayRetry,
            "超窗之后的 quota 不该被算成停止信号"
        );

        let mut head = String::from("quota ");
        head.push_str(&"x".repeat(KEYWORD_SCAN_BYTES));
        assert!(matches!(
            policy().classify(Some(503), &head, false),
            PartialDecision::GiveUp(GiveUpReason::StopKeyword(_))
        ));
    }

    #[test]
    fn scan_limit_lands_on_char_boundary() {
        let text = "限流".repeat(KEYWORD_SCAN_BYTES);
        let head = head_bytes(&text, KEYWORD_SCAN_BYTES);
        assert!(text.is_char_boundary(head.len()));
        assert!(head.len() <= KEYWORD_SCAN_BYTES);
        assert_eq!(
            policy().classify(Some(503), &text, false),
            PartialDecision::MayRetry
        );
    }

    #[test]
    fn keywords_are_case_insensitive() {
        assert_eq!(
            policy().classify(None, "Upstream says: RATE LIMIT", false),
            PartialDecision::MayRetry
        );
    }

    #[test]
    fn empty_schedule_means_off() {
        let mut policy = policy();
        policy.mode = RetryMode::Schedule {
            moments_ms: Vec::new(),
        };
        assert!(!policy.is_enabled(), "空时刻表就是关");
        assert_eq!(
            policy.plan(attempt(Some(503), "", 0), &mut fixed(vec![0.5])),
            Decision::GiveUp {
                reason: GiveUpReason::Disabled
            }
        );
    }

    #[test]
    fn zero_retries_means_off() {
        let mut policy = policy();
        policy.mode = RetryMode::Interval {
            max_retries: 0,
            first_min_ms: 1000,
            first_max_ms: 2000,
            formula: "*2".into(),
            max_delay_ms: 8000,
            jitter_pct: 0,
        };
        assert!(!policy.is_enabled());
    }

    #[test]
    fn stream_started_never_retries() {
        let mut attempt = attempt(Some(503), "overloaded", 0);
        attempt.written_any = true;
        assert_eq!(
            policy().plan(attempt, &mut fixed(vec![0.5])),
            Decision::GiveUp {
                reason: GiveUpReason::StreamStarted
            }
        );
    }

    #[test]
    fn interval_uses_first_range_then_formula() {
        let mut policy = policy();
        policy.mode = RetryMode::Interval {
            max_retries: 3,
            first_min_ms: 3000,
            first_max_ms: 3000,
            formula: "*2+3000".into(),
            max_delay_ms: 60000,
            jitter_pct: 0,
        };
        let mut rng = fixed(vec![0.0, 0.0]);
        let first = match policy.plan(attempt(Some(503), "", 0), &mut rng) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(first, 3000);
        let second = match policy.plan(
            Attempt {
                prev_ms: first,
                first_ms: first,
                index: 1,
                ..attempt(Some(503), "", 1)
            },
            &mut rng,
        ) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(second, 9000);
        assert_eq!(
            policy.plan(
                Attempt {
                    index: 3,
                    ..attempt(Some(503), "", 3)
                },
                &mut rng
            ),
            Decision::GiveUp {
                reason: GiveUpReason::Exhausted
            }
        );
    }

    #[test]
    fn jitter_stays_inside_the_percentage() {
        let mut policy = policy();
        policy.mode = RetryMode::Interval {
            max_retries: 3,
            first_min_ms: 1000,
            first_max_ms: 1000,
            formula: "*1".into(),
            max_delay_ms: 0,
            jitter_pct: 20,
        };
        let mut rng = fixed(vec![0.0, 0.0]);
        let first = match policy.plan(attempt(Some(503), "", 0), &mut rng) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(first, 1000, "首次是区间，不吃抖动");
        let second = match policy.plan(
            Attempt {
                prev_ms: 1000,
                first_ms: 1000,
                index: 1,
                ..attempt(Some(503), "", 1)
            },
            &mut rng,
        ) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(second, 800, "rng=0 取 -20% 那一端");
    }

    #[test]
    fn max_delay_caps_the_formula() {
        let mut policy = policy();
        policy.mode = RetryMode::Interval {
            max_retries: 5,
            first_min_ms: 10000,
            first_max_ms: 10000,
            formula: "*10".into(),
            max_delay_ms: 30000,
            jitter_pct: 0,
        };
        let mut rng = fixed(vec![0.0, 0.0]);
        let second = match policy.plan(
            Attempt {
                prev_ms: 10000,
                first_ms: 10000,
                index: 1,
                ..attempt(Some(503), "", 1)
            },
            &mut rng,
        ) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(second, 30000);
    }

    #[test]
    fn broken_formula_falls_back_to_first_delay() {
        let mut policy = policy();
        for formula in ["", "abc", "(", "/0", "1+"] {
            policy.mode = RetryMode::Interval {
                max_retries: 3,
                first_min_ms: 2500,
                first_max_ms: 2500,
                formula: formula.to_string(),
                max_delay_ms: 60000,
                jitter_pct: 0,
            };
            let mut rng = fixed(vec![0.0, 0.0]);
            let wait = match policy.plan(
                Attempt {
                    prev_ms: 9999,
                    first_ms: 2500,
                    index: 1,
                    ..attempt(Some(503), "", 1)
                },
                &mut rng,
            ) {
                Decision::Retry { wait_ms } => wait_ms,
                other => panic!("{formula:?} → {other:?}"),
            };
            assert_eq!(wait, 2500, "算式 {formula:?} 不成立时回落首次延迟");
        }
    }

    #[test]
    fn formula_accepts_parentheses_and_division() {
        assert_eq!(eval_formula("*2+3000", 3000.0), Some(9000.0));
        assert_eq!(eval_formula("(x+1000)*2", 2000.0), Some(6000.0));
        assert_eq!(eval_formula("x/2", 4000.0), Some(2000.0));
        assert_eq!(eval_formula("1000", 5000.0), Some(1000.0));
        assert_eq!(eval_formula("x*0", 5000.0), Some(0.0));
        assert_eq!(eval_formula("", 1000.0), None);
        assert_eq!(eval_formula("x/0", 1000.0), None);
        assert_eq!(eval_formula("x+", 1000.0), None);
    }

    #[test]
    fn schedule_counts_only_waiting_time() {
        let mut policy = policy();
        policy.mode = RetryMode::Schedule {
            moments_ms: vec![30000, 0, 15000],
        };
        let mut rng = fixed(vec![0.0]);
        let first = match policy.plan(attempt(Some(503), "", 0), &mut rng) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(first, 0, "0s 就是立刻重试（时刻表要排序）");
        let second = match policy.plan(
            Attempt {
                spent_ms: 0,
                index: 1,
                ..attempt(Some(503), "", 1)
            },
            &mut rng,
        ) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(second, 15000);
        let third = match policy.plan(
            Attempt {
                spent_ms: 15000,
                index: 2,
                ..attempt(Some(503), "", 2)
            },
            &mut rng,
        ) {
            Decision::Retry { wait_ms } => wait_ms,
            other => panic!("{other:?}"),
        };
        assert_eq!(third, 15000, "已经等掉的从时刻里扣掉");
        assert_eq!(
            policy.plan(
                Attempt {
                    spent_ms: 30000,
                    index: 3,
                    ..attempt(Some(503), "", 3)
                },
                &mut rng
            ),
            Decision::GiveUp {
                reason: GiveUpReason::Exhausted
            }
        );
    }

    #[test]
    fn restore_brings_back_the_factory_list() {
        let mut list = CodeList::new(vec![429, 503]);
        list.items.clear();
        assert!(list.is_empty());
        list.restore();
        assert_eq!(list.items, vec![429, 503]);
    }

    #[test]
    fn entropy_stays_in_unit_interval_and_moves() {
        let mut entropy = Entropy::seeded(42);
        let mut seen = Vec::new();
        for _ in 0..64 {
            let value = entropy.next_f64();
            assert!((0.0..1.0).contains(&value), "{value}");
            seen.push(value);
        }
        assert!(seen.windows(2).any(|pair| pair[0] != pair[1]));
    }

    struct CancelAfter(std::sync::atomic::AtomicU32);

    impl Cancellation for CancelAfter {
        fn is_cancelled(&self) -> bool {
            let left = self.0.load(std::sync::atomic::Ordering::SeqCst);
            if left == 0 {
                return true;
            }
            self.0.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
            false
        }
    }

    #[test]
    fn wait_is_interruptible() {
        let cancel = CancelAfter(std::sync::atomic::AtomicU32::new(2));
        let started = Instant::now();
        let outcome = wait(Duration::from_secs(5), &cancel);
        assert_eq!(outcome, WaitOutcome::Cancelled);
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn short_waits_complete() {
        let cancel = CancelAfter(std::sync::atomic::AtomicU32::new(1_000));
        let outcome = wait(Duration::from_millis(60), &cancel);
        assert_eq!(outcome, WaitOutcome::Completed);
    }
}
