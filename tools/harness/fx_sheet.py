"""Contact sheets of effects.js renders: one row per effect, 0 / mid / max. python3 fx_sheet.py DIR OUT.png effect,effect,..."""
import sys
from PIL import Image, ImageDraw
d, out, names = sys.argv[1], sys.argv[2], sys.argv[3].split(',')
crop = sys.argv[4] if len(sys.argv) > 4 else None       # "x0,y0,x1,y1" in 720-wide coordinates
tw = 300 if not crop else 300
rows = []
for n in names:
    ims = []
    for i in range(3):
        im = Image.open(f'{d}/{n}_{i}.png').convert('RGB')
        if crop:
            k = im.width / 720; x0, y0, x1, y1 = [int(float(v) * k) for v in crop.split(',')]; im = im.crop((x0, y0, x1, y1))
        ims.append(im.resize((tw, int(tw * im.height / im.width)), Image.LANCZOS))
    h = ims[0].height
    row = Image.new('RGB', (tw * 3 + 8, h + 14), (40, 40, 40)); dr = ImageDraw.Draw(row)
    for i, im in enumerate(ims): row.paste(im, (i * (tw + 4), 14))
    dr.text((4, 1), n + '   (0 / mid / max)', fill=(255, 200, 80)); rows.append(row)
W = max(r.width for r in rows); H = sum(r.height for r in rows)
sheet = Image.new('RGB', (W, H)); y = 0
for r in rows: sheet.paste(r, (0, y)); y += r.height
sheet.save(out)
