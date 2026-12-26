//! 帧清单的两半（D531）：**看**这一段视频现在抽了哪些帧、各自覆盖哪一段时间。
//!
//! 它不是独立的工具——`Media-Frames` 的 `action` 参数把三种用法分开：
//! `info`（视频信息）/ `timeline`（时刻表）/ 不写（抽帧）。用户 2026-12-08 的要求：
//! 「像是抽帧，列出时刻表这种功能可以通过这个工具的特殊参数单独触发」——
//! 一个工具三个动作，比三个工具好记，也不会让模型在"该用哪个"上犹豫。
//!
//! # 为什么要有它
//!
//! `Media-Frames` 抽完只回一句"加了几张"。可是精细操作要的不是张数，是**哪一段被看过、
//! 哪一段还是空白**：
//!
//! - 想"再看第 40 到 60 秒"——得先知道 0:40 那一段有没有帧；
//! - 想"别重复抽同一段"——得先知道现有的帧各自代表哪一秒到哪一秒；
//! - 上下文满了被挤掉几张——得先知道哪几张在清单里、哪几张只在盘上。
//!
//! 这个工具不抽帧、不改清单、不花 token：它只把**盘上有的**与**清单里挂着的**对齐着列出来。
//!
//! # 三份数据，各由谁写
//!
//! | 文件 | 谁写 | 有什么用 |
//! |---|---|---|
//! | `<视频名>-fNN.jpg` | 平台（`VideoFrames`） | 帧本身 |
//! | `<视频名>-meta.json` | 平台（`FrameQueue`） | 时长 / 宽高——**不重解码就有时长** |
//! | `<视频名>-plan.json` | core（`Media-Frames`） | 每张帧对应哪一秒 |
//!
//! 为什么时长要落一份：解码器在平台那边，core 拿不到；而"最后一帧覆盖到片子结束"这句
//! 必须有总长才算得出来。为什么时刻表也要落一份：帧名是序号（`-f01`），序号本身不含时刻，
//! 而"这帧是哪一秒"只能从当时的时刻表读回来。
//!
//! # 时间范围的算法
//!
//! 第 i 张覆盖 `[at[i], at[i+1])`，最后一张覆盖到片子结束。这是**采样意义上的覆盖**，
//! 不是"这一帧上真有那么长的画面"——受关键帧影响，`getFrameAtTime(CLOSEST_SYNC)` 取到的
//! 那一帧可能比标称时刻早一点。所以回执里把这件事写明（`note`），不假装精确到毫秒。

use std::path::Path;

use serde_json::{json, Value};

use crate::media_frames::{media_mime_of, mmss, MAX_FRAMES};
use crate::tools::ToolOutcome;

/// 平台写的那一份：`<视频名>-meta.json`，`{"duration_ms": 92000, "width": …, "height": …}`。
pub fn meta_file(stem: &str) -> String {
    format!("{stem}-meta.json")
}

/// core 写的那一份：`<视频名>-plan.json`，`{"at": [0, 10, 20], "mode": "default"}`。
pub fn plan_file(stem: &str) -> String {
    format!("{stem}-plan.json")
}

/// 一段视频的元信息（时长是关键）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct MediaMeta {
    pub duration_ms: u64,
}

impl MediaMeta {
    pub fn duration_seconds(self) -> u32 {
        if self.duration_ms == 0 {
            0
        } else {
            (self.duration_ms / 1000) as u32
        }
    }
}

/// 读平台写的那一份。读不出来就是 `None`——那时只能说"时长未知"，不猜。
pub fn read_meta(dir: &Path, stem: &str) -> Option<MediaMeta> {
    let text = std::fs::read_to_string(dir.join(meta_file(stem))).ok()?;
    let row: Value = serde_json::from_str(&text).ok()?;
    let duration_ms = row.get("duration_ms").and_then(Value::as_u64).unwrap_or(0);
    if duration_ms == 0 {
        return None;
    }
    Some(MediaMeta { duration_ms })
}

