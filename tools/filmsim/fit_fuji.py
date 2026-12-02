"""Refine CamRaw's film-sim LUTs against real Fujifilm in-camera JPEGs (same scene, Provia vs simulation).

Model: out = LUT_sim(x) + R(x), R a smooth residual on a coarse 7^3 grid over the input colour x, solved by
regularised least squares (Laplacian smoothness + pull toward 0 where there is no data). Each scene is weighted
equally. Validation: leave-one-scene-out (the scored scene is never used to fit). Writes refined LUT strips.
Result (Dec 2026, 9 scenes / 4 Fuji bodies: Fujifilm lamp set, Imaging Resource X-T3 still life + outdoor pairs):
current LUTs are already at mean dE 1.4-2.2 vs the real JPEGs, and neither this residual grid nor a 3x4 colour
matrix lowers the held-out error - the remainder is scene/JPEG specific, so the LUTs were left unchanged.
Reference images are not committed (copyright); see the URLs in the commit message / P below.
usage: python fit_fuji.py <ref dir> <lut dir in> <lut dir out>
"""
import sys, os, numpy as np
from PIL import Image

REF, LIN, LOUT = sys.argv[1], sys.argv[2], sys.argv[3]
IR = 'ir/ACT44fid17d9202f'
P = {  # scene -> {sim: file}; 'provia' is the input
 'lamp':   dict(provia='Film-Sim-PROVIA-Standard-DSCF5061.jpg', velvia='Film-Sim-Velvia-DSCF5062.jpg', astia='Film-Sim-Astia-Soft-DSCF5063.jpg',
                chrome='Film-Sim-Classic-Chrome-DSCF5064.jpg', neghi='Film-Sim-Pro-Neg-H-DSCF5065.jpg', negstd='Film-Sim-Pro-Neg-Std-DSCF5066.jpg',
                eterna='Film-Sim-ETERNA-DSCF5067.jpg', classicneg='Film-Sim-Classic-Negative-DSCF5078.jpg'),
 'still':  dict(provia=IR + 'xt3hsli00160nr5d_cam_provia_635.jpg', velvia=IR + 'zz_xt3hsli00160nr5d_cam_velvia_635.jpg',
                astia=IR + 'zz_xt3hsli00160nr5d_cam_astia_635.jpg', chrome=IR + 'zz_xt3hsli00160nr5d_cam_classicchrome_635.jpg',
                negstd=IR + 'zz_xt3hsli00160nr5d_cam_pronegstd_635.jpg', neghi=IR + 'zz_xt3hsli00160nr5d_cam_proneghi_635.jpg',
                eterna=IR + 'zz_xt3hsli00160nr5d_cam_eterna_635.jpg'),
 'wb3262': dict(provia=IR + 'yy-xt3_wb-dscf3262_camprovia_310.jpg', velvia=IR + 'yy-xt3_wb-dscf3262_camvelvia_310.jpg'),
 'dsf4066': dict(provia=IR + 'yy-gfx50s_fuji110f2gf_dsf4066_camprovia_310-1.jpg', velvia=IR + 'yy-gfx50s_fuji110f2gf_dsf4066_camvelvia_310.jpg',
                 chrome=IR + 'yy-gfx50s_fuji110f2gf_dsf4066_camclassicchrome_310.jpg'),
 'dsf1243': dict(provia=IR + 'yy-gfx50s_gf32-64-dsf1243_camprovia_310.jpg', astia=IR + 'yy-gfx50s_gf32-64-dsf1243_camastia_310.jpg',
                 negstd=IR + 'yy-gfx50s_gf32-64-dsf1243_campronegstd_310.jpg', neghi=IR + 'yy-gfx50s_gf32-64-dsf1243_camproneghi_310.jpg'),
 'eh2333': dict(provia=IR + 'yy-xt3_eh-dscf2333_camprovia_310.jpg', chrome=IR + 'yy-xt3_eh-dscf2333_camclassicchrome_310.jpg'),
 'dscf0013': dict(provia=IR + 'yy-gfx50s_gfx-a7riii-compare-dscf0013_camprovia_310.jpg', negstd=IR + 'yy-gfx50s_gfx-a7riii-compare-dscf0013_campronegstd_310.jpg',
                  neghi=IR + 'yy-gfx50s_gfx-a7riii-compare-dscf0013_camproneghi_310.jpg'),
 'xt4_0971': dict(provia=IR + 'yy-xt4_wb-dscf0971-provia_310.jpg', classicneg=IR + 'yy-xt4_wb-dscf0971-classicnegative_310.jpg'),
 'xt4_0895': dict(provia=IR + 'yy-xt4_wb-dscf0895-provia_310.jpg', classicneg=IR + 'yy-xt4_wb-dscf0895-classicnegative_310.jpg'),
}
SIMS = ['velvia', 'astia', 'chrome', 'negstd', 'neghi', 'eterna', 'classicneg']
G = 7

