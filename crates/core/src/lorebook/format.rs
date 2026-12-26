//! 世界书文件的三种外部格式（D457）。
//!
//! # 为什么单独一层
//!
//! 三种格式的差别不只是"字段名大小写"：ST 的位置与角色是**数字枚举**、
//! `entries` 是**对象**、还有十几个我们没有对应机制的字段；Kelivo 与 RikkaHub
//! 是同一套字段的两种大小写。把这些差别塞在 `lorebook.rs` 里，那个文件已经
//! 一千五百行了，再加三套映射会没人愿意动它。
//!
//! 所以这里只做一件事：**JSON ↔ [`LorebookData`]**。匹配、注入、预算都不在这里。
//!
//! # 三条约定
//!
//! 1. **认不出就收下**，不整份失败（用户 2026-11-29 定：松掉 D309）。
//!    认不出的字段进 `ext[格式名]`，认不出的枚举值按该字段的默认值兜底、
//!    原值也进 `ext`，由调用方把"哪一条、哪个字段"摆到界面上。
//! 2. **格式之间不串味**：从 ST 来的字段只在导出 ST 时合并回去。
//! 3. **`extensions` 是一等字段**，三个格式都原样带——ST 官方明确要求
//!    工具不得剥离或校验它。

use std::collections::BTreeMap;

use serde_json::{Map, Value};

use crate::lorebook::{InjectionRole, LorebookData, LorebookEntry, Position, SelectiveLogic};

/// 一份文件被识别成哪种格式。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Format {
    /// 我们自己的多册文件（`{"version":2,"type":"lorebooks","books":[…]}`）。
    Library,
    /// 我们的 / Kelivo 的单册（`{"version":1,"type":"lorebook","data":{…}}`）。
    Kelivo,
    /// RikkaHub 单册：字段与 Kelivo 同一套，位置与角色是小写。
    RikkaHub,
    /// SillyTavern 世界书（`{"entries":{"0":{…}}}`）。
    SillyTavern,
}

impl Format {
    pub fn as_str(self) -> &'static str {
        match self {
            Format::Library => "library",
            Format::Kelivo => "kelivo",
            Format::RikkaHub => "rikkahub",
            Format::SillyTavern => "st",
        }
    }

    /// 认格式按**形状**，不按文件名后缀——用户手改过 `type` 的文件也该读得出来。
    pub fn detect(root: &Value) -> Format {
        if root.get("books").and_then(Value::as_array).is_some() {
            return Format::Library;
        }
        // ST 的特征是 `entries` 直接挂在顶层。**对象**是标准写法（键是 uid），
        // 但有些工具导成**数组**——那种也要认，否则会被当成"没有条目"的空册，
        // 用户看到的是"导入成功、0 条"，比报错糟得多。
        if root.get("entries").is_some() {
            return Format::SillyTavern;
        }
        // 单册：看位置/角色写成大写还是小写。
        if let Some(data) = root.get("data") {
            if let Some(entries) = data.get("entries").and_then(Value::as_array) {
                let lower = entries.iter().any(|entry| {
                    entry
                        .get("position")
                        .and_then(Value::as_str)
                        .is_some_and(|text| text.chars().any(|c| c.is_ascii_lowercase()))
                });
                return if lower {
                    Format::RikkaHub
                } else {
                    Format::Kelivo
                };
            }
        }
        Format::Kelivo
    }
}

/// 导入时**没照做**的那些值（D457 第 3 条）。
///
/// 为什么要收一份：认不出的值我们按默认值兜底了，如果不摆出来，用户会以为
/// 那份设定照原样生效了——而它其实落在别的位置上。这份清单就是"点名"。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ImportNotes {
    pub rows: Vec<ImportNote>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImportNote {
    /// 第几条（1 起；0 = 册级）。
    pub index: usize,
    /// 条目名（册级时是册名）。
    pub entry: String,
    /// 哪个字段。
    pub field: String,
    /// 原值。
    pub value: String,
    /// 我们按什么处理的。
    pub fallback: String,
}

impl ImportNotes {
    pub fn push(&mut self, index: usize, entry: &str, field: &str, value: &str, fallback: &str) {
        self.rows.push(ImportNote {
            index,
            entry: entry.to_string(),
            field: field.to_string(),
            value: value.to_string(),
            fallback: fallback.to_string(),
        });
    }

    pub fn is_empty(&self) -> bool {
        self.rows.is_empty()
    }

    /// 一行一句，给界面直接用。
    pub fn lines(&self) -> Vec<String> {
        self.rows
            .iter()
            .map(|row| {
                if row.index == 0 {
                    format!(
                        "{} 的 {} 是「{}」：{}",
                        row.entry, row.field, row.value, row.fallback
                    )
                } else {
                    format!(
                        "第 {} 条（{}）的 {} 是「{}」：{}",
                        row.index, row.entry, row.field, row.value, row.fallback
                    )
                }
            })
            .collect()
    }
}

/// 一条条目里**认得出**的字段名。其余全部进 `ext`。
///
/// 这张表要与 [`LorebookEntry`] 的字段一一对上；漏一个的后果是那个字段被当成
/// "未知"塞进 `ext`，导出时它还在，但本应用读不到它——不报错，只是不生效。
const ENTRY_KNOWN: &[&str] = &[
    "id",
    "name",
    "enabled",
    "priority",
    "position",
    "content",
    "injectDepth",
    "role",
    "keywords",
    "useRegex",
    "caseSensitive",
    "scanDepth",
    "constantActive",
    "keySecondary",
    "selectiveLogic",
    "selective",
    "matchWholeWords",
    "sticky",
    "cooldown",
    "delay",
    "probability",
    "useProbability",
    "group",
    "groupOverride",
    "groupWeight",
    "useGroupScoring",
    "ignoreBudget",
    "characterFilterNames",
    "characterFilterTags",
    "characterFilterExclude",
    "outletName",
    "triggers",
    "vectorized",
    "automationId",
    "preventRecursion",
    "excludeRecursion",
    "delayUntilRecursion",
    "matchPersonaDescription",
    "matchCharacterDescription",
    "matchCharacterPersonality",
    "matchCharacterDepthPrompt",
    "matchScenario",
    "matchCreatorNotes",
    "addMemo",
    "ext",
];

