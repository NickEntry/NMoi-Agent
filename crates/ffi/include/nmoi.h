/*
 * NMoi-Agent C ABI（stage F1）
 * ===========================
 *
 * 这个头文件是**契约**，不是"当前实现的快照"：`docs/PLAN.md` §3.11 与
 * `docs/decisions.md` D53–D57 规定了下面每一条规矩的来历。
 *
 * 三种调用形状
 * ------------
 *   1. 数据 / 句柄：`char *nmoi_xxx_json(...)`
 *      - **永不返回 NULL**。失败也是 JSON：`{"ok":false,"error":{"kind":"…","message":"…"}}`
 *      - `ok` 永远是第一个键，所以可以只检查前缀 `{"ok":true`
 *      - 返回值必须用 `nmoi_string_free()` 归还；不还只是泄漏，不会崩
 *   2. 标量：`int32_t` / `uint32_t`，负数表示 ABI 级问题（见 FfiStatus）
 *   3. 输入字符串：`const char *`，UTF-8、NUL 结尾；**只读**，调用期间必须有效
 *
 * 句柄
 * ----
 * 句柄是整数 id（`uint64_t`），不是指针。**id 永不复用**：关掉之后再用同一个 id
 * 只会得到 `{"ok":false,"error":{"kind":"invalid_handle"}}`，不会崩进程。
 * 关闭是幂等的，清理路径可以放心重复调用。
 *
 * 线程
 * ----
 * 所有函数都是**同步阻塞**的。锁分两层（D568 / 审查 R-08）：
 *
 * - **表锁**只护"查表"那一下（`BTreeMap<u64, Handle>`），拿到 `Arc<Handle>` 就放掉；
 * - **句柄锁**护"使用"那一段，**每个句柄一把**。
 *
 * 所以：**不同句柄可以并发**（两个 storage 句柄同时读各自的库），
 * **同一句柄串行**（同一个库不会被两个线程同时动）。锁顺序固定"表锁 → 句柄锁"。
 *
 * 以前这里写的是"内部只有一把全局锁、所有调用串行"——那是 D568 之前的实现。
 * 绑定层若按旧契约排锁（比如自己再加一把大锁，或者假定跨句柄也串行），
 * 会白等，而且看不出为什么。
 *
 * 不要在 UI 主线程调用 storage / workspace（会锁库、会读盘）。
 * FFI 自己不建线程、不回调。
 *
 * panic
 * -----
 * 边界内 panic 不会穿出来：JSON 函数变成 `{"kind":"panic"}`，标量函数返回 -3。
 */

#ifndef NMOI_H
#define NMOI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ---- 版本与自检 ---------------------------------------------------------- */

/* ABI 版本。加函数不递增；改参数含义 / 返回语义必须递增。加载后先比对这个值。 */
uint32_t nmoi_abi_version(void);

/* 产品名写入调用方缓冲区。成功返回写入字节数（不含 NUL）；缓冲区不足返回所需长度（含 NUL）。 */
int32_t nmoi_product_name(char *buf, size_t len);

/* 版本串，语义同 nmoi_product_name。 */
int32_t nmoi_version(char *buf, size_t len);

/* 纯函数自检（不碰盘不碰网）。返回 0 表示绑定与 ABI 对齐。 */
int32_t nmoi_selftest(void);

/* 故意 panic 的探针：返回 -3（FfiStatus::Panic）才说明 catch_unwind 真的在工作。 */
int32_t nmoi_panic_probe(void);

/* 归还 nmoi_*_json 的返回值。传 NULL 是合法的空操作。 */
void nmoi_string_free(char *text);

/* 这一层给了什么：abi_version / schema_version / features / tools / https 支持情况。 */
char *nmoi_capabilities_json(void);

/* ---- 存储 ---------------------------------------------------------------- */

