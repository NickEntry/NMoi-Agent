//! `View-Media`（0.15al / D248，D524 改名）：把一份**媒体**拉进这一轮的上下文。
//!
//! 四类：图 / 音频 / 视频 / 文档（PDF）。核心那边早就按 `MediaKind` 分好了类，
//! 这一层只做两件事：认路径、按模型能力决定"登记还是拒绝"。
//!
//! 它不"看图"，也不描述图——看是模型自己的事。它只做一件事：把盘上那张图登记进
//! [`crate::images`] 的清单，于是下一次请求会带上它。所以结果是一句登记回执，
//! 不是图片内容。
//!
//! 为什么不直接把图片塞进工具结果：OpenAI 的 `role: tool` 只收文本，Anthropic 的
//! `tool_result` 能带图、Gemini 的 `functionResponse` 又只认文本——三家不一致。
//! 走"清单 + 请求级附件"这条路，三家都是同一种形状（消息上的图），不用为每家写一套。
//!
//! 边界：
//!
//! - 只认会话自己的附件目录（`sessions/<会话>/images`），不读工作区、不读任意路径。
//! - **模型不收这一类就不登记**（D524）：登记了发不出去，用户会以为模型看过了。
//! - 单张上限 5 MB：Anthropic 的 API 上限，最弱的那家。
//! - 清单满了先丢最旧的，并在结果里点名丢的是哪张——不静默。

use std::path::Path;

use serde_json::{json, Value};

use crate::images::{self, ContextImage, DEFAULT_LIMIT};
use crate::policy::Capability;
use crate::tools::{required_str, Lane, Tool, ToolContext, ToolOutcome};

/// 图片单张上限：Anthropic 的 API 是 5 MB（Gemini 单张更宽，OpenAI 20 MB）。
/// 取最弱的那个——换端点不该因为一张图就 400。
const MAX_IMAGE_BYTES: u64 = 5 * 1024 * 1024;

/// 其余三种（视频 / 音频 / PDF）按文件附件那一档走：16 MB。
/// 5 MB 对一段录音或一页扫描的 PDF 太小，而它们本来就要整份传过去。
const MAX_MEDIA_BYTES: u64 = 16 * 1024 * 1024;

fn max_bytes_for(kind: crate::message::MediaKind) -> u64 {
    match kind {
        crate::message::MediaKind::Image => MAX_IMAGE_BYTES,
        _ => MAX_MEDIA_BYTES,
    }
}

fn kind_label(kind: crate::message::MediaKind) -> &'static str {
    match kind {
        crate::message::MediaKind::Image => "图片",
        crate::message::MediaKind::Video => "视频",
        crate::message::MediaKind::Audio => "音频",
        crate::message::MediaKind::Document => "PDF/文档",
    }
}

pub struct ViewMediaTool;

