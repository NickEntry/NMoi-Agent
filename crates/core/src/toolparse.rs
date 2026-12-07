//! 正文里的工具调用（D212 / D522）。
//!
//! 两种来源，认同一套"认不出就原样留着"的规矩：
//!
//! 1. **端点没发结构化 `tool_calls`**（本地跑的 Qwen / Hermes 系）时，调用写在正文里：
//!
//! ```text
//! <tool_call>{"name":"read_file","arguments":{"path":"a.txt"}}</tool_call>
//! ```
//!
//! 2. **模型压根不支持工具调用**（D522）：工具说明走提示词，调用写成
//!
//! ```text
//! <tool name="read_file">{"path":"a.txt"}</tool>
//! ```
//!
//! 第二种是这一层教给模型的形状（见 [`FORMAT_HINT`]）：属性放名字、内容放 JSON，
//! 与 Markdown 代码块不打架，正文里也几乎不会自然出现。两种都**只认闭合的**——
//! 没闭合就整段留在正文里，不执行。宁可少调一次，不要误调。
//!
//! 不认的写法（列在这里，免得以后有人以为"漏了"）：
//! - `<function=name><parameter=k>v</parameter></function>`（Anthropic 的 XML 风格）
//! - `<|tool_call|>…<|/tool_call|>`（部分模板的特殊 token）
//! - ` ```json {"name":…} ``` ` 裸 JSON 代码块（跟普通示例分不开）
//!
//! 这几种要么少见，要么与正文里的示例无法区分；真遇上再加，别在这里猜。

use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InlineCall {
    pub name: String,
    pub arguments: String,
}

const OPEN: &str = "<tool_call>";
const CLOSE: &str = "</tool_call>";

/// 给不支持工具调用的模型看的调用格式（D522）。**提示词里只出现这一处**，
/// 解析器也只认这一处——两边写两遍的话，改一处就分叉。
pub const FORMAT_HINT: &str = r#"需要调用工具时，单独写一行，格式是：
<tool name="工具名">{"参数名": "参数值"}</tool>
一次可以写多个，各占一行。参数是 JSON 对象；不需要参数就写 {}。
不要在 <tool> 里写解释文字，也不要把调用包在 Markdown 代码块里。"#;

/// 切出正文里的调用（两种形状都认）。返回（剩下的正文，调用列表）。
pub fn extract(input: &str) -> (String, Vec<InlineCall>) {
    let (text, mut calls) = extract_legacy(input);
    let (text, named) = extract_named(&text);
    calls.extend(named);
    (text, calls)
}

/// 切出 `<tool_call>{json}</tool_call>`（D212 的老形状）。
pub fn extract_legacy(input: &str) -> (String, Vec<InlineCall>) {
    let lower = input.to_ascii_lowercase();
    if !lower.contains(OPEN) {
        return (input.to_string(), Vec::new());
    }

    let mut text = String::with_capacity(input.len());
    let mut calls = Vec::new();
    let mut cursor = 0usize;

    while let Some(offset) = lower[cursor..].find(OPEN) {
        let open_at = cursor + offset;
        text.push_str(&input[cursor..open_at]);
        let body_start = open_at + OPEN.len();
        let Some(close_offset) = lower[body_start..].find(CLOSE) else {
            // 没闭合：整段原样留着，不猜。
            text.push_str(&input[open_at..]);
            cursor = input.len();
            break;
        };
        let close_at = body_start + close_offset;
        let body = input[body_start..close_at].trim();
        match parse_call(body) {
            Some(call) => calls.push(call),
            None => {
                // 不是能认的调用：整段原样留回去。
                text.push_str(&input[open_at..close_at + CLOSE.len()]);
            }
        }
        cursor = close_at + CLOSE.len();
    }
    if cursor < input.len() {
        text.push_str(&input[cursor..]);
    }

    (text.trim().to_string(), calls)
}

