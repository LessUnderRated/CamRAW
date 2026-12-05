"""Thin-line crops and error: truth vs developed single RAW / old merge / new merge (before = earlier develop, optional).
python3 tools/harness/lines_compare.py OUTDIR [BEFOREDIR]"""
import sys, numpy as np
from PIL import Image, ImageDraw
D = 'app/build/mergeharness/'; w, h = 1024, 768
out = sys.argv[1]; before = sys.argv[2] if len(sys.argv) > 2 else None
truth = np.fromfile(D + 'truth.f32', '<f4').reshape(h, w, 3)
enc = lambda l: np.where(l <= 0.0031308, l * 12.92, 1.055 * np.clip(l, 0, 1) ** (1 / 2.4) - 0.055)
tr = (np.clip(enc(np.clip(truth * 2 ** 0.4, 0, 1)), 0, 1) * 255 + 0.5).astype(np.uint8)
load = lambda d, n: np.fromfile(f'{d}/dev_{n}.rgb', np.uint8).reshape(h, w, 3)
m = np.zeros((h, w), bool); m[490:730, 70:620] = True
def stats(img):
    e = img.astype(float) - tr.astype(float)
    rmse = np.sqrt((e ** 2)[m].mean())
    # false colour: chroma of the error (spread between channels), where the truth is grey-ish lines
    chroma = np.abs(e - e.mean(2, keepdims=True)).sum(2)[m].mean()
    return rmse, chroma
for n in ['single', 'old', 'new']:
    a = stats(load(D, n)); s = f'{n:7s} RMSE {a[0]:5.2f}  false colour {a[1]:5.2f}'
    if before: b = stats(load(before, n)); s += f'   (before: RMSE {b[0]:5.2f}  false colour {b[1]:5.2f})'
    print(s)
for (x0, y0, cw, ch, tag) in [(70, 560, 150, 80, 'a'), (260, 560, 150, 80, 'b'), (450, 560, 150, 80, 'c')]:
    rows, names = [tr[y0:y0 + ch, x0:x0 + cw]], ['truth']
    for n in ['single', 'new']:
        if before: rows.append(load(before, n)[y0:y0 + ch, x0:x0 + cw]); names.append(n + ' before')
        rows.append(load(D, n)[y0:y0 + ch, x0:x0 + cw]); names.append(n + (' after' if before else ''))
    im = Image.fromarray(np.concatenate([np.kron(r, np.ones((3, 3, 1), np.uint8)) for r in rows], 0))
    d = ImageDraw.Draw(im)
    for i, nm in enumerate(names): d.text((6, i * ch * 3 + 4), nm, fill=(255, 60, 60))
    im.save(f'{out}/lines_{tag}.png')