def load(f, maxw=320):
    im = Image.open(os.path.join(REF, f)).convert('RGB')
    if im.width > maxw: im = im.resize((maxw, round(im.height * maxw / im.width)), Image.BOX)
    return np.asarray(im).astype(np.float64) / 255

def blur(a):  # 3x3 box: forgives JPEG blocks and 1px misregistration
    p = np.pad(a, ((1, 1), (1, 1), (0, 0)), mode='edge')
    return sum(p[1 + dy:p.shape[0] - 1 + dy, 1 + dx:p.shape[1] - 1 + dx] for dy in (-1, 0, 1) for dx in (-1, 0, 1)) / 9

def lutimg(sid):
    return np.asarray(Image.open(os.path.join(LIN, sid + '.png')).convert('RGB')).astype(np.float64) / 255

def apply(L, c):
    c = np.clip(c, 0, 1); b = c[..., 2] * 31; b0 = np.floor(b).astype(int); b1 = np.minimum(b0 + 1, 31); fb = (b - b0)[..., None]
    def s(bs):
        x = c[..., 0] * 31; y = c[..., 1] * 31; x0 = np.floor(x).astype(int); y0 = np.floor(y).astype(int)
        x1 = np.minimum(x0 + 1, 31); y1 = np.minimum(y0 + 1, 31); fx = (x - x0)[..., None]; fy = (y - y0)[..., None]
        X0 = bs * 32 + x0; X1 = bs * 32 + x1
        return (L[y0, X0] * (1 - fx) + L[y0, X1] * fx) * (1 - fy) + (L[y1, X0] * (1 - fx) + L[y1, X1] * fx) * fy
    return s(b0) * (1 - fb) + s(b1) * fb

def lab(rgb):
    l = np.where(rgb <= 0.04045, rgb / 12.92, ((np.clip(rgb, 0, 1) + 0.055) / 1.055) ** 2.4)
    M = np.array([[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]])
    xyz = l @ M.T / np.array([0.95047, 1, 1.08883]); f = np.where(xyz > 0.008856, np.cbrt(xyz), 7.787 * xyz + 16 / 116)
    return np.stack([116 * f[..., 1] - 16, 500 * (f[..., 0] - f[..., 1]), 200 * (f[..., 1] - f[..., 2])], -1)

def de(a, b): return np.sqrt(((lab(a) - lab(b)) ** 2).sum(-1)).mean()

def weights(x):  # trilinear weights of colours x (N,3) onto the G^3 grid -> (N,8) idx, (N,8) w
    p = np.clip(x, 0, 1) * (G - 1); i0 = np.minimum(np.floor(p).astype(int), G - 2); f = p - i0
    idx = []; w = []
    for dz in (0, 1):
        for dy in (0, 1):
            for dx in (0, 1):
                idx.append(((i0[:, 2] + dz) * G + i0[:, 1] + dy) * G + i0[:, 0] + dx)
                w.append((f[:, 0] if dx else 1 - f[:, 0]) * (f[:, 1] if dy else 1 - f[:, 1]) * (f[:, 2] if dz else 1 - f[:, 2]))
    return np.stack(idx, 1), np.stack(w, 1)

