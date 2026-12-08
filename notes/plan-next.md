# 下一轮计划

> 2026-12-01 第二次重写。§1 是上一轮（D478–D485）的交付记录，§2 是这一轮
> （D486–D489）的，§2.5 起是**还没做的**。
>
> 读这份之前先读：`notes/decisions.md` 的 D478–D489、`notes/verification-sheet.md`
> 的 V219–V225。

---

## 0. 一条法律约束（每一轮都要记）

**Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。** `notes/PLAN.md` 第 208 行写过：
「只参考 UI/交互设计，**不复制代码**；若将来要抄代码，整个项目必须转 AGPL」。

所以从 Kelivo 导入这一件事**只能按文件格式实现**：拿真的备份文件看表结构，
用我们自己写的 SQL 读。为了搞清格式读过它的 `app_database.dart` 与
`message_part.dart`（看表名与 payload 契约），**没有复制任何代码**。

---

## 1. 已交付（2026-11-30 ～ 12-01，D478–D485）

八件事，全部 CI 绿、APK 已拉。细节在 `notes/decisions.md` 对应编号，这里只留结论。

**终端（D478 / D482）** —— 真 PTY 界面：VT 解析器 + Canvas 网格 + 历史回翻。
输入走自己实现的 `InputConnection`（`TerminalImeView`），退格 / 回车 / 拼音都对。
底部那排多余的系统键已删。
**没走真机判据**：V219（14 条）、V223 第 141 条。

**备份导入（D479 / D483）** —— 先造合并结果 → 校验 → 才落盘；库落
`nmoi.db.restore-pending` 等冷启动换。启动清扫 + 待换库的出口都有。
导入提速：一次开库、一个事务写完一批会话（原来是每条消息开一次库）。
**没走真机判据**：V220（9 条）、V223 第 143 条。

**从 Kelivo 导入（D481）** —— 四类：供应商（类型/端点/key/模型）、助手（名字/
系统提示词/绑的模型）、世界书（整册）、会话（标题/消息/角色）。详细参数不带。
id 全部重分配，key 进 Vault。
**没走真机判据**：V222（9 条）。**这一条要用户再给一份真备份**。

**模型快照（D481）** —— `data/models.snapshot.json` 2026-11-02 → 11-30，
3719 → 4472 条（`--keep-retired` 把下架的 1288 条补回来，零丢失）。

**供应商页（D483）** —— 启用/停用胶囊（停用整行压暗）、多选（加号左边方形对号）、
左滑删除。三条互不影响：排序、左滑、多选都照旧。

**7z 并行（D484）** —— 压缩与解压各 8 线程。本机 3 核实测：压 324 s → 116 s，
解 9.36 s → 2.04 s，内容逐字节一致。
**没走真机判据**：V224（4 条）。

**界面收尾（D485）** —— 去掉三处黑框里的小字（备份页按钮说明、导入页行内说明、
设置首页右侧摘要）。

**当前 APK**：20,590,793 字节 / `bd5be7d54caa4d02092574103fbdfe91` / commit `5810ca4`。

---

## 2. 这一轮做完的（D486–D489，2026-12-01）

计划里排的四件事，三件做完，一件**卡在只有用户能给的东西上**。

**容器终端（D486）** —— `ShellTargets.container` 不再是灰的。卡点正如计划所写：
proot 那一长串 `-b` 绑定原来只在 `EnvirSpec::command` 里拼一遍。抽成
`proot_prefix` / `proot_env` / `terminal_argv` 三个方法，命令与终端**逐字相同**；
界面通过 `nmoi_pty_container_argv_json` 现算命令行，不自己拼。
`--link2symlink`（`apt` 要建硬链接）+ `--kill-on-exit`（App 被杀时 tracee 一起走）。
**没走真机判据**：V225 第 145 条（9 项，其中 `pwd` 是 `/workspace` 是唯一判据）。

**终端两个小口子（D487 / D488）** —— 手指上下拖翻历史（余数留着，慢拖不卡、快拖不跳）；
`?2004` 括号粘贴（粘进 `vim` 不再被自动缩进一层层推右）。
**没走真机判据**：V225 第 146 条（5 项）。

**合并导入的两个洞（D489）** —— 清扫抽成 `CacheSweep`（4 条单测：三个前缀都扫、
前缀之外不碰、空目录、目录不存在）；换库失败的原因写进 `SharedPreferences`，
备份页多一行红字「上次没换成 · N 分钟前：<原因>」。
**没走真机判据**：V225 第 147 条（4 项）。

---

## 2.5 这一轮做完的（D490，2026-12-02）

**Kelivo 导入的附件**（原 §2.2）—— 上一轮记成"卡在要真备份"，**那个判断是错的**：
格式可以从它公开的 schema 查清，不必等包。查清三样之后按文件格式实现完了。

`PlanMessage.attachments` 带 `{kind, root, relative}`（URI 拆出来的两段，**不拼宿主路径**）；
附件跟消息在**同一个事务**里落盘 + 写 `attachments`（消息 id 是这一层算的，
交回界面再补等于要它反推）；落点跟"用户自己发的那张图"完全一致
（图片 `images/`、文件 `chat/attachments/`）；只带附件没有字的消息保住并补占位句
（与 `ChatScreen` 同一套口径）；跳过的每一条都点名（缺文件 / 空 / 超上限 / 认不出格式）。

