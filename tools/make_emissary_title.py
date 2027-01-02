"""The mask of Emissary's logo for Brawl Online's title card, drawn from shapes so its edges are clean at any size.
   python tools/make_emissary_title.py
Writes wiicompiled/runtime/assets/brawl_online/emissary_mask.png (the mask with its spikes, wings and eyes), which a
build with Brawl Online's core puts in Sys/Resources for its title card. The shapes were traced from Sarah's Emissary
logo (brawlonline.net board, card 764), the mask made symmetric. The lettering under it, emissary_wordmark.png, is not
made here: it is n0rth-dakota's brush lettering (brawlonline.net PR #106). Needs Pillow.
Coordinates are the traced logo's pixels; SS is the supersampling used before the final downscale."""
import os

from PIL import Image, ImageChops, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SS = 4

BLACK = (0, 0, 0, 255)
CRIMSON = (158, 0, 67, 255)
AMBER = (255, 209, 129, 255)

# The mask, symmetric about x = AXIS. Left-hand shapes; the right-hand ones are their mirror images.
AXIS = 304.5
OUTER_SPIKE = [(216.85, 119.55), (222.15, 147.4), (244.15, 163.9), (239.2, 134.85)]
INNER_SPIKE = [(248.95, 100.5), (249.15, 128.9), (267.55, 148.4), (268.35, 119.5)]
WING = [(166.1, 148.8), (171.15, 196.9), (196.8, 213.7), (196.35, 166.5)]
# The visor: top corners, the notch between the eyes, the lower corners and the chin.
VISOR = [(217.5, 179.0), (AXIS, 219.0), (2 * AXIS - 217.5, 179.0), (2 * AXIS - 224.05, 222.4), (AXIS, 271.5),
         (224.05, 222.4)]
# The left eye: centre, width, height, and the tilt of its long axis (degrees, top leaning outwards); the visor's top
# edge cuts it.
EYE = (259.45, 209.26, 17.85, 24.98, 12.0)


def mirror(shape):
    return [(2 * AXIS - x, y) for x, y in reversed(shape)]


def ellipse(cx, cy, w, h, tilt_deg, n=96):
    import math
    a = math.radians(tilt_deg)
    return [(cx + (w / 2) * math.cos(t) * math.cos(a) - (h / 2) * math.sin(t) * math.sin(a),
             cy + (w / 2) * math.cos(t) * math.sin(a) + (h / 2) * math.sin(t) * math.cos(a))
            for t in (2 * math.pi * k / n for k in range(n))]


class Canvas:
    """Drawing in logo pixels onto a supersampled RGBA image whose top-left is (x0, y0) and `scale` pixels per unit."""

    def __init__(self, x0, y0, x1, y1, width):
        self.x0, self.y0 = x0, y0
        self.scale = width / (x1 - x0)
        self.size = (width * SS, round((y1 - y0) * self.scale) * SS)
        self.img = Image.new("RGBA", self.size, (0, 0, 0, 0))

    def pt(self, x, y):
        return ((x - self.x0) * self.scale * SS, (y - self.y0) * self.scale * SS)

    def layer(self):
        return Image.new("L", self.size, 0)

    def polygon(self, layer, shape):
        ImageDraw.Draw(layer).polygon([self.pt(x, y) for x, y in shape], fill=255)

    def fill(self, layer, colour):
        self.img.alpha_composite(Image.composite(Image.new("RGBA", self.size, colour),
                                                 Image.new("RGBA", self.size, (0, 0, 0, 0)), layer))

    def result(self):
        return self.img.resize((self.size[0] // SS, self.size[1] // SS), Image.LANCZOS)


def mask_image(width=1600):
    c = Canvas(162.0, 96.5, 2 * AXIS - 162.0, 275.5, width)
    wings, spikes, visor, eyes = c.layer(), c.layer(), c.layer(), c.layer()
    for shape in (WING, mirror(WING)):
        c.polygon(wings, shape)
    for shape in (OUTER_SPIKE, mirror(OUTER_SPIKE), INNER_SPIKE, mirror(INNER_SPIKE)):
        c.polygon(spikes, shape)
    c.polygon(visor, VISOR)
    cx, cy, w, h, tilt = EYE
    c.polygon(eyes, ellipse(cx, cy, w, h, -tilt))
    c.polygon(eyes, ellipse(2 * AXIS - cx, cy, w, h, tilt))
    c.fill(wings, CRIMSON)
    c.fill(spikes, BLACK)
    c.fill(visor, BLACK)
    c.fill(ImageChops.multiply(eyes, visor), AMBER)
    return c.result()


def main():
    out = os.path.join(ROOT, "wiicompiled", "runtime", "assets", "brawl_online")
    os.makedirs(out, exist_ok=True)
    mask_image().save(os.path.join(out, "emissary_mask.png"), optimize=True)
    print("emissary_mask.png written")


if __name__ == "__main__":
    main()
