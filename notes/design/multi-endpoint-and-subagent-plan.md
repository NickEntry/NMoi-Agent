# 多端点供应商 / 模型覆盖 / 子 AGENT 工具（计划稿，2026-12-29）

> 用户 2026-12-29 口述，先定形状，不动工。交互预览：
> `/chat/outputs/model-endpoints-preview.html`（单文件，三个页签：供应商配置 / 模型 / 子 AGENT 工具）。

---

## 一、供应商：类型改名 + 多端点

### 1.1 文案与类型

- 「兼容」→ **「OPENAI兼容」**；「Responses」→ **「OPENAI(Response)」**。
- 类型集合：`openai_compatible` / `openai_responses` / `anthropic` / `gemini`，加 **`vertex`**。
- **Vertex AI** 与 Gemini 分开成两种端点：
  - 请求体与 Gemini 同形（`generateContent`），差别在 URL（带 `projects/{project}/locations/{region}`）与鉴权。
  - 鉴权两档：先做「手填 Access Token」（零新依赖）；再做「服务账号 JSON → JWT → 换 token」
    （Rust 侧 `ring` 已有 RSA 签名能力，不引新 crate；token 缓存到过期前 60 秒）。
  - 端点卡的字段：`project` / `region` / 鉴权方式 + 凭据（进 Vault）。
- 供应商类型选择：单端点仍是四选一（Vertex 归在 Gemini 那一族里先不单列，或列出来但标"走 Vertex"），
  多端点时是**多选**（每个选中的类型一张卡）。

### 1.2 多端点开关

- 供应商配置页「供应商类型」上方加一个开关「多端点」。
- 关：现在的单端点形态，一个 `kind` + 一个 Base URL + 一个 API 路径。
- 开：类型变成多选；每个选中的类型各有一张卡：**Base URL、API 路径、自定义 KEY**。
  自定义 KEY 关着 = 跟随供应商级 KEY；打开后可选单 Key / 多 Key 模式：
  - 单 Key：一个输入框（打码显示）；
  - 多 Key：一行「多Key管理（N 把 / 还没放 key）」，点进去就是现成的多 Key 管理页
    （总数 / 正常 / 错误 / 负载均衡策略 + 每行：状态徽标、标签+打码、开关、收藏、编辑、删除；
    右上角清空 / 全部收藏 / 加一把；加/改是底部面板「key + 标签」；策略是底部面板「轮询 / 顺序」）。
  - 每个端点各自一套单 Key 与池（独立 scope），与供应商级也不共用。
- **API 路径**：单端点也补上（现在 UI 没有）——按类型给默认值
  （`/chat/completions`、`/responses`、`/v1/messages`、`/v1beta/models/{model}:generateContent`），可手改。
- 存储（`settings(provider,<id>)`）：
  - 老字段 `kind` / `base_url` 保留（单端点兼容）；
  - 新字段 `api_path`（单端点）与 `endpoints: [{kind, base_url, api_path, key_mode, key_id, pool_id}]`；
  - `key_mode`：`inherit`（跟随供应商级）/ `single` / `multi`；`key_id` / `pool_id` 指向 Vault 里的条目。
- **KEY 的独立性**（用户明确）：单 Key 与多 Key 池是**两份独立存储**；切模式不搬数据；
  加入池时当场打码显示（`ms-****9a09`），池里不存明文显示。供应商级、端点级、模型级三层都按这一条。
- 删端点：把该端点自己的单 Key / 池一起清掉（Vault + prefs）。
- 删供应商：所有端点 KEY + 模型覆盖数据 + 模型 KEY 池一起清。

### 1.3 端点解析优先级（多端点）

同一个模型 ID 出现在多个端点时，按下面顺序取：

1. **Gemini**（谷歌模型，没有别家用这个端点）——只要它在这个端点里就选 Gemini；
2. **Anthropic** 且模型名含 `claude`（不区分大小写）；
3. **OPENAI(Response)**；
4. **OPENAI兼容**；
5. 只在一个端点出现的模型：直接用那个端点（不管名字）；
6. 都没有：模型不出现 / 标「无端点」。

