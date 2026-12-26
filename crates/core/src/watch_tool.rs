//! `Watch` 工具（D541）：托管模式下让模型能**主动叫停**。
//!
//! # 为什么这个能力必须给模型
//!
//! 程序判断"该不该继续"只能看两样：清单还有没有未完成的、这一轮有没有推进。
//! 而"做完了"和"卡住了"这两件事只有模型自己知道——
//!
//! - 清单全勾了，它还想再核一遍；
//! - 清单还有三条，但缺一个只有用户才知道的信息，再继续也只是空转。
//!
//! 不给它这个能力，两种情形都会变成"程序一直发、模型一直敷衍"，直到保险丝烧断。
//!
//! # 它不改托管状态
//!
//! 这里只**记一个意图**（`WatchIntent`），真正关掉托管由调用方在收尾时做——
//! core 不碰存储，托管状态存在 `settings(conversation, watch)` 里。

use serde_json::{json, Value};

use crate::policy::Capability;
use crate::tools::{Tool, ToolContext, ToolOutcome};

/// 模型对托管模式的意思。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WatchIntent {
    /// 没表态（这一轮没调 `Watch`）。
    None,
    /// 请求停掉托管。
    Stop,
}

pub struct WatchTool;

impl Tool for WatchTool {
    fn name(&self) -> &str {
        "Watch"
    }

    fn description(&self) -> &str {
        "托管模式：这一轮说完话之后程序会自动再给你一条「继续」。\
         用 action=stop 叫停它——**做完、或者卡住了，都要调一次**。\
         卡住时（缺权限、缺信息、要用户拍板）在 reason 里说清卡在哪，\
         用户看到的就是那一句。action=status 看现在开没开、自动继续过几次。\
         不要为了让托管继续而不调 stop：一直不调，程序会一直发，直到触发次数用完。"
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["stop", "status"],
                    "description": "stop=停掉托管（做完或卡住时调），status=看现在开没开"
                },
                "reason": {
                    "type": "string",
                    "description": "action=stop 时必填：为什么停（\"全部做完了\" / \"需要你告诉我用哪个分支\"）"
                }
            },
            "required": ["action"]
        })
    }

    /// 与 `Todo` 一样：用 `WorkspaceRead` 这个无条件通过的位。
    ///
    /// 这一条是**能不能停下来**的关键——它没被声明，模型就只能被程序一直推着走。
    fn capability(&self) -> Capability {
        Capability::WorkspaceRead
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        let action = args
            .get("action")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        match action.as_str() {
            "stop" => {
                let reason = args
                    .get("reason")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .unwrap_or("");
                if reason.is_empty() {
                    return ToolOutcome::failed(
                        "action=stop 要给 reason：为什么停（做完 / 卡在哪）。\
                         用户看到的就是这一句，空着等于让他猜。",
                    );
                }
                // 意图记在 `ctx` 上（`Todo` 那套同一个形状）：core 不碰存储，
                // 真正关掉由调用方在收尾时看这一位做。
                if let Some(slot) = ctx.watch_intent {
                    slot.store(true, std::sync::atomic::Ordering::SeqCst);
                }
                ToolOutcome::ok(format!(
                    "已请求停止托管：{reason}。\n\
                     这一轮说完之后不会再自动继续。如果还有事没做完，记得在正文里说清下一步。"
                ))
            }
            "status" => {
                let running = ctx.watch_running;
                if running {
                    ToolOutcome::ok("托管开着：这一轮正常说完之后会自动再给你一条「继续」。")
                } else {
                    ToolOutcome::ok(
                        "托管没开：这一轮说完就结束。要做一件连着好几步的事，\
                         先用 `Todo` 把步骤记下来。",
                    )
                }
            }
            "" => ToolOutcome::failed("action 是必填的：stop / status"),
            other => {
                ToolOutcome::failed(format!("认不出的 action `{other}`：只能是 stop / status"))
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};

    use crate::policy::AssistantPolicy;

    fn run(stop: &AtomicBool, running: bool, args: Value) -> (String, bool) {
        let policy = AssistantPolicy::locked_down();
        let ctx = ToolContext::new(&policy, None).with_watch(Some(stop), running);
        let outcome = WatchTool.invoke(&args, &ctx);
        let text = match outcome {
            ToolOutcome::Ok { text, .. } => text,
            ToolOutcome::Failed { message } => message,
            other => format!("{other:?}"),
        };
        (text, stop.load(Ordering::SeqCst))
    }

    #[test]
    fn stop_records_the_intent_and_echoes_the_reason() {
        let flag = AtomicBool::new(false);
        let (text, stopped) = run(
            &flag,
            true,
            json!({"action": "stop", "reason": "全部做完了"}),
        );
        assert!(stopped, "该记下意图");
        assert!(text.contains("全部做完了"), "{text}");
        assert!(text.contains("不会再自动继续"), "{text}");
    }

    /// 空 reason 要拦住：用户看到的就是那一句，空着等于让他猜。
    #[test]
    fn stop_without_a_reason_is_refused() {
        let flag = AtomicBool::new(false);
        let (text, stopped) = run(&flag, true, json!({"action": "stop"}));
        assert!(!stopped, "没理由就不该记");
        assert!(text.contains("reason"), "{text}");
    }

    #[test]
    fn status_reports_the_current_state() {
        let flag = AtomicBool::new(false);
        let (on, _) = run(&flag, true, json!({"action": "status"}));
        assert!(on.contains("托管开着"), "{on}");
        let (off, _) = run(&flag, false, json!({"action": "status"}));
        assert!(off.contains("托管没开"), "{off}");
    }

    #[test]
    fn unknown_actions_are_named() {
        let flag = AtomicBool::new(false);
        let (text, _) = run(&flag, true, json!({"action": "pause"}));
        assert!(text.contains("pause"), "{text}");
        let (empty, _) = run(&flag, true, json!({}));
        assert!(empty.contains("必填"), "{empty}");
    }
}
