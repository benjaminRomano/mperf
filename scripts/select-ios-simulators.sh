#!/usr/bin/env bash
set -euo pipefail

# Select one iPhone per requested runtime, sorting version components numerically.
case "${1:-newest}" in
  newest|oldest|both) ;;
  *) echo "Expected newest, oldest or both" >&2; exit 2 ;;
esac
xcrun simctl list devices available --json | jq -er --arg selection "${1:-newest}" '
  [.devices | to_entries[] | select(.key | contains(".iOS-"))
   | {version: (.key | split(".iOS-")[1] | split("-") | map(tonumber)),
      phone: first(.value[] | select(.isAvailable != false and (.name | startswith("iPhone"))))}
   | select(.version[0] >= 17 and .phone.udid != null)]
  | sort_by(.version)
  | if length == 0 then error("No available iPhone running iOS 17 or newer")
    elif $selection == "newest" then last
    elif $selection == "oldest" then first
    else [first, last] | unique_by(.version)[] end
  | .phone.udid'
