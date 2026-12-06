#!/usr/bin/env python3
"""Regenera los iconos de Draveo con el logo PERFECTAMENTE centrado.
- Detecta el bbox del contenido (píxeles no negros) para centrar exacto.
- Adaptive foreground: contenido al 61% del lienzo (zona segura 66/108 del icono adaptativo).
- Legacy: contenido al 80% centrado. Round: recorte circular.
"""
import os
from PIL import Image, ImageDraw, ImageOps

SRC = "logo_src.png"
RES = "app/src/main/res"

logo = Image.open(SRC).convert("RGB")
# Bbox del contenido: todo lo que no sea casi negro
gray = logo.convert("L")
bbox = gray.point(lambda p: 255 if p > 28 else 0).getbbox()
print("bbox contenido:", bbox)
content = logo.crop(bbox)

# Cuadrado centrado en el contenido
w, h = content.size
side = max(w, h)
sq = Image.new("RGB", (side, side), (0, 0, 0))
sq.paste(content, ((side - w) // 2, (side - h) // 2))
print("contenido cuadrado:", sq.size)

def scaled_canvas(target, fill_ratio):
    canvas = Image.new("RGB", (target, target), (0, 0, 0))
    inner = int(target * fill_ratio)
    im = sq.resize((inner, inner), Image.LANCZOS)
    canvas.paste(im, ((target - inner) // 2, (target - inner) // 2))
    return canvas

# 1) Adaptive foreground: contenido al 61% del lienzo 432 (zona segura)
fg = scaled_canvas(432, 0.61)
os.makedirs(os.path.join(RES, "drawable-nodpi"), exist_ok=True)
fg.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_fg.png"), optimize=True)

# 2) Legacy por densidad (80%)
DENSITIES = {
    "mipmap-mdpi": 48, "mipmap-hdpi": 72, "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144, "mipmap-xxxhdpi": 192,
}
for folder, size in DENSITIES.items():
    d = os.path.join(RES, folder)
    if not os.path.isdir(d):
        continue
    img = scaled_canvas(size, 0.80)
    try:
        img.save(os.path.join(d, "ic_launcher.webp"), "WEBP", quality=92)
        fmt = "webp"
    except Exception:
        img.save(os.path.join(d, "ic_launcher.png"), optimize=True)
        if os.path.exists(os.path.join(d, "ic_launcher.webp")):
            os.remove(os.path.join(d, "ic_launcher.webp"))
        fmt = "png"
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, size, size), fill=255)
    rnd = img.convert("RGBA")
    rnd.putalpha(mask)
    try:
        rnd.save(os.path.join(d, "ic_launcher_round.webp"), "WEBP", quality=92)
        if fmt == "png" and os.path.exists(os.path.join(d, "ic_launcher_round.webp")):
            os.remove(os.path.join(d, "ic_launcher_round.webp"))
            rnd.save(os.path.join(d, "ic_launcher_round.png"), optimize=True)
    except Exception:
        rnd.save(os.path.join(d, "ic_launcher_round.png"), optimize=True)
    print(folder, size, "ok")

print("ICONOS CENTRADOS OK")
