import sys, types, numpy as np, torch
src = sys.argv[1]; sys.path.insert(0, src)
_ct = types.ModuleType("coremltools"); _ct.target = types.SimpleNamespace(iOS18="iOS18")
for n in ("coremltools.converters","coremltools.converters.mil","coremltools.converters.mil.frontend","coremltools.converters.mil.frontend.torch"):
    sys.modules[n] = types.ModuleType(n)
sys.modules["coremltools.converters.mil.frontend.torch"].register_torch_op = lambda *a, **k: (lambda f: f)
sys.modules["coremltools"] = _ct
from demo.export.__main__ import load_model, panning_frames
from demo.export.fp16 import FP16_TARGET_PEAK, fit_attention_fp16, fit_fp16
from demo.export.stream import CausalStep
x = torch.from_numpy(np.load(sys.argv[2])); ref = np.load(sys.argv[3])
for fitted in (False, True):
    m = load_model("depthpro2-s"); div = {}
    if fitted:
        f = panning_frames(2, 480, 640); fit_fp16(m, f, FP16_TARGET_PEAK); div = fit_attention_fp16(m, f, 1, FP16_TARGET_PEAK)
    step = CausalStep(m, 1, 480, 640, div).eval().half()
    with torch.no_grad(): y = step(x.half()).float().numpy()
    print(f"fp16 {'with' if fitted else 'WITHOUT'} Apple fp16 fit: finite={np.isfinite(y).all()}, mean rel err {100*np.nansum(np.abs(y-ref))/np.abs(ref).sum():.3f}%")
