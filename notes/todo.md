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
| 7 | 蜜罐诱饵 | 未开始 | 被使用即告警。**优先级低**：D549 之后容器里根本没有凭据可钓 |
| 8 | storage 的 L3 新检查：库里出现疑似明文凭据即报警并**原地脱敏** | **已完成**（D553） | `crates/storage/src/validate.rs` 的 `check_secrets` + `heal.rs` 的 `RedactSecrets`；单独一块 `Block::Secrets`；redact 从 6 类补到 12 类 |
| 9 | Linux systemd-creds / Windows DPAPI | 设计已定 | 只做 Android，这两条不动 |

- **第 1–6 步全部收口**（D548 + D549），**第 8 步也做完了**（D553）。剩下的第 7 步是"补一道网"，不是"补一条主路"：

- 第 7 步（蜜罐）**优先级低**：D549 之后容器里根本没有凭据可钓——那一层要防的是
  "有人把令牌又塞回容器"，而现在的设计里没有那条路。
- 第 8 步（storage 的 L3 检查）**已完成**（D553）：防的是"别的路径把明文凭据写进库"
  （比如导入的备份、MCP 回执里的鉴权头）。

**新增的一条**（D549 的尾巴）：`/etc/gitconfig` 现在要写进 rootfs，而
`EnvirRepository` 目前只在装环境时写文件。要在**每次进容器前**把网关那一段刷进去
（端口每次变）。这一条还没接——见 `notes/todo.md` 二类。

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
| 2 | 公式排版（阶段 0–3 + 4 骨架已完成，D579–D583；4 接入与 5–6 待做） | 无（完全自研，D569） | 部分（真机看效果） | 中 |
| 3 | P11 README 双语 + 名字由来 | 无 | 能（纯文档） | 小 |
| 4 | 代理 HTTPS「本地凭据」 | 动 manifest + network_security_config | **不能**（设计说必须真机） | 中 |
| 5 | 唱歌引擎运行时 | 引 onnxruntime + warpx 那套流程 | **不能** | 大 |
| 6 | 本地推理 | 连 crate 都没有 | **不能** | 大 |
| 7 | P8 云同步（变更日志） | **设计不存在**（见下） | 能（但得先设计） | 大 |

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

### 3. P11 README 双语

纯文档：`README.md` 中文为默认，新增 `README.en.md`；名字的梗只写中文版。
没有代码风险，随时可做，夹在两个大件之间换手正好。

### 4. 代理 HTTPS「本地凭据」

`proxy.rs:549` 现在明确回 `Unsupported`，理由是"Android 上要走平台 TrustManager +
network_security_config"。设计文档（`notes/proxy.md` §1）写了两条路：

1. 引 `rustls-platform-verifier`（走 JNI 到 TrustManager）；
2. 只信任用户导入的 PEM 文件。

**这一条必须真机验**（设计原话），而且要动 manifest 与 `network_security_config.xml`。
排在这里是因为它不阻塞别人，但也不能本机收口——一轮只能做到"代码写完、等真机"。

### 5. 唱歌引擎运行时

声库的装/选/删、歌词→音素→音符两步都已落地（2026-11-14），缺的是运行时：
Android 上的 onnxruntime + warble 那套音素/时长/音高流程。体积账也在 `notes/voice.md` §3.6
（四段式声库 448–526 MB，用户已把预算放到 0.7 GB）。

体量大、必须真机、还要先选 onnxruntime 的 Android 发行版（APK 里塞 .so）。
排在 4 之后是因为它更重，且和 6 抢同一套运行时。

### 6. 本地推理

连 crate 都没有。要先定运行时（llama.cpp 的 Android 绑定？onnxruntime？），
再谈模型怎么进包。**和 5 抢同一套原生运行时**，所以两件的顺序不能倒过来随便挑。
排在最后是因为它最重，而且没有它现在也能用（云端端点已经跑通）。

### 7. P8 云同步（变更日志，非文件同步）

**这一件的"设计在 PLAN §5"是假的**：`PLAN.md` §5 是依赖顺序表，里面没有同步的内容，
真正的设计只有 `decisions.md` D7 那一句话（"本地优先 + 共享文件夹同步，
同步变更日志，不同步 `.db`"）。所以**第一件事是写设计**，不是写码：

要定的是：变更日志的粒度（按单元？按操作？）、冲突怎么判（同一单元两边都改了）、
谁先写（设备 id + 逻辑时钟已经在库里，能用）、共享文件夹怎么发现对方、
以及"同步"到底走文件还是走某个端点。这些定了才有第二轮。

排最后不是因为它不重要，是因为**它是唯一一个设计不存在的**——别的都能动手，
这一件动手之前得先想清楚。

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
| R-04 | 备份恢复写回跟随 `filesDir` 内已有符号链接 | **部分修**（D567 只改了 `BackupImport` 的导入遍历与反查；导出侧、存储页、会话清理仍是旧遍历，见下） |
| R-05 | 部分导入/下载路径无体积上限 | **已修**（D567，手动设置，默认不限制） |
| R-06 | 传输层 URL 不校验控制字符（请求行/头注入） | **已修**（D568） |
| R-08 | FFI 全局句柄锁在锁内执行长操作、不可重入 | **已修**（D568，锁分成两层） |

**第二份审查的 10 条全部收口。**

### 第三份审查（2026-12-15，静态，无 `.git`）

报告在 `/chat/attachments/nmoi-agent-review.md`，10 条。**逐条核过行号，都对得上。**

| # | 主题 | 状态 |
|---|---|---|
| 2 | 工作区读写 TOCTOU / FIFO 阻塞 / `force_full` 无上限 | **已修**（D570，fd 链） |
| 1 | 符号链接：导出遍历、存储页删除、会话清理、`safeToWrite` 祖先绕过 | 待做（Kotlin，交 CI） |
| 3 | 7z 解包按头部 `unpack_size` 预分配、无总解压上限 | 待做 |
| 4 | Forge 网关只认 `Content-Length`（chunked / `Expect: 100-continue`） | 待做 |
| 5 | Vault：GCM 无 AAD、文件名静默折叠、固定 `.tmp` 名 | **已修**（D574，含旧格式回落与原地升级） |
| 6 | FFI capabilities 仍写 `https: false`、`nmoi.h` 仍写一把全局锁 | 待做 |
| 7 | `NLog.context` / `NLog.request` 无调用点，但设置页有承诺 | 待做（用户已定：**接通**，不改文案） |
| 8 | 备份明文 / 导入默认不限制 | **已修**（D575 可选加密，整包含文件名）；导入**按用户决定保持不限制** |
| 9 | `VoiceSlot` / `PlanProvider` 的明文 `api_key` 带 `Debug` | 待做 |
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
| `/tmp` 清理 | 这一轮结束时约 250 MB（`ktc` 90 MB + `cp` 62 MB + `/tmp/apk` 22 MB，下一轮还要用） |
| `/chat` 清理 | 空 |
| `compress.md` | **已按老规矩删掉**（2026-12-14 又一份，读完即删） |
| 1.0 前压成一个 `stable 1.0 version` | 等用户定时间点；`versionName` 还是 `0.0.1-dev` |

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
