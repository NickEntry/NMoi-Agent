//! 世界书（lorebook）：格式对齐 kelivo，语义按"激活 → 按位置注入"两步。
//!
//! 文件形态（与 kelivo 的导出完全一致，用户的现成文件可直接导入）：
//!
//! ```json
//! {"version":1,"type":"lorebook","data":{
//!   "id":"…","name":"…","description":"…","enabled":true,
//!   "entries":[{
//!     "id":"…","name":"…","enabled":true,"priority":0,
//!     "position":"AFTER_SYSTEM_PROMPT","content":"…",
//!     "injectDepth":4,"role":"ASSISTANT",
//!     "keywords":["关键词"],"useRegex":false,"caseSensitive":false,
//!     "scanDepth":4,"constantActive":true}]}}
//! ```
//!
//! 两条设计约定：
//!
//! 1. **注入是"新增消息"，不是改写已有消息**：所以它天然追加、不破坏缓存前缀；
//!    位置只决定它插在哪一段（system 前 / system 后 / 对话顶 / 指定深度 / 对话底）。
//! 2. **激活判定是确定性的**：常量激活、关键词（可正则、可区分大小写）、扫描深度。
//!    没有任何模型参与——世界书进不进上下文，事后必须能复盘。

use std::collections::BTreeSet;

use regex::RegexBuilder;
use serde::{Deserialize, Serialize};

use crate::message::Role;

pub mod format;

/// 注入位置。字符串形式与 kelivo 一致（大写蛇形）。
///
/// # 为什么是十种而不是五种（D454）
///
/// SillyTavern 有八种（`public/scripts/world-info.js` 第 855 行）：
/// `0 before / 1 after / 2 ANTop / 3 ANBottom / 4 atDepth / 5 EMTop / 6 EMBottom / 7 outlet`。
/// 以前这里只有五种，而且数字映射是错的（`2` 当成对话顶、`3` 当成指定深度、`4` 当成对话底），
/// 结果 ST 文件导进来之后**位置全部错位**——设定被塞到了别的地方，用户不会知道。
///
/// 现在八种都在，另外留着我们自己那两个（`TopOfChat` / `BottomOfChat`，
/// 老数据与 kelivo 文件里可能有）。两种体系的对应关系写在 [`Position::st_code`] 里。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Position {
    /// 系统提示词之前（ST 的 `before`，角色定义前）。
    BeforeSystemPrompt,
    /// 系统提示词之后（最常用；ST 的 `after`，角色定义后）。
    AfterSystemPrompt,
    /// 作者注释顶部（ST 的 `ANTop`）。
    AnTop,
    /// 作者注释底部（ST 的 `ANBottom`）。
    AnBottom,
    /// 对话顶部。ST 没有这一种，是我们自己的。
    TopOfChat,
    /// 示例消息之前（ST 的 `EMTop`）。
    ExampleTop,
    /// 示例消息之后（ST 的 `EMBottom`）。
    ExampleBottom,
    /// 从末尾往前数第 `inject_depth` 条消息之前（ST 的 `atDepth`）。
    AtDepth,
    /// 对话底部。ST 没有这一种，是我们自己的。
    BottomOfChat,
    /// 具名出口（ST 的 `outlet`）：**不自动注入**，由 `{{outlet::名字}}` 宏按需取。
    Outlet,
}

impl Position {
    pub fn as_str(self) -> &'static str {
        match self {
            Position::BeforeSystemPrompt => "BEFORE_SYSTEM_PROMPT",
            Position::AfterSystemPrompt => "AFTER_SYSTEM_PROMPT",
            Position::AnTop => "AN_TOP",
            Position::AnBottom => "AN_BOTTOM",
            Position::TopOfChat => "TOP_OF_CHAT",
            Position::ExampleTop => "EXAMPLE_TOP",
            Position::ExampleBottom => "EXAMPLE_BOTTOM",
            Position::AtDepth => "AT_DEPTH",
            Position::BottomOfChat => "BOTTOM_OF_CHAT",
            Position::Outlet => "OUTLET",
        }
    }

    /// SillyTavern 的 `position` 数字。认不出返回 `None`——**不猜**。
    ///
    /// `TopOfChat` / `BottomOfChat` 没有 ST 对应值，导出时落到 `after`（1），
    /// 由调用方在界面上说清这一点（见 `notes/decisions.md` D454）。
    pub fn st_code(self) -> Option<u8> {
        match self {
            Position::BeforeSystemPrompt => Some(0),
            Position::AfterSystemPrompt => Some(1),
            Position::AnTop => Some(2),
            Position::AnBottom => Some(3),
            Position::AtDepth => Some(4),
            Position::ExampleTop => Some(5),
            Position::ExampleBottom => Some(6),
            Position::Outlet => Some(7),
            // 这两个是我们自己的，ST 里没有。
            Position::TopOfChat | Position::BottomOfChat => None,
        }
    }

    /// 从 ST 的数字读回来。
    pub fn from_st_code(code: i64) -> Option<Self> {
        match code {
            0 => Some(Position::BeforeSystemPrompt),
            1 => Some(Position::AfterSystemPrompt),
            2 => Some(Position::AnTop),
            3 => Some(Position::AnBottom),
            4 => Some(Position::AtDepth),
            5 => Some(Position::ExampleTop),
            6 => Some(Position::ExampleBottom),
            7 => Some(Position::Outlet),
            _ => None,
        }
    }

    /// 注入顺序（越小越靠前）。`AtDepth` 内部再按深度排。
    ///
    /// 顺序照着"消息在请求里的位置"排：系统提示前 → 系统提示后 → 作者注释 →
    /// 对话顶 → 示例消息 → 指定深度 → 对话底。`Outlet` 不自动注入，排在最后。
    pub fn order(self) -> u8 {
        match self {
            Position::BeforeSystemPrompt => 0,
            Position::AfterSystemPrompt => 1,
            Position::AnTop => 2,
            Position::AnBottom => 3,
            Position::TopOfChat => 4,
            Position::ExampleTop => 5,
            Position::ExampleBottom => 6,
            Position::AtDepth => 7,
            Position::BottomOfChat => 8,
            Position::Outlet => 9,
        }
    }

    /// 这一种位置会不会**自动**进请求。
    ///
    /// `Outlet` 不会：它的内容只在 `{{outlet::名字}}` 被展开时出现。
    /// 这个判据在 `plan()` 里用，也在界面上用（"这一条不会自动注入"）。
    pub fn auto_injects(self) -> bool {
        self != Position::Outlet
    }

    /// 落到请求里的哪个锚点。
    ///
    /// # 为什么要有这一层
    ///
    /// 位置有十种，而"往请求里插"这件事只有四个锚点：最前、系统提示之后、
    /// 倒数第 N 条之前、最后。以前 `session.rs` 与 `turn.rs` 各写一份 `match`，
    /// 加两种位置就要改两处，漏一处就编译不过（这次正是这样）。
    ///
    /// 现在两处都调这个函数，新增位置只改这里。
    ///
    /// # AN / EM 现在有真实落点了（D472）
    ///
    /// 以前 `AnTop` / `AnBottom` / `ExampleTop` / `ExampleBottom` 都落到"系统提示之后"，
    /// 因为本应用没有作者注释与示例消息这两个概念。现在有了（`crate::annotations`），
    /// 但它们**不是世界书条目**——那两样是会话级的一份内容，不是可勾选的条目。
    ///
    /// 所以这四个位置的含义变成：**这一条按 AN / EM 的位置走**，
    /// 也就是跟会话里配的那份作者注释/示例消息落在同一处。`AnTop` → 作者注释的位置，
    /// `ExampleTop` / `ExampleBottom` → 示例消息之后（示例消息是一整块，不拆）。
    ///
    /// 这么定而不是"另建一套位置"，是因为 ST 文件里那四个数字就是那个意思：
    /// 用户导进来一条 `ANTop` 的条目，他要的是"跟作者注释放一起"，
    /// 不是"在系统提示后面再单独摆一条"。
    pub fn anchor(self) -> Anchor {
        self.place(None).0
    }

    /// 真正落位：锚点 + 深度。
    ///
    /// `note` 是会话里那份作者注释（没有就传 `None`）。四种 AN / EM 位置
    /// **跟着它走**——用户导进来一条 `ANTop` 的条目，要的是"跟作者注释放一起"，
    /// 而不是"在系统提示后面再单独摆一条"。
    ///
    /// - `AnTop` / `AnBottom`：用作者注释的锚点与深度（没有注释时落到系统提示之后）。
    /// - `ExampleTop` / `ExampleBottom`：示例消息是一整块、落在系统提示之后，
    ///   所以这两条也落那里；`ExampleBottom` 比 `ExampleTop` 晚一位（排在示例消息之后）。
    ///
    /// 深度只在 `Anchor::FromEnd` 时有意义。
    pub fn place(self, note: Option<&crate::annotations::AuthorNote>) -> (Anchor, Option<usize>) {
        match self {
            Position::BeforeSystemPrompt => (Anchor::First, None),
            Position::AfterSystemPrompt | Position::TopOfChat => (Anchor::AfterSystem, None),
            Position::AnTop | Position::AnBottom => match note.filter(|note| note.is_set()) {
                Some(note) => (note.anchor(), note.depth),
                // 没有作者注释：落到系统提示之后。这是最接近的位置，
                // 也是 ST 里 AN 默认待的地方——但界面上要说清"本会话没有作者注释"。
                None => (Anchor::AfterSystem, None),
            },
            Position::ExampleTop => (Anchor::AfterSystem, None),
            Position::ExampleBottom => (Anchor::AfterSystem, None),
            Position::AtDepth => (Anchor::FromEnd, None),
            Position::BottomOfChat => (Anchor::Last, None),
            // `Outlet` 不该走到这里（`auto_injects()` 已经挡掉）。真走到了，
            // 落到最后比"悄悄塞进系统提示"更容易被看见。
            Position::Outlet => (Anchor::Last, None),
        }
    }
}

/// 一条注入内容落在请求里的哪个锚点。见 [`Position::anchor`]。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Anchor {
    /// 最前面（系统提示之前）。
    First,
    /// 系统提示那一段之后。
    AfterSystem,
    /// 从末尾往前数第 N 条之前（`depth` 由 `Injection::depth` 给）。
    FromEnd,
    /// 最后面。
    Last,
}

/// 注入时伪装成哪种角色。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum InjectionRole {
    System,
    /// 默认：大多数世界书条目是"以用户口吻塞进去的一段设定"。
    #[default]
    User,
    Assistant,
}

impl InjectionRole {
    pub fn as_role(self) -> Role {
        match self {
            InjectionRole::System => Role::System,
            InjectionRole::User => Role::User,
            InjectionRole::Assistant => Role::Assistant,
        }
    }

    /// SillyTavern 的 `role` 数字（`public/script.js` 第 494 行：
    /// `SYSTEM: 0, USER: 1, ASSISTANT: 2`）。
    pub fn st_code(self) -> u8 {
        match self {
            InjectionRole::System => 0,
            InjectionRole::User => 1,
            InjectionRole::Assistant => 2,
        }
    }
}

/// 次级关键词怎么和主关键词配合（ST 的 `selectiveLogic`，D307）。
///
/// 主关键词先命中，`key_secondary` 再决定"这条到底算不算激活"——
/// 用来表达"提到 A 的时候才带上 B"这种条件：
/// - `AndAny`：次级任意一个命中（最常用）
/// - `AndAll`：次级全部命中
/// - `NotAny`：次级一个都不许命中（"说 A 但没提 B"）
/// - `NotAll`：次级不能全部命中
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SelectiveLogic {
    #[default]
    AndAny,
    AndAll,
    NotAny,
    NotAll,
}

impl SelectiveLogic {
    pub fn as_str(self) -> &'static str {
        match self {
            SelectiveLogic::AndAny => "and_any",
            SelectiveLogic::AndAll => "and_all",
            SelectiveLogic::NotAny => "not_any",
            SelectiveLogic::NotAll => "not_all",
        }
    }

    /// SillyTavern 的 `selectiveLogic` 数字（D455）。
    ///
    /// `public/scripts/world-info.js` 第 33 行：
    /// ```text
    /// AND_ANY: 0,  NOT_ALL: 1,  NOT_ANY: 2,  AND_ALL: 3
    /// ```
    /// **注意 1 与 3 的位置**——以前这里把 `1` 读成 `and_all`、`3` 读成 `not_all`，
    /// 正好对调。那个错不会报任何错，只会让"全都命中才算"变成"全命中反而不算"，
    /// 于是条件永远成立或永远不成立。
    pub fn st_code(self) -> u8 {
        match self {
            SelectiveLogic::AndAny => 0,
            SelectiveLogic::NotAll => 1,
            SelectiveLogic::NotAny => 2,
            SelectiveLogic::AndAll => 3,
        }
    }

    /// 从 ST 的数字读回来。认不出返回 `None`——不猜。
    pub fn from_st_code(code: i64) -> Option<Self> {
        match code {
            0 => Some(SelectiveLogic::AndAny),
            1 => Some(SelectiveLogic::NotAll),
            2 => Some(SelectiveLogic::NotAny),
            3 => Some(SelectiveLogic::AndAll),
            _ => None,
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_lowercase().as_str() {
            "and_any" | "any" => Some(SelectiveLogic::AndAny),
            "and_all" | "all" => Some(SelectiveLogic::AndAll),
            "not_any" | "none" => Some(SelectiveLogic::NotAny),
            "not_all" => Some(SelectiveLogic::NotAll),
            _ => None,
        }
    }
}