impl Tool for ViewMediaTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        "View-Media"
    }

    fn description(&self) -> &str {
        concat!(
            "把一份媒体加入**这一轮的上下文**：**同一条回答里的下一次请求**就会带上它——\n",
            "不用等下一句对话，你马上就能看到。\n",
            "path 是这个会话附件目录里的文件名（`/images/xxx.jpg` 或只写 `xxx.jpg`）。\n",
            "它不返回内容——内容给模型看，加进来之后你就能在下一轮里看到它。\n",
            "四类都收：图（jpg / jpeg / png / webp / gif，单张 5 MB）、视频（mp4 / webm / mov）、\n",
            "音频（mp3 / wav / m4a / ogg / flac）、PDF——后三类单份 16 MB。\n",
            "**只有当前模型收这一类才登记得进去**：收不了会直接告诉你，并给出替代做法\n",
            "（音频先转写、视频抽几帧当图）。\n",
            "清单有上限（默认 20 份，新的在前）；满了还能临时多留几份，那几份在下一次思考结束前有效。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "附件目录里的文件名，例如 screenshot.jpg 或 /images/screenshot.jpg"
                }
            },
            "required": ["path"]
        })
    }

    fn capability(&self) -> Capability {
        // 读的是会话自己的附件目录，不是工作区；门控按"能不能读文件"这一档算。
        Capability::WorkspaceRead
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        // 门控最前面：没开读权限就别去碰盘。
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let Some(dir) = ctx.chat_images else {
            return ToolOutcome::failed(
                "这个会话没有附件目录：图得先发进来（聊天页「＋ → 图片」）",
            );
        };
        let Some(session) = ctx.call_session else {
            return ToolOutcome::failed(
                "没有会话上下文：没法登记这张图（这是内部错误，不是你的参数问题）",
            );
        };
        let raw = match required_str(args, "path") {
            Ok(raw) => raw,
            Err(outcome) => return outcome,
        };
        let name = match file_name_of(&raw) {
            Ok(name) => name,
            Err(message) => return ToolOutcome::failed(message),
        };

        let path = dir.join(&name);
        let meta = match std::fs::metadata(&path) {
            Ok(meta) => meta,
            Err(error) => {
                return ToolOutcome::failed(format!(
                    "读不到 `{}`：{error}。先 list_dir 看一眼 /images 里有什么",
                    path.display()
                ))
            }
        };
        if !meta.is_file() {
            return ToolOutcome::failed(format!("`{name}` 不是一个文件"));
        }
        let Some(mime) = mime_of(&name) else {
            return ToolOutcome::failed(format!(
                "`{name}` 不是认得的格式：图收 jpg / jpeg / png / webp / gif，\
                 视频收 mp4 / webm / mov，音频收 mp3 / wav / m4a / ogg / flac，另有 pdf"
            ));
        };
        let kind = crate::message::kind_of_mime(mime);
        let cap = max_bytes_for(kind);
        if meta.len() > cap {
            return ToolOutcome::failed(format!(
                "这份{} {} MB，超过 {} MB 的上限",
                kind_label(kind),
                meta.len() / 1024 / 1024,
                cap / 1024 / 1024
            ));
        }
        // 模型收不收这一类（D524）。收不了就不登记——登记了也发不出去，
        // 而"登记成功"会让模型以为它已经看过了。给它替代做法，别只说"不行"。
        if let Some(media) = ctx.media {
            let (accepts, hint) = match kind {
                crate::message::MediaKind::Image => (media.images, ""),
                crate::message::MediaKind::Audio => (
                    media.audio,
                    "音频：① 先转写成文字（配了 ASR 就走那条）；② 换一个收音频的模型。",
                ),
                crate::message::MediaKind::Video => (
                    media.video,
                    "视频：① 让我抽几帧当图片加进去；② 先转写里面的音轨；\
                     ③ 换 Gemini 那一类收视频的模型。",
                ),
                crate::message::MediaKind::Document => (
                    media.document,
                    "文档：换一个收 PDF 的模型（Anthropic / Responses / Gemini），\
                     或者先用 read_file 读它的文本。",
                ),
            };
            if !accepts {
                return ToolOutcome::failed(format!(
                    "这个模型收不了{}，所以我没有把它加进上下文（加了也发不出去）。\n{hint}",
                    kind_label(kind)
                ));
            }
        }
        let id = name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(&name);

        let limits = ctx.media_limits;
        let limit = limits.for_kind(kind);
        let room = images::room_of(ctx.image_temp_limit);
        let (at, dropped) = images::add(
            session,
            ContextImage {
                id: id.to_string(),
                file: name.clone(),
                mime: mime.to_string(),
                bytes: meta.len(),
                kind,
                duration_ms: None,
            },
            limits,
            room,
        );
        let dropped_ids: Vec<&str> = dropped.iter().map(|image| image.id.as_str()).collect();
        // 计数按**同类**（D526）：界面与回执说的都是"这一类第几份 / 这一类共几份"。
        let count = images::list(session)
            .into_iter()
            .filter(|item| item.kind == kind)
            .count();
        let temporary = images::temporary_count(session, kind, limit);
        let mut value = json!({
            "file": name,
            "attachment": id,
            "in_context": at,
            "limit": limit,
            "count": count,
            "temporary": temporary,
        });
        if !dropped_ids.is_empty() {
            value["dropped"] = json!(dropped_ids);
        }
        // 三种话分开说（D272）：正常放进去了 / 临时多留了一张 / 真挤掉了谁。
        // 合成一句"已加入"会让模型以为那张图会一直在。
        value["note"] = json!(if !dropped_ids.is_empty() {
            format!(
                "已加入上下文（第 {at} 份，清单 {count} 份）；连临时额度也满了，移出了最旧的：{}",
                dropped_ids.join("、")
            )
        } else if temporary > 0 {
            format!(
                "已加入上下文（第 {at} 份，清单 {count} 份，其中 {temporary} 份是**临时**的：\n\
                 正常上限是 {limit} 份，临时额度 {room} 份——临时这几份在**下一次思考结束**时就掉出去。\n\
                 要留结论就现在写进正文或思考，别只留在工具结果里。"
            )
        } else {
            format!(
                "已加入上下文（第 {at}/{limit} 份）。**同一条回答里的下一次请求**就会带上它——\n\
                 你马上就能看到，不用等下一句对话。"
            )
        });
        ToolOutcome::Ok {
            text: value.to_string(),
            truncated: false,
        }
    }
}

