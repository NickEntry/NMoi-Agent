//! SSE（Server-Sent Events）帧解析。
//!
//! 四种 provider 的流式格式全是 SSE，差别只在 `data:` 里的 JSON 长什么样，
//! 所以帧的切分只做一次，放在这里；每种 provider 的字段解释在 [`crate::stream`]。
//!
//! 只按 W3C 的 EventSource 规范读我们真用得上的字段：`event` / `data` / `id`，
//! `retry` 走 `next_frame` 直接丢掉（浏览器断线重连才用它，我们不做自动重连）。
//!
//! 三条真机上真的会碰到的规矩，这里都照做了：
//!
//! 1. **空行才是一个帧的结束**——不能见到 `data:` 就交出去，多行 data 要拼起来。
//! 2. **`:` 开头是注释**（心跳就别指望它了，很多网关只在空闲时发）。
//! 3. **EOF 时如果还有攒着的 data，照样交出去**：有的服务端最后一帧不带空行。
//!    丢掉它等于丢掉 `message_stop`，上层会把一次正常结束当成断流。

use std::io::{BufRead, BufReader};

/// 一帧。`data` 已把多行用 `\n` 拼好。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SseFrame {
    pub event: Option<String>,
    pub data: String,
    pub id: Option<String>,
}

impl SseFrame {
    pub fn new(data: impl Into<String>) -> Self {
        Self {
            data: data.into(),
            ..Self::default()
        }
    }

    pub fn with_event(event: impl Into<String>, data: impl Into<String>) -> Self {
        Self {
            event: Some(event.into()),
            data: data.into(),
            id: None,
        }
    }

    /// OpenAI 系的终止哨兵。Anthropic 系不用它，但不少网关会在末尾补一个。
    pub fn is_done(&self) -> bool {
        self.data.trim() == "[DONE]"
    }

