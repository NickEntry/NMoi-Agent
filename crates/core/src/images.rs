//! 其他模态上下文清单（0.15al / D248，2026-11-17 扩到四种）。
//!
//! 一件事：**这一轮要发出去的那些非正文附件是哪些**。
//!
//! 为什么要有这张表：用户发来的附件跟着消息走（`attachments` 表按消息 id 索引，D208），
//! 但"查看图像"这个工具把文件**拉进上下文**时，那份附件不属于任何一条消息——它可能来自
//! `/images` 下工具自己产出的文件，也可能是上一轮留下的。所以它需要一个
//! 独立于消息的清单。
//!
//! 四种（图 / 视频 / 音频 / PDF）共用同一张表，但**上限是分开的**（D526）：
//! 一份 mp4 的代价是一张图的几百倍，用同一个数管四类，等于把"允许 20 张图"顺手当成了
//! "允许 20 段视频"。丢弃也只在**同类之内**发生：图片满了不会把音频挤出去。
//!
//! 三条规矩：
//!
//! 1. **新的在前**。用户 2026-11-04 定的：后加进来的图排在前面，满了先丢最旧的。
//! 2. **上限按最弱的端点算**。OpenAI 500 张/请求、Gemini 3 600 张、Anthropic 100 张
//!    ——取 100 当硬上限，默认 20（用户 2026-11-04 定）。见 [`MAX_LIMIT`]。
//! 3. **这张表是进程内的**。重启之后清单为空：图还在盘上、消息里也还在，
//!    只是"这一轮要发它"这件事得重新说一次。持久化它等于给"看不见的上下文"开口子。
//!
//! 表按会话分：多会话并发时两条会话的清单互不相干。

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

/// 图片的默认上限（用户 2026-11-04 定）。
pub const DEFAULT_LIMIT: usize = 20;

/// 视频 / 音频 / 文档的默认上限（D526）。
///
/// 比图小一个量级，理由不是界面好看：一帧图几百 token，而 10 秒视频就是几千到一万，
/// 一段 30 秒录音也是几千。20 条视频等于把整个上下文一次烧掉。
pub const DEFAULT_VIDEO_LIMIT: usize = 4;
pub const DEFAULT_AUDIO_LIMIT: usize = 4;
pub const DEFAULT_DOCUMENT_LIMIT: usize = 4;

/// 硬上限：三家端点里最弱的那个（Anthropic 100 张/请求；OpenAI 500、Gemini 3 600）。
/// 设得比它大，换一家端点就会 400。
pub const MAX_LIMIT: usize = 100;

/// 清单里的一张图。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContextImage {
    /// 附件 id（`attachments.id`，也就是盘上的文件名去掉扩展名）。
    pub id: String,
    /// 盘上那个文件名（带扩展名）。
    ///
    /// 为什么留着它：这张图**不一定在 `attachments` 表里**——工具自己写进
    /// `/chat/images` 的图就没有那一行（D269）。发请求时按 id 查表会查空，
    /// 按文件名去目录里读才拿得到字节。
    pub file: String,
    pub mime: String,
    pub bytes: u64,
    /// 走哪种块（`image_url` / `video_url` / `input_audio` / `file`）。
    /// 清单本身对四种一视同仁：都是"这一轮要通过参数发出去的东西"。
    pub kind: crate::message::MediaKind,
    /// 时长（毫秒）。只有视频用得上：它的代价由**时长**决定，与文件大小无关
    /// （10 秒 4K 与 10 秒 480p，帧数一样）。`None` = 没量过，按字节折一个保守值。
    pub duration_ms: Option<u64>,
    /// 这个媒体的地址（D552）：`http(s)://…`。空 = 盘上有字节、按内联发。
    ///
    /// 有值的时候 `file` 是空的——字节根本不在我们这儿。`remote_images` 那个开关
    /// 决定"允不允许这样发"：不允许时调用方会先把它下载下来，转成有 `file` 的那一种。
    pub url: Option<String>,
}

/// 四类各自的上限（D526）。**已经折好的值**（`0` 与超上限都在 [`MediaLimits::of`] 里处理）。
///
/// 为什么要分类型：一份 mp4 的代价是这一张图的几百倍。用同一个数管四类，
/// 用户把图片上限调到 20，等于顺手允许了 20 段视频进上下文。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MediaLimits {
    pub image: usize,
    pub video: usize,
    pub audio: usize,
    pub document: usize,
}

