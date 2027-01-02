# 还没做完的（按能动手的顺序）

> **这一份只做索引与排序**，不记经过、不写日期。
>
> - **权威状态在 `PLAN.md`**（按阶段）与 `plan-next.md`（按轮次）——那两份说什么就是什么，
>   这里只把它们散着的"未完成"收拢，按**能不能在一轮里做完**排序。
> - 两处冲突时以那两份为准，并顺手改这里。
> - 做完一条就把那一行标成已完成、指到 D 编号，别删：删掉之后下一个人看不出
>   "这件事原来计划过"。整类做完，整类挪到末尾的「已收口」。
> - 为什么要有它：`PLAN.md` 的"未完成"散在 §3.5.1 那种子表里，`plan-next.md` 是按轮次
>   往前堆的——想知道"现在还剩什么、下一件动哪儿"，得翻三份文件。

---

## 零、只读 review 的剩余项（2026-12-31，排好序没动工）

**全文在 `notes/design/review-followups.md`**。挡住项 B1–B5 与 S1/S3/S4/S7/S11 的一部分已落（D647），
重试编排 / 报错块 / 子 AGENT 状态是 D648。剩下按顺序：

| 档 | 项 | 状态 |
|---|---|---|
| 1 | S2 自动保存草稿（丢最后一字） | **已完成**（D649） |
| 1 | S8 缓存失效顺序（旧页盖新页） | **已完成**（D649） |
| 1 | S11 日志写入完成屏障 | **已完成**（D649） |
| 2 | S1 整轮编辑窗口 400 单元 / 会话信息计数 | **已完成**（D650） |
| 2 | S3 词表流式导入 + 失败提示 | **已完成**（D650） |
| 2 | S4 工作区容量异步 / 图片采样 / 句柄切 IO | **已完成**（D650） |
| 2 | S7 输入框两份草稿 | 未做（计量那半已做） |
| 3 | S6 Markdown 虚拟化 | 未做 |
| 3 | S5 流式增量协议 | 未做 |
| 3 | S9 页面过渡两棵树 | 未做 |
| 3 | S10 终端锁 | 未做 |

---

## 一、密钥与凭据代理（P7.5）：九步里第 1 步做完

设计在 `notes/secrets.md`，分步表在它 §5。**用户 2026-12-10 明确要求逐步做完。**

| 步 | 内容 | 状态 | 落点 |
|---|---|---|---|
| 1 | `core::secrets`：`SecretHandle`（打印不出明文）+ `Vault` trait + 内存实现 | **已完成**（D548） | `crates/core/src/secrets.rs`，19 条单测 |
| 2 | Android Keystore 后端 | **已完成**（D549 加固） | `Vault.kt`：StrongBox 优先 + TEE 回落 + 锁屏不可用 |
| 3 | ~~`core::broker`（UDS + 白名单 + 审计）~~ | **改由 D549 替代** | 不再把凭据交给容器，改由 App 转发 |
| 4 | ~~rootfs shim + `/etc/gitconfig`（A 方案）~~ | **已完成**（D549，换成 `insteadOf`） | 容器里 `git clone/fetch/push` 可用，令牌不进容器 |
| 5 | ~~透明 TLS 代理（B 方案）~~ | **不需要了**（D549） | 明文端点把"终结 TLS"整个去掉了 |
| 6 | ~~SSH agent 转发（C 方案）~~ | **明确不做**（D549） | HTTP 已覆盖 clone/fetch/push |
| 7 | 蜜罐诱饵 | **已完成**（D633） | 容器里三份诱饵凭据（`~/.git-credentials` / `~/.netrc` / `~/.config/gh/hosts.yml`）+ 网关认出来就 403 并记 `honeypot` 审计 |
| 8 | storage 的 L3 新检查：库里出现疑似明文凭据即报警并**原地脱敏** | **已完成**（D553） | `crates/storage/src/validate.rs` 的 `check_secrets` + `heal.rs` 的 `RedactSecrets`；单独一块 `Block::Secrets`；redact 从 6 类补到 12 类 |
| 9 | Linux systemd-creds / Windows DPAPI | 设计已定 | 只做 Android，这两条不动 |

- **第 1–6 步全部收口**（D548 + D549），**第 8 步也做完了**（D553）。剩下的第 7 步是"补一道网"，不是"补一条主路"：

- 第 7 步（蜜罐）**优先级低**：D549 之后容器里根本没有凭据可钓——那一层要防的是
  "有人把令牌又塞回容器"，而现在的设计里没有那条路。
- 第 8 步（storage 的 L3 检查）**已完成**（D553）：防的是"别的路径把明文凭据写进库"
  （比如导入的备份、MCP 回执里的鉴权头）。

