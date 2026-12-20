# Shared by tools/assets/*.sh: third-party inputs are fetched at pinned commits and built into
# <repo>/.cache (git-ignored, survives `gradle clean`). Override the location with CAMRAW_CACHE and the
# Python used to make the virtualenv with CAMRAW_PYTHON.
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CACHE=${CAMRAW_CACHE:-$ROOT/.cache}
VENV=$CACHE/venv
mkdir -p "$CACHE/stamps" "$CACHE/src" "$CACHE/assets"

# key <rev> <files...>: what the output depends on
key() { { echo "$1"; shift; cat "$@"; } | sha256sum | cut -c1-16; }
# fresh <name> <key>: the output was built from exactly this
fresh() { [ -d "$CACHE/assets/$1" ] && [ "$(cat "$CACHE/stamps/$1" 2>/dev/null)" = "$2" ]; }
# fetch <dir> <url> <commit> [only these folders...]: a shallow checkout of one commit
fetch() {
  local dir=$1 url=$2 rev=$3; shift 3
  [ "$(git -C "$dir" rev-parse HEAD 2>/dev/null)" = "$rev" ] && return 0
  echo "fetching $url @ ${rev:0:12}"
  rm -rf "$dir"; mkdir -p "$dir"; git -C "$dir" init -q
  if [ $# -gt 0 ]; then git -C "$dir" sparse-checkout set "$@"; fi
  git -C "$dir" fetch -q --depth 1 --filter=blob:none "$url" "$rev"
  git -C "$dir" checkout -q FETCH_HEAD
}
# pip <args...>: install into the shared virtualenv, making it first
pip() {
  [ -x "$VENV/bin/python" ] || "${CAMRAW_PYTHON:-python3}" -m venv "$VENV"
  "$VENV/bin/python" -m pip install -q --disable-pip-version-check "$@"
}
# publish <name> <built dir> <key>: swap the new output in only once it is complete
publish() { rm -rf "$CACHE/assets/$1"; mv "$2" "$CACHE/assets/$1"; echo "$3" > "$CACHE/stamps/$1"; echo "built $CACHE/assets/$1"; }
