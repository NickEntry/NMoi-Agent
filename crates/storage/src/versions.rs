//! 消息版本（D135 的规则、D137 的施工图）。
//!
//! 一句话：**每条消息可以有多版回复**，每版存两组正文——模型原始输出（`origin_message`）
//! 与工具/编辑改过的那一份（`tooledit_message`）；`active_view` 记"上次看的是哪一组"。
//!
//! 三条设计上的取舍：
//!
//! 1. **`messages.content` 仍然是"当前显示的那一组"**。这样 `load_units` 的读路径一行都不用改，
//!    界面照旧渲染 `content`；切版本只是把选中的那一组写回 `content`。
//!    代价是同一份文本存两处，所以**所有写入都必须走本模块的方法**——别处直接 UPDATE
//!    `messages.content` 会让两处分叉，而分叉之后没人知道哪份是对的。
//! 2. `version_no` **永远是 1..=version_count 的连续整数**。删除版本后重新编号，
//!    这样 UI 上的 `n/n` 不需要再处理空洞。
//! 3. 每消息上限 [`MAX_VERSIONS`] 版，超了丢**最旧**的一版（丢的是旧，不是当前）。
//!    50 是 D252 定的：正常结束默认"留两版"，重试频繁的人会很快撞上 20，
//!    而撞上之后是静默丢最旧的——用户会觉得"我明明留了，怎么没了"。
//! 4. **用户编辑就地改这两份正文**（D152）：改原文就写 `origin_message`，改 AI 那份就写 `tooledit_message`，
//!    两组各改各的列，互不覆盖。v6 那套"另存一份 user_text"已经删掉了——一版只存得下一份覆盖层，
//!    改过一组再改另一组，前一次就没了。

use std::collections::HashMap;

use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::Part;
use rusqlite::{params, Transaction};

use crate::repo::StorageError;
use crate::sync::{Op, OpBody};
use crate::Storage;

/// 每消息最多保留多少版。超了丢最旧的那一版（当前显示的那一版永不丢）。
pub const MAX_VERSIONS: i64 = 50;

/// 这一版现在显示的是哪一组正文。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VersionView {
    Raw,
    Edited,
}

impl VersionView {
    pub fn as_str(self) -> &'static str {
        match self {
            VersionView::Raw => "raw",
            VersionView::Edited => "edited",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "raw" => Some(VersionView::Raw),
            "edited" => Some(VersionView::Edited),
            _ => None,
        }
    }
}

/// 一版的元信息（不含正文：列表页只需要知道"几版、哪版、什么颜色"）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageVersion {
    pub version_no: i64,
    pub active: bool,
    /// 被**工具/AI** 改过。决定 UI 上那个数字的颜色（白 = 没有，蓝/红 = 有）。
    ///
    /// 注意：**用户编辑不会把它置 1**（D148）。用户改的是"他看到的那一份"，
    /// 存在 `user_text` 里，颜色不受影响。
    pub edited_by_tool: bool,
    pub view: VersionView,
    pub created_at: i64,
}

/// 列表结果：总数 + 当前版号 + 每版元信息。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VersionList {
    pub count: i64,
    pub active: i64,
    pub versions: Vec<MessageVersion>,
    /// **当前版、当前视图下应当显示的正文**（`shown_text` 算出来的那一份）。
    ///
    /// 给界面「编辑」用：预填的东西必须与屏幕上显示的是同一份，
    /// 否则就会出现"看着改后、编辑框里是原文，存完正文又变成他打的那份"（2026-10-26 报）。
    /// 让界面自己按 raw/edited 去拼，等于在 Kotlin 里再实现一遍显示规则——两份规则迟早分叉。
    pub shown: String,
}

impl Storage {
    /// 记一版**新生成的**回复（重新生成时调用，前提是"消息版本"开关是开的）。
    ///
    /// - 第一次调用会建第 1 版，并把 `content` 设成它；
    /// - 之后再调用就追加，成为新的当前版；
    /// - 超过 [`MAX_VERSIONS`] 时丢最旧的一版——但**不丢当前版**。
    ///
    /// 返回 `(新的版号, 当前总版数)`。
    /// 存一版正文（不带思考）。等价于 [`Storage::save_generated_version_with`] 的 `None`。
    pub fn save_generated_version(
        &mut self,
        message_id: &MessageId,
        origin_message: &str,
    ) -> Result<(i64, i64), StorageError> {
        self.save_generated_version_with(message_id, origin_message, None)
    }

