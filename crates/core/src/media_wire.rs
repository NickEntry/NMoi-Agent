//! 媒体块怎么进请求体（D524 第 2 步）：四个端口各一套形状，收不了的**明确报错并点名**。
//!
//! 为什么单独一个文件：`runtime.rs` 已经两千多行，而这一层是**纯函数**——
//! 给一份 `ImagePart` 和一个端口，回一个 JSON 块或者一句错。纯函数能单测，
//! 而"请求体里那一段到底长什么样"正是这一层最容易写错、也最难在真机上定位的地方
//! （错了的表现是上游 400，原因含糊）。
//!
//! 四个端口的形状（见 `notes/modality.md` §7 那张表）：
//!
//! | 端口 | 图 | 音频 | 视频 | 文档 |
//! |---|---|---|---|---|
//! | OpenAI 兼容 | `image_url` | `input_audio`（仅 audio 系模型） | 不收 | `file` |
//! | Responses | `input_image` | `input_audio` | 不收 | `input_file` |
//! | Anthropic | `image` | 不收 | 不收 | `document` |
//! | Gemini | `inline_data` 四类全收 | | | |
//!
//! 两条规矩：
//!
//! 1. **不收就说清是哪一类**，并给出替代做法（音频先转写 / 视频抽帧）。
//!    静默丢掉那一份，模型会答得像没看见过，用户以为它没看懂。
//! 2. **能力位挡在前面**：模型自己声明不收这一类时，`View-Media` 那一步就已经拒了
//!    （D524 第 1 步）。这里是第二道闸——端口本身的形状不支持，与模型能力无关。
//!    OpenAI 兼容端口收不了视频，哪怕某个模型号称收，这条路上也发不出去。

use serde_json::{json, Value};

use crate::message::{ImagePart, MediaKind};
use crate::provider::ProviderKind;

/// 一类的名字，用在报错里。
pub fn kind_label(kind: MediaKind) -> &'static str {
    match kind {
        MediaKind::Image => "图片",
        MediaKind::Video => "视频",
        MediaKind::Audio => "音频",
        MediaKind::Document => "文档",
    }
}

/// 这一份的替代做法。报错只说"不行"等于把人晾在原地。
pub fn alternative(kind: MediaKind) -> &'static str {
    match kind {
        MediaKind::Image => "",
        MediaKind::Video => "要它的内容：① 抽几帧当图片发；② 先转写里面的音轨；③ 换 Gemini 那一类收视频的模型。",
        MediaKind::Audio => "要它的内容：① 先转写成文字（配了 ASR 就走那条）；② 换一个收音频的模型。",
        MediaKind::Document => "要它的内容：① 换一个收 PDF 的模型（Anthropic / Responses / Gemini）；② 先用 read_file 读文本。",
    }
}

fn label_of(mime: &str) -> String {
    if mime.trim().is_empty() {
        "一份没有类型的媒体".to_string()
    } else {
        mime.trim().to_string()
    }
}

/// `data:` URL 或者远程链接（D552）。两个消费点共用同一个判据。
fn data_url(media: &ImagePart) -> String {
    media.url()
}

/// OpenAI 的 `input_audio.format` 是个小枚举（wav / mp3 两档最稳）。
/// 其余格式按 mime 的常用写法给一个，认不出就写 wav——上游会自己拒，
/// 比在这里编一个它更不认的名字强。
pub fn audio_format(mime: &str) -> &'static str {
    match mime.trim().to_ascii_lowercase().as_str() {
        "audio/mp3" | "audio/mpeg" => "mp3",
        "audio/flac" | "audio/x-flac" => "flac",
        "audio/ogg" | "audio/webm" | "audio/opus" => "ogg",
        "audio/mp4" | "audio/m4a" | "audio/x-m4a" | "audio/aac" => "m4a",
        _ => "wav",
    }
}

/// Anthropic 的 `image` 块只认这四种 `media_type`，别的直接 400。webp 与 gif 要显式转。
pub fn anthropic_image_type(mime: &str) -> Option<&'static str> {
    match mime.trim().to_ascii_lowercase().as_str() {
        "image/jpeg" | "image/jpg" => Some("image/jpeg"),
        "image/png" => Some("image/png"),
        "image/gif" => Some("image/gif"),
        "image/webp" => Some("image/webp"),
        _ => None,
    }
}

