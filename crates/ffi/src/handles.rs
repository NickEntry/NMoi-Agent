//! 句柄表：整数 id → `Storage` / `Workspace`（D54）。
//!
//! 为什么不是裸指针：UI 是多线程的，"后台任务拿着已经关掉的句柄回来"必然发生。
//! 裸指针在那一步是 use-after-free（整个 App 崩）；整数 id 查一次表，返回
//! `invalid_handle`，UI 弹一句"这个会话已经关了"就够了。
//!
//! id **单调递增、永不复用**：复用会把"旧 id 指向新对象"变成静默错误——拿着旧句柄去写，
//! 写进了别的会话，而且一切看起来正常。这种 bug 只能靠翻日志查。
//!
//! # 两把锁，不是一个（D568 / 审查 R-08）
//!
//! 原来表是 `Mutex<BTreeMap<u64, Entry>>`，而且**闭包在持锁期间执行**。那有两个代价：
//!
//! 1. **全局串行**：一次全库体检（`scan_blocks` + `repair_issues`）会把别的会话的
//!    打开/读写全挡住——它们只是要读一个设置项；
//! 2. **不可重入**：`with_*` 的闭包里再调 `with_*` 会自己等自己。以前靠注释约束，
//!    而注释拦不住将来的人。
//!
//! 现在分成两层：
//!
//! ```text
//! table: Mutex<BTreeMap<u64, Arc<Handle>>>     ← 只在"查表 / 增删"时持有，毫秒级
//! Handle: Mutex<Entry>                          ← 只在"用这一条"时持有
//! ```
//!
//! 好处：
//!
//! - 不同句柄**可以并发**（A 会话体检不再挡住 B 会话读设置）；
//! - 同一个句柄仍然串行（`Storage` 要 `&mut`，两个线程同时进去是不安全的）；
//! - **锁内不再执行用户代码**，所以"闭包里再调 `with_*`"只要不是同一个 id 就不会死锁
//!   （同一个 id 会——那是真的递归使用同一条连接，本来就该避免）。
//!
//! 闭包拿到的是 `&mut Storage`，它活在这个句柄锁的临界区里。**不要把它存出去**：
//! 那个引用活不过 `with_*` 这一趟。

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use nmoi_core::workspace::Workspace;
use nmoi_storage::Storage;

use crate::icons::IconPacks;
use crate::json::{FfiError, FfiResult};

pub(crate) enum Entry {
    /// 存储句柄**永远不会被取走**（D89）。一轮要跑自己的连接，就再开一条（WAL），
    /// 而不是把这一格腾空——腾空会让同一个库上的所有调用吃 `busy`，
    /// 于是 A 会话在跑，B 会话连列表都刷不了。
    ///
    /// 括号里是**这个库被借了几次**（D539）。开一次库要 500 ms 上下（`quick_check` +
    /// 结构级扫描），而进一个会话要读十几次——每次各自 open/close 就是十几次重复劳动。
    /// 所以同一路径只留一条连接，`open` 命中就 +1、`close` 就 -1，减到 0 才真关。
    Storage(Box<Storage>, usize),
    Workspace(Box<Workspace>),
    /// 图标包根目录 + 已加载的包（D105）。
    ///
    /// 以前注释写着"它不持有存储句柄：句柄表是一把全局锁，跨类型嵌套调用会自己等自己"。
    /// 现在表锁只护查表，所以那句话不再成立——但**仍然不要**让图标句柄去持有存储句柄：
    /// 两条句柄锁会形成"谁先谁后"的顺序问题，而这一层没有任何需要它的理由。
    Icons(Box<IconPacks>),
}

/// 一条句柄。`Arc` 让"查表"与"使用"可以分开：表锁里只 clone 一个 `Arc`，
/// 真正的操作在表锁之外、这个 `Mutex` 里面。
type Handle = Mutex<Entry>;

fn table() -> &'static Mutex<BTreeMap<u64, Arc<Handle>>> {
    static TABLE: OnceLock<Mutex<BTreeMap<u64, Arc<Handle>>>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(BTreeMap::new()))
}

/// 中毒的锁照用：表里的不变量只有"某个 id 存不存在"，而插入/删除是 `BTreeMap` 的单次操作，
/// 半截状态不存在。把中毒当成"以后都不能用"反而更糟。
fn lock() -> MutexGuard<'static, BTreeMap<u64, Arc<Handle>>> {
    table()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// 同上，给单条句柄用。
