//! 会话级 To-Do（D541）：托管模式靠它判断"还有没有事没做完"。
//!
//! # 为什么是"会话的一份状态"而不是消息
//!
//! 清单本身**不进上下文**（用户 2026-12-10 定的）：todo 的增删改全是模型自己发起的工具
//! 调用，它手里已经有回执了，再往提示词里插一份实时状态等于每轮多付一份 token，
//! 换不到任何它不知道的东西。
//!
//! 只有一处例外：托管模式自动发的那条"继续"消息里要带未完成清单——因为那条消息是
//! **程序**发的，模型在那一刻手里没有任何上下文能告诉它"你为什么又被叫起来"。
//!
//! # revision 是这一层的命门
//!
//! 每次真的改动（增、删、改状态、改文案）都让 `revision` +1，`read` 不加。
//! 托管模式靠"这一轮之后 revision 涨过没有"判断模型到底有没有干活——
//! 只看"还有没有未完成"会在"模型说要做但没动"时无限循环，而那个循环每轮都烧钱。

use serde::{Deserialize, Serialize};

/// 一条待办的状态。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TodoState {
    /// 还没开始。
    Open,
    /// 正在做。
    Doing,
    /// 做完了。
    Done,
}

impl TodoState {
    pub fn as_str(self) -> &'static str {
        match self {
            TodoState::Open => "open",
            TodoState::Doing => "doing",
            TodoState::Done => "done",
        }
    }

    pub fn parse(text: &str) -> Option<Self> {
        match text.trim().to_ascii_lowercase().as_str() {
            "open" | "todo" | "pending" => Some(TodoState::Open),
            "doing" | "in_progress" | "active" => Some(TodoState::Doing),
            "done" | "closed" | "finished" => Some(TodoState::Done),
            _ => None,
        }
    }
}

/// 一条待办。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TodoItem {
    pub id: String,
    pub text: String,
    pub state: TodoState,
    pub created_at: i64,
    pub updated_at: i64,
    /// 模型顺手记的一句（"卡在权限上"这种）。可空。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub note: Option<String>,
}

/// 一条会话的整份清单。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct TodoList {
    /// 每次**真的**改动 +1。`read` 不加——它要能区分"读过"和"干过"。
    #[serde(default)]
    pub revision: u64,
    #[serde(default)]
    pub items: Vec<TodoItem>,
}

impl TodoList {
    /// 还没做完的（`open` + `doing`），保持清单里的顺序。
    pub fn pending(&self) -> Vec<&TodoItem> {
        self.items
            .iter()
            .filter(|item| item.state != TodoState::Done)
            .collect()
    }

    pub fn is_clear(&self) -> bool {
        self.pending().is_empty()
    }

    pub fn find(&self, id: &str) -> Option<&TodoItem> {
        self.items.iter().find(|item| item.id == id)
    }

    /// 下一个 id：`t1` / `t2` ……按**当前最大编号 + 1**，删掉的号不复用。
    ///
    /// 不复用是有意的：托管模式按 id 引用某一条，复用会让"删了 t2 又建一个 t2"
    /// 变成两条不同的东西共用一个名字，而回执里看不出区别。
    fn next_id(&self) -> String {
        let max = self
            .items
            .iter()
            .filter_map(|item| item.id.strip_prefix('t'))
            .filter_map(|digits| digits.parse::<u64>().ok())
            .max()
            .unwrap_or(0);
        format!("t{}", max + 1)
    }

    /// 新建一条。返回新 id。
    pub fn add(&mut self, text: &str, now: i64) -> String {
        let id = self.next_id();
        self.items.push(TodoItem {
            id: id.clone(),
            text: text.trim().to_string(),
            state: TodoState::Open,
            created_at: now,
            updated_at: now,
            note: None,
        });
        self.revision += 1;
        id
    }

    /// 改状态。找不到那条返回 `None`（调用方据此报"没有这个 id"）。
    ///
    /// **状态没变时不算改动**：`revision` 不动。否则模型把 `doing` 再说一遍 `doing`
    /// 就能骗过托管模式的闸——那正是最该拦住的一种"没干活"。
    pub fn set_state(&mut self, id: &str, state: TodoState, now: i64) -> Option<TodoState> {
        let item = self.items.iter_mut().find(|item| item.id == id)?;
        let previous = item.state;
        if previous != state {
            item.state = state;
            item.updated_at = now;
            self.revision += 1;
        }
        Some(previous)
    }

