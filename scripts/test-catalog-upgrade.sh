#!/usr/bin/env bash
set -euo pipefail
pkg=com.musicupdater.app
adb install qa/baseline.apk
adb shell am start -W -n "$pkg/.MainActivity"
sleep 4
python3 scripts/test-upgrade-data.py seed
adb install -r qa/current.apk
adb shell am start -W -n "$pkg/.MainActivity"
sleep 4
python3 scripts/test-upgrade-data.py verify
adb install qa/tests.apk
adb shell svc wifi disable
adb shell svc data disable
result=$(adb shell am instrument -w -e class "$pkg.HistoricalSearchInstrumentedTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner")
echo "$result"
adb logcat -d -s MusicUpdater:W CatalogQA:I AndroidRuntime:E || true
grep -F 'OK (1 test)' <<< "$result"
