# CamRaw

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

```bash
./gradlew assembleRelease   # -> app/build/outputs/apk/release/app-release.apk
```

Needs git, bash and Python 3 (with `venv`) besides the Android SDK. Two sets of assets are not in this repo
because of their licences; the build fetches and makes them itself, before compiling, into `.cache/`
(git-ignored, kept across `clean`):

| Asset | Made from | Licence | Script |
|---|---|---|---|
| Film-simulation LUTs (`filmsim/`) | [abpy/FujifilmCameraProfiles](https://github.com/abpy/FujifilmCameraProfiles), via `tools/filmsim/build_luts.py` | CC BY-NC-SA 4.0 | `tools/assets/film_luts.sh` |
| Depth Pro 2 S model (`models/`) | [apple-aiml-research/ml-depth-pro-2](https://github.com/apple-aiml-research/ml-depth-pro-2) and the weights its code downloads from Apple, via `tools/export_dp2.py` | Apple Machine Learning Research Model licence (research use only) | `tools/assets/depth_model.sh` |

Each script pins the upstream commit and does nothing when its output is up to date. The first depth
export installs PyTorch into `.cache/venv` and downloads the weights (a few GB, tens of minutes); the LUTs
take seconds. `CAMRAW_PYTHON` picks the Python used for the virtualenv, `CAMRAW_CACHE` moves `.cache`.

Built APKs contain both, so they are for your own use and are not published.
