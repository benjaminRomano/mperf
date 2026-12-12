#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
[[ $# -le 1 ]] || { echo "Usage: scripts/test-install.sh [release-all.jar]" >&2; exit 2; }
root=$(mktemp -d "${TMPDIR:-/tmp}/mperf-install-test.XXXXXX")
trap 'rm -rf "$root"' EXIT
export MPERF_REPOSITORY=test/mperf
export GITHUB_API_URL
GITHUB_API_URL=$(python3 -c 'from pathlib import Path; import sys; print(Path(sys.argv[1]).resolve().as_uri())' "$root")
export INSTALL_DIR="$root/install dir" BIN_DIR="$root/command dir"
releases="$root/repos/$MPERF_REPOSITORY/releases"
mkdir -p "$releases/tags"

# Serve the release metadata and assets through curl's file:// transport, without a GitHub token.
stage_release() {
  python3 - "$1" "$2" <<'PY'
from pathlib import Path
import json, sys

jar = Path(sys.argv[1]).resolve()
assets = [{"name": p.name, "browser_download_url": p.as_uri()} for p in (jar, Path(str(jar) + ".sha256"))]
Path(sys.argv[2]).write_text(json.dumps({"assets": assets}))
PY
}

previous="$root/mperf-0.0.0-rc.1-all.jar"
printf 'previous release fixture\n' > "$previous"
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$previous" > "$previous.sha256"
else
  shasum -a 256 "$previous" > "$previous.sha256"
fi
stage_release "$previous" "$releases/latest"
scripts/install.sh
cmp "$previous" "$INSTALL_DIR/mperf-latest.jar"
test -f "$INSTALL_DIR/$(basename "$previous").sha256"
test -L "$INSTALL_DIR/mperf-latest.jar"
for command in mperf aperf iperf; do test -x "$BIN_DIR/$command"; done

# A failed upgrade must leave the existing launcher and active artifact intact.
broken="$root/mperf-0.0.0-rc.2-all.jar"
printf 'invalid upgrade\n' > "$broken"
printf '%064d  %s\n' 0 "$(basename "$broken")" > "$broken.sha256"
stage_release "$broken" "$releases/latest"
if scripts/install.sh >/dev/null 2>&1; then
  echo "install.sh accepted an invalid checksum" >&2
  exit 1
fi
test ! -e "$INSTALL_DIR/$(basename "$broken")"
cmp "$previous" "$INSTALL_DIR/mperf-latest.jar"
if scripts/install.sh --version >/dev/null 2>&1; then
  echo "install.sh accepted a missing --version value" >&2
  exit 1
fi

if [[ $# == 1 ]]; then
  jar_name=$(basename "$1")
  version=${jar_name#mperf-}
  version=${version%-all.jar}
  test -s "$1"
  test -s "$1.sha256"
  stage_release "$1" "$releases/tags/v$version"
  scripts/install.sh --version "$version"
  cmp "$1" "$INSTALL_DIR/mperf-latest.jar"
  cmp "$1.sha256" "$INSTALL_DIR/$jar_name.sha256"
  "$BIN_DIR/mperf" --help >/dev/null
  "$BIN_DIR/aperf" start --help >/dev/null
  "$BIN_DIR/aperf" collect --help | grep -- '--heap-dump'
  "$BIN_DIR/iperf" start --help >/dev/null
  "$BIN_DIR/iperf" convert --help >/dev/null
  python3 scripts/test-replay.py "$BIN_DIR/mperf"
fi

scripts/uninstall.sh
test ! -e "$INSTALL_DIR"
for command in mperf aperf iperf; do test ! -e "$BIN_DIR/$command"; done
echo "Install, upgrade and uninstall checks passed"
