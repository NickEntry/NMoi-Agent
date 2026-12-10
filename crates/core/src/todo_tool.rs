//! `Todo` 工具（D541）：模型管自己的待办清单。
//!
//! # 一个工具六个动作，而不是六个工具
//!
//! 与 D531 那条同一个路数：`Media-Frames` 一个工具三个动作。理由是**声明表的价格**——
//! 每多一个工具名，每一轮请求都要多发一段 schema。六个动作挤在一个 schema 里，
//! 只多几十个 token；六个工具就是六份 schema，而其中五个在绝大多数轮次里用不到。
//!
//! # 回执必须带未完成清单
//!
//! 模型看不见 id（它只知道自己写了什么），下一次要按 id 改状态。所以每次回执都
//! 重列一遍"还剩哪几条、各自什么状态、id 是什么"——它照着抄就行，不必自己记。
//!
//! # 不碰存储
//!
//! core 不碰库：清单由调用方读出来、用 `Mutex` 递进来，工具直接改它，
//! 收尾时由调用方落盘（`settings(conversation, todo)`）。

use serde_json::{json, Value};

use crate::policy::Capability;
use crate::todo::{TodoList, TodoState};
use crate::tools::{Tool, ToolContext, ToolOutcome};

/// 一条待办最多多长。太长的清单在提醒消息里会把上下文吃掉一大块，
/// 而"一件事"本来就不该写成一段话。
const MAX_TEXT: usize = 500;
/// 一份清单最多几条。超过这个数，模型该做的是**先做完再记新的**。
const MAX_ITEMS: usize = 64;

pub struct TodoTool;

impl Tool for TodoTool {
    fn name(&self) -> &str {
        "Todo"
    }

