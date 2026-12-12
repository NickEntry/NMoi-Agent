//! `Media-Frames`（D524 第 4 步 / D529）：把一段视频抽成几张图，登记进这一轮的上下文。
//!
//! # 为什么要它
//!
//! 视频只有 Gemini 一家收，而且 1 分钟就是 6k–18k token（`notes/modality.md` §3）。
//! 换个模型就整条请求失败，所以**默认动作不是发原件**，而是抽几帧当图片发——
//! 帧走的是图片那条路，所有端口都收。
//!
//! # 为什么模型得自己调得到它
//!
//! 抽帧要解码器，而解码器在平台那边（Kotlin 的 `MediaMetadataRetriever`）。core 里没有，
//! 也不该有（引一个 ffmpeg 等于多一条 native 构建链，`modality.md` §9.3 明确不做）。
//! 于是这一层只做三件事：**认路径** / **报清单** / **把抽好的帧登记进上下文**，
//! 真正的解码由界面那一侧在两次请求之间补上。
//!
//! 这带来一个必须守住的边界：**工具结果里不能写"已经抽好了"**。它写的是"排队了，
//! 这几张会在下一次请求时出现在上下文里"——与 `View-Media` 那句"同一条回答里的
//! 下一次请求就会带上它"是同一种说法，因为它们是同一种事实。
//!
//! # 三个动作，一个工具（D531）
//!
//! 用户 2026-12-08 的要求：「像是抽帧，列出时刻表这种功能可以通过这个工具的特殊参数单独触发」，
//! 并且「即使是模型支持视频输入的情况下也可以用这种方法进行更高精度的 review」。
//!
//! 于是 `action` 决定走哪一支：
//!
//! - `info`：这个会话里有哪些视频、多长、抽了几张；
//! - `timeline`：逐帧时刻表（可带 `from` / `to` 只列一段，超 40 行截断并给 `next_from`）；
//! - 不写：抽帧（可带 `add_to_context: false` → 只写盘、不占上下文）。
//!
//! 「模型能看视频」与「按秒核对」是两件事：整段发过去是一次粗略的看，而
//! 「第 12 秒那个弹窗写了什么」只有抽帧答得准。所以这一层**不看模型能力位**——
//! 任何模型都调得到。
//!
//! # 路径
//!
//! 只认会话自己的目录：`/images/<文件名>`（用户发来的、工具产出的都在这一层）。
//! 视频落在这个目录里是因为它本来就是用户发进来的附件；帧也落在这里，
//! 名字是 `<视频名>-f<序号>.jpg`，所以"模型看过的每一张图"都能在界面上指出来
//! （铁律②：不得有不可见消息/文件）。

use std::path::Path;

use serde_json::{json, Value};

use crate::images::{self, ContextImage};
use crate::message::MediaKind;
use crate::policy::Capability;
use crate::tools::{Lane, Tool, ToolContext, ToolOutcome};

/// 一次最多抽几帧。6 帧覆盖 1 分钟（10 秒一帧），够回答"这段视频里有什么"；
/// 再多就是拿上下文换分辨率，而用户要的通常不是那个。
pub const MAX_FRAMES: u32 = 12;
pub const DEFAULT_FRAMES: u32 = 6;

/// 抽帧的默认间隔：每 10 秒一帧。
pub const DEFAULT_EVERY_SECONDS: u32 = 10;

/// 时刻表最多几条 `at`。给一个上限是为了挡住"把整段视频逐帧列一遍"那种调用：
/// 12 帧已经是这一层的硬顶，多出来的只会被丢掉，早点说清比默默截断好。
const MAX_AT_POINTS: usize = MAX_FRAMES as usize;

/// 抽一张帧的上限：与图片同一档（Anthropic 的 5 MB，最弱的那家）。
const MAX_FRAME_BYTES: u64 = 5 * 1024 * 1024;

/// 整段视频进上下文的上限：与 `View-Media` 的文件附件那一档一致（16 MB）。
/// 来源不同，判据必须同一个——否则同一个文件走两条路会一个过一个不过。
const MAX_VIDEO_BYTES: u64 = 16 * 1024 * 1024;

/// 等界面那一侧抽帧的上限（毫秒）。
///
/// 20 秒是权衡：一段 1 分钟的视频抽 6 帧在手机上大约 1–3 秒；给到 20 秒是为了
/// 慢机器与长视频，再长就是在拿"模型等着"换一个它多半已经不需要的画面。
///
/// 做成可变而不是 `const`：单测里要把它压到几十毫秒，否则每条涉及"没抽到"的用例
/// 都要真等 20 秒——那会让 `cargo test` 从几秒变几分钟，而慢的测试最后没人跑。
static FRAME_WAIT_MS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(20_000);

fn frame_wait() -> std::time::Duration {
    std::time::Duration::from_millis(FRAME_WAIT_MS.load(std::sync::atomic::Ordering::Relaxed))
}

/// 轮询间隔。比界面的轮询（~100 ms）略密，这样帧一落盘就能往下走。
const POLL: std::time::Duration = std::time::Duration::from_millis(50);

/// 这一轮要抽哪几帧（D530）。**单位统一是秒**，帧号由它推出来。
///
/// 四种写法，按优先级：
///
/// 1. `at`：点名要哪几个时刻（`[12, 45, 90]`）。列表最长 12 个。
/// 2. `from` + `every`（+ `count`）：从某一秒开始，每隔 `every` 秒一帧。
///    这是"从头往后看"与"只看后半段"的区别所在——不看开头那一段。
/// 3. `every` + `count`：从 0 秒开始（老行为，默认每 10 秒、6 张）。
/// 4. 什么都不给：每 10 秒、6 张。
///
/// 为什么用**秒**而不是帧号：帧号要解码器给 fps，而 fps 在可变帧率视频里是假的；
/// 而"第 12 秒发生了什么"是人（和模型）真正想说的事。
///
/// 帧**名**仍然是序号（`-f01` …），因为文件名要短、要能排序；但回执里会带上
/// 每一张对应的**时刻**，所以"哪张是哪一秒"从来不用猜。
///
/// 序号是**这一轮表里的位置**，不是"第几秒"：`at=[12,45]` 抽出来的是 `-f01`（0:12）
/// 与 `-f02`（0:45）。同一段视频换个时刻表再调，`-f01` 会被新的那一张覆盖——
/// 这正是想要的（同一段视频只留一套帧，不按调用次数堆）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FramePlan {
    /// 每一帧落在第几秒（从 0 开始）。顺序就是帧序号 `-f01`、`-f02` ……
    pub at: Vec<u32>,
    /// 这次用的是哪一种写法（回执里照实写，模型据此判断自己给对了没有）。
    pub mode: PlanMode,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlanMode {
    /// `at` 点名。
    Points,
    /// `from` 起头 + 间隔。
    From,
    /// 只有间隔与张数（从 0 秒开始）。
    Span,
    /// 什么都没给，用的默认值。
    Default,
}