/*
 * 打开（必要时新建并迁移）库。
 * 返回 `state` 三种之一：
 *   "ready"   给了句柄
 *   "blocked" L3 语义损坏，**不给句柄**，带 issues / report；恢复方式由用户选，不自动修
 *   失败       {"ok":false,"error":…}
 */
char *nmoi_storage_open_json(const char *path);

/* 关句柄（幂等）。返回 {"ok":true,"closed":true|false} */
char *nmoi_storage_close_json(uint64_t handle);

/* 重新体检：integrity_ok / schema_version / semantic / quarantine_entries … */
char *nmoi_storage_health_json(uint64_t handle);

/* 启动收口：只报告，不猜。pending_turns / open_units / incomplete_messages。 */
char *nmoi_storage_reconcile_json(uint64_t handle);

/*
 * 新建会话，返回 {"ok":true,"session":"<uuid>","assistant":"<id>"}。
 *
 * `assistant`（D174）**必填**：会话归哪个助手由它决定，没有"默认那个"这种隐式回退——
 * 界面上看到的是哪个助手，建出来的就该归哪个。空串按 bad_argument 拒绝。
 */
char *nmoi_storage_create_conversation_json(uint64_t handle,
                                            const char *title,
                                            const char *assistant);

/*
 * 记下"这个会话现在用哪个模型"（D101）。返回 {"ok":true,"session":"…","model":"…"}。
 *
 * 为什么单独一条：用户常常先建会话、再挑模型。空串会被当成 bad_argument 拒绝——
 * NULL/不调 才代表"还不知道"，空串是调用方写错了。
 * `nmoi_context_breakdown_json` 靠这个值选词表：没设过就只能给 L0 的粗估。
 */
char *nmoi_storage_set_conversation_model_json(uint64_t handle,
                                              const char *session,
                                              const char *model);

/*
 * 追加一条纯文本消息（user / assistant / system）。不经过模型。
 *
 * UI 的"发送按钮长按 → 仅保存为助手消息 / 仅保存为用户消息"就是它：
 * 同一个 text、不同 role，存成最新一条消息但不发给模型。
 * 存成 assistant 会让历史变成"以助手结尾"——那是用户要的语义，别在 UI 层"顺手修正"。
 */
char *nmoi_storage_append_text_json(uint64_t handle,
                                    const char *session,
                                    const char *role,
                                    const char *text,
                                    int64_t now_ms);

/* 读会话的原子单元。limit > 0 只取最后 N 个，<= 0 全给。 */
char *nmoi_storage_load_units_json(uint64_t handle, const char *session, int64_t limit);

/*
 * 会话列表（UI 第一屏）。排序 updated_at DESC, id DESC——第二键保证同一毫秒建的两个
 * 会话也有确定顺序，不然列表会自己乱跳。
 *
 * 分页给 has_more，**不给总数**：UI 只需要知道"还能不能往下翻"。
 * limit <= 0 用默认 50，硬上限 200；offset < 0 当 0。
 *
 * `assistant`（D174）：给了就只看那个助手的会话；**传 NULL = 不过滤**（导出/核对用）。
 * 列表页永远传具体值——传 NULL 拿到全部，是维护口子，不是给界面用的。
 *
 * 每条的 last_text 是最后一条消息的预览，**截断到 200 字符**；
 * last_text_truncated 说明它不完整——别把半句话当全文显示。
 */
char *nmoi_storage_list_conversations_json(uint64_t handle,
                                          int64_t limit,
                                          int64_t offset,
                                          const char *assistant);

/*
 * 把会话移到另一个助手（D174）：**改归属，不复制**。
 *
 * 复制会立刻出现两份"同一个会话"，之后改哪一份都说不清哪份才算数。
 * 不动 updated_at：挪个文件夹不该让它跳到列表最前。
 * 返回 {"ok":true,"session":"…","assistant":"…"}。
 */
char *nmoi_storage_move_conversation_json(uint64_t handle,
                                          const char *session,
                                          const char *assistant);

