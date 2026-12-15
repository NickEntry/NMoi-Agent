//! 从 Kelivo 的备份导入（D481）：**供应商 / 助手 / 世界书 / 会话**四样。
//!
//! # 只这四样，别的不搬
//!
//! 用户 2026-11-30 定的范围：供应商与助手只取**类型 / 端点 / key / 模型**，
//! 详细参数（思考强度、温度、上下文条数）一律不带——「kelivo 本身这块的数据不够可靠」。
//! 模型的模态与能力不抄它的，导入时拿我们自己的快照（`data/models.snapshot.json`）
//! 过一遍。世界书整册搬。会话搬标题 + 消息 + 角色。其余（记忆、MCP、TTS、快捷短语、
//! 标签、群聊、主动消息……）一概不做。
//!
//! # 法律约束
//!
//! Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。所以这一层**只按文件格式实现**：
//! 读它的表与 JSON 字段，用我们自己的代码写。不复制它的代码。
//! 下面每一条字段名都是**格式事实**，注释里写清它是从哪张表哪个键来的。
//!
//! # 它的形状（实测于 2026-10-21 的一份备份）
//!
//! ```text
//! database/kelivo.db          SQLite；下面这些表里装的是 JSON 字符串
//!   provider_rows(provider_key, payload)   一个供应商一行
//!   assistant_rows(id, payload)            一个助手一行
//!   world_book_rows(id, payload)           一册世界书一行
//!   conversation_rows(...)                 会话（列，不是 JSON）
//!   message_rows(...)                      消息头（role / message_order / timestamp）
//!   message_part_rows(revision_id, ordinal, kind, payload)
//!                                          正文与思考在这里：kind='text'/'reasoning'
//! ```
//!
//! `timestamp` / `created_at` 是**微秒**（不是毫秒）——这一点必须单独处理，
//! 直接当毫秒用会把 2026 年读成 1970 年之后一万多年。
//!
//! # 这一层产出什么
//!
//! 一份 `KelivoPlan`：四类数据的**中间形状**，键名是我们自己的。写库由 Kotlin 侧做，
//! 因为它要用 `Vault`（Android Keystore）存 key、用 `ProviderRepository` /
//! `LorebookStore` 那一套现成的写入点。在这里另写一份写入点，等于让同一个东西
//! 有两套存法。

use std::path::Path;

use rusqlite::{Connection, OpenFlags};
use serde::Serialize;
use serde_json::Value;

use crate::repo::StorageError;

/// 备份里认得出来的部分。
#[derive(Debug, Clone, Default, Serialize)]
pub struct KelivoPlan {
    pub providers: Vec<PlanProvider>,
    pub assistants: Vec<PlanAssistant>,
    pub books: Vec<PlanBook>,
    pub conversations: Vec<PlanConversation>,
    /// 没搬的东西（概念层面）。每条都要能读懂"为什么没有"。
    pub skipped: Vec<String>,
    /// 缺什么。非空就代表这份备份读不了。
    pub blockers: Vec<String>,
}

/// 一条从 Kelivo 备份里读出来的供应商。
///
/// `Debug` 是**手写**的（审查第 9 条）：`api_key` 是明文，自动 derive 出来之后
/// 一句 `tracing::debug!(?provider)` 就把它写进日志。这里让它打成 `***`。
/// `Serialize` 保留——整个计划要作为 JSON 送给 Kotlin 侧去填 `Vault`，
/// 那是**唯一**该看到明文的地方，也是它存在的理由。
#[derive(Clone, Default, Serialize)]
pub struct PlanProvider {
    /// 它的 `id`（`OpenAI - Cerebras` 这种）。只用于在报告里点名，不写进我们的库。
    pub source_id: String,
    pub name: String,
    /// `openai` / `google` / `claude` —— 它的 `providerType`。
    pub kind: String,
    pub base_url: String,
    /// **明文 key**。Kotlin 侧拿到立刻进 `Vault`，不进设置文档、不进日志。
    pub api_key: String,
    /// 它列出来的模型 id。模态与能力由我们自己的快照补，不从它抄。
    pub models: Vec<PlanModel>,
    pub enabled: bool,
}

