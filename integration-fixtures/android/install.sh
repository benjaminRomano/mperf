#!/usr/bin/env bash
set -euo pipefail

fixture_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_dir="$(cd "$fixture_dir/../.." && pwd)"
device="${1:-${ANDROID_SERIAL:-}}"

if [[ -z "$device" ]]; then
  device="$(adb get-serialno 2>/dev/null || true)"
fi
if [[ -z "$device" || "$device" == unknown ]]; then
  echo "Pass the fixture device serial or set ANDROID_SERIAL." >&2
  exit 1
fi

assemble=("$repo_dir/gradlew" -p "$fixture_dir" :target:assembleRelease :benchmark:assembleBenchmark --console=plain)
if [[ "${CI:-}" == true ]]; then
  log="$(mktemp)"
  trap 'rm -f "$log"' EXIT
  if ! "${assemble[@]}" 2>&1 | tee "$log"; then
    grep -Fq "Received status code 429" "$log" || exit 1
    echo "::warning::Dependency repository rate limited the fixture build. Retrying once with Google's Maven Central mirror."
    "${assemble[@]}" --max-workers=2 -Pmperf.centralMirror
  fi
else
  "${assemble[@]}"
fi

target_apk="$fixture_dir/target/build/outputs/apk/release/target-release.apk"
benchmark_apk="$fixture_dir/benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk"
adb -s "$device" install -r "$target_apk"
adb -s "$device" install -r "$benchmark_apk"

echo "Installed Android profiling fixture on $device"
echo "  package: com.bromano.mperf.fixture"
echo "  activity: com.bromano.mperf.fixture/.FixtureActivity"
echo "  instrumentation: com.bromano.mperf.fixture.benchmark/androidx.test.runner.AndroidJUnitRunner"
echo "  test: com.bromano.mperf.fixture.benchmark.FixtureBenchmark#startup"
