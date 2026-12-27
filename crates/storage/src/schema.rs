//! SQLite schema v1（设计文档 §4.3）。
//!
//! `PRAGMA` 在 `open` 时设置，不写进 DDL：WAL 是连接级行为，放 DDL 里会产生
//! "迁移脚本改了库的日志模式"这种副作用。

pub const SCHEMA_V1: &str = r#"
CREATE TABLE conversations (
    id             TEXT PRIMARY KEY,
    title          TEXT NOT NULL,
    created_at     INTEGER NOT NULL,
    updated_at     INTEGER NOT NULL,
    schema_version INTEGER NOT NULL,
    device_origin  TEXT NOT NULL
);

CREATE TABLE messages (
    id           TEXT PRIMARY KEY,
    conv_id      TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    unit_id      TEXT NOT NULL,
    unit_kind    TEXT NOT NULL,
    unit_closed  INTEGER NOT NULL,
    seq          INTEGER NOT NULL,
    role         TEXT NOT NULL,
    source       TEXT NOT NULL,
    content      TEXT NOT NULL,
    reasoning    TEXT,
    form         TEXT NOT NULL,
    tokens       INTEGER NOT NULL,
    created_at   INTEGER NOT NULL,
    logical_clock INTEGER NOT NULL,
    archived_ref TEXT,
    protected    INTEGER NOT NULL DEFAULT 0,
    pinned       INTEGER NOT NULL DEFAULT 0,
    -- 用户锁定：禁止内容编辑，但允许压缩（D11）
    locked       INTEGER NOT NULL DEFAULT 0,
    -- 编辑版本号：每次块级编辑 +1
    revision     INTEGER NOT NULL DEFAULT 0,
    tool_calls   TEXT NOT NULL DEFAULT '[]',
    tool_call_id TEXT,
    CHECK (unit_kind IN ('turn', 'tool_pair')),
    CHECK (role IN ('system', 'user', 'assistant', 'tool'))
);

CREATE INDEX messages_by_conv_clock ON messages(conv_id, logical_clock);
CREATE INDEX messages_by_conv_seq ON messages(conv_id, seq);
CREATE INDEX messages_by_unit ON messages(unit_id);
CREATE INDEX messages_by_ref ON messages(archived_ref);

CREATE TABLE archive (
    ref            TEXT PRIMARY KEY,
    conv_id        TEXT NOT NULL,
    content        TEXT NOT NULL,
    tokens         INTEGER NOT NULL,
    source         TEXT NOT NULL,
    descriptor     TEXT NOT NULL,
    protected      INTEGER NOT NULL DEFAULT 0,
    origin_session TEXT NOT NULL,
    origin_message TEXT NOT NULL,
    origin_turn    INTEGER NOT NULL,
    content_hash   TEXT NOT NULL,
    created_at     INTEGER NOT NULL,
    note           TEXT
);

CREATE INDEX archive_by_conv ON archive(conv_id, created_at);
CREATE INDEX archive_by_created ON archive(created_at);

-- 上下文分界线：线上不进上下文，线下是当前窗口（D12）
CREATE TABLE dividers (
    id         TEXT PRIMARY KEY,
    conv_id    TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    after_seq  INTEGER NOT NULL,
    kind       TEXT NOT NULL,
    note       TEXT,
    created_at INTEGER NOT NULL,
    CHECK (kind IN ('user', 'compression'))
);

CREATE INDEX dividers_by_conv ON dividers(conv_id, after_seq);

-- 编辑审计：块级编辑的前后哈希（D13）
CREATE TABLE edits (
    id          TEXT PRIMARY KEY,
    conv_id     TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    unit_id     TEXT NOT NULL,
    message_id  TEXT NOT NULL,
    block       TEXT NOT NULL,
    before_hash TEXT NOT NULL,
    after_hash  TEXT NOT NULL,
    tokens_before INTEGER NOT NULL,
    tokens_after  INTEGER NOT NULL,
    revision    INTEGER NOT NULL,
    at          INTEGER NOT NULL
);

CREATE INDEX edits_by_conv ON edits(conv_id, at);

CREATE TABLE events (
    id      INTEGER PRIMARY KEY AUTOINCREMENT,
    conv_id TEXT NOT NULL,
    kind    TEXT NOT NULL,
    payload BLOB NOT NULL,
    at      INTEGER NOT NULL
);

CREATE INDEX events_by_conv ON events(conv_id, at);