/// 切出 `<tool name="x">{json}</tool>`（D522 的形状）。
///
/// 属性里的名字先 trim；内容必须是 JSON 对象。任何一处不对就把**整段原样留着**——
/// 模型写坏的时候，用户该看到它写了什么，而不是看到一段被吞掉的正文。
pub fn extract_named(input: &str) -> (String, Vec<InlineCall>) {
    let lower = input.to_ascii_lowercase();
    if !lower.contains("<tool ") {
        return (input.to_string(), Vec::new());
    }
    const CLOSE: &str = "</tool>";

    let mut text = String::with_capacity(input.len());
    let mut calls = Vec::new();
    let mut cursor = 0usize;

    while let Some(offset) = lower[cursor..].find("<tool ") {
        let open_at = cursor + offset;
        text.push_str(&input[cursor..open_at]);
        // 开标签的结尾：`>`（属性里不会有 `>`，名字是我们自己教的那个形状）。
        let Some(gt) = input[open_at..].find('>') else {
            text.push_str(&input[open_at..]);
            cursor = input.len();
            break;
        };
        let header = &input[open_at + "<tool ".len()..open_at + gt];
        let body_start = open_at + gt + 1;
        let Some(close_offset) = lower[body_start..].find(CLOSE) else {
            // 没闭合：整段留着，不猜。
            text.push_str(&input[open_at..]);
            cursor = input.len();
            break;
        };
        let close_at = body_start + close_offset;
        match parse_named(header, input[body_start..close_at].trim()) {
            Some(call) => calls.push(call),
            None => text.push_str(&input[open_at..close_at + CLOSE.len()]),
        }
        cursor = close_at + CLOSE.len();
    }
    if cursor < input.len() {
        text.push_str(&input[cursor..]);
    }
    (text.trim().to_string(), calls)
}

fn parse_named(header: &str, body: &str) -> Option<InlineCall> {
    // `name="x"` / `name='x'` / `name=x` 都认：模型抄格式时会漏引号。
    let rest = header.trim().strip_prefix("name")?.trim_start();
    let rest = rest.strip_prefix('=')?.trim_start();
    let name = if let Some(inner) = rest.strip_prefix('"') {
        inner.split('"').next()?
    } else if let Some(inner) = rest.strip_prefix('\'') {
        inner.split('\'').next()?
    } else {
        rest.split_whitespace().next()?
    };
    let name = name.trim();
    if name.is_empty() {
        return None;
    }
    // 参数：空内容当 `{}`（"这个工具不要参数"是最常见的情形）；否则必须是 JSON 对象。
    let arguments = if body.is_empty() {
        "{}".to_string()
    } else {
        let value: Value = serde_json::from_str(body).ok()?;
        if !value.is_object() {
            return None;
        }
        value.to_string()
    };
    Some(InlineCall {
        name: name.to_string(),
        arguments,
    })
}