界面侧 `AttachmentStage` 从 zip 解到 `staging/att/<序号>`，路径逃逸挡两次。

**没走真机判据**：V226（5 条）。**仍然需要一份真备份**——但这次是为了验，
不是为了做（单测那份库是按实测形状造的，验的是"读得出来、挂得对、落得对"）。

---

## 2.6 这一轮做完的（D491，2026-12-02）

用户要的是「看看还有什么功能没做好没接好」。先把上一份交接单里的**抽样**做成**闭合**，
再按 A → B → C → D 修。

**闭合**：`SettingsGroup` 的 12 组、`Route` 的 33 个、99 个 `external fun`、
core 注册的工具、每个 `onHint` 文案，逐个数过。判据写成脚本
`python3 scripts/check_settings_groups.py`（新），做过先红后绿四个场景。

**修的**（每条一句）：

- **死代码埋了 4 条"待接"文案**：`else -> GroupScreen` 一次都进不去（12 组全被前面接走），
  而 `GroupScreen` 只会在 `Defaults` 时列条目、`Defaults` 又走 `ModelRolesScreen`。
  删 `GroupScreen.kt` + `PendingRow` / `pendingRows`；那 6 个不该来的组给 `RouteMismatchScreen`
  作具名出口，不是空白。
- **翻译一个灰一个通**：动作行第 4 颗图标写死 `enabled = false`，而「更多 → 翻译这条」是真的。
  两颗走同一个动作，源按 id 现取。
- **「＋」里的技能是假入口**：那行写「技能待接（P5.5）」，而 `SkillsScreen` 早就是活的。
  两处打开同一屏。
- **构建号那句会过期**：新增 `BuildInfo`（`PackageManager` 现读版本号），
  那句话改成「版本 <现读> · 提交号没有接」。
- **迷你地图接上**（原 §6.5 C 第一条）：`previews()` 之前一个调用点都没有。补了
  `UnitPreview.first_seq`（翻页游标是 seq，不是 unit_id），位置键最上面多一颗打开
  `MiniMapSheet`，点一行走 `PageAnchor.After(seq - 1)`。

**验证**：storage **90**（+1）、core **983**、ffi **80**；clippy / fmt 干净；
kotlinc 全量类型检查除已知 `R` 之外零 error（改前改后各一次）；
五个脚本全过；JNI 仍 99。

**没修**（写清为什么）：TTS 那颗图标（`Speak` 是模型工具，界面侧没有"对话之外调工具"的 FFI，
要加就得动符号数）；MCP / 创建分支 / 递归扫描 / IPv4 / HF tokenizer（真没做）；
三个 `terminal*Json` JNI 方法 0 调用点（D395 旧命令式终端留下的，删不删问用户）。

**没走真机判据**：迷你地图的手感、翻译图标点下去的样子。

## 2.7 这一轮做完的（D494，2026-12-03）

§8 的第二步：把**压缩判据与切点**切到与面板、绝对线同一个估算器。

- `session.rs` 生成后的判据：`unit.token_total()` + `estimate_tokens` → `tokens_of(&estimator, …)`；
- `divider::choose_cut_for_budget_with` / `CompressionJob::start_with` 收计数闭包；
- `nmoi_compress_plan_json` / `_run_json` 收可选 `model` + `tokenizer`，
  **不给 `model` 就退回旧口径**；JNI 仍 99；
- Kotlin：`CompressRunner.plan` 与 `run` 带上同一个模型与同一份词表
  （`plan` 以前只给会话，两处切点会不同）。

**验证**：core **999**（+3）、ffi 81、storage 90；clippy / fmt 干净；
kotlinc 除 9 条既有 `R` 之外零 error；先红后绿一条（旧口径 5、新口径 ≥ 60）。
**未实测**：真机上"面板里的切点"与"压完窗口大小"是否对得上（V227）。

**§8 第 4 步（删 `bpe.rs` / `class.rs`）仍然不做**，等这一步真机对过账。

## 2.8 这一轮做完的（D496，2026-12-03 下午）

**1017 词表随包带**，成为所有模型的兜底；`cl100k` 退役；词表外内容按字节估。

- `assets/tokenizers/builtin-1017.json`（6,367,257 字节，MIT，128k 词表）+
  `LICENSES/MIT-deepseek-tokenizer.txt`
- `BuiltinTokenizer`：首次用到拷到 `files/tokenizers/builtin-1017.json`，
  `.ok` 记字节数，写完才改名；`tokenizerPath` 变 `suspend`
- `hf.rs`：未知字节不再丢（一个算一个）；Unigram/WordPiece 的未知字符按
  `ceil(字节 × 0.7)`——0.7 是实测最坏一档（base64 0.695）
- `bpe.rs`：`Vocab::Cl100k` 删掉，`vocab_for_model` 一律 `O200k`

**验证**：core **999**、ffi **81**、clippy/fmt 干净；包内那份用 `hf_tokenize` 跑过
（`vocab=128000`、解析 3233 ms、`hello 你好 世界` 的 id 与 D441 逐字相同）；
kotlinc 9 条既有 `R`；JNI 仍 99。
**未实测**：真机上首次落地与解析耗时、APK 增量、删掉落地文件后能自己重拷。

## 2.9 这一轮做完的（D497–D500，2026-12-03 晚）