impl Default for MediaLimits {
    fn default() -> Self {
        Self {
            image: DEFAULT_LIMIT,
            video: DEFAULT_VIDEO_LIMIT,
            audio: DEFAULT_AUDIO_LIMIT,
            document: DEFAULT_DOCUMENT_LIMIT,
        }
    }
}

impl MediaLimits {
    /// 配置里的四个原值 → 折好的上限。`0` = 用该类默认，超过硬顶就压到 [`MAX_LIMIT`]。
    pub fn of(image: u32, video: u32, audio: u32, document: u32) -> Self {
        Self {
            image: fold(image, DEFAULT_LIMIT),
            video: fold(video, DEFAULT_VIDEO_LIMIT),
            audio: fold(audio, DEFAULT_AUDIO_LIMIT),
            document: fold(document, DEFAULT_DOCUMENT_LIMIT),
        }
    }

    pub fn for_kind(&self, kind: crate::message::MediaKind) -> usize {
        match kind {
            crate::message::MediaKind::Image => self.image,
            crate::message::MediaKind::Video => self.video,
            crate::message::MediaKind::Audio => self.audio,
            crate::message::MediaKind::Document => self.document,
        }
    }
}

fn fold(raw: u32, fallback: usize) -> usize {
    match raw as usize {
        0 => fallback,
        n => n.min(MAX_LIMIT),
    }
}

fn table() -> &'static Mutex<HashMap<String, Vec<ContextImage>>> {
    static TABLE: OnceLock<Mutex<HashMap<String, Vec<ContextImage>>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 把配置里的数折成合法上限：`0` = 没设 = 默认 20，超过硬上限就压到硬上限。
pub fn limit_of(raw: u32) -> usize {
    fold(raw, DEFAULT_LIMIT)
}

/// 临时多留几张（D272）：`0` = 关（满了直接丢最旧的）。
///
/// 与 [`limit_of`] 的区别：那个是"这一轮正常带几张"，这个是"满了之后还能临时多留几张"。
/// 临时那几张活到**下一次思考结束**（模型看过一次），然后 [`trim`] 把它们收掉。
///
/// 两者相加不能超过 [`MAX_LIMIT`]：那是三家端点里最弱那家的每请求张数硬顶，
/// 超了换一家就 400。
pub fn room_of(raw: u32) -> usize {
    (raw as usize).min(MAX_LIMIT)
}

/// 这一轮实际能放几张：正常上限 + 临时多留，压到硬上限。
fn capacity_of(limit: usize, room: usize) -> usize {
    (limit.max(1).saturating_add(room)).min(MAX_LIMIT)
}

/// 加一张图（新的在前）。返回它在清单里的位置（1 起）与被挤掉的那些。
///
/// 同一张图重复加：**挪到最前面**，不产生第二份——重复发同一张图既费 token 又占位置。
///
/// `room` 是临时多留的额度（D272）：满了之后还能多放几张，那几张活到下一次思考结束。
/// 超出 `limit + room` 才真丢，丢的是最旧的那些。
pub fn add(
    session: &str,
    image: ContextImage,
    limits: MediaLimits,
    room: usize,
) -> (usize, Vec<ContextImage>) {
    let kind = image.kind;
    let capacity = capacity_of(limits.for_kind(kind), room);
    let mut table = table().lock().unwrap_or_else(|poison| poison.into_inner());
    let list = table.entry(session.to_string()).or_default();
    list.retain(|existing| existing.id != image.id);
    list.insert(0, image);
    let mut dropped = Vec::new();
    // 先按**这一类**的数量收：图片满了不该把音频挤出去（D526）。
    loop {
        let mut count = 0usize;
        let mut oldest_in_kind = None;
        for (index, existing) in list.iter().enumerate() {
            if existing.kind == kind {
                count += 1;
                oldest_in_kind = Some(index);
            }
        }
        if count <= capacity {
            break;
        }
        match oldest_in_kind {
            Some(index) => dropped.push(list.remove(index)),
            None => break,
        }
    }
    // 再看**总数**：那是端点的硬顶（Anthropic 100 份/请求），跨类的。
    // 正常默认值（20/4/4/4）永远碰不到它，但用户把每一类都调到 100 就会。
    while list.len() > MAX_LIMIT {
        if let Some(old) = list.pop() {
            dropped.push(old);
        }
    }
    // 位次按**同类**算：模型问的是"这是第几张图"，不是"清单里第几个东西"。
    let at = list.iter().filter(|existing| existing.kind == kind).count();
    (at, dropped)
}

/// 清单里**临时**留着的张数（超出正常上限的那几张）。界面与工具结果都读它。
pub fn temporary_count(session: &str, kind: crate::message::MediaKind, limit: usize) -> usize {
    let count = list(session)
        .into_iter()
        .filter(|item| item.kind == kind)
        .count();
    count.saturating_sub(limit.max(1))
}

