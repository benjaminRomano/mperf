#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

usage() {
  echo "Usage: scripts/test.sh {all|host|replay[.android|.ios]|android[.discovery|.start[.FORMAT]|.collect[.FORMAT|.heap]|.faults|.compatibility]|ios[.capture|.convert|.faults]}"
  echo "FORMAT is perfetto, simpleperf or method. Set ANDROID_SERIAL for emulator tests and optionally IOS_SIMULATOR_UDID."
  echo "ios.faults is opt-in because the raw Instruments VM trace includes all host processes."
}

[[ $# == 1 ]] || { usage >&2; exit 2; }
case "$1" in
  -h|--help) usage ;;
  all)
    scripts/test.sh host
    scripts/test.sh replay
    scripts/test.sh android
    scripts/test.sh ios
    ;;
  host)
    scripts/test-install.sh
    ./gradlew check
    ;;
  replay|replay.android|replay.ios)
    args=(--benchmark)
    if [[ "$1" != replay ]]; then args+=(--platform "${1#replay.}"); fi
    ./gradlew shadowJar
    python3 scripts/test-replay.py build/libs/*-SNAPSHOT-all.jar "${args[@]}"
    ;;
  android|android.*)
    serial="${ANDROID_SERIAL:?Set ANDROID_SERIAL to a dedicated emulator serial}"
    api="$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')"
    pages="$(adb -s "$serial" shell getconf PAGE_SIZE | tr -d '\r')"
    suite="${1#android}"
    scripts/run-android-integration.sh "$serial" "$api" "$pages" emulator "${suite#.}"
    ;;
  ios|ios.capture|ios.convert|ios.faults)
    [[ "$(uname -s)" == Darwin ]] || { echo "iOS requires macOS and Xcode" >&2; exit 1; }
    tasks=(test)
    args=()
    if [[ -n "${IOS_SIMULATOR_UDID:-}" ]]; then args+=("-Dmperf.integration.ios.device=$IOS_SIMULATOR_UDID"); fi
    case "$1" in
      ios.faults)
        tasks=(shadowJar test)
        args+=(-Dmperf.integration.ios.faults.enabled=true --tests '*IosProfilerIntegrationTest.captures_startup_faults')
        ;;
      ios|ios.capture)
        args+=(-Dmperf.integration.ios.enabled=true --tests '*IosProfilerIntegrationTest.collects_launch*')
        ;;
    esac
    if [[ "$1" == ios || "$1" == ios.convert ]]; then args+=(--tests '*InstrumentsConverterTest'); fi
    ./gradlew "${tasks[@]}" --stacktrace "${args[@]}"
    ;;
  *) usage >&2; exit 2 ;;
esac
