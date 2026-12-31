//! 单元级块编辑的落库（0.15f / D188）。
//!
//! 与 0.14y 的 [`Storage::apply_block_edit`] 的四处差别：
//!
//! 1. **一次调用可以改一条消息上的几块**，而且和删行、写 undo 日志在同一个事务里；
//! 2. **正文改写落红**：写 `tooledit_message` 并把这一版切到 `edited`，原文留在 `origin_message`；
//! 3. **工具对成对删**：调用消息与结果消息一起消失（单独删一边 = 孤儿，下一次请求直接 400）；
//! 4. **每条改动留一条 undo 日志**（`settings(scope="undo")`，存 before/after 原文，可导出），
//!    并按会话计数封顶（[`MAX_OPS_PER_SESSION`]）。
//!
//! 纯逻辑（校验、成对、算 before/after）在 `nmoi_core::edit::plan_ops`，这里只负责"写"。
//! 分层的理由：core 不依赖 storage，而事务、版本表、设置表都在这边。

use nmoi_core::edit::{message_tokens, plan_ops, BlockOp, BlockSelector, PlannedOp};
use nmoi_core::ids::{MessageId, SessionId, UnitId};
use nmoi_core::settings::DOC_VERSION;
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::repo::StorageError;
use crate::settings::Scope;
use crate::Storage;

/// 一个会话最多改几次（D184）。到顶了就停：模型无限改历史，用户最后会看不懂哪一版是真的。
pub const MAX_OPS_PER_SESSION: usize = 50;

/// 一条 undo 记录。
///
/// 存**原文**而不是哈希（用户选 3A）：界面上的"导出"要能拿到被改掉的那段字，
/// 只存哈希的话，这条日志除了证明"改过"什么也做不了。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UndoRecord {
    pub at: i64,
    pub session: String,
    pub message: String,
    pub unit: String,
    /// 中文块名（正文 / 思考块 / 工具参数 #N / 工具结果 #N）。
    pub block: String,
    pub before: String,
    /// 删除时是空串（`deleted = true`）。
    pub after: String,
    pub deleted: bool,
}

/// 一次单元级编辑的账本。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct UnitEditOutcome {
    /// 真的写进去的块数（不含"和原文一样"的那些）。
    pub written: usize,
    /// 删掉的消息行数（工具对 = 2）。
    pub removed: usize,
    /// 内容和现状一样、因此没写的块名。**要报出来**，否则"改了 3 处"和实际对不上。
    pub unchanged: Vec<String>,
    /// 写成功的块名，顺序与计划一致（界面提示行直接用）。
    pub blocks: Vec<String>,
    /// 摘掉的附件行数（B1：与块改动同一个事务）。
    pub detached: usize,
}

/// 一次提交里要摘掉的附件（B1）。
///
/// `detach` 真 = 只删库里那一行（旧版本还引用着那份文件）；假 = 行与文件一起删。
/// 文件不能靠 SQLite 回滚，所以事务只收路径，提交之后调用方再删。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AttachmentRemoval {
    pub id: String,
    pub detach: bool,
}

impl Storage {
    /// 一次单元级编辑：改块 / 删块 / 落红 / 写 undo，全在一个事务里。
    ///
    /// 任何一条校验不过（单元未闭合、块重复、工具块单边删、覆盖率不够）都**整批不动**：
    /// 半批落库之后，界面上是一半新一半旧，而模型那边已经报过"改好了"。
    pub fn apply_unit_edits(
        &mut self,
        message_id: &MessageId,
        ops: &[BlockOp],
    ) -> Result<UnitEditOutcome, StorageError> {
        self.apply_turn_edits(&[nmoi_core::edit::TurnEdit::blocks(
            message_id.clone(),
            ops.to_vec(),
        )])
    }