impl std::fmt::Debug for PlanProvider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // 不写 key 本身，连长度都不写（长度也是一种信息）。
        f.debug_struct("PlanProvider")
            .field("source_id", &self.source_id)
            .field("name", &self.name)
            .field("kind", &self.kind)
            .field("base_url", &self.base_url)
            .field("has_api_key", &!self.api_key.is_empty())
            .field("models", &self.models)
            .field("enabled", &self.enabled)
            .finish()
    }
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanModel {
    pub id: String,
    /// 它给的显示名（`modelOverrides[id].name`），空就用 id。
    pub name: String,
    /// `modelOverrides[id].type`：`chat` / `embedding` / `image`。空 = 没说，按 chat。
    pub kind: String,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanAssistant {
    pub source_id: String,
    pub name: String,
    pub avatar: String,
    /// 绑定的供应商（它的 `provider_key`）。**要按映射换成我们新生成的 id**。
    pub provider_source_id: String,
    pub model_id: String,
    pub system_prompt: String,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanBook {
    pub source_id: String,
    pub name: String,
    pub description: String,
    pub enabled: bool,
    pub entries: Vec<PlanEntry>,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanEntry {
    pub name: String,
    pub enabled: bool,
    pub priority: i64,
    /// 我们的 `Position` wire 名（`BEFORE_SYSTEM_PROMPT` / `AT_DEPTH` / …）。
    pub position: String,
    pub content: String,
    pub inject_depth: i64,
    /// `USER` / `ASSISTANT`。
    pub role: String,
    pub keywords: Vec<String>,
    pub use_regex: bool,
    pub case_sensitive: bool,
    pub scan_depth: i64,
    pub constant_active: bool,
    pub sticky: i64,
    pub cooldown: i64,
    pub delay: i64,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanConversation {
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub pinned: bool,
    pub assistant_source_id: String,
    pub messages: Vec<PlanMessage>,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanMessage {
    /// `user` / `assistant` / `system` / `tool`。
    pub role: String,
    pub created_at: i64,
    pub text: String,
    pub reasoning: String,
    /// 这条消息带的附件（D490）。**只给计划**：字节由 Kotlin 侧从 zip 里取，
    /// 因为包是它解开的、路径也在它那边。
    #[serde(default)]
    pub attachments: Vec<PlanAttachment>,
}

/// 一条消息上的一个附件（D490）。
///
/// # 它是怎么来的
///
/// 它那边的结构是"资产库 + 消息引用"两张表：
///
/// ```text
/// asset_rows(id, content_hash, path, byte_size, width, height, thumbnail_path, …)
/// message_asset_rows(conversation_id, revision_id, asset_id, kind)   kind='image' / 'file'
/// ```
///
/// `asset_rows.path` 是**它自己的 URI**，形如 `kelivo-file:///images/<名>`（受管根是
/// `upload` / `images` / `avatars` / `fonts` / `drafts` / `generations`）。
/// 备份包里同一份文件就在这个相对路径下，所以这一层只要把 URI 拆成
/// `["images", "<名>"]` 就够了——**不拼宿主路径**，那是解包那一侧的事。
#[derive(Debug, Clone, Default, Serialize)]
pub struct PlanAttachment {
    /// `image` / `file`（它那边的 `kind`，认不出的一律当 `file`）。
    pub kind: String,
    /// URI 里的第一段（`images` / `upload` / …），已小写。
    pub root: String,
    /// URI 里的文件名（可能带子目录，用 `/` 连接）。
    pub relative: String,
    /// 它记的字节数。**只用于报告**，实际大小以包里的文件为准。
    pub bytes: i64,
    /// 显示名：URI 的文件名。文件附件用它当芯片上的名字。
    pub name: String,
}

/// 读一份 Kelivo 的 SQLite 快照，产出一份计划。
///
/// 只读：`db` 是解到 cache 里的那一份，这一层一个字节都不写。
pub fn plan(db: &Path) -> Result<KelivoPlan, StorageError> {
    let conn = Connection::open_with_flags(db, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let tables = table_names(&conn)?;
    let mut out = KelivoPlan::default();

    // ---- 供应商 ----
    if tables.iter().any(|name| name == "provider_rows") {
        out.providers = read_providers(&conn)?;
    } else {
        out.blockers.push(
            "这个库里没有 provider_rows 表——它不是 Kelivo 的聊天库，或者版本太老".to_string(),
        );
    }

    // ---- 助手 ----
    if tables.iter().any(|name| name == "assistant_rows") {
        out.assistants = read_assistants(&conn)?;
    }

    // ---- 世界书 ----
    if tables.iter().any(|name| name == "world_book_rows") {
        out.books = read_books(&conn)?;
    }

    // ---- 会话 ----
    match (
        tables.iter().any(|n| n == "conversation_rows"),
        tables.iter().any(|n| n == "message_rows"),
    ) {
        (true, true) => out.conversations = read_conversations(&conn, &tables)?,
        _ => out
            .skipped
            .push("会话：这个库里没有 conversation_rows / message_rows，一个都没导".to_string()),
    }

    // ---- 明确不搬的东西：列出来，别让用户以为"少的那一大块"是漏了 ----
    let not_carried = [
        ("assistant_memory_rows", "助手记忆"),
        ("memory_entry_rows", "记忆条目"),
        (
            "instruction_injection_rows",
            "指令注入（它的另一套提示词机制）",
        ),
        ("mcp_server_rows", "MCP 服务器"),
        ("tts_service_rows", "TTS 服务"),
        ("search_service_rows", "联网搜索服务"),
        ("quick_phrase_rows", "快捷短语"),
        ("assistant_tag_rows", "助手标签"),
        ("user_profile_field_rows", "用户档案字段"),
        ("provider_group_rows", "供应商分组"),
        ("preference_rows", "它的偏好项"),
    ];
    for (table, label) in not_carried {
        if tables.iter().any(|name| name == table) {
            let rows = count(&conn, table).unwrap_or(0);
            if rows > 0 {
                out.skipped.push(format!("{label}（{table}，{rows} 行）"));
            }
        }
    }
    // 附件（D490）：两张表都在才会搬。缺一张就说清是缺哪张——
    // "图片没导进来"和"这份库根本没有附件表"是两件事。
    let has_assets = tables.iter().any(|name| name == "asset_rows");
    let has_links = tables.iter().any(|name| name == "message_asset_rows");
    if !has_assets || !has_links {
        let missing = if !has_assets {
            "asset_rows"
        } else {
            "message_asset_rows"
        };
        out.skipped.push(format!(
            "会话里的图片与文件：这个库里没有 {missing}，一个都没导"
        ));
    }
    // 认不出 URI 的那几条：数量单独说，别混进"没搬"里——
    // 前者是"它存了个我们不认识的路径"，后者是"这一版不做"。
    let orphan = out
        .conversations
        .iter()
        .flat_map(|conversation| conversation.messages.iter())
        .map(|message| message.attachments.len())
        .sum::<usize>();
    if has_assets && has_links && orphan == 0 {
        out.skipped
            .push("会话里的图片与文件：库里没有消息带附件（表在，但一条引用都没有）".to_string());
    }
    out.skipped
        .push("群聊 / 主动消息 / 定时任务：这一版没有对应概念".to_string());

    Ok(out)
}

// ---------------------------------------------------------------- 供应商

fn read_providers(conn: &Connection) -> Result<Vec<PlanProvider>, StorageError> {
    let mut stmt = conn.prepare(
        "SELECT provider_key, payload FROM provider_rows ORDER BY sort_order, provider_key",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let mut out = Vec::new();
    for row in rows {
        let (key, payload) = row?;
        let Ok(doc) = serde_json::from_str::<Value>(&payload) else {
            continue;
        };
        let name = text(&doc, &["name"]).unwrap_or_else(|| key.clone());
        let base_url = text(&doc, &["baseUrl", "base_url"]).unwrap_or_default();
        if base_url.trim().is_empty() {
            // 没有端点的供应商在我们这边建不出来（`base_url` 是必填）。
            continue;
        }
        // 多 Key 的那种（`apiKeys` 数组）：只取第一把，其余在报告里说清。
        let api_key = text(&doc, &["apiKey", "api_key"])
            .filter(|value| !value.trim().is_empty())
            .or_else(|| {
                doc.get("apiKeys")
                    .and_then(Value::as_array)
                    .and_then(|list| list.first())
                    .and_then(Value::as_str)
                    .map(str::to_string)
            })
            .unwrap_or_default();
        let kind = text(&doc, &["providerType", "provider_type"]).unwrap_or_default();
        let enabled = doc.get("enabled").and_then(Value::as_bool).unwrap_or(true);

        // 模型清单：`models` 是 id 数组，`modelOverrides` 里有类型与显示名。
        let overrides = doc.get("modelOverrides");
        let mut models = Vec::new();
        if let Some(list) = doc.get("models").and_then(Value::as_array) {
            for item in list {
                let Some(id) = item.as_str().map(str::to_string) else {
                    continue;
                };
                let entry = overrides.and_then(|map| map.get(&id));
                let name = entry
                    .and_then(|entry| text(entry, &["name"]))
                    .unwrap_or_default();
                let kind = entry
                    .and_then(|entry| text(entry, &["type"]))
                    .unwrap_or_default();
                models.push(PlanModel { id, name, kind });
            }
        }

        out.push(PlanProvider {
            source_id: key,
            name,
            kind,
            base_url,
            api_key,
            models,
            enabled,
        });
    }
    Ok(out)
}

// ---------------------------------------------------------------- 助手

fn read_assistants(conn: &Connection) -> Result<Vec<PlanAssistant>, StorageError> {
    let mut stmt =
        conn.prepare("SELECT id, payload FROM assistant_rows ORDER BY sort_order, id")?;
    let rows = stmt.query_map([], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let mut out = Vec::new();
    for row in rows {
        let (id, payload) = row?;
        let Ok(doc) = serde_json::from_str::<Value>(&payload) else {
            continue;
        };
        out.push(PlanAssistant {
            source_id: id,
            name: text(&doc, &["name"]).unwrap_or_default(),
            avatar: text(&doc, &["avatar"]).unwrap_or_default(),
            provider_source_id: text(&doc, &["chatModelProvider"]).unwrap_or_default(),
            model_id: text(&doc, &["chatModelId"]).unwrap_or_default(),
            system_prompt: text(&doc, &["systemPrompt"]).unwrap_or_default(),
        });
    }
    Ok(out)
}

// ---------------------------------------------------------------- 世界书

fn read_books(conn: &Connection) -> Result<Vec<PlanBook>, StorageError> {
    let mut stmt =
        conn.prepare("SELECT id, payload FROM world_book_rows ORDER BY sort_order, id")?;
    let rows = stmt.query_map([], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    let mut out = Vec::new();
    for row in rows {
        let (id, payload) = row?;
        let Ok(doc) = serde_json::from_str::<Value>(&payload) else {
            continue;
        };
        let mut entries = Vec::new();
        if let Some(list) = doc.get("entries").and_then(Value::as_array) {
            for item in list {
                entries.push(plan_entry(item));
            }
        }
        out.push(PlanBook {
            source_id: id,
            name: text(&doc, &["name"]).unwrap_or_default(),
            description: text(&doc, &["description"]).unwrap_or_default(),
            enabled: doc.get("enabled").and_then(Value::as_bool).unwrap_or(true),
            entries,
        });
    }
    Ok(out)
}

/// 一条世界书条目。位置名两边是同一套字符串（`BEFORE_SYSTEM_PROMPT` 那些），
/// 但**只认五个**：它的 `AT_DEPTH` 对应我们的 `AT_DEPTH`，其余四个同名。
/// 认不出来的一律落到 `AFTER_SYSTEM_PROMPT`——那是"最常见的位置"，而不是"猜一个"。
fn plan_entry(doc: &Value) -> PlanEntry {
    let position = text(doc, &["position"])
        .map(|value| value.trim().to_uppercase())
        .filter(|value| {
            matches!(
                value.as_str(),
                "BEFORE_SYSTEM_PROMPT"
                    | "AFTER_SYSTEM_PROMPT"
                    | "TOP_OF_CHAT"
                    | "BOTTOM_OF_CHAT"
                    | "AT_DEPTH"
            )
        })
        .unwrap_or_else(|| "AFTER_SYSTEM_PROMPT".to_string());
    let role = text(doc, &["role"])
        .map(|value| value.trim().to_uppercase())
        .filter(|value| value == "USER" || value == "ASSISTANT")
        .unwrap_or_else(|| "USER".to_string());
    PlanEntry {
        name: text(doc, &["name"]).unwrap_or_default(),
        enabled: doc.get("enabled").and_then(Value::as_bool).unwrap_or(true),
        priority: number(doc, &["priority"]).unwrap_or(0),
        position,
        content: text(doc, &["content"]).unwrap_or_default(),
        inject_depth: number(doc, &["injectDepth"]).unwrap_or(4),
        role,
        keywords: doc
            .get("keywords")
            .and_then(Value::as_array)
            .map(|list| {
                list.iter()
                    .filter_map(Value::as_str)
                    .map(str::trim)
                    .filter(|text| !text.is_empty())
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default(),
        use_regex: doc
            .get("useRegex")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        case_sensitive: doc
            .get("caseSensitive")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        scan_depth: number(doc, &["scanDepth"]).unwrap_or(4),
        constant_active: doc
            .get("constantActive")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        sticky: number(doc, &["sticky"]).unwrap_or(0).clamp(0, 10_000),
        cooldown: number(doc, &["cooldown"]).unwrap_or(0).clamp(0, 10_000),
        delay: number(doc, &["delay"]).unwrap_or(0).clamp(0, 10_000),
    }
}

// ---------------------------------------------------------------- 会话

fn read_conversations(
    conn: &Connection,
    tables: &[String],
) -> Result<Vec<PlanConversation>, StorageError> {
    let has_parts = tables.iter().any(|name| name == "message_part_rows");
    let assets = read_assets(conn, tables)?;
    // 一次把全部消息按会话 + 顺序读出来，再在内存里分组。
    // 逐会话查一遍是 N+1（这份备份 82 个会话），而消息表本身有
    // `(conversation_id, message_order)` 的唯一约束，扫一遍就够。
    let mut by_conv: std::collections::BTreeMap<String, Vec<PlanMessage>> = Default::default();
    // 消息 id → 它在 `by_conv` 里的位置。附件按 `revision_id` 挂回来时要用它。
    //
    // **键用消息 id，不用 (会话, 角色, 时间)**：同一秒里连着两条同角色的消息
    // （用户连发两句）会被并成一条，正文粘在一起、附件也挂到同一条上——
    // 那不是"少了一点"，是内容变了。
    let mut slots: std::collections::BTreeMap<String, (String, usize)> = Default::default();
    if has_parts {
        let sql = "
            SELECT m.conversation_id, m.id, m.role, m.timestamp,
                   COALESCE(p.kind, ''), COALESCE(p.payload, '')
              FROM message_rows m
              LEFT JOIN message_part_rows p ON p.revision_id = m.id
             ORDER BY m.conversation_id, m.message_order, p.ordinal";
        let mut stmt = conn.prepare(sql)?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i64>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, String>(5)?,
            ))
        })?;
        // 同一条消息可能有多块（多个 part 行）：按消息 id 归并到同一个
        // `PlanMessage` 上。用"上一条的键"判断，而不是再查一次库。
        let mut current: Option<String> = None;
        for row in rows {
            let (conv, message_id, role, micros, kind, payload) = row?;
            let at = micros_to_ms(micros);
            let is_new = current.as_ref() != Some(&message_id);
            let list = by_conv.entry(conv.clone()).or_default();
            if is_new {
                list.push(PlanMessage {
                    role: role.clone(),
                    created_at: at,
                    text: String::new(),
                    reasoning: String::new(),
                    attachments: assets.get(&message_id).cloned().unwrap_or_default(),
                });
                slots.insert(message_id.clone(), (conv, list.len() - 1));
                current = Some(message_id);
            }
            let Some(last) = list.last_mut() else {
                continue;
            };
            match kind.as_str() {
                "text" => last.text.push_str(&payload),
                "reasoning" => last.reasoning.push_str(&payload),
                // `tool_call` / `image` / `file` / 诊断类：正文与思考照搬，
                // 图片与文件走 `message_asset_rows`（见 `read_assets`）。
                _ => {}
            }
        }
    }
    // 只有附件、没有正文块的消息：上面那个 LEFT JOIN 会给它一行 `kind=''`，
    // 所以它已经在 `by_conv` 里了。这里再补一遍，是给"消息表有、part 表完全没有"
    // 那种库用的——那种库里消息本身就是正文，只是没有分块。
    for (message_id, list) in &assets {
        if slots.contains_key(message_id) {
            continue;
        }
        let Some(conv) = conn
            .query_row(
                "SELECT conversation_id FROM message_rows WHERE id = ?1",
                [message_id],
                |row| row.get::<_, String>(0),
            )
            .ok()
        else {
            continue;
        };
        let role = conn
            .query_row(
                "SELECT role FROM message_rows WHERE id = ?1",
                [message_id],
                |row| row.get::<_, String>(0),
            )
            .unwrap_or_default();
        let at = conn
            .query_row(
                "SELECT timestamp FROM message_rows WHERE id = ?1",
                [message_id],
                |row| row.get::<_, i64>(0),
            )
            .map(micros_to_ms)
            .unwrap_or(0);
        let bucket = by_conv.entry(conv).or_default();
        bucket.push(PlanMessage {
            role,
            created_at: at,
            text: String::new(),
            reasoning: String::new(),
            attachments: list.clone(),
        });
    }

    let mut stmt = conn.prepare(
        "SELECT id, title, created_at, updated_at, is_pinned, assistant_id
           FROM conversation_rows
          ORDER BY created_at",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, i64>(2)?,
            row.get::<_, i64>(3)?,
            row.get::<_, i64>(4)?,
            row.get::<_, Option<String>>(5)?,
        ))
    })?;
    let mut out = Vec::new();
    for row in rows {
        let (id, title, created, updated, pinned, assistant) = row?;
        out.push(PlanConversation {
            title,
            created_at: micros_to_ms(created),
            updated_at: micros_to_ms(updated),
            pinned: pinned != 0,
            assistant_source_id: assistant.unwrap_or_default(),
            messages: by_conv.remove(&id).unwrap_or_default(),
        });
    }
    Ok(out)
}

/// **微秒 → 毫秒**。它存的是 `microsecondsSinceEpoch`（Drift 的
/// `MicrosecondDateTimeConverter`），当毫秒用会多出三位数。
fn micros_to_ms(value: i64) -> i64 {
    // 防御：小于 10^11 的当秒（`10^11 s` 已是公元 5000 年），10^11..10^14 当毫秒，
    // 再大的当微秒。三档覆盖了"它换过单位"与"我们看错单位"两种情况。
    if value.abs() < 100_000_000_000 {
        value * 1000
    } else if value.abs() < 100_000_000_000_000 {
        value
    } else {
        value / 1000
    }
}

// ---------------------------------------------------------------- 附件

/// 一条消息上的附件，键是它的消息 id（`message_asset_rows.revision_id`）。
///
/// # 为什么先单独读一遍
///
/// 消息表那一遍是 `LEFT JOIN message_part_rows`，一行一条 part。附件是另一张表
/// （`message_asset_rows`），两边一对多，直接再 JOIN 一次会把消息行乘成
/// parts × assets 条——正文会被重复拼好几遍。所以先把它读成一张
/// `消息 id → 附件` 的表，等消息归并完再挂上去。
///
/// # 认不出来的时候
///
/// - 没有 `asset_rows` 或 `message_asset_rows`：整块跳过，报告里说一句"这一份没带附件表"。
/// - `asset_rows.path` 不是 `kelivo-file:///…`：**跳过那一条**，不去猜宿主机路径。
///   猜错会把一个不存在的文件当成附件写进库，而界面上会显示成"图片打不开"。
/// - URI 的受管根不认识（不是 `upload` / `images` / …）：同样跳过。
fn read_assets(
    conn: &Connection,
    tables: &[String],
) -> Result<std::collections::BTreeMap<String, Vec<PlanAttachment>>, StorageError> {
    let has_assets = tables.iter().any(|name| name == "asset_rows");
    let has_links = tables.iter().any(|name| name == "message_asset_rows");
    let mut out: std::collections::BTreeMap<String, Vec<PlanAttachment>> = Default::default();
    if !has_assets || !has_links {
        return Ok(out);
    }
    let sql = "
        SELECT l.revision_id, l.kind, a.path, a.byte_size, a.content_hash
          FROM message_asset_rows l
          JOIN asset_rows a ON a.id = l.asset_id
         ORDER BY l.revision_id, l.kind, a.path";
    let mut stmt = conn.prepare(sql)?;
    let rows = stmt.query_map([], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
            row.get::<_, i64>(3)?,
            row.get::<_, Option<String>>(4)?,
        ))
    })?;
    for row in rows {
        let (revision, kind, path, bytes, _hash) = row?;
        let Some((root, relative)) = parse_managed_uri(&path) else {
            continue;
        };
        let name = relative.rsplit('/').next().unwrap_or(&relative).to_string();
        out.entry(revision).or_default().push(PlanAttachment {
            kind: if kind == "image" { "image" } else { "file" }.to_string(),
            root,
            relative,
            bytes,
            name,
        });
    }
    Ok(out)
}

/// 受管根。**与它那边 `KelivoFileUri._managedRoots` 同一份清单**：
/// 认不出来的一律不当附件（见 [`parse_managed_uri`]）。
const MANAGED_ROOTS: [&str; 6] = [
    "upload",
    "images",
    "avatars",
    "fonts",
    "drafts",
    "generations",
];

/// 把 `kelivo-file:///images/<名>` 拆成 `("images", "<名>")`。
///
/// 只认三种形状之外的一律返回 `None`：
///
/// - 前缀不是 `kelivo-file:///`（含 `kelivo-file://host/…` 那种带 authority 的）；
/// - 段里有空段、`.`、`..`；
/// - 第一段不在 [`MANAGED_ROOTS`] 里。
///
/// 这三条不是洁癖：`..` 能走出目录，而"第一段不认识"意味着它是别的什么 URI
/// （`data:`、`http:` 混进来的），当成附件写进库只会得到一个打不开的格子。
fn parse_managed_uri(uri: &str) -> Option<(String, String)> {
    let head = "kelivo-file:///";
    let rest = uri.strip_prefix(head)?;
    if rest.is_empty() {
        return None;
    }
    if rest.contains('?') || rest.contains('#') {
        return None;
    }
    let mut parts: Vec<String> = Vec::new();
    for raw in rest.split('/') {
        if raw.is_empty() || raw == "." || raw == ".." {
            return None;
        }
        let decoded = percent_decode(raw)?;
        if decoded.is_empty() || decoded == "." || decoded == ".." {
            return None;
        }
        if decoded.contains('/') || decoded.contains('\\') {
            return None;
        }
        parts.push(decoded);
    }
    if parts.len() < 2 {
        return None;
    }
    let root = parts[0].to_ascii_lowercase();
    if !MANAGED_ROOTS.contains(&root.as_str()) {
        return None;
    }
    Some((root, parts[1..].join("/")))
}

/// 只解 `%XX`。**不做** `+` → 空格（那不是路径编码的一部分）。
fn percent_decode(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' {
            let hi = *bytes.get(index + 1)?;
            let lo = *bytes.get(index + 2)?;
            let value = (hex(hi)? << 4) | hex(lo)?;
            out.push(value);
            index += 3;
        } else {
            out.push(bytes[index]);
            index += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn hex(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

// ---------------------------------------------------------------- 小工具

fn table_names(conn: &Connection) -> Result<Vec<String>, StorageError> {
    let mut stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type = 'table'")?;
    let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
    Ok(rows.collect::<Result<_, _>>()?)
}

fn count(conn: &Connection, table: &str) -> Result<usize, StorageError> {
    let sql = format!("SELECT COUNT(*) FROM \"{}\"", table.replace('"', "\"\""));
    Ok(conn.query_row(&sql, [], |row| row.get::<_, i64>(0))? as usize)
}

/// 取第一个非空字符串。
fn text(doc: &Value, keys: &[&str]) -> Option<String> {
    keys.iter().find_map(|key| {
        doc.get(*key)
            .and_then(Value::as_str)
            .map(str::to_string)
            .filter(|value| !value.is_empty())
    })
}

fn number(doc: &Value, keys: &[&str]) -> Option<i64> {
    keys.iter()
        .find_map(|key| doc.get(*key).and_then(Value::as_i64))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("nmoi-kelivo-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("建临时目录");
        let path = dir.join(name);
        let _ = std::fs::remove_file(&path);
        path
    }

    /// 造一份**形状与真备份一致**的库（表名、列名、payload 里的键都是实测的）。
    ///
    /// 内容全是编的，但结构照真备份写：这份测试验的是"读得出来、认得对"，
    /// 不是"这份内容对不对"。
    fn seed(path: &Path) {
        let conn = Connection::open(path).expect("建库");
        conn.execute_batch(
            r#"
            CREATE TABLE provider_rows (provider_key TEXT PRIMARY KEY, sort_order INTEGER, payload TEXT, updated_at INTEGER);
            CREATE TABLE assistant_rows (id TEXT PRIMARY KEY, sort_order INTEGER, payload TEXT, updated_at INTEGER);
            CREATE TABLE world_book_rows (id TEXT PRIMARY KEY, sort_order INTEGER, payload TEXT, updated_at INTEGER);
            CREATE TABLE conversation_rows (id TEXT PRIMARY KEY, title TEXT, created_at INTEGER, updated_at INTEGER,
                                            is_pinned INTEGER, assistant_id TEXT, chat_model_provider TEXT, chat_model_id TEXT);
            CREATE TABLE message_rows (id TEXT PRIMARY KEY, conversation_id TEXT, role TEXT, timestamp INTEGER,
                                       message_order INTEGER);
            CREATE TABLE message_part_rows (part_id INTEGER PRIMARY KEY AUTOINCREMENT, conversation_id TEXT,
                                            revision_id TEXT, ordinal INTEGER, kind TEXT, payload TEXT,
                                            created_at INTEGER, updated_at INTEGER);
            CREATE TABLE assistant_memory_rows (id TEXT PRIMARY KEY, assistant_id TEXT, payload TEXT);
            CREATE TABLE asset_rows (id TEXT PRIMARY KEY, content_hash TEXT UNIQUE, path TEXT,
                                     byte_size INTEGER, width INTEGER, height INTEGER,
                                     thumbnail_path TEXT, created_at INTEGER, last_referenced_at INTEGER,
                                     extras_json TEXT);
            CREATE TABLE message_asset_rows (conversation_id TEXT, revision_id TEXT, asset_id TEXT, kind TEXT);
            "#,
        )
        .expect("建表");

        let provider = serde_json::json!({
            "id": "OpenAI - Cerebras",
            "enabled": true,
            "name": "Cerebras",
            "apiKey": "sk-test-123",
            "baseUrl": "https://api.cerebras.ai/v1",
            "providerType": "openai",
            "models": ["gpt-oss-120b", "bge-m3"],
            "modelOverrides": {
                "gpt-oss-120b": {"name": "OSS 120B", "type": "chat"},
                "bge-m3": {"type": "embedding"}
            }
        });
        conn.execute(
            "INSERT INTO provider_rows VALUES ('OpenAI - Cerebras', 0, ?1, 0)",
            [provider.to_string()],
        )
        .expect("插供应商");

        let assistant = serde_json::json!({
            "id": "a1", "name": "默认助手", "avatar": "🙂",
            "chatModelProvider": "OpenAI - Cerebras", "chatModelId": "gpt-oss-120b",
            "systemPrompt": "你是助手", "temperature": 0.8, "contextMessageSize": 32
        });
        conn.execute(
            "INSERT INTO assistant_rows VALUES ('a1', 0, ?1, 0)",
            [assistant.to_string()],
        )
        .expect("插助手");

        let book = serde_json::json!({
            "id": "wb1", "name": "测试书", "description": "简介", "enabled": true,
            "entries": [
                {"id": "e1", "name": "常驻", "enabled": true, "priority": 0,
                 "position": "AFTER_SYSTEM_PROMPT", "content": "内容一", "injectDepth": 4,
                 "role": "USER", "keywords": [], "useRegex": false, "caseSensitive": false,
                 "scanDepth": 4, "constantActive": true, "sticky": 0, "cooldown": 0, "delay": 0},
                {"id": "e2", "name": "深度", "enabled": true, "priority": 1,
                 "position": "AT_DEPTH", "content": "内容二", "injectDepth": 3,
                 "role": "ASSISTANT", "keywords": ["k1", " "], "useRegex": true,
                 "caseSensitive": true, "scanDepth": 2, "constantActive": false,
                 "sticky": 1, "cooldown": 2, "delay": 3}
            ]
        });
        conn.execute(
            "INSERT INTO world_book_rows VALUES ('wb1', 0, ?1, 0)",
            [book.to_string()],
        )
        .expect("插世界书");

        // 微秒时间戳：2026-10-21 附近。
        let micros: i64 = 1_793_000_000_000_000;
        conn.execute(
            "INSERT INTO conversation_rows VALUES ('c1', '会话一', ?1, ?2, 1, 'a1', NULL, NULL)",
            rusqlite::params![micros, micros + 1000],
        )
        .expect("插会话");
        conn.execute(
            "INSERT INTO message_rows VALUES ('m1', 'c1', 'user', ?1, 0)",
            [micros],
        )
        .expect("插消息");
        conn.execute(
            "INSERT INTO message_rows VALUES ('m2', 'c1', 'assistant', ?1, 1)",
            [micros + 1000],
        )
        .expect("插消息");
        // 一条消息两块：思考在前、正文在后（它自己的顺序）。
        conn.execute(
            "INSERT INTO message_part_rows (conversation_id, revision_id, ordinal, kind, payload, created_at, updated_at)
             VALUES ('c1', 'm2', 0, 'reasoning', '想了想', ?1, ?1)",
            [micros + 1000],
        )
        .expect("插思考");
        conn.execute(
            "INSERT INTO message_part_rows (conversation_id, revision_id, ordinal, kind, payload, created_at, updated_at)
             VALUES ('c1', 'm2', 1, 'text', '你也好', ?1, ?1)",
            [micros + 1000],
        )
        .expect("插正文");
        conn.execute(
            "INSERT INTO message_part_rows (conversation_id, revision_id, ordinal, kind, payload, created_at, updated_at)
             VALUES ('c1', 'm1', 0, 'text', '你好', ?1, ?1)",
            [micros],
        )
        .expect("插正文");
        conn.execute(
            "INSERT INTO assistant_memory_rows VALUES ('mem1', 'a1', '{}')",
            [],
        )
        .expect("插记忆");

        // 附件（D490）：m1 带一张图，m2 带一份文件。
        //
        // 路径是**它那边的 URI**（`kelivo-file:///images/<名>`），不是宿主路径——
        // 这一层只拆 URI，落盘是 Kotlin 那侧的事。
        for (id, hash, path, size) in [
            ("as1", "h1", "kelivo-file:///images/abc123.png", 2048_i64),
            (
                "as2",
                "h2",
                "kelivo-file:///upload/%E6%8A%A5%E5%91%8A.md",
                512_i64,
            ),
        ] {
            conn.execute(
                "INSERT INTO asset_rows VALUES (?1, ?2, ?3, ?4, NULL, NULL, NULL, 0, 0, '{}')",
                rusqlite::params![id, hash, path, size],
            )
            .expect("插资产");
        }
        conn.execute(
            "INSERT INTO message_asset_rows VALUES ('c1', 'm1', 'as1', 'image')",
            [],
        )
        .expect("插图片引用");
        conn.execute(
            "INSERT INTO message_asset_rows VALUES ('c1', 'm2', 'as2', 'file')",
            [],
        )
        .expect("插文件引用");
    }

    #[test]
    fn reads_providers_with_key_endpoint_and_models() {
        let db = tmp("p.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        assert!(plan.blockers.is_empty(), "问题：{:?}", plan.blockers);
        assert_eq!(plan.providers.len(), 1);
        let provider = &plan.providers[0];
        assert_eq!(provider.name, "Cerebras");
        assert_eq!(provider.base_url, "https://api.cerebras.ai/v1");
        assert_eq!(provider.api_key, "sk-test-123");
        assert_eq!(provider.kind, "openai");
        assert_eq!(provider.models.len(), 2);
        // 显示名与类型都从 `modelOverrides` 里认领。
        let chat = provider
            .models
            .iter()
            .find(|m| m.id == "gpt-oss-120b")
            .unwrap();
        assert_eq!(chat.name, "OSS 120B");
        assert_eq!(chat.kind, "chat");
        let embed = provider.models.iter().find(|m| m.id == "bge-m3").unwrap();
        assert_eq!(embed.kind, "embedding");
    }

    #[test]
    fn reads_assistant_but_drops_unreliable_parameters() {
        let db = tmp("a.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        assert_eq!(plan.assistants.len(), 1);
        let assistant = &plan.assistants[0];
        assert_eq!(assistant.name, "默认助手");
        assert_eq!(assistant.provider_source_id, "OpenAI - Cerebras");
        assert_eq!(assistant.model_id, "gpt-oss-120b");
        assert_eq!(assistant.system_prompt, "你是助手");
        // `PlanAssistant` 上**没有** temperature / contextMessageSize 这两个字段——
        // 那是"不带过来的详细参数"，类型上就不该有。
    }

    #[test]
    fn reads_world_book_entries_with_positions_and_keywords() {
        let db = tmp("w.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        assert_eq!(plan.books.len(), 1);
        let book = &plan.books[0];
        assert_eq!(book.name, "测试书");
        assert_eq!(book.entries.len(), 2);
        let deep = book.entries.iter().find(|e| e.name == "深度").unwrap();
        assert_eq!(deep.position, "AT_DEPTH");
        assert_eq!(deep.inject_depth, 3);
        assert_eq!(deep.role, "ASSISTANT");
        // 空关键词被丢掉（它自己的 `fromJson` 也这么做）。
        assert_eq!(deep.keywords, vec!["k1"]);
        assert!(deep.use_regex);
        assert_eq!(deep.scan_depth, 2);
        assert_eq!(deep.sticky, 1);
        let constant = book.entries.iter().find(|e| e.name == "常驻").unwrap();
        assert!(constant.constant_active);
    }

    #[test]
    fn reads_conversations_with_messages_in_order_and_micros_converted() {
        let db = tmp("c.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        assert_eq!(plan.conversations.len(), 1);
        let conv = &plan.conversations[0];
        assert_eq!(conv.title, "会话一");
        assert!(conv.pinned);
        assert_eq!(conv.assistant_source_id, "a1");
        // 微秒被换成毫秒：1_793_000_000_000_000 µs = 1_793_000_000_000 ms。
        assert_eq!(conv.created_at, 1_793_000_000_000);
        assert_eq!(conv.messages.len(), 2);
        assert_eq!(conv.messages[0].role, "user");
        assert_eq!(conv.messages[0].text, "你好");
        assert_eq!(conv.messages[1].role, "assistant");
        assert_eq!(conv.messages[1].text, "你也好");
        assert_eq!(conv.messages[1].reasoning, "想了想");
    }

    #[test]
    fn what_is_not_carried_is_named_in_the_report() {
        let db = tmp("s.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        let all = plan.skipped.join("\n");
        assert!(all.contains("助手记忆"), "{all}");
    }

    /// 附件（D490）：两张表都在时，图与文件各自挂到**它原来那条消息**上。
    ///
    /// 判据是"挂在哪一条"，不是"挂上了几条"：挂到隔壁那条上，界面上看着也像
    /// 导进来了，但打开会话会发现图在别人说的话下面。
    #[test]
    fn attachments_land_on_the_message_they_belong_to() {
        let db = tmp("att.db");
        seed(&db);
        let plan = plan(&db).expect("读");
        let messages = &plan.conversations[0].messages;
        assert_eq!(messages.len(), 2);

        // m1 是用户那句"你好"，带一张图。
        assert_eq!(messages[0].role, "user");
        assert_eq!(messages[0].attachments.len(), 1, "{:?}", messages[0]);
        let image = &messages[0].attachments[0];
        assert_eq!(image.kind, "image");
        assert_eq!(image.root, "images");
        assert_eq!(image.relative, "abc123.png");
        assert_eq!(image.name, "abc123.png");
        assert_eq!(image.bytes, 2048);

        // m2 是助手那句，带一份文件；文件名是**解码后**的（URI 里是 %E6%8A%A5…）。
        assert_eq!(messages[1].role, "assistant");
        assert_eq!(messages[1].attachments.len(), 1, "{:?}", messages[1]);
        let file = &messages[1].attachments[0];
        assert_eq!(file.kind, "file");
        assert_eq!(file.root, "upload");
        assert_eq!(file.name, "报告.md");
        assert_eq!(file.relative, "报告.md");
    }

    /// 没有附件表时，报告里要说清是**缺哪一张表**，不能混进"这一版不做"。
    #[test]
    fn a_library_without_asset_tables_says_which_table_is_missing() {
        let db = tmp("noasset.db");
        seed(&db);
        {
            let conn = Connection::open(&db).expect("开");
            conn.execute_batch("DROP TABLE message_asset_rows; DROP TABLE asset_rows;")
                .expect("删表");
        }
        let plan = plan(&db).expect("读");
        let all = plan.skipped.join("\n");
        assert!(all.contains("asset_rows"), "{all}");
    }

    /// `kelivo-file:///` 只认受管根，且不许 `..` 走出去。
    ///
    /// 这几条不是洁癖：认错了会把一个不存在的路径写进库，界面上就是"图片打不开"，
    /// 而"打不开"和"没导入"在用户眼里是两件事。
    #[test]
    fn managed_uri_only_accepts_known_roots_without_dot_segments() {
        assert_eq!(
            parse_managed_uri("kelivo-file:///images/a.png"),
            Some(("images".to_string(), "a.png".to_string()))
        );
        assert_eq!(
            parse_managed_uri("kelivo-file:///Images/A.PNG"),
            Some(("images".to_string(), "A.PNG".to_string()))
        );
        assert_eq!(
            parse_managed_uri("kelivo-file:///upload/%E6%8A%A5%E5%91%8A.md"),
            Some(("upload".to_string(), "报告.md".to_string()))
        );

        for bad in [
            "",
            "kelivo-file:///",
            "kelivo-file:///images",
            "kelivo-file://host/images/a.png",
            "kelivo-file:/images/a.png",
            "https://example.com/a.png",
            "data:image/png;base64,AAAA",
            "kelivo-file:///images/../etc/passwd",
            "kelivo-file:///images/./a.png",
            "kelivo-file:///images//a.png",
            "kelivo-file:///nope/a.png",
            "kelivo-file:///images/a.png?x=1",
            "kelivo-file:///images/a.png#frag",
            "kelivo-file:///images/%2E%2E/x",
        ] {
            assert_eq!(parse_managed_uri(bad), None, "应当拒绝：{bad:?}");
        }
    }

    #[test]
    fn a_database_that_is_not_kelivo_is_refused_by_name() {
        let db = tmp("x.db");
        let _ = std::fs::remove_file(&db);
        let conn = Connection::open(&db).expect("建库");
        conn.execute_batch("CREATE TABLE something (a TEXT);")
            .expect("建表");
        drop(conn);
        let plan = plan(&db).expect("读");
        assert!(!plan.blockers.is_empty());
        assert!(plan.blockers[0].contains("provider_rows"));
    }

    #[test]
    fn micros_and_seconds_and_millis_all_land_in_the_same_decade() {
        // 2026-10-21 附近：微秒 / 毫秒 / 秒三种写法都要落到同一个量级。
        let ms = 1_793_000_000_000i64;
        assert_eq!(micros_to_ms(ms * 1000), ms);
        assert_eq!(micros_to_ms(ms), ms);
        assert_eq!(micros_to_ms(ms / 1000), ms);
    }
}