    /// 改文案 / 备注。空串等于清掉备注。
    pub fn edit(&mut self, id: &str, text: Option<&str>, note: Option<&str>, now: i64) -> bool {
        let Some(item) = self.items.iter_mut().find(|item| item.id == id) else {
            return false;
        };
        let mut changed = false;
        if let Some(text) = text {
            let text = text.trim();
            if !text.is_empty() && text != item.text {
                item.text = text.to_string();
                changed = true;
            }
        }
        if let Some(note) = note {
            let note = note.trim();
            let next = if note.is_empty() {
                None
            } else {
                Some(note.to_string())
            };
            if next != item.note {
                item.note = next;
                changed = true;
            }
        }
        if changed {
            item.updated_at = now;
            self.revision += 1;
        }
        changed
    }

    /// 删掉一条。
    pub fn drop_item(&mut self, id: &str) -> bool {
        let before = self.items.len();
        self.items.retain(|item| item.id != id);
        let removed = self.items.len() != before;
        if removed {
            self.revision += 1;
        }
        removed
    }

    /// 清掉已完成的。`done_only = false` 时清空全部。
    ///
    /// 一条都没清掉时 `revision` 不动（空转不算改动）。
    pub fn clear(&mut self, done_only: bool) -> usize {
        let before = self.items.len();
        if done_only {
            self.items.retain(|item| item.state != TodoState::Done);
        } else {
            self.items.clear();
        }
        let removed = before - self.items.len();
        if removed > 0 {
            self.revision += 1;
        }
        removed
    }

    /// 给模型看的回执：`已记下 t3（open）。未完成 3 条：…`
    ///
    /// 每一行都带 `[state] id text`，因为它接下来要按 id 操作。
    pub fn receipt(&self, head: &str) -> String {
        let pending = self.pending();
        let mut out = String::from(head);
        if pending.is_empty() {
            out.push_str("全部做完了。");
            return out;
        }
        out.push_str(&format!("未完成 {} 条：\n", pending.len()));
        for item in pending {
            out.push_str("- [");
            out.push_str(item.state.as_str());
            out.push_str("] ");
            out.push_str(&item.id);
            out.push(' ');
            out.push_str(&item.text);
            if let Some(note) = &item.note {
                out.push_str("（");
                out.push_str(note);
                out.push('）');
            }
            out.push('\n');
        }
        // 最后那个换行不留：回执是给模型读的一段话，尾部空白只会变成噪音。
        out.pop();
        out
    }