- **D497**：内置兜底词表的绝对线判定乘 1.1（`BUILTIN_SAFETY`），命中导入条目仍是 1.0；
  三条 JSON 各带一位 `tokenizer_builtin`，同源于 `tokenizerChoice(...)`。
- **D498**：本地不再跑 cargo；CI 拆成 `verify.yml`（Rust）+ `ci.yml`（出包）。
- **D499**：再拆出 `android-check.yml`（源码对账 6 条 + Kotlin 编译 + 单测，不编 Rust）；
  三份都带 `concurrency: cancel-in-progress`。
- **D500**：压缩的四道长度闸切到真词表（`tokens::Count`）。

**验证**：`verify` / `android-check` / `ci` 三份在同一个 commit（`acb1e2b`）上全绿；
那一轮的 APK 与上一份**逐字节相同**（22,065,294 / `b9c61418`）——构建链目前可复现。
**未实测**：D500 那几条闸在真机上与端点的对账（要一份真词表 + 真会话，V227 一起走）。

## 2.10 这一轮做完的（D505，2026-12-04）

MCP 的第二步：FFI 两条（`nmoi_mcp_probe_json` / `nmoi_mcp_call_json`）+ `McpRepository`
（`files/mcp.json`，请求头进 vault）+ 列表/编辑页 + 聊天页 MCP 那一组从死壳换成真条目。
JNI 97 → 99。**工具还没进对话**，所以界面上没有工具级开关（理由见 D505）。

验证：`verify` 47389144454（core 1008 / ffi 90 / storage 90，clippy 1.75 阻塞绿）、
`android-check` 47389145064、`ci` 47389144764（APK 22,183,958 / `cc8e6546`）。
**未实测**：真机上连三种传输、容器那一档、STDIO 在 Android 上摘 `LD_PRELOAD`（V231）。

下一步是"工具进对话"：`turn_run` 收 MCP 那一份 → 注册 `mcp__<id>__<tool>` 进 `ToolRegistry`
→ `gate::plan_tools` 已经认这个前缀与 `connected_mcp` → 再补工具级开关。

---

## 2.11 这一轮做完的（D506，2026-12-04 晚）

MCP 第三步：**工具进对话**。`turn_run` / `regenerate` 收 `mcp` 数组（服务器 spec + 工具清单）
→ `ToolRegistry::register_mcp` 注册 `mcp__<id>__<工具>` → 适配器每次调用起一次会话。
界面两颗开关都真的有后果：服务器那颗决定"带不带"，工具那颗走 `tools_off` 决定"声明不声明"。

验证：`verify` 47417295938（core 1011 / ffi 94 / storage 90，clippy 1.75 阻塞绿）、
`android-check` 47417295964、`ci` 47417295994（APK 22,193,102 / `e131e537`）。
**未实测**：真机上模型真的调用一个 MCP 工具那条整链路（V232）。

剩下的：`OAuth`、Linux 端 STDIO 的 shell 那一格、没有后台定时探活。

---

## 2.12 这一轮做完的（D507，2026-12-05）

MCP 的可用性收尾三件：进列表页自动探一次「从没连过」的服务器（带进度）+
「重新检测全部」文字按钮；新加一台默认落在容器那一档（Android 宿主没有 node）；
两档 `cwd` 的坐标系判据抽成 `mcpCwdProblem`（保存与测试连接前都过）。

**未实测**：真机上的等待感、批量探测的进度、默认容器第一把就成功（V233）。

---

## 2.13 这一轮做完的（D508–D509，2026-12-05）

MCP 的两处"不该有的坏法"：

- **D508**：STDIO 的 stderr 不再丢掉 → server 起不来时，`cannot find module 'x'` 那句原话
  会出现在错误里，而不是只有一句"server 关掉了 stdout"。
- **D509**：STDIO 的读有上限了（读线程 + `recv_timeout`，默认 120 s，可配 `timeout_ms`）。
  卡住的 server 不再挂住整轮；超时之后仍然带 stderr。

验证：`verify` 47506352869（core 1014 / ffi 95 / storage 90，clippy 1.75 阻塞绿）、
`ci` 47506352842（APK 22,216,898 / `0e0b8d93`）。
**未实测**：真机上"起来但不回话"的 server 多久变成超时（V233 第 8 条）。

MCP 现在只剩一件没做：**OAuth**（现在只能手填 `Bearer`）。那一条要浏览器跳转 + 回调 +
动态注册，没有真机验不了整条链路，先不动。

---

## 2.14 这一轮做完的（D510，2026-12-05）

**会话搜索**（第一个"待接"变真）：storage 加 `search_messages`（只搜当前版本的正文块、
一条消息一条命中、空查询回空、`%`/`_` 转义）、core 加 `search::snippet_around`（5 条单测）、
FFI/JNI 一条（JNI 99 → 100）、抽屉里的搜索框变成真的能打字（保留两态与右滑切换，防抖 250 ms）。

验证：`verify` 47543591197（core 1019 / storage 95 / ffi 95，clippy 1.75 阻塞绿）、
`android-check` 47543591309、`ci` 47543591254（APK 22,239,278 / `2c6a4fc8`）。
**未实测**：真机上的打字手感与点击跳转（V234）。

下一件：文件预览的「打开方式 / 分享 / 导出」（三颗现在都说"要等 Intent 那一层"）。

---

