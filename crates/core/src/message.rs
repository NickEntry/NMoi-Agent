//! 消息与原子单元（设计文档 §4.2、§5.2）。
//!
//! 原子单元是所有编辑操作的最小单位，也是触发器检查点的最小单位：
//!
//! ```text
//! 单元 A：assistant(tool_calls[n]) + 紧随的全部 tool_result[n]
//! 单元 B：一条完整的 user 或 assistant 文本消息（无 tool_call）
//! ```
//!
//! 并行工具调用必须等全部 result 到齐才算单元闭合；未闭合的单元禁止编辑。

use std::collections::{BTreeMap, BTreeSet};
use std::fmt;
use std::str::FromStr;

use serde::{Deserialize, Serialize};

use crate::clock::LogicalClock;
use crate::ids::{ArchiveRef, MessageId, UnitId};
use crate::source::SourceTag;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    System,
    User,
    Assistant,
    Tool,
}

impl Role {
    pub fn as_str(self) -> &'static str {
        match self {
            Role::System => "system",
            Role::User => "user",
            Role::Assistant => "assistant",
            Role::Tool => "tool",
        }
    }
}

impl fmt::Display for Role {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for Role {
    type Err = UnitError;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        match value {
            "system" => Ok(Role::System),
            "user" => Ok(Role::User),
            "assistant" => Ok(Role::Assistant),
            "tool" => Ok(Role::Tool),
            other => Err(UnitError::UnknownRole(other.to_string())),
        }
    }
}

/// 内容形态 F1–F5（§2.2）。库里存成 `F1` / `F2:1000:1000` 这样的短串。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub enum ContentForm {
    /// F1 全文。
    Full,
    /// F2 截断 + 尾注：头 N token + 尾 M token + 归档标记。
    Truncated { head_tokens: u32, tail_tokens: u32 },
    /// F3 masking 占位符，约 10 token。
    Masked,
    /// F4 仅指针，约 40 token。
    Pointer,
    /// F5 索引摘要，约 20 token；不承担内容职责。
    IndexOnly,
}

/// 上下文管理档位（D576）：模型对上下文的**编辑权**到哪一档。
///
/// 这不是"内容留多少"（那是 `router` + `ContentForm` 的事），而是
/// **模型能对上下文做什么**。设计稿 `Context-Plans/context-modes-design-v1.1.md`
/// 的四种模式：
///
/// | 档 | 是什么 | 模型能做什么 |
/// |---|---|---|
/// | 一 | 全量保留 | 什么都不做（与普通 AI 客户端一样） |
/// | 二 | 规则路由 | 规则在写入时刻定形态，模型不参与 |
/// | 三 | 模型决策 | 模型打标（`mark_context`），策略层执行 |
/// | 四 | 灰烬模式 | 模型有完全编辑权（`ctx_*`） |
///
/// **默认是一**：用户没有明确选过的话，行为与普通客户端完全一致——
/// 不路由、不归档、不给编辑工具。
///
/// `FormLevel`（F1–F4）以前占着这个名字，但它其实是"内容形态档"，
/// 跟这里的编辑权是两件事（D183 记过这次混淆）。现在名字让出来了。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, PartialOrd, Ord)]
pub enum ContextMode {
    /// 模式一：全量保留。什么都不做。
    #[default]
    Full,
    /// 模式二：规则路由。写入时刻按规则定形态（`router` + `form` + `archive`）。
    Rule,
    /// 模式三：模型决策。模型打标，策略层在 epoch 边界执行。
    Mark,
    /// 模式四：灰烬模式。模型有完全编辑权。
    Ash,
}

impl ContextMode {
    /// 认 `1`–`4` 或者 `full` / `rule` / `mark` / `ash`；认不出就是一。
    ///
    /// **认不出退到最低那一档**：宁可什么都不做，也别把用户的上下文悄悄改掉。
    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "2" | "rule" => Self::Rule,
            "3" | "mark" => Self::Mark,
            "4" | "ash" => Self::Ash,
            _ => Self::Full,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Full => "full",
            Self::Rule => "rule",
            Self::Mark => "mark",
            Self::Ash => "ash",
        }
    }

    /// 这一档做不做规则路由（模式二及以上）。
    pub fn routes_forms(self) -> bool {
        self >= Self::Rule
    }

    /// 这一档给不给模型打标工具（模式三及以上）。
    pub fn allows_mark(self) -> bool {
        self >= Self::Mark
    }

    /// 这一档给不给模型完全编辑权（模式四）。
    pub fn allows_edit(self) -> bool {
        self >= Self::Ash
    }
}

impl ContentForm {
    /// 是否仍是"原文形态"。F1/F2 保留了原文片段，F3–F5 只留指针。
    pub fn retains_content(self) -> bool {
        matches!(self, ContentForm::Full | ContentForm::Truncated { .. })
    }

    /// 是否必须带归档引用。除全文外的形态都指向归档里的原文。
    pub fn requires_archive(self) -> bool {
        !matches!(self, ContentForm::Full)
    }

    pub fn code(self) -> &'static str {
        match self {
            ContentForm::Full => "F1",
            ContentForm::Truncated { .. } => "F2",
            ContentForm::Masked => "F3",
            ContentForm::Pointer => "F4",
            ContentForm::IndexOnly => "F5",
        }
    }
}

impl fmt::Display for ContentForm {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ContentForm::Full => f.write_str("F1"),
            ContentForm::Truncated {
                head_tokens,
                tail_tokens,
            } => write!(f, "F2:{head_tokens}:{tail_tokens}"),
            ContentForm::Masked => f.write_str("F3"),
            ContentForm::Pointer => f.write_str("F4"),
            ContentForm::IndexOnly => f.write_str("F5"),
        }
    }
}

impl FromStr for ContentForm {
    type Err = UnitError;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        let mut parts = value.split(':');
        let code = parts.next().unwrap_or_default();
        match code {
            "F1" => Ok(ContentForm::Full),
            "F2" => {
                let head = parts
                    .next()
                    .and_then(|v| v.parse().ok())
                    .ok_or_else(|| UnitError::MalformedForm(value.to_string()))?;
                let tail = parts
                    .next()
                    .and_then(|v| v.parse().ok())
                    .ok_or_else(|| UnitError::MalformedForm(value.to_string()))?;
                Ok(ContentForm::Truncated {
                    head_tokens: head,
                    tail_tokens: tail,
                })
            }
            "F3" => Ok(ContentForm::Masked),
            "F4" => Ok(ContentForm::Pointer),
            "F5" => Ok(ContentForm::IndexOnly),
            _ => Err(UnitError::MalformedForm(value.to_string())),
        }
    }
}

impl TryFrom<String> for ContentForm {
    type Error = UnitError;

    fn try_from(value: String) -> Result<Self, Self::Error> {
        Self::from_str(&value)
    }
}

impl From<ContentForm> for String {
    fn from(value: ContentForm) -> Self {
        value.to_string()
    }
}

/// 助手发起的一次工具调用。`arguments` 保留原始 JSON 字符串，不在这里解析。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OutgoingToolCall {
    pub id: String,
    pub name: String,
    pub arguments: String,
}

impl OutgoingToolCall {
    pub fn new(
        id: impl Into<String>,
        name: impl Into<String>,
        arguments: impl Into<String>,
    ) -> Self {
        Self {
            id: id.into(),
            name: name.into(),
            arguments: arguments.into(),
        }
    }
}

/// 一块随消息发出去的媒体（D208 / 其他模态上下文）。
///
/// `data` 是 base64（**不带** `data:` 前缀）：库里存原始字节，发请求时才编码一次，
/// 这样同一张图不会在库里躺两份（一份 bytes、一份 base64）。
///
/// 一个部件带 `kind`：请求体里四种形状不一样（`image_url` / `video_url` /
/// `input_audio` / `file`），只靠 mime 现推会在四个地方各写一遍。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ImagePart {
    /// 例如 `image/jpeg`、`audio/mpeg`。上游按它拼 `data:` URL。
    pub mime: String,
    /// 原始字节的 base64。
    ///
    /// 走链接那一份（[`ImagePart::link`]）这里是空串——那时候字节在别人服务器上，
    /// 我们手上只有地址。两样至少有一个非空，判据见 [`ImagePart::url`]。
    pub data: String,
    /// 走哪种块。老库里没有这一列，读出来按 mime 推（[`kind_of_mime`]）。
    #[serde(default = "default_media_kind")]
    pub kind: MediaKind,
    /// 给上游看的文件名（`file` 块要它）。空 = 没有。
    #[serde(default)]
    pub name: String,
    /// 这个媒体的地址（D552）：`http(s)://…`。空 = 走内联的 base64。
    ///
    /// 为什么要有这一格：有些图片本来就在别人的服务器上（MCP 的 `resource_link`），
    /// 把它整份下载下来再 base64 一遍，等于为一个链接付一次流量加一次 4/3 的膨胀。
    /// 而 `remote_images` 那个开关说的是"**允不允许**这样发"——
    /// 不允许的时候由调用方把它下下来转成 base64，不允许走这条路。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub url: String,
}

