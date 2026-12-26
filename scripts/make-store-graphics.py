#!/usr/bin/env python3
"""Google Play 掲載用の画像（icon.png・featureGraphic.png）を作る。

ランチャー アイコンのベクター（app/src/main/res/drawable/ic_launcher_*.xml）と同じ図柄
（地 #F5A623、#3D2600 の 2 本の棒と、再生の三角で抜けた角丸の四角。重ねた回と再生）を、Pillow で 8 倍に描いて縮める。
repo 直下で `python3 scripts/make-store-graphics.py` と流すと、
fastlane/metadata/android/{en-US,ja-JP}/images/ に同じ絵を書き出す。
文字の font は DejaVu Sans Bold（FONT 環境変数で差し替えられる）。
"""
import os
from PIL import Image, ImageDraw, ImageFont

BG = (0xF5, 0xA6, 0x23, 255)
FG = (0x3D, 0x26, 0x00, 255)
SS = 8  # 縮める前の倍率
FONT = os.environ.get("FONT", "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf")


def draw_mark(d, ox, oy, scale):
    """108x108 のビューポートを (ox, oy) から scale 倍で描く。"""
    def p(x, y):
        return (ox + x * scale, oy + y * scale)
    def box(x0, y0, x1, y1, r):
        d.rounded_rectangle([p(x0, y0), p(x1, y1)], radius=r * scale, fill=FG)
    box(42, 30, 66, 34, 2)
    box(37, 37.5, 71, 41.5, 2)
    box(31, 45, 77, 77, 6)
    d.polygon([p(48, 51.5), p(64, 61), p(48, 70.5)], fill=BG)


def icon():
    n = 512 * SS
    im = Image.new("RGBA", (n, n), BG)
    draw_mark(ImageDraw.Draw(im), 0, 0, n / 108)
    return im.resize((512, 512), Image.LANCZOS)


def feature():
    w, h = 1024 * SS, 500 * SS
    im = Image.new("RGBA", (w, h), BG)
    d = ImageDraw.Draw(im)
    mark = 108 * 3.2 * SS  # 図柄の一辺
    font = ImageFont.truetype(FONT, int(120 * SS))
    text = "kikidame"
    tb = d.textbbox((0, 0), text, font=font)
    tw, th = tb[2] - tb[0], tb[3] - tb[1]
    gap = 20 * SS
    # 図柄の見えている範囲（x 31〜77、y 30〜77）と文字を合わせて、中央に置く
    scale = mark / 108
    mark_w = (77 - 31) * scale
    total = mark_w + gap + tw
    x0 = (w - total) / 2
    draw_mark(d, x0 - 31 * scale, h / 2 - (30 + 77) / 2 * scale, scale)
    d.text((x0 + mark_w + gap - tb[0], (h - th) / 2 - tb[1]), text, font=font, fill=FG)
    # フィーチャー グラフィックはアルファの無い 24 ビット PNG にする（Play の規定。ヘルプの原文では未確認）
    return im.resize((1024, 500), Image.LANCZOS).convert("RGB")


if __name__ == "__main__":
    i, f = icon(), feature()
    for lang in ("en-US", "ja-JP"):
        base = f"fastlane/metadata/android/{lang}/images"
        os.makedirs(base, exist_ok=True)
        i.save(f"{base}/icon.png")
        f.save(f"{base}/featureGraphic.png")