## 2.15 这一轮做完的（D511，2026-12-05）

**文件预览的三颗按钮**（第二个"待接"变真）：`FileIntents`（FileProvider + ACTION_VIEW /
ACTION_SEND / ACTION_CREATE_DOCUMENT）+ manifest 里那个 provider + `res/xml/file_paths.xml`。
导出走 SAF，不要存储权限。

验证：`android-check` 47545482833、`ci` 47545482832（APK 22,247,526 / `abd20e49`，JNI 100）。
**未实测**：真机上三条动作各自能不能成（V235）——FileProvider 配错的表现是"空文件"，很安静。

---

### 顺手记一笔（下一轮清）

`ui/ConversationDrawer.kt` 第 727 行那句注释还写着"点搜索/助手头像这类'还没接'的地方"——
搜索已经接了，这句话只在说助手头像。改注释会触发一轮 android-check（`.kt` 变动），
所以留到下一批动这一行时一起改，别为一句注释打一次包。

## 2.16 这一轮做完的（D512，2026-12-05）

**创建分支**（第三个"待接"变真）：storage 的 `branch_conversation`（复制前缀、切点按单元）、
FFI/JNI 一条（JNI 100 → 101）、菜单项接上（成功后压一层新页面，返回回到原会话）。

验证：`verify` 47554869948（storage 98 / core 1019 / ffi 95，clippy 1.75 阻塞绿）、
`android-check` 47554869895、`ci` 47554869855（APK 22,253,978 / `ea9928da`）。
**未实测**：真机上分叉之后两边互不影响（V236）。

### 顺手清了

`ui/ConversationDrawer.kt` 那句"点搜索这类还没接的地方"的注释（搜索上一轮已经接了）。

### 下一件

**提示词编辑**（`PromptsScreen` 现在是只读）：写 `settings(assistant, …)` + 占位符校验，
纯客户端、能靠单测验。

---

## 2.17 这一轮做完的（D513，2026-12-06）

**失败自动重试接上设置面**：`turn_run` / `regenerate` 各读一个 `retry` 布尔，
`true` = 出厂 `RetryPolicy`（停止表在前、总预算 180 s）；应用设置 → 生成 里一颗开关，
默认关。`turn.rs` 里那句 `retry: None` 的注释终于可以删了。

验证：`verify` 47557571638（+2 FFI 单测，clippy 1.75 阻塞绿）、
`android-check` 47621159124、`ci` 47621159069（APK 22,258,850 / `2db88541`）。
**未实测**：真机上撞 429 时开着会等一会儿再发、关着立刻报（V237）。

### 为什么没做「提示词编辑」

原计划下一件是它，读了代码之后发现不只是界面：那 7 条压缩提示词目前是
`compress/runner.rs` 里的内联字符串，**没有按 id 的注册表**，也没有"覆盖值从哪来"这一层。
要做得先做 registry + 覆盖注入 + 占位符校验，再是界面——那是 compression 管线的一次改动，
不适合和别的混在一批。所以这一轮先做"只差接线"的那一件（自动重试），
提示词编辑单独排一轮。

---

## 2.18 这一轮做完的（D514，2026-12-06）

**压缩提示词可编辑**：core 的 `prompts` 登记表（1 条真的 + 6 条计划）、`LoopConfig.scaffold`
覆盖（空白不算）、`Scope::Prompt`（存 `{"body":…}`）、`nmoi_prompts_json`（界面从这儿取默认
正文）、`PromptsScreen` 重写 + `PromptEditScreen`（保存 / 恢复默认=删覆盖）。

顺带把一页"半真半假"的清单改诚实了：那六条从 0.15x 起就列着，代码里一直没有。

验证：`verify` 47624556635（core 1025，+6）、`android-check` 47656356323、
`ci` 47656356390（APK 22,286,362 / `2c2a1e1b`，JNI 102）。
**未实测**：真机上改动真的进压缩、恢复默认回到原样（V238）。

---

## 2.19 这一轮做完的（D515，2026-12-06 晚）

**「我」的名字与头像**：`ProfileRules`（名字规整 + 头像文件名/缩放/扫旧的规矩，纯逻辑、20 条单测）、
`AvatarStore`（解码 → 缩到 256 → 编码 → 先写 tmp 再改名 → 扫旧的）、
`UserProfile`（两样都存成 Compose 状态，抽屉 / 聊天页 / 分享署名三处共用）、
`UserProfileSheet`（抽屉顶上那颗点下去真的能改）。

抽屉里的首字圆标与聊天页每条用户消息的抬头换成同一个 `UserAvatar`：有头像画头像，
没有回落首字。助手那一侧仍是首字（助手还没有头像字节）。

验证：`ProfileRulesTest` 20 条 + 六个源码对账脚本；`android-check` 47667065366（编译 + 单测）、
`ci` 47667065286（APK 22,307,194 / `13ce5abf`，JNI 102）。
**未实测**：真机上选图 / 换头像 / 改名 / 去掉 / 换回旧的 / 重启后还在（V239）。

---

## 2.20 这一轮做完的（D516，2026-12-06 晚）

**主题色**：`AccentMath`（WCAG 对比度、混色、换明度，纯 Int 算术）、`Accent`（六档种子 +
深浅两套现算的四个角色）、`ThemeStore.accent`、`schemeFor(dark, accent)`。
外观页那三块示意色块换成真能选的六档（外环 + 对号，不只靠颜色）；默认那一档
**原样返回**，一个字面值都没动。

