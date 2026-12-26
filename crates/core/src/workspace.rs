//! 工作区文件工具（用户需求：读写、查找、看目录、搜索、编辑；不依赖容器）。
//!
//! 设计要点：
//!
//! 1. **路径只能落在根目录内**。绝对路径、`..` 逃逸、指向外部的符号链接一律拒绝。
//!    读写走 [`secure`]：从根 fd 逐段 `openat(O_NOFOLLOW)`，不是"canonicalize 判完再动手"。
//! 2. **读取默认按预算截断**，且截断必须"说出来"：返回 `truncated` 与剩余行数，
//!    模型才知道该继续读还是换工具。
//! 3. **超长单行单独处理**：不静默丢，保留头部 + 标记原始字节数，并记进 `long_lines`，
//!    调用方可以按行跳读，或者显式全量读。
//! 4. **`force_full` 优先级最高**：忽略行数、字节、单行与二进制限制。
//!    这是用户明确要的逃生口——代价由调用方承担（可能把整个大文件塞进上下文）。
//!    但它**不放开** [`HARD_FILE_CAP`]：那个上限管的是"一次读进多少内存"，
//!    放开的后果是进程被 OOM 杀掉，而不是"多吐一点内容"。

use std::collections::HashMap;
use std::fs;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};

/// 默认最多返回 2000 行。
pub const DEFAULT_MAX_LINES: usize = 2_000;
/// 单行超过 4 KiB 就截断并在结果里标记。
pub const DEFAULT_MAX_LINE_BYTES: usize = 4_000;
/// 单次读取默认最多 256 KiB。
pub const DEFAULT_MAX_BYTES: usize = 256 * 1024;
/// 非全量读取时的文件大小上限（64 MiB）。超过就拒绝，避免一次读爆内存。
pub const HARD_FILE_CAP: u64 = 64 * 1024 * 1024;

/// 一次调用最多吐多少字节（D343）。
///
/// **`force_full` 也绕不过它**：那个参数是"别按默认的行数/单行上限截断"，
/// 不是"把整个文件塞进上下文"。4.5 MB 的 txt 一次吐 10 万字，六次就把窗口撑爆——
/// 而撑爆之后要撤回的正是这一段，代价比一开始就分页大得多。
///
/// 48 KB ≈ 中文 1.6 万字、英文 4.8 万字符；一页的量级。
pub const MAX_BURST_BYTES: usize = 48 * 1024;
/// 递归查找的最大深度。
pub const MAX_WALK_DEPTH: usize = 20;

/// 默认跳过的目录：版本库、依赖、构建产物。
pub const DEFAULT_SKIP_DIRS: &[&str] = &[
    ".git",
    ".hg",
    ".svn",
    "node_modules",
    "target",
    ".venv",
    "venv",
    "__pycache__",
    "dist",
    "build",
];

#[derive(Debug, Clone)]
pub struct Workspace {
    root: PathBuf,
    /// 根目录的 fd。读写都从它出发逐段 `openat`。
    ///
    /// 为什么留一个 fd 而不是每次按路径打开：容器与 App 同 UID，模型可以 `ln -s`。
    /// 按路径"先 canonicalize 判断、再 open"中间有一个窗口，窗口里把某一段换成链接，
    /// 第二次打开就跑到根外去了（审查报告第 2 条）。持有 fd 之后，
    /// 每一段都是相对上一段打开的，路径里根本没有"重新解析"的机会。
    ///
    /// 非 Unix 上不需要：那一边没有 `openat`，`secure` 是另一份按路径的实现，
    /// 留着这个字段只会是一条"从未读过"的警告。
    #[cfg(unix)]
    root_fd: std::sync::Arc<fs::File>,
}