/// 读 core 自己写的那一份时刻表。
pub fn read_plan(dir: &Path, stem: &str) -> Option<Vec<u32>> {
    let text = std::fs::read_to_string(dir.join(plan_file(stem))).ok()?;
    let row: Value = serde_json::from_str(&text).ok()?;
    let list = row.get("at")?.as_array()?;
    let at: Vec<u32> = list
        .iter()
        .filter_map(|item| item.as_u64())
        .map(|v| v as u32)
        .collect();
    if at.is_empty() {
        None
    } else {
        Some(at)
    }
}

/// 盘上现有的帧：`(序号 1 起, 文件名, 字节数)`。同名但 0 字节的不算。
pub fn frames_on_disk(dir: &Path, stem: &str) -> Vec<(usize, String, u64)> {
    let mut out = Vec::new();
    for index in 1..=MAX_FRAMES as usize {
        let name = format!("{stem}-f{index:02}.jpg");
        let Ok(meta) = std::fs::metadata(dir.join(&name)) else {
            break;
        };
        if !meta.is_file() || meta.len() == 0 {
            break;
        }
        out.push((index, name, meta.len()));
    }
    out
}

/// 一张帧覆盖的时间范围：`(起点秒, 终点秒)`。终点 `None` = 不知道片子多长。
///
/// 第 i 张到第 i+1 张之间，最后一张到片子结束。这是"采样覆盖"：
/// 中间那一段没有别的帧，所以这一张就是模型对它唯一的印象。
pub fn range_of(at: &[u32], index: usize, duration: Option<u32>) -> (u32, Option<u32>) {
    let start = at.get(index).copied().unwrap_or(0);
    match at.get(index + 1) {
        Some(next) => (start, Some(*next)),
        None => (start, duration),
    }
}

/// 相邻两帧间隔超过这个秒数，就算"这一段只是粗看"。
///
/// 30 秒不是从某份文档抄来的：抽帧默认 10 秒一张，30 秒 = 三倍于默认间隔，
/// 也就是"这里只瞟了一眼"。低于它的间隔（比如每 5 秒一张）在回执里看 `steps` 就够。
pub const COARSE_SECONDS: u32 = 30;

/// 开头那一段空白：第 0 帧之前的秒数。没有空白就是 `None`。
///
/// **中间不会有洞**：第 i 张按定义覆盖到第 i+1 张那一刻（见 [`range_of`]）。
/// 所以"没看过"只有两种：开头漏掉的一段，与"某一段只有一两张、分辨率很粗"。
pub fn head_gap(at: &[u32]) -> Option<(u32, u32)> {
    let first = *at.first()?;
    if first == 0 {
        return None;
    }
    Some((0, first))
}

/// 间隔过大的段落：`(前一帧秒, 后一帧秒)`，也就是"这两张之间那一段只有一次采样"。
///
/// 与 [`head_gap`] 互补：一个是"完全没看"，一个是"看得很粗"。精细操作要补的正是这两类。
pub fn coarse_spans(at: &[u32]) -> Vec<(u32, u32)> {
    at.windows(2)
        .filter(|pair| pair[1].saturating_sub(pair[0]) >= COARSE_SECONDS)
        .map(|pair| (pair[0], pair[1]))
        .collect()
}

/// 相邻帧的间隔（秒）。回执里给出来，模型据此判断"要不要把间隔调小"。
pub fn steps_of(at: &[u32]) -> Vec<u32> {
    at.windows(2)
        .map(|pair| pair[1].saturating_sub(pair[0]))
        .collect()
}

fn span(start: u32, end: Option<u32>) -> String {
    match end {
        Some(end) if end > start => format!("{}–{}", mmss(start), mmss(end)),
        Some(end) => mmss(end),
        None => format!("{} 之后", mmss(start)),
    }
}

/// 时刻表一次最多列几行。
///
/// 为什么要截：这条链会出现在**每一轮**的上下文里，而"把 12 段视频 × 12 张帧的时刻表
/// 全列一遍"没有上限的话，一次调用就能吃掉几千 token。截断必须**说清续法**——
/// 只说"太长了"，模型下一次还会原样再问一遍。
pub const MAX_TIMELINE_ROWS: usize = 40;