/* 某个助手底下有几个会话（D174）：删助手之前那道闸靠它。返回 {"assistant","count"}。 */
/**
 * 提示词清单（D514）。
 *
 * 出参 `{"slots":[{"id","label","body","variables":[…]}],"planned":[…]}`
 * —— `slots` 是真的存在、改了会生效的那些；`planned` 是界面上列着但代码里还没有的。
 * 编辑页的默认正文也从这儿取：那段字只能有一份。
 */
char *nmoi_prompts_json(void);

/**
 * 从某条消息分叉（D512）：把这条消息（含）之前的单元复制到一条新会话。
 *
 * 入参 `{"session":"…","message":"<消息 id>","title":"可选"}`；出参
 * `{"session":"<新会话 id>","title":"…","copied":N}`。切点按单元算（一个单元是一轮）。
 */
char *nmoi_storage_branch_json(uint64_t handle, const char *spec);

/**
 * 会话搜索（D510）：在当前版本的正文里找。
 *
 * 入参 `{"query":"…","limit":50}`（缺省 50，最多 200）；出参
 * `{"query","count","hits":[{"session","title","message","seq","role","snippet","at"}]}`。
 * 空 `query` 回 `count=0`——不是"全部"。
 */
char *nmoi_storage_search_json(uint64_t handle, const char *spec);

char *nmoi_storage_count_conversations_of_json(uint64_t handle, const char *assistant);

/*
 * 上下文窗口面板的八行用量（P6.4）。行数与顺序固定，0 行也给。
 *
 * 库只能算它自己存了什么（历史、工具调用与结果）。系统提示词 / 技能 / 世界书 /
 * 工作区 / 草稿是编排层拼进去的，库看不见——所以 extra 由调用方给：
 *
 *   {"system_prompt":1200,"skills":3400,"world_book":0,"workspace":500,"draft":0,
 *    "tool_definitions":[{"name":"read_file","tokens":90},
 *                        {"name":"mcp__fs__read","tokens":120}]}
 *
 * extra 传 NULL 或 "" 表示"只算库里的"。**不许**在 extra 里给 history /
 * builtin_tools / mcp_tools：那是库算的，两边都算会变成双份，所以直接报错。
 *
 * tokens 是 estimate_tokens 的估算，不是端点的真实 tokenizer，`estimated:true`
 * 就是这个意思——面板上那个数不该被当成账单。
 */
char *nmoi_context_breakdown_json(uint64_t handle, const char *session, const char *extra);

/* 备份到 dest：.tmp → 验证 → 发布。返回 {"verified":true,...} 才算成。 */
char *nmoi_storage_backup_json(uint64_t handle, const char *dest);

/* 一致快照（D596）：{"src","dest"} → {"path","verified","problems","digest","bytes"}。
   只读打开 src，含 WAL 里已提交的页；dest 走 .tmp → 校验 → rename。 */
char *nmoi_storage_snapshot_json(const char *spec);

/* 只读诊断一个库文件（不动主文件）。 */
char *nmoi_storage_diagnose_json(const char *path);

/* ---- 设置 ---------------------------------------------------------------- */

/*
 * 设置是"按 (scope, key) 取的文档"（D86）。五个动词，四类文档共用：
 *
 *   scope = model_overrides | assistant | conversation | roles
 *   key   = provider/model | 助手 id | 会话 id | "global"
 *
 * 写进去的 doc 必须是 JSON 对象。不是对象就被挡在写入口——让它写进去，
 * 就等于把"读不出来的数据"交给用户自己承担。
 *
 * get 有三种结局，**都写在 JSON 里**：
 *   {"ok":true,"state":"ready","doc":{…}}
 *   {"ok":true,"state":"missing"}
 *   {"ok":true,"state":"reset","reason":"…"}      ← 不是错误：数据在那儿但没法用，
 *                                                    已按默认处理并记了一笔（D79）
 *
 * list 里读不出来的条目给 "readable":false 且**不带 doc 字段**（给 null 会让人
 * 以为"有个空文档"）。list 不记修复记录：它会被反复刷，会把真正的那条淹掉。
 */