impl Workspace {
    /// 打开（必要时创建）工作区根目录。根目录会被 canonicalize。
    pub fn open(root: impl AsRef<Path>) -> Result<Self, WorkspaceError> {
        let root = root.as_ref();
        fs::create_dir_all(root)?;
        let canonical = fs::canonicalize(root)?;
        #[cfg(unix)]
        let root_fd = std::sync::Arc::new(secure::open_root(&canonical)?);
        Ok(Self {
            root: canonical,
            #[cfg(unix)]
            root_fd,
        })
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    /// 把相对路径解析成绝对路径，并保证不越界。
    pub fn resolve(&self, relative: &str) -> Result<PathBuf, WorkspaceError> {
        if relative.trim().is_empty() {
            return Err(WorkspaceError::EmptyPath);
        }
        let path = Path::new(relative);
        if path.is_absolute() {
            return Err(WorkspaceError::OutsideRoot {
                path: relative.to_string(),
            });
        }
        let mut out = self.root.clone();
        for component in path.components() {
            match component {
                Component::Normal(part) => out.push(part),
                Component::CurDir => {}
                Component::ParentDir => {
                    if !out.pop() || !out.starts_with(&self.root) {
                        return Err(WorkspaceError::OutsideRoot {
                            path: relative.to_string(),
                        });
                    }
                }
                Component::RootDir | Component::Prefix(_) => {
                    return Err(WorkspaceError::OutsideRoot {
                        path: relative.to_string(),
                    })
                }
            }
        }
        Ok(out)
    }

    /// 已存在路径的越界检查（符号链接可能指向根目录外）。
    fn ensure_inside(&self, path: &Path) -> Result<(), WorkspaceError> {
        let canonical = fs::canonicalize(path)?;
        if !canonical.starts_with(&self.root) {
            return Err(WorkspaceError::OutsideRoot {
                path: path.display().to_string(),
            });
        }
        Ok(())
    }

    /// 写之前的越界检查（D555 / 审查 F-01）——**只在非 Unix 上用**。
    ///
    /// Unix 上这一层已经不需要了：写走 [`secure`] 的 fd 链，最后一段是
    /// `openat(O_NOFOLLOW)`，链接根本打不开，不存在"检查完再动手"的那个窗口。
    /// 留着是因为非 Unix 那边没有 `openat`，只能按路径判断。
    #[cfg(not(unix))]
    fn ensure_writable(&self, path: &Path) -> Result<(), WorkspaceError> {
        if let Ok(meta) = fs::symlink_metadata(path) {
            if meta.file_type().is_symlink() {
                return Err(WorkspaceError::OutsideRoot {
                    path: path.display().to_string(),
                });
            }
        }
        match path.parent() {
            Some(parent) if parent != self.root.as_path() => self.ensure_inside(parent),
            // 根目录本身一定在根内：`canonicalize(root) == root`。
            _ => Ok(()),
        }
    }

    /// 建目录前的检查：**先验证再创建**——同样只在非 Unix 上用（见上）。
    #[cfg(not(unix))]
    fn ensure_creatable(&self, path: &Path) -> Result<(), WorkspaceError> {
        if let Ok(meta) = fs::symlink_metadata(path) {
            if meta.file_type().is_symlink() {
                return Err(WorkspaceError::OutsideRoot {
                    path: path.display().to_string(),
                });
            }
        }
        let mut probe = path;
        while !probe.exists() {
            match probe.parent() {
                Some(parent) => probe = parent,
                None => break,
            }
        }
        if probe == self.root.as_path() {
            return Ok(());
        }
        self.ensure_inside(probe)
    }

    pub fn read_file(
        &self,
        relative: &str,
        options: &ReadOptions,
    ) -> Result<ReadResult, WorkspaceError> {
        let _ = self.resolve(relative)?;
        // 从根 fd 逐段 `openat(O_NOFOLLOW)`，同一个 fd 上再 `fstat` 判类型：
        // 判"是不是普通文件"与"打开"是同一个对象，中间没有可被换掉的窗口。
        // `O_NONBLOCK` 让 FIFO 立刻返回而不是挂住整条会话（审查报告第 2 条）。
        let (mut file, size) = secure::open_read(self, relative)?;

        // `force_full` 不放开这个上限：它管的是"一次读进多少内存"。
        // 放开的后果是进程被 OOM 杀掉（Rust 分配失败是 abort，FFI 的 catch_unwind 接不住），
        // 而不是"多吐一点内容"。
        if size > HARD_FILE_CAP {
            return Err(WorkspaceError::FileTooLarge {
                path: relative.to_string(),
                bytes: size,
                cap: HARD_FILE_CAP,
            });
        }

        // 硬限 `take(cap + 1)`：文件在 `fstat` 之后继续变大也不会读超，
        // 读满 `cap + 1` 就说明它已经超过上限了。
        let mut bytes = Vec::with_capacity(size.min(HARD_FILE_CAP) as usize);
        let read = (&mut file)
            .take(HARD_FILE_CAP + 1)
            .read_to_end(&mut bytes)
            .map_err(|error| match error.kind() {
                std::io::ErrorKind::NotFound => WorkspaceError::NotFound {
                    path: relative.to_string(),
                },
                _ => WorkspaceError::Io(error),
            })?;
        if read as u64 > HARD_FILE_CAP {
            return Err(WorkspaceError::FileTooLarge {
                path: relative.to_string(),
                bytes: read as u64,
                cap: HARD_FILE_CAP,
            });
        }

        let total_bytes = bytes.len() as u64;
        let binary = bytes.contains(&0);
        if binary && !options.force_full {
            return Err(WorkspaceError::BinaryFile {
                path: relative.to_string(),
            });
        }
        let lossy = std::str::from_utf8(&bytes).is_err();
        let text = String::from_utf8_lossy(&bytes).into_owned();

        let total_lines = text.lines().count();
        // `force_full` 不再把起始行重置成 1：它现在的意思是"别按默认上限截断"，
        // 而分页读到第二页时必须能接着往下（D343）。
        let start_line = options.start_line.max(1);
        let mut out = String::new();
        let mut returned_lines = 0usize;
        let mut returned_bytes = 0usize;
        let mut long_lines = Vec::new();
        let mut truncation: Option<Truncation> = None;

        for (index, raw_line) in text.split_inclusive('\n').enumerate() {
            let line_no = index + 1;
            if line_no < start_line {
                continue;
            }
            if !options.force_full && returned_lines >= options.max_lines {
                truncation = Some(Truncation {
                    reason: TruncationReason::LineLimit,
                    remaining_lines: total_lines.saturating_sub(returned_lines + start_line - 1),
                    remaining_bytes: total_bytes.saturating_sub(returned_bytes as u64),
                });
                break;
            }

            let mut piece = raw_line.to_string();
            if !options.force_full && raw_line.len() > options.max_line_bytes {
                let kept = truncate_utf8(raw_line, options.max_line_bytes);
                let kept_bytes = kept.len();
                piece = format!(
                    "{kept}… [单行过长：{} 字节，已截断到 {} 字节；需要全文用 force_full=true]",
                    raw_line.len(),
                    kept_bytes
                );
                long_lines.push(LongLine {
                    line: line_no,
                    bytes: raw_line.len(),
                    kept_bytes,
                });
            }

            if !options.force_full
                && returned_lines > 0
                && returned_bytes + piece.len() > options.max_bytes
            {
                truncation = Some(Truncation {
                    reason: TruncationReason::ByteLimit,
                    remaining_lines: total_lines.saturating_sub(returned_lines + start_line - 1),
                    remaining_bytes: total_bytes.saturating_sub(returned_bytes as u64),
                });
                break;
            }

            // 硬上限，`force_full` 也绕不过（D343）：一条工具结果大到能撑爆上下文时，
            // 撤回它的代价比一开始就分页大得多。
            if returned_lines > 0 && returned_bytes + piece.len() > MAX_BURST_BYTES {
                truncation = Some(Truncation {
                    reason: TruncationReason::BurstLimit,
                    remaining_lines: total_lines.saturating_sub(returned_lines + start_line - 1),
                    remaining_bytes: total_bytes.saturating_sub(returned_bytes as u64),
                });
                break;
            }

            if options.numbered {
                out.push_str(&format!("{:>6}| ", line_no));
            }
            out.push_str(&piece);
            returned_lines += 1;
            returned_bytes += piece.len();
        }

        let hint = build_hint(
            options,
            total_lines,
            start_line,
            returned_lines,
            &long_lines,
            truncation.as_ref(),
        );

        Ok(ReadResult {
            path: relative.to_string(),
            content: out,
            total_lines,
            total_bytes,
            returned_lines,
            truncated: truncation.is_some(),
            truncation,
            long_lines,
            lossy,
            hint,
        })
    }

    /// 建目录（父目录一起建）。目录**已经存在**时返回 `AlreadyExists`，不是成功——
    /// 界面上"新建文件夹"点了没反应，比报一句"已经有了"更让人困惑。
    pub fn make_dir(&self, relative: &str) -> Result<WriteResult, WorkspaceError> {
        let _ = self.resolve(relative)?;
        // 逐段 `mkdirat`：每一段都是相对上一段的 fd 建的，所以中间那段被换成链接时
        // 当场失败，而不是"先在根外造出目录，再报错"（D555）。
        secure::create_dir(self, relative)?;
        Ok(WriteResult {
            path: relative.to_string(),
            bytes: 0,
        })
    }

    /// 改名 / 移动。**只在根内**：`to` 越界与 `relative` 越界同样拒绝。
    ///
    /// 目标已存在时拒绝，不覆盖：改名撞上一个同名文件，覆盖掉的那一份没人能找回来。
    pub fn rename_entry(&self, relative: &str, to: &str) -> Result<RenameResult, WorkspaceError> {
        let _ = self.resolve(relative)?;
        let _ = self.resolve(to)?;
        // `renameat` 两端的目录 fd 都是逐段走出来的：目标路径里若有一段是链接，
        // 当场拒绝，不会把文件搬进链接指向的地方。
        secure::rename(self, relative, to)?;
        Ok(RenameResult {
            from: relative.to_string(),
            to: to.to_string(),
        })
    }

    /// 删一个文件或一整棵目录。
    ///
    /// **不跟随符号链接**：目录里指向外面的链接删掉的是链接本身，不是它指向的东西。
    /// 返回删掉的条目数，界面用它说"删了 N 项"——只说"已删除"，用户不知道有没有删干净。
    pub fn remove_entry(&self, relative: &str) -> Result<RemoveResult, WorkspaceError> {
        if relative.trim().is_empty() {
            return Err(WorkspaceError::EmptyPath);
        }
        let path = self.resolve(relative)?;
        let meta = fs::symlink_metadata(&path).map_err(|e| match e.kind() {
            std::io::ErrorKind::NotFound => WorkspaceError::NotFound {
                path: relative.to_string(),
            },
            _ => WorkspaceError::Io(e),
        })?;
        // 判的是**父目录**在不在根里，不是条目自己：条目是符号链接时，`canonicalize` 会跟到
        // 目标上——指向外面就被拒，而"删掉这个链接"恰恰是安全的（删的是链接，不是它指的东西）。
        // 父目录这一层挡住的是另一种：路径中间有一段是通到外面的链接。
        let parent = path.parent().map(Path::to_path_buf);
        match parent {
            Some(parent) if parent.starts_with(&self.root) && parent != self.root => {
                self.ensure_inside(&parent)?;
            }
            _ => {}
        }
        let is_dir = meta.is_dir();
        let mut removed = 1usize;
        if is_dir {
            removed = count_tree(&path).max(1);
            fs::remove_dir_all(&path)?;
        } else {
            fs::remove_file(&path)?;
        }
        Ok(RemoveResult {
            path: relative.to_string(),
            is_dir,
            removed,
        })
    }

    pub fn write_file(&self, relative: &str, content: &str) -> Result<WriteResult, WorkspaceError> {
        let _ = self.resolve(relative)?;
        // 父目录逐段 `mkdirat`、最后一段 `openat(O_CREAT|O_TRUNC|O_NOFOLLOW)`：
        // 建目录与写文件是同一条 fd 链上的两个动作，中间没有"按路径重新解析"的机会。
        // 最终路径本身是链接时 `O_NOFOLLOW` 直接 ELOOP（审查 F-01）。
        let mut file = secure::create_write(self, relative)?;
        file.write_all(content.as_bytes())?;
        file.flush()?;
        Ok(WriteResult {
            path: relative.to_string(),
            bytes: content.len(),
        })
    }

    /// 精确文本替换。默认要求唯一匹配，避免"改错地方"。
    pub fn edit_file(
        &self,
        relative: &str,
        old: &str,
        new: &str,
        replace_all: bool,
    ) -> Result<EditFileResult, WorkspaceError> {
        if old.is_empty() {
            return Err(WorkspaceError::EmptyPattern);
        }
        let _ = self.resolve(relative)?;
        // **读与写用同一个 fd**（D566 / 审查 R-09、第 2 条）。
        //
        // 以前是 `read_to_string` + 内存改 + `fs::write` 三段，每段各按路径打开一次：
        // 中间那段被换成链接（或换成另一个文件），写回去的就落到另一份上去了。
        // 同一个 fd 上先读后写，"读到的就是写回去的那一份"是它自己的性质，不是检查出来的。
        let mut file = secure::open_rw(self, relative)?;
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes)?;
        let content = String::from_utf8(bytes).map_err(|_| WorkspaceError::BinaryFile {
            path: relative.to_string(),
        })?;

        let matches = content.matches(old).count();
        if matches == 0 {
            return Err(WorkspaceError::NoMatch {
                path: relative.to_string(),
            });
        }
        if matches > 1 && !replace_all {
            return Err(WorkspaceError::AmbiguousMatch {
                path: relative.to_string(),
                matches,
            });
        }
        let updated = if replace_all {
            content.replace(old, new)
        } else {
            content.replacen(old, new, 1)
        };
        let before_bytes = content.len();
        file.seek(SeekFrom::Start(0))?;
        file.write_all(updated.as_bytes())?;
        // 新内容比旧的短时必须截断，否则尾巴留在文件里——那是最难查的一种"改了一半"。
        file.set_len(updated.len() as u64)?;
        file.flush()?;
        Ok(EditFileResult {
            path: relative.to_string(),
            replacements: if replace_all { matches } else { 1 },
            bytes_before: before_bytes,
            bytes_after: updated.len(),
        })
    }

    pub fn list_dir(
        &self,
        relative: &str,
        options: &ListOptions,
    ) -> Result<ListResult, WorkspaceError> {
        let path = if relative.trim().is_empty() {
            self.root.clone()
        } else {
            self.resolve(relative)?
        };
        if !path.is_dir() {
            return Err(WorkspaceError::NotADirectory {
                path: relative.to_string(),
            });
        }
        self.ensure_inside(&path)?;

        let mut entries = Vec::new();
        collect_entries(&path, &self.root, 1, options, &mut entries)?;
        // 排序只在最外层做一次（D598）：递归里每层都排共享的 out 是 O(n² log n)。
        entries.sort_by(|a, b| b.is_dir.cmp(&a.is_dir).then(a.path.cmp(&b.path)));
        entries.truncate(options.max_entries);
        Ok(ListResult {
            path: relative.to_string(),
            entries,
        })
    }

