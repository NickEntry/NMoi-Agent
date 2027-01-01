# 只读 review 的剩余项（D647 / D648 之后）

> 来源：`/chat/attachments/NMoi-Agent-review.md`（基线 `aa1d6ce`，2026-12-31 只读检查）。
> 挡住项 B1–B5 与 S1/S3/S4/S7/S11 的一部分已经落（D647），重试编排 / 报错块 / 子 AGENT 状态是 D648。
> 这一份只排**剩下的**，按建议的动手顺序。每条写清：为什么、动哪儿、怎么算做完。

## 0. 已经做完的（别重做）

| 项 | 状态 | 落点 |
|---|---|---|
| B1 整轮编辑一次提交 | D647 | `storage::blockedit::apply_turn_edits_with`、FFI `nmoi_storage_apply_unit_edits_json` 的 `removals`、`MessageEditScreen.save()` |
| B2 用户消息+附件+请求回执一个事务 | D647 | `HistoryStore::append_user_turn`、`Storage::append_user_turn_with_assets` |
| B3 定时任务写入串行 + 回执条件更新 | D647 | `ScheduleStore.mutate/recordRun/upsertChecked` |
| B4 合并恢复先写核对信息 | D647 | `BackupImport.writeMeta/applyPendingDatabase` |
| B5 分页游标按单元 | D647 | `load_units_window`（单元层过滤 + `has_newer` 用页末 `MAX(seq)`） |
| S1 搜索下推（助手范围） | D647 | `search_messages_in`、FFI `assistant`、`ConversationDrawer` 按 id 打开 |
| S3 世界书原子落盘 + 单写入者 | D647 | `LorebookStore.saveText`、`LorebookScreen.commit` |
| S4 工作区只取引用 | D647 | `WorkspaceRepository.resolveRef`、工具面板列表挪 IO |
| S7 计量指纹按内容 + 锁不跨 IO | D647 | `ChatScreen` 的 `snapshotFlow{draftState.value}`、`ContextMeter.ask` |
| S11 备份预检保持忙碌 | D647 | `BackupScreen` importLauncher |
| 重试编排 / 流式重试 / 报错块 / 子 AGENT 状态 | D648 | 见 `decisions.md` D648 |

## 1. 第一档三件（改动小、用户天天碰得到）——**已落（D649）**

### 1.1 S2 自动保存草稿（丢最后一字）——已完成（D649）
- **为什么**：`AssistantEditScreen` 的 `delay(300)` 在返回时被取消；`ProviderScreens` 的 300/800ms 防抖
  另外起协程，旧任务成功会回填 `models/activeModel` 并清掉待处理字段；`AppSettingsScreen` 一进来就用当前值
  调 setter（等于写一次）。
- **动哪儿**：`AssistantEditScreen.kt:234–278,323`、`ProviderScreens.kt:641–747,752–803,930,1328`、
  `AppSettingsScreen.kt:122–217,230`、`ModelRolesScreen.kt:424–426`、`LorebookScreen.kt:1382–1427,1970–1980`。
- **做法**：每个实体一份 `draftRevision / persistedRevision / dirty`；改动同步更内存草稿，写由一个写入者串行；
  返回/系统返回/关弹层走同一个 `requestLeave()`（先 flush 到当前快照，成功才退）；未改过的不写（写入次数 0）。
- **做完的判据**：输入最后一字后 0/50/250ms 返回都不丢；A 慢 B 快不覆盖；保存中再编辑不丢；只打开不编辑写入 0 次。

### 1.2 S8 缓存失效顺序（旧页盖新页）——已完成（D649）
- **为什么**：`ChatScreen` 的 `produceState` 读页与另一个 `LaunchedEffect(reloadKey)` 清缓存是两条路，
  读先返回旧页、随后清空而不再读；`PageCache` 有 5 页 LRU，但撤不回已命中的旧值。
- **动哪儿**：`ChatScreen.kt:1050–1089`、`ChatRepository.kt:38–75,125–158,278–305`。
- **做法**：写成功时先递增该会话的数据版本，再发刷新事件；`PageKey(dbIdentity, sessionId, direction, cursor, limit, version)`
  同时用于读、预取、发布；过时响应直接丢；`externalReload` 也进版本键。