    /// 存一版正文 + 思考（D250）。思考跟着版本走：只换正文不换思考，
    /// 屏幕上就是"新话 + 上一版的思考"。
    pub fn save_generated_version_with(
        &mut self,
        message_id: &MessageId,
        origin_message: &str,
        reasoning: Option<&str>,
    ) -> Result<(i64, i64), StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        let exists: bool = tx
            .query_row("SELECT 1 FROM messages WHERE id = ?1", [&id], |row| {
                row.get::<_, i64>(0)
            })
            .is_ok();
        if !exists {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message_id} 不存在，不能记版本"
            )));
        }

        let result = push_version(&tx, &id, origin_message, reasoning)?;
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(result)
    }

    /// 重试：把这一轮的正文**追加**成一版，旧的那一版留着（D185）。
    ///
    /// 与 [`Storage::save_generated_version`] 的区别只有一处，但很要紧：
    /// 那条是"第一次生成"（消息里还没有版本行，正文就是这次的结果）；
    /// 这条是"重试"——消息里**已经有**一份旧回答，不先把旧正文落成第 1 版，
    /// 它就被新回答顶掉了，用户按 `<2/2>` 往回切会切到一片空白。
    pub fn append_generated_version(
        &mut self,
        message_id: &MessageId,
        text: &str,
    ) -> Result<(i64, i64), StorageError> {
        self.append_generated_version_with(message_id, text, None)
    }

    /// 追加一版（重试），带思考（D250）。
    pub fn append_generated_version_with(
        &mut self,
        message_id: &MessageId,
        text: &str,
        reasoning: Option<&str>,
    ) -> Result<(i64, i64), StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        seed_first_version(&tx, &id)?;
        let result = push_version(&tx, &id, text, reasoning)?;
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(result)
    }

    /// 把某一版标成"被工具编辑过"，并写下编辑后的正文。
    ///
    /// 这一条消息还没记过版本时，**先把它现在的正文落成第 1 版**再标
    /// （真机上"工具编辑"对绝大多数消息都是可点的，而绝大多数消息没有版本行）。
    ///
    /// 只有 `active_view = 'edited'` 的那一版才需要同步 `messages.content`——
    /// 别的版本改内容不该影响屏幕上正显示的东西。
    pub fn mark_version_edited(
        &mut self,
        message_id: &MessageId,
        version_no: i64,
        tooledit_message: &str,
    ) -> Result<(), StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        seed_first_version(&tx, &id)?;
        let changed = tx.execute(
            "UPDATE message_versions
             SET tooledit_message = ?1, edited_by_tool = 1
             WHERE message_id = ?2 AND version_no = ?3",
            params![tooledit_message, id, version_no],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message_id} 没有第 {version_no} 版"
            )));
        }
        let showing_edited: Option<i64> = tx
            .query_row(
                "SELECT 1 FROM messages WHERE id = ?1 AND version_active = ?2
                   AND EXISTS (
                       SELECT 1 FROM message_versions
                       WHERE message_id = ?1 AND version_no = ?2 AND active_view = 'edited'
                   )",
                params![id, version_no],
                |row| row.get(0),
            )
            .ok();
        if showing_edited.is_some() {
            crate::parts::set_part_text(&tx, &id, "text", tooledit_message)?;
        }
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(())
    }

    /// 覆盖**当前这一版**的正文（D185："允许生成新版本"关着时走这条）。
    ///
    /// 不新增版本、不动别的版本：改的是用户眼前这一份。改哪一组跟手动编辑同一套规则——
    /// 显示原文就改 `origin_message`，显示红字就改 `tooledit_message`。
    ///
    /// 为什么不用 `save_generated_version` 顺手做完：那条会 +1 版并把"现在"顶到最前，
    /// 而开关的语义恰恰是"别留下上一版"。两件事分开写，读代码的人不会搞混。
    pub fn overwrite_message_text(
        &mut self,
        message_id: &MessageId,
        text: &str,
    ) -> Result<(), StorageError> {
        self.overwrite_message_text_with(message_id, text, None)
    }

    /// 覆盖当前版（带思考，D250）。
    pub fn overwrite_message_text_with(
        &mut self,
        message_id: &MessageId,
        text: &str,
        reasoning: Option<&str>,
    ) -> Result<(), StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        seed_first_version(&tx, &id)?;
        let (active, view): (i64, String) = tx
            .query_row(
                "SELECT m.version_active, v.active_view
                 FROM messages m JOIN message_versions v
                   ON v.message_id = m.id AND v.version_no = m.version_active
                 WHERE m.id = ?1",
                [&id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .map_err(|_| StorageError::Inconsistent(format!("消息 {message_id} 没有当前版")))?;
        if view == "edited" {
            tx.execute(
                "UPDATE message_versions SET tooledit_message = ?1
                 WHERE message_id = ?2 AND version_no = ?3",
                params![text, id, active],
            )?;
        } else {
            tx.execute(
                "UPDATE message_versions SET origin_message = ?1
                 WHERE message_id = ?2 AND version_no = ?3",
                params![text, id, active],
            )?;
        }
        tx.execute(
            "UPDATE message_versions SET reasoning = ?1
             WHERE message_id = ?2 AND version_no = ?3",
            params![reasoning, id, active],
        )?;
        tx.execute(
            "UPDATE messages SET tokens = ?1, revision = revision + 1 WHERE id = ?2",
            params![nmoi_core::estimate_tokens(text), id],
        )?;
        crate::parts::set_part_text(&tx, &id, "text", text)?;
        crate::parts::set_part_text(&tx, &id, "reasoning", reasoning.unwrap_or_default())?;
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(())
    }

    /// 列出每一版的元信息。
    pub fn list_message_versions(
        &self,
        message_id: &MessageId,
    ) -> Result<VersionList, StorageError> {
        let id = message_id.to_string();
        let (count, active): (i64, i64) = self.conn.query_row(
            "SELECT version_count, version_active FROM messages WHERE id = ?1",
            [&id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;

        let mut stmt = self.conn.prepare(
            "SELECT version_no, edited_by_tool, active_view, created_at
             FROM message_versions WHERE message_id = ?1 ORDER BY version_no",
        )?;
        let rows = stmt.query_map([&id], |row| {
            let version_no: i64 = row.get(0)?;
            let edited: i64 = row.get(1)?;
            let view: String = row.get(2)?;
            Ok(MessageVersion {
                version_no,
                active: version_no == active,
                edited_by_tool: edited != 0,
                view: VersionView::parse(&view).unwrap_or(VersionView::Raw),
                created_at: row.get(3)?,
            })
        })?;
        let versions = rows.collect::<Result<Vec<_>, _>>()?;
        // 当前版当前视图该显示的正文：与 `switch_message_version` 用同一个函数算，
        // 不在这里另写一份"看 edited 就取 tooledit_message"。
        let shown = match versions.iter().find(|version| version.active) {
            None => String::new(),
            Some(current) => {
                let (raw, edited) = self.conn.query_row(
                    "SELECT origin_message, tooledit_message FROM message_versions
                     WHERE message_id = ?1 AND version_no = ?2",
                    params![id, current.version_no],
                    |row| Ok((row.get::<_, String>(0)?, row.get::<_, Option<String>>(1)?)),
                )?;
                shown_text(&raw, edited.as_deref(), current.view)
            }
        };
        Ok(VersionList {
            count,
            active,
            versions,
            shown,
        })
    }

    /// 切到某一版的某一组正文，返回**切换后应该显示的正文**。
    ///
    /// 没被编辑过的版本只有一组正文，传 `Edited` 会被降级成 `Raw`（不报错：
    /// 界面上的"点数字切换"本来就只在蓝/红两态下有效）。
    pub fn switch_message_version(
        &mut self,
        message_id: &MessageId,
        version_no: i64,
        view: VersionView,
    ) -> Result<String, StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        let (edited, edited_by_tool) = tx
            .query_row(
                "SELECT tooledit_message, edited_by_tool
                 FROM message_versions WHERE message_id = ?1 AND version_no = ?2",
                params![id, version_no],
                |row| Ok((row.get::<_, Option<String>>(0)?, row.get::<_, i64>(1)?)),
            )
            .map_err(|_| {
                StorageError::Inconsistent(format!("消息 {message_id} 没有第 {version_no} 版"))
            })?;

        let effective = if edited_by_tool == 0 || edited.is_none() {
            VersionView::Raw
        } else {
            view
        };
        tx.execute(
            "UPDATE message_versions SET active_view = ?1 WHERE message_id = ?2 AND version_no = ?3",
            params![effective.as_str(), id, version_no],
        )?;
        // 切版本 = 连思考一起切（D250）：只换正文的话，屏幕上会是"这一版的话 + 上一版的思考"。
        tx.execute(
            "UPDATE messages SET version_active = ?1 WHERE id = ?2",
            params![version_no, id],
        )?;
        let text = apply_version(&tx, &id, version_no, effective)?;
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(text)
    }

    /// **用户**改这一版的正文——**就地改那一组**（D152）。
    ///
    /// 改哪一组取决于这一版现在显示哪一组：显示原文就写 `origin_message`，显示 AI 改后那份就写
    /// `tooledit_message`。两组各改各的列，所以"改红字"不会让"蓝字"回到最初的版本，反之亦然
    /// （v6 的覆盖层做不到这件事，用户 2026-10-26 报的就是这个）。
    ///
    /// 颜色不受影响：`edited_by_tool` 一个字节都不动——它只表示"这一版被 AI 改过"（D148）。
    ///
    /// 还没记过版本的消息先落第 1 版，理由同 [`Self::mark_version_edited`]。
    ///
    /// 返回改完之后应当显示的正文。
    pub fn user_edit_version(
        &mut self,
        message_id: &MessageId,
        version_no: i64,
        text: &str,
    ) -> Result<String, StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        seed_first_version(&tx, &id)?;
        let (edited_by_tool, active_view): (i64, String) = tx
            .query_row(
                "SELECT edited_by_tool, active_view FROM message_versions
                 WHERE message_id = ?1 AND version_no = ?2",
                params![id, version_no],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .map_err(|_| {
                StorageError::Inconsistent(format!("消息 {message_id} 没有第 {version_no} 版"))
            })?;
        // 没被工具改过的版本只有一组正文，用户改的就是那一组。
        let target = if edited_by_tool == 0 {
            VersionView::Raw
        } else {
            VersionView::parse(&active_view).unwrap_or(VersionView::Raw)
        };
        // 就地改：改哪一组写哪一组，另一组一个字节都不动。
        let column = match target {
            VersionView::Raw => "origin_message",
            VersionView::Edited => "tooledit_message",
        };
        tx.execute(
            &format!(
                "UPDATE message_versions SET {column} = ?1 WHERE message_id = ?2 AND version_no = ?3"
            ),
            params![text, id, version_no],
        )?;
        let showing: Option<i64> = tx
            .query_row(
                "SELECT version_active FROM messages WHERE id = ?1",
                [&id],
                |row| row.get(0),
            )
            .ok();
        if showing == Some(version_no) {
            crate::parts::set_part_text(&tx, &id, "text", text)?;
        }
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok(text.to_string())
    }

    /// 切到某一版，**视图沿用这一版自己记住的那个**（`active_view`）。
    ///
    /// UI 上按 `<` / `>` 翻版本时用这个：把当前这一版的"原文/编辑后"状态硬套到邻居上，
    /// 会让用户看到"我明明点的是上一版，它却跳到了编辑态"。
    pub fn switch_message_version_remembered(
        &mut self,
        message_id: &MessageId,
        version_no: i64,
    ) -> Result<String, StorageError> {
        let view: String = self.conn.query_row(
            "SELECT active_view FROM message_versions WHERE message_id = ?1 AND version_no = ?2",
            params![message_id.to_string(), version_no],
            |row| row.get(0),
        )?;
        let view = VersionView::parse(&view).unwrap_or(VersionView::Raw);
        self.switch_message_version(message_id, version_no, view)
    }

    /// 删一版（`version_no > 0`）。只剩一版时拒绝——删到零版等于删消息，
    /// 而那件事归 [`Self::delete_message`]（D152：删除版本与删除消息是两件事，不混）。
    ///
    /// 返回 `(剩余版数, 当前版号, 当前应显示的正文)`。
    pub fn delete_message_version(
        &mut self,
        message_id: &MessageId,
        version_no: i64,
    ) -> Result<(i64, i64, String), StorageError> {
        if version_no <= 0 {
            return Err(StorageError::Inconsistent(
                "删一版要传 1 起的版号；删整条消息走 delete_message".to_string(),
            ));
        }
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        let (count, active): (i64, i64) = tx
            .query_row(
                "SELECT version_count, version_active FROM messages WHERE id = ?1",
                [&id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .map_err(|_| StorageError::Inconsistent(format!("消息 {message_id} 不存在")))?;

        if count <= 1 {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message_id} 只剩一版，删了就等于删消息（用「删除这条消息」）"
            )));
        }

        let changed = tx.execute(
            "DELETE FROM message_versions WHERE message_id = ?1 AND version_no = ?2",
            params![id, version_no],
        )?;
        if changed == 0 {
            return Err(StorageError::Inconsistent(format!(
                "消息 {message_id} 没有第 {version_no} 版"
            )));
        }

        renumber(&tx, &id)?;
        let new_count: i64 = tx.query_row(
            "SELECT COUNT(*) FROM message_versions WHERE message_id = ?1",
            [&id],
            |row| row.get(0),
        )?;
        // 当前版落在哪个新编号上：删的是前面的版本就往前挪，否则原样。
        let new_active = if version_no < active {
            (active - 1).max(1)
        } else {
            active.min(new_count)
        };

        let view: String = tx.query_row(
            "SELECT active_view FROM message_versions
             WHERE message_id = ?1 AND version_no = ?2",
            params![id, new_active],
            |row| row.get(0),
        )?;

        tx.execute(
            "UPDATE messages SET version_count = ?1, version_active = ?2 WHERE id = ?3",
            params![new_count, new_active, id],
        )?;
        let displayed = apply_version(
            &tx,
            &id,
            new_active,
            VersionView::parse(&view).unwrap_or(VersionView::Raw),
        )?;
        tx.commit()?;
        self.emit_version_op(message_id);
        Ok((new_count, new_active, displayed))
    }

    /// **删掉这条消息所在的整个单元**（D152 / D153）：正文、版本记录、编辑审计一起没。
    ///
    /// 「更多 → 删除这条消息（含所有版本）」走这一条。删的是**单元**不是单条：
    /// 工具往返是 `assistant(tool_calls) + 全部 tool_result` 的整体，只删半边会留下
    /// `unpaired_tool_call` 这种非法序列（L3 校验会报，模型也看不懂）。用户点的是"这条消息"，
    /// 它和它的工具结果本来就是一件事，所以整单元一起走（2026-10-26 定）。
    ///
    /// 返回删掉几条消息（> 1 说明这条消息带着工具往返，界面要把这层说出来）。
    pub fn delete_message(&mut self, message_id: &MessageId) -> Result<usize, StorageError> {
        self.ensure_writable(message_id.session())?;
        let tx = self.conn.transaction()?;
        let id = message_id.to_string();
        let unit_id: String = tx
            .query_row("SELECT unit_id FROM messages WHERE id = ?1", [&id], |row| {
                row.get(0)
            })
            .map_err(|_| StorageError::Inconsistent(format!("消息 {message_id} 不存在")))?;
        let siblings: Vec<String> = {
            let mut stmt = tx.prepare("SELECT id FROM messages WHERE unit_id = ?1")?;
            let rows = stmt.query_map([&unit_id], |row| row.get::<_, String>(0))?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        for sibling in &siblings {
            tx.execute(
                "DELETE FROM message_versions WHERE message_id = ?1",
                [sibling],
            )?;
            tx.execute("DELETE FROM edits WHERE message_id = ?1", [sibling])?;
        }
        tx.execute("DELETE FROM messages WHERE unit_id = ?1", [&unit_id])?;
        tx.commit()?;
        if self.sync_dir.is_some() {
            self.emit_op(Op::new(
                &self.device,
                OpBody::UnitDelete {
                    session: message_id.session().to_string(),
                    unit_id,
                },
            ));
        }
        Ok(siblings.len())
    }
}