/// 册级认得出的字段名。其余进 `ext`。
const BOOK_KNOWN: &[&str] = &[
    "id",
    "name",
    "description",
    "note",
    "enabled",
    "entries",
    "scanDepth",
    "tokenBudget",
    "recursiveScanning",
    "extensions",
    "ext",
];

/// 把 `source` 里不认识的键收进 `into`（同名键不覆盖：已有的优先）。
fn collect_unknown(source: &Map<String, Value>, known: &[&str], into: &mut Map<String, Value>) {
    for (key, value) in source {
        if known.contains(&key.as_str()) {
            continue;
        }
        into.entry(key.clone()).or_insert_with(|| value.clone());
    }
}

/// 桶里那一格（没有就建一个空的）。
fn bucket(
    ext: &mut BTreeMap<String, Map<String, Value>>,
    format: Format,
) -> &mut Map<String, Value> {
    ext.entry(format.as_str().to_string()).or_default()
}

// ---------------------------------------------------------------- SillyTavern

/// 把 ST 的一份世界书转成我们的单册。
///
/// # 不猜的三处
///
/// - `position` / `role` / `selectiveLogic` 认不出的数字：按默认值兜底，
///   原值进 `ext["st"]`，**并在 `notes` 里点名**。
/// - 条目里认不出的字段：进 `ext["st"]`，一个字不丢。
/// - 顶层认不出的字段：进册的 `ext["st"]`。
pub fn st_import(root: &Value, notes: &mut ImportNotes) -> Result<LorebookData, String> {
    let raw_entries = root.get("entries");
    // 标准是对象（键是 uid），但有的工具导成数组。两种都收。
    let as_pairs: Vec<(String, &Map<String, Value>)> = match raw_entries {
        Some(Value::Object(map)) => {
            // ST 的键是 uid 字符串；按数字排，非数字键排到最后（不报错，只是顺序靠后）。
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort_by_key(|key| key.parse::<i64>().unwrap_or(i64::MAX));
            keys.into_iter()
                .filter_map(|key| {
                    map.get(key)
                        .and_then(Value::as_object)
                        .map(|raw| (key.clone(), raw))
                })
                .collect()
        }
        Some(Value::Array(items)) => items
            .iter()
            .enumerate()
            .filter_map(|(index, raw)| raw.as_object().map(|raw| (index.to_string(), raw)))
            .collect(),
        _ => return Err("ST 文件里没有 entries".to_string()),
    };

    let mut out = LorebookData::blank();
    out.name = root
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("从 SillyTavern 导入")
        .to_string();
    out.description = root
        .get("description")
        .and_then(Value::as_str)
        .map(str::to_string);
    out.scan_depth = root
        .get("scanDepth")
        .and_then(Value::as_u64)
        .map(|value| value as usize)
        .unwrap_or(4);
    out.token_budget = root
        .get("tokenBudget")
        .and_then(Value::as_u64)
        .map(|value| value as u32)
        .unwrap_or(0);
    out.recursive_scanning = root
        .get("recursiveScanning")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    out.extensions = root
        .get("extensions")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    collect_unknown(
        root.as_object().unwrap_or(&Map::new()),
        BOOK_KNOWN,
        bucket(&mut out.ext, Format::SillyTavern),
    );

    for (index, (key, raw)) in as_pairs.iter().enumerate() {
        let raw = *raw;
        let label = raw
            .get("comment")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .trim()
            .to_string();
        let display = if label.is_empty() {
            raw.get("content")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .chars()
                .take(12)
                .collect::<String>()
        } else {
            label
        };
        out.entries
            .push(st_entry(raw, key, &display, index + 1, notes));
    }
    Ok(out)
}