impl PlanMode {
    pub fn as_str(self) -> &'static str {
        match self {
            PlanMode::Points => "at",
            PlanMode::From => "from+every",
            PlanMode::Span => "every+count",
            PlanMode::Default => "default",
        }
    }
}

impl FramePlan {
    /// 从参数里读。`Err` 是给人看的一句话（参数本身写错了，不是环境问题）。
    pub fn parse(args: &Value) -> Result<FramePlan, String> {
        // 1. `at`：点名。给了就**只按它走**——同时给 `from` 与 `at` 是自相矛盾的，
        //    与其猜它想要哪一个，不如让它自己删掉一个再调。
        if let Some(raw) = args.get("at").filter(|value| !value.is_null()) {
            let list = raw
                .as_array()
                .ok_or_else(|| "`at` 要是秒数的数组，例如 [12, 45, 90]".to_string())?;
            if list.len() > MAX_AT_POINTS {
                return Err(format!(
                    "`at` 给了 {} 个时刻，一次最多 {} 个——分两次调，或者改用 `from` + `every`",
                    list.len(),
                    MAX_AT_POINTS
                ));
            }
            let mut at = Vec::new();
            for (index, item) in list.iter().enumerate() {
                let seconds = item.as_f64().ok_or_else(|| {
                    format!(
                        "`at` 的第 {} 个不是数字（拿到 {}）——要秒数，例如 12",
                        index + 1,
                        item
                    )
                })?;
                if !seconds.is_finite() || seconds < 0.0 {
                    return Err(format!(
                        "`at` 的第 {} 个是 {seconds}：秒数不能是负数",
                        index + 1
                    ));
                }
                let whole = seconds.floor() as u32;
                // 去重但保序：同一秒要两次没有意义，而且会占掉一个名额。
                if !at.contains(&whole) {
                    at.push(whole);
                }
            }
            if at.is_empty() {
                return Err("`at` 是空数组——要么给几个秒数，要么干脆不写这个字段".into());
            }
            return Ok(FramePlan {
                at,
                mode: PlanMode::Points,
            });
        }

        let every = args
            .get("every")
            .and_then(Value::as_u64)
            .map(|value| value.clamp(1, 600) as u32)
            .unwrap_or(DEFAULT_EVERY_SECONDS);
        let count = args
            .get("count")
            .and_then(Value::as_u64)
            .map(|value| value.clamp(1, MAX_FRAMES as u64) as u32)
            .unwrap_or(DEFAULT_FRAMES);
        let from = args
            .get("from")
            .and_then(Value::as_u64)
            .map(|value| value.min(24 * 3600) as u32);

        // 2 / 3 / 4：从 `from`（没给就是 0）开始，每隔 `every` 秒一帧，共 `count` 帧。
        let start = from.unwrap_or(0);
        let at: Vec<u32> = (0..count)
            .map(|index| start.saturating_add(index.saturating_mul(every)))
            .collect();
        let mode = match (
            from.is_some(),
            args.get("every").is_some() || args.get("count").is_some(),
        ) {
            (true, _) => PlanMode::From,
            (false, true) => PlanMode::Span,
            (false, false) => PlanMode::Default,
        };
        Ok(FramePlan { at, mode })
    }

    /// 帧文件名（序号两位补零）。与界面的 `VideoFrames.frameName` 是同一个拼法。
    pub fn frame_name(stem: &str, index: usize) -> String {
        format!("{stem}-f{:02}.jpg", index + 1)
    }

    /// 序号 → 时刻（回执里那一列）。`None` = 这个序号不在这一轮的表里。
    pub fn seconds_of(&self, index: usize) -> Option<u32> {
        self.at.get(index).copied()
    }
}

/// 秒 → `m:ss`。回执与界面都用这一种写法——"第 12 秒"与"0:12"是同一个人话里的两半。
pub fn mmss(seconds: u32) -> String {
    format!("{}:{:02}", seconds / 60, seconds % 60)
}

/// 这张表里相邻两帧差几秒。只有一帧时是 0——回执里那一句就写成"只抽了 1 张"。
pub fn gap_of(plan: &FramePlan) -> u32 {
    match (plan.at.first(), plan.at.get(1)) {
        (Some(first), Some(second)) => second.saturating_sub(*first),
        _ => 0,
    }
}

/// `action: "raw"`：把**视频本身**加进上下文（D532）。
///
/// 与 `View-Media` 拉视频是同一条路、同一份清单、同一档上限。区别只在入口：
/// 模型在这一层已经把"看视频"的三种粒度摆在一起了（信息 / 时刻表 / 整段），
/// 要它自己判断哪个够用——而 `View-Media` 那边是"盲拉"，拉完才知道贵。
///
/// 能力位必判：模型不收视频时**明确报错并给替代做法**，不登记。
/// 登记了发不出去，用户会以为它看过了（与 `View-Media` 同一条规矩，D524 第 1 步）。
fn raw_outcome(dir: &Path, name: String, ctx: &ToolContext<'_>) -> ToolOutcome {
    let Some(media) = media_mime_of(&name) else {
        return ToolOutcome::failed(format!(
            "`{name}` 不是认得的媒体格式：视频收 mp4 / webm / mov / mkv / m4v / 3gp"
        ));
    };
    if !media.starts_with("video/") {
        return ToolOutcome::failed(format!(
            "`{name}` 是 {media}，不是视频——图片与音频直接 `View-Media`"
        ));
    }
    let Some(session) = ctx.call_session else {
        return ToolOutcome::failed("没有会话上下文：没法登记这段视频（内部错误，不是参数问题）");
    };
    let path = dir.join(&name);
    let meta = match std::fs::metadata(&path) {
        Ok(meta) => meta,
        Err(error) => {
            return ToolOutcome::failed(format!(
                "读不到 `{}`：{error}。先调一次 `action: \"info\"` 看看有哪些视频",
                path.display()
            ))
        }
    };
    if !meta.is_file() || meta.len() == 0 {
        return ToolOutcome::failed(format!("`{name}` 不是文件或者是空文件"));
    }
    if meta.len() > MAX_VIDEO_BYTES {
        return ToolOutcome::failed(format!(
            "这份视频 {} MB，超过 {} MB 的上限——整段发不出去。\
             改用抽帧（`at` / `every`）：几十 KB 一张，看得一样清",
            meta.len() / 1024 / 1024,
            MAX_VIDEO_BYTES / 1024 / 1024
        ));
    }
    // 能力位：模型不收视频就别登记（登记了发不出去，而"登记成功"会让它以为看过了）。
    if let Some(caps) = ctx.media {
        if !caps.video {
            return ToolOutcome::failed(format!(
                "这个模型收不了视频，所以我没有把 `{name}` 加进上下文（加了也发不出去）。\n\
                 要它的内容：① `action` 不写，按秒抽几帧当图（最省，也最准）；\n\
                 ② `action: \"timeline\"` 先看已有帧覆盖到哪；\n\
                 ③ 换 Gemini 那一类收视频的模型。"
            ));
        }
    }
    let stem = name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(&name);
    let duration_ms = crate::media_inspect::read_meta(dir, stem).map(|meta| meta.duration_ms);
    let limits = ctx.media_limits;
    let room = images::room_of(ctx.image_temp_limit);
    let (at, gone) = images::add(
        session,
        ContextImage {
            id: stem.to_string(),
            file: name.clone(),
            mime: media.to_string(),
            bytes: meta.len(),
            kind: MediaKind::Video,
            // 有真时长就带上：预算那一层按它算，不必再拿字节猜。
            duration_ms,
            // 盘上的视频：字节在我们这儿，按内联发（D552）。
            url: None,
        },
        limits,
        room,
    );
    let estimated =
        crate::media_tokens::tokens_of_kind_with(MediaKind::Video, meta.len(), duration_ms);
    let mut value = json!({
        "file": name,
        "mime": media,
        "bytes": meta.len(),
        "duration": duration_ms
            .map(|ms| mmss((ms / 1000) as u32)),
        "with": "video",
        "in_context": at,
        "limit": limits.video,
        "estimated_tokens": estimated,
    });
    if !gone.is_empty() {
        value["dropped"] = json!(gone
            .iter()
            .map(|item| item.file.clone())
            .collect::<Vec<_>>());
    }
    value["note"] = json!(format!(
        "整段视频已经加进上下文（视频类第 {at} 份，上限 {}）。\n\
         代价说清楚：约 {estimated} token{}——同样这段片子抽 6 帧大约 {} token。\n\
         只在确实要它自己连着看时才这么用；要按秒核对就抽帧（`at`），\
         要帧写到盘上不占上下文就 `add_to_context: false`。",
        limits.video,
        match duration_ms {
            Some(ms) => format!("（{}）", mmss((ms / 1000) as u32)),
            None => String::new(),
        },
        crate::media_tokens::tokens_of_kind(MediaKind::Image, 600 * 1024) * 6,
    ));
    ToolOutcome::Ok {
        text: value.to_string(),
        truncated: false,
    }
}