Vertex 与 Gemini 同时在列时 Gemini 优先；只有 Vertex 列出就用 Vertex。

- 解析是**发请求前现算**（纯函数，可单测），不落库。
- 模型设置页的「端点类型」：
  - 单端点：`跟随供应商设置`；
  - 多端点：显示解析结果（只读，附原因「按优先级」/「该端点独有」），不给自由选。

### 1.4 模型级覆盖（三个自定义开关）

模型设置页加三个开关，打开才显示输入框：

1. **自定义 Base URL**；
2. **自定义 API 路径**；
3. **自定义 KEY**（打开后：单 Key / 多 Key 模式；单 Key 与池独立存储，切模式不搬数据；
   多 Key 同样是那一行「多Key管理」→ 现成的多 Key 管理页，作用域是这个模型）。

- 生效顺序：模型自定义 > 端点自定义 KEY > 供应商级 KEY；Base URL / 路径同理（模型 > 端点 > 供应商）。
- 存储：`ModelPrefs` 扩成一张 `model_prefs`（或新 `model_endpoint` 文件）：
  `endpoint.<provider>/<model>`、`api_path.<provider>/<model>`、`key_mode.<provider>/<model>`，
  Vault 里 `model-key-<provider>-<model>` 与 `model-pool-<provider>-<model>`。
- 清理：删模型 / 删供应商当场清；启动时 `prune` 一次（与 `ModelPrefs.prune` 同一个做法）。

---

## 二、子 AGENT：工具调用（不是界面）

> 用户明确：派遣是**模型通过工具调用**去调子 AGENT，不是 UI 上的表单。

### 2.1 工具面

- **`sub_agent`**：派遣。
  ```json
  {
    "assistant_id": "coder",            // 子助手配置里的 callId
    "instruction": "…",
    "mode": "blocking | background",     // 默认 blocking
    "session": "new | reuse | conversation:<id>",  // 可选，默认按助手配置
    "injections": [
      {"position": "after_system | before_chat | depth | before_end",
       "role": "system | user", "depth": 4, "content": "…"}
    ]
  }
  ```
  - `injections` 复用 `lorebook::Position` 的语义（系统提示后 / 对话前 / 从末尾数第 N 条前 / 末尾前），
    只作用于这一次派遣，不落子会话的库。
  - 阻塞回包（D373）：`{conversation_id, rounds, tokens, truncated, reply, changes[]}`；
    全文留在子会话，主上下文只多一段摘要 + 变更清单。
  - 后台回包：`{job_id, conversation_id, status:"running"}`，立刻返回。
- **`sub_agent_list(assistant_id, conversation_id, before?, limit?)`**：
  列子会话消息状态：每条 `{id, role, status, chars, head, tail}`（head/tail 各截几十字），
  外加 `running` / `job` 状态。
- **`sub_agent_read(assistant_id, conversation_id, message_ids[])`**：
  按消息 ID 读正文（单条上限截断并标明）。

### 2.2 后台派遣怎么落地

- core 里一个进程级 job 表：`job_id → {parent_session, child_session, assistant_id, status, started_at}`。
- 派遣时起一个线程跑子会话（与阻塞同一条 `run_session_turn`，只是不等它）。
- **完成怎么让父会话知道**（可见，不能藏）：
  - 往父会话写一条**可见的 notice 消息**（`SourceTag::Watch` 或专门 `BackgroundJob` 标签，
    界面画成一张卡片：「后台子助手完成 · 查看」），下一轮请求里它也在上下文里；
  - 同时 `sub_agent_list` 能查到 job 状态（轮询兜底）。
- 深度只到 1（子会话的工具面不含 `sub_agent`）；后台并发上限按父会话设（比如 2），
  超了明确拒绝并说清在跑哪几个；取消走现有 `kills` 机制。
- 子会话与父会话的关系：子会话是普通会话（能在会话列表里找到、能点开看），
  只是 `parent_session` 记了一笔用于卡片跳转。

### 2.3 实现落点（粗估）

- core：`subagent.rs`（工具 + job 表 + 注入拼装）+ `ToolContext.sub_agent: Option<&dyn SubAgentHost>`；
  host 实现在 `session.rs`/FFI turn 层（能拿到存储、模型配置与传输层）。