/// `/images/a.jpg`、`/chat/images/a.jpg` 与 `a.jpg` 都收；带目录的、带 `..` 的一律拒。
fn file_name_of(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("path 是空的".into());
    }
    // `/images/` 是现在的写法；`/chat/images/` 与 `images/` 留着兼容旧提示词与旧会话。
    let rest = trimmed
        .strip_prefix("/images/")
        .or_else(|| trimmed.strip_prefix("images/"))
        .or_else(|| trimmed.strip_prefix("/chat/images/"))
        .unwrap_or(trimmed);
    if rest.is_empty() || rest.contains('/') || rest.contains('\\') || rest.contains("..") {
        return Err(format!(
            "path 只能是附件目录里的**文件名**（`xxx.jpg` 或 `/images/xxx.jpg`），拿到的是 `{raw}`"
        ));
    }
    Ok(rest.to_string())
}

fn mime_of(name: &str) -> Option<&'static str> {
    let ext = Path::new(name).extension()?.to_str()?.to_ascii_lowercase();
    Some(match ext.as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "mp4" => "video/mp4",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "m4a" => "audio/mp4",
        "ogg" | "opus" => "audio/ogg",
        "flac" => "audio/flac",
        "pdf" => "application/pdf",
        _ => return None,
    })
}

/// 给界面用的一句话：这一轮会带几个非正文附件。
pub fn summary(session: &str) -> String {
    let count = images::list(session).len();
    if count == 0 {
        "这一轮没有其他模态".to_string()
    } else {
        format!("这一轮带 {count} 个其他模态附件")
    }
}

/// 默认上限（给"没配过"的调用方）。
pub const fn default_limit() -> usize {
    DEFAULT_LIMIT
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_bare_file_name_is_accepted() {
        assert_eq!(file_name_of("a.jpg").unwrap(), "a.jpg");
        assert_eq!(file_name_of("/chat/images/a.jpg").unwrap(), "a.jpg");
        assert_eq!(file_name_of("images/a.jpg").unwrap(), "a.jpg");
        assert!(file_name_of("../etc/passwd").is_err());
        assert!(file_name_of("sub/a.jpg").is_err());
        assert!(file_name_of("/etc/passwd").is_err());
        assert!(file_name_of("  ").is_err());
    }

    #[test]
    fn mime_comes_from_the_extension_and_unknown_ones_are_refused() {
        assert_eq!(mime_of("a.JPG"), Some("image/jpeg"));
        assert_eq!(mime_of("a.jpeg"), Some("image/jpeg"));
        assert_eq!(mime_of("a.png"), Some("image/png"));
        assert_eq!(mime_of("a.webp"), Some("image/webp"));
        assert_eq!(mime_of("a.gif"), Some("image/gif"));
        assert_eq!(mime_of("a.heic"), None);
        assert_eq!(mime_of("a"), None);
    }
}