    /// 事件名：有的服务端只在 `event:` 行给，有的只在 data 里给 `type`。
    /// 这里只负责把 `event:` 那一行给你，data 里的 `type` 由适配器读。
    pub fn event_name(&self) -> Option<&str> {
        self.event.as_deref()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum SseError {
    #[error("读流失败: {0}")]
    Io(String),
    /// 单行超过上限。正常 SSE 行不会这么长，出现它基本等于对端在发垃圾
    /// （没有换行的巨块 / 二进制），继续读下去只会把内存吃光。
    #[error("SSE 单行超过 {limit} 字节")]
    LineTooLong { limit: usize },
    /// 一帧攒了太多字节（D566）：单行都合规，合起来超预算。
    #[error("SSE 一帧超过 {limit} 字节")]
    FrameTooLarge { limit: usize },
}

/// 默认单行上限。1 MiB 是"一个塞满 base64 图片的 JSON"都可能碰到的量级。
pub const DEFAULT_MAX_LINE_BYTES: usize = 1024 * 1024;

/// 一帧最多攒多少字节（D566 / 审查 R-03）。
///
/// 单行有上限挡不住"一帧里塞几十万条 `data:`"——每条都很短，合起来却能吃掉内存。
/// 16 MiB 是一个塞满 base64 图片的 JSON 的十几倍，正常帧碰不到。
pub const DEFAULT_MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

/// 有界读一行（D566 / 审查 R-03）。
///
/// 为什么不用 `read_until`：它会一直往 `Vec` 里追加到遇见换行——对面发一段不含换行的
/// 字节，`max_line_bytes` 还没判到，内存已经涨上去了。这个版本用 `fill_buf`/`consume`
/// 边读边数，到 `limit + 1` 就停，返回 `(读到的字节, 是否超限的计数)`。
///
/// 返回的第二个值**可能大于 limit**（多读的那一个字节就是"超了"的证据），
/// 调用方据此判 `LineTooLong`。
fn read_line_bounded<R: BufRead>(
    reader: &mut R,
    limit: usize,
) -> std::io::Result<(Vec<u8>, usize)> {
    let mut out = Vec::new();
    loop {
        let chunk = reader.fill_buf()?;
        if chunk.is_empty() {
            let len = out.len();
            return Ok((out, len));
        }
        // 这一块里有没有换行：有就只取到换行为止（含换行）。
        let take = match chunk.iter().position(|byte| *byte == b'\n') {
            Some(at) => at + 1,
            None => chunk.len(),
        };
        // 预算：再拿下去就超过 limit 了，就只拿到 limit + 1 为止。
        let room = (limit + 1).saturating_sub(out.len()).max(1);
        let take = take.min(room);
        out.extend_from_slice(&chunk[..take]);
        reader.consume(take);
        let len = out.len();
        if len > limit || out.last() == Some(&b'\n') {
            return Ok((out, len));
        }
    }
}

/// 把字节流切成帧。持有内部状态（跨读取的半个帧）。
pub struct SseReader<R: BufRead> {
    inner: R,
    event: Option<String>,
    id: Option<String>,
    data: Vec<String>,
    /// 当前这一帧已经攒了多少字节（D566）。空行 `take_frame` 之后清零。
    frame_bytes: usize,
    finished: bool,
    max_line_bytes: usize,
    max_frame_bytes: usize,
}

impl<R: BufRead> SseReader<R> {
    pub fn new(inner: R) -> Self {
        Self {
            inner,
            event: None,
            id: None,
            data: Vec::new(),
            frame_bytes: 0,
            finished: false,
            max_line_bytes: DEFAULT_MAX_LINE_BYTES,
            max_frame_bytes: DEFAULT_MAX_FRAME_BYTES,
        }
    }

    pub fn with_max_line_bytes(mut self, limit: usize) -> Self {
        self.max_line_bytes = limit.max(1);
        self
    }

    pub fn into_inner(self) -> R {
        self.inner
    }

    /// 下一帧。`Ok(None)` = 流正常结束。
    pub fn next_frame(&mut self) -> Result<Option<SseFrame>, SseError> {
        if self.finished {
            return Ok(None);
        }

        loop {
            // **有界读一行**（D566 / 审查 R-03）：以前是 `read_until` 之后再判
            // `line.len()`，而 `read_until` 会一直往里追加——对面发一段不含换行的字节，
            // 上限还没判到，内存已经涨上去了。`take(limit + 1)` 读到上限就停，
            // 于是"先分配再检查"变成"边读边停"。
            let (line, read) = read_line_bounded(&mut self.inner, self.max_line_bytes)
                .map_err(|error| SseError::Io(error.to_string()))?;

            if read == 0 {
                self.finished = true;
                // 收尾：EOF 前没等到空行，攒着的东西不能吞掉。
                //
                // 但**先判预算**（D566）：一直发短行、最后才 EOF 的那种流，
                // 这一帧可能已经攒了远超预算的字节——直接 `take_frame()` 等于
                // 把整段交给调用方，而那正是要挡的。
                if self.frame_bytes > self.max_frame_bytes {
                    return Err(SseError::FrameTooLarge {
                        limit: self.max_frame_bytes,
                    });
                }
                if !self.data.is_empty() || self.event.is_some() {
                    return Ok(Some(self.take_frame()));
                }
                return Ok(None);
            }

            // 超限时 `read_line_bounded` 已经把这一行截到上限 + 1，这里只判。
            if read > self.max_line_bytes {
                self.finished = true;
                return Err(SseError::LineTooLong {
                    limit: self.max_line_bytes,
                });
            }

            // 帧预算（D566）：**每一行都算**，包括注释与空行——
            // 对面可以靠"只发注释"把一帧灌满，那一行也是字节。
            self.frame_bytes += line.len();
            if self.frame_bytes > self.max_frame_bytes {
                self.finished = true;
                return Err(SseError::FrameTooLarge {
                    limit: self.max_frame_bytes,
                });
            }

            let text = String::from_utf8_lossy(&line);
            let text = text.trim_end_matches(['\n', '\r']);

            if text.is_empty() {
                if self.data.is_empty() && self.event.is_none() {
                    continue; // 空行当分隔符是常态，连着几个也不奇怪
                }
                return Ok(Some(self.take_frame()));
            }

            if text.starts_with(':') {
                continue; // 注释 / 心跳
            }

            let (field, value) = match text.split_once(':') {
                Some((field, value)) => (field, value.strip_prefix(' ').unwrap_or(value)),
                None => (text, ""),
            };

            match field {
                "data" => self.data.push(value.to_string()),
                "event" => self.event = Some(value.to_string()),
                "id" => self.id = Some(value.to_string()),
                _ => {}
            }
        }
    }

    fn take_frame(&mut self) -> SseFrame {
        self.frame_bytes = 0;
        SseFrame {
            event: self.event.take(),
            data: std::mem::take(&mut self.data).join("\n"),
            // id 照规范要跨帧保留：重连时用它去重，所以我们只在收到新 id 时覆盖
            id: self.id.clone(),
        }
    }
}

/// 便捷构造：从任意 `Read` 包一层缓冲。
pub fn buffered<R: std::io::Read>(reader: R) -> SseReader<BufReader<R>> {
    SseReader::new(BufReader::new(reader))
}

#[cfg(test)]
mod tests {
    use super::*;

    // ---- D566：有界读取与帧预算（审查 R-03）----

    #[test]
    fn a_line_without_newline_stops_at_the_limit() {
        // 一段 10 MiB、没有换行的字节：以前 `read_until` 会把它整个读进 Vec，
        // 上限判在**读完之后**——内存已经涨上去了。
        let huge = vec![b'x'; 10 * 1024 * 1024];
        let mut reader = SseReader::new(std::io::Cursor::new(huge)).with_max_line_bytes(1024);
        let error = reader.next_frame().expect_err("超长单行必须报错");
        assert!(
            matches!(error, SseError::LineTooLong { .. }),
            "错误类型不对：{error}"
        );
    }

    #[test]
    fn a_frame_full_of_short_data_lines_stops_at_the_budget() {
        // 每条 `data:` 都很短（单行上限挡不住），合起来超帧预算。
        //
        // 显式给一个**小预算**（而不是用 16 MiB 的默认值）：这条测的是"累加会停"，
        // 不是"预算刚好是 16 MiB"。用默认值得造 16 MiB 数据，慢而且说明不了更多。
        let mut body = String::new();
        for index in 0..2_000 {
            body.push_str(&format!("data: {index}\n"));
        }
        let mut reader = SseReader::new(std::io::Cursor::new(body.into_bytes()));
        reader.max_frame_bytes = 1024;
        let error = reader.next_frame().expect_err("超预算的一帧必须报错");
        assert!(
            matches!(error, SseError::FrameTooLarge { .. }),
            "错误类型不对：{error}"
        );
    }

    #[test]
    fn a_frame_of_comments_alone_still_counts_against_the_budget() {
        // 对面可以只发注释（`:` 开头）把一帧灌满——那一行也是字节，也要算。
        let mut body = String::new();
        for _ in 0..2_000 {
            body.push_str(": ping\n");
        }
        let mut reader = SseReader::new(std::io::Cursor::new(body.into_bytes()));
        reader.max_frame_bytes = 1024;
        let error = reader.next_frame().expect_err("只发注释也该被预算拦住");
        assert!(
            matches!(error, SseError::FrameTooLarge { .. }),
            "错误类型不对：{error}"
        );
    }

    #[test]
    fn a_normal_frame_still_parses() {
        // 别把正常帧也拦了：帧预算只该在"对面在灌"的时候触发。
        let body = "event: message\ndata: {\"a\":1}\ndata: 第二行\n\n";
        let mut reader = SseReader::new(std::io::Cursor::new(body.as_bytes()));
        let frame = reader.next_frame().unwrap().expect("该有一帧");
        assert_eq!(frame.event.as_deref(), Some("message"));
        assert_eq!(frame.data, "{\"a\":1}\n第二行");
        // 预算用完一帧就该清零：下一帧不该继承上一帧的计数。
        assert!(reader.next_frame().unwrap().is_none());
    }

    use std::io::{Cursor, Read};

    fn frames(raw: &str) -> Vec<SseFrame> {
        let mut reader = SseReader::new(Cursor::new(raw.as_bytes().to_vec()));
        let mut out = Vec::new();
        while let Some(frame) = reader.next_frame().unwrap() {
            out.push(frame);
        }
        out
    }

    #[test]
    fn splits_frames_on_blank_lines_and_keeps_event_names() {
        let raw = "event: content_block_delta\ndata: {\"a\":1}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        let frames = frames(raw);
        assert_eq!(frames.len(), 2);
        assert_eq!(frames[0].event_name(), Some("content_block_delta"));
        assert_eq!(frames[0].data, "{\"a\":1}");
        assert_eq!(frames[1].event_name(), Some("message_stop"));
    }

    #[test]
    fn crlf_and_comments_and_pings_are_handled() {
        let raw = ": keep-alive\r\n\r\nevent: ping\r\ndata: {\"type\":\"ping\"}\r\n\r\ndata: real\r\n\r\n";
        let frames = frames(raw);
        assert_eq!(frames.len(), 2);
        assert_eq!(frames[0].event_name(), Some("ping"));
        assert_eq!(frames[1].data, "real");
    }

    #[test]
    fn multiple_data_lines_are_joined_with_newline() {
        let frames = frames("data: line1\ndata: line2\n\n");
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].data, "line1\nline2");
    }