fn default_media_kind() -> MediaKind {
    MediaKind::Image
}

impl ImagePart {
    /// 按 mime 判块种类的快捷构造。界面那边只给 mime 与字节，kind 由这里推一次。
    pub fn new(mime: impl Into<String>, data: impl Into<String>) -> Self {
        let mime = mime.into();
        Self {
            kind: kind_of_mime(&mime),
            mime,
            data: data.into(),
            name: String::new(),
            url: String::new(),
        }
    }

    /// 一个**链接**形态的媒体（D552）：只给地址，不带字节。
    ///
    /// 只对图片有意义：三家里只有图片的 `image_url` 收一个 http(s) 地址，
    /// 音频与文档都得内联（见 `media_wire` 那张表）。所以别的种类在这里直接退化成
    /// "没有这一份"——调用方该先把它下载下来。
    pub fn link(mime: impl Into<String>, url: impl Into<String>) -> Self {
        let mime = mime.into();
        Self {
            kind: kind_of_mime(&mime),
            mime,
            data: String::new(),
            name: String::new(),
            url: url.into(),
        }
    }

    /// 带上文件名（`file` 块要它）。
    pub fn named(mut self, name: impl Into<String>) -> Self {
        self.name = name.into();
        self
    }

    /// 发给上游的那个"地址"：有 `url` 就用它，否则把 base64 拼成 `data:` URL。
    ///
    /// 两个消费点（`media_wire` 的四个块、`media_tokens` 的估算）都读这一个函数，
    /// 免得两处各判一次、迟早分叉。
    pub fn url(&self) -> String {
        if !self.url.is_empty() {
            return self.url.clone();
        }
        format!("data:{};base64,{}", self.mime, self.data)
    }

    /// 这一份是不是"只给了链接"（手上没有字节）。
    pub fn is_link(&self) -> bool {
        !self.url.is_empty() && self.data.is_empty()
    }
}

/// 上下文里的四种媒体。它们都是**不通过正文**传的那一类：
/// 图片走 `image_url`、视频走 `video_url`、音频走 `input_audio`、
/// PDF/表格走 `file`——四种形状不同，开关与上限却是同一件事。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MediaKind {
    #[default]
    Image,
    Video,
    Audio,
    Document,
}

impl MediaKind {
    pub fn as_str(self) -> &'static str {
        match self {
            MediaKind::Image => "image",
            MediaKind::Video => "video",
            MediaKind::Audio => "audio",
            MediaKind::Document => "document",
        }
    }

    pub fn parse(text: &str) -> Option<Self> {
        match text.trim().to_ascii_lowercase().as_str() {
            "image" => Some(MediaKind::Image),
            "video" => Some(MediaKind::Video),
            "audio" => Some(MediaKind::Audio),
            "document" | "pdf" | "file" => Some(MediaKind::Document),
            _ => None,
        }
    }
}

/// 按 mime 判块种类。判不出的当 `Document`：宁可让上游说"不收这个"，
/// 也不要把它当图片编进 `image_url`（那会被网关当成坏图丢掉，什么话都不说）。
pub fn kind_of_mime(mime: &str) -> MediaKind {
    let lowered = mime.trim().to_ascii_lowercase();
    if lowered.starts_with("image/") {
        MediaKind::Image
    } else if lowered.starts_with("video/") {
        MediaKind::Video
    } else if lowered.starts_with("audio/") {
        MediaKind::Audio
    } else {
        MediaKind::Document
    }
}

/// 一份随用户消息发出去的文件（D337）。
///
/// 与 `ImagePart` 的区别：图片要编进请求体，文件只落盘；`data` 只是**传输**用的，
/// 进了库就变成 [`FileRef`]（名字 / 大小 / 类型 / 相对路径），请求里最多出现一行清单。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FilePart {
    /// 用户看到的名字（文件选择器给的那个）。
    pub name: String,
    pub mime: String,
    /// 原始字节的 base64。
    pub data: String,
}

/// 库里的一条文件附件（D337）：**不带字节**。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileRef {
    pub id: String,
    pub name: String,
    pub mime: String,
    pub size: u64,
    /// 相对会话 `chat/` 的文件名——模型读的路径是 `/chat/<relative>`。
    pub relative: String,
}

/// 消息里的一块（D255）。
///
/// 库里存的就是这一串 parts；`Message::text()` / `reasoning()` / `tool_calls()`
/// 都是从它投影出来的，不再是另一份数据。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum Part {
    /// 正文。
    Text { id: String, text: String },
    /// 思考。`signature` 是加密思维链（Claude 的 `signature` / `redacted_thinking` 的 `data`、
    /// Responses 的 `encrypted_content`、Gemini 的 `thoughtSignature`，D592）；
    /// `digest` 是产出这条思考时消息内容的指纹——回传前比对，消息被编辑/压缩过就不回传。
    Reasoning {
        id: String,
        text: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        signature: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        digest: Option<String>,
    },
    /// 一次工具调用（参数原文）。
    Tool(ToolPart),
    /// 一张随消息发出去的图：只引用附件表里的那一行，不重复存字节（D208）。
    Image {
        id: String,
        attachment: String,
        mime: String,
        size: u64,
    },
    /// 断块 / 声明行（P4.1）。
    Notice {
        id: String,
        code: String,
        text: String,
    },
    /// 这一轮失败时留下的报错块（D648）：挂在助手消息末尾，**不进上下文**，点「已读」就删。
    Error {
        id: String,
        code: String,
        text: String,
        at: i64,
    },
}

impl Part {
    /// 这一块在消息里的 id（`p1`、`p2`…）。稳定、不复用。
    pub fn id(&self) -> &str {
        match self {
            Part::Text { id, .. }
            | Part::Reasoning { id, .. }
            | Part::Image { id, .. }
            | Part::Notice { id, .. }
            | Part::Error { id, .. } => id,
            Part::Tool(tool) => &tool.part,
        }
    }

    pub fn kind(&self) -> &'static str {
        match self {
            Part::Text { .. } => "text",
            Part::Reasoning { .. } => "reasoning",
            Part::Tool(_) => "tool",
            Part::Image { .. } => "image",
            Part::Notice { .. } => "notice",
            Part::Error { .. } => "error",
        }
    }

    /// 这一块的文字（工具块没有：它的文字在 `arguments` 与结果里）。
    pub fn text(&self) -> Option<&str> {
        match self {
            Part::Text { text, .. }
            | Part::Reasoning { text, .. }
            | Part::Notice { text, .. }
            | Part::Error { text, .. } => Some(text),
            Part::Tool(_) | Part::Image { .. } => None,
        }
    }
}

impl Part {
    /// 落库的那一份（`message_parts.body`）：只放这一种块自己的字段。
    pub fn body(&self) -> serde_json::Value {
        match self {
            Part::Text { text, .. } => serde_json::json!({ "text": text }),
            Part::Reasoning {
                text,
                signature,
                digest,
                ..
            } => {
                let mut body = serde_json::json!({ "text": text });
                if let Some(sig) = signature.as_deref().filter(|s| !s.is_empty()) {
                    body["signature"] = serde_json::json!(sig);
                }
                if let Some(d) = digest.as_deref().filter(|s| !s.is_empty()) {
                    body["digest"] = serde_json::json!(d);
                }
                body
            }
            Part::Notice { code, text, .. } => serde_json::json!({ "code": code, "text": text }),
            Part::Error { code, text, at, .. } => {
                serde_json::json!({ "code": code, "text": text, "at": at })
            }
            Part::Tool(tool) => {
                // `note` 只在有值时写：老库里没有这个键，读的时候当 `None`。
                // 写一个 `null` 进去等于给每一块都加一个"这个键存在但没值"，
                // 而"有没有这个键"在别处是要当判据用的。
                let mut body = serde_json::json!({
                    "call_id": tool.call_id,
                    "name": tool.name,
                    "arguments": tool.arguments,
                    "output": tool.output,
                    "status": tool.status.as_str(),
                });
                if let Some(note) = tool.note.as_deref().filter(|text| !text.is_empty()) {
                    body["note"] = serde_json::json!(note);
                }
                body
            }
            Part::Image {
                attachment,
                mime,
                size,
                ..
            } => serde_json::json!({ "attachment": attachment, "mime": mime, "size": size }),
        }
    }

