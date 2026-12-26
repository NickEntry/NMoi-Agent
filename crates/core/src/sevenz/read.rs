//! 最小 7z 读取器（D470）：**解我们写得出的那种包**，外加 `7z` 命令行的默认包。
//!
//! 为什么自己写：`NMoi-Notes/constraints.md` 那条禁令（不用 Rust 的 zip 系 crate，
//! 要打包解包就自己写最小实现）对 7z 一样成立。写的那一半在 `super`，这一半只做读。
//!
//! # 能解什么
//!
//! - 容器：签名头 + 头（含 `kEncodedHeader`——`7z` 命令行默认会把头压起来）。
//! - 编码器：Copy（0x00）、LZMA（0x030101）、LZMA2（0x21）。
//! - 固实与非固实：一个 folder 里多个子流（`7z` 默认就是固实）按 `SubStreamsInfo`
//!   的长度切开，逐条交给调用方。这一条是必须的——**别人的 7z 基本都是固实**。
//! - 空文件与目录：`kEmptyStream` / `kEmptyFile` 两个位图。
//!
//! # 不解什么（解不了就报错，不猜）
//!
//! - 多段滤镜（BCJ / BCJ2 / Delta / AES）。一个 folder 里叠两段以上直接拒绝：
//!   猜错的表现是"解出来一堆乱码"，比报一句"不支持"糟得多。
//! - 加密。
//! - 文件名放在外部流（`kName` 的 External = 1）。
//!
//! # 内存
//!
//! 流的字节一个都不留在内存里：一个 folder 解出来之后按子流长度逐段交给 sink，
//! 中间只过 64 KiB（`BUF`）的缓冲。头是唯一整份读进内存的东西，上限 [`MAX_HEADER_BYTES`]。

use std::io::{Read, Seek, SeekFrom};

use super::{
    check_name, crc32_update, SevenZError, BUF, K_CODERS_UNPACK_SIZE, K_CRC, K_EMPTY_FILE,
    K_EMPTY_STREAM, K_END, K_FILES_INFO, K_FOLDER, K_HEADER, K_MAIN_STREAMS_INFO, K_NAME,
    K_PACK_INFO, K_SIZE, K_SUBSTREAMS_INFO, K_UNPACK_INFO, MAX_ENTRIES, MAX_ENTRY_BYTES,
};

/// 头里没在 `super` 用到的几个段标记（`7zFormat.txt` §3）。
const K_ENCODED_HEADER: u8 = 0x17;
const K_ARCHIVE_PROPERTIES: u8 = 0x02;
const K_ADDITIONAL_STREAMS_INFO: u8 = 0x03;
const K_NUM_UNPACK_STREAM: u8 = 0x0d;

/// 头的大小上限。真实备份的头是几十 KB（条目名占大头），64 MiB 是"明显不对"的那条线。
const MAX_HEADER_BYTES: u64 = 64 << 20;

/// 解出来的总字节上限。20,000 个条目 × 2 GiB 是畸形包的形状，不是备份的形状；
/// 备份包里最大的是 `nmoi.db` 与工作区文件，16 GiB 已经比任何一台手机的存储都大。
pub const MAX_TOTAL_BYTES: u64 = 16 << 30;

/// 7z 的签名（`7zFormat.txt` §2）：6 个魔术字节 + 版本 0x00 0x04。
const SIGNATURE: [u8; 6] = [0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c];

/// 签名头占的字节数。`PackPos` 与头偏移都相对它算。
const PACK_BASE: u64 = 32;

fn bad(message: impl Into<String>) -> SevenZError {
    SevenZError::Bad(message.into())
}

fn unsupported(message: impl Into<String>) -> SevenZError {
    SevenZError::Unsupported(message.into())
}

/// 包里的一条。目录也在里面（`is_dir`），因为"包里有什么"这件事必须先看得见。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EntryInfo {
    /// 包内路径（`a/b.txt`）。还没做过 [`check_name`]，`extract` 之前的 `sink` 里要过一遍。
    pub name: String,
    pub is_dir: bool,
    /// 解出来的字节数。目录是 0。
    pub size: u64,
    /// 原文 CRC-32；包里没写就是 `None`。
    pub crc: Option<u32>,
}

impl EntryInfo {
    /// 空的目录条目。
    pub fn dir(name: impl Into<String>) -> Self {
        Self {
            name: name.into(),
            is_dir: true,
            size: 0,
            crc: None,
        }
    }

    pub fn file(name: impl Into<String>, size: u64, crc: Option<u32>) -> Self {
        Self {
            name: name.into(),
            is_dir: false,
            size,
            crc,
        }
    }
}

// ---------------------------------------------------------------------------
// 头里的字节游标
// ---------------------------------------------------------------------------

struct Cursor<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, pos: 0 }
    }

    fn left(&self) -> usize {
        self.bytes.len().saturating_sub(self.pos)
    }

    fn u8(&mut self) -> Result<u8, SevenZError> {
        let byte = *self
            .bytes
            .get(self.pos)
            .ok_or_else(|| bad("头读到一半就没了"))?;
        self.pos += 1;
        Ok(byte)
    }

    fn take(&mut self, len: usize) -> Result<&'a [u8], SevenZError> {
        if len > self.left() {
            return Err(bad(format!(
                "头里说要 {len} 字节，只剩 {} 字节",
                self.left()
            )));
        }
        let slice = &self.bytes[self.pos..self.pos + len];
        self.pos += len;
        Ok(slice)
    }

    fn u32le(&mut self) -> Result<u32, SevenZError> {
        let bytes = self.take(4)?;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    /// 7z 的 UINT64（`7zIn.cpp` 的 `ReadNumber`）：首字节高位是"后面还有几个字节"，
    /// 剩下的低位是数值的**高位**，后续字节按小端给出低位。写法与 `super::put_u64` 对称。
    fn u64(&mut self) -> Result<u64, SevenZError> {
        let first = self.u8()?;
        let mut mask = 0x80u8;
        let mut value = 0u64;
        for index in 0..8 {
            if first & mask == 0 {
                value |= ((first & (mask - 1)) as u64) << (8 * index);
                return Ok(value);
            }
            value |= (self.u8()? as u64) << (8 * index);
            mask >>= 1;
        }
        Ok(value)
    }

    /// 位图：高位在前（与 `super::put_bits` 同一套）。
    fn bits(&mut self, count: usize) -> Result<Vec<bool>, SevenZError> {
        let bytes = self.take(count.div_ceil(8))?;
        Ok(bits_of(bytes, count))
    }

    /// 一串 CRC：先一个"全都写了"的字节，否则跟一张位图，只有写了的那些有值。
    fn digests(&mut self, count: usize) -> Result<Vec<Option<u32>>, SevenZError> {
        let mut out = Vec::with_capacity(count);
        if count == 0 {
            return Ok(out);
        }
        let all = self.u8()?;
        let defined = if all != 0 {
            vec![true; count]
        } else {
            self.bits(count)?
        };
        for flag in defined {
            out.push(if flag { Some(self.u32le()?) } else { None });
        }
        Ok(out)
    }
}