    /// 递归找文件名。`pattern` 支持 `*` / `?` / `**`，匹配的是相对路径。
    pub fn find(&self, pattern: &str, options: &FindOptions) -> Result<FindResult, WorkspaceError> {
        if pattern.trim().is_empty() {
            return Err(WorkspaceError::EmptyPattern);
        }
        let base = if options.path.trim().is_empty() {
            self.root.clone()
        } else {
            self.resolve(&options.path)?
        };
        if !base.exists() {
            return Err(WorkspaceError::NotFound {
                path: options.path.clone(),
            });
        }
        self.ensure_inside(&base)?;

        let mut matches = Vec::new();
        walk(
            &base,
            &self.root,
            1,
            options.max_depth,
            options.include_hidden,
            &mut |path| {
                let relative = path
                    .strip_prefix(&self.root)
                    .unwrap_or(path)
                    .to_string_lossy()
                    .replace('\\', "/");
                if glob_match(pattern, &relative) {
                    matches.push(relative);
                }
                matches.len() < options.max_results * 4
            },
        )?;
        matches.sort();
        matches.truncate(options.max_results);
        Ok(FindResult {
            pattern: pattern.to_string(),
            matches,
        })
    }

    /// 文本搜索，返回命中行。跳过二进制、超大文件与默认忽略目录。
    pub fn search(
        &self,
        query: &str,
        options: &SearchOptions,
    ) -> Result<SearchResult, WorkspaceError> {
        if query.is_empty() {
            return Err(WorkspaceError::EmptyPattern);
        }
        let base = if options.path.trim().is_empty() {
            self.root.clone()
        } else {
            self.resolve(&options.path)?
        };
        if !base.exists() {
            return Err(WorkspaceError::NotFound {
                path: options.path.clone(),
            });
        }
        self.ensure_inside(&base)?;

        let needle = if options.ignore_case {
            query.to_lowercase()
        } else {
            query.to_string()
        };
        let mut hits = Vec::new();
        walk(
            &base,
            &self.root,
            1,
            options.max_depth,
            options.include_hidden,
            &mut |path| {
                let meta = match fs::metadata(path) {
                    Ok(meta) => meta,
                    Err(_) => return true,
                };
                if !meta.is_file() || meta.len() > options.max_file_bytes {
                    return true;
                }
                let bytes = match fs::read(path) {
                    Ok(bytes) => bytes,
                    Err(_) => return true,
                };
                if bytes.contains(&0) {
                    return true;
                }
                let text = String::from_utf8_lossy(&bytes);
                for (index, line) in text.lines().enumerate() {
                    let haystack = if options.ignore_case {
                        line.to_lowercase()
                    } else {
                        line.to_string()
                    };
                    if haystack.contains(&needle) {
                        let relative = path
                            .strip_prefix(&self.root)
                            .unwrap_or(path)
                            .to_string_lossy()
                            .replace('\\', "/");
                        hits.push(SearchHit {
                            path: relative,
                            line: index + 1,
                            text: crate::archive::truncate_chars(
                                line.trim(),
                                options.max_line_chars,
                            ),
                        });
                        if hits.len() >= options.max_results {
                            return false;
                        }
                    }
                }
                true
            },
        )?;

        Ok(SearchResult {
            query: query.to_string(),
            hits,
        })
    }