/// 一条消息的版本概要（列表渲染用）：几版、当前第几版、当前看哪一组、有没有被编辑过。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VersionBrief {
    pub count: i64,
    pub active: i64,
    pub view: VersionView,
    pub edited_by_tool: bool,
}

impl Storage {
    /// 整个会话的版本概要，按消息 id 索引。
    ///
    /// 为什么整会话一次查完、而不是每条消息查一次：`load_units` 一次给几十上百条消息，
    /// 逐条查会变成 N+1 次 SQL——真机上就是滚动一顿一顿的来源。
    ///
    /// 只返回 `version_count > 0` 的消息：没版本的消息（绝大多数）不该出现在结果里，
    /// 调用方拿不到就等于"没有版本"，与 `count = 0` 同义。
    pub fn version_index(
        &self,
        session: SessionId,
    ) -> Result<HashMap<String, VersionBrief>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT m.id, m.version_count, m.version_active,
                    COALESCE(v.edited_by_tool, 0), COALESCE(v.active_view, 'raw')
             FROM messages m
             LEFT JOIN message_versions v
                    ON v.message_id = m.id AND v.version_no = m.version_active
             WHERE m.conv_id = ?1 AND m.version_count > 0",
        )?;
        let rows = stmt.query_map([session.to_string()], |row| {
            let id: String = row.get(0)?;
            let count: i64 = row.get(1)?;
            let active: i64 = row.get(2)?;
            let edited: i64 = row.get(3)?;
            let view: String = row.get(4)?;
            Ok((
                id,
                VersionBrief {
                    count,
                    active,
                    view: VersionView::parse(&view).unwrap_or(VersionView::Raw),
                    edited_by_tool: edited != 0,
                },
            ))
        })?;
        let mut out = HashMap::new();
        for row in rows {
            let (id, brief) = row?;
            out.insert(id, brief);
        }
        Ok(out)
    }
}