**D549 的尾巴（已接）**：`/etc/gitconfig` 由 `EnvirConfig.refreshGitconfig` 在**每次进容器前**
刷一遍（`EnvirConfig.json` 的三个调用点：发一轮、终端、MCP 容器），端口每次变也跟着变；
D633 起同一处还写三份诱饵凭据。

---

## 二、`plan-next` §2.44 剩的两件

| 项 | 状态 | 说明 |
|---|---|---|
| `SelectionTopBar` 加"复制到新会话" | **已完成**（D552） | 走 `copy_messages`（`CopyScope::Only`）：只要选中的那几条，序号重排成 1..N，附件跟着走。顶栏同时从四颗图标收成两颗（一颗「更多」+ 删除） |
| `remote_images` 与 `builtin_tools` 进请求 | **已完成**（D552） | `builtin_tools`：OpenAI 兼容发顶层 `web_search_options`、Responses / Anthropic 进 `tools`；**Gemini 与自定义工具互斥**，那条路上发不出去（`builtin_coexists_with_custom`）。`remote_images`：补了整条数据路径（`ImagePart.url` + MCP `resource_link` + `adopt_link`），关着时链接不进上下文 |

---

## 二·五、工具描述 note（D577）：数据层与请求层已完，UI 还差两处

| 项 | 状态 |
|---|---|
| `ToolPart.note` 字段 + 落库（`message_parts.body`） | **已完成**（D577） |
| 三态 `off` / `private`（默认）/ `on`，全局 + 会话覆盖 | **已完成**（D577） |
| 进请求：`tool_notes` → `wire::expand_for`，`[note]` 行在结果前 | **已完成**（D577） |
| 工具 schema 的 `title` 参数（必填；禁用/仅自己可见不给） | **已完成**（D577） |
| 补描述：`note.rs` + `nmoi_notes_fill_json` + `NoteFiller` | **已完成**（D577） |
| 历史工具行显示 note（`ToolCallLine` 的 note 当标题） | **已完成**（D577） |
| 增强编辑 `<nmoi:note>` 解析/渲染/提交 | **已完成**（D577，界面上那一块输入框还没看） |
| 文本协议的 `tooldefs::instructions` 走 `with_note_param` | **已完成**（D578） |
| 编辑页摆出 `<nmoi:note>`（提示行 + 范围行标「描述」） | **已完成**（D578） |
| 真机：三态切换 / 补描述一次请求 / 编辑页改描述 | **未实测** |

## 三、PLAN 里挂着但没排期的（2026-12-13 排定）
**排序依据三条，按权重**：① 能不能一轮做完；② 能不能本机验（还是必须真机）；
③ 有没有前置阻塞（设计、依赖、别人先动）。三条都满足的排前面。

| # | 项 | 前置 | 能本机验吗 | 体量 |
|---|---|---|---|---|
| 1 | 作者注释的**会话级覆盖** | 无（下面三段都已在） | 能 | 小 |
| 2 | 公式排版（阶段 0–6 全部完成：D579–D587、表格内公式 D591、任务列表与图片占位 D607、矩阵/分段/重音/极限 D609） | 无（完全自研，D569） | 部分（真机看效果） | 中 |
| 3 | ~~P11 README 双语 + 名字由来~~（已完成，D606） | 无 | 能（纯文档） | 小 |
| 4 | 代理 HTTPS「本地凭据」（**已完成**，D611：只信用户导入的 PEM，不读系统根） | 无 | **不能**（真机：自签代理 + 导入 PEM） | 中 |
| 5 | 唱歌引擎运行时 | **已完成**（D637）：`ort` crate（load-dynamic）+ `onnxruntime-android:1.20.0` AAR；`Speak` 的 `sing` 模式、`runtime.json`、FFI/JNI、`VoiceScreen` 状态行全接上；真机听感未验（verification-sheet 198） | **不能** | 大 |
| 6 | 本地推理 | **搁置**（D634）：接口已留（`crates/core/src/local.rs`），运行时未选 | **不能** | 大 |
| 7 | P8 云同步（变更日志） | **已落**（D614–D623）：存储 / FFI / 同步页 / 接管 / 编辑 op / 重试与切版本 op / 附件 blob / 清理缓存；只剩**真机 SAF 追加**要验（V269 第 6 条） | 真机 | 大 |

### 1. 作者注释的会话级覆盖（**已完成**，D554）

三态（跟随 / 覆盖 / 关掉）已落地：`ConversationAnnotations.kt` 判三态、
`ConversationAnnotationsSheet.kt` 是面板、`TurnRepository` 组请求时读会话那份。
下面是当时的分析，留着说明为什么这件事长这个样子。


