# CameraTesy

Personal project: lens emulation (Zeiss Planar / Leica Summilux-style rendering) on a Galaxy S26
using RAW capture + Apple **Depth Pro 2** metric depth.

## Stage 1 — feasibility probe (this app)

`app/` is a one-screen Android app that answers "is this possible on my phone?" and produces a
single copyable log:

1. **Device** – SoC (Snapdragon vs Exynos), RAM, GPU/Vulkan, thermal state.
2. **Camera inventory** – every Camera2 ID (listed, hidden, physical sub-cameras): focal length,
   35mm-equivalent, sensor size, RAW formats/sizes, focus calibration, intrinsics, distortion.
3. **RAW capture** – actually captures a RAW frame from every camera/lens a third-party app can
   reach and saves a DNG to `Pictures/CameraTesy`.
4. **Depth input** – one JPEG from the main camera.
5. **Depth Pro 2 S benchmark** (480×640) on ONNX Runtime CPU, QNN NPU (HTP, fp16), QNN GPU,
   NNAPI and LiteRT CPU/GPU, checked numerically against the PyTorch reference, plus metric
   distance at the image centre and a colourised depth map.

If a native backend crashes the app, the partial log is restored on next launch and that backend
is skipped (long-press RUN to clear).

## Building

Model files are not in git (size + Apple research license). Regenerate them:

```bash
git clone https://github.com/apple-aiml-research/ml-depth-pro-2
python -m venv venv && venv/bin/pip install torch torchvision "timm>=1.0.27,<1.1" onnx onnxsim onnxruntime huggingface-hub click pillow numpy
tools/make_assets.sh venv/bin/python ml-depth-pro-2
./gradlew assembleRelease   # -> app/build/outputs/apk/release/app-release.apk
```

Depth Pro 2 weights: Apple Machine Learning Research Model license (research / non-commercial).
