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
                // 从盘上读进来的：字节在手，按内联发（D552）。
                url: None,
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

/// 一张**不在盘上**的图（MCP 工具返回的 base64）进上下文（D550）。
///
/// 与 `View-Media` 的区别只有"字节从哪来"：那个从 `/images` 里读，这个从内存里拿。
/// 落盘、查上限、查模型收不收、登记、算位次——全部是同一套，所以抽在这里。
///
/// # 为什么必须落盘
///
/// 上下文清单里的 `ContextImage` 只有 `file`（文件名），发请求时按名字去目录里读字节。
/// 不落盘的话那一项在清单里、请求里却是空的——模型看到"第 3 份图"却收不到图。
///
/// # 文件名
///
/// `mcp-<序号>.<ext>`：序号是这一批里的第几张，`ext` 由 mime 推。
/// **不带服务器 id**：名字里出现 `winmcp` 这类字样会把"谁给的"变成一条侧信道，
/// 而模型不需要知道（它刚调完那个工具，自己记得）。
pub fn adopt(spec: Adopt<'_>) -> Result<Adopted, String> {
    let Adopt {
        session,
        dir,
        mime,
        bytes,
        index,
        batch,
        limits,
        room,
        media,
    } = spec;
    let kind = crate::message::kind_of_mime(mime);
    // 这一层只收图片：别的类型从 MCP 回来时是 `audio` / `resource` 块，
    // 形状与判据都不一样，等真需要了再各自接。
    if kind != crate::message::MediaKind::Image {
        return Err(format!("`{mime}` 不是图片"));
    }
    let cap = max_bytes_for(kind);
    if bytes.len() as u64 > cap {
        return Err(format!(
            "这张图 {} MB，超过 {} MB 的上限（先在服务端压一下，或者换更小的尺寸）",
            bytes.len() / 1024 / 1024,
            cap / 1024 / 1024
        ));
    }
    // 模型收不收这一类（D524）：收不了就不登记——登记了也发不出去，
    // 而"登记成功"会让模型以为它已经看过了。
    if let Some(media) = media {
        if !media.images {
            return Err(
                "这个模型收不了图片，所以我没有把它加进上下文（加了也发不出去）。\
                 ① 换一个收图的模型；② 让它把图里的内容用文字写出来"
                    .to_string(),
            );
        }
    }
    std::fs::create_dir_all(dir).map_err(|error| format!("建不了目录：{error}"))?;
    let ext = match mime {
        "image/jpeg" => "jpg",
        "image/webp" => "webp",
        "image/gif" => "gif",
        _ => "png",
    };
    // 文件名 = `mcp-<批次>-<序号>.<ext>`。
    //
    // **必须带批次**：只写序号的话，同一会话第二次调用 MCP 工具会生成
    // 又一个 `mcp-1.png`，把上一轮那张覆盖掉——而清单里两条都指着同一个文件名，
    // 于是"第 1 张"与"第 4 张"在请求里变成了同一张图。这个错在回执里看不出来。
    //
    // 批次取**毫秒时间戳的低 8 位十六进制**：同一毫秒内不会连调两次 MCP 工具
    // （每次都要一次网络往返），而 8 位够短，文件名不至于难读。
    let file = format!("mcp-{batch:08x}-{index}.{ext}");
    std::fs::write(dir.join(&file), bytes).map_err(|error| format!("写不进盘：{error}"))?;

    let id = file.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(&file);
    let limit = limits.for_kind(kind);
    let (at, dropped) = images::add(
        session,
        ContextImage {
            id: id.to_string(),
            file: file.clone(),
            mime: mime.to_string(),
            bytes: bytes.len() as u64,
            kind,
            duration_ms: None,
            // MCP 落盘那一份：字节已经写进盘了，按内联发（D552）。
            url: None,
        },
        limits,
        room,
    );
    let count = images::list(session)
        .into_iter()
        .filter(|item| item.kind == kind)
        .count();
    Ok(Adopted {
        file,
        at,
        limit,
        count,
        temporary: images::temporary_count(session, kind, limit),
        dropped: dropped.into_iter().map(|image| image.id).collect(),
    })
}

