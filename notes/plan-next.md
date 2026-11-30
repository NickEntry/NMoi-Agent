# 下一轮计划：终端界面（已做完）+ 合并导入重做 + 从 Kelivo 导入

> 2026-11-30 写，当天 A 就做完了（D478，CI run 46415424985）。
>
> 上一轮做完了 7z 读取器、备份导入、作者注释/示例消息、出口宏、设置重排、
> 页面转圈修复、PTY 底座（D470–D477）；这一轮做完了终端界面（D478）。
>
> 剩下两件事，按依赖排：**B 合并导入重做**（外部导入要复用它）→ **C 从 Kelivo 导入**。
>
> A 的成果与验收见本文 §A（已完成）与 `notes/verification-sheet.md` V219。

---

## 0. 先读这个：一条法律约束

**Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。**
`notes/PLAN.md` 第 208 行早就写了：「只参考 UI/交互设计，**不复制代码**；
若将来要抄代码，整个项目必须转 AGPL」。

所以 C 那一件事**只能按文件格式实现**：格式是事实（不受版权保护），
代码不是。具体做法：

- 拿一份**真的 Kelivo 备份文件**，用 `sqlite3` 看它的表结构、字段名、取值范围；
- 用我们自己写的 SQL 与解析去读，**不参考它的 Dart 代码**；
- 格式认不出就报错并点名，不猜。

这一条写在最前面，因为它决定了 C 的每一步怎么走。

---

## A. 终端界面：VT 解析器 + Canvas 网格 —— **已完成（D478）**

> 交付：`VtScreen` / `VtParser` / `VtTerminal` / `TerminalView` / `TerminalInput` /
> `TerminalCanvas` / `PtyBridge` 七个新文件，`TerminalScreen` 与 `TerminalSessions`
> 重写，`ShellSession.kt` / `ShellRules.kt` / `ShellRulesTest.kt` 删除。
> 本机 JUnit 58 条绿、kotlinc 零新 error、CI 七 job 全绿。
> 真机判据在 `notes/verification-sheet.md` **V219**（14 条），**尚未走**。
>
> 下面保留原始计划，作为"当时为什么这么分工"的记录。

### A.0 现状（写计划时的）

`crates/core/src/pty.rs`（D477）已经有：`forkpty` 起真 shell、读线程收字节、
`write` / `resize` / `close`。C ABI 与 JNI 六个动词（89 → 95 个符号）都在。
单测 8 条全过，包括 `read_waits_for_input_then_echoes_it`——就是用户截图里那条。

**还没做的是界面侧**：字节流现在没有任何人解释，也没有任何人画。

### A.1 为什么需要 VT 解析器

PTY 那头吐的是**终端控制序列**，不是文本：

```
\x1b[2J          清屏
\x1b[H           光标回左上
\x1b[38;5;196m   前景色 = 256 色表的 196
\x1b[1;31m       粗体 + 红
\x1b[4h          插入模式
\x1b[?25l        隐藏光标（vim 全屏时要）
```

不解释就是一堆乱码。解释了才能得到「第 3 行第 5 列是 'a'，前景 196，粗体」这样的网格。

### A.2 分工

- **解析在 Kotlin**（`ui/Terminal/VtParser.kt`）：它属于"画面"，而画面要跟着窗口大小重排、
  要能滚回历史、要能选中复制——那些都是视图的事。放在 core 里，等于让 Rust 知道字号。
- **画在 Canvas**（`ui/Terminal/TerminalCanvas.kt`）：一格一格画，不用 TextView。
  TextView 画不了「背景色铺满整行到右边界」这种效果，也画不了光标块。

### A.3 要支持的序列（第一版）

| 类别 | 序列 | 说明 |
|---|---|---|
| 光标移动 | `A B C D E F G H f d` | 上下左右、行首列首、绝对定位 |
| 擦除 | `J K`（0/1/2） | 清屏、清行 |
| 属性 | `m`（SGR） | 0 重置、1 粗体、2 淡、3 斜、4 下划线、7 反显、22–29 关闭、30–37/40–47 基本色、90–97/100–107 亮色、38/48 扩展色（`5;n` 256 色、`2;r;g;b` 真彩） |
| 保存/恢复 | `s u`、`ESC 7` `ESC 8` | 光标位置 |
| 滚动区 | `r` | `vim` / `less` 靠它 |
| 插入/删除 | `@ P L M` | 字符与行 |
| 制表 | `I Z`、`\t` | 制表位 |
| 模式 | `?25 h/l`（光标显隐）、`?1049 h/l`（备用屏）、`?7 h/l`（自动换行）、`?1 h/l`（应用光标键） | **`?1049` 必须有**：`vim`/`less` 用它切到备用屏，不认的话退出 `vim` 之后满屏都是它的残留 |
| 字符集 | `( ) B 0` | 只认 `B`（ASCII）与 `0`（制表线），其余忽略 |