CREATE TABLE quarantine (
    id           TEXT PRIMARY KEY,
    source_table TEXT NOT NULL,
    row_key      TEXT NOT NULL,
    reason       TEXT NOT NULL,
    payload      TEXT NOT NULL,
    created_at   INTEGER NOT NULL
);

CREATE INDEX quarantine_by_time ON quarantine(created_at);

CREATE TABLE recovery (
    id            TEXT PRIMARY KEY,
    batch_id      TEXT NOT NULL,
    issue_code    TEXT NOT NULL,
    source_table  TEXT NOT NULL,
    row_key       TEXT NOT NULL,
    action        TEXT NOT NULL,
    quarantine_id TEXT NOT NULL,
    created_at    INTEGER NOT NULL,
    undone_at     INTEGER
);

CREATE INDEX recovery_by_time ON recovery(created_at);
CREATE INDEX recovery_by_batch ON recovery(batch_id);

CREATE TABLE meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"#;

/// v2：`messages.incomplete`（断流标记，D21 的数据侧）。
///
/// 只加列、不重建表：`ALTER TABLE ADD COLUMN` 是常数时间，老行的默认值 0
/// 正好是"完整"的语义，不需要回填。
pub const SCHEMA_V2: &str = r#"
ALTER TABLE messages ADD COLUMN incomplete INTEGER NOT NULL DEFAULT 0;
"#;

/// v3：设置文档 + 设置修复记录（D86）。
///
/// 一张 `settings` 表装四类文档（模型覆盖 / 助手 / 会话 / 角色），
/// 用 `(scope, doc_key)` 定位。分成四张表的话，UI 每加一个开关就要迁移一次 schema，
/// 而迁移脚本只增不减，旧库打开会越来越慢。
pub const SCHEMA_V3: &str = r#"
CREATE TABLE settings (
    scope        TEXT NOT NULL,
    doc_key      TEXT NOT NULL,
    doc_version  INTEGER NOT NULL,
    payload      TEXT NOT NULL,
    updated_at   INTEGER NOT NULL,
    PRIMARY KEY (scope, doc_key),
    CHECK (length(doc_key) > 0),
    CHECK (length(payload) > 0),
    CHECK (doc_version >= 1)
);

CREATE INDEX settings_by_scope ON settings(scope, updated_at DESC);

-- 设置被重置的记录（D79：回退必须是事件，不能静默）。
-- old_digest 是原值的哈希前 16 位，不是原值——设置里可能夹着自定义 header 的密钥。
CREATE TABLE settings_repair (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    at         INTEGER NOT NULL,
    scope      TEXT NOT NULL,
    doc_key    TEXT NOT NULL,
    reason     TEXT NOT NULL,
    old_digest TEXT NOT NULL
);

CREATE INDEX settings_repair_by_time ON settings_repair(at DESC);
"#;

/// v4：会话记住"最近一次用的模型"（D101）。
pub const SCHEMA_V4: &str = r#"
ALTER TABLE conversations ADD COLUMN model TEXT;
"#;

/// v5：消息版本（D137）。
///
/// 每版存两组正文：`raw_text`（模型原始输出）与 `edited_text`（工具/编辑改过的那份）；
/// `active_view` 记这个版本上次看的是哪一组——**按版本记，不按消息记**。
///
/// `messages` 上只加两个计数列：总共几版、当前第几版。正文仍然读 `messages.content`
/// （它是"当前显示的那一组"），所以 `load_units` 的读路径不用改。
pub const SCHEMA_V5: &str = r#"
CREATE TABLE message_versions (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    message_id     TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    version_no     INTEGER NOT NULL CHECK (version_no >= 1),
    raw_text       TEXT NOT NULL,
    edited_text    TEXT,
    edited_by_tool INTEGER NOT NULL DEFAULT 0 CHECK (edited_by_tool IN (0, 1)),
    active_view    TEXT NOT NULL DEFAULT 'raw' CHECK (active_view IN ('raw', 'edited')),
    created_at     INTEGER NOT NULL,
    -- 没被编辑过的版本不许有 edited_text；被编辑过的必须有
    CHECK ((edited_by_tool = 0 AND edited_text IS NULL)
        OR (edited_by_tool = 1 AND edited_text IS NOT NULL)),
    UNIQUE (message_id, version_no)
);

CREATE INDEX message_versions_by_message ON message_versions(message_id, version_no);