fn lock_handle(handle: &Handle) -> MutexGuard<'_, Entry> {
    handle
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn next_id() -> u64 {
    static NEXT: AtomicU64 = AtomicU64::new(1);
    NEXT.fetch_add(1, Ordering::Relaxed)
}

/// 表里现在有几格（0.16c 的资源回归用它做判据）。
///
/// 只给测试看：句柄**配不配对**在界面上看不出来，漏一个的表现是"用着用着变慢"，
/// 而那已经晚了。这里要的是一个能直接断言的数。
#[doc(hidden)]
pub fn handle_count() -> usize {
    lock().len()
}

/// 放进表里并返回 `(id, 是否复用了已有的那条)`（D539）。
pub(crate) fn insert_storage_counted(storage: Storage) -> (u64, bool) {
    let path = storage.path().to_path_buf();
    let mut guard = lock();
    // 同一路径已经开着：**不新开一条**，把那个句柄的计数 +1 还回去。
    // 用路径而不是"上一次的句柄"：调用方是各自独立的，谁也不该知道别人开到哪一步。
    let existing = guard.iter().find_map(|(id, handle)| {
        // 这里要看那条句柄的内容，所以要短暂拿一下它的锁。
        // **顺序固定：表锁 → 句柄锁**。反过来会在两个线程同时"查表又查句柄"时死锁。
        let entry = lock_handle(handle);
        match &*entry {
            Entry::Storage(storage, _) => (storage.path() == path.as_path()).then_some(*id),
            _ => None,
        }
    });
    if let Some(id) = existing {
        // 计数要在**拿到那条句柄的锁之后**改：上面那次已经释放了，这里再拿一次。
        if let Some(handle) = guard.get(&id) {
            if let Entry::Storage(_, refs) = &mut *lock_handle(handle) {
                *refs += 1;
            }
        }
        return (id, true);
    }
    let id = next_id();
    guard.insert(
        id,
        Arc::new(Mutex::new(Entry::Storage(Box::new(storage), 1))),
    );
    (id, false)
}

/// 这个路径的库**已经开着**就 +1 并返回句柄（D624）。
///
/// 要在 `Storage::open` **之前**查：开一次库要跑 `quick_check` + 结构级扫描，
/// 而进一个会话要读十几次——以前复用发生在最贵的那一步之后，等于白复用。
pub(crate) fn reuse_storage_by_path(path: &str) -> Option<u64> {
    let target = PathBuf::from(path);
    let mut guard = lock();
    let existing = guard.iter().find_map(|(id, handle)| {
        let entry = lock_handle(handle);
        match &*entry {
            Entry::Storage(storage, _) => (storage.path() == target.as_path()).then_some(*id),
            _ => None,
        }
    });
    let id = existing?;
    if let Some(handle) = guard.get(&id) {
        if let Entry::Storage(_, refs) = &mut *lock_handle(handle) {
            *refs += 1;
        }
    }
    Some(id)
}

pub(crate) fn insert_icons(packs: IconPacks) -> u64 {
    let id = next_id();
    lock().insert(id, Arc::new(Mutex::new(Entry::Icons(Box::new(packs)))));
    id
}

pub(crate) fn insert_workspace(workspace: Workspace) -> u64 {
    let id = next_id();
    lock().insert(
        id,
        Arc::new(Mutex::new(Entry::Workspace(Box::new(workspace)))),
    );
    id
}

/// 关掉一个存储句柄。类型不对或已经关过都返回 `false`——**关闭是幂等的**，
/// 清理路径（App 退出、会话删除）不该因为重复关闭而报错。
pub(crate) fn remove_icons(id: u64) -> bool {
    let mut guard = lock();
    if matches!(guard.get(&id), Some(handle) if matches!(&*lock_handle(handle), Entry::Icons(_))) {
        guard.remove(&id);
        true
    } else {
        false
    }
}

pub(crate) fn remove_storage(id: u64) -> bool {
    let mut guard = lock();
    // 一轮不再"借走"句柄（D89）：它握着自己的连接，删句柄只是"以后查不到"，
    // 不影响那一轮继续跑完。
    //
    // 计数（D539）：还有别人借着就不真关，只减一。减到 0 才把这一格摘掉。
    // 判据是"关两次不会把别人的连接关掉"——重复关闭仍然返回 `true`（幂等）。
    let Some(handle) = guard.get(&id) else {
        return false;
    };
    let mut entry = lock_handle(handle);
    match &mut *entry {
        Entry::Storage(_, refs) => {
            if *refs > 1 {
                *refs -= 1;
                return true;
            }
            // 先放掉句柄锁再删表项：反过来（持着句柄锁去动表）会破坏
            // "表锁 → 句柄锁"这个固定顺序。
            drop(entry);
            guard.remove(&id);
            true
        }
        _ => false,
    }
}