/// 某一版在某个视图下应当显示的正文。
///
/// 只有两组，`origin_message` 与 `tooledit_message`（D152：用户编辑就地改这两列，不再有覆盖层）。
/// `Edited` 视图在没被工具改过时降级成原文——那是"只有一组正文"的正常情况。
fn shown_text(raw: &str, edited: Option<&str>, view: VersionView) -> String {
    match view {
        VersionView::Raw => raw.to_string(),
        VersionView::Edited => edited.unwrap_or(raw).to_string(),
    }
}

/// 就地改块之后，把**当前版**的快照对齐到消息现状（D259 那条「一版 = 这条消息全部块」）。
///
/// 为什么要有它：正文改写会走 `tooledit_message`（红色那份），而**工具块 / 思考块的改**
/// 以前只写 `message_parts`、不动版本。后果藏得很深——切到别的版本再切回来，
/// `apply_version` 拿 `parts_json` 铺块，刚改的工具参数就被旧快照顶回去了。
/// 用户在界面上看到的是"我改过，过了一会儿它自己变回来了"。
///
/// 没有版本行的消息直接跳过：这时"切版本"根本不成立（`version_count = 0`，界面上也没有 `n/n`），
/// 凭空造一版反而是伪造历史。
pub(crate) fn sync_active_snapshot(
    tx: &Transaction<'_>,
    message_id: &str,
) -> Result<(), StorageError> {
    let active: Option<i64> = tx
        .query_row(
            "SELECT version_active FROM messages WHERE id = ?1",
            [message_id],
            |row| row.get(0),
        )
        .ok();
    let Some(active) = active.filter(|no| *no > 0) else {
        return Ok(());
    };
    let parts = crate::parts::snapshot_of(tx, message_id)?;
    let reasoning = crate::parts::reasoning_of(tx, message_id)?;
    tx.execute(
        "UPDATE message_versions SET parts_json = ?1, reasoning = ?2
         WHERE message_id = ?3 AND version_no = ?4",
        params![parts, reasoning, message_id, active],
    )?;
    Ok(())
}