/// Gemini 的 `inline_data.mimeType` 只认这几个大类。认不出就照原样发——
/// 上游会自己拒，而猜一个更常见的类型等于把一份 mp4 说成图片。
pub fn gemini_mime(mime: &str) -> String {
    let trimmed = mime.trim().to_ascii_lowercase();
    if trimmed.is_empty() {
        "application/octet-stream".to_string()
    } else {
        trimmed
    }
}

/// OpenAI 兼容端口的一块。图 / 音频 / 文档三种形状，视频不收。
///
/// **图片可以只给链接**（D552）：`image_url.url` 收一个 http(s) 地址是这一家的能力，
/// 而 `remote_images` 那个开关就是"允不允许这样发"。其余三类在四家里都得内联，
/// 所以走链接的那一份到这里会明确报错，而不是发一个上游不认的形状。
pub fn openai_block(media: &ImagePart) -> Result<Value, String> {
    match media.kind {
        MediaKind::Image => Ok(json!({
            "type": "image_url",
            "image_url": {"url": data_url(media)},
        })),
        MediaKind::Audio => Ok(json!({
            "type": "input_audio",
            "input_audio": {"data": media.data, "format": audio_format(&media.mime)},
        })),
        MediaKind::Document => Ok(json!({
            "type": "file",
            "file": {
                "filename": file_name(media),
                "file_data": data_url(media),
            },
        })),
        MediaKind::Video => Err(format!(
            "OpenAI 兼容端口不收视频（这一轮带了 {}，{} 字节）。{}",
            label_of(&media.mime),
            media.data.len(),
            alternative(MediaKind::Video)
        )),
    }
}

/// Responses 端口的一块：`input_image` / `input_audio` / `input_file`。
///
/// 图片可以只给链接（`input_image.image_url` 收 http 地址）；音频与文档必须内联，
/// 所以那两类走链接时明确报错。
pub fn responses_block(media: &ImagePart) -> Result<Value, String> {
    if media.is_link() && media.kind != MediaKind::Image {
        return Err(format!(
            "Responses 端口的{}只能内联，不收链接（这一份是 {}）",
            kind_label(media.kind),
            label_of(&media.mime)
        ));
    }
    match media.kind {
        MediaKind::Image => Ok(json!({"type": "input_image", "image_url": data_url(media)})),
        MediaKind::Audio => Ok(json!({
            "type": "input_audio",
            "input_audio": {"data": media.data, "format": audio_format(&media.mime)},
        })),
        MediaKind::Document => Ok(json!({
            "type": "input_file",
            "filename": file_name(media),
            "file_data": data_url(media),
        })),
        MediaKind::Video => Err(format!(
            "Responses 端口不收视频（这一轮带了 {}）。{}",
            label_of(&media.mime),
            alternative(MediaKind::Video)
        )),
    }
}

/// Anthropic 的一块：`image` / `document`。音频与视频都不收。
///
/// **不收链接**（D552）：Anthropic 的 `image.source` 只有 `base64` 与 `url` 两种，
/// 而 `url` 那一支要求的是它自己上传过的 file id，不是任意 http 地址。
/// 所以走链接的那一份在这里明确报错——静默改成 base64 的话，`data` 是空的，
/// 发出去是一个上游看不懂的块。
pub fn anthropic_block(media: &ImagePart) -> Result<Value, String> {
    if media.is_link() {
        return Err(format!(
            "Anthropic 端口不收远程图片链接（这一份是 {}）。\
             两条路：① 把「远程图片链接」那一格关掉——那些链接就不会进上下文；\
             ② 让工具把字节直接发过来（`data` 而不是 `url`）。\
             现在**没有**\"下载下来再内联\"这条路。",
            label_of(&media.mime)
        ));
    }
    match media.kind {
        MediaKind::Image => {
            let media_type = anthropic_image_type(&media.mime).ok_or_else(|| {
                format!(
                    "Anthropic 的图片只认 jpeg / png / gif / webp，这一份是 {}",
                    label_of(&media.mime)
                )
            })?;
            Ok(json!({
                "type": "image",
                "source": {"type": "base64", "media_type": media_type, "data": media.data},
            }))
        }
        MediaKind::Document => Ok(json!({
            "type": "document",
            "source": {
                "type": "base64",
                "media_type": "application/pdf",
                "data": media.data,
            },
        })),
        MediaKind::Audio | MediaKind::Video => Err(format!(
            "Anthropic 端口不收{}（这一轮带了 {}）。{}",
            kind_label(media.kind),
            label_of(&media.mime),
            alternative(media.kind)
        )),
    }
}