/// 一条世界书条目。
///
/// # 字段对齐 SillyTavern（D454）
///
/// 字段清单取自 `public/scripts/world-info.js` 的 `newWorldInfoEntryDefinition`
/// （第 4085 行起），**42 个字段全部有位置**。分成三档：
///
/// - **生效**：本应用会读它、按它做。
/// - **保真**：读进来、存下来、原样导回去，但本应用不按它做
///   （`vectorized` / `automationId` 这类——见 `notes/decisions.md` D456）。
/// - **预留**：字段在，行为等后面的批次接。
///
/// 每一档都写在字段自己的文档里。**不要因为"本应用不生效"就把它删掉**——
/// 删掉之后用户从 ST 导进来再导回去，他调过的设置就静默没了。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LorebookEntry {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default = "default_true")]
    pub enabled: bool,
    /// 同一位置内的先后顺序（**数字小的先注入**，与 ST 的 `order` 同向）。
    ///
    /// `i32` 而不是 `u32`：ST 的 `order` 是纯 number，UI 只挡 `NaN`
    /// （`world-info.js` 第 3395 行 `!isNaN(value) ? value : 0`），负数合法且排在最前。
    #[serde(default)]
    pub priority: i32,
    pub position: Position,
    #[serde(default)]
    pub content: String,
    /// `AtDepth` 用：从末尾往前数第几条消息之前。
    #[serde(default = "default_depth")]
    pub inject_depth: usize,
    #[serde(default)]
    pub role: InjectionRole,
    #[serde(default)]
    pub keywords: Vec<String>,
    #[serde(default)]
    pub use_regex: bool,
    /// `null` 合法（ST 的 `caseSensitive` 是 `boolean?`）：`null` = 跟全局。
    #[serde(default, deserialize_with = "de_null")]
    pub case_sensitive: bool,
    /// 往回扫描多少条消息做关键词匹配。`null` = 跟顶层 `scanDepth`。
    #[serde(default, deserialize_with = "de_null")]
    pub scan_depth: Option<usize>,
    /// 常驻激活：无条件注入，不看关键词。
    #[serde(default)]
    pub constant_active: bool,
    /// 次级关键词（D307）：主关键词命中之后，再由它和 [selective_logic] 决定算不算激活。
    #[serde(default)]
    pub key_secondary: Vec<String>,
    /// 次级关键词怎么配合。默认「任意一个」，也就是老数据的行为——老数据没有这一项，
    /// 而以前根本不看次级关键词，所以默认值必须等于"不看"。
    #[serde(default)]
    pub selective_logic: SelectiveLogic,
    /// ST 的 `selective`：次级关键词这一关开不开。`false` = 不看 `key_secondary`。
    ///
    /// 以前没有这一项，判断只靠 `key_secondary` 空不空。ST 文件里
    /// `selective: false` 但 `keysecondary` 有内容是真会出现的（用户关掉了这个开关，
    /// 关键词还留着），所以必须单独存。
    #[serde(default)]
    pub selective: bool,
    /// 关键词按整词匹配（词边界），不是子串。中文没有词边界，这条对中文等于不生效。
    /// `null` 合法（ST 的 `matchWholeWords` 是 `boolean?`）：`null` = 跟全局。
    #[serde(default, deserialize_with = "de_null")]
    pub match_whole_words: bool,
    /// 粘性（D308）：命中之后再多带多少条历史仍然算激活。0 = 关。`null` 合法。
    #[serde(default, deserialize_with = "de_null")]
    pub sticky: usize,
    /// 冷却（D308）：最近这么多条里提到过就先不注入。0 = 关。
    ///
    /// 判据是"最近一次提到"，不是"上一次生效"——后一种要跨轮存状态，
    /// 而跨轮状态一旦存进库，就会和归档、压缩打架（窗口就是真相）。`null` 合法。
    #[serde(default, deserialize_with = "de_null")]
    pub cooldown: usize,
    /// 延迟（D308）：会话前这么多条里不激活。0 = 关。`null` 合法。
    #[serde(default, deserialize_with = "de_null")]
    pub delay: usize,

    // ---- 下面这些是 ST 有、本应用还没有对应机制的字段（D454 第 1 批）----
    //
    // 全部**保真**：读进来、存下来、原样导回去。行为接上之后直接生效，
    // 在那之前界面上标「本应用暂不支持」，但**不丢**。
    /// 触发概率（0–100）。配合 [`use_probability`]。**生效**（第 2 批接）。
    #[serde(default = "default_probability")]
    pub probability: u32,
    /// 概率开关关着时，`probability` 不参与判断。**生效**（第 2 批接）。
    #[serde(default)]
    pub use_probability: bool,
    /// 包含组：同组命中多个时只留一个。空串 = 不分组。**生效**（第 2 批接）。
    #[serde(default)]
    pub group: String,
    /// 组内按 `priority` 取最大的那个，而不是按权重随机。**生效**（第 2 批接）。
    #[serde(default)]
    pub group_override: bool,
    /// 组内权重（默认 100）。**生效**（第 2 批接）。
    #[serde(default = "default_weight")]
    pub group_weight: u32,
    /// 组内按命中关键词个数选优。`null` = 跟全局。**生效**（第 2 批接）。
    #[serde(default, deserialize_with = "de_null")]
    pub use_group_scoring: bool,
    /// 世界书预算耗尽时这一条仍然进。**生效**（第 2 批接）。
    #[serde(default)]
    pub ignore_budget: bool,
    /// 只对这些角色名生效。空 = 不限。**生效**（第 2 批接）。
    #[serde(default)]
    pub character_filter_names: Vec<String>,
    /// 只对这些角色标签生效。空 = 不限。**生效**（第 2 批接）。
    #[serde(default)]
    pub character_filter_tags: Vec<String>,
    /// 把上面两个反过来（除这些之外都生效）。**生效**（第 2 批接）。
    #[serde(default)]
    pub character_filter_exclude: bool,
    /// 具名出口的名字（`position == Outlet` 时用）。**生效**（第 2 批接）。
    #[serde(default)]
    pub outlet_name: String,
    /// 生成类型白名单（`normal` / `continue` / `impersonate` / `swipe` /
    /// `regenerate` / `quiet`）。空 = 全类型。**生效**。
    #[serde(default)]
    pub triggers: Vec<String>,

    // ---- 纯保真：本应用不会按它做（D456）----
    /// 向量匹配标记。**保真**：本应用没有 embedding 通道，读存导，不生效。
    #[serde(default)]
    pub vectorized: bool,
    /// STscript 自动化 id。**保真**：本应用没有脚本执行，读存导，不生效。
    #[serde(default)]
    pub automation_id: String,
    /// 不参与递归（`preventRecursion`）：这一条能被激活，但它的内容不去激活别人。
    /// **生效**（D492）。
    #[serde(default)]
    pub prevent_recursion: bool,
    /// 不被别的条目递归激活（`excludeRecursion`）：只有主关键词能唤它。
    /// **生效**（D492）。
    #[serde(default)]
    pub exclude_recursion: bool,
    /// 只在递归第 N 层及之后才被激活。0 = 不延迟。**生效**（D492）。
    #[serde(default)]
    pub delay_until_recursion: u32,
    /// 拿人设描述做匹配源。**保真**：本应用没有角色卡。
    #[serde(default)]
    pub match_persona_description: bool,
    /// 拿角色描述做匹配源。**保真**。
    #[serde(default)]
    pub match_character_description: bool,
    /// 拿角色性格做匹配源。**保真**。
    #[serde(default)]
    pub match_character_personality: bool,
    /// 拿角色的「深度提示」做匹配源。**保真**。
    #[serde(default)]
    pub match_character_depth_prompt: bool,
    /// 拿场景做匹配源。**保真**。
    #[serde(default)]
    pub match_scenario: bool,
    /// 拿创建者备注做匹配源。**保真**。
    #[serde(default)]
    pub match_creator_notes: bool,
    /// 「用第一个关键词自动填备注」的界面开关。**保真**（纯 UI 字段）。
    #[serde(default)]
    pub add_memo: bool,
    /// 认不出的字段（将来 ST 加的新参数）。按来源格式分桶，导出时合并回去。
    ///
    /// 为什么分桶：一份 ST 文件里带 `probability`，导出成 Kelivo 时不该把它塞进去——
    /// 那不是 Kelivo 的字段。分桶之后"从哪来、回哪去"，格式之间不串味。
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub ext: std::collections::BTreeMap<String, serde_json::Map<String, serde_json::Value>>,
}

/// `null` 当成 `Default::default()`：ST 的 `boolean?` / `number?` 字段大量是 `null`。
fn de_null<'de, D, T>(deserializer: D) -> Result<T, D::Error>
where
    D: serde::Deserializer<'de>,
    T: serde::Deserialize<'de> + Default,
{
    Ok(Option::<T>::deserialize(deserializer)?.unwrap_or_default())
}

fn default_true() -> bool {
    true
}

fn default_depth() -> usize {
    4
}

fn default_probability() -> u32 {
    100
}

fn default_weight() -> u32 {
    100
}

