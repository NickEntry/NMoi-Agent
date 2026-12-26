#!/usr/bin/env python3
"""页面 ready 名单对账（D476）。

为什么要有这一条：`waitsForData(route)` 是一份**承诺**——"这一页读完数据会举手"。
承诺了却不举手的页面，每次进出都要白等 600 ms 再遮 300 ms，用户看到的就是
一个不该出现的转圈。反过来（举手了没登记）只是没享受到预渲染，不算错。

所以对账只查一个方向：**waitsForData 里列了的路由，渲染的那个页面必须真的调
`PageReady.notifyReady()`**。

对账靠两张表：
- `ROUTES`：路由 → 页面文件（人工维护，路由加了就要补）
- 页面文件里有没有 `PageReady.notifyReady`

用法：python3 scripts/check_page_ready.py
退出码：0 = 全对上；1 = 有错配（逐条点名）。
"""

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
UI = ROOT / "android/app/src/main/kotlin/com/nmoi/agent/ui"
MAIN = ROOT / "android/app/src/main/kotlin/com/nmoi/agent/MainActivity.kt"

# 路由 → 渲染它的页面文件（一个路由可能落到几个文件里，全列上）。
# 这一张是人工维护的：新增整页时，除了改 `waitsForData`，也要在这里补一行。
ROUTES = {
    "Provider": ["ProviderScreens.kt"],
    "ProviderEdit": ["ProviderScreens.kt"],
    "Assistant": ["AssistantScreen.kt"],
    "AssistantEdit": ["AssistantEditScreen.kt"],
    "Security": ["SecurityScreen.kt"],
    "ShellRules": ["ShellRulesScreen.kt"],
    "Preset": ["PresetScreen.kt"],
    "Tokenizers": ["TokenizerProfilesScreen.kt"],
    "Skills": ["SkillsScreen.kt"],
    "StorageIssues": ["StorageIssuesScreen.kt"],
    "BackupContent": ["BackupContentScreen.kt"],
    "Backup": ["BackupScreen.kt"],
    # `Route.StorageDetail` 落到三种形状，任一种报都算（`StorageDetailScreen` 自己分流）。
    "StorageDetail": [
        "StorageCardsScreen.kt",
        "StorageFlatScreen.kt",
        "StorageTreeScreen.kt",
    ],
}


def waits_for_data_branches() -> list[str]:
    """把 `waitsForData` 那个 when 的分支文本抠出来。"""
    text = MAIN.read_text()
    start = text.index("private fun waitsForData(route: Route): Boolean = when (route) {")
    end = text.index("\n}", start)
    return text[start:end].splitlines()


def routes_in_waits_for_data() -> set[str]:
    found: set[str] = set()
    for line in waits_for_data_branches():
        # 跳过注释行
        stripped = line.strip()
        if stripped.startswith("//") or stripped.startswith("/**") or stripped.startswith("*"):
            continue
        # `Route.X, Route.Y -> true`
        for name in re.findall(r"Route\.([A-Za-z0-9_]+)", stripped):
            if "->" in stripped and "true" in stripped.split("->", 1)[1]:
                found.add(name)
    return found


def main() -> int:
    listed = routes_in_waits_for_data()
    # `is Route.X` 那种在 when 里是另一行形态，上面正则也抓得到 Route.X，
    # 但 "-> true" 的判断会漏掉 `is Route.X -> true` 之外的情况，所以再兜一遍。
    text = MAIN.read_text()
    start = text.index("private fun waitsForData(route: Route): Boolean = when (route) {")
    end = text.index("\n}", start)
    block = text[start:end]
    for match in re.finditer(r"([A-Za-z0-9_]+)\s*->\s*true", block):
        for name in re.findall(r"Route\.([A-Za-z0-9_]+)", match.group(0)):
            listed.add(name)

    problems = []
    for route in sorted(listed):
        files = ROUTES.get(route)
        if files is None:
            problems.append(
                f"{route}：在 waitsForData 里，但 check_page_ready.py 的 ROUTES 表里没有它——"
                f"补一行\"这一页渲染在哪个文件\""
            )
            continue
        if not any(
            "PageReady.notifyReady" in (UI / name).read_text()
            for name in files
            if (UI / name).is_file()
        ):
            problems.append(
                f"{route}：waitsForData 说它会报 ready，但 {' / '.join(files)} 里"
                f"一次都没调 PageReady.notifyReady*——"
                f"这一页每次进出都会白等 600 ms 再遮 300 ms，用户看到的是转圈"
            )

    if problems:
        print("== 对账不过：")
        for line in problems:
            print(f"   ✗ {line}")
        return 1

    print(f"== 对账通过：waitsForData 里 {len(listed)} 个路由都能报 ready")
    for route in sorted(listed):
        print(f"   ✓ {route} → {', '.join(ROUTES[route])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())