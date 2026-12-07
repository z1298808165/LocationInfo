#!/usr/bin/env python3
"""按 docs/CHANGELOG-STANDARD.md 校验 CHANGELOG.md。

只校验**最上面那一段**（当前待发布 / 刚发布的版本）：历史段落已经发布过，改不动也不该改。

用法：
    python3 tools/release/check_changelog.py            # 校验
    python3 tools/release/check_changelog.py --verbose  # 顺带打印解析结果
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys

CHANGELOG = pathlib.Path("CHANGELOG.md")

ALLOWED_SECTIONS = ("新增", "改进", "修复", "移除")
SECTION_ORDER = {name: i for i, name in enumerate(ALLOWED_SECTIONS)}

# 用户读不懂的词：出现即失败（见规范「禁词」一节）。
# 分两类：英文单词按「词边界」匹配（否则 `DETECT` 会误伤 `DETECTION`），
# 代码片段按子串匹配（`methods=`、`.kt`、`/proc` 这类没有词边界概念）。
FORBIDDEN_WORDS = (
    "Class.forName",
    "ClassLoader",
    "Hook",
    "Xposed",
    "LSPosed",
    "DETECT",
    "pmGetPackageInfo",
    "ConfigProvider",
    "SnapshotClient",
    "BuildConfig",
    "frida",
)

FORBIDDEN_SNIPPETS = (
    "methods=",
    ".kt",
    ".java",
    "dirty(",
    "/proc",
)

FORBIDDEN_PATTERNS = tuple(
    (word, re.compile(rf"(?<![A-Za-z0-9_]){re.escape(word)}(?![A-Za-z0-9_])"))
    for word in FORBIDDEN_WORDS
) + tuple((snippet, re.compile(re.escape(snippet))) for snippet in FORBIDDEN_SNIPPETS)

MAX_FIRST_LINE = 80
MAX_LINES_PER_BULLET = 2
MAX_BULLETS_PER_SECTION = 6
VERSION_RE = re.compile(r"^## \[(?P<version>[^\]]+)\](?: - (?P<date>\d{4}-\d{2}-\d{2}))?\s*$")
SECTION_RE = re.compile(r"^### (?P<name>.+?)\s*$")


def top_section(text: str) -> tuple[str, str, list[str]]:
    """返回 (版本头, 版本号, 该段正文行)。"""
    lines = text.splitlines()
    start = None
    for i, line in enumerate(lines):
        if line.startswith("## ["):
            start = i
            break
    if start is None:
        return "", "", []
    header = lines[start]
    match = VERSION_RE.match(header)
    version = match.group("version") if match else ""
    body: list[str] = []
    for line in lines[start + 1 :]:
        if line.startswith("## ["):
            break
        body.append(line)
    return header, version, body


def parse_sections(body: list[str]) -> list[tuple[str, list[list[str]]]]:
    """把正文拆成 [(小节名, [每条 bullet 的行列表])]。"""
    sections: list[tuple[str, list[list[str]]]] = []
    current: list[list[str]] | None = None
    for line in body:
        section = SECTION_RE.match(line)
        if section:
            current = []
            sections.append((section.group("name").strip(), current))
            continue
        if current is None:
            continue
        if line.startswith("- "):
            current.append([line])
        elif line.startswith("  ") and current:
            current[-1].append(line)
    return sections


def check(text: str, verbose: bool = False) -> list[str]:
    errors: list[str] = []

    header, version, body = top_section(text)
    if not header:
        return ["找不到任何 `## [x.y.z]` 版本标题"]
    match = VERSION_RE.match(header)
    if not match:
        errors.append(f"版本标题格式不对：{header!r}（应为 `## [1.2.0] - 2026-12-08`）")
    elif match.group("version") != "未发布" and not match.group("date"):
        errors.append(f"版本标题缺日期：{header!r}（发版时要写成 `## [x.y.z] - YYYY-MM-DD`）")

    sections = parse_sections(body)
    if not sections:
        errors.append("版本段里没有任何 `### 新增/改进/修复/移除` 小节")

    seen: list[str] = []
    total = 0
    for name, bullets in sections:
        base = name.split("（")[0].strip()
        if base not in SECTION_ORDER:
            errors.append(f"未知小节：`### {name}`（只允许 {'/'.join(ALLOWED_SECTIONS)}）")
            continue
        seen.append(base)
        if not bullets:
            errors.append(f"小节 `### {name}` 是空的：没有内容就删掉整节")
        if len(bullets) > MAX_BULLETS_PER_SECTION:
            errors.append(
                f"小节 `### {name}` 有 {len(bullets)} 条，超过 {MAX_BULLETS_PER_SECTION} 条上限"
            )
        total += len(bullets)
        for bullet in bullets:
            total_lines = len(bullet)
            first = bullet[0]
            if len(first) > MAX_FIRST_LINE:
                errors.append(
                    f"`{name}` 的条目首行 {len(first)} 字符，超过 {MAX_FIRST_LINE}：{first[:40]}…"
                )
            if total_lines > MAX_LINES_PER_BULLET:
                errors.append(f"`{name}` 的条目占 {total_lines} 行，超过 {MAX_LINES_PER_BULLET} 行：{first[:40]}…")
            joined = "\n".join(bullet)
            for word, pattern in FORBIDDEN_PATTERNS:
                if pattern.search(joined):
                    errors.append(f"`{name}` 的条目出现内部术语 `{word}`：{first[:40]}…")

    if total == 0:
        errors.append("版本段里一条变更都没有")
    if seen != sorted(seen, key=lambda s: SECTION_ORDER[s]):
        errors.append(f"小节顺序不对：{seen}（应为 {' → '.join(ALLOWED_SECTIONS)} 的顺序）")

    if verbose:
        print(f"version={version!r} sections={[n for n, _ in sections]} bullets={total}")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--file", default=str(CHANGELOG))
    args = parser.parse_args()

    text = pathlib.Path(args.file).read_text(encoding="utf-8")
    errors = check(text, args.verbose)
    if errors:
        print("CHANGELOG 不规范：", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        print("\n规则见 docs/CHANGELOG-STANDARD.md", file=sys.stderr)
        return 1
    print("CHANGELOG 检查通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