ALTER TABLE messages ADD COLUMN version_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE messages ADD COLUMN version_active INTEGER NOT NULL DEFAULT 0;
"#;

/// v6：**用户编辑层**（D148）。
///
/// 用户改的是"他当时看到的那一份"，**不改变"被 AI 改过"这个状态**——
/// 颜色只看 `edited_by_tool`，用户改过只是另一个标记，不参与三色。
pub const SCHEMA_V6: &str = r#"
ALTER TABLE message_versions ADD COLUMN user_text TEXT;
ALTER TABLE message_versions ADD COLUMN user_edit_of TEXT;
"#;

/// v7：**用户编辑就地改正文，不再单开一层**（D152）。
///
/// v6 那一层是"另存一份覆盖上去"，一版只有一份 `user_text`——于是改过"原文"再改"改后"，
/// 前一次就被覆盖掉了（用户 2026-10-26 报的正是这个：改红字，蓝字那份回到最初的版本）。
/// 现在两组正文**各改各的列**，谁也不会顶掉谁；颜色仍然只看 `edited_by_tool`（D148 的结论不变）。
///
/// 回填规则：`user_edit_of = 'raw'` 的写进 `raw_text`，`'edited'` 的写进 `edited_text`。
/// 已经写进 `messages.content` 的那份不用动——它本来就是"当前显示的那一份"。
pub const SCHEMA_V7: &str = r#"
UPDATE message_versions SET raw_text = user_text
 WHERE user_edit_of = 'raw' AND user_text IS NOT NULL;
UPDATE message_versions SET edited_text = user_text
 WHERE user_edit_of = 'edited' AND user_text IS NOT NULL AND edited_by_tool = 1;
ALTER TABLE message_versions DROP COLUMN user_text;
ALTER TABLE message_versions DROP COLUMN user_edit_of;
"#;

/// v8：列名改成**他心里的那两个词**（D154）。
///
/// 一版只有两种正文，不许再有第三种：
/// - `origin_message`：原文（界面上那个蓝的）；
/// - `tooledit_message`：AI 改过的那份（红的那份）。**没有它就不显示红蓝状态**。
///
/// 原来叫 `raw_text` / `edited_text`，名字里带着"另存了一层"的味道，
/// 和 v6 那套覆盖层（已删）混在一起容易让人以为还有看不见的副本。
/// 改名字不动数据：`RENAME COLUMN` 一个字节都不搬，`CHECK` 里的引用由 SQLite 自己跟着改。
pub const SCHEMA_V8: &str = r#"
ALTER TABLE message_versions RENAME COLUMN raw_text TO origin_message;
ALTER TABLE message_versions RENAME COLUMN edited_text TO tooledit_message;
"#;

/// v9：会话按**助手**归属（D174）。
///
/// `assistant_id` 指向 `settings(assistant, <id>)` 那一份配置，默认 `'default'`——
/// 迁移时所有老会话都归 `'default'`，因为在此之前界面上只有一个助手。
/// `NOT NULL DEFAULT 'default'` 不只是给迁移用：以后新增的写入路径忘了给这个值时，
/// 会话会落进 `default`，而不是落进一个"界面上哪儿都看不见"的空归属
/// （铁律 ②：库里每样东西都要能在界面上指出来）。
///
/// 索引带上 `updated_at DESC`：列表页的查询就是"某个助手的会话按最近动过排"，
/// 索引与那条 ORDER BY 一致时才不用额外排序。
pub const SCHEMA_V9: &str = r#"
ALTER TABLE conversations ADD COLUMN assistant_id TEXT NOT NULL DEFAULT 'default';
CREATE INDEX conversations_by_assistant ON conversations(assistant_id, updated_at DESC);
"#;

