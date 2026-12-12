#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

usage() {
  echo "Usage: scripts/test.sh {all|host|android[.discovery|.start[.FORMAT]|.collect[.FORMAT|.heap]|.faults]|ios[.capture|.convert]}"
  echo "FORMAT is perfetto, simpleperf or method. Set ANDROID_SERIAL for emulator tests and optionally IOS_SIMULATOR_UDID."
}

[[ $# == 1 ]] || { usage >&2; exit 2; }
case "$1" in
  -h|--help) usage ;;
  all)
    scripts/test.sh host
    scripts/test.sh android
    scripts/test.sh ios
    ;;
  host)
    scripts/test-install.sh
    ./gradlew check
    ;;
  android|android.*)
    serial="${ANDROID_SERIAL:?Set ANDROID_SERIAL to a dedicated emulator serial}"
    api="$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')"
    pages="$(adb -s "$serial" shell getconf PAGE_SIZE | tr -d '\r')"
    suite="${1#android}"
    scripts/run-android-integration.sh "$serial" "$api" "$pages" emulator "${suite#.}"
    ;;
  ios|ios.capture|ios.convert)
    [[ "$(uname -s)" == Darwin ]] || { echo "iOS requires macOS and Xcode" >&2; exit 1; }
    args=()
    if [[ "$1" != ios.convert ]]; then
      args+=(-Dmperf.integration.ios.enabled=true --tests '*IosProfilerIntegrationTest')
      if [[ -n "${IOS_SIMULATOR_UDID:-}" ]]; then
        args+=("-Dmperf.integration.ios.device=$IOS_SIMULATOR_UDID")
      fi
    fi
    if [[ "$1" != ios.capture ]]; then args+=(--tests '*InstrumentsConverterTest'); fi
    ./gradlew test --stacktrace "${args[@]}"
    ;;
  *) usage >&2; exit 2 ;;
esac