/// 一条 ST 条目。`display` 是给 `notes` 用的名字，`index` 是第几条（1 起）。
fn st_entry(
    raw: &Map<String, Value>,
    uid: &str,
    display: &str,
    index: usize,
    notes: &mut ImportNotes,
) -> LorebookEntry {
    let mut entry = LorebookEntry::blank();
    entry.id = format!("e{uid}");
    entry.name = display.to_string();
    entry.enabled = !raw.get("disable").and_then(Value::as_bool).unwrap_or(false);
    // `order` 是纯 number，可以是负数（D455）。超出 i32 的夹到边界——
    // 直接 `as i32` 会**静默截断**（9999999999 变成 1410065407），
    // 那个值看起来像个正常数，但已经不是用户填的那个了。
    entry.priority = raw
        .get("order")
        .and_then(Value::as_i64)
        .map(|value| value.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32)
        .unwrap_or(0);
    entry.content = raw
        .get("content")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.inject_depth = raw
        .get("depth")
        .and_then(Value::as_u64)
        .map(|value| value as usize)
        .unwrap_or(4);
    entry.keywords = keywords_of(raw.get("key"));
    entry.key_secondary = keywords_of(raw.get("keysecondary"));
    entry.constant_active = raw
        .get("constant")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.selective = raw
        .get("selective")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    entry.use_regex = false;
    entry.case_sensitive = raw
        .get("caseSensitive")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.match_whole_words = raw
        .get("matchWholeWords")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.scan_depth = raw
        .get("scanDepth")
        .and_then(Value::as_u64)
        .map(|value| value as usize);
    entry.sticky = raw.get("sticky").and_then(Value::as_u64).unwrap_or(0) as usize;
    entry.cooldown = raw.get("cooldown").and_then(Value::as_u64).unwrap_or(0) as usize;
    entry.delay = raw.get("delay").and_then(Value::as_u64).unwrap_or(0) as usize;
    // 概率是百分比：夹到 0–100。500 会被当成"500% 必中"，
    // 而界面上写的是 500——那个数没有意义。
    entry.probability = raw
        .get("probability")
        .and_then(Value::as_u64)
        .map(|value| value.min(100) as u32)
        .unwrap_or(100);
    entry.use_probability = raw
        .get("useProbability")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.group = raw
        .get("group")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.group_override = raw
        .get("groupOverride")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.group_weight = raw
        .get("groupWeight")
        .and_then(Value::as_u64)
        .map(|value| value as u32)
        .unwrap_or(100);
    entry.use_group_scoring = raw
        .get("useGroupScoring")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.ignore_budget = raw
        .get("ignoreBudget")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.character_filter_names = strings_of(raw.get("characterFilterNames"));
    entry.character_filter_tags = strings_of(raw.get("characterFilterTags"));
    entry.character_filter_exclude = raw
        .get("characterFilterExclude")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.outlet_name = raw
        .get("outletName")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.triggers = strings_of(raw.get("triggers"));
    entry.vectorized = raw
        .get("vectorized")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.automation_id = raw
        .get("automationId")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.prevent_recursion = raw
        .get("preventRecursion")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.exclude_recursion = raw
        .get("excludeRecursion")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.delay_until_recursion = raw
        .get("delayUntilRecursion")
        .and_then(Value::as_u64)
        .map(|value| value as u32)
        .unwrap_or(0);
    for (field, target) in [
        (
            "matchPersonaDescription",
            &mut entry.match_persona_description,
        ),
        (
            "matchCharacterDescription",
            &mut entry.match_character_description,
        ),
        (
            "matchCharacterPersonality",
            &mut entry.match_character_personality,
        ),
        (
            "matchCharacterDepthPrompt",
            &mut entry.match_character_depth_prompt,
        ),
        ("matchScenario", &mut entry.match_scenario),
        ("matchCreatorNotes", &mut entry.match_creator_notes),
        ("addMemo", &mut entry.add_memo),
    ] {
        *target = raw.get(field).and_then(Value::as_bool).unwrap_or(false);
    }

    // 三个数字枚举：认不出就兜底 + 点名 + 原值进 ext。
    entry.position = match raw.get("position").and_then(Value::as_i64) {
        Some(code) => match Position::from_st_code(code) {
            Some(position) => position,
            None => {
                notes.push(
                    index,
                    display,
                    "position",
                    &code.to_string(),
                    "本应用没有这一种位置，已按「系统提示后」处理，原值保留",
                );
                bucket(&mut entry.ext, Format::SillyTavern)
                    .insert("position".to_string(), Value::from(code));
                Position::AfterSystemPrompt
            }
        },
        None => Position::AfterSystemPrompt,
    };
    entry.role = match raw.get("role").and_then(Value::as_i64) {
        None | Some(0) => InjectionRole::System,
        Some(1) => InjectionRole::User,
        Some(2) => InjectionRole::Assistant,
        Some(other) => {
            notes.push(
                index,
                display,
                "role",
                &other.to_string(),
                "认不出，已按「系统」处理，原值保留",
            );
            bucket(&mut entry.ext, Format::SillyTavern)
                .insert("role".to_string(), Value::from(other));
            InjectionRole::System
        }
    };
    entry.selective_logic = match raw.get("selectiveLogic").and_then(Value::as_i64) {
        Some(code) => match SelectiveLogic::from_st_code(code) {
            Some(logic) => logic,
            None => {
                notes.push(
                    index,
                    display,
                    "selectiveLogic",
                    &code.to_string(),
                    "认不出，已按「任意一个」处理，原值保留",
                );
                bucket(&mut entry.ext, Format::SillyTavern)
                    .insert("selectiveLogic".to_string(), Value::from(code));
                SelectiveLogic::AndAny
            }
        },
        None => SelectiveLogic::AndAny,
    };

    collect_unknown(
        raw,
        ENTRY_KNOWN,
        bucket(&mut entry.ext, Format::SillyTavern),
    );
    entry
}

/// 把我们的一册写成 ST 文件。
///
/// `extensions` 原样带；`ext["st"]` 里存着的原值**合并回去**（我们自己的值优先——
/// 用户在本应用里改过的字段不该被旧原值盖掉）。
pub fn st_export(book: &LorebookData) -> Value {
    let mut entries = Map::new();
    for (index, entry) in book.entries.iter().enumerate() {
        let uid = index.to_string();
        entries.insert(uid.clone(), st_entry_out(entry, index));
    }
    let mut root = Map::new();
    root.insert("entries".to_string(), Value::Object(entries));
    root.insert("name".to_string(), Value::String(book.name.clone()));
    if let Some(note) = &book.description {
        root.insert("description".to_string(), Value::String(note.clone()));
    }
    root.insert("scanDepth".to_string(), Value::from(book.scan_depth));
    if book.token_budget > 0 {
        root.insert("tokenBudget".to_string(), Value::from(book.token_budget));
    }
    root.insert(
        "recursiveScanning".to_string(),
        Value::Bool(book.recursive_scanning),
    );
    if !book.extensions.is_empty() {
        root.insert(
            "extensions".to_string(),
            Value::Object(book.extensions.clone()),
        );
    }
    // 认不出的册级字段合并回去；已知字段优先。
    if let Some(extra) = book.ext.get(Format::SillyTavern.as_str()) {
        for (key, value) in extra {
            root.entry(key.clone()).or_insert_with(|| value.clone());
        }
    }
    Value::Object(root)
}