**为什么排第一**：它不缺设计、不缺存储、不缺 FFI，**只缺最后一跳**。
`ChatSettings` 里 `author_note` / `example_messages` 早在 D472 就摆好了，
`ConversationSettings.chat` 也有一份（新建会话从助手复制），
`Scope::Conversation` 的读写面 FFI 与 Kotlin 都有（`nmoi_settings_get/put_json`）。
缺的只有两样：

- `TurnRepository` 组请求时读的是**助手**那一份（`assistant.annotations`），
  会话级那份从来没被读过；
- 聊天页没有"这一条会话单独覆盖"的入口（只有助手编辑页那一张卡）。

判据：在会话里把作者注释改成另一段 → 那一轮请求带的是会话那份 → 别的会话不受影响；
清空 → 退回助手那份（不是变成"没有"）。**这条要写清**：三态（跟随 / 覆盖 / 关闭），
不是两态。

### 2. 公式排版 + Markdown 补全（**已定：完全自研**，D569）

用户 2026-12-15 定：完全自研，只参考官方演示的效果（不引库、不抄代码）。
完整计划在 **`notes/markdown-latex-plan.md`**，分七个阶段（0–6）：

| 阶段 | 内容 | 体量 |
|---|---|---|
| 0 | 修两个现有 bug（`$x$` 与 `$$x$$` 认不出、行内嵌套会错）+ 建 `MarkdownTest.kt` | 半天 |
| 1 | 行内解析换成真 tokenizer（可嵌套、支持转义） | 一轮 |
| 2 | 块级解析改成可嵌套（列表里的代码块、引用里的列表） | 一轮 |
| 3 | 表格（GFM，列对齐，窄屏横向滚动） | 一轮 |
| 4 | LaTeX 骨架 + 必做那组命令（上下标/分数/根号/希腊/常见符号/`\left`/`\text`） | 两到三轮 |
| 5 | 图片占位、任务列表、脚注 | 半轮 |
| 6 | LaTeX 第二版（矩阵、分段、重音、极限） | 一到两轮 |

**动手前必须先做一件事**：真机上摆三个公式，确认 `TextMeasurer.measure(placeholders=…)`
那条路能排（不接进消息区，写个一次性小页面）。不行就得改成自己写 `InlineFlowLayout`，
那是另一件工作量。**这一步不要跳。**

### 3. P11 README 双语（**已完成**，D606）

纯文档：`README.md` 中文为默认，新增 `README.en.md`；名字的梗只写中文版。
没有代码风险，随时可做，夹在两个大件之间换手正好。

### 4. 代理 HTTPS「本地凭据」

`proxy.rs:549` 现在明确回 `Unsupported`，理由是"Android 上要走平台 TrustManager +
network_security_config"。设计文档（`notes/proxy.md` §1）写了两条路：

1. 引 `rustls-platform-verifier`（走 JNI 到 TrustManager）；
2. 只信任用户导入的 PEM 文件。

**这一条必须真机验**（设计原话），而且要动 manifest 与 `network_security_config.xml`。
排在这里是因为它不阻塞别人，但也不能本机收口——一轮只能做到"代码写完、等真机"。

### 5. 唱歌引擎运行时（**已完成**，D637）

路线定的是 A：Rust `ort` crate（`=2.0.0-rc.9`，`load-dynamic`）+ `ort-sys` 钉在 rc.9
（对应 ONNX Runtime **1.20.0**）；APK 里 `lib/onnxruntime.so` 由 Gradle 依赖
`com.microsoft.onnxruntime:onnxruntime-android:1.20.0` 带进来，`abiFilters` 只留 `arm64-v8a`。
`crates/core/src/svs_onnx.rs` 是推理管线（语言 → 方差张力 → 声学 → 声码器）；
`Speak` 的 `sing` 模式、`nmoi_svs_init_json` / `nmoi_svs_render_json`（JNI 124）、
`SvsRuntime.refresh` 写 `voice/svs/runtime.json`、`VoiceScreen` 状态行都接上了。
真机听感与基频偏差未验（verification-sheet 198）。本地推理仍搁置（D634），
两者共用同一套原生运行时这件事还没做。

### 6. 本地推理（**搁置**，D634）

用户 2026-12-28 定：先搁置，**接口留好就行，暂时不跑**。
接口在 `crates/core/src/local.rs`：`LocalEngine` trait + `LocalRequest` / `LocalReply` /
`LocalDelta` / `LocalError`（`NotAvailable` 是默认那一条），与 `speech.rs` 同一个做法——只定形状。
运行时（llama.cpp 的 Android 绑定？onnxruntime？）与模型怎么进包都还没定，
**和唱歌引擎抢同一套原生运行时**；要在它上面接，就实现 `LocalEngine` 并在平台侧注册。

