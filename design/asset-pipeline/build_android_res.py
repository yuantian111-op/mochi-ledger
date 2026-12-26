#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""将 design/assets 下的原始 MOSS 素材转换为 Android res 资源（无需模型，纯 Pillow）

用法（使用自带 Pillow 的解释器）：
  "C:\\MiniMaxH3\\venv\\Scripts\\python.exe" build_android_res.py

产出：
  design/assets/mascot/bust/bust_<name>.png   （胸像特写原图，供设计稿与宣传使用）
  design/android-res/drawable-nodpi/*.webp     （全身与胸像各 512px WebP + empty_bills 912px）
  design/android-res/mipmap-*/                （legacy 圆角图标 + adaptive 前景 + anydpi-v26 XML + 背景色）
"""
import os
from PIL import Image, ImageDraw, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.path.normpath(os.path.join(HERE, ".."))
ASSETS = os.path.join(BASE, "assets")
RES_OUT = os.path.join(BASE, "android-res")

MASCOTS = ["mascot_normal", "mascot_happy", "mascot_worried", "mascot_cry", "mascot_salary"]

# 胸像裁切框 (x0, y0, x1, y1)：保留猫耳尖完整 + 脸部特写 + 标志性道具（基于 1024x1024 原图）
BUST_CROPS = {
    "mascot_normal": (190, 0, 830, 640),
    "mascot_happy": (165, 0, 845, 680),
    "mascot_worried": (180, 0, 830, 650),
    "mascot_cry": (130, 0, 890, 760),
    "mascot_salary": (130, 0, 860, 730),
}


def edge_feather_white(im, px=18):
    """仅对四周边缘向纯白羽化（不用全局抠白，避免白头发被抠透明）。"""
    im = im.convert("RGBA")
    w, h = im.size
    inner = Image.new("L", (w, h), 0)
    ImageDraw.Draw(inner).rectangle([px, px, w - 1 - px, h - 1 - px], fill=255)
    inner = inner.filter(ImageFilter.GaussianBlur(radius=px / 2))
    white = Image.new("RGBA", (w, h), (255, 255, 255, 255))
    return Image.composite(im, white, inner).convert("RGB")


def rounded(im, radius_ratio=0.22):
    s = im.size[0]
    m = Image.new("L", (s, s), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, s - 1, s - 1], radius=int(s * radius_ratio), fill=255)
    out = im.copy()
    out.putalpha(m)
    return out


def main():
    draw_dir = os.path.join(RES_OUT, "drawable-nodpi")
    bust_dir = os.path.join(ASSETS, "mascot", "bust")
    os.makedirs(draw_dir, exist_ok=True)
    os.makedirs(bust_dir, exist_ok=True)

    for name in MASCOTS:
        src_path = os.path.join(ASSETS, "mascot", name + ".png")
        src = Image.open(src_path).convert("RGBA")
        # 全身版 WebP
        full = edge_feather_white(src, 18).resize((512, 512), Image.LANCZOS)
        full.save(os.path.join(draw_dir, name + ".webp"), "WEBP", quality=92, method=6)

        # 胸像版 PNG + WebP
        box = BUST_CROPS[name]
        c = src.crop(box)
        s = max(c.size)
        canvas = Image.new("RGBA", (s, s), (255, 255, 255, 255))
        canvas.paste(c, ((s - c.size[0]) // 2, (s - c.size[1]) // 2), c)
        c_rgb = canvas.convert("RGB")
        c_rgb.save(os.path.join(bust_dir, "bust_" + name + ".png"), "PNG")
        c_rgb.resize((512, 512), Image.LANCZOS).save(os.path.join(draw_dir, "bust_" + name + ".webp"), "WEBP", quality=92, method=6)

    im_b = Image.open(os.path.join(ASSETS, "banner", "empty_bills.png"))
    im_b = edge_feather_white(im_b, 18).resize((912, 624), Image.LANCZOS)
    im_b.save(os.path.join(draw_dir, "empty_bills.webp"), "WEBP", quality=92, method=6)

    icon_src = Image.open(os.path.join(ASSETS, "icon", "app_icon.png")).convert("RGBA")
    legacy_sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    fg_sizes = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}

    for dpi, sz in legacy_sizes.items():
        d = os.path.join(RES_OUT, f"mipmap-{dpi}")
        os.makedirs(d, exist_ok=True)
        lg = rounded(icon_src.resize((sz, sz), Image.LANCZOS), 0.22)
        lg.save(os.path.join(d, "ic_launcher.png"), "PNG")
        lg.save(os.path.join(d, "ic_launcher_round.png"), "PNG")

    for dpi, sz in fg_sizes.items():
        d = os.path.join(RES_OUT, f"mipmap-{dpi}")
        os.makedirs(d, exist_ok=True)
        cv = Image.new("RGBA", (sz, sz), (0, 0, 0, 0))
        inner_sz = int(sz * 0.60)
        inner = icon_src.resize((inner_sz, inner_sz), Image.LANCZOS)
        off = (sz - inner_sz) // 2
        cv.paste(inner, (off, off), inner)
        cv.save(os.path.join(d, "ic_launcher_foreground.png"), "PNG")

    v26 = os.path.join(RES_OUT, "mipmap-anydpi-v26")
    os.makedirs(v26, exist_ok=True)
    for fn in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(v26, fn), "w", encoding="utf-8") as f:
            f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                    '    <background android:drawable="@color/ic_launcher_background"/>\n'
                    '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
                    '</adaptive-icon>\n')

    vals = os.path.join(RES_OUT, "values")
    os.makedirs(vals, exist_ok=True)
    with open(os.path.join(vals, "colors_ic_launcher.xml"), "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                '    <color name="ic_launcher_background">#EAFBF5</color>\n'
                '</resources>\n')

    rounded(icon_src.resize((512, 512), Image.LANCZOS), 0.22).save(os.path.join(ASSETS, "icon", "app_icon_512.png"))
    print("OK ->", RES_OUT)


if __name__ == "__main__":
    main()