fn st_entry_out(entry: &LorebookEntry, uid: usize) -> Value {
    let mut out = Map::new();
    out.insert("uid".to_string(), Value::from(uid as u64));
    out.insert(
        "key".to_string(),
        Value::Array(entry.keywords.iter().cloned().map(Value::String).collect()),
    );
    out.insert(
        "keysecondary".to_string(),
        Value::Array(
            entry
                .key_secondary
                .iter()
                .cloned()
                .map(Value::String)
                .collect(),
        ),
    );
    out.insert("comment".to_string(), Value::String(entry.name.clone()));
    out.insert("content".to_string(), Value::String(entry.content.clone()));
    out.insert("constant".to_string(), Value::Bool(entry.constant_active));
    out.insert("vectorized".to_string(), Value::Bool(entry.vectorized));
    out.insert("selective".to_string(), Value::Bool(entry.selective));
    out.insert(
        "selectiveLogic".to_string(),
        Value::from(entry.selective_logic.st_code()),
    );
    out.insert("addMemo".to_string(), Value::Bool(entry.add_memo));
    out.insert("order".to_string(), Value::from(entry.priority));
    // `TopOfChat` / `BottomOfChat` 在 ST 里没有对应值，落到 `after`（1）。
    out.insert(
        "position".to_string(),
        Value::from(entry.position.st_code().unwrap_or(1)),
    );
    out.insert("disable".to_string(), Value::Bool(!entry.enabled));
    out.insert("ignoreBudget".to_string(), Value::Bool(entry.ignore_budget));
    out.insert(
        "excludeRecursion".to_string(),
        Value::Bool(entry.exclude_recursion),
    );
    out.insert(
        "preventRecursion".to_string(),
        Value::Bool(entry.prevent_recursion),
    );
    for (field, value) in [
        ("matchPersonaDescription", entry.match_persona_description),
        (
            "matchCharacterDescription",
            entry.match_character_description,
        ),
        (
            "matchCharacterPersonality",
            entry.match_character_personality,
        ),
        (
            "matchCharacterDepthPrompt",
            entry.match_character_depth_prompt,
        ),
        ("matchScenario", entry.match_scenario),
        ("matchCreatorNotes", entry.match_creator_notes),
    ] {
        out.insert(field.to_string(), Value::Bool(value));
    }
    out.insert(
        "delayUntilRecursion".to_string(),
        Value::from(entry.delay_until_recursion),
    );
    out.insert("probability".to_string(), Value::from(entry.probability));
    out.insert(
        "useProbability".to_string(),
        Value::Bool(entry.use_probability),
    );
    out.insert("depth".to_string(), Value::from(entry.inject_depth as u64));
    out.insert(
        "outletName".to_string(),
        Value::String(entry.outlet_name.clone()),
    );
    out.insert("group".to_string(), Value::String(entry.group.clone()));
    out.insert(
        "groupOverride".to_string(),
        Value::Bool(entry.group_override),
    );
    out.insert("groupWeight".to_string(), Value::from(entry.group_weight));
    // `null` 是 ST 的默认写法（`number?` / `boolean?`）：条目没填就写 null。
    out.insert(
        "scanDepth".to_string(),
        entry
            .scan_depth
            .map(|value| Value::from(value as u64))
            .unwrap_or(Value::Null),
    );
    out.insert(
        "caseSensitive".to_string(),
        Value::Bool(entry.case_sensitive),
    );
    out.insert(
        "matchWholeWords".to_string(),
        Value::Bool(entry.match_whole_words),
    );
    out.insert(
        "useGroupScoring".to_string(),
        Value::Bool(entry.use_group_scoring),
    );
    out.insert(
        "automationId".to_string(),
        Value::String(entry.automation_id.clone()),
    );
    out.insert("role".to_string(), Value::from(entry.role.st_code()));
    out.insert("sticky".to_string(), Value::from(entry.sticky as u64));
    out.insert("cooldown".to_string(), Value::from(entry.cooldown as u64));
    out.insert("delay".to_string(), Value::from(entry.delay as u64));
    out.insert(
        "characterFilterNames".to_string(),
        Value::Array(
            entry
                .character_filter_names
                .iter()
                .cloned()
                .map(Value::String)
                .collect(),
        ),
    );
    out.insert(
        "characterFilterTags".to_string(),
        Value::Array(
            entry
                .character_filter_tags
                .iter()
                .cloned()
                .map(Value::String)
                .collect(),
        ),
    );
    out.insert(
        "characterFilterExclude".to_string(),
        Value::Bool(entry.character_filter_exclude),
    );
    out.insert(
        "triggers".to_string(),
        Value::Array(entry.triggers.iter().cloned().map(Value::String).collect()),
    );
    // 认不出的条目字段合并回去；已知字段优先。
    if let Some(extra) = entry.ext.get(Format::SillyTavern.as_str()) {
        for (key, value) in extra {
            out.entry(key.clone()).or_insert_with(|| value.clone());
        }
    }
    Value::Object(out)
}

/// ST 的 `key` 可能是数组，也可能是一串逗号分隔的字符串。
fn keywords_of(value: Option<&Value>) -> Vec<String> {
    strings_of(value)
}

/// 一个"字符串数组或逗号分隔字符串"的字段。
fn strings_of(value: Option<&Value>) -> Vec<String> {
    match value {
        Some(Value::Array(items)) => items
            .iter()
            .filter_map(Value::as_str)
            .map(|text| text.trim().to_string())
            .filter(|text| !text.is_empty())
            .collect(),
        Some(Value::String(text)) => text
            .split(',')
            .map(|part| part.trim().to_string())
            .filter(|part| !part.is_empty())
            .collect(),
        _ => Vec::new(),
    }
}

// ------------------------------------------------------- Kelivo / RikkaHub
//
// 两者是**同一套字段的两种大小写**：Kelivo 是 `AFTER_SYSTEM_PROMPT`，
// RikkaHub 是 `after_system_prompt`。导入时不区分（统一转大写），
// 只有导出要按目标格式决定大小写。
//
// 所以只有一份 `kelivo_import` / `kelivo_export`，`lowercase` 参数决定大小写。

/// 一册 Kelivo / RikkaHub 的 `data` 对象。
///
/// `lowercase = true` 时位置与角色写成小写（RikkaHub 的写法）。
pub fn kelivo_export(book: &LorebookData, lowercase: bool) -> Value {
    let format = if lowercase {
        Format::RikkaHub
    } else {
        Format::Kelivo
    };
    let entries: Vec<Value> = book
        .entries
        .iter()
        .map(|entry| kelivo_entry_out(entry, lowercase))
        .collect();
    let mut data = Map::new();
    data.insert("id".to_string(), Value::String(book.id.clone()));
    data.insert("name".to_string(), Value::String(book.name.clone()));
    if let Some(note) = &book.description {
        data.insert("description".to_string(), Value::String(note.clone()));
    }
    data.insert("enabled".to_string(), Value::Bool(book.enabled));
    data.insert("entries".to_string(), Value::Array(entries));
    data.insert("scanDepth".to_string(), Value::from(book.scan_depth));
    if book.token_budget > 0 {
        data.insert("tokenBudget".to_string(), Value::from(book.token_budget));
    }
    if book.recursive_scanning {
        data.insert("recursiveScanning".to_string(), Value::Bool(true));
    }
    // `extensions` 三个格式都带（D456）：别的工具认它，剥掉就是丢数据。
    if !book.extensions.is_empty() {
        data.insert(
            "extensions".to_string(),
            Value::Object(book.extensions.clone()),
        );
    }
    // 认不出的册级字段：按目标格式那一个桶合并回去。
    if let Some(extra) = book.ext.get(format.as_str()) {
        for (key, value) in extra {
            data.entry(key.clone()).or_insert_with(|| value.clone());
        }
    }
    let mut root = Map::new();
    root.insert("version".to_string(), Value::from(1u64));
    root.insert("type".to_string(), Value::String("lorebook".to_string()));
    root.insert("data".to_string(), Value::Object(data));
    Value::Object(root)
}