    /// 从库里那一行拼回来。`kind` 不认识就报错——猜一种块比报错危险得多。
    pub fn from_body(part_id: String, kind: &str, body: &str) -> Result<Self, String> {
        let value: serde_json::Value = serde_json::from_str(body)
            .map_err(|error| format!("块 {part_id} 的 body 不是合法 JSON：{error}"))?;
        let text = |key: &str| {
            value
                .get(key)
                .and_then(|slot| slot.as_str())
                .unwrap_or_default()
                .to_string()
        };
        match kind {
            "text" => Ok(Part::Text {
                id: part_id,
                text: text("text"),
            }),
            "reasoning" => Ok(Part::Reasoning {
                id: part_id,
                text: text("text"),
                signature: value
                    .get("signature")
                    .and_then(|slot| slot.as_str())
                    .filter(|text| !text.is_empty())
                    .map(str::to_string),
                digest: value
                    .get("digest")
                    .and_then(|slot| slot.as_str())
                    .filter(|text| !text.is_empty())
                    .map(str::to_string),
            }),
            "notice" => Ok(Part::Notice {
                id: part_id,
                code: text("code"),
                text: text("text"),
            }),
            "error" => Ok(Part::Error {
                id: part_id,
                code: text("code"),
                text: text("text"),
                at: value.get("at").and_then(|slot| slot.as_i64()).unwrap_or(0),
            }),
            "tool" => Ok(Part::Tool(ToolPart {
                part: part_id,
                call_id: text("call_id"),
                name: text("name"),
                arguments: text("arguments"),
                output: text("output"),
                // v15 的块没有 status，迁移（v16）会把它们补成 ok；
                // 这里再兜一次，是为了让"少一个字段"不至于让整条会话打不开。
                status: value
                    .get("status")
                    .and_then(|slot| slot.as_str())
                    .unwrap_or("ok")
                    .parse()
                    .unwrap_or(ToolStatus::Ok),
                // 老库里没有这个键：`None` 就是"还没写过"，与"写了个空串"要分开。
                note: value
                    .get("note")
                    .and_then(|slot| slot.as_str())
                    .filter(|text| !text.is_empty())
                    .map(str::to_string),
            })),
            "image" => Ok(Part::Image {
                id: part_id,
                attachment: text("attachment"),
                mime: text("mime"),
                size: value
                    .get("size")
                    .and_then(|slot| slot.as_u64())
                    .unwrap_or(0),
            }),
            other => Err(format!("不认识的块类型 `{other}`")),
        }
    }
}

/// 一次工具调用的结局（D258）。
///
/// `Pending` 只活在内存里：落库的单元必须是三者之一（D252 只存结束）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ToolStatus {
    Pending,
    Ok,
    Error,
    Killed,
}

impl ToolStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            ToolStatus::Pending => "pending",
            ToolStatus::Ok => "ok",
            ToolStatus::Error => "error",
            ToolStatus::Killed => "killed",
        }
    }

    pub fn is_finished(self) -> bool {
        !matches!(self, ToolStatus::Pending)
    }
}

impl fmt::Display for ToolStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for ToolStatus {
    type Err = UnitError;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        match value {
            "pending" => Ok(ToolStatus::Pending),
            "ok" => Ok(ToolStatus::Ok),
            "error" => Ok(ToolStatus::Error),
            "killed" => Ok(ToolStatus::Killed),
            other => Err(UnitError::UnknownToolStatus(other.to_string())),
        }
    }
}

/// 一次工具调用那一块。
///
/// `part` 与 `call_id` 是两样东西：前者是"这条消息里的第几块"，后者是模型给的调用 id
/// （结果按它配对）。混成一个字段的话，改一次调用 id 会把 part 的身份也改掉。
///
/// `output` 是结果原文（D258）：以前它是同一单元里另一条 `role=tool` 的消息，
/// 现在并进这一块——一条消息 = 一轮，界面上那行工具本来也只有一格。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ToolPart {
    pub part: String,
    pub call_id: String,
    pub name: String,
    pub arguments: String,
    pub output: String,
    pub status: ToolStatus,
    /// 这一块在做什么的一句话描述（D577）。`None` = 还没写过。
    ///
    /// 与 `ArchiveEntry.note`（归档内容的索引摘要，D322）是**两样东西**：
    /// 那个说"这段内容里有什么"，这个说"这次调用在做什么"。
    ///
    /// 三态（D577）由**读的时候**决定怎么用它：禁用 → 不发给模型、也不生成；
    /// 仅自己可见 → 只在界面上显示；启用 → 发给模型。
    /// 三种状态都不删这个字段——用户关掉之后，已经写好的描述还在。
    pub note: Option<String>,
}

/// 一条消息。归属某个原子单元，`seq` 在会话内递增。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Message {
    pub id: MessageId,
    pub unit_id: UnitId,
    pub role: Role,
    pub source: SourceTag,
    /// 这一条的全部块，按顺序。正文、思考、工具调用都在这里。
    parts: Vec<Part>,
    pub form: ContentForm,
    pub tokens: u32,
    pub created_at: i64,
    pub logical_clock: LogicalClock,
    pub archived_ref: Option<ArchiveRef>,
    /// 内容必须保留原文（失败/错误/异常），禁止任何压缩（§2.3.2）。
    pub protected: bool,
    /// 位置锁定：不参与重排（§4.3 ctx_pin）。
    pub pinned: bool,
    /// 用户锁定：禁止内容编辑，也禁止重排（Q7），但**允许压缩**（新的正交标记）。
    pub locked: bool,
    /// 编辑版本号。每次内容 / 思考 / 工具块被改写加一，用于审计与同步冲突判断。
    pub revision: u32,
    /// 这一轮改过哪些文件（D372）。**只挂在整轮的最后一条**上——
    /// 一轮多往返时，变更属于"这一轮"而不是"某一次往返"。
    ///
    /// 空 = 没改文件（绝大多数轮次）。落库进 `messages.changes_json`（v21）。
    #[serde(default)]
    pub changes: Vec<crate::changes::FileChange>,
    /// 这一轮**没说完整**：断流、被掐断、用户点了停止（D21）。
    #[serde(default)]
    pub incomplete: bool,
    /// 端点报回来的用量（D442）。**只挂在整轮的最后一条**上。
    ///
    /// `None` 有两种含义，界面上要分开说：端点没回 usage（很多自建端点不实现），
    /// 或者这一行不是"正常请求结束的那条"（中间的工具往返）。
    /// 界面上 `None` 写 `unknown tokens`，**不拿预估值顶上**——那会让人以为端点回了。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usage: Option<crate::budget::Usage>,
    /// 这一条是不是**这一轮的最后一条**（D442）。
    ///
    /// 它跟 [usage] 是两件事：`usage` 说的是"端点回了什么"，这一位说的是
    /// "这一行该不该显示那一行用量"。两者合起来才能区分三种情况：
    ///
    /// | `turn_end` | `usage` | 界面 |
    /// |---|---|---|
    /// | false | — | 不显示（工具往返的中间消息） |
    /// | true | `Some` | `641642 tokens` |
    /// | true | `None` | `unknown tokens`（端点没回） |
    #[serde(default)]
    pub turn_end: bool,
}