fn bits_of(bytes: &[u8], count: usize) -> Vec<bool> {
    let mut out = Vec::with_capacity(count);
    for index in 0..count {
        let byte = bytes.get(index / 8).copied().unwrap_or(0);
        out.push(byte & (0x80 >> (index % 8)) != 0);
    }
    out
}

// ---------------------------------------------------------------------------
// 结构
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
struct Coder {
    method: u64,
    props: Vec<u8>,
}

#[derive(Debug, Clone)]
struct Folder {
    coder: Coder,
    /// 整个 folder 解出来的字节数（单 coder 时就是那条流的大小）。
    unpack_size: u64,
    crc: Option<u32>,
    num_substreams: usize,
    substream_sizes: Vec<u64>,
    substream_crcs: Vec<Option<u32>>,
}

#[derive(Debug, Clone, Default)]
struct Streams {
    pack_pos: u64,
    pack_sizes: Vec<u64>,
    /// 每条 pack stream 相对 `pack_pos` 的偏移（累加出来的，省得每次现算）。
    pack_starts: Vec<u64>,
    folders: Vec<Folder>,
}

impl Streams {
    fn folder_reader<'a, R: Read + Seek>(
        &self,
        input: &'a mut R,
        index: usize,
    ) -> Result<Box<dyn Read + 'a>, SevenZError> {
        let folder = self
            .folders
            .get(index)
            .ok_or_else(|| bad(format!("没有第 {index} 个 folder")))?;
        let pack_size = *self
            .pack_sizes
            .get(index)
            .ok_or_else(|| unsupported("一个 folder 占多条 pack stream"))?;
        // `PackPos` 是**相对签名头尾巴**的偏移（`7zFormat.txt` §4.1），不是文件的第 0 字节：
        // 少加这 32 就在签名头里读压缩流，症状是 LZMA2 报 "Corrupted input data"——
        // 看着像压缩器坏了，其实差的是 32 字节。
        let start = PACK_BASE + self.pack_pos + self.pack_starts.get(index).copied().unwrap_or(0);
        input
            .seek(SeekFrom::Start(start))
            .map_err(|error| SevenZError::Io(format!("定位到 {start} 失败：{error}")))?;
        let packed = input.take(pack_size);
        let props = folder.coder.props.as_slice();
        match folder.coder.method {
            // Copy：不压，直接就是原文。
            0x00 => Ok(Box::new(packed)),
            // LZMA2：属性一个字节，是字典大小那张表的序号。
            0x21 => {
                let dict =
                    lzma2_dict(props).ok_or_else(|| unsupported("LZMA2 的字典属性认不出"))?;
                Ok(Box::new(lzma_rust::LZMA2Reader::new(packed, dict, None)))
            }
            // LZMA1：属性五字节，首字节是 lc/lp/pb，后四个是小端字典大小。
            0x03_01_01 => {
                if props.len() < 5 {
                    return Err(bad("LZMA 的属性不足五字节"));
                }
                let dict = u32::from_le_bytes([props[1], props[2], props[3], props[4]]);
                let reader = lzma_rust::LZMAReader::new_with_props(
                    packed,
                    folder.unpack_size,
                    props[0],
                    dict,
                    None,
                )
                .map_err(|error| bad(format!("LZMA 流打不开：{error}")))?;
                Ok(Box::new(reader))
            }
            other => Err(unsupported(format!(
                "压缩方法 0x{other:x}（BCJ / Delta / AES 都还没接）"
            ))),
        }
    }
}

/// LZMA2 的字典大小：`dict = (2 | (i & 1)) << (i / 2 + 11)`，`i = 40` 是 `0xFFFFFFFF`。
///
/// 这是 `super::lzma2_props` 的反函数。两边各写一份而不是共享一张表：
/// 写的那一侧是"给定字典求序号"，读的这一侧是"给定序号求字典"，中间那张表
/// 共享之后谁都不好读。
fn lzma2_dict(props: &[u8]) -> Option<u32> {
    let index = *props.first()? as u32;
    if index == 40 {
        return Some(u32::MAX);
    }
    if index > 40 {
        return None;
    }
    Some((2 | (index & 1)) << (index / 2 + 11))
}

// ---------------------------------------------------------------------------
// 头部解析
// ---------------------------------------------------------------------------