/// Gemini 的 part：四类全走 `inline_data`。
///
/// **不收链接**（D552）：`inline_data.data` 只认 base64。Gemini 有 `file_data`
/// 收 `file_uri`，但那要求先经 Files API 上传，与"把别人的图片链接直接发过去"不是一回事。
pub fn gemini_part(media: &ImagePart) -> Result<Value, String> {
    if media.is_link() {
        return Err(format!(
            "Gemini 端口不收远程图片链接（这一份是 {}）。\
             两条路：① 把「远程图片链接」那一格关掉——那些链接就不会进上下文；\
             ② 让工具把字节直接发过来（`data` 而不是 `url`）。\
             现在**没有**\"下载下来再内联\"这条路。",
            label_of(&media.mime)
        ));
    }
    Ok(json!({
        "inline_data": {"mime_type": gemini_mime(&media.mime), "data": media.data},
    }))
}

/// 按端口选一块。
pub fn block_for(kind: ProviderKind, media: &ImagePart) -> Result<Value, String> {
    match kind {
        ProviderKind::OpenAiCompatible => openai_block(media),
        ProviderKind::OpenAiResponses => responses_block(media),
        ProviderKind::Anthropic => anthropic_block(media),
        ProviderKind::Gemini | ProviderKind::Vertex => gemini_part(media),
    }
}

fn file_name(media: &ImagePart) -> String {
    let name = media.name.trim();
    if name.is_empty() {
        "file".to_string()
    } else {
        name.to_string()
    }
}

/// 这一轮带了几份、哪几类——报错时点名用（"带了 1 段音频、2 张图"）。
pub fn tally(parts: &[ImagePart]) -> String {
    let mut counts = [0usize; 4];
    for part in parts {
        counts[match part.kind {
            MediaKind::Image => 0,
            MediaKind::Video => 1,
            MediaKind::Audio => 2,
            MediaKind::Document => 3,
        }] += 1;
    }
    let labels = ["张图", "段视频", "段音频", "份文档"];
    let kinds = [
        MediaKind::Image,
        MediaKind::Video,
        MediaKind::Audio,
        MediaKind::Document,
    ];
    counts
        .iter()
        .zip(labels.iter())
        .zip(kinds.iter())
        .filter(|((count, _), _)| **count > 0)
        .map(|((count, label), kind)| format!("{count} {label}{}", reject_hint(*kind)))
        .collect::<Vec<_>>()
        .join("、")
}

