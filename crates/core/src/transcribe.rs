//! `Transcribe`（0.17b 的 ASR 那一半，D638）：把一段音频转成文字。
//!
//! 只接 **OpenAI 形状**（`POST /audio/transcriptions`，multipart：`file` / `model` /
//! 可选 `language`，`response_format=json`）。别的形状明确回一句"还没接"。
//!
//! 三条边界：
//!
//! - **只读会话里那几处**：`/chat/...`（用户发来的文件）、`/audio/...`（`Speak` 的产物）、
//!   会话目录里的绝对路径，或者工作区相对路径。任意绝对路径一律拒绝。
//! - **密钥只往前走一步**：由这一轮的语音配置带进来，只拼 `Authorization`，
//!   不进结果、不进日志、不进库。本机端点没有 key 就不发那个头。
//! - **单份 25 MB**：OpenAI 的上限，取它；超过就点名，不截断。

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use serde_json::{json, Value};

use crate::policy::Capability;
use crate::tools::{required_str, Lane, Tool, ToolContext, ToolOutcome};
use crate::transport::HttpRequest;

/// 单份音频上限：OpenAI 的 25 MB。
const MAX_BYTES: u64 = 25 * 1024 * 1024;
/// 单次请求的读超时：转写比对话慢，但慢过两分钟就是出问题了。
const READ_TIMEOUT: Duration = Duration::from_secs(120);
/// 回包上限：一段转写文字远小于它。
const MAX_REPLY: usize = 4 * 1024 * 1024;

pub struct TranscribeTool;

impl Tool for TranscribeTool {
    fn lane(&self) -> Lane {
        Lane::Read
    }

    fn name(&self) -> &str {
        "Transcribe"
    }

    fn description(&self) -> &str {
        concat!(
            "把一段音频转成文字，落到这条会话里（OpenAI 形状的 `/audio/transcriptions`）。\n",
            "path 认 `/chat/<文件名>`（用户发来的）、`/audio/<文件名>`（Speak 的产物）、\n",
            "会话目录里的绝对路径，或者工作区相对路径。\n",
            "只认 wav / mp3 / m4a / ogg / flac / webm，单份 ≤ 25 MB。\n",
            "返回 text（转写文字）与字数；不是 OpenAI 形状的提供方会明确回\"还没接\"。"
        )
    }