impl Message {
    /// 构造一条全文消息（F1）。正文为空时**不造空块**——`validate` 会拒。
    pub fn text(
        id: MessageId,
        role: Role,
        source: SourceTag,
        content: impl Into<String>,
        tokens: u32,
        created_at: i64,
        logical_clock: LogicalClock,
    ) -> Self {
        let unit_id = id.unit();
        let content = content.into();
        let mut parts = Vec::new();
        if !content.is_empty() {
            parts.push(Part::Text {
                id: "p1".to_string(),
                text: content,
            });
        }
        Self {
            id,
            unit_id,
            role,
            source,
            parts,
            form: ContentForm::Full,
            tokens,
            created_at,
            logical_clock,
            archived_ref: None,
            protected: false,
            pinned: false,
            locked: false,
            revision: 0,
            changes: Vec::new(),
            incomplete: false,
            usage: None,
            turn_end: false,
        }
    }

    /// 构造带工具调用的 assistant 消息。
    pub fn tool_call_message(
        id: MessageId,
        calls: Vec<OutgoingToolCall>,
        tokens: u32,
        created_at: i64,
        logical_clock: LogicalClock,
    ) -> Self {
        let mut message = Self::text(
            id,
            Role::Assistant,
            SourceTag::ToolCall,
            String::new(),
            tokens,
            created_at,
            logical_clock,
        );
        message.set_tool_calls(calls);
        message
    }

    /// 这一条的全部块，按顺序。
    pub fn parts(&self) -> &[Part] {
        &self.parts
    }

    /// 正文 = 全部 `Text` 块按顺序拼起来。多块之间空一行。
    ///
    /// 为什么是拼接而不是"取第一块"：一轮里正文可以被工具调用隔成两段，
    /// 两段都是这条消息说的话，只显示一段等于丢字。
    pub fn content(&self) -> String {
        self.parts
            .iter()
            .filter_map(|part| match part {
                Part::Text { text, .. } => Some(text.as_str()),
                _ => None,
            })
            .filter(|text| !text.is_empty())
            .collect::<Vec<_>>()
            .join("\n\n")
    }

    /// 一条消息的全部可读内容：正文 + 工具调用与结果（D594）。
    ///
    /// `content()` 只拼 `Text` 块。折行（D258）之后工具结果在 `Part::Tool.output` 里，
    /// 压缩材料、归档、兜底清单只读 `content()` 会把整段工具结果丢掉。
    /// 思考不在里面：它有自己的出口（`reasoning()`），带不带由调用方决定。
    pub fn full_text(&self) -> String {
        let mut out = self.content();
        for call in self.tool_calls() {
            if !out.is_empty() {
                out.push('\n');
            }
            out.push_str(&format!(
                "→ {}({})\n{}",
                call.name, call.arguments, call.output
            ));
        }
        out
    }

    /// 思考 = 第一个非空的 `Reasoning` 块。
    pub fn reasoning(&self) -> Option<String> {
        self.parts.iter().find_map(|part| match part {
            Part::Reasoning { text, .. } if !text.is_empty() => Some(text.clone()),
            _ => None,
        })
    }

    /// 加密思维链的签名（D592）。空 = 没有。
    pub fn reasoning_signature(&self) -> Option<String> {
        self.parts.iter().find_map(|part| match part {
            Part::Reasoning {
                signature: Some(sig),
                ..
            } if !sig.is_empty() => Some(sig.clone()),
            _ => None,
        })
    }

    /// 这份思考还配不配回传（D592）：签名要跟当前消息内容对得上。
    ///
    /// 编辑过正文 / 工具参数 / 思考文字，或者被压缩改写，`replay_digest` 就变了，
    /// 签名随之作废——宁可少回传一条思考，也不要把对不上的思考喂给模型。
    pub fn reasoning_replayable(&self) -> bool {
        let Some(part) = self.parts.iter().find_map(|part| match part {
            Part::Reasoning {
                digest: Some(digest),
                ..
            } if !digest.is_empty() => Some(digest.clone()),
            _ => None,
        }) else {
            return false;
        };
        part == self.replay_digest()
    }

    /// 给思考块盖上签名与指纹（D592）。没签名就只清掉旧的。
    ///
    /// 没有思考块但有签名（`redacted_thinking`：整块就是密文、没有可读文字）时，
    /// 补一个空文字的思考块——否则这条签名没地方存。
    pub fn seal_reasoning(&mut self, signature: Option<String>) {
        let signature = signature.filter(|sig| !sig.is_empty());
        let index = match self
            .parts
            .iter()
            .position(|part| matches!(part, Part::Reasoning { .. }))
        {
            Some(index) => Some(index),
            None if signature.is_some() => {
                let id = self.next_part_id();
                self.parts.insert(
                    0,
                    Part::Reasoning {
                        id,
                        text: String::new(),
                        signature: None,
                        digest: None,
                    },
                );
                Some(0)
            }
            None => None,
        };
        let Some(index) = index else { return };
        let digest = self.replay_digest();
        if let Part::Reasoning {
            signature: sig_slot,
            digest: digest_slot,
            ..
        } = &mut self.parts[index]
        {
            *sig_slot = signature;
            *digest_slot = Some(digest);
        }
    }

    /// 回传指纹（D592）：算的是"这条消息发出去时是什么样"。
    ///
    /// 正文、思考、工具调用与结果、声明行、图——任何一处变了，指纹就不一样。
    /// 不算 `signature` / `digest` 自己（否则是循环），也不算 `note`（它只在开启时进请求）。
    pub fn replay_digest(&self) -> String {
        let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
        let mut feed = |bytes: &[u8]| {
            for &byte in bytes {
                hash ^= u64::from(byte);
                hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
            }
        };
        for part in &self.parts {
            match part {
                Part::Text { text, .. } => {
                    feed(b"T");
                    feed(text.as_bytes());
                }
                Part::Reasoning { text, .. } => {
                    feed(b"R");
                    feed(text.as_bytes());
                }
                Part::Tool(tool) => {
                    feed(b"K");
                    feed(tool.call_id.as_bytes());
                    feed(b"\0");
                    feed(tool.name.as_bytes());
                    feed(b"\0");
                    feed(tool.arguments.as_bytes());
                    feed(b"\0");
                    feed(tool.output.as_bytes());
                }
                Part::Notice { text, .. } => {
                    feed(b"N");
                    feed(text.as_bytes());
                }
                Part::Error { code, text, .. } => {
                    feed(b"E");
                    feed(code.as_bytes());
                    feed(b"\0");
                    feed(text.as_bytes());
                }
                Part::Image { attachment, .. } => {
                    feed(b"I");
                    feed(attachment.as_bytes());
                }
            }
            feed(b"\x1f");
        }
        format!("{hash:016x}")
    }

    /// 这一条声明的工具调用（按顺序）。
    pub fn tool_calls(&self) -> Vec<&ToolPart> {
        self.parts
            .iter()
            .filter_map(|part| match part {
                Part::Tool(tool) => Some(tool),
                _ => None,
            })
            .collect()
    }

    /// 给 wire 用的那一份（`OutgoingToolCall` 只有 id / name / arguments）。
    pub fn outgoing_calls(&self) -> Vec<OutgoingToolCall> {
        self.tool_calls()
            .into_iter()
            .map(|tool| {
                OutgoingToolCall::new(
                    tool.call_id.clone(),
                    tool.name.clone(),
                    tool.arguments.clone(),
                )
            })
            .collect()
    }

    /// 下一个 part id：取现有里最大的号 +1，**不是** `len()+1`。
    ///
    /// 用长度算的话，删掉中间一块之后新加的块会拿到一个已经用过的号，
    /// 而 part id 是编辑与审计的定位手段（D255）——重号等于把两块认成一块。
    fn next_part_id(&self) -> String {
        let highest = self
            .parts
            .iter()
            .filter_map(|part| part.id().strip_prefix('p'))
            .filter_map(|digits| digits.parse::<u32>().ok())
            .max()
            .unwrap_or(0);
        format!("p{}", highest + 1)
    }

    /// 摘掉几块（按 part id）。删不存在的块是空操作。
    pub fn remove_parts(&mut self, ids: &[String]) {
        self.parts
            .retain(|part| !ids.iter().any(|id| id == part.id()));
    }

    /// 按种类摘块（D648）：报错块「已读」时用。
    pub fn remove_parts_by_kind(&mut self, kind: &str) {
        self.parts.retain(|part| part.kind() != kind);
    }

    /// 整份换掉（读库那条路用）。
    pub fn set_parts(&mut self, parts: Vec<Part>) {
        self.parts = parts;
    }