    fn description(&self) -> &str {
        "管这条会话的待办清单。action=add 新建（给 text）；action=update 改状态\
         （给 id 与 state：open / doing / done）；action=edit 改文案或备注（给 id，
         可给 text 与 note）；action=drop 删一条（给 id）；action=read 看全部（含已完成）；\
         action=clear 清掉已完成的（done_only 不写就是 true，给 false 清空全部）。\
         每次回执都会重列未完成的清单与它们的 id——下一次改状态照着 id 抄。\
         **做完一件事就立刻 update state=done，别攒到最后**：托管模式靠\"这一轮清单有没有\
         推进\"决定要不要继续，攒着不勾会让它以为你没干活。"
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["add", "update", "edit", "drop", "read", "clear"],
                    "description": "add=新建，update=改状态，edit=改文案/备注，drop=删一条，read=看全部，clear=清掉已完成的"
                },
                "text": {
                    "type": "string",
                    "description": "action=add 必填（这一件事是什么）；action=edit 时可选（新文案）"
                },
                "id": {
                    "type": "string",
                    "description": "action=update / edit / drop 必填：那一条的 id（回执里会给，形如 t3）"
                },
                "state": {
                    "type": "string",
                    "enum": ["open", "doing", "done"],
                    "description": "action=update 必填：open=还没开始，doing=正在做，done=做完了"
                },
                "note": {
                    "type": "string",
                    "description": "action=edit 时可选：顺手记一句（\"卡在权限上\"这种）。空串等于清掉"
                },
                "done_only": {
                    "type": "boolean",
                    "description": "action=clear 时可选，默认 true（只清已完成的）。给 false 清空全部"
                }
            },
            "required": ["action"]
        })
    }

    /// 不碰盘、不联网：用 `WorkspaceRead` 这个**无条件通过**的位（`check` 里它直接 `Ok`）。
    ///
    /// 为什么不新增一个 `Capability::None`：那个枚举是"这台机器能做什么"的清单，
    /// 界面按它渲染开关；塞一个"什么都不需要"进去会让那套 UI 多一格没有意义的开关。
    /// 而这一条要的只是"任何策略下都声明"——`WorkspaceRead` 正好是这个语义。
    ///
    /// 这一条很要紧：托管模式下如果 todo 工具没被声明，模型就没法告诉你它做完了，
    /// 于是那套"看清单决定要不要继续"整个失效。
    fn capability(&self) -> Capability {
        Capability::WorkspaceRead
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        let Some(shared) = ctx.todo else {
            return ToolOutcome::failed("这个入口没有待办清单（只有会话里才有）");
        };
        let action = args
            .get("action")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        if action.is_empty() {
            return ToolOutcome::failed(
                "action 是必填的：add / update / edit / drop / read / clear",
            );
        }

        let now = crate::engine::now_ms();
        let mut guard = match shared.lock() {
            Ok(guard) => guard,
            Err(_) => return ToolOutcome::failed("待办清单的锁坏了（这一轮别的地方崩过）"),
        };

        match action.as_str() {
            "read" => {
                // 读**不算改动**：这一位是托管模式判断"有没有推进"的唯一依据，
                // 把"读了一遍"也算进去，模型只要每轮 read 一次就能无限续命。
                let text = if guard.items.is_empty() {
                    "清单是空的。".to_string()
                } else {
                    let mut out = format!(
                        "共 {} 条（未完成 {}）：\n",
                        guard.items.len(),
                        guard.pending().len()
                    );
                    for item in &guard.items {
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
                    out.pop();
                    out
                };
                return ToolOutcome::ok(text);
            }
            "add" => {
                let Some(text) = args.get("text").and_then(Value::as_str) else {
                    return ToolOutcome::failed("action=add 要给 text（这一件事是什么）");
                };
                let text = text.trim();
                if text.is_empty() {
                    return ToolOutcome::failed("text 不能是空的");
                }
                if text.chars().count() > MAX_TEXT {
                    return ToolOutcome::failed(format!(
                        "text 太长了（{} 字，上限 {MAX_TEXT}）：一件事写成一句话，细节留给正文",
                        text.chars().count()
                    ));
                }
                if guard.items.len() >= MAX_ITEMS {
                    return ToolOutcome::failed(format!(
                        "清单已经有 {MAX_ITEMS} 条了：先做掉几条再记新的（或者 drop 掉不要的）"
                    ));
                }
                let id = guard.add(text, now);
                let receipt = guard.receipt(&format!("已记下 {id}（open）。"));
                mark_touched(ctx);
                return ToolOutcome::ok(receipt);
            }
            "update" => {
                let Some(id) = args.get("id").and_then(Value::as_str) else {
                    return ToolOutcome::failed("action=update 要给 id（回执里会给，形如 t3）");
                };
                let Some(state_text) = args.get("state").and_then(Value::as_str) else {
                    return ToolOutcome::failed("action=update 要给 state：open / doing / done");
                };
                let Some(state) = TodoState::parse(state_text) else {
                    return ToolOutcome::failed(format!(
                        "state 只能是 open / doing / done，收到 `{state_text}`"
                    ));
                };
                let id = id.trim();
                match guard.set_state(id, state, now) {
                    None => ToolOutcome::failed(format!(
                        "清单里没有 `{id}`。调 action=read 看一眼真实的 id"
                    )),
                    Some(previous) => {
                        let head = if previous == state {
                            // 状态没变**不算改动**：托管模式靠这一位判断有没有推进，
                            // 重说一遍同一个状态不该让它以为干了活。
                            format!("{id} 本来就是 {}。", state.as_str())
                        } else {
                            mark_touched(ctx);
                            format!("{id}：{} → {}。", previous.as_str(), state.as_str())
                        };
                        ToolOutcome::ok(guard.receipt(&head))
                    }
                }
            }
            "edit" => {
                let Some(id) = args.get("id").and_then(Value::as_str) else {
                    return ToolOutcome::failed("action=edit 要给 id");
                };
                let text = args.get("text").and_then(Value::as_str);
                let note = args.get("note").and_then(Value::as_str);
                if text.is_none() && note.is_none() {
                    return ToolOutcome::failed("action=edit 至少给 text 或 note 其中一样");
                }
                let id = id.trim();
                if guard.find(id).is_none() {
                    return ToolOutcome::failed(format!(
                        "清单里没有 `{id}`。调 action=read 看一眼真实的 id"
                    ));
                }
                let changed = guard.edit(id, text, note, now);
                if changed {
                    mark_touched(ctx);
                }
                let head = if changed {
                    format!("已改 {id}。")
                } else {
                    format!("{id} 没有变化（内容一样）。")
                };
                ToolOutcome::ok(guard.receipt(&head))
            }
            "drop" => {
                let Some(id) = args.get("id").and_then(Value::as_str) else {
                    return ToolOutcome::failed("action=drop 要给 id");
                };
                let id = id.trim();
                if !guard.drop_item(id) {
                    return ToolOutcome::failed(format!(
                        "清单里没有 `{id}`。调 action=read 看一眼真实的 id"
                    ));
                }
                mark_touched(ctx);
                ToolOutcome::ok(guard.receipt(&format!("已删掉 {id}。")))
            }
            "clear" => {
                let done_only = args
                    .get("done_only")
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                let removed = guard.clear(done_only);
                if removed > 0 {
                    mark_touched(ctx);
                }
                let head = if removed == 0 {
                    "没有可清的（一条都没清掉）。".to_string()
                } else if done_only {
                    format!("清掉了 {removed} 条已完成的。")
                } else {
                    format!("清空了 {removed} 条。")
                };
                ToolOutcome::ok(guard.receipt(&head))
            }
            other => ToolOutcome::failed(format!(
                "认不出的 action `{other}`：只能是 add / update / edit / drop / read / clear"
            )),
        }
    }
}