impl LorebookEntry {
    /// 一个空条目（测试与"新建"用）：位置与角色取默认值，关键词为空。
    pub fn blank() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            enabled: true,
            priority: 0,
            position: Position::AfterSystemPrompt,
            content: String::new(),
            inject_depth: default_depth(),
            role: InjectionRole::User,
            keywords: Vec::new(),
            use_regex: false,
            case_sensitive: false,
            scan_depth: None,
            constant_active: false,
            key_secondary: Vec::new(),
            selective_logic: SelectiveLogic::default(),
            selective: true,
            match_whole_words: false,
            sticky: 0,
            cooldown: 0,
            delay: 0,
            probability: default_probability(),
            use_probability: false,
            group: String::new(),
            group_override: false,
            group_weight: default_weight(),
            use_group_scoring: false,
            ignore_budget: false,
            character_filter_names: Vec::new(),
            character_filter_tags: Vec::new(),
            character_filter_exclude: false,
            outlet_name: String::new(),
            triggers: Vec::new(),
            vectorized: false,
            automation_id: String::new(),
            prevent_recursion: false,
            exclude_recursion: false,
            delay_until_recursion: 0,
            match_persona_description: false,
            match_character_description: false,
            match_character_personality: false,
            match_character_depth_prompt: false,
            match_scenario: false,
            match_creator_notes: false,
            add_memo: false,
            ext: std::collections::BTreeMap::new(),
        }
    }

    /// 实际用的扫描深度：条目自己填了就用它，没填（`null`）用顶层。
    pub fn effective_scan_depth(&self, global: usize) -> usize {
        self.scan_depth.unwrap_or(global)
    }

    /// 这条条目该不该注入。`history` 按时间顺序（最后一条是最近的）。
    ///
    /// `global_scan_depth` 是顶层 `scanDepth`：条目自己没填（`null`）时用它。
    ///
    /// 两步（D307）：主关键词先命中，再由次级关键词和 [SelectiveLogic] 决定算不算激活。
    /// `key_secondary` 为空、或者 `selective` 关着时第二步不参与。
    pub fn is_active(&self, history: &[HistoryLine<'_>], global_scan_depth: usize) -> bool {
        self.is_active_with(history, global_scan_depth, "")
    }

    /// 递归层用的那一版（D492）：`extra` 是上一层激活的条目内容拼成的一段文本。
    ///
    /// **只有"命中"这一步看 `extra`**。`delay`（会话长度）与 `cooldown`（从末尾数第几条）
    /// 仍然只看 `history`——那两个数说的是"会话进展到哪儿"，不是"匹配到了什么"。
    /// 把 `extra` 拼进 `history` 会让它们一起变，而那是两件事。
    ///
    /// 只有 `extra` 命中时**不看次级关键词**：次级那一关问的是"同一个扫描窗口里
    /// 还有没有别的词"，而递归源不是窗口里的一行。
    pub fn is_active_with(
        &self,
        history: &[HistoryLine<'_>],
        global_scan_depth: usize,
        extra: &str,
    ) -> bool {
        if !self.enabled {
            return false;
        }
        // 延迟（D308）：会话还太短，这一条先不进来。
        if self.delay > 0 && history.len() < self.delay {
            return false;
        }
        if self.constant_active || self.keywords.is_empty() {
            return self.constant_active;
        }
        let scan = self.effective_scan_depth(global_scan_depth);
        // 粘性把扫描范围往后多伸 sticky 条：更早提过、这几条里还该带着它。
        let reach = scan.saturating_add(self.sticky);
        let window = scan_window(history, reach);
        let nearest = window.iter().rev().position(|line| self.matches(line.text));
        // 递归源命中：它不占"最近提到过"那个位置，所以也不进冷却判断。
        let extra_hit = !extra.is_empty() && self.matches(extra);
        let Some(nearest) = nearest else {
            return extra_hit;
        };
        if nearest >= reach {
            return false;
        }
        // 冷却：刚刚提到过，先别注入（`nearest` 是从末尾数第几条，0 = 最近那一条）。
        if self.cooldown > 0 && nearest < self.cooldown {
            return false;
        }
        // 次级关键词只在**正常扫描窗口**里判：粘性带进来的旧命中不该再被次级拦一次。
        let normal = scan_window(history, scan);
        if normal.iter().any(|line| self.matches(line.text)) {
            return self.secondary_allows(normal);
        }
        true
    }

    /// 次级关键词这一关。
    ///
    /// 三个短路条件，任一成立就放行：`selective` 关着、`key_secondary` 为空、
    /// 或者次级关键词全空。前两条各自都有来处：
    ///
    /// - `selective: false` 是 ST 的开关（用户关掉了次级过滤，但关键词还留着）；
    /// - `key_secondary` 为空是老数据的行为。
    fn secondary_allows(&self, window: &[HistoryLine<'_>]) -> bool {
        if !self.selective || self.key_secondary.is_empty() {
            return true;
        }
        let hit = |keyword: &str| {
            window
                .iter()
                .any(|line| self.matches_pattern(keyword, line.text))
        };
        match self.selective_logic {
            SelectiveLogic::AndAny => self.key_secondary.iter().any(|keyword| hit(keyword)),
            SelectiveLogic::AndAll => self.key_secondary.iter().all(|keyword| hit(keyword)),
            SelectiveLogic::NotAny => !self.key_secondary.iter().any(|keyword| hit(keyword)),
            SelectiveLogic::NotAll => !self.key_secondary.iter().all(|keyword| hit(keyword)),
        }
    }

    /// 命中了哪个关键词（便于 UI 与日志解释"为什么它进来了"）。
    pub fn matched_keyword(
        &self,
        history: &[HistoryLine<'_>],
        global_scan_depth: usize,
    ) -> Option<String> {
        if !self.enabled || self.constant_active {
            return None;
        }
        let window = scan_window(history, self.effective_scan_depth(global_scan_depth));
        for keyword in &self.keywords {
            for line in window {
                if self.matches_pattern(keyword, line.text) {
                    return Some(keyword.clone());
                }
            }
        }
        None
    }

    /// 命中了几个关键词（组内评分 `useGroupScoring` 用）。
    fn match_score(&self, window: &[HistoryLine<'_>]) -> usize {
        self.keywords
            .iter()
            .filter(|keyword| {
                window
                    .iter()
                    .any(|line| self.matches_pattern(keyword, line.text))
            })
            .count()
    }

    fn matches(&self, text: &str) -> bool {
        self.keywords
            .iter()
            .any(|keyword| self.matches_pattern(keyword, text))
    }

    fn matches_pattern(&self, keyword: &str, text: &str) -> bool {
        if self.use_regex {
            // 非法正则当成"不匹配"，不让一条写坏的正则把整本世界书带崩
            match RegexBuilder::new(keyword)
                .case_insensitive(!self.case_sensitive)
                .build()
            {
                Ok(regex) => regex.is_match(text),
                Err(_) => false,
            }
        } else if self.match_whole_words {
            // 整词匹配走词边界：`\b` 在汉字之间不成立，所以中文关键词配这一项等于匹配不到——
            // 与 ST 一致，界面上写清这一点，别让人以为"勾了更准"。
            let pattern = format!(r"\b{}\b", regex::escape(keyword));
            match RegexBuilder::new(&pattern)
                .case_insensitive(!self.case_sensitive)
                .build()
            {
                Ok(regex) => regex.is_match(text),
                Err(_) => false,
            }
        } else if self.case_sensitive {
            text.contains(keyword)
        } else {
            text.to_lowercase().contains(&keyword.to_lowercase())
        }
    }
}

/// 参与关键词扫描的一行历史。`text` 只要包含可读文本即可（正文 + 思考都行）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HistoryLine<'a> {
    pub role: Role,
    pub text: &'a str,
}

impl<'a> HistoryLine<'a> {
    pub fn new(role: Role, text: &'a str) -> Self {
        Self { role, text }
    }
}

fn scan_window<'a>(history: &'a [HistoryLine<'a>], scan_depth: usize) -> &'a [HistoryLine<'a>] {
    if scan_depth == 0 || scan_depth >= history.len() {
        return history;
    }
    &history[history.len() - scan_depth..]
}

/// 一册世界书。
///
/// # 为什么是 camelCase（D457）
///
/// 外部三种格式（Kelivo / RikkaHub / ST）的册级字段全是 camelCase（`scanDepth`、
/// `tokenBudget`、`recursiveScanning`）。这个结构体以前用 Rust 默认的 snake_case，
/// 于是同一个文件里**册级字段是 snake、条目字段是 camel**——写出去再读回来，
/// 册级那几项会被当成"不认识的字段"掉进 `ext`。
///
/// 老字段（`id` / `name` / `description` / `enabled` / `entries`）都是单词，
/// 改 `rename_all` 对它们没有任何影响，所以旧文件照读。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LorebookData {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    /// 副标题（Kelivo 那边叫 `note`，两个名字都收）。
    #[serde(default, alias = "note")]
    pub description: Option<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub entries: Vec<LorebookEntry>,

    // ---- ST 的册级设置（D454 第 1 批：全部保真，能生效的按批次接）----
    /// 这一册的默认扫描深度（ST 的顶层 `scanDepth`）。条目没填时用它。**生效**。
    #[serde(default = "default_depth")]
    pub scan_depth: usize,
    /// 这一册一共能占多少 token（ST 的 `tokenBudget`）。0 = 不限。**生效**（第 2 批接）。
    #[serde(default)]
    pub token_budget: u32,
    /// 条目内容命中别的关键词时再激活一轮（ST 的 `recursiveScanning`）。
    /// **生效**（D492）：已激活条目的内容成为下一层的匹配源，逐层扩散到
    /// 没有新条目或 [MAX_RECURSION_DEPTH] 层为止。
    #[serde(default)]
    pub recursive_scanning: bool,
    /// ST 的扩展容器。**原样保留**——ST 官方明确要求工具不得剥离、校验或修改它，
    /// 里面的未知键也必须留着（否则装了扩展的用户一导一存就丢配置）。
    #[serde(default, skip_serializing_if = "serde_json::Map::is_empty")]
    pub extensions: serde_json::Map<String, serde_json::Value>,
    /// 认不出的册级字段（按来源格式分桶）。
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub ext: std::collections::BTreeMap<String, serde_json::Map<String, serde_json::Value>>,
}

impl LorebookData {
    /// 一个空册（测试用）。
    pub fn blank() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            description: None,
            enabled: true,
            entries: Vec::new(),
            scan_depth: default_depth(),
            token_budget: 0,
            recursive_scanning: false,
            extensions: serde_json::Map::new(),
            ext: std::collections::BTreeMap::new(),
        }
    }
}

/// 一个世界书文件。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Lorebook {
    #[serde(default = "default_version")]
    pub version: u32,
    /// 固定为 `lorebook`，用来识别文件类型。
    #[serde(default = "default_kind", rename = "type")]
    pub kind: String,
    pub data: LorebookData,
}

fn default_version() -> u32 {
    1
}

fn default_kind() -> String {
    "lorebook".to_string()
}

impl Lorebook {
    pub fn from_json(text: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(text)
    }

    pub fn to_json_pretty(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string_pretty(self)
    }
}

/// 导入世界书时出的事（D278）：**点名到条**，不猜。
///
/// 为什么不用 `serde_json::Error`：它只说"第 12 行第 30 列"，用户手上是一份
/// 几百条的 JSON，那一行对他没有意义。这里说"第几条、哪个字段、填的是什么、能填什么"。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImportError {
    /// 哪一册（`第 2 册（主 AGENT）`）；空 = 单册文件或整个文件的问题。
    pub book: String,
    /// 第几条（1 起；0 = 整个文件的问题）。
    pub index: usize,
    pub entry: String,
    pub field: &'static str,
    pub value: String,
    pub message: String,
}

impl std::fmt::Display for ImportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if !self.book.is_empty() {
            write!(f, "{} · ", self.book)?;
        }
        if self.index == 0 {
            write!(f, "{}", self.message)
        } else {
            write!(
                f,
                "第 {} 条（{}）的 {} 是「{}」：{}",
                self.index, self.entry, self.field, self.value, self.message
            )
        }
    }
}

impl std::error::Error for ImportError {}

impl Lorebook {
    /// 导入一份世界书（D278）：**大小写不敏感**，认不出的值点名报错。
    ///
    /// 为什么要这一层：kelivo 导出的 `position` / `role` 是 `BEFORE_SYSTEM_PROMPT` 这种
    /// 大写蛇形，RikkaHub 是 `before_system_prompt` 小写。直接 `serde_json::from_str`
    /// 只认前者，后者会报一句"unknown variant"，用户看不出是哪一条。
    ///
    /// 只改这两个字段的**写法**，不猜语义：认不出的值一律报错，绝不默默落到默认值
    /// （`AFTER_SYSTEM_PROMPT` 是最常见的默认，猜错了等于把设定塞进错的地方）。
    pub fn import(text: &str) -> Result<Self, ImportError> {
        let mut root: serde_json::Value =
            serde_json::from_str(text).map_err(|error| ImportError {
                book: String::new(),
                index: 0,
                entry: String::new(),
                field: "文件",
                value: String::new(),
                message: format!("不是合法的 JSON：{error}"),
            })?;

        // 形状是 `{"version":1,"type":"lorebook","data":{"entries":[…]}}`。
        if let Some(entries) = root
            .get_mut("data")
            .and_then(|data| data.get_mut("entries"))
            .and_then(|value| value.as_array_mut())
        {
            normalize_entries(entries, "")?;
        }

        serde_json::from_value(root).map_err(|error| ImportError {
            book: String::new(),
            index: 0,
            entry: String::new(),
            field: "文件",
            value: String::new(),
            message: format!("结构不对：{error}"),
        })
    }
}

/// 把一份 `entries` 里的 `position` / `role` 统一成大写蛇形；认不出的点名报错。
///
/// `book` 是"哪一册"的标签（单册文件传空串）：多册之后同一个错误得说清是哪一册的，
/// 否则用户手上三册、几十条，只看到"第 3 条的 position 认不出"，还得自己翻。
fn normalize_entries(entries: &mut [serde_json::Value], book: &str) -> Result<(), ImportError> {
    for (index, entry) in entries.iter_mut().enumerate() {
        let name = entry
            .get("name")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .to_string();
        for (field, allowed) in [("position", POSITION_NAMES), ("role", ROLE_NAMES)] {
            let Some(raw) = entry.get(field).and_then(|v| v.as_str()) else {
                continue;
            };
            let upper = raw.trim().to_ascii_uppercase();
            if !allowed.contains(&upper.as_str()) {
                return Err(ImportError {
                    book: book.to_string(),
                    index: index + 1,
                    entry: name,
                    field,
                    value: raw.to_string(),
                    message: format!("认不出；只收 {}", allowed.join(" / ")),
                });
            }
            entry[field] = serde_json::Value::String(upper);
        }
    }
    Ok(())
}

/// 认得出的位置名。**必须与 [`Position`] 的变体一一对上**。
///
/// 这一张表漏一种，那一类条目在导入时就被整份拒绝（不是"跳过这一条"）——
/// D454 把位置从五种扩到十种时漏了这里，于是含 `AN_TOP` / `EXAMPLE_*` / `OUTLET`
/// 的文件全都导不进来。加变体的时候先看这张表。
const POSITION_NAMES: &[&str] = &[
    "BEFORE_SYSTEM_PROMPT",
    "AFTER_SYSTEM_PROMPT",
    "AN_TOP",
    "AN_BOTTOM",
    "TOP_OF_CHAT",
    "EXAMPLE_TOP",
    "EXAMPLE_BOTTOM",
    "AT_DEPTH",
    "BOTTOM_OF_CHAT",
    "OUTLET",
];

const ROLE_NAMES: &[&str] = &["SYSTEM", "USER", "ASSISTANT"];

/// 多册世界书（D281 第 1 批）：`{"version":2,"type":"lorebooks","books":[…]}`。
///
/// 为什么要多册：Kelivo 那边一册 = 一组设定（主 AGENT / 子 AGENT / 界面），
/// 界面上是一行一册、点开是条目。单册装不下这个形状，换一组设定就得整份重导。
///
/// 老的单册文件（`{"type":"lorebook","data":{…}}`）读进来当**一册**，不丢数据——
/// 上一版把整份 JSON 存在 `files/lorebook.json` 里，用户手上可能就那一份。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Library {
    #[serde(default = "default_library_version")]
    pub version: u32,
    /// 固定为 `lorebooks`（单册是 `lorebook`）。
    #[serde(default = "default_library_kind", rename = "type")]
    pub kind: String,
    #[serde(default)]
    pub books: Vec<LorebookData>,
}

fn default_library_version() -> u32 {
    2
}

fn default_library_kind() -> String {
    "lorebooks".to_string()
}

impl Library {
    /// 读一份文件：按**形状**认格式，不按后缀（D457）。
    ///
    /// 四种：我们的多册（`books`）、ST（顶层 `entries` 是对象）、
    /// Kelivo / RikkaHub 单册（`data.entries` 是数组）。
    pub fn import(text: &str) -> Result<Self, ImportError> {
        Self::import_with_notes(text).0
    }

    /// 与 [`Library::import`] 一样，但**顺带把"没照做的那些值"带出来**（D457）。
    ///
    /// 界面用它把「第 3 条的 position 是 8，已按系统提示后处理」摆到预览里。
    /// 只返回错误时那些信息就没了——用户会以为文件原样生效了。
    pub fn import_with_notes(text: &str) -> (Result<Self, ImportError>, format::ImportNotes) {
        let mut notes = format::ImportNotes::default();
        let result = Self::import_inner(text, &mut notes);
        (result, notes)
    }