    /// **整份换掉工具块**（2026-11-26）：可以多一条、少一条、换个名字。
    ///
    /// `specs[i] = (name, arguments, output)`，顺序就是它们在这一条消息里的顺序。
    ///
    /// - `part` / `call_id` **按位置沿用旧的**：第 0 条还是第 0 条，第 1 条还是第 1 条。
    ///   多出来的现生成（`p` 取当前最大号 +1，不复用；`call_id` 是 uuid）。
    ///   让调用方去编这两个号，迟早会撞。
    /// - 新的那些一律 `Ok`：一条还没跑完的调用不该出现在历史里（D258 的"只存结束"）。
    /// - 位置：插在**第一个工具块原来的地方**；原来没有工具块就追加在末尾。
    ///
    /// 返回审计行 `(中文块名, 改之前, 改之后)`：新增与删除各算一行，改了的按三栏分开算。
    /// **没变的行不返回**——`edits` 表里一条"改了但内容一样"的记录只会让人以为写错了。
    pub fn replace_tools(
        &mut self,
        specs: &[(String, String, String, Option<String>)],
    ) -> Vec<(String, String, String)> {
        let old: Vec<ToolPart> = self
            .parts
            .iter()
            .filter_map(|part| match part {
                Part::Tool(tool) => Some(tool.clone()),
                _ => None,
            })
            .collect();
        let at = self
            .parts
            .iter()
            .position(|part| matches!(part, Part::Tool(_)));

        let mut rows: Vec<(String, String, String)> = Vec::new();
        let mut fresh: Vec<Part> = Vec::with_capacity(specs.len());
        for (index, (name, arguments, output, note)) in specs.iter().enumerate() {
            match old.get(index) {
                Some(was) => {
                    if was.name != *name {
                        rows.push((
                            format!("工具名 #{}", index + 1),
                            was.name.clone(),
                            name.clone(),
                        ));
                    }
                    if was.arguments != *arguments {
                        rows.push((
                            format!("工具参数 #{}", index + 1),
                            was.arguments.clone(),
                            arguments.clone(),
                        ));
                    }
                    if was.output != *output {
                        rows.push((
                            format!("工具结果 #{}", index + 1),
                            was.output.clone(),
                            output.clone(),
                        ));
                    }
                    fresh.push(Part::Tool(ToolPart {
                        part: was.part.clone(),
                        call_id: was.call_id.clone(),
                        name: name.clone(),
                        arguments: arguments.clone(),
                        output: output.clone(),
                        status: if output.is_empty() {
                            was.status
                        } else {
                            ToolStatus::Ok
                        },
                        // 调用方给了就用它的（界面整份提交时会给），
                        // 没给就沿用旧的——"只改参数"那条路上不该把描述抹掉。
                        note: note.clone().or_else(|| was.note.clone()),
                    }));
                }
                None => {
                    rows.push((
                        format!("新增工具 #{}", index + 1),
                        String::new(),
                        format!("{name} {arguments}"),
                    ));
                    let part = self.next_part_id();
                    fresh.push(Part::Tool(ToolPart {
                        part,
                        call_id: format!("call_{}", uuid::Uuid::now_v7()),
                        name: name.clone(),
                        arguments: arguments.clone(),
                        output: output.clone(),
                        status: ToolStatus::Ok,
                        note: None,
                    }));
                }
            }
        }
        for (index, gone) in old.iter().enumerate().skip(specs.len()) {
            rows.push((
                format!("删掉工具 #{}", index + 1),
                format!("{} {}", gone.name, gone.arguments),
                String::new(),
            ));
        }

        // 重排：非工具块保持原顺序，工具块整批换到"第一个工具块原来的位置"。
        let mut parts: Vec<Part> = self
            .parts
            .iter()
            .filter(|part| !matches!(part, Part::Tool(_)))
            .cloned()
            .collect();
        match at {
            Some(position) => {
                let position = position.min(parts.len());
                parts.splice(position..position, fresh);
            }
            None => parts.extend(fresh),
        }
        self.parts = parts;
        rows
    }

    /// 换掉正文：有 `Text` 块就改第一块，没有就补一块；空串等于把这一块去掉。
    pub fn set_text(&mut self, text: impl Into<String>) {
        let text = text.into();
        let position = self
            .parts
            .iter()
            .position(|part| matches!(part, Part::Text { .. }));
        match (position, text.is_empty()) {
            (Some(index), true) => {
                self.parts.remove(index);
            }
            (Some(index), false) => {
                if let Part::Text { text: slot, .. } = &mut self.parts[index] {
                    *slot = text;
                }
            }
            (None, false) => {
                // 正文排在工具调用**之前**：模型是先说话再调工具的，反了的话
                // 界面上就成了"先跑工具、后说话"，读起来像两次回答。
                let id = self.next_part_id();
                let at = self
                    .parts
                    .iter()
                    .position(|part| matches!(part, Part::Tool(_)))
                    .unwrap_or(self.parts.len());
                self.parts.insert(at, Part::Text { id, text });
            }
            (None, true) => {}
        }
    }

    /// 换掉思考：`None` / 空串等于把这一块去掉。
    pub fn set_reasoning(&mut self, text: Option<String>) {
        let text = text.unwrap_or_default();
        let position = self
            .parts
            .iter()
            .position(|part| matches!(part, Part::Reasoning { .. }));
        match (position, text.is_empty()) {
            (Some(index), true) => {
                self.parts.remove(index);
            }
            (Some(index), false) => {
                if let Part::Reasoning {
                    text: slot,
                    signature,
                    digest,
                    ..
                } = &mut self.parts[index]
                {
                    if *slot != text {
                        // 思考文字改了：原来的签名与指纹不再对得上（D592）。
                        *signature = None;
                        *digest = None;
                    }
                    *slot = text;
                }
            }
            (None, false) => {
                // 思考永远在最前：它是"说这句话之前想了什么"。
                let id = self.next_part_id();
                self.parts.insert(
                    0,
                    Part::Reasoning {
                        id,
                        text,
                        signature: None,
                        digest: None,
                    },
                );
            }
            (None, true) => {}
        }
    }

    /// 换掉全部工具调用块（按给定顺序）。
    ///
    /// **还在的调用保留原来的 part id**（D257）：id 是编辑与审计的定位手段，
    /// 每次重建都换一遍号，等于"改完这一块，下一块变成了别人"。
    pub fn set_tool_calls(&mut self, calls: Vec<OutgoingToolCall>) {
        let previous: Vec<(String, String, String, ToolStatus, Option<String>)> = self
            .parts
            .iter()
            .filter_map(|part| match part {
                Part::Tool(tool) => Some((
                    tool.call_id.clone(),
                    tool.part.clone(),
                    tool.output.clone(),
                    tool.status,
                    tool.note.clone(),
                )),
                _ => None,
            })
            .collect();
        self.parts.retain(|part| !matches!(part, Part::Tool(_)));
        for call in calls {
            let previous = previous
                .iter()
                .find(|(call_id, _, _, _, _)| *call_id == call.id);
            let part = previous
                .map(|(_, part, _, _, _)| part.clone())
                .unwrap_or_else(|| self.next_part_id());
            self.parts.push(Part::Tool(ToolPart {
                part,
                call_id: call.id,
                name: call.name,
                arguments: call.arguments,
                output: previous
                    .map(|(_, _, output, _, _)| output.clone())
                    .unwrap_or_default(),
                status: previous
                    .map(|(_, _, _, status, _)| *status)
                    .unwrap_or(ToolStatus::Pending),
                // 同一个 call_id 重建时，描述跟着走——它是"这次调用在做什么"，
                // 不是"这一块的内容"。重建一次就丢一次的话，流式刷新会把描述抹掉。
                note: previous.and_then(|(_, _, _, _, note)| note.clone()),
            }));
        }
    }

    /// 把某一次调用的结果写进那一块（D258）。返回是否找到了这次调用。
    ///
    /// 结果**不是另一条消息**：一条消息 = 一轮，工具那一行在界面上也只有一格。
    pub fn set_tool_output(
        &mut self,
        call_id: &str,
        output: impl Into<String>,
        status: ToolStatus,
    ) -> bool {
        for part in &mut self.parts {
            if let Part::Tool(tool) = part {
                if tool.call_id == call_id {
                    tool.output = output.into();
                    tool.status = status;
                    return true;
                }
            }
        }
        false
    }

