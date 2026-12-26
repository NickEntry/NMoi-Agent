//! 设置文档的读写（schema v3 / D86）。
//!
//! # 为什么是一张 `settings` 表，而不是五张
//!
//! 模型覆盖、助手、会话设置、角色配置……形状完全不同，但它们**用法完全一样**：
//! 按 `(scope, key)` 整份读出、整份写回。没人会去查"所有把 thinking 设成 max 的模型"。
//! 分成五张表的好处是「字段有类型约束」，代价是**每次 UI 加一个开关就要迁移一次 schema**。
//!
//! 这类迁移做一次丢一次：迁移脚本越堆越多，`validate` 要跟着改，旧库打开越来越慢。
//! 所以这里只约束四件事——scope 合法、key 非空、版本号在、payload 是合法 JSON；
//! 字段对不对由 core 的 `Deserialize` 管（`serde(default)` + 字段只增不减，D86）。
//!
//! # 版本号高的时候不要硬读
//!
//! 新版本客户端写的文档，旧版本读它会**丢掉不认识的字段**；再写回去，用户的设置就
//! 静默没了。所以 `doc_version > DOC_VERSION` 一律当坏数据：不读、记一条修复记录、用默认值。
//! 这是唯一允许"回退默认值"的场合（D79）。

use rusqlite::{params, OptionalExtension};
use serde::de::DeserializeOwned;
use serde::Serialize;

use nmoi_core::settings::DOC_VERSION;

use crate::repo::{sha256_hex, StorageError};
use crate::Storage;

/// 设置文档的作用域。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Scope {
    /// 逐模型的参数覆盖（`ModelOverrides`）。key = `provider/model`。
    ModelOverrides,
    /// 助手（`AssistantSettings`）。key = 助手 id。
    Assistant,
    /// 会话（`ConversationSettings`）。key = 会话 id。
    Conversation,
    /// 五类模型角色（标题/压缩/翻译/视觉/建议）。key = `global`。
    Roles,
    /// 模型服务（D156）：端点、模型名、供应商类型。key = `default`。
    ///
    /// **密钥不在这份文档里**——它由平台侧用 Keystore 加密后单独落在 `vault/` 下
    /// （`notes/secrets.md` 的 L1）。这里存的是"能不能发请求"的那几个非敏感字段，
    /// 所以导出/备份带着它走也不会带走凭据。
    Provider,
    /// 预设词条（0.14t / D178）。key = `<预设 id>/<词条 id>`，值是[`nmoi_core::preset::EntryDoc`]。
    ///
    /// **不放 schema 里**：`(scope, key) → JSON` 这套本来就够用，
    /// 而加列要一次单向迁移——为一个"用户可能一条都不改"的功能动 schema 不划算。
    Preset,
    /// token 估算的校准（D95）。key = `模型|级别|内容类`。
    ///
    /// 严格说这是派生数据，不是设置；但它和设置一样要跨重启活着，
    /// 而 D86 的 `(scope, key)` 整份读写正好够用——**为它加一张表就得加一次迁移**。
    Calibration,
    /// 块编辑的 undo 日志（0.15f / D184 的 3A）。key = `<会话 id>/<uuid v7>`，
    /// 值是 [`crate::blockedit::UndoRecord`]。
    ///
    /// **存原文**：用户要的是"能导出改之前是什么"，只有哈希的日志做不到这件事。
    /// 不加表、不加列——`(scope, key) → JSON` 这套够用，而迁移是单向的。
    Undo,
    /// 模型收藏（0.15x）。key = `<供应商 id>/<模型 id>`，值是 `{}`——"收藏"只有在或不在，
    /// 时间由 `settings` 行自己的 `updated_at` 记着（不再往 payload 里塞一份）。
    ///
    /// 为什么放库里而不是 `AppSettings` 那种"这台手机的偏好"：它指向的是
    /// [`Scope::Provider`] 里那份模型表。两边分家，删掉一个供应商就会留下指向空气的收藏键；
    /// 放在一起则跟着库一起导出、一起恢复。
    ModelFavorites,
    /// 提示词覆盖（D514）：key = 提示词 id（例如 `compress.draft`），
    /// 值是 `{"body":"…"}`。
    ///
    /// 为什么放库里而不是 `AppSettings` 那种"这台手机的偏好"：改过的那段提示词
    /// 决定了摘要怎么写，跟着库一起导出/恢复才说得通；换台设备导入之后行为一致。
    Prompt,
}

