# P8 云同步（变更日志）· 设计稿

> 状态：**设计稿，未实现**（D613）。
> 之前只有 D7 那一句「本地优先 + 共享文件夹同步（同步变更日志，不同步 `.db`）」，
> 以及 `todo.md` 点名的四件要定的事：粒度、冲突、谁先写、载体。这份就回答那四件。

## 0. 一句话

每台设备各有一份本地库；**一条会话同一时间只有一个写者**（owner）；写者把每次改动追加进
自己的日志文件，放进共享文件夹；别的设备按顺序读日志、应用到自己的库。不传 `.db`，
不传设置，不传凭据。

## 1. 为什么不是「同步 `.db` 文件」

- 文件级拷贝在两边都开着库时必然坏：WAL 还在、页写到一半、锁不跨设备。备份能整份拷，
  是因为它是**停写的副本**（`Storage::backup` 在副本上校验）。
- 合并要按行判，文件级没有行。

## 2. 硬约束（这些决定了设计，不是偏好）

1. **`message_id = {session_id}:{seq}`**、`unit_id = u:{session_id}:{seq}`
   （`crates/core/src/ids.rs`），`seq` 在会话内从 1 递增。
   → 两台设备同时往一个会话里追加，会各自算出同一个 `seq`，**id 撞车**。
   这不是"冲突要合并"，是"两个不同的东西共用一个名字"。
2. `messages.logical_clock` 会话内严格递增（`Message::validate`）；`seq` 只在
   **分支/复制**那条路重排成 1..N（`copy_messages`），删除/重试之后**留空号**
   （`turnreplace.rs` 直接按 `seq > ?` 删）。
3. `dividers.after_seq` 指着 `seq`——分界线、压缩线都靠它定位，**不能随便重编号**。
4. `message_versions.version_no` 按消息递增，`messages.version_active` 指向当前版。
5. `conversations.device_origin` 从 v1 就有：每个会话知道自己是哪台设备建的。
6. `meta.device_id` 第一次开库就写死（`ensure_device_id`）。
7. 附件字节在盘上（`sessions/<会话>/images/…`、`chat/attachments/…`），库里只留 `path` + `size`。
8. 删除会话是**物理删**（`DELETE FROM conversations` 级联 + 删 `sessions/<id>/`），没有墓碑。

## 3. 决定一：会话级单写者（owner）

因为约束 1，同一个会话不能有两个写者：

- owner = `conversations.device_origin`（已有列，不用新加）。
- 只有 owner 能改这条会话：追加、编辑、切版本、删消息、改标题、删会话。
- 其它设备上是**只读副本**：能看、能翻页、能复制；输入区写「这条会话归 <设备> 写」。
- 要接着写 → **接管**（`handover`）：一条 op，带 `session`、`from`、`to`、`at`、`clock`。
  接管后 owner 换人；旧 owner 下次同步看到这条 op 就变只读。

为什么不是"两边都能写、按规则合并"：约束 1 决定了 id 会撞，撞了之后"合并"要做的其实是
**重编号**，而 `seq` 被 `dividers.after_seq` 和分页游标引用，重编号要把这些引用一起改——
一次 schema 级手术，换来的是"两台设备同时聊同一段历史"这种没人要的场景。
用户要的是"在手机上接着用桌面那份"（D369），**一条接管 op 就够了**。

## 4. 决定二：载体 = 共享文件夹里的每设备一份日志

```text
<共享目录>/
  nmoi-sync/
    devices/<device_id>.jsonl     每台设备一条 append-only 日志，一行一个 op
    blobs/<sha256>                 附件字节（内容寻址）
```

**水位不在共享目录里**（D614 改的）：这台设备读到哪儿了记在本地库的 `sync_peer` 表。
共享目录是"被同步的东西"，把自己的状态写进去会被对端一起同步走；而且真机上的 SAF
目录不一定支持追加写。

- 一行一个 op，UTF-8 JSON，行尾 `\n`；**不写多行 JSON**。读的时候按行读，遇到半行
  （写到一半）就停在那儿，下次接着读——append-only 文件天然容忍这个。
- 文件名只带 `device_id`（UUID），不带用户数据。
- 共享目录由用户选（SAF 目录 / 网盘同步目录），**不做端点**——端点那条路是 0.20d 的远程会话。
- 不写 `.db`（D7）、不写 settings、不写 Vault、不写 `sessions/<id>/chat/` 里用户的工作文件
  （那是文件同步的事）。

## 5. op 的形状

公共字段：`op`（类型）、`id`（UUIDv7，幂等键）、`at`（毫秒）、`device`（写它的设备）。

第一版只做 5 种（覆盖日常的主路）：

| op | 载荷 | 应用 |
|---|---|---|
| `conv.create` | 会话行（id / title / assistant_id / workspace_id / created_at / model） | `INSERT OR IGNORE` |
| `conv.rename` | id、title、at | 改标题 |
| `unit.append` | 会话 id + 一个 `AtomicUnit` 的全部行（messages + parts） | 整单元插入 |
| `divider.add` | 会话 id + 分界线行 | 插入 |
| `conv.delete` | id | 墓碑（见 §7） |

