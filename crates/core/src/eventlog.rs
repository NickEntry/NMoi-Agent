//! 上下文与请求两条日志通道（审查第 7 条）。
//!
//! # 为什么要有这一层
//!
//! 设置页上那两个开关（`LogKind.Context` / `LogKind.Request`）承诺了
//! "组装过程：注入了哪些块、各来源 token、压缩轮次与分界线位置"和
//! "HTTP：URL、状态码、耗时、重试；header 脱敏"。而这两个通道**从来没有调用点**——
//! 用户打开开关，对应文件永远是空的。承诺与实现不一致，比没有这个开关更糟。
//!
//! # 为什么是线程局部
//!
//! 与 [`crate::progress`] 同一个理由：`turn_run` 是一次阻塞调用，一次调用 = 一个线程。
//! "这一层现在在给谁记日志"用线程局部表达是准确的，而加参数要动 `run_session_turn`
//! 那一串调用点。
//!
//! # 脱敏
//!
//! **调用点负责脱敏，这一层不碰内容**。这里只做三件事：装钩子、分通道、兜住 panic。
//! 之所以把脱敏放在调用点：那一处才知道"这一段里哪个是凭据"（比如 HTTP 头里的
//! `Authorization`），在这一层按模式猜，猜漏了就是把凭据写进文件。
//!
//! 没装钩子时 [`context`] / [`request`] 都是空操作——测试与"还没接的地方"不用改一行。

use std::cell::RefCell;
use std::rc::Rc;

/// 两条通道。与 Kotlin 侧的 `LogKind` 一一对应（`Context` / `Request`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Channel {
    /// 组装过程：注入了哪些块、各来源 token、压缩轮次、分界线位置。
    Context,
    /// HTTP：方法、URL、状态码、耗时、重试。**header 与 body 由调用点脱敏**。
    Request,
}

impl Channel {
    /// wire 上的名字。Kotlin 侧按这个字符串分通道，改了要两边一起改。
    pub fn as_str(self) -> &'static str {
        match self {
            Channel::Context => "context",
            Channel::Request => "request",
        }
    }
}

/// 回调：`(通道, 标签, 正文)`。
///
/// `tag` 是给人看的短标签（`Context` / `Http` / `Compress`），与 Kotlin 的
/// `NLog.context(tag, message)` 第一个参数对上。
pub type Sink = Rc<dyn Fn(Channel, &str, &str)>;

thread_local! {
    static SINK: RefCell<Option<Sink>> = const { RefCell::new(None) };
}

/// 在这个作用域里装一个日志钩子；**离开作用域自动还原**（panic 也还原）。
///
/// 不叠层：scope 里再 scope 会临时替换，退出时恢复外层那个——
/// 嵌套多半意味着"两个调用同时想往一个线程里记日志"，那本来就不该发生。
pub fn scope<R>(sink: Sink, body: impl FnOnce() -> R) -> R {
    struct Restore(Option<Sink>);
    impl Drop for Restore {
        fn drop(&mut self) {
            let previous = self.0.take();
            SINK.with(|slot| *slot.borrow_mut() = previous);
        }
    }

    let previous = SINK.with(|slot| slot.replace(Some(sink)));
    let _guard = Restore(previous);
    body()
}

fn emit(channel: Channel, tag: &str, message: &str) {
    SINK.with(|slot| {
        let borrowed = slot.borrow();
        if let Some(sink) = borrowed.as_ref() {
            // 回调是平台侧写的，panic 不能穿回 core（FFI 边界那套 catch_unwind
            // 只管边界，管不了这里）。吞掉并继续：日志写不进去不该让一轮请求失败。
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                sink(channel, tag, message)
            }));
        }
    });
}

/// 记一条上下文事件（组装、token、压缩）。没装钩子就是空操作。
pub fn context(tag: &str, message: &str) {
    emit(Channel::Context, tag, message);
}

/// 记一条请求事件（HTTP）。没装钩子就是空操作。
///
/// **调用方必须已经把 header 与 body 脱敏**——这一层不做这件事。
pub fn request(tag: &str, message: &str) {
    emit(Channel::Request, tag, message);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    #[test]
    fn a_sink_receives_both_channels() {
        let seen: Rc<RefCell<Vec<(Channel, String, String)>>> = Rc::new(RefCell::new(Vec::new()));
        let recorder = Rc::clone(&seen);
        scope(
            Rc::new(move |channel, tag, message| {
                recorder
                    .borrow_mut()
                    .push((channel, tag.to_string(), message.to_string()));
            }),
            || {
                context("Assemble", "注入了 3 个块");
                request("Http", "POST https://example.test/v1 200 120ms");
            },
        );
        let got = seen.borrow();
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].0, Channel::Context);
        assert_eq!(got[0].1, "Assemble");
        assert_eq!(got[1].0, Channel::Request);
    }

    #[test]
    fn without_a_sink_it_is_a_no_op() {
        // 没装钩子时不该 panic，也不该有副作用——测试与"还没接的地方"靠这一条。
        context("Assemble", "谁也不会收到");
        request("Http", "谁也不会收到");
    }

    #[test]
    fn the_sink_is_restored_after_the_scope() {
        let count = Rc::new(RefCell::new(0usize));
        {
            let inner = Rc::clone(&count);
            scope(
                Rc::new(move |_, _, _| *inner.borrow_mut() += 1),
                || context("Assemble", "在里面"),
            );
        }
        // 出了作用域：再记一条不该进那个回调。
        context("Assemble", "在外面");
        assert_eq!(*count.borrow(), 1, "出了作用域还往里写");
    }

    #[test]
    fn a_panicking_sink_does_not_escape() {
        // 平台侧的回调写崩了不能把一轮请求带下去。
        scope(
            Rc::new(|_, _, _| panic!("回调里崩了")),
            || context("Assemble", "这条会把回调弄崩"),
        );
        // 走到这里就说明没穿出来。
    }

    #[test]
    fn channel_names_match_the_kotlin_side() {
        // Kotlin 的 `LogKind` 按这两个字符串分通道，改名要两边一起改。
        assert_eq!(Channel::Context.as_str(), "context");
        assert_eq!(Channel::Request.as_str(), "request");
    }
}
