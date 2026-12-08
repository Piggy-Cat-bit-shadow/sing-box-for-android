"""Generate the JiejieBox launcher and notification icons.

The SFA icon is a grey isometric cube with white tape - the upstream product's mark. The product
identity is JiejieBox, so the mark has to be its own drawing, not a recolour of the upstream shape:
a flat parcel seen head-on (body + lid + label), amber on navy.

Outputs (all under app/src/main/res):
  mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png        48..192 px
  mipmap-{...}/ic_launcher_round.png                             48..192 px, circular
  drawable/ic_menu.png                                           65x74 notification silhouette
The adaptive icon foreground/monochrome vectors and the background colour are written as XML by
hand next to this script (they are path data, not bitmaps).
"""

import os
from PIL import Image, ImageDraw

NAVY = (26, 42, 66, 255)
AMBER = (255, 179, 71, 255)
AMBER_DARK = (232, 148, 26, 255)
CREAM = (255, 244, 224, 255)

RES = os.path.join("app", "src", "main", "res")
DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}
SS = 8  # supersampling factor for smooth edges


def draw_mark(size, round_icon):
    """Draw one icon at `size` px. Same geometry as the adaptive foreground vector."""
    px = size * SS
    img = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    if round_icon:
        d.ellipse((0, 0, px - 1, px - 1), fill=NAVY)
    else:
        d.rounded_rectangle((0, 0, px - 1, px - 1), radius=int(px * 0.18), fill=NAVY)

    # Normalised geometry (0..1), matching the vector: lid across the top, body below, label in the
    # middle of the body. Kept inside the 66% safe zone so a launcher mask cannot clip the box.
    lid = (0.22, 0.30, 0.78, 0.40)
    body = (0.26, 0.38, 0.74, 0.72)
    label = (0.42, 0.47, 0.58, 0.63)

    def rect(box, radius, fill):
        x0, y0, x1, y1 = box
        d.rounded_rectangle(
            (int(x0 * px), int(y0 * px), int(x1 * px), int(y1 * px)),
            radius=int(radius * px),
            fill=fill,
        )

    rect(body, 0.03, AMBER)
    rect(lid, 0.03, AMBER_DARK)
    rect(label, 0.02, CREAM)
    # A thin shadow under the lid reads as a seam at 48 px, where a gradient does not survive.
    rect((0.26, 0.395, 0.74, 0.415), 0.0, NAVY)

    return img.resize((size, size), Image.LANCZOS)


def draw_notification(size_w, size_h):
    """White silhouette on transparency: the system tints a notification small icon by alpha only."""
    px_w, px_h = size_w * SS, size_h * SS
    img = Image.new("RGBA", (px_w, px_h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    white = (255, 255, 255, 255)
    d.rounded_rectangle(
        (int(px_w * 0.16), int(px_h * 0.30), int(px_w * 0.84), int(px_h * 0.90)),
        radius=int(px_w * 0.06),
        fill=white,
    )
    d.rounded_rectangle(
        (int(px_w * 0.10), int(px_h * 0.12), int(px_w * 0.90), int(px_h * 0.34)),
        radius=int(px_w * 0.06),
        fill=white,
    )
    # Cut the seam and the label out of the silhouette so the mark stays readable at 24 dp.
    d.rectangle(
        (int(px_w * 0.10), int(px_h * 0.335), int(px_w * 0.90), int(px_h * 0.365)),
        fill=(0, 0, 0, 0),
    )
    d.rounded_rectangle(
        (int(px_w * 0.40), int(px_h * 0.52), int(px_w * 0.60), int(px_h * 0.74)),
        radius=int(px_w * 0.02),
        fill=(0, 0, 0, 0),
    )
    return img.resize((size_w, size_h), Image.LANCZOS)


def main():
    written = []
    for density, size in DENSITIES.items():
        directory = os.path.join(RES, "mipmap-" + density)
        os.makedirs(directory, exist_ok=True)
        for name, round_icon in (("ic_launcher.png", False), ("ic_launcher_round.png", True)):
            path = os.path.join(directory, name)
            draw_mark(size, round_icon).save(path, "PNG")
            written.append(path)
    menu = os.path.join(RES, "drawable", "ic_menu.png")
    draw_notification(65, 74).save(menu, "PNG")
    written.append(menu)
    for path in written:
        print("%s %d bytes" % (path, os.path.getsize(path)))


if __name__ == "__main__":
    main()
