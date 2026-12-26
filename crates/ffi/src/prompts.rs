//! 提示词登记表的 C ABI（D514）。
//!
//! 只有一条函数：把"有哪些提示词、哪个有正文、哪个还只是计划"交回界面。
//!
//! # 为什么由 core 给，而不是在 Kotlin 里抄一份
//!
//! 那段脚手架的正文**只能有一份**：抄到 Kotlin 之后，"界面上显示的默认值"与
//! "core 真正用的默认值"迟早分叉，而分叉之后用户看到的是"我什么都没改，但摘要变了"。
//! 所以编辑页也从这里取默认正文——改 core 那一份，界面跟着变。

use std::ffi::c_char;

use serde_json::json;

use crate::json::run_json;

/// 提示词清单。
///
/// 出参 `{"slots":[{"id","label","body","variables":[…]}],"planned":["compress.single",…]}`。
///
/// `slots` 是**真的存在**的（能编辑、改了会生效）；`planned` 是界面上列着、
/// 代码里还没有的那几条——界面据此写成"还没实现"，而不是摆成可编辑的假开关。
#[no_mangle]
pub extern "C" fn nmoi_prompts_json() -> *mut c_char {
    run_json(|| {
        let slots: Vec<_> = nmoi_core::prompts::KNOWN
            .iter()
            .map(|slot| {
                json!({
                    "id": slot.id,
                    "label": slot.label,
                    "body": slot.body,
                    "variables": slot.variables,
                })
            })
            .collect();
        Ok(json!({
            "slots": slots,
            "planned": nmoi_core::prompts::PLANNED,
        }))
    })
}
