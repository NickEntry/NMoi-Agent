//! NMoi-Agent 存储层。
//!
//! 启动校验四层（设计文档 §4.4），由快到慢：
//!
//! ```text
//! L0 文件层：存在？可打开？大小合理？WAL/shm 残留？
//! L1 结构层：PRAGMA quick_check(1)，失败再跑 integrity_check
//! L2 模式层：schema_version 匹配？迁移完整？
//! L3 语义层：逐记录校验不变量 → 隔离 + 阻塞 + 询问
//! ```
//!
//! 损坏处置的铁律：绝不自动删除、在副本上诊断、恢复后重跑完整性 **和** 外键检查。

pub mod atomic;
pub mod backup;
pub mod blockedit;
pub mod calibrate;
pub mod heal;
pub mod import;
pub mod kelivo_import;
pub mod merge;
pub mod migrate;
pub mod parts;
pub mod recover;
pub mod repo;
pub mod schema;
pub mod settings;
pub mod sync;
pub mod turnreplace;
pub mod validate;
pub mod versions;

use std::collections::HashMap;
use std::fmt;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use rusqlite::{Connection, OpenFlags};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::migrate::{MigrateError, SCHEMA_VERSION};
use crate::repo::StorageError;
use crate::validate::SemanticReport;

/// 同步配置按**库路径**记（D624）：设置页拿一个句柄调 `set_sync_dir` / `set_sync_on`，
/// 而真正写消息的是 `Storage::attach` 开出来的另一条连接——不共享的话，
/// 同步页显示"开着"，实际写进去的 op 一条都没有。
type SyncEntry = (bool, Option<PathBuf>);
type SyncRegistry = Mutex<HashMap<PathBuf, SyncEntry>>;

fn sync_registry() -> &'static SyncRegistry {
    static REGISTRY: OnceLock<SyncRegistry> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 记下这条库的同步配置（关且没有目录时删掉这一项）。
pub(crate) fn remember_sync(path: &Path, on: bool, dir: Option<&Path>) {
    let mut map = sync_registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if on || dir.is_some() {
        map.insert(path.to_path_buf(), (on, dir.map(Path::to_path_buf)));
    } else {
        map.remove(path);
    }
}

/// 这条库现在开着同步没有、目录在哪。
fn sync_for(path: &Path) -> (bool, Option<PathBuf>) {
    let map = sync_registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    map.get(path).cloned().unwrap_or((false, None))
}