    #[test]
    fn done_sentinel_is_recognized() {
        let frames = frames("data: [DONE]\n\n");
        assert_eq!(frames.len(), 1);
        assert!(frames[0].is_done());
    }

    #[test]
    fn trailing_frame_without_blank_line_is_not_swallowed() {
        // 有的服务端最后一段不带空行就关连接，丢掉它会把正常结束当成断流
        let frames =
            frames("data: {\"a\":1}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}");
        assert_eq!(frames.len(), 2);
        assert_eq!(frames[1].event_name(), Some("message_stop"));
    }

    #[test]
    fn empty_stream_yields_nothing() {
        assert!(frames("").is_empty());
        assert!(frames("\n\n\n").is_empty());
        assert!(frames(": only a comment\n\n").is_empty());
    }

    #[test]
    fn value_without_leading_space_and_field_without_colon() {
        let frames = frames("data:{\"a\":1}\n\ndata\ndata: x\n\n");
        assert_eq!(frames[0].data, "{\"a\":1}");
        // `data` 单独一行 = 空 data 行，会拼出前导换行；跟规范一致
        assert_eq!(frames[1].data, "\nx");
    }

    /// 每次只吐一个字节的源：模拟一个帧被 TCP 段切得七零八落。
    struct Drip {
        data: Vec<u8>,
        position: usize,
    }

