//! 工具描述（D577）：给工具块补一句话说明它在做什么。
//!
//! # 两条路，一个格式
//!
//! 1. **模型自己写**：`note` 做成工具参数（见 `tools::note_param`），
//!    模型在调用时顺手填——这是主流，也是 Kelivo 的做法。
//! 2. **手动补**：用户点「独特功能 → 补描述」，把**还没有描述**的块
//!    成批喂给一个隔离请求，让它按同一个格式写回来。
//!
//! 这一份只管第 2 条。第 1 条在路上就写好了，不经过这里。
//!
//! # 为什么是"一次看几段"而不是"一段一次"
//!
//! 与 [`crate::summary`] 同一条理由：描述的价值在**区分**——只有把相邻几次
//! 摆在一起，模型才写得出"第一次是拉分支、第二次是覆盖 APK"，
//! 而不是每段都写"运行了一条命令"。
//!
//! # 为什么必须进"隔离请求"
//!
//! 用户 2026-12-15 的原话：「补描述过程的上下文不会落到实际聊天中」。
//! 所以这一层只发一次 `complete()`：不写消息、不进历史、不占预算。
//! 它读的是库里的工具块，写的是那些块的 `note` 字段——除此之外什么都没动。
//!
//! # 从哪补到哪
//!
//! **从最新一条工具调用往回补，一直补到上下文断点为止**（用户定的）。
//! 断点由 [`crate::divider::window_start`] 给；没有断点就补到开头。
//! 断点**以上**的那些块不在当前上下文里，补了也没人看——而且那些块的输出
//! 可能早就被压缩替身取代了。

use crate::ids::MessageId;
use crate::message::{Message, Role};
use crate::provider::{ProviderConfig, ThinkingSetting};
use crate::runtime::{ApiKey, ChatClient, ChatRequest};
use crate::transport::Transport;

/// 一次请求最多补几段。
///
/// 比摘要那几段多：摘要要读完一大段原文才能写，描述只要看一眼参数与结果开头。
/// 24 是一次请求里"模型还能逐个点名"的上限，再多它就开始写套话。
pub const BATCH: usize = 24;

/// 一条工具块喂给模型多少字。
///
/// 描述是"这次调用在做什么"，看**参数**就知道多半；结果只用来判断
/// "它到底干成了没有"。所以结果只留头尾各一小段——整段塞进去等于
/// 把补描述变成读全文，一个回合就把省下的 token 花光。
const ARGS_CHARS: usize = 400;
const OUTPUT_HEAD: usize = 300;
const OUTPUT_TAIL: usize = 120;

/// 一行描述最多几个字。**只是提示**，不在代码里硬截断（见 `SCAFFOLD` 第 3 条）。
pub const LINE_MAX_CHARS: usize = 20;

/// 补描述用哪个模型。`None` = 这一轮不补。
#[derive(Debug, Clone)]
pub struct NoteTarget {
    pub provider: ProviderConfig,
    pub model: String,
    pub api_key: Option<ApiKey>,
    pub thinking: ThinkingSetting,
    /// 描述用哪种语言（`中文` / `English` …）。
    ///
    /// 用户 2026-12-15：「描述提示词最好写"建议写中文描述"，目前这个工具暂时只打算做中文，
    /// 当然你要是提前设计好多语言支持的空间也可以」——这里就是那个空间：
    /// 界面给什么词，提示词里就写什么词。
    pub language: String,
}

impl NoteTarget {
    /// 默认语言。用户眼下只用中文。
    pub const DEFAULT_LANGUAGE: &'static str = "中文";
}

/// 要补描述的一块：谁的、哪一块、内容是什么。
#[derive(Debug, Clone)]
pub struct Candidate {
    pub message: MessageId,
    /// 块 id（`p3` 这种）。**写回时按它定位**——`call_id` 是模型给的，
    /// 而 `part` 才是"这一条消息里的第几块"。
    pub part: String,
    pub name: String,
    pub arguments: String,
    pub output: String,
}