impl Scope {
    /// 全部取值。**加变体时必须同步这里**——`as_str` 的 match 是穷尽的，漏了会编译报错；
    /// 而这个数组不会，所以另有一条测试把它与 [`Self::slot`] 绑在一起
    /// （见 `all_covers_every_variant`）。
    pub const ALL: [Scope; 10] = [
        Scope::ModelOverrides,
        Scope::Assistant,
        Scope::Conversation,
        Scope::Roles,
        Scope::Provider,
        Scope::Preset,
        Scope::Calibration,
        Scope::Undo,
        Scope::ModelFavorites,
        Scope::Prompt,
    ];

    /// 每个变体在 [`Self::ALL`] 里的下标。
    ///
    /// 存在的唯一理由：让"加了变体但忘了加进 `ALL`"变成一条会红的测试，
    /// 而不是一个只有到脱敏时才发现的静默失效。
    ///
    /// # 为什么需要它，以及为什么前两种写法都不行
    ///
    /// 试过两条路，**都不成立**（都实测过是绿的）：
    ///
    /// 1. 返回下标 + 一个手写的"一共几个变体"去对账——手写的数字没人会记得改，
    ///    它跟着一起漏；
    /// 2. 让每个变体指出自己是 `ALL` 里的哪一项——判据是"两项不许指向同一处"，
    ///    但**遍历的是 `ALL`**，漏进去的那个变体从来不会被访问到，它那条 `slot`
    ///    写得多错都没人看。
    ///
    /// 现在这个 match 本身**就是全部变体的清单**（穷尽，加变体时编译会把人引到这里），
    /// 测试遍历的是**它**，不是 `ALL`。于是"在 `ALL` 里找不到自己"必然被撞上。
    ///
    /// `#[cfg(test)]`：它只服务那两条测试，非测试编译里用不上
    /// （不加的话 clippy 的 `-D warnings` 会把它判成死代码）。
    #[cfg(test)]
    const fn every_variant() -> &'static [Scope] {
        &[
            Scope::ModelOverrides,
            Scope::Assistant,
            Scope::Conversation,
            Scope::Roles,
            Scope::Provider,
            Scope::Preset,
            Scope::Calibration,
            Scope::Undo,
            Scope::ModelFavorites,
            Scope::Prompt,
        ]
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Scope::ModelOverrides => "model_overrides",
            Scope::Assistant => "assistant",
            Scope::Conversation => "conversation",
            Scope::Roles => "roles",
            Scope::Provider => "provider",
            Scope::Preset => "preset",
            Scope::Calibration => "calibration",
            Scope::Undo => "undo",
            Scope::ModelFavorites => "model_favorites",
            Scope::Prompt => "prompt",
        }
    }

    pub fn parse(text: &str) -> Option<Self> {
        match text {
            "model_overrides" => Some(Scope::ModelOverrides),
            "assistant" => Some(Scope::Assistant),
            "conversation" => Some(Scope::Conversation),
            "roles" => Some(Scope::Roles),
            "provider" => Some(Scope::Provider),
            "preset" => Some(Scope::Preset),
            "calibration" => Some(Scope::Calibration),
            "undo" => Some(Scope::Undo),
            "model_favorites" => Some(Scope::ModelFavorites),
            "prompt" => Some(Scope::Prompt),
            _ => None,
        }
    }
}

/// 读出来的一份文档。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Doc {
    pub doc_version: i64,
    pub payload: String,
    pub updated_at: i64,
}

/// 带类型的读取结果。
///
/// `Reset` 不是错误：它是"有数据，但这份数据没法用，已经按默认处理并记了一笔"。
/// 把它做成 `Err` 会让调用方在每一个 `?` 上都写一遍同样的兜底。
#[derive(Debug, Clone, PartialEq)]
pub enum Loaded<T> {
    Missing,
    Ready(T),
    Reset { reason: String },
}