- 子助手配置（`assistant.sub_agent`：enabled / callId / description / session / 模型覆盖）已经在
  `AssistantRepository` 里，缺的只是把清单递进请求与 host 实现。
- 阻塞先做（可单测），后台第二步（线程 + notice + 轮询）。

---

## 三、实施计划（2026-12-29 定，按顺序做；用户已点头照预览改）

> 交互预览：`/workspace/preview/model-endpoints-preview.html`（从 /chat/outputs 拷了一份，新会话可看）。

### 阶段 A：供应商多端点 + API 路径 + 模型级覆盖

1. **文案**：`ProviderKinds.ALL` 的 label 改「OPENAI兼容」「OPENAI(Response)」（wire 值不动；
   同步改所有按 label 断言的地方，先 grep `兼容` / `Responses`）。
2. **API 路径**（单端点先做）：
   - core `ProviderConfig` 加 `#[serde(default)] api_path: Option<String>`；
     `chat_url_with` 优先用 `api_path`（`{model}` 占位替换；Gemini 流式在 api_path 上把
     `:generateContent` 换 `:streamGenerateContent?alt=sse`）；没有就用 `kind.chat_path()`。
     注意 core 约定 `base_url` 自带版本段（`/v1`、`/v1beta`），默认路径不带版本前缀
     （Anthropic 默认 `/messages`，不是 `/v1/messages`；预览里那行要跟着改）。
   - FFI 解析 provider 的地方透传 `api_path`（`crates/ffi/src/turn.rs` 的 provider 解析 +
     `provider.rs` 的 serde）。
   - Kotlin `ProviderEntry` 加 `apiPath`（存 `api_path`）；供应商编辑页单端点加输入框；
     4 个下发点（`TurnRepository` ×2、`CompressRunner`、`RoleRunner`）都带 `api_path`。
3. **多端点**：
   - 数据：`ProviderEntry` 加 `multiEndpoint: Boolean`、`endpoints: List<ProviderEndpoint>`
     （`kind / baseUrl / apiPath / customKey / multiKey`）；存 `settings(provider,<id>)`：
     `multi_endpoint`、`endpoints: [{kind, base_url, api_path, key_mode, key_id, pool_id}]`；
     老字段 `kind / base_url / api_path` 保留（单端点）。
   - UI：多端点开关 + 多选 chips（选中才出卡）+ 每端点卡（Base URL、API 路径、测试连接、
     自定义 KEY、多 Key 模式、多Key管理行 / 单 Key 输入）。
   - Vault：端点单 Key `endpoint-<id>-<kind>.bin`、端点池 `pool-<id>-<kind>.bin`（与供应商级
     `provider-<id>.bin` / `pool-<id>.bin` 分开）；`Vault` 加对应读写/清理函数。
   - 删端点 / 删供应商：把该作用域的单 Key、池、模型覆盖一起清（`Vault` + prefs）。
   - 多Key管理页（`KeyPoolScreen`）的 `providerId` 参数泛化成 `scope`：
     `provider` / `ep:<kind>` / `model:<provider>/<model>`，`KeyPool` 的存储键同步泛化。
4. **模型级覆盖 + 端点解析**：
   - 新 `ModelEndpointPrefs`（或扩 `ModelPrefs`）：`custom_base_url` / `custom_api_path` /
     `custom_key` 三个开关 + 自定义值；模型单 Key `model-key-<provider>-<model>.bin`、
     模型池 `pool-model-<provider>-<model>.bin`（单 Key 与池独立，切模式不搬数据）。
   - 纯函数 `resolveEndpoint(provider, modelId)`：单端点 → follow；多端点 → 独有直接取，
     多个按 ① Gemini ② Anthropic 且名字含 claude ③ OPENAI(Response) ④ OPENAI兼容；
     返回 `{kind, baseUrl, apiPath, keyScope, why}`（可单测，放 Kotlin 纯逻辑文件）。
   - **统一出口**：`ProviderWire.of(context, provider, modelId)` 一处算出 `{kind, base_url,
     api_path, api_key}`（模型自定义 > 端点自定义 > 供应商级），4 个下发点全改走它——
     别再各拼一份（`ModelCatalog.fetch` 的测试连接、`CompressRunner`、`RoleRunner` 都算）。
   - 模型设置页：端点类型只读（单端点「跟随供应商设置」/ 多端点显示解析结果 + 原因）；
     三个自定义开关（打开才显示输入框）；自定义 KEY 的多 Key 走同一个多Key管理页
     （scope=`model:<provider>/<model>`）。
   - 启动 `prune`：删掉的模型/供应商留下的模型覆盖与 Vault 条目一起收（参考 `ModelPrefs.prune`）。
