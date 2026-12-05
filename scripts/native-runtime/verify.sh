#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
adb shell svc wifi disable
adb shell svc data disable
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
adb shell am instrument -w -r -e class com.musicupdater.app.NativeRuntimeInstrumentedTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee metrics/native-instrumentation.txt
grep -E '^OK \([1-9][0-9]* tests?\)' metrics/native-instrumentation.txt
adb shell am force-stop com.musicupdater.app
adb uninstall com.musicupdater.app
adb install deliver/Music-Updater-native-preview.apk
python3 scripts/native-runtime/measure.py