第二阶段：`unit.replace`（编辑/重试落库）、`version.add` / `version.activate`、
`unit.delete`、`handover`、`blob.put`。

**已落（D621）**：`version_set`（一条消息的全部版本行 + 当前第几版，整组发）与
`unit_delete`（删一个单元）；重试走 `unit_delete` + `unit_append` + `version_set`。
**已落（D622）**：`blob_add`（附件元数据 + sha256，字节在 `blobs/<sha256>`）。
`unit.replace` 没有单独造——`unit_append` 在应用侧本来就是 upsert（D620）。

为什么不第一版就做全：`unit.append` 一条就覆盖"发一句 + 回答"这条主路；
编辑/重试是少数，而且它们要碰 `version_no` 与 `revision` 的递增，得先想清带什么时钟（§8）。

## 6. 幂等与水位

- 每条 op 带 `id`，应用过的记进新表 `sync_seen(op_id PRIMARY KEY, at)`。
- 读日志按**字节偏移**：本地库的 `sync_peer(device, offset, updated_at)` 记读到哪儿了
  （D614）。偏移防重复读，`sync_seen` 防"文件被换过/重建过之后重放"。
- 应用一条 op = **一个事务**：整条进去或整条没进去，不留半条。
- 日志被截断/重建（用户清过共享目录）：偏移归零重读，靠 `sync_seen` 挡重复。

## 7. 删除要墓碑

约束 8：现在删会话是物理删。同步之后这会让"删掉的会话被对方推回来"——对方日志里还有
`conv.create` 与 `unit.append`。

所以 `conv.delete` 是一条 op，应用方记进 `sync_tombstone(kind, key, at, device)`。

**删除仍然是物理删**（D614 改的）：设计稿原来写的是"加 `deleted_at` 列、保留会话行"，
实现时否掉了——加一列的话，每一条读路径（列表、翻页、计数、备份、合并）都要记得
`WHERE deleted_at IS NULL`，漏一处就是一条"界面上指不出来"的幽灵行（铁律 ②）。
墓碑表已经把"这条删过"记下来了，会话行不必留。

## 8. 冲突：只剩两种

单写者（§3）之后，"两边同时改同一个会话"在正常情况下不会发生。剩下两种：

1. **接管竞态**：两台同时点接管 → 按 `(at, device)` 比大小，大的胜；败方下次同步看到
   owner 已经变了，界面提示「这条会话已被 <设备> 接管」，退回只读。**不合并**。
2. **旧 owner 离线期间改了**：它的 op 还在日志里。应用方看到 `handover` 之后到达的、
   来自旧 owner 的 op → **跳过并计数**（`NLog` 能数出条数，不静默丢）。

## 9. 附件

**已落（D622）**：`blob_add` op + `nmoi-sync/blobs/<sha256>`；`put_attachment` /
`put_file_attachment` 落库后发 op（blob 写不进去就不发）；应用时缺字节报错、不写半条。
**已落（D623）**：「清理同步缓存」——`sync_sweep_blobs` 按本机附件 + 所有设备日志里的
`blob_add` 算引用集，删掉没人引用的 blob；设置 →「同步」那颗按钮。

- 字节按内容寻址 `blobs/<sha256>`；op 里只写 `sha256` + `size` + `mime`。
- 顺序：**先落 blob，再写 op**。反过来对方会先看到一条指向不存在字节的 op。
- 应用时把 `attachments.path` 指向本地 `sessions/<会话>/images/<id>.<ext>`（现有路径规则
  不变），字节从 blob 拷一份——不共享文件，免得删会话时把 blob 一起删了。
- 孤儿 blob 定期清（界面上给一个「清理同步缓存」）。

## 10. 与现有机制的关系

- **备份**（`Storage::backup` + `merge.rs`）：整份快照、手动、会话 id 撞了**跳过**。
  同步是增量、自动、会**更新**已有会话——不共用"撞了跳过"那条语义。
  能共用的是行形状与校验（`integrity_check` + `foreign_key_check`）。
- **远程会话**（0.20d，D369 / D371）：只有一份库、远端执行、本地不落内容。
  同步是"两边各有一份、离线可用"。D369 已定**先做远程**——做完之后同步的日常需求
  会小很多，所以这份设计**不抢跑**（它现在只是一份可执行的稿子）。
- **`changes.rs`**（工作区文件变更，D372）：那是"这一轮改了哪些文件"的审计，
  存在 `messages.changes_json` 里，跟着 `unit.append` 走，不单独设计。

## 11. 界面

- 设置 → 应用设置 →「同步」：选共享目录（SAF）、开关、上次同步时间、待同步条数、
  跳过条数。
- 会话列表：别的设备的会话带设备徽标；只读会话的输入区写
  「归 <设备> 写 · 接管后可以继续」。
