#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
# sys.boot_completed can precede a usable window service on API 30.
# Retry only the idempotent device preparation, never a test or assertion.
prepare_device() {
  local setting
  for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
    timeout 10s adb shell settings put global "$setting" 0.0 || return 1
    [[ "$(timeout 10s adb shell settings get global "$setting" | tr -d '\r')" =~ ^0([.]0+)?$ ]] || return 1
  done
  timeout 10s adb shell svc power stayon true &&
    timeout 10s adb shell input keyevent KEYCODE_WAKEUP &&
    timeout 10s adb shell wm dismiss-keyguard
}
for attempt in {1..5}; do
  if prepare_device; then break; fi
  if (( attempt == 5 )); then
    echo "Android window service unavailable after $attempt attempts" >&2
    exit 1
  fi
  sleep 2
done
adb shell cmd connectivity airplane-mode enable
sleep 2
adb shell svc wifi disable
bash scripts/qa/set-mobile-data.sh disable
sleep 5
adb shell dumpsys connectivity > metrics/instrumentation-offline-connectivity.txt
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
fi
failures=0
if ! adb shell am instrument -w -r -e class com.musicupdater.app.NativeRuntimeInstrumentedTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee metrics/native-instrumentation.txt; then
  failures=$((failures+1))
fi
if ! grep -E '^OK \([1-9][0-9]* tests?\)' metrics/native-instrumentation.txt; then failures=$((failures+1)); fi
adb logcat -d -s MusicUpdater:W NativeQA:I AndroidRuntime:E > metrics/instrumentation-logcat.txt || true
adb shell am force-stop com.musicupdater.app
adb uninstall com.musicupdater.app
adb install deliver/Music-Updater-native-preview.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
fi
if ! python3 scripts/native-runtime/measure.py; then failures=$((failures+1)); fi
test "$failures" -eq 0