    fn schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "音频路径：/chat/xxx.wav、/audio/xxx.wav、会话里的绝对路径或工作区相对路径"
                },
                "language": {
                    "type": "string",
                    "description": "语言提示（ISO-639-1，如 zh / en）；不填就用这一条语音配置里的"
                }
            },
            "required": ["path"],
            "additionalProperties": false
        })
    }

    fn capability(&self) -> Capability {
        Capability::Voice
    }

    fn invoke(&self, args: &Value, ctx: &ToolContext<'_>) -> ToolOutcome {
        if let Err(reason) = ctx.policy.check(self.capability()) {
            return ToolOutcome::denied(self.capability(), reason);
        }
        let Some(slot) = ctx.voice.and_then(|caps| caps.asr.as_ref()) else {
            return ToolOutcome::failed(
                "还没选语音识别：设置 → 工具与工作区 → 语音 → 语音服务里加一条并选中它",
            );
        };
        if let Err(message) = supported(slot) {
            return ToolOutcome::failed(message);
        }
        let raw = match required_str(args, "path") {
            Ok(raw) => raw,
            Err(outcome) => return outcome,
        };
        let path = match resolve_audio(ctx, &raw) {
            Ok(path) => path,
            Err(message) => return ToolOutcome::failed(message),
        };
        let bytes = match std::fs::read(&path) {
            Ok(bytes) => bytes,
            Err(error) => {
                return ToolOutcome::failed(format!("读不了 {}：{error}", path.display()))
            }
        };
        if bytes.is_empty() {
            return ToolOutcome::failed(format!("{} 是空的", path.display()));
        }
        if bytes.len() as u64 > MAX_BYTES {
            return ToolOutcome::failed(format!(
                "{} 有 {} MB，超过 {} MB 的上限：切成几段再转",
                path.display(),
                bytes.len() / 1024 / 1024,
                MAX_BYTES / 1024 / 1024
            ));
        }
        let file_name = path
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| "audio".to_string());
        let Some(mime) = mime_of(&file_name) else {
            return ToolOutcome::failed(format!(
                "不认这个音频格式：`{file_name}`（只认 wav / mp3 / m4a / ogg / flac / webm）"
            ));
        };
        let Some(transport) = ctx.transport else {
            return ToolOutcome::failed("这个入口没有传输层：语音识别只能在对话里调");
        };
        let language = args
            .get("language")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .map(str::to_string)
            .or_else(|| {
                let preset = slot.language.trim();
                (!preset.is_empty() && preset != "auto").then(|| preset.to_string())
            });

        let boundary = boundary();
        let body = multipart(
            &boundary,
            slot,
            &file_name,
            mime,
            &bytes,
            language.as_deref(),
        );
        let url = endpoint_of(&slot.base_url);
        let mut request = HttpRequest::post(url).with_read_timeout(READ_TIMEOUT);
        request.body = body;
        request = request.header(
            "content-type",
            format!("multipart/form-data; boundary={boundary}"),
        );
        if let Some(key) = slot.api_key.as_deref() {
            let key = key.trim();
            if !key.is_empty() {
                request = request.header("authorization", format!("Bearer {key}"));
            }
        }
        let mut response = match transport.execute(request) {
            Ok(response) => response,
            Err(error) => return ToolOutcome::failed(format!("请求没发出去：{error}")),
        };
        if !response.is_success() {
            let status = response.status;
            let text = response.read_to_string_limit(2048).unwrap_or_default();
            return ToolOutcome::failed(format!(
                "端点回了 {}：{}",
                status,
                text.trim().chars().take(300).collect::<String>()
            ));
        }
        let text = match response.read_to_string_limit(MAX_REPLY) {
            Ok(text) => text,
            Err(error) => return ToolOutcome::failed(format!("读回包失败：{error}")),
        };
        let parsed: Value = match serde_json::from_str(&text) {
            Ok(value) => value,
            Err(_) => {
                return ToolOutcome::failed(format!(
                    "回包不是 JSON（开场：{}）。这一条可能不认 response_format=json",
                    text.trim().chars().take(120).collect::<String>()
                ))
            }
        };
        let Some(transcript) = parsed.get("text").and_then(Value::as_str) else {
            return ToolOutcome::failed(format!(
                "回包里没有 text 字段（拿到：{}）",
                text.trim().chars().take(200).collect::<String>()
            ));
        };
        let transcript = transcript.trim();
        if transcript.is_empty() {
            return ToolOutcome::failed("端点回了 200，但转写是空的（这段可能没人说话）");
        }
        ToolOutcome::ok(
            json!({
                "text": transcript,
                "chars": transcript.chars().count(),
                "model": slot.model,
                "provider": slot.provider,
                "language": language,
            })
            .to_string(),
        )
    }
}

/// 这一条能不能走这条链。不能的话把"现在支持哪一种"一起说出来。
fn supported(slot: &crate::voicecaps::VoiceSlot) -> Result<(), String> {
    match slot.provider.as_str() {
        "openai" | "custom" => {}
        "system" => {
            return Err("系统 ASR 是手机自己的引擎，core 这条路到不了它（平台侧还没接）".into())
        }
        "local" => return Err("本地 ASR 还没接运行时：装好模型也暂时转不出字".into()),
        other => {
            return Err(format!(
                "{other} 的语音形状还没接：当前支持 OpenAI 形状（provider=openai，\
                 或者把这一条按 custom 配一个兼容基址）"
            ))
        }
    }
    if slot.base_url.trim().is_empty() {
        return Err("这一条没有填 API 基址".into());
    }
    if slot.model.trim().is_empty() {
        return Err("这一条没有填模型（比如 whisper-large-v3）".into());
    }
    Ok(())
}