/// 把清单收到 `limit` 张（D272）：**每一轮结束时**叫一声。
///
/// 临时那几张的存在意义就是"让模型下一次请求还看得到"，看过一次就该走——
/// 不收的话，一次对话里每多调一张图，上下文就永久涨一张。
/// 返回被收掉的那些（调用方要能把这件事说出来）。
pub fn trim(session: &str, limits: MediaLimits) -> Vec<ContextImage> {
    let mut table = table().lock().unwrap_or_else(|poison| poison.into_inner());
    let Some(list) = table.get_mut(session) else {
        return Vec::new();
    };
    // 按类各留上限：图片那 20 份不动，把每类超出自己上限的（最旧的）收掉。
    let mut kept_in_kind: HashMap<crate::message::MediaKind, usize> = HashMap::new();
    let mut removed = Vec::new();
    let mut index = 0;
    while index < list.len() {
        let kind = list[index].kind;
        let limit = limits.for_kind(kind).max(1);
        let seen = kept_in_kind.entry(kind).or_insert(0);
        if *seen < limit {
            *seen += 1;
            index += 1;
        } else {
            removed.push(list.remove(index));
        }
    }
    removed
}

/// 这一轮要发的图，新的在前。
pub fn list(session: &str) -> Vec<ContextImage> {
    let table = table().lock().unwrap_or_else(|poison| poison.into_inner());
    table.get(session).cloned().unwrap_or_default()
}

/// 移出一张。返回是否真的移掉了（不在清单里就是 `false`，不是错误）。
pub fn remove(session: &str, id: &str) -> bool {
    let mut table = table().lock().unwrap_or_else(|poison| poison.into_inner());
    let Some(list) = table.get_mut(session) else {
        return false;
    };
    let before = list.len();
    list.retain(|image| image.id != id);
    before != list.len()
}

/// 清空这个会话的清单。返回清掉几张。
pub fn clear(session: &str) -> usize {
    let mut table = table().lock().unwrap_or_else(|poison| poison.into_inner());
    budget_table()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .remove(session);
    table.remove(session).map(|list| list.len()).unwrap_or(0)
}

/// 会话级的多媒体总占用状态（D652）。
///
/// - `over`：上一次发消息时总占用超了上限——**这一轮照常全量发**，下一次发消息时才移旧的；
/// - `excluded`：被移出上下文的历史消息附件（键是 `<消息 id>#<序号>`）。
///
/// 与清单同一份生命周期（进程内）：重启之后重新算一次。
#[derive(Default)]
struct MediaBudget {
    over: bool,
    excluded: std::collections::HashSet<String>,
}

fn budget_table() -> &'static Mutex<HashMap<String, MediaBudget>> {
    static TABLE: OnceLock<Mutex<HashMap<String, MediaBudget>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 记/清「上一轮超限」这一位（D652）。
pub fn mark_over(session: &str, over: bool) {
    let mut table = budget_table()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    let entry = table.entry(session.to_string()).or_default();
    entry.over = over;
    if !over && entry.excluded.is_empty() {
        table.remove(session);
    }
}

pub fn is_over(session: &str) -> bool {
    let table = budget_table()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    table.get(session).map(|entry| entry.over).unwrap_or(false)
}

/// 把一条历史消息附件移出上下文（D652）：只是不再发出去，消息与文件都还在。
pub fn exclude_attachment(session: &str, key: &str) {
    let mut table = budget_table()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    table
        .entry(session.to_string())
        .or_default()
        .excluded
        .insert(key.to_string());
}