/// 一条消息还没记过版本时，把它现在的正文落成第 1 版。
///
/// 为什么放在写入路径里、而不是要求调用方先 seed：真机上「编辑」「工具编辑」对**绝大多数
/// 消息**都是可点的，而绝大多数消息没有任何版本行——不自动补，用户看到的就是
/// `工具编辑失败：… 消息 xxx 没有第 1 版`（2026-10-26 报，截图里就是这个）。
///
/// `origin_message` 取 `messages.content`（**当前显示的那一份**），所以调用方传进来的是"改后"，
/// 原文也不会被它顶掉。返回是否真的补了一版（测试用）。
pub(crate) fn seed_first_version(
    tx: &Transaction<'_>,
    message_id: &str,
) -> Result<bool, StorageError> {
    let count: i64 = tx
        .query_row(
            "SELECT version_count FROM messages WHERE id = ?1",
            [message_id],
            |row| row.get(0),
        )
        .map_err(|_| StorageError::Inconsistent(format!("消息 {message_id} 不存在")))?;
    let content = crate::parts::text_of(tx, message_id)?;
    if count > 0 {
        return Ok(false);
    }
    // 一版 = 这条消息全部块（D258）：先把它现在这一份存下来，切回来才回得到眼前这样。
    let parts = crate::parts::snapshot_of(tx, message_id)?;
    tx.execute(
        "INSERT INTO message_versions(message_id, version_no, origin_message, tooledit_message,
                                      edited_by_tool, active_view, created_at, parts_json)
         VALUES (?1, 1, ?2, NULL, 0, 'raw', ?3, ?4)",
        params![message_id, content, crate::validate::now_ms(), parts],
    )?;
    tx.execute(
        "UPDATE messages SET version_count = 1, version_active = 1 WHERE id = ?1",
        [message_id],
    )?;
    Ok(true)
}