pub(crate) fn remove_workspace(id: u64) -> bool {
    let mut guard = lock();
    if matches!(guard.get(&id), Some(handle) if matches!(&*lock_handle(handle), Entry::Workspace(_)))
    {
        guard.remove(&id);
        true
    } else {
        false
    }
}

pub(crate) fn with_storage<R>(
    id: u64,
    body: impl FnOnce(&mut Storage) -> FfiResult<R>,
) -> FfiResult<R> {
    let handle = {
        let guard = lock();
        match guard.get(&id) {
            Some(handle) => Arc::clone(handle),
            None => return Err(invalid(id)),
        }
    };
    let mut entry = lock_handle(&handle);
    match &mut *entry {
        Entry::Storage(storage, _) => body(storage.as_mut()),
        _ => Err(FfiError::new(
            "invalid_handle",
            format!("句柄 {id} 不是存储句柄"),
        )),
    }
}

/// 存储句柄对应的库文件路径。
///
/// 一轮要开自己的独立连接（D89），就得知道库在哪儿；路径只有 `Storage` 知道，
/// 而它住在句柄表里。这个调用很短（只读一个 `PathBuf`）。
pub(crate) fn storage_path(id: u64) -> FfiResult<PathBuf> {
    with_storage(id, |storage| Ok(storage.path().to_path_buf()))
}

pub(crate) fn with_workspace<R>(
    id: u64,
    body: impl FnOnce(&Workspace) -> FfiResult<R>,
) -> FfiResult<R> {
    let handle = {
        let guard = lock();
        match guard.get(&id) {
            Some(handle) => Arc::clone(handle),
            None => return Err(invalid(id)),
        }
    };
    let mut entry = lock_handle(&handle);
    match &mut *entry {
        Entry::Workspace(workspace) => body(workspace.as_ref()),
        _ => Err(FfiError::new(
            "invalid_handle",
            format!("句柄 {id} 不是工作区句柄"),
        )),
    }
}

pub(crate) fn with_icons<T>(
    id: u64,
    body: impl FnOnce(&mut IconPacks) -> FfiResult<T>,
) -> FfiResult<T> {
    let handle = {
        let guard = lock();
        match guard.get(&id) {
            Some(handle) => Arc::clone(handle),
            None => return Err(invalid(id)),
        }
    };
    let mut entry = lock_handle(&handle);
    match &mut *entry {
        Entry::Icons(packs) => body(packs),
        _ => Err(FfiError::new(
            "invalid_handle",
            format!("图标句柄 {id} 不存在"),
        )),
    }
}

fn invalid(id: u64) -> FfiError {
    FfiError::new(
        "invalid_handle",
        format!("句柄 {id} 不存在或已释放（句柄不复用，拿到旧的只能重新打开）"),
    )
}