    /// 给某一块工具写描述（D577）。返回是否找到了那一块。
    ///
    /// `None` 或空串 = 清空描述。**不清除这一块**，只把 `note` 置空：
    /// 与 `set_part_field` 同一条规矩——改的是字段，不是块的生死。
    pub fn set_tool_note(&mut self, part_id: &str, note: Option<&str>) -> bool {
        let clean = note.map(str::trim).filter(|text| !text.is_empty());
        for part in &mut self.parts {
            if let Part::Tool(tool) = part {
                if tool.part == part_id {
                    tool.note = clean.map(str::to_string);
                    return true;
                }
            }
        }
        false
    }

    /// 第 `index` 个工具调用的结果原文。
    pub fn tool_output(&self, index: usize) -> Option<&str> {
        self.tool_calls()
            .get(index)
            .map(|call| call.output.as_str())
    }

    /// 还有没有调用在等结果。
    pub fn pending_calls(&self) -> Vec<&str> {
        self.tool_calls()
            .into_iter()
            .filter(|call| !call.status.is_finished())
            .map(|call| call.call_id.as_str())
            .collect()
    }

    /// 按 part id 取这一块的主字段（正文 / 思考 / 通知的文字，工具块的参数或结果）。
    pub fn part_field(&self, part_id: &str, output: bool) -> Option<String> {
        let part = self.parts.iter().find(|part| part.id() == part_id)?;
        match (part, output) {
            (Part::Tool(tool), false) => Some(tool.arguments.clone()),
            (Part::Tool(tool), true) => Some(tool.output.clone()),
            (_, false) => part.text().map(str::to_string),
            (_, true) => None,
        }
    }

    /// 按 part id 换掉这一块的主字段。找不到返回 `false`。
    pub fn set_part_field(&mut self, part_id: &str, output: bool, text: impl Into<String>) -> bool {
        let text = text.into();
        for part in &mut self.parts {
            if part.id() != part_id {
                continue;
            }
            return match (part, output) {
                (Part::Tool(tool), false) => {
                    tool.arguments = text;
                    true
                }
                (Part::Tool(tool), true) => {
                    tool.output = text;
                    true
                }
                (Part::Text { text: slot, .. }, false)
                | (Part::Reasoning { text: slot, .. }, false)
                | (Part::Notice { text: slot, .. }, false)
                | (Part::Error { text: slot, .. }, false) => {
                    *slot = text;
                    true
                }
                _ => false,
            };
        }
        false
    }

    /// 第 `index` 个工具调用的参数原文。
    pub fn tool_argument(&self, index: usize) -> Option<String> {
        self.tool_calls()
            .get(index)
            .map(|call| call.arguments.clone())
    }

    /// 换掉第 `index` 个工具调用的参数。返回是否找到了那一块。
    pub fn set_tool_argument(&mut self, index: usize, arguments: impl Into<String>) -> bool {
        let arguments = arguments.into();
        let mut seen = 0;
        for part in &mut self.parts {
            if let Part::Tool(tool) = part {
                if seen == index {
                    tool.arguments = arguments;
                    return true;
                }
                seen += 1;
            }
        }
        false
    }

    /// 追加一块（id 自动排）。
    pub fn push_image(
        &mut self,
        attachment: impl Into<String>,
        mime: impl Into<String>,
        size: u64,
    ) {
        let id = self.next_part_id();
        self.parts.push(Part::Image {
            id,
            attachment: attachment.into(),
            mime: mime.into(),
            size,
        });
    }

    /// 挂一个报错块（D648）：这一轮失败时留下，界面点「已读」就删。
    pub fn push_error(&mut self, code: impl Into<String>, text: impl Into<String>, at: i64) {
        let id = self.next_part_id();
        self.parts.push(Part::Error {
            id,
            code: code.into(),
            text: text.into(),
            at,
        });
    }

    pub fn push_notice(&mut self, code: impl Into<String>, text: impl Into<String>) {
        let id = self.next_part_id();
        self.parts.push(Part::Notice {
            id,
            code: code.into(),
            text: text.into(),
        });
    }

    pub fn with_reasoning(mut self, reasoning: impl Into<String>) -> Self {
        self.set_reasoning(Some(reasoning.into()));
        self
    }

    /// 归属到指定单元。工具对单元里，第 2..n 条消息的 `seq` 与单元 `seq` 不同，
    /// 但 `unit_id` 必须统一指向单元本身，所以显式覆盖。
    pub fn with_unit(mut self, unit_id: UnitId) -> Self {
        self.unit_id = unit_id;
        self
    }

    pub fn with_archive(mut self, form: ContentForm, reference: ArchiveRef) -> Self {
        self.form = form;
        self.archived_ref = Some(reference);
        self
    }

    pub fn protect(mut self) -> Self {
        self.protected = true;
        self
    }

    /// 标记这一轮不完整（断流 / 被停止）。
    pub fn mark_incomplete(mut self, incomplete: bool) -> Self {
        self.incomplete = incomplete;
        self
    }

    pub fn with_lock(mut self, locked: bool) -> Self {
        self.locked = locked;
        self
    }

    /// 单条消息的结构校验。
    pub fn validate(&self) -> Result<(), UnitError> {
        let calls = self.tool_calls();
        if !calls.is_empty() && self.role != Role::Assistant {
            return Err(UnitError::CallsOnNonAssistant(self.id.clone()));
        }

        let mut seen = BTreeSet::new();
        for call in &calls {
            if call.call_id.is_empty() {
                return Err(UnitError::EmptyToolCallId(self.id.clone()));
            }
            if !seen.insert(call.call_id.clone()) {
                return Err(UnitError::DuplicateToolCallId {
                    message: self.id.clone(),
                    call: call.call_id.clone(),
                });
            }
        }

        if self.form.requires_archive() && self.archived_ref.is_none() {
            return Err(UnitError::FormWithoutArchive {
                message: self.id.clone(),
                form: self.form,
            });
        }

        // 工具块可以合法地没有正文（模型只想调工具）；其他角色一条块都没有说明构造路径有问题。
        if self.parts.is_empty() && calls.is_empty() {
            return Err(UnitError::EmptyMessage(self.id.clone()));
        }

        Ok(())
    }
}

/// 单元类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum UnitKind {
    /// 单元 B：一条完整文本消息。
    Turn,
    /// 单元 A：assistant(tool_calls) + 全部 tool_result。
    ToolPair,
}

impl UnitKind {
    pub fn as_str(self) -> &'static str {
        match self {
            UnitKind::Turn => "turn",
            UnitKind::ToolPair => "tool_pair",
        }
    }

    pub fn parse(value: &str) -> Result<Self, UnitError> {
        match value {
            "turn" => Ok(UnitKind::Turn),
            "tool_pair" => Ok(UnitKind::ToolPair),
            other => Err(UnitError::UnknownUnitKind(other.to_string())),
        }
    }
}

impl fmt::Display for UnitKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// 原子单元。编辑接口只接受它的 ID。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AtomicUnit {
    pub id: UnitId,
    pub kind: UnitKind,
    pub messages: Vec<Message>,
    pub created_at: i64,
    pub logical_clock: LogicalClock,
}

impl AtomicUnit {
    /// 单元 B。要求消息本身无工具调用。
    pub fn turn(message: Message) -> Result<Self, UnitError> {
        if !message.tool_calls().is_empty() || message.role == Role::Tool {
            return Err(UnitError::NotATurnMessage(message.id.clone()));
        }
        message.validate()?;
        Ok(Self {
            id: message.unit_id.clone(),
            kind: UnitKind::Turn,
            created_at: message.created_at,
            logical_clock: message.logical_clock,
            messages: vec![message],
        })
    }

    /// 单元 A。初始为未闭合，收到全部 result 后自动闭合。
    pub fn tool_pair(call_message: Message) -> Result<Self, UnitError> {
        if call_message.role != Role::Assistant {
            return Err(UnitError::ToolPairNotAssistant(call_message.id.clone()));
        }
        if call_message.tool_calls().is_empty() {
            return Err(UnitError::ToolPairWithoutCalls(call_message.id.clone()));
        }
        call_message.validate()?;
        Ok(Self {
            id: call_message.unit_id.clone(),
            kind: UnitKind::ToolPair,
            created_at: call_message.created_at,
            logical_clock: call_message.logical_clock,
            messages: vec![call_message],
        })
    }

