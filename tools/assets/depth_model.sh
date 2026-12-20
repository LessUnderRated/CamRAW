#!/usr/bin/env bash
# The Depth Pro 2 S depth model, exported from Apple's own release (weights: Apple Machine Learning Research
# Model license, research use only, so neither the weights nor the export are kept in this repo or published):
# fetches github.com/apple-aiml-research/ml-depth-pro-2 at a pinned commit, installs PyTorch etc. into
# .cache/venv, lets Apple's code download the weights (Apple's CDN, into .cache/torch) and runs tools/export_dp2.py.
# Output: .cache/assets/depth/models/depthpro2-s_480x640.{onnx,json} + ref_input/ref_output.bin (benchmark check).
# The first run downloads a few GB and takes a while; after that it returns at once.
set -euo pipefail
. "$(dirname "$0")/common.sh"
REPO=https://github.com/apple-aiml-research/ml-depth-pro-2
REV=aa389cbb0b74341664ed663a0966c859905cd6c0
K=$(key "$REV" "$ROOT/tools/assets/depth_model.sh" "$ROOT/tools/export_dp2.py")
fresh depth "$K" && exit 0
SRC=$CACHE/src/ml-depth-pro-2
fetch "$SRC" "$REPO" "$REV"
if [ "$(uname -s)" = Linux ]; then pip --index-url https://download.pytorch.org/whl/cpu torch torchvision   # CPU build: no CUDA download
else pip torch torchvision; fi
pip "$SRC"                                   # depth_pro_2 itself, with its own requirements
pip onnx onnxsim onnxruntime
export TORCH_HOME=$CACHE/torch           # where Apple's code keeps the downloaded checkpoint
TMP=$(mktemp -d "$CACHE/tmp.XXXXXX"); trap 'rm -rf "$TMP"' EXIT
"$VENV/bin/python" "$ROOT/tools/export_dp2.py" "$SRC" "$TMP/export" depthpro2-s 480x640
M=$TMP/out/models; mkdir -p "$M"
cp "$TMP"/export/depthpro2-s_480x640.onnx "$TMP"/export/depthpro2-s_480x640.json "$M"/
"$VENV/bin/python" -c "import numpy as np,sys; o,d=sys.argv[1:]
np.load(d+'/depthpro2-s_480x640_ref_input.npy').astype('<f4').tofile(o+'/ref_input.bin')
np.load(d+'/depthpro2-s_480x640_ref_output.npy').astype('<f4').tofile(o+'/ref_output.bin')" "$M" "$TMP/export"
publish depth "$TMP/out" "$K"