/// 地址规整：用户可能粘了 `/audio/transcriptions`，也可能只给到 `/v1`。
fn endpoint_of(base_url: &str) -> String {
    let trimmed = base_url.trim().trim_end_matches('/');
    if trimmed.ends_with("/audio/transcriptions") {
        trimmed.to_string()
    } else {
        format!("{trimmed}/audio/transcriptions")
    }
}

fn mime_of(file_name: &str) -> Option<&'static str> {
    let ext = Path::new(file_name)
        .extension()?
        .to_string_lossy()
        .to_ascii_lowercase();
    Some(match ext.as_str() {
        "wav" => "audio/wav",
        "mp3" => "audio/mpeg",
        "m4a" | "mp4" => "audio/mp4",
        "ogg" | "oga" => "audio/ogg",
        "flac" => "audio/flac",
        "webm" => "audio/webm",
        "opus" => "audio/opus",
        _ => return None,
    })
}

/// `path` 是不是落在 `prefix` 这个虚拟根下；是的话给出它后面那一段。
fn under<'p>(path: &'p str, prefix: &str) -> Option<&'p str> {
    if path == prefix {
        return Some("");
    }
    path.strip_prefix(prefix)?.strip_prefix('/')
}

/// 把模型给的路径解析成盘上的一份音频。
///
/// 只认四处：`/chat/...`、`/audio/...`、会话目录里的绝对路径、工作区相对路径。
fn resolve_audio(ctx: &ToolContext<'_>, raw: &str) -> Result<PathBuf, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("path 是空的".into());
    }
    if let Some(rest) = under(trimmed, "/chat") {
        let root = ctx
            .session_chat
            .ok_or_else(|| "`/chat` 是会话私有的，这一轮没有会话上下文".to_string())?;
        let path = crate::workspace::Workspace::open(root)
            .map_err(|error| format!("会话文件目录打不开（{}）：{error}", root.display()))?
            .resolve(rest)
            .map_err(|error| format!("`{trimmed}` 不在会话文件目录里：{error}"))?;
        return existing_file(path, trimmed);
    }
    if let Some(rest) = under(trimmed, "/audio") {
        let root = ctx
            .session_audio
            .ok_or_else(|| "`/audio` 是会话私有的，这一轮没有会话上下文".to_string())?;
        let path = crate::workspace::Workspace::open(root)
            .map_err(|error| format!("会话音频目录打不开（{}）：{error}", root.display()))?
            .resolve(rest)
            .map_err(|error| format!("`{trimmed}` 不在会话音频目录里：{error}"))?;
        return existing_file(path, trimmed);
    }
    let candidate = Path::new(trimmed);
    if candidate.is_absolute() {
        let canonical = candidate
            .canonicalize()
            .map_err(|error| format!("找不到 `{trimmed}`：{error}"))?;
        let mut allowed = false;
        for root in [ctx.session_audio, ctx.session_chat, ctx.chat_images]
            .into_iter()
            .flatten()
        {
            if let Ok(root) = root.canonicalize() {
                if canonical.starts_with(root) {
                    allowed = true;
                    break;
                }
            }
        }
        if let Some(workspace) = ctx.workspace {
            if let Ok(root) = workspace.root().canonicalize() {
                if canonical.starts_with(root) {
                    allowed = true;
                }
            }
        }
        if !allowed {
            return Err(format!(
                "`{trimmed}` 不在这个会话的目录或工作区里：只认 /chat、/audio、会话里的绝对路径或工作区相对路径"
            ));
        }
        return existing_file(canonical, trimmed);
    }
    let Some(workspace) = ctx.workspace else {
        return Err(format!(
            "`{trimmed}` 是相对路径，但这一轮没有工作区：写成 `/chat/文件名` 或 `/audio/文件名`"
        ));
    };
    let path = workspace
        .resolve(trimmed)
        .map_err(|error| format!("`{trimmed}` 不在工作区里：{error}"))?;
    existing_file(path, trimmed)
}

