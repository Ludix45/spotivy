"""Draws the Spotivy mark (ring + wave) and writes the PNG assets.

Run from the project root:  python tools/draw_brand.py
The vector drawables are the source of truth; the numbers below match
res/drawable/ic_launcher_foreground.xml (108 x 108 viewport).
"""
import math
import os

from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GREEN = (30, 215, 96)
WHITE = (255, 255, 255)
BLACK = (11, 11, 11)
SS = 8  # supersampling

RING_R = 30.0
RING_W = 5.5
WAVE_W = 7.5
WAVE = [
    ((39, 63), (39, 50), (47, 43), (51, 52)),
    ((51, 52), (55, 61), (59, 64), (63, 53)),
    ((63, 53), (66, 45), (72, 45), (72, 54)),
]


def wave_points(steps=120):
    pts = []
    for p0, c1, c2, p3 in WAVE:
        for i in range(steps + 1):
            t = i / steps
            u = 1 - t
            x = u**3 * p0[0] + 3 * u * u * t * c1[0] + 3 * u * t * t * c2[0] + t**3 * p3[0]
            y = u**3 * p0[1] + 3 * u * u * t * c1[1] + 3 * u * t * t * c2[1] + t**3 * p3[1]
            pts.append((x, y))
    return pts


def mark(size, color=GREEN, ring=WHITE, ring_w=None, wave_w=None):
    """The mark on a transparent layer of `size` px (108 units of the vector)."""
    ring_w = RING_W if ring_w is None else ring_w
    wave_w = WAVE_W if wave_w is None else wave_w
    px = size * SS
    s = px / 108.0
    img = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    if ring is not None:
        r = RING_R * s
        c = 54 * s
        w = ring_w * s
        d.ellipse([c - r, c - r, c + r, c + r], outline=ring + (255,), width=int(round(w)))
    # A round cap at every point of the curve: the stroke of the vector, without wedges.
    pts = [(x * s, y * s) for x, y in wave_points(steps=48)]
    r_end = wave_w * s / 2.0
    for x, y in pts:
        d.ellipse([x - r_end, y - r_end, x + r_end, y + r_end], fill=color + (255,))
    return img.resize((size, size), Image.LANCZOS)


def tile(size, radius_frac=0.22):
    """The dark squircle tile with the mark on it, transparent corners."""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=int(size * radius_frac), fill=BLACK + (255,))
    img.alpha_composite(mark(size))
    return img


def banner(path):
    w, h = 1280, 720  # drawn big, kept at 320 x 180 (xhdpi)
    img = Image.new("RGB", (w, h), BLACK)
    text = "Spotivy"
    font = ImageFont.truetype(os.path.join(ROOT, "base/app/src/main/res/font/app_sans.ttf"), int(h * 0.30))
    font.set_variation_by_name("ExtraBold")
    d = ImageDraw.Draw(img)
    box = d.textbbox((0, 0), text, font=font)
    text_w, text_h = box[2] - box[0], box[3] - box[1]
    s = h * 0.56
    gap = h * 0.08
    # The mark and the name together, centred on the banner.
    left = (w - (s + gap + text_w)) / 2
    m = mark(int(s))
    img.paste(m, (int(left), int((h - s) / 2)), m)
    d.text((left + s + gap - box[0], (h - text_h) / 2 - box[1]), text, font=font, fill=WHITE)
    img.resize((320, 180), Image.LANCZOS).save(path)


if __name__ == "__main__":
    banner(os.path.join(ROOT, "base/app/src/main/res/drawable-xhdpi/tv_banner.png"))
    for px in (512, 1024):
        tile(px).save(os.path.join(ROOT, "docs/brand/spotivy-logo-%d.png" % px))
