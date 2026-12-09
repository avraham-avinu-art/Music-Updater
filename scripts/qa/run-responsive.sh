#!/usr/bin/env bash
set -euo pipefail
mkdir -p responsive
adb wait-for-device
sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [ "$sdk" = 26 ]; then
  # API 26's shell UID lacks CHANGE_WIFI_STATE on this emulator. Use the
  # debuggable AOSP test image's root adbd, only inside CI, not in the app.
  # ADB can close its transport while restarting after a root request.
  # Only retry setup; do not retry or suppress application assertions.
  root_ready=0
  for attempt in 1 2 3 4 5; do
    timeout 20s adb wait-for-device >> responsive/adb-root.txt 2>&1 || true
    timeout 20s adb root >> responsive/adb-root.txt 2>&1 || true
    timeout 30s adb wait-for-device >> responsive/adb-root.txt 2>&1 || true
    uid="$(timeout 10s adb shell id -u 2>>responsive/adb-root.txt | tr -d '\r' || true)"
    printf 'attempt=%s uid=%s\n' "$attempt" "$uid" >> responsive/adb-root.txt
    if [ "$uid" = 0 ]; then root_ready=1; break; fi
    sleep 3
  done
  cat responsive/adb-root.txt
  test "$root_ready" = 1 || { echo "API 26 test image did not provide root adbd"; exit 1; }
fi
bash scripts/native-runtime/responsive.sh
