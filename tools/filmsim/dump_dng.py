import sys, io, struct, numpy as np, rawpy
from PIL import Image
"""Dump a Bayer DNG for RawDevelopTest.realDng: python dump_dng.py <dng> <out prefix> (writes <prefix>.bin)."""
f, out = sys.argv[1], sys.argv[2]
r = rawpy.imread(f)
raw = r.raw_image_visible.astype(np.uint16); h, w = raw.shape
pat = r.raw_pattern; desc = r.color_desc.decode()   # e.g. RGBG
cols = [desc[pat[0,0]], desc[pat[0,1]], desc[pat[1,0]], desc[pat[1,1]]]
s = ''.join(c if c != 'G' else 'G' for c in cols); cfa = {'RGGB':0,'GRBG':1,'GBRG':2,'BGGR':3}[s]
blk = [float(r.black_level_per_channel[pat[i//2, i%2]]) for i in range(4)]
wb = np.array(r.camera_whitebalance[:3]); wb = wb / wb[1]
ccm = r.color_matrix[:, :3]
print(f, w, h, s, blk, r.white_level, wb.round(3), ccm.round(3).tolist())
# embedded camera JPEG -> target median luma
try:
    t = r.extract_thumb(); im = Image.open(io.BytesIO(t.data)).convert('RGB'); im.thumbnail((800, 800))
    a = np.asarray(im, float) / 255; med = float(np.median(a @ [0.2126, 0.7152, 0.0722])); im.save(out + '_cam.jpg')
except Exception: med = 0.42
print('target median', round(med, 3))
with open(out + '.bin', 'wb') as o:
    o.write(struct.pack('<3i', w, h, cfa)); o.write(struct.pack('<4f', *blk)); o.write(struct.pack('<f', r.white_level))
    o.write(struct.pack('<4f', wb[0], 1, 1, wb[2])); o.write(struct.pack('<9f', *ccm.ravel())); o.write(struct.pack('<f', med))
    o.write(raw.astype('<u2').tobytes())
