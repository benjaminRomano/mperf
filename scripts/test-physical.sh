#!/usr/bin/env bash
set -euo pipefail
caller="$PWD"
cd "$(dirname "$0")/.."
umask 077

usage() {
  echo "Usage: scripts/test-physical.sh android SERIAL API PAGE_BYTES [profilers|faults|compatibility]" >&2
  echo "       scripts/test-physical.sh ios UDID BUNDLE_ID EXECUTABLE [cpu | faults LOCAL_APP]" >&2
  exit 2
}

[[ $# -ge 4 && $# -le 6 ]] || usage
[[ "${CI:-}" != true && -z "${GITHUB_ACTIONS:-}" ]] || { echo "Physical checks are local only" >&2; exit 2; }
if [[ $1 == android ]]; then
  [[ $# -le 5 ]] || usage
  suite="${5:-profilers}"
  case "$suite" in profilers|faults|compatibility) ;; *) usage ;; esac
  # The fixture tests check trace markers, sample stacks, HPROF and fault artifacts.
  exec scripts/run-android-integration.sh "$2" "$3" "$4" physical "$suite"
fi

[[ $1 == ios && -n "$4" ]] || usage
device="$2" bundle="$3" executable="$4" suite="${5:-cpu}"
if [[ $suite == faults && $# == 6 ]]; then
  app="$6"
  [[ "$app" == /* ]] || app="$caller/$app"
  [[ -f "$app/$executable" ]] || { echo "Expected the installed build's .app and executable" >&2; exit 2; }
elif [[ $suite != cpu || $# -gt 5 ]]; then
  usage
fi
scripts/check-ios-device.sh "$device" "$bundle"
./gradlew shadowJar
jars=(build/libs/*-SNAPSHOT-all.jar)
[[ ${#jars[@]} == 1 && -s "${jars[0]}" ]] || { echo "Expected a single snapshot JAR" >&2; exit 1; }
cli=(java -jar "${jars[0]}")
mkdir -p artifacts/physical
out=$(mktemp -d "$PWD/artifacts/physical/ios.XXXXXX")
echo "Keeping local artifacts in $out"

if [[ $suite == faults ]]; then
  "${cli[@]}" faults ios --device "$device" --bundle "$bundle" --app-binary-name "$executable" \
    --cache-policy none --cpu-samples --no-open --out "$out/faults"
  # Physical paths are inaccessible on the Mac. Resolve image UUIDs against the local build offline.
  "${cli[@]}" faults ios --skip-collect --app "$app" --no-open --out "$out/faults"
  cd "$out/faults"
  test -s report.html
  jq -e --arg device "$device" --arg bundle "$bundle" --arg binary "$executable" '
    .target_kind == "physical" and (.target_identifier | ascii_downcase) == ($device | ascii_downcase) and
    .bundle_id == $bundle and .app_binary_name == $binary and .target_pid > 0 and
    .processing_status == "complete" and .capture_lifecycle.readiness_preceded_launch == true and
    .stats.event_count > 0 and .image_uuids[$binary] != null and any(.cpu_samples[]; .file == $binary and .count > 0)
  ' capture_metadata.json >/dev/null || { echo "Expected physical app VM events and CPU samples" >&2; exit 1; }
  jq -e --arg bundle "$bundle" '.platform == "ios" and .target == $bundle and (.pages | length) > 0' \
    capture.json >/dev/null || { echo "Expected attributed app pages" >&2; exit 1; }
else
  trace="$out/profile.trace"
  "${cli[@]}" ios start --device "$device" --bundle "$bundle" --template "Time Profiler" \
    --time-limit 6s --ui none --out "$trace"
  xcrun xctrace export --input "$trace" --toc > "$out/toc.xml"
  "${cli[@]}" ios convert --input "$trace" --app "$executable" --ui none --output "$out/profile.json.gz"
  python3 - "$out" "$executable" <<'PY'
import gzip
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

out = Path(sys.argv[1])
run = ET.parse(out / "toc.xml").find("./run[@number='1']")
if run is None or run.find("./data/table[@schema='time-profile']") is None:
    raise SystemExit("Expected a Time Profiler table in the recording")
target = run.find("./info/target/process")
if target is None or target.get("name") != sys.argv[2] or int(target.get("pid", "0")) <= 0:
    raise SystemExit("The trace does not identify the requested executable")
with gzip.open(out / "profile.json.gz") as f:
    threads = json.load(f)["threads"]
for thread in threads:
    if thread["pid"] == int(target.get("pid")):
        stacks = thread["stackTable"]["data"]
        if any(index is not None and 0 <= index < len(stacks) for index, *_ in thread["samples"]["data"]):
            break
else:
    raise SystemExit("No sampled stacks for the launched process")
PY
fi
echo "Physical iOS $suite artifacts verified"
