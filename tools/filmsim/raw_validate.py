"""Validate the RAW path (linear develop -> absolute abpy LUT) against Fujifilm's own camera rendering.

Fuji RAF files embed the camera's full-size JPEG, rendered with the film simulation set at capture time.
We develop the RAF linearly (LibRaw via rawpy: camera WB, camera -> linear sRGB matrix, no tone curve, no auto-bright),
apply the absolute Provia cube, and measure CIE76 dE on the ColorChecker Classic in the frame.
Samples: raw.pixls.us/data/Fujifilm/X-T4/DSCF0266.RAF and DSCF0267.RAF (Provia, all tone settings 0).
Result (Dec 2026): best exposure +0.15 EV, median-luma-matched exposure +0.20 EV;
  chart mean dE 3.5 / 3.7 (greys 1-2), vs 10.7 for the same develop without the LUT.
  Outliers: saturated blue / red (LibRaw's colour matrix vs Adobe's profile; the Display P3 cube doesn't change it).
usage: python raw_validate.py <abpy repo> <RAF> [chart x0 y0 in the 4416x2944 embedded JPEG]
"""
import sys, io, numpy as np, rawpy
from PIL import Image
sys.path.insert(0, __file__.rsplit('/', 1)[0])
src = open(__file__.rsplit('/', 1)[0] + '/build_luts.py').read().split("repo, out = sys.argv")[0]
argv = sys.argv; sys.argv = ['x']; exec(src); sys.argv = argv
repo, raf = sys.argv[1], sys.argv[2]
X0, Y0 = (int(sys.argv[3]), int(sys.argv[4])) if len(sys.argv) > 4 else (2075, 765)
cols, rows = [172, 364, 555, 745], [243, 435, 625, 815, 1003, 1188]
P = load_cube(repo + '/cube lut/provia_sRGB.cube')
enc = lambda l: np.where(l <= 0.0031308, l * 12.92, 1.055 * np.clip(l, 0, 1) ** (1 / 2.4) - 0.055)
dec = lambda c: np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
def lab(c):
    x = dec(c) @ np.array([[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]]).T / [0.9505, 1, 1.089]
    f = np.where(x > 0.008856, np.cbrt(x), 7.787 * x + 16 / 116)
    return np.stack([116 * f[..., 1] - 16, 500 * (f[..., 0] - f[..., 1]), 200 * (f[..., 1] - f[..., 2])], -1)
def patches(img, ox, oy):
    return np.array([img[Y0 + oy + r - 30:Y0 + oy + r + 30, X0 + ox + c - 30:X0 + ox + c + 30].reshape(-1, 3).mean(0) for r in rows for c in cols])
r = rawpy.imread(raf)
cam = np.asarray(Image.open(io.BytesIO(r.extract_thumb().data)).convert('RGB'), float) / 255
lin = r.postprocess(gamma=(1, 1), no_auto_bright=True, use_camera_wb=True, output_color=rawpy.ColorSpace.sRGB, output_bps=16, half_size=True).astype(np.float32) / 65535
lin = np.stack([np.asarray(Image.fromarray(lin[..., i]).resize((cam.shape[1], cam.shape[0]), Image.BILINEAR)) for i in range(3)], -1)
pc = patches(cam, 0, 0); y = lambda a: a @ [0.2126, 0.7152, 0.0722]
best = max(((np.corrcoef(y(enc(patches(lin, ox, oy))), y(pc))[0, 1], ox, oy) for ox in range(-80, 81, 4) for oy in range(-80, 81, 4)))
pl = patches(lin, best[1], best[2])
for ev in [0, 0.1, 0.15, 0.2, 0.3]:
    d = np.linalg.norm(lab(interp(P, enc(pl * 2 ** ev))) - lab(pc), axis=-1)
    print('EV %+.2f  chart dE mean %.2f  max %.2f' % (ev, d.mean(), d.max()))
print('no LUT (+0.8 EV) mean %.2f' % np.linalg.norm(lab(enc(pl * 2 ** 0.8)) - lab(pc), axis=-1).mean())
