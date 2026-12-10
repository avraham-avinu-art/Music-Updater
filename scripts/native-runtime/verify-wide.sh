#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
adb shell wm size 1366x728
adb shell wm density 160
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install deliver/Music-Updater-native-preview.apk
python3 scripts/native-runtime/measure.py --wide
