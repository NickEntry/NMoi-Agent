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
use crate::tools::{required_str, Lane, Tool, ToolContext, ToolOutcome};

/// 一次最多抽几帧。6 帧覆盖 1 分钟（10 秒一帧），够回答"这段视频里有什么"；
/// 再多就是拿上下文换分辨率，而用户要的通常不是那个。
pub const MAX_FRAMES: u32 = 12;
pub const DEFAULT_FRAMES: u32 = 6;

/// 抽帧的默认间隔：每 10 秒一帧。
pub const DEFAULT_EVERY_SECONDS: u32 = 10;

/// 抽一张帧的上限：与图片同一档（Anthropic 的 5 MB，最弱的那家）。
const MAX_FRAME_BYTES: u64 = 5 * 1024 * 1024;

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
            "把一段视频抽成几张图，加进**这一轮的上下文**——下一次请求你就能看到它们。\n",
            "什么时候用：模型收不了视频（`View-Media` 会直接告诉你），但你想知道画面里有什么；\n",
            "或者一段视频太长，整段发进去太贵。\n",
            "path 是会话附件目录里的视频文件名（`/images/xxx.mp4` 或只写 `xxx.mp4`）。\n",
            "默认每 10 秒抽一帧、最多 6 帧；`every` 改间隔（秒），`count` 改张数（1–12）。\n",
            "抽出来的帧是**图片**，走图片那条路，所有端口都收。\n",
            "它不返回画面内容——内容给模型看，加进来之后在下一轮里就能看到。\n",
            "只抽画面，不抽音轨：要听里面说了什么，用 `View-Media`（配了转写会走转写）。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "附件目录里的视频文件名，例如 clip.mp4 或 /images/clip.mp4"
                },
                "every": {
                    "type": "integer",
                    "description": "每隔几秒抽一帧（默认 10）",
                    "minimum": 1
                },
                "count": {
                    "type": "integer",
                    "description": "最多抽几帧（默认 6，上限 12）",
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
        let Some(session) = ctx.call_session else {
            return ToolOutcome::failed("没有会话上下文：没法登记这些帧（内部错误，不是参数问题）");
        };
        let raw = match required_str(args, "path") {
            Ok(raw) => raw,
            Err(outcome) => return outcome,
        };
        let name = match file_name_of(&raw) {
            Ok(name) => name,
            Err(message) => return ToolOutcome::failed(message),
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
        let wait = wait_for_frames(dir, stem, count, ctx);
        let mut dropped: Vec<String> = Vec::new();
        let mut registered: Vec<String> = Vec::new();
        let mut at = 0usize;
        for index in 0..count {
            let frame_name = format!("{stem}-f{:02}.jpg", index + 1);
            let frame_path = dir.join(&frame_name);
            let Ok(frame_meta) = std::fs::metadata(&frame_path) else {
                continue;
            };
            if !frame_meta.is_file() || frame_meta.len() == 0 {
                continue;
            }
            if frame_meta.len() > MAX_FRAME_BYTES {
                return ToolOutcome::failed(format!(
                    "第 {} 帧（`{frame_name}`）{} MB，超过 {} MB 的上限——把 count 调小、或者换一段更短的视频",
                    index + 1,
                    frame_meta.len() / 1024 / 1024,
                    MAX_FRAME_BYTES / 1024 / 1024
                ));
            }
            let id = frame_name
                .rsplit_once('.')
                .map(|(s, _)| s)
                .unwrap_or(&frame_name);
            let (position, gone) = images::add(
                session,
                ContextImage {
                    id: id.to_string(),
                    file: frame_name.clone(),
                    mime: "image/jpeg".to_string(),
                    bytes: frame_meta.len(),
                    kind: MediaKind::Image,
                    duration_ms: None,
                },
                limits,
                room,
            );
            at = position;
            registered.push(frame_name);
            for item in gone {
                dropped.push(item.file);
            }
        }

        let mut value = json!({
            "file": name,
            "mime": mime,
            "bytes": meta.len(),
            "every_seconds": every,
            "asked_frames": count,
            "registered": registered,
            "already": existing,
            "in_context": at,
            "limit": limits.image,
            "waited_ms": wait.ms,
        });
        if !dropped.is_empty() {
            value["dropped"] = json!(dropped);
        }
        if registered.is_empty() {
            // 一张都没抽到：原因照实说（解码器不支持这个编码 / 没有画面 / 超时）。
            // 别让它以为成功了——它会把"看过了"写进正文，而画面它其实一眼也没看到。
            let reason = wait.reason.unwrap_or_else(|| {
                format!(
                    "等了 {} 秒也没等到帧（界面那一侧可能没在跑）",
                    frame_wait().as_secs()
                )
            });
            value["note"] = json!(format!(
                "一张帧也没抽到：{reason}\n\
                 换一段 H.264 的 mp4 再试，或者干脆别依赖画面——先说清你只看到了文件名与大小。"
            ));
        } else {
            value["note"] = json!(format!(
                "已经把 {} 张帧加进上下文（每 {every} 秒一张）。**同一条回答里的下一次请求**就会带上它们。\n\
                 只抽了画面，没有音轨——要听里面说了什么，用 `View-Media` 拉这段视频。",
                registered.len()
            ));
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
fn frames_of(session: &str, stem: &str) -> Vec<String> {
    let prefix = format!("{stem}-f");
    images::list(session)
        .into_iter()
        .filter(|item| item.kind == MediaKind::Image && item.id.starts_with(&prefix))
        .map(|item| item.file)
        .collect()
}

/// `/images/a.mp4`、`/chat/images/a.mp4` 与 `a.mp4` 都收；带目录的、带 `..` 的一律拒。
fn file_name_of(raw: &str) -> Result<String, String> {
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
fn media_mime_of(name: &str) -> Option<&'static str> {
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