    /// 把一次调用的结果写进这一轮的块里（D258）。
    ///
    /// 没有"追加一条结果消息"这条路了：一条消息 = 一轮，结果就长在调用块上。
    /// 重复、未知的结果一律拒绝。
    pub fn set_output(
        &mut self,
        call_id: &str,
        output: impl Into<String>,
        status: ToolStatus,
    ) -> Result<(), UnitError> {
        if self.kind != UnitKind::ToolPair {
            return Err(UnitError::NotAToolPair(self.id.clone()));
        }
        let head = self
            .messages
            .first_mut()
            .ok_or_else(|| UnitError::EmptyUnit(self.id.clone()))?;
        if !head.tool_calls().iter().any(|call| call.call_id == call_id) {
            return Err(UnitError::UnknownToolCall {
                unit: self.id.clone(),
                call: call_id.to_string(),
            });
        }
        if !head.set_tool_output(call_id, output, status) {
            return Err(UnitError::UnknownToolCall {
                unit: self.id.clone(),
                call: call_id.to_string(),
            });
        }
        Ok(())
    }

    /// 未闭合的调用 ID（按声明顺序）。
    pub fn pending_calls(&self) -> Vec<&str> {
        self.messages
            .first()
            .map(|message| message.pending_calls())
            .unwrap_or_default()
    }

    /// 所有调用是否都已到齐。
    pub fn is_closed(&self) -> bool {
        match self.kind {
            UnitKind::Turn => true,
            UnitKind::ToolPair => self.pending_calls().is_empty() && !self.call_ids().is_empty(),
        }
    }

    pub fn token_total(&self) -> u32 {
        self.messages.iter().map(|m| m.tokens).sum()
    }

    pub fn first_message(&self) -> &Message {
        // 构造时保证非空；这里用 expect 而不是 panic 路径的 Option 返回，
        // 因为空单元是类型系统的非法状态，构造入口全部拒绝。
        self.messages.first().expect("atomic unit 至少有一条消息")
    }

    pub fn last_message(&self) -> &Message {
        self.messages.last().expect("atomic unit 至少有一条消息")
    }

    /// 整个单元的结构校验。可对未闭合单元调用（校验已有部分）。
    pub fn validate(&self) -> Result<(), UnitError> {
        if self.messages.is_empty() {
            return Err(UnitError::EmptyUnit(self.id.clone()));
        }
        let mut previous_clock = self.logical_clock;
        for (index, message) in self.messages.iter().enumerate() {
            message.validate()?;
            if message.unit_id != self.id {
                return Err(UnitError::WrongUnit {
                    expected: self.id.clone(),
                    actual: message.unit_id.clone(),
                });
            }
            if index > 0 && message.logical_clock <= previous_clock {
                return Err(UnitError::UnitClockNotMonotonic {
                    unit: self.id.clone(),
                    message: message.id.clone(),
                });
            }
            previous_clock = message.logical_clock;
        }

        match self.kind {
            UnitKind::Turn => {
                if self.messages.len() != 1 {
                    return Err(UnitError::TurnUnitHasExtraMessages(self.id.clone()));
                }
                let message = &self.messages[0];
                if message.role == Role::Tool || !message.tool_calls().is_empty() {
                    return Err(UnitError::NotATurnMessage(message.id.clone()));
                }
            }
            UnitKind::ToolPair => {
                let head = &self.messages[0];
                if head.role != Role::Assistant || head.tool_calls().is_empty() {
                    return Err(UnitError::ToolPairNotAssistant(head.id.clone()));
                }
                if self.messages.len() != 1 {
                    return Err(UnitError::ToolPairHasExtraMessages(self.id.clone()));
                }
                let mut seen: BTreeSet<&str> = BTreeSet::new();
                for call in head.tool_calls() {
                    if !seen.insert(call.call_id.as_str()) {
                        return Err(UnitError::DuplicateToolCallId {
                            message: head.id.clone(),
                            call: call.call_id.clone(),
                        });
                    }
                }
                // 结构性校验到这里为止：`Pending` 是合法的内存状态，也是老库里的真实形状。
                // "落库必须是闭合的"由写入路径把关（`Storage::append_unit`），
                // 读路径要能把老库读出来，交给 `reconcile` 去报。
            }
        }
        Ok(())
    }

