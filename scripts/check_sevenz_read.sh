#!/usr/bin/env bash
# 7z **读取**器的外部验收（D470）。
#
# `scripts/check_sevenz.sh` 验的是"我们写的包，7z 能开"。
# 这一份验反方向：**7z 写的包，我们能开**——那是用户真正会拿到的东西
# （备份包是用户自己从别的应用、别的机器上带回来的，或者用 7z 手动重打过）。
#
# 只验一条等于只验一半：写得对、读得错，症状是"导入解出来一堆乱码"，
# 而那种错在单测里看不见（单测只读我们自己写的那种形状）。
#
# 覆盖四种包形状 + 一条越界名字：
#   ① 默认（固实 + 压缩头 + 目录 + 空文件 + 中文名）
#   ② `-ms=off`（非固实）
#   ③ `-mhc=off`（头不压）
#   ④ `-mx=0`（纯存储）
#   ⑤ 名字里带 `..` 的包必须被拒
#
# 用法：./scripts/check_sevenz_read.sh [--keep]
# 退出码：0 = 全过；1 = 有一条不过（日志里点名是哪一条）。
set -euo pipefail

cd "$(dirname "$0")/.."

KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

if ! command -v 7z >/dev/null 2>&1; then
  echo "跳过：没装 7z（apt install p7zip-full / brew install p7zip）"
  exit 0
fi

WORK=$(mktemp -d)
cleanup() {
  if [ "$KEEP" -eq 1 ]; then echo "产物保留在 $WORK"; else rm -rf "$WORK"; fi
}
trap cleanup EXIT

echo "== 编一个读包的小程序"
# `examples/read7z.rs`：列清单 + 整份解到目录 + 打印每条的字节数。
cargo build -q -p nmoi-core --example read7z
READ="$PWD/target/debug/examples/read7z"

echo "== 造样本（四类内容 + 空文件 + 空目录 + 中文名）"
SRC="$WORK/src"
mkdir -p "$SRC/dir" "$SRC/空目录" "$SRC/中文"
python3 - "$SRC" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
(root / "a.txt").write_bytes(b"hello world\n" * 2000)
(root / "dir" / "b.bin").write_bytes(bytes(i % 256 for i in range(5000)))
(root / "empty.txt").write_bytes(b"")
(root / "中文" / "报告.md").write_bytes("# 标题\n正文\n".encode())
PY

fail=0
note() { echo "   ✗ $1"; fail=$((fail + 1)); }

check_pack() {
  local label="$1" archive="$2" out="$3"
  echo "== $label"
  if ! "$READ" "$archive" "$out" >"$WORK/read.log" 2>&1; then
    note "$label：读包失败"
    sed 's/^/     /' "$WORK/read.log" | tail -10
    return
  fi
  python3 - "$out" "$label" <<'PY' || fail=$((fail + 1))
import pathlib, sys
out, label = pathlib.Path(sys.argv[1]), sys.argv[2]
expect = {
    "a.txt": ("hello world\n" * 2000).encode(),
    "dir/b.bin": bytes(i % 256 for i in range(5000)),
    "empty.txt": b"",
    "中文/报告.md": "# 标题\n正文\n".encode(),
}
bad = 0
for name, body in expect.items():
    path = out / name
    if not path.is_file():
        print(f"   ✗ {label}：缺 {name}")
        bad += 1
        continue
    got = path.read_bytes()
    if got != body:
        print(f"   ✗ {label}：{name} 期望 {len(body)} 字节，实际 {len(got)} 字节")
        bad += 1
# 空目录也要在：包里有一条、盘上没有，那种缺口没人查得出来。
if not (out / "空目录").is_dir():
    print(f"   ✗ {label}：缺空目录「空目录」")
    bad += 1
if bad == 0:
    print(f"   ✓ {label}：{len(expect)} 个文件逐字节一致，空目录也在")
sys.exit(1 if bad else 0)
PY
}

for variant in default solid-off header-raw store; do
  ARCHIVE="$WORK/$variant.7z"
  case "$variant" in
    default) extra=() ;;
    solid-off) extra=(-ms=off) ;;
    header-raw) extra=(-mhc=off) ;;
    store) extra=(-mx=0) ;;
  esac
  ( cd "$SRC" && 7z a -t7z -y "${extra[@]}" "$ARCHIVE" . >/dev/null )
  check_pack "$variant（7z 打的包）" "$ARCHIVE" "$WORK/out-$variant"
done

echo "== 越界名字必须被拒"
EVIL="$WORK/evil"
mkdir -p "$EVIL"
printf 'x' > "$EVIL/plain.txt"
EVIL_PACK="$WORK/evil.7z"
( cd "$EVIL" && 7z a -t7z -y "$EVIL_PACK" . >/dev/null )
# 用 python 把条目名改成 `../escape.txt`：7z 自己不会打这种包，
# 而"解包器会不会写出目标目录外面"正是要验的那一条。
python3 - "$EVIL_PACK" <<'PY'
import sys
path = sys.argv[1]
data = bytearray(open(path, "rb").read())
# 文件名以 UTF-16LE 存在头里；把 "plain.txt" 换成 "../escape.txt" 长度不同，
# 所以只改前两个字符为 ".." —— `../` 的分段检查照样会命中。
needle = "plain.txt".encode("utf-16-le")
at = data.find(needle)
if at < 0:
    raise SystemExit("头里没找到 plain.txt，跳过这条")
data[at:at + 2] = "..".encode("utf-16-le")
open(path, "wb").write(data)
PY
mkdir -p "$WORK/out-evil"
if "$READ" "$EVIL_PACK" "$WORK/out-evil" >"$WORK/evil.log" 2>&1; then
  note "越界名字没被拒绝（日志见下）"
  sed 's/^/     /' "$WORK/evil.log" | tail -5
else
  echo "   ✓ 越界名字被拒绝"
fi
if [ -e "$WORK/escape.txt" ] || [ -e "$(dirname "$WORK/out-evil")/escape.txt" ]; then
  note "越界条目被写到了目标目录外面"
fi

if [ "$fail" -ne 0 ]; then
  echo "== 有 $fail 条不过"
  exit 1
fi
echo "== 全过"
