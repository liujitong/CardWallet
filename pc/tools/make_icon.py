"""把 Android 的矢量前景 PNG 转成 Windows 用的 .ico。

Android 那份前景是画在浅色底上的方形图；直接拿来当图标会出现白方块。
这里从四角做洪水填充找出**真正的背景**（不能按亮度阈值抠——钱包主体本身
就是接近白的奶油色，阈值法会把主体也抠掉），再按不透明区域裁紧、补成正方形
并留 8% 边距，最后输出多尺寸 ICO（16/24/32/48/64/128/256）。

用法：
    python tools/make_icon.py                # 默认输出 cardwallet_pc/assets/cardwallet.ico
    python tools/make_icon.py --out X.ico
"""
from __future__ import annotations

import argparse
import os
import sys

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
DEFAULT_SRC = os.path.join(
    REPO_ROOT, "android", "app", "src", "main", "res",
    "drawable-xxxhdpi", "ic_wallet_fg.png")
DEFAULT_OUT = os.path.join(PC_ROOT, "cardwallet_pc", "assets", "cardwallet.ico")

SIZES = [16, 24, 32, 48, 64, 128, 256]
# 洪水填充的容差：底色有轻微噪点，给宽一点但仍远小于底色↔主体的色差
FLOOD_TOLERANCE = 24
# 抠图后边缘会残留一圈底色，向内收缩一点点去掉
EDGE_TRIM = 3


def _cut_background(img):
    """从四角洪水填充底色并置为透明；返回 RGBA 图。"""
    from PIL import Image, ImageDraw

    rgb = img.convert("RGB")
    width, height = rgb.size
    sentinel = (255, 0, 255)
    for corner in ((0, 0), (width - 1, 0), (0, height - 1), (width - 1, height - 1)):
        # 角点本身已经是 sentinel（上一次填充波及）就跳过
        if rgb.getpixel(corner) == sentinel:
            continue
        ImageDraw.floodfill(rgb, corner, sentinel, thresh=FLOOD_TOLERANCE)

    out = img.convert("RGBA")
    src_px, rgb_px, out_px = img.convert("RGB").load(), rgb.load(), out.load()
    for y in range(height):
        for x in range(width):
            if rgb_px[x, y] == sentinel:
                r, g, b = src_px[x, y]
                out_px[x, y] = (r, g, b, 0)
    return out


def build_icon(src: str, out: str, *, padding_ratio: float = 0.08) -> str:
    from PIL import Image

    img = Image.open(src).convert("RGBA")
    img = _cut_background(img)

    bbox = img.getbbox()
    if bbox is None:
        raise SystemExit(f"抠图后没有剩下任何不透明像素，检查 {src}")
    left, top, right, bottom = bbox
    left = min(left + EDGE_TRIM, right - 1)
    top = min(top + EDGE_TRIM, bottom - 1)
    right = max(right - EDGE_TRIM, left + 1)
    bottom = max(bottom - EDGE_TRIM, top + 1)
    art = img.crop((left, top, right, bottom))

    side = max(art.size)
    canvas_side = max(int(round(side * (1 + 2 * padding_ratio))), max(SIZES))
    canvas = Image.new("RGBA", (canvas_side, canvas_side), (0, 0, 0, 0))
    canvas.paste(art, ((canvas_side - art.width) // 2,
                       (canvas_side - art.height) // 2), art)
    if side < max(SIZES):
        canvas = canvas.resize((max(SIZES), max(SIZES)), Image.LANCZOS)

    os.makedirs(os.path.dirname(out), exist_ok=True)
    canvas.save(out, format="ICO",
                sizes=[(s, s) for s in SIZES if s <= canvas_side] or [(16, 16)])
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="生成 PC 端图标")
    parser.add_argument("--src", default=DEFAULT_SRC)
    parser.add_argument("--out", default=DEFAULT_OUT)
    args = parser.parse_args(argv)

    if not os.path.exists(args.src):
        print(f"源图不存在：{args.src}", file=sys.stderr)
        return 2
    target = build_icon(args.src, args.out)
    print(f"图标已生成：{target}（{os.path.getsize(target)} 字节）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
