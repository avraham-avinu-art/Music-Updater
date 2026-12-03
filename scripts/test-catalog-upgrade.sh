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
adb shell cmd connectivity airplane-mode enable || true
adb shell svc wifi disable
adb shell svc data disable
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS || true
result=$(adb shell am instrument -w -e class "$pkg.HistoricalSearchInstrumentedTest,$pkg.OfflineSearchUiInstrumentedTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner")
echo "$result"
adb logcat -d -s MusicUpdater:W CatalogQA:I AndroidRuntime:E || true
grep -F 'OK (2 tests)' <<< "$result"
