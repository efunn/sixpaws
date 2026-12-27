# How to unlock Luigi in Super Smash Bros.
#
# Smash 64: clear Break the Targets with all 8 starters, then beat him.
# Melee: finish Adventure's first stage with the timer's seconds ending in 2
#   (XX:X2), beat Luigi and Peach within a minute, finish Adventure, then beat
#   him. Or play 800 VS. matches, then beat him.
# Brawl: TBD
# Smash 4: starter
# Ultimate: TBD

"""Overlay ground-plane boxes and a 10 cm grid on the trail photo (5803.jpg).

Usage:  pip install numpy pillow
        python prints_ground_plane.py 5803.jpg [output.jpg]

Pixel coordinates below were read by eye from the 1449 x 2576 copy, so the
photo is resized to that first. They only apply to this photo.
"""
import sys
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageOps

# --- Assumptions to change ---------------------------------------------------
TIRE_CM = 6.1        # rut width: 2.4 in
FOCAL_MM_EQ = 24.0   # 35 mm-equivalent focal length; 48 for 2x zoom.
                     # If you change this, re-fit PRINTS (they are in ground cm).
HEADING_DEG = 25     # direction the prints point, left of straight at the camera

W, H = 1449, 2576
F = FOCAL_MM_EQ / 34.6 * H     # focal length in px (34.6 mm = long side of 4:3 frame)
CX, CY = W / 2, H / 2

# --- Measurements from the photo ---------------------------------------------
# Big-print widths by image row: they shrink linearly to zero at the horizon
ROW = [2100, 1820, 1580, 1390, 1200, 1030, 870, 735, 590]
WIDTH = [223, 208, 185, 193, 165, 157, 144, 145, 135]
# Tire rut: left x, right x, row
RUT = np.array([(1070, 1240, 2150), (1110, 1285, 1800),
                (1145, 1305, 1580), (1180, 1335, 1380)], float)
# Big prints on the ground plane, in cm: centre x, centre y, width, length
PRINTS = [(-18.3, 7.5, 7.4, 6.6), (-17.8, 17.9, 7.6, 7.5), (-14.2, 27.2, 7.3, 6.4),
          (-5.2, 35.8, 7.9, 7.9), (-0.4, 45.6, 7.5, 7.2), (-1.3, 55.4, 7.4, 8.2),
          (2.3, 66.6, 7.3, 6.9), (10.5, 75.8, 7.8, 8.0), (14.5, 86.6, 7.6, 7.0)]

# --- Ground plane --------------------------------------------------------------
slope, offset = np.polyfit(ROW, WIDTH, 1)
horizon = -offset / slope
pitch = np.arctan((CY - horizon) / F)      # camera tilt below horizontal
sp, cp = np.sin(pitch), np.cos(pitch)


def to_ground(x, y):
    """Pixels -> ground plane, in units of camera height."""
    u, v = (np.asarray(x) - CX) / F, (np.asarray(y) - CY) / F
    den = sp + v * cp
    return np.stack([u / den, (cp - v * sp) / den], -1)


left, right = to_ground(RUT[:, 0], RUT[:, 2]), to_ground(RUT[:, 1], RUT[:, 2])
mid = (left + right) / 2
along = mid[-1] - mid[0]
along /= np.linalg.norm(along)
across = np.array([along[1], -along[0]])
SCALE = TIRE_CM / np.abs((right - left) @ across).mean()   # cm per unit


def to_image(q):
    """Ground cm -> pixels."""
    q = np.asarray(q, float) / SCALE
    z = q[..., 1] * cp + sp
    return np.stack([CX + F * q[..., 0] / z, CY + F * (cp - q[..., 1] * sp) / z], -1)


def main(src, dst):
    img = Image.open(src)
    icc = img.info.get("icc_profile")
    img = ImageOps.exif_transpose(img).convert("RGB").resize((W * 2, H * 2), 3)
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    font = ImageFont.load_default(size=48)
    blue, yellow = (0, 229, 255, 255), (255, 212, 0, 255)

    def line(a, b, color, width):
        pts = to_image(np.linspace(a, b, 30)) * 2
        d.line([tuple(p) for p in pts], fill=color, width=width, joint="curve")

    def label(p, text, color, anchor):
        d.text(tuple(p), text, font=font, fill=color, stroke_width=6,
               stroke_fill="black", anchor=anchor)

    y0 = np.ceil(to_ground(700, H)[1] * SCALE / 10) * 10
    for x in range(-80, 81, 10):
        line((x, y0 - 10), (x, 170), (255, 255, 255, 80), 3)
    for y in np.arange(y0 - 10, 171, 10):
        line((-80, y), (80, y), (255, 255, 255, 80), 3)

    a = np.radians(HEADING_DEG)
    fwd, side = np.array([-np.sin(a), -np.cos(a)]), np.array([np.cos(a), -np.sin(a)])
    for x, y, w, l in PRINTS:
        c, s, f = np.array([x, y]), side * w / 2, fwd * l / 2
        box = [c + s + f, c + s - f, c - s - f, c - s + f]
        for k in range(4):
            line(box[k], box[(k + 1) % 4], blue, 6)
        line(c - s, c + s, blue, 10)
        label(to_image(c + s) * 2 + (22, 0), f"{w:.1f} cm", blue, "lm")

    c = mid[0] * SCALE
    line(c - across * TIRE_CM / 2, c + across * TIRE_CM / 2, yellow, 12)
    label(to_image(c) * 2 + (0, 70), f"tire {TIRE_CM} cm", yellow, "mm")

    out = Image.alpha_composite(img.convert("RGBA"), layer).convert("RGB")
    out.resize((W, H), 1).save(dst, quality=93, icc_profile=icc)

    pts = np.array([p[:2] for p in PRINTS])
    steps = np.linalg.norm(np.diff(pts, axis=0), axis=1)
    print(f"camera tilt {np.degrees(pitch):.0f} deg, height {SCALE:.0f} cm, "
          f"mean print spacing {steps.mean():.1f} cm")
    print("saved", dst)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "prints-ground-plane.jpg")
