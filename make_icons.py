#!/usr/bin/env python3
"""Genera los iconos del launcher de Draveo Video Editor desde logo_src.png."""
import os
from PIL import Image, ImageDraw

SRC = "logo_src.png"
RES = "app/src/main/res"

logo = Image.open(SRC).convert("RGB")
print("logo:", logo.size)

# 1) Adaptive foreground: full-bleed 432x432 (el fondo negro del logo coincide
#    con el background del adaptive icon, así que el recorte circular es invisible).
fg_dir = os.path.join(RES, "drawable-nodpi")
os.makedirs(fg_dir, exist_ok=True)
fg = logo.resize((432, 432), Image.LANCZOS)
fg.save(os.path.join(fg_dir, "ic_launcher_fg.png"), optimize=True)
print("adaptive fg ok")

# 2) Legacy icons per density
DENSITIES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

def save_icon(img, path):
    try:
        img.save(path, "WEBP", quality=90)
        return "webp"
    except Exception as e:
        # fallback: png with same basename
        base = os.path.splitext(path)[0]
        img.save(base + ".png", optimize=True)
        if os.path.exists(path):
            os.remove(path)
        return "png"

for folder, size in DENSITIES.items():
    d = os.path.join(RES, folder)
    if not os.path.isdir(d):
        print("skip", folder)
        continue
    sq = logo.resize((size, size), Image.LANCZOS)

    # square
    fmt = save_icon(sq, os.path.join(d, "ic_launcher.webp"))

    # round: circular mask
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, size, size), fill=255)
    rnd = sq.convert("RGBA")
    rnd.putalpha(mask)
    save_icon(rnd, os.path.join(d, "ic_launcher_round.webp"))

    print(folder, size, fmt)

print("done")
