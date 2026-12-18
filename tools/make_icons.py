#!/usr/bin/env python3
"""Значок и баннер для Android TV-приложения «ТВ»."""
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def gradient(size, top, bottom):
    w, h = size
    img = Image.new("RGBA", size)
    d = ImageDraw.Draw(img)
    for y in range(h):
        k = y / max(1, h - 1)
        c = tuple(int(top[i] + (bottom[i] - top[i]) * k) for i in range(3))
        d.line([(0, y), (w, y)], fill=c + (255,))
    return img


def make_icon():
    S = 512
    img = gradient((S, S), (38, 26, 16), (12, 12, 15))
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, S - 1, S - 1], radius=96, fill=255)
    img.putalpha(mask)
    d = ImageDraw.Draw(img)

    # экран телевизора
    x0, y0, x1, y1 = 96, 136, 416, 356
    d.rounded_rectangle([x0, y0, x1, y1], radius=34, outline=(255, 122, 0, 255), width=20)
    d.line([(x0 + 54, y0 - 44), (x0 + 102, y0 - 8)], fill=(255, 122, 0, 255), width=16)
    d.line([(x1 - 54, y0 - 44), (x1 - 102, y0 - 8)], fill=(255, 122, 0, 255), width=16)
    d.line([(128, y1 + 42), (384, y1 + 42)], fill=(255, 122, 0, 255), width=18)

    font = ImageFont.truetype(FONT, 142) if os.path.exists(FONT) else ImageFont.load_default()
    txt = "ТВ"
    bbox = d.textbbox((0, 0), txt, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    d.text(((S - tw) // 2 - bbox[0], (y0 + y1 - th) // 2 - bbox[1] - 2), txt,
           font=font, fill=(255, 255, 255, 255))
    return img


def make_banner():
    W, H = 320, 180
    img = gradient((W, H), (34, 24, 15), (12, 12, 15)).convert("RGBA")
    icon = make_icon().resize((104, 104), Image.LANCZOS)
    img.alpha_composite(icon, (18, (H - 104) // 2))
    d = ImageDraw.Draw(img)
    title = ImageFont.truetype(FONT, 48) if os.path.exists(FONT) else ImageFont.load_default()
    sub = ImageFont.truetype(FONT, 17) if os.path.exists(FONT) else ImageFont.load_default()
    d.text((140, 44), "ТВ", font=title, fill=(255, 255, 255, 255))
    d.text((142, 108), "Кинопоиск", font=sub, fill=(255, 138, 31, 255))
    return img


def main():
    icon = make_icon()
    for density, size in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                          ("xxhdpi", 144), ("xxxhdpi", 192)):
        d = os.path.join(RES, "mipmap-" + density)
        os.makedirs(d, exist_ok=True)
        icon.resize((size, size), Image.LANCZOS).save(os.path.join(d, "ic_launcher.png"))

    os.makedirs(os.path.join(RES, "drawable-xhdpi"), exist_ok=True)
    make_banner().save(os.path.join(RES, "drawable-xhdpi", "banner.png"))
    print("готово")


if __name__ == "__main__":
    main()