    fn import_inner(text: &str, notes: &mut format::ImportNotes) -> Result<Self, ImportError> {
        let root: serde_json::Value = serde_json::from_str(text).map_err(|error| ImportError {
            book: String::new(),
            index: 0,
            entry: String::new(),
            field: "文件",
            value: String::new(),
            message: format!("不是合法的 JSON：{error}"),
        })?;

        let fail = |message: String| ImportError {
            book: String::new(),
            index: 0,
            entry: String::new(),
            field: "文件",
            value: String::new(),
            message,
        };

        match format::Format::detect(&root) {
            // ST：顶层 `entries` 是对象，一个文件一册。
            format::Format::SillyTavern => {
                let book = format::st_import(&root, notes).map_err(fail)?;
                Ok(Self::from_one(book))
            }
            // Kelivo / RikkaHub 单册。
            format::Format::Kelivo | format::Format::RikkaHub => {
                let detected = format::Format::detect(&root);
                let data = root.get("data").cloned().unwrap_or(root.clone());
                let book = format::kelivo_import(&data, detected, notes).map_err(fail)?;
                Ok(Self::from_one(book))
            }
            // 我们自己的多册：逐册读，**每册也走同一条**（老文件里位置可能写成小写）。
            format::Format::Library => {
                let books = root
                    .get("books")
                    .and_then(|value| value.as_array())
                    .cloned()
                    .unwrap_or_default();
                let mut out = Vec::with_capacity(books.len());
                for (index, book) in books.iter().enumerate() {
                    let mut parsed = format::kelivo_import(book, format::Format::Kelivo, notes)
                        .map_err(|error| {
                            let label = book
                                .get("name")
                                .and_then(|value| value.as_str())
                                .unwrap_or_default()
                                .to_string();
                            fail(format!(
                                "第 {} 册（{}）：{}",
                                index + 1,
                                if label.is_empty() {
                                    "未命名"
                                } else {
                                    &label
                                },
                                error
                            ))
                        })?;
                    if parsed.id.trim().is_empty() {
                        parsed.id = format!("b{}", index + 1);
                    }
                    out.push(parsed);
                }
                // 空的 `books: []` 不算错：那是"一个还没有册的库"，
                // 与"文件读不出来"是两件事。界面上会显示成空列表，那是真的。
                if out.is_empty() {
                    out.push({
                        let mut blank = LorebookData::blank();
                        blank.id = "b1".to_string();
                        blank.name = "导入的世界书".to_string();
                        blank
                    });
                }
                Ok(Self {
                    version: default_library_version(),
                    kind: default_library_kind(),
                    books: out,
                })
            }
        }
    }

    /// 单册包成一份一册的库；名字与 id 空着就补一个（界面上要有个能点的行）。
    pub fn from_one(mut data: LorebookData) -> Self {
        if data.name.trim().is_empty() {
            data.name = "导入的世界书".to_string();
        }
        if data.id.trim().is_empty() {
            data.id = "b1".to_string();
        }
        Self {
            version: default_library_version(),
            kind: default_library_kind(),
            books: vec![data],
        }
    }

    /// 合并**所有启用册**里的条目，交给 `plan`。
    ///
    /// 册级 `enabled=false` = 整册不参与（条目自己的开关仍由 `plan` 判）。
    /// 这一层只做合并，不改匹配行为。
    pub fn merged(&self) -> LorebookData {
        // 合并时给条目 id 加册前缀（D460）。
        //
        // 为什么必须做：不同册里出现同一个 id 是常态（ST 导入的册条目 id 是
        // `e{uid}`，两册都从 `e0` 开始；用户复制一册也会有同样的 id）。
        // 以前 id 只用来排序兜底，撞了没影响；现在它还是**概率掷骰与包含组的种子**，
        // 撞了就意味着两条不相干的条目被绑成同一次抽签。
        //
        // 判据：`merged()` 出来的 id 必须唯一。这条在 `merge_keeps_ids_unique` 里验。
        let entries = self
            .books
            .iter()
            .filter(|book| book.enabled)
            .flat_map(|book| {
                book.entries.iter().cloned().map(move |mut entry| {
                    if !book.id.is_empty() {
                        entry.id = format!("{}:{}", book.id, entry.id);
                    }
                    entry
                })
            })
            .collect();
        // 册级设置取**第一本启用的册**：多册合并之后"这一册的扫描深度"没有意义，
        // 但顶层总得有一个值。取第一本是确定的，不按"最大值"猜。
        let first = self.books.iter().find(|book| book.enabled);
        LorebookData {
            id: String::new(),
            name: String::new(),
            description: None,
            enabled: true,
            entries,
            scan_depth: first.map(|book| book.scan_depth).unwrap_or(4),
            token_budget: first.map(|book| book.token_budget).unwrap_or(0),
            recursive_scanning: first.is_some_and(|book| book.recursive_scanning),
            extensions: serde_json::Map::new(),
            ext: std::collections::BTreeMap::new(),
        }
    }

    pub fn to_json_pretty(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string_pretty(self)
    }
}

/// 一条待注入的内容。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Injection {
    pub position: Position,
    pub role: InjectionRole,
    pub content: String,
    /// `AtDepth` 时的深度（从末尾往前数）。
    pub depth: Option<usize>,
    /// 来自哪条条目（便于 UI 高亮与排查）。
    pub entry_id: String,
    pub entry_name: String,
    pub priority: i32,
}

/// 算一次要注入什么时，除了历史还需要知道的东西（D458）。
///
/// # 为什么要这一层而不是给 `plan` 加一串参数
///
/// 这几样里有一半是"这一轮才有的"（轮次种子、生成类型），另一半是"这个会话才有的"
/// （角色名、标签）。加参数的话调用点会从 2 个变成 8 个，而其中一半永远是默认值。
///
/// 更关键的是 [`turn_seed`](Self::turn_seed)：概率掷骰必须**每轮只掷一次**。
/// 上下文面板算"这次进几条"与真正发请求时必须得到同一个结果，
/// 否则面板说 3 条、请求里进了 4 条——那种差没人查得出来。
#[derive(Clone, Default)]
pub struct PlanContext<'a> {
    /// 这一轮的标识。**同一轮里必须传同一个值**（会话 id + 轮号的哈希即可）。
    pub turn_seed: u64,
    /// 角色名（`characterFilterNames` 用）。空 = 没有角色卡，那一条过滤不参与。
    pub character_names: &'a [String],
    /// 角色标签（`characterFilterTags` 用）。
    pub character_tags: &'a [String],
    /// 生成类型（`triggers` 用）：`normal` / `continue` / `retry` / `quiet`。
    /// `None` = 不按类型过滤。
    pub generation: Option<&'a str>,
    /// 这一册最多能占多少 token（`tokenBudget`）。0 = 不限。
    pub budget: usize,
    /// 一条内容大约多少 token。预算判断用它；`None` 时用字符数近似。
    pub estimate: Option<&'a dyn Fn(&str) -> usize>,
}

impl std::fmt::Debug for PlanContext<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // `estimate` 是闭包，没法 Debug：只写其余几项，够定位问题。
        f.debug_struct("PlanContext")
            .field("turn_seed", &self.turn_seed)
            .field("character_names", &self.character_names)
            .field("character_tags", &self.character_tags)
            .field("generation", &self.generation)
            .field("budget", &self.budget)
            .field("estimate", &self.estimate.map(|_| "<fn>"))
            .finish()
    }
}

// `estimate` 是 `Option<&dyn Fn>`，`derive(Default)` 会给它 `None`——正是要的。
// 但 derive 要求所有字段都 Default，`&[String]` 是，所以直接用 derive。

/// 一个能被注入的条目 + 它这一轮算出来的东西。
struct Candidate<'a> {
    entry: &'a LorebookEntry,
    /// 组内评分（`useGroupScoring` 用）。
    score: usize,
}

/// 递归扫描最多扩散几层。
///
/// ST 没有层数上限，靠"这一轮没有新条目进来"自然收敛。这里加一个上限是因为
/// 一本手写的世界书完全可能造出 A 提到 B、B 提到 A 的环——没有上限就是死循环，
/// 而那是**用户的数据**，不该让程序卡死。8 层已经远超正常用法（ST 的实际使用里
/// 两层就够）。
const MAX_RECURSION_DEPTH: usize = 8;

/// 算出要注入哪些内容、按什么顺序、放在哪。
///
/// 这是**不带上下文**的版本：概率按种子 0 掷（等于固定结果）、不按角色过滤、
/// 不看生成类型、不限预算。老调用点用它，行为与以前一致。
pub fn plan(book: &LorebookData, history: &[HistoryLine<'_>]) -> Vec<Injection> {
    plan_with(book, history, &PlanContext::default())
}

/// 带上下文的那一版。
///
/// # 顺序（与 ST 的求值顺序对齐）
///
/// 1. 筛掉：整册关着、工具定义条目、`Outlet`（它不自动注入）。
/// 2. 角色过滤（`characterFilter*`）。
/// 3. 生成类型过滤（`triggers`）。
/// 4. 关键词 / 常驻 / 粘性 / 冷却 / 延迟（[`LorebookEntry::is_active`]）。
/// 5. 概率掷骰（`probability` + `useProbability`）。
/// 6. 包含组：同组只留一个。
/// 7. 预算：按注入顺序累加，超了就丢（`ignoreBudget` 的除外）。
/// 8. 排序：位置 → 深度（深的先）→ priority → id。
pub fn plan_with(
    book: &LorebookData,
    history: &[HistoryLine<'_>],
    context: &PlanContext<'_>,
) -> Vec<Injection> {
    if !book.enabled {
        return Vec::new();
    }
    let global_scan = book.scan_depth;

    // 递归扫描（D492）：已激活条目的**内容**再当一次匹配源，逐层扩散。
    //
    // 三个字段各管一件事，缺一条就有一套用法走不通：
    // - `recursiveScanning`（册级）：整册开不开这件事。关着时下面三个字段全部不参与。
    // - `preventRecursion`（条目级）：**这一条不进递归源**——它命中了，但它的内容
    //   不去激活别人。用在"提示类"条目上，避免一句说明把一串设定全拉进来。
    // - `excludeRecursion`（条目级）：**这一条不能被递归激活**——只有主关键词能唤它。
    // - `delayUntilRecursion = N`：这一条只在第 N 层及之后才被递归激活。
    //   0 = 不延迟（任何层都行）。用在"顺着关系链才该出现"的条目上。
    //
    // 顺序要紧：先算第 0 层（主关键词），再拿这一层激活的内容去扫第 1 层。
    // 同一层里新进来的条目**不**参与本层的扫描——否则同层内的先后就取决于
    // 遍历顺序，同一份数据两次算出来的结果会不一样。
    let recursive = book.recursive_scanning;
    // 递归源：**只放上一层激活的内容**，不混进 `history`。
    // 混进去会让 `delay`（会话长度）与 `cooldown`（从末尾数第几条）跟着变，
    // 而那两个数说的是"会话进展到哪儿"。
    let mut extra = String::new();
    let mut taken: BTreeSet<&str> = BTreeSet::new();
    let mut picked: Vec<&LorebookEntry> = Vec::new();
    let mut depth = 0usize;
    loop {
        let mut added: Vec<&LorebookEntry> = Vec::new();
        for entry in book.entries.iter() {
            if taken.contains(entry.id.as_str()) {
                continue;
            }
            // `tool_call_` 那几条管的是请求体里的工具定义（0.17f），不是给人看的设定：
            // 它们既不进上下文，也不该因为关键词命中而变成一条空消息。
            if entry.name.trim().starts_with(crate::tooldefs::PREFIX) {
                continue;
            }
            // `Outlet` 不自动注入：它的内容只在 `{{outlet::名字}}` 展开时出现。
            if !entry.position.auto_injects() {
                continue;
            }
            if !character_allows(entry, context) || !trigger_allows(entry, context) {
                continue;
            }
            // 递归层（`depth > 0`）的额外两道门。第 0 层是主关键词，不受它们影响——
            // 那两个字段说的是"递归"这件事，不是"这条条目能不能出现"。
            if depth > 0 {
                if entry.exclude_recursion {
                    continue;
                }
                if entry.delay_until_recursion as usize > depth {
                    continue;
                }
            }
            // 递归层里，`preventRecursion` 的条目仍然能被激活，只是不进下一层的源。
            if !entry.is_active_with(history, global_scan, &extra) {
                continue;
            }
            if !roll_passes(entry, context.turn_seed) {
                continue;
            }
            added.push(entry);
        }
        if added.is_empty() {
            break;
        }
        for entry in &added {
            taken.insert(entry.id.as_str());
            picked.push(entry);
        }
        // 没有下一层可扫：册级关着、或者到上限、或者这一层全是 `preventRecursion`。
        if !recursive || depth + 1 >= MAX_RECURSION_DEPTH {
            break;
        }
        let fresh: Vec<&str> = added
            .iter()
            .filter(|entry| !entry.prevent_recursion)
            .map(|entry| entry.content.as_str())
            .collect();
        if fresh.is_empty() {
            break;
        }
        // 新源 = **只有这一层新进来的内容**，不是全部已激活的：
        // 把全部拼进去会让"第 3 层才该出现"的条目在第 2 层就看见第 3 层的字。
        extra = fresh.join("\n");
        depth += 1;
    }

    let mut candidates: Vec<Candidate<'_>> = picked
        .into_iter()
        .map(|entry| Candidate {
            entry,
            score: match entry.use_group_scoring {
                true => entry.match_score(scan_window(
                    history,
                    entry.effective_scan_depth(global_scan),
                )),
                false => 0,
            },
        })
        .collect();

    // 包含组（D458）：同组命中多个时只留一个。空组名 = 不参与分组。
    if candidates.iter().any(|item| !item.entry.group.is_empty()) {
        candidates = resolve_groups(candidates, context.turn_seed);
    }

    candidates.sort_by(|a, b| {
        a.entry
            .position
            .order()
            .cmp(&b.entry.position.order())
            .then_with(|| a.entry.priority.cmp(&b.entry.priority))
            .then_with(|| a.entry.id.cmp(&b.entry.id))
    });

    let mut out: Vec<Injection> = Vec::with_capacity(candidates.len());
    let mut used = 0usize;
    for item in candidates {
        let entry = item.entry;
        // 预算（D458）：`ignoreBudget` 的不算、也不受它限制。
        if context.budget > 0 && !entry.ignore_budget {
            let cost = match context.estimate {
                Some(estimate) => estimate(&entry.content),
                None => entry.content.chars().count() / 2,
            };
            if used + cost > context.budget {
                continue;
            }
            used += cost;
        }
        out.push(Injection {
            position: entry.position,
            role: entry.role,
            content: entry.content.clone(),
            depth: match entry.position {
                Position::AtDepth => Some(entry.inject_depth),
                _ => None,
            },
            entry_id: entry.id.clone(),
            entry_name: entry.name.clone(),
            priority: entry.priority,
        });
    }

    // AtDepth 之间：深度大的先注入（离末尾更远 = 更靠前），保证最终顺序稳定
    out.sort_by(|a, b| {
        a.position
            .order()
            .cmp(&b.position.order())
            .then_with(|| b.depth.unwrap_or(0).cmp(&a.depth.unwrap_or(0)))
            .then_with(|| a.priority.cmp(&b.priority))
            .then_with(|| a.entry_id.cmp(&b.entry_id))
    });
    out
}

/// 角色过滤（`characterFilterNames` / `characterFilterTags` / `characterFilterExclude`）。
///
/// 判据：名单与标签**都空**时这一关不参与——绝大多数世界书没有角色过滤，
/// 而"空名单"在 ST 里的意思正是"不限"。
fn character_allows(entry: &LorebookEntry, context: &PlanContext<'_>) -> bool {
    if entry.character_filter_names.is_empty() && entry.character_filter_tags.is_empty() {
        return true;
    }
    let name_hit = !entry.character_filter_names.is_empty()
        && context
            .character_names
            .iter()
            .any(|name| entry.character_filter_names.iter().any(|want| want == name));
    let tag_hit = !entry.character_filter_tags.is_empty()
        && context
            .character_tags
            .iter()
            .any(|tag| entry.character_filter_tags.iter().any(|want| want == tag));
    let hit = name_hit || tag_hit;
    if entry.character_filter_exclude {
        !hit
    } else {
        hit
    }
}

/// 生成类型过滤（`triggers`）。空 = 全类型。
fn trigger_allows(entry: &LorebookEntry, context: &PlanContext<'_>) -> bool {
    if entry.triggers.is_empty() {
        return true;
    }
    let Some(generation) = context.generation else {
        return true;
    };
    entry.triggers.iter().any(|want| want == generation)
}

/// 概率掷骰（`probability` + `useProbability`）。
///
/// **确定性**：种子来自 `turn_seed` + 条目 id。同一轮里算多少次都是同一个结果，
/// 所以面板与请求不会各说各话；下一轮种子变了，该中的才中。
fn roll_passes(entry: &LorebookEntry, seed: u64) -> bool {
    if !entry.use_probability || entry.probability >= 100 {
        return true;
    }
    if entry.probability == 0 {
        return false;
    }
    // FNV-1a：短、无依赖、分布够用。不需要密码学性质。
    let mut hash = 0xcbf2_9ce4_8422_2325u64 ^ seed;
    for byte in entry.id.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100_0000_01b3);
    }
    (hash % 100) < u64::from(entry.probability)
}

