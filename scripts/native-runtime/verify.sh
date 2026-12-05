#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode enable || true
adb shell svc wifi disable
adb shell svc data disable
sleep 4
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