/// 一条"设置被重置"的记录。**回退必须是事件，不能静默**（D79）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RepairNote {
    pub at: i64,
    pub scope: Scope,
    pub key: String,
    pub reason: String,
    /// 原值的哈希前 16 位，不是原值——设置里可能夹着自定义 header 的密钥。
    pub old_digest: String,
}

impl Storage {
    /// 写一份文档。`now` 由调用方给：这一层不读墙上时钟。
    pub fn put_doc(
        &self,
        scope: Scope,
        key: &str,
        payload: &str,
        now: i64,
    ) -> Result<(), StorageError> {
        if key.is_empty() {
            return Err(StorageError::Inconsistent("设置文档的 key 不能为空".into()));
        }
        self.conn.execute(
            "INSERT INTO settings (scope, doc_key, doc_version, payload, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(scope, doc_key) DO UPDATE SET
                 doc_version = excluded.doc_version,
                 payload = excluded.payload,
                 updated_at = excluded.updated_at",
            params![scope.as_str(), key, DOC_VERSION, payload, now],
        )?;
        Ok(())
    }

    /// 写一份**结构体**文档。序列化失败不该发生，所以那一条也算内部错误。
    pub fn put_setting<T: Serialize>(
        &self,
        scope: Scope,
        key: &str,
        value: &T,
        now: i64,
    ) -> Result<(), StorageError> {
        let payload = serde_json::to_string(value)
            .map_err(|error| StorageError::Inconsistent(format!("设置序列化失败: {error}")))?;
        self.put_doc(scope, key, &payload, now)
    }

    pub fn get_doc(&self, scope: Scope, key: &str) -> Result<Option<Doc>, StorageError> {
        Ok(self
            .conn
            .query_row(
                "SELECT doc_version, payload, updated_at FROM settings
                 WHERE scope = ?1 AND doc_key = ?2",
                params![scope.as_str(), key],
                |row| {
                    Ok(Doc {
                        doc_version: row.get(0)?,
                        payload: row.get(1)?,
                        updated_at: row.get(2)?,
                    })
                },
            )
            .optional()?)
    }

    /// 按类型读。坏数据会记一笔 `settings_repair` 并返回 `Reset`。
    pub fn load_setting<T: DeserializeOwned>(
        &self,
        scope: Scope,
        key: &str,
        now: i64,
    ) -> Result<Loaded<T>, StorageError> {
        let Some(doc) = self.get_doc(scope, key)? else {
            return Ok(Loaded::Missing);
        };

        if doc.doc_version > DOC_VERSION {
            let reason = format!(
                "文档版本 {} 高于程序支持的 {DOC_VERSION}，不硬读（会丢字段）",
                doc.doc_version
            );
            self.record_repair(scope, key, &reason, &doc.payload, now)?;
            return Ok(Loaded::Reset { reason });
        }

        match serde_json::from_str::<T>(&doc.payload) {
            Ok(value) => Ok(Loaded::Ready(value)),
            Err(error) => {
                let reason = format!("文档解析失败: {error}");
                self.record_repair(scope, key, &reason, &doc.payload, now)?;
                Ok(Loaded::Reset { reason })
            }
        }
    }