/// 包含组：同一组里只留一个。
///
/// 选谁：
/// - `groupOverride` 开着 → `priority` 最大的那个（与 ST 的「优先包含」一致）。
/// - 否则按 `groupWeight` 加权随机——同样用确定性种子，不真的随机。
///
/// `useGroupScoring` 是**先筛后选**：组里先只留命中关键词最多的那些，再在剩下的里选。
fn resolve_groups<'a>(candidates: Vec<Candidate<'a>>, seed: u64) -> Vec<Candidate<'a>> {
    let mut by_group: std::collections::BTreeMap<&str, Vec<Candidate<'a>>> =
        std::collections::BTreeMap::new();
    let mut loose: Vec<Candidate<'a>> = Vec::new();
    for item in candidates {
        if item.entry.group.is_empty() {
            loose.push(item);
        } else {
            by_group
                .entry(item.entry.group.as_str())
                .or_default()
                .push(item);
        }
    }
    for (group, mut items) in by_group {
        // 评分那一层：只留命中最多的。
        if items.iter().any(|item| item.entry.use_group_scoring) {
            let best = items.iter().map(|item| item.score).max().unwrap_or(0);
            items.retain(|item| !item.entry.use_group_scoring || item.score == best);
        }
        let chosen = if items.iter().any(|item| item.entry.group_override) {
            // 有 override 的只在它们之间比 priority，其余照常参与。
            items.sort_by(|a, b| {
                let rank = |item: &Candidate<'_>| {
                    if item.entry.group_override {
                        item.entry.priority
                    } else {
                        i32::MIN
                    }
                };
                rank(b)
                    .cmp(&rank(a))
                    .then_with(|| a.entry.id.cmp(&b.entry.id))
            });
            0
        } else {
            let total: u64 = items
                .iter()
                .map(|item| u64::from(item.entry.group_weight))
                .sum();
            if total == 0 {
                0
            } else {
                let mut hash = 0xcbf2_9ce4_8422_2325u64 ^ seed;
                for byte in group.as_bytes() {
                    hash ^= u64::from(*byte);
                    hash = hash.wrapping_mul(0x100_0000_01b3);
                }
                let mut pick = hash % total;
                let mut index = 0;
                for (slot, item) in items.iter().enumerate() {
                    let weight = u64::from(item.entry.group_weight);
                    if pick < weight {
                        index = slot;
                        break;
                    }
                    pick -= weight;
                }
                index
            }
        };
        loose.push(items.swap_remove(chosen));
    }
    loose
}

/// 具名出口（`position == Outlet`）的内容，按名字分组。
///
/// `{{outlet::名字}}` 展开时用。同名的几条按 `priority` 升序拼起来，用换行分隔
/// ——与 ST 一致（它按 Insertion Order 排）。
pub fn outlets(book: &LorebookData, history: &[HistoryLine<'_>]) -> Vec<(String, String)> {
    let mut by_name: std::collections::BTreeMap<String, Vec<&LorebookEntry>> =
        std::collections::BTreeMap::new();
    for entry in &book.entries {
        if entry.position != Position::Outlet || entry.outlet_name.is_empty() {
            continue;
        }
        if !entry.is_active(history, book.scan_depth) {
            continue;
        }
        by_name
            .entry(entry.outlet_name.clone())
            .or_default()
            .push(entry);
    }
    by_name
        .into_iter()
        .map(|(name, mut rows)| {
            rows.sort_by(|a, b| a.priority.cmp(&b.priority).then_with(|| a.id.cmp(&b.id)));
            let text = rows
                .iter()
                .map(|entry| entry.content.as_str())
                .collect::<Vec<_>>()
                .join("\n");
            (name, text)
        })
        .collect()
}

/// 激活统计，给 UI 显示"这本世界书这次生效了几条"。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ActivationSummary {
    pub total: usize,
    pub active: usize,
    pub constant: usize,
    pub by_keyword: usize,
}

impl ActivationSummary {
    pub fn explain(&self) -> String {
        format!(
            "共 {} 条，本次生效 {} 条（常驻 {}、关键词命中 {}）",
            self.total, self.active, self.constant, self.by_keyword
        )
    }
}

