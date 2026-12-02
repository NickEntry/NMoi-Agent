#!/usr/bin/env python3
"""设置分组的落点对账。

为什么要有这一条：`SettingsGroup` 是枚举，而"每一组渲染哪一屏"分散在两处
`when`（设置根页那一层、`Route.SettingsGroupRoute` 那一层）。少写一组**不会**编译错——
以前那个 `else -> GroupScreen` 就是把这类的漏网吞成了一张空板，用户看到的是"设置页坏了"。

三件事各是一个判据：

1. **每个组恰好有一个真落点**。根页产出独立路由的组，分组页那一支必须是
   `RouteMismatchScreen`（兜底，不是产出）；分组页产出真页面的组，根页不许产出。
   两个都产出 → 同一组两条路；两个都不产出 → 点进去没落点。

2. **分组页的 when 不许有 `else`**。有 else 就把"漏一组"变成了"静默进兜底"，
   这一条检查的意义就是不让它静默。

3. **两处 when 里不许出现枚举里没有的名字**（改过名的残留）。

用法：python3 scripts/check_settings_groups.py
退出码：0 = 全对上；1 = 有问题（逐条点名）。
"""

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
MAIN = ROOT / "android/app/src/main/kotlin/com/nmoi/agent/MainActivity.kt"
GROUP = ROOT / "android/app/src/main/kotlin/com/nmoi/agent/ui/SettingsGroup.kt"

# 兜底那一支的名字：它渲染的是一句"这一组不走分组页"，不是真页面。
FALLBACK = "RouteMismatchScreen"


def members() -> list[str]:
    text = GROUP.read_text()
    body = text[text.index("internal enum class SettingsGroup") :]
    body = body[body.index("{") + 1 : body.index("\n}")]
    return re.findall(r"^\s{4}([A-Z][A-Za-z0-9]*)\(", body, re.MULTILINE)


def root_section() -> str:
    text = MAIN.read_text()
    start = text.index("Route.Settings -> SettingsIndexScreen(")
    end = text.index("onBack = { backStack = backStack.dropLast(1) },", start)
    return text[start:end]


def group_section() -> str:
    text = MAIN.read_text()
    start = text.index("is Route.SettingsGroupRoute -> when (val group = route.group) {")
    # 分组页那个 when 以 24 空格的 `}` 收尾（缩进比内部少一级）。
    end = text.index("\n                        }", start)
    return text[start:end]


def root_branches() -> set[str]:
    return set(re.findall(r"SettingsGroup\.([A-Za-z0-9]+) ->", root_section()))


def group_targets() -> dict[str, str]:
    """分组页 when 里每个组渲染成什么。

    分支有两种写法，都要认：
      `SettingsGroup.X -> SomeScreen(`
      `SettingsGroup.A,` / `SettingsGroup.B,` / `-> SomeScreen(`   ← 并列，可跨行

    所以按行扫：攒着"还没结算的组名"，一遇到 `->` 就结算成同一屏。
    先剥掉行注释——注释里也有 `SettingsGroup.X ->` 这种字样，会被误判成真分支。
    """
    section = re.sub(r"//[^\n]*", "", group_section())
    out: dict[str, str] = {}
    pending: list[str] = []
    for line in section.splitlines():
        if "->" in line:
            head, _, tail = line.partition("->")
            pending += re.findall(r"SettingsGroup\.([A-Za-z0-9]+)", head)
            target = re.match(r"\s*([A-Za-z0-9_]+)", tail)
            if target and pending:
                for name in pending:
                    out[name] = target.group(1)
            pending = []
        else:
            pending += re.findall(r"SettingsGroup\.([A-Za-z0-9]+)", line)
    return out


def has_else_arm() -> bool:
    return re.search(r"^\s*else\s*->", group_section(), re.MULTILINE) is not None


def main() -> int:
    declared = members()
    root = root_branches()
    targets = group_targets()
    problems: list[str] = []

    if not declared:
        print("读不到 SettingsGroup 的成员：枚举写法变了？", file=sys.stderr)
        return 1

    if has_else_arm():
        problems.append(
            "SettingsGroupRoute 的 when 里有 else 分支：漏掉的组会静默进兜底。"
            "删掉 else，让编译器点名缺哪一组。"
        )

    for name in declared:
        in_root = name in root
        target = targets.get(name)
        if target is None:
            problems.append(
                f"SettingsGroup.{name}：分组页的 when 里没有它 → 点进去没有落点"
            )
            continue
        renders_fallback = target == FALLBACK
        if in_root and not renders_fallback:
            problems.append(
                f"SettingsGroup.{name}：根页已经把它转成独立路由，分组页那一支却又渲染了 "
                f"{target} → 同一组两条路"
            )
        if not in_root and renders_fallback:
            problems.append(
                f"SettingsGroup.{name}：根页不产出它，分组页那一支却是兜底屏 → "
                f"这一组点进去只能看到一句'不该来这'"
            )

    known = set(declared)
    for name in sorted(root | set(targets)):
        if name not in known:
            problems.append(f"SettingsGroup.{name}：when 里有，枚举里没有（改名的残留？）")

    if problems:
        print(f"设置分组对账：{len(problems)} 处有问题")
        for line in problems:
            print(f"  ✗ {line}")
        return 1

    print(
        f"设置分组对账：{len(declared)} 组全部对上"
        f"（根页转独立路由 {len(root)} 组，分组页渲染 {len(declared) - len(root)} 组），无 else 兜底"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