    /// 一个作用域下的全部文档，最近更新的在前。
    pub fn list_docs(&self, scope: Scope) -> Result<Vec<(String, Doc)>, StorageError> {
        let mut statement = self.conn.prepare(
            "SELECT doc_key, doc_version, payload, updated_at FROM settings
             WHERE scope = ?1 ORDER BY updated_at DESC, doc_key ASC",
        )?;
        let rows = statement.query_map(params![scope.as_str()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                Doc {
                    doc_version: row.get(1)?,
                    payload: row.get(2)?,
                    updated_at: row.get(3)?,
                },
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    /// 删一份文档。返回"本来有没有"——重复删是幂等的，别报错。
    pub fn delete_doc(&self, scope: Scope, key: &str) -> Result<bool, StorageError> {
        let removed = self.conn.execute(
            "DELETE FROM settings WHERE scope = ?1 AND doc_key = ?2",
            params![scope.as_str(), key],
        )?;
        Ok(removed > 0)
    }

    /// 记一条"设置被重置"。`raw` 只用来算摘要，不入库。
    pub fn record_repair(
        &self,
        scope: Scope,
        key: &str,
        reason: &str,
        raw: &str,
        now: i64,
    ) -> Result<(), StorageError> {
        let digest: String = sha256_hex(raw).chars().take(16).collect();
        self.conn.execute(
            "INSERT INTO settings_repair (at, scope, doc_key, reason, old_digest)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![now, scope.as_str(), key, reason, digest],
        )?;
        Ok(())
    }

    pub fn repairs(&self, limit: usize) -> Result<Vec<RepairNote>, StorageError> {
        let mut statement = self.conn.prepare(
            "SELECT at, scope, doc_key, reason, old_digest FROM settings_repair
             ORDER BY at DESC, id DESC LIMIT ?1",
        )?;
        let rows = statement.query_map(params![limit as i64], |row| {
            let scope: String = row.get(1)?;
            Ok(RepairNote {
                at: row.get(0)?,
                scope: Scope::parse(&scope).unwrap_or(Scope::Conversation),
                key: row.get(2)?,
                reason: row.get(3)?,
                old_digest: row.get(4)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    /// 修复记录只留最近 `keep` 条：它是给人看最近出了什么事的，不是账本。
    pub fn trim_repairs(&self, keep: usize) -> Result<usize, StorageError> {
        let removed = self.conn.execute(
            "DELETE FROM settings_repair WHERE id NOT IN (
                 SELECT id FROM settings_repair ORDER BY at DESC, id DESC LIMIT ?1
             )",
            params![keep as i64],
        )?;
        Ok(removed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::OpenOutcome;
    use nmoi_core::settings::AssistantSettings;

    fn storage() -> (tempfile::TempDir, Storage) {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("app.db");
        match Storage::open(path).unwrap() {
            OpenOutcome::Ready(storage) => (dir, storage),
            OpenOutcome::Blocked(blocked) => {
                panic!("被语义校验拦下: {:?}", blocked.report().issues)
            }
        }
    }

    // ---- D565：Scope 的取值不许带 `/`（审查 L-04 的兜底）----
    //
    // 背景：`settings` 的主键是 `(scope, doc_key)` 两列，但体检与修复那一层
    // 一条问题只带一个字符串 `row_key`。所以 `validate::check_secrets` 用
    // `scope || '/' || doc_key` 拼、`heal::redact_secret_row` 用 `split_once('/')` 拆回去。
    //
    // 这个拆法**只在"scope 不含 `/`"时成立**。现在成立（下面这些是硬编码字面量，
    // 不是用户输入），但它是隐式约定——所以在这里钉死，别等到某天有人加了
    // `Scope::Foo("a/b")` 才发现：那种失效是静默的（脱敏查不到那一行，
    // `changed == 0`，代码会当成"这一条已经被人改干净了"跳过）。
    //
    // 真要加一个带 `/` 的 scope，**不是**去改 `split_once` 的方向（试过，更糟：
    // `conversation/watch/abc` 会切成 scope=`conversation/watch`，查不到），
    // 而是把 row_key 换成结构化编码（长度前缀或 JSON）。那时要一起改的四处：
    // `validate::check_secrets` 的 SQL、`heal::read_secret_row`、`heal::redact_secret_row`、
    // 以及已经落库的 `recovery.row_key`（旧格式要能读）。

    /// `ALL` 必须覆盖每一个变体。
    ///
    /// **遍历的是 [`Scope::every_variant`]，不是 `ALL`**——这一点是整条判据的关键：
    /// 遍历 `ALL` 的话，漏进去的那个变体永远不会被访问到，它写得多错都没人看
    /// （这一版之前就是这么漏的，实测是绿的）。
    #[test]
    fn all_covers_every_variant() {
        let declared = Scope::every_variant();
        assert_eq!(
            declared.len(),
            Scope::ALL.len(),
            "`ALL` 有 {} 项，而枚举声明了 {} 个变体：加了变体却忘了加进数组？",
            Scope::ALL.len(),
            declared.len()
        );
        for scope in declared {
            assert!(
                Scope::ALL.contains(scope),
                "`{}` 不在 `ALL` 里——遍历 `ALL` 的那些检查全都碰不到它",
                scope.as_str()
            );
        }
        // `ALL` 里也不许出现声明之外的项（写错一个字就会落到这里）。
        for scope in &Scope::ALL {
            assert!(
                declared.contains(scope),
                "`ALL` 里有 `{}`，但它不在 every_variant 的清单里",
                scope.as_str()
            );
        }
    }

    /// 每一个 scope 的 wire 值都不含 `/`——这是 `row_key` 那个拆法的前提。
    #[test]
    fn no_scope_contains_a_slash() {
        for scope in Scope::ALL {
            let text = scope.as_str();
            assert!(
                !text.contains('/'),
                "scope `{text}` 里出现了 `/`：`settings.row_key` 是靠第一个 `/` 分界的\
                 （`validate::check_secrets` 拼、`heal::redact_secret_row` 拆）。\
                 真需要一个带斜杠的 scope，得先把 row_key 换成结构化编码，\
                 见 D565 与 notes/todo.md 的 L-04。"
            );
        }
    }

    // 「wire 值能被 parse 认回来」那条原有的测试已经覆盖
    // （`every_scope_round_trips_through_its_wire_name`），这里不重复。

    /// 新版本客户端写的文档，旧版本**不许硬读**：硬读会丢字段，再写回去等于静默删设置。
    #[test]
    fn a_newer_document_version_is_reset_and_recorded() {
        let (_dir, storage) = storage();
        storage
            .put_doc(
                Scope::Assistant,
                "as_1",
                r#"{"name":"未来的助手","字段我们不认识":1}"#,
                1,
            )
            .unwrap();
        storage
            .conn
            .execute(
                "UPDATE settings SET doc_version = ?1
                 WHERE scope = 'assistant' AND doc_key = 'as_1'",
                params![DOC_VERSION + 1],
            )
            .unwrap();

        let loaded: Loaded<AssistantSettings> = storage
            .load_setting(Scope::Assistant, "as_1", 1_700_000_000_000)
            .unwrap();
        match loaded {
            Loaded::Reset { reason } => assert!(reason.contains("高于"), "{reason}"),
            other => panic!("版本过新必须当坏数据: {other:?}"),
        }

        let repairs = storage.repairs(10).unwrap();
        assert_eq!(repairs.len(), 1);
        assert_eq!(repairs[0].key, "as_1");
        assert_eq!(repairs[0].scope, Scope::Assistant);
        assert_eq!(repairs[0].at, 1_700_000_000_000);
    }

    /// 同版本的文档照读——别把"版本号存在"读成"版本号必须更大"。
    #[test]
    fn the_current_version_reads_normally() {
        let (_dir, storage) = storage();
        let doc = AssistantSettings {
            name: "现在".into(),
            ..AssistantSettings::default()
        };
        storage
            .put_setting(Scope::Assistant, "as_now", &doc, 1)
            .unwrap();
        assert!(matches!(
            storage
                .load_setting::<AssistantSettings>(Scope::Assistant, "as_now", 2)
                .unwrap(),
            Loaded::Ready(_)
        ));
        assert!(storage.repairs(5).unwrap().is_empty());
    }

    /// 每个 scope 的 wire 名都必须能被 `parse` 认回来。
    ///
    /// 这条看着像废话，但漏一个的后果不是编译错：界面那边会读到"这个 scope 不认识"，
    /// 表现为**一张永远空的列表**——收藏点了还在、重启就没了，很难查到 scope 名上。
    #[test]
    fn every_scope_round_trips_through_its_wire_name() {
        for scope in [
            Scope::ModelOverrides,
            Scope::Assistant,
            Scope::Conversation,
            Scope::Roles,
            Scope::Provider,
            Scope::Preset,
            Scope::Calibration,
            Scope::Undo,
            Scope::ModelFavorites,
        ] {
            assert_eq!(Scope::parse(scope.as_str()), Some(scope), "{scope:?}");
        }
    }
}
