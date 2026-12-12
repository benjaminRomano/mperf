#!/usr/bin/env bash
set -euo pipefail
device="${1:?Pass the physical device UDID and bundle identifier}"
bundle="${2:?Pass the installed app bundle identifier}"
[[ "$device" =~ ^[A-Fa-f0-9-]{20,}$ && "$bundle" =~ ^[A-Za-z0-9_.-]+$ ]] || exit 2

# Confirm both Instruments visibility and access to this app without starting a trace.
xcrun xctrace list devices | awk -v udid="$device" '
  /^== / { physical = ($0 == "== Devices ==") }
  physical && index(tolower($0), "(" tolower(udid) ")") { found=1 }
  END { exit !found }' || { echo "Device unavailable to Instruments" >&2; exit 1; }
apps="$(mktemp)"
trap 'rm -f "$apps"' EXIT
xcrun devicectl device info apps --device "$device" --bundle-id "$bundle" --json-output "$apps" >/dev/null
jq -e --arg bundle "$bundle" 'any(.result.apps[]; .bundleIdentifier == $bundle)' "$apps" >/dev/null ||
  { echo "App unavailable on device" >&2; exit 1; }
echo "Instruments sees the device and devicectl found the requested app."