/// 追加一版并让它成为当前版。调用方负责事务与"要不要先 seed"。
fn push_version(
    tx: &Transaction<'_>,
    id: &str,
    origin_message: &str,
    reasoning: Option<&str>,
) -> Result<(i64, i64), StorageError> {
    let current: i64 = tx.query_row(
        "SELECT version_count FROM messages WHERE id = ?1",
        [id],
        |row| row.get(0),
    )?;
    let next = current + 1;
    // 新的一版 = 这一轮全部块。重试是把**整轮**换掉：旧的工具块跟着旧版本走，
    // 不留在新版本里（否则屏幕上就是"新正文 + 上一轮的工具"）。
    let parts = crate::parts::snapshot(&version_parts(origin_message, reasoning))?;
    tx.execute(
        "INSERT INTO message_versions(message_id, version_no, origin_message, tooledit_message,
                                      edited_by_tool, active_view, created_at, reasoning, parts_json)
         VALUES (?1, ?2, ?3, NULL, 0, 'raw', ?4, ?5, ?6)",
        params![
            id,
            next,
            origin_message,
            crate::validate::now_ms(),
            reasoning,
            parts
        ],
    )?;

    // 超上限：丢最旧的一版（当前这一版刚插入，永远不会是被丢的那个）。
    let mut count = next;
    if count > MAX_VERSIONS {
        tx.execute(
            "DELETE FROM message_versions
             WHERE message_id = ?1 AND version_no = (
                 SELECT MIN(version_no) FROM message_versions WHERE message_id = ?1
             )",
            [id],
        )?;
        renumber(tx, id)?;
        count = MAX_VERSIONS;
    }

    // `next` 可能因为重编号变了：新插入的那一版现在在最后。
    let active: i64 = tx.query_row(
        "SELECT MAX(version_no) FROM message_versions WHERE message_id = ?1",
        [id],
        |row| row.get(0),
    )?;
    // 思考跟着这一版走（D250）：`NULL` = 这一版没有思考，那就把旧的那份清掉——
    // 留着它，屏幕上就是"新正文 + 旧思考"。
    tx.execute(
        "UPDATE messages SET version_count = ?1, version_active = ?2 WHERE id = ?3",
        params![count, active, id],
    )?;
    crate::parts::write_part_list(tx, id, &version_parts(origin_message, reasoning))?;
    Ok((active, count))
}

