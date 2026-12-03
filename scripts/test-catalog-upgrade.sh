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
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
fi
# Each test gets a cold process. Running the broad repository test first
# populated 9,516 rows before the UI started and left a previous Activity alive.
failures=0
for method in \
  "$pkg.OfflineSearchUiInstrumentedTest#searchButtonWorksOfflineWithNetworkChargingAndQuotaRestrictions" \
  "$pkg.OfflineSearchUiInstrumentedTest#foregroundServiceWorksOfflineWithNetworkChargingAndQuotaRestrictions" \
  "$pkg.OfflineSearchUiInstrumentedTest#homeRefreshButtonShowsArchiveAndExplainsOfflineState" \
  "$pkg.HistoricalSearchInstrumentedTest#preparedAndLegacyArchiveRowsFindAlternateSpellingsOffline" \
  "$pkg.HistoricalSearchInstrumentedTest#measureOfflineNameSearchAndCheckLiteralReference" \
  "$pkg.HistoricalSearchInstrumentedTest#botPromptOnlyForActualOverlappingPartialMonth" \
  "$pkg.HistoricalSearchInstrumentedTest#searchSortAndClearOnlyAffectSearchMembership" \
  "$pkg.HistoricalSearchInstrumentedTest#groupedSearchShowsPreferredCopyAndRetainsAlternatives" \
  "$pkg.HistoricalSearchInstrumentedTest#offlineMonthReturnsFourSourcesTwiceWithoutChangingDownloadHistory" \
  "$pkg.OfflineHomeInstrumentedTest"; do
  adb shell am force-stop "$pkg"
  if result=$(adb shell am instrument -w -e class "$method" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"); then
    echo "$result"
    if ! grep -F 'OK (1 test)' <<< "$result"; then failures=$((failures+1)); fi
  else
    echo "$result"
    failures=$((failures+1))
  fi
  adb logcat -d -s MusicUpdater:W CatalogQA:I AndroidRuntime:E chromium:W || true
  adb logcat -c
done
test "$failures" -eq 0
