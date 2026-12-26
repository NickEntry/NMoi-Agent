# 上下文里的非文本模态（设计稿；图片已动工，音视频见 §7 起）

> 用户 2026-11-02 问：「上下文里面留多少文本以外的东西（图片、视频这种）？
> 图片多了会有什么影响？视频是什么情况？」这一份是**查完 + 量完**之后的结论与设计。

## 1. 现在的代码实际在做什么（读代码得到的，不是猜）

| 事实 | 位置 | 后果 |
|---|---|---|
| **历史里每一张图，每一轮都重发** | `session.rs::attach_images` 遍历整条 `history`，把每条的附件塞进 `ChatRequest.images` | 20 张图的会话，每轮多付 2–3 万 token；图越多越贵，跟「这一轮用不用得上」无关 |
| **图片不占 token 预算** | `message.tokens = estimate_tokens(&message.content)`；`budget.used` 只累加文本 | 75% / 92% 两条线对图片是瞎的；`contextPercent` 也偏低 |
| 附件落盘、库里只存 path | D216 | 省的是磁盘，不是 token |
| 只有 OpenAI 兼容端口发多模态 | `runtime.rs` 938 行附近 | 其余端口收到图会明确报「不支持」 |

一句话：**现在不是「留多少」的问题，是「全都发、还不计数」**。

## 2. 一张图到底多少钱（各端口官方口径，2026-11 核对）

| 端口 | 口径 | 1000×1000 | 1920×1080 | 上限 |
|---|---|---|---|---|
| OpenAI（patch 系，gpt-5.x / gpt-6） | `ceil(w/32)×ceil(h/32) × 倍率`，`high` 最多 2 500 patch | 1 229（gpt-6-astra，1.2×） | 2 448 | 每请求 1 500 张 / 512 MB；单图 30 000 patch 拒收 |
| OpenAI（tile 系，gpt-4o / 4.1） | `85 + 170 × 512px 块`；`detail: low` 固定 85 | 765 | 1 105 | 同上 |
| Anthropic（标准档） | `ceil(w/28)×ceil(h/28)`，长边压到 1 568、上限 1 568 | 1 296 | 1 560（压到 1456×819） | API 100 张/请求（200k 模型）、600 张（其余）；**超过 20 张后每张尺寸限制更严**（稳妥做法：长边 ≤3 000） |
| Anthropic（高分辨率档，Claude 4.7+） | 长边 2 576、上限 4 784 | 1 296 | 2 691 | 同上 |
| Gemini | 两边都 ≤384 → 258；否则按 768×768 切块 ×258 | 1 032（4 块） | 1 548（6 块） | 每请求 3 600 张 |

**影响不是线性的**：Anthropic 超过 20 张会触发更严的单图尺寸限制，原本能发的 4K 截图会被拒；
OpenAI 单图超过 30 000 patch 直接 `invalid_request`，不会自动缩。
所以「多塞几张」不只是贵，是会**整条请求失败**。

## 3. 视频是什么情况

| 口径 | 数字 | 出处 |
|---|---|---|
| Gemini 静态模式（默认，1 fps） | 每帧 258 token（默认）/ 66（低分辨率），音频 32 token/秒；**约 100 token/秒（低）/ 300 token/秒（高）** | Gemini 视频理解文档（2026-10-13 更新） |
| 1 分钟视频 | 6 000 – 18 000 token | 同上 |
| 10 分钟视频 | 60 000 – 180 000 token | 同上 |
| 1M 上下文能放多久 | 低分辨率 3 小时 / 高分辨率 1 小时 | 同上 |
| Agentic 模式 | 长视频最多省 88% token（按需取帧） | 同上，仅 Gemini 4 Argon / 3.8 / 3.6 / 3.5 Flash Lite |
| OpenAI / Anthropic | **不收视频**（只有图） | 两家的 vision 文档 |

