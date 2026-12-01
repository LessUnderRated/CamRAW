"""Export Depth Pro 2 (single-frame, window=1) to ONNX and TFLite for Android.

Usage: python export_dp2.py <dp2src_dir> <out_dir> [preset] [HxW ...]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import numpy as np
import torch

src = Path(sys.argv[1]).resolve()
out = Path(sys.argv[2]).resolve()
preset = sys.argv[3] if len(sys.argv) > 3 else "depthpro2-s"
sizes = [tuple(int(v) for v in s.split("x")) for s in (sys.argv[4:] or ["480x640"])]
sys.path.insert(0, str(src))  # for the `demo.export` package

# The demo's export module imports coremltools (Apple-only); stub the few names it touches.
import types  # noqa: E402

_ct = types.ModuleType("coremltools")
_ct.target = types.SimpleNamespace(iOS18="iOS18")
for _name in ("coremltools.converters", "coremltools.converters.mil",
              "coremltools.converters.mil.frontend", "coremltools.converters.mil.frontend.torch"):
    sys.modules[_name] = types.ModuleType(_name)
sys.modules["coremltools.converters.mil.frontend.torch"].register_torch_op = (
    lambda *a, **k: (lambda f: f))
sys.modules["coremltools"] = _ct

from demo.export.__main__ import cover_crop, load_model, panning_frames  # noqa: E402
from demo.export.fp16 import FP16_TARGET_PEAK, fit_attention_fp16, fit_fp16  # noqa: E402
from demo.export.stream import CausalStep  # noqa: E402

out.mkdir(parents=True, exist_ok=True)
example = src / "assets" / "example.jpg"

for height, width in sizes:
    name = f"{preset}_{height}x{width}"
    model = load_model(preset)
    frames = panning_frames(2, height, width)
    # Rescale residual stream / attention logits so the graph is float16-safe (GPU/NPU).
    residual_divisor = fit_fp16(model, frames, FP16_TARGET_PEAK)
    logit_divisors = fit_attention_fp16(model, frames, 1, FP16_TARGET_PEAK)
    step = CausalStep(model, 1, height, width, logit_divisors).eval()
    frame = cover_crop(example, height, width)[None].contiguous()

    with torch.no_grad():
        t = time.time()
        ref = step(frame)
        print(f"[{name}] torch fp32 CPU forward: {time.time() - t:.2f}s, out {tuple(ref.shape)}")
    np.save(out / f"{name}_ref_input.npy", frame.numpy())
    np.save(out / f"{name}_ref_output.npy", ref.numpy())

    # ---- ONNX ----
    onnx_path = out / f"{name}.onnx"
    with torch.no_grad():
        torch.onnx.export(
            step, (frame,), str(onnx_path), input_names=["frame"],
            output_names=["inverse_depth"], opset_version=17, dynamo=False,
        )
    import onnx
    from onnxsim import simplify
    # Static shapes: fold the ~90 Shape/Gather/Cast nodes torch emits for padding/reshapes.
    # Without this QNN can't place those on the NPU and splits the graph into dozens of pieces.
    m, ok = simplify(onnx.load(str(onnx_path)))
    assert ok, "onnxsim check failed"
    onnx.checker.check_model(m)
    onnx.save(m, str(onnx_path))
    print(f"[{name}] simplified graph: {len(m.graph.node)} nodes")
    import onnxruntime as ort
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    t = time.time()
    got = sess.run(None, {"frame": frame.numpy()})[0]
    err = float(np.abs(got - ref.numpy()).max() / (np.abs(ref.numpy()).max() + 1e-9))
    print(f"[{name}] ONNX ok: {onnx_path.stat().st_size / 2**20:.1f} MiB, "
          f"ORT CPU {time.time() - t:.2f}s, rel max err {err:.2e}")

    meta = {
        "preset": preset, "height": height, "width": width,
        "input": "frame float32 (1,3,H,W) RGB in [0,1]",
        "output": "inverse_depth float32 (1,H,W); meters = f_px / (W * inverse_depth)",
        "fp16_residual_divisor": residual_divisor,
        "fp16_logit_divisors": {str(k): v for k, v in logit_divisors.items()},
        "license": "Apple Machine Learning Research Model license (research/personal use)",
    }
    (out / f"{name}.json").write_text(json.dumps(meta, indent=2))
    print(json.dumps(meta))