**不做的**（第一版，写清理由）：

- 鼠标上报（`?1000` 等）——手机上没鼠标，触摸选词我们自己实现；
- 六线框 / DEC 绘图字符集——`opencode` 这类用 Unicode 制表符，不走这个；
- `OSC 52` 剪贴板——有安全含义（远端能把内容塞进你剪贴板），先不做。

### A.4 网格与性能

```kotlin
class Cell(var ch: String, var fg: Int, var bg: Int, var flags: Int)
class Screen(cols: Int, rows: Int) {
    val cells: Array<Cell>       // rows * cols
    var cursorRow / cursorCol
    var scrollTop / scrollBottom
    val history: ArrayDeque<Row> // 滚出屏幕的行
}
```

- **一格一个 `Cell`，`ch` 用 `String`** 不用 `Char`：emoji 与 CJK 宽字符要占两格，
  而 `Char` 装不下代理对。宽字符在第二格写一个「续格」标记。
- **脏行标记**：一次解析可能只改三行。画的时候只重画脏行，否则 60 fps 全屏重画会烫手。
- **`history` 上限 2000 行**：再多就是吃内存，而终端里翻两千行基本够用。

### A.5 输入

现有 `TerminalKeys.kt` 那一套（ESC/TAB/CTRL/ALT…）保留，但语义要改：

- **不再有 `submit()`**。`Enter` 就是往 PTY 写 `\r`，没有"提交一条命令"这回事。
- 输入法：`TextField` 的内容变化 → 逐字符写进 PTY；`Enter` → `\r`；退格 → `\x7f`。
  用 `BasicTextField` 隐在画布下面（1dp 高），靠它拿 IME 与候选词。
- **组合输入（拼音）不能边打边写**：候选阶段写的字节会把 shell 弄乱。
  判据是 `composition` 非空时**不写**，`commit` 时才写。
- 方向键按当前模式发 `ESC[A` 或 `OA`（应用光标键模式）。

### A.6 尺寸

`resize` 要在两个地方调：首次布局、旋转/分屏/键盘弹起。用 `BoxWithConstraints`
拿到像素尺寸，按 `fontWidth × fontHeight` 算出行列，**再去抖**（连续两次一样才发），
否则一次布局会打出十几个 `SIGWINCH`。

### A.7 验收

- `vim` 能开、能编辑、`:q` 退出后**屏幕恢复原样**（`?1049` 对了才做得到）
- `top` / `htop` 能画
- `python3 -c "print('\x1b[31m红\x1b[0m')"` 颜色对
- `read x` + 输入 → 回显（用户报的那条，现在底层已通，这一步验界面）
- `ls --color=always` 颜色对、换行不错位
- 旋转屏幕之后 `stty size` 跟着变

---

## B. 合并导入重做：先造合并结果，校验过了才覆盖 —— **已完成（D479）**

> 交付：`crates/storage/src/merge.rs`（含 4 条单测）、`nmoi_storage_merge_json`、
> `NativeBridge.storageMergeJson`、`BackupImport.restore` 改成三步走、
> 确认卡与结果话术按方式分开写。CI run 46427237118 七 job 全绿。
> 真机判据在 `notes/verification-sheet.md` **V220**（7 条），**尚未走**。
>
> 下面保留原始计划。

### B.0 用户的要求

> 「对于我们这个应用的合并导入应该优化一下过程，比如先创建合并数据，
> 再用合并数据校验，校验通过则进行覆盖」

### B.1 现在是怎么做的（`BackupImport.restore`）

逐条 `file.copyTo(target)` 直接写进 `filesDir`；库落成 `nmoi.db.restore-pending`
等冷启动换。**问题**：

1. 写了一半失败 → 盘上是"一半新一半旧"，而用户看到的是"导入失败"，
   他不知道哪些已经变了；
2. 没有校验。包里的库可能是坏的，要到下次启动开库时才炸——那时已经换上了；
3. 覆盖模式先清空再写，清空之后写失败 = 数据没了。

### B.2 新流程

```
1. 解包到 cache 的 staging（已有）
2. 造一份「合并结果」到 cache 的 merged/
   ├─ 文件类：先 copy 现有的 filesDir 到 merged/，再把备份里的覆盖上去
   │          （只 copy 这次要动的那几项，别整盘拷）
   └─ 数据库：用 SQLite ATTACH 把备份库挂上来，在一个事务里 merge 进 merged/nmoi.db
3. 校验 merged/
   ├─ 库：integrity_check + foreign_key_check + 我们自己那五块校验（D451）
   ├─ 文件：每个备份条目都在、大小对得上
   └─ 引用：库里引用的附件路径在 merged/ 里都能找到
4. 校验通过 → 原子换上（逐项 rename；库走 restore-pending）
   校验失败 → 一个字节都不动，报出哪一条不过
```