结论：**视频不能当附件直接进上下文**。一段 10 分钟的视频就是 6–18 万 token，
而且只有 Gemini 一家收；换模型就整条请求失败。正确形状是**抽帧**（当图片发）
或**转写**（当文本发），原始视频只留在盘上。

## 4. 设计

### 4.1 先让图片被算进去

- 附件落盘时算一次 `est_tokens`（按当时选中的模型家族选公式；未知就用 1 600 并标 `estimated`）。
  存进 `attachments`（schema v12 加一列），**不在每次发请求时现算**（尺寸要解码，贵）。
- `budget.used` / `contextPercent` 把附件 token 加进去。
  这一条比「留多少」更要紧：现在两条压缩线对图片是瞎的。

### 4.2 「留多少」：默认只发最近 4 张

设置 → 会话与上下文 → **上下文里的图片**：`0 / 2 / 4 / 8 / 全部`，默认 `4`。

- 只发**最近的 N 张**（按消息时间倒序），更早的在 wire 上换成一行文本占位：
  `[图片：image/png 1080×1920，已不在上下文]`。
- 为什么默认 4：一段对话里真正需要像素的通常是「刚发的那张」和「上一张对比」；
  再往前的内容，文字里已经说过结论了。4 张 ≈ 4–6k token，能接受；
  20 张 ≈ 20–30k，等于把半个窗口喂给旧截图。
- **界面上要能看出来**：被移出上下文的那张缩略图下面加一行
  「已从上下文移除（设置里可调）」——不然用户会问「它怎么不认得这张图」。
  库里的附件不动，只是这一轮不发。
- 0 = 一张都不发（纯文本模型也能用同一个会话）；「全部」保留给「就是要它逐张对比」的场合，
  并在设置页写清代价（「20 张 ≈ 2–3 万 token / 轮」）。

### 4.3 视频：抽帧，不传原件

- 附件类型先只做图片。视频入口的文案：「视频：抽帧后当图片发（原文件留在盘上）」。
- 抽帧规则：用户选起止 → 1 fps → 最多 8 帧 → 每帧按图片走同一条预算与保留策略。
  8 帧 ≈ 4–12k token，比 10 分钟原片便宜一个数量级。
- 音频轨：转写成文本（ASR 未排期），不塞进上下文。
- 这条不做「自动理解整段视频」的承诺：那需要 Gemini 的 agentic 模式，换端口就没了。

### 4.4 压缩时先丢图

`compress` 的覆盖率判据里，图片块是最该先丢的：它贵、而且文字摘要里通常已经写了结论。
顺序：**先移除超出「最近 N 张」的图 → 再按段压缩文本**。图片不参与「原文不能丢」的校验
（它不是原文，是附件）。

## 5. 可运行的核对脚本

三个公式写死在一处，落地时它同时是单测的参照：

```python
import math

def openai_patches(w, h, budget=2500, mult=1.2):
    # 先按长边 65535 压，再按 patch 预算等比压
    scale = min(1.0, 65535 / max(w, h))
    w, h = w * scale, h * scale
    if math.ceil(w / 32) * math.ceil(h / 32) > budget:
        scale = math.sqrt((32 * 32 * budget) / (w * h))
        w, h = w * scale, h * scale
    return math.ceil(math.ceil(w / 32) * math.ceil(h / 32) * mult)

def openai_tiles(w, h):
    # 压进 2048 方框；短边超过 768 就压到 768
    s = min(1.0, 2048 / max(w, h))
    w, h = w * s, h * s
    if min(w, h) > 768:
        s = 768 / min(w, h)
        w, h = w * s, h * s
    return 85 + 170 * math.ceil(w / 512) * math.ceil(h / 512)

def anthropic(w, h, long_edge=1568, cap=1568):
    s = min(1.0, long_edge / max(w, h))
    w, h = w * s, h * s
    return min(cap, math.ceil(w / 28) * math.ceil(h / 28))

def gemini(w, h):
    if w <= 384 and h <= 384:
        return 258
    unit = math.floor(min(w, h) / 1.5)
    return 258 * max(1, round(w / unit)) * max(1, round(h / unit))

for (w, h) in [(1000, 1000), (1920, 1080), (3840, 2160)]:
    print(w, h, openai_patches(w, h), openai_tiles(w, h),
          anthropic(w, h), anthropic(w, h, 2576, 4784), gemini(w, h))
```