- **判据**：预热缓存 → 编辑/删除 → 立刻返回，第一次可见的就是新版本；旧读最后完成也不覆盖。

### 1.3 S11 日志写入完成屏障——已完成（D649）
- **为什么**：`LogFile` 后台线程 `take` + `drainTo` 再写，`flush` 只轮询队列；清空后旧记录会复活，导出少尾段。
- **动哪儿**：`LogFile.kt:44–56,63–72,89–100,115–145`、`LogChannelScreen.kt`、`NLog.kt:101–102`。
- **做法**：同一队列里加 `Barrier(ack) / Clear(channel,ack) / Snapshot(channel,ack)`，控制消息不静默丢；
  确认后按稳定快照分块复制，不持锁等慢文档提供方；队列溢出计数进诊断页。
- **判据**：可暂停 writer，在批次已取出未写入时清空与导出，旧记录不复现。

## 2. 第二档（改动中等，影响手感）

### 2.1 S1 剩下两处
- **整轮编辑窗口**：`MessageEditScreen` 只读尾部 400 单元（`ChatRepository.load(limit=400)`），旧消息报
  「读不到」。要新增 `loadTurnAround(sessionId, messageId)`（存储 + FFI + JNI，**JNI 125 → 126**），
  按目标前后用户消息边界取完整轮（含工具结果、附件、修订号），并区分已删除 / 加载失败 / 范围错误。
- **会话信息计数**：`SessionInfo.kt:48–64` 的 `units` 用 `page.total`、消息数只遍历最后 10,000 单元、
  工具角色归类不清。改成存储层 `SELECT role, COUNT(*) ... GROUP BY role` + 单元总数，明确工具算哪类。
- **判据**：第 401 个倒序单元能编辑；跨边界的工具轮完整；10,001 单元会话计数对得上。

### 2.2 S3 词表那一半
- `TokenizerProfilesScreen.kt:78–91,180–201,346–364` 在选择文件回调里 `readBytes()` 整份进 Compose 状态；
  `TokenizerProfiles.kt:62,87` 的 32 MiB 限制在读完才判；`TokenizerProfileStore.kt:127–151` 建字符串 + JSON 树再写；
  `persist(next)` 失败写的 notice 会被成功提示盖掉且编辑器仍关闭。
- 做法：后台分块复制到独占临时文件，**实际读取字节数**超 `MAX_BYTES` 立即退出并清理；UI 只存 id/大小/状态；
  先验后换索引；`store.save(...).fold(onSuccess={ profiles=next; closeEditor() }, onFailure={ showError(it) })`。
- **判据**：32 MiB、32 MiB+1、未知长度流、替换旧词表时索引写失败、重开；没有假成功且旧版可用。

### 2.3 S4 剩下几处阻塞
- `WorkspaceRepository.measure` 仍会被 `list()` 在组合里调（`AssistantEditScreen`、`McpScreen`、`StorageTreeScreen`、
  `ToolsScreen`、`WorkspaceScreen`）；`resolveRef` 已经拆出来，剩下的改成「先出名字、容量异步补」。
- `Files/FilePreviewScreen.kt:82–104,164–174,273–277,330–376`：图片组合时 `decodeFile` 无采样；网页 `readText()` 读两遍；
  `FilePreviewParts.kt:64–84` 高亮整批生成。→ IO 取元数据 + 按视口采样解码 + 分段预览 + 只高亮可见行。
- `withStorageHandle`（`NmoiFfi.kt:779–815`、`StorageGate.kt:94–100`）不统一切 IO；调用方各自 `withContext(IO)`。
- `ChatScreen.kt:533–546` / `LorebookScreen.kt:166–169` 选图与导入世界书先整份读进内存。
- **判据**：五万文件目录打开终端不触发子树扫描；8000×6000 图不 OOM；StrictMode 看 Java 路径。

### 2.4 S7 剩下的一半（输入框两份草稿）
- `ChatComposer.kt:828–854` TextWatcher 双向转字符串；`ChatScreen.kt:229–239,696–701` 一条订阅每改一次就
  `DraftStore.apply()`，另一条 100ms 后写含文字与附件的快照；`MessageEditField.kt:90–100` 整篇转换。
- 做法：内部输入只发一次文本快照，外部重置用独立 revision；草稿只有一个持久化版本，附件按内容变化更新；
  发送清空也走同一队列。