- 接管：会话菜单里一项「接管这条会话」，确认卡写清「接管之后 <设备> 上这条会话变成只读」。

## 12. 验收判据

能本机验的（两个库目录 + 一个临时共享目录）：

1. A 建会话、发两条 → B 应用日志后看到同样的两条，`seq` / `logical_clock` 与 A 一致。
2. 同一条 op 应用两遍 → 第二遍被 `sync_seen` 挡住，行数不变。
3. 日志截断在 JSON 中间 → 读到那儿停；补全后接着读，不重复。
4. B 往 A 的会话追加 → 被拒，错误点名「归 A 写」。
5. 接管之后 A 再追加 → 跳过并计数。
6. 删会话 → B 收到墓碑后列表里消失，但行还在（`deleted_at` 非空）。
7. 先写 op 后落 blob 的坏顺序 → 应用时报「缺字节」，不写半条。

必须真机的：**SAF 目录能不能真追加**（`TreeDocumentFile` 的写法各家实现不一样：
有的真 append，有的是"读全文再写回"）。这一条验不过就把载体改成"每设备每次同步一个文件"。

## 13. 分阶段

1. **阶段 1**（**已完成**，D614）：schema v25（`sync_seen` / `sync_tombstone` / `sync_peer`）
   + `crates/storage/src/sync.rs`：`Op`（四种 op）、`append_ops`、`Storage::sync_seed` /
   `sync_rename_op` / `sync_delete_op` / `sync_apply_line` / `sync_pull`；
   6 条本机测试（播种一致、重复 op、半行等补全、墓碑、改名、坏行不挡路）。
   （写入口的钩子在 D616 补上了，见阶段 2 那一段。）
2. **阶段 2**（存储侧**已完成**，D615；FFI 与界面未做）：`handover` op、写者闸
   （`Storage::set_sync_on(true)` 之后，不是自己写的会话一律拒写，错误点名归谁写）、
   `sync_owner` 表（接管按 `(at, device)` 比大小，两份库按任意顺序应用都收敛到同一个 owner）。
   3 条测试：`a_non_owner_cannot_write_once_sync_is_on`、`the_old_owner_ops_are_skipped_after_a_handover`、
   `two_handovers_resolve_to_the_same_winner_in_either_order`。
   **写入口的钩子**（D616）：`set_sync_dir(Some(dir))` 之后，`create_conversation` /
   `append_unit` / `rename_conversation` / `delete_conversations` 各自把 op 追加进日志（尽力而为，
   写不进去不回滚用户的动作）；`sync_export_all(shared)` 把同步之前就有的会话补导一遍
   （`sync_exported` 记账，只在写成功之后记）。3 条测试：`writing_after_sync_dir_is_set_logs_by_itself`、
   `sync_export_all_exports_existing_sessions_once`、`a_delete_is_written_to_the_log_by_itself`。
   **FFI 与同步页已接**（D617）：`nmoi_sync_pull_json` / `sync_export_json` / `sync_handover_json` /
   `sync_set_json` / `sync_status_json` 五条（JNI 118 条符号对得上），设置 →「同步」一页
   （共享目录、开关、立即同步、状态行）。
   **只读会话的横幅与接管按钮**（D618）：`nmoi_sync_session_json(handle, session)` →
   `{owner, me, sync_on, writable}`（JNI 119）；聊天页在输入区上方画一行
   「这条会话归 <设备前 8 位> 写 · 接管后可以继续」+「接管」（写日志 + 本地应用 + 重读）。
   **会话列表的设备徽标**（D619）：`list_conversations` 每条带 `device_origin`、整页带 `device`（本机 id），
   抽屉里 `owner != device` 的那一行在标题后写「别的设备」。
3. **阶段 3**（**已完成**，D620–D623）：**编辑**已接（D620：`save_message_edit` 之后把同一条
   `unit_append` 再发一次，应用方 upsert 换掉全部块）；**重试/切版本/删版本/删消息**已接
   （D621：`version_set` + `unit_delete`，4 条测试；只读闸补到 `versions.rs` 的 8 个写入口与
   `replace_turn` / `replace_message`）；**附件 blob**已接（D622：`blob_add` +
   `nmoi-sync/blobs/<sha256>`，先落 blob 再写 op，缺字节报错不写半条）。
   「清理同步缓存」也做了（D623）。
4. **阶段 4**：真机（SAF 目录）。

## 14. 未定

- SAF 目录能不能真追加（§12 最后一条）——决定是"一条日志一个文件"还是"每设备一个文件"。
- `devices/<id>.json`（设备名、最后出现时间）要不要写：界面要显示"哪些设备在同步"，
  但那是元数据，可以后加。
- **配置不同步**的后果要在界面上写清：`assistant_id` 是引用不是副本，同步过来的会话
  用**本机那份** assistant / provider 配置。否则"我在手机上换了模型，桌面那条会话为什么
  还是旧的"会变成 bug 报告。