    fn call_ids(&self) -> BTreeMap<&str, &ToolPart> {
        let mut map = BTreeMap::new();
        for message in &self.messages {
            for call in message.tool_calls() {
                map.insert(call.call_id.as_str(), call);
            }
        }
        map
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum UnitError {
    #[error("未知角色: {0}")]
    UnknownRole(String),
    #[error("未知单元类型: {0}")]
    UnknownUnitKind(String),
    #[error("未知工具状态: {0}")]
    UnknownToolStatus(String),
    #[error("非法内容形态: {0}")]
    MalformedForm(String),
    #[error("消息 {0} 内容为空")]
    EmptyMessage(MessageId),
    #[error("非 assistant 消息 {0} 带 tool_calls")]
    CallsOnNonAssistant(MessageId),
    #[error("消息 {0} 的工具调用 id 为空")]
    EmptyToolCallId(MessageId),
    #[error("消息 {message} 里工具调用 id 重复: {call}")]
    DuplicateToolCallId { message: MessageId, call: String },
    #[error("消息 {message} 的形态 {form} 需要归档引用")]
    FormWithoutArchive {
        message: MessageId,
        form: ContentForm,
    },
    #[error("单元 {0} 为空")]
    EmptyUnit(UnitId),
    #[error("单元 {0} 要求单条消息")]
    TurnUnitHasExtraMessages(UnitId),
    #[error("消息 {0} 不构成独立回合")]
    NotATurnMessage(MessageId),
    #[error("单元 {0} 不是工具对")]
    NotAToolPair(UnitId),
    #[error("工具对单元 {0} 的首条消息必须是带 tool_calls 的 assistant")]
    ToolPairNotAssistant(MessageId),
    #[error("消息 {0} 没有工具调用，不能开工具对单元")]
    ToolPairWithoutCalls(MessageId),
    #[error("工具对单元 {0} 只能有一条消息（结果长在调用块上）")]
    ToolPairHasExtraMessages(UnitId),
    #[error("单元 {0} 已闭合")]
    UnitAlreadyClosed(UnitId),
    #[error("单元 {0} 不是工具结果")]
    ResultNotTool(MessageId),
    #[error("单元不匹配：期望 {expected}，实际 {actual}")]
    WrongUnit { expected: UnitId, actual: UnitId },
    #[error("单元 {unit} 里没有调用 {call}")]
    UnknownToolCall { unit: UnitId, call: String },
    #[error("单元 {unit} 的调用 {call} 还没结果，不能落库")]
    ToolCallStillPending { unit: UnitId, call: String },
    #[error("单元 {unit} 的调用 {call} 已有结果")]
    DuplicateToolResult { unit: UnitId, call: String },
    #[error("单元 {unit} 的消息 {message} 逻辑时钟未递增")]
    UnitClockNotMonotonic { unit: UnitId, message: MessageId },
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ids::SessionId;

    /// parts 是唯一来源（D255）：正文、思考、工具调用都从它投影出来，改也改在它上面。
    #[test]
    fn parts_are_the_only_source_of_text_reasoning_and_calls() {
        let (id, clock) = setup(1);
        let mut message = Message::tool_call_message(
            id,
            vec![OutgoingToolCall::new("c1", "read_file", "{\"path\":\"a\"}")],
            3,
            0,
            clock,
        );
        assert_eq!(message.content(), "", "还没写正文");
        message.set_text("我先看看");
        message.set_reasoning(Some("想一想".to_string()));

        assert_eq!(message.content(), "我先看看");
        assert_eq!(message.reasoning().as_deref(), Some("想一想"));
        assert_eq!(message.tool_calls().len(), 1);
        assert_eq!(message.tool_calls()[0].call_id, "c1");
        assert_eq!(
            message.parts().iter().map(Part::kind).collect::<Vec<_>>(),
            vec!["reasoning", "text", "tool"],
            "思考 → 正文 → 工具，与界面上从上到下一致"
        );
        // 每块的身份稳定：改正文不会换掉工具块的名字。
        let part = message.tool_calls()[0].part.clone();
        message.set_text("换个说法");
        assert_eq!(message.tool_calls()[0].part, part);
        message.validate().unwrap();
    }

    /// 折行（D258）之后工具结果在 `Part::Tool.output` 里，`content()` 看不到它。
    /// `full_text()` 是压缩材料 / 归档 / 兜底清单读的那一份（D595）。
    #[test]
    fn full_text_includes_tool_calls_and_outputs() {
        let (id, clock) = setup(1);
        let mut message = Message::tool_call_message(
            id,
            vec![OutgoingToolCall::new(
                "c1",
                "read_file",
                "{\"path\":\"a.txt\"}",
            )],
            3,
            0,
            clock,
        );
        message.set_text("我先看看");
        message.set_tool_output("c1", "文件里是 hello", ToolStatus::Ok);
        assert_eq!(message.content(), "我先看看", "content() 只有正文");
        let text = message.full_text();
        assert!(text.contains("我先看看"), "{text}");
        assert!(text.contains("read_file"), "{text}");
        assert!(text.contains("a.txt"), "{text}");
        assert!(text.contains("文件里是 hello"), "{text}");
    }

    /// 改正文是**替换**不是追加：一条消息里不允许出现两个 Text 块。
    #[test]
    fn set_text_replaces_instead_of_appending() {
        let (id, clock) = setup(1);
        let mut message = Message::text(
            id,
            Role::Assistant,
            SourceTag::History,
            "第一版",
            3,
            0,
            clock,
        );
        message.set_text("第二版");
        assert_eq!(message.content(), "第二版");
        assert_eq!(
            message
                .parts()
                .iter()
                .filter(|part| part.kind() == "text")
                .count(),
            1,
            "只该有一块正文"
        );
    }

    fn setup(seq: u64) -> (MessageId, LogicalClock) {
        let session = SessionId::new();
        (MessageId::new(session, seq), LogicalClock::new(seq))
    }

    #[test]
    fn content_form_roundtrip() {
        for form in [
            ContentForm::Full,
            ContentForm::Truncated {
                head_tokens: 1000,
                tail_tokens: 512,
            },
            ContentForm::Masked,
            ContentForm::Pointer,
            ContentForm::IndexOnly,
        ] {
            assert_eq!(form.to_string().parse::<ContentForm>().unwrap(), form);
        }
        assert!("F6".parse::<ContentForm>().is_err());
        assert!("F2:1".parse::<ContentForm>().is_err());
    }

    #[test]
    fn pointer_form_requires_archive_ref() {
        let (id, clock) = setup(1);
        let mut message = Message::text(
            id.clone(),
            Role::Assistant,
            SourceTag::History,
            "x",
            1,
            0,
            clock,
        );
        message.form = ContentForm::Pointer;
        assert!(message.validate().is_err());
        message.archived_ref = Some(ArchiveRef::from_content("x"));
        assert!(message.validate().is_ok());
    }

    #[test]
    fn tool_pair_closes_when_all_results_arrive() {
        let (id, clock) = setup(1);
        let calls = vec![
            OutgoingToolCall::new("c1", "read_file", "{}"),
            OutgoingToolCall::new("c2", "bash", "{}"),
        ];
        let head = Message::tool_call_message(id.clone(), calls, 10, 0, clock);
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        assert!(!unit.is_closed());
        assert_eq!(unit.pending_calls(), vec!["c1", "c2"]);

        unit.set_output("c1", "a", ToolStatus::Ok).unwrap();
        assert_eq!(unit.pending_calls(), vec!["c2"]);

        unit.set_output("c2", "b", ToolStatus::Error).unwrap();
        assert!(unit.is_closed());
        unit.validate().unwrap();
        assert_eq!(unit.messages.len(), 1, "结果不再是一条消息");
        assert_eq!(unit.messages[0].tool_output(0), Some("a"));

        assert!(unit.set_output("c9", "x", ToolStatus::Ok).is_err());
    }

    #[test]
    fn unknown_tool_result_is_rejected() {
        let (id, clock) = setup(1);
        let head = Message::tool_call_message(
            id,
            vec![OutgoingToolCall::new("c1", "read_file", "{}")],
            1,
            0,
            clock,
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        let err = unit.set_output("nope", "x", ToolStatus::Ok).unwrap_err();
        assert!(matches!(err, UnitError::UnknownToolCall { .. }));
    }

    #[test]
    fn turn_unit_rejects_tool_messages() {
        let (id, clock) = setup(1);
        let mut message = Message::text(id, Role::Assistant, SourceTag::History, "x", 1, 0, clock);
        message.set_tool_calls(vec![OutgoingToolCall::new("c1", "bash", "{}")]);
        assert!(AtomicUnit::turn(message).is_err());
    }

    #[test]
    fn tool_call_message_is_invalid_without_unit_context() {
        let (id, clock) = setup(1);
        let head = Message::tool_call_message(
            id,
            vec![OutgoingToolCall::new("c1", "bash", "{}")],
            1,
            0,
            clock,
        );
        assert!(head.validate().is_ok());
    }

    #[test]
    fn incomplete_flag_is_optional_in_json() {
        // 旧数据 / 导入数据里没有这个字段，读的时候不能炸（`#[serde(default)]`）
        let session = SessionId::new();
        let message = Message::text(
            MessageId::new(session, 1),
            Role::Assistant,
            SourceTag::History,
            "半句",
            2,
            0,
            LogicalClock::new(1),
        );
        let mut value = serde_json::to_value(&message).unwrap();
        value.as_object_mut().unwrap().remove("incomplete");
        let parsed: Message = serde_json::from_value(value).expect("没有 incomplete 字段也该能读");
        assert!(!parsed.incomplete);

        // 有标记能往返
        let flagged = message.mark_incomplete(true);
        let round: Message =
            serde_json::from_value(serde_json::to_value(flagged).unwrap()).unwrap();
        assert!(round.incomplete);
    }

    // ---- 上下文管理档位（D576）----

    #[test]
    fn context_mode_parses_both_wire_forms() {
        assert_eq!(ContextMode::parse("full"), ContextMode::Full);
        assert_eq!(ContextMode::parse("rule"), ContextMode::Rule);
        assert_eq!(ContextMode::parse("mark"), ContextMode::Mark);
        assert_eq!(ContextMode::parse("ash"), ContextMode::Ash);
        assert_eq!(ContextMode::parse("2"), ContextMode::Rule);
        assert_eq!(ContextMode::parse("3"), ContextMode::Mark);
        assert_eq!(ContextMode::parse("4"), ContextMode::Ash);
        // 认不出退到最低那一档：宁可什么都不做，也别把上下文悄悄改掉。
        assert_eq!(ContextMode::parse("F4"), ContextMode::Full);
        assert_eq!(ContextMode::parse(""), ContextMode::Full);
        assert_eq!(ContextMode::parse("什么都不是"), ContextMode::Full);
    }

    #[test]
    fn context_mode_defaults_to_full() {
        // 默认必须是"什么都不做"——没选过档位的会话与普通 AI 客户端一样。
        assert_eq!(ContextMode::default(), ContextMode::Full);
        assert!(!ContextMode::Full.routes_forms());
    }

    #[test]
    fn context_mode_gates_are_ordered() {
        // 模式二及以上才做规则路由。
        assert!(ContextMode::Rule.routes_forms());
        assert!(ContextMode::Mark.routes_forms());
        assert!(ContextMode::Ash.routes_forms());
        // 模式三及以上才给打标工具。
        assert!(!ContextMode::Rule.allows_mark());
        assert!(ContextMode::Mark.allows_mark());
        assert!(ContextMode::Ash.allows_mark());
        // 只有模式四给完全编辑权。
        assert!(!ContextMode::Mark.allows_edit());
        assert!(ContextMode::Ash.allows_edit());
    }

    #[test]
    fn context_mode_wire_names_are_stable() {
        // 这两个词是 wire 契约：Kotlin 的 AppSettings 与 FFI 的 parse 都按它们对表。
        assert_eq!(ContextMode::Full.as_str(), "full");
        assert_eq!(ContextMode::Rule.as_str(), "rule");
        assert_eq!(ContextMode::Mark.as_str(), "mark");
        assert_eq!(ContextMode::Ash.as_str(), "ash");
    }
}