### 7. P8 云同步（变更日志，非文件同步）

**设计**：`notes/sync-design.md`（D613）。四件事都定了——粒度（一行一个 op + 会话级单写者）、
冲突（只剩接管竞态与"旧 owner 离线期间写的 op 跳过"）、谁先写（`conversations.device_origin`
就是 owner）、载体（共享目录里每设备一条 append-only JSONL；不做端点）。

**已落**（D614–D622）：
- 存储：schema v25/v26/v27（`sync_seen` / `sync_tombstone` / `sync_peer` / `sync_owner` /
  `sync_exported`）；`crates/storage/src/sync.rs`（`Op`/`OpBody` 五种、`append_ops`、`sync_seed`、
  `sync_apply_line`、`sync_pull`、`sync_export_all`、`sync_handover_op`、`set_sync_dir`、
  `set_sync_on`、`ensure_writable`、`conversation_owner`、`sync_summary`）；13 条测试。
- 写入口钩子：`set_sync_dir(Some(dir))` 之后 `create_conversation` / `append_unit` /
  `rename_conversation` / `delete_conversations` / `save_message_edit` 各自发 op。
- FFI：`nmoi_sync_pull_json` / `sync_export_json` / `sync_handover_json` / `sync_set_json` /
  `sync_status_json` / `sync_session_json`（JNI 119）。
- 界面：设置 →「同步」页（第 13 组）；聊天页只读横幅 +「接管」；列表「别的设备」徽标。

**下一轮要做的（按顺序）**：
1. ~~**重试 / 切版本的 op**~~（**已完成**，D621）：`version_set`（整组版本行 + 当前第几版）与
   `unit_delete`；重试走 `unit_delete` + `unit_append` + `version_set`；4 条测试。
2. ~~**附件 blob**~~（**已完成**，D622）：`blob_add` + `nmoi-sync/blobs/<sha256>`；先落 blob 再写 op；
   缺字节报错不写半条；1 条测试。孤儿 blob 的「清理同步缓存」也做了（D623：`sync_sweep_blobs` +
   `nmoi_sync_sweep_json` + 同步页按钮，JNI 120）。
3. **真机**：D611 代理 PEM、D612 许可证页、同步整条（SAF 能不能真追加是设计 §14 未定项；
   验不过改成"每设备每次一个文件"）。

| 项 | 状态 |
|---|---|
| 示例消息的成对校验 | 明确不做 |

## 七、外部审查（基线 `504ffe8`）的处置

2026-12-14 收到一份外部静态审查（10 条 + 6 条低优先）。逐条核过，**先写测试看红不红**再动。

| 编号 | 主题 | 状态 |
|---|---|---|
| F-01 | 工作区 `write_file` 借符号链接写到根外 | **已修**（D555） |
| F-05 | shellguard 换行 / 命令替换绕过拒绝档 | **已修**（D555） |
| F-03 | `RedactSecrets` 把明文留在隔离区 | **已修**（D556） |
| F-04 | archive 脱敏不改哈希 / ref / 物化文件 | **已修**（D556） |
| F-02 | 迁移前 `.bak` 只 `fs::copy` 主库，漏 WAL | **已修**（D557） |
| F-06 | 吊销令牌 / 关写权限不即时影响已启动网关 | **已修**（D558） |
| F-07 | MCP stdio 无上限、超时被逐行重置、子进程树泄漏 | **已修**（D559）；非 Unix 仍只杀直接子进程 |
| F-08 | MCP SSE 接受任意绝对 endpoint 并转发自定义 Header | **已修**（D560） |
| F-09 | 本地 HTML 预览开 JS 且无网络拦截 | **已修**（D561） |
| F-10 | 全局 cleartext（已备案的取舍） | 按取舍保留 |
| L-01 | 本地代理密码非恒定时间比较 | **已修**（D562） |
| L-02 | 网关前缀非 CSPRNG | **已修**（D562，改读 `/dev/urandom`） |
| L-03 | `/archive` 等的存在性 oracle | **已修**（D563） |
| L-04 | `settings.row_key` 靠 `/` 拼拆 | **不改**（D564）：`scope` 是枚举固定串，从左边切是对的。前提已上锁（D565）：三条测试管住"变体都在 `ALL` 里"与"wire 值不含 `/`"；真加带斜杠的 scope 时动哪四处见 D565 |
| L-05 | `verify_archive_hashes` 无调用点 | **已修**（D564，接进 `Block::Archive` deep 档，降 Warning） |
| L-06 | 正则只认 12 类固定格式 | 不改：这是扫描能力的边界，界面上说明覆盖范围即可 |