    /// **一次编辑横跨几条消息**（2026-11-26）：界面上的「编辑整条消息」要改的是屏幕上那一片——
    /// 折行（D258）之后一轮回答是几条消息，红框里有工具卡、思考、正文，它们不在同一条上。
    ///
    /// 仍然是一个事务：几条消息里只要有一条写不进去，整批回滚。理由与单条那条一样，
    /// 只是范围大了——"改了三段、只落了两段"在界面上看起来就像它自己改回去了一半。
    ///
    /// `groups` 里每条消息各算一份计划，全部算完才动库；同一条消息出现两次是调用方的错，
    /// 直接拒（两份计划各写一半，后一份会把前一份盖掉）。
    pub fn apply_turn_edits(
        &mut self,
        edits: &[nmoi_core::edit::TurnEdit],
    ) -> Result<UnitEditOutcome, StorageError> {
        Ok(self.apply_turn_edits_with(edits, &[])?.0)
    }

    /// 块改动 + 附件摘除，**一个事务**（B1）。
    ///
    /// 以前界面先提交正文、再逐个调 `detach_attachment`：正文失败时附件照样被删，
    /// 第二个附件失败时第一个已经没了，中间还夹着两次 `busy` 切换。
    /// 现在一次提交里全部校验、全部落库，事务成功之后才动盘上的文件。
    ///
    /// 返回 `(账本, 待删文件路径)`：文件不能靠 SQLite 回滚，所以只收集路径，
    /// 提交之后由调用方删——先删文件再提交，回滚了文件就回不来了。
    pub fn apply_turn_edits_with(
        &mut self,
        edits: &[nmoi_core::edit::TurnEdit],
        removals: &[AttachmentRemoval],
    ) -> Result<(UnitEditOutcome, Vec<String>), StorageError> {
        if edits.is_empty() && removals.is_empty() {
            return Err(StorageError::Inconsistent("没有给任何改动".into()));
        }
        let mut seen: Vec<&MessageId> = Vec::new();
        for nmoi_core::edit::TurnEdit { message: id, .. } in edits {
            if seen.contains(&id) {
                return Err(StorageError::Inconsistent(format!(
                    "同一条消息 {id} 在一次编辑里出现了两遍"
                )));
            }
            seen.push(id);
        }

        // 1) 每条消息各自算一份计划（**不动库**）。会话必须一致：跨会话的编辑没有意义，
        //    而且 undo 日志是按会话记的。
        // 单元在**开事务之前**读出来：`load_unit` 借的是 `&self`，而 `transaction()`
        // 拿的是 `&mut self`——两个借不能同时活着。顺带也把"读"和"写"分开，
        // 计划阶段一次读完，事务里只剩写。
        struct Step {
            message: MessageId,
            unit: nmoi_core::message::AtomicUnit,
            plan: nmoi_core::edit::UnitPlan,
            /// `Some` = 这条消息的工具块**整份换掉**（可以增删改名）。
            tools: Option<Vec<nmoi_core::edit::ToolSpec>>,
        }
        let mut steps: Vec<Step> = Vec::with_capacity(edits.len());
        let mut session: Option<SessionId> = None;
        let mut total_ops = 0usize;
        for nmoi_core::edit::TurnEdit {
            message: message_id,
            ops,
            tools,
        } in edits
        {
            let (unit_text, session_text): (String, String) = self
                .conn
                .query_row(
                    "SELECT unit_id, conv_id FROM messages WHERE id = ?1",
                    [message_id.to_string()],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .map_err(|_| {
                    StorageError::Inconsistent(format!("消息 {message_id} 不存在，没法编辑"))
                })?;
            let this_session = session_text
                .parse::<SessionId>()
                .map_err(|error| StorageError::Inconsistent(format!("会话 id 不合法：{error}")))?;
            match session {
                Some(known) if known != this_session => {
                    return Err(StorageError::Inconsistent(format!(
                        "一次编辑不能横跨两个会话（{known} / {this_session}）"
                    )))
                }
                Some(_) => {}
                None => session = Some(this_session),
            }
            let unit_id = unit_text
                .parse::<UnitId>()
                .map_err(|error| StorageError::Inconsistent(format!("单元 id 不合法：{error}")))?;
            let unit = self.load_unit(&unit_id)?;
            // 只改工具清单时 `ops` 是空的——`plan_ops` 会把空动作当成错误（"没有给任何改动"），
            // 而这一趟确实有活要干。所以空动作 + 有工具清单时直接给一份空计划。
            let plan = if ops.is_empty() && tools.is_some() {
                nmoi_core::edit::UnitPlan {
                    unit: unit.id.clone(),
                    ops: Vec::new(),
                    unchanged: Vec::new(),
                    remove_parts: Vec::new(),
                }
            } else {
                plan_ops(&unit, message_id, ops)
                    .map_err(|error| StorageError::Inconsistent(error.to_string()))?
            };
            total_ops += plan.ops.len();
            steps.push(Step {
                message: message_id.clone(),
                unit,
                plan,
                tools: tools.clone(),
            });
        }
        // 附件摘除：先核对归属（必须和这次编辑同一个会话），再和块改动一起进事务。
        let mut removal_rows: Vec<(String, Option<String>, bool)> = Vec::new();
        for item in removals {
            let found: Option<(String, Option<String>)> = self
                .conn
                .query_row(
                    "SELECT conv_id, path FROM attachments WHERE id = ?1",
                    [&item.id],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .optional()?;
            let Some((conv, path)) = found else {
                // 已经不在了：目标已经达成，不算错误。
                continue;
            };
            let this_session = conv
                .parse::<SessionId>()
                .map_err(|error| StorageError::Inconsistent(format!("会话 id 不合法：{error}")))?;
            match session {
                Some(known) if known != this_session => {
                    return Err(StorageError::Inconsistent(format!(
                        "附件 {} 属于另一个会话（{this_session}），不能和这里的编辑一起提交",
                        item.id
                    )))
                }
                Some(_) => {}
                None => session = Some(this_session),
            }
            removal_rows.push((item.id.clone(), path, item.detach));
        }
        let Some(session) = session else {
            return Ok((UnitEditOutcome::default(), Vec::new()));
        };

        // 上限在**动库之前**查：改到一半才发现超了，库里已经多了半批。
        // 只摘附件（没有块动作）不占这个额度。
        if total_ops > 0 {
            let used = self.undo_count(session)?;
            if used + total_ops > MAX_OPS_PER_SESSION {
                return Err(StorageError::Inconsistent(format!(
                    "这个会话已经改过 {used} 处（上限 {MAX_OPS_PER_SESSION} 处）：再改就先让用户确认"
                )));
            }
        }

        let mut outcome = UnitEditOutcome::default();
        for step in &steps {
            outcome
                .unchanged
                .extend(step.plan.unchanged.iter().cloned());
        }
        // 全部是"和原文一样"、也没有附件要摘：不算错误，但没有任何东西要写。
        if steps.iter().all(|step| {
            step.plan.ops.is_empty() && step.plan.remove_parts.is_empty() && step.tools.is_none()
        }) && removal_rows.is_empty()
        {
            return Ok((outcome, Vec::new()));
        }

        let at = crate::validate::now_ms();
        let tx = self.conn.transaction()?;

        for step in &steps {
            let id = &step.message;
            let plan = &step.plan;
            let unit = &step.unit;
            let unit_id = &unit.id;

            // 2) 按消息分组：同一条消息上的几块一次写完，避免同一行在一个事务里被写两遍。
            //    要删块的不进这一组（它们在第 4 步按 part id 摘）。
            let list: Vec<&PlannedOp> = plan.ops.iter().filter(|op| op.after.is_some()).collect();
            if !list.is_empty() || step.tools.is_some() {
                let mut message = unit
                    .messages
                    .iter()
                    .find(|message| &message.id == id)
                    .cloned()
                    .ok_or_else(|| StorageError::Inconsistent(format!("消息 {id} 不在单元里")))?;
                let tokens_before = message.tokens;
                let mut red: Option<String> = None;

                for op in &list {
                    match (&op.block, op.after.as_deref()) {
                        (BlockSelector::Output, Some(text)) => {
                            message.set_text(text);
                            if op.red {
                                red = Some(text.to_string());
                            }
                        }
                        (BlockSelector::Thinking, Some(text)) => {
                            message.set_reasoning(Some(text.to_string()));
                        }
                        (BlockSelector::Thinking, None) => message.set_reasoning(None),
                        (BlockSelector::ToolCall { index }, Some(text)) => {
                            if !message.set_tool_argument(*index, text) {
                                return Err(StorageError::Inconsistent(format!(
                                    "消息 {id} 没有第 {index} 个工具调用"
                                )));
                            }
                        }
                        (BlockSelector::ToolResult { .. }, Some(text)) => {
                            message.set_text(text);
                        }
                        (BlockSelector::Part { id: part, output }, Some(text)) => {
                            if !message.set_part_field(part, *output, text) {
                                return Err(StorageError::Inconsistent(format!(
                                    "消息 {id} 里没有 `{part}` 这一块（或者它没有输出）"
                                )));
                            }
                        }
                        (_, None) => {
                            return Err(StorageError::Inconsistent(format!(
                                "「{}」是删除，不该走改列这条路",
                                op.label
                            )))
                        }
                    }
                }
                // 工具块**整份重写**（2026-11-26）：可以多一条、少一条、改名。
                // 与块动作落在同一条消息、同一个事务里——分开写就会出现"正文改了、工具没改"的半批。
                // 注意：返回的是**审计行**（中文块名, 改之前, 改之后），三元组。
                // 传进去的 `list` 才是四元组（多了 note）。
                let tool_rows: Vec<(String, String, String)> = match &step.tools {
                    Some(specs) => {
                        let list: Vec<(String, String, String, Option<String>)> = specs
                            .iter()
                            .map(|spec| {
                                (
                                    spec.name.clone(),
                                    spec.arguments.clone(),
                                    spec.output.clone(),
                                    // 描述（D577）跟着一起换：这里是"整份替换"，
                                    // 界面提交的那一份里有什么就写什么。
                                    spec.note.clone(),
                                )
                            })
                            .collect();
                        message.replace_tools(&list)
                    }
                    None => Vec::new(),
                };

                message.revision = message.revision.saturating_add(1);
                message.tokens = message_tokens(&message);

                // 落红：**先**按原文 seed 第 1 版，再写 `tooledit_message`，
                // 最后才更新 `messages.content`。顺序反了原文就没了（seed 读的就是 content）。
                if let Some(text) = &red {
                    crate::versions::seed_first_version(&tx, &id.to_string())?;
                    let (count, active): (i64, i64) = tx.query_row(
                        "SELECT version_count, version_active FROM messages WHERE id = ?1",
                        [id.to_string()],
                        |row| Ok((row.get(0)?, row.get(1)?)),
                    )?;
                    if count == 0 || active == 0 {
                        return Err(StorageError::Inconsistent(format!(
                            "消息 {id} 的版本账本没建起来，正文不能落红"
                        )));
                    }
                    tx.execute(
                        "UPDATE message_versions
                         SET tooledit_message = ?1, edited_by_tool = 1, active_view = 'edited'
                         WHERE message_id = ?2 AND version_no = ?3",
                        params![text, id.to_string(), active],
                    )?;
                }

                let changed = tx.execute(
                    "UPDATE messages SET tokens = ?1, revision = ?2 WHERE id = ?3 AND conv_id = ?4",
                    params![
                        message.tokens,
                        message.revision,
                        id.to_string(),
                        session.to_string(),
                    ],
                )?;
                if changed == 0 {
                    return Err(StorageError::Inconsistent(format!(
                        "消息 {id} 不存在或不属于会话 {session}"
                    )));
                }
                crate::parts::write_parts(&tx, &message)?;
                // 改过的块要进当前版的快照（D259）：只写 `message_parts` 的话，
                // 切一次版本再切回来，刚改的工具参数会被旧快照顶回去。
                crate::versions::sync_active_snapshot(&tx, &id.to_string())?;

                // 3) 审计（`edits` 表）与 undo 日志：一块一行。
                for op in &list {
                    tx.execute(
                        "INSERT INTO edits(id, conv_id, unit_id, message_id, block, before_hash,
                                           after_hash, tokens_before, tokens_after, revision, at)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
                        params![
                            Uuid::now_v7().to_string(),
                            session.to_string(),
                            unit_id.to_string(),
                            id.to_string(),
                            op.label,
                            op.before_hash,
                            op.after_hash,
                            tokens_before,
                            message.tokens,
                            message.revision,
                            at,
                        ],
                    )?;
                    write_undo(&tx, session, unit_id, op, at)?;
                    outcome.blocks.push(op.label.clone());
                }
                outcome.written += list.len();

                // 工具清单的审计行：与块动作同一张表、同一条事务。
                for (label, before, after) in &tool_rows {
                    let row = PlannedOp {
                        message: id.clone(),
                        // 这一行只是账，`block` 用不到；标签由 `label` 决定。
                        block: BlockSelector::Output,
                        label: label.clone(),
                        before: before.clone(),
                        after: Some(after.clone()),
                        before_hash: nmoi_core::edit::digest(before),
                        after_hash: nmoi_core::edit::digest(after),
                        red: false,
                    };
                    tx.execute(
                        "INSERT INTO edits(id, conv_id, unit_id, message_id, block, before_hash,
                                           after_hash, tokens_before, tokens_after, revision, at)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
                        params![
                            Uuid::now_v7().to_string(),
                            session.to_string(),
                            unit_id.to_string(),
                            id.to_string(),
                            row.label,
                            row.before_hash,
                            row.after_hash,
                            tokens_before,
                            message.tokens,
                            message.revision,
                            at,
                        ],
                    )?;
                    write_undo(&tx, session, unit_id, &row, at)?;
                    outcome.blocks.push(row.label.clone());
                    outcome.written += 1;
                }
            }

            // 4) 删块：把 part 从消息里摘掉（同一块只摘一次）。
            //    以前工具对是两条消息，删的是行；现在调用与结果在同一块里，删的是块。
            let mut parts: Vec<String> = Vec::new();
            for op in plan.ops.iter().filter(|op| op.after.is_none()) {
                let message = unit
                    .messages
                    .iter()
                    .find(|message| message.id == op.message)
                    .ok_or_else(|| {
                        StorageError::Inconsistent(format!("消息 {} 不在单元里", op.message))
                    })?;
                let Some(part) = nmoi_core::edit::part_of(&op.block, message) else {
                    continue;
                };
                if !parts.contains(&part) {
                    parts.push(part);
                }
            }
            if !parts.is_empty() {
                let mut message = unit
                    .messages
                    .iter()
                    .find(|message| &message.id == id)
                    .cloned()
                    .ok_or_else(|| StorageError::Inconsistent(format!("消息 {id} 不在单元里")))?;
                message.remove_parts(&parts);
                outcome.removed += parts.len();
                // 摘空了就是一条空壳：整行删掉，不留"没有块的消息"（`Message::validate` 也拒）。
                if message.parts().is_empty() {
                    tx.execute(
                        "DELETE FROM message_versions WHERE message_id = ?1",
                        [id.to_string()],
                    )?;
                    tx.execute("DELETE FROM edits WHERE message_id = ?1", [id.to_string()])?;
                    tx.execute(
                        "DELETE FROM messages WHERE id = ?1 AND conv_id = ?2",
                        params![id.to_string(), session.to_string()],
                    )?;
                } else {
                    message.revision = message.revision.saturating_add(1);
                    message.tokens = message_tokens(&message);
                    tx.execute(
                        "UPDATE messages SET tokens = ?1, revision = ?2
                          WHERE id = ?3 AND conv_id = ?4",
                        params![
                            message.tokens,
                            message.revision,
                            id.to_string(),
                            session.to_string(),
                        ],
                    )?;
                    crate::parts::write_parts(&tx, &message)?;
                    crate::versions::sync_active_snapshot(&tx, &id.to_string())?;
                }
            }
            for op in plan.ops.iter().filter(|op| op.after.is_none()) {
                tx.execute(
                    "INSERT INTO edits(id, conv_id, unit_id, message_id, block, before_hash,
                                       after_hash, tokens_before, tokens_after, revision, at)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
                    params![
                        Uuid::now_v7().to_string(),
                        session.to_string(),
                        unit_id.to_string(),
                        op.message.to_string(),
                        op.label,
                        op.before_hash,
                        op.after_hash,
                        message_tokens(
                            unit.messages
                                .iter()
                                .find(|message| message.id == op.message)
                                .expect("上面已经确认过这条消息存在")
                        ),
                        0i64,
                        0u32,
                        at,
                    ],
                )?;
                write_undo(&tx, session, unit_id, op, at)?;
                outcome.blocks.push(op.label.clone());
            }
        }