/// 打开后的存储句柄。
#[derive(Debug)]
pub struct Storage {
    pub(crate) conn: Connection,
    path: PathBuf,
    device: String,
    /// 同步日志写到哪个共享目录（D616）。`None` = 不写日志（这一版默认）。
    sync_dir: Option<PathBuf>,
    /// 同步开着没有（D615）。开着的时候，**不是自己写的会话**一律拒写（只读闸）。
    ///
    /// 关着（默认）就还是老行为：谁都能改——现有的一百多条单测都是"建会话的 device
    /// 写成一个字面量、库自己的 device_id 是 UUID"，闸一开就全红。
    sync_on: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct L0Report {
    pub path: String,
    pub file_exists: bool,
    pub size_bytes: u64,
    pub wal_present: bool,
    pub shm_present: bool,
    pub notes: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct HealthReport {
    pub path: String,
    pub l0: L0Report,
    pub integrity_ok: bool,
    pub integrity_messages: Vec<String>,
    pub integrity_elapsed_ms: u128,
    pub schema_version: i64,
    pub meta_version: Option<i64>,
    pub semantic: SemanticReport,
    pub quarantine_entries: usize,
    pub device_id: String,
}

#[derive(Debug, thiserror::Error)]
pub enum OpenError {
    #[error("存储不可用: {reason}")]
    Unavailable { reason: String },
    #[error("数据库结构损坏（{elapsed_ms}ms）：{details:?}")]
    Corrupt {
        details: Vec<String>,
        elapsed_ms: u128,
    },
    #[error("库 schema_version={found} 高于客户端支持的 {supported}")]
    SchemaTooNew { found: i64, supported: i64 },
    #[error(transparent)]
    Migration(#[from] MigrateError),
    /// 迁移前的副本没通过校验（D557）。**故意在迁移之前返回**：
    /// 带着一份不可信的副本去改结构，等于把唯一的退路也赌掉。
    #[error("迁移前的副本没通过校验（{}）：{:?}", path, problems)]
    MigrationBackup { path: String, problems: Vec<String> },
    #[error("语义损坏阻塞启动，有 {} 条待处理", .report.issues.len())]
    Semantic { report: SemanticReport },
    #[error("SQLite 错误: {0}")]
    Sqlite(#[from] rusqlite::Error),
    #[error("IO 错误: {0}")]
    Io(#[from] std::io::Error),
    #[error(transparent)]
    Storage(#[from] StorageError),
}

/// 打开结果。阻塞不是错误——它是"等用户决定"的状态。
pub enum OpenOutcome {
    Ready(Storage),
    Blocked(Blocked),
}

/// 被 L3 拦下的库。只有显式选择恢复方式之后才会变成 [`Storage`]。
pub struct Blocked {
    conn: Connection,
    path: PathBuf,
    device: String,
    report: SemanticReport,
}

impl fmt::Debug for Blocked {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Blocked")
            .field("path", &self.path)
            .field("issues", &self.report.issues.len())
            .finish()
    }
}

impl Blocked {
    pub fn report(&self) -> &SemanticReport {
        &self.report
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// 对所有阻塞项执行"恢复默认"（先隔离原值，再修改）。
    pub fn restore_defaults(self) -> Result<(Storage, heal::RecoveryReport), OpenError> {
        self.restore_issues(None)
    }

    /// 不修，直接给句柄（D452）。
    ///
    /// 这是"用户看过那条问题了，还是让我进去"的那一条路。与 [`Blocked::restore_defaults`]
    /// 的区别：那个会改数据，这个**一个字节都不动**。
    ///
    /// 为什么留这条路：一条陈年坏记录不该让整个应用打不开——而"打不开"的代价比
    /// "某一条会话读出来有点怪"大得多。所以默认仍然拦（早发现比晚发现好），
    /// 但把选择权交给用户，不在代码里替他决定。
    ///
    /// 结构级问题被放过去之后，读写仍可能给出错乱结果——这句话由界面负责说出来，
    /// 不靠这一层重复。
    pub fn accept(self) -> (Storage, SemanticReport) {
        let (sync_on, sync_dir) = sync_for(&self.path);
        (
            Storage {
                conn: self.conn,
                path: self.path,
                device: self.device,
                sync_on,
                sync_dir,
            },
            self.report,
        )
    }

    /// 只处理指定 issue。`None` 表示全部阻塞项。
    pub fn restore_issues(
        mut self,
        only: Option<&[String]>,
    ) -> Result<(Storage, heal::RecoveryReport), OpenError> {
        let outcome = heal::restore_defaults(&mut self.conn, &self.report, only)?;
        let after = validate::scan(&self.conn)?;
        if after.has_blocking() {
            return Err(OpenError::Semantic { report: after });
        }
        let (sync_on, sync_dir) = sync_for(&self.path);
        Ok((
            Storage {
                conn: self.conn,
                path: self.path,
                device: self.device,
                sync_on,
                sync_dir,
            },
            outcome,
        ))
    }
}

/// 打开时的落盘策略（D45）。
///
/// - `durable: false`（默认）→ `synchronous = NORMAL`：抗**进程被杀**（划卡片、OOM、`kill -9`）。
///   已 `write()` 到内核的数据都在，这种事故一点都不会丢。
/// - `durable: true` → `synchronous = FULL`：每个事务多一次 fsync，抗**断电 / 内核崩溃**。
///   手机上一次几毫秒，但密集写（批量导入、压缩）会明显变慢，所以不默认开。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct OpenOptions {
    pub durable: bool,
}

impl Storage {
    /// 当前库的 `schema_version`。UI 上显示"这个库是哪一版"、测试里核对迁移，
    /// 都从这里取——不要让调用方去碰 `PRAGMA`。
    pub fn schema_version(&self) -> Result<i64, StorageError> {
        migrate::current_version(&self.conn)
            .map_err(|error| StorageError::Inconsistent(error.to_string()))
    }

    /// 给"正在跑的那一轮"开一条**独立连接**（D89）。
    ///
    /// 为什么要第二条连接：一轮可能跑几十秒，期间 UI 还要刷会话列表、读文件、
    /// 存设置。把句柄整个取走（D60 的旧做法）会让同一个库上的**所有**调用吃 `busy`，
    /// 于是 A 会话在跑，B 会话连列表都刷不了——而用户要的正是"ABC 三个会话同时跑"。
    ///
    /// 这里**不做** L0/L1/L3 校验：库刚被主连接打开过，再从头校验一遍只会让
    /// "开一轮"多花几百毫秒，且 L3 阻塞态在主连接那一步已经处理过了。
    /// 只做配置（WAL / busy_timeout / 外键）与读 device_id。
    ///
    /// 写并发交给 SQLite：WAL 下读不挡写，写与写之间按 `busy_timeout` 排队。
    pub fn attach(path: impl AsRef<Path>) -> Result<Self, OpenError> {
        let path = path.as_ref().to_path_buf();
        if !path.exists() {
            return Err(OpenError::Unavailable {
                reason: format!("库文件不存在：{}", path.display()),
            });
        }
        let conn = Connection::open(&path)?;
        configure(&conn, OpenOptions::default())?;
        let device = ensure_device_id(&conn)?;
        let (sync_on, sync_dir) = sync_for(&path);
        Ok(Self {
            conn,
            path,
            device,
            sync_on,
            sync_dir,
        })
    }

    /// 正常打开：L0 → L1 → L2 → L3。落盘策略用默认（抗杀进程，不抗断电）。
    pub fn open(path: impl AsRef<Path>) -> Result<OpenOutcome, OpenError> {
        Self::open_with(path, OpenOptions::default())
    }

    /// 带策略打开。
    pub fn open_with(
        path: impl AsRef<Path>,
        options: OpenOptions,
    ) -> Result<OpenOutcome, OpenError> {
        let path = path.as_ref().to_path_buf();
        check_l0(&path)?;

        let mut conn = Connection::open(&path)?;
        configure(&conn, options)?;

        let integrity = run_integrity(&conn)?;
        if !integrity.ok {
            return Err(OpenError::Corrupt {
                details: integrity.messages,
                elapsed_ms: integrity.elapsed_ms,
            });
        }

        let found = migrate::current_version(&conn)?;
        if found > SCHEMA_VERSION {
            return Err(OpenError::SchemaTooNew {
                found,
                supported: SCHEMA_VERSION,
            });
        }
        // 迁移前先留一份副本（用户 2026-11-04 的要求）：迁移改的是库的形状，
        // 改坏了没有第二份可回退。副本只留一份（`<库>.v<旧版本>.bak`），
        // 同一版本反复打开不会越攒越多。
        //
        // **不能用 `std::fs::copy`**（D557 / 审查 F-02）：它只复制主文件，
        // 而 `configure` 已经把 `journal_mode` 设成 WAL——上一次进程被杀、或者
        // 还没 checkpoint 时，最近提交的事务还在 `nmoi.db-wal` 里，主文件是旧快照。
        // 那样复制出来的 `.bak` 会缺最近的数据，而用户以为有得回退。
        //
        // 改用 SQLite Online Backup（`backup::backup_to`）：它读的是**连接看到的那份库**，
        // 包含 WAL 里已提交的内容，写完还会在副本上跑 integrity / foreign_key 校验，
        // 过了才发布（顺序是"写 .tmp → 验证 → rename"，中途被杀只留一个 `.tmp`）。
        if found > 0 && found < SCHEMA_VERSION {
            let backup = path.with_extension(format!("v{found}.bak"));
            if !backup.exists() {
                let report = backup::backup_to(&conn, &backup)?;
                if !report.verified {
                    // 验证不过就**不迁移**：一个验证不过的备份比没有备份更坏，
                    // 而带着它继续改结构，等于把唯一的退路也赌掉了。
                    return Err(OpenError::MigrationBackup {
                        path: backup.display().to_string(),
                        problems: report.problems,
                    });
                }
            }
        }
        migrate::migrate(&mut conn, SCHEMA_VERSION)?;
        let device = ensure_device_id(&conn)?;

        // **开库不再跑全量 L3**（D449）。
        //
        // 以前这里无条件 `scan()`：库大一点几百毫秒，而且任何一条陈年坏记录
        // 都会把整库锁成 `blocked`——供应商页、设置、连草稿都打不开。
        // 那种设计把"一条消息坏了"放大成"应用打不开"。
        //
        // 现在只查**结构级**的（孤儿消息、重复 seq、unit_id 串会话）：
        // 这三样坏了任何一处，后面的读写都会给出错乱的结果，所以必须当场拦。
        // 其余（工具配对、归档引用、时钟、时间戳）留到**用那一条会话时**再查，
        // 或者由「调试 → 库体检」显式跑。
        let report = validate::scan_scoped(&conn, validate::Scope::Structure)?;
        if report.has_blocking() {
            return Ok(OpenOutcome::Blocked(Blocked {
                conn,
                path,
                device,
                report,
            }));
        }

        let (sync_on, sync_dir) = sync_for(&path);
        Ok(OpenOutcome::Ready(Self {
            conn,
            path,
            device,
            sync_on,
            sync_dir,
        }))
    }

    /// 内存库，给单测与"压缩会话"的临时物化用。跳过 L0/L1。
    pub fn open_in_memory() -> Result<Self, OpenError> {
        let mut conn = Connection::open_in_memory()?;
        configure(&conn, OpenOptions::default())?;
        migrate::migrate(&mut conn, SCHEMA_VERSION)?;
        let device = ensure_device_id(&conn)?;
        Ok(Self {
            conn,
            path: PathBuf::from(":memory:"),
            device,
            sync_on: false,
            sync_dir: None,
        })
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn device_id(&self) -> &str {
        &self.device
    }

    /// 重新体检：完整性 + 语义 + 隔离区计数。
    pub fn health(&self) -> Result<HealthReport, OpenError> {
        let integrity = run_integrity(&self.conn)?;
        let semantic = validate::scan(&self.conn)?;
        let found = migrate::current_version(&self.conn)?;
        let meta = migrate::meta_version(&self.conn)?;
        let quarantine_entries = heal::quarantine_count(&self.conn)?;
        Ok(HealthReport {
            path: self.path.display().to_string(),
            l0: inspect_l0(&self.path),
            integrity_ok: integrity.ok,
            integrity_messages: integrity.messages,
            integrity_elapsed_ms: integrity.elapsed_ms,
            schema_version: found,
            meta_version: meta,
            semantic,
            quarantine_entries,
            device_id: self.device.clone(),
        })
    }

    /// 按块体检（D451）：界面「库错误」那一页用它。
    pub fn scan_blocks(
        &self,
        scope: validate::Scope<'_>,
        blocks: &[validate::Block],
    ) -> Result<validate::SemanticReport, StorageError> {
        validate::scan_blocks(&self.conn, scope, blocks).map_err(StorageError::Sqlite)
    }

    /// 修一份报告里的可修复项（D451）。**只修报告里那些**——
    /// 调用方按块筛过，所以"点设置项只清设置项"这件事由调用方决定。
    pub fn repair_issues(
        &mut self,
        report: &validate::SemanticReport,
    ) -> Result<heal::RecoveryReport, StorageError> {
        heal::restore_defaults(&mut self.conn, report, None)
    }

    /// 备份并验证。
    pub fn backup(&self, dest: impl AsRef<Path>) -> Result<backup::BackupReport, StorageError> {
        backup::backup_to(&self.conn, dest.as_ref())
    }

    /// 只读打开一个库做诊断（不动主文件）。用于 §4.5 的"在副本上诊断"。
    pub fn diagnose_readonly(path: impl AsRef<Path>) -> Result<HealthReport, OpenError> {
        let path = path.as_ref();
        let conn = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
        let integrity = run_integrity(&conn)?;
        let semantic = validate::scan(&conn)?;
        let found = migrate::current_version(&conn)?;
        let meta = migrate::meta_version(&conn)?;
        let quarantine_entries = heal::quarantine_count(&conn).unwrap_or(0);
        Ok(HealthReport {
            path: path.display().to_string(),
            l0: inspect_l0(path),
            integrity_ok: integrity.ok,
            integrity_messages: integrity.messages,
            integrity_elapsed_ms: integrity.elapsed_ms,
            schema_version: found,
            meta_version: meta,
            semantic,
            quarantine_entries,
            device_id: String::new(),
        })
    }
}

#[derive(Debug, Clone)]
struct Integrity {
    ok: bool,
    messages: Vec<String>,
    elapsed_ms: u128,
}

/// L1：先 `quick_check(1)`（100ms 预算），失败再全量 `integrity_check`。
fn run_integrity(conn: &Connection) -> Result<Integrity, OpenError> {
    let started = Instant::now();
    let mut quick_stmt = match conn.prepare("PRAGMA quick_check(1)") {
        Ok(stmt) => stmt,
        Err(err) => return Err(not_a_database(err)),
    };
    let quick: Vec<String> = quick_stmt
        .query_map([], |row| row.get(0))
        .map_err(not_a_database)?
        .collect::<Result<_, _>>()
        .map_err(not_a_database)?;
    drop(quick_stmt);
    let quick_ok = quick.len() == 1 && quick[0] == "ok";
    if quick_ok {
        return Ok(Integrity {
            ok: true,
            messages: vec!["ok".into()],
            elapsed_ms: started.elapsed().as_millis(),
        });
    }

    let mut stmt = match conn.prepare("PRAGMA integrity_check") {
        Ok(stmt) => stmt,
        Err(err) => return Err(not_a_database(err)),
    };
    let full: Vec<String> = stmt
        .query_map([], |row| row.get(0))
        .map_err(not_a_database)?
        .collect::<Result<_, _>>()
        .map_err(not_a_database)?;
    let ok = full.len() == 1 && full[0] == "ok";
    Ok(Integrity {
        ok,
        messages: if full.is_empty() { quick } else { full },
        elapsed_ms: started.elapsed().as_millis(),
    })
}

/// PRAGMA 直接报错（SQLITE_NOTADB / 文件截断）也归入"结构损坏"，
/// 这样 UI 只需要处理一种"库坏了"的状态。
fn not_a_database(err: rusqlite::Error) -> OpenError {
    OpenError::Corrupt {
        details: vec![err.to_string()],
        elapsed_ms: 0,
    }
}

fn configure(conn: &Connection, options: OpenOptions) -> Result<(), rusqlite::Error> {
    conn.busy_timeout(Duration::from_millis(5_000))?;
    conn.pragma_update(None, "foreign_keys", true)?;
    // WAL：进程被杀时已提交的事务都在；断电时由 synchronous 决定丢多少（D45）。
    let level = if options.durable { "FULL" } else { "NORMAL" };
    let _ = conn.pragma_update(None, "synchronous", level);
    // 内存库会返回 "memory"；只读文件系统会报错——两种都不算打开失败。
    let _: Result<String, _> = conn.query_row("PRAGMA journal_mode=WAL", [], |row| row.get(0));
    Ok(())
}

fn sibling(path: &Path, suffix: &str) -> PathBuf {
    let mut os = path.as_os_str().to_os_string();
    os.push(suffix);
    PathBuf::from(os)
}

fn inspect_l0(path: &Path) -> L0Report {
    let meta = std::fs::metadata(path).ok();
    let wal = sibling(path, "-wal");
    let shm = sibling(path, "-shm");
    L0Report {
        path: path.display().to_string(),
        file_exists: meta.is_some(),
        size_bytes: meta.map(|m| m.len()).unwrap_or(0),
        wal_present: wal.exists(),
        shm_present: shm.exists(),
        notes: Vec::new(),
    }
}

/// L0：文件层检查。失败直接 `Unavailable`，不做任何"自动修复"。
fn check_l0(path: &Path) -> Result<L0Report, OpenError> {
    if path.is_dir() {
        return Err(OpenError::Unavailable {
            reason: format!("{} 是目录，不是数据库文件", path.display()),
        });
    }
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }

    let wal = sibling(path, "-wal");
    let shm = sibling(path, "-shm");
    let meta = std::fs::metadata(path);

    // 主库不存在但有 WAL/shm：上一次写入被切断，直接判定不可用。
    if meta.is_err() && (wal.exists() || shm.exists()) {
        return Err(OpenError::Unavailable {
            reason: format!(
                "主库 {} 不存在，但残留 -wal/-shm；疑似文件级同步造成的撕裂",
                path.display()
            ),
        });
    }

    // 0 字节主库 + WAL：SQLite 会把它当作空库初始化，但 WAL 里的数据会被丢弃。
    if let Ok(meta) = &meta {
        if meta.len() == 0 && wal.exists() {
            return Err(OpenError::Unavailable {
                reason: format!(
                    "主库 {} 为 0 字节且存在 -wal，拒绝自动初始化（可能丢数据）",
                    path.display()
                ),
            });
        }
    }

    let mut report = inspect_l0(path);
    if !report.file_exists {
        report.notes.push("首次启动，将新建数据库".into());
    }
    if report.size_bytes == 0 && report.file_exists {
        report.notes.push("主库为 0 字节，按新库初始化".into());
    }
    Ok(report)
}

fn ensure_device_id(conn: &Connection) -> Result<String, rusqlite::Error> {
    let existing: Option<String> = conn
        .query_row(
            "SELECT value FROM meta WHERE key = 'device_id'",
            [],
            |row| row.get(0),
        )
        .ok();
    if let Some(existing) = existing {
        return Ok(existing);
    }
    let id = Uuid::now_v7().to_string();
    conn.execute(
        "INSERT INTO meta(key, value) VALUES ('device_id', ?1)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        [&id],
    )?;
    Ok(id)
}
#[cfg(test)]
mod tests {
    use super::*;
    use nmoi_core::clock::LogicalClock;
    use nmoi_core::ids::MessageId;
    use nmoi_core::message::{AtomicUnit, Message, Role};
    use nmoi_core::source::SourceTag;
    use rusqlite::params;

    fn open_ready(path: &Path) -> Storage {
        match Storage::open(path).expect("open 不应失败") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(blocked) => {
                panic!("首次打开被拦下: {:?}", blocked.report().issues)
            }
        }
    }

    fn seed(storage: &mut Storage) -> (nmoi_core::ids::SessionId, AtomicUnit) {
        let session = storage
            .create_conversation("体检", "device-a", "default")
            .unwrap();
        let id = MessageId::new(session, 1);
        let message = Message::text(
            id,
            Role::User,
            SourceTag::History,
            "第一条",
            3,
            1_700_000_000_000,
            LogicalClock::new(1),
        );
        let unit = AtomicUnit::turn(message).unwrap();
        storage.append_unit(session, &unit).unwrap();
        (session, unit)
    }

    /// 请求 id 与用户消息的对应（D632）：记下来查得到；那条消息被删掉之后查不到。
    #[test]
    fn turn_request_saved_follows_the_user_message() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("app.db");
        let mut storage = open_ready(&path);
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();

        assert!(!storage.turn_request_saved("req-1").unwrap());
        storage
            .record_turn_request("req-1", session, &message, 1_700_000_000_000)
            .unwrap();
        assert!(storage.turn_request_saved("req-1").unwrap());
        // 同一个 id 再落一次：以最后一次为准，不报错。
        storage
            .record_turn_request("req-1", session, &message, 1_700_000_000_001)
            .unwrap();
        assert!(storage.turn_request_saved("req-1").unwrap());

        storage.delete_message(&message).unwrap();
        assert!(
            !storage.turn_request_saved("req-1").unwrap(),
            "消息删了就不算在：界面拿它判要不要把字还回输入框"
        );
    }

    // ---- D564：归档哈希坏了要能在体检里看见（审查 L-05）----
    //
    // `verify_archive_hashes` 早就写好了，但全仓没有调用点——所以"归档内容被改写
    // 或截断"平时永远发现不了。接进 `Block::Archive` 的 deep 档，并降成 Warning：
    // 内容是坏的这个事实用户该知道，但不该因此让整库打不开（那会让他连去看的界面都没有）。

    #[test]
    fn a_tampered_archive_shows_up_as_a_warning() {
        use nmoi_core::archive::{ArchiveEntry, Origin};

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("app.db");
        let mut storage = open_ready(&path);
        let session = storage
            .create_conversation("哈希", "device-a", "default")
            .unwrap();
        let entry = ArchiveEntry::new_redacted(
            "原始归档内容".to_string(),
            SourceTag::ToolResult,
            Origin {
                session,
                message: MessageId::new(session, 1),
                turn: 1,
            },
            5,
            1_700_000_000_000,
        );
        let rf = storage.put_archive(session, entry).unwrap();

        // 干净的时候不该报。
        let clean = storage
            .scan_blocks(validate::Scope::All, &[validate::Block::Archive])
            .unwrap();
        assert!(
            !clean
                .summary()
                .contains_key(validate::IssueCode::ArchiveHashMismatch.as_str()),
            "干净的归档不该报哈希问题：{:?}",
            clean.summary()
        );

        // 绕过接口直接改内容（模拟"被别的路径改写"）。
        storage
            .conn
            .execute(
                "UPDATE archive SET content = '被改过了' WHERE ref = ?1",
                [rf.to_string()],
            )
            .unwrap();

        let report = storage
            .scan_blocks(validate::Scope::All, &[validate::Block::Archive])
            .unwrap();
        let hit = report
            .issues
            .iter()
            .find(|issue| issue.code == validate::IssueCode::ArchiveHashMismatch)
            .expect("哈希不一致必须报出来");
        assert_eq!(
            hit.severity,
            validate::Severity::Warning,
            "这一条不该阻塞开库——它修不了，拦住只会让用户连界面都打不开"
        );
        // 关键：体检报出来了，而且**库照常能开**。
        assert!(!report.has_blocking());
    }

    // ---- D557：迁移前的副本必须包含 WAL 里的已提交事务（审查 F-02）----
    //
    // `std::fs::copy` 只复制主文件。`configure` 已经把 journal_mode 设成 WAL，
    // 所以"进程被杀 / 还没 checkpoint"时最近提交的事务还在 `-wal` 里，主文件是旧快照。
    // 那样复制出来的 `.bak` 缺最新数据，而用户以为有得回退。
    //
    // 这一条造的是**真的旧版本库 + 真的未 checkpoint WAL**：先迁到 v22，
    // 写一行、不 checkpoint 就把它关掉（关闭时 SQLite 通常会 checkpoint，
    // 所以用 `PRAGMA wal_autocheckpoint=0` + 不关闭连接的方式做不到——
    // 见下面注释），再走 `open_with` 触发迁移前备份。

    #[test]
    fn pre_migration_backup_includes_committed_wal_pages() {
        let dir = tempfile::tempdir().unwrap();
        let live = dir.path().join("live");
        std::fs::create_dir_all(&live).unwrap();
        let src = live.join("app.db");

        // 1) 造一个 v22 的库，写一行，**不让 WAL 合并进主文件**。
        //
        // 关掉自动 checkpoint 还不够：最后一个连接关闭时 SQLite 自己会 checkpoint，
        // 那样主文件就是完整的，这一条测试等于什么都没验。所以要模拟
        // "进程被杀、WAL 还留在盘上"——连接开着的时候把两个文件一起抄走。
        {
            let mut conn = Connection::open(&src).unwrap();
            conn.pragma_update(None, "journal_mode", "WAL").unwrap();
            conn.pragma_update(None, "synchronous", "FULL").unwrap();
            conn.pragma_update(None, "wal_autocheckpoint", 0).unwrap();
            migrate::migrate(&mut conn, 22).unwrap();
            conn.execute(
                "INSERT INTO conversations(id, title, created_at, updated_at, schema_version, device_origin)
                 VALUES ('c-wal', '只在 WAL 里', 0, 0, 22, 'dev')",
                [],
            )
            .unwrap();

            let wal = live.join("app.db-wal");
            let size = std::fs::metadata(&wal).map(|meta| meta.len()).unwrap_or(0);
            assert!(size > 0, "WAL 应该是非空的，否则这条测试测不到东西");

            // 崩溃现场：主文件 + WAL 一起抄走（抄的时候连接还开着，WAL 没被合并）。
            std::fs::copy(&src, dir.path().join("app.db")).unwrap();
            std::fs::copy(&wal, dir.path().join("app.db-wal")).unwrap();
        }

        let path = dir.path().join("app.db");

        // 2) 打开崩溃现场：版本比 SCHEMA_VERSION 旧 → 先留副本、再迁移。
        let storage = match Storage::open(&path).expect("open") {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(blocked) => {
                panic!("不该被拦下：{:?}", blocked.report().summary())
            }
        };

        // 3) 副本里必须有那条只在 WAL 里的会话。
        let backup = path.with_extension("v22.bak");
        assert!(backup.exists(), "迁移前应该留下副本：{}", backup.display());
        let copy = Connection::open_with_flags(&backup, rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY)
            .unwrap();
        let found: i64 = copy
            .query_row(
                "SELECT COUNT(*) FROM conversations WHERE id = 'c-wal'",
                [],
                |row| row.get(0),
            )
            .expect("副本里连表都读不到，说明复制得不完整");
        assert_eq!(found, 1, "副本里少了只在 WAL 里的那条会话——主文件是旧快照");
        drop(copy);

        // 4) 迁移照常发生。
        assert_eq!(storage.schema_version().unwrap(), SCHEMA_VERSION);
    }

    // ---- D556：脱敏必须闭合成环（审查 F-03 / F-04）----
    //
    // 三条判据，缺一条就等于"库里干净了、明文还在别处"：
    // 1. 隔离区那份留底里不能有明文（同一个 SQLite 文件，整库备份会带走它）；
    // 2. `archive.content_hash` 要跟着内容走，否则 `verify_archive_hashes` 判 Blocking；
    // 3. 物化文件 `sessions/<id>/archive/<ref>.txt` 要换成脱敏后的内容——
    //    那才是 `/archive` 与容器 `cat` 真正读的那一份。

    const LEAKED: &str = "ghp_0123456789abcdefghijklmnopqrstuvwxyz";

    #[test]
    fn redacting_an_archive_closes_all_three_loops() {
        use nmoi_core::archive::{ArchiveEntry, Origin};
        use nmoi_core::ids::ArchiveRef;

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("app.db");
        let mut storage = open_ready(&path);
        let session = storage
            .create_conversation("脱敏", "device-a", "default")
            .unwrap();

        let content = format!("工具输出：token={LEAKED} 其余文字照旧。");
        let entry = ArchiveEntry::new_redacted(
            content.clone(),
            SourceTag::ToolResult,
            Origin {
                session,
                message: MessageId::new(session, 1),
                turn: 1,
            },
            10,
            1_700_000_000_000,
        );
        let rf = storage.put_archive(session, entry.clone()).unwrap();

        // 物化文件确实带着明文（前提成立，否则下面的判据是空的）。
        let file = storage.archive_file(session, &rf);
        assert!(std::fs::read_to_string(&file).unwrap().contains(LEAKED));

        // 扫描 → 修复。
        let report = storage
            .scan_blocks(validate::Scope::All, &[validate::Block::Secrets])
            .unwrap();
        assert!(!report.issues.is_empty(), "带明文凭据的归档必须被扫出来");
        let recovery = storage.repair_issues(&report).unwrap();
        assert!(!recovery.actions.is_empty(), "这一块必须真的被修");

        // 1) 隔离区留底不能有明文。
        let payload: String = storage
            .conn
            .query_row(
                "SELECT payload FROM quarantine ORDER BY created_at DESC LIMIT 1",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(!payload.contains(LEAKED), "隔离区里还留着明文：{payload}");
        assert!(
            payload.contains("[REDACTED:github_token]"),
            "留底该是脱敏后的：{payload}"
        );

        // 2) 哈希跟着内容走：全量校验不该报 ArchiveHashMismatch。
        let hashes = validate::verify_archive_hashes(&storage.conn, 100).unwrap();
        assert!(hashes.is_empty(), "哈希与内容不一致：{hashes:?}");

        // 3) 内容变了 → ref 变了 → 旧物化文件不该还带着明文，
        //    而新 ref 那一份必须是脱敏后的内容。
        let new_ref: String = storage
            .conn
            .query_row("SELECT ref FROM archive LIMIT 1", [], |row| row.get(0))
            .unwrap();
        assert_ne!(new_ref, rf.to_string(), "内容变了 ref 就该变");
        let cleaned = std::fs::read_to_string(&file).unwrap_or_default();
        assert!(!cleaned.contains(LEAKED), "旧物化文件里还有明文：{cleaned}");
        let fresh = std::fs::read_to_string(
            storage.archive_file(session, &ArchiveRef::parse(&new_ref).unwrap()),
        )
        .unwrap();
        assert!(!fresh.contains(LEAKED));
        assert!(
            fresh.contains("其余文字照旧"),
            "除了凭据那一段，别的字不该动"
        );

        // 4) 再扫一遍是干净的（用户点"修好了"之后看到的那一屏）。
        let again = storage
            .scan_blocks(validate::Scope::All, &[validate::Block::Secrets])
            .unwrap();
        assert!(again.issues.is_empty(), "修完还报：{:?}", again.issues);
    }

    /// 语义损坏 → 阻塞 → 恢复默认（隔离）→ 撤销 → 坏记录回来。
    /// 这是设计文档 §4.4 那一条"阻塞而非静默修复"的端到端验收。
    #[test]
    fn semantic_corruption_blocks_then_heals_and_undoes() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("app.db");
        let mut storage = open_ready(&path);
        let (session, _unit) = seed(&mut storage);

        // 手工塞一条指向不存在归档的消息（L3 会判 blocking）。
        storage
            .conn
            .execute(
                "INSERT INTO messages(id, conv_id, unit_id, unit_kind, unit_closed, seq, role,
                                      source, form, tokens, created_at, logical_clock,
                                      archived_ref)
                 VALUES (?1, ?2, ?3, 'turn', 1, 99, 'assistant', 'history', 'F4', 1,
                         1700000000000, 99, 'ref#aaaaaaaaaaaaaaaa')",
                rusqlite::params![
                    format!("{session}:99"),
                    session.to_string(),
                    format!("u:{session}:99"),
                ],
            )
            .unwrap();

        let health = storage.health().unwrap();
        assert!(health.semantic.has_blocking(), "引用失效必须阻塞");
        drop(storage);

        // 重新打开 → **不再被拦下**（D449）：开库只查结构级三项，
        // 归档引用失效属于"逐条"那一类，留到真读那一条会话时再查。
        //
        // 这一条是行为变更，不是测试妥协：以前一条陈年坏引用会把整库锁住，
        // 供应商页、设置、草稿全都打不开——那是把"一条消息坏了"放大成"应用打不开"。
        let outcome = Storage::open(&path).expect("打开本身不该报错");
        let mut storage = match outcome {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(blocked) => panic!(
                "开库只查结构级，不该被归档引用拦住：{:?}",
                blocked.report().summary()
            ),
        };
        // 但**全量**体检仍然要报出来（「调试 → 库体检」走这条）。
        let health = storage.health().unwrap();
        assert!(
            health
                .semantic
                .summary()
                .contains_key("missing_archive_ref"),
            "全量体检必须报出来：{:?}",
            health.semantic.summary()
        );
        // 显式恢复默认：原值先进隔离区，再删除坏行。
        // D449 之后开库不再拦，所以这里直接拿全量报告去修——判据没变，
        // 变的只是"谁先发现这条坏记录"。
        let report = validate::scan(&storage.conn).unwrap();
        assert!(report.has_blocking(), "全量体检要能看见它");
        let recovery = heal::restore_defaults(&mut storage.conn, &report, None).unwrap();
        assert_eq!(recovery.recovered_count(), 1);
        assert!(!storage.health().unwrap().semantic.has_blocking());
        assert_eq!(heal::quarantine_count(&storage.conn).unwrap(), 1);

        // 撤销：坏行原样回来（于是又变成阻塞状态——这是正确行为）。
        let undone = heal::undo_last(&mut storage.conn).unwrap();
        assert_eq!(undone.actions.len(), 1);
        assert!(storage.health().unwrap().semantic.has_blocking());
    }

    /// 分界线的 L3 三查：落在单元内部 / 下面没内容 / 位置不存在。
    #[test]
    fn broken_dividers_are_reported() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, _unit) = seed(&mut storage);

        storage
            .conn
            .execute(
                "INSERT INTO dividers(id, conv_id, after_seq, kind, note, created_at)
                 VALUES ('d1', ?1, 99, 'user', NULL, 0)",
                rusqlite::params![session.to_string()],
            )
            .unwrap();
        storage
            .conn
            .execute(
                "INSERT INTO dividers(id, conv_id, after_seq, kind, note, created_at)
                 VALUES ('d2', ?1, 1, 'user', NULL, 0)",
                rusqlite::params![session.to_string()],
            )
            .unwrap();

        let report = validate::scan(&storage.conn).unwrap();
        let codes = report.summary();
        assert!(codes.contains_key("divider_out_of_range"), "{codes:?}");
        // `divider_nothing_below` 已经不再报了（D448）：线插在末尾是「清空上下文」
        // 的正常形状，不是坏数据。这条断言反过来钉住"它不该出现"。
        assert!(!codes.contains_key("divider_nothing_below"), "{codes:?}");
    }

