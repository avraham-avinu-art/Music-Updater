#!/usr/bin/env bash
set -euo pipefail
pkg=com.musicupdater.app
mkdir -p evidence/catalog-online
trap 'adb logcat -d > evidence/catalog-online/logcat.txt || true; adb shell dumpsys meminfo "$pkg" > evidence/catalog-online/memory-after.txt || true' EXIT
adb install qa/current.apk
adb install qa/tests.apk
adb shell cmd connectivity airplane-mode disable || true
adb shell svc wifi enable
adb shell svc data enable
adb shell wm size 720x1440
adb shell wm density 320
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
fi
# Real Android online network precondition, production service/worker and
# actual HTTPS requests to the existing controlled fixture, not external audio.
failed=0
for entry in 'ManualUpdateInstrumentedTest:11' 'ReleaseAuditInstrumentedTest:4' 'AcousticFingerprintInstrumentedTest:4' 'DuplicateDetectorInstrumentedTest:3' 'AudioContentInstrumentedTest:1'; do
  class=${entry%:*}
  expected=${entry#*:}
  adb shell am force-stop "$pkg"
  if adb shell am instrument -w -r -e class "$pkg.$class" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "evidence/catalog-online/$class.txt"; then
    if ! grep -Eq "OK \\($expected tests?\\)" "evidence/catalog-online/$class.txt" || grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_STATUS_CODE: -3' "evidence/catalog-online/$class.txt"; then failed=$((failed+1)); fi
  else failed=$((failed+1)); fi
done
adb logcat -d -s MusicAudit:I MusicUpdaterQA:I CatalogQA:I | tee evidence/catalog-online/measurements.txt
test "$failed" -eq 0