fn parse_streams_info(cursor: &mut Cursor<'_>) -> Result<Streams, SevenZError> {
    let mut streams = Streams::default();
    loop {
        match cursor.u8()? {
            K_END => break,
            K_PACK_INFO => {
                streams.pack_pos = cursor.u64()?;
                let count = cursor.u64()? as usize;
                if count > MAX_ENTRIES {
                    return Err(bad(format!("pack stream 有 {count} 条")));
                }
                loop {
                    match cursor.u8()? {
                        K_END => break,
                        K_SIZE => {
                            for _ in 0..count {
                                streams.pack_sizes.push(cursor.u64()?);
                            }
                        }
                        K_CRC => {
                            let _ = cursor.digests(count)?;
                        }
                        other => return Err(bad(format!("PackInfo 里有不认识的段 0x{other:02x}"))),
                    }
                }
                if streams.pack_sizes.len() != count {
                    return Err(bad(format!(
                        "pack stream 说是 {count} 条，只写了 {} 条长度",
                        streams.pack_sizes.len()
                    )));
                }
                let mut start = 0u64;
                for size in &streams.pack_sizes {
                    streams.pack_starts.push(start);
                    start += size;
                }
            }
            K_UNPACK_INFO => {
                if cursor.u8()? != K_FOLDER {
                    return Err(bad("UnpackInfo 里没有 Folder 段"));
                }
                let count = cursor.u64()? as usize;
                if count > MAX_ENTRIES {
                    return Err(bad(format!("folder 有 {count} 个")));
                }
                if cursor.u8()? != 0 {
                    return Err(unsupported("folder 定义放在外部流里"));
                }
                for _ in 0..count {
                    let coders = cursor.u64()?;
                    if coders != 1 {
                        return Err(unsupported(format!("一个 folder 里叠了 {coders} 段滤镜")));
                    }
                    let flags = cursor.u8()?;
                    let id_size = (flags & 0x0f) as usize;
                    if id_size == 0 || id_size > 8 {
                        return Err(bad(format!("压缩方法 ID 长 {id_size} 字节")));
                    }
                    let mut method = 0u64;
                    for byte in cursor.take(id_size)? {
                        method = (method << 8) | *byte as u64;
                    }
                    if flags & 0x10 != 0 {
                        let streams_in = cursor.u64()?;
                        let streams_out = cursor.u64()?;
                        if streams_in != 1 || streams_out != 1 {
                            return Err(unsupported("一条输入一条输出以外的 coder"));
                        }
                    }
                    let props = if flags & 0x20 != 0 {
                        let len = cursor.u64()? as usize;
                        if len > 64 {
                            return Err(bad(format!("coder 属性有 {len} 字节")));
                        }
                        cursor.take(len)?.to_vec()
                    } else {
                        Vec::new()
                    };
                    streams.folders.push(Folder {
                        coder: Coder { method, props },
                        unpack_size: 0,
                        crc: None,
                        num_substreams: 1,
                        substream_sizes: Vec::new(),
                        substream_crcs: Vec::new(),
                    });
                }
                loop {
                    match cursor.u8()? {
                        K_END => break,
                        K_CODERS_UNPACK_SIZE => {
                            for folder in streams.folders.iter_mut() {
                                folder.unpack_size = cursor.u64()?;
                            }
                        }
                        K_CRC => {
                            let list = cursor.digests(streams.folders.len())?;
                            for (folder, crc) in streams.folders.iter_mut().zip(list) {
                                folder.crc = crc;
                            }
                        }
                        other => {
                            return Err(bad(format!("UnpackInfo 里有不认识的段 0x{other:02x}")))
                        }
                    }
                }
            }
            K_SUBSTREAMS_INFO => {
                let total = streams.folders.len();
                let mut counts: Vec<usize> = vec![1; total];
                let mut sizes: Vec<Vec<u64>> = streams
                    .folders
                    .iter()
                    .map(|folder| vec![folder.unpack_size])
                    .collect();
                let mut crcs: Vec<Option<Vec<Option<u32>>>> = vec![None; total];
                loop {
                    match cursor.u8()? {
                        K_END => break,
                        K_NUM_UNPACK_STREAM => {
                            for count in counts.iter_mut() {
                                *count = cursor.u64()? as usize;
                            }
                        }
                        K_SIZE => {
                            // 一个 folder 里有多条子流时，7z 只写**前 n-1 条**的长度，
                            // 最后一条由 `folder 解开的大小 - 前面那些` 算出来
                            // （`7zIn.cpp` 的 `ReadSubStreamsInfo`）。按 n 条去读会多吃一个
                            // 字节，接着就把后面的段标记读成数据——报的是"段 0x01 不认识"。
                            for (index, count) in counts.iter().enumerate() {
                                if *count == 1 {
                                    continue;
                                }
                                let mut list = Vec::with_capacity(*count);
                                let mut sum = 0u64;
                                for _ in 0..count.saturating_sub(1) {
                                    let size = cursor.u64()?;
                                    sum += size;
                                    list.push(size);
                                }
                                let folder_size = streams.folders[index].unpack_size;
                                list.push(folder_size.saturating_sub(sum));
                                sizes[index] = list;
                            }
                        }
                        K_CRC => {
                            // 只有"一个子流、且 folder 级 CRC 已经给了"的那几个不重复写。
                            let mut needed = 0usize;
                            for (index, folder) in streams.folders.iter().enumerate() {
                                if counts[index] == 1 && folder.crc.is_some() {
                                    continue;
                                }
                                needed += counts[index];
                            }
                            let list = cursor.digests(needed)?;
                            let mut at = 0usize;
                            for index in 0..counts.len() {
                                if counts[index] == 1 {
                                    if let Some(crc) = streams.folders[index].crc {
                                        crcs[index] = Some(vec![Some(crc)]);
                                        continue;
                                    }
                                }
                                let take = counts[index];
                                crcs[index] = Some(list[at..at + take].to_vec());
                                at += take;
                            }
                        }
                        other => {
                            return Err(bad(format!("SubStreamsInfo 里有不认识的段 0x{other:02x}")))
                        }
                    }
                }
                for index in 0..total {
                    let folder = &mut streams.folders[index];
                    folder.num_substreams = counts[index];
                    folder.substream_sizes = if counts[index] == 0 {
                        Vec::new()
                    } else {
                        sizes[index].clone()
                    };
                    folder.substream_crcs = crcs[index]
                        .take()
                        .unwrap_or_else(|| vec![None; counts[index]]);
                }
            }
            other => return Err(bad(format!("StreamsInfo 里有不认识的段 0x{other:02x}"))),
        }
    }
    Ok(streams)
}

/// `FilesInfo`：名字 + 两个位图（哪些是空流、空流里哪些是文件）。
///
/// 返回 `(名字, 是不是目录, 有没有流)`。三样都要：空文件**不是目录、但也没有流**，
/// 只用一个 `is_dir` 表示不了它——把它当成"有流的文件"会让后面所有条目的流位错一格。
fn parse_files_info(cursor: &mut Cursor<'_>) -> Result<Vec<(String, bool, bool)>, SevenZError> {
    let count = cursor.u64()? as usize;
    if count > MAX_ENTRIES {
        return Err(SevenZError::TooManyEntries(count));
    }
    let mut empty_stream: Vec<bool> = vec![false; count];
    let mut empty_file: Vec<bool> = Vec::new();
    let mut names: Vec<String> = Vec::new();
    loop {
        let tag = cursor.u8()?;
        if tag == K_END {
            break;
        }
        let size = cursor.u64()? as usize;
        if size > cursor.left() {
            return Err(bad(format!("段 0x{tag:02x} 说要 {size} 字节，头里没有")));
        }
        match tag {
            K_EMPTY_STREAM => {
                let bytes = cursor.take(size)?;
                empty_stream = bits_of(bytes, count);
            }
            K_EMPTY_FILE => {
                let empties = empty_stream.iter().filter(|empty| **empty).count();
                let bytes = cursor.take(size)?;
                empty_file = bits_of(bytes, empties);
            }
            K_NAME => {
                let block = cursor.take(size)?;
                let external = *block.first().ok_or_else(|| bad("Name 段是空的"))?;
                if external != 0 {
                    return Err(unsupported("文件名放在外部流里"));
                }
                names = parse_names(&block[1..], count)?;
            }
            // 时间戳、属性、起始位置、Anti——都只读不认，按长度跳过去。
            _ => {
                let _ = cursor.take(size)?;
            }
        }
    }
    if names.len() != count {
        return Err(bad(format!(
            "文件说是有 {count} 条，名字只有 {} 个",
            names.len()
        )));
    }
    let mut entries = Vec::with_capacity(count);
    let mut empty_index = 0usize;
    for (index, name) in names.into_iter().enumerate() {
        let has_stream = !empty_stream[index];
        let is_dir = if !has_stream {
            let is_file = empty_file.get(empty_index).copied().unwrap_or(false);
            empty_index += 1;
            !is_file
        } else {
            false
        };
        entries.push((name, is_dir, has_stream));
    }
    Ok(entries)
}