/// 从历史里挑出"还没有描述"的工具块，**从新到旧**。
///
/// `floor` 是上下文断点的位置（`window_start` 给的索引）。只补 `floor` 及之后那些：
/// 线上（断点以上）的块不在当前上下文里，补了也没人看。
///
/// 顺序是"从新到旧"（用户定的"从最新的工具请求开始补"）：最新的那几条最可能
/// 被用户马上看到，先补它们，用户不用等一整轮。
pub fn pending_notes(history: &[Message], floor: usize) -> Vec<Candidate> {
    let mut out = Vec::new();
    for message in history.iter().skip(floor) {
        // 只有助手消息能带工具块。别的角色上出现工具块是坏数据，跳过而不是修它。
        if message.role != Role::Assistant {
            continue;
        }
        for part in message.parts() {
            let crate::message::Part::Tool(tool) = part else {
                continue;
            };
            // 已经有描述的不动：用户可能手改过，重跑不该覆盖。
            if tool
                .note
                .as_deref()
                .is_some_and(|note| !note.trim().is_empty())
            {
                continue;
            }
            // 还没跑完的块不补：它没有结果，写出来的描述只能是猜的。
            if !tool.status.is_finished() {
                continue;
            }
            out.push(Candidate {
                message: message.id.clone(),
                part: tool.part.clone(),
                name: tool.name.clone(),
                arguments: tool.arguments.clone(),
                output: tool.output.clone(),
            });
        }
    }
    // 从新到旧：`history` 是按时间正序的，倒过来就是"最近的先补"。
    out.reverse();
    out
}

/// 补描述请求的脚手架。**写死在代码里**，不是用户能改的那一层。
///
/// 三条要求都来自用户 2026-12-15 的原话：
///
/// 1. 「建议写中文描述」——语言走变量，眼下只填中文；
/// 2. 「描述要控制好字符数建议（提示词提醒就行了）」——所以是**建议**，
///    不在代码里硬截断（硬截会把话切成半句，比长了更糟）；
/// 3. 「描述使用语言: <language>」——这一行就是多语言的接口。
pub fn scaffold(language: &str) -> String {
    format!(
        "你在给几次**已经发生的工具调用**写一句话说明。读到这份说明的人（和后续的模型）\
        要据此知道\"当时那次调用在做什么\"，而不是它返回了什么内容。\n\n\
        规则：\n\
        1. 一次调用一行，行首写序号，形如 `1. …`。\n\
        2. 用主动语态，写\"这次调用在做什么\"（例如「拉取最新的 CI 构建产物」），\
        不要复述命令本身，不要写\"运行了一条命令\"这种空话。\n\
        3. 建议不超过 {LINE_MAX_CHARS} 个字。太长会被截断显示，但不强制。\n\
        4. 不要加句号，不要加引号，不要解释你为什么这么写。\n\
        5. 看不清或没把握就写「看不出来」，不要猜。\n\n\
        描述使用语言: {language}"
    )
}

/// 一次请求的正文：把几块按序号摆出来。
///
/// **只喂参数与结果的头尾**：描述是索引，不是复述。整段塞进来等于
/// 为了让模型写 20 个字，先花掉几千个 token。
pub fn prompt_for(candidates: &[&Candidate]) -> String {
    let mut out = String::from("调用数：");
    out.push_str(&candidates.len().to_string());
    out.push_str("\n\n");
    for (index, candidate) in candidates.iter().enumerate() {
        out.push_str(&format!("{}. 工具：{}\n", index + 1, candidate.name));
        let args = clip(&candidate.arguments, ARGS_CHARS);
        if !args.trim().is_empty() {
            out.push_str(&format!("   参数：{args}\n"));
        }
        if !candidate.output.trim().is_empty() {
            out.push_str(&format!("   结果：{}\n", head_tail(&candidate.output)));
        }
        out.push('\n');
    }
    out
}

/// 把模型回的那几行按序号对回原文。认不出的行跳过——**宁可少补一条，
/// 也不能补错一条**（错的那条会让人以为那次调用干了别的事）。
pub fn parse_lines(text: &str, count: usize) -> Vec<(usize, String)> {
    let mut out: Vec<(usize, String)> = Vec::new();
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        // 认 `1. …` / `1、…` / `1) …` 三种写法：不同模型的习惯不一样。
        let Some((head, rest)) = split_index(trimmed) else {
            continue;
        };
        if head == 0 || head > count {
            continue;
        }
        let note = rest
            .trim_start_matches(['.', '、', ')', '．'])
            .trim()
            .trim_matches(['「', '」', '"', '\'', '`'])
            .trim();
        if note.is_empty() {
            continue;
        }
        // 同一个序号出现两次：留第一条。后写的那条多半是模型自己改主意，
        // 而那通常意味着它把两条混在一起了。
        if out.iter().any(|(index, _)| *index == head) {
            continue;
        }
        out.push((head, note.to_string()));
    }
    out
}

