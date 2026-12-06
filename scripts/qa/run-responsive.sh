#!/usr/bin/env bash
set -euo pipefail
mkdir -p responsive
adb wait-for-device
sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [ "$sdk" = 26 ]; then
  # API 26's shell UID lacks CHANGE_WIFI_STATE on this emulator. Use the
  # debuggable AOSP test image's root adbd, only inside CI, not in the app.
  adb root | tee responsive/adb-root.txt
  adb wait-for-device
  for attempt in $(seq 1 15); do
    uid="$(adb shell id -u | tr -d '\r')"
    if [ "$uid" = 0 ]; then break; fi
    sleep 2
  done
  test "$uid" = 0 || { echo "API 26 test image did not provide root adbd"; exit 1; }
fi
bash scripts/native-runtime/responsive.sh