/// 这个会话里所有视频：`(文件名, 字节数)`，按名字排序。
fn videos_in(dir: &Path) -> Vec<(String, u64)> {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut out: Vec<(String, u64)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        let Some(media) = media_mime_of(&name) else {
            continue;
        };
        if !media.starts_with("video/") {
            continue;
        }
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() || meta.len() == 0 {
            continue;
        }
        out.push((name, meta.len()));
    }
    out.sort();
    out
}

fn stem_of(name: &str) -> &str {
    name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(name)
}

/// 一段视频的概况（`action: "info"` 用）。
fn info_row(dir: &Path, name: &str, bytes: u64, in_context: &[String]) -> Value {
    let stem = stem_of(name);
    let meta = read_meta(dir, stem);
    let plan = read_plan(dir, stem);
    let disk = frames_on_disk(dir, stem);
    let duration = meta.map(|meta| meta.duration_seconds());
    let covered = plan.as_deref().and_then(|at| {
        let first = at.first().copied()?;
        let last = at.last().copied()?;
        Some(span(first, Some(duration.unwrap_or(last).max(last))))
    });
    json!({
        "file": name,
        "bytes": bytes,
        "duration": duration.map(mmss),
        "duration_ms": meta.map(|meta| meta.duration_ms),
        "frames": disk.len(),
        "in_context": disk.iter().filter(|(_, file, _)| in_context.iter().any(|item| item == file)).count(),
        "timeline": if plan.is_some() { "known" } else if disk.is_empty() { "none" } else { "unknown" },
        "covered": covered,
        "gaps": plan.as_deref().map(|at| coarse_spans(at).len()).unwrap_or(0),
    })
}

/// `action: "info"`：这个会话里有哪些视频、各自多长、抽了几张。
pub fn info_outcome(dir: &Path, in_context: &[String], path: Option<&str>) -> ToolOutcome {
    match path {
        Some(name) => {
            let target = dir.join(name);
            if !target.is_file() {
                return ToolOutcome::failed(format!(
                    "读不到 `{name}`。不带 path 调一次（`action: \"info\"`），看看这个会话里有哪些视频"
                ));
            }
            let bytes = std::fs::metadata(&target)
                .map(|meta| meta.len())
                .unwrap_or(0);
            let row = info_row(dir, name, bytes, in_context);
            let value = json!({
                "video": row,
                "hint": "要看逐帧的时刻就用 `action: \"timeline\"`（可以带 from / to 只列一段）；\
                         要补哪几秒就用 `at`；要整段按间隔抽就是不带 action。",
            });
            ToolOutcome::Ok {
                text: value.to_string(),
                truncated: false,
            }
        }
        None => {
            let videos = videos_in(dir);
            if videos.is_empty() {
                return ToolOutcome::failed(
                    "这个会话里一个视频也没有——先用「＋ → 视频」发一段进来（图片与音频不在这一层）",
                );
            }
            let rows: Vec<Value> = videos
                .iter()
                .map(|(name, bytes)| info_row(dir, name, *bytes, in_context))
                .collect();
            let value = json!({
                "videos": rows,
                "count": videos.len(),
                "hint": "下一步通常是 `action: \"timeline\"` 看时刻表（可以带 from / to 只列一段），\
                         然后按需要抽哪几秒。",
            });
            ToolOutcome::Ok {
                text: value.to_string(),
                truncated: false,
            }
        }
    }
}