验证：`AccentTest` 14 条 + 六个源码对账脚本；`android-check` 47671187659（中途红过一次：
`NMoiTheme` 公开函数暴露 internal 参数类型）、`ci` 47671187933
（APK 22,319,350 / `3926ac7b`，JNI 102）。
**未实测**：真机上换色 / 深浅各一眼 / 重启后还在 / 默认档与升级前一致（V240）。

---

## 2.21 这一轮做完的（D517，2026-12-06 深夜）

**分享成图片**：`ShareDoc`（两个出口同源的一份结构 + Markdown 渲染，纯 Kotlin、10 条单测）、
`ShareCard`（1080 宽的卡片图：标题 + 每消息一张卡 + 页脚；6000 px 高度上限，
装不下的那条截正文并写明）。分享面板那颗灰按钮现在能按，走 `FileIntents.share`。

验证：`ShareDocTest` 10 条 + 六个源码对账脚本；`android-check` 47680054888、
`ci` 47680054800（APK 22,332,338 / `82529001`，JNI 102）。
**未实测**：真机上出图、长消息被截的样子、深浅两张、发给别的应用收得到（V241）。

---

## 2.22 这一轮做完的（D518，2026-12-06）

**拍照**：`CameraShot`（先建空文件 → 自己拼 `ACTION_IMAGE_CAPTURE` 的 Intent（读+写标志
+ clipData）→ 拍完读字节并删文件；扫旧的只认自己的名字、留 2 份）、
`AttachmentStore.pendingImageOf`（相册选图与拍照同一条路，压缩/8 MB 闸/base64 一处）。
清单里**故意不声明** `CAMERA`——这条路不需要它，声明了反而多一道权限框。
顺手把「音频」那格错话改掉：音频从「上传文件」选是通的，没接的只是录音。

验证：`CameraShotTest` 4 条 + 六个源码对账脚本；`android-check` 47685673299、
`ci` 47685673248（APK 22,337,666 / `9f266f37`，JNI 102）。
**未实测**：真机上拍照入列、取消不留文件、没有相机应用时那句话、照片确实被压过（V242）。

---

## 2.23 这一轮做完的（D519，2026-12-06）

**录一段**：`AudioRecorder`（`MediaRecorder` 出 m4a，最长 120 秒、到点自停，
`stop()` 抛异常时以文件为准；扫旧只认自己的名字、留 2 份）、`FileAttach.readFile`
（本地文件 → 待发附件，与「上传文件」同一套上限）、输入区上方的录音条（红点 + 秒数 + 放弃/停止）。
`RECORD_AUDIO` 是运行时权限（第一次按才要），清单里同时声明
`microphone required=false`；`CAMERA` 仍然**没有**。返回键第一支改成"放弃这段录音"。

验证：`AudioRecorderTest` 7 条 + 六个源码对账脚本；包里的清单核过 `RECORD_AUDIO` 在、`CAMERA` 不在。
**未实测**：真机上要权限、录完进待发、转写进正文、到点自停、返回放弃、麦克风被占用（V243）。

---

## 2.24 这一轮做完的（D521，2026-12-06 深夜）

**搜索内置**：`SearchChannel`（八家预置 + 请求头拼法 + `argumentsFor` 按对面 schema 填参数；
纯逻辑、18 条单测）、`SearchRepository`（`search.json` + `Vault` 存 key + 合成一台 id `web`
的服务器 + `turnSpec`）、`SearchPanel`（八家 chip / 地址 / key / 条数 / 抓正文 / 测一下）。
`TurnRepository` 把它并进这一轮的 `mcp` 数组——**落库就是正常的工具块**。
D520 那版"MCP 页预置"已删除：MCP 页回到"想填什么填什么"。

参数（模型自己填）：query / count / include_domains / exclude_domains / freshness / fetch；
对面没声明的字段不发，并回报"这家不支持"。

验证：`SearchChannelTest` 18 条 + 六个源码对账脚本；`android-check` 47758348994、
`ci` 47758348988（APK 22,392,002 / `c0336c28`，JNI 102）。
**未实测**：真机上贴 key「测一下」、模型真调一次、工具块真的落库（V244）。

**下一步（D522，未做）**：文本工具协议——不支持工具调用的模型，工具说明进提示词、
输出里的 `<tool>` 解析回工具块、请求里去掉 `tools` 字段。落点写在 `decisions.md` D522。

---

## 2.25 这一轮做完的（D522，2026-12-07）

**文本工具协议**：不支持工具调用的模型也有工具用了——`ToolPlan.text`（过同样门控的工具名）、
`tooldefs::render_text`（工具清单 + 参数 schema 原文）、`toolparse`（`<tool name="x">{json}</tool>`
与老 `<tool_call>` 并存，`FORMAT_HINT` 是唯一一处格式说明）、`TurnPlan::tool_instructions`、
`ChatRequest.text_tools`（`wire::expand_for` 降级 + 四个端口不发 `tools`）。
**库里仍然是工具块**——只有发出去的那一份变了。

