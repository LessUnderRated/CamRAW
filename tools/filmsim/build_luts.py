"""Build 'phone JPEG -> Fujifilm film simulation' 3D LUTs for CamRaw.

Source LUTs: github.com/abpy/FujifilmCameraProfiles (CC BY-NC-SA 4.0), which map a linear-contrast
image to each film look. A phone JPEG is already tone-mapped, closest to Fuji's standard look (Provia),
so - like the repo's own 'Provia to Classic Neg' conversion LUTs - every sim is applied relative to Provia:
    rel(c) = sim(provia^-1(c)) + (c - provia(provia^-1(c)))   (residual for colours outside Provia's gamut)
Classic Neg / Nostalgic Neg / Bleach Bypass use the repo's Provia-conversion LUTs directly.
Acros is not in the repo: estimated (luma with a mild yellow-filter mix, Provia's neutral curve + extra mid contrast).
Output: assets/filmsim/<id>.png, 32^3 LUT as a 1024x32 strip (slice b along x), sRGB in/out.
usage: python build_luts.py <repo dir> <out dir>
"""
import sys, os, numpy as np
from PIL import Image

def load_cube(p):
    rows = [l.split() for l in open(p) if l[:1].isdigit() or l[:1] == '-' or (l[:1] == '0')]
    v = np.array([[float(x) for x in r] for r in rows if len(r) == 3], np.float64)
    n = round(len(v) ** (1 / 3)); return v.reshape(n, n, n, 3)  # [b][g][r]

def interp(L, x):                       # trilinear, x in [0,1]^3 (r,g,b) -> rgb
    n = L.shape[0]; p = np.clip(x, 0, 1) * (n - 1)
    i0 = np.clip(np.floor(p).astype(int), 0, n - 2); f = p - i0
    r, g, b = i0[..., 0], i0[..., 1], i0[..., 2]; fr, fg, fb = f[..., :1], f[..., 1:2], f[..., 2:]
    out = 0
    for db in (0, 1):
        for dg in (0, 1):
            for dr in (0, 1):
                w = (fr if dr else 1 - fr) * (fg if dg else 1 - fg) * (fb if db else 1 - fb)
                out = out + w * L[b + db, g + dg, r + dr]
    return out

def invert(L, c, iters=60):
    x = c.copy()
    for _ in range(iters):
        x = np.clip(x + 0.8 * (c - interp(L, x)), 0, 1)
    return x

N = 32
def grid():
    a = np.linspace(0, 1, N); b, g, r = np.meshgrid(a, a, a, indexing='ij')
    return np.stack([r, g, b], -1)       # [b][g][r] -> rgb

def save(lut, path):                    # lut [b][g][r][3]
    img = np.zeros((N, N * N, 3))
    for b in range(N): img[:, b * N:(b + 1) * N] = lut[b]
    Image.fromarray((np.clip(img, 0, 1) * 255 + 0.5).astype(np.uint8)).save(path)

repo, out = sys.argv[1], sys.argv[2]; os.makedirs(out, exist_ok=True)
cube = lambda n: load_cube(os.path.join(repo, 'cube lut', n + '_sRGB.cube'))
prov = cube('provia'); G = grid(); X = invert(prov, G); R = G - interp(prov, X)   # residual where Provia can't reach c
err = np.abs(interp(prov, X) - G).max(-1); print('provia inverse: mean err %.4f, 99%% %.4f' % (err.mean(), np.percentile(err, 99)))
for sid, name in [('provia', 'provia'), ('velvia', 'velvia'), ('astia', 'astia'), ('chrome', 'classic chrome'),
                  ('neghi', 'pro neg hi'), ('negstd', 'pro neg std'), ('eterna', 'eterna'), ('reala', 'reala ace')]:
    save(interp(cube(name), X) + R, os.path.join(out, sid + '.png'))   # residual carried so saturated colours survive
for sid, name in [('classicneg', 'Classic Neg'), ('nostalgic', 'Nostalgic Neg'), ('bleach', 'Bleach Bypass')]:
    save(interp(load_cube(os.path.join(repo, 'provia conversion luts', 'Provia to %s sRGB.cube' % name)), G), os.path.join(out, sid + '.png'))
# Acros (estimate): yellow-filter-ish luma of the scene, Provia's neutral tone curve, +10% mid contrast
lin = np.where(X <= 0.04045, X / 12.92, ((X + 0.055) / 1.055) ** 2.4)
y = lin @ np.array([0.30, 0.62, 0.08])
ys = np.where(y <= 0.0031308, y * 12.92, 1.055 * y ** (1 / 2.4) - 0.055)
t = interp(prov, np.repeat(ys[..., None], 3, -1)).mean(-1)
t = np.clip(0.5 + (t - 0.5) * 1.1, 0, 1)
save(np.repeat(t[..., None], 3, -1), os.path.join(out, 'acros.png'))
print('ok')