fn kelivo_entry_out(entry: &LorebookEntry, lowercase: bool) -> Value {
    let case = |text: &str| -> String {
        if lowercase {
            text.to_ascii_lowercase()
        } else {
            text.to_string()
        }
    };
    let mut out = Map::new();
    out.insert("id".to_string(), Value::String(entry.id.clone()));
    out.insert("name".to_string(), Value::String(entry.name.clone()));
    out.insert("enabled".to_string(), Value::Bool(entry.enabled));
    out.insert("priority".to_string(), Value::from(entry.priority));
    out.insert(
        "position".to_string(),
        Value::String(case(entry.position.as_str())),
    );
    out.insert("content".to_string(), Value::String(entry.content.clone()));
    out.insert(
        "injectDepth".to_string(),
        Value::from(entry.inject_depth as u64),
    );
    out.insert(
        "role".to_string(),
        Value::String(case(role_str(entry.role))),
    );
    out.insert(
        "keywords".to_string(),
        Value::Array(entry.keywords.iter().cloned().map(Value::String).collect()),
    );
    out.insert("useRegex".to_string(), Value::Bool(entry.use_regex));
    out.insert(
        "caseSensitive".to_string(),
        Value::Bool(entry.case_sensitive),
    );
    out.insert(
        "scanDepth".to_string(),
        entry
            .scan_depth
            .map(|value| Value::from(value as u64))
            .unwrap_or(Value::Null),
    );
    out.insert(
        "constantActive".to_string(),
        Value::Bool(entry.constant_active),
    );
    out.insert(
        "keySecondary".to_string(),
        Value::Array(
            entry
                .key_secondary
                .iter()
                .cloned()
                .map(Value::String)
                .collect(),
        ),
    );
    out.insert(
        "selectiveLogic".to_string(),
        Value::String(entry.selective_logic.as_str().to_string()),
    );
    out.insert("selective".to_string(), Value::Bool(entry.selective));
    out.insert(
        "matchWholeWords".to_string(),
        Value::Bool(entry.match_whole_words),
    );
    out.insert("sticky".to_string(), Value::from(entry.sticky as u64));
    out.insert("cooldown".to_string(), Value::from(entry.cooldown as u64));
    out.insert("delay".to_string(), Value::from(entry.delay as u64));
    out.insert("probability".to_string(), Value::from(entry.probability));
    out.insert(
        "useProbability".to_string(),
        Value::Bool(entry.use_probability),
    );
    out.insert("group".to_string(), Value::String(entry.group.clone()));
    out.insert(
        "groupOverride".to_string(),
        Value::Bool(entry.group_override),
    );
    out.insert("groupWeight".to_string(), Value::from(entry.group_weight));
    out.insert(
        "useGroupScoring".to_string(),
        Value::Bool(entry.use_group_scoring),
    );
    out.insert("ignoreBudget".to_string(), Value::Bool(entry.ignore_budget));
    out.insert(
        "outletName".to_string(),
        Value::String(entry.outlet_name.clone()),
    );
    out.insert(
        "triggers".to_string(),
        Value::Array(entry.triggers.iter().cloned().map(Value::String).collect()),
    );
    out.insert("vectorized".to_string(), Value::Bool(entry.vectorized));
    out.insert(
        "automationId".to_string(),
        Value::String(entry.automation_id.clone()),
    );
    // 认不出的条目字段：按目标格式那一个桶合并回去。
    let format = if lowercase {
        Format::RikkaHub
    } else {
        Format::Kelivo
    };
    if let Some(extra) = entry.ext.get(format.as_str()) {
        for (key, value) in extra {
            out.entry(key.clone()).or_insert_with(|| value.clone());
        }
    }
    Value::Object(out)
}

fn role_str(role: InjectionRole) -> &'static str {
    match role {
        InjectionRole::System => "SYSTEM",
        InjectionRole::User => "USER",
        InjectionRole::Assistant => "ASSISTANT",
    }
}

/// 读一册 Kelivo / RikkaHub 的 `data`。
///
/// 与 ST 那一条一样：认不出的值兜底 + 点名 + 原值进 `ext`，不整份失败。
pub fn kelivo_import(
    data: &Value,
    format: Format,
    notes: &mut ImportNotes,
) -> Result<LorebookData, String> {
    let Some(object) = data.as_object() else {
        return Err("data 不是对象".to_string());
    };
    let mut book = LorebookData::blank();
    book.id = object
        .get("id")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    book.name = object
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("导入的世界书")
        .to_string();
    book.description = object
        .get("description")
        .or_else(|| object.get("note"))
        .and_then(Value::as_str)
        .map(str::to_string);
    book.enabled = object
        .get("enabled")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    book.scan_depth = object
        .get("scanDepth")
        .and_then(Value::as_u64)
        .map(|value| value as usize)
        .unwrap_or(4);
    book.token_budget = object
        .get("tokenBudget")
        .and_then(Value::as_u64)
        .map(|value| value as u32)
        .unwrap_or(0);
    book.recursive_scanning = object
        .get("recursiveScanning")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    book.extensions = object
        .get("extensions")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    collect_unknown(object, BOOK_KNOWN, bucket(&mut book.ext, format));

    if let Some(entries) = object.get("entries").and_then(Value::as_array) {
        for (index, raw) in entries.iter().enumerate() {
            let Some(raw) = raw.as_object() else {
                continue;
            };
            let name = raw
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            book.entries
                .push(kelivo_entry(raw, index + 1, &name, format, notes));
        }
    }
    Ok(book)
}