    /// 备份必须"在副本上"验证：主库正常、副本损坏时要能看出来。
    /// 迁移前留一份副本（D256）：v14 的库打开一次之后，旁边应该多一个 `.v14.bak`。
    #[test]
    fn migrating_leaves_one_backup_next_to_the_file() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("nmoi.db");
        {
            // 造一个 v14 的库：只迁到 14 就撒手。
            let mut conn = rusqlite::Connection::open(&path).unwrap();
            crate::migrate::migrate(&mut conn, 14).unwrap();
        }

        let storage = match Storage::open(&path).unwrap() {
            OpenOutcome::Ready(storage) => storage,
            OpenOutcome::Blocked(_) => panic!("不该被拦：语义扫描报了阻塞"),
        };
        drop(storage);

        let backup = dir.path().join("nmoi.v14.bak");
        assert!(backup.exists(), "迁移前要先留一份副本");
        // 再打开一次不会多出一份（同一版本只留一份）。
        drop(Storage::open(&path).unwrap());
        let count = std::fs::read_dir(dir.path())
            .unwrap()
            .filter_map(|entry| entry.ok())
            .filter(|entry| entry.file_name().to_string_lossy().ends_with(".bak"))
            .count();
        assert_eq!(count, 1, "同一版本反复打开不该越攒越多");
    }

    #[test]
    fn backup_of_empty_database_still_verifies() {
        let dir = tempfile::tempdir().unwrap();
        let storage = open_ready(&dir.path().join("app.db"));
        let dest = dir.path().join("backup/app.db");
        let report = storage.backup(dest).unwrap();
        assert!(report.verified, "{:?}", report.problems);
    }

    /// 复制会话（D207）：消息整份过去、id 换成新会话、原件一个字节不动。
    #[test]
    fn copy_conversation_keeps_every_message_under_a_new_session() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);

        let copy = storage.copy_conversation(session, None).unwrap();
        assert_ne!(copy, session);

        let original = storage.load_units(session).unwrap();
        let duplicated = storage.load_units(copy).unwrap();
        assert_eq!(original.len(), 1);
        assert_eq!(duplicated.len(), 1);
        assert_eq!(original[0].messages.len(), duplicated[0].messages.len());

        // 内容与 seq 一致，但 id 属于新会话——抄漏 id 会让两条会话抢同一行主键。
        for (before, after) in original[0].messages.iter().zip(&duplicated[0].messages) {
            assert_eq!(before.content(), after.content());
            assert_eq!(before.id.seq(), after.id.seq());
            assert_eq!(after.id.session(), copy);
            assert_eq!(after.unit_id.session(), copy);
        }
        // 原件没被动过：单元 id 还在老会话里。
        assert_eq!(original[0].id.session(), session);
        assert_eq!(unit.id, original[0].id);

        // 标题默认带"副本"，否则列表里两条同名根本分不出哪条是新的。
        let page = storage.list_conversations(Some("default"), 10, 0).unwrap();
        let titles: Vec<&str> = page.items.iter().map(|c| c.title.as_str()).collect();
        assert!(titles.contains(&"体检 副本"), "{titles:?}");
    }

    /// 工具对也要成对搬过去：只搬调用不搬结果，副本里那个单元就是开口的。
    #[test]
    fn copy_conversation_keeps_tool_pairs_closed() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("工具对", "device-a", "default")
            .unwrap();
        let head = Message::tool_call_message(
            MessageId::new(session, 1),
            vec![nmoi_core::message::OutgoingToolCall::new(
                "call-1",
                "read_file",
                "{\"path\":\"a\"}",
            )],
            5,
            1_700_000_000_000,
            LogicalClock::new(1),
        );
        let mut unit = AtomicUnit::tool_pair(head).unwrap();
        unit.set_output("call-1", "文件内容 a", nmoi_core::message::ToolStatus::Ok)
            .unwrap();
        storage.append_unit(session, &unit).unwrap();

        let copy = storage
            .copy_conversation(session, Some("工具对 2"))
            .unwrap();
        let duplicated = storage.load_units(copy).unwrap();
        assert_eq!(duplicated.len(), 1);
        assert!(duplicated[0].is_closed(), "副本的工具对必须是闭合的");
        assert_eq!(duplicated[0].messages.len(), 1, "一轮 = 一条消息");
        assert_eq!(duplicated[0].messages[0].tool_output(0), Some("文件内容 a"));
    }

    /// 图片附件（D208）：存进去、取出来、跟着会话一起走。
    #[test]
    fn attachments_roundtrip_and_follow_the_conversation() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let bytes = vec![0xffu8, 0xd8, 0xff, 0x00, 0x10, 0x20];

        let id = storage
            .put_attachment(session, &message, "image/jpeg", &bytes)
            .unwrap();

        let listed = storage.attachments_of(session).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].id, id);
        assert_eq!(listed[0].message, message);
        assert_eq!(listed[0].size, bytes.len() as u64);

        let (mime, read_back) = storage.attachment(&id).unwrap();
        assert_eq!(mime, "image/jpeg");
        assert_eq!(read_back, bytes);

        // 发请求那条路：base64 编出来的必须能解回原字节。
        let parts = storage.attachments_for(&message).unwrap();
        assert_eq!(parts.len(), 1);
        assert_eq!(
            nmoi_core::base64::decode(&parts[0].1).unwrap(),
            bytes,
            "base64 往返不能丢字节"
        );

        // 删会话：外键级联把附件一起带走，不留孤儿。
        assert!(storage.delete_conversation(session).unwrap());
        let left: i64 = storage
            .conn
            .query_row("SELECT COUNT(*) FROM attachments", [], |row| row.get(0))
            .unwrap();
        assert_eq!(left, 0);
    }

    /// D216：字节落到会话私有目录，库里只留路径；删会话时目录一起清。
    #[test]
    fn attachments_live_on_disk_under_the_session() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let bytes = vec![1u8, 2, 3, 4];

        let id = storage
            .put_attachment(session, &message, "image/png", &bytes)
            .unwrap();

        // 盘上有一份，库里 bytes 是 NULL、path 指过去。
        let path: Option<String> = storage
            .conn
            .query_row("SELECT path FROM attachments WHERE id = ?1", [&id], |row| {
                row.get(0)
            })
            .unwrap();
        let path = path.expect("新附件必须有路径");
        assert_eq!(std::fs::read(&path).unwrap(), bytes);
        let blob: Option<Vec<u8>> = storage
            .conn
            .query_row(
                "SELECT bytes FROM attachments WHERE id = ?1",
                [&id],
                |row| row.get(0),
            )
            .unwrap();
        assert!(blob.is_none(), "新附件不该再往库里塞字节");
        assert!(path.contains(&session.to_string()), "{path}");

        // 存储管理：一条，带会话标题。
        let all = storage.all_attachments().unwrap();
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].id, id);
        assert_eq!(all[0].conversation_title, "体检");

        // 删附件：行与文件都没了。
        assert!(storage.delete_attachment(&id).unwrap());
        assert!(!std::path::Path::new(&path).exists());
        assert!(storage.all_attachments().unwrap().is_empty());
    }

    /// 文件附件（D337）：落会话 `chat/attachments/`（D423）、保留原文件名、不走图片那条 base64 路。
    #[test]
    fn file_attachments_land_in_chat_and_keep_their_name() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let bytes = "# 标题\n正文".as_bytes().to_vec();

        let id = storage
            .put_file_attachment(session, &message, "../报告.md", "text/markdown", &bytes)
            .unwrap();

        // 名字里的 `..` 与目录分隔符都被换掉了，落点在 `chat/attachments/` 里。
        let listed = storage.attachments_of(session).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].kind, "file");
        assert_eq!(listed[0].name, "报告.md");
        let path: String = storage
            .conn
            .query_row("SELECT path FROM attachments WHERE id = ?1", [&id], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(
            std::path::Path::new(&path).starts_with(storage.chat_dir(session).join("attachments")),
            "{path}"
        );
        assert!(!path.contains(".."), "{path}");
        assert_eq!(std::fs::read(&path).unwrap(), bytes);
        // 清单里也带上路径（D423）：界面按它判"用户发来的还是 AI 写的"。
        assert_eq!(listed[0].path.as_deref(), Some(path.as_str()));

        // 文件工具看到的相对名与元数据。相对 `chat/` 的那一段要带 `attachments/` 前缀，
        // 否则模型拿到的 `/chat/<名字>` 指向一个不存在的文件。
        let files = storage.files_for(&message).unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].name, "报告.md");
        assert_eq!(files[0].mime, "text/markdown");
        assert_eq!(files[0].size, bytes.len() as u64);
        assert!(
            files[0].relative.starts_with("attachments/"),
            "{}",
            files[0].relative
        );
        // `relative` 里的分隔符一律是 `/`（模型看到的是 `/chat/attachments/x`），
        // 而盘上路径在 Windows 上是 `\`。所以比之前先把盘上那一份也归一化——
        // 不归一化的话这条断言只在 Linux 上成立，而那种"只在 CI 的某个 job 上红"
        // 的测试会被当成环境问题，不被人当回事。
        assert!(
            path.replace('\\', "/").ends_with(&files[0].relative),
            "{path} vs {}",
            files[0].relative
        );

        // **图片那条路不许把它当成图**：否则文件会被 base64 编进请求体。
        assert!(storage.attachments_for(&message).unwrap().is_empty());

        // 删会话：chat 目录跟着走。
        assert!(storage.delete_conversation(session).unwrap());
        assert!(!std::path::Path::new(&path).exists());
    }

    /// 老的平铺文件（D423 之前落的）仍然算数：`relative` 是裸文件名，路径就是 `chat/<名>`。
    ///
    /// 这一条钉的是"不迁库也不改历史正文"：老行读出来的相对名必须还是模型手上那个。
    #[test]
    fn legacy_flat_file_attachment_keeps_its_relative_name() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();

        // 手工造一条老行：直接落在 `chat/` 根上，形状与 D423 之前一模一样。
        let chat = storage.chat_dir(session);
        std::fs::create_dir_all(&chat).unwrap();
        let file = chat.join("1234-旧报告.md");
        std::fs::write(&file, b"old").unwrap();
        let id = "018f0a3c-6c2e-7b41-9a55-1c2d3e4f5a6b";
        storage
            .conn
            .execute(
                "INSERT INTO attachments(id, conv_id, message_id, name, mime, bytes, path, size, created_at, kind)
                 VALUES (?1, ?2, ?3, '旧报告.md', 'text/markdown', NULL, ?4, 3, ?5, 'file')",
                params![
                    id,
                    session.to_string(),
                    message.to_string(),
                    file.to_string_lossy().to_string(),
                    crate::validate::now_ms(),
                ],
            )
            .unwrap();

        let files = storage.files_for(&message).unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].relative, "1234-旧报告.md");
        assert!(storage.attachments_of(session).unwrap()[0].path.is_some());
    }

    /// 认不出的 `image/*` 用子类型当扩展名（D339）：`image/avif` → `.avif`，不再一律 `.bin`。
    #[test]
    fn unknown_image_mime_keeps_its_subtype_as_extension() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let id = storage
            .put_attachment(session, &message, "image/avif", b"AVIF")
            .unwrap();
        let path: String = storage
            .conn
            .query_row("SELECT path FROM attachments WHERE id = ?1", [&id], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(path.ends_with(".avif"), "{path}");
        let files = nmoi_core::session::HistoryStore::attachment_files(&storage, &message).unwrap();
        assert_eq!(files, vec![format!("{id}.avif")]);
    }

    /// 老库里的 BLOB 附件：第一次读的时候搬到盘上，之后走文件。
    #[test]
    fn legacy_blob_attachments_are_adopted_on_first_read() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();

        // 手工塞一条 v10 形状的记录（有 bytes、没有 path）。
        storage
            .conn
            .execute(
                "INSERT INTO attachments(id, conv_id, message_id, mime, bytes, path, size, created_at)
                 VALUES ('legacy-1', ?1, ?2, 'image/jpeg', ?3, NULL, 3, 1)",
                rusqlite::params![session.to_string(), message.to_string(), vec![9u8, 8, 7]],
            )
            .unwrap();

        let (mime, bytes) = storage.attachment("legacy-1").unwrap();
        assert_eq!(mime, "image/jpeg");
        assert_eq!(bytes, vec![9u8, 8, 7]);

        let path: Option<String> = storage
            .conn
            .query_row(
                "SELECT path FROM attachments WHERE id = 'legacy-1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let path = path.expect("读过一次之后应当搬到了盘上");
        assert_eq!(std::fs::read(path).unwrap(), vec![9u8, 8, 7]);
    }

    /// 删会话：`sessions/<id>/` 整目录一起清。
    #[test]
    fn deleting_a_conversation_removes_its_attachment_directory() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        storage
            .put_attachment(session, &message, "image/png", b"abc")
            .unwrap();
        let folder = storage.attachment_dir(session);
        assert!(folder.exists());

        assert!(storage.delete_conversation(session).unwrap());
        assert!(!folder.exists(), "会话目录应当被清掉");
    }

    /// 四种拒绝：非图片、空字节、超上限、消息不属于这个会话。
    #[test]
    fn attachments_refuse_what_cannot_be_shown() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let other = storage
            .create_conversation("另一条", "device-a", "default")
            .unwrap();

        assert!(storage
            .put_attachment(session, &message, "text/plain", b"hi")
            .is_err());
        assert!(storage
            .put_attachment(session, &message, "image/png", b"")
            .is_err());
        let huge = vec![0u8; repo::MAX_ATTACHMENT_BYTES + 1];
        assert!(storage
            .put_attachment(session, &message, "image/png", &huge)
            .is_err());
        assert!(storage
            .put_attachment(other, &message, "image/png", b"x")
            .is_err());
    }

    /// v18（D271）：会话自己的工作区——`NULL` = 跟助手，写进去能读出来，空串被拒。
    #[test]
    fn conversation_workspace_overrides_the_assistant_one() {
        use nmoi_core::ids::SessionId;
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("绑定工作区", "device-a", "default")
            .unwrap();

        assert_eq!(storage.conversation_workspace(session).unwrap(), None);
        storage
            .set_conversation_workspace(session, Some("w-42"))
            .unwrap();
        assert_eq!(
            storage.conversation_workspace(session).unwrap().as_deref(),
            Some("w-42")
        );
        // 改回跟助手。
        storage.set_conversation_workspace(session, None).unwrap();
        assert_eq!(storage.conversation_workspace(session).unwrap(), None);
        // 空串是调用方的 bug：这一列只有"有"和"没有"两种状态。
        assert!(storage
            .set_conversation_workspace(session, Some("  "))
            .is_err());
        // 不存在的会话：报错，不静默回"跟助手"。
        assert!(storage.conversation_workspace(SessionId::new()).is_err());
    }

    /// 发请求时的取图路径（`HistoryStore::attachments`）也要通。
    #[test]
    fn history_store_exposes_attachments_for_the_wire() {
        use nmoi_core::session::HistoryStore;
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        storage
            .put_attachment(session, &message, "image/png", b"\x89PNG")
            .unwrap();

        let parts = HistoryStore::attachments(&storage, &message).unwrap();
        assert_eq!(parts.len(), 1);
        assert_eq!(parts[0].mime, "image/png");
        assert_eq!(
            nmoi_core::base64::decode(&parts[0].data).unwrap(),
            b"\x89PNG"
        );

        // 图片模式（D270）要的是**文件名**，不是字节：盘上就是 `<附件 id>.png`。
        let files = HistoryStore::attachment_files(&storage, &message).unwrap();
        assert_eq!(files.len(), 1, "{files:?}");
        assert!(files[0].ends_with(".png"), "{files:?}");
        assert!(
            storage.attachment_dir(session).join(&files[0]).exists(),
            "文件名必须指着盘上那个文件：{files:?}"
        );
    }

    /// 副本还指着的归档，删原件时不能删掉：`ref` 是内容寻址的全局主键，
    /// 删了那一行，副本里的 `archived_ref` 就悬空，L3 下次会说这个库坏了。
    #[test]
    fn deleting_the_original_keeps_archive_rows_a_copy_still_points_at() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("带归档", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "很长的原文".to_string(),
            SourceTag::History,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 1),
            9,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();

        let message = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "原文在归档里",
            9,
            1_700_000_000_000,
            LogicalClock::new(1),
        )
        .with_archive(nmoi_core::message::ContentForm::Pointer, reference.clone());
        let unit = AtomicUnit::turn(message).unwrap();
        storage.append_unit(session, &unit).unwrap();

        let copy = storage.copy_conversation(session, None).unwrap();
        assert!(storage.delete_conversation(session).unwrap());

        // 副本还在，它的归档引用也还解得开。
        let duplicated = storage.load_units(copy).unwrap();
        assert_eq!(
            duplicated[0].messages[0].archived_ref.as_ref(),
            Some(&reference)
        );
        assert!(storage.fetch_archive(&reference).is_ok());
    }

    /// 归档要**物化**（D317）：标记行里那个 `/archive/<hex>.txt` 必须真的存在，
    /// 而且内容与库里那一份逐字节相同。
    #[test]
    fn put_archive_materializes_the_marker_path() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("物化", "device-a", "default")
            .unwrap();
        let content = "原始工具输出\n第 37 行\n".to_string();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            content.clone(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            12,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();

        let path = storage.archive_file(session, &reference);
        assert!(path.exists(), "归档文件没落盘：{}", path.display());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), content);
        // 路径与标记行里那一段是同一份拼法。
        assert_eq!(
            path.file_name().unwrap().to_str().unwrap(),
            reference.file_name()
        );
    }

    /// 文件被清掉之后，同一条 ref 再写一次要把文件补回来（不清库、不重算 ref）。
    #[test]
    fn put_archive_heals_a_deleted_file() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("补", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "补回来的原文".to_string(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            5,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry.clone()).unwrap();
        let path = storage.archive_file(session, &reference);
        std::fs::remove_file(&path).unwrap();
        assert!(!path.exists());

        assert_eq!(storage.put_archive(session, entry).unwrap(), reference);
        assert_eq!(
            std::fs::read_to_string(&path).unwrap(),
            "补回来的原文",
            "第二遍只该补文件，不该报错、也不该换 ref"
        );
    }

    /// 删会话连归档目录一起删：`/archive` 里那些是这条会话的投影，留着就是没主的东西。
    #[test]
    fn deleting_a_session_removes_its_archive_directory() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("删", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "会被删掉的原文".to_string(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            6,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();
        let archive_dir = storage.session_archive_dir(session);
        assert!(archive_dir.join(reference.file_name()).exists());

        assert!(storage.delete_conversation(session).unwrap());
        assert!(
            !archive_dir.exists(),
            "{} 该跟着会话一起没",
            archive_dir.display()
        );
    }

    /// 复制会话：副本里那些"已归档"要在这个会话的目录下也有文件，
    /// 否则副本里每一处标记都变成"取不到了"。
    #[test]
    fn copying_a_session_copies_its_archive_files() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("原件", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "第一轮的原文".to_string(),
            SourceTag::History,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 1),
            5,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();
        let message = Message::text(
            MessageId::new(session, 1),
            Role::User,
            SourceTag::History,
            "原文在归档里",
            5,
            1_700_000_000_000,
            LogicalClock::new(1),
        )
        .with_archive(nmoi_core::message::ContentForm::Pointer, reference.clone());
        storage
            .append_unit(session, &AtomicUnit::turn(message).unwrap())
            .unwrap();

        let copy = storage.copy_conversation(session, None).unwrap();
        let copied = storage.archive_file(copy, &reference);
        assert!(copied.exists(), "副本里没有归档文件：{}", copied.display());
        assert_eq!(std::fs::read_to_string(&copied).unwrap(), "第一轮的原文");
    }

    /// 欠着的索引（D322）：`note` 有三种状态——`NULL`（没问过）/ 空串（问过、没写成）/
    /// 有字（写成了）。判据只认中间那一种。
    #[test]
    fn pending_summaries_follows_the_library_not_memory() {
        use nmoi_core::session::HistoryStore;

        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("索引", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "一段很长的工具输出".to_string(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            2100,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();

        // 没问过：不算欠着（压缩写进来的那些归档就是这样）。
        assert!(HistoryStore::pending_summaries(&storage, session, 10)
            .unwrap()
            .is_empty());

        HistoryStore::archive_mark_pending(&mut storage, &reference).unwrap();
        let pending = HistoryStore::pending_summaries(&storage, session, 10).unwrap();
        assert_eq!(pending.len(), 1, "{pending:?}");
        assert_eq!(pending[0].rf, reference);

        HistoryStore::archive_set_note(&mut storage, &reference, "失败那次的构建日志").unwrap();
        assert!(
            HistoryStore::pending_summaries(&storage, session, 10)
                .unwrap()
                .is_empty(),
            "写进 note 之后就不该再算欠着"
        );
        // 索引只碰 note，内容还是那一份。
        let fetched = storage.fetch_archive(&reference).unwrap();
        assert_eq!(fetched.content, "一段很长的工具输出");
        assert_eq!(fetched.summary(), Some("失败那次的构建日志"));
    }

    /// 两种中断分开数（D323）：索引欠着几条、哪几条消息没说完。
    /// 这两样都只是列，展开请求时不看它们——标记不进上下文。
    #[test]
    fn interrupts_count_both_kinds_from_the_library() {
        use nmoi_core::session::HistoryStore;

        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("中断", "device-a", "default")
            .unwrap();
        assert_eq!(storage.interrupts(session).unwrap().summaries, 0);
        assert!(storage.interrupts(session).unwrap().incomplete.is_empty());

        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "原文".to_string(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            10,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();
        HistoryStore::archive_mark_pending(&mut storage, &reference).unwrap();

        let unfinished = Message::text(
            MessageId::new(session, 1),
            Role::Assistant,
            SourceTag::History,
            "说到一半",
            4,
            1_700_000_000_000,
            LogicalClock::new(1),
        )
        .mark_incomplete(true);
        storage
            .append_unit(session, &AtomicUnit::turn(unfinished).unwrap())
            .unwrap();

        let seen = storage.interrupts(session).unwrap();
        assert_eq!(seen.summaries, 1);
        assert_eq!(seen.incomplete.len(), 1, "{seen:?}");

        // 索引补上之后，摘要那一项归零；没说完那条**不归它管**，还在。
        HistoryStore::archive_set_note(&mut storage, &reference, "写好了").unwrap();
        let after = storage.interrupts(session).unwrap();
        assert_eq!(after.summaries, 0);
        assert_eq!(after.incomplete.len(), 1);
    }

    /// 补索引的时候不能把已有的索引擦掉：`archive_mark_pending` 只在 `note IS NULL` 时落空串。
    ///
    /// 否则每一轮都会重新降级同一段、把上一轮写好的索引清掉，然后整轮都在补同一批。
    #[test]
    fn marking_pending_never_erases_a_finished_summary() {
        use nmoi_core::session::HistoryStore;

        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("不擦", "device-a", "default")
            .unwrap();
        let entry = nmoi_core::archive::ArchiveEntry::new_redacted(
            "原文".to_string(),
            SourceTag::ToolResult,
            nmoi_core::archive::Origin::new(session, MessageId::new(session, 1), 0),
            10,
            1_700_000_000_000,
        );
        let reference = entry.rf.clone();
        storage.put_archive(session, entry).unwrap();
        HistoryStore::archive_mark_pending(&mut storage, &reference).unwrap();
        HistoryStore::archive_set_note(&mut storage, &reference, "写好了").unwrap();

        HistoryStore::archive_mark_pending(&mut storage, &reference).unwrap();
        assert_eq!(
            storage.fetch_archive(&reference).unwrap().summary(),
            Some("写好了")
        );
        assert!(HistoryStore::pending_summaries(&storage, session, 10)
            .unwrap()
            .is_empty());
    }

    /// 明文凭据扫描与脱敏（D553，P7.5 第 8 步）。
    ///
    /// 判据三条：
    /// 1. 脏的那几列都要报出来（正文 / 思考 / 块 / 版本 / 归档 / 设置）；
    /// 2. 一键脱敏**只换命中的那几段**，同一行里别的字一个不动；
    /// 3. 脱敏之后扫描干净，而且隔离区留着原件（用户想对照时还在）。
    #[test]
    fn plaintext_secrets_are_found_and_redacted_in_place() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();

        // 一条「令牌夹在正常文字中间」的消息：脱敏之后那两段话必须还在。
        //
        // 正文与思考都在 `message_parts` 里（v16 把 `messages` 上那三列删了），
        // 所以这里直接改块。
        let token = "ghp_1234567890abcdefghijABCDEFGHIJ";
        storage
            .conn
            .execute(
                "UPDATE message_parts SET body = ?1 WHERE message_id = ?2 AND kind = 'text'",
                rusqlite::params![
                    serde_json::json!({ "text": format!("这是我的配置，令牌是 {token}，后面还有话。") })
                        .to_string(),
                    message.to_string()
                ],
            )
            .unwrap();
        // 再插一个思考块：模型有时会把看到的凭据复述一遍。
        storage
            .conn
            .execute(
                "INSERT INTO message_parts(message_id, part_id, ord, kind, body)
                 VALUES (?1, 'p-think', 90, 'reasoning', ?2)",
                rusqlite::params![
                    message.to_string(),
                    serde_json::json!({ "text": format!("我看到它用了 {token}，然后照抄了一遍") })
                        .to_string()
                ],
            )
            .unwrap();
        // 工具结果里也放一份（最常见的那条路）。
        storage
            .conn
            .execute(
                "INSERT INTO message_parts(message_id, part_id, ord, kind, body)
                 VALUES (?1, 'p-tool', 91, 'tool', ?2)",
                rusqlite::params![
                    message.to_string(),
                    serde_json::json!({
                        "call_id": "c1",
                        "name": "shell",
                        "arguments": "{}",
                        "output": format!("$ curl -H 'Authorization: token {token}'"),
                        "status": "ok"
                    })
                    .to_string()
                ],
            )
            .unwrap();

        // ① 扫描：三处都要报出来，而且**只说类型、不带原文**。
        let report = validate::scan(&storage.conn).unwrap();
        let hits: Vec<&validate::Issue> = report
            .issues
            .iter()
            .filter(|issue| issue.code == validate::IssueCode::PlaintextSecret)
            .collect();
        assert_eq!(hits.len(), 3, "{:?}", report.summary());
        for issue in &hits {
            assert_eq!(issue.block, validate::Block::Secrets);
            assert_eq!(issue.severity, validate::Severity::Warning, "不阻塞开库");
            assert_eq!(issue.repair, validate::Repair::RedactSecrets);
            assert!(
                !issue.detail.contains(token),
                "报告里不能带原文（它自己也会被导出、被截图）：{}",
                issue.detail
            );
            assert!(
                issue.detail.contains("github_token"),
                "要说清是哪一类：{}",
                issue.detail
            );
        }

        // ② 脱敏：三处都改掉，而且**只改命中的那几段**。
        let recovery = heal::restore_defaults(&mut storage.conn, &report, None).unwrap();
        assert_eq!(recovery.recovered_count(), 3);

        let read_part = |part: &str| -> String {
            storage
                .conn
                .query_row(
                    "SELECT body FROM message_parts WHERE message_id = ?1 AND part_id = ?2",
                    rusqlite::params![message.to_string(), part],
                    |row| row.get(0),
                )
                .unwrap()
        };
        let content = read_part("p1");
        assert!(!content.contains(token), "令牌必须没了：{content}");
        assert!(
            content.contains("这是我的配置") && content.contains("后面还有话"),
            "同一行里别的字一个不动：{content}"
        );
        assert!(content.contains("[REDACTED:github_token]"), "{content}");

        let reasoning = read_part("p-think");
        assert!(!reasoning.contains(token), "{reasoning}");
        assert!(
            reasoning.contains("然后照抄了一遍"),
            "其余文字要留着：{reasoning}"
        );

        let tool = read_part("p-tool");
        assert!(!tool.contains(token), "{tool}");
        assert!(tool.contains("curl -H"), "命令行其余部分要留着：{tool}");
        assert!(tool.contains("\"call_id\""), "块的结构字段要留着：{tool}");

        // ③ 再扫一遍：干净了。
        let after = validate::scan(&storage.conn).unwrap();
        assert!(
            !after.summary().contains_key("plaintext_secret"),
            "脱敏之后不该再报：{:?}",
            after.summary()
        );
        // 隔离区留着原件：想对照"原来是什么"时还在。
        assert_eq!(heal::quarantine_count(&storage.conn).unwrap(), 3);
        // 会话本身没被删掉（脱敏不是隔离行）：那条消息还在库里。
        let left: i64 = storage
            .conn
            .query_row(
                "SELECT COUNT(*) FROM messages WHERE conv_id = ?1",
                [session.to_string()],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(left, 1, "脱敏不该删掉那一行");
    }

    /// 干净的内容不误报：一串 40 位 hex（commit sha）不是凭据。
    #[test]
    fn a_commit_sha_is_not_a_secret() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        // 正文在 `message_parts` 里（v16 删了 `messages.content`）。
        storage
            .conn
            .execute(
                "UPDATE message_parts SET body = ?1 WHERE message_id = ?2 AND kind = 'text'",
                rusqlite::params![
                    serde_json::json!({
                        "text": "commit 3f2a9c1e7b4d5a6f8e9d0c1b2a3f4e5d6c7b8a90 已经推上去了"
                    })
                    .to_string(),
                    unit.messages[0].id.to_string()
                ],
            )
            .unwrap();
        let report = validate::scan(&storage.conn).unwrap();
        assert!(
            !report.summary().contains_key("plaintext_secret"),
            "sha 不是凭据：{:?}",
            report.summary()
        );
        assert_eq!(storage.load_units(session).unwrap().len(), 1);
    }

    /// 不存在的会话复制不了：静默建出一个空会话比报错更难查。
    #[test]
    fn copy_conversation_refuses_unknown_session() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let stranger = nmoi_core::ids::SessionId::new();
        let refused = storage.copy_conversation(stranger, None);
        assert!(refused.is_err());
    }

    /// 附件跟着副本走（D552）：图与文件都要在新会话目录下落一份，
    /// 而且副本里那条消息能按自己的 id 读到它。
    ///
    /// 这一条钉的是"复制完之后副本能自己活着"——不搬字节的话，副本里那条消息还在、
    /// 图没了，界面上是一块空框，而原件里那张好好的。
    #[test]
    fn copy_conversation_brings_attachments_along() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();

        let png = vec![0x89u8, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3];
        let image_id = storage
            .put_attachment(session, &message, "image/png", &png)
            .unwrap();
        let file_id = storage
            .put_file_attachment(
                session,
                &message,
                "笔记.txt",
                "text/plain",
                "正文".as_bytes(),
            )
            .unwrap();

        let copy = storage.copy_conversation(session, None).unwrap();

        // 副本里那一条带着两份附件，id 是新的（同一行主键不能被两条会话抢）。
        let listed = storage.attachments_of(copy).unwrap();
        assert_eq!(listed.len(), 2, "{listed:?}");
        let copied_image = listed
            .iter()
            .find(|info| info.kind == "image")
            .expect("副本里少了那张图");
        assert_ne!(copied_image.id, image_id, "附件 id 必须换新的");
        assert_eq!(copied_image.message.session(), copy);

        // 字节读得回来，而且落在副本自己的目录下。
        let (mime, read_back) = storage.attachment(&copied_image.id).unwrap();
        assert_eq!(mime, "image/png");
        assert_eq!(read_back, png);
        let path = copied_image.path.clone().expect("新附件必须有路径");
        assert!(
            path.contains(&copy.to_string()),
            "副本的附件要落在副本目录下：{path}"
        );

        // 文件那一份也搬了：相对路径按 `/chat/attachments/<名>` 算得出来。
        let files = storage.files_for(&MessageId::new(copy, 1)).unwrap();
        assert_eq!(files.len(), 1, "{files:?}");
        assert_eq!(files[0].name, "笔记.txt");
        assert!(files[0].relative.starts_with("attachments/"), "{files:?}");
        assert_ne!(files[0].id, file_id);

        // 原件一个字节没动。
        assert_eq!(storage.attachments_of(session).unwrap().len(), 2);
        assert_eq!(storage.attachment(&image_id).unwrap().1, png);
    }

    /// 只复制选中的那几条（D552）：中间隔着的不要，序号重排成 1..N。
    #[test]
    fn copy_messages_takes_only_the_picked_ones() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let session = storage
            .create_conversation("节选", "device-a", "default")
            .unwrap();
        let mut ids = Vec::new();
        for seq in 1..=4u64 {
            let id = MessageId::new(session, seq);
            let message = Message::text(
                id.clone(),
                Role::User,
                SourceTag::History,
                format!("第 {seq} 条"),
                2,
                1_700_000_000_000 + seq as i64,
                LogicalClock::new(seq),
            );
            storage
                .append_unit(session, &AtomicUnit::turn(message).unwrap())
                .unwrap();
            ids.push(id);
        }

        // 选第 2、第 4 条：中间第 3 条不该跟过去。
        let outcome = storage
            .copy_messages(session, vec![ids[1].clone(), ids[3].clone()], None)
            .unwrap();
        assert_eq!(outcome.units, 2);
        assert!(outcome.title.ends_with("节选"), "{}", outcome.title);

        let copied = storage.load_units(outcome.session).unwrap();
        assert_eq!(copied.len(), 2, "只要两条");
        let texts: Vec<String> = copied.iter().map(|u| u.messages[0].content()).collect();
        assert_eq!(texts, vec!["第 2 条".to_string(), "第 4 条".to_string()]);

        // 序号重排成 1、2：留着原来的 2 与 4 会跳号。
        let seqs: Vec<u64> = copied.iter().map(|u| u.id.seq()).collect();
        assert_eq!(seqs, vec![1, 2], "节选要重排号");
        assert_eq!(copied[0].messages[0].id.seq(), 1);
        assert_eq!(copied[1].messages[0].id.seq(), 2);
        // 时钟跟着重排：L3 的单调检查按 seq 顺序比，跳号的时钟会被判成坏数据。
        assert_eq!(copied[0].messages[0].logical_clock, LogicalClock::new(1));
        assert_eq!(copied[1].messages[0].logical_clock, LogicalClock::new(2));

        // 原件四条一条没少。
        assert_eq!(storage.load_units(session).unwrap().len(), 4);

        // 同一条给两次只算一次。
        let twice = storage
            .copy_messages(session, vec![ids[0].clone(), ids[0].clone()], None)
            .unwrap();
        assert_eq!(twice.units, 1);

        // 一条都没给：报错，不建一个空会话。
        assert!(storage.copy_messages(session, Vec::new(), None).is_err());
        // 勾中的那条已经被删了：报错，不静默少一条。
        let gone = MessageId::new(session, 99);
        assert!(storage.copy_messages(session, vec![gone], None).is_err());
    }

    /// 节选里带图片：字节也要落到副本目录下（与整条复制同一条路）。
    #[test]
    fn copy_messages_brings_the_attachment_of_a_picked_message() {
        let dir = tempfile::tempdir().unwrap();
        let mut storage = open_ready(&dir.path().join("app.db"));
        let (session, unit) = seed(&mut storage);
        let message = unit.messages[0].id.clone();
        let bytes = vec![9u8, 8, 7, 6];
        storage
            .put_attachment(session, &message, "image/jpeg", &bytes)
            .unwrap();

        let outcome = storage
            .copy_messages(session, vec![message.clone()], Some("只要这一条"))
            .unwrap();
        let listed = storage.attachments_of(outcome.session).unwrap();
        assert_eq!(listed.len(), 1, "{listed:?}");
        let (mime, read_back) = storage.attachment(&listed[0].id).unwrap();
        assert_eq!(mime, "image/jpeg");
        assert_eq!(read_back, bytes);
    }
}
