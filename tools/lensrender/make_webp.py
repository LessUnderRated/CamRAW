import sys
from PIL import Image
def convert(src, dst, margin=0.02):
    im = Image.open(src).convert('RGBA')
    a = im.split()[3].point(lambda v: 255 if v > 8 else 0)
    x0, y0, x1, y1 = a.getbbox()
    side = max(x1 - x0, y1 - y0); side = int(side * (1 + 2 * margin))
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    sq = Image.new('RGBA', (side, side), (0, 0, 0, 0))
    sq.paste(im.crop((int(cx - side / 2), int(cy - side / 2), int(cx - side / 2) + side, int(cy - side / 2) + side)), (0, 0))
    sq.resize((384, 384), Image.LANCZOS).save(dst, 'WEBP', quality=88, method=6)
if __name__ == '__main__':
    convert(sys.argv[1], sys.argv[2])