pub struct MediaFramesTool;

impl Tool for MediaFramesTool {
    fn lane(&self) -> Lane {
        // 抽帧要解码，重；而它与别的读工具不冲突。放 `Read` 那一档串行跑。
        Lane::Read
    }

    fn name(&self) -> &str {
        "Media-Frames"
    }

    fn description(&self) -> &str {
        concat!(
            "视频这一层的**一个**工具，四个用法（`action` 决定用哪个）：\n",
            "  · `action: \"info\"`——这个会话里有哪些视频、各自多长、抽了几张。不用 path 就是全部；\n",
            "  · `action: \"timeline\"`——逐帧时刻表：每张帧覆盖哪一段、哪一段还空着。\n",
            "    可以带 `from` / `to`（秒）只列这一段；一次最多列 40 行，截断时会给出 `next_from` 接着看；\n",
            "  · `action: \"raw\"`——**原始查看**：把这段视频本身加进上下文（整段发给模型）。\n",
            "    只有模型收视频时才成立（收不了会直接报错并说替代做法）；1 分钟就是 6k–18k token，\n",
            "    比抽帧贵一个量级，只在确实要它自己连着看时才用；\n",
            "  · 不写 `action`（默认）——**抽帧**，加进这一轮的上下文，下一次请求就能看到。\n",
            "    配 `add_to_context: false` 就只把帧写到盘上、**不占上下文**：\n",
            "    模型自己能看到视频、只想按秒核对时用这个，别让帧把上下文填满。\n",
            "推荐的顺序：`info` → `timeline`（必要时按范围筛）→ 抽帧 → 看画面；\n",
            "看够了就停，别为了「看全」把整段逐帧列一遍。\n",
            "**模型自己能收视频时也该用这条路**：整段发过去是一次粗略的看，\n",
            "而「第 12 秒那个弹窗写了什么」这种问题，只有按秒抽帧才答得准。\n",
            "path 是会话附件目录里的视频文件名（`/images/xxx.mp4` 或只写 `xxx.mp4`）。\n",
            "**抽哪几帧由你定**（单位都是秒）：\n",
            "  · `at`：点名，例如 `[12, 45, 90]`——知道该看哪一段时用它；\n",
            "  · `from` + `every`：从某一秒起每隔几秒一张，例如 `from=60, every=5, count=6`；\n",
            "  · `every` + `count`：从 0 秒起（默认每 10 秒、6 张）；\n",
            "  · 三个都不给：每 10 秒 6 张。\n",
            "抽帧的回执会写清**哪个文件抽了哪几帧**：每一帧的文件名对着它的时刻（`0:12` 那种写法），\n",
            "以及这一轮上下文里现在有哪几张。\n",
            "抽出来的帧是**图片**，走图片那条路，所有端口都收。\n",
            "只抽画面，不抽音轨：要听里面说了什么，用 `View-Media`（配了转写会走转写）。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "add_to_context": {
                    "type": "boolean",
                    "description": "默认 true：抽出来的帧放进这一轮的上下文（下一次请求就能看到）。设 false 就只写到盘上、不占上下文位——模型自己已经能看视频、只是想按秒核对时用它"
                },
                "action": {
                    "type": "string",
                    "enum": ["info", "timeline", "raw"],
                    "description": "不写 = 抽帧。info = 这个会话里有哪些视频、多长、抽了几张；timeline = 逐帧时刻表（可配 from / to）；raw = 把视频本身加进上下文（要求模型收视频）"
                },
                "path": {
                    "type": "string",
                    "description": "附件目录里的视频文件名，例如 clip.mp4 或 /images/clip.mp4。抽帧时必填；info / timeline 不写就是全部视频"
                },
                "to": {
                    "type": "integer",
                    "description": "只列这个秒之前（不含）的帧，配合 action=timeline 与 from 用",
                    "minimum": 1
                },
                "at": {
                    "type": "array",
                    "items": {"type": "number", "minimum": 0},
                    "description": "点名要哪几秒的画面（秒），例如 [12, 45, 90]。最长 12 个。给了它就忽略 from / every / count",
                    "maxItems": MAX_AT_POINTS
                },
                "from": {
                    "type": "integer",
                    "description": "从第几秒开始抽（默认 0）。配合 every / count 用，例如「从 60 秒起每 5 秒一张」",
                    "minimum": 0
                },
                "every": {
                    "type": "integer",
                    "description": "每隔几秒抽一帧（默认 10）",
                    "minimum": 1,
                    "maximum": 600
                },
                "count": {
                    "type": "integer",
                    "description": "抽几帧（默认 6，上限 12）",
                    "minimum": 1,
                    "maximum": MAX_FRAMES
                }
            },
            "required": ["path"]
        })
    }

    fn capability(&self) -> Capability {
        Capability::WorkspaceRead
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let Some(dir) = ctx.chat_images else {
            return ToolOutcome::failed(
                "这个会话没有附件目录：视频得先发进来（聊天页「＋ → 视频」）",
            );
        };
        // 三个动作走同一个工具（D531）：`info` / `timeline` 只读，`path` 可以不给；
        // 抽帧才需要 `path` 与会话上下文。动作先解析，读的路径再往下走。
        // 要不要把帧放进上下文（默认要）。模型自己能看视频时常常只是"按秒核对一下"，
        // 那时把整段视频的帧塞进上下文只会白占位——设 false 就只写盘、不登记。
        let add_to_context = args
            .get("add_to_context")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let action = args
            .get("action")
            .and_then(Value::as_str)
            .map(|value| value.trim().to_ascii_lowercase())
            .unwrap_or_default();
        let path_arg = args
            .get("path")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty());
        // 这一轮**现在**挂着哪些媒体（只读动作用它标"这张在不在上下文里"）。
        // 抽帧那条路会在这之后重新读一次——那时清单里多了刚登记的那几张。
        let in_context_before: Vec<String> = ctx
            .call_session
            .map(|session| {
                images::list(session)
                    .into_iter()
                    .map(|item| item.file)
                    .collect()
            })
            .unwrap_or_default();
        // `path` 先规整成文件名（两种只读动作与抽帧用的是同一个校验）。
        let target = match path_arg {
            Some(raw) => match file_name_of(raw) {
                Ok(name) => Some(name),
                Err(message) => return ToolOutcome::failed(message),
            },
            None => None,
        };
        match action.as_str() {
            "info" => {
                return crate::media_inspect::info_outcome(
                    dir,
                    &in_context_before,
                    target.as_deref(),
                )
            }
            "raw" => {
                let Some(name) = target else {
                    return ToolOutcome::failed(
                        "原始查看要指定 path：这个会话附件目录里的视频文件名（不知道有哪些就先 `action: \"info\"`）",
                    );
                };
                return raw_outcome(dir, name, ctx);
            }
            "timeline" | "list" => {
                let from = args
                    .get("from")
                    .and_then(Value::as_u64)
                    .map(|value| value.min(24 * 3600) as u32);
                let to = args
                    .get("to")
                    .and_then(Value::as_u64)
                    .map(|value| value.min(24 * 3600) as u32);
                return crate::media_inspect::timeline_outcome(
                    dir,
                    &in_context_before,
                    target.as_deref(),
                    from,
                    to,
                );
            }
            "" => {}
            other => {
                return ToolOutcome::failed(format!(
                    "不认的 action：`{other}`。这一层只有四种用法：\
                     不写（抽帧）/ `info`（视频信息）/ `timeline`（时刻表）/ `raw`（整段视频进上下文）"
                ))
            }
        }
        let Some(session) = ctx.call_session else {
            return ToolOutcome::failed("没有会话上下文：没法登记这些帧（内部错误，不是参数问题）");
        };
        // 抽帧要 path。上面的 `target` 已经规整过一遍，这里直接用——
        // 再调一次 `file_name_of` 只会有第二份同样的错话。
        let Some(name) = target else {
            return ToolOutcome::failed(
                "抽帧要指定 path：这个会话附件目录里的视频文件名（不知道有哪些就先 `action: \"info\"`）",
            );
        };
        // 先看它是不是**媒体**，再看是不是视频。两步分开的理由：`a.png` 这种一眼能认出
        // "你拿错了东西"的，要说清下一步走哪条路；而 `a.zip` 那种才是"格式不认"。
        let Some(media) = media_mime_of(&name) else {
            return ToolOutcome::failed(format!(
                "`{name}` 不是认得的媒体格式：视频收 mp4 / webm / mov / mkv / m4v / 3gp，\
                 图片与音频用 `View-Media`"
            ));
        };
        if !media.starts_with("video/") {
            return ToolOutcome::failed(format!(
                "`{name}` 是 {media}，不是视频。\
                 图片直接用 `View-Media`；音频也用 `View-Media`（配了转写会转成文字）"
            ));
        }
        let mime = media;
        let path = dir.join(&name);
        let meta = match std::fs::metadata(&path) {
            Ok(meta) => meta,
            Err(error) => {
                return ToolOutcome::failed(format!(
                    "读不到 `{}`：{error}。先 list_dir 看一眼这个会话的附件目录里有什么",
                    path.display()
                ))
            }
        };
        if !meta.is_file() {
            return ToolOutcome::failed(format!("`{name}` 不是一个文件"));
        }
        if meta.len() == 0 {
            return ToolOutcome::failed(format!("`{name}` 是空文件（0 字节），抽不出帧"));
        }
        // 抽哪几帧（D530）：`at` 点名 / `from` 起头 / 只给间隔。单位都是秒。
        let plan = match FramePlan::parse(args) {
            Ok(plan) => plan,
            Err(message) => return ToolOutcome::failed(message),
        };

        // 已经抽过的帧：同一段视频第二次调，不该把同样的图再登记一遍
        // （重复发同一张图既费 token 又占位置，`images::add` 那边也是按 id 去重的）。
        let stem = name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(&name);
        let existing = frames_of(session, stem);
        // 登记帧用的是**图片**那一档上限：帧就是图，与 `View-Media` 收进来的图同一份清单。
        let limits = ctx.media_limits;
        let room = images::room_of(ctx.image_temp_limit);
        // 这一层不解码：解码器在平台那边（`MediaMetadataRetriever`）。工具要**等**它把帧
        // 抽出来——等的方式与 `shellask` 同一套：界面每 ~100 ms 轮询一次"哪一条工具在跑"，
        // 看到本工具就抽帧写盘；这里盯着目录，帧出现或出现失败标记就往下走。
        //
        // 为什么等而不是"排队等下一轮"：模型调这个工具的当下就想要画面。让它等一轮，
        // 它只会换个说法再问一遍，多一次往返、多一次计费。
        let wait = wait_for_frames(dir, stem, plan.at.len() as u32, ctx);
        let mut dropped: Vec<String> = Vec::new();
        let mut registered: Vec<String> = Vec::new();
        // `add_to_context: false` 时抽出来但没登记的那些（只写到盘上）。
        let mut on_disk: Vec<String> = Vec::new();
        // 每一帧：文件名 + 时刻 + 字节数。回执里就按这一份逐条写。
        let mut frames: Vec<Value> = Vec::new();
        let mut at = 0usize;
        for (index, seconds) in plan.at.iter().enumerate() {
            let frame_name = FramePlan::frame_name(stem, index);
            let frame_path = dir.join(&frame_name);
            let Ok(frame_meta) = std::fs::metadata(&frame_path) else {
                continue;
            };
            if !frame_meta.is_file() || frame_meta.len() == 0 {
                continue;
            }
            if frame_meta.len() > MAX_FRAME_BYTES {
                return ToolOutcome::failed(format!(
                    "第 {} 帧（`{frame_name}`，{}）{} MB，超过 {} MB 的上限——把 count 调小、或者换一段更短的视频",
                    index + 1,
                    mmss(*seconds),
                    frame_meta.len() / 1024 / 1024,
                    MAX_FRAME_BYTES / 1024 / 1024
                ));
            }
            let id = frame_name
                .rsplit_once('.')
                .map(|(s, _)| s)
                .unwrap_or(&frame_name);
            let mut row = json!({
                "file": frame_name,
                "at": mmss(*seconds),
                "seconds": seconds,
                "bytes": frame_meta.len(),
            });
            if add_to_context {
                let (position, gone) = images::add(
                    session,
                    ContextImage {
                        id: id.to_string(),
                        file: frame_name.clone(),
                        mime: "image/jpeg".to_string(),
                        bytes: frame_meta.len(),
                        kind: MediaKind::Image,
                        duration_ms: None,
                        url: None,
                    },
                    limits,
                    room,
                );
                at = position;
                row["in_context"] = json!(true);
                registered.push(frame_name);
                for item in gone {
                    dropped.push(item.file);
                }
            } else {
                // 只写盘：能按文件名再要回来（`View-Media` 或下一次带 add_to_context=true）。
                row["in_context"] = json!(false);
                on_disk.push(frame_name);
            }
            frames.push(row);
        }

        // 时刻表落一份（D531）：帧名是序号，序号不含时刻，而 `action: "timeline"` 要按序号
        // 报"这一帧覆盖哪一段"。不写这一份，下一轮就只能说"不知道哪张是哪一秒"。
        // 判据是"盘上真有帧"（`registered + on_disk`），不是"登记进上下文了"：
        // `add_to_context: false` 时帧只在盘上，可 `timeline` 一样要按时刻读它们。
        if !frames.is_empty() {
            let plan_row = json!({
                "at": plan.at,
                "mode": plan.mode.as_str(),
            });
            if let Err(error) = std::fs::write(
                dir.join(crate::media_inspect::plan_file(stem)),
                plan_row.to_string(),
            ) {
                // 写不进去不拦这一轮：帧已经进上下文了，缺的只是"以后再来看"的那一份索引。
                eprintln!("[media] 时刻表没写成：{error}");
            }
        }

        // 这一轮上下文里现在挂着哪几张图（含别的视频的帧与用户发的图）：
        // 模型问"我到底看得到什么"时，答案应当是这个，不是"我刚才抽了什么"。
        let in_context: Vec<String> = images::list(session)
            .into_iter()
            .map(|item| item.file)
            .collect();
        let mut value = json!({
            "file": name,
            "mime": mime,
            "bytes": meta.len(),
            "mode": plan.mode.as_str(),
            "asked": plan.at.iter().map(|seconds| mmss(*seconds)).collect::<Vec<_>>(),
            "frames": frames,
            "registered": registered,
            "on_disk": on_disk,
            "add_to_context": add_to_context,
            "already": existing,
            "in_context": at,
            "in_context_files": in_context,
            "limit": limits.image,
            "waited_ms": wait.ms,
        });
        if !dropped.is_empty() {
            value["dropped"] = json!(dropped);
        }
        if frames.is_empty() {
            // 一张都没抽到：原因照实说（解码器不支持这个编码 / 没有画面 / 超时）。
            // 别让它以为成功了——它会把"看过了"写进正文，而画面它其实一眼也没看到。
            let reason = wait.reason.unwrap_or_else(|| {
                format!(
                    "等了 {} 秒也没等到帧（界面那一侧可能没在跑）",
                    frame_wait().as_secs()
                )
            });
            value["note"] = json!(format!(
                "`{name}` 一张帧也没抽到：{reason}\n\
                 换一段 H.264 的 mp4 再试，或者干脆别依赖画面——先说清你只看到了文件名与大小。"
            ));
        } else {
            // 逐条写清"哪个文件、第几秒"：这是这一层唯一能证明"你看的是哪一帧"的东西。
            let lines: Vec<String> = frames
                .iter()
                .map(|frame| {
                    format!(
                        "  {} → {}",
                        frame["file"].as_str().unwrap_or(""),
                        frame["at"].as_str().unwrap_or("")
                    )
                })
                .collect();
            let mut note = format!(
                "`{name}` 抽了 {} 帧（{}）：\n{}\n{}",
                frames.len(),
                match (plan.mode, gap_of(&plan)) {
                    (PlanMode::Points, _) => "按你点名的时刻".to_string(),
                    (_, 0) => "只抽了 1 张".to_string(),
                    (PlanMode::From, gap) => format!(
                        "从 {} 起每 {} 秒一张",
                        mmss(plan.at.first().copied().unwrap_or(0)),
                        gap
                    ),
                    (PlanMode::Span, gap) => format!("每 {gap} 秒一张，从头开始"),
                    (PlanMode::Default, gap) => format!("默认每 {gap} 秒一张，从头开始"),
                },
                lines.join("\n"),
                if add_to_context {
                    "已经加进这一轮的上下文：**同一条回答里的下一次请求**就会带上它们。"
                } else {
                    "**没有放进上下文**（`add_to_context: false`）：它们只在盘上。\n\
                     要看某一张就再调一次带 `at` 且 `add_to_context: true`，\
                     或者用 `View-Media` 按文件名拉单张——别为了看一眼把整段都塞进上下文。"
                }
            );
            if add_to_context {
                note.push_str(&format!(
                    "\n现在这一轮上下文里的媒体一共 {} 份：{}",
                    in_context.len(),
                    in_context.join("、")
                ));
            } else if !on_disk.is_empty() {
                note.push_str(&format!(
                    "\n盘上这几张（不进上下文）：{}",
                    on_disk.join("、")
                ));
            }
            if !dropped.is_empty() {
                note.push_str(&format!(
                    "（满了，挤掉了：{}）",
                    dropped
                        .iter()
                        .map(|file| file.as_str())
                        .collect::<Vec<_>>()
                        .join("、")
                ));
            }
            note.push_str("\n只抽了画面，没有音轨——要听里面说了什么，用 `View-Media` 拉这段视频。");
            value["note"] = json!(note);
        }
        ToolOutcome::Ok {
            text: value.to_string(),
            truncated: false,
        }
    }
}