    /// 托管模式那条"继续"消息里带的那一段。
    ///
    /// 与 [`Self::receipt`] 的区别：那个是工具回执（跟着一次调用走），
    /// 这个是**程序发的一条消息**，所以要有完整的抬头。
    pub fn reminder(&self) -> String {
        let pending = self.pending();
        if pending.is_empty() {
            return String::new();
        }
        let mut out = String::from("未完成（");
        out.push_str(&pending.len().to_string());
        out.push_str("）：\n");
        for item in pending {
            out.push_str("- [");
            out.push_str(item.state.as_str());
            out.push_str("] ");
            out.push_str(&item.text);
            out.push('\n');
        }
        out.pop();
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn list() -> TodoList {
        let mut list = TodoList::default();
        list.add("补齐 BodySheet 参数", 1);
        list.add("补 V258 判据", 1);
        list
    }

    #[test]
    fn adding_bumps_the_revision_and_numbers_from_one() {
        let mut list = TodoList::default();
        assert_eq!(list.revision, 0);
        assert_eq!(list.add("第一件", 1), "t1");
        assert_eq!(list.add("第二件", 2), "t2");
        assert_eq!(list.revision, 2);
        assert_eq!(list.pending().len(), 2);
    }

    /// 删掉中间那条之后，新 id **不复用**。
    ///
    /// 复用会让"删了 t2 又建一个 t2"变成两条不同的东西共用一个名字，
    /// 而回执里看不出区别——托管模式按 id 引用时会指错。
    #[test]
    fn ids_are_not_reused_after_a_drop() {
        let mut list = list();
        assert!(list.drop_item("t2"));
        assert_eq!(list.add("第三件", 3), "t3");
    }

    #[test]
    fn marking_done_clears_it_from_pending() {
        let mut list = list();
        assert_eq!(
            list.set_state("t1", TodoState::Done, 5),
            Some(TodoState::Open)
        );
        assert_eq!(list.pending().len(), 1);
        assert!(!list.is_clear());
        list.set_state("t2", TodoState::Done, 5);
        assert!(list.is_clear());
    }

    /// **这一条是托管模式的命门**：把 `doing` 再说一遍 `doing` 不算改动。
    ///
    /// 不算的话，模型只要每轮重说一遍状态就能骗过"有没有推进"那道闸，
    /// 于是托管模式永远停不下来。
    #[test]
    fn repeating_the_same_state_is_not_a_change() {
        let mut list = list();
        list.set_state("t1", TodoState::Doing, 5);
        let after_first = list.revision;
        list.set_state("t1", TodoState::Doing, 6);
        assert_eq!(list.revision, after_first, "同一状态重说不算推进");
        assert_eq!(list.find("t1").unwrap().updated_at, 5, "时间也不该动");
    }

    #[test]
    fn editing_to_the_same_text_is_not_a_change() {
        let mut list = list();
        let before = list.revision;
        assert!(!list.edit("t1", Some("补齐 BodySheet 参数"), None, 9));
        assert_eq!(list.revision, before);
        assert!(list.edit("t1", Some("补齐 BodySheet 的四个参数"), None, 9));
        assert_eq!(list.revision, before + 1);
    }

    #[test]
    fn clearing_only_done_keeps_the_rest() {
        let mut list = list();
        list.set_state("t1", TodoState::Done, 3);
        assert_eq!(list.clear(true), 1);
        assert_eq!(list.items.len(), 1);
        assert_eq!(list.items[0].id, "t2");
    }

    /// 一条都没清掉时不算改动：否则 `clear(done_only)` 空转一次就能骗过那道闸。
    #[test]
    fn clearing_nothing_is_not_a_change() {
        let mut list = list();
        let before = list.revision;
        assert_eq!(list.clear(true), 0);
        assert_eq!(list.revision, before);
    }

    #[test]
    fn the_receipt_lists_what_is_left_and_names_the_id() {
        let mut list = list();
        list.set_state("t1", TodoState::Doing, 5);
        let text = list.receipt("已记下 t2（open）。");
        assert!(text.contains("[doing] t1 补齐 BodySheet 参数"), "{text}");
        assert!(text.contains("[open] t2 补 V258 判据"), "{text}");
        assert!(text.contains("未完成 2 条"), "{text}");
        // 尾部不留空行
        assert!(!text.ends_with('\n'), "{text:?}");
    }

    #[test]
    fn the_receipt_says_so_when_everything_is_done() {
        let mut list = list();
        list.set_state("t1", TodoState::Done, 5);
        list.set_state("t2", TodoState::Done, 5);
        assert_eq!(list.receipt("已更新 t2。"), "已更新 t2。全部做完了。");
        assert!(list.reminder().is_empty(), "清空了就没有提醒正文");
    }

    #[test]
    fn the_reminder_has_a_header_and_no_ids() {
        let list = list();
        let text = list.reminder();
        assert!(text.starts_with("未完成（2）："), "{text}");
        assert!(text.contains("- [open] 补齐 BodySheet 参数"), "{text}");
        // 提醒是给人看的正文，不该带内部 id
        assert!(!text.contains("t1"), "{text}");
    }

    #[test]
    fn unknown_ids_are_reported_not_created() {
        let mut list = list();
        assert_eq!(list.set_state("t9", TodoState::Done, 1), None);
        assert!(!list.edit("t9", Some("x"), None, 1));
        assert!(!list.drop_item("t9"));
        assert_eq!(list.items.len(), 2, "认不出的 id 不该凭空建一条");
    }

    #[test]
    fn state_parsing_takes_the_common_spellings() {
        assert_eq!(TodoState::parse("done"), Some(TodoState::Done));
        assert_eq!(TodoState::parse("DOING"), Some(TodoState::Doing));
        assert_eq!(TodoState::parse("in_progress"), Some(TodoState::Doing));
        assert_eq!(TodoState::parse("pending"), Some(TodoState::Open));
        assert_eq!(TodoState::parse("啥"), None);
    }

    /// 老库里没有 `revision` / `items` 时读得进来（`#[serde(default)]`）。
    #[test]
    fn an_old_or_empty_document_reads_as_an_empty_list() {
        let list: TodoList = serde_json::from_str("{}").unwrap();
        assert_eq!(list.revision, 0);
        assert!(list.is_clear());
    }
}
