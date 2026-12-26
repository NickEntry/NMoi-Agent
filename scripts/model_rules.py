#!/usr/bin/env python3
"""模型快照的**特殊处理规则**（D525）：一行一条，抓完之后按它改。

为什么要有这一层：`fetch_models.py` 只做"三源合并 + 按模态推能力位"，它不该知道
"某家模型在 Chat 端口其实不收音频"这种事实。那种事每个季度只有几条，写进抓取脚本
会让脚本越来越难读；写在这里，一眼看得到全部例外，删一条也只删一行。

规则形状（JSON 数组，按顺序执行）：

```json
[
  {"id": "gemini-3-pro", "set": {"capabilities.document": true}},
  {"id": "gpt-6-audio-preview", "set": {"capabilities.audio": false},
   "why": "Chat 端口只收图；音频要走 Responses"},
  {"id": "old-thing", "remove": true, "why": "已经下架，留着只会被模糊匹配命中"}
]
```

- `id`：快照里的 `entries[].id`（精确匹配，不做模糊）。
- `set`：点路径赋值，只认 `profile.*` 下的叶子（`capabilities.*` / `context_window` /
  `max_output` / `cost.*`）。写错路径**报错退出**——静默忽略等于规则没生效而没人知道。
- `remove`：整条删掉。
- `why`：必填。没有理由的例外，三个月后没人敢删。
- `id` 在本次抓取里**不存在**时只打一行警告，不失败：模型下架是常事，
  规则留着下次它回来时还能用。

用法：

```bash
python3 scripts/model_rules.py data/models.snapshot.json            # 原地应用
python3 scripts/model_rules.py data/models.snapshot.json --check    # 只校验规则，不改文件
```

CI 里排在 `fetch_models.py` 之后、`gradle` 之前（见 `.github/workflows/ci.yml`）。
"""

from __future__ import annotations

import argparse
import json
import pathlib
import sys

RULES = pathlib.Path(__file__).resolve().parent.parent / "data" / "model-rules.json"

# 允许被规则改的顶层键。范围收紧是故意的：规则不该能改 `id` / `aliases`（那会让匹配错位）。
ALLOWED_ROOTS = {"profile"}


def load_rules(path: pathlib.Path) -> list[dict]:
    if not path.is_file():
        return []
    rows = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(rows, list):
        raise SystemExit(f"{path} 应该是一个 JSON 数组")
    for index, rule in enumerate(rows):
        if "id" not in rule:
            raise SystemExit(f"{path} 第 {index + 1} 条没有 id")
        if not rule.get("why", "").strip():
            raise SystemExit(f"{path} 第 {index + 1} 条（{rule['id']}）没有 why：例外必须写清理由")
        if "set" not in rule and not rule.get("remove"):
            raise SystemExit(f"{path} 第 {index + 1} 条（{rule['id']}）既没有 set 也没有 remove")
    return rows


def apply_path(entry: dict, path: str, value) -> None:
    parts = path.split(".")
    if parts[0] not in ALLOWED_ROOTS:
        raise SystemExit(f"规则只能改 {sorted(ALLOWED_ROOTS)} 下的字段，收到：{path}")
    node = entry
    for part in parts[:-1]:
        if part not in node or not isinstance(node[part], dict):
            raise SystemExit(f"路径不存在：{path}（在 {part} 处断了）")
        node = node[part]
    leaf = parts[-1]
    if leaf not in node:
        # 新加一个键是允许的（快照多了能力位之后，老抓取脚本可能还没写它），
        # 但写错名字会被这条挡住——那才是真正要防的。
        print(f"  新增字段 {path} = {value!r}", file=sys.stderr)
    node[leaf] = value


def main() -> int:
    parser = argparse.ArgumentParser(description="按 data/model-rules.json 修正模型快照")
    parser.add_argument("snapshot", nargs="?", default="data/models.snapshot.json")
    parser.add_argument("--rules", default=str(RULES))
    parser.add_argument("--check", action="store_true", help="只校验规则，不改文件")
    args = parser.parse_args()

    rules = load_rules(pathlib.Path(args.rules))
    if not rules:
        print("没有特殊规则（data/model-rules.json 不存在或为空）", file=sys.stderr)
        return 0
    if args.check:
        print(f"规则 {len(rules)} 条，全部合法", file=sys.stderr)
        return 0

    target = pathlib.Path(args.snapshot)
    snapshot = json.loads(target.read_text(encoding="utf-8"))
    entries = snapshot.get("entries", [])
    by_id = {entry.get("id"): entry for entry in entries}

    applied = 0
    for rule in rules:
        entry = by_id.get(rule["id"])
        if entry is None:
            print(f"  跳过 {rule['id']}：这次抓取里没有它（下架了？）", file=sys.stderr)
            continue
        if rule.get("remove"):
            entries.remove(entry)
            by_id.pop(rule["id"], None)
            applied += 1
            continue
        for path, value in rule.get("set", {}).items():
            apply_path(entry, path, value)
        applied += 1

    snapshot["provenance"]["note"] = (
        snapshot["provenance"].get("note", "")
        + f" 另按 data/model-rules.json 修正了 {applied} 条（例外与理由见那份文件）。"
    ).strip()
    target.write_text(json.dumps(snapshot, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(f"按规则修正 {applied} 条，写入 {target}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