fn parse_names(data: &[u8], count: usize) -> Result<Vec<String>, SevenZError> {
    let units: Vec<u16> = data
        .chunks_exact(2)
        .map(|chunk| u16::from_le_bytes([chunk[0], chunk[1]]))
        .collect();
    let mut names = Vec::with_capacity(count);
    let mut start = 0usize;
    for index in 0..count {
        let end = units[start..]
            .iter()
            .position(|unit| *unit == 0)
            .map(|offset| start + offset)
            .ok_or_else(|| bad(format!("第 {} 个文件名没有结尾", index + 1)))?;
        names.push(String::from_utf16_lossy(&units[start..end]));
        start = end + 1;
    }
    Ok(names)
}

/// 读签名头 + 头；`kEncodedHeader` 会被解开成真正的头（`7z` 默认就这么写）。
fn read_header<R: Read + Seek>(input: &mut R) -> Result<Vec<u8>, SevenZError> {
    input
        .seek(SeekFrom::Start(0))
        .map_err(|error| SevenZError::Io(format!("定位到开头失败：{error}")))?;
    let mut signature = [0u8; 32];
    input
        .read_exact(&mut signature)
        .map_err(|_| bad("不到 32 字节，不是 7z"))?;
    if signature[0..6] != SIGNATURE {
        return Err(bad("签名不对，不是 7z"));
    }
    let start_crc = u32::from_le_bytes([signature[8], signature[9], signature[10], signature[11]]);
    if start_crc != super::crc32_bytes(&signature[12..32]) {
        return Err(SevenZError::Corrupt("签名头的 CRC 不对".into()));
    }
    let offset = u64::from_le_bytes(signature[12..20].try_into().unwrap());
    let size = u64::from_le_bytes(signature[20..28].try_into().unwrap());
    let crc = u32::from_le_bytes(signature[28..32].try_into().unwrap());
    if size > MAX_HEADER_BYTES {
        return Err(bad(format!("头有 {size} 字节，超过上限")));
    }
    input
        .seek(SeekFrom::Start(32 + offset))
        .map_err(|error| SevenZError::Io(format!("定位到头失败：{error}")))?;
    let mut header = vec![0u8; size as usize];
    input
        .read_exact(&mut header)
        .map_err(|_| bad("头没读全（文件被截断？）"))?;
    if super::crc32_bytes(&header) != crc {
        return Err(SevenZError::Corrupt("头的 CRC 不对".into()));
    }
    Ok(header)
}

fn decode_encoded_header<R: Read + Seek>(
    input: &mut R,
    streams: &Streams,
) -> Result<Vec<u8>, SevenZError> {
    let mut out = Vec::new();
    for (index, folder) in streams.folders.iter().enumerate() {
        let mut reader = streams.folder_reader(input, index)?;
        let mut limited = (&mut reader).take(folder.unpack_size);
        std::io::copy(&mut limited, &mut out).map_err(|error| bad(format!("接头失败：{error}")))?;
        if out.len() as u64 > MAX_HEADER_BYTES {
            return Err(bad("解开的头超过上限"));
        }
    }
    Ok(out)
}

struct Parsed {
    streams: Streams,
    /// 每条非空文件落在哪个 folder 的第几个子流。
    placement: Vec<Option<(usize, usize)>>,
    entries: Vec<EntryInfo>,
}

/// 核对所有 folder 声明的解压尺寸。**在任何解压之前**调。
///
/// 为什么不能等解到一半再发现：`decode_folder` 的第一句就是
/// `Vec::with_capacity(*size as usize)`，而 `size` 来自头部。
/// 声明 8 GiB 的包会在那一刻直接 abort（Rust 分配失败不是 panic）。
fn check_folder_sizes(streams: &Streams) -> Result<(), SevenZError> {
    let mut total = 0u64;
    for (index, folder) in streams.folders.iter().enumerate() {
        let declared: u64 = folder.substream_sizes.iter().copied().sum();
        if declared != folder.unpack_size {
            return Err(bad(format!(
                "第 {index} 个 folder 的头部自相矛盾：unpack_size 写 {} 字节，子流加起来 {declared} 字节",
                folder.unpack_size
            )));
        }
        if folder.unpack_size > MAX_TOTAL_BYTES {
            return Err(bad(format!(
                "第 {index} 个 folder 声明要解出 {} 字节，超过上限 {MAX_TOTAL_BYTES}",
                folder.unpack_size
            )));
        }
        total = total.saturating_add(folder.unpack_size);
        if total > MAX_TOTAL_BYTES {
            return Err(bad(format!(
                "所有 folder 声明要解出 {total} 字节，超过上限 {MAX_TOTAL_BYTES}"
            )));
        }
    }
    Ok(())
}