L-05 已收口（D564）：接进 `Block::Archive` 的 deep 档，只在「库体检」里跑。
**启动路径仍然不接**——那要读每条归档的全文算哈希，不该进开库那一步。

### 第二份审查（基线 419418e，2026-12-15）

| 编号 | 主题 | 状态 |
|---|---|---|
| R-01 | TarGz 链式相对符号链接逃逸 | **已修**（D566，交 CI 验） |
| R-02 | shellguard 的 `$VAR` / 命令组 / 子 shell | **已修**（D566） |
| R-03 | SSE/HTTP 先无界读再判上限、帧无总量上限 | **已修**（D566） |
| R-07 | 网关前缀比较非常数时间、不要求后接 `/` | **已修**（D566） |
| R-09 | `edit_file` 没走写保护 | **已修**（D566） |
| R-10 | 7z 不拒 Windows 盘符前缀 | **已修**（D566） |
| R-04 | 备份恢复写回跟随 `filesDir` 内已有符号链接 | **已修**（D567 改 `BackupImport`；D571 把导出侧、存储页、会话清理、`safeToWrite` 祖先全部换到 `FileTree.kt`，见下） |
| R-05 | 部分导入/下载路径无体积上限 | **已修**（D567，手动设置，默认不限制） |
| R-06 | 传输层 URL 不校验控制字符（请求行/头注入） | **已修**（D568） |
| R-08 | FFI 全局句柄锁在锁内执行长操作、不可重入 | **已修**（D568，锁分成两层） |

**第二份审查的 10 条全部收口。**

### 第三份审查（2026-12-15，静态，无 `.git`）

报告在 `/chat/attachments/nmoi-agent-review.md`，10 条。**逐条核过行号，都对得上。**

| # | 主题 | 状态 |
|---|---|---|
| 2 | 工作区读写 TOCTOU / FIFO 阻塞 / `force_full` 无上限 | **已修**（D570，fd 链） |
| 1 | 符号链接：导出遍历、存储页删除、会话清理、`safeToWrite` 祖先绕过 | **已修**（D571，2026-12-15；2026-12-24 复核：`grep walkTopDown\|deleteRecursively` 在 main 里只剩注释，调用点全走 `FileTree.kt`） |
| 3 | 7z 解包按头部 `unpack_size` 预分配、无总解压上限 | **已修**（D572，`MAX_TOTAL_BYTES`/`MAX_ENTRY_BYTES` 在 `sevenz.rs`） |
| 4 | Forge 网关只认 `Content-Length`（chunked / `Expect: 100-continue`） | **已修**（D572，`forge_gateway.rs` 的 `BodyKind` 三种） |
| 5 | Vault：GCM 无 AAD、文件名静默折叠、固定 `.tmp` 名 | **已修**（D574，含旧格式回落与原地升级） |
| 6 | FFI capabilities 仍写 `https: false`、`nmoi.h` 仍写一把全局锁 | **已修**（D573；`nmoi.h` 头注释已改，capabilities 有测试钉住） |
| 7 | `NLog.context` / `NLog.request` 无调用点，但设置页有承诺 | **已修**（D573：`LogDrain` 把 core 的 eventlog 搬进这两个通道，`ChatScreen.kt:908` 在调） |
| 8 | 备份明文 / 导入默认不限制 | **已修**（D575 可选加密，整包含文件名）；导入**按用户决定保持不限制** |
| 9 | `VoiceSlot` / `PlanProvider` 的明文 `api_key` 带 `Debug` | **已修**（D573：`VoiceSlot` 与 `kelivo_import::PlanProvider` 都是手写 `Debug`，只打 `has_api_key`） |
| 10 | 平台层已备案的取舍（cleartext、FileProvider、`MANAGE_EXTERNAL_STORAGE`、shellguard 是启发式） | 按取舍保留 |

**R-04 的更正**（这一条必须留）：`decisions.md` D567 写的是"备份恢复写回跟随 `filesDir` 内已有符号链接 → 已修"，
实际只改了 `BackupImport.kt:637-641` 的导入遍历与反查。**同一主题的其余调用点一个都没动**：

- `BackupContent.kt:268`（导出收集）、`BackupExport.kt:104`（打包清单）、
  `BackupContentScreen.kt:327`（统计大小）仍是 `walkTopDown()`；
- `BackupExport.kt:74-82` 的 `source.copyTo(target, overwrite = true)` 跟随链接读内容；
- `ToolingRepository.kt:85`、`VoiceBankRepository.kt:116,159,168,195`、`CacheSweep.kt:50`、
  `RoleRunner.kt:132`、`BackupImport.kt:378,507`、`KelivoImport.kt:775` 仍是 `deleteRecursively()`；