fn split_index(line: &str) -> Option<(usize, &str)> {
    let digits: String = line.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits.is_empty() {
        return None;
    }
    let rest = &line[digits.len()..];
    if !rest.starts_with(['.', '、', ')', '．']) {
        return None;
    }
    Some((digits.parse().ok()?, rest))
}

/// 真跑一次。`Ok(vec![])` = 模型没给出能用的行（调用方保持待补）；
/// `Err` = 连请求都没成（同样保持待补，只是原因不同）。
pub fn run<T: Transport>(
    client: &ChatClient<T>,
    target: &NoteTarget,
    candidates: &[Candidate],
) -> Result<Vec<(usize, String)>, String> {
    if candidates.is_empty() {
        return Ok(Vec::new());
    }
    let picked: Vec<&Candidate> = candidates.iter().take(BATCH).collect();
    let prompt = prompt_for(&picked);
    // 脚手架先绑一个变量：`from_turns` 借的是 `&str`，直接写 `scaffold(..).as_str()`
    // 借的是一个临时值，它在这句结束时就被丢了。
    let system = scaffold(&target.language);
    let mut request = ChatRequest::from_turns(
        target.provider.clone(),
        target.model.clone(),
        &[
            (Role::System, system.as_str()),
            (Role::User, prompt.as_str()),
        ],
    )
    .without_stream();
    if let Some(key) = &target.api_key {
        request = request.api_key(key.as_str().to_string());
    }
    if target.thinking.effort.is_some()
        || target.thinking.field != crate::provider::ThinkingField::None
    {
        request = request.thinking(target.thinking.clone());
    }
    let done = client
        .complete(&request)
        .map_err(|error| format!("补描述请求失败：{error}"))?;
    Ok(parse_lines(&done.text, picked.len()))
}

fn clip(text: &str, max_chars: usize) -> String {
    if text.chars().count() <= max_chars {
        return text.to_string();
    }
    let mut out: String = text.chars().take(max_chars).collect();
    out.push('…');
    out
}