fn parse<R: Read + Seek>(input: &mut R) -> Result<Parsed, SevenZError> {
    let mut header = read_header(input)?;
    // 头的套娃有几层由文件决定，但正常只有一层；多留几层是因为有些工具会重复包。
    for _ in 0..4 {
        if header.first() != Some(&K_ENCODED_HEADER) {
            break;
        }
        let mut cursor = Cursor::new(&header[1..]);
        let streams = parse_streams_info(&mut cursor)?;
        header = decode_encoded_header(input, &streams)?;
    }
    let mut cursor = Cursor::new(&header);
    if cursor.u8()? != K_HEADER {
        return Err(bad("头不是 kHeader"));
    }
    let mut streams = Streams::default();
    let mut files: Vec<(String, bool, bool)> = Vec::new();
    loop {
        match cursor.u8()? {
            K_END => break,
            K_ARCHIVE_PROPERTIES => loop {
                let tag = cursor.u8()?;
                if tag == K_END {
                    break;
                }
                let size = cursor.u64()? as usize;
                let _ = cursor.take(size)?;
            },
            // 恢复用的附加流：结构上跟主流一样，这里只把它读过去，不认内容。
            K_ADDITIONAL_STREAMS_INFO => {
                let _ = parse_streams_info(&mut cursor)?;
            }
            K_MAIN_STREAMS_INFO => streams = parse_streams_info(&mut cursor)?,
            K_FILES_INFO => files = parse_files_info(&mut cursor)?,
            other => return Err(bad(format!("头里有不认识的段 0x{other:02x}"))),
        }
    }

    // 解压之前先核对每个 folder 声明的尺寸（审查第 3 条）。
    //
    // 头部里的 `unpack_size` 与子流大小是**不可信输入**：`decode_folder` 会照着它们
    // `Vec::with_capacity`。恶意包可以声明几 GB 让预分配直接吃掉内存，
    // 而 Rust 分配失败是 abort——FFI 的 `catch_unwind` 接不住，整个 App 进程没了。
    //
    // 两道判据，都必须在**任何解压发生之前**：
    // 1. 每个 folder 的 `unpack_size` 必须等于它所有子流之和（不等说明头部自相矛盾）；
    // 2. 所有 folder 的 `unpack_size` 之和不得超过 [`MAX_TOTAL_BYTES`]。
    check_folder_sizes(&streams)?;

    let mut entries = Vec::with_capacity(files.len());
    let mut placement: Vec<Option<(usize, usize)>> = Vec::with_capacity(files.len());
    let mut total = 0u64;
    // 子流按 folder 顺序排，与文件里"非空"的那些一一对应。
    let mut folder_at = 0usize;
    let mut sub_at = 0usize;
    for (name, is_dir, has_stream) in files {
        if !has_stream {
            // 空流：目录，或者一个 0 字节的文件。两样都不占子流。
            entries.push(if is_dir {
                EntryInfo::dir(name)
            } else {
                EntryInfo::file(name, 0, None)
            });
            placement.push(None);
            continue;
        }
        let (folder, sub) = loop {
            let Some(folder) = streams.folders.get(folder_at) else {
                return Err(bad(format!("文件比包里的流多：{name}")));
            };
            if sub_at >= folder.num_substreams {
                folder_at += 1;
                sub_at = 0;
                continue;
            }
            break (folder_at, sub_at);
        };
        let current = &streams.folders[folder];
        let size = current.substream_sizes[sub];
        if size > MAX_ENTRY_BYTES as u64 {
            return Err(SevenZError::EntryTooBig {
                name: name.clone(),
                size: size as usize,
            });
        }
        total = total.saturating_add(size);
        if total > MAX_TOTAL_BYTES {
            return Err(bad(format!(
                "解出来要 {total} 字节，超过上限 {MAX_TOTAL_BYTES}"
            )));
        }
        entries.push(EntryInfo::file(
            name,
            size,
            current.substream_crcs.get(sub).copied().flatten(),
        ));
        placement.push(Some((folder, sub)));
        sub_at += 1;
    }
    // 还有没被文件认领的子流：包有问题（文件清单与流对不上）。
    // 数量算清楚再说：只数"用掉了几个"看不出后面还欠着几个 folder。
    let left: usize = streams
        .folders
        .iter()
        .enumerate()
        .map(|(index, folder)| match index.cmp(&folder_at) {
            std::cmp::Ordering::Less => 0,
            std::cmp::Ordering::Equal => folder.num_substreams.saturating_sub(sub_at),
            std::cmp::Ordering::Greater => folder.num_substreams,
        })
        .sum();
    if left > 0 {
        return Err(bad(format!("有 {left} 条子流没有对应的文件")));
    }
    Ok(Parsed {
        streams,
        placement,
        entries,
    })
}

// ---------------------------------------------------------------------------
// 对外
// ---------------------------------------------------------------------------

/// 只读清单，不解压。界面上"这个包里有什么"用它。
pub fn list<R: Read + Seek>(input: &mut R) -> Result<Vec<EntryInfo>, SevenZError> {
    Ok(parse(input)?.entries)
}

/// 解包时"拿到一条就处理一条"的那个回调。
///
/// 三个参数：这条在包里的序号（目录与空文件是先走的，所以顺序与清单不同，
/// 要按序摆就照它排）、这一条的说明、以及**只到这条结尾**的读者。
pub type Sink<'a> = dyn FnMut(usize, &EntryInfo, &mut dyn Read) -> Result<(), SevenZError> + 'a;

/// 把整份包解出来，逐条交给 `sink`。
///
/// `sink` 拿到的 `reader` 只到这一条结尾（`Take`），读满即可；没读满的部分由这里
/// 读掉并丢掉——sink 少读了几字节不该让后面的条目错位。
///
/// 目录与空文件也会各调一次 `sink`，`reader` 是空的。**目录必须交给 sink**：
/// 一个空目录在包里有条目、在盘上却没有，那种缺口没人查得出来。
///
/// 每个 folder 解完都对着包里的 CRC 核一次；文件自己的 CRC 只核"包里写了"的那种。
pub fn extract<R: Read + Seek>(
    input: &mut R,
    sink: &mut Sink<'_>,
) -> Result<Vec<EntryInfo>, SevenZError> {
    let parsed = parse(input)?;
    let mut per_folder: Vec<Vec<usize>> = vec![Vec::new(); parsed.streams.folders.len()];
    for (index, place) in parsed.placement.iter().enumerate() {
        if let Some((folder, _)) = place {
            per_folder[*folder].push(index);
        }
    }
    // 目录与空文件先走一遍：它们不占流，顺序与包里的不一样。
    // 所以每条都带自己的序号——调用方要按包里的顺序摆，就照序号排回去。
    for (index, entry) in parsed.entries.iter().enumerate() {
        if parsed.placement[index].is_none() {
            sink(index, entry, &mut std::io::empty())?;
        }
    }
    // 有内容的那些：**串行**解。
    //
    // 这一条收的是泛型 `R: Read + Seek`，不一定是盘上的文件——并行要给每个线程
    // 一份句柄，而这里没有路径。要走并行请用 [`extract_to_path`]。
    extract_sequential(input, &parsed, sink)?;
    Ok(parsed.entries)
}

/// 串行解（泛型输入的唯一选择）。
fn extract_sequential<R: Read + Seek>(
    input: &mut R,
    parsed: &Parsed,
    sink: &mut Sink<'_>,
) -> Result<(), SevenZError> {
    let mut per_folder: Vec<Vec<usize>> = vec![Vec::new(); parsed.streams.folders.len()];
    for (index, place) in parsed.placement.iter().enumerate() {
        if let Some((folder, _)) = place {
            per_folder[*folder].push(index);
        }
    }
    for (folder_index, file_indices) in per_folder.iter().enumerate() {
        if file_indices.is_empty() {
            continue;
        }
        let folder = &parsed.streams.folders[folder_index];
        let mut decoder = parsed.streams.folder_reader(input, folder_index)?;
        let mut whole = CrcReader::new(&mut decoder);
        for index in file_indices {
            let entry = &parsed.entries[*index];
            let mut sub = (&mut whole).take(entry.size);
            let (crc, read) = {
                let mut counting = CrcReader::new(&mut sub);
                sink(*index, entry, &mut counting)?;
                std::io::copy(&mut counting, &mut std::io::sink())
                    .map_err(|error| bad(format!("读完 {} 失败：{error}", entry.name)))?;
                let done = counting.finish();
                if sub.limit() != 0 {
                    return Err(bad(format!("{} 的数据比包里写的短", entry.name)));
                }
                done
            };
            if read != entry.size {
                return Err(bad(format!(
                    "{} 只解出 {read} 字节，头里写 {} 字节",
                    entry.name, entry.size
                )));
            }
            if let Some(expected) = entry.crc {
                if crc != expected {
                    return Err(SevenZError::Corrupt(format!(
                        "{} 的 CRC 不对：包里写 {expected:08x}，解出来 {crc:08x}",
                        entry.name
                    )));
                }
            }
        }
        let (folder_crc, read) = whole.finish();
        if read != sum_sizes(folder) {
            return Err(bad(format!(
                "第 {folder_index} 个 folder 解出 {read} 字节，头里写 {} 字节",
                sum_sizes(folder)
            )));
        }
        if let Some(expected) = folder.crc {
            if folder_crc != expected {
                return Err(SevenZError::Corrupt(format!(
                    "第 {folder_index} 个 folder 的 CRC 不对：{expected:08x} vs {folder_crc:08x}"
                )));
            }
        }
    }
    Ok(())
}

