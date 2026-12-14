#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""NextTV 出包版本号的唯一计算来源。

被 `tools/package.sh` 调用，也供 `python tools/versioning.py selftest` 自检。

## 规则（v5.8.5 起：单段 0-9，满 9 进位）

版本号字符串是**三段数字** `MAJOR.MINOR.PATCH`；产物文件名里的 `v` 前缀由
Gradle 的 `aiotvlauncher_v${appVersionName}_${abi}.apk` 提供，本文件不处理 `v`。

- 单段上限 `MAX_SEGMENT = 9`（取值 0-9）。**9 本身合法、保留**；
  只有下一次递增（`9 + 1 > 9`）才触发进位。
- PATCH 进位：`MINOR + 1`、`PATCH = 0`。`5.8.9 -> 5.9.0`，**不会**出现 `v5.8.10`。
- MINOR 沿用同一上限：`5.9.9 -> 6.0.0`（MAJOR + 1，其余归零）。
  永远不会出现第四段或两位数段，三段格式恒定。
- `versionCode` 与进位无关，始终 `+1` 单调递增，保证覆盖安装的版本次序。
- `NO_BUMP=1` / `SKIP_BUILD=1` 时 package.sh 不调用 `bump`，本文件不参与。

## 为什么要有 prev

package.sh 编译失败时会把 build.gradle.kts 回滚到出包前的版本，避免白占一个
版本号。旧实现是简单地把最后一段 `-1`，进位后会算出 `5.8.-1` 这种非法值，
回滚直接写坏构建文件。`prev` 是 `next` 的严格逆运算。
"""
from __future__ import annotations

import re
import sys

MAX_SEGMENT = 9


def parse(version: str) -> tuple[int, int, int]:
    parts = version.strip().split(".")
    if len(parts) != 3 or not all(p.isdigit() for p in parts):
        raise ValueError(f"版本号必须是三段数字，收到：{version!r}")
    return int(parts[0]), int(parts[1]), int(parts[2])


def fmt(major: int, minor: int, patch: int) -> str:
    return f"{major}.{minor}.{patch}"


def next_version(cur: str) -> str:
    major, minor, patch = parse(cur)
    if patch > MAX_SEGMENT or minor > MAX_SEGMENT:
        raise ValueError(f"段值超过上限 {MAX_SEGMENT}：{cur}")
    if patch + 1 > MAX_SEGMENT:
        # 100 保留；下一次递增才进位到 5.8.0
        patch = 0
        minor += 1
        if minor > MAX_SEGMENT:
            minor = 0
            major += 1
    else:
        patch += 1
    return fmt(major, minor, patch)


def prev_version(cur: str) -> str:
    major, minor, patch = parse(cur)
    if patch > 0:
        patch -= 1
    else:
        patch = MAX_SEGMENT
        minor -= 1
        if minor < 0:
            minor = MAX_SEGMENT
            major -= 1
            if major < 0:
                raise ValueError("已经是最小版本号 0.0.0，无法回退")
    return fmt(major, minor, patch)


def bump_file(path: str) -> None:
    """把 build.gradle.kts 的 appVersionName / appVersionCode 各推进一格。"""
    with open(path, encoding="utf-8") as f:
        src = f.read()
    m = re.search(r'val appVersionName = "([^"]+)"', src)
    if m is None:
        raise SystemExit(f"没找到 appVersionName：{path}")
    old = m.group(1)
    new = next_version(old)
    src, n1 = re.subn(
        r'(val appVersionName = ")[^"]+(")',
        lambda mm: mm.group(1) + new + mm.group(2),
        src,
        count=1,
    )
    src, n2 = re.subn(
        r'(val appVersionCode = )(\d+)',
        lambda mm: mm.group(1) + str(int(mm.group(2)) + 1),
        src,
        count=1,
    )
    if n1 != 1 or n2 != 1:
        raise SystemExit("版本号字段没匹配到，未做修改")
    with open(path, "w", encoding="utf-8", newline="") as f:
        f.write(src)
    print(f"{old} -> {new}")


# (当前版本, 下一个版本)；覆盖 100 保留、首次进位、后续递归进位、minor/major 溢出
NEXT_CASES: list[tuple[str, str]] = [
    ("0.0.0", "0.0.1"),
    ("5.8.4", "5.8.5"),
    ("5.8.5", "5.8.6"),
    ("5.8.6", "5.8.7"),
    ("5.8.7", "5.8.8"),
    ("5.8.8", "5.8.9"),
    ("5.8.9", "5.9.0"),      # 满 9 进位，绝不出 5.8.10
    ("5.9.9", "6.0.0"),      # minor 也满 9，major 进位
    ("9.9.9", "10.0.0"),     # major 可两位数
]

PREV_CASES: list[tuple[str, str]] = [
    ("5.8.6", "5.8.5"),
    ("5.8.9", "5.8.8"),
    ("5.9.0", "5.8.9"),      # 进位后的回滚目标
    ("6.0.0", "5.9.9"),
    ("0.0.1", "0.0.0"),
]


def selftest() -> int:
    failures: list[str] = []
    for cur, expected in NEXT_CASES:
        got = next_version(cur)
        if got != expected:
            failures.append(f"next({cur}) = {got}，期望 {expected}")
        if len(got.split(".")) != 3:
            failures.append(f"next({cur}) = {got} 不是三段")
        if got.startswith("v"):
            failures.append(f"next({cur}) = {got} 不应带 v 前缀")
    for cur, expected in PREV_CASES:
        got = prev_version(cur)
        if got != expected:
            failures.append(f"prev({cur}) = {got}，期望 {expected}")
    # next / prev 必须互为逆运算
    for cur, nxt in NEXT_CASES:
        if prev_version(nxt) != cur:
            failures.append(f"prev(next({cur})) != {cur}")
    for bad in ["5.7", "5.7.100.1", "v5.7.100", "5.7.x", ""]:
        try:
            next_version(bad)
            failures.append(f"非法版本号未被拒绝：{bad!r}")
        except ValueError:
            pass
    for line in [
        f"MAX_SEGMENT = {MAX_SEGMENT}",
        f"用例数：next {len(NEXT_CASES)} / prev {len(PREV_CASES)} / 逆运算 {len(NEXT_CASES)} / 非法输入 5",
        "关键边界：5.8.5 -> 5.8.9 -> 5.9.0（不出现 5.8.10） -> 5.9.9 -> 6.0.0",
    ]:
        print(line)
    if failures:
        print("\n自检失败：")
        for f in failures:
            print("  - " + f)
        return 1
    print("自检通过")
    return 0


def main() -> int:
    cmd = sys.argv[1] if len(sys.argv) > 1 else "selftest"
    try:
        if cmd == "next" and len(sys.argv) == 3:
            print(next_version(sys.argv[2]))
        elif cmd == "prev" and len(sys.argv) == 3:
            print(prev_version(sys.argv[2]))
        elif cmd == "bump" and len(sys.argv) == 3:
            bump_file(sys.argv[2])
        elif cmd == "selftest":
            return selftest()
        else:
            print(
                "用法：versioning.py next <版本> | prev <版本> | "
                "bump <build.gradle.kts> | selftest",
                file=sys.stderr,
            )
            return 2
    except (ValueError, OSError, SystemExit) as e:
        print(f"版本号处理失败：{e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