/// [`adopt_link`] 的入参（D552）：只给地址，不带字节。
///
/// 与 [`Adopt`] 分开而不是"让 `bytes` 可空"：两条路要做的事本来就不一样——
/// 一条写盘，一条不写盘。合成一个结构体会让每个读它的人都要先判"这一份到底有没有字节"。
pub struct AdoptLink<'a> {
    pub session: &'a str,
    pub mime: &'a str,
    pub url: &'a str,
    pub index: usize,
    pub batch: u32,
    pub limits: images::MediaLimits,
    pub room: usize,
    pub media: Option<&'a crate::provider::ProviderCapabilities>,
}

/// 把一个**远程图片链接**登记进上下文（D552）。不下载、不落盘。
///
/// 只有用户开了 `remote_images` 才会走到这里（判据在 MCP 适配器那一侧）——
/// 这个函数本身不再判一次：同一个判据写两处，迟早一边说开、一边说关。
///
/// 文件名仍然是 `mcp-<批次>-<序号>`：清单里每一项都要有个名字，而链接那一份
/// 没有扩展名可推（mime 里可能写着 `image/png`，但地址末尾不一定有 `.png`）。
/// 文件名不带扩展名时，`attach_context_images` 会走 `url` 那一支而不是读盘。
pub fn adopt_link(spec: AdoptLink<'_>) -> Result<Adopted, String> {
    let AdoptLink {
        session,
        mime,
        url,
        index,
        batch,
        limits,
        room,
        media,
    } = spec;
    if !url.starts_with("http://") && !url.starts_with("https://") {
        return Err(format!(
            "这一份的地址不是 http(s)（`{url}`）：只有这两种能交给上游"
        ));
    }
    // 模型收不收图：收不了就不登记，理由与内联那一支完全相同（D524）。
    if let Some(media) = media {
        if !media.images {
            return Err(
                "这个模型收不了图片，所以我没有把它加进上下文（加了也发不出去）。\
                 ① 换一个收图的模型；② 让它把图里的内容用文字写出来"
                    .to_string(),
            );
        }
    }
    let kind = crate::message::MediaKind::Image;
    // 名字里带 `link`：清单里一眼看得出"这一份的字节不在这台机器上"。
    let file = format!("mcp-{batch:08x}-{index}-link");
    let limit = limits.for_kind(kind);
    let (at, dropped) = images::add(
        session,
        ContextImage {
            id: file.clone(),
            file: file.clone(),
            mime: mime.to_string(),
            // 字节数不知道：上游那边才拿得到。报 0 而不是猜一个数——
            // 猜出来的数会进 token 估算，而估算错了比不估更麻烦。
            bytes: 0,
            kind,
            duration_ms: None,
            url: Some(url.to_string()),
        },
        limits,
        room,
    );
    let count = images::list(session)
        .into_iter()
        .filter(|item| item.kind == kind)
        .count();
    Ok(Adopted {
        file,
        at,
        limit,
        count,
        temporary: images::temporary_count(session, kind, limit),
        dropped: dropped.into_iter().map(|image| image.id).collect(),
    })
}

/// [`adopt`] 的入参。收成一个结构体是因为它有八项——
/// clippy 的 `too_many_arguments`（7 项起）在 CI 上是阻塞的，而拆成两半更难读。
pub struct Adopt<'a> {
    pub session: &'a str,
    pub dir: &'a std::path::Path,
    pub mime: &'a str,
    pub bytes: &'a [u8],
    /// 这一批里的第几张（1 起）。只用来拼文件名。
    pub index: usize,
    /// 这一批的批次号。**同一个会话里每次调用都要换一个**，否则会覆盖上一轮的图。
    /// 调用方（MCP 适配器）取当时的时间戳。
    pub batch: u32,
    pub limits: images::MediaLimits,
    /// 临时多留的额度（D272）。
    pub room: usize,
    /// 这个模型收不收图。`None` = 不知道（按收处理）。
    pub media: Option<&'a crate::provider::ProviderCapabilities>,
}

/// [`adopt`] 的结果。界面与工具回执都读它。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Adopted {
    pub file: String,
    /// 同类里的第几份（1 起）。
    pub at: usize,
    pub limit: usize,
    /// 同类共几份。
    pub count: usize,
    /// 其中几份是临时的（超出正常上限那几张）。
    pub temporary: usize,
    /// 被挤掉的（连临时额度也满了）。
    pub dropped: Vec<String>,
}