    impl Read for Drip {
        fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
            if self.position >= self.data.len() || buffer.is_empty() {
                return Ok(0);
            }
            buffer[0] = self.data[self.position];
            self.position += 1;
            Ok(1)
        }
    }

    #[test]
    fn frame_survives_being_split_byte_by_byte() {
        let raw = "event: content_block_delta\ndata: {\"delta\":{\"text\":\"你好\"}}\n\n";
        let drip = Drip {
            data: raw.as_bytes().to_vec(),
            position: 0,
        };
        let mut reader = SseReader::new(BufReader::with_capacity(1, drip));
        let frame = reader.next_frame().unwrap().unwrap();
        assert_eq!(frame.event_name(), Some("content_block_delta"));
        assert_eq!(frame.data, "{\"delta\":{\"text\":\"你好\"}}");
        assert!(reader.next_frame().unwrap().is_none());
    }

    #[test]
    fn overlong_line_is_an_error_not_a_memory_sink() {
        let raw = format!("data: {}\n\n", "x".repeat(64));
        let mut reader = SseReader::new(Cursor::new(raw.into_bytes())).with_max_line_bytes(16);
        assert!(matches!(
            reader.next_frame(),
            Err(SseError::LineTooLong { limit: 16 })
        ));
        // 报错之后不再继续读，避免对着烂流空转
        assert!(reader.next_frame().unwrap().is_none());
    }

    #[test]
    fn event_only_frame_is_surfaced() {
        // 规范说 data 为空就不派发，但真有机场把终止事件只写成一行 event；
        // 交出去比吞掉安全，空 data 由适配器忽略。
        let frames = frames("event: message_stop\n\n");
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].data, "");
        assert_eq!(frames[0].event_name(), Some("message_stop"));
    }
}