LAP = None
def laplacian():
    n = G ** 3; Lm = np.zeros((n, n))
    for z in range(G):
        for y in range(G):
            for x in range(G):
                k = (z * G + y) * G + x
                for d in ((1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1)):
                    xx, yy, zz = x + d[0], y + d[1], z + d[2]
                    if 0 <= xx < G and 0 <= yy < G and 0 <= zz < G: Lm[k, k] += 1; Lm[k, (zz * G + yy) * G + xx] -= 1
    return Lm

def fit(pairs, lam_s=0.6, lam_0=0.02):
    """pairs: list of (x input (N,3), r residual target (N,3)) per scene -> R (G^3,3)"""
    n = G ** 3; A = np.zeros((n, n)); B = np.zeros((n, 3))
    for x, r in pairs:
        idx, w = weights(x); sw = 1.0 / len(x)
        for a in range(8):
            for b in range(8):
                np.add.at(A, (idx[:, a], idx[:, b]), sw * w[:, a] * w[:, b])
            np.add.at(B, idx[:, a], sw * w[:, a:a + 1] * r)
    Lm = laplacian()
    A += lam_s * (Lm.T @ Lm) * 1e-3 * len(pairs) + lam_0 * 1e-3 * len(pairs) * np.eye(n)
    return np.linalg.solve(A, B)

def corr(R, c):
    idx, w = weights(c.reshape(-1, 3)); return (R[idx] * w[..., None]).sum(1).reshape(c.shape)

os.makedirs(LOUT, exist_ok=True)
data = {}
for sc, files in P.items():
    pv = load(files['provia'])
    for sid in SIMS:
        if sid in files:
            ref = load(files[sid])
            if ref.shape != pv.shape: print('skip size', sc, sid); continue
            data.setdefault(sid, []).append((sc, blur(pv), blur(ref)))

print('%-11s %-9s %8s %8s %8s' % ('sim', 'scene', 'provia', 'lut', 'refined(held-out)'))
summary = []
for sid in SIMS:
    L = lutimg(sid); rows = data.get(sid, [])
    outs = [(sc, x, y, apply(L, x)) for sc, x, y in rows]
    b_lut = []; b_ref = []
    for k, (sc, x, y, o) in enumerate(outs):
        others = [(xx.reshape(-1, 3), (yy - oo).reshape(-1, 3)) for j, (s2, xx, yy, oo) in enumerate(outs) if j != k]
        if others:
            R = fit(others); o2 = np.clip(o + corr(R, x), 0, 1); e2 = de(o2, y)
        else: e2 = float('nan')
        e1 = de(o, y); b_lut.append(e1); b_ref.append(e2)
        print('%-11s %-9s %8.2f %8.2f %8.2f' % (sid, sc, de(x, y), e1, e2))
    # final fit on all scenes, baked into the LUT only if held-out error improved on average
    Rall = fit([(x.reshape(-1, 3), (y - o).reshape(-1, 3)) for sc, x, y, o in outs])
    a = np.linspace(0, 1, 32); bb, gg, rr = np.meshgrid(a, a, a, indexing='ij'); grid = np.stack([rr, gg, bb], -1)   # [b][g][r]
    base = apply(L, grid.reshape(-1, 1, 3)).reshape(32, 32, 32, 3)
    newL = np.clip(base + corr(Rall, grid), 0, 1)
    gain = np.nanmean(b_lut) - np.nanmean(b_ref)
    use = len(outs) >= 2 and gain > 0.05
    img = np.zeros((32, 1024, 3))
    src = newL if use else base
    for b in range(32): img[:, b * 32:(b + 1) * 32] = src[b]
    Image.fromarray((img * 255 + 0.5).astype(np.uint8)).save(os.path.join(LOUT, sid + '.png'))
    summary.append((sid, np.mean(b_lut), np.nanmean(b_ref), 'refined' if use else 'kept'))
print()
for s in summary: print('%-11s lut %.2f -> held-out refined %.2f  [%s]' % s)