/// 等帧出现的结果：等了多久、失败原因（`None` = 至少抽到了一张，或者本来就有）。
struct Waited {
    ms: u64,
    reason: Option<String>,
}

/// 失败标记的文件名：`<视频名>-frames.txt`，内容是一句原因。
///
/// 为什么用文件而不是回调：两侧共用一个目录，`shellask` 那套 Condvar 要事先把
/// "谁在等"登记进一张表并新增一个 FFI 面；而这里只需要知道"完了没有、成没成"，
/// 文件是最小的那一份协议。界面写、这里读，谁先谁后都不会错。
fn fail_marker(stem: &str) -> String {
    format!("{stem}-frames.txt")
}

/// 盯着目录等帧。规则：
///
/// - 已经有帧（或 `want` 张全在）→ 立刻返回；
/// - 出现失败标记 → 读那句原因，立刻返回；
/// - 都没有 → 每 100 ms 看一眼，最多 [`FRAME_WAIT`]。
///
/// 已经开始抽的那几张也算：界面是一张一张写的，等到第一张就能往下走，不必等满。
fn wait_for_frames(dir: &Path, stem: &str, want: u32, ctx: &ToolContext<'_>) -> Waited {
    let started = std::time::Instant::now();
    let deadline = started + frame_wait();
    let marker = dir.join(fail_marker(stem));
    let count = |want: u32| -> usize {
        (1..=want)
            .filter(|index| {
                let path = dir.join(format!("{stem}-f{index:02}.jpg"));
                std::fs::metadata(path)
                    .map(|meta| meta.len() > 0)
                    .unwrap_or(false)
            })
            .count()
    };
    loop {
        // 用户按了停：立刻收手，别把这一轮拖满 20 秒。
        if ctx.call.map(|call| call.cancelled()).unwrap_or(false) {
            return Waited {
                ms: started.elapsed().as_millis() as u64,
                reason: Some("这一轮被停掉了，帧没抽完".into()),
            };
        }
        let have = count(want);
        // 完成标记：界面那边抽完了（成功也会写，内容空）。**这一条必须先看**——
        // 一段 5 秒的视频按每 10 秒抽只会出 1 帧，等"抽满 want 张"会白等到超时。
        if let Ok(text) = std::fs::read_to_string(&marker) {
            let reason = text.trim().to_string();
            let _ = std::fs::remove_file(&marker);
            let failed = have == 0;
            return Waited {
                ms: started.elapsed().as_millis() as u64,
                reason: if failed {
                    Some(if reason.is_empty() {
                        "这段视频一帧也没解出来（编码可能不受支持）".to_string()
                    } else {
                        reason
                    })
                } else {
                    None
                },
            };
        }
        if have as u32 >= want {
            return Waited {
                ms: started.elapsed().as_millis() as u64,
                reason: None,
            };
        }
        if std::time::Instant::now() >= deadline {
            return Waited {
                ms: started.elapsed().as_millis() as u64,
                reason: Some(format!(
                    "等了 {} 秒，界面那一侧没有回应（可能没在抽帧，也可能这台机器解不开这段视频）",
                    frame_wait().as_secs()
                )),
            };
        }
        std::thread::sleep(POLL);
    }
}