pub fn summarize(book: &LorebookData, history: &[HistoryLine<'_>]) -> ActivationSummary {
    let mut summary = ActivationSummary {
        total: book.entries.len(),
        ..ActivationSummary::default()
    };
    if !book.enabled {
        return summary;
    }
    for entry in &book.entries {
        if !entry.is_active(history, book.scan_depth) {
            continue;
        }
        summary.active += 1;
        if entry.constant_active {
            summary.constant += 1;
        } else {
            summary.by_keyword += 1;
        }
    }
    summary
}

/// 一本世界书里的全部关键词（去重），给 UI 做"哪些词会触发"的提示。
pub fn keyword_index(book: &LorebookData) -> Vec<String> {
    let mut set = BTreeSet::new();
    for entry in &book.entries {
        for keyword in &entry.keywords {
            set.insert(keyword.clone());
        }
    }
    set.into_iter().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = include_str!("../../../data/lorebook.example.json");

    /// 默认扫描深度下的 `is_active`。测试里 99% 只关心"中没中"，不关心深度。
    fn active(entry: &LorebookEntry, history: &[HistoryLine<'_>]) -> bool {
        entry.is_active(history, 4)
    }

    /// 测试用的条目：从 `blank()` 起手，只改关心的那几项。
    ///
    /// 不从结构体字面量起手：字段一多（ST 那 42 个），每个测试都要写全，
    /// 而加一个新字段就要改十几处——那些改动全是噪音。
    fn entry(id: &str, position: Position, constant: bool, keywords: &[&str]) -> LorebookEntry {
        let mut entry = LorebookEntry::blank();
        entry.id = id.to_string();
        entry.name = id.to_string();
        entry.position = position;
        entry.content = format!("内容-{id}");
        entry.keywords = keywords.iter().map(|k| k.to_string()).collect();
        entry.constant_active = constant;
        entry
    }

    fn book(entries: Vec<LorebookEntry>) -> LorebookData {
        let mut book = LorebookData::blank();
        book.id = "b1".into();
        book.name = "测试".into();
        book.entries = entries;
        book
    }

    #[test]
    fn parses_the_kelivo_sample() {
        let lore = Lorebook::from_json(SAMPLE).expect("用户的示例文件必须能直接读");
        assert_eq!(lore.kind, "lorebook");
        assert_eq!(lore.version, 1);
        assert_eq!(lore.data.entries.len(), 5);

        let positions: Vec<Position> = lore.data.entries.iter().map(|e| e.position).collect();
        for expected in [
            Position::AfterSystemPrompt,
            Position::BeforeSystemPrompt,
            Position::TopOfChat,
            Position::BottomOfChat,
            Position::AtDepth,
        ] {
            assert!(positions.contains(&expected), "缺少位置 {expected:?}");
        }

        // 空名字的条目也要能读进来（示例里就有）
        assert!(lore.data.entries.iter().any(|e| e.name.is_empty()));
        // 正则与大小写开关都读对了
        let regex_entry = lore
            .data
            .entries
            .iter()
            .find(|e| e.use_regex)
            .expect("示例里有正则条目");
        assert!(regex_entry.case_sensitive);
        assert_eq!(regex_entry.inject_depth, 4);
    }

    #[test]
    fn roundtrips_through_json() {
        let lore = Lorebook::from_json(SAMPLE).unwrap();
        let text = lore.to_json_pretty().unwrap();
        let again = Lorebook::from_json(&text).unwrap();
        assert_eq!(lore, again);
        // 字段名必须保持 kelivo 那套 camelCase / 大写枚举
        assert!(text.contains("\"injectDepth\""));
        assert!(text.contains("\"useRegex\""));
        assert!(text.contains("\"constantActive\""));
        assert!(text.contains("\"AFTER_SYSTEM_PROMPT\""));
    }

    #[test]
    fn constant_entries_always_fire() {
        let book = book(vec![entry("e1", Position::AfterSystemPrompt, true, &[])]);
        let plan = plan(&book, &[HistoryLine::new(Role::User, "随便说点什么")]);
        assert_eq!(plan.len(), 1);
        assert_eq!(plan[0].content, "内容-e1");
    }

    #[test]
    fn keyword_matching_respects_case_and_regex() {
        let mut sensitive = entry("e1", Position::TopOfChat, false, &["Dragon"]);
        sensitive.case_sensitive = true;
        assert!(active(
            &sensitive,
            &[HistoryLine::new(Role::User, "a Dragon here")]
        ));
        assert!(!active(
            &sensitive,
            &[HistoryLine::new(Role::User, "a dragon here")]
        ));

        let insensitive = entry("e2", Position::TopOfChat, false, &["Dragon"]);
        assert!(active(
            &insensitive,
            &[HistoryLine::new(Role::User, "a dragon here")]
        ));

        let mut regex = entry("e3", Position::TopOfChat, false, &["龙.*卷轴"]);
        regex.use_regex = true;
        assert!(active(
            &regex,
            &[HistoryLine::new(Role::User, "古龙遗失的卷轴")]
        ));
        assert!(!active(&regex, &[HistoryLine::new(Role::User, "卷轴与龙")]));
    }

    #[test]
    fn broken_regex_does_not_take_down_the_book() {
        let mut bad = entry("e1", Position::AfterSystemPrompt, false, &["([unclosed"]);
        bad.use_regex = true;
        let book = book(vec![
            bad,
            entry("e2", Position::AfterSystemPrompt, true, &[]),
        ]);
        let plan = plan(&book, &[HistoryLine::new(Role::User, "([unclosed")]);
        assert_eq!(plan.len(), 1, "坏正则只该让它自己不生效");
        assert_eq!(plan[0].entry_id, "e2");
    }

    #[test]
    fn scan_depth_limits_the_window() {
        let mut entry = entry("e1", Position::TopOfChat, false, &["旧事"]);
        entry.scan_depth = Some(1);
        let history = [
            HistoryLine::new(Role::User, "很久以前的旧事"),
            HistoryLine::new(Role::Assistant, "最近这条完全无关"),
        ];
        assert!(!active(&entry, &history), "只扫最后 1 条，扫不到旧事");

        entry.scan_depth = Some(2);
        assert!(active(&entry, &history));
    }

    // ---- 递归扫描（D492）----

    /// 一条只在命中时出现的条目，内容里带一个词，用来串下一层。
    fn chained(id: &str, keyword: &str, content: &str) -> LorebookEntry {
        let mut entry = entry(id, Position::TopOfChat, false, &[keyword]);
        entry.content = content.to_string();
        entry
    }

    fn recursive_book(entries: Vec<LorebookEntry>) -> LorebookData {
        let mut book = book(entries);
        book.recursive_scanning = true;
        book
    }

    /// 册级关着时，三个条目级字段全部不参与：只按主关键词激活。
    #[test]
    fn recursion_off_ignores_the_three_entry_flags() {
        let mut second = chained("e2", "提到甲", "内容-乙");
        second.delay_until_recursion = 1;
        let book = book(vec![chained("e1", "关键词", "内容-甲"), second]);
        assert!(!book.recursive_scanning);
        // 甲命中 → 内容里有"提到甲"，但册级没开，乙不该进来。
        let plan = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        assert_eq!(plan.len(), 1);
        assert_eq!(plan[0].content, "内容-甲");
    }

    /// 开了之后：甲的内容成为匹配源，乙因此被激活。
    #[test]
    fn recursion_pulls_in_the_next_link() {
        let book = recursive_book(vec![
            chained("e1", "关键词", "内容-甲，里面提到甲"),
            chained("e2", "提到甲", "内容-乙"),
        ]);
        let plan = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        let contents: Vec<&str> = plan.iter().map(|row| row.content.as_str()).collect();
        assert!(contents.contains(&"内容-甲，里面提到甲"), "第一层要进来");
        assert!(contents.contains(&"内容-乙"), "第二层要跟着进来");
    }

    /// `preventRecursion`：这一条能被激活，但它的内容不去激活别人。
    #[test]
    fn prevent_recursion_stops_the_chain() {
        let mut first = chained("e1", "关键词", "内容-甲，里面提到甲");
        first.prevent_recursion = true;
        let book = recursive_book(vec![first, chained("e2", "提到甲", "内容-乙")]);
        let plan = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        assert_eq!(plan.len(), 1, "甲进来，但乙不该被它的内容拉进来");
        assert_eq!(plan[0].content, "内容-甲，里面提到甲");
    }

    /// `excludeRecursion`：只有主关键词能唤它，递归源唤不动。
    #[test]
    fn exclude_recursion_only_answers_the_primary_keyword() {
        let mut second = chained("e2", "提到甲", "内容-乙");
        second.exclude_recursion = true;
        let book = recursive_book(vec![chained("e1", "关键词", "内容-甲，里面提到甲"), second]);

        // 递归源里有"提到甲"，但乙被排除在递归之外。
        let only_primary = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        assert_eq!(only_primary.len(), 1);

        // 主关键词里直接出现"提到甲"，乙就进来了。
        let with_primary_hit = plan(&book, &[HistoryLine::new(Role::User, "关键词 提到甲")]);
        assert_eq!(with_primary_hit.len(), 2);
    }

    /// `delayUntilRecursion = N`：第 N 层及之后才被递归激活。
    #[test]
    fn delay_until_recursion_waits_for_its_depth() {
        // 链条：关键词 → 甲（提到甲）→ 乙（提到乙）→ 丙
        let build = |delay: u32| {
            let mut third = chained("e3", "提到乙", "内容-丙");
            third.delay_until_recursion = delay;
            recursive_book(vec![
                chained("e1", "关键词", "内容-甲，里面提到甲"),
                chained("e2", "提到甲", "内容-乙，里面提到乙"),
                third,
            ])
        };
        let history = [HistoryLine::new(Role::User, "关键词")];

        // 不延迟：丙在第 2 层就被拉进来。
        assert_eq!(plan(&build(0), &history).len(), 3);
        // 等第 2 层：丙在第 2 层，还是进得来。
        assert_eq!(plan(&build(2), &history).len(), 3);
        // 等第 3 层：链条只到第 2 层就断了，丙进不来。
        assert_eq!(plan(&build(3), &history).len(), 2);
    }

    /// 互相提到的两条不能把程序卡死，也不能重复注入。
    #[test]
    fn a_cycle_converges_without_duplicates() {
        let book = recursive_book(vec![
            chained("e1", "关键词", "内容-甲，里面提到乙"),
            chained("e2", "提到乙", "内容-乙，里面提到甲"),
            chained("e3", "提到甲", "内容-丙，里面提到关键词"),
        ]);
        let plan = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        assert_eq!(plan.len(), 3, "三条各进来一次，不会因为环而重复");
        let mut ids: Vec<&str> = plan.iter().map(|row| row.entry_id.as_str()).collect();
        ids.sort_unstable();
        assert_eq!(ids, vec!["e1", "e2", "e3"]);
    }

    /// 递归源不改变 `delay` / `cooldown` 的判据：它们只看会话历史。
    ///
    /// 这条是这一批最容易做错的地方——把递归内容拼进 `history` 会让会话"变长"，
    /// 于是 `delay` 提前满足、`cooldown` 的"从末尾数第几条"也整体偏移。
    #[test]
    fn recursion_does_not_disturb_delay_or_cooldown() {
        // 乙要会话满 4 条才出现，而历史只有 1 条：递归源再长也不该让它进来。
        let mut second = chained("e2", "提到甲", "内容-乙");
        second.delay = 4;
        let book = recursive_book(vec![chained("e1", "关键词", "内容-甲，里面提到甲"), second]);
        let delayed = plan(&book, &[HistoryLine::new(Role::User, "关键词")]);
        assert_eq!(delayed.len(), 1, "历史只有 1 条，delay=4 的条目不该进");

        // 冷却：乙最近刚被提到过（第 0 条），先不注入。
        let mut third = chained("e3", "提到甲", "内容-丙");
        third.cooldown = 1;
        let book = recursive_book(vec![chained("e1", "关键词", "内容-甲，里面提到甲"), third]);
        let cooled = plan(
            &book,
            &[
                HistoryLine::new(Role::User, "提到甲"),
                HistoryLine::new(Role::User, "关键词"),
            ],
        );
        // 丙的冷却只看历史：最后一条是"关键词"，不是"提到甲"，所以不冷却，能进。
        assert!(cooled.iter().any(|row| row.entry_id == "e3"));
    }

    #[test]
    fn disabled_entries_and_disabled_book_never_inject() {
        let mut off = entry("e1", Position::TopOfChat, true, &[]);
        off.enabled = false;
        let mut book = book(vec![
            off,
            entry("e2", Position::TopOfChat, false, &["关键词"]),
        ]);
        let history = [HistoryLine::new(Role::User, "关键词")];
        assert_eq!(plan(&book, &history).len(), 1);

        book.enabled = false;
        assert!(plan(&book, &history).is_empty(), "整本关掉就不该有任何注入");
    }

    #[test]
    fn plan_order_is_positional_then_priority() {
        let book = book(vec![
            entry("bottom", Position::BottomOfChat, true, &[]),
            entry("before", Position::BeforeSystemPrompt, true, &[]),
            entry("top", Position::TopOfChat, true, &[]),
            entry("after", Position::AfterSystemPrompt, true, &[]),
        ]);
        let plan = plan(&book, &[]);
        let order: Vec<&str> = plan.iter().map(|i| i.entry_id.as_str()).collect();
        assert_eq!(order, vec!["before", "after", "top", "bottom"]);
    }

    #[test]
    fn at_depth_orders_deeper_first() {
        let mut shallow = entry("shallow", Position::AtDepth, true, &[]);
        shallow.inject_depth = 1;
        let mut deep = entry("deep", Position::AtDepth, true, &[]);
        deep.inject_depth = 6;
        let book = book(vec![shallow, deep]);

        let plan = plan(&book, &[]);
        let order: Vec<&str> = plan.iter().map(|i| i.entry_id.as_str()).collect();
        assert_eq!(order, vec!["deep", "shallow"], "更靠前的深度先注入");
        assert_eq!(plan[0].depth, Some(6));
    }

    #[test]
    fn priority_breaks_ties_within_a_position() {
        let mut second = entry("b", Position::AfterSystemPrompt, true, &[]);
        second.priority = 5;
        let mut first = entry("a", Position::AfterSystemPrompt, true, &[]);
        first.priority = 1;
        let plan = plan(&book(vec![second, first]), &[]);
        let order: Vec<&str> = plan.iter().map(|i| i.entry_id.as_str()).collect();
        assert_eq!(order, vec!["a", "b"]);
    }

    #[test]
    fn summary_counts_active_entries() {
        let book = book(vec![
            entry("const", Position::AfterSystemPrompt, true, &[]),
            entry("kw", Position::TopOfChat, false, &["龙"]),
            entry("miss", Position::TopOfChat, false, &["凤凰"]),
        ]);
        let summary = summarize(&book, &[HistoryLine::new(Role::User, "我见到一条龙")]);
        assert_eq!(summary.total, 3);
        assert_eq!(summary.active, 2);
        assert_eq!(summary.constant, 1);
        assert_eq!(summary.by_keyword, 1);
        assert!(summary.explain().contains("本次生效 2 条"));
    }

    #[test]
    fn matched_keyword_explains_why_it_fired() {
        let entry = entry("e1", Position::TopOfChat, false, &["凤凰", "龙"]);
        let history = [HistoryLine::new(Role::User, "我见到一条龙")];
        assert_eq!(entry.matched_keyword(&history, 4).as_deref(), Some("龙"));
        assert!(entry
            .matched_keyword(&[HistoryLine::new(Role::User, "无关")], 4)
            .is_none());
    }

    #[test]
    fn keyword_index_is_deduped_and_sorted() {
        let book = book(vec![
            entry("a", Position::TopOfChat, false, &["b", "a"]),
            entry("b", Position::TopOfChat, false, &["a"]),
        ]);
        assert_eq!(keyword_index(&book), vec!["a", "b"]);
    }
}

#[cfg(test)]
mod import_tests {
    use super::*;

    fn book(position: &str, role: &str) -> String {
        format!(
            r#"{{"version":1,"type":"lorebook","data":{{"enabled":true,"entries":[{{"id":"e1","name":"猫娘设定","position":"{position}","role":"{role}","content":"她是猫"}}]}}}}"#
        )
    }

    /// 两种写法都收：kelivo 是大写蛇形，RikkaHub 是小写。
    #[test]
    fn both_spellings_import() {
        for (position, role) in [
            ("AFTER_SYSTEM_PROMPT", "SYSTEM"),
            ("after_system_prompt", "system"),
        ] {
            let book = Lorebook::import(&book(position, role)).expect("两种写法都该过");
            assert_eq!(book.data.entries.len(), 1);
            assert_eq!(book.data.entries[0].position, Position::AfterSystemPrompt);
            assert_eq!(book.data.entries[0].role, InjectionRole::System);
        }
    }

    /// 认不出的值**点名报错**，不猜默认值。
    #[test]
    fn an_unknown_position_names_the_entry() {
        let error = Lorebook::import(&book("BEFORE_CHAR", "USER")).unwrap_err();
        assert_eq!(error.index, 1);
        assert_eq!(error.field, "position");
        let text = error.to_string();
        assert!(text.contains("猫娘设定"), "{text}");
        assert!(text.contains("BEFORE_CHAR"), "{text}");
        assert!(
            text.contains("AFTER_SYSTEM_PROMPT"),
            "要把能填的列出来：{text}"
        );
    }

    #[test]
    fn a_broken_file_says_so_without_an_entry_number() {
        let error = Lorebook::import("{oops").unwrap_err();
        assert_eq!(error.index, 0);
        assert!(error.to_string().contains("不是合法的 JSON"));
    }
}

#[cfg(test)]
mod library_tests {
    use super::*;

    fn two_books(second_enabled: bool, second_position: &str) -> String {
        format!(
            r#"{{"version":2,"type":"lorebooks","books":[
                {{"id":"b1","name":"主 AGENT","note":"槽位 200 起","enabled":true,"entries":[
                    {{"id":"e1","name":"猫娘","position":"AFTER_SYSTEM_PROMPT","content":"她是猫"}}]}},
                {{"id":"b2","name":"界面","enabled":{second_enabled},"entries":[
                    {{"id":"e2","name":"布局","position":"{second_position}","content":"左边是抽屉"}}]}}]}}"#
        )
    }

    /// 老的单册文件（上一版存的就是这个形状）读进来当一册，条目一条不少。
    #[test]
    fn a_single_book_file_reads_as_one_book() {
        let text = r#"{"version":1,"type":"lorebook","data":{"name":"主 AGENT","enabled":true,
            "entries":[
                {"id":"e1","name":"猫娘","position":"AFTER_SYSTEM_PROMPT","content":"她是猫"},
                {"id":"e2","name":"酒馆","position":"top_of_chat","content":"酒馆在北街"}]}}"#;
        let library = Library::import(text).expect("单册该读得出来");
        assert_eq!(library.books.len(), 1);
        assert_eq!(library.books[0].name, "主 AGENT");
        assert_eq!(library.books[0].entries.len(), 2);
        assert_eq!(
            library.books[0].entries[1].position,
            Position::TopOfChat,
            "小写 position 也要收"
        );
    }

    /// 合并之后条目 id 必须唯一（D460）。
    ///
    /// 不同册里同一个 id 是常态（ST 导入的册条目 id 是 `e{uid}`，两册都从 `e0` 起）。
    /// id 现在是概率掷骰与包含组的种子，撞了会把不相干的两条绑成同一次抽签。
    #[test]
    fn merge_keeps_ids_unique() {
        let text = r#"{"version":2,"type":"lorebooks","books":[
          {"id":"b1","name":"A","entries":[{"id":"e1","name":"a1","content":"x","position":"AFTER_SYSTEM_PROMPT"}]},
          {"id":"b2","name":"B","entries":[{"id":"e1","name":"b1","content":"y","position":"AFTER_SYSTEM_PROMPT"}]}
        ]}"#;
        let merged = Library::import(text).expect("读得出来").merged();
        let ids: Vec<&str> = merged.entries.iter().map(|e| e.id.as_str()).collect();
        assert_eq!(ids, vec!["b1:e1", "b2:e1"], "id 要带上册前缀");
    }

    /// 册级停用 = 整册不参与；条目自己的开关仍由 `plan` 判。
    #[test]
    fn a_disabled_book_stays_out_of_the_merge() {
        let on = Library::import(&two_books(true, "TOP_OF_CHAT")).expect("two books");
        assert_eq!(on.merged().entries.len(), 2);

        let off = Library::import(&two_books(false, "TOP_OF_CHAT")).expect("two books");
        let merged = off.merged();
        assert_eq!(merged.entries.len(), 1);
        // 合并后的 id 带册前缀（D460）：见 `merge_keeps_ids_unique`。
        assert_eq!(merged.entries[0].id, "b1:e1");
    }

    /// 认不出的位置**不再整份失败**（D457）：收下、按默认值兜底、点名、原值留着。
    ///
    /// 以前这条测试断言的是"必须报错"。用户 2026-11-29 改了口径：
    /// 只要必备字段都在就不算错——一份文件里有一个我们不认识的位置值，
    /// 不该让另外几十条设定一起进不来。
    #[test]
    fn an_unknown_position_is_accepted_and_named() {
        let (result, notes) = Library::import_with_notes(&two_books(true, "BEFORE_CHAR"));
        let library = result.expect("认不出的位置不该挡住整份导入");
        assert_eq!(library.books.len(), 2);
        // 那一条落到了默认位置。
        assert_eq!(
            library.books[1].entries[0].position,
            Position::AfterSystemPrompt
        );
        // 原值留在 ext 里，导出时能还回去。
        let kept = library.books[1].entries[0]
            .ext
            .get("kelivo")
            .and_then(|map| map.get("position"))
            .and_then(|value| value.as_str());
        assert_eq!(kept, Some("BEFORE_CHAR"), "原值必须留着");
        // 点到了条：第几条、哪一条、原值。
        let line = notes.lines().join("\n");
        assert!(line.contains("布局"), "{line}");
        assert!(line.contains("BEFORE_CHAR"), "{line}");
        assert!(!notes.is_empty());
    }

    /// 导出要用这条路：写出去再读回来，册数、名字、条目、位置都对得上。
    #[test]
    fn a_library_round_trips_through_json() {
        let library = Library::import(&two_books(true, "AT_DEPTH")).expect("two books");
        let text = library.to_json_pretty().expect("serialize");
        let again = Library::import(&text).expect("re-import");
        assert_eq!(again, library);
    }

    /// `note` 与 `description` 是两个名字一件事（Kelivo 的副标题、我们的 description）。
    #[test]
    fn note_is_the_same_field_as_description() {
        let library = Library::import(&two_books(true, "TOP_OF_CHAT")).expect("two books");
        assert_eq!(library.books[0].description.as_deref(), Some("槽位 200 起"));
    }

    /// 单册包成一册时补名字与 id：界面上要有能点的行。
    #[test]
    fn a_nameless_single_book_gets_a_name() {
        let text = r#"{"type":"lorebook","data":{"entries":[]}}"#;
        let library = Library::import(text).expect("empty book");
        assert_eq!(library.books[0].name, "导入的世界书");
        assert_eq!(library.books[0].id, "b1");
    }
}