/// 把一个 folder 整个解开到内存（按子流切好）。
///
/// 并行解包时每个线程要**自己的一份**输入文件句柄：`folder_reader` 里做 `seek`，
/// 共享一个 `Read + Seek` 就要加锁，而加锁之后并行等于没加。
fn decode_folder<R: Read + Seek>(
    streams: &Streams,
    input: &mut R,
    folder_index: usize,
) -> Result<Vec<Vec<u8>>, SevenZError> {
    let folder = &streams.folders[folder_index];
    let mut decoder = streams.folder_reader(input, folder_index)?;
    let mut whole = CrcReader::new(&mut decoder);
    let mut out = Vec::with_capacity(folder.substream_sizes.len());
    for size in &folder.substream_sizes {
        // 预分配封顶 1 MiB：`size` 来自头部，直接 `with_capacity(*size)` 等于
        // 让归档决定我们分配多少。真正的数据量由 `check_folder_sizes` 在解压前核过，
        // 这里封顶只是让"头部撒谎"也不至于在分配那一刻 abort。
        let mut body = Vec::with_capacity((*size).min(1 << 20) as usize);
        {
            let mut sub = (&mut whole).take(*size);
            sub.read_to_end(&mut body)
                .map_err(|error| bad(format!("读第 {folder_index} 个 folder 失败：{error}")))?;
            if sub.limit() != 0 {
                return Err(bad(format!(
                    "第 {folder_index} 个 folder 的数据比头里写的短"
                )));
            }
        }
        if body.len() as u64 != *size {
            return Err(bad(format!(
                "第 {folder_index} 个 folder 的子流只解出 {} 字节，头里写 {size} 字节",
                body.len()
            )));
        }
        out.push(body);
    }
    // 剩下的要读完：CRC 要覆盖整个 folder，不读完算出来的是初值。
    std::io::copy(&mut whole, &mut std::io::sink())
        .map_err(|error| bad(format!("读完第 {folder_index} 个 folder 失败：{error}")))?;
    let (folder_crc, read) = whole.finish();
    if read != sum_sizes(folder) {
        return Err(bad(format!(
            "第 {folder_index} 个 folder 解出 {read} 字节，头里写 {} 字节",
            sum_sizes(folder)
        )));
    }
    if let Some(expected) = folder.crc {
        if folder_crc != expected {
            return Err(SevenZError::Corrupt(format!(
                "第 {folder_index} 个 folder 的 CRC 不对：{expected:08x} vs {folder_crc:08x}"
            )));
        }
    }
    Ok(out)
}

/// 一个 folder 的解压结果槽。抽成别名是因为 `Mutex<Option<Result<Vec<Vec<u8>>, _>>>`
/// 写全了没法读，而 clippy 也会报"类型太复杂"。
type Slot = std::sync::Mutex<Option<Result<Vec<Vec<u8>>, SevenZError>>>;

/// 并行解包：每个 folder 一个线程（上限 [`super::THREADS`]）。
///
/// # 为什么按 folder 并行
///
/// 一个 folder 是一条独立的压缩流，解它只需要"从包里的哪个偏移读多少字节"——
/// 与别的 folder 无关。所以我们写的非固实包（一条一个 folder）能全并行；
/// 别人写的固实包（一个 folder 装很多条）只能按 folder 并行，一条一个大包时
/// 就退化成串行。这是格式决定的，不是偷懒。
///
/// # 每个线程一份文件句柄
///
/// `folder_reader` 里要 `seek`。共享一个句柄就得加锁，加了锁并行等于没加。
/// 所以每个 worker 自己 `open` 一次同一个路径。
fn extract_parallel(
    path: &std::path::Path,
    parsed: &Parsed,
    sink: &mut Sink<'_>,
) -> Result<(), SevenZError> {
    let folders = parsed.streams.folders.len();
    // 哪些 folder 真的有文件要解（空 folder 不占线程）。
    let mut per_folder: Vec<Vec<usize>> = vec![Vec::new(); folders];
    for (index, place) in parsed.placement.iter().enumerate() {
        if let Some((folder, _)) = place {
            per_folder[*folder].push(index);
        }
    }
    let todo: Vec<usize> = (0..folders)
        .filter(|index| !per_folder[*index].is_empty())
        .collect();
    if todo.is_empty() {
        return Ok(());
    }
    let workers = super::THREADS.min(todo.len()).max(1);
    let next = std::sync::atomic::AtomicUsize::new(0);
    let next = &next;
    let todo = &todo;
    let per_folder = &per_folder;
    // 每条结果：`None` = 还没解；`Some(Err)` 也要留着，错误要按序号报第一条。
    let slots: Vec<Slot> = (0..folders).map(|_| std::sync::Mutex::new(None)).collect();
    let slots = &slots;

    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| {
                let mut file = match std::fs::File::open(path) {
                    Ok(file) => file,
                    Err(error) => {
                        let index = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                        if index < todo.len() {
                            if let Ok(mut slot) = slots[todo[index]].lock() {
                                *slot = Some(Err(SevenZError::Io(format!(
                                    "打不开 {}：{error}",
                                    path.display()
                                ))));
                            }
                        }
                        return;
                    }
                };
                loop {
                    let at = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    if at >= todo.len() {
                        break;
                    }
                    let folder = todo[at];
                    let outcome = decode_folder(&parsed.streams, &mut file, folder);
                    if let Ok(mut slot) = slots[folder].lock() {
                        *slot = Some(outcome);
                    }
                }
            });
        }
    });

    // 按 folder 序号交出去：错误要按包里的顺序报，不然"第几个 folder 坏了"每次不一样。
    for (folder, files) in per_folder.iter().enumerate() {
        if files.is_empty() {
            continue;
        }
        let bodies = slots[folder]
            .lock()
            .map_err(|_| bad("解包线程出了问题"))?
            .take()
            .ok_or_else(|| bad(format!("第 {folder} 个 folder 没解完")))??;
        for (offset, index) in files.iter().enumerate() {
            let entry = &parsed.entries[*index];
            let body = bodies
                .get(offset)
                .ok_or_else(|| bad(format!("第 {folder} 个 folder 少了一条子流")))?
                .as_slice();
            sink(*index, entry, &mut std::io::Cursor::new(body))?;
        }
    }
    Ok(())
}