跑出来：`1000×1000 → 1229 / 765 / 1296 / 1296 / 1032`，
`1920×1080 → 2448 / 1105 / 1568 / 2691 / 1548`。

**这是近似**：Anthropic 的真实缩放规则（`How Claude resizes and pads images`）比我这里写的细，
它自己的表里 1920×1080 标准档是 1 560 而不是 1 568。落地时每个端口各写一份，
fixture 用**官方文档里的那张表**，不要用这个脚本当真理。

## 6. 分批

1. **0.15al**：`attachments.est_tokens` + 计入预算 + 「上下文里的图片」设置 + 缩略图上那行提示。
2. 之后：视频抽帧入口（依赖 0.15al 的图片预算）。
3. 再之后：压缩时先丢图（依赖压缩循环已经能按块丢）。

## 7. 各家到底收什么（收不收，与 token 无关；2026-12 核对）

| 端口 | 图 | 音频 | 视频 | 文档 |
|---|---|---|---|---|
| OpenAI Chat Completions | `image_url` ✓ | `input_audio`（仅 audio 系模型） | **不收** | 无（走响应式接口） |
| OpenAI Responses | `input_image` ✓ | `input_audio` ✓ | **不收** | `input_file` ✓（PDF） |
| Anthropic Messages | `image` ✓ | **不收** | **不收** | `document` ✓（PDF base64） |
| Gemini | `inline_data` ✓ | `inline_data` ✓（`audio/*`） | `inline_data` ✓（`video/*`） | `inline_data` ✓ |

三件事由这张表直接决定：

1. **视频只有 Gemini 一家收**（`modality.md` 已量过：1 分钟 6k–18k token，10 分钟 6–18 万）。
   所以"视频进上下文"必须**先看模型**，默认动作不是发原始视频，而是**抽帧当图**或**转写当文本**。
2. **音频两家收（Gemini / OpenAI 部分模型）**，但**转写更便宜也更通用**。所以音频的默认动作是
   "先转写"，"整段音频进模型"只在模型明确支持且用户选了才走。
3. **PDF/文档**顺手就能有（Anthropic / Responses / Gemini 都收），不额外花钱。

## 8. ASR：推荐"一套 OpenAI 兼容转写 + 自定义端点"，不内建某一家，也不做模型下载管理

### 8.1 为什么是这一套

`POST {base_url}/audio/transcriptions`（multipart：`file`、`model`、可选 `language` / `prompt` /
`response_format`）已经是事实标准。照着它实现的至少有：OpenAI、Groq、DeepInfra、Fireworks、
SiliconFlow、LM Studio、本机 `faster-whisper-server`、`whisper.cpp` 的 `server` 示例、
`whisper-asr-webservice` 等等。

**一套适配 = 覆盖绝大多数**，而且和我们已有的"供应商自定义 base_url + key + model"完全同构：
用户在供应商页加一条"本机 whisper"或"Groq"，把 base_url 指过去，ASR 就配好了。
不需要为每家写一份，也不需要我们自己下发模型。

### 8.2 为什么不做"App 内下载/管理语音模型"

- 那要 native 构建：`whisper.cpp` 走 CMake + NDK，而我们的 `.so` 是 `cargo ndk` 出来的；
  再加一条 CMake 构建链，CI 时间与失败面都上一个台阶（D498 之后本地不跑 cargo，全靠 CI）。