char *nmoi_settings_put_json(uint64_t handle, const char *scope, const char *key,
                             const char *doc, int64_t now_ms);
char *nmoi_settings_get_json(uint64_t handle, const char *scope, const char *key,
                             int64_t now_ms);
char *nmoi_settings_list_json(uint64_t handle, const char *scope, int64_t limit);
char *nmoi_settings_delete_json(uint64_t handle, const char *scope, const char *key);

/* ---- 预设（0.14t / D178） ------------------------------------------------- */

/* 列表 + 四态。`assets` 是平台侧从 APK 的 assets/presets/ 读出来拼好的 JSON：
 *   {"presets":[{"id","version","title","summary","applies_to":[…],
 *                "entries":[{"id","title","content"}]}]}
 * 用户改过的那一份由核心自己从 settings(scope="preset") 读。
 * 出参：{"items":[…],"summary":{…},"summary_line":"…","total":n} */
char *nmoi_presets_json(uint64_t handle, const char *assets);

/* 这一轮会注入哪几条（`declared` 是工具名数组的 JSON 文本）。
 * 出参：{"text":"…","chars":n,"injected":[{"preset","entry","version"}]} */
char *nmoi_presets_inject_json(uint64_t handle, const char *assets, const char *declared);

/* 设置被重置的记录。digest 是原值哈希的前 16 位，不是原值（可能夹着密钥）。 */
char *nmoi_settings_repairs_json(uint64_t handle, int64_t limit);
char *nmoi_settings_trim_repairs_json(uint64_t handle, int64_t keep);

/* ---- 工作区 -------------------------------------------------------------- */

/*
 * 绑定一个已存在的目录。这一层**不过能力门控**：那是模型（工具层）的开关，
 * 用户自己读写文件不该被自己锁住。
 */
char *nmoi_workspace_open_json(const char *root);

/* 关句柄（幂等）。 */
char *nmoi_workspace_close_json(uint64_t handle);

/* 读文件。start_line 1-based（0 = 默认 1）；max_lines 0 = 默认上限；force_full != 0 关掉截断。 */
char *nmoi_workspace_read_json(uint64_t handle,
                               const char *path,
                               uint64_t start_line,
                               uint64_t max_lines,
                               int32_t force_full);

/* 整篇写入（覆盖），父目录会被创建。 */
char *nmoi_workspace_write_json(uint64_t handle, const char *path, const char *content);

/* 精确串替换。找不到 / 匹配不唯一都失败且不动文件；replace_all != 0 全换。 */
char *nmoi_workspace_edit_json(uint64_t handle,
                               const char *path,
                               const char *old_text,
                               const char *new_text,
                               int32_t replace_all);

/* 列目录。depth / max_entries 传 0 用默认。 */
char *nmoi_workspace_list_json(uint64_t handle,
                               const char *path,
                               uint64_t depth,
                               uint64_t max_entries,
                               int32_t include_hidden);

/* 单路径元信息。 */
char *nmoi_workspace_stat_json(uint64_t handle, const char *path);

/* 建目录（父目录一起建）。已存在时回错误 `workspace`，不是静默成功。 */
char *nmoi_workspace_mkdir_json(uint64_t handle, const char *path);

/* 改名 / 移动。目标已存在时拒绝（不覆盖——覆盖掉的那一份找不回来）。 */
char *nmoi_workspace_rename_json(uint64_t handle, const char *path, const char *to);

/* 删一个文件或一整棵目录。不跟随符号链接。回 {path, is_dir, removed}。 */
char *nmoi_workspace_delete_json(uint64_t handle, const char *path);

/* 终端里跑一条命令（D395）：用户自己敲的，**不过能力门控**。
 * 入参 {"root":"<工作区绝对路径>","command":"…","timeout_ms":600000}；
 * timeout_ms 传 0 用默认（10 分钟），要一直跑就写字符串 "inf"。
 * 出参与 System-Shell 的工具结果同形。 */
