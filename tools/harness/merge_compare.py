"""Scores the GPU merge (new.f32) against ground truth, the old CPU merge (old.f32) and the reference frame alone.
python3 tools/harness/merge_compare.py [outdir]"""
import json, sys, numpy as np
from PIL import Image
D = 'app/build/mergeharness/'
M = json.load(open(D + 'meta.json')); w, h, n = M['w'], M['h'], M['n']
pat = np.array(M['pat']).reshape(2, 2)
truth = np.fromfile(D + 'truth.f32', '<f4').reshape(h, w, 3)
new = np.fromfile(D + 'new.f32', '<f4').reshape(h, w, 4)
old = np.fromfile(D + 'old.f32', '<f4').reshape(h, w)
fr = np.fromfile(D + 'frames.u16', '<u2').reshape(n, h, w).astype(np.float32)
ref = (fr[M['ref']] - 256) / (M['white'] - 256)
ch = np.tile(pat, (h // 2, w // 2))                      # colour of each site
site = lambda rgb: np.take_along_axis(rgb, ch[..., None], 2)[..., 0]
def bilinear(bayer):                                    # plain bilinear demosaic, for the Bayer outputs
    out = np.zeros((h, w, 3), np.float32)
    for c in range(3):
        m = (ch == c).astype(np.float32); v = bayer * m
        k = np.array([[.25, .5, .25], [.5, 1, .5], [.25, .5, .25]], np.float32)
        pad = lambda a: np.pad(a, 1, mode='reflect')
        num = sum(k[j, i] * pad(v)[j:j + h, i:i + w] for j in range(3) for i in range(3))
        den = sum(k[j, i] * pad(m)[j:j + h, i:i + w] for j in range(3) for i in range(3))
        out[..., c] = num / den
    return out
yy, xx = np.mgrid[0:h, 0:w]
mx, my, mr, vx, vy = M['mover']
moving = np.zeros((h, w), bool)
for k in range(n): moving |= (xx - mx - vx * k) ** 2 + (yy - my - vy * k) ** 2 < (mr + 6) ** 2
static = ~moving; b = 24; static[:b] = static[-b:] = False; static[:, :b] = static[:, -b:] = False
def psnr(a, t, m): e = ((a - t) ** 2)[m].mean(); return 10 * np.log10(1 / e)
def detail(a, t, m):                                    # high-pass energy kept, relative to truth (1 = all detail, <1 blurred)
    hp = lambda x: x - 0.25 * (np.roll(x, 1, 0) + np.roll(x, -1, 0) + np.roll(x, 1, 1) + np.roll(x, -1, 1))
    g = lambda x: x[..., 1] if x.ndim == 3 else x
    ht, ha = hp(g(t)), hp(g(a)); return float((ha * ht)[m].sum() / (ht * ht)[m].sum())
tg = site(truth)
print(f'{"":28s} {"static PSNR":>11s} {"moving PSNR":>11s} {"detail":>7s}')
for name, a in [('reference frame alone', ref), ('old CPU merge', old), ('new GPU merge', site(new[..., :3]))]:
    print(f'{name + " (Bayer sites)":28s} {psnr(a, tg, static):11.2f} {psnr(a, tg, moving):11.2f} {detail(a, tg, static):7.3f}')
for name, a in [('reference + bilinear', bilinear(ref)), ('old merge + bilinear', bilinear(old)), ('new GPU merge (RGB)', new[..., :3])]:
    print(f'{name + " (RGB)":28s} {psnr(a, truth, static):11.2f} {psnr(a, truth, moving):11.2f} {detail(a, truth, static):7.3f}')
print('frames used per pixel: mean %.2f, moving area %.2f' % (new[..., 3][static].mean(), new[..., 3][moving].mean()))
if len(sys.argv) > 1:
    out = sys.argv[1]
    enc = lambda x: (np.clip(x * 1.6, 0, 1) ** (1 / 2.2) * 255).astype(np.uint8)
    for (x0, y0, s, tag) in [(560, 330, 260, 'mover'), (100, 100, 200, 'texture')]:
        tiles = [truth, bilinear(ref), bilinear(old), new[..., :3]]
        row = np.concatenate([enc(t[y0:y0 + s, x0:x0 + s]) for t in tiles], 1)
        Image.fromarray(row).resize((row.shape[1] * 2, row.shape[0] * 2), Image.NEAREST).save(f'{out}/merge_{tag}.png')
    print('crops: truth | reference alone | old merge | new merge')