验证：`verify` 47819752037（core 1035）、`ci` 47819751877（APK 22,395,858 / `443db5e0`，JNI 102）。
中途红过三轮：`capabilities` 是方法不是字段、clippy 的单字符 `push_str("：")`、
两条用例的期望写错（门控那一支与 JSON 转义）。
**未实测**：真机上让不支持工具的模型真的照着提示词调一次、库里的工具块、换模型继续聊（V245）。

---

## 2.26 这一轮做完的（计划，不是代码）（2026-12-07）

用户 2026-12-07 给了三件事：ASR 怎么适配、「查看图片」改「查看媒体」、三类媒体都要支持。
这一轮交的是**计划 + 选型**（`modality.md` §7–§11），代码没动：

- **ASR（D523）**：一套 OpenAI 兼容 `/audio/transcriptions` + 自定义 base_url / model / key，
  云端与"本机自起服务"共用同一条路；**不做** App 内模型下载管理（要 CMake 构建链 + 3 GB 模型，
  而本机服务已经能给离线）；现有 `ModelRole::Audio` 留作兜底。
- **查看媒体（D524）**：核心里 `MediaKind` / `ContextImage.kind` / 四类上限都已经有了，
  缺的是工具改名、`runtime` 按 kind 序列化、能力位三样。五步：能力位与拒绝 → 按 kind 序列化
  （先 Gemini）→ 音频优先转写 → 视频抽帧/转写 → 收集端。

下一步按 `modality.md` §9.2 的顺序动，第一步（能力位 + 拒绝）最小、可先验证。

---

## 2.27 这一轮做完的（D524 第一步 + D525，2026-12-07）

**媒体能力位与改名**：`ProviderCapabilities` 加 `audio` / `video` / `document`（旧快照缺键
按 false 读，`OverrideState` 补了 `Default`）；`View-Image` → **`View-Media`**，
认四类、按模型能力**拒绝并给出路**（音频先转写 / 视频抽帧 / 文档换模型），不收就不登记。
`ToolContext.media` 由 `TurnPlan::capabilities()` 填。Kotlin 侧工具分组、图标、测试一并改名。

**模型快照构建期现抓（D525）**：`ci.yml` 在 gradle 之前跑 `fetch_models.py --keep-retired`
+ `model_rules.py`；抓不到网退回仓库那一份并打 warning。`data/model-rules.json` 收例外
（只许改 `profile.*`、路径错就退出、`why` 必填、id 不在只警告）。
`fetch_models.py` 顺带把 `audio` / `video` / `document` 写进快照。`verify.yml` 加了一步
离线自检（脚本能解析 + 规则合法）。

验证：`verify` 47867581852、`ci` 47867581681（APK **22,417,238** / `3e764195`；
包内快照 **4594** 条、`fetched_at` 就是构建那一刻、能力位里已有那三个键）。
中途红过四轮，全部是**类型与断言**：`serde(default)` 要字段类型有 `Default`、
`CapabilityOverrides` 先补的 `Default` 用错了层次、路径模式那条断言还在比「查看图像」。

**未实测**：真机上让只收图的模型拉一段 mp4（应当被拒并给出路）、`assets` 里那份快照的日期（V246/V168）。

---

## 2.28 这一轮做完的（D526，2026-12-07）

**四类媒体各算各的上限**：`images::MediaLimits`（图 20 / 视频 4 / 音频 4 / 文档 4，各自 1–100），
`add` 只按同类收（图片满了不挤音频）、位次按同类、`trim` 按类各留；
`TurnConfig` / `ToolContext` / FFI 的四个数；`AppSettings.videoLimit/audioLimit`；
设置页那一卡从"一个数"变成**图片 / 视频 / 音频三行**。

**「多媒体上下文」那一层**：标题改名，顶部四颗 chip（全部 / 图片 / 视频 / 音频，各带数量），
按筛选写"图片 3 / 20 份"；空态分成"这一类是空的"与"整份清单是空的"两种。

验证：`verify` 47875586842（core 1039）、`ci` 47875586623（APK 22,427,474 / `1dea1e30`）。
中途红过三轮，全是签名跟着改没改全（`with_images` 两处、一条断言还在按全局位次算）。
**未实测**：真机上视频到顶只丢视频、三行改完立刻生效、四颗 chip（V247）。

---

## 3. 真机判据（这一轮攒下来的，按优先级）

全部在 `notes/verification-sheet.md`，编号都在。**这些没走，就等于没验过。**

| 编号 | 是什么 | 要用户做什么 |
|---|---|---|
| **V219**（14 条） | 终端：`read` 等输入 / `cd` 生效 / `vim` 退出恢复 / 中文换行 / 旋转 | 装新 APK 直接走 |
| **V222**（9 条） | 从 Kelivo 导入四类数据 | **要先给一份真备份** |
| **V220**（9 条） | 合并导入：坏包不动本机 / 启动清扫 / 待换库出口 | 装新 APK 直接走 |
| **V223**（3 组） | 输入法退格回车 / 供应商启用多选左滑 / 导入耗时 | 装新 APK 直接走 |
| **V224**（4 条） | 7z 并行：耗时与内容一致 | 装新 APK 直接走 |
| **V225**（3 组 18 项） | 容器终端 `pwd=/workspace` + `apt` / 拖画布翻历史 + 粘进 `vim` / 换库失败那句话 | 装新 APK，**先装好隔离环境** |
| **V226**（5 项） | 从 Kelivo 导入的图片与文件：看得见、点得开、挂对消息 | **要给一份真备份** |
| **V227**（2 项） | 压缩面板里的切点与压完窗口大小对得上（D494）；导入词表后同一条会话前后两次 plan 一致 | 装新 APK + 导一份词表 |
| **V228**（6 项） | 内置 1017 词表落地（`.ok` 与 6,367,257 字节）、第二次启动不重拷、删掉能自己回来、面板级别不是"字符近似"（D496） | 装新 APK，先别进会话 |