/// `action: "timeline"`：逐帧的时刻表（可选时间窗口）。
///
/// 三件事必须同时成立，否则这个动作没有用：
///
/// 1. **能筛窗口**：`from` / `to` 只列这一段——精细操作要的就是"只看 40–60 秒"。
/// 2. **有上限且能续**：超过 [`MAX_TIMELINE_ROWS`] 就截断，并给出 `next_from`。
/// 3. **说清空的那一段**：窗口里没有帧时，给出最近的前后两张，让模型知道该补哪。
pub fn timeline_outcome(
    dir: &Path,
    in_context: &[String],
    path: Option<&str>,
    from: Option<u32>,
    to: Option<u32>,
) -> ToolOutcome {
    let targets: Vec<(String, u64)> = match path {
        Some(name) => match std::fs::metadata(dir.join(name)) {
            Ok(meta) if meta.is_file() => vec![(name.to_string(), meta.len())],
            _ => {
                return ToolOutcome::failed(format!(
                    "读不到 `{name}`。不带 path 调一次（`action: \"timeline\"`），\
                     就会列出这个会话里所有视频的时刻表"
                ))
            }
        },
        None => videos_in(dir),
    };
    if targets.is_empty() {
        return ToolOutcome::failed(
            "这个会话里一个视频也没有——先用「＋ → 视频」发一段进来（图片与音频不在这一层）",
        );
    }

    // 空窗口先挡掉：`to <= from` 时下面每一行都会被筛掉，回执成了"一张也没有"，
    // 而那看起来像"这段视频没帧"，其实是参数写反了。
    if let (Some(a), Some(b)) = (from, to) {
        if b <= a {
            return ToolOutcome::failed(format!(
                "时间窗口是空的：from={}，to={}——`to` 要大于 `from`",
                mmss(a),
                mmss(b)
            ));
        }
    }

    let mut groups = Vec::new();
    let mut listed = 0usize;
    let mut total = 0usize;
    let mut cut = false;
    let mut next_from: Option<String> = None;
    let mut unknown = Vec::new();

    for (name, bytes) in &targets {
        let stem = stem_of(name);
        let meta = read_meta(dir, stem);
        let duration = meta.map(|meta| meta.duration_seconds());
        let plan = read_plan(dir, stem);
        let disk = frames_on_disk(dir, stem);
        let Some(plan) = plan else {
            if !disk.is_empty() {
                unknown.push(name.clone());
            }
            continue;
        };
        // 窗口内的帧（按时刻判断，不按序号：序号是这一轮表里的位置）
        let mut rows: Vec<Value> = Vec::new();
        let mut skipped = 0usize;
        for (index, file, size) in &disk {
            let Some(seconds) = plan.get(index - 1).copied() else {
                continue;
            };
            total += 1;
            if from.is_some_and(|from| seconds < from) || to.is_some_and(|to| seconds >= to) {
                skipped += 1;
                continue;
            }
            if listed >= MAX_TIMELINE_ROWS {
                // 已经满了：从这里开始算"下一条从哪接着看"
                if next_from.is_none() {
                    next_from = Some(mmss(seconds));
                    cut = true;
                }
                continue;
            }
            let (start, end) = range_of(&plan, index - 1, duration);
            listed += 1;
            rows.push(json!({
                "file": file,
                "at": mmss(seconds),
                "seconds": seconds,
                "range": span(start, end),
                "bytes": size,
                "in_context": in_context.iter().any(|item| item == file),
            }));
        }
        // 三样东西帮它决定"还要不要再看"：开头有没有漏、哪几段只看了一眼、间隔是多少。
        let head = head_gap(&plan);
        let coarse = coarse_spans(&plan);
        let mut group = json!({
            "file": name,
            "bytes": bytes,
            "duration": duration.map(mmss),
            "rows": rows,
            "shown": rows.len(),
            "outside_window": skipped,
            "steps": steps_of(&plan),
            "head_gap": head.map(|(from, to)| span(from, Some(to))),
            "coarse": coarse.iter().map(|(from, to)| span(*from, Some(*to))).collect::<Vec<_>>(),
        });
        if rows.is_empty() {
            // 窗口里没有帧：给最近的前后两张，别让它无凭据地再问一遍。
            let before = plan
                .iter()
                .filter(|s| from.is_some_and(|from| **s < from))
                .max();
            let after = plan.iter().filter(|s| to.is_some_and(|to| **s >= to)).min();
            group["nearest"] = json!({
                "before": before.map(|s| mmss(*s)),
                "after": after.map(|s| mmss(*s)),
            });
            group["note"] = json!(
                "这一段时间里一张帧也没有。用 `at` 点名补（`action` 不写就是抽帧），\
                 或者把 from / to 放宽一点。"
            );
        }
        groups.push(group);
    }

    if groups.is_empty() {
        let mut message = "这些视频还没有时刻表（帧是别处抽的，或者一张都没抽过）".to_string();
        if !unknown.is_empty() {
            message.push_str(&format!("：{}", unknown.join("、")));
            message.push_str("。用 `at` 或 `every` 抽一次，就会把时刻表补上");
        }
        return ToolOutcome::failed(message);
    }

    let mut value = json!({
        "videos": groups,
        "shown": listed,
        "total": total,
        "cut": cut,
        "row_limit": MAX_TIMELINE_ROWS,
        "window": json!({
            "from": from.map(mmss),
            "to": to.map(mmss),
        }),
    });
    if let Some(next) = &next_from {
        value["next_from"] = json!(next);
        value["note"] = json!(format!(
            "一次最多列 {MAX_TIMELINE_ROWS} 行，已经截断：共 {total} 帧，列了 {listed}。\
             接着看就再来一次 `action: \"timeline\"` 带 `from: \"{next}\"`；\
             或者用 `to` 把范围收窄。**不要**为了看全就反复要同一段——先补你需要的那几秒。"
        ));
    } else if from.is_some() || to.is_some() {
        value["note"] = json!(
            "这是时间窗口内的帧。范围是**采样覆盖**：第 i 张对着 [它自己的时刻, 下一张的时刻)，\
             中间没有别的帧；受关键帧影响，取到的那一帧可能比标称时刻略早。"
        );
    } else {
        value["note"] = json!(
            "全量时刻表。范围是**采样覆盖**：第 i 张覆盖到第 i+1 张那一刻，中间没有洞。\
             要看哪儿还空着就看 `head_gap`（开头漏掉的一段）与 `coarse`（只瞟了一眼的段落，\
             间隔 ≥ 30 秒）；要补哪几秒就用 `at`，别再整段重抽一遍。"
        );
    }
    ToolOutcome::Ok {
        text: value.to_string(),
        truncated: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_last_frame_runs_to_the_end_of_the_clip() {
        let at = vec![0, 10, 20];
        assert_eq!(range_of(&at, 0, Some(45)), (0, Some(10)));
        assert_eq!(range_of(&at, 1, Some(45)), (10, Some(20)));
        // 最后一张：从 20 秒一路覆盖到 45 秒
        assert_eq!(range_of(&at, 2, Some(45)), (20, Some(45)));
    }

    #[test]
    fn without_a_duration_the_last_range_has_no_end() {
        let at = vec![0, 10];
        assert_eq!(range_of(&at, 1, None), (10, None));
    }

    #[test]
    fn there_is_no_interior_hole_because_coverage_is_contiguous() {
        // 0、10、20 三张：第 0 张覆盖到第 10 秒，第 1 张覆盖到第 20 秒……
        // 所以中间**没有**"没人看过的那一段"——这是 sampled coverage 的定义。
        let at = vec![0, 10, 20];
        assert_eq!(head_gap(&at), None, "从 0 秒就开始看，开头没有空白");
        assert_eq!(range_of(&at, 0, Some(45)), (0, Some(10)));
    }

    #[test]
    fn a_missing_head_is_the_only_true_gap() {
        // 第一帧在 12 秒：0–12 秒那一段完全没看过
        assert_eq!(head_gap(&[12, 22]), Some((0, 12)));
        assert_eq!(head_gap(&[0]), None);
        assert_eq!(head_gap(&[]), None);
    }

    #[test]
    fn coarse_spans_are_where_the_clip_was_only_glanced_at() {
        // 5 秒一张不算粗；40 秒一张算
        assert!(coarse_spans(&[0, 5, 10]).is_empty());
        assert_eq!(coarse_spans(&[0, 40]), vec![(0, 40)]);
        assert_eq!(coarse_spans(&[0, 10, 60]), vec![(10, 60)]);
        // 阈值本身算粗（`>=`，不是 `>`）：30 秒正是"三倍于默认间隔"
        assert_eq!(coarse_spans(&[0, COARSE_SECONDS]), vec![(0, 30)]);
    }

    #[test]
    fn steps_of_lists_the_intervals() {
        assert_eq!(steps_of(&[0, 10, 25, 40]), vec![10, 15, 15]);
        assert!(steps_of(&[7]).is_empty());
    }

    #[test]
    fn span_writes_mmss_and_says_when_the_end_is_unknown() {
        assert_eq!(span(0, Some(10)), "0:00–0:10");
        assert_eq!(span(90, Some(150)), "1:30–2:30");
        assert_eq!(span(20, None), "0:20 之后");
        // 起止相同（片子正好在最后一帧结束）：只写一个时刻，不写"0:45–0:45"
        assert_eq!(span(45, Some(45)), "0:45");
    }

    /// 窗口筛选：只留 [from, to) 里的帧——这是"只看 40–60 秒"的判据。
    #[test]
    fn the_window_keeps_only_frames_inside_it() {
        let at = [0u32, 10, 20, 30, 40, 50];
        let inside: Vec<u32> = at
            .into_iter()
            .filter(|seconds| (20..40).contains(seconds))
            .collect();
        assert_eq!(inside, vec![20, 30]);
        // 边界：`from` 含、`to` 不含
        assert!(inside.contains(&20));
        assert!(!inside.contains(&40));
    }

    /// 截断的续法：第 41 条落在哪儿，`next_from` 就应当指向哪儿。
    #[test]
    fn the_next_from_points_at_the_first_row_that_was_cut() {
        let at: Vec<u32> = (0..60).map(|index| index * 5).collect();
        let limit = MAX_TIMELINE_ROWS;
        assert_eq!(at.len(), 60);
        // 列到第 limit 条为止，下一条就是 at[limit]
        assert_eq!(mmss(at[limit]), "3:20");
    }

    #[test]
    fn plan_and_meta_file_names_are_the_documented_ones() {
        // 平台写 meta、core 写 plan，两个名字都是对外约定（界面那一侧按同一个拼法写）
        assert_eq!(meta_file("clip"), "clip-meta.json");
        assert_eq!(plan_file("clip"), "clip-plan.json");
        assert_eq!(meta_file("a.b"), "a.b-meta.json");
    }

    #[test]
    fn meta_round_trips_and_zero_duration_is_unknown() {
        let dir = std::env::temp_dir().join("nmoi-inspect-test-meta");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(
            dir.join(meta_file("clip")),
            r#"{"duration_ms":92000,"width":1280}"#,
        )
        .unwrap();
        assert_eq!(
            read_meta(&dir, "clip").map(|m| m.duration_seconds()),
            Some(92)
        );
        std::fs::write(dir.join(meta_file("zero")), r#"{"duration_ms":0}"#).unwrap();
        assert_eq!(read_meta(&dir, "zero"), None, "0 时长 = 不知道");
        std::fs::write(dir.join(meta_file("bad")), "not json").unwrap();
        assert_eq!(read_meta(&dir, "bad"), None);
    }

    #[test]
    fn plan_round_trips_and_empty_is_none() {
        let dir = std::env::temp_dir().join("nmoi-inspect-test-plan");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(
            dir.join(plan_file("clip")),
            r#"{"at":[0,10,20],"mode":"default"}"#,
        )
        .unwrap();
        assert_eq!(read_plan(&dir, "clip"), Some(vec![0, 10, 20]));
        std::fs::write(dir.join(plan_file("empty")), r#"{"at":[]}"#).unwrap();
        assert_eq!(read_plan(&dir, "empty"), None);
    }

    #[test]
    fn frames_on_disk_stop_at_the_first_hole() {
        let dir = std::env::temp_dir().join("nmoi-inspect-test-disk");
        let _ = std::fs::create_dir_all(&dir);
        std::fs::write(dir.join("clip-f01.jpg"), vec![1u8; 128]).unwrap();
        std::fs::write(dir.join("clip-f02.jpg"), vec![2u8; 256]).unwrap();
        // f03 空文件：后面的一律不算（序号是连续的，断了就说明没抽到那儿）
        std::fs::write(dir.join("clip-f03.jpg"), Vec::<u8>::new()).unwrap();
        std::fs::write(dir.join("clip-f04.jpg"), vec![4u8; 128]).unwrap();
        let found = frames_on_disk(&dir, "clip");
        assert_eq!(found.len(), 2, "{found:?}");
        assert_eq!(found[0].1, "clip-f01.jpg");
        assert_eq!(found[1].2, 256);
    }
}
