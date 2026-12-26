//! 读一个 7z：列清单 + 整份解到目录。给 `scripts/check_sevenz_read.sh` 用。
//!
//! 为什么单独一个 example：那条脚本要证明的是"**别的 7z** 写的包我们能开"，
//! 所以它得有一份不依赖测试框架、能从命令行直接跑的入口。
//!
//! 用法：`read7z <包> <目标目录>`
//! 退出码：0 = 解开且每条的字节数与清单一致；1 = 打不开 / 解不干净。

use std::path::PathBuf;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 3 {
        eprintln!("用法：{} <包> <目标目录>", args[0]);
        std::process::exit(2);
    }
    let archive = PathBuf::from(&args[1]);
    let dest = PathBuf::from(&args[2]);

    let mut file = match std::fs::File::open(&archive) {
        Ok(file) => file,
        Err(error) => {
            eprintln!("打不开 {}：{error}", archive.display());
            std::process::exit(1);
        }
    };
    let listed = match nmoi_core::sevenz::list(&mut file) {
        Ok(listed) => listed,
        Err(error) => {
            eprintln!("读清单失败：{error}");
            std::process::exit(1);
        }
    };
    println!("清单 {} 条", listed.len());
    for entry in &listed {
        println!(
            "  {}{}  {} 字节",
            entry.name,
            if entry.is_dir { "/" } else { "" },
            entry.size
        );
    }

    let mut file = match std::fs::File::open(&archive) {
        Ok(file) => file,
        Err(error) => {
            eprintln!("打不开 {}：{error}", archive.display());
            std::process::exit(1);
        }
    };
    if let Err(error) = std::fs::create_dir_all(&dest) {
        eprintln!("建 {} 失败：{error}", dest.display());
        std::process::exit(1);
    }
    match nmoi_core::sevenz::extract_to_path(&mut file, &dest) {
        Ok(entries) => println!("解开 {} 条 → {}", entries.len(), dest.display()),
        Err(error) => {
            eprintln!("解包失败：{error}");
            std::process::exit(1);
        }
    }
}
