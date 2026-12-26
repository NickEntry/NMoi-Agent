//! 媒体进上下文要花多少 token（D524 第 2 步的附带一件）。
//!
//! 为什么非算不可：`budget.used` 以前只累加文本，所以 75% / 92% 两条压缩线对媒体是**瞎的**
//! ——一个塞了 20 张截图的会话，面板上显示的占用可能连一半都不到，然后某一次请求直接撞上游硬顶。
//!
//! 这里给的是**估算**，不是账单。三家的口径见 `notes/modality.md` §2，这里只取一个
//! 保守的近似：宁可估高一点（早一点提示压缩），不要估低（等到 400 才发现）。
//!
//! 为什么不解码图片量尺寸：解码要内存、要时间，而这一层跑在每一轮的火线上。
//! 于是按**文件字节**推一个数——同一张 1080p 的截图，PNG 与 JPEG 字节差好几倍，
//! 但落在同一个数量级里，够用来当水位线了。真要精确，那是另一件事（存 `attachments`
//! 里一格 `est_tokens`，见 `modality.md` §4.1）。

use crate::images::ContextImage;
use crate::message::{ImagePart, MediaKind};

/// 一张图的估算：按 base64 之前的字节数折。
///
/// 600 KB 一张 ≈ 1 200 token，与 Anthropic 的 1 296（1000×1000 标准档）同一个量级；
/// 下限 258 是 Gemini「两边都 ≤384」那一档，再小的图也不会更便宜。
pub fn image_tokens(bytes: u64) -> u64 {
    const PER_KB: u64 = 2;
    (bytes / 1024).saturating_mul(PER_KB).max(258)
}

/// 一段音频：按**时长**算最准，但时长要解码容器才拿得到。按字节折一条经验线：
/// AAC 64 kbps 大约 8 KB/秒，Gemini 的音频是 32 token/秒，折下来约 4 token/KB。
pub fn audio_tokens(bytes: u64) -> u64 {
    const PER_KB: u64 = 4;
    (bytes / 1024).saturating_mul(PER_KB).max(64)
}

/// 一段视频：**整段发**只有 Gemini 收，口径是 258 token/帧、默认 1 fps。
/// 按 1 秒 1 帧、一帧 258 估——10 秒就是 2 580，与 `modality.md` §3 的量级一致。
///
/// 有**时长**就用时长（见 [`video_seconds`]）：帧数由时长决定，与文件大小无关。
pub fn video_tokens(bytes: u64) -> u64 {
    video_seconds(bytes, None).saturating_mul(258)
}

/// 一份 PDF：Anthropic / Gemini 都按页算，一页大约 1 500–3 000 token（含图）。
/// 页数拿不到，按 100 KB 一页折，一页 2 000。
pub fn document_tokens(bytes: u64) -> u64 {
    const BYTES_PER_PAGE: u64 = 100 * 1024;
    let pages = (bytes / BYTES_PER_PAGE).max(1);
    pages.saturating_mul(2_000)
}

/// 视频的**时长**（秒），拿不到就按字节折一个保守值。
///
/// 视频的代价由时长决定，与文件大小没关系：一段 10 秒的 4K 与一段 10 秒的 480p，
/// 帧数一样，token 一样。所以能拿到时长就一定按时长算，拿不到才退回字节。
pub fn video_seconds(bytes: u64, duration_ms: Option<u64>) -> u64 {
    match duration_ms {
        Some(ms) if ms > 0 => ms.div_ceil(1000),
        // 8 MB/s 是很松的估计（1080p H.264 大约 1–2 MB/s），宁可把时长估长一点。
        _ => (bytes / (8 * 1024 * 1024)).max(1),
    }
}

/// 按种类算。`duration_ms` 只有视频用得上（清单里那一格，拿不到就是 `None`）。
pub fn tokens_of_kind_with(kind: MediaKind, bytes: u64, duration_ms: Option<u64>) -> u64 {
    match kind {
        MediaKind::Image => image_tokens(bytes),
        MediaKind::Audio => audio_tokens(bytes),
        MediaKind::Video => video_seconds(bytes, duration_ms).saturating_mul(258),
        MediaKind::Document => document_tokens(bytes),
    }
}