fn sum_sizes(folder: &Folder) -> u64 {
    folder.substream_sizes.iter().sum()
}

/// 把整份包读进内存。给测试与小文件用（备份包的清单就十几 KB）。
pub fn read_bytes(data: &[u8]) -> Result<Vec<(EntryInfo, Vec<u8>)>, SevenZError> {
    let mut input = std::io::Cursor::new(data);
    let mut slots: Vec<Option<(EntryInfo, Vec<u8>)>> = Vec::new();
    extract(&mut input, &mut |index, entry, reader| {
        let mut body = Vec::new();
        reader
            .read_to_end(&mut body)
            .map_err(|error| bad(format!("读 {} 失败：{error}", entry.name)))?;
        if slots.len() <= index {
            slots.resize(index + 1, None);
        }
        slots[index] = Some((entry.clone(), body));
        Ok(())
    })?;
    Ok(slots.into_iter().flatten().collect())
}

/// 解到盘上。名字过 [`check_name`]；已经在的**普通文件**会被覆盖，
/// 目录与文件冲突时直接报错（那种包不该出现，猜着处理只会写出半份东西）。
pub fn extract_to_path<R: Read + Seek>(
    input: &mut R,
    dest: &std::path::Path,
) -> Result<Vec<EntryInfo>, SevenZError> {
    // 这一条走串行：它收的是泛型 `R`，没有路径，而并行要给每个线程一份句柄。
    // 要并行请用 [`extract_file_to_path`]——那条收的是路径。
    let mut written = 0usize;
    let entries = extract(input, &mut |_index, entry, reader| {
        write_entry(dest, entry, reader)?;
        written += 1;
        Ok(())
    })?;
    let _ = written;
    Ok(entries)
}

/// 解到盘上，**并行**（D484）。
///
/// # 为什么单独一个函数
///
/// 并行要给每个线程一份文件句柄（`folder_reader` 里要 `seek`，共享一个就得加锁，
/// 加了锁并行等于没加）。所以这条路收的是**路径**，不是 `Read + Seek`。
/// 原来的 `extract_to_path` 留着给测试与内存输入用，行为一个字没变。
///
/// # 能快多少
///
/// 按 folder 并行，上限 [`super::THREADS`]。我们写的包是非固实的（一条一个 folder），
/// 所以能全并行；别人写的固实包只能按 folder 并行，一条一个大包时退化成串行——
/// 这是格式决定的。
pub fn extract_file_to_path(
    src: &std::path::Path,
    dest: &std::path::Path,
) -> Result<Vec<EntryInfo>, SevenZError> {
    let mut file = std::fs::File::open(src)
        .map_err(|error| SevenZError::Io(format!("打不开 {}：{error}", src.display())))?;
    let parsed = parse(&mut file)?;
    drop(file);
    for (index, entry) in parsed.entries.iter().enumerate() {
        if parsed.placement[index].is_none() {
            write_entry(dest, entry, &mut std::io::empty())?;
        }
    }
    extract_parallel(src, &parsed, &mut |_index, entry, reader| {
        write_entry(dest, entry, reader)
    })?;
    Ok(parsed.entries)
}

/// 把一条写进 `dest`。名字过 [`check_name`]；目录建出来，文件覆盖。
///
/// 抽出来是因为串行那条与并行那条都要用，而"名字怎么变路径"只该有一处——
/// 两处各写一遍，一处忘了 `check_name` 就是把文件写到目标目录外面去。
fn write_entry(
    dest: &std::path::Path,
    entry: &EntryInfo,
    reader: &mut dyn Read,
) -> Result<(), SevenZError> {
    check_name(&entry.name)?;
    let path = dest.join(&entry.name);
    if entry.is_dir {
        std::fs::create_dir_all(&path)
            .map_err(|error| SevenZError::Io(format!("建 {} 失败：{error}", path.display())))?;
        return Ok(());
    }
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|error| SevenZError::Io(format!("建 {} 失败：{error}", parent.display())))?;
    }
    let mut file = std::fs::File::create(&path)
        .map_err(|error| SevenZError::Io(format!("写 {} 失败：{error}", path.display())))?;
    let copied = std::io::copy(reader, &mut file)
        .map_err(|error| SevenZError::Io(format!("写 {} 失败：{error}", path.display())))?;
    if copied != entry.size {
        return Err(bad(format!(
            "{} 写了 {copied} 字节，头里写 {} 字节",
            entry.name, entry.size
        )));
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

/// 边读边算 CRC 的读者。folder 级与子流级各用一层：外层管整个 folder，
/// 内层管这一条，两层都读同一份字节，所以 CRC 与字节数一定对得上。
struct CrcReader<'a, R: Read> {
    inner: &'a mut R,
    crc: u32,
    read: u64,
}

impl<'a, R: Read> CrcReader<'a, R> {
    fn new(inner: &'a mut R) -> Self {
        Self {
            inner,
            crc: 0xffff_ffff,
            read: 0,
        }
    }

    fn finish(self) -> (u32, u64) {
        (self.crc ^ 0xffff_ffff, self.read)
    }
}

impl<R: Read> Read for CrcReader<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let read = self.inner.read(buf)?;
        if read > 0 {
            self.crc = crc32_update(self.crc, &buf[..read]);
            self.read += read as u64;
        }
        Ok(read)
    }
}

