#!/usr/bin/env bash
set -euo pipefail
pkg=com.musicupdater.app
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install qa/baseline.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
fi
adb shell am start -W -n "$pkg/.MainActivity"
sleep 4
python3 scripts/test-upgrade-data.py seed
# Seed the *actual* previous catalog database, with an additional live-only
# item and a file observation that must survive the upgrade. Inflate its
# free pages to reproduce the user's accumulated-storage scenario.
python3 scripts/seed-catalog-upgrade.py seed qa/baseline.apk
adb shell cmd connectivity airplane-mode enable || true
adb shell svc wifi disable
adb shell svc data disable
adb install -r qa/current.apk
adb shell am start -W -n "$pkg/.MainActivity"
sleep 4
python3 scripts/test-upgrade-data.py verify
adb install qa/tests.apk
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
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  adb shell am force-stop "$pkg"
  if result=$(adb shell am instrument -w -e class "$method" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"); then
    echo "$result"
    if ! grep -F 'OK (1 test)' <<< "$result"; then failures=$((failures+1)); fi
  else
    echo "$result"
    failures=$((failures+1))
  fi
  if [[ "$result" != *"OK (1 test)"* ]]; then
    adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|mDreamingLockscreen|mShowingLockscreen' || true
  fi
  adb logcat -d -s MusicUpdater:W CatalogQA:I AndroidRuntime:E chromium:W || true
  adb logcat -c
done
python3 scripts/seed-catalog-upgrade.py verify qa/current.apk || failures=$((failures+1))
test "$failures" -eq 0