char *nmoi_terminal_run_json(const char *config);

/* ---- 工具 ---------------------------------------------------------------- */

/* 全部工具名（不看策略）。 */
char *nmoi_tool_names_json(void);

/**
 * 用户点「朗读」那一下（D503）：把一段文字合成为音频文件。
 *
 * 入参 `{"text","voice":{"tts":{…}},"dir":"…/sessions/<id>/audio"}`，`voice` 的形状
 * 与 `nmoi_turn_run_json` 的 `voice` 是同一份。
 * 出参 `{"path","bytes","duration_ms","voice","model","cached"}`；
 * 同一段文字 + 同一个音色落同一个文件名，第二次不再发请求。
 */
char *nmoi_speak_json(const char *config);

/**
 * MCP：连一次，把 `tools/list` 的结果交回来（D505）。
 *
 * 入参见 `crates/ffi/src/mcp.rs` 的模块文档：`id` / `transport` / `url` / `headers` /
 * `command` / `args` / `cwd` / `env` / `shell` / `envir` / `workspace`。
 * 出参 `{"server","protocol","name","ms","tools":[{"name","description","input_schema"}]}`。
 * 失败时 `error.kind` 是 `bad_argument` / `mcp_connect` / `mcp_protocol` / `mcp_offline`。
 */
char *nmoi_mcp_probe_json(const char *spec);

/**
 * MCP：连一次，调一个工具。
 *
 * 入参在上面那份之外多 `tool` 与 `arguments`（对象）。出参
 * `{"server","tool","text","bytes","ms"}`；对面说这次调用失败时 `error.kind` 是 `mcp_server`。
 */
char *nmoi_mcp_call_json(const char *spec);

/* 按策略裁过的声明表——发给模型的就是这一份。workspace_handle = 0 表示没绑工作区。 */
char *nmoi_tool_specs_json(uint64_t workspace_handle, int32_t read_only);

/*
 * 直接调一个工具。`arguments` 是工具自己的 JSON 对象字符串。
 * 返回体里 `status` 是 "ok" / "denied" / "failed"——**失败也是结果**，
 * 所以这几种都是 ok:true；`error` 只留给 ABI 级问题。
 */
char *nmoi_tool_invoke_json(uint64_t workspace_handle, const char *name, const char *arguments);

/* ---- 跑一轮（F2）-------------------------------------------------------- */

/*
 * 跑一轮会话：用户消息落库 → 模型（可能要调几轮工具）→ 工具对成对落库 →
 * 正文落库 → 算压缩判据。**同步阻塞**，调用方自己在工作线程上调。
 *
 * `config_json` 是一个 JSON 对象（形状见 docs/PLAN.md §3.11 的 F2 小节）：
 *
 *   {
 *     "storage": 1, "session": "018f…", "workspace": 2, "read_only_workspace": false,
 *     "provider": {"id": "local", "kind": "openai_compatible",
 *                  "base_url": "https://api.example.com/v1", "api_key": null},
 *     "model": "…", "user_text": "…", "now_ms": 1700000000000,
 *     "max_rounds": 12, "max_tokens": 16384, "temperature": null,
 *     "budget": {"window": 128000, "reserve_output": 8192}, "avg_per_turn": null
 *   }
 *
 * 出参里 `report.finished` / `report.cancelled` / `report.truncated` 三件事分开：
 * 前者 false 是"轮数用尽，模型还没收尾"，`cancelled` 是"用户点了停止"，
 * `truncated` 是"撞了绝对线，工具循环就地停了"（D90）。UI 该说的话不一样。
 *
 * 上下文越过绝对线时**这一轮不会发出去**，返回 `kind="compaction_required"`：
 * 先压缩再重试，重试不会产生重复的用户消息（判定在落库之前）。
 * `compression.action` 是这一处该做什么：proceed / proceed_then_compact /
 * compact_then_proceed / truncate_then_compact / compact_after_persist。
 *
 * 这条边界上**不注入系统提示词**（先自己 append_text(role="system") 落库）、
 * **不发思考档位**（等角色配置持久化）、**不回显 api_key**。
 *
 * 跑的时候 storage 句柄被取出去，期间对它的其他调用得到 kind="busy"（不会卡住）。
 */