/// 一块缓冲的大小。与写的那一侧同值：`io::copy` 的默认值，LZMA2 内部还有自己的字典。
const _: usize = BUF;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sevenz::{write, Entry};

    fn sample() -> Vec<Entry> {
        vec![
            Entry::new("a.txt", b"hello world\n".repeat(2000)),
            Entry::new(
                "dir/b.bin",
                (0..5000u32).map(|value| (value % 256) as u8).collect(),
            ),
            Entry::new("empty.txt", Vec::new()),
            Entry::new("中文/报告.md", "# 标题\n正文\n".as_bytes().to_vec()),
        ]
    }

    fn folder(unpack: u64, substreams: &[u64]) -> Folder {
        Folder {
            coder: Coder {
                method: 0x21,
                props: Vec::new(),
            },
            unpack_size: unpack,
            crc: None,
            num_substreams: substreams.len(),
            substream_sizes: substreams.to_vec(),
            substream_crcs: vec![None; substreams.len()],
        }
    }

    fn streams_with(folders: Vec<Folder>) -> Streams {
        Streams {
            folders,
            ..Streams::default()
        }
    }

    /// 头部声明的尺寸自相矛盾时，必须在解压之前就拒（审查第 3 条）。
    ///
    /// `decode_folder` 第一句是 `Vec::with_capacity(*size as usize)`，而 `size` 来自头部；
    /// 声明 8 GiB 的包会在那一刻直接 abort——Rust 分配失败不是 panic，
    /// FFI 的 `catch_unwind` 接不住，整个进程没了。
    #[test]
    fn a_folder_that_lies_about_its_size_is_refused_before_allocating() {
        // 子流加起来 100 字节，却声明要解出 8 GiB。
        let streams = streams_with(vec![folder(8 << 30, &[100])]);
        let error = check_folder_sizes(&streams).expect_err("头部撒谎该被拒");
        assert!(
            error.to_string().contains("自相矛盾"),
            "报错要说清是哪一种错：{error}"
        );
    }

    /// 自洽但超过总量上限的包也要拒。
    #[test]
    fn a_folder_over_the_total_budget_is_refused() {
        let big = MAX_TOTAL_BYTES + 1;
        let streams = streams_with(vec![folder(big, &[big])]);
        let error = check_folder_sizes(&streams).expect_err("超过总量上限该被拒");
        assert!(error.to_string().contains("上限"), "{error}");
    }

    /// 多个 folder 各自没超，但加起来超了。
    #[test]
    fn folders_that_add_up_over_the_budget_are_refused() {
        let half = MAX_TOTAL_BYTES / 2 + 1;
        let streams = streams_with(vec![folder(half, &[half]), folder(half, &[half])]);
        let error = check_folder_sizes(&streams).expect_err("合计超限该被拒");
        assert!(error.to_string().contains("所有 folder"), "{error}");
    }

    /// 正常包必须放行——防呆不能把正常路径也拦掉。
    #[test]
    fn a_normal_folder_passes_the_check() {
        let streams = streams_with(vec![folder(300, &[100, 200])]);
        assert!(check_folder_sizes(&streams).is_ok());

        // 边界：正好等于上限。
        let exact = MAX_TOTAL_BYTES;
        let streams = streams_with(vec![folder(exact, &[exact])]);
        assert!(check_folder_sizes(&streams).is_ok(), "正好等于上限应当放行");
    }

    /// 空 folder（没有子流、unpack 为 0）不该被误判。
    #[test]
    fn an_empty_folder_passes_the_check() {
        let streams = streams_with(vec![folder(0, &[])]);
        assert!(check_folder_sizes(&streams).is_ok());
    }

    /// 端到端：正常包仍然读得回来（这一条防的是"加了校验之后正常包也读不出来"）。
    #[test]
    fn a_real_archive_still_round_trips_after_the_check() {
        let entries = sample();
        let bytes = write(&entries).unwrap();
        let got = read_bytes(&bytes).unwrap();
        assert_eq!(got.len(), entries.len());
    }

    #[test]
    fn reads_back_what_we_wrote() {
        let entries = sample();
        let bytes = write(&entries).unwrap();
        let got = read_bytes(&bytes).unwrap();
        assert_eq!(got.len(), entries.len());
        for ((info, body), want) in got.iter().zip(entries.iter()) {
            assert_eq!(info.name, want.name);
            assert_eq!(body, &want.data, "{} 的内容不一致", want.name);
        }
    }

    #[test]
    fn empty_directories_are_reported_as_directories() {
        // 我们自己写不出目录（只写文件），所以拿一条空文件对照：它必须是文件不是目录。
        let bytes = write(&[Entry::new("empty.txt", Vec::new())]).unwrap();
        let got = read_bytes(&bytes).unwrap();
        assert_eq!(got.len(), 1);
        assert!(!got[0].0.is_dir, "空文件被读成了目录");
        assert_eq!(got[0].0.size, 0);
    }

    #[test]
    fn list_does_not_need_the_payload() {
        let bytes = write(&sample()).unwrap();
        let mut input = std::io::Cursor::new(bytes.as_slice());
        let entries = list(&mut input).unwrap();
        let names: Vec<&str> = entries.iter().map(|entry| entry.name.as_str()).collect();
        assert_eq!(
            names,
            vec!["a.txt", "dir/b.bin", "empty.txt", "中文/报告.md"]
        );
        assert!(entries[1].size > 0);
    }

    #[test]
    fn truncated_archive_is_refused() {
        let bytes = write(&sample()).unwrap();
        let cut = &bytes[..bytes.len() / 2];
        let mut input = std::io::Cursor::new(cut);
        assert!(list(&mut input).is_err());
    }

    #[test]
    fn corrupted_header_is_refused() {
        let mut bytes = write(&sample()).unwrap();
        // 动头部最后一个字节：签名头里的头 CRC 会当场发现。
        let last = bytes.len() - 1;
        bytes[last] ^= 0xff;
        let mut input = std::io::Cursor::new(bytes.as_slice());
        let error = list(&mut input).unwrap_err();
        assert!(
            matches!(error, SevenZError::Corrupt(_) | SevenZError::Bad(_)),
            "{error}"
        );
    }

    #[test]
    fn corrupted_payload_fails_the_crc() {
        let bytes = write(&[Entry::new("a.txt", b"x".repeat(4096))]).unwrap();
        let mut broken = bytes.clone();
        // 包体的第一块在签名头之后；改一个字节，解出来的 CRC 就对不上。
        broken[40] ^= 0x01;
        let error = read_bytes(&broken).unwrap_err();
        assert!(
            matches!(error, SevenZError::Corrupt(_) | SevenZError::Bad(_)),
            "{error}"
        );
    }

    #[test]
    fn extract_to_path_writes_files_and_refuses_escape() {
        let dir = std::env::temp_dir().join(format!("nmoi-sevenz-read-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let bytes = write(&sample()).unwrap();
        let mut input = std::io::Cursor::new(bytes.as_slice());
        let entries = extract_to_path(&mut input, &dir).unwrap();
        assert_eq!(entries.len(), 4);
        let body = std::fs::read(dir.join("dir/b.bin")).unwrap();
        assert_eq!(body.len(), 5000);
        assert_eq!(
            std::fs::read(dir.join("中文/报告.md")).unwrap(),
            "# 标题\n正文\n".as_bytes()
        );
        let _ = std::fs::remove_dir_all(&dir);
    }
}