- 模型文件 75 MB（tiny）到 3 GB（large-v3），还要管下载、校验、版本、切分、磁盘占用、
  内存峰值（Android 上 large 系基本跑不动）。
- **而这件事已经有更好的答案**：本机起一个 `faster-whisper-server` 或 `whisper.cpp server`，
  它就是 OpenAI 兼容的。用户得到的是"离线、免费、隐私好"，我们得到的是"不写一行 native 代码"。
  真要更省事，`whisper.cpp` 还能以 stdio MCP / 本地进程跑——MCP 那条通道（D505）本来就能起进程。

所以：**云端按一套兼容适配，本地交给"你自己起一个本地服务，把 base_url 填进来"**。
App 里不出现"下载模型"这四个字——除非用户以后明确要"一键离线"，那才另立一条（见 §10）。

### 8.3 与现有 `ModelRole::Audio` 的关系

`RoleRunner.transcribeAudio` 现在走的是"**让多模态模型听音频**"（`complete(audio=…)`），
只有少数模型吃、按 token 计费、长音频很贵。它是**兜底**，不是 ASR。

计划：把 ASR 做成独立的一档（`files/asr.json`：base_url / model / language / key 走 Vault），
`RoleRunner.transcribeAudio` 优先用它（一次 HTTP multipart，几秒回文本），
没配就退回现在的"模型自己听"。

## 9. 「查看媒体」：改名与三类的分步落地

### 9.1 名字

`View-Image` → `View-Media`，描述与参数照实写四类。旧历史里那些 `View-Image` 调用**不迁移**：
它们只是记录，不会被执行；工具卡照常显示。UI 上「查看图片」那一行也跟着改名。

### 9.2 顺序（每一步都能单独验）

**第 1 步：能力位 + 按能力拒绝（不做序列化）**

- `ProviderCapabilities` 加 `audio: bool`、`video: bool`、`document: bool`（默认全 false）；
  模型元数据（`data/models.snapshot.json` 的 `capabilities`）里读同样的键。
- `View-Media` 在登记前判一次：模型不收这一类，就**明说**
  （"这个模型看不了视频。要它的内容：① 抽几帧当图；② 先转写成文字"），
  并**不登记**——登记了发不出去，用户会以为它看过了。
- 判据：给一个只收图的模型拉一段 mp4 → 工具结果是一句"看不了，怎么办"，清单没多一项。

**第 2 步：按 kind 序列化（已做，D527）**

- 落点：`crates/core/src/media_wire.rs`（纯函数，四个端口各一个块构造）+ `media_tokens.rs`
  （按种类估 token）。`runtime.rs` 的 `ChatRequest.images` 字段名**没改**——它已经是
  "按消息 id 挂着的一批 `ImagePart`"，改名只会让 6 个调用点白改一遍；块形状由
  `ImagePart.kind` 决定，那才是这件事的判据。
- 按 `ContextImage.kind` 走不同块：
  - OpenAI 兼容：`image_url`（图）/ `input_audio`（音频，仅 audio 模型）
  - Responses：`input_image` / `input_audio` / `input_file`（PDF）
  - Anthropic：`image` / `document`（PDF）
  - **Gemini：`inline_data` 四类全支持**（图 / 音频 / 视频 / PDF）
- 每端口都要 `ensure_representable` 那一档：不收的 kind → 明确报错并点名
  （"这一轮带了 1 段音频，OpenAI 兼容端口不收；换 Gemini 或先转写"）。
  实现是 `build_body` 最前面的 `media_problem`：与 `View-Media` 那道"模型能力"闸分开，
  因为端口形状与模型能力不是同一件事。
- 判据：Gemini 上拉一段 10 秒 mp4 → 请求体里有 `inline_data`，模型答得出画面内容。
  **（未实测，V248）**

**第 3 步：音频优先转写（已做，D528）**

