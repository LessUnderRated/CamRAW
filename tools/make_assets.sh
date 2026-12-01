#!/usr/bin/env bash
# Rebuild app/src/main/assets/models from Apple's Depth Pro 2 weights.
# Usage: tools/make_assets.sh <python-with-torch> <ml-depth-pro-2 checkout>
set -euo pipefail
PY=$1; SRC=$2; OUT=$(mktemp -d); A=app/src/main/assets/models
"$PY" tools/export_dp2.py "$SRC" "$OUT" depthpro2-s 480x640
mkdir -p "$A"
cp "$OUT"/depthpro2-s_480x640.onnx "$OUT"/depthpro2-s_480x640.json "$A"/
"$PY" -c "import numpy as np,sys; o=sys.argv[1]; d=sys.argv[2]
np.load(d+'/depthpro2-s_480x640_ref_input.npy').astype('<f4').tofile(o+'/ref_input.bin')
np.load(d+'/depthpro2-s_480x640_ref_output.npy').astype('<f4').tofile(o+'/ref_output.bin')" "$A" "$OUT"
echo "assets ready in $A"
