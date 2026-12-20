import numpy as np, glob, sys
from PIL import Image
A=__import__('os').path.join(__import__('os').path.dirname(__file__), '../../.cache/assets/luts/filmsim/')
def load(f): return np.asarray(Image.open(f).convert('RGB')).astype(np.float64)/255
def lut_apply(img, sid):
    L=np.asarray(Image.open(A+sid+'.png').convert('RGB')).astype(np.float64)/255   # 32 x 1024
    c=np.clip(img,0,1); b=c[...,2]*31; b0=np.floor(b).astype(int); b1=np.minimum(b0+1,31); fb=(b-b0)[...,None]
    def samp(bs):
        x=bs*32+c[...,0]*31; y=c[...,1]*31
        x0=np.floor(x).astype(int); y0=np.floor(y).astype(int); x1=np.minimum(x0+1,1023); y1=np.minimum(y0+1,31)
        # don't bleed across slices: clamp x1 within slice
        x1=np.minimum(x1, bs*32+31); fx=(x-x0)[...,None]; fy=(y-y0)[...,None]
        return (L[y0,x0]*(1-fx)+L[y0,x1]*fx)*(1-fy)+(L[y1,x0]*(1-fx)+L[y1,x1]*fx)*fy
    return samp(b0)*(1-fb)+samp(b1)*fb
def lab(rgb):
    l=np.where(rgb<=0.04045,rgb/12.92,((rgb+0.055)/1.055)**2.4)
    M=np.array([[0.4124,0.3576,0.1805],[0.2126,0.7152,0.0722],[0.0193,0.1192,0.9505]]); xyz=l@M.T/np.array([0.95047,1,1.08883])
    f=np.where(xyz>0.008856,np.cbrt(xyz),7.787*xyz+16/116)
    return np.stack([116*f[...,1]-16,500*(f[...,0]-f[...,1]),200*(f[...,1]-f[...,2])],-1)
def de(a,b): return np.sqrt(((lab(a)-lab(b))**2).sum(-1))
prov=load('Film-Sim-PROVIA-Standard-DSCF5061.jpg'); print('provia', prov.shape)
sims=[('velvia','Velvia-DSCF5062'),('astia','Astia-Soft-DSCF5063'),('chrome','Classic-Chrome-DSCF5064'),('neghi','Pro-Neg-H-DSCF5065'),
      ('negstd','Pro-Neg-Std-DSCF5066'),('eterna','ETERNA-DSCF5067'),('acros','ACROS-DSCF5068'),('classicneg','Classic-Negative-DSCF5078')]
rows=[]
for sid,f in sims:
    ref=load('Film-Sim-'+f+'.jpg')
    if ref.shape!=prov.shape: print('shape mismatch',sid,ref.shape); continue
    ours=lut_apply(prov,sid)
    # alignment check: provia vs ref luminance correlation
    base=de(prov,ref); our=de(ours,ref)
    rows.append((sid,base.mean(),our.mean(),np.percentile(our,90)))
    np.save('ours_'+sid+'.npy',ours.astype(np.float32))
print('%-11s %8s %8s %8s'%('sim','Provia','ours','ours p90'))
for r in rows: print('%-11s %8.2f %8.2f %8.2f'%r)