pub fn tokens_of_kind(kind: MediaKind, bytes: u64) -> u64 {
    tokens_of_kind_with(kind, bytes, None)
}

/// 清单里那一份（有字节数，不用解 base64；视频有时长就用时长）。
pub fn tokens_of(image: &ContextImage) -> u64 {
    tokens_of_kind_with(image.kind, image.bytes, image.duration_ms)
}

/// 请求上挂的那一份（只有 base64 长度）。base64 比原字节多 4/3，先折回去再算，
/// 免得同一张图在"清单"与"请求"两处算出两个数。
///
/// 走链接的那一份（D552）没有 base64 可量：字节在别人服务器上，我们手上只有地址。
/// 那时候按**一张图的下限**算——不按 0 算，因为上游那边它照样占几百 token，
/// 报 0 会让界面上的占用百分比少掉一块，而那一块是真实存在的。
pub fn tokens_of_part(part: &ImagePart) -> u64 {
    if part.is_link() {
        return tokens_of_kind(part.kind, 0);
    }
    let encoded = part.data.len() as u64;
    let bytes = encoded.saturating_mul(3) / 4;
    tokens_of_kind(part.kind, bytes)
}

/// 这一轮要发出去的全部媒体，加起来多少 token。
pub fn tokens_of_request(images: &[(crate::ids::MessageId, Vec<ImagePart>)]) -> u64 {
    images
        .iter()
        .flat_map(|(_, parts)| parts.iter())
        .map(tokens_of_part)
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn image(bytes: u64) -> ContextImage {
        ContextImage {
            id: "a".into(),
            file: "a.png".into(),
            mime: "image/png".into(),
            bytes,
            kind: MediaKind::Image,
            duration_ms: None,
            url: None,
        }
    }

    #[test]
    fn a_tiny_image_still_costs_the_floor() {
        assert_eq!(image_tokens(0), 258);
        assert_eq!(image_tokens(1024), 258);
    }

    #[test]
    fn image_cost_grows_with_bytes() {
        assert_eq!(image_tokens(600 * 1024), 1_200);
        assert!(image_tokens(2 * 1024 * 1024) > image_tokens(600 * 1024));
    }

    #[test]
    fn video_is_priced_by_duration_not_by_bytes() {
        // 10 秒：2 580。与文件多大无关——帧数由时长决定。
        assert_eq!(video_seconds(0, Some(10_000)), 10);
        assert_eq!(
            tokens_of_kind_with(MediaKind::Video, 4 * 1024 * 1024, Some(10_000)),
            2_580
        );
        // 同样的 4 MB，拿不到时长就按 8 MB/s 折成 1 秒——这是**低估**，
        // 所以视频的默认上限只有 4 份（D526），用数量把风险压住。
        assert!(tokens_of_kind(MediaKind::Video, 4 * 1024 * 1024) < 2_580);
        // 长视频一定比同字节的音频贵得多：10 分钟就是 15 万级
        assert!(tokens_of_kind_with(MediaKind::Video, 1, Some(600_000)) > 100_000);
    }

    #[test]
    fn part_and_image_agree_on_the_same_bytes() {
        // 1 024 原字节 → base64 1 368 字符（4/3 向上取整）；折回去应当落在同一档
        let part = ImagePart::new("image/png", "A".repeat(1368));
        assert_eq!(tokens_of_part(&part), image_tokens(1024));
    }

    #[test]
    fn request_total_adds_up_per_kind() {
        let parts = vec![
            ImagePart::new("image/png", "A".repeat(1368)),
            ImagePart::new("audio/wav", "A".repeat(1368)),
        ];
        let total = tokens_of_request(&[(
            crate::ids::MessageId::new(crate::ids::SessionId::new(), 1),
            parts,
        )]);
        assert_eq!(total, image_tokens(1024) + audio_tokens(1024));
    }

    #[test]
    fn context_image_uses_its_own_kind() {
        assert_eq!(tokens_of(&image(600 * 1024)), 1_200);
    }
}
