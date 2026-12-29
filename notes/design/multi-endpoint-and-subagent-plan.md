# 多端点供应商、模型自定义端点、子 AGENT 派遣（计划稿，2026-12-29）

> 用户 2026-12-29 提。这份只写方案与口径，不动代码。预览：
> `/chat/outputs/model-endpoints-preview.html`（单文件，可点）。

## 一、供应商：单端点 / 多端点

### 1. 文案与类型

- `兼容` → **`OPENAI兼容`**；`Responses` → **`OPENAI(Response)`**（`ProviderKinds.ALL` 的 label）。
- 加 **`Vertex AI`** 作为独立端点类型（`vertex`）：
  - 地址：`https://aiplatform.googleapis.com/v1/projects/{project}/locations/{region}/publishers/google/models/{model}:generateContent`；
  - 认证不是 API Key：服务账号 JSON（换 OAuth access token）或直接填 access token；
  - 与 `gemini` 共用请求体形状（`contents` / `generationConfig`），只在「地址 + 鉴权」两处不同。
  - 第一版只做：类型可选、地址/路径可填、鉴权字段（项目 / 区域 / 服务账号 JSON 或 token）；
    换 token 的刷新逻辑放 Kotlin（和 `Vault` 同层），core 只认最终 `Authorization: Bearer …`。

### 2. 多端点开关

- 供应商配置顶部加「多端点」开关（`ProviderEntry.multiEndpoint: Boolean`，默认关）。
- 关：老样子——一个 `kind` + 一个 `baseUrl`（再补一个 `apiPath`）。
- 开：类型变成**多选**（`endpoints: [{kind, baseUrl, apiPath}]`），每个选中的类型一张卡，各自填
  Base URL 与 API 路径；同一个类型只出现一次（类型即端点身份）。
- 存储：`settings(provider,<id>)` 文档里加 `multi_endpoint` 与 `endpoints` 数组；
  老的 `kind` / `base_url` 保留（关掉多端点时还在），**不迁移、不删**。
- API 路径：单端点与多端点都要有（现在 UI 缺这一格）。默认值按类型给：
  - `openai_compatible`: `/chat/completions`
  - `openai_responses`: `/responses`
  - `anthropic`: `/v1/messages`
  - `gemini`: `/v1beta/models/{model}:generateContent`
  - `vertex`: `/v1/projects/{project}/locations/{region}/publishers/google/models/{model}:generateContent`
  请求地址 = `baseUrl`（去尾斜杠）+ `apiPath`；`{model}` 等占位符在发请求时替换。

### 3. 模型 → 端点的解析（多端点时）

1. 只在一个端点出现过的模型 → 直接用那个端点（独有）。
2. 出现在多个端点 → 按优先级：
   1) **Gemini**（Gemini 端点必是谷歌模型）；
   2) **Anthropic**，且模型名含 `claude`（不区分大小写）；
   3) **OPENAI(Response)**；
   4) **OPENAI兼容**。
3. 单端点供应商：模型页显示「跟随供应商设置」。
4. 多端点：模型页的「端点类型」**只读展示解析结果**（并写原因：独有 / 按优先级），不给自由选；
   要换地址用模型自定义。

实现：解析是纯函数 `resolveEndpoint(provider, modelId)`，发请求前算一次（不落库）；
结果要能在模型列表与模型设置页指出（铁律②：界面上看得见）。

### 4. 模型级自定义（三项开关，默认关）

- 自定义 Base URL；自定义 API 路径；自定义 KEY。
- 打开才显示输入框；关掉不删已填的值（下次打开还在），但**不生效**。
- 自定义 KEY 里再套一层「多 Key 模式」：池里存多把，请求按策略挑一把（复用 `KeyPool` 的挑法）。
- 存储：`model_prefs`（SharedPreferences）里按 `provider/model` 存：
  `endpoint_base` / `endpoint_path` / `key_pool`（Vault 存密文，prefs 只存 id 与计数）。
- 清理：删供应商模型 / 删供应商时，同一处把该模型的 endpoint 覆盖与 key 池一起清掉；
  启动时按现存模型清单 `prune` 一次（沿用 `ModelPrefs.staleKeys` 那套）。

## 二、子 AGENT 派遣

### 1. 两种派遣

- `sub_agent(assistant_id, instruction, mode, injections?, session?, inherit?)`
  - `mode: "blocking"`：等子助手跑完，把摘要 + 变更清单 + `conversation_id` 直接作为工具结果返回。
  - `mode: "background"`：立刻返回 `{job_id, conversation_id, status:"running"}`；
    子助手在后台跑，完成后：
    - 往主会话插一条**系统通知**（`SourceTag::Watch` 或新 `SubAgentDone`）——界面上看得见一张卡；
    - 主 AGENT 下一次工具调用可用 `sub_agent_list` 看到它已完成；
    - 不自动把全文塞回主上下文（铁律：主上下文只多摘要）。
- 深度只到 1：子助手工具面只有只读文件工具 + 不能调 `sub_agent`。
- `injections`：复用世界书的 `Position` / 深度（`after_system` / `before_chat` / `depth` / `before_end`），
  每条 `{position, role, content, depth?}`，只在这次派遣的请求里生效，不落库。

### 2. 读消息的工具

- `sub_agent_list(assistant_id, session_id)`：返回该子会话每条消息的
  `{id, role, chars, head, tail, status}`（头尾各取固定字数，默认 120，可在参数里改）。
- `sub_agent_read(assistant_id, session_id, message_ids[])`：按 id 列表读正文（上限按条数/字节截断并标明）。
- 两个工具都是只读、不联网；`assistant_id + session_id` 必须配对（防跨会话乱读）。

### 3. 存储

- 子会话就是普通会话（同一张表），只是 `origin = sub_agent`、`parent_session` 指向主会话，
  界面上在主会话下挂一层，也可单独打开。
- 后台任务表：`sub_agent_jobs(id, parent_session, child_session, assistant_id, status, started_at, done_at)`，
  进程重启后 `running` 一律标 `interrupted`（不假装还在跑）。

## 三、落地顺序

1. 文案 + 单端点 API 路径（最小，不动存储结构）。
2. 多端点存储 + 解析纯函数 + 配置页多选与每类型 Base URL/路径（core 只认解析后的 `{kind, base_url, api_path}`）。
3. 模型级三项自定义 + 多 Key 池 + 清理。
4. Vertex AI 类型（地址/鉴权字段，Kotlin 换 token）。
5. 子 AGENT：阻塞派遣 + injections + list/read 工具。
6. 子 AGENT：后台派遣 + 通知卡 + 重启标 interrupted。