pub fn is_excluded(session: &str, key: &str) -> bool {
    let table = budget_table()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    table
        .get(session)
        .map(|entry| entry.excluded.contains(key))
        .unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn image(id: &str) -> ContextImage {
        ContextImage {
            id: id.to_string(),
            file: format!("{id}.jpg"),
            mime: "image/jpeg".into(),
            bytes: 1024,
            kind: crate::message::MediaKind::Image,
            duration_ms: None,
            url: None,
        }
    }

    #[test]
    fn newest_comes_first_and_the_oldest_falls_off() {
        let session = "s-images-fifo";
        let limits = MediaLimits::of(3, 4, 4, 4);
        add(session, image("a"), limits, 0);
        add(session, image("b"), limits, 0);
        add(session, image("c"), limits, 0);
        // 新的在前。
        let ids: Vec<String> = list(session).into_iter().map(|i| i.id).collect();
        assert_eq!(ids, ["c", "b", "a"]);

        // 第 4 张进来：最旧的 a 被挤掉，而且是**返回给调用方**的（界面要说清挤掉了谁）。
        // `at` 是**同类**里的位次（D526）：d 是第 3 张图（清单里排第 1 个）。
        let (at, dropped) = add(session, image("d"), limits, 0);
        assert_eq!(at, 3);
        assert_eq!(dropped.len(), 1);
        assert_eq!(dropped[0].id, "a");
        let ids: Vec<String> = list(session).into_iter().map(|i| i.id).collect();
        assert_eq!(ids, ["d", "c", "b"]);
        clear(session);
    }

    /// 临时额度（D272）：满了还能多留几张，超出 `limit + room` 才真丢。
    #[test]
    fn the_room_keeps_a_few_more_until_the_round_ends() {
        let session = "s-images-room";
        clear(session);
        let limits = MediaLimits::of(2, 4, 4, 4);
        for id in ["a", "b", "c"] {
            add(session, image(id), limits, 1);
        }
        // 2 + 1 = 3 张都在，一张都没丢。
        let ids: Vec<String> = list(session).into_iter().map(|i| i.id).collect();
        assert_eq!(ids, ["c", "b", "a"]);
        assert_eq!(
            temporary_count(session, crate::message::MediaKind::Image, 2),
            1,
            "多出来的那张是临时的"
        );

        // 第 4 张：连临时额度也满了，最旧的 a 才被挤掉。
        let (_, dropped) = add(session, image("d"), limits, 1);
        assert_eq!(dropped.len(), 1);
        assert_eq!(dropped[0].id, "a");

        // 一轮结束：临时那张收掉，回到正常上限。
        let trimmed = trim(session, limits);
        assert_eq!(trimmed.len(), 1);
        assert_eq!(list(session).len(), 2);
        assert_eq!(
            temporary_count(session, crate::message::MediaKind::Image, 2),
            0
        );
        clear(session);
    }

    /// 两个数相加压到硬上限：`limit + room` 不许超过 100（端点硬顶）。
    #[test]
    fn the_room_never_pushes_the_list_past_the_hard_cap() {
        let session = "s-images-cap";
        clear(session);
        assert_eq!(room_of(500), MAX_LIMIT);
        let limits = MediaLimits::of(MAX_LIMIT as u32, 4, 4, 4);
        for index in 0..(MAX_LIMIT + 10) {
            add(session, image(&format!("i{index}")), limits, MAX_LIMIT);
        }
        assert_eq!(list(session).len(), MAX_LIMIT);
        clear(session);
    }

    #[test]
    fn adding_the_same_image_again_moves_it_up_instead_of_duplicating() {
        let session = "s-images-dup";
        let limits = MediaLimits::of(4, 4, 4, 4);
        add(session, image("a"), limits, 0);
        add(session, image("b"), limits, 0);
        add(session, image("a"), limits, 0);
        let ids: Vec<String> = list(session).into_iter().map(|i| i.id).collect();
        assert_eq!(ids, ["a", "b"], "重复的那张挪到最前，不产生第二份");
        clear(session);
    }

    #[test]
    fn removing_and_clearing_are_not_errors_when_there_is_nothing() {
        let session = "s-images-empty";
        assert!(!remove(session, "nope"));
        assert_eq!(clear(session), 0);
        let _ = add(session, image("a"), MediaLimits::of(2, 4, 4, 4), 0);
        assert!(remove(session, "a"));
        assert!(list(session).is_empty());
    }

    #[test]
    fn limits_fold_to_the_weakest_endpoint() {
        assert_eq!(limit_of(0), DEFAULT_LIMIT, "0 = 没设 = 默认 20");
        assert_eq!(limit_of(8), 8);
        assert_eq!(limit_of(500), MAX_LIMIT, "比 Anthropic 的 100 还大就会 400");
    }

    // ---- D526：四类上限各自算 ----

    fn media(id: &str, kind: crate::message::MediaKind, mime: &str) -> ContextImage {
        ContextImage {
            id: id.to_string(),
            file: format!("{id}.bin"),
            mime: mime.into(),
            bytes: 1024,
            kind,
            duration_ms: None,
            url: None,
        }
    }

    /// 图片满了**不该**把音频挤出去：两类各算各的。
    #[test]
    fn a_full_image_list_does_not_evict_audio() {
        let session = "s-media-per-kind";
        clear(session);
        let limits = MediaLimits::of(2, 4, 4, 4);
        add(
            session,
            media("a1", crate::message::MediaKind::Audio, "audio/mpeg"),
            limits,
            0,
        );
        for id in ["i1", "i2", "i3"] {
            add(
                session,
                media(id, crate::message::MediaKind::Image, "image/png"),
                limits,
                0,
            );
        }
        let kinds: Vec<crate::message::MediaKind> =
            list(session).into_iter().map(|item| item.kind).collect();
        assert_eq!(
            kinds
                .iter()
                .filter(|k| **k == crate::message::MediaKind::Image)
                .count(),
            2
        );
        assert_eq!(
            kinds
                .iter()
                .filter(|k| **k == crate::message::MediaKind::Audio)
                .count(),
            1
        );
        clear(session);
    }

    /// 位次按同类算：加第二段音频时说的是"第 2 份音频"，不是"清单里第 3 个"。
    #[test]
    fn the_position_counts_within_the_kind() {
        let session = "s-media-at";
        clear(session);
        let limits = MediaLimits::of(4, 4, 4, 4);
        add(
            session,
            media("i1", crate::message::MediaKind::Image, "image/png"),
            limits,
            0,
        );
        let (at, _) = add(
            session,
            media("a1", crate::message::MediaKind::Audio, "audio/mpeg"),
            limits,
            0,
        );
        assert_eq!(at, 1, "第一段音频");
        add(
            session,
            media("i2", crate::message::MediaKind::Image, "image/png"),
            limits,
            0,
        );
        let (at, _) = add(
            session,
            media("a2", crate::message::MediaKind::Audio, "audio/mpeg"),
            limits,
            0,
        );
        assert_eq!(at, 2, "第二段音频（清单里排第 4 个东西）");
        clear(session);
    }

    /// 默认值：图 20，视频 / 音频 / 文档各 4——用同一个数管四类是这一条要防的。
    #[test]
    fn the_defaults_are_not_one_number_for_four_kinds() {
        let limits = MediaLimits::of(0, 0, 0, 0);
        assert_eq!(limits.image, DEFAULT_LIMIT);
        assert_eq!(limits.video, DEFAULT_VIDEO_LIMIT);
        assert_eq!(limits.audio, DEFAULT_AUDIO_LIMIT);
        assert_eq!(limits.document, DEFAULT_DOCUMENT_LIMIT);
        assert!(limits.video < limits.image, "视频那个数该比图小");
        // 显式给了就按给的；超硬顶压到 100。
        let custom = MediaLimits::of(8, 1, 2, 500);
        assert_eq!(
            (custom.image, custom.video, custom.audio, custom.document),
            (8, 1, 2, MAX_LIMIT)
        );
    }

    /// `trim` 按类各留上限：视频那一份不该因为图片没超而被收掉，反之亦然。
    #[test]
    fn trim_respects_each_kind_limit() {
        let session = "s-media-trim";
        clear(session);
        let limits = MediaLimits::of(2, 1, 4, 4);
        add(
            session,
            media("i1", crate::message::MediaKind::Image, "image/png"),
            limits,
            2,
        );
        add(
            session,
            media("i2", crate::message::MediaKind::Image, "image/png"),
            limits,
            2,
        );
        add(
            session,
            media("i3", crate::message::MediaKind::Image, "image/png"),
            limits,
            2,
        );
        add(
            session,
            media("v1", crate::message::MediaKind::Video, "video/mp4"),
            limits,
            2,
        );
        add(
            session,
            media("v2", crate::message::MediaKind::Video, "video/mp4"),
            limits,
            2,
        );
        let removed = trim(session, limits);
        assert_eq!(removed.len(), 2, "图片多 1 份、视频多 1 份：{removed:?}");
        let kinds: Vec<crate::message::MediaKind> =
            list(session).into_iter().map(|item| item.kind).collect();
        assert_eq!(
            kinds
                .iter()
                .filter(|k| **k == crate::message::MediaKind::Image)
                .count(),
            2
        );
        assert_eq!(
            kinds
                .iter()
                .filter(|k| **k == crate::message::MediaKind::Video)
                .count(),
            1
        );
        clear(session);
    }

    #[test]
    fn budget_exclusion_is_per_session_and_cleared_with_the_list() {
        let session = "s-media-budget";
        clear(session);
        assert!(!is_over(session));
        mark_over(session, true);
        assert!(is_over(session));
        exclude_attachment(session, "m1#0");
        assert!(is_excluded(session, "m1#0"));
        assert!(!is_excluded(session, "m1#1"));
        clear(session);
        assert!(!is_over(session));
        assert!(!is_excluded(session, "m1#0"));
    }
}
