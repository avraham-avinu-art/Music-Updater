#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
# Archive failures previously retained the old DB but omitted the actual
# replacement exception. Always preserve tagged logcat, even on failure.
collect_upgrade(){
  adb logcat -d -v threadtime > metrics/upgrade-logcat.txt 2>&1 || true
  adb logcat -d -v brief -s MusicUpdater CatalogQA SQLiteLog SQLiteDatabase AndroidRuntime > metrics/catalog-migration-log.txt 2>&1 || true
  echo '--- catalog replacement diagnostics ---'
  grep -E 'Catalog replacement|CATALOG_(REPLACED|MERGE|STAGE|MEMORY|UPGRADE_COMPLETED)|SQLiteException|SQLiteConstraintException|IllegalArgumentException' metrics/catalog-migration-log.txt | tail -n 60 || true
}
trap collect_upgrade EXIT
# A newly booted AVD may disconnect adbd during its first root request.
# Retry only the transport setup, and still require actual root privileges.
root_ready=0
for try in 1 2 3 4 5; do
  timeout 20s adb wait-for-device || true
  timeout 20s adb root || true
  timeout 30s adb wait-for-device || true
  if [ "$(timeout 10s adb shell id -u 2>/dev/null | tr -d '\r' || true)" = 0 ]; then
    root_ready=1
    break
  fi
  sleep 3
done
test "$root_ready" = 1
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install deliver/previous.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS; fi
adb shell am start -W -n com.musicupdater.app/.MainActivity
sleep 6
python3 scripts/test-upgrade-data.py seed | tee metrics/seed-data.txt
python3 scripts/seed-catalog-upgrade.py seed deliver/previous.apk deliver/current.apk | tee metrics/seed-archive.txt
python3 scripts/native-upgrade/seed-history.py seed
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
bash scripts/qa/set-mobile-data.sh disable
adb install -r deliver/current.apk
adb shell am start -W -n com.musicupdater.app/.MainActivity
failures=0
if ! python3 scripts/native-runtime/measure.py --first-search; then failures=$((failures+1)); fi
if ! python3 scripts/native-runtime/measure.py --upgrade; then failures=$((failures+1)); fi
adb shell dumpsys jobscheduler > metrics/jobscheduler.txt
if ! grep -F 'com.musicupdater.app' metrics/jobscheduler.txt; then failures=$((failures+1)); fi
adb shell dumpsys activity services com.musicupdater.app > metrics/services.txt
# Data integrity checks must run even if network-transition or performance verification fails.
if ! python3 scripts/test-upgrade-data.py verify | tee metrics/verify-data.txt; then failures=$((failures+1)); fi
if ! python3 scripts/seed-catalog-upgrade.py verify deliver/current.apk --bot-alias 2>&1 | tee metrics/verify-archive.txt; then failures=$((failures+1)); fi
if ! python3 scripts/native-upgrade/seed-history.py verify | tee metrics/verify-history.txt; then failures=$((failures+1)); fi
test "$failures" -eq 0