- 发送前（`ChatScreen` 已有的"听觉覆盖"位置）：配了 ASR 就先转写，音频**不进请求**，
  正文里多出 `〔录音的转写〕…`。只有用户显式选"整段音频发给模型"才走 §9.2 第 2 步那条路。
- 落点：`AsrRepository`（`files/asr.json` + `Vault(asr-key)`）+ `AsrClient`（multipart 上传）
  + `AsrPanel`（「＋」面板里那一行）；`RoleRunner.transcribeAudio` 先走它，
  没配才退回 `ModelRole::Audio`（让多模态模型自己听）。**ASR 失败不降级**。
- 判据：一段 30 秒录音 → 转写 3 秒回、正文里出现文字、请求里没有 `input_audio`。
  **（未实测，V249）**

**第 4 步：视频的两条替代路（抽帧已做，D529）**

- **抽帧**：做成**工具** `Media-Frames`，由模型自己调（不是发送前自动抽——自动抽等于界面
  替它决定"哪一段值得看"）。`MediaMetadataRetriever` 解码、宽 ≤1280、JPEG 80、
  帧名 `<视频名>-fNN.jpg` 与视频同目录（于是模型按 `/images/<帧名>` 找得到、界面里看得见、
  删会话时一起删）。默认每 10 秒一帧、最多 6 张，`every` / `count` 可调。
  core 那一侧**不解码**，它盯目录等平台抽完（最多 20 秒，完成标记 `<视频名>-frames.txt`）。
- **转写**：视频里的音轨先抽出音频（`MediaExtractor`/`MediaMuxer`）再走 ASR。**还没做。**
- 两条都失败（纯画面、没音轨、编解码不支持）时，老老实实说"这段视频我只看到了元数据"。
  抽帧那条已经能做到：失败原因由平台给、core 原样转述，不编。
- 判据：一段没有音轨的 20 秒视频 → 模型调一次 `Media-Frames` → 6 帧发出去，
  模型能说出画面里有什么。**（未实测，V250）**

**第 5 步：收集端**

- 「＋」面板：视频（`GetContent("video/*")`）与音频（录音已经通了）真能选；
  芯片按类给图标与时长/大小；发送时按 §9.2 第 3/4 步决定"发原字节还是转写/抽帧"。
- 判据：从相册选一段视频 → 芯片显示时长 → 发出去 → 模型答得出画面。

### 9.3 不做什么（写清楚，免得以后以为漏了）

- **不做**视频"整段发"的默认行为：只有 Gemini 收，而且 10 分钟就是几万 token。
  默认抽帧，用户坚持要整段才发（并且界面上写清代价）。
- **不做**本地视频转码（不需要 ffmpeg）：抽帧用平台解码器，够用。
- **不做** PDF 的文本抽取：三家都收原始字节，让模型自己读；抽文本是另一件事。

## 10. 如果以后要"一键离线 ASR"

那是**另一条**，前提是用户明确要求，且接受：

- CI 加 CMake + NDK 构建 `whisper.cpp`（现在是 cargo ndk 一条线，要变成两条）；
- 模型下载器（来源、校验、断点、磁盘占用、版本）；
- 只做 small 以下（Android 上 large 不现实），并明说准确率。

在此之前，本地 ASR 走"你自己起一个 OpenAI 兼容服务"这条路，一条配置就够。

## 11. 依赖与风险

- 第 2 步真正的风险在**端口差异**：Gemini 的 `inline_data` 与 OpenAI 的 `input_audio`
  格式完全不同，写错的表现是 400 且原因含糊。做法：每个 kind 一条"最小可发"的单测
  （假 transport，断言请求体里那一段的形状），与 `mcp.rs` 那套测试同一个套路。
- 视频抽帧在 Kotlin 侧，只有真机能验（V24x）。
- token 估算：`modality.md` 已给出各家公式；媒体进上下文必须计入预算（现在图片都不计）。
  所以第 2 步顺带把"媒体字节 → token"接进 `budget`，否则两条压缩线对媒体是瞎的。