fn existing_file(path: PathBuf, shown: &str) -> Result<PathBuf, String> {
    if !path.exists() {
        return Err(format!("没有这个文件：`{shown}`"));
    }
    if !path.is_file() {
        return Err(format!("`{shown}` 不是文件"));
    }
    Ok(path)
}

fn boundary() -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let count = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    format!("----nmoi{nanos:032x}{count:08x}")
}

fn safe_name(name: &str) -> String {
    name.chars()
        .map(|ch| match ch {
            '"' | '\r' | '\n' => '_',
            other => other,
        })
        .collect()
}

fn multipart(
    boundary: &str,
    slot: &crate::voicecaps::VoiceSlot,
    file_name: &str,
    mime: &str,
    bytes: &[u8],
    language: Option<&str>,
) -> Vec<u8> {
    let mut body = Vec::with_capacity(bytes.len() + 512);
    let mut field = |name: &str, value: &str| {
        body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
        body.extend_from_slice(
            format!("Content-Disposition: form-data; name=\"{name}\"\r\n\r\n").as_bytes(),
        );
        body.extend_from_slice(value.as_bytes());
        body.extend_from_slice(b"\r\n");
    };
    field("model", slot.model.trim());
    field("response_format", "json");
    if let Some(language) = language {
        field("language", language);
    }
    body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
    body.extend_from_slice(
        format!(
            "Content-Disposition: form-data; name=\"file\"; filename=\"{}\"\r\n",
            safe_name(file_name)
        )
        .as_bytes(),
    );
    body.extend_from_slice(format!("Content-Type: {mime}\r\n\r\n").as_bytes());
    body.extend_from_slice(bytes);
    body.extend_from_slice(b"\r\n");
    body.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());
    body
}