- `BackupImport.kt:252` 的 `safeToWrite` 在"父目录不存在"时直接 `return true`，
  祖先链里有链接时 `mkdirs` 会在根外建目录。

`FileTree.kt` 里已经有正确的 `deleteTreeNoFollow`，目前只被 `EnvirRepository`、
`WorkspaceRepository`、`StorageRepository.kt:198`、`StorageTreeScreen.kt:308` 用上。
**教训**：修一条审查项时按"主题"枚举调用点，不是按报告点名的行改——
D555 修 `write_file` 漏了 `edit_file`（R-09），D567 修 `BackupImport` 漏了导出侧，是同一类错。

审查这一栏到此清空。剩下的 F-10 是已备案的取舍（全局 cleartext 为本地 HTTP 端点放行），
按取舍保留；真要收紧就把它变成按端点配置的知情开关，那是产品决定，不是修 bug。

---

## 四、真机判据：不催，但别忘

`notes/verification-sheet.md` 里 V231–V264 一条都没跑。用户 2026-12-10 说
「基本上这几个版本我都看了，没什么大问题，遇到问题我再说就行了」——所以**不新增必验项**，
遇到问题再补。合并走法在那一份文件末尾（五趟、约 31 分钟）。

---

## 五、收尾杂事

| 项 | 状态 |
|---|---|
| `/tmp` 清理 | 空了（只剩 `gh-cli-cache`）；每轮收尾顺手清 |
| `/chat` 清理 | 空 |
| `compress.md` | **已按老规矩删掉**（2026-12-26 又一份，读完即删） |
| 1.0 前压成一个 `stable 1.0 version` | **已做**（D623）：`versionName = "1.0"`；提交历史压成单 commit `version 1.0` |

---

## 已收口（做完的，留个名）

- **D544**：待办清单面板、托管运行中那一行、工具数断言改名单对账、删两处死代码。
- **D545**：定时任务（`AlarmManager` + 两个 receiver + 23 条单测）。
- **D546**：多选删除、`SourceTag::Watch`（「自动」标签）、三条过期文案。
- **D547**：作者注释与示例消息的界面与注入、`role` 归一化。
- **D548**：`core::secrets`（P7.5 第 1 步）。

## 六、D549 的尾巴（新加）

| 项 | 状态 | 说明 |
|---|---|---|
| 进容器前刷 `gitconfig` | **已完成**（D549） | `EnvirConfig.json` 末尾调 `refreshGitconfig`；网关先于 envir 起 |
| 容器**终端**那条路也要刷 | 待确认 | `EnvirConfig.json` 两个调用点（发请求、开终端）都走它，所以应该已经覆盖；真机验一下终端里 `cat /etc/gitconfig` |
| 网关在应用被杀之后 | 待确认 | 网关是 Rust 起的一条线程，进程没了它就没了。下次发请求会重起——但**容器里的 gitconfig 还是旧端口**，所以顺序上必须先起网关再拼 envir（已按这个顺序写） |
| `gh` 在容器里 | 明确不做 | 它认 `GH_TOKEN`，给假令牌只会 401。要调 API 用工具 |

---

## 七、GitHub issue 核实与修复计划（2026-12-20，D592）

四条都核实过，均属实（#3 是可维护性建议）。按"先止血、再性能、再整理"排：

