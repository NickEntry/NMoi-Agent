//! 图片进上下文之前的**尺寸处理**（D550）。
//!
//! # 为什么需要这一层
//!
//! MCP 工具（WinMCP 那种截图工具）返回的是**原始 PNG**：一张 2560×1440 的截图
//! 好几 MB，base64 之后进请求体既费 token 又可能被端点按大小拒掉。
//! 而用户在设置里已经定过一套规矩（长边 / 短边 / 质量），聊天里发图走的就是它。
//!
//! 所以 MCP 的图也该走同一套——**同一件事只有一个判据**。
//!
//! # 为什么钩子而不是在 core 里压
//!
//! 解码 PNG / JPEG 要一个图像库（`image` crate 几 MB），而平台侧本来就有
//! `BitmapFactory` + `Bitmap.compress`（`ImageCompress.kt` 一直在用）。
//! core 不引第二个解码器，改由调用方在**落盘之前**把字节换掉。
//!
//! 钩子形状与 [`crate::progress`] 同一套：线程局部，装作用域自动还原，
//! 没装的时候是空操作——测试与桌面端不用改一行。
//!
//! # 判据归谁
//!
//! **尺寸与质量由平台侧决定**（它读用户的设置），这一层只负责"把字节递过去、
//! 拿回来"。所以这里不认识 `ImageLimits`，也不该认识。

use std::cell::RefCell;
use std::rc::Rc;

/// 一次压缩：给 `(mime, 原始字节)`，拿回 `(mime, 处理后的字节)`。
///
/// 返回 `None` = 这一次不动它（平台侧没装、解码失败、或者压完反而更大）。
/// **调用方必须接受 `None`**：那一张图照原样进上下文，而不是丢掉。
///
/// 为什么允许"压完更大就退回原图"：小图重编码常见这个结果，
/// 而多编一次只掉质量。`ImageCompress.apply` 里已经有这条判断，这里不重复。
pub type Shrink = Rc<dyn Fn(&str, &[u8]) -> Option<(String, Vec<u8>)>>;

thread_local! {
    static SHRINK: RefCell<Option<Shrink>> = const { RefCell::new(None) };
}

/// 装上钩子跑一段，结束自动还原。
///
/// 与 `progress::scope` 同一个理由用线程局部：`turn_run` 是一次阻塞调用，
/// 一次调用一个线程；而加参数要动 `run_session_turn` 的一串调用点。
pub fn scope<T>(shrink: Shrink, body: impl FnOnce() -> T) -> T {
    let previous = SHRINK.with(|slot| slot.borrow_mut().replace(shrink));
    let out = body();
    SHRINK.with(|slot| *slot.borrow_mut() = previous);
    out
}

/// 过一遍钩子。没装就是原样返回。
///
/// **一次调用只问一次**：钩子内部可能解码整张图（几十毫秒），
/// 而调用点（MCP 适配器）对每张图只该付一次这个代价。
pub fn apply(mime: &str, bytes: &[u8]) -> Option<(String, Vec<u8>)> {
    SHRINK.with(|slot| {
        let borrowed = slot.borrow();
        let shrink = borrowed.as_ref()?;
        shrink(mime, bytes)
    })
}

/// 现在装没装钩子。调用方据此决定要不要说"这张图没按设置压过"。
pub fn installed() -> bool {
    SHRINK.with(|slot| slot.borrow().is_some())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn without_a_hook_nothing_changes() {
        // 桌面端与单测都没装钩子：`apply` 返回 `None`，调用方照原样用。
        assert_eq!(apply("image/png", b"x"), None);
        assert!(!installed());
    }

    #[test]
    fn a_hook_can_rewrite_the_bytes() {
        let hook: Shrink =
            Rc::new(|mime, bytes| Some((mime.to_string(), bytes.iter().rev().copied().collect())));
        let out = scope(hook, || apply("image/png", b"abc"));
        assert_eq!(out, Some(("image/png".to_string(), b"cba".to_vec())));
    }

    #[test]
    fn the_hook_is_restored_after_the_scope() {
        // 作用域结束之后必须回到"没装"——否则同一个线程上后面那一轮
        // 会拿着上一轮的钩子去压图，而那一轮的设置可能已经改了。
        let hook: Shrink = Rc::new(|mime, bytes| Some((mime.to_string(), bytes.to_vec())));
        let _ = scope(hook, || apply("image/png", b"a"));
        assert!(!installed());
        assert_eq!(apply("image/png", b"a"), None);
    }

    #[test]
    fn a_hook_that_declines_is_not_an_error() {
        // 平台侧解码失败、或者压完更大——两种都返回 `None`，那一张照原样进上下文。
        let hook: Shrink = Rc::new(|_, _| None);
        assert_eq!(scope(hook, || apply("image/png", b"a")), None);
    }

    #[test]
    fn a_hook_can_change_the_mime() {
        // PNG 转成 JPEG 是正常的：`ImageCompress` 对不带透明的图会这么干。
        let hook: Shrink = Rc::new(|_, bytes| Some(("image/jpeg".to_string(), bytes.to_vec())));
        let out = scope(hook, || apply("image/png", b"a"));
        assert_eq!(out.expect("有").0, "image/jpeg");
    }
}