**V222 排在最前是因为它只能靠用户**：单测里那份库是按实测形状造的，
验的是"读得出来、认得对"，不是"真包能读"。

---

## 4. 更远的（不急，写下来免得忘）

- **§6（usage 落库 + 消息尾部那一行）早就做完了**——D442（2026-11-26，schema v22 那四条
  `ALTER TABLE messages` 就是它）。上一份交接单写"这一轮没做"是错的，别照着重做。
- ~~**§8 剩下的**~~ —— **已做完（D500）**：窗口切点/判据（D494）+ 压缩的四道长度闸
  （摘要上限 / 摘录 / 文件节 / 兜底列表）都按这一轮的词表数；`bpe.rs` 瘦成单份 o200k 兜底（D496）。
  `compress.rs` 里还剩三处 `estimate_tokens`，是**库里那一列的口径**（写库时算的 L0），
  故意不换——换了会让同一列混两种口径。
- ~~HF tokenizer 接进 `Estimator`~~ —— **已做（D493）**：`Level::L2` 单列一档，
  `turn_run` / `regenerate_turn` / `context_breakdown` 各收一个可选的 `tokenizer` 路径
  （只加 JSON 字段，JNI 仍 99）。剩下的是 §6 usage 落库与 §8 旧估算退役。
- ~~`facts::extract` 认不出 IPv4~~ —— **已做（D492）**：新增 `FactKind::Address`，
  端口单独留一条数字。这是**行为变更**：以前能过的摘要现在会因丢地址被拒。
- ~~递归扫描四个字段~~ —— **已做（D492）**：册级开关 + 三个条目级字段都生效，
  8 层上限；界面上补了册设置面板（以前册级那几项根本没有入口）。
- **TTS 的用户侧入口**：`Speak` 是模型工具，界面侧没有"对话之外调一个工具"的 FFI。
  要接就得加一条（会动 JNI 符号数）。现在用户只能等模型自己调，调完在工具结果里播。
- ~~**三个 `terminal*Json` JNI 方法**~~ —— **已删（D501）**：JNI 99 → 96。
  C ABI 那三个 `nmoi_terminal_*_json` 留着（`nmoi.h` 公开面，`abi_smoke.c` 在调）。
- ~~**`parts-core` / `parts-edit` / `parts-v15` 三个分支**~~ —— **已删（D501）**，0 ahead 确认过。
- **`origin`（codeberg）落后很多**，一直只推 github。

---

## 5. 已知的边界（不是 bug，别再当 bug 修）

- **宿主 shell**：bionic 编的 `sh` 链不上 rootfs 里的 glibc（`CANNOT LINK EXECUTABLE`）。
  这一档**还在 `ShellTargets.all` 里**（作为容器坏了的兜底），Android 上起不来、
  Linux 桌面上正常。以前这里写"已经从菜单里删了"，那是错的——**没删**。
  要不要删问用户。
- **`nmoi.db` 那一条压缩是串行瓶颈**：一个文件、一条流，8 线程帮不上。
  要再快只能切块压，而 7z 不认那种格式。
- **固实包解压只能按 folder 并行**：一条一个大包时退化成串行，这是格式决定的。
- **`OSC 52` 剪贴板不做**：有安全含义（远端能把内容塞进你剪贴板），不是"没时间"。
- **鼠标上报不做**：手机上没鼠标。

---

## 2.29 这一轮做完的（D524 第 2 步 + D527，2026-12-07 深夜）

**四个端口各自把媒体发出去**：新增 `media_wire.rs`（图 / 音频 / 视频 / 文档在四个端口的块形状，
收不了的那一类**点名报错**并给替代做法）；`runtime` 里 `openai` / `responses` / `anthropic` /
`gemini` 四条消息构造都带上媒体，取法收敛成一个 `media_of`。原来"只有 OpenAI 兼容端口会发、
其余三个端口整条报错"的那道闸拆成两层：**端口形状**（`media_problem`）与**模型能力**
（`View-Media` 登记前判的）各管各的。

**媒体终于进了预算**：新增 `media_tokens.rs`（图按字节、音频按字节、文档按页、**视频按时长**），
`agent::run_turn` 的 `spent` 一开始就把 `base.images` 加进去。`ContextImage` 加
`duration_ms`（视频的代价由时长决定；现在 `View-Media` 填 `None`，等第 5 步拿到真时长）。

验证：`verify` 47939756004（core **1054**）、`ci` 47939755834（APK **22,434,546** /
`d4e4d04d`，JNI 102，包内快照 4604 条 / `2026-12-07T22:59:17Z`）。
**未实测**：V248 七条（Gemini 上 mp4 真答得出画面、三个端口的拒绝、上下文面板那一行跟着涨落）。

**下一步（D524 第 3 步）**：音频优先转写——`files/asr.json`（base_url / model / language /
key 走 Vault）+ 一次 multipart，`RoleRunner.transcribeAudio` 优先用它，没配退回"模型自己听"。
这一步做完，音频那条路就闭环了（现在能发，但发整段比转写贵得多）。

