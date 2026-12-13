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

## 三、PLAN 里挂着但没排期的

| 项 | 状态 | 说明 |
|---|---|---|
| P8 云同步（变更日志，非文件同步） | 未开始 | 设计在 `PLAN.md` §5 |
| P11 README 双语 + 名字由来 | 待做（不急） | 中文为默认；英文版与名字的梗只在中文版写 |
| 代理 HTTPS「本地凭据」 | 未开始 | `proxy.rs:549` 明确回 `Unsupported`；要平台 TrustManager + `network_security_config` |
| 本地推理 | 未开始 | 存储页那张卡灰着，连 crate 都没有 |
| 唱歌引擎运行时 | 未开始 | 声库能装能选能删，引擎没进包 |
| 公式排版 | 未开始 | `Markdown.kt` 头注释记的是 D131，单独一层 |
| 作者注释的**会话级覆盖** | 未开始 | core 的 `ConversationSettings` 有 `chat`，界面只有助手级入口 |
| 示例消息的成对校验 | 明确不做 | 现在允许连加两条用户消息，core 按顺序插、不校验交替。硬性要求交替会让"删中间一条"撞墙 |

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
| `compress.md` | **已按老规矩删掉**（2026-12-13，读完即删） |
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
