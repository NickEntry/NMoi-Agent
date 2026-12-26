//! 与真正的 `7z` 命令行对撞（D470）。
//!
//! 单测只能证明"我们写得出的包我们解得开"。真实世界里用户拿来的是 `7z` 打的包：
//! 头是压过的（`kEncodedHeader`）、多个文件挤在一个固实块里、还有目录与空文件。
//! 这三样只要有一条没接，导入的失败方式是"解出来一堆乱码"或者"解到一半报错"。
//!
//! 没装 `7z` 时跳过（不是通过——跳过会打一行说明）。装了就必须逐字节对上。

use std::path::{Path, PathBuf};

use nmoi_core::sevenz;

fn sevenz_bin() -> Option<&'static str> {
    ["7z", "7za", "7zr"].into_iter().find(|name| {
        std::process::Command::new(name)
            .arg("i")
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .map(|status| status.success())
            .unwrap_or(false)
    })
}

fn scratch(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("nmoi-7z-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

/// 造一份"什么都有"的目录：文本、二进制、空文件、空目录、中文名。
fn fill(root: &Path) {
    std::fs::create_dir_all(root.join("dir")).unwrap();
    std::fs::create_dir_all(root.join("空目录")).unwrap();
    std::fs::write(root.join("a.txt"), "hello world\n".repeat(2000)).unwrap();
    std::fs::write(
        root.join("dir/b.bin"),
        (0..5000u32)
            .map(|value| (value % 256) as u8)
            .collect::<Vec<u8>>(),
    )
    .unwrap();
    std::fs::write(root.join("empty.txt"), b"").unwrap();
    std::fs::create_dir_all(root.join("中文")).unwrap();
    std::fs::write(root.join("中文/报告.md"), "# 标题\n正文\n").unwrap();
}

fn pack_with(bin: &str, dir: &Path, archive: &Path, extra: &[&str]) {
    let status = std::process::Command::new(bin)
        .current_dir(dir)
        .args(["a", "-t7z", "-y"])
        .args(extra)
        .arg(archive)
        .arg(".")
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .unwrap();
    assert!(status.success(), "7z 打包失败：{extra:?}");
}

fn read_archive(archive: &Path) -> Vec<(String, bool, Vec<u8>)> {
    let mut file = std::fs::File::open(archive).unwrap();
    let mut out: Vec<(String, bool, Vec<u8>)> = Vec::new();
    let entries = sevenz::extract(&mut file, &mut |_index, entry, reader| {
        let mut body = Vec::new();
        std::io::Read::read_to_end(reader, &mut body)
            .map_err(|error| sevenz::SevenZError::Io(error.to_string()))?;
        out.push((entry.name.clone(), entry.is_dir, body));
        Ok(())
    })
    .unwrap();
    assert_eq!(entries.len(), out.len(), "解出来的条数与清单对不上");
    out
}

fn check(archive: &Path) {
    let mut got = read_archive(archive);
    got.sort_by(|a, b| a.0.cmp(&b.0));
    let find = |name: &str| {
        got.iter().find(|entry| entry.0 == name).unwrap_or_else(|| {
            panic!(
                "包里没有 {name}，只有 {:?}",
                got.iter().map(|e| &e.0).collect::<Vec<_>>()
            )
        })
    };
    assert_eq!(find("a.txt").2, "hello world\n".repeat(2000).as_bytes());
    assert_eq!(find("empty.txt").2, Vec::<u8>::new());
    assert!(!find("empty.txt").1, "空文件被读成了目录");
    assert_eq!(
        find("dir/b.bin").2,
        (0..5000u32)
            .map(|value| (value % 256) as u8)
            .collect::<Vec<u8>>()
    );
    assert_eq!(find("中文/报告.md").2, "# 标题\n正文\n".as_bytes());
    let empty_dir = find("空目录");
    assert!(empty_dir.1, "空目录被读成了文件");
    assert!(empty_dir.2.is_empty());
}

#[test]
fn reads_archives_made_by_the_real_7z() {
    let Some(bin) = sevenz_bin() else {
        eprintln!("跳过：本机没装 7z");
        return;
    };
    let dir = scratch("cli");
    fill(&dir);
    // 默认档（固实 + 压缩头）、非固实、不压头、纯存储——四种形状各来一次。
    for (name, extra) in [
        ("default", vec![]),
        ("solid-off", vec!["-ms=off"]),
        ("header-raw", vec!["-mhc=off"]),
        ("store", vec!["-mx=0"]),
    ] {
        let archive = dir.join(format!("{name}.7z"));
        pack_with(bin, &dir, &archive, &extra);
        check(&archive);
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn refuses_archives_encrypted_with_a_password() {
    let Some(bin) = sevenz_bin() else {
        eprintln!("跳过：本机没装 7z");
        return;
    };
    let dir = scratch("crypt");
    fill(&dir);
    let archive = dir.join("secret.7z");
    pack_with(bin, &dir, &archive, &["-psecret"]);
    let mut file = std::fs::File::open(&archive).unwrap();
    let error = sevenz::list(&mut file).expect_err("加密包不该被安静地当成空包");
    eprintln!("加密包的报错：{error}");
    assert!(
        matches!(
            error,
            sevenz::SevenZError::Unsupported(_) | sevenz::SevenZError::Bad(_)
        ),
        "{error}"
    );
    let _ = std::fs::remove_dir_all(&dir);
}