/// 已经登记在清单里的、属于这段视频的帧（按加入顺序）。重复调用时让模型知道"这些你看过了"。
pub(crate) fn frames_of(session: &str, stem: &str) -> Vec<String> {
    let prefix = format!("{stem}-f");
    images::list(session)
        .into_iter()
        .filter(|item| item.kind == MediaKind::Image && item.id.starts_with(&prefix))
        .map(|item| item.file)
        .collect()
}

/// `/images/a.mp4`、`/chat/images/a.mp4` 与 `a.mp4` 都收；带目录的、带 `..` 的一律拒。
pub(crate) fn file_name_of(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("path 是空的".into());
    }
    let rest = trimmed
        .strip_prefix("/images/")
        .or_else(|| trimmed.strip_prefix("images/"))
        .or_else(|| trimmed.strip_prefix("/chat/images/"))
        .unwrap_or(trimmed);
    if rest.is_empty() || rest.contains('/') || rest.contains('\\') || rest.contains("..") {
        return Err(format!(
            "path 只能是附件目录里的**文件名**（`clip.mp4` 或 `/images/clip.mp4`），拿到的是 `{raw}`"
        ));
    }
    Ok(rest.to_string())
}

/// 扩展名 → mime。**四类都认**，因为要区分两种失败：
///
/// - `a.png`：认得出是图片 → 说"这不是视频，图片用 `View-Media`"；
/// - `a.zip`：认不出 → 说"格式不认"。
///
/// 另一种做法是只认视频扩展名，把图片也归进"格式不认"——那会让模型拿着图来试第二次。
pub(crate) fn media_mime_of(name: &str) -> Option<&'static str> {
    let ext = Path::new(name).extension()?.to_str()?.to_ascii_lowercase();
    Some(match ext.as_str() {
        // 视频
        "mp4" | "m4v" => "video/mp4",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "3gp" => "video/3gpp",
        // 图片（只为把"拿错了"与"不认得"分开）
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "webp" => "image/webp",
        "gif" => "image/gif",
        // 音频
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "m4a" => "audio/mp4",
        "ogg" | "opus" => "audio/ogg",
        "flac" => "audio/flac",
        // 文档
        "pdf" => "application/pdf",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::policy::AssistantPolicy;

    /// 单测里把等待压到几十毫秒：否则"没抽到"那几条每条都要真等 20 秒。
    fn fast() {
        FRAME_WAIT_MS.store(120, std::sync::atomic::Ordering::Relaxed);
    }

    /// 界面那一侧干完活时写的那一份：内容空 = 成功，有内容 = 失败原因。
    fn done(dir: &std::path::Path, stem: &str, reason: &str) {
        std::fs::write(dir.join(fail_marker(stem)), reason).unwrap();
    }

    /// 只读绑定：`WorkspaceRead` 就这一条路能开。
    fn policy() -> AssistantPolicy {
        AssistantPolicy::locked_down()
            .with_binding(crate::policy::WorkspaceBinding::read_only("w-frames"))
    }

    fn tool() -> MediaFramesTool {
        MediaFramesTool
    }

    #[test]
    fn the_extension_table_separates_video_from_everything_else() {
        assert_eq!(media_mime_of("a.mp4"), Some("video/mp4"));
        assert_eq!(media_mime_of("a.MOV"), Some("video/quicktime"));
        assert_eq!(media_mime_of("a.mkv"), Some("video/x-matroska"));
        // 认得出是图片 / 音频，但**不是**视频：调用点据此说"拿错了"而不是"格式不认"
        assert_eq!(media_mime_of("a.png"), Some("image/png"));
        assert_eq!(media_mime_of("a.mp3"), Some("audio/mpeg"));
        assert_eq!(media_mime_of("a.zip"), None);
        assert_eq!(media_mime_of("noext"), None);
    }

    #[test]
    fn path_must_be_a_bare_file_name() {
        assert_eq!(file_name_of("/images/a.mp4").unwrap(), "a.mp4");
        assert_eq!(file_name_of("images/a.mp4").unwrap(), "a.mp4");
        assert_eq!(file_name_of("/chat/images/a.mp4").unwrap(), "a.mp4");
        assert_eq!(file_name_of("a.mp4").unwrap(), "a.mp4");
        assert!(file_name_of("").is_err());
        assert!(file_name_of("../a.mp4").is_err());
        assert!(file_name_of("/images/sub/a.mp4").is_err());
    }

    #[test]
    fn a_picture_is_refused_with_the_right_next_step() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-pic");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("a.png"), b"x").unwrap();
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-pic"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "a.png"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("不是视频"), "{text}");
        // 要给出下一步（哪条路才对），不是只说"不行"
        assert!(text.contains("`View-Media`"), "要指出下一步: {text}");
    }

    #[test]
    fn a_missing_video_says_where_to_look() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-missing");
        let _ = std::fs::create_dir_all(&dir);
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-missing"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "nope.mp4"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("读不到"), "{text}");
        assert!(text.contains("list_dir"), "要给出路: {text}");
    }

    #[test]
    fn an_empty_video_is_refused() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-empty");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("empty.mp4"), b"").unwrap();
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-empty"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "empty.mp4"}), &ctx);
        assert!(outcome.text().contains("空文件"), "{}", outcome.text());
    }

    #[test]
    fn frames_already_on_disk_are_registered_and_named_after_the_video() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-ok");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip.mp4"), vec![0u8; 2048]).unwrap();
        // 两张帧已经在盘上（界面那一侧抽好的）
        std::fs::write(dir.join("clip-f01.jpg"), vec![1u8; 1024]).unwrap();
        std::fs::write(dir.join("clip-f02.jpg"), vec![2u8; 1024]).unwrap();
        // 视频只抽得出 2 张（短片 / count 要 4 张但只够 2 张）：界面写完标记就算完
        done(&dir, "clip", "");
        let session = "s-frames-ok";
        let _ = images::clear(session);
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some(session),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "clip.mp4", "count": 4}), &ctx);
        let text = outcome.text();
        assert!(text.contains("clip-f01.jpg"), "{text}");
        assert!(text.contains("clip-f02.jpg"), "{text}");
        // 每一帧都要带上它自己的时刻（count=4 → 第 0 张 0:00、第 1 张 0:10）
        assert!(text.contains("0:00"), "要写清哪一帧是哪一秒: {text}");
        assert!(text.contains("0:10"), "要写清哪一帧是哪一秒: {text}");
        // 没抽到的两张不该被写成"已经加进去了"
        assert!(!text.contains("clip-f03.jpg"), "{text}");
        let listed = images::list(session);
        assert_eq!(listed.len(), 2, "{listed:?}");
        assert!(listed.iter().all(|item| item.kind == MediaKind::Image));
        let _ = images::clear(session);
    }

    #[test]
    fn nothing_on_disk_says_who_will_do_it() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-queue");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("bare.mp4"), vec![0u8; 1024]).unwrap();
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-queue"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "bare.mp4"}), &ctx);
        let text = outcome.text();
        // 关键：不能写成"已经抽好了"，要说清等的是谁
        assert!(!text.contains("已经把"), "{text}");
        assert!(text.contains("一张帧也没抽到"), "{text}");
        assert!(text.contains("界面那一侧"), "{text}");
    }

    // ---- 时刻表（D530）----

    #[test]
    fn at_points_win_over_every_and_count() {
        let plan = FramePlan::parse(&json!({"at": [12, 45, 90], "every": 3, "count": 2})).unwrap();
        assert_eq!(plan.at, vec![12, 45, 90]);
        assert_eq!(plan.mode, PlanMode::Points);
        // `at` 里给了什么就是什么，`every` / `count` 一个都不掺
        assert!(!plan.at.contains(&0));
    }

    #[test]
    fn at_accepts_fractions_and_drops_duplicates_but_keeps_order() {
        let plan = FramePlan::parse(&json!({"at": [90, 12.7, 12, 45.2]})).unwrap();
        assert_eq!(plan.at, vec![90, 12, 45], "12.7 与 12 落在同一秒，只留一个");
        assert_eq!(plan.mode, PlanMode::Points);
    }

    #[test]
    fn at_that_is_not_a_list_of_numbers_is_refused_with_a_name() {
        let error = FramePlan::parse(&json!({"at": "12,45"})).unwrap_err();
        assert!(error.contains("数组"), "{error}");
        let error = FramePlan::parse(&json!({"at": [12, "x"]})).unwrap_err();
        assert!(error.contains("第 2 个"), "要点名是哪一个: {error}");
        let error = FramePlan::parse(&json!({"at": [-3]})).unwrap_err();
        assert!(error.contains("负数"), "{error}");
        let error = FramePlan::parse(&json!({"at": []})).unwrap_err();
        assert!(error.contains("空数组"), "{error}");
    }

    #[test]
    fn at_is_capped_so_a_whole_video_cannot_be_listed_frame_by_frame() {
        let many: Vec<u32> = (0..14).collect();
        let error = FramePlan::parse(&json!({"at": many})).unwrap_err();
        assert!(error.contains("14"), "{error}");
        assert!(error.contains("12"), "{error}");
    }

    #[test]
    fn from_starts_later_and_every_shifts_the_whole_table() {
        let plan = FramePlan::parse(&json!({"from": 60, "every": 5, "count": 3})).unwrap();
        assert_eq!(plan.at, vec![60, 65, 70]);
        assert_eq!(plan.mode, PlanMode::From);
        assert_eq!(gap_of(&plan), 5);
    }

    #[test]
    fn every_and_count_without_from_start_at_zero() {
        let plan = FramePlan::parse(&json!({"every": 2, "count": 4})).unwrap();
        assert_eq!(plan.at, vec![0, 2, 4, 6]);
        assert_eq!(plan.mode, PlanMode::Span);
    }

    #[test]
    fn nothing_given_falls_back_to_ten_seconds_six_frames() {
        let plan = FramePlan::parse(&json!({})).unwrap();
        assert_eq!(plan.at, vec![0, 10, 20, 30, 40, 50]);
        assert_eq!(plan.mode, PlanMode::Default);
    }

    #[test]
    fn count_and_every_are_clamped_not_rejected() {
        let plan = FramePlan::parse(&json!({"count": 99, "every": 9999})).unwrap();
        assert_eq!(plan.at.len(), MAX_FRAMES as usize, "count 压到硬顶");
        assert_eq!(gap_of(&plan), 600, "every 压到 600 秒");
    }

    #[test]
    fn frame_names_are_ordinals_and_seconds_are_looked_up_by_them() {
        let plan = FramePlan::parse(&json!({"at": [12, 45]})).unwrap();
        assert_eq!(FramePlan::frame_name("clip", 0), "clip-f01.jpg");
        assert_eq!(FramePlan::frame_name("clip", 1), "clip-f02.jpg");
        assert_eq!(plan.seconds_of(0), Some(12));
        assert_eq!(plan.seconds_of(1), Some(45));
        assert_eq!(plan.seconds_of(2), None);
    }

    #[test]
    fn mmss_is_what_the_receipt_writes() {
        assert_eq!(mmss(0), "0:00");
        assert_eq!(mmss(12), "0:12");
        assert_eq!(mmss(90), "1:30");
        assert_eq!(mmss(3600), "60:00");
    }

    #[test]
    fn add_to_context_false_writes_frames_but_leaves_the_list_alone() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-dry");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip.mp4"), vec![0u8; 2048]).unwrap();
        // 界面那一侧抽好的两张（真机上由 `FrameQueue` 写）
        std::fs::write(dir.join("clip-f01.jpg"), vec![1u8; 512]).unwrap();
        std::fs::write(dir.join("clip-f02.jpg"), vec![2u8; 512]).unwrap();
        done(&dir, "clip", "");
        let session = "s-frames-dry";
        let _ = images::clear(session);
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some(session),
            ..ctx
        };
        let outcome = tool().invoke(
            &json!({"path": "clip.mp4", "at": [0, 10], "add_to_context": false}),
            &ctx,
        );
        let text = outcome.text();
        // 帧确实抽到了（回执里列出文件名与时刻）
        assert!(text.contains("clip-f01.jpg"), "{text}");
        assert!(text.contains("0:00"), "{text}");
        // 但清单里一张都没多
        assert!(images::list(session).is_empty(), "不该登记进上下文");
        // 而且要说清楚"没放进上下文"，不然它会以为看过了
        assert!(text.contains("没有放进上下文"), "{text}");
        assert!(
            text.contains("add_to_context"),
            "要给出再要一次的办法: {text}"
        );
        // 时刻表照写：盘上有帧，timeline 才读得出"哪一张是哪一秒"
        assert!(crate::media_inspect::read_plan(&dir, "clip").is_some());
        let _ = images::clear(session);
    }

    #[test]
    fn add_to_context_defaults_to_true_and_registers() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-register");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip.mp4"), vec![0u8; 2048]).unwrap();
        std::fs::write(dir.join("clip-f01.jpg"), vec![1u8; 512]).unwrap();
        done(&dir, "clip", "");
        let session = "s-frames-register";
        let _ = images::clear(session);
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some(session),
            ..ctx
        };
        // 不给 add_to_context：默认进上下文
        let outcome = tool().invoke(&json!({"path": "clip.mp4", "at": [0]}), &ctx);
        assert!(
            outcome.text().contains("已经加进这一轮的上下文"),
            "{}",
            outcome.text()
        );
        assert_eq!(images::list(session).len(), 1);
        let _ = images::clear(session);
    }

    /// `action: "raw"` 在**收视频的模型**上：登记进清单，带上时长与 token 估算。
    #[test]
    fn raw_adds_the_video_when_the_model_takes_video() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-raw-ok");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip.mp4"), vec![0u8; 4096]).unwrap();
        // 平台抽过一次帧，顺手记下了时长
        std::fs::write(
            dir.join(crate::media_inspect::meta_file("clip")),
            r#"{"duration_ms":92000}"#,
        )
        .unwrap();
        let session = "s-frames-raw-ok";
        let _ = images::clear(session);
        let policy = policy();
        let mut caps = crate::provider::ProviderCapabilities::conservative();
        caps.video = true;
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some(session),
            media: Some(&caps),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "clip.mp4", "action": "raw"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("整段视频已经加进上下文"), "{text}");
        // 时长与 token 估算都要写出来：用户要拿它跟"抽 6 帧"比
        assert!(text.contains("1:32"), "{text}");
        assert!(text.contains("estimated_tokens"), "{text}");
        let listed = images::list(session);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].kind, MediaKind::Video);
        // 时长跟着进清单：预算那一层按它算，不必拿字节猜
        assert_eq!(listed[0].duration_ms, Some(92_000));
        let _ = images::clear(session);
    }

    /// 模型不收视频：报错并给替代做法，**不登记**。
    #[test]
    fn raw_refuses_when_the_model_cannot_take_video() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-raw-refuse");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip.mp4"), vec![0u8; 4096]).unwrap();
        let session = "s-frames-raw-refuse";
        let _ = images::clear(session);
        let policy = policy();
        let caps = crate::provider::ProviderCapabilities::openai_like();
        assert!(!caps.video, "前提：这一档不收视频");
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some(session),
            media: Some(&caps),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "clip.mp4", "action": "raw"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("收不了视频"), "{text}");
        assert!(text.contains("抽几帧"), "要给出替代做法: {text}");
        assert!(text.contains("Gemini"), "要点名换哪一类模型: {text}");
        assert!(
            images::list(session).is_empty(),
            "收不了就不该登记——登记了发不出去，用户会以为它看过了"
        );
    }

    #[test]
    fn raw_requires_a_path_and_a_video() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-raw-arg");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("a.png"), b"x").unwrap();
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-raw-arg"),
            ..ctx
        };
        // 没有 path
        let outcome = tool().invoke(&json!({"action": "raw"}), &ctx);
        assert!(outcome.text().contains("要指定 path"), "{}", outcome.text());
        // 拿图片来当视频
        let outcome = tool().invoke(&json!({"path": "a.png", "action": "raw"}), &ctx);
        assert!(outcome.text().contains("不是视频"), "{}", outcome.text());
    }

    #[test]
    fn an_unknown_action_names_the_four_usages() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-action");
        let _ = std::fs::create_dir_all(&dir);
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-action"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"action": "preview", "path": "clip.mp4"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("info"), "{text}");
        assert!(text.contains("timeline"), "{text}");
        assert!(text.contains("raw"), "{text}");
    }

    #[test]
    fn a_failure_marker_is_repeated_verbatim() {
        fast();
        let dir = std::env::temp_dir().join("nmoi-frames-test-fail");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("bad.mp4"), vec![0u8; 1024]).unwrap();
        done(&dir, "bad", "这个编码这台机器解不了（HEVC）");
        let policy = policy();
        let ctx = ToolContext::new(&policy, None);
        let ctx = ToolContext {
            chat_images: Some(&dir),
            call_session: Some("s-frames-fail"),
            ..ctx
        };
        let outcome = tool().invoke(&json!({"path": "bad.mp4"}), &ctx);
        let text = outcome.text();
        assert!(text.contains("HEVC"), "原因要原样转述: {text}");
        // 标记读过就删：下一次调用不该还看到上一轮的失败
        assert!(!dir.join(fail_marker("bad")).exists());
    }
}