/// 一版的块：思考（有的话）+ 正文。新生成的版本没有工具块。
fn version_parts(text: &str, reasoning: Option<&str>) -> Vec<Part> {
    let mut parts = Vec::new();
    if let Some(reasoning) = reasoning.filter(|text| !text.trim().is_empty()) {
        parts.push(Part::Reasoning {
            id: "p1".to_string(),
            text: reasoning.to_string(),
            signature: None,
            digest: None,
        });
    }
    if !text.is_empty() {
        let id = if parts.is_empty() { "p1" } else { "p2" };
        parts.push(Part::Text {
            id: id.to_string(),
            text: text.to_string(),
        });
    }
    parts
}

/// 把某一版的块换回消息上，再按视图铺正文。
///
/// `parts_json` 只管**其余那几块**（工具 / 图片 / 通知）：正文与思考仍以两列为准，
/// 所以这里恢复完块之后还要把视图那一份正文写回去。
fn apply_version(
    tx: &Transaction<'_>,
    id: &str,
    version_no: i64,
    view: VersionView,
) -> Result<String, StorageError> {
    let (raw, edited, edited_by_tool, reasoning, parts_json): (
        String,
        Option<String>,
        i64,
        Option<String>,
        Option<String>,
    ) = tx.query_row(
        "SELECT origin_message, tooledit_message, edited_by_tool, reasoning, parts_json
         FROM message_versions WHERE message_id = ?1 AND version_no = ?2",
        params![id, version_no],
        |row| {
            Ok((
                row.get(0)?,
                row.get(1)?,
                row.get(2)?,
                row.get(3)?,
                row.get(4)?,
            ))
        },
    )?;
    if let Some(json) = parts_json.as_deref() {
        let effective = if edited_by_tool == 0 || edited.is_none() {
            VersionView::Raw
        } else {
            view
        };
        let text = shown_text(&raw, edited.as_deref(), effective);
        // 一版 = 一整轮（D263）：快照里是这一轮的全部消息，整轮换回来。
        if let Some(messages) = crate::turnreplace::restore_turn(json)? {
            let landed = crate::turnreplace::restore_turn_rows(tx, id, version_no, messages)?;
            // 视图那一份正文仍以两列为准（用户编辑过的那一组可能和快照不同）。
            crate::parts::set_part_text(tx, &landed.to_string(), "text", &text)?;
            crate::parts::set_part_text(
                tx,
                &landed.to_string(),
                "reasoning",
                reasoning.as_deref().unwrap_or_default(),
            )?;
            return Ok(text);
        }
        let parts = crate::parts::restore(json)?;
        crate::parts::write_part_list(tx, id, &parts)?;
    }
    let effective = if edited_by_tool == 0 || edited.is_none() {
        VersionView::Raw
    } else {
        view
    };
    let text = shown_text(&raw, edited.as_deref(), effective);
    crate::parts::set_part_text(tx, id, "text", &text)?;
    crate::parts::set_part_text(
        tx,
        id,
        "reasoning",
        reasoning.as_deref().unwrap_or_default(),
    )?;
    Ok(text)
}

/// 把版本号重新压成 1..=n（删过之后会留空洞，而 UI 的 `n/n` 不该看到空洞）。
///
/// 先挪到 `1_000_000 + idx` 再挪回 `idx + 1`：`UNIQUE(message_id, version_no)` 会在
/// 直接改写时撞车（1→2 时 2 还在），两步走能绕开。
fn renumber(tx: &Transaction<'_>, message_id: &str) -> Result<(), rusqlite::Error> {
    let ids: Vec<i64> = {
        let mut stmt = tx
            .prepare("SELECT id FROM message_versions WHERE message_id = ?1 ORDER BY version_no")?;
        let rows = stmt.query_map([message_id], |row| row.get(0))?;
        rows.collect::<Result<Vec<_>, _>>()?
    };
    for (idx, row_id) in ids.iter().enumerate() {
        tx.execute(
            "UPDATE message_versions SET version_no = ?1 WHERE id = ?2",
            params![1_000_000 + idx as i64, row_id],
        )?;
    }
    for (idx, row_id) in ids.iter().enumerate() {
        tx.execute(
            "UPDATE message_versions SET version_no = ?1 WHERE id = ?2",
            params![idx as i64 + 1, row_id],
        )?;
    }
    Ok(())
}