/// 记下"这一轮真的动过清单"。
///
/// 与 `TodoList::revision` 分开：revision 是整份清单的累计值（跨轮、跨进程都在涨），
/// 这一位只回答"这一轮动过没有"——托管模式的闸问的正是这个。
fn mark_touched(ctx: &ToolContext<'_>) {
    if let Some(flag) = ctx.todo_touched {
        flag.store(true, std::sync::atomic::Ordering::SeqCst);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Mutex;

    use crate::policy::AssistantPolicy;

    fn run(list: &Mutex<TodoList>, touched: &AtomicBool, args: Value) -> (String, bool) {
        let policy = AssistantPolicy::locked_down();
        let ctx = ToolContext::new(&policy, None).with_todo(Some(list), Some(touched));
        let outcome = TodoTool.invoke(&args, &ctx);
        let text = match outcome {
            ToolOutcome::Ok { text, .. } => text,
            ToolOutcome::Failed { message } => message,
            other => format!("{other:?}"),
        };
        (text, touched.load(Ordering::SeqCst))
    }

    #[test]
    fn add_returns_the_id_and_the_remaining_list() {
        let list = Mutex::new(TodoList::default());
        let touched = AtomicBool::new(false);
        let (text, dirty) = run(
            &list,
            &touched,
            json!({"action": "add", "text": "补齐 BodySheet 参数"}),
        );
        assert!(text.contains("已记下 t1"), "{text}");
        assert!(text.contains("[open] t1 补齐 BodySheet 参数"), "{text}");
        assert!(dirty, "改过就该置这一位");
    }

    /// `read` 不算改动（D541）：否则模型每轮读一遍就能骗过托管模式那道闸。
    #[test]
    fn reading_is_not_a_change() {
        let list = Mutex::new(TodoList::default());
        list.lock().unwrap().add("一件", 1);
        let touched = AtomicBool::new(false);
        let (text, dirty) = run(&list, &touched, json!({"action": "read"}));
        assert!(text.contains("共 1 条"), "{text}");
        assert!(!dirty, "读不算改动");
        assert_eq!(list.lock().unwrap().revision, 1, "revision 也不该涨");
    }

    /// 把 `doing` 再说一遍 `doing` 不算改动——这正是"模型说要做但没动"的形状。
    #[test]
    fn repeating_the_same_state_does_not_count() {
        let list = Mutex::new(TodoList::default());
        let touched = AtomicBool::new(false);
        run(&list, &touched, json!({"action": "add", "text": "一件"}));
        run(
            &list,
            &touched,
            json!({"action": "update", "id": "t1", "state": "doing"}),
        );
        // 换一个新的 touched，模拟"下一轮"
        let next = AtomicBool::new(false);
        let (text, dirty) = run(
            &list,
            &next,
            json!({"action": "update", "id": "t1", "state": "doing"}),
        );
        assert!(text.contains("本来就是"), "{text}");
        assert!(!dirty, "同一状态重说不算推进");
    }

    #[test]
    fn unknown_ids_are_named_in_the_failure() {
        let list = Mutex::new(TodoList::default());
        let touched = AtomicBool::new(false);
        let (text, dirty) = run(
            &list,
            &touched,
            json!({"action": "update", "id": "t9", "state": "done"}),
        );
        assert!(text.contains("t9"), "{text}");
        assert!(text.contains("action=read"), "要给下一步：{text}");
        assert!(!dirty);
    }

    #[test]
    fn bad_inputs_are_refused_by_name() {
        let list = Mutex::new(TodoList::default());
        let touched = AtomicBool::new(false);
        for (args, want) in [
            (json!({"action": "nope"}), "认不出"),
            (json!({"action": "add"}), "text"),
            (json!({"action": "add", "text": "  "}), "不能是空"),
            (json!({"action": "update", "id": "t1"}), "state"),
            (
                json!({"action": "update", "id": "t1", "state": "啥"}),
                "只能是",
            ),
            (json!({"action": "edit", "id": "t1"}), "至少给"),
            (json!({"action": "drop"}), "id"),
        ] {
            let (text, _) = run(&list, &touched, args);
            assert!(text.contains(want), "期望包含 `{want}`，实际：{text}");
        }
    }

    #[test]
    fn clearing_nothing_does_not_count_as_progress() {
        let list = Mutex::new(TodoList::default());
        list.lock().unwrap().add("一件", 1);
        let touched = AtomicBool::new(false);
        let (text, dirty) = run(&list, &touched, json!({"action": "clear"}));
        assert!(text.contains("没有可清"), "{text}");
        assert!(!dirty, "空转不算改动");
    }

    #[test]
    fn too_many_items_are_refused_with_the_next_step() {
        let list = Mutex::new(TodoList::default());
        {
            let mut guard = list.lock().unwrap();
            for index in 0..MAX_ITEMS {
                guard.add(&format!("第 {index} 件"), 1);
            }
        }
        let touched = AtomicBool::new(false);
        let (text, _) = run(&list, &touched, json!({"action": "add", "text": "多一件"}));
        assert!(text.contains("先做掉几条"), "{text}");
    }

    /// 没有清单的入口（一次性补全）要如实说一句，而不是假装成功。
    #[test]
    fn a_context_without_a_list_says_so() {
        let policy = AssistantPolicy::locked_down();
        let ctx = ToolContext::new(&policy, None);
        let outcome = TodoTool.invoke(&json!({"action": "read"}), &ctx);
        assert!(matches!(outcome, ToolOutcome::Failed { .. }), "{outcome:?}");
    }
}