/// 这一类在这个端口上收不收。写在 tally 里，是为了让报错那一句同时说清
/// "带了什么"和"哪一类是问题所在"。
fn reject_hint(kind: MediaKind) -> &'static str {
    match kind {
        MediaKind::Image => "",
        MediaKind::Video => "（视频只有 Gemini 收）",
        MediaKind::Audio => "（音频只有 Gemini / Responses 与部分 audio 模型收）",
        MediaKind::Document => "",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn part(mime: &str) -> ImagePart {
        ImagePart::new(mime, "aGVsbG8=")
    }

    fn doc(name: &str) -> ImagePart {
        ImagePart::new("application/pdf", "aGVsbG8=").named(name)
    }

    #[test]
    fn openai_sends_image_as_data_url() {
        let block = block_for(ProviderKind::OpenAiCompatible, &part("image/png")).unwrap();
        assert_eq!(block["type"], "image_url");
        assert_eq!(block["image_url"]["url"], "data:image/png;base64,aGVsbG8=");
    }

    #[test]
    fn openai_sends_audio_as_bare_base64_with_format() {
        let block = block_for(ProviderKind::OpenAiCompatible, &part("audio/m4a")).unwrap();
        assert_eq!(block["type"], "input_audio");
        // 裸 base64，不要 `data:` 前缀——这一条写错过一次，上游回的是含糊的 400
        assert_eq!(block["input_audio"]["data"], "aGVsbG8=");
        assert_eq!(block["input_audio"]["format"], "m4a");
    }

    #[test]
    fn openai_refuses_video_and_names_the_kind() {
        let error = block_for(ProviderKind::OpenAiCompatible, &part("video/mp4")).unwrap_err();
        assert!(error.contains("不收视频"), "{error}");
        assert!(error.contains("抽几帧"), "要给替代做法: {error}");
    }

    #[test]
    fn responses_uses_its_own_block_names() {
        let image = block_for(ProviderKind::OpenAiResponses, &part("image/jpeg")).unwrap();
        assert_eq!(image["type"], "input_image");
        let file = block_for(ProviderKind::OpenAiResponses, &doc("报告.pdf")).unwrap();
        assert_eq!(file["type"], "input_file");
        assert_eq!(file["filename"], "报告.pdf");
        assert_eq!(file["file_data"], "data:application/pdf;base64,aGVsbG8=");
        assert!(block_for(ProviderKind::OpenAiResponses, &part("video/webm")).is_err());
    }

    #[test]
    fn anthropic_sends_image_and_document_but_not_audio_or_video() {
        let image = block_for(ProviderKind::Anthropic, &part("image/webp")).unwrap();
        assert_eq!(image["type"], "image");
        assert_eq!(image["source"]["media_type"], "image/webp");
        assert_eq!(image["source"]["type"], "base64");

        let file = block_for(ProviderKind::Anthropic, &doc("")).unwrap();
        assert_eq!(file["type"], "document");
        assert_eq!(file["source"]["media_type"], "application/pdf");

        let audio = block_for(ProviderKind::Anthropic, &part("audio/wav")).unwrap_err();
        assert!(audio.contains("不收音频"), "{audio}");
        let video = block_for(ProviderKind::Anthropic, &part("video/mp4")).unwrap_err();
        assert!(video.contains("不收视频"), "{video}");
    }

    #[test]
    fn anthropic_names_the_mime_when_the_image_type_is_unknown() {
        let error = block_for(ProviderKind::Anthropic, &part("image/bmp")).unwrap_err();
        assert!(error.contains("image/bmp"), "{error}");
        assert!(error.contains("webp"), "要列出认的四种: {error}");
    }

    #[test]
    fn gemini_takes_all_four_kinds_as_inline_data() {
        for mime in ["image/png", "audio/mpeg", "video/mp4", "application/pdf"] {
            let block = block_for(ProviderKind::Gemini, &part(mime)).unwrap();
            assert_eq!(block["inline_data"]["mime_type"], mime);
            assert_eq!(block["inline_data"]["data"], "aGVsbG8=");
        }
    }

    #[test]
    fn tally_names_what_is_in_the_request() {
        let parts = vec![part("image/png"), part("audio/wav"), part("video/mp4")];
        let text = tally(&parts);
        assert!(text.contains("1 张图"), "{text}");
        assert!(text.contains("1 段音频"), "{text}");
        assert!(text.contains("1 段视频"), "{text}");
    }

    // ---- 远程图片链接（D552） ----

    /// 链接形态的图：OpenAI 兼容与 Responses 直接把地址放进 `image_url`，
    /// 不带 `data:` 前缀、不带 base64。
    #[test]
    fn a_link_only_image_goes_out_as_the_url_itself() {
        let linked = ImagePart::link("image/png", "https://cdn.example/a.png");
        assert!(linked.is_link());
        assert!(linked.data.is_empty());

        let block = block_for(ProviderKind::OpenAiCompatible, &linked).unwrap();
        assert_eq!(block["image_url"]["url"], "https://cdn.example/a.png");

        let block = block_for(ProviderKind::OpenAiResponses, &linked).unwrap();
        assert_eq!(block["image_url"], "https://cdn.example/a.png");
    }

    /// 两家不收链接的端口要**明确报错**，并说清怎么办。
    ///
    /// 静默把空的 `data` 拼成 `data:image/png;base64,` 发出去，上游只会回一句含糊的 400，
    /// 而用户看到的是一张"发了但没显示"的图。
    #[test]
    fn anthropic_and_gemini_refuse_a_link_and_say_what_to_do() {
        let linked = ImagePart::link("image/png", "https://cdn.example/a.png");
        // 断言的是**三件事都在**，不是具体措辞：点名是哪一类、给出去处、不撒谎。
        // 钉措辞的测试每改一次文案就红一次，而它想验的是"报错有没有给出路"。
        for kind in [ProviderKind::Anthropic, ProviderKind::Gemini] {
            let error = block_for(kind, &linked).unwrap_err();
            assert!(error.contains("不收远程图片链接"), "{kind:?}: {error}");
            assert!(error.contains("image/png"), "要点名是哪一份: {error}");
            assert!(error.contains("那一格关掉"), "要给出去处: {error}");
            assert!(error.contains("让工具把字节直接发过来"), "{error}");
            assert!(
                error.contains("没有"),
                "没有下载那条路就说没有，别让用户以为关掉就会自动转内联: {error}"
            );
        }
    }

    /// 内联那一份不受影响：`url()` 还是 `data:` 前缀的老形状。
    #[test]
    fn inline_parts_still_become_data_urls() {
        let inline = part("image/png");
        assert!(!inline.is_link());
        assert_eq!(inline.url(), "data:image/png;base64,aGVsbG8=");
    }
}