fn parse_call(body: &str) -> Option<InlineCall> {
    let value: Value = serde_json::from_str(body).ok()?;
    let object = value.as_object()?;
    // 空名字不算一次调用：放进去只会在执行端变成"未知工具 ``"，
    // 而真正的原因（上游没给 name）会被那句报错盖住。
    let name = object.get("name")?.as_str()?.trim();
    if name.is_empty() {
        return None;
    }
    if name.is_empty() {
        return None;
    }
    let arguments = match object
        .get("arguments")
        .or_else(|| object.get("parameters"))?
    {
        // 对象：原样序列化回去（工具层只认 JSON 文本）。
        Value::Object(_) => object
            .get("arguments")
            .or_else(|| object.get("parameters"))
            .map(|v| v.to_string())?,
        // 字符串：必须是合法 JSON 对象，否则工具层会报"参数不是对象"。
        Value::String(text) => {
            let parsed: Value = serde_json::from_str(text).ok()?;
            if !parsed.is_object() {
                return None;
            }
            text.clone()
        }
        _ => return None,
    };
    Some(InlineCall {
        name: name.to_string(),
        arguments,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_text_is_untouched() {
        let (text, calls) = extract("你好，需要什么？");
        assert_eq!(text, "你好，需要什么？");
        assert!(calls.is_empty());
    }

    #[test]
    fn object_arguments_are_kept() {
        let (text, calls) = extract(
            r#"先读一下<tool_call>{"name":"read_file","arguments":{"path":"a.txt"}}</tool_call>"#,
        );
        assert_eq!(text, "先读一下");
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].name, "read_file");
        assert!(calls[0].arguments.contains("\"path\""));
    }

    #[test]
    fn string_arguments_are_accepted_when_they_are_json_objects() {
        let (_, calls) =
            extract(r#"<tool_call>{"name":"ls","arguments":"{\"path\":\".\"}"}</tool_call>"#);
        assert_eq!(calls[0].name, "ls");
        assert_eq!(calls[0].arguments, "{\"path\":\".\"}");
    }

    /// 认不出就原样留着：不吞正文。
    #[test]
    fn unknown_shapes_stay_in_the_text() {
        let raw = r#"<tool_call>{"name":"x","arguments":"不是 JSON"}</tool_call>"#;
        let (text, calls) = extract(raw);
        assert_eq!(text, raw);
        assert!(calls.is_empty());

        let no_close = r#"<tool_call>{"name":"x","arguments":{}}"#;
        let (text, calls) = extract(no_close);
        assert_eq!(text, no_close);
        assert!(calls.is_empty());
    }

    #[test]
    fn multiple_calls_and_surrounding_text() {
        let (text, calls) = extract(
            r#"<tool_call>{"name":"a","arguments":{}}</tool_call>中间<tool_call>{"name":"b","arguments":{}}</tool_call>尾巴"#,
        );
        assert_eq!(text, "中间尾巴");
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[1].name, "b");
    }

    // ---- D522：`<tool name="x">{json}</tool>` ----

    #[test]
    fn named_shape_is_parsed() {
        let (text, calls) = extract(
            "先查一下\n<tool name=\"web_search\">{\"query\":\"今天新闻\",\"count\":5}</tool>\n然后再说",
        );
        assert_eq!(text, "先查一下\n\n然后再说");
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].name, "web_search");
        assert_eq!(calls[0].arguments, "{\"count\":5,\"query\":\"今天新闻\"}");
    }

    #[test]
    fn named_shape_accepts_single_quotes_and_bare_names() {
        let (_, calls) = extract("<tool name='ls'>{\"path\":\".\"}</tool>");
        assert_eq!(calls[0].name, "ls");

        let (_, calls) = extract("<tool name=ls>{\"path\":\".\"}</tool>");
        assert_eq!(calls[0].name, "ls");
    }

    /// 不要参数的工具：空内容当 `{}`，而不是"认不出"。
    #[test]
    fn named_shape_with_empty_body_means_no_arguments() {
        let (text, calls) = extract("看一下<tool name=\"now\"></tool>");
        assert_eq!(text, "看一下");
        assert_eq!(calls[0].name, "now");
        assert_eq!(calls[0].arguments, "{}");
    }

    #[test]
    fn named_shape_that_is_broken_stays_in_the_text() {
        // 没闭合
        let raw = "<tool name=\"x\">{\"a\":1}";
        let (text, calls) = extract(raw);
        assert_eq!(text, raw);
        assert!(calls.is_empty());

        // JSON 不是对象
        let raw = "<tool name=\"x\">[1,2]</tool>";
        let (text, calls) = extract(raw);
        assert_eq!(text, raw);
        assert!(calls.is_empty());

        // 没有名字
        let raw = "<tool >{\"a\":1}</tool>";
        let (text, calls) = extract(raw);
        assert_eq!(text, raw);
        assert!(calls.is_empty());
    }

    /// 两种形状混在一段里：都认，顺序按出现的位置。
    #[test]
    fn both_shapes_in_one_reply() {
        let (text, calls) = extract(
            r#"<tool_call>{"name":"a","arguments":{}}</tool_call>中间<tool name="b">{"x":1}</tool>"#,
        );
        assert_eq!(text, "中间");
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0].name, "a");
        assert_eq!(calls[1].name, "b");
    }

    /// 教给模型的格式本身必须能被自己解析：这条钉住"提示词与解析器是一份东西"。
    #[test]
    fn the_format_hint_round_trips() {
        assert!(FORMAT_HINT.contains("<tool name=\"工具名\">"));
        let sample = r#"<tool name="web_search">{"query": "x"}</tool>"#;
        let (text, calls) = extract(sample);
        assert!(text.is_empty());
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].name, "web_search");
        assert_eq!(calls[0].arguments, r#"{"query":"x"}"#);
    }
}