char *nmoi_turn_run_json(const char *config_json);

/*
 * 取消正在跑的那一轮。**只对正在跑的轮次生效**：没在跑就是空操作
 * `{"cancelled":false,"running":false}`——不做"预存取消请求等下一轮"。
 *
 * 粒度是"轮次边界"：正在飞的那次往返不会被打断（最坏等一次往返），
 * 已经执行完的工具照常落库，这一轮标 cancelled + 那条消息带 incomplete。
 */
char *nmoi_turn_cancel_json(const char *session);

/* ---- 视觉覆盖（P3.3）----------------------------------------------------- */

/*
 * 两套默认提示词：图像一份、视频一份（D63）。两份内容不同，别把视频那份接到图片上。
 * 出参：{"image":{"prompt","chars","media","note"},"video":{…},"identical":false}
 */
char *nmoi_vision_defaults_json(void);

/* ---- 图标（D105）--------------------------------------------------------- */

/*
 * 打开一个图标包根目录：<root>/original/ 与 <root>/imported/<pack_id>/。
 * 出参：{"handle":n,"root":"…","packs":[…]}
 *
 * 这一层**不碰 settings 表**："当前用哪个包""用户规则"属于设置，存在 settings 里。
 * 句柄表那把锁只护查表、不护使用（D568 之后句柄锁是分开的），但"图标句柄里再嵌
 * 存储句柄"仍然要跨两层走，所以规则由调用方传进来——少一层嵌套少一处死锁面。
 */
char *nmoi_icons_open_json(const char *root);
char *nmoi_icons_close_json(uint64_t handle);           /* 幂等 */
char *nmoi_icons_list_json(uint64_t handle);            /* 原版永远在第一行 */

/* 导入一个包 zip。校验不过整包拒绝，磁盘上不留半个包。 */
char *nmoi_icons_import_json(uint64_t handle, const char *zip_path);

/* 导出到 dest（原版也能导出——"把当前图标带走"是正当需求）。 */
char *nmoi_icons_export_json(uint64_t handle, const char *pack_id, const char *dest);

/* 删除导入的包。**原版永远拒绝**（error kind = refused）：它是回滚的那一档。 */
char *nmoi_icons_delete_json(uint64_t handle, const char *pack_id);

/* 取某个包（不给就是原版）的预设规则，首次启动时用来给设置打种子。 */
char *nmoi_icons_rules_json(uint64_t handle, const char *pack_id);

/*
 * 解析"这个模型该用哪张图"。
 *   rules_json：规则数组，或 {"rules":[…]}；NULL/空串 = 没有规则
 *   subject   ：{"model":"anthropic/claude-opus-5","provider":{"kind":"openai",
 *                "host":"api.x.com","name":"我的端点"},"pack_id":"nmoi-original"}
 * 出参：{"pack_id","icon":{kind,key,file,tint,backing}|null,"via","matched_rule",
 *        "monogram":{letter,hue},"problems":[…]}
 *
 * via 说明是哪一级命中的：rule / provider_kind / model_prefix / monogram。
 * 没命中任何图标时 icon 为 null 但 monogram 永远有值——界面永远有话可说。
 */
char *nmoi_icons_resolve_json(uint64_t handle, const char *rules_json, const char *subject);

/* ---- 7z 打包（D425）------------------------------------------------------ */