/// 头 `OUTPUT_HEAD` + 尾 `OUTPUT_TAIL`，中间省略。
///
/// 头尾各留一段是有理由的：结果里"命令是什么"在前，"成没成"在后
/// （退出码、耗时、错误在尾部），中间那几万行重复日志对写描述没有帮助。
fn head_tail(text: &str) -> String {
    let total = text.chars().count();
    if total <= OUTPUT_HEAD + OUTPUT_TAIL {
        return text.to_string();
    }
    let head: String = text.chars().take(OUTPUT_HEAD).collect();
    let tail: String = text.chars().skip(total - OUTPUT_TAIL).collect::<String>();
    format!("{head}…（中间省略）…{tail}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::LogicalClock;
    use crate::ids::SessionId;
    use crate::message::{OutgoingToolCall, ToolStatus};
    use crate::source::SourceTag;

    fn tool_message(session: SessionId, seq: u64, calls: &[(&str, &str, &str)]) -> Message {
        let outgoing: Vec<OutgoingToolCall> = calls
            .iter()
            .map(|(id, name, args)| OutgoingToolCall::new(*id, *name, *args))
            .collect();
        let mut message = Message::tool_call_message(
            MessageId::new(session, seq),
            outgoing,
            calls.len() as u32,
            0,
            LogicalClock::new(seq),
        );
        for (id, _, output) in calls {
            message.set_tool_output(*id, *output, ToolStatus::Ok);
        }
        message
    }

    #[test]
    fn pending_notes_skips_blocks_that_already_have_one() {
        let session = SessionId::new();
        let a = tool_message(session, 1, &[("c1", "shell", "{\"command\":\"ls\"}")]);
        let mut b = tool_message(session, 2, &[("c2", "shell", "{\"command\":\"pwd\"}")]);
        // 给 b 写一条描述：它不该再进待补。
        b.set_tool_note("p2", Some("看当前目录"));

        let history = vec![a, b];
        let pending = pending_notes(&history, 0);
        assert_eq!(pending.len(), 1, "已经有描述的块不该再补");
        assert_eq!(pending[0].part, "p1");
    }

    #[test]
    fn pending_notes_are_newest_first() {
        // 用户定的"从最新的工具请求开始补"。
        let session = SessionId::new();
        let first = tool_message(session, 1, &[("c1", "shell", "{\"command\":\"one\"}")]);
        let second = tool_message(session, 2, &[("c2", "shell", "{\"command\":\"two\"}")]);
        let pending = pending_notes(&[first, second], 0);
        assert_eq!(pending.len(), 2);
        assert_eq!(pending[0].arguments, "{\"command\":\"two\"}", "最新的在前");
        assert_eq!(pending[1].arguments, "{\"command\":\"one\"}");
    }

    #[test]
    fn pending_notes_respect_the_divider_floor() {
        // 断点以上（线上）的块不补：它们不在当前上下文里。
        let session = SessionId::new();
        let above = tool_message(session, 1, &[("c1", "shell", "{}")]);
        let below = tool_message(session, 2, &[("c2", "shell", "{}")]);
        let pending = pending_notes(&[above, below], 1);
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].part, "p1", "只补断点之后那条");
    }

    #[test]
    fn pending_notes_skip_unfinished_calls() {
        let session = SessionId::new();
        let mut message = tool_message(session, 1, &[("c1", "shell", "{}")]);
        // 把这一块改回"还没结果"：没有结果就没法写描述。
        message.set_tool_output("c1", "…", ToolStatus::Pending);
        assert!(pending_notes(&[message], 0).is_empty());
    }

    #[test]
    fn parse_lines_reads_the_three_separators() {
        let text = "1. 拉取最新的构建产物\n2、跑一遍单元测试\n3) 覆盖 APK\n";
        let got = parse_lines(text, 3);
        assert_eq!(got.len(), 3);
        assert_eq!(got[0], (1, "拉取最新的构建产物".to_string()));
        assert_eq!(got[1], (2, "跑一遍单元测试".to_string()));
        assert_eq!(got[2], (3, "覆盖 APK".to_string()));
    }

    #[test]
    fn parse_lines_drops_out_of_range_and_duplicates() {
        // 序号超出范围（模型多写了一行）、同一个序号写两遍：都丢掉。
        let text = "0. 零\n1. 第一条\n1. 又一条\n9. 超出范围\n";
        let got = parse_lines(text, 3);
        assert_eq!(got.len(), 1);
        assert_eq!(got[0], (1, "第一条".to_string()));
    }

    #[test]
    fn parse_lines_ignores_free_text() {
        // 模型先寒暄一句再列：寒暄那一行不该被当成某一条的描述。
        let text = "好的，下面是描述：\n1. 拉取 APK\n";
        let got = parse_lines(text, 1);
        assert_eq!(got, vec![(1, "拉取 APK".to_string())]);
    }

    #[test]
    fn scaffold_names_the_language() {
        let text = scaffold("中文");
        assert!(text.contains("描述使用语言: 中文"), "{text}");
        // 多语言是同一个接口：换一个词就换一种语言。
        assert!(scaffold("English").contains("描述使用语言: English"));
        // 字数只是**建议**，代码里不硬截断。
        assert!(text.contains("建议不超过"), "{text}");
    }

    #[test]
    fn prompt_for_clips_arguments_and_keeps_output_ends() {
        let long_args = "x".repeat(1_000);
        let long_output: String = "头".repeat(500) + &"尾".repeat(500);
        let candidate = Candidate {
            message: MessageId::new(SessionId::new(), 1),
            part: "p1".to_string(),
            name: "shell".to_string(),
            arguments: long_args,
            output: long_output,
        };
        let prompt = prompt_for(&[&candidate]);
        assert!(prompt.contains("…"), "长的参数要截断");
        assert!(prompt.contains("中间省略"), "长的结果只留头尾");
        // 一条不超过两千字：描述是索引，不是第二份内容。
        assert!(prompt.chars().count() < 2_000, "{}", prompt.chars().count());
    }

    #[test]
    fn set_tool_note_can_clear_it() {
        let session = SessionId::new();
        let mut message = tool_message(session, 1, &[("c1", "shell", "{}")]);
        assert!(message.set_tool_note("p1", Some("拉取 APK")));
        // 空串与出空白都算清空。
        assert!(message.set_tool_note("p1", Some("   ")));
        let part = message
            .parts()
            .iter()
            .find_map(|part| match part {
                crate::message::Part::Tool(tool) => Some(tool.note.clone()),
                _ => None,
            })
            .flatten();
        assert!(part.is_none(), "清空之后应该是 None");
        // 找不到的块返回 false，不静默成功。
        assert!(!message.set_tool_note("p9", Some("x")));
    }
}