fn kelivo_entry(
    raw: &Map<String, Value>,
    index: usize,
    name: &str,
    format: Format,
    notes: &mut ImportNotes,
) -> LorebookEntry {
    let mut entry = LorebookEntry::blank();
    entry.id = raw
        .get("id")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.name = name.to_string();
    entry.enabled = raw.get("enabled").and_then(Value::as_bool).unwrap_or(true);
    entry.priority = raw
        .get("priority")
        .and_then(Value::as_i64)
        .map(|value| value.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32)
        .unwrap_or(0);
    entry.content = raw
        .get("content")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.inject_depth = raw
        .get("injectDepth")
        .and_then(Value::as_u64)
        .map(|value| value as usize)
        .unwrap_or(4);
    entry.keywords = strings_of(raw.get("keywords"));
    entry.key_secondary = strings_of(raw.get("keySecondary"));
    entry.use_regex = raw
        .get("useRegex")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.case_sensitive = raw
        .get("caseSensitive")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.scan_depth = raw
        .get("scanDepth")
        .and_then(Value::as_u64)
        .map(|value| value as usize);
    entry.constant_active = raw
        .get("constantActive")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.selective = raw
        .get("selective")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    entry.match_whole_words = raw
        .get("matchWholeWords")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.sticky = raw.get("sticky").and_then(Value::as_u64).unwrap_or(0) as usize;
    entry.cooldown = raw.get("cooldown").and_then(Value::as_u64).unwrap_or(0) as usize;
    entry.delay = raw.get("delay").and_then(Value::as_u64).unwrap_or(0) as usize;
    // 概率是百分比：夹到 0–100。500 会被当成"500% 必中"，
    // 而界面上写的是 500——那个数没有意义。
    entry.probability = raw
        .get("probability")
        .and_then(Value::as_u64)
        .map(|value| value.min(100) as u32)
        .unwrap_or(100);
    entry.use_probability = raw
        .get("useProbability")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.group = raw
        .get("group")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.group_override = raw
        .get("groupOverride")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.group_weight = raw
        .get("groupWeight")
        .and_then(Value::as_u64)
        .map(|value| value as u32)
        .unwrap_or(100);
    entry.use_group_scoring = raw
        .get("useGroupScoring")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.ignore_budget = raw
        .get("ignoreBudget")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.outlet_name = raw
        .get("outletName")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    entry.triggers = strings_of(raw.get("triggers"));
    entry.vectorized = raw
        .get("vectorized")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    entry.automation_id = raw
        .get("automationId")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();

    // 位置与角色：大小写不敏感（两个格式的差别只在这里）。
    entry.position = match raw.get("position").and_then(Value::as_str) {
        Some(text) => match position_from_str(text) {
            Some(position) => position,
            None => {
                notes.push(
                    index,
                    name,
                    "position",
                    text,
                    "认不出，已按「系统提示后」处理，原值保留",
                );
                bucket(&mut entry.ext, format)
                    .insert("position".to_string(), Value::String(text.to_string()));
                Position::AfterSystemPrompt
            }
        },
        None => Position::AfterSystemPrompt,
    };
    entry.role = match raw.get("role").and_then(Value::as_str) {
        Some(text) => match role_from_str(text) {
            Some(role) => role,
            None => {
                notes.push(
                    index,
                    name,
                    "role",
                    text,
                    "认不出，已按「系统」处理，原值保留",
                );
                bucket(&mut entry.ext, format)
                    .insert("role".to_string(), Value::String(text.to_string()));
                InjectionRole::System
            }
        },
        None => InjectionRole::System,
    };
    entry.selective_logic = match raw.get("selectiveLogic").and_then(Value::as_str) {
        Some(text) => match SelectiveLogic::parse(text) {
            Some(logic) => logic,
            None => {
                notes.push(
                    index,
                    name,
                    "selectiveLogic",
                    text,
                    "认不出，已按「任意一个」处理，原值保留",
                );
                bucket(&mut entry.ext, format).insert(
                    "selectiveLogic".to_string(),
                    Value::String(text.to_string()),
                );
                SelectiveLogic::AndAny
            }
        },
        None => SelectiveLogic::AndAny,
    };

    collect_unknown(raw, ENTRY_KNOWN, bucket(&mut entry.ext, format));
    entry
}

/// 位置字符串 → 枚举。**大小写不敏感**（Kelivo 大写、RikkaHub 小写）。
fn position_from_str(text: &str) -> Option<Position> {
    let upper = text.trim().to_ascii_uppercase();
    Some(match upper.as_str() {
        "BEFORE_SYSTEM_PROMPT" => Position::BeforeSystemPrompt,
        "AFTER_SYSTEM_PROMPT" => Position::AfterSystemPrompt,
        "AN_TOP" => Position::AnTop,
        "AN_BOTTOM" => Position::AnBottom,
        "TOP_OF_CHAT" => Position::TopOfChat,
        "EXAMPLE_TOP" => Position::ExampleTop,
        "EXAMPLE_BOTTOM" => Position::ExampleBottom,
        "AT_DEPTH" => Position::AtDepth,
        "BOTTOM_OF_CHAT" => Position::BottomOfChat,
        "OUTLET" => Position::Outlet,
        _ => return None,
    })
}

