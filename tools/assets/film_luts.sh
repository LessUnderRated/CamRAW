#!/usr/bin/env bash
# Film-simulation LUTs, built from abpy's Fujifilm profiles (CC BY-NC-SA 4.0, so not kept in this repo):
# fetches github.com/abpy/FujifilmCameraProfiles at a pinned commit and runs tools/filmsim/build_luts.py.
# Output: .cache/assets/luts/filmsim/{<id>.png, abs/<id>.png, LICENSE.txt}. Gradle runs this before every build;
# it returns at once when nothing changed.
set -euo pipefail
. "$(dirname "$0")/common.sh"
REPO=https://github.com/abpy/FujifilmCameraProfiles
REV=b5a1f16abfb2759b337c83d69d9dc49470e7e518
K=$(key "$REV" "$ROOT/tools/assets/film_luts.sh" "$ROOT/tools/filmsim/build_luts.py" "$ROOT/tools/filmsim/LICENSE.txt")
fresh luts "$K" && exit 0
SRC=$CACHE/src/FujifilmCameraProfiles
fetch "$SRC" "$REPO" "$REV" "cube lut" "provia conversion luts"
pip numpy pillow
TMP=$(mktemp -d "$CACHE/tmp.XXXXXX"); trap 'rm -rf "$TMP"' EXIT
"$VENV/bin/python" "$ROOT/tools/filmsim/build_luts.py" "$SRC" "$TMP/filmsim"
cp "$ROOT/tools/filmsim/LICENSE.txt" "$TMP/filmsim/"
publish luts "$TMP" "$K"
