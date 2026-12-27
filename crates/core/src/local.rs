//! 本地推理的**预留扩展位**（D634）。
//!
//! 用户 2026-12-28 定：本地推理先搁置，接口留好，暂时不跑。
//! 这一份只定形状——与 `speech.rs` 的「预留扩展位」同一个做法：让之后的运行时实现
//! 从一开始就有位置可挂，而不是等实现时再改接口。
//!
//! # 形状为什么长这样
//!
//! - **一个 trait [`LocalEngine`]**：实现放平台侧（Android 上是一个 native 库 +
//!   JNI 桥）。core 不引运行时，也不决定用 llama.cpp 还是 onnxruntime——那件事
//!   还没定（`notes/todo.md` §三 第 6 条）。
//! - **[`LocalModel`] 带 `path`**：本地模型是一个文件（或一个目录），没有端点、
//!   没有 API Key。这是它与 `ProviderKind` 那四家的根本差别，所以在类型上就分开。
//! - **`generate` 收 [`Cancellation`] 与增量回调**：与 `agent::run_turn` 同一套取消
//!   语义（D58）。本地生成慢，不能等它跑完才看得到字。
//! - **[`LocalError::NotAvailable`]** 是默认的那一条：这一版没有后端，任何调用方
//!   拿到的都该是"本地推理还没接"，而不是一个假装在跑的空回复。

use serde::{Deserialize, Serialize};

use crate::agent::Cancellation;

/// 一个本地模型。没有端点、没有密钥——只有盘上的那一份。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocalModel {
    pub id: String,
    /// 模型文件的绝对路径。目录 = 分片模型，由实现侧决定怎么读。
    pub path: String,
    /// 上下文窗口（token）。`None` = 由实现侧按模型元数据读。
    pub context_window: Option<u32>,
}

/// 一条消息。角色用 wire 词（`system` / `user` / `assistant`），与库里的 `role` 同一套。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocalMessage {
    pub role: String,
    pub content: String,
}

/// 一次本地生成。
///
/// 提示词模板、BOS/EOS、量化格式**都留在实现侧**：那些东西跟着运行时走，
/// core 抄一份只会过期。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LocalRequest {
    pub model: LocalModel,
    pub messages: Vec<LocalMessage>,
    pub max_tokens: Option<u32>,
    pub temperature: Option<f32>,
    /// 要不要出思考段（支持的后端才给）。
    pub reasoning: bool,
}

/// 生成过程中的一段增量。正文与思考分开——与云端那四家同一套记账。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LocalDelta {
    Text(String),
    Reasoning(String),
}

/// 一次生成的结果。`text` 与 `reasoning` 分开，用量也各自记。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LocalReply {
    pub text: String,
    pub reasoning: String,
    pub tokens_in: u64,
    pub tokens_out: u64,
}

#[derive(Debug, thiserror::Error)]
pub enum LocalError {
    /// 这一版没有本地运行时（默认就是这一条）。
    #[error("本地推理还没接：这一版不带运行时")]
    NotAvailable,
    #[error("模型文件不在：{0}")]
    ModelMissing(String),
    #[error("内存不够：{0}")]
    OutOfMemory(String),
    #[error("已取消")]
    Cancelled,
    #[error("本地后端报错：{0}")]
    Backend(String),
}

/// 本地推理引擎。实现放平台侧（native 库 + JNI 桥）。
///
/// `generate` 是**阻塞**的：调用方自己在 IO 线程上调。每出一段就调一次 `on_delta`；
/// 返回时 `LocalReply` 里的正文/思考是**整份**（与增量的最后一份对得上）。
pub trait LocalEngine: Send + Sync {
    fn name(&self) -> &str;
    fn models(&self) -> Vec<LocalModel>;
    fn generate(
        &self,
        request: &LocalRequest,
        cancel: &dyn Cancellation,
        on_delta: &mut dyn FnMut(LocalDelta),
    ) -> Result<LocalReply, LocalError>;
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Flag(std::sync::atomic::AtomicBool);

    impl Cancellation for Flag {
        fn is_cancelled(&self) -> bool {
            self.0.load(std::sync::atomic::Ordering::SeqCst)
        }
    }

    /// 一个假后端：把最后一条用户消息原样回出来，并且逐字吐增量。
    struct Echo;

    impl LocalEngine for Echo {
        fn name(&self) -> &str {
            "echo"
        }

        fn models(&self) -> Vec<LocalModel> {
            vec![LocalModel {
                id: "echo-1".into(),
                path: "/models/echo.gguf".into(),
                context_window: Some(4096),
            }]
        }

        fn generate(
            &self,
            request: &LocalRequest,
            cancel: &dyn Cancellation,
            on_delta: &mut dyn FnMut(LocalDelta),
        ) -> Result<LocalReply, LocalError> {
            if cancel.is_cancelled() {
                return Err(LocalError::Cancelled);
            }
            let text = request
                .messages
                .last()
                .map(|message| message.content.clone())
                .unwrap_or_default();
            for piece in text.chars() {
                on_delta(LocalDelta::Text(piece.to_string()));
            }
            Ok(LocalReply {
                text,
                reasoning: String::new(),
                tokens_in: 3,
                tokens_out: 2,
            })
        }
    }

    #[test]
    fn not_available_is_the_default_error() {
        let error = LocalError::NotAvailable;
        assert!(error.to_string().contains("本地推理还没接"));
    }

    #[test]
    fn trait_shape_is_usable() {
        let engine = Echo;
        assert_eq!(engine.name(), "echo");
        assert_eq!(engine.models()[0].context_window, Some(4096));

        let mut deltas = Vec::new();
        let reply = engine
            .generate(
                &LocalRequest {
                    model: engine.models()[0].clone(),
                    messages: vec![LocalMessage {
                        role: "user".into(),
                        content: "你好".into(),
                    }],
                    max_tokens: Some(64),
                    temperature: None,
                    reasoning: false,
                },
                &crate::agent::NeverCancel,
                &mut |delta| {
                    if let LocalDelta::Text(text) = delta {
                        deltas.push(text);
                    }
                },
            )
            .unwrap();
        assert_eq!(reply.text, "你好");
        assert_eq!(deltas.concat(), "你好");
    }

    #[test]
    fn cancellation_reaches_the_engine() {
        let engine = Echo;
        let flag = Flag(std::sync::atomic::AtomicBool::new(true));
        let error = engine
            .generate(
                &LocalRequest {
                    model: engine.models()[0].clone(),
                    messages: Vec::new(),
                    max_tokens: None,
                    temperature: None,
                    reasoning: false,
                },
                &flag,
                &mut |_| {},
            )
            .unwrap_err();
        assert!(matches!(error, LocalError::Cancelled));
    }
}