/// 给 `nmoi_capabilities_json` 与测试用：当前活着的句柄数，按类型分开。
pub(crate) fn live_counts() -> (usize, usize) {
    let guard = lock();
    let mut storage = 0;
    let mut workspace = 0;
    for handle in guard.values() {
        // 与 `insert_storage_counted` 同一个顺序：表锁 → 句柄锁。
        match &*lock_handle(handle) {
            Entry::Storage(_, _) => storage += 1,
            Entry::Workspace(_) => workspace += 1,
            // 图标句柄不计入这个二元组：它的用途是"存储/工作区还活着几个"，
            // 改签名会把调用点全拖下水，而这里没有要用图标计数的场景
            Entry::Icons(_) => {}
        }
    }
    (storage, workspace)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, AtomicUsize};
    use std::time::{Duration, Instant};

    /// 两条句柄必须能**同时**进去（D568 / 审查 R-08）。
    ///
    /// 以前表是一把全局锁、闭包在锁内跑：A 在里面睡一会儿，B 就完全进不来。
    /// 一次全库体检会把别的会话的读写全挡住，而它们只是要读一个设置项。
    ///
    /// 判据用"第二个线程能不能在第一个还没出来时就进去"，不用耗时：
    /// 耗时会被 CI 的机器负载带偏，而"进得去/进不去"是二值的。
    #[test]
    fn two_handles_can_be_used_at_the_same_time() {
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let a = insert_workspace(Workspace::open(dir_a.path()).unwrap());
        let b = insert_workspace(Workspace::open(dir_b.path()).unwrap());

        let inside = Arc::new(AtomicUsize::new(0));
        let overlapped = Arc::new(AtomicBool::new(false));
        let release = Arc::new(AtomicBool::new(false));

        let spawn = |id: u64| {
            let inside = Arc::clone(&inside);
            let overlapped = Arc::clone(&overlapped);
            let release = Arc::clone(&release);
            std::thread::spawn(move || {
                with_workspace(id, |_| {
                    // 进来就 +1；如果这时候已经有人在了，说明两条句柄真的并发了。
                    if inside.fetch_add(1, Ordering::SeqCst) > 0 {
                        overlapped.store(true, Ordering::SeqCst);
                    }
                    // 等对方进来（或者超时）：不这么做的话，先到的那个可能
                    // 在对方还没开始就出去了，测试会假阴性。
                    let deadline = Instant::now() + Duration::from_secs(3);
                    while !release.load(Ordering::SeqCst) && Instant::now() < deadline {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    inside.fetch_sub(1, Ordering::SeqCst);
                    Ok(())
                })
                .unwrap();
            })
        };

        let first = spawn(a);
        let second = spawn(b);
        // 给两条线程足够时间重叠；然后放行。
        std::thread::sleep(Duration::from_millis(200));
        let saw_overlap = overlapped.load(Ordering::SeqCst);
        release.store(true, Ordering::SeqCst);
        first.join().unwrap();
        second.join().unwrap();

        assert!(
            saw_overlap,
            "两条不同的句柄没能同时在用——表锁还在护着闭包（R-08 没修好）"
        );
        remove_workspace(a);
        remove_workspace(b);
    }

    /// 同一条句柄必须**串行**：`Storage` 要 `&mut`，两个线程同时进去是不安全的。
    ///
    /// 这一条是上一条的边界——只证明"能并发"而不证明"该串行的还串行"，
    /// 等于用一个新的数据竞争换掉了一个性能问题。
    #[test]
    fn the_same_handle_is_still_serialised() {
        let dir = tempfile::tempdir().unwrap();
        let id = insert_workspace(Workspace::open(dir.path()).unwrap());

        let inside = Arc::new(AtomicUsize::new(0));
        let overlapped = Arc::new(AtomicBool::new(false));
        let spawn = || {
            let inside = Arc::clone(&inside);
            let overlapped = Arc::clone(&overlapped);
            std::thread::spawn(move || {
                with_workspace(id, |_| {
                    if inside.fetch_add(1, Ordering::SeqCst) > 0 {
                        overlapped.store(true, Ordering::SeqCst);
                    }
                    std::thread::sleep(Duration::from_millis(60));
                    inside.fetch_sub(1, Ordering::SeqCst);
                    Ok(())
                })
                .unwrap();
            })
        };
        let first = spawn();
        let second = spawn();
        first.join().unwrap();
        second.join().unwrap();

        assert!(
            !overlapped.load(Ordering::SeqCst),
            "同一条句柄被两个线程同时用上了——`&mut Storage` 的前提没了"
        );
        remove_workspace(id);
    }

    /// 句柄被摘掉之后，`with_*` 要报 `invalid_handle`，不能 panic、不能挂住。
    #[test]
    fn a_removed_handle_is_reported_not_panicked() {
        let dir = tempfile::tempdir().unwrap();
        let id = insert_workspace(Workspace::open(dir.path()).unwrap());
        assert!(remove_workspace(id));
        let error = with_workspace(id, |_| Ok(())).expect_err("该报 invalid_handle");
        assert_eq!(error.kind, "invalid_handle");
        // 重复关闭是幂等的（清理路径会重复调）。
        assert!(!remove_workspace(id));
    }

    /// 类型不对时说清是哪一种，而不是笼统的"句柄无效"。
    #[test]
    fn a_wrong_kind_names_the_expected_kind() {
        let dir = tempfile::tempdir().unwrap();
        let id = insert_workspace(Workspace::open(dir.path()).unwrap());
        let error = with_storage(id, |_| Ok(())).expect_err("该报类型不对");
        assert!(
            error.message.contains("不是存储句柄"),
            "错误要说清类型：{}",
            error.message
        );
        remove_workspace(id);
    }
}