- **判据**：长文连续输入无光标跳动、无旧草稿复活；发送后立刻切会话不串。

## 3. 第三档（大改，单独一轮）

### 3.1 S6 Markdown 解析 / 布局虚拟化
- `ChatMessageList.kt:276–288,461–463` 用了 `remember(units)` + `LazyColumn` + 稳定键，但
  `ProcessRows.kt` 的分片只在满足条件时切（4,000 字符 / 目标 1,600），超长代码块与宽表格不切；
  `Markdown.kt:458–463,503–528,537–550,816–844,925–960` 普通正文首次组合内解析，流式每版从头解析。
- 做法：`buildRows` 与块解析放 Default，按 `(messageId, revision, rendererVersion)` 缓存语法树并按字节淘汰；
  流式只保留已闭合前缀；长代码按行块、大表格窗口化；保留全文复制与选区。
- **判据**：10 万字符（单段 / 200 段 / 单围栏 / 宽表 / 公式）记录 buildRows、解析、首块布局、GC；
  分段前后文本、复制内容、滚动锚点一致。

### 3.2 S5 流式增量协议
- `ffi/turn.rs:129–164,219–232,253–261,2187–2214` 只保留有限字节、返回最多 8192 字节的 UTF-8 安全尾段 + 总码点数；
  `LiveStream.kt:122–130,175–224` 每次对已有字符串计码点并做不可变拼接。已收到的 100 码点、下一次总数 10,100、
  尾段只有 8,192 时，`need > tailPoints` 会直接丢前文。
- 做法：按 `(turnId, round, channel)` 分通道维护累计游标与内容；原生快照一次锁内取 round / 起止偏移 / 尾段；
  缺口优先回补，超出保留窗时明确显示「部分内容」，完成后取权威消息；追尾按显示版本 + 末项高度触发，
  用户上滑立刻停跟随。
- **判据**：慢流、突发 10 KiB、中英混排、表情、切后台再回、手动上滑、结束时最后一次贴底。

### 3.3 S9 页面过渡（两棵页面树）
- `MainActivity.kt:732–739,1163,1175–1182`、`PageHost.kt:50–70,144–170,209–269,297–313`：连续预览页切换时
  新旧内容同时组合，`PageReady` 只有一份全局回调、不带路由与重试代次。
- 做法：`ReadyToken(routeKey, attempt)` 随页传入；过渡期只留一份真实页面 + 同高度骨架；过渡层禁点击/焦点/读屏语义；
  栈只存路由 ID、锚点与草稿引用。
- **判据**：设置 → 供应商 → 编辑页快速进出，迟到 ready 不落到新页；一次点击只导航一次。

### 3.4 S10 终端锁
- `Terminal/TerminalSessions.kt:152–186,200–219,246,263` 读循环 16ms 延迟；`VtTerminal.kt:61–71,85–102,162–168,177`
  feed / resize / withFrame 共用锁，改网格会重放最多约 1 MiB；`TerminalCanvas.kt:118–121,158–173,201–232`
  在 `withFrame` 回调里绘制。
- 做法：后台串行处理字节 / 回执 / 网格变化，尺寸变化合并未开始的中间尺寸；锁内只发布只读可见行快照与光标，
  锁外绘制（行级不可变副本 + 脏行复用）；活跃会话一帧最多一份显示快照。
- **判据**：多会话并行、持续彩色输出、CJK 宽字符、回滚历史、IME 开合；回显与最后屏幕内容不能说谎。

## 4. 只有真机能验的

`notes/verification-sheet.md` 193–224 全部没走。其中 **204–211**（D644–D646 多端点 / 子 AGENT / Vertex）
与 **212–218**（D647）、**219–224**（D648）是本轮之后新加的。

## 5. 顺序与理由

1. **S2 → S8 → S11**：三件都小、都在日常路径上，且不会互相踩。
2. **S1 剩两处 → S3 词表 → S4 剩处 → S7 剩处**：读到的对象先对（S1），再管内存与阻塞。
3. **S6 → S5 → S9 → S10**：都是结构性改动，一轮一件，改完按 review §四的验收矩阵打点。
4. 每批收尾照旧：推两端 → 三份 CI 绿 → 拉 APK 核对七样/JNI/签名 → 更新 `build.md` §6 与 `decisions.md`。