**再下一步（第 4 步）**：视频两条替代路——`MediaMetadataRetriever` 抽帧（默认 6 帧，
10 秒一帧）、`MediaExtractor` 抽音轨转写；两条都失败就说"只看到元数据"。
抽帧那一步顺带把 `duration_ms` 填上，视频的 token 估算就从"按字节猜"换成"按时长算"。

---

## 2.30 这一轮做完的（D528，2026-12-08）

**ASR 落地**：`AsrRepository`（`files/asr.json` + `Vault(asr-key)`、地址规整、上传名按 mime 补、
multipart 手写、回复认 json 与裸文本）+ `AsrClient`（`HttpURLConnection`，25 MB 上限）+
`AsrPanel`（「＋」面板里那一行，四家预置 / 语言 chip / 测一下发静音 wav）。
`RoleRunner.transcribeAudio` 改成**先走转写、没配才退回模型自己听**；ASR 失败**不降级**
（免得一段录音悄悄变成一次昂贵的多模态请求）。

验证：`android-check` 48032714172（Kotlin 编译 + 单测 17 条）、`ci` 48032713977
（APK **22,467,346** / `40afa916`，JNI 102，快照 4612 条 / `2026-12-08T09:45:52Z`）。
中途红了三轮：`asrSummary` 的可空类型、Kotlin 测试函数名带空格与全角括号、
`org.json` 在 JVM 单测里是桩。
**未实测**：V249 七条（真端点转写、失败时音频照原样发下去、清掉之后回到老路）。

**下一步（D524 第 4 步）**：视频的两条替代路——
`MediaMetadataRetriever` 抽帧（默认 6 帧、10 秒一帧，当图片发）、
`MediaExtractor` 抽音轨后走上面那条转写；两条都失败就说"这段视频我只看到了元数据"。
抽帧那一步顺带把 `duration_ms` 填进 `ContextImage`，视频的 token 估算就从"按字节猜"
换成"按时长算"。

---

## 2.31 这一轮做完的（D529，2026-12-08）

**视频抽帧成了模型能自己调的工具**（用户原话：「视频替代一定要让模型能自己通过调用来抽帧，
要保证文件都有对应的路径，然后有相应工具」）。

- core：`media_frames.rs` 的 `Media-Frames`——认附件目录里的文件名、扩展名表四类都认
  （把"拿错了"与"格式不认"分开）、帧名 `<视频>-fNN.jpg` 与视频同目录、**盯目录等界面抽完**
  （最多 20 秒，单测里压到 120 ms）、按图片那一档上限登记、抽不到就原样转述原因。
- 平台：`VideoFrames.kt`（`MediaMetadataRetriever`，宽 ≤1280 / JPEG 80，已存在的帧不重抽）
  + `FrameQueue.kt`（轮询里看到这条调用在跑就抽，写完成标记 `<视频>-frames.txt`）。
- 面板：「读」组加一行「视频抽帧」；注册表 16 → 17。

验证：`verify` 48110464040（core **1062**）、`ci` 48110463970（APK **22,486,754** /
`c15594e8`，JNI 102，快照 4615 条 / `2026-12-08T16:48:24Z`）。
中途红了四轮：改块吃掉两行变量、clippy 两处、`specs.len()` 忘了跟着改、
`a.png` 那条断言与实现分叉（修的是实现——两种失败要分开说）。
**未实测**：V250 八条。

**下一步（D524 第 5 步）**：收集端——「＋ → 视频」真能选（`GetContent("video/*")`），
芯片按类显示时长/大小（`duration_ms` 那时才填得进来），发送时按模型能力决定
"发原件 / 抽帧 / 先转写"。这一步做完，视频那条链就闭环了。

---

## 2.32 这一轮做完的（D530，2026-12-08）

**抽哪几帧由模型定**：`FramePlan`（`at` 点名 / `from` 起头 / `every`+`count` / 默认），
单位统一是**秒**（帧号要 fps，而 fps 在可变帧率里是假的）。边界报错而不是静默截断：
`at` 不是数组、元素不是数字（点名第几个）、负数、空数组、超过 12 个。

**回执逐帧写清"哪个文件、第几秒"**：`frames` 是结构化的
`{file, at:"0:45", seconds, bytes}`，外加 `mode` / `asked` / `in_context_files`
（这一轮上下文里现在挂着的全部媒体），`note` 里还有一段人话把"文件名 → 时刻"列出来。

验证：`verify` 48136047732（core **1072**）、`ci` 48136047662（APK **22,495,366** /
`3714d07d`，JNI 102，快照 4620 条）。
**中途翻过一次车**：整段替换把 `invoke` 劈成两半，连着两轮都在挪同一段；最后回滚到
`ed0360c` 重新一步一个锚点加（教训写进 D530）。
**未实测**：V250 第 9–12 条（`from` 起头、`at` 点名的时刻对得上、超片长的时刻、回执与面板一致）。

**下一步（D524 第 5 步）**：收集端——「＋ → 视频」真能选（`GetContent("video/*")`），
芯片按类显示时长/大小（`duration_ms` 那时才填得进来），发送时按模型能力决定
"发原件 / 抽帧 / 先转写"。这一步做完，视频那条链就闭环了。
