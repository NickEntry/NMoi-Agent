# 下一轮计划

> 2026-12-01 重写。上一版（2026-11-30 写的 A/B/C 三件事）已经全部做完并交付，
> 这里把那份压成 §1 的一段交付记录，§2 起是**还没做的**。
>
> 读这份之前先读：`notes/decisions.md` 的 D478–D485、`notes/verification-sheet.md`
> 的 V219–V224。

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

## 2. 下一轮：先做这个

### 2.1 容器终端（用户最急的一档，卡在一个具体的东西上）

**现状**：`ShellTargets.container` 是 `available = false` + 一句原因。
真 PTY 那套（`pty.rs` + `TerminalImeView` + 画布）全都能用，**只差"用什么起 shell"**。

**卡点**：容器终端要复用发请求时那一份 proot 配置（`envirJson`），而它现在由
`TurnRepository` 在发请求时现拼。要抽成一个共用的 `EnvirSpec`：

1. 从 `TurnRepository` 里把拼 proot 参数那段抽出来（`proot` 路径、rootfs、
   `--bind` 那一串、环境变量）；
2. 让 `ShellTargets.container` 用它拼 `argv`：`proot … --link2symlink /bin/sh`；
3. `available()` 改成"rootfs 装没装"，不可用时那句原因照旧；
4. 画布那边一个字都不用改。

**判据**：容器档能跑 `apt` 之外的普通命令（`ls` / `python3` / `opencode`）；
`pwd` 显示容器里的 `/workspace` 而不是宿主的。

### 2.2 Kelivo 导入：附件（图片与文件）

**现状**：D481 明确不搬附件——包里是它自己的目录结构（`images/`、`upload/`），
路径要重写。

**要做**：
1. 包里的 `images/<name>` 与 `upload/<name>` 对应到我们 `sessions/<conv>/chat/<name>`；
2. `message_asset_rows`（它那张表把消息与 asset 关联起来）→ 我们的 `attachments`；
3. 路径映射写进报告的"丢了什么"那一栏（没搬的要能看见）。

**判据**：包里有一张图 → 导完在会话里看得见；点了能放大。

### 2.3 合并导入：剩下的两个洞（`notes/decisions.md` D479 §B.5）

D479 只做了合并本身。计划里还有两条没做：

1. **`cache/nmoi-import-*.7z` 页面被杀就留着** —— 启动清扫已经做了（`sweepCache`），
   但**只覆盖 `nmoi-restore-*` / `nmoi-backup-stage-*` / `nmoi-import-*` 三个前缀**，
   要确认 `BackupScreen` 里那个 `nmoi-import-<时间戳>.7z` 真的落在前缀里。
2. **`restore-pending` 超过一次启动仍没换进去** —— 现在有"放弃它"的出口，
   但没有"为什么没换进去"的那句话（是库坏了，还是被占着）。

### 2.4 终端的两个小口子

- **`bracketed paste`（`?2004`）**：不做的话往 `vim` 里粘一段多行文本会被自动缩进打乱。
  实现是收到 `CSI ? 2004 h` 之后在粘贴内容外面包 `ESC[200~` … `ESC[201~`。
- **手指拖画布往上翻**：现在只有 ↑↓ 两颗键与「回到最新」。画布上只有 tap 与 longPress，
  要加 `detectVerticalDragGestures`（与左右滑不冲突：画布本身没有横滑）。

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

**V222 排在最前是因为它只能靠用户**：单测里那份库是按实测形状造的，
验的是"读得出来、认得对"，不是"真包能读"。

---

## 4. 更远的（不急，写下来免得忘）

- **HF tokenizer 接进 `Estimator` / 压缩判据**（`notes/design/tokenizer-profiles.md`
  有设计，没接）。
- **`facts::extract` 认不出 IPv4**。
- **递归扫描四个字段**（`recursiveScanning` / `excludeRecursion` / `preventRecursion` /
  `delayUntilRecursion`）保真了，行为没接。
- **迷你地图面板 + 点条目跳转**（`previews()` 与 `PageAnchor.After` 都在，缺面板）。
- **`parts-core` / `parts-edit` / `parts-v15` 三个分支** 0 ahead、实质废弃；
  **要不要删问用户**。
- **`origin`（codeberg）落后很多**，一直只推 github。

---

## 5. 已知的边界（不是 bug，别再当 bug 修）

- **宿主 shell**：bionic 编的 `sh` 链不上 rootfs 里的 glibc（`CANNOT LINK EXECUTABLE`）。
  这一档已经从菜单里删了——留着只是多一行灰的。
- **`nmoi.db` 那一条压缩是串行瓶颈**：一个文件、一条流，8 线程帮不上。
  要再快只能切块压，而 7z 不认那种格式。
- **固实包解压只能按 folder 并行**：一条一个大包时退化成串行，这是格式决定的。
- **`OSC 52` 剪贴板不做**：有安全含义（远端能把内容塞进你剪贴板），不是"没时间"。
- **鼠标上报不做**：手机上没鼠标。