| # | issue | 判定 | 计划 | 本轮做没做 |
|---|---|---|---|---|
| #1 | 备份恢复 6 条 | 属实 | ① `clearKind` 按**实际收录**的工作区 id 决定清理范围（读 manifest 里那份，不只看恢复侧排除）；② pending 库先写 `.tmp`、fsync 后原子 rename，启动时只认完整文件；③ 换库前对旧库做 SQLite Backup API 快照（不直接 rename 主文件丢 WAL）；④ 换库只在**进程级**初始化做一次（Application 或进程级标志），不让 Activity 重建触发；⑤ 合并导入时记下基准版本，换库前发现本地库变了就中止并提示重做；⑥ 草稿清单补 `draft-<bucket>.json` 与 `nmoi_drafts` 偏好文件，成功提示按实际校验结果写 | **已做**（D596，2026-12-22）：六条全修；Rust 114 测试 / clippy / fmt 绿，Kotlin 编译只差 `R`（本机没有 aapt2），真机未验 |
| #2 | 性能 3 条 | 属实 | ① `BackupCrypto` 加密改流式（`CipherOutputStream`）/解密用 `Cipher.update` 分块，失败清理临时文件；② 草稿保存附件 data 单独落盘（按内容哈希复用），文字变化只重写文字那半；③ `collect_entries` 只在最外层排序一次（递归里不排），保持"目录在前、路径序"断言 | **已做**（D598，2026-12-24）：三条全修——`.part` 流式加解密、`draft-att-<sha256>` 按哈希复用、排序挪到 `list_dir` 最外层；verify/android-check/ci 绿，APK 23,186,226 / ce66aed8；真机未验 |
| #3 | ChatScreen 拆分 | 数字属实 | 先补行为测试（新建会话首发送/创建失败/快速切会话/旋转/生成中离开），再把草稿加载保存、发送与失败恢复收进一个组件，再拆生成任务生命周期，最后拆 UI | **已做（六刀）**（D599 / D601 / D602 / D603 / D604 / D605，2026-12-24）：① 草稿/发送前后状态 → `ChatDraftController` + 5 条 JVM 单测；② 生成任务事件迁移 → `ChatTurn` + 8 条单测；③ 附件与消息媒体 → `ChatAttachments.kt`；④ 输入区 → `ChatComposer.kt`；⑤ 消息列表与渲染 → `ChatMessageList.kt`；⑥ 面板与对话框（工具/工作区/上下文图片/＋/压缩/思考速度/分享/编辑版本/停止/删除确认/顶栏/滑键/ModelBar 等 63 个声明）→ `ChatPanels.kt`。ChatScreen 10,191 → 3,717 行（只剩 `ChatScreen` 本体：状态编排 + 布局）；D610 又把 watchdog/对账收尾收进 `ChatTurn.onStuck` + `missedNotice`（+2 条单测）；旋转/生成中离开仍靠真机 |
| #4 | 退化检测 2 条 | 属实 | ① 无空格文本按字符（或 CJK 二元组）兜底词化，给正常中文长文/代码样本测误报；② `StreamMonitor` 改成跟 `find_repeat` 同一步长（或让 `find_repeat` 认滑动窗口），补多词/单词/中断后重启对照测试；③ 明确**是否接入生成链路**——现在 `degenerate` 只有 `pub mod`，没有任何调用点 | **已做**（D597，2026-12-24）：三条全修——CJK 单字词化、流式与整段同判据、接入 `run_turn` 流式/非流式与 FFI；verify/ci 绿，APK 23,182,694 / 9ad37f00；真机未验。尾项（D600）：FFI 压缩输入改用 `load_window().units_with_summary()`（二次压缩带上一次摘要），`compress_e2e` 加二次压缩用例 |

---

## 八、外部审查（2026-12-27，基线 `a53697b`）的处置与下一轮

另一模型对 version 1.0 的只读 review（数据丢失 4 条 + 掉帧 12 条 + 其它 12 条），逐条核过**全部属实**。
处置在 `notes/decisions.md` D624–D628。

**已做**（D624–D628）：
- 数据：历史版本切换不再删后续轮次（`restore_turn_rows` 守卫 + `replace_message` 单条快照）、
  分页重试/续话的尾部判断（Kotlin `hasNewer` + Rust `replace_turn` 守卫）、
  队列接力所有权（`Running(job, token)`）、失败时附件回填、`loadAfter` 句柄泄漏、
  JSON null、PageCache 加锁 + 代次、托管 reconcile 只在没在跑时清、同步配置按库路径共享、
  流式总量按字符累计、`partial_reset` 挪到忙判断之后、换轮只收本轮 done。
- 掉帧：开库先复用句柄（`reuse_storage_by_path`，不再每次 quick_check）、
  `dividers_of` 不再全量 `load_units`、`loadPage/loadAfter/load/预载` 切 IO、
  动画 alpha 走 `graphicsLayer`（`PulsingText`）、滚动目标括号、工具摘要正则提常量 + remember、
  日志后台写盘（`LogFile` 队列 + `nmoi-log` 线程）、图片缓存按字节（32 MiB）、
  待发图预览采样解码 + 后台、流式 Markdown 后台解析（`StreamingMarkdownBody`）+ 80ms 节流、
  `turn_busy` 的 `done` 改增量（`nmoi_turn_busy_since_json`，JNI 121）、
  debug + release 双包（同签名可覆盖安装，D628，替代 D626 的 benchmark 包）、
  聊天页状态域拆分（`live`/`draft` 改传 `State`，D627）、
  长消息按块拆行（同一个 LazyColumn 虚拟化到块级，D629）。
- 小接线：`UnitBlock` 补 `onTranslateMessage`、`SendQueueSheet` 一次 `takeNext`、
  手动发队首失败回队列、删重复 `regenInPlace = false`。

