#!/usr/bin/env bash
set -euo pipefail
mkdir -p regression
pkg=com.musicupdater.app
case "$1" in
  store) classes=(StoreInstrumentedTest StoreSelectionInstrumentedTest StoreJournalInstrumentedTest StoreMigrationInstrumentedTest DownloadHistoryInstrumentedTest CatalogPolicyInstrumentedTest ReleaseAuditInstrumentedTest BotSnapshotInstrumentedTest);;
  archive) classes=(HistoricalSearchInstrumentedTest CalendarInstrumentedTest CalendarStorageInstrumentedTest OfflineHomeInstrumentedTest CatalogDeliveryInstallInstrumentedTest);;
  storage) classes=(FolderPickerInstrumentedTest ManagedStorageInstrumentedTest StorageUiInstrumentedTest#realPermissionFolderAndSafFlow SharedStorageInstrumentedTest StorageIntegrationTest AlbumStorageInstrumentedTest ArchiveTracksInstrumentedTest AudioContentInstrumentedTest AcousticFingerprintInstrumentedTest DuplicateDetectorInstrumentedTest);;
  *) exit 2;;
esac
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode enable
sleep 2
adb shell svc wifi disable
bash scripts/qa/set-mobile-data.sh disable
sleep 5
adb shell dumpsys connectivity > regression/connectivity.txt
grep -E 'Active default network: (none|null)' regression/connectivity.txt
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
failures=0
for class in "${classes[@]}"; do
  adb shell am force-stop "$pkg"
  # The real storage picker grants both all-files access and a SAF folder.
  # Preserve those grants for the next two suites; do not silently skip them.
  case "$class" in
    SharedStorageInstrumentedTest|StorageIntegrationTest) ;;
    *) adb shell pm clear "$pkg";;
  esac
  if [ "$class" = "StorageUiInstrumentedTest#realPermissionFolderAndSafFlow" ]; then
    adb shell wm size 720x1440
    adb shell wm density 320
    adb shell settings put secure show_ime_with_hard_keyboard 0
  fi
  if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
    adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
  fi
  adb logcat -c
  log="regression/$class.txt"
  if adb shell am instrument -w -r -e class "$pkg.$class" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$log" && grep -E '^OK \([1-9][0-9]* tests?\)' "$log" && ! grep -E "AssumptionViolatedException|INSTRUMENTATION_FAILED" "$log"; then
    if [ "$class" = "StorageIntegrationTest" ] && ! grep -q "^OK (4 tests)" "$log"; then
      failures=$((failures+1)); echo "REGRESSION FAIL $class (not all four SAF tests ran)"
    else
      echo "REGRESSION PASS $class"
    fi
  else
    failures=$((failures+1))
    echo "REGRESSION FAIL $class"
  fi
  if [ "$class" = "HistoricalSearchInstrumentedTest" ]; then
    adb exec-out run-as "$pkg" cat files/catalog-replay.json > regression/catalog-replay.json || true
    if ! jq -e 'length == 452 and ([.[] | select(.set == "captions") | .number] == [range(1;38)])' regression/catalog-replay.json >/dev/null; then
      failures=$((failures+1)); echo "Incomplete native catalog replay report"
    fi
  fi
  adb logcat -d -s MusicUpdater:W AndroidRuntime:E CatalogQA:I MusicUpdaterQA:I ReferenceQA:I AcousticQA:D MediaCodec:D ACodec:I CCodec:I > "regression/$class-logcat.txt" || true
  grep -E 'ACOUSTIC_BENCH|AcousticQA|DUPLICATE_BENCH' "regression/$class-logcat.txt" || true
  if [ "$class" = "DuplicateDetectorInstrumentedTest" ] && grep -q 'DUPLICATE_BENCH' app/src/androidTest/java/com/musicupdater/app/DuplicateDetectorInstrumentedTest.java; then
    if ! grep -Eq 'DUPLICATE_BENCH repeats=40 baseline_ns=[1-9][0-9]* candidate_ns=[1-9][0-9]* hits=40 identity=PASS' "regression/$class-logcat.txt"; then
      failures=$((failures+1)); echo "Missing verified duplicate performance evidence"
    fi
  fi
  if [ "$class" = "StorageUiInstrumentedTest#realPermissionFolderAndSafFlow" ]; then
    adb exec-out run-as "$pkg" tar -C files -cf - native-qa > regression/storage-ui-evidence.tar || true
  fi
done
test "$failures" -eq 0

if [[ "$1" == storage && -f deliver/personal-release.apk ]]; then
  adb install -r -t deliver/personal-debug.apk
  adb install -r -t deliver/personal-tests.apk
  adb shell pm clear com.musicupdater.app.personal
  adb shell am instrument -w -r -e class com.musicupdater.app.PersonalEditionInstrumentedTest \
    com.musicupdater.app.personal.test/androidx.test.runner.AndroidJUnitRunner | tee regression/personal.txt
  grep -Eq '^OK \(1 test[s]?\)' regression/personal.txt
  ! grep -E 'AssumptionViolatedException|INSTRUMENTATION_FAILED|FAILURES!!!' regression/personal.txt
fi
