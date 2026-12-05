#!/usr/bin/env bash
set -euo pipefail
mkdir -p regression
pkg=com.musicupdater.app
case "$1" in
  store) classes=(StoreInstrumentedTest StoreSelectionInstrumentedTest StoreJournalInstrumentedTest StoreMigrationInstrumentedTest DownloadHistoryInstrumentedTest CatalogPolicyInstrumentedTest ReleaseAuditInstrumentedTest BotSnapshotInstrumentedTest);;
  archive) classes=(HistoricalSearchInstrumentedTest CalendarInstrumentedTest CalendarStorageInstrumentedTest OfflineHomeInstrumentedTest);;
  storage) classes=(FolderPickerInstrumentedTest ManagedStorageInstrumentedTest SharedStorageInstrumentedTest StorageIntegrationTest AlbumStorageInstrumentedTest AudioContentInstrumentedTest AcousticFingerprintInstrumentedTest DuplicateDetectorInstrumentedTest);;
  *) exit 2;;
esac
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode enable
sleep 2
adb shell svc wifi disable
adb shell svc data disable
sleep 5
adb shell dumpsys connectivity > regression/connectivity.txt
grep -E 'Active default network: (none|null)' regression/connectivity.txt
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
failures=0
for class in "${classes[@]}"; do
  adb shell am force-stop "$pkg"
  adb shell pm clear "$pkg"
  if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
    adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
  fi
  adb logcat -c
  log="regression/$class.txt"
  if adb shell am instrument -w -r -e class "$pkg.$class" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$log" && grep -E '^OK \([1-9][0-9]* tests?\)' "$log"; then
    echo "REGRESSION PASS $class"
  else
    failures=$((failures+1))
    echo "REGRESSION FAIL $class"
  fi
  adb logcat -d -s MusicUpdater:W AndroidRuntime:E CatalogQA:I > "regression/$class-logcat.txt" || true
done
test "$failures" -eq 0
