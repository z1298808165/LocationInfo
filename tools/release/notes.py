#!/usr/bin/env python3
"""从 CHANGELOG.md 生成发布说明。

产出两份东西，供 `.github/workflows/release.yml` 使用：

1. `--out`：Release 页面正文（markdown，含安装说明 / 更新内容 / 免责说明）；
2. `--app-changelog`：`update.json` 里的 `changelog` 字段（**纯文本**，App 内用 `Text` 直接显示，
   markdown 标记原样出现会很难看，所以这里要去掉 `**`、`` ` ``、链接等）。

用法：
    python3 tools/release/notes.py --version 1.1.0 --tag v1.1.0 \
        --repo owner/name --out dist/RELEASE_NOTES.md --app-changelog dist/changelog.txt
"""

from __future__ import annotations

import argparse
import pathlib
import re

CHANGELOG = pathlib.Path("CHANGELOG.md")

LINK_REF = re.compile(r"^\[[^\]]+\]:\s*\S+$")
MD_LINK = re.compile(r"\[([^\]]+)\]\([^)]+\)")


def extract_section(text: str, version: str) -> str:
    """取出 `## [version]` 到下一个 `## [` 之间的正文（去掉末尾链接引用行）。"""
    marker = re.compile(rf"^## \[{re.escape(version)}\][^\n]*\n", re.M)
    match = marker.search(text)
    if not match:
        return ""
    rest = text[match.end() :]
    nxt = re.search(r"^## \[", rest, re.M)
    body = rest[: nxt.start()] if nxt else rest
    lines = [line for line in body.splitlines() if not LINK_REF.match(line.strip())]
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    return "\n".join(lines)


def to_plain(section: str, limit: int = 1400) -> str:
    """markdown → 纯文本（App 内直接显示）。按行截断，不切断行内内容。"""
    out: list[str] = []
    for raw in section.splitlines():
        line = raw.rstrip()
        if not line.strip():
            continue
        stripped = line.strip()
        heading = re.fullmatch(r"###\s+(.+)", stripped)
        if heading:
            title = heading.group(1).replace("**", "")
            # 「修复（真机上踩出来的问题）」保留主标题
            title = re.sub(r"[（(].*?[）)]", "", title).strip()
            out.append(f"【{title}】")
            continue
        line = MD_LINK.sub(r"\1", line)
        line = line.replace("**", "").replace("`", "")
        if stripped.startswith("- "):
            line = "• " + line.strip()[2:]
        out.append(line.strip())

    text = "\n".join(out)
    if len(text) <= limit:
        return text
    # 截断到 limit 以内的最后一个整行
    cut = text.rfind("\n", 0, limit)
    return (text[:cut] if cut > 0 else text[:limit]).rstrip() + "\n……"


def release_notes(section: str, tag: str, version: str, repo: str, run_number: int) -> str:
    body = section or f"（CHANGELOG.md 里没有找到 {version} 的条目）"
    return f"""## 更新内容

{body}

## 安装

1. 下载 `LocationInfo-{tag}.apk` 并安装
2. 在 LSPosed 里启用模块，作用域勾选需要测试的应用
3. 打开应用选点 → 开始模拟 → 强制停止并重开目标应用

## 说明

- 仅用于已授权的应用测试、开发调试与安全研究
- 构建参数：`versionName={version}`、`versionCode={run_number}`
- 完整变更见 [CHANGELOG](https://github.com/{repo}/blob/main/CHANGELOG.md)
- 协议：[GPL-3.0-or-later](https://github.com/{repo}/blob/main/LICENSE)
"""


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", required=True, help="版本号，如 1.1.0")
    parser.add_argument("--tag", required=True, help="tag，如 v1.1.0")
    parser.add_argument("--repo", required=True, help="owner/name")
    parser.add_argument("--run-number", type=int, default=0)
    parser.add_argument("--out", required=True, help="Release 正文输出路径")
    parser.add_argument("--app-changelog", required=True, help="update.json changelog 输出路径")
    args = parser.parse_args()

    text = CHANGELOG.read_text(encoding="utf-8") if CHANGELOG.exists() else ""
    section = extract_section(text, args.version)

    notes = release_notes(section, args.tag, args.version, args.repo, args.run_number)
    pathlib.Path(args.out).write_text(notes, encoding="utf-8")

    plain = to_plain(section) if section else f"见 {args.tag} 的 Release 说明"
    pathlib.Path(args.app_changelog).write_text(plain + "\n", encoding="utf-8")

    print(f"section lines={len(section.splitlines())} app-changelog chars={len(plain)}")


if __name__ == "__main__":
    main()
