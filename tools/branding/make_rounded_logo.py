#!/usr/bin/env python3
"""把方形品牌图 `assets/logo.png` 转成圆角矩形版本 `assets/logo-rounded.png`。

文档里统一引用圆角版本：方形直角图在 Markdown 里贴出来像一块"贴纸"，
圆角矩形才和 App 图标（自适应图标由启动器裁切）的观感一致。

用法（仓库根目录执行）::

    python tools/branding/make_rounded_logo.py
    python tools/branding/make_rounded_logo.py --radius 0.24 --size 512

设计参数：

- 圆角半径按边长比例给（默认 0.22），换尺寸时观感不变；
- 蒙版以 4 倍超采样绘制再降采样，边缘抗锯齿，不出现硬台阶；
- 只做裁切，不改颜色 / 不加描边，保证与 App 内品牌色一致。
"""

from __future__ import annotations

import argparse
from pathlib import Path

from PIL import Image, ImageDraw

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_SRC = REPO_ROOT / "assets" / "logo.png"
DEFAULT_DST = REPO_ROOT / "assets" / "logo-rounded.png"

SUPERSAMPLE = 4


def rounded_mask(size: int, radius_ratio: float) -> Image.Image:
    """生成 size×size 的圆角矩形蒙版（L 模式，白=保留）。"""
    big = size * SUPERSAMPLE
    radius = max(1, round(big * radius_ratio))
    mask = Image.new("L", (big, big), 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, big - 1, big - 1), radius=radius, fill=255)
    return mask.resize((size, size), Image.LANCZOS)


def make_rounded_logo(src: Path, dst: Path, size: int, radius_ratio: float) -> None:
    image = Image.open(src).convert("RGBA")
    # 先放大到目标尺寸再上蒙版，避免"先裁小再放大"把圆角糊掉。
    image = image.resize((size, size), Image.LANCZOS)
    image.putalpha(Image.composite(image.getchannel("A"), Image.new("L", (size, size), 0), rounded_mask(size, radius_ratio)))
    dst.parent.mkdir(parents=True, exist_ok=True)
    image.save(dst, "PNG", optimize=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--src", type=Path, default=DEFAULT_SRC, help="源图（默认 assets/logo.png）")
    parser.add_argument("--dst", type=Path, default=DEFAULT_DST, help="输出图（默认 assets/logo-rounded.png）")
    parser.add_argument("--size", type=int, default=512, help="输出边长，默认 512（README 里按 128 显示）")
    parser.add_argument("--radius", type=float, default=0.22, help="圆角半径占边长比例，默认 0.22")
    args = parser.parse_args()

    make_rounded_logo(args.src, args.dst, args.size, args.radius)
    print(f"{args.dst} <- {args.src}  size={args.size} radius={args.radius:.0%}")


if __name__ == "__main__":
    main()