/// 测试里要能伪造一条"选中的 ASR"，与 `speak::test_slot` 同一个形状。
pub fn test_slot(provider: &str, base_url: &str, api_key: &str) -> crate::voicecaps::VoiceSlot {
    crate::voicecaps::VoiceSlot {
        name: "测试".into(),
        provider: provider.into(),
        model: "whisper-1".into(),
        voice: String::new(),
        language: "auto".into(),
        supports: Vec::new(),
        known_voices: Vec::new(),
        known_languages: Vec::new(),
        has_key: !api_key.is_empty(),
        base_url: base_url.into(),
        api_key: (!api_key.is_empty()).then(|| api_key.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::policy::AssistantPolicy;
    use crate::transport::PlainHttpTransport;
    use crate::voicecaps::VoiceCaps;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::sync::mpsc;

    /// 一条假端点：收下请求，回一段 JSON。返回（基址，收到的请求通道）。
    fn fake_server(reply: Vec<u8>, replies: usize) -> (String, mpsc::Receiver<String>) {
        let listener = TcpListener::bind("127.0.0.1:0").expect("绑本机端口");
        let address = listener.local_addr().unwrap();
        let (sender, receiver) = mpsc::channel();
        std::thread::spawn(move || {
            for _ in 0..replies {
                let Ok((mut stream, _)) = listener.accept() else {
                    return;
                };
                let mut head = Vec::new();
                let mut byte = [0u8; 1];
                while !head.ends_with(b"\r\n\r\n") {
                    match stream.read(&mut byte) {
                        Ok(1) => head.push(byte[0]),
                        _ => break,
                    }
                }
                let text = String::from_utf8_lossy(&head).into_owned();
                let length = text
                    .lines()
                    .find_map(|line| {
                        let (name, value) = line.split_once(':')?;
                        name.eq_ignore_ascii_case("content-length")
                            .then(|| value.trim().parse::<usize>().ok())?
                    })
                    .unwrap_or(0);
                let mut body = vec![0u8; length];
                if length > 0 {
                    let _ = stream.read_exact(&mut body);
                }
                let _ = sender.send(format!("{text}\n{}", String::from_utf8_lossy(&body)));
                let head = format!(
                    "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\n\r\n",
                    reply.len()
                );
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(&reply);
                let _ = stream.flush();
            }
        });
        (format!("http://{address}/v1"), receiver)
    }

    fn context<'a>(
        policy: &'a AssistantPolicy,
        voice: &'a VoiceCaps,
        chat: &'a Path,
        audio: &'a Path,
        transport: &'a dyn crate::transport::Transport,
    ) -> ToolContext<'a> {
        ToolContext::new(policy, None)
            .with_voice(Some(voice))
            .with_session_chat(Some(chat))
            .with_audio(Some(audio))
            .with_transport(Some(transport))
    }

    fn policy() -> AssistantPolicy {
        AssistantPolicy::locked_down().enable_voice(true)
    }

    fn scratch(tag: &str) -> PathBuf {
        let dir =
            std::env::temp_dir().join(format!("nmoi-transcribe-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn a_voice_note_transcribes_through_multipart() {
        let dir = scratch("ok");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        std::fs::write(chat.join("note.wav"), b"RIFFfake-audio").unwrap();
        let (base, received) = fake_server(r#"{"text":"今天有点累"}"#.as_bytes().to_vec(), 1);
        let policy = policy();
        let voice = VoiceCaps {
            asr: Some(test_slot("openai", &base, "sk-test")),
            ..VoiceCaps::default()
        };
        let transport = PlainHttpTransport::new();
        let outcome = TranscribeTool.invoke(
            &json!({"path": "/chat/note.wav", "language": "zh"}),
            &context(&policy, &voice, &chat, &audio, &transport),
        );
        let text = outcome.text();
        assert!(outcome.is_ok(), "{text}");
        let request = received
            .recv_timeout(Duration::from_secs(5))
            .expect("端点收到过请求");
        assert!(
            request.starts_with("POST /v1/audio/transcriptions"),
            "{request}"
        );
        assert!(
            request
                .to_lowercase()
                .contains("authorization: bearer sk-test"),
            "{request}"
        );
        assert!(
            request.contains("multipart/form-data; boundary=----nmoi"),
            "{request}"
        );
        assert!(
            request.contains("name=\"model\"\r\n\r\nwhisper-1"),
            "{request}"
        );
        assert!(request.contains("name=\"language\"\r\n\r\nzh"), "{request}");
        assert!(
            request.contains("name=\"file\"; filename=\"note.wav\""),
            "{request}"
        );
        assert!(request.contains("Content-Type: audio/wav"), "{request}");
        assert!(request.contains("RIFFfake-audio"), "{request}");
        let result: Value = serde_json::from_str(&text).expect("结果是 JSON");
        assert_eq!(result["text"], json!("今天有点累"));
        assert_eq!(result["chars"], json!(5));
        assert_eq!(result["model"], json!("whisper-1"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_audio_dir_path_also_works() {
        let dir = scratch("audio");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        std::fs::write(audio.join("sing.wav"), b"RIFFsing").unwrap();
        let (base, _received) = fake_server(br#"{"text":"la la"}"#.to_vec(), 1);
        let policy = policy();
        let voice = VoiceCaps {
            asr: Some(test_slot("openai", &base, "k")),
            ..VoiceCaps::default()
        };
        let transport = PlainHttpTransport::new();
        let outcome = TranscribeTool.invoke(
            &json!({"path": "/audio/sing.wav"}),
            &context(&policy, &voice, &chat, &audio, &transport),
        );
        assert!(outcome.is_ok(), "{}", outcome.text());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn without_an_asr_entry_it_names_the_setting() {
        let dir = scratch("noasr");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        let policy = policy();
        let voice = VoiceCaps::default();
        let transport = PlainHttpTransport::new();
        let outcome = TranscribeTool.invoke(
            &json!({"path": "/chat/note.wav"}),
            &context(&policy, &voice, &chat, &audio, &transport),
        );
        assert!(outcome.text().contains("语音识别"), "{}", outcome.text());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn unsupported_providers_say_what_is_supported() {
        let dir = scratch("provider");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        std::fs::write(chat.join("note.wav"), b"RIFFx").unwrap();
        for (provider, needle) in [("system", "手机自己的引擎"), ("local", "运行时")] {
            let policy = policy();
            let voice = VoiceCaps {
                asr: Some(test_slot(provider, "http://127.0.0.1:1/v1", "k")),
                ..VoiceCaps::default()
            };
            let transport = PlainHttpTransport::new();
            let outcome = TranscribeTool.invoke(
                &json!({"path": "/chat/note.wav"}),
                &context(&policy, &voice, &chat, &audio, &transport),
            );
            assert!(!outcome.is_ok(), "{provider} 不该成功");
            assert!(
                outcome.text().contains(needle),
                "{provider}: {}",
                outcome.text()
            );
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn bad_paths_and_formats_are_named() {
        let dir = scratch("bad");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        std::fs::write(chat.join("note.txt"), b"not audio").unwrap();
        std::fs::write(chat.join("empty.wav"), b"").unwrap();
        let policy = policy();
        let voice = VoiceCaps {
            asr: Some(test_slot("openai", "http://127.0.0.1:1/v1", "k")),
            ..VoiceCaps::default()
        };
        let transport = PlainHttpTransport::new();
        let ctx = context(&policy, &voice, &chat, &audio, &transport);
        let missing = TranscribeTool
            .invoke(&json!({"path": "/chat/gone.wav"}), &ctx)
            .text();
        assert!(missing.contains("没有这个文件"), "{missing}");
        // 会话目录之外的真实文件（绝对路径，两个平台都认）：必须被拒绝。
        let outside_path = dir.join("outside.wav");
        std::fs::write(&outside_path, b"RIFFx").unwrap();
        let outside = TranscribeTool
            .invoke(&json!({"path": outside_path.to_string_lossy()}), &ctx)
            .text();
        assert!(outside.contains("不在"), "{outside}");
        let format = TranscribeTool
            .invoke(&json!({"path": "/chat/note.txt"}), &ctx)
            .text();
        assert!(format.contains("note.txt"), "{format}");
        let empty = TranscribeTool
            .invoke(&json!({"path": "/chat/empty.wav"}), &ctx)
            .text();
        assert!(empty.contains("空的"), "{empty}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_reply_without_text_says_what_came_back() {
        let dir = scratch("reply");
        let chat = dir.join("chat");
        let audio = dir.join("audio");
        std::fs::create_dir_all(&chat).unwrap();
        std::fs::create_dir_all(&audio).unwrap();
        std::fs::write(chat.join("note.wav"), b"RIFFx").unwrap();
        let (base, _received) = fake_server(br#"{"error":"nope"}"#.to_vec(), 1);
        let policy = policy();
        let voice = VoiceCaps {
            asr: Some(test_slot("openai", &base, "k")),
            ..VoiceCaps::default()
        };
        let transport = PlainHttpTransport::new();
        let outcome = TranscribeTool.invoke(
            &json!({"path": "/chat/note.wav"}),
            &context(&policy, &voice, &chat, &audio, &transport),
        );
        assert!(outcome.text().contains("text"), "{}", outcome.text());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_tool_is_not_declared_while_voice_is_off() {
        let registry = crate::tools::ToolRegistry::workspace_defaults();
        assert!(registry.names().contains(&"Transcribe"));
        let off = AssistantPolicy::locked_down();
        assert!(registry
            .specs_for(&off)
            .iter()
            .all(|spec| spec.name != "Transcribe"));
        let on = AssistantPolicy::locked_down().enable_voice(true);
        assert!(registry
            .specs_for(&on)
            .iter()
            .any(|spec| spec.name == "Transcribe"));
    }
}