/// v10（D208）：图片附件。
///
/// 为什么存 BLOB 而不是文件路径：备份是一份 `.db`（`Storage::backup` 在副本上校验），
/// 路径会指着另一台机器上不存在的文件；而"库里有一条指不出来的记录"正是铁律 ② 要挡的。
/// 外键跟着消息走：删消息（或删会话级联）时图片一起走，不留孤儿。
pub const SCHEMA_V10: &str = r#"
CREATE TABLE attachments (
    id         TEXT PRIMARY KEY,
    conv_id    TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    mime       TEXT NOT NULL,
    bytes      BLOB NOT NULL,
    size       INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX attachments_by_conv ON attachments(conv_id, created_at);
CREATE INDEX attachments_by_message ON attachments(message_id);
"#;

/// v11（D216）：附件改成"文件在盘上、库里只留路径"。
///
/// SQLite 不能直接去掉 `NOT NULL`，所以重建一次表：`bytes` 允许为空（老数据还在里面，
/// 读的时候顺手搬到盘上），新数据只写 `path`。备份仍然是"一份 .db + 一个 sessions/ 目录"，
/// 存储管理页会把两样都算进去。
pub const SCHEMA_V11: &str = r#"
CREATE TABLE attachments_v11 (
    id         TEXT PRIMARY KEY,
    conv_id    TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    mime       TEXT NOT NULL,
    bytes      BLOB,
    path       TEXT,
    size       INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);
INSERT INTO attachments_v11(id, conv_id, message_id, mime, bytes, path, size, created_at)
    SELECT id, conv_id, message_id, mime, bytes, NULL, size, created_at FROM attachments;
DROP TABLE attachments;
ALTER TABLE attachments_v11 RENAME TO attachments;
CREATE INDEX attachments_by_conv ON attachments(conv_id, created_at);
CREATE INDEX attachments_by_message ON attachments(message_id);
"#;

/// v12：每个会话自己的 `/chat`（D231 / 0.15ao）。
///
/// 只加一列，**默认 `shared`**：老会话升级上来还是原来那个全局工作区，
/// 文件不会"突然全没了"。新建会话由 `create_conversation` 显式写成 `chat`。
///
/// 为什么是列而不是一张表：一个会话只有一个工作区，没有第二份要存的东西。
pub const SCHEMA_V12: &str = r#"
ALTER TABLE conversations ADD COLUMN workspace_mode TEXT NOT NULL DEFAULT 'shared';
"#;

/// v13：工作区改成"用户建的目录 + 助手绑定"（D234），`workspace_mode` 这一列退场。
///
/// 为什么删而不是留着不用：它和 `workspaces` 回答的是同一个问题（"这一轮的工具根在哪"）。
/// 两份答案摆在一起，下一个读代码的人得先猜哪一份算数——那正是"存了但看不见"的另一种形状。
///
/// `DROP COLUMN` 在这个库上是安全的：这一列没有索引、没有视图、没有生成列依赖它，
/// 而且整条迁移在一个事务里，失败就整体回滚（`migrate` 那道闸）。
pub const SCHEMA_V13: &str = r#"
ALTER TABLE conversations DROP COLUMN workspace_mode;
"#;

/// v14（D250）：版本自己带思考。
///
/// 以前版本只存正文，思考留在 `messages.reasoning` 上——于是重试之后屏幕上显示的是
/// **新正文 + 旧思考**（2026-11-04 真机：正文 142 字，上面那块写着「深度思考 · 1373 字」）。
/// 思考属于那一版，切版本就该跟着换。
pub const SCHEMA_V14: &str = r#"
ALTER TABLE message_versions ADD COLUMN reasoning TEXT;
"#;

/// v15（D256）：**消息的正文 / 思考 / 工具调用改成一张 parts 表**。
///
/// 为什么不是三列继续躺着：part 是编辑与版本定位的最小单位（`p3` 这种 id 稳定、不复用），
/// 而"第几个工具调用"这种序号轴删一个就全错位。库里存的就是界面上画的那几块。
///
/// 迁移顺序：先建表 → 回填（思考 → 正文 → 工具，与内存里的顺序一致）→ 再删列。
/// 删列放在最后：回填读的就是这三列，先删就读不到了。
pub const SCHEMA_V15: &str = r#"
CREATE TABLE message_parts (
    message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    part_id    TEXT NOT NULL,
    ord        INTEGER NOT NULL,
    kind       TEXT NOT NULL CHECK (kind IN ('text','reasoning','tool','image','notice')),
    body       TEXT NOT NULL,
    PRIMARY KEY (message_id, part_id),
    UNIQUE (message_id, ord)
);

CREATE INDEX message_parts_by_message ON message_parts(message_id, ord);

INSERT INTO message_parts(message_id, part_id, ord, kind, body)
SELECT id, 'p1', 0, 'reasoning', json_object('text', reasoning)
  FROM messages WHERE reasoning IS NOT NULL AND trim(reasoning) <> '';

INSERT INTO message_parts(message_id, part_id, ord, kind, body)
SELECT id,
       CASE WHEN reasoning IS NOT NULL AND trim(reasoning) <> '' THEN 'p2' ELSE 'p1' END,
       CASE WHEN reasoning IS NOT NULL AND trim(reasoning) <> '' THEN 1 ELSE 0 END,
       'text', json_object('text', content)
  FROM messages WHERE trim(content) <> '';

INSERT INTO message_parts(message_id, part_id, ord, kind, body)
SELECT m.id,
       'p' || (b.n + j.key + 1),
       b.n + j.key,
       'tool',
       json_object('call_id', json_extract(j.value, '$.id'),
                   'name', json_extract(j.value, '$.name'),
                   'arguments', json_extract(j.value, '$.arguments'))
  FROM messages m
  JOIN (SELECT id,
               (CASE WHEN reasoning IS NOT NULL AND trim(reasoning) <> '' THEN 1 ELSE 0 END)
             + (CASE WHEN trim(content) <> '' THEN 1 ELSE 0 END) AS n
          FROM messages) b ON b.id = m.id
  JOIN json_each(CASE WHEN json_valid(m.tool_calls) THEN m.tool_calls ELSE '[]' END) j;

ALTER TABLE messages DROP COLUMN content;
ALTER TABLE messages DROP COLUMN reasoning;
ALTER TABLE messages DROP COLUMN tool_calls;
"#;

/// v16（D258）：**折行**——工具结果并进调用块，`role=tool` 的行退场。
///
/// 一条消息 = 一轮。以前一次调用是两条记录（assistant 带 `tool_calls` + 一条 `role=tool`），
/// 于是"改结果"要跨两条写、版本只跟着调用那条走、序号轴删一个就全错位。
///
/// 顺序不能反：先把结果读进块里，再删行；先删行就再也找不到结果了。
///
/// 三个顺带要处理的东西：
/// 1. `dividers.after_seq` 指向被并掉的那条行时，改成它所属那条 assistant 的 seq——
///    不改的话分界线指向一个不存在的 seq，窗口会静默退回整条历史。
/// 2. `attachments` 不该挂在工具行上（图片只挂 user）。真挂了就中止迁移，不猜。
/// 3. 旧的结果没有状态：文本以"失败："/"拒绝执行："开头的算 `error`，其余算 `ok`；
///    找不到对应结果行的调用是**旧的开口单元**，标 `killed`（它确实没跑完）。
pub const SCHEMA_V16: &str = r#"
UPDATE message_parts
   SET body = json_set(
        body,
        '$.output', COALESCE((
            SELECT json_extract(tp.body, '$.text')
              FROM message_parts tp
              JOIN messages tm ON tm.id = tp.message_id
              JOIN messages cm ON cm.id = message_parts.message_id
             WHERE tm.role = 'tool'
               AND tm.tool_call_id = json_extract(message_parts.body, '$.call_id')
               AND tm.unit_id = cm.unit_id
               AND tp.kind = 'text'
             LIMIT 1), ''),
        '$.status', COALESCE((
            SELECT CASE
                     WHEN json_extract(tp.body, '$.text') LIKE '失败：%' THEN 'error'
                     WHEN json_extract(tp.body, '$.text') LIKE '拒绝执行：%' THEN 'error'
                     ELSE 'ok'
                   END
              FROM message_parts tp
              JOIN messages tm ON tm.id = tp.message_id
              JOIN messages cm ON cm.id = message_parts.message_id
             WHERE tm.role = 'tool'
               AND tm.tool_call_id = json_extract(message_parts.body, '$.call_id')
               AND tm.unit_id = cm.unit_id
               AND tp.kind = 'text'
             LIMIT 1), 'killed'))
 WHERE kind = 'tool';

UPDATE dividers
   SET after_seq = COALESCE((
        SELECT a.seq FROM messages a
         WHERE a.role = 'assistant'
           AND a.unit_id = (SELECT t.unit_id FROM messages t
                             WHERE t.seq = dividers.after_seq AND t.role = 'tool'
                             LIMIT 1)
         LIMIT 1), after_seq)
 WHERE after_seq IN (SELECT seq FROM messages WHERE role = 'tool');

CREATE TEMP TABLE _abort_if_attachments_point_at_tool_rows(
    x INTEGER CHECK (x = 0)
);
INSERT INTO _abort_if_attachments_point_at_tool_rows
SELECT COUNT(*)
  FROM attachments a JOIN messages m ON m.id = a.message_id
 WHERE m.role = 'tool';
DROP TABLE _abort_if_attachments_point_at_tool_rows;

DELETE FROM message_parts
 WHERE message_id IN (SELECT id FROM messages WHERE role = 'tool');
DELETE FROM messages WHERE role = 'tool';

UPDATE messages SET unit_closed = 1 WHERE unit_kind = 'tool_pair';
"#;

/// v17（D258）：**一版 = 这条消息全部块**。
///
/// 折行之后一轮就是一条消息，工具块也在里面。版本只存正文的话，重试一轮带工具的回复会得到
/// "新正文 + 旧工具块"——切版本也换不掉它们。这一列把整份块存下来。
///
/// 加列那一步在 Rust 里（`migrate::add_version_parts_column`）：SQLite 没有
/// `ADD COLUMN IF NOT EXISTS`，而这一步必须能重复执行。
///
/// 回填分两步：
/// 1. **当前版且带工具块**的，快照现在的块——切走再切回来要回到眼前这一份；
/// 2. 其余版本只有正文与思考（`origin_message` / `reasoning`）。旧版本本来就没存过工具块，
///    回溯等于编造。
///
/// 正文与思考仍然以 `origin_message` / `reasoning` 两列为准（视图切换靠它们），
/// `parts_json` 负责的是**其余那几块**（工具 / 图片 / 通知）。
pub const SCHEMA_V17: &str = r#"
UPDATE message_versions
   SET parts_json = (
        SELECT json_group_array(json_object('id', part_id, 'kind', kind, 'body', json(body)))
          FROM (SELECT part_id, kind, body FROM message_parts
                 WHERE message_id = message_versions.message_id ORDER BY ord)
       )
 WHERE parts_json IS NULL
   AND version_no = (SELECT version_active FROM messages WHERE id = message_versions.message_id)
   AND EXISTS (SELECT 1 FROM message_parts
                WHERE message_id = message_versions.message_id AND kind = 'tool');

UPDATE message_versions
   SET parts_json = CASE
        WHEN reasoning IS NOT NULL AND trim(reasoning) <> ''
        THEN json_array(
               json_object('id','p1','kind','reasoning','body',json_object('text',reasoning)),
               json_object('id','p2','kind','text','body',json_object('text',origin_message)))
        ELSE json_array(
               json_object('id','p1','kind','text','body',json_object('text',origin_message)))
       END
 WHERE parts_json IS NULL;
"#;

/// v18（D271）：会话可以**自己绑一个工作区**，覆盖助手那一份。
///
/// `NULL` = 跟助手（默认）。为什么是覆盖而不是另开一张表：一个会话只有一个工作区，
/// 没有第二份要存的东西；而"没有值"本身就是一个答案（跟助手），不需要第二列来表达。
///
/// 为什么不加 `NOT NULL DEFAULT ''`：空串和"没绑"会在读的时候变成两种写法，
/// 而这一列只有"有"和"没有"两种状态——`NULL` 就是那个"没有"。
pub const SCHEMA_V18: &str = r#"
ALTER TABLE conversations ADD COLUMN workspace_id TEXT;
"#;

/// v19（D337）：附件分图片与文件，文件带原文件名。
///
/// `kind` 老行一律是 `image`——v18 及以前只有图片这一条路；`name` 老行为空，
/// 读的时候按 `path` 的文件名兜底（那时落盘的名字就是附件 id）。
/// 为什么要 `name`：文件落到 `/chat/<id>-<原文件名>` 之后，界面上那块芯片要显示
/// 用户认得出的名字，而不是一串 uuid。
pub const SCHEMA_V19: &str = r#"
ALTER TABLE attachments ADD COLUMN name TEXT;
ALTER TABLE attachments ADD COLUMN kind TEXT NOT NULL DEFAULT 'image';
CREATE INDEX attachments_by_message_kind ON attachments(message_id, kind);
"#;

/// v20（D365）：迷你地图用的正文开头一份。
///
/// 为什么不查询时 `substr` 正文：正文可能是一百多 KB 的一段，`substr(body,1,24)` 仍然要
/// 把那个值读出来；而迷你地图要的是**整条会话每一条**的开头，一次查询几千行。
/// 存一小列，代价只在写入那一刻。
///
/// 回填用 SQL 做（一次性）：`substr` 在 SQLite 里按**字符**截，换行换成空格，
/// 跟 Rust 侧写入时的口径一致。
pub const SCHEMA_V20: &str = r#"
ALTER TABLE messages ADD COLUMN preview TEXT NOT NULL DEFAULT '';
UPDATE messages SET preview = COALESCE((
    SELECT replace(replace(substr(json_extract(body, '$.text'), 1, 24), char(10), ' '), char(13), ' ')
      FROM message_parts p
     WHERE p.message_id = messages.id AND p.kind = 'text'
     ORDER BY p.ord
     LIMIT 1), '');
"#;

/// v21（D372）：这一轮改过哪些文件。
///
/// 存 JSON 数组（`[{path,kind,added,removed,lines,bytes,diff}]`），不建子表：
///
/// - 它是**整份读、整份写**的（消息区一次要那一条的全部变更），没有"查所有改过 a.rs 的轮次"
///   这种需求；
/// - 建子表就要为它写迁移、写级联删除、写一致性校验，而收益只是"能按文件查"——
///   现在没人要按文件查。
///
/// 空串 = 这一轮没改文件（绝大多数轮次）。**不存 NULL**：`NOT NULL DEFAULT ''` 让
/// 读的那一侧少一个分支。
pub const SCHEMA_V21: &str = r#"
ALTER TABLE messages ADD COLUMN changes_json TEXT NOT NULL DEFAULT '';
"#;

/// v22（D442）：端点报回来的用量，落在**这一轮最后那条助手消息**上。
///
/// 三列都可空，与"回了 0"分开：
///
/// - `usage_prompt`：`usage.prompt_tokens`——**上下文**的真实大小，也就是界面上那行
///   `641642 tokens` 要显示的数。工具往返里前面几次的 prompt 更短，只留最后一次。
/// - `usage_completion`：`usage.completion_tokens`。
/// - `usage_cached`：`prompt_tokens_details.cached_tokens`（有的端点给，多数不给）。
///
/// **NULL 有含义**：端点没回 usage（很多自建端点不实现 `usage`），或者这一行不是
/// "正常请求结束的那条"。界面上要写 `unknown tokens`，不能拿预估值顶上——
/// 那会让人以为端点回了。
///
/// 只有那条消息写这三列；中间的工具往返消息保持 NULL。判据：一次带 3 次工具调用的
/// 回答，`messages` 里只有最后那条的 `usage_prompt` 不是 NULL。
///
/// # 为什么还要 `usage_end`
///
/// `usage_prompt IS NULL` 有两个原因：**端点没回** usage，或者这一行根本不是
/// "这一轮的最后一条"。界面上前者要写 `unknown tokens`，后者什么都不写——
/// 一个 NULL 表达不了两件事，所以再存一位：`usage_end = 1` 表示"这一轮的最后一条"。
/// 于是判据变成：`usage_end = 1 且 usage_prompt 是 NULL` → `unknown tokens`。
pub const SCHEMA_V22: &str = r#"
ALTER TABLE messages ADD COLUMN usage_prompt INTEGER;
ALTER TABLE messages ADD COLUMN usage_completion INTEGER;
ALTER TABLE messages ADD COLUMN usage_cached INTEGER;
ALTER TABLE messages ADD COLUMN usage_end INTEGER NOT NULL DEFAULT 0;
"#;

/// v23（D539）：给"这条会话有几个单元"那个数一条**能用的索引**。
///
/// 翻页时要 `SELECT COUNT(DISTINCT unit_id) FROM messages WHERE conv_id = ?`，
/// 而 `messages` 上现有的索引都是 `(conv_id, seq)` 这种——`DISTINCT unit_id`
/// 用不上它们，只能扫整条会话的行。加一条 `(conv_id, unit_id)` 之后这个查询
/// 可以只在索引里走（覆盖索引），不必回表。
///
/// **没有**把数存成一列：那要在写入路径上维护、要一次全库回填，而这一条是
/// 纯增量、跑一次就完，失败也不影响任何已有数据。
pub const SCHEMA_V23: &str = r#"
CREATE INDEX IF NOT EXISTS messages_by_conv_unit ON messages(conv_id, unit_id);
"#;

/// v24（D584）：补存 `usage.reasoning_tokens`。
///
/// v22 只存了 prompt / completion / cached，读回时把 reasoning 填 0；而流式端点会报
/// `completion_tokens_details.reasoning_tokens`，`append_unit` 的"写后读回比对"
/// 因此判成数据不一致（真机 2026-12-17：带思考的一轮落库失败）。
/// 可空：老行没有这一列 = 0。
pub const SCHEMA_V24: &str = r#"
ALTER TABLE messages ADD COLUMN usage_reasoning INTEGER;
"#;

/// v25（D614）：云同步阶段 1（`notes/sync-design.md` §6 / §7）。
///
/// 三张小表，各管一件事：
///
/// - `sync_seen`：应用过的 op id（**幂等键**）。同一条 op 再来一遍就直接跳过——
///   日志是 append-only 的，对方重写文件、我们重读偏移，都会把老 op 送回来。
/// - `sync_tombstone`：删掉的会话。没有它，对方日志里那条 `conv.create` 会把
///   删掉的会话重新推回来（删除是物理删，库里不留痕）。
/// - `sync_peer`：每台对端设备读到哪个**字节偏移**。放在本地库而不是共享目录：
///   共享目录是"被同步的东西"，把我们的状态写进去会被对端一起同步走；
///   而且真机上的 SAF 目录不一定支持追加写。
///
/// 没有给 `conversations` 加 `deleted_at`（设计稿 §7 原来写的是它）：删除保持
/// **物理删**，靠 `sync_tombstone` 记"这条删过"。加一列的话，每一条读路径
/// （列表、翻页、计数、备份、合并）都要记得 `WHERE deleted_at IS NULL`，
/// 漏一处就是一条"界面上指不出来"的幽灵行（铁律 ②）。
pub const SCHEMA_V25: &str = r#"
CREATE TABLE sync_seen (
    op_id TEXT PRIMARY KEY,
    at    INTEGER NOT NULL
);

CREATE TABLE sync_tombstone (
    kind   TEXT NOT NULL,
    key    TEXT NOT NULL,
    at     INTEGER NOT NULL,
    device TEXT NOT NULL,
    PRIMARY KEY (kind, key)
);

CREATE TABLE sync_peer (
    device     TEXT PRIMARY KEY,
    offset     INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
"#;

/// v26（D615）：同步阶段 2——**接管**的裁判表。
///
/// `handover` 是"把这条会话的笔交给另一台设备"。两台同时接管时，谁赢必须是**确定的**：
/// 否则 A 先看到 X、B 先看到 Y，两边算出来的 owner 就不一样，之后谁也收不回来。
/// 所以不比"谁先到的"（那取决于各自的读顺序），比 `(at, device)`——大的赢，
/// 每台设备算出来的是同一个结果。这张表记的就是"目前赢的那一次接管"。
///
/// 第一次接管之前没有行：`conversations.device_origin` 就是初始 owner。
pub const SCHEMA_V26: &str = r#"
CREATE TABLE sync_owner (
    session TEXT PRIMARY KEY,
    device  TEXT NOT NULL,
    at      INTEGER NOT NULL,
    by      TEXT NOT NULL
);
"#;

/// v27（D616）：同步的"播种记账"。
///
/// 打开同步时，库里**已经存在**的会话要先整份导一遍（`conv.create` + 每个单元一条
/// `unit.append`）——那些是同步之前写下的，日志里一条都没有。导过的记在这里，
/// 免得每次点「立即同步」都把整库重导一遍（重导的 op id 是新的，对方会当成新 op 再应用一遍）。
///
/// 只有在 op 真的写进日志之后才记这一行：写失败（磁盘满 / 目录被拔）就留空，
/// 下次「立即同步」还会再导。
pub const SCHEMA_V27: &str = r#"
CREATE TABLE sync_exported (
    session TEXT PRIMARY KEY,
    at      INTEGER NOT NULL
);
"#;

/// v28（D632）：发送请求 id → 用户消息。
///
/// 发送失败之后界面要判"这一轮那句话到底落库没有"。以前拿最后一条用户消息的正文比：
/// 同一句话发第二遍、或者上一轮恰好也是这句时，比得上但这一轮其实没落库，界面就不会
/// 把字还回输入框。现在界面每次发送带一个 `request_id`，core 落用户消息的同一处把它
/// 记下来，失败之后按 id 查——查的是"这一轮那条消息还在不在"。
///
/// 单独一张表而不是 `messages` 加列：只给"刚发出去这一轮"用，不进消息的序列化、
/// 合并与同步（别的设备没有这个 id，也不需要）。
pub const SCHEMA_V28: &str = r#"
CREATE TABLE turn_requests (
    request_id TEXT PRIMARY KEY,
    conv_id    TEXT NOT NULL,
    message_id TEXT NOT NULL,
    at         INTEGER NOT NULL
);

CREATE INDEX turn_requests_by_conv ON turn_requests(conv_id);
"#;
