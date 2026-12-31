//! 报错块的分类（D648）。
//!
//! 只做一件事：把这一轮失败的原文与状态码折成 `(code, text)`。
//! 标题由界面按 `code` 填——两处各猜一遍"这算什么错"迟早对不上。

/// 网络层错误的特征串（小写比对）。没有状态码、又命中这些词，就当网络错误。
const NETWORK_WORDS: [&str; 10] = [
    "connection refused",
    "connection reset",
    "timed out",
    "timeout",
    "dns",
    "unreachable",
    "no route",
    "broken pipe",
    "network",
    "超时",
];

/// 取消 / 停止留下的文本：那不算"报错"，不该挂报错块。
const CANCEL_WORDS: [&str; 5] = ["取消", "已停止", "cancelled", "canceled", "aborted"];

/// 这一轮失败 → `(code, text)`。`text` 是给详情看的那一段（原样，不截）。
pub fn classify(message: &str, status: Option<u16>) -> (String, String) {
    let text = message.trim().to_string();
    if text.is_empty() {
        return ("empty".to_string(), String::new());
    }
    if let Some(code) = status {
        if code == 401 || code == 403 {
            return ("auth".to_string(), text);
        }
        return (format!("http_{code}"), text);
    }
    let lower = text.to_lowercase();
    if NETWORK_WORDS.iter().any(|word| lower.contains(word)) {
        return ("network".to_string(), text);
    }
    ("unknown".to_string(), text)
}

/// 这是不是"用户自己停的"：那种失败不挂报错块。
pub fn is_cancel(message: &str) -> bool {
    let lower = message.trim().to_lowercase();
    lower.is_empty() || CANCEL_WORDS.iter().any(|word| lower.contains(word))
}
