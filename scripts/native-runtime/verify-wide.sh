#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
# Match the proven desktop-1366 responsive profile. The measurement
# script verifies the effective framebuffer and app configuration.
adb wait-for-device
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install deliver/Music-Updater-native-preview.apk
python3 scripts/native-runtime/measure.py --wide