    /// 文件元信息（大小、修改时间、是否目录）。
    pub fn stat(&self, relative: &str) -> Result<FileStat, WorkspaceError> {
        let path = self.resolve(relative)?;
        let meta = fs::metadata(&path)?;
        self.ensure_inside(&path)?;
        let modified_ms = modified_ms(&meta);
        Ok(FileStat {
            path: relative.to_string(),
            is_dir: meta.is_dir(),
            is_file: meta.is_file(),
            size_bytes: meta.len(),
            modified_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadOptions {
    /// 1-based 起始行。
    pub start_line: usize,
    pub max_lines: usize,
    pub max_line_bytes: usize,
    pub max_bytes: usize,
    /// 最高优先级：忽略行数 / 字节 / 单行 / 二进制 / 大小上限。
    pub force_full: bool,
    pub numbered: bool,
}

impl Default for ReadOptions {
    fn default() -> Self {
        Self {
            start_line: 1,
            max_lines: DEFAULT_MAX_LINES,
            max_line_bytes: DEFAULT_MAX_LINE_BYTES,
            max_bytes: DEFAULT_MAX_BYTES,
            force_full: false,
            numbered: false,
        }
    }
}

impl ReadOptions {
    pub fn full() -> Self {
        Self {
            force_full: true,
            ..Self::default()
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadResult {
    pub path: String,
    pub content: String,
    pub total_lines: usize,
    pub total_bytes: u64,
    pub returned_lines: usize,
    pub truncated: bool,
    pub truncation: Option<Truncation>,
    /// 被截断的超长行（行号、原始字节数、保留字节数）。
    pub long_lines: Vec<LongLine>,
    /// 是否用有损 UTF-8 解码（二进制 / 非法编码）。
    pub lossy: bool,
    pub hint: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Truncation {
    pub reason: TruncationReason,
    pub remaining_lines: usize,
    pub remaining_bytes: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TruncationReason {
    LineLimit,
    ByteLimit,
    LongLine,
    FileTooLarge,
    /// 单次返回的硬上限（[`MAX_BURST_BYTES`]）。`force_full` 也绕不过。
    BurstLimit,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LongLine {
    pub line: usize,
    pub bytes: usize,
    pub kept_bytes: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WriteResult {
    pub path: String,
    pub bytes: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EditFileResult {
    pub path: String,
    pub replacements: usize,
    pub bytes_before: usize,
    pub bytes_after: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RenameResult {
    pub from: String,
    pub to: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RemoveResult {
    pub path: String,
    pub is_dir: bool,
    /// 删掉的条目数（文件算 1，目录算它底下的全部条目，含子目录本身）。
    pub removed: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ListOptions {
    pub max_entries: usize,
    pub depth: usize,
    pub include_hidden: bool,
}

impl Default for ListOptions {
    fn default() -> Self {
        Self {
            max_entries: 500,
            depth: 1,
            include_hidden: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_symlink: bool,
    pub size_bytes: u64,
    /// 修改时间（毫秒，0 = 拿不到）。界面的「按修改时间排」用它。
    pub modified_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ListResult {
    pub path: String,
    pub entries: Vec<DirEntry>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FindOptions {
    pub path: String,
    pub max_results: usize,
    pub max_depth: usize,
    pub include_hidden: bool,
}

impl Default for FindOptions {
    fn default() -> Self {
        Self {
            path: String::new(),
            max_results: 200,
            max_depth: 8,
            include_hidden: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FindResult {
    pub pattern: String,
    pub matches: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchOptions {
    pub path: String,
    pub max_results: usize,
    pub max_depth: usize,
    pub max_file_bytes: u64,
    pub max_line_chars: usize,
    pub ignore_case: bool,
    pub include_hidden: bool,
}

impl Default for SearchOptions {
    fn default() -> Self {
        Self {
            path: String::new(),
            max_results: 100,
            max_depth: 8,
            max_file_bytes: 2 * 1024 * 1024,
            max_line_chars: 200,
            ignore_case: false,
            include_hidden: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchHit {
    pub path: String,
    pub line: usize,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchResult {
    pub query: String,
    pub hits: Vec<SearchHit>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileStat {
    pub path: String,
    pub is_dir: bool,
    pub is_file: bool,
    pub size_bytes: u64,
    pub modified_ms: i64,
}

/// 文件系统操作的"检查即使用"那一层。
///
/// 威胁模型：容器与 App 同 UID，模型可以在工作区里 `ln -s`。所以不能用
/// "canonicalize 判完、再按路径动手"——中间那段窗口里路径可以被换成链接
/// （审查报告第 2 条）。这里改成从根 fd 出发逐段 `openat(O_NOFOLLOW)`：
/// 判断与使用是同一个系统调用，路径里没有第二次解析的机会。
///
/// 读与写的严格程度不一样，是有意的：
///
/// - **读**允许跟随"落在根内"的链接（`follow_inside`）：工作区里 `node_modules` 那种
///   指回自己的链接很常见，一律拒绝会让正常文件读不出来；而指向根外的链接仍然拒。
/// - **写**一律不跟（D555）：写是最危险的那一侧，跟过去之后"链接被换成指向根外"
///   就没人再拦。
#[cfg(unix)]
mod secure {
    use std::ffi::CString;
    use std::fs::File;
    use std::io;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::io::{AsRawFd, FromRawFd};
    use std::path::{Component, Path};

    use super::{Workspace, WorkspaceError};

    fn cvt(code: libc::c_int) -> io::Result<libc::c_int> {
        if code < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(code)
        }
    }

    fn cstring(name: &str) -> Result<CString, WorkspaceError> {
        CString::new(name.as_bytes()).map_err(|_| WorkspaceError::EmptyPath)
    }

    /// 系统错误 → 带上下文的 `WorkspaceError`。
    ///
    /// `ELOOP` 在这里的意思是"这一段的最后一项是符号链接"（`O_NOFOLLOW` 的拒绝方式），
    /// 归到 `OutsideRoot`：对调用方是同一件事——这条路不能走。
    fn fail(error: io::Error, relative: &str) -> WorkspaceError {
        match error.raw_os_error() {
            Some(libc::ELOOP) => WorkspaceError::OutsideRoot {
                path: relative.to_string(),
            },
            Some(libc::ENOENT) => WorkspaceError::NotFound {
                path: relative.to_string(),
            },
            Some(libc::ENOTDIR) => WorkspaceError::NotADirectory {
                path: relative.to_string(),
            },
            Some(libc::EISDIR) => WorkspaceError::NotAFile {
                path: relative.to_string(),
            },
            _ => WorkspaceError::Io(error),
        }
    }

    /// 拆成（中间的目录段, 最后一段）。`resolve` 已经把 `..` 与绝对路径挡掉了。
    fn split(relative: &str) -> (Vec<String>, String) {
        let mut parts: Vec<String> = Vec::new();
        for component in Path::new(relative).components() {
            if let Component::Normal(part) = component {
                parts.push(part.to_string_lossy().into_owned());
            }
        }
        let name = parts.pop().unwrap_or_default();
        (parts, name)
    }

    fn open_dir(parent: &File, name: &str, relative: &str) -> Result<File, WorkspaceError> {
        let cname = cstring(name)?;
        let flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_DIRECTORY | libc::O_NOFOLLOW;
        match cvt(unsafe { libc::openat(parent.as_raw_fd(), cname.as_ptr(), flags) }) {
            Ok(fd) => Ok(unsafe { File::from_raw_fd(fd) }),
            // `O_DIRECTORY | O_NOFOLLOW` 打在一个符号链接上，Linux 给的是 `ENOTDIR`
            // 而不是 `ELOOP`（目录检查先于链接检查）。所以这里再问一次"它是不是链接"，
            // 是就按越界报——对调用方来说两者是同一件事：这条路不能走。
            Err(_) if entry_is_symlink(parent, name) => Err(WorkspaceError::OutsideRoot {
                path: relative.to_string(),
            }),
            Err(error) => Err(fail(error, relative)),
        }
    }

    /// 这一项是不是符号链接（不跟随）。
    fn entry_is_symlink(parent: &File, name: &str) -> bool {
        let Ok(cname) = CString::new(name.as_bytes()) else {
            return false;
        };
        let mut stat: libc::stat = unsafe { std::mem::zeroed() };
        let code = unsafe {
            libc::fstatat(
                parent.as_raw_fd(),
                cname.as_ptr(),
                &mut stat,
                libc::AT_SYMLINK_NOFOLLOW,
            )
        };
        code == 0 && (stat.st_mode & libc::S_IFMT) == libc::S_IFLNK
    }

    fn make_dir_at(parent: &File, name: &str, relative: &str) -> Result<File, WorkspaceError> {
        let cname = cstring(name)?;
        cvt(unsafe { libc::mkdirat(parent.as_raw_fd(), cname.as_ptr(), 0o777) })
            .map_err(|error| fail(error, relative))?;
        open_dir(parent, name, relative)
    }

    /// 逐段走到 `relative` 的父目录。`create` 为真时缺哪段建哪段。
    ///
    /// 每一段都是相对上一段的 fd 打开的，所以"某一段在检查之后被换成链接"这件事
    /// 不会让下一段跑到别处去：`O_NOFOLLOW` 当场 ELOOP。
    fn open_parent(
        ws: &Workspace,
        relative: &str,
        create: bool,
    ) -> Result<(File, String), WorkspaceError> {
        let (dirs, name) = split(relative);
        let mut current = ws.root_fd.try_clone()?;
        for dir in &dirs {
            current = match open_dir(&current, dir, relative) {
                Ok(next) => next,
                Err(WorkspaceError::NotFound { .. }) if create => {
                    make_dir_at(&current, dir, relative)?
                }
                Err(error) => return Err(error),
            };
        }
        Ok((current, name))
    }

    /// 撞到符号链接时走一遍：canonicalize 之后确认落在根内，再用规范路径重走。
    ///
    /// 规范路径里没有链接，所以重走那一次不会再 ELOOP；万一被换成链接，那就是
    /// `O_NOFOLLOW` 报错、操作失败——往"没做"那边倒，不会跑到根外去。
    fn follow_inside(ws: &Workspace, relative: &str) -> Result<(File, String), WorkspaceError> {
        let path = ws.resolve(relative)?;
        let canonical = std::fs::canonicalize(path).map_err(|error| fail(error, relative))?;
        let real = canonical
            .strip_prefix(&ws.root)
            .map_err(|_| WorkspaceError::OutsideRoot {
                path: relative.to_string(),
            })?;
        let real = real.to_string_lossy().into_owned();
        open_parent(ws, &real, false)
    }

    fn open_at(
        parent: &File,
        name: &str,
        relative: &str,
        flags: libc::c_int,
        mode: libc::mode_t,
    ) -> Result<File, WorkspaceError> {
        let cname = cstring(name)?;
        let fd = cvt(unsafe { libc::openat(parent.as_raw_fd(), cname.as_ptr(), flags, mode) })
            .map_err(|error| fail(error, relative))?;
        Ok(unsafe { File::from_raw_fd(fd) })
    }

    fn exists_nofollow(parent: &File, name: &str) -> io::Result<bool> {
        let cname = CString::new(name.as_bytes())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "路径里有 NUL"))?;
        let mut stat: libc::stat = unsafe { std::mem::zeroed() };
        let code = unsafe {
            libc::fstatat(
                parent.as_raw_fd(),
                cname.as_ptr(),
                &mut stat,
                libc::AT_SYMLINK_NOFOLLOW,
            )
        };
        if code == 0 {
            return Ok(true);
        }
        let error = io::Error::last_os_error();
        if error.raw_os_error() == Some(libc::ENOENT) {
            return Ok(false);
        }
        Err(error)
    }

    pub(super) fn open_root(root: &Path) -> Result<File, WorkspaceError> {
        let cname =
            CString::new(root.as_os_str().as_bytes()).map_err(|_| WorkspaceError::EmptyPath)?;
        let flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_DIRECTORY;
        let fd = cvt(unsafe { libc::open(cname.as_ptr(), flags) })
            .map_err(|error| fail(error, &root.display().to_string()))?;
        Ok(unsafe { File::from_raw_fd(fd) })
    }

    /// 打开一个文件来读。`O_NONBLOCK` 是必须的：工作区里出现 FIFO 时，
    /// 普通 `open` 会一直等到有人来写，工具调用与整条会话就挂在那儿了
    /// （审查报告第 2 条）。加了 `O_NONBLOCK` 之后打开立刻返回，
    /// 再用同一个 fd 的 `fstat` 判"是不是普通文件"，不是就拒。
    pub(super) fn open_read(ws: &Workspace, relative: &str) -> Result<(File, u64), WorkspaceError> {
        match open_read_nofollow(ws, relative) {
            // 撞到链接：canonicalize 之后落在根内就重走一次（规范路径里没有链接，
            // 那一次不会再撞）；落在根外就保持 `OutsideRoot`。
            Err(WorkspaceError::OutsideRoot { .. }) => {
                let (parent, name) = follow_inside(ws, relative)?;
                open_read_nofollow_at(ws, &parent, &name, relative)
            }
            other => other,
        }
    }

    fn open_read_nofollow(ws: &Workspace, relative: &str) -> Result<(File, u64), WorkspaceError> {
        let (parent, name) = open_parent(ws, relative, false)?;
        open_read_nofollow_at(ws, &parent, &name, relative)
    }

    fn open_read_nofollow_at(
        _ws: &Workspace,
        parent: &File,
        name: &str,
        relative: &str,
    ) -> Result<(File, u64), WorkspaceError> {
        if name.is_empty() {
            return Err(WorkspaceError::NotAFile {
                path: relative.to_string(),
            });
        }
        let flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK;
        let file = open_at(parent, name, relative, flags, 0)?;
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err(WorkspaceError::NotAFile {
                path: relative.to_string(),
            });
        }
        Ok((file, meta.len()))
    }

    pub(super) fn create_write(ws: &Workspace, relative: &str) -> Result<File, WorkspaceError> {
        let (parent, name) = open_parent(ws, relative, true)?;
        if name.is_empty() {
            return Err(WorkspaceError::OutsideRoot {
                path: relative.to_string(),
            });
        }
        let flags =
            libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC | libc::O_CLOEXEC | libc::O_NOFOLLOW;
        open_at(&parent, &name, relative, flags, 0o666)
    }

    /// 读写同一个 fd：编辑必须是"读到的就是写回去的那一份"，
    /// 分两次按路径打开的话，中间换掉文件就会把内容写到另一份上去。
    pub(super) fn open_rw(ws: &Workspace, relative: &str) -> Result<File, WorkspaceError> {
        let (parent, name) = open_parent(ws, relative, false)?;
        if name.is_empty() {
            return Err(WorkspaceError::NotAFile {
                path: relative.to_string(),
            });
        }
        let flags = libc::O_RDWR | libc::O_CLOEXEC | libc::O_NOFOLLOW;
        let file = open_at(&parent, &name, relative, flags, 0)?;
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err(WorkspaceError::NotAFile {
                path: relative.to_string(),
            });
        }
        Ok(file)
    }

    pub(super) fn create_dir(ws: &Workspace, relative: &str) -> Result<(), WorkspaceError> {
        let (parent, name) = open_parent(ws, relative, true)?;
        if name.is_empty() {
            return Err(WorkspaceError::AlreadyExists {
                path: relative.to_string(),
            });
        }
        let cname = cstring(&name)?;
        match cvt(unsafe { libc::mkdirat(parent.as_raw_fd(), cname.as_ptr(), 0o777) }) {
            Ok(_) => Ok(()),
            Err(error) if error.raw_os_error() == Some(libc::EEXIST) => {
                Err(WorkspaceError::AlreadyExists {
                    path: relative.to_string(),
                })
            }
            Err(error) => Err(fail(error, relative)),
        }
    }

    pub(super) fn rename(ws: &Workspace, from: &str, to: &str) -> Result<(), WorkspaceError> {
        let (old_parent, old_name) = open_parent(ws, from, false)?;
        if old_name.is_empty() {
            return Err(WorkspaceError::NotFound {
                path: from.to_string(),
            });
        }
        if !exists_nofollow(&old_parent, &old_name).map_err(|error| fail(error, from))? {
            return Err(WorkspaceError::NotFound {
                path: from.to_string(),
            });
        }
        let (new_parent, new_name) = open_parent(ws, to, true)?;
        if new_name.is_empty() {
            return Err(WorkspaceError::OutsideRoot {
                path: to.to_string(),
            });
        }
        // 目标已存在就拒绝，不覆盖：改名撞上一个同名文件，被盖掉的那份没人能找回来。
        if exists_nofollow(&new_parent, &new_name).map_err(|error| fail(error, to))? {
            return Err(WorkspaceError::AlreadyExists {
                path: to.to_string(),
            });
        }
        let old = cstring(&old_name)?;
        let new = cstring(&new_name)?;
        cvt(unsafe {
            libc::renameat(
                old_parent.as_raw_fd(),
                old.as_ptr(),
                new_parent.as_raw_fd(),
                new.as_ptr(),
            )
        })
        .map_err(|error| fail(error, to))?;
        Ok(())
    }
}

/// 非 Unix 上退回按路径操作：那一边没有 `openat`，也没有"容器同 UID 能 `ln -s`"
/// 这个威胁模型（工作区由用户自己的账户持有）。
#[cfg(not(unix))]
mod secure {
    use std::fs::{self, File};

    use super::{Workspace, WorkspaceError};

    pub(super) fn open_read(ws: &Workspace, relative: &str) -> Result<(File, u64), WorkspaceError> {
        let path = ws.resolve(relative)?;
        let meta = fs::metadata(&path)?;
        if !meta.is_file() {
            return Err(WorkspaceError::NotAFile {
                path: relative.to_string(),
            });
        }
        ws.ensure_inside(&path)?;
        Ok((File::open(&path)?, meta.len()))
    }

    pub(super) fn create_write(ws: &Workspace, relative: &str) -> Result<File, WorkspaceError> {
        let path = ws.resolve(relative)?;
        if let Some(parent) = path.parent() {
            ws.ensure_creatable(parent)?;
            fs::create_dir_all(parent)?;
            ws.ensure_inside(parent)?;
        }
        ws.ensure_writable(&path)?;
        Ok(fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(&path)?)
    }

    pub(super) fn open_rw(ws: &Workspace, relative: &str) -> Result<File, WorkspaceError> {
        let path = ws.resolve(relative)?;
        ws.ensure_writable(&path)?;
        Ok(fs::OpenOptions::new().read(true).write(true).open(&path)?)
    }

    pub(super) fn create_dir(ws: &Workspace, relative: &str) -> Result<(), WorkspaceError> {
        let path = ws.resolve(relative)?;
        if path.exists() {
            return Err(WorkspaceError::AlreadyExists {
                path: relative.to_string(),
            });
        }
        ws.ensure_creatable(&path)?;
        fs::create_dir_all(&path)?;
        ws.ensure_inside(&path)?;
        Ok(())
    }

    pub(super) fn rename(ws: &Workspace, from: &str, to: &str) -> Result<(), WorkspaceError> {
        let source = ws.resolve(from)?;
        if !source.exists() {
            return Err(WorkspaceError::NotFound {
                path: from.to_string(),
            });
        }
        ws.ensure_inside(&source)?;
        let target = ws.resolve(to)?;
        if target.exists() {
            return Err(WorkspaceError::AlreadyExists {
                path: to.to_string(),
            });
        }
        if let Some(parent) = target.parent() {
            ws.ensure_creatable(parent)?;
            fs::create_dir_all(parent)?;
            ws.ensure_inside(parent)?;
        }
        fs::rename(&source, &target)?;
        Ok(())
    }
}

#[derive(Debug, thiserror::Error)]
pub enum WorkspaceError {
    #[error("路径为空")]
    EmptyPath,
    #[error("路径越界（只能访问工作区内）: {path}")]
    OutsideRoot { path: String },
    #[error("文件不存在: {path}")]
    NotFound { path: String },
    #[error("已经存在: {path}")]
    AlreadyExists { path: String },
    #[error("不是文件: {path}")]
    NotAFile { path: String },
    #[error("不是目录: {path}")]
    NotADirectory { path: String },
    #[error("二进制文件，拒绝按文本读取: {path}")]
    BinaryFile { path: String },
    #[error("文件过大（{bytes} 字节 > {cap} 字节），需要显式 force_full 才能读: {path}")]
    FileTooLarge { path: String, bytes: u64, cap: u64 },
    #[error("没有找到匹配内容: {path}")]
    NoMatch { path: String },
    #[error("匹配到 {matches} 处，需要 replace_all 或更精确的锚点: {path}")]
    AmbiguousMatch { path: String, matches: usize },
    #[error("搜索 / 替换模式为空")]
    EmptyPattern,
    #[error("IO 错误: {0}")]
    Io(#[from] std::io::Error),
}

/// 修改时间（毫秒，拿不到给 0）。`stat` 与目录列表共用这一份：两处各算一次迟早对不上。
fn modified_ms(meta: &fs::Metadata) -> i64 {
    meta.modified()
        .ok()
        .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// 数一棵树里有几个条目（含子目录本身），**不跟随符号链接**。
fn count_tree(root: &Path) -> usize {
    let mut total = 0usize;
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let entries = match fs::read_dir(&dir) {
            Ok(entries) => entries,
            Err(_) => continue,
        };
        for entry in entries.flatten() {
            total += 1;
            if entry.file_type().map(|t| t.is_dir()).unwrap_or(false) {
                stack.push(entry.path());
            }
        }
    }
    total
}

fn truncate_utf8(text: &str, max_bytes: usize) -> &str {
    if text.len() <= max_bytes {
        return text;
    }
    let mut end = max_bytes;
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}

fn build_hint(
    options: &ReadOptions,
    total_lines: usize,
    start_line: usize,
    returned_lines: usize,
    long_lines: &[LongLine],
    truncation: Option<&Truncation>,
) -> Option<String> {
    let mut parts = Vec::new();
    // 一次最多 48 KB，`force_full` 也一样（D343）。说清"这一页是哪几行、下一页从哪开始"——
    // 模型只有拿到这句才接得上；以前 force_full 时这里写的是"已全量读取"，它以为读完了。
    if let Some(truncation) = truncation {
        if truncation.reason == TruncationReason::BurstLimit {
            let last = start_line + returned_lines.saturating_sub(1);
            parts.push(format!(
                "一次最多返回 {} KB：这一页是第 {start_line}–{last} 行，共 {total_lines} 行；还剩 {} 行。",
                MAX_BURST_BYTES / 1024,
                truncation.remaining_lines
            ));
            parts.push(format!(
                "接着读：start_line={}（force_full 也可以给，它不会从第 1 行重来）；\n\
                 只想看某一段就直接给 start_line / max_lines，别整篇吞。",
                last + 1
            ));
            return Some(parts.join(" "));
        }
    }
    if options.force_full {
        return Some(format!(
            "已全量读取（force_full=true）：{total_lines} 行，忽略行数与单行上限"
        ));
    }
    if let Some(truncation) = truncation {
        let last = start_line + returned_lines.saturating_sub(1);
        parts.push(format!(
            "已返回第 {start_line}–{last} 行，共 {total_lines} 行；还剩 {} 行。",
            truncation.remaining_lines
        ));
        parts.push(format!(
            "继续读：start_line={}；force_full=true 只是不按行数/单行上限截断，仍然一次一页。",
            last + 1
        ));
    }
    if !long_lines.is_empty() {
        let lines: Vec<String> = long_lines
            .iter()
            .take(5)
            .map(|line| format!("#{}（{} 字节）", line.line, line.bytes))
            .collect();
        parts.push(format!("超长单行已截断：{}。", lines.join("、")));
    }
    if parts.is_empty() {
        None
    } else {
        Some(parts.join(" "))
    }
}

fn collect_entries(
    dir: &Path,
    root: &Path,
    depth: usize,
    options: &ListOptions,
    out: &mut Vec<DirEntry>,
) -> Result<(), WorkspaceError> {
    let mut entries: Vec<_> = fs::read_dir(dir)?.collect::<Result<_, _>>()?;
    entries.sort_by_key(|entry| entry.file_name());
    for entry in entries {
        if out.len() >= options.max_entries * 4 {
            break;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if !options.include_hidden && name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        let meta = match entry.metadata() {
            Ok(meta) => meta,
            Err(_) => continue,
        };
        let is_symlink = entry.file_type().map(|t| t.is_symlink()).unwrap_or(false);
        let relative = path
            .strip_prefix(root)
            .unwrap_or(&path)
            .to_string_lossy()
            .replace('\\', "/");
        out.push(DirEntry {
            name: name.clone(),
            path: relative,
            is_dir: meta.is_dir(),
            is_symlink,
            size_bytes: meta.len(),
            modified_ms: modified_ms(&meta),
        });
        // 深度递归不跟随符号链接，避免环；排序由最外层调用方统一做（D598）。
        if meta.is_dir() && depth < options.depth && !is_symlink {
            collect_entries(&path, root, depth + 1, options, out)?;
        }
    }
    Ok(())
}

fn walk<F>(
    dir: &Path,
    root: &Path,
    depth: usize,
    max_depth: usize,
    include_hidden: bool,
    visit: &mut F,
) -> Result<(), WorkspaceError>
where
    F: FnMut(&Path) -> bool,
{
    if depth > max_depth {
        return Ok(());
    }
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(_) => return Ok(()),
    };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if !include_hidden && name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        let file_type = match entry.file_type() {
            Ok(file_type) => file_type,
            Err(_) => continue,
        };
        if file_type.is_symlink() {
            continue;
        }
        if file_type.is_dir() {
            if DEFAULT_SKIP_DIRS.contains(&name.as_str()) {
                continue;
            }
            if path != root {
                walk(&path, root, depth + 1, max_depth, include_hidden, visit)?;
            }
        } else if file_type.is_file() && !visit(&path) {
            return Ok(());
        }
    }
    Ok(())
}

/// 通配符匹配：`*` 不跨 `/`，`**` 跨目录，`?` 单个非 `/` 字符。
pub fn glob_match(pattern: &str, text: &str) -> bool {
    let pattern: Vec<char> = pattern.chars().collect();
    let text: Vec<char> = text.chars().collect();
    let mut memo = HashMap::new();
    match_inner(&pattern, &text, 0, 0, &mut memo)
}

fn match_inner(
    pattern: &[char],
    text: &[char],
    i: usize,
    j: usize,
    memo: &mut HashMap<(usize, usize), bool>,
) -> bool {
    if let Some(cached) = memo.get(&(i, j)) {
        return *cached;
    }
    let result = if i == pattern.len() {
        j == text.len()
    } else {
        match pattern[i] {
            '*' if i + 1 < pattern.len() && pattern[i + 1] == '*' => {
                // 两种直接成立的写法合成一个条件，避免两个分支内容相同：
                //   · 模式以 `**` 结尾 → 吃掉剩余全部（含 '/'）。少了这一支，"**" 永远匹配不了
                //   · `**/` 允许匹配零层目录
                let terminal = i + 2 >= pattern.len();
                let zero_dir = !terminal
                    && pattern[i + 2] == '/'
                    && match_inner(pattern, text, i + 3, j, memo);
                terminal
                    || zero_dir
                    || (j < text.len() && match_inner(pattern, text, i, j + 1, memo))
            }
            '*' => {
                match_inner(pattern, text, i + 1, j, memo)
                    || (j < text.len()
                        && text[j] != '/'
                        && match_inner(pattern, text, i, j + 1, memo))
            }
            '?' => {
                j < text.len() && text[j] != '/' && match_inner(pattern, text, i + 1, j + 1, memo)
            }
            ch => j < text.len() && text[j] == ch && match_inner(pattern, text, i + 1, j + 1, memo),
        }
    };
    memo.insert((i, j), result);
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> (tempfile::TempDir, Workspace) {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path()).unwrap();
        workspace
            .write_file("src/main.rs", "fn main() {\n    println!(\"hi\");\n}\n")
            .unwrap();
        workspace
            .write_file(
                "src/lib.rs",
                "pub fn add(a: i32, b: i32) -> i32 {\n    a + b\n}\n",
            )
            .unwrap();
        workspace
            .write_file("README.md", "# demo\nhello world\n")
            .unwrap();
        (dir, workspace)
    }

    // ---- 符号链接逃逸（D555 / 审查 F-01）----
    //
    // 这几条以前都能写出去：`write_file` 只校验父目录，而父目录是根本身必然通过；
    // 最终路径是一条指向根外的链接时，`fs::write` 跟随它，直接截断根外的文件。
    // 默认工作区是 `filesDir/workspace`，数据库在 `filesDir/nmoi.db`——
    // 也就是说 `ln -s ../nmoi.db x` 之后一次写就能把正在用的库截断。

    #[cfg(unix)]
    fn outside_target(dir: &tempfile::TempDir) -> std::path::PathBuf {
        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        let victim = outside.join("victim.txt");
        fs::write(&victim, "原始内容").unwrap();
        victim
    }

    #[cfg(unix)]
    #[test]
    fn edit_file_refuses_a_symlink_pointing_outside() {
        // D555 修了 `write_file`，`edit_file` 当时漏了（审查 R-09）：
        // 它只做 `ensure_inside`，而那会**跟随**符号链接——于是读的是根外那份、
        // 写回去也写到根外去。
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let victim = outside_target(&dir);
        std::os::unix::fs::symlink(&victim, workspace.root().join("x")).unwrap();

        let result = workspace.edit_file("x", "原始内容", "被改了", false);
        assert!(
            matches!(result, Err(WorkspaceError::OutsideRoot { .. })),
            "该拒，实际：{result:?}"
        );
        assert_eq!(fs::read_to_string(&victim).unwrap(), "原始内容");
    }

    #[cfg(unix)]
    #[test]
    fn write_file_refuses_a_symlink_pointing_outside() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let victim = outside_target(&dir);
        std::os::unix::fs::symlink(&victim, workspace.root().join("x")).unwrap();

        let result = workspace.write_file("x", "覆盖");
        assert!(matches!(result, Err(WorkspaceError::OutsideRoot { .. })));
        // 关键：根外那个文件一个字都不能变。
        assert_eq!(fs::read_to_string(&victim).unwrap(), "原始内容");
    }

    #[cfg(unix)]
    #[test]
    fn write_file_refuses_a_symlinked_directory_inside_the_path() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, workspace.root().join("link")).unwrap();

        let result = workspace.write_file("link/child.txt", "写进去");
        assert!(matches!(result, Err(WorkspaceError::OutsideRoot { .. })));
        assert!(!outside.join("child.txt").exists());
    }

    #[cfg(unix)]
    #[test]
    fn make_dir_does_not_create_anything_outside_first() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, workspace.root().join("link")).unwrap();

        let result = workspace.make_dir("link/deep/child");
        assert!(result.is_err());
        // 以前是"先在根外建好 deep/child，再报 OutsideRoot"：副作用留在那儿。
        assert!(!outside.join("deep").exists());
    }

    #[cfg(unix)]
    #[test]
    fn rename_entry_into_a_symlinked_directory_is_refused() {
        // 这一条才是 rename 的真实缺口：目标父目录是一条指向根外的链接时，
        // 以前会先 `create_dir_all` 到根外、再报 OutsideRoot（副作用已经留下）。
        //
        // 目标**本身**是符号链接那种情况不在这里测：`target.exists()` 跟随之后
        // 判成"已存在"，早就被拒了——那种测试在修复前也是绿的，等于没测。
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        workspace.write_file("a.txt", "内容").unwrap();
        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, workspace.root().join("link")).unwrap();

        let result = workspace.rename_entry("a.txt", "link/deep/a.txt");
        assert!(result.is_err());
        assert!(!outside.join("deep").exists());
        assert!(workspace.root().join("a.txt").exists());
    }

    #[test]
    fn rejects_path_escape() {
        let (_dir, workspace) = fixture();
        assert!(workspace
            .read_file("../etc/passwd", &ReadOptions::default())
            .is_err());
        assert!(workspace
            .read_file("/etc/passwd", &ReadOptions::default())
            .is_err());
        assert!(matches!(
            workspace.resolve("a/../../b"),
            Err(WorkspaceError::OutsideRoot { .. })
        ));
    }

    #[test]
    fn reads_with_line_limit_and_hint() {
        let (_dir, workspace) = fixture();
        let content = (1..=50)
            .map(|i| format!("line {i}\n"))
            .collect::<Vec<_>>()
            .join("");
        workspace.write_file("big.txt", &content).unwrap();

        let options = ReadOptions {
            max_lines: 10,
            ..ReadOptions::default()
        };
        let result = workspace.read_file("big.txt", &options).unwrap();
        assert_eq!(result.returned_lines, 10);
        assert!(result.truncated);
        assert_eq!(result.total_lines, 50);
        assert!(result.hint.unwrap().contains("start_line=11"));
    }

    #[test]
    fn reads_from_offset() {
        let (_dir, workspace) = fixture();
        let content = (1..=10)
            .map(|i| format!("line {i}\n"))
            .collect::<Vec<_>>()
            .join("");
        workspace.write_file("lines.txt", &content).unwrap();
        let options = ReadOptions {
            start_line: 5,
            max_lines: 2,
            ..ReadOptions::default()
        };
        let result = workspace.read_file("lines.txt", &options).unwrap();
        assert_eq!(result.content, "line 5\nline 6\n");
    }

    #[test]
    fn truncates_overlong_single_line_and_reports_it() {
        let (_dir, workspace) = fixture();
        let long = format!("head-{}-tail", "x".repeat(20_000));
        workspace.write_file("min.js", &long).unwrap();

        let options = ReadOptions {
            max_line_bytes: 100,
            ..ReadOptions::default()
        };
        let result = workspace.read_file("min.js", &options).unwrap();
        assert_eq!(result.long_lines.len(), 1);
        assert_eq!(result.long_lines[0].bytes, long.len());
        assert!(result.content.contains("单行过长"));
        assert!(result.content.len() < 500);
    }

    /// `force_full` 也绕不过单次上限（D343）：一页 48 KB，下一页用 start_line 接。
    #[test]
    fn force_full_still_stops_at_one_page() {
        let (_dir, workspace) = fixture();
        // 每行 100 字节 × 2000 行 = 200 KB，远超一页。
        let content = (1..=2000)
            .map(|i| format!("{i:05} {}\n", "x".repeat(94)))
            .collect::<Vec<_>>()
            .join("");
        workspace.write_file("huge.txt", &content).unwrap();

        let first = workspace
            .read_file("huge.txt", &ReadOptions::full())
            .unwrap();
        assert!(first.truncated, "200 KB 不该一次全读出来");
        assert_eq!(
            first.truncation.as_ref().map(|t| t.reason),
            Some(TruncationReason::BurstLimit)
        );
        assert!(
            first.content.len() <= MAX_BURST_BYTES + 128,
            "一页应当卡在 48 KB 附近，实际 {}",
            first.content.len()
        );
        let hint = first.hint.expect("要说清怎么接着读");
        assert!(hint.contains("48 KB"), "{hint}");
        assert!(hint.contains("start_line="), "{hint}");

        // 第二页从上一页最后一行 + 1 开始，且 force_full 不会把它重置成第 1 行。
        let next = first.returned_lines + 1;
        let second = workspace
            .read_file(
                "huge.txt",
                &ReadOptions {
                    start_line: next,
                    force_full: true,
                    numbered: true,
                    ..ReadOptions::default()
                },
            )
            .unwrap();
        assert!(
            second
                .content
                .starts_with(&format!("{:>6}| {next:05}", next)),
            "第二页应当从第 {next} 行开始：{}",
            &second.content[..40.min(second.content.len())]
        );
    }

    #[test]
    fn force_full_ignores_every_limit() {
        let (_dir, workspace) = fixture();
        let content = (1..=500)
            .map(|i| format!("line {i}\n"))
            .collect::<Vec<_>>()
            .join("");
        workspace.write_file("big.txt", &content).unwrap();

        let options = ReadOptions {
            max_lines: 5,
            max_bytes: 10,
            max_line_bytes: 5,
            force_full: true,
            ..ReadOptions::default()
        };
        let result = workspace.read_file("big.txt", &options).unwrap();
        assert_eq!(result.returned_lines, 500);
        assert!(!result.truncated);
        assert!(result.long_lines.is_empty());
    }

    #[test]
    fn binary_is_rejected_unless_forced() {
        let (_dir, workspace) = fixture();
        // 0x00 触发二进制判定，0xFF 让 UTF-8 解码失败（两者都要覆盖到）。
        let mut bytes = vec![0u8, 0xFF, 0xFE, 0x01];
        bytes.extend_from_slice(b"text");
        fs::write(workspace.root().join("bin.dat"), &bytes).unwrap();

        assert!(matches!(
            workspace.read_file("bin.dat", &ReadOptions::default()),
            Err(WorkspaceError::BinaryFile { .. })
        ));
        let result = workspace
            .read_file("bin.dat", &ReadOptions::full())
            .unwrap();
        assert!(result.lossy);
    }

    #[test]
    fn write_and_edit_roundtrip() {
        let (_dir, workspace) = fixture();
        workspace
            .write_file("notes/a.txt", "alpha beta gamma")
            .unwrap();
        let result = workspace
            .edit_file("notes/a.txt", "beta", "BETA", false)
            .unwrap();
        assert_eq!(result.replacements, 1);
        let read = workspace
            .read_file("notes/a.txt", &ReadOptions::default())
            .unwrap();
        assert_eq!(read.content, "alpha BETA gamma");
    }

    #[test]
    fn ambiguous_edit_requires_replace_all() {
        let (_dir, workspace) = fixture();
        workspace.write_file("dup.txt", "x x x").unwrap();
        assert!(matches!(
            workspace.edit_file("dup.txt", "x", "y", false),
            Err(WorkspaceError::AmbiguousMatch { matches: 3, .. })
        ));
        let result = workspace.edit_file("dup.txt", "x", "y", true).unwrap();
        assert_eq!(result.replacements, 3);
    }

    #[test]
    fn make_dir_creates_parents_and_refuses_existing() {
        let (_dir, workspace) = fixture();
        let made = workspace.make_dir("a/b/c").unwrap();
        assert_eq!(made.path, "a/b/c");
        assert!(workspace.root().join("a/b/c").is_dir());

        // 第二次要拒绝：界面上"新建文件夹"点了没反应比报一句"已经有了"更让人困惑。
        assert!(matches!(
            workspace.make_dir("a/b/c"),
            Err(WorkspaceError::AlreadyExists { .. })
        ));
        // 越界同样拒绝。
        assert!(workspace.make_dir("../outside").is_err());
    }

    #[test]
    fn rename_moves_and_refuses_to_overwrite() {
        let (_dir, workspace) = fixture();
        let moved = workspace
            .rename_entry("README.md", "docs/README.md")
            .unwrap();
        assert_eq!(moved.to, "docs/README.md");
        assert!(workspace.root().join("docs/README.md").is_file());
        assert!(!workspace.root().join("README.md").exists());

        // 撞上已有的文件不覆盖：覆盖掉的那一份没人能找回来。
        workspace.write_file("a.txt", "a").unwrap();
        workspace.write_file("b.txt", "b").unwrap();
        assert!(matches!(
            workspace.rename_entry("a.txt", "b.txt"),
            Err(WorkspaceError::AlreadyExists { .. })
        ));
        let kept = workspace
            .read_file("b.txt", &ReadOptions::default())
            .unwrap();
        assert_eq!(kept.content, "b");

        assert!(workspace.rename_entry("nope.txt", "x.txt").is_err());
        assert!(workspace.rename_entry("a.txt", "../x.txt").is_err());
    }

    #[test]
    fn remove_file_and_tree_counts_entries() {
        let (_dir, workspace) = fixture();
        let one = workspace.remove_entry("README.md").unwrap();
        assert!(!one.is_dir);
        assert_eq!(one.removed, 1);
        assert!(!workspace.root().join("README.md").exists());

        // `src/` 里两个文件：数出来是 2，目录本身不计。
        let tree = workspace.remove_entry("src").unwrap();
        assert!(tree.is_dir);
        assert_eq!(tree.removed, 2);
        assert!(!workspace.root().join("src").exists());

        // 空路径不许删（那等于删整棵树）。
        assert!(matches!(
            workspace.remove_entry(""),
            Err(WorkspaceError::EmptyPath)
        ));
        assert!(workspace.remove_entry("nope").is_err());
    }

    #[cfg(unix)]
    #[test]
    fn remove_does_not_follow_symlinks() {
        let (dir, workspace) = fixture();
        // 根外面放一个"重要的东西"，工作区里给一个指向它的链接。
        let outside = dir.path().parent().unwrap().join("nmoi-outside.txt");
        std::fs::write(&outside, "keep me").unwrap();
        let link = workspace.root().join("link.txt");
        std::os::unix::fs::symlink(&outside, &link).unwrap();

        workspace.remove_entry("link.txt").unwrap();
        assert!(!link.exists());
        assert_eq!(std::fs::read_to_string(&outside).unwrap(), "keep me");
        let _ = std::fs::remove_file(&outside);
    }

    #[test]
    fn list_reports_modified_time() {
        let (_dir, workspace) = fixture();
        let result = workspace.list_dir("", &ListOptions::default()).unwrap();
        let readme = result
            .entries
            .iter()
            .find(|entry| entry.name == "README.md")
            .expect("README.md 应当在列表里");
        assert!(readme.modified_ms > 0, "改过时间要给出来：{readme:?}");
    }

    #[test]
    fn list_dir_sorts_dirs_first_across_depths() {
        let (_dir, workspace) = fixture();
        let root = workspace.root();
        std::fs::create_dir_all(root.join("a/b/c")).unwrap();
        std::fs::write(root.join("a/b/c/deep.txt"), "x").unwrap();
        std::fs::write(root.join("a/b/mid.txt"), "x").unwrap();
        std::fs::write(root.join("z.txt"), "x").unwrap();
        let options = ListOptions {
            depth: 5,
            ..ListOptions::default()
        };
        let result = workspace.list_dir("", &options).unwrap();
        let paths: Vec<&str> = result.entries.iter().map(|e| e.path.as_str()).collect();
        assert!(paths.contains(&"a/b/c/deep.txt"), "{paths:?}");
        assert!(paths.contains(&"a/b/mid.txt"), "{paths:?}");
        // 目录全部在前、文件全部在后；两段各自按 path 升序。
        let first_file = result
            .entries
            .iter()
            .position(|entry| !entry.is_dir)
            .expect("应当有文件");
        assert!(result.entries[..first_file]
            .iter()
            .all(|entry| entry.is_dir));
        assert!(result.entries[first_file..]
            .iter()
            .all(|entry| !entry.is_dir));
        let dir_paths: Vec<&str> = result.entries[..first_file]
            .iter()
            .map(|entry| entry.path.as_str())
            .collect();
        let mut sorted_dirs = dir_paths.clone();
        sorted_dirs.sort();
        assert_eq!(dir_paths, sorted_dirs);
        let file_paths: Vec<&str> = result.entries[first_file..]
            .iter()
            .map(|entry| entry.path.as_str())
            .collect();
        let mut sorted_files = file_paths.clone();
        sorted_files.sort();
        assert_eq!(file_paths, sorted_files);
    }

    #[test]
    fn lists_directory_with_dirs_first() {
        let (_dir, workspace) = fixture();
        let result = workspace.list_dir("", &ListOptions::default()).unwrap();
        assert!(result
            .entries
            .iter()
            .any(|entry| entry.name == "src" && entry.is_dir));
        assert_eq!(result.entries[0].name, "src");
    }

    #[test]
    fn finds_files_with_glob() {
        let (_dir, workspace) = fixture();
        let result = workspace.find("**/*.rs", &FindOptions::default()).unwrap();
        assert_eq!(result.matches, vec!["src/lib.rs", "src/main.rs"]);

        let single = workspace.find("src/*.rs", &FindOptions::default()).unwrap();
        assert_eq!(single.matches.len(), 2);
    }

    #[test]
    fn searches_text() {
        let (_dir, workspace) = fixture();
        let result = workspace
            .search("hello", &SearchOptions::default())
            .unwrap();
        assert_eq!(result.hits.len(), 1);
        assert_eq!(result.hits[0].path, "README.md");
        assert_eq!(result.hits[0].line, 2);
    }

    #[test]
    fn glob_semantics() {
        assert!(glob_match("*.rs", "main.rs"));
        assert!(!glob_match("*.rs", "src/main.rs"));
        assert!(glob_match("src/**/*.rs", "src/a/b/main.rs"));
        assert!(glob_match("src/**/*.rs", "src/main.rs"));
        assert!(glob_match("a?c", "abc"));
        assert!(!glob_match("a?c", "a/c"));
        assert!(glob_match("**", "any/deep/path"));
        assert!(glob_match("**", "single"));
        assert!(glob_match("src/**", "src/a/b/c.rs"));
        assert!(!glob_match("src/**", "lib/a.rs"));
    }

    // ---- fd 链：判类型与动手是同一个对象（审查报告第 2 条）----

    /// FIFO 必须先判类型再读。以前 `fs::metadata` 只判 `is_dir()`，
    /// 于是 `fs::read` 在一个命名管道上会一直等到有人来写——整条会话挂在那儿。
    #[cfg(unix)]
    #[test]
    fn reading_a_fifo_fails_instead_of_blocking() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let fifo = workspace.root().join("pipe");
        let cname = std::ffi::CString::new(fifo.to_string_lossy().as_bytes()).unwrap();
        let made = unsafe { libc::mkfifo(cname.as_ptr(), 0o600) };
        assert_eq!(made, 0, "mkfifo 失败：{}", std::io::Error::last_os_error());

        // 这一行必须在"没有写端"的状态下返回。挂住的话测试会超时——
        // 那也正是它在真机上的样子，所以不能用超时兜，只能靠 `O_NONBLOCK`。
        let result = workspace.read_file("pipe", &ReadOptions::default());
        assert!(
            matches!(result, Err(WorkspaceError::NotAFile { .. })),
            "FIFO 该按'不是文件'拒绝，实际：{result:?}"
        );
    }

    /// 设备节点同样不是文件，同样不该被 `fs::read` 拖住。
    #[cfg(unix)]
    #[test]
    fn reading_a_device_node_is_refused() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        // `/dev/null` 是字符设备，指向它的链接落在根内、目标在根外。
        std::os::unix::fs::symlink("/dev/null", workspace.root().join("dev")).unwrap();
        let result = workspace.read_file("dev", &ReadOptions::default());
        assert!(
            matches!(
                result,
                Err(WorkspaceError::OutsideRoot { .. }) | Err(WorkspaceError::NotAFile { .. })
            ),
            "设备节点该被拒，实际：{result:?}"
        );
    }

    /// `force_full` 不放开内存上限。以前它连 `HARD_FILE_CAP` 一起放开，
    /// 于是工作区里一个从网上下来的大文件被 `force_full=true` 读一次就把进程吃满。
    #[test]
    fn force_full_still_respects_the_memory_cap() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        // 造一个超过上限的文件。稀疏写：不真占 64 MiB 磁盘，只让 `len()` 越界。
        let path = workspace.root().join("huge.bin");
        let file = fs::File::create(path).unwrap();
        file.set_len(HARD_FILE_CAP + 1).unwrap();
        drop(file);

        let result = workspace.read_file("huge.bin", &ReadOptions::full());
        assert!(
            matches!(result, Err(WorkspaceError::FileTooLarge { .. })),
            "force_full 也不该读超上限，实际：{result:?}"
        );
    }

    /// 上限是两侧都要试的：正好等于上限能读，多一个字节就拒。
    ///
    /// 只试中间那一档的话，"`>` 写成 `>=`"和"`>=` 写成 `>`"两种错都说得通。
    /// 这一条用 `take(cap + 1)` 那一层兜：文件在 `fstat` 之后继续变大也不会读超，
    /// 读满 `cap + 1` 就说明它已经超过上限了。
    #[test]
    fn the_memory_cap_is_enforced_on_both_sides() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let path = workspace.root().join("edge.txt");

        // 界内：正好等于上限。内容必须是真的文本——`set_len` 造出来的是零字节，
        // 那会先被二进制判定拦下来，测的就不是上限了。
        {
            use std::io::Write;
            let mut inside = fs::File::create(&path).unwrap();
            let chunk = vec![b'a'; 1024 * 1024];
            for _ in 0..64 {
                inside.write_all(&chunk).unwrap();
            }
        }
        let ok = workspace.read_file("edge.txt", &ReadOptions::default());
        assert!(
            ok.is_ok(),
            "正好等于上限应当读得出来（会被分页截断），实际：{ok:?}"
        );

        // 界外：多一个字节。
        let outside = fs::File::create(&path).unwrap();
        outside.set_len(HARD_FILE_CAP + 1).unwrap();
        drop(outside);
        let refused = workspace.read_file("edge.txt", &ReadOptions::default());
        assert!(
            matches!(refused, Err(WorkspaceError::FileTooLarge { .. })),
            "多一个字节就该拒，实际：{refused:?}"
        );
    }

    /// 读允许跟随"落在根内"的链接：工作区里指回自己的链接很常见，
    /// 一律拒绝会让正常文件读不出来。
    #[cfg(unix)]
    #[test]
    fn reading_follows_a_link_that_stays_inside() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        workspace.write_file("real.txt", "内容\n").unwrap();
        std::os::unix::fs::symlink(
            workspace.root().join("real.txt"),
            workspace.root().join("alias.txt"),
        )
        .unwrap();

        let result = workspace
            .read_file("alias.txt", &ReadOptions::default())
            .unwrap();
        assert!(result.content.contains("内容"));
    }

    /// 指向根外的链接，读也要拒。
    #[cfg(unix)]
    #[test]
    fn reading_refuses_a_link_that_leaves_the_root() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let victim = outside_target(&dir);
        std::os::unix::fs::symlink(victim, workspace.root().join("out.txt")).unwrap();

        let result = workspace.read_file("out.txt", &ReadOptions::default());
        assert!(
            matches!(result, Err(WorkspaceError::OutsideRoot { .. })),
            "根外链接该拒，实际：{result:?}"
        );
    }

    /// 中间某一段是链接（指向根内）时读得出来，指向根外时拒绝。
    #[cfg(unix)]
    #[test]
    fn reading_through_a_middle_link_respects_the_root() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        workspace.write_file("inner/deep.txt", "里层\n").unwrap();
        std::os::unix::fs::symlink(workspace.root().join("inner"), workspace.root().join("mid"))
            .unwrap();

        let inside = workspace
            .read_file("mid/deep.txt", &ReadOptions::default())
            .unwrap();
        assert!(inside.content.contains("里层"));

        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        fs::write(outside.join("secret.txt"), "秘密\n").unwrap();
        std::os::unix::fs::symlink(&outside, workspace.root().join("escape")).unwrap();

        let refused = workspace.read_file("escape/secret.txt", &ReadOptions::default());
        assert!(
            matches!(refused, Err(WorkspaceError::OutsideRoot { .. })),
            "根外中间链接该拒，实际：{refused:?}"
        );
    }

    /// 编辑时"读到的就是写回去的那一份"：同一个 fd 上先读后写。
    #[test]
    fn edit_keeps_read_and_write_on_the_same_file() {
        let (_dir, workspace) = fixture();
        workspace
            .write_file("note.txt", "alpha beta gamma\n")
            .unwrap();
        let result = workspace
            .edit_file("note.txt", "beta", "BETA", false)
            .unwrap();
        assert_eq!(result.replacements, 1);
        assert_eq!(
            workspace
                .read_file("note.txt", &ReadOptions::default())
                .unwrap()
                .content,
            "alpha BETA gamma\n"
        );
    }

    /// 新内容比旧的短时必须截断，否则尾巴留在文件里。
    #[test]
    fn edit_truncates_when_the_result_is_shorter() {
        let (_dir, workspace) = fixture();
        workspace
            .write_file("trim.txt", "一行很长的旧内容，要被换短\n")
            .unwrap();
        workspace
            .edit_file("trim.txt", "一行很长的旧内容，要被换短", "短", false)
            .unwrap();
        let read = workspace
            .read_file("trim.txt", &ReadOptions::default())
            .unwrap();
        // 换掉的是那一行正文，行尾的换行不在 `old` 里，所以它会留下——
        // 关键是旧内容后面那段尾巴不能跟着留下来。
        assert_eq!(read.content, "短\n");
        assert_eq!(read.total_bytes, 4);
    }

    /// 编辑一条指向根外的链接必须拒绝，且根外那个文件一个字都不能变。
    #[cfg(unix)]
    #[test]
    fn edit_refuses_to_write_through_a_middle_link() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = Workspace::open(dir.path().join("ws")).unwrap();
        let outside = dir.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        fs::write(outside.join("victim.txt"), "原始内容\n").unwrap();
        std::os::unix::fs::symlink(&outside, workspace.root().join("link")).unwrap();

        let result = workspace.edit_file("link/victim.txt", "原始内容", "被改了", false);
        assert!(
            matches!(result, Err(WorkspaceError::OutsideRoot { .. })),
            "该拒，实际：{result:?}"
        );
        assert_eq!(
            fs::read_to_string(outside.join("victim.txt")).unwrap(),
            "原始内容\n"
        );
    }

    /// 写一个不存在的多级路径：父目录逐段 `mkdirat` 建出来。
    #[test]
    fn write_creates_missing_parents() {
        let (_dir, workspace) = fixture();
        workspace.write_file("a/b/c/deep.txt", "深\n").unwrap();
        assert!(workspace.root().join("a/b/c/deep.txt").is_file());
    }

    /// 改名不覆盖已有目标。
    #[test]
    fn rename_still_refuses_to_overwrite() {
        let (_dir, workspace) = fixture();
        workspace.write_file("one.txt", "1").unwrap();
        workspace.write_file("two.txt", "2").unwrap();
        assert!(matches!(
            workspace.rename_entry("one.txt", "two.txt"),
            Err(WorkspaceError::AlreadyExists { .. })
        ));
        assert_eq!(
            workspace
                .read_file("two.txt", &ReadOptions::default())
                .unwrap()
                .content,
            "2"
        );
    }

    /// 改名时源不存在要报 `NotFound`，不是静默成功。
    #[test]
    fn rename_reports_a_missing_source() {
        let (_dir, workspace) = fixture();
        assert!(matches!(
            workspace.rename_entry("nope.txt", "other.txt"),
            Err(WorkspaceError::NotFound { .. })
        ));
    }
}