fn role_from_str(text: &str) -> Option<InjectionRole> {
    let upper = text.trim().to_ascii_uppercase();
    Some(match upper.as_str() {
        "SYSTEM" => InjectionRole::System,
        "USER" => InjectionRole::User,
        "ASSISTANT" => InjectionRole::Assistant,
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// ST 官方 spec 里那份「完整条目」样例。
    fn st_full() -> Value {
        json!({
            "entries": {
                "0": {
                    "uid": 0,
                    "key": ["Night City"],
                    "keysecondary": [],
                    "comment": "Main city",
                    "content": "Night City is a dense urban megacity.",
                    "constant": false,
                    "selective": false,
                    "order": 100,
                    "position": 0,
                    "disable": false,
                    "excludeRecursion": false,
                    "probability": 100,
                    "useProbability": false,
                    "depth": 4,
                    "group": "locations",
                    "scanDepth": null,
                    "caseSensitive": false,
                    "matchWholeWords": true,
                    "automationId": "",
                    "role": 0,
                    "sticky": 0,
                    "cooldown": 0,
                    "delay": 0,
                    "vectorized": false
                }
            },
            "name": "Cyberpunk Lorebook",
            "description": "World lore for cyberpunk RP",
            "scanDepth": 4,
            "tokenBudget": 512,
            "recursiveScanning": true,
            "extensions": { "someExt": { "keep": true } }
        })
    }

    /// JSON → 结构体 → `plan`：册级开关与条目级三项**真的影响注入**，不只是保真。
    ///
    /// 这一条是 D492 的验收：`recursiveScanning` / `preventRecursion` /
    /// `excludeRecursion` / `delayUntilRecursion` 四个字段以前只做到"读写不丢"，
    /// 行为没接。判据是**注入条数**，不是字段值——字段值对而行为没接，正是以前的状态。
    #[test]
    fn recursion_flags_from_json_actually_drive_the_plan() {
        use crate::lorebook::{plan, HistoryLine};
        use crate::message::Role;

        let document = |recursive: bool, prevent: bool, exclude: bool, delay: u32| {
            json!({
                "name": "递归",
                "scanDepth": 4,
                "recursiveScanning": recursive,
                "entries": [
                    { "uid": 0, "key": ["关键词"], "comment": "甲",
                      "content": "内容-甲，里面提到甲", "position": 0 },
                    { "uid": 1, "key": ["提到甲"], "comment": "乙", "content": "内容-乙",
                      "position": 0, "preventRecursion": prevent,
                      "excludeRecursion": exclude, "delayUntilRecursion": delay }
                ]
            })
        };
        let history = [HistoryLine::new(Role::User, "关键词")];
        let count = |recursive, prevent, exclude, delay| {
            let mut notes = ImportNotes::default();
            let book = st_import(&document(recursive, prevent, exclude, delay), &mut notes)
                .expect("读得出来");
            plan(&book, &history).len()
        };

        // 册级关着：只有甲。
        assert_eq!(count(false, false, false, 0), 1);
        // 册级开着：乙被甲的内容拉进来。
        assert_eq!(count(true, false, false, 0), 2);
        // 乙被标记为 `excludeRecursion`：只有主关键词能唤它，递归源不行。
        assert_eq!(count(true, false, true, 0), 1);
        // 乙要等第 1 层：甲在第 0 层进来、乙在第 1 层，正好。
        assert_eq!(count(true, false, false, 1), 2);
        // 乙要等第 2 层：链条只到第 1 层就断了。
        assert_eq!(count(true, false, false, 2), 1);
        // 甲被标记为 `preventRecursion` 的那个方向要看甲，这里验乙自己：
        // 乙的 `preventRecursion` 只影响它往下游传，不影响它自己被拉进来。
        assert_eq!(count(true, true, false, 0), 2);
    }

    /// 往返：ST 进 → ST 出，字段集合必须完全一致（D457 的核心判据）。
    ///
    /// 这条测的不是"值对不对"，是"**有没有丢字段**"。用户最在意的是
    /// 他调过的设置别在我们这里静默消失。
    #[test]
    fn a_full_st_file_round_trips_without_losing_fields() {
        let source = st_full();
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        assert!(notes.is_empty(), "官方样例不该有任何认不出的值");

        let out = st_export(&book);

        // 顶层：这几个必须有，且值一样。
        assert_eq!(out["name"], source["name"]);
        assert_eq!(out["description"], source["description"]);
        assert_eq!(out["scanDepth"], source["scanDepth"]);
        assert_eq!(out["tokenBudget"], source["tokenBudget"]);
        assert_eq!(out["recursiveScanning"], source["recursiveScanning"]);
        assert_eq!(out["extensions"], source["extensions"]);

        // 条目：源里每一个字段，输出里都要在。
        let src_entry = &source["entries"]["0"];
        let out_entry = &out["entries"]["0"];
        for key in src_entry.as_object().unwrap().keys() {
            assert!(out_entry.get(key).is_some(), "导出时丢了字段 `{key}`");
        }
        // 值也要对得上（`uid` 除外：我们按顺序重排）。
        for key in [
            "key",
            "keysecondary",
            "comment",
            "content",
            "constant",
            "selective",
            "order",
            "position",
            "disable",
            "excludeRecursion",
            "probability",
            "useProbability",
            "depth",
            "group",
            "scanDepth",
            "caseSensitive",
            "matchWholeWords",
            "automationId",
            "role",
            "sticky",
            "cooldown",
            "delay",
            "vectorized",
        ] {
            assert_eq!(out_entry[key], src_entry[key], "字段 `{key}` 的值变了");
        }
    }

    /// ST 的八种位置都要能读、能原样写回去。
    #[test]
    fn every_st_position_survives_the_round_trip() {
        for code in 0..=7u8 {
            let source = json!({
                "entries": { "0": { "content": "x", "position": code } }
            });
            let mut notes = ImportNotes::default();
            let book = st_import(&source, &mut notes).expect("读得出来");
            assert!(notes.is_empty(), "位置 {code} 不该被当成认不出");
            let out = st_export(&book);
            assert_eq!(out["entries"]["0"]["position"], json!(code), "位置 {code}");
        }
    }

    /// 负数 `order` 合法（ST 的 UI 只挡 NaN）。
    #[test]
    fn a_negative_order_is_kept() {
        let source = json!({ "entries": { "0": { "content": "x", "order": -5 } } });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        assert_eq!(book.entries[0].priority, -5);
        let out = st_export(&book);
        assert_eq!(out["entries"]["0"]["order"], json!(-5));
    }

    /// `null` 的 `boolean?` / `number?` 字段要能读。
    #[test]
    fn null_optional_fields_are_accepted() {
        let source = json!({
            "entries": {
                "0": {
                    "content": "x",
                    "scanDepth": null,
                    "caseSensitive": null,
                    "matchWholeWords": null,
                    "useGroupScoring": null,
                    "sticky": null,
                    "cooldown": null,
                    "delay": null
                }
            }
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("null 要能读");
        assert_eq!(book.entries[0].scan_depth, None);
        assert!(!book.entries[0].case_sensitive);
        assert_eq!(book.entries[0].sticky, 0);
    }

    /// 条目里认不出的字段进 `ext["st"]`，导出时合并回去。
    #[test]
    fn unknown_entry_fields_survive() {
        let source = json!({
            "entries": { "0": { "content": "x", "someFutureField": {"deep": [1, 2]} } }
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        let out = st_export(&book);
        assert_eq!(
            out["entries"]["0"]["someFutureField"],
            json!({"deep": [1, 2]})
        );
    }

    /// 册级认不出的字段也要留着。
    #[test]
    fn unknown_book_fields_survive() {
        let source = json!({
            "entries": {},
            "name": "x",
            "futureBookField": "keep me"
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        let out = st_export(&book);
        assert_eq!(out["futureBookField"], json!("keep me"));
    }

    /// 我们自己那两种位置写不进 ST：落到 `after`（1），不报错。
    #[test]
    fn our_own_positions_fall_back_to_st_after() {
        let mut book = LorebookData::blank();
        let mut entry = LorebookEntry::blank();
        entry.content = "x".into();
        entry.position = Position::TopOfChat;
        book.entries.push(entry);
        let out = st_export(&book);
        assert_eq!(out["entries"]["0"]["position"], json!(1));
    }

    /// Kelivo 与 RikkaHub 只差大小写，字段一致。
    #[test]
    fn kelivo_and_rikkahub_differ_only_in_case() {
        let mut book = LorebookData::blank();
        book.name = "测试".into();
        let mut entry = LorebookEntry::blank();
        entry.content = "内容".into();
        entry.position = Position::AnTop;
        entry.role = InjectionRole::Assistant;
        book.entries.push(entry);

        let upper = kelivo_export(&book, false);
        let lower = kelivo_export(&book, true);
        assert_eq!(upper["data"]["entries"][0]["position"], json!("AN_TOP"));
        assert_eq!(lower["data"]["entries"][0]["position"], json!("an_top"));
        assert_eq!(upper["data"]["entries"][0]["role"], json!("ASSISTANT"));
        assert_eq!(lower["data"]["entries"][0]["role"], json!("assistant"));
        // 其余字段完全一样。
        assert_eq!(
            upper["data"]["entries"][0]["content"],
            lower["data"]["entries"][0]["content"]
        );
    }

    /// `entries` 是**数组**也要收（有的工具这么导）。
    ///
    /// 以前这种文件会被判成"没有条目"的空册——导入成功、0 条，
    /// 比报错糟得多。
    #[test]
    fn an_array_shaped_st_file_is_accepted() {
        let source = json!({
            "entries": [
                {"content": "第一条", "position": 1},
                {"content": "第二条", "position": 4, "order": -3}
            ]
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("数组形式也要读");
        assert_eq!(book.entries.len(), 2);
        assert_eq!(book.entries[0].content, "第一条");
        assert_eq!(book.entries[1].priority, -3);
    }

    /// `order` 超出 i32 要夹到边界，**不能静默截断**。
    #[test]
    fn an_out_of_range_order_is_clamped_not_truncated() {
        let source = json!({
            "entries": {
                "0": {"content": "x", "order": 9_999_999_999i64},
                "1": {"content": "y", "order": -9_999_999_999i64}
            }
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        assert_eq!(book.entries[0].priority, i32::MAX);
        assert_eq!(book.entries[1].priority, i32::MIN);
    }

    /// 概率是百分比，超出 0–100 要夹住。
    #[test]
    fn probability_is_clamped_to_a_percentage() {
        let source = json!({
            "entries": {"0": {"content": "x", "probability": 500}}
        });
        let mut notes = ImportNotes::default();
        let book = st_import(&source, &mut notes).expect("读得出来");
        assert_eq!(book.entries[0].probability, 100);
    }

    /// 格式识别：按形状，不按 `type`。
    #[test]
    fn format_is_detected_by_shape() {
        assert_eq!(Format::detect(&json!({"books": []})), Format::Library);
        assert_eq!(Format::detect(&json!({"entries": {}})), Format::SillyTavern);
        assert_eq!(
            Format::detect(&json!({"data": {"entries": [{"position": "AT_DEPTH"}]}})),
            Format::Kelivo
        );
        assert_eq!(
            Format::detect(&json!({"data": {"entries": [{"position": "at_depth"}]}})),
            Format::RikkaHub
        );
    }
}

/// 导出成三种格式时的形状（D464）。
///
/// 这里测的是 `format.rs` 那一层；`nmoi_lorebook_export_json` 只是在它外面
/// 加"按册筛 + 拼文件列表"，形状判据在这一层。
#[cfg(test)]
mod export_tests {
    use super::*;
    use serde_json::json;

    fn two_books() -> Vec<LorebookData> {
        let mut a = LorebookData::blank();
        a.id = "b1".into();
        a.name = "主 AGENT".into();
        let mut e1 = LorebookEntry::blank();
        e1.content = "一".into();
        a.entries.push(e1);

        let mut b = LorebookData::blank();
        b.id = "b2".into();
        b.name = "界面".into();
        let mut e2 = LorebookEntry::blank();
        e2.content = "二".into();
        b.entries.push(e2);
        vec![a, b]
    }

    /// ST 导出：一册一个对象，`entries` 是对象不是数组。
    #[test]
    fn st_export_is_one_book_per_file() {
        for book in two_books() {
            let out = st_export(&book);
            assert!(out["entries"].is_object(), "ST 的 entries 必须是对象");
            assert_eq!(out["name"], json!(book.name));
            // `entries` 的键是数字字符串。
            let keys: Vec<&String> = out["entries"].as_object().unwrap().keys().collect();
            assert_eq!(keys, vec!["0"]);
        }
    }

    /// Kelivo 导出：单册形状，位置大写。
    #[test]
    fn kelivo_export_is_the_single_book_shape() {
        let book = &two_books()[0];
        let out = kelivo_export(book, false);
        assert_eq!(out["version"], json!(1));
        assert_eq!(out["type"], json!("lorebook"));
        assert!(
            out["data"]["entries"].is_array(),
            "Kelivo 的 entries 是数组"
        );
        assert_eq!(out["data"]["name"], json!("主 AGENT"));
    }

    /// 多册导 ST：调用方逐册调，得到 N 份；每份的册名都在。
    #[test]
    fn exporting_two_books_as_st_gives_two_documents_with_names() {
        let outs: Vec<Value> = two_books().iter().map(st_export).collect();
        assert_eq!(outs.len(), 2);
        assert_eq!(outs[0]["name"], json!("主 AGENT"));
        assert_eq!(outs[1]["name"], json!("界面"));
        // 册名不丢：这是 ST 的顶层 `name`，ST 自己优先用它。
        for out in &outs {
            assert!(out
                .get("name")
                .and_then(Value::as_str)
                .is_some_and(|s| !s.is_empty()));
        }
    }
}