/// 次级关键词（D307）：主关键词命中之后，`key_secondary` 与 `selective_logic` 再决定算不算激活。
#[cfg(test)]
mod secondary_tests {
    use super::*;

    /// 默认扫描深度下的 `is_active`。
    fn active(entry: &LorebookEntry, history: &[HistoryLine<'_>]) -> bool {
        entry.is_active(history, 4)
    }

    fn entry_of(keywords: &[&str]) -> LorebookEntry {
        let mut entry = LorebookEntry::blank();
        entry.id = "e1".into();
        entry.name = "e1".into();
        entry.content = "内容".into();
        entry.keywords = keywords.iter().map(|k| k.to_string()).collect();
        entry
    }

    fn with_secondary(
        mut base: LorebookEntry,
        secondary: &[&str],
        logic: SelectiveLogic,
    ) -> LorebookEntry {
        base.key_secondary = secondary.iter().map(|k| k.to_string()).collect();
        base.selective_logic = logic;
        base
    }

    fn lines<'a>(texts: &'a [&'a str]) -> Vec<HistoryLine<'a>> {
        texts
            .iter()
            .map(|text| HistoryLine::new(Role::User, text))
            .collect()
    }

    #[test]
    fn and_any_needs_one_secondary_keyword() {
        let entry = with_secondary(entry_of(&["码头"]), &["灯塔", "雾"], SelectiveLogic::AndAny);
        assert!(active(&entry, &lines(&["码头", "灯塔"])));
        assert!(!active(&entry, &lines(&["码头", "货船"])));
    }

    #[test]
    fn and_all_needs_every_secondary_keyword() {
        let entry = with_secondary(entry_of(&["码头"]), &["灯塔", "雾"], SelectiveLogic::AndAll);
        assert!(active(&entry, &lines(&["码头", "灯塔", "雾"])));
        assert!(!active(&entry, &lines(&["码头", "灯塔"])));
    }

    #[test]
    fn not_any_rejects_when_a_secondary_keyword_shows_up() {
        let entry = with_secondary(entry_of(&["码头"]), &["灯塔"], SelectiveLogic::NotAny);
        assert!(active(&entry, &lines(&["码头"])));
        assert!(!active(&entry, &lines(&["码头", "灯塔"])));
    }

    #[test]
    fn not_all_only_rejects_when_every_secondary_keyword_shows_up() {
        let entry = with_secondary(entry_of(&["码头"]), &["灯塔", "雾"], SelectiveLogic::NotAll);
        assert!(active(&entry, &lines(&["码头", "灯塔"])));
        assert!(!active(&entry, &lines(&["码头", "灯塔", "雾"])));
    }

    #[test]
    fn no_secondary_keywords_behaves_exactly_like_before() {
        // 老数据没有次级关键词：主关键词命中就算激活，一个字都不能变。
        let entry = entry_of(&["码头"]);
        assert!(active(&entry, &lines(&["码头"])));
        assert!(!active(&entry, &lines(&["货船"])));
    }

    #[test]
    fn whole_words_does_not_match_inside_a_longer_word() {
        let mut entry = entry_of(&["cat"]);
        assert!(active(&entry, &lines(&["concatenate"])));
        entry.match_whole_words = true;
        assert!(!active(&entry, &lines(&["concatenate"])));
        assert!(active(&entry, &lines(&["a cat sat"])));
    }

    // ---- 时序（D308）------------------------------------------------------

    #[test]
    fn delay_keeps_the_entry_out_until_the_chat_is_long_enough() {
        let mut entry = entry_of(&["码头"]);
        entry.delay = 3;
        assert!(!active(&entry, &lines(&["码头"])));
        assert!(!active(&entry, &lines(&["码头", "一"])));
        assert!(active(&entry, &lines(&["码头", "一", "二"])));
    }

    #[test]
    fn sticky_keeps_it_active_after_the_hit_falls_out_of_the_scan_window() {
        let mut entry = entry_of(&["码头"]);
        // 扫描深度 4：码头在最前面，最后四条里已经没有了。
        let history = lines(&["码头", "一", "二", "三", "四"]);
        assert!(!active(&entry, &history));
        entry.sticky = 2;
        assert!(active(&entry, &history));
    }

    #[test]
    fn cooldown_stays_quiet_when_it_was_just_mentioned() {
        let mut entry = entry_of(&["码头"]);
        let history = lines(&["一", "二", "码头"]);
        assert!(active(&entry, &history));
        entry.cooldown = 2;
        assert!(!active(&entry, &history));
    }

    #[test]
    fn timing_knobs_default_to_off() {
        let entry = entry_of(&["码头"]);
        assert_eq!(entry.sticky, 0);
        assert_eq!(entry.cooldown, 0);
        assert_eq!(entry.delay, 0);
        assert!(active(&entry, &lines(&["码头"])));
    }

    #[test]
    fn old_json_without_the_new_fields_still_loads() {
        let text = r#"{"type":"lorebook","data":{"entries":[
            {"id":"e1","name":"老","position":"AFTER_SYSTEM_PROMPT","keywords":["码头"],"content":"x"}
        ]}}"#;
        let lore = Lorebook::from_json(text).expect("老数据要能读");
        let entry = &lore.data.entries[0];
        assert!(entry.key_secondary.is_empty());
        assert_eq!(entry.selective_logic, SelectiveLogic::AndAny);
        assert!(!entry.match_whole_words);
    }
}

/// SillyTavern 导入（D309）：数字字段的映射与"认不出就点名"。
#[cfg(test)]
mod st_import_tests {
    use super::*;

    const SAMPLE: &str = r#"{
        "entries": {
            "1": {
                "uid": 1,
                "key": ["码头", "灯塔"],
                "keysecondary": ["雾"],
                "comment": "港口的规矩",
                "content": "夜里不许点灯。",
                "constant": false,
                "selective": true,
                "selectiveLogic": 1,
                "order": 42,
                "position": 3,
                "depth": 6,
                "disable": true,
                "role": 1,
                "caseSensitive": true,
                "matchWholeWords": true,
                "sticky": 2,
                "cooldown": 3,
                "delay": 5,
                "probability": 100,
                "vectorized": false
            },
            "2": {
                "key": "船, 潮汐",
                "content": "潮水一天两次。",
                "position": 4,
                "role": 2
            }
        }
    }"#;

    /// ST 的 `selectiveLogic` 数字。**1 与 3 的位置容易记反**（D455）：
    /// `AND_ANY: 0, NOT_ALL: 1, NOT_ANY: 2, AND_ALL: 3`。
    #[test]
    fn sillytavern_selective_logic_codes_match_the_source() {
        for (code, want) in [
            (0, SelectiveLogic::AndAny),
            (1, SelectiveLogic::NotAll),
            (2, SelectiveLogic::NotAny),
            (3, SelectiveLogic::AndAll),
        ] {
            assert_eq!(
                SelectiveLogic::from_st_code(code),
                Some(want),
                "code {code}"
            );
            assert_eq!(want.st_code(), code as u8, "回写 {want:?}");
        }
        assert_eq!(SelectiveLogic::from_st_code(4), None, "认不出的不猜");
    }

    /// ST 的 `position` 数字。八种，全在（D454）。
    #[test]
    fn sillytavern_position_codes_match_the_source() {
        for (code, want) in [
            (0, Position::BeforeSystemPrompt),
            (1, Position::AfterSystemPrompt),
            (2, Position::AnTop),
            (3, Position::AnBottom),
            (4, Position::AtDepth),
            (5, Position::ExampleTop),
            (6, Position::ExampleBottom),
            (7, Position::Outlet),
        ] {
            assert_eq!(Position::from_st_code(code), Some(want), "code {code}");
            assert_eq!(want.st_code(), Some(code as u8), "回写 {want:?}");
        }
        assert_eq!(Position::from_st_code(8), None, "认不出的不猜");
        // 我们自己那两种 ST 里没有：写不出去，读不回来。
        assert_eq!(Position::TopOfChat.st_code(), None);
        assert_eq!(Position::BottomOfChat.st_code(), None);
    }

    #[test]
    fn sillytavern_entries_become_one_book() {
        let library = Library::import(SAMPLE).expect("ST 文件要能读");
        assert_eq!(library.books.len(), 1);
        let entries = &library.books[0].entries;
        assert_eq!(entries.len(), 2);

        let first = &entries[0];
        assert_eq!(first.id, "e1");
        assert_eq!(first.name, "港口的规矩");
        assert_eq!(first.keywords, vec!["码头", "灯塔"]);
        assert_eq!(first.key_secondary, vec!["雾"]);
        // ST 的 1 是 NOT_ALL。以前这里断言 AndAll——那正是被修掉的 bug。
        assert_eq!(first.selective_logic, SelectiveLogic::NotAll);
        assert_eq!(first.priority, 42);
        // ST 的 3 是 ANBottom。以前这里断言 AtDepth。
        assert_eq!(first.position, Position::AnBottom);
        assert_eq!(first.inject_depth, 6);
        assert!(!first.enabled, "disable=true → 停用");
        assert_eq!(first.role, InjectionRole::User);
        assert!(first.case_sensitive);
        assert!(first.match_whole_words);
        assert_eq!(first.sticky, 2);
        assert_eq!(first.cooldown, 3);
        assert_eq!(first.delay, 5);

        // key 是一串逗号分隔的字符串也要收；没写的字段走默认。
        let second = &entries[1];
        assert_eq!(second.keywords, vec!["船", "潮汐"]);
        // ST 的 4 是 atDepth。以前这里断言 BottomOfChat。
        assert_eq!(second.position, Position::AtDepth);
        assert_eq!(second.role, InjectionRole::Assistant);
        assert!(second.enabled);
        assert!(second.key_secondary.is_empty());
    }

    /// 认不出的位置：收下、兜底、点名、原值留着（D457）。
    #[test]
    fn an_unknown_st_position_is_kept_and_named() {
        let text = r#"{"entries":{"1":{"comment":"坏的那条","content":"x","position":9}}}"#;
        let (result, notes) = Library::import_with_notes(text);
        let library = result.expect("认不出的位置不该挡住整份导入");
        let entry = &library.books[0].entries[0];
        assert_eq!(entry.position, Position::AfterSystemPrompt, "落到默认");
        assert_eq!(
            entry.ext.get("st").and_then(|map| map.get("position")),
            Some(&serde_json::Value::from(9i64)),
            "原值必须留着"
        );
        let line = notes.lines().join("\n");
        assert!(line.contains("坏的那条"), "{line}");
        assert!(line.contains('9'), "{line}");
    }

    /// `selective: false` 时**关键词留着但不用**（D457）。
    ///
    /// 以前这里断言"关键词被丢掉"。丢掉的后果是用户导出回去时
    /// 那串次级关键词没了——他只是关了开关，不是删了内容。
    #[test]
    fn selective_false_keeps_the_keywords_but_ignores_them() {
        let text = r#"{"entries":{"1":{"key":["a"],"keysecondary":["b"],"selective":false,"content":"x"}}}"#;
        let library = Library::import(text).expect("读得出来");
        let entry = &library.books[0].entries[0];
        assert_eq!(entry.key_secondary, vec!["b"], "内容要留着");
        assert!(!entry.selective, "开关是关的");
        // 行为上：次级关键词不参与判断，主关键词命中就算激活。
        assert!(entry.is_active(&[HistoryLine::new(Role::User, "a")], 4));
    }

    /// 条目里的未知字段：收进 `ext["st"]`，导出时合并回去。
    #[test]
    fn unknown_st_entry_fields_round_trip() {
        let text =
            r#"{"entries":{"1":{"key":["a"],"content":"x","futureField":42,"anotherOne":"y"}}}"#;
        let library = Library::import(text).expect("读得出来");
        let entry = &library.books[0].entries[0];
        let kept = entry.ext.get("st").expect("未知字段要留着");
        assert_eq!(
            kept.get("futureField"),
            Some(&serde_json::Value::from(42i64))
        );
        assert_eq!(
            kept.get("anotherOne"),
            Some(&serde_json::Value::String("y".into()))
        );
        // 导出回 ST 时那两个字段还在。
        let out = super::format::st_export(&library.books[0]);
        let exported = &out["entries"]["0"];
        assert_eq!(exported["futureField"], serde_json::Value::from(42i64));
        assert_eq!(
            exported["anotherOne"],
            serde_json::Value::String("y".into())
        );
    }
}