        // 5) 附件摘除：行跟块改动同一个事务；要删的文件只记路径，提交之后再说。
        let mut cleanup: Vec<String> = Vec::new();
        for (id, path, detach) in &removal_rows {
            let changed = tx.execute("DELETE FROM attachments WHERE id = ?1", [id])?;
            if changed == 0 {
                return Err(StorageError::Inconsistent(format!(
                    "附件 {id} 在提交前已经不在库里了"
                )));
            }
            outcome.detached += 1;
            if !*detach {
                cleanup.extend(path.clone());
            }
        }

        tx.commit()?;
        Ok((outcome, cleanup))
    }

    /// 这个会话已经记了多少条 undo（= 改过多少处）。每会话上限就靠它数。
    pub fn undo_count(&self, session: SessionId) -> Result<usize, StorageError> {
        let prefix = format!("{session}/");
        Ok(self
            .list_docs(Scope::Undo)?
            .into_iter()
            .filter(|(key, _)| key.starts_with(&prefix))
            .count())
    }

    /// 这个会话的 undo 日志，**最近的在前**。界面上的"导出"与"看看改了什么"都用它。
    pub fn undo_log(&self, session: SessionId) -> Result<Vec<(String, UndoRecord)>, StorageError> {
        let prefix = format!("{session}/");
        let mut out = Vec::new();
        for (key, doc) in self.list_docs(Scope::Undo)? {
            if !key.starts_with(&prefix) {
                continue;
            }
            match serde_json::from_str::<UndoRecord>(&doc.payload) {
                Ok(record) => out.push((key, record)),
                // 坏掉的一条不该让整页打不开：宁可少一条，也不把下载按钮变成报错。
                Err(_) => continue,
            }
        }
        Ok(out)
    }
}

/// 写一条 undo 日志（走事务里的 `tx`，不能回头用 `self.conn`：那会把事务卡死）。
fn write_undo(
    tx: &rusqlite::Transaction<'_>,
    session: SessionId,
    unit: &UnitId,
    op: &PlannedOp,
    at: i64,
) -> Result<(), StorageError> {
    let key = format!("{session}/{}", Uuid::now_v7());
    let record = UndoRecord {
        at,
        session: session.to_string(),
        message: op.message.to_string(),
        unit: unit.to_string(),
        block: op.label.clone(),
        before: op.before.clone(),
        after: op.after.clone().unwrap_or_default(),
        deleted: op.after.is_none(),
    };
    let payload = serde_json::to_string(&record)
        .map_err(|error| StorageError::Inconsistent(format!("undo 日志序列化失败: {error}")))?;
    tx.execute(
        "INSERT INTO settings (scope, doc_key, doc_version, payload, updated_at)
         VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT(scope, doc_key) DO UPDATE SET
             doc_version = excluded.doc_version,
             payload = excluded.payload,
             updated_at = excluded.updated_at",
        params![Scope::Undo.as_str(), key, DOC_VERSION, payload, at],
    )?;
    Ok(())
}
