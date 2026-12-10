#!/usr/bin/env bash
set -euo pipefail
mkdir -p online
collect() {
  adb logcat -d > online/logcat.txt || true
  adb shell dumpsys connectivity > online/connectivity.txt || true
  adb shell dumpsys jobscheduler > online/jobscheduler.txt || true
  adb shell dumpsys activity services com.musicupdater.app > online/services.txt || true
}
trap collect EXIT
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode disable
adb shell svc wifi enable
adb shell svc data enable
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
fi
adb shell am instrument -w -r -e class com.musicupdater.app.NativeOnlinePipelineInstrumentedTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee online/instrumentation.txt
python3 - <<'PY'
import re
from pathlib import Path
s=Path("online/instrumentation.txt").read_text()
passed=len(re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$",s))
assert passed==8 and "OK (8 tests)" in s, f"Expected eight real online native tests; passed {passed}"
assert not re.search(r"(?m)^INSTRUMENTATION_STATUS_CODE: -[1234]\s*$",s), "Failed or skipped native online test"
assert "FAILURES!!!" not in s and "INSTRUMENTATION_FAILED" not in s
PY