**关键判据**：第 3 步不过就**什么都不换**。现在的实现里第 3 步不存在，
所以"导入失败"可能已经把一半文件写进去了。

### B.3 数据库怎么 merge

SQLite 的 `ATTACH` 是这件事的正解：

```sql
ATTACH '<staging>/nmoi.db' AS src;
BEGIN;
-- 会话：id 撞了就换新 id（并记下映射）
INSERT INTO conversations SELECT ... FROM src.conversations WHERE id NOT IN (SELECT id FROM main.conversations);
-- 消息、版本、附件同理，但它们的 conv_id 要用**映射后**的
COMMIT;
DETACH src;
```

三条要定：

- **id 撞了怎么办**：合并语义下，同一个 id 就是"同一个会话"。有两种选择：
  (a) 跳过（备份里那份不要）；(b) 换新 id 当新会话导入。
  **倾向 (a)**，但要在确认卡上写明"有 N 个会话因为 id 相同被跳过"。
  理由：合并是"把没有的补上"，不是"覆盖已有的"——覆盖有「完全覆盖」那一档。
- **消息的顺序**：`seq` 在同会话内唯一。新导入的会话是整体新的，`seq` 直接用备份里的；
  若 (b) 换了 id，也整体是新的，不冲突。
- **settings 表**：整份文档覆盖还是合并？**倾向不碰**（设置是"这台设备怎么用"，
  不该被别人的备份改掉）。要写进确认卡。

### B.4 覆盖模式也走同一条路

覆盖 = 合并结果的**起点是空的**（不 copy 现有文件），其余完全一样。
这样两条路只有"起点"不同，校验与换上只有一份实现。

### B.5 临时目录的清理（这一块现在有洞）

> 这一节的 1、2、3 三条**还没做**（D479 只做了合并本身）。3（PTY 孤儿）
> 已经顺手在 D478 里做了：子进程 `prctl(PR_SET_PDEATHSIG)`。

| 位置 | 现在 | 要做 |
|---|---|---|
| `cache/nmoi-backup-stage-*` | `finally` 里删 | ✅ 已有 |
| `cache/nmoi-restore-*` | `finally` 里删 | ✅ 已有 |
| `cache/nmoi-backup-*.7z` | 导出后删 | ✅ 已有 |
| `cache/nmoi-import-*.7z` | **只在成功/失败分支删**，页面被杀就留着 | ❌ 启动时扫一遍 |
| `filesDir/nmoi.db.restore-pending` | 冷启动换 | ⚠️ 换失败会一直留着（有意的），但没有出口 |
| `filesDir/nmoi.db.restore-previous` | 闸放行后删 | ⚠️ 同上 |
| `filesDir/*.tmp`（原子写残骸） | 写前删 | ✅ 已有 |
| PTY 子进程 | 进程内关 | ❌ **App 被杀时子进程会变孤儿** |

**要做**：

1. **启动清扫**：`MainActivity.onCreate` 里扫 `cacheDir`，删掉所有 `nmoi-*` 前缀的
   目录与文件（那是我们自己的中间产物，从来不是数据）。判据是前缀，不是时间——
   时间判据会在"刚导入到一半 App 被杀、马上重开"时删掉正在用的那份。
2. **restore-pending 的出口**：设置 →「备份&恢复」页上如果发现 pending 存在超过
   一次启动，给一句"有一份导入没换进去" + 一个"放弃它"的动作。
3. **PTY 孤儿**：`forkpty` 出来的 shell 在 App 被杀后不会自己走。
   两个办法：(a) 子进程里 `prctl(PR_SET_PDEATHSIG, SIGKILL)`；
   (b) 起来时把父 pid 传进环境变量，shell 自己定时检查。
   **选 (a)**，`prctl` 是 Linux 的，Android 有。

### B.6 验收

- 造一个"库是坏的"备份包 → 导入 → **一个字节都不动**，报出哪一条不过
- 造一个"写了一半"的场景（在 copy 中途抛异常）→ 现有文件不受影响
- 导入后立刻 `integrity_check`，通过
- 杀进程重启 → cache 里没有 `nmoi-*` 残留

---

## C. 从 Kelivo 导入 —— **已完成（D480）**

> 交付：`crates/storage/src/kelivo.rs`（探测 + 转换，含 4 条单测）、
> 两个 FFI/JNI 动词、`OtherAppImportScreen.kt`（确认卡 + 落盘）。
> CI run 46454641573 七 job 全绿。真机判据 V221（8 条），**要用户给一份真备份**。
>
> 下面保留原始计划。

