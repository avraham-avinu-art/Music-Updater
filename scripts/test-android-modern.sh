#!/usr/bin/env bash
set -euo pipefail

mkdir -p evidence/android35
collect_evidence() {
  adb logcat -d > evidence/android35/logcat.txt || true
  if adb exec-out run-as com.musicupdater.app tar -C files -cf - native-qa > evidence/android35/native-qa.tar; then
    tar -xf evidence/android35/native-qa.tar -C evidence/android35 || true
  fi
  adb shell dumpsys package com.musicupdater.app > evidence/android35/package.txt || true
  adb shell dumpsys activity services com.musicupdater.app > evidence/android35/services.txt || true
}
trap collect_evidence EXIT

adb install -r qa-apks/production/Music-Updater-1.0.3.apk
adb install -r qa-apks/tests/app-debug-androidTest.apk
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = '35'
adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
adb shell wm size 720x1440
adb shell wm density 320
adb logcat -c

# Only the real update pipeline is repeated here. The API35 platform enforces
# foreground-service admission/types/permissions; no fake service or scheduler
# is installed. All source/audio bytes come from the QA-only strict TLS fixture.
adb shell am instrument -w -r -e class com.musicupdater.app.ManualUpdateInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android35/update-tests.txt
python3 - <<'PY'
from pathlib import Path
import json, re
text = Path('evidence/android35/update-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
ignored = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: -3\s*$', text))
assert passed == 4 and ignored == 0, f'Expected 4 executed API35 update cases, observed {passed} passes / {ignored} ignored'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(4 tests\)', text), 'No successful modern Android runner result'
Path('evidence/android35/counts.json').write_text(json.dumps({
    'sdk': 35, 'actualUpdatePipelinePassed': passed, 'runnerReportedIgnored': ignored,
    'notificationPermission': 'Granted to this disposable test installation by the host',
    'scope': 'Real foreground manual service and real one-time automatic WorkManager dispatch; local TLS synthetic WAV only'
}, indent=2))
PY