impl Adopted {
    /// 回执那一句。三种情况分开说——合成一句"已加入"会让模型以为那张图会一直在。
    pub fn note(&self) -> String {
        if !self.dropped.is_empty() {
            format!(
                "已加入上下文（第 {} 份，清单 {} 份）；连临时额度也满了，移出了最旧的：{}",
                self.at,
                self.count,
                self.dropped.join("、")
            )
        } else if self.temporary > 0 {
            format!(
                "已加入上下文（第 {} 份，清单 {} 份，其中 {} 份是**临时**的：\n\
                 正常上限是 {} 份——临时这几份在**下一次思考结束**时就掉出去。\n\
                 要留结论就现在写进正文，别只留在工具结果里。",
                self.at, self.count, self.temporary, self.limit
            )
        } else {
            format!(
                "已加入上下文（第 {}/{} 份）。**同一条回答里的下一次请求**就会带上它——\
                 你马上就能看到，不用等下一句对话。",
                self.at, self.limit
            )
        }
    }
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

#[cfg(test)]
mod adopt_tests {
    use super::*;
    use crate::provider::ProviderCapabilities;

    const PNG: &[u8] = &[
        0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f,
        0x15, 0xc4, 0x89, 0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63, 0x00,
        0x01, 0x00, 0x00, 0x05, 0x00, 0x01, 0x0d, 0x0a, 0x2d, 0xb4, 0x00, 0x00, 0x00, 0x00, 0x49,
        0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
    ];

    fn media(images: bool) -> ProviderCapabilities {
        // `ProviderCapabilities` 没有 `Default`（每一项都要显式表态），
        // 从 `openai_like()` 起手再改那一格。
        ProviderCapabilities {
            images,
            ..ProviderCapabilities::openai_like()
        }
    }

    #[test]
    fn a_mcp_image_lands_on_disk_and_in_the_list() {
        let dir = tempfile::tempdir().expect("临时目录");
        let session = "adopt-basic";
        crate::images::clear(session);
        let adopted = adopt(Adopt {
            session,
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(true)),
        })
        .expect("该成");
        assert_eq!(adopted.file, "mcp-00000001-1.png");
        assert_eq!(adopted.at, 1);
        // 落盘：清单里只有文件名，发请求时按名字去目录里读字节。
        let on_disk = std::fs::read(dir.path().join("mcp-00000001-1.png")).expect("盘上该有");
        assert_eq!(on_disk, PNG);
        // 清单里也有。
        let listed = crate::images::list(session);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].file, "mcp-00000001-1.png");
        assert_eq!(listed[0].mime, "image/png");
        crate::images::clear(session);
    }

    #[test]
    fn a_model_that_cannot_take_images_is_told_so() {
        // 登记了也发不出去，而"登记成功"会让模型以为它已经看过了。
        let dir = tempfile::tempdir().expect("临时目录");
        let error = adopt(Adopt {
            session: "adopt-no-image",
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(false)),
        })
        .expect_err("该拒");
        assert!(error.contains("收不了图片"), "{error}");
        assert!(crate::images::list("adopt-no-image").is_empty());
    }

    #[test]
    fn an_oversized_image_is_refused_with_the_numbers() {
        // 5 MB 是 Anthropic 的单张上限，取最弱的那家。
        let dir = tempfile::tempdir().expect("临时目录");
        let big = vec![0u8; (MAX_IMAGE_BYTES + 1) as usize];
        let error = adopt(Adopt {
            session: "adopt-big",
            dir: dir.path(),
            mime: "image/png",
            bytes: &big,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(true)),
        })
        .expect_err("该拒");
        assert!(error.contains("超过"), "{error}");
        assert!(error.contains("5 MB"), "{error}");
    }

    #[test]
    fn a_non_image_mime_is_refused() {
        let dir = tempfile::tempdir().expect("临时目录");
        let error = adopt(Adopt {
            session: "adopt-audio",
            dir: dir.path(),
            mime: "audio/wav",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(true)),
        })
        .expect_err("该拒");
        assert!(error.contains("不是图片"), "{error}");
    }

    #[test]
    fn the_file_name_carries_no_server_identity() {
        // 名字里出现 `winmcp` 这类字样会把"谁给的"变成一条侧信道。
        let dir = tempfile::tempdir().expect("临时目录");
        crate::images::clear("adopt-name");
        let adopted = adopt(Adopt {
            session: "adopt-name",
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 2,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(true)),
        })
        .expect("该成");
        assert_eq!(adopted.file, "mcp-00000001-2.png");
        assert!(!adopted.file.contains("winmcp"), "{}", adopted.file);
        crate::images::clear("adopt-name");
    }

    #[test]
    fn the_note_says_where_it_landed() {
        let dir = tempfile::tempdir().expect("临时目录");
        crate::images::clear("adopt-note");
        let adopted = adopt(Adopt {
            session: "adopt-note",
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&media(true)),
        })
        .expect("该成");
        let note = adopted.note();
        assert!(note.contains("已加入上下文"), "{note}");
        assert!(note.contains("下一次请求"), "{note}");
        crate::images::clear("adopt-note");
    }
}