/*
 * 把一组文件打成一个 7z（LZMA2、标准压缩等级 -mx5 的等价参数）。**不加密、不固实**。
 *
 *   spec：{"dest":"<包路径>","entries":[{"name":"<包内路径>","path":"<盘上路径>"}]}
 *
 * name 会做安全检查：绝对路径、`..`、控制字符一律拒绝（kind=sevenz）。整包**全成或全不成**：
 * 有一条打不开就失败，不会写出一个少了几条的包。写的时候先落 `<dest>.tmp`，
 * 成功才 rename——中途被杀不会破坏目标位置那份旧包。
 *
 * 出参：{dest, entries, bytes_in, bytes_out}
 */
char *nmoi_sevenz_write_json(const char *spec);

/* ---- 7z 解包（D470）------------------------------------------------------ */

/*
 * 只读清单：spec {"src":"<包路径>"} → {src, bytes, count, entries:[{name,is_dir,size}]}。
 *
 * 认得出我们写的包，也认得出 `7z` 命令行默认写的包（压缩头、固实、目录、空文件）。
 * 加密包与 BCJ / Delta 滤镜一律报错（kind=sevenz），**不猜**——猜错的表现是
 * "解出来一堆乱码"，比一句"不支持"糟得多。
 */
char *nmoi_sevenz_list_json(const char *spec);

/*
 * 读一条条目的文本：spec {"src":"<包路径>","entry":"backup.json"} → {name,text,bytes}。
 *
 * 包里没有那一条时 kind=missing（不是空串）：调用方据此判断"这不是本应用的备份包"。
 * 超过 1 MiB 的条目 kind=too_big——那是把库文件当文本读的形状。
 */
char *nmoi_sevenz_read_json(const char *spec);

/*
 * 整份解到目录：spec {"src":"<包路径>","dest":"<目录>"} → {dest,count,entries:[...]}。
 *
 * 条目名过与打包同一套安全检查（`..`、绝对路径、控制字符拒绝）。中途失败时
 * **已经解出来的留在盘上**：那一半是有用的，删掉等于让用户再等一遍。
 */
char *nmoi_sevenz_extract_json(const char *spec);

/* ---- 持久终端（D477）----------------------------------------------------- */

/*
 * 一扇真 PTY：`forkpty` 起 shell，主设备上的字节原样交给调用方。
 *
 * 与 `nmoi_terminal_run_json`（D395，一行命令跑一次）的分工：
 * 那一条给"跑个命令看看结果"，这一组给"要在里面待着"——`cd`、`read`、
 * `vim`、`opencode` 都是后者。两者不互相替代。
 *
 * 读是"给偏移、拿增量"：`since` 传上一次的 `next`，只回新到的那一段。
 * 偏移**必须**用返回值，不能自己加——缓冲超上限时起点会跳。
 * 字节一律 base64（终端里可能出现半个 UTF-8 字符与 `\x00`）。
 */

/* { "id": "t:1", "spec": { "cwd": …, "argv": […], "env": {…}, "cols": 40, "rows": 24 } } */
char *nmoi_pty_open_json(const char *spec);

/* { "id": …, "since": 0 } → { data, next, dropped, closed } */
char *nmoi_pty_read_json(const char *spec);

/* { "id": …, "data": "<base64>" } → { written }（可能小于全长，剩下的再送一次） */
char *nmoi_pty_write_json(const char *spec);

/* { "id": …, "cols": 40, "rows": 24 } */
char *nmoi_pty_resize_json(const char *spec);

/* { "id": … } → { closed }，幂等 */
char *nmoi_pty_close_json(const char *spec);

/* { "id": … } → { alive } */
char *nmoi_pty_alive_json(const char *spec);

/* ---- 文本 ---------------------------------------------------------------- */

/* 脱敏。命中记录只给 kind 与 matched_len，**不回显原文**。 */
char *nmoi_redact_json(const char *text);

/* 粗估 token（不联网），附带 chars / bytes。 */
char *nmoi_estimate_tokens_json(const char *text);

#ifdef __cplusplus
}
#endif

#endif /* NMOI_H */