5. **Vertex AI**（可拆两步）：core 加 `ProviderKind::Vertex`；URL 模板带 `{project}/{region}/{model}`；
   先做「手填 Access Token」，第二步再做「服务账号 JSON → JWT 换 token」（`ring` 签 RS256，
   缓存到过期前 60 秒）。
6. **测试 / 验证**：core 单测（api_path 拼 URL、Gemini 流式替换、Vertex URL）；Kotlin 单测
   （优先级解析、单 Key/池独立、删模型清理）；真机加一条（多端点切换、每端点 key、模型自定义、
   删最后一把 key——D643 已修的那条也一起看）。

### 阶段 B：子 AGENT 工具（模型调用，不是界面）

1. **配置递进**：Kotlin 把启用中的子助手清单（`callId / description / session / 模型覆盖`）
   随 turn 下发（`sub_agents` 字段 FFI 已有解析，Kotlin 侧目前没发）。
2. **core `subagent.rs`**：`sub_agent`（阻塞/后台 + injections）、`sub_agent_list`、
   `sub_agent_read` 三个工具；`ToolContext` 加 `sub_agent: Option<&dyn SubAgentHost>`；
   injections 复用 `lorebook::Position`（after_system / before_chat / depth / before_end），
   只作用于这一次派遣、不进子会话库；深度只到 1；子会话工具面只给只读文件工具。
3. **host 实现**（`session.rs` / FFI turn 层，能拿存储、模型配置、传输层）：
   - 阻塞：同步跑 `run_session_turn`，回 `{conversation_id, rounds, tokens, truncated, reply, changes[]}`
     （D373 契约，不回全文）。
   - 后台：进程级 job 表 + 线程；立刻回 `{job_id, conversation_id, status:"running"}`；
     完成后往父会话写一条**可见 notice**（新 `SourceTag::BackgroundJob` 或复用 Watch 样式 +
     卡片跳转），同时 `sub_agent_list` 可查 job 状态；并发上限按父会话（默认 2）；
     取消走 `kills`。
4. **消息读取**：`sub_agent_list(assistant_id, conversation_id, before?, limit?)` →
   `[{id, role, status, chars, head, tail}]` + `running/job`；
   `sub_agent_read(assistant_id, conversation_id, message_ids[])` → 正文（单条截断并标明）。
5. **测试 / 验证**：core 单测（阻塞回包形状、injections 位置、list 首尾预览、深度 1 拒绝嵌套）；
   真机条目（阻塞派遣、后台派遣 + notice、list/read）。

---

## 四、落地状态

- 阶段 A 已落（D644，2026-12-29）：1–6 全部完成（Vertex 只做「手填 Access Token」，服务账号 JSON → JWT 未做）。
  与计划稿的两处出入：端点作用域 id 不落盘（算出来：`ep:<供应商 id>:<类型>`）；Vault 的端点 / 模型文件前缀用
  `epkey-` / `eppool-` / `mkey-` / `mpool-`（`pool-<id>-<kind>` 会与 id 里带横杠的供应商池撞名）。
- 阶段 B 已落（D645，2026-12-29）：`sub_agent`（阻塞 / 后台）+ `sub_agent_list` + `sub_agent_read`；
  宿主在 FFI（子会话、深度 1、只读文件工具、注入拼临时世界书、后台 job 表 + 父会话 `Watch` notice）。
  还没做：~~后台任务的取消~~ 已做（D646：子会话登记进取消表，`turn_cancel` 能停）。
  另：Vertex 的「服务账号 JSON → JWT 换 token」也已做（D646，`crates/core/src/vertex.rs`）。