**已做**（D630，2026-12-28）：备份覆盖恢复顺序——先留回滚副本再写回，失败/被杀都能回滚
（`RestoreRollback.kt` + `recoverRollback`，单测 11 条；真机未验，见 verification-sheet 194）。
**已做**（D631，2026-12-28）：自动压缩判据从已提交的会话现算（`ContextMeter.measure`），
不再读界面缓存（`meterKey` 参数从 `AutoCompress` / `AfterTurn` / `TurnRunner` 删掉；真机未验）。
**已做**（D632，2026-12-28）：发送失败按请求 id 判用户消息落库没有（`turn_requests` 表，
schema **v28**，JNI 122；`wasUserTextSaved` → `wasRequestSaved`；真机未验）。

**已做**（D633，2026-12-28）：P7.5 第 7 步蜜罐——容器里三份诱饵凭据，网关认出来就 403 +
`honeypot` 审计；真机未验（verification-sheet 196）。

**已做**（D637，2026-12-28）：唱歌引擎 ONNX 那一半——`svs_onnx.rs`、`Speak` 的 `sing` 模式、
`runtime.json`、FFI/JNI（124）、`VoiceScreen`/`ToolsScreen` 状态、Gradle 依赖
`onnxruntime-android:1.20.0` + `abiFilters arm64-v8a`；真机未验（verification-sheet 198）。

**已做**（D638，2026-12-28）：`Transcribe`（模型侧 ASR，OpenAI 形状 `/audio/transcriptions`，
`crates/core/src/transcribe.rs`，单测 7 条；Kotlin ASR key 下发 + `files/asr.json` 桥接；
工具面板多一行「语音转文字」）+ release `isShrinkResources = true`（19,503,461 → 19,243,992）；
真机未验（verification-sheet 199）。

**已做**（D640，2026-12-28）：预设对话信息（新会话开头那几条 user/assistant，不落库、每轮带、
窗口不够先丢；助手编辑页可改；core 1395 / ffi 121 全绿）；真机未验（verification-sheet 200）。

**已做**（D641，2026-12-28）：助手系统提示词变量表（11 个 `<Name>` 变量，日期/时间/电量会变的那几个单独提醒；
`TurnRepository` 发请求前替换；助手编辑页框下列出变量）；真机未验（verification-sheet 201）。

**已做**（D642，2026-12-28）：每条用户消息末尾带发送时间（设置 → 上下文开关，默认关；
只改发出去的那一份副本，库里正文不动；core / FFI / Kotlin 三处接上）；真机未验（verification-sheet 202）。

**已做**（D644，2026-12-29）：阶段 A 供应商多端点 + API 路径 + 模型级覆盖 + Vertex（手填 Access Token）；
`ProviderWire.of` 统一出口；`KeyPool` / `Vault` / `KeyPoolScreen` 泛化成作用域（供应商 / 端点 / 模型）；
模型编辑页「端点」页签；真机未验（verification-sheet 204–206）。

**已做**（D645，2026-12-29）：阶段 B 子 AGENT 工具——`sub_agent`（阻塞 / 后台）+
`sub_agent_list` + `sub_agent_read`；`SubAgentHost` 在 FFI 落地（子会话 / 深度 1 / 只读文件工具 /
注入拼临时世界书 / 后台 job 表 + 父会话 notice）；Kotlin 下发 `sub_agents`；真机未验（verification-sheet 207–209）。

**已做**（D646，2026-12-29）：Vertex 服务账号 JSON → RS256 JWT（`ring`）→ 换 access token（缓存到过期前 60 秒）；
子会话登记进取消表（`turn_cancel` 能停阻塞 / 后台子助手）；真机未验（verification-sheet 210–211）。

**下一轮按这个顺序**：
1. **真机回归**：`notes/verification-sheet.md` 的 V267–V270（代理 PEM、许可证页、同步整条
   含 SAF 追加、清理缓存）、193（debug/release 互装）、194（覆盖导入回滚）、195（请求 id
   与 v27→v28 迁移）、196（蜜罐诱饵）、197（R8 release 冒烟，含资源缩小）、198（唱歌）、
   199（Transcribe）、204（多端点）、205（模型级覆盖）、206（Vertex）、207–209（子 AGENT）、
   210–211（Vertex 服务账号 / 子会话取消）；性能用 `/workspace/NMoi-Agent-release.apk` 测
   （debug 对照 `/workspace/NMoi-Agent-debug.apk`，两包同签名可互相覆盖安装）。
2. 本地推理：**已搁置**，接口在 `crates/core/src/local.rs`（D634）。
3. ~~D637 的唱歌质量：时长模型 `dsdur` 与音高模型 `dspitch`~~ **已接**（D639）：声库带就用，缺了退回均分与音符网格。