#[cfg(test)]
mod multi_batch_tests {
    use super::*;
    use crate::provider::ProviderCapabilities;

    const PNG: &[u8] = &[
        0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f,
        0x15, 0xc4, 0x89, 0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63, 0x00,
        0x01, 0x00, 0x00, 0x05, 0x00, 0x01, 0x0d, 0x0a, 0x2d, 0xb4, 0x00, 0x00, 0x00, 0x00, 0x49,
        0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
    ];

    fn media() -> ProviderCapabilities {
        ProviderCapabilities {
            images: true,
            ..ProviderCapabilities::openai_like()
        }
    }

    /// 一次调用里给几张图：**每张都要独立落盘、独立登记**（D551）。
    ///
    /// WinMCP 的 `screenshot` 就是一次返回两张（主图 + 光标放大图）。
    #[test]
    fn several_images_from_one_call_all_land() {
        let dir = tempfile::tempdir().expect("临时目录");
        let session = "multi-one-call";
        crate::images::clear(session);
        let caps = media();
        for index in 1..=3 {
            let adopted = adopt(Adopt {
                session,
                dir: dir.path(),
                mime: "image/png",
                bytes: PNG,
                index,
                batch: 0xAAAA_AAAA,
                limits: crate::images::MediaLimits::default(),
                room: 0,
                media: Some(&caps),
            })
            .expect("该成");
            assert_eq!(adopted.file, format!("mcp-aaaaaaaa-{index}.png"));
        }
        let listed = crate::images::list(session);
        assert_eq!(listed.len(), 3, "三张都要在清单里");
        // 三份不同的文件，不是同一个名字。
        let mut names: Vec<&str> = listed.iter().map(|row| row.file.as_str()).collect();
        names.sort_unstable();
        names.dedup();
        assert_eq!(names.len(), 3, "文件名不能重复：{names:?}");
        crate::images::clear(session);
    }

    /// **两次调用不能互相覆盖**：第二轮的 `mcp-…-1` 不能盖掉第一轮那张。
    ///
    /// 只按序号命名的话会盖——而清单里两条都指着同一个文件名，
    /// 于是"第 1 张"和"第 4 张"在请求里变成同一张图。这个错回执里看不出来。
    #[test]
    fn a_second_call_does_not_overwrite_the_first() {
        let dir = tempfile::tempdir().expect("临时目录");
        let session = "multi-two-calls";
        crate::images::clear(session);
        let caps = media();
        let first = adopt(Adopt {
            session,
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0001,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&caps),
        })
        .expect("该成");
        let second = adopt(Adopt {
            session,
            dir: dir.path(),
            mime: "image/png",
            bytes: PNG,
            index: 1,
            batch: 0x0000_0002,
            limits: crate::images::MediaLimits::default(),
            room: 0,
            media: Some(&caps),
        })
        .expect("该成");
        assert_ne!(first.file, second.file, "两次调用要落到不同文件");
        assert!(dir.path().join(&first.file).is_file(), "第一张还在");
        assert!(dir.path().join(&second.file).is_file(), "第二张也在");
        assert_eq!(crate::images::list(session).len(), 2);
        crate::images::clear(session);
    }
}
