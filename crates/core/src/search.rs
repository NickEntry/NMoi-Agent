//! 会话搜索的命中与摘录（D510）。
//!
//! 这一层只放两样东西：**命中的形状**与**摘录怎么切**。真正查库的是
//! `nmoi_storage::Storage::search_messages`——把它放在 core 是因为
//! FFI、界面与测试都要认同一份形状，而 storage 的类型不该被边界外面直接看见。

use serde::{Deserialize, Serialize};

use crate::ids::{MessageId, SessionId};

/// 一条命中。
///
/// `snippet` 是**已经切好、折过空白**的一段，界面直接显示，不再自己截
/// ——两处各切一次，切出来的位置迟早不一样（同一句话在列表里和详情里对不上）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MessageHit {
    pub session: SessionId,
    /// 会话标题。搜到的那一句在哪个会话里，是这一行最先要回答的事。
    pub title: String,
    pub message: MessageId,
    /// 消息在这条会话里的序号（跳转要用；`message` 里也有，这里单列是为了界面好读）。
    pub seq: i64,
    pub role: String,
    pub snippet: String,
    /// 消息时间（毫秒）。列表按它倒序。
    pub at: i64,
}

/// 命中位置前后各留多少**字符**（不是字节）。
///
/// 前面留得少、后面留得多：命中的词通常在一句话的开头，用户要的是"后面那句是什么"。
pub const SNIPPET_BEFORE: usize = 16;
pub const SNIPPET_AFTER: usize = 40;

/// 切出命中附近的一段。
///
/// - 匹配**不区分大小写**（逐个字符比 `to_lowercase`），所以 `Hello` 也能被 `hello` 找到；
///   SQLite 的 `LIKE` 只让 ASCII 部分不敏感，两边不完全一致——这一处只影响"从哪儿切"，
///   不影响"有没有命中"，可以接受。
/// - 空白（换行、连续空格）折成一个空格：一段带换行的正文铺在一行列表里会变成一条竖线。
/// - 没找到（`LIKE` 命中的是被转义的 `%`、或者大小写差异超出了这里的能力）就从开头切，
///   并且**照常返回**——搜到了却给空摘录，用户会以为结果坏了。
pub fn snippet_around(content: &str, needle: &str, before: usize, after: usize) -> String {
    let chars: Vec<char> = content.chars().collect();
    let target = needle.trim();
    let hit = if target.is_empty() {
        None
    } else {
        find_ci(&chars, target)
    };
    let (start, end) = match hit {
        Some(at) => {
            let start = at.saturating_sub(before);
            let end = (at + target.chars().count() + after).min(chars.len());
            (start, end)
        }
        None => (0, chars.len().min(before + after.max(1))),
    };
    let mut text = String::new();
    for ch in &chars[start..end] {
        if ch.is_whitespace() {
            if !text.ends_with(' ') {
                text.push(' ');
            }
        } else {
            text.push(*ch);
        }
    }
    let mut text = text.trim().to_string();
    if start > 0 {
        text.insert(0, '…');
    }
    if end < chars.len() {
        text.push('…');
    }
    text
}

/// 在字符序列里找一段（不区分大小写），返回**起始字符下标**。
fn find_ci(hay: &[char], needle: &str) -> Option<usize> {
    let needle: Vec<char> = needle.chars().collect();
    if needle.is_empty() || needle.len() > hay.len() {
        return None;
    }
    (0..=hay.len() - needle.len()).find(|&start| {
        needle.iter().enumerate().all(|(offset, want)| {
            let got = hay[start + offset];
            got == *want || got.to_lowercase().eq(want.to_lowercase())
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_chinese_hit_keeps_the_context_around_it() {
        let content = "前面这一句是铺垫。用户说他想要会话搜索。后面这一句是收尾，还有一点内容。";
        let snippet = snippet_around(content, "会话搜索", 6, 10);
        assert!(snippet.contains("会话搜索"), "{snippet}");
        assert!(snippet.starts_with('…'), "前面截了就要有省略号：{snippet}");
        assert!(snippet.ends_with('…'), "后面截了就要有省略号：{snippet}");
    }

    #[test]
    fn the_match_is_case_insensitive() {
        let snippet = snippet_around("The Quick Brown Fox", "quick", 4, 8);
        assert!(snippet.contains("Quick"), "{snippet}");
    }

    /// 没找到也从开头切一段、**不返回空**：`LIKE` 说命中了，这里给空就等于"搜到了但看不见"。
    #[test]
    fn a_miss_still_returns_a_prefix() {
        let snippet = snippet_around("完全不包含那个词的一段话", "zzz", 4, 4);
        assert!(!snippet.is_empty(), "不能返回空");
        assert!(snippet.starts_with("完全"), "{snippet}");
    }

    #[test]
    fn whitespace_is_folded_so_one_row_stays_one_line() {
        let snippet = snippet_around("第一行\n\n第二行   第三行", "第二行", 4, 8);
        assert!(!snippet.contains('\n'), "{snippet}");
        assert!(snippet.contains("第二行 第三行"), "{snippet}");
    }

    #[test]
    fn short_content_is_returned_whole_without_ellipsis() {
        let snippet = snippet_around("很短的一句", "很短", 16, 40);
        assert_eq!(snippet, "很短的一句");
    }
}