### C.1 入口

设置 →「备份&恢复」→ 下面加一个 **「从其他应用导入」**（二级页）→
里面第一项 **「从 Kelivo 导入」**。

以后同一页可以加 Chatbox / RikkaHub，所以做成列表而不是一颗按钮。

### C.2 Kelivo 备份是什么

（来自它的文档，**不是**读它的代码）

- 一个 zip。里面有两种形态：
  - **SQLite 快照**（SQL v1 / v3 / v5，含 1.3.2）——较新的版本
  - **Hive**（v1.1.x，`chats.json`）——老版本
- 还带图片与文件（"images and files are carried over as they are"）
- 有 `deleted.json`（墓碑：只有 id + 时间，没有内容）

**第一版只做 SQLite 快照那一支**，Hive 那一支报"这份备份太老，请先在 Kelivo 里
升到新版再导一次"——那句话是**可执行**的，而"不支持"不是。

### C.3 步骤

```
1. 打开 zip，判断形态（有 *.db 就是 SQLite；有 chats.json 就是 Hive）
2. 解出 db 与 images/ 到 cache 的 staging
3. 读它的表结构与数据（sqlite3 现读，不假设字段名）
4. 转换：
   a. 每张表 → 我们对应的表
   b. id 重分配：它的 id 是它自己的（可能是 int 自增，可能是字符串），
      我们的是 UUID。**必须重分配**，否则两个应用的 id 空间撞车。
      映射表留在内存里，用于把外键跟着改。
   c. 剔除我们不支持的字段（它有的、我们没有的）→ 进「丢了什么」报告
   d. 我们不支持的概念（群聊、主动消息这类它 fork 才有的）→ 报告里点名
5. 用我们自己的校验（D451 那五块）验一遍转换结果
6. 走 B 的合并流程落盘
```

### C.4 id 重分配

**必须做**，理由三条：

1. 它的 id 空间是它自己的。同一个 `conv_id = 3` 在我们库里可能已经是一个完全不同的会话；
2. 我们的 `MessageId` 是 `(session, seq)` 结构（`ids.rs`），不是裸整数；
3. 合并导入要能识别"这一条是不是已经导过"——用我们自己的 id 才判得清。

映射在内存里做，**不落盘**：那是一次性转换的中间产物，存下来只会变成一份会过期的东西。

### C.5 要写清的「丢了什么」

用户要能看见：

- 哪些字段没带过来（字段名 + 条数）
- 哪些概念不支持（群聊 / 主动消息 / 定时任务…）
- 哪些东西带过来了但**不会生效**（比如它的某个开关我们没有对应项）

这一条照 D456 的老规矩：**不因为不生效就丢**——存进 `ext`，导出时带得回去。

### C.6 验收

- 拿一份真的 Kelivo 备份（用户提供）→ 导入 → 会话数、消息数、时间戳、附件都对
- 同一个包导两次 → 第二次全部跳过（id 已存在），报"0 新增"
- 包里有一张图 → 导完在界面上看得见
- 墓碑（`deleted.json`）里的会话 → 不导入，报告里说"跳过 N 个已删除的"

---

## D. 顺序与依赖

```
A 终端界面        ← 已完成（D478）
B 合并导入重做    ← 已完成（D479）
C 从 Kelivo 导入  ← 已完成（D480）
```

三件事都做完了。下一步看用户走 V219 / V220 / V221 的反馈；
没有反馈时最划算的几刀见 §E 与 `notes/decisions.md` 的 D479 §B.5。

---

## E. 这一轮没做的（写下来免得忘）

- 容器终端（`EnvirShell`）：还卡在"`envirJson` 要抽出来共用"。`ShellTarget.container`
  已经是 `available = false` + 原因，接上之后只换那一个 data class。
- 宿主 shell（`HostShell`）：bionic 链 glibc 的死结。**这一档已经删了**——
  它连"拨了有反应"都做不到，留着只是让菜单多一行灰的。
- PTY 的滚动回看：**已经做了**（↑↓ 两颗系统键 + 「回到最新」）。
  没做的是"手指直接拖画布往上翻"——画布上现在只有 tap 与 longPress。
- `OSC 52` 剪贴板、鼠标上报：见 A.3 的"不做"。剪贴板那一条有安全含义
  （远端能把内容塞进你剪贴板），不是"没时间做"。
- `CSI ? 1000` 之后的 `SGR 鼠标`、`bracketed paste`（`?2004`）：
  后者值得做——不做的话往 `vim` 里粘一段多行文本会被自动缩进打乱。