/// ST 的第 2 批行为（D458）：概率、包含组、角色过滤、预算、生成类型、outlet。
#[cfg(test)]
mod plan_tests {
    use super::*;

    fn lines<'a>(texts: &'a [&'a str]) -> Vec<HistoryLine<'a>> {
        texts
            .iter()
            .map(|text| HistoryLine::new(Role::User, text))
            .collect()
    }

    fn entry(id: &str) -> LorebookEntry {
        let mut entry = LorebookEntry::blank();
        entry.id = id.into();
        entry.name = id.into();
        entry.content = format!("内容-{id}");
        entry
    }

    fn book(entries: Vec<LorebookEntry>) -> LorebookData {
        let mut book = LorebookData::blank();
        book.entries = entries;
        book
    }

    /// 概率掷骰：**同一轮里算多少次都一样**。
    ///
    /// 这条是给"面板说 3 条、请求里进了 4 条"那个坑兜底的。
    #[test]
    fn probability_is_stable_within_a_turn() {
        let mut row = entry("e1");
        row.constant_active = true;
        row.use_probability = true;
        row.probability = 50;
        let book = book(vec![row]);

        let context = PlanContext {
            turn_seed: 7,
            ..PlanContext::default()
        };
        let first = plan_with(&book, &lines(&[]), &context);
        for _ in 0..20 {
            assert_eq!(
                plan_with(&book, &lines(&[]), &context).len(),
                first.len(),
                "同一轮里结果必须一样"
            );
        }
    }

    /// 换一轮种子，结果应当会变（50% 不是恒真也不是恒假）。
    #[test]
    fn probability_changes_across_turns() {
        let mut row = entry("e1");
        row.constant_active = true;
        row.use_probability = true;
        row.probability = 50;
        let book = book(vec![row]);

        let mut hits = 0;
        for seed in 0..200u64 {
            let context = PlanContext {
                turn_seed: seed,
                ..PlanContext::default()
            };
            hits += plan_with(&book, &lines(&[]), &context).len();
        }
        // 200 次里落 60–140 次都算正常（二项分布 50%）。
        assert!((60..=140).contains(&hits), "200 轮命中 {hits} 次，不像 50%");
    }

    /// `probability = 0` 永不注入，`= 100` 或关着开关时永远注入。
    #[test]
    fn probability_extremes() {
        let mut never = entry("never");
        never.constant_active = true;
        never.use_probability = true;
        never.probability = 0;

        let mut always = entry("always");
        always.constant_active = true;
        always.use_probability = true;
        always.probability = 100;

        let mut off = entry("off");
        off.constant_active = true;
        off.use_probability = false;
        off.probability = 0;

        let book = book(vec![never, always, off]);
        for seed in 0..50u64 {
            let context = PlanContext {
                turn_seed: seed,
                ..PlanContext::default()
            };
            let ids: Vec<String> = plan_with(&book, &lines(&[]), &context)
                .iter()
                .map(|row| row.entry_id.clone())
                .collect();
            assert!(!ids.iter().any(|id| id == "never"), "0% 不该中");
            assert!(ids.iter().any(|id| id == "always"), "100% 必中");
            assert!(ids.iter().any(|id| id == "off"), "开关关着就不掷骰");
        }
    }

    /// 包含组：同组只留一个。
    #[test]
    fn a_group_keeps_only_one_entry() {
        let mut a = entry("a");
        a.constant_active = true;
        a.group = "g".into();
        a.group_weight = 1;
        let mut b = entry("b");
        b.constant_active = true;
        b.group = "g".into();
        b.group_weight = 1;
        let mut loose = entry("c");
        loose.constant_active = true;

        let book = book(vec![a, b, loose]);
        for seed in 0..30u64 {
            let context = PlanContext {
                turn_seed: seed,
                ..PlanContext::default()
            };
            let ids: Vec<String> = plan_with(&book, &lines(&[]), &context)
                .iter()
                .map(|row| row.entry_id.clone())
                .collect();
            assert_eq!(ids.len(), 2, "组里只留一个 + 一个不分组");
            assert!(ids.iter().any(|id| id == "c"), "不分组的不受影响");
        }
    }

    /// `groupOverride` 时取 `priority` 最大的那个，不随机。
    #[test]
    fn group_override_picks_the_highest_priority() {
        let mut a = entry("a");
        a.constant_active = true;
        a.group = "g".into();
        a.priority = 5;
        let mut b = entry("b");
        b.constant_active = true;
        b.group = "g".into();
        b.priority = 100;
        b.group_override = true;

        let book = book(vec![a, b]);
        for seed in 0..30u64 {
            let context = PlanContext {
                turn_seed: seed,
                ..PlanContext::default()
            };
            let ids: Vec<String> = plan_with(&book, &lines(&[]), &context)
                .iter()
                .map(|row| row.entry_id.clone())
                .collect();
            assert_eq!(ids, vec!["b"], "override 要选 priority 大的");
        }
    }

    /// 角色过滤：名单空 = 不限；填了就只对这些名字生效。
    #[test]
    fn character_filter() {
        let mut open = entry("open");
        open.constant_active = true;

        let mut gated = entry("gated");
        gated.constant_active = true;
        gated.character_filter_names = vec!["小明".into()];

        let book = book(vec![open, gated]);

        // 没有角色名：名单空的那条照进，有名单的那条不进。
        let none = plan_with(&book, &lines(&[]), &PlanContext::default());
        let ids: Vec<String> = none.iter().map(|row| row.entry_id.clone()).collect();
        assert_eq!(ids, vec!["open".to_string()]);

        // 名字对上了：两条都进。
        let names = vec!["小明".to_string()];
        let context = PlanContext {
            character_names: &names,
            ..PlanContext::default()
        };
        let hit = plan_with(&book, &lines(&[]), &context);
        assert_eq!(hit.len(), 2);

        // 名字对不上：还是只有那条不限的。
        let other = vec!["小红".to_string()];
        let context = PlanContext {
            character_names: &other,
            ..PlanContext::default()
        };
        assert_eq!(plan_with(&book, &lines(&[]), &context).len(), 1);
    }

    /// `characterFilterExclude` 把判据反过来。
    #[test]
    fn character_filter_exclude() {
        let mut row = entry("e1");
        row.constant_active = true;
        row.character_filter_names = vec!["小明".into()];
        row.character_filter_exclude = true;
        let book = book(vec![row]);

        let names = vec!["小明".to_string()];
        let context = PlanContext {
            character_names: &names,
            ..PlanContext::default()
        };
        assert!(
            plan_with(&book, &lines(&[]), &context).is_empty(),
            "排除的人不生效"
        );

        let other = vec!["小红".to_string()];
        let context = PlanContext {
            character_names: &other,
            ..PlanContext::default()
        };
        assert_eq!(plan_with(&book, &lines(&[]), &context).len(), 1);
    }

    /// 生成类型过滤：`triggers` 空 = 全类型。
    #[test]
    fn generation_triggers() {
        let mut any = entry("any");
        any.constant_active = true;

        let mut only_retry = entry("retry");
        only_retry.constant_active = true;
        only_retry.triggers = vec!["regenerate".into()];

        let book = book(vec![any, only_retry]);

        let normal = PlanContext {
            generation: Some("normal"),
            ..PlanContext::default()
        };
        let ids: Vec<String> = plan_with(&book, &lines(&[]), &normal)
            .iter()
            .map(|row| row.entry_id.clone())
            .collect();
        assert_eq!(ids, vec!["any"]);

        let retry = PlanContext {
            generation: Some("regenerate"),
            ..PlanContext::default()
        };
        assert_eq!(plan_with(&book, &lines(&[]), &retry).len(), 2);

        // 不传类型 = 不过滤。
        assert_eq!(
            plan_with(&book, &lines(&[]), &PlanContext::default()).len(),
            2
        );
    }

    /// 预算：超了就丢，`ignoreBudget` 的不受限制。
    #[test]
    fn budget_drops_the_tail_but_keeps_ignore_budget() {
        let mut a = entry("a");
        a.constant_active = true;
        a.content = "aaaa".into();
        let mut b = entry("b");
        b.constant_active = true;
        b.content = "bbbb".into();
        let mut keep = entry("keep");
        keep.constant_active = true;
        keep.content = "cccc".into();
        keep.ignore_budget = true;
        keep.priority = 100;

        let book = book(vec![a, b, keep]);
        let context = PlanContext {
            // 每条算 4：预算 4 只够一条。
            budget: 4,
            estimate: Some(&|text: &str| text.len()),
            ..PlanContext::default()
        };
        let ids: Vec<String> = plan_with(&book, &lines(&[]), &context)
            .iter()
            .map(|row| row.entry_id.clone())
            .collect();
        assert!(ids.iter().any(|id| id == "keep"), "ignoreBudget 必须进");
        assert_eq!(ids.len(), 2, "预算里再放一条普通条目");
    }

    /// `POSITION_NAMES` 必须与 `Position` 的变体一一对上（D472）。
    ///
    /// D454 把位置从五种扩到十种时漏了这张表，结果是含 `AN_TOP` / `EXAMPLE_*` /
    /// `OUTLET` 的文件**整份**导不进来。这条用例让下次加变体时当场红。
    #[test]
    fn position_names_cover_every_variant() {
        use Position::*;
        let all = [
            BeforeSystemPrompt,
            AfterSystemPrompt,
            AnTop,
            AnBottom,
            TopOfChat,
            ExampleTop,
            ExampleBottom,
            AtDepth,
            BottomOfChat,
            Outlet,
        ];
        for position in all {
            let name = position.as_str();
            assert!(
                POSITION_NAMES.contains(&name),
                "{name} 在枚举里，但 POSITION_NAMES 里没有——那一类条目会被整份拒绝"
            );
        }
        assert_eq!(
            POSITION_NAMES.len(),
            all.len(),
            "两边条数不同：表里多出来的是认不出的名字"
        );
    }

    /// `Outlet` 不自动注入；`outlets()` 能按名字取出来。
    #[test]
    fn outlets_are_not_injected_but_can_be_looked_up() {
        let mut row = entry("e1");
        row.constant_active = true;
        row.position = Position::Outlet;
        row.outlet_name = "天气".into();
        row.content = "今天下雨。".into();

        let book = book(vec![row]);
        assert!(
            plan_with(&book, &lines(&[]), &PlanContext::default()).is_empty(),
            "Outlet 不该自动进请求"
        );

        let found = outlets(&book, &lines(&[]));
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].0, "天气");
        assert_eq!(found[0].1, "今天下雨。");
    }

    /// 同名的 outlet 按 priority 升序拼起来。
    #[test]
    fn same_named_outlets_are_joined_by_priority() {
        let mut late = entry("late");
        late.constant_active = true;
        late.position = Position::Outlet;
        late.outlet_name = "n".into();
        late.content = "第二".into();
        late.priority = 10;
        let mut early = entry("early");
        early.constant_active = true;
        early.position = Position::Outlet;
        early.outlet_name = "n".into();
        early.content = "第一".into();
        early.priority = 1;

        let book = book(vec![late, early]);
        let found = outlets(&book, &lines(&[]));
        assert_eq!(found[0].1, "第一\n第二");
    }
}
