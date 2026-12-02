"""Build 'phone JPEG -> Fujifilm film simulation' 3D LUTs for CamRaw.

Source LUTs: github.com/abpy/FujifilmCameraProfiles (CC BY-NC-SA 4.0), which map a linear-contrast
image to each film look. A phone JPEG is already tone-mapped, closest to Fuji's standard look (Provia),
so - like the repo's own 'Provia to Classic Neg' conversion LUTs - every sim is applied relative to Provia:
    rel(c) = sim(provia^-1(c)) + (c - provia(provia^-1(c)))   (residual for colours outside Provia's gamut)
Classic Neg / Nostalgic Neg / Bleach Bypass use the repo's Provia-conversion LUTs directly.
Acros is not in the repo: fitted to Fujifilm's own Provia vs Acros sample JPEGs (see below).
Output: assets/filmsim/<id>.png (relative, for phone JPEGs) and assets/filmsim/abs/<id>.png (absolute, for the
linear RAW develop), 32^3 LUT as a 1024x32 strip (slice b along x), sRGB in/out.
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
# Acros: fitted to Fujifilm's own same-scene PROVIA (DSCF5061) vs ACROS (DSCF5068) JPEGs (fujifilm-x.com,
# "Get to Grips with Film Simulation Modes"): luma weights + a 64-point tone curve (mean abs error 2.3/255 on that pair)
ACROS_W = np.array([np.float64(0.2), np.float64(0.68), np.float64(0.12)])
ACROS_CURVE = np.array([0.0157, 0.0235, 0.0353, 0.051, 0.0667, 0.0745, 0.0902, 0.102, 0.1176, 0.1294, 0.1451, 0.1608, 0.1765, 0.1922, 0.2157, 0.2314, 0.2471, 0.2667, 0.2863, 0.302, 0.3176, 0.3373, 0.3529, 0.3686, 0.3843, 0.4, 0.4157, 0.4275, 0.4353, 0.451, 0.4706, 0.4863, 0.502, 0.5176, 0.5333, 0.5529, 0.5686, 0.5882, 0.6039, 0.6235, 0.6392, 0.6549, 0.6706, 0.6902, 0.7059, 0.7255, 0.7412, 0.7608, 0.7804, 0.8, 0.8196, 0.8392, 0.8549, 0.8706, 0.8863, 0.902, 0.9176, 0.9333, 0.9451, 0.9608, 0.9765, 0.9882, 1.0, 1.0])
lin = np.where(G <= 0.04045, G / 12.92, ((G + 0.055) / 1.055) ** 2.4)   # applied to the phone (Provia-like) image directly
y = lin @ ACROS_W
ys = np.where(y <= 0.0031308, y * 12.92, 1.055 * np.clip(y, 0, 1) ** (1 / 2.4) - 0.055)
t = np.interp(ys * 63, np.arange(64), ACROS_CURVE)
save(np.repeat(t[..., None], 3, -1), os.path.join(out, 'acros.png'))

# Absolute LUTs for the RAW path (CamRaw develops RAW_SENSOR to a linear-contrast sRGB image = abpy's intended input):
# the repo's cubes as-is; Classic Neg / Nostalgic Neg / Bleach = conversion LUT after Provia; Acros = fitted curve after Provia.
ab = os.path.join(out, 'abs'); os.makedirs(ab, exist_ok=True)
for sid, name in [('provia', 'provia'), ('velvia', 'velvia'), ('astia', 'astia'), ('chrome', 'classic chrome'),
                  ('neghi', 'pro neg hi'), ('negstd', 'pro neg std'), ('eterna', 'eterna'), ('reala', 'reala ace')]:
    save(cube(name), os.path.join(ab, sid + '.png'))
PG = np.clip(prov, 0, 1)
for sid, name in [('classicneg', 'Classic Neg'), ('nostalgic', 'Nostalgic Neg'), ('bleach', 'Bleach Bypass')]:
    save(interp(load_cube(os.path.join(repo, 'provia conversion luts', 'Provia to %s sRGB.cube' % name)), PG), os.path.join(ab, sid + '.png'))
pl = np.where(PG <= 0.04045, PG / 12.92, ((PG + 0.055) / 1.055) ** 2.4) @ ACROS_W
pls = np.where(pl <= 0.0031308, pl * 12.92, 1.055 * np.clip(pl, 0, 1) ** (1 / 2.4) - 0.055)
save(np.repeat(np.interp(pls * 63, np.arange(64), ACROS_CURVE)[..., None], 3, -1), os.path.join(ab, 'acros.png'))
print('ok')
