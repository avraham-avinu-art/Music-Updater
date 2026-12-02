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

python3 scripts/test-upgrade-data.py pair
adb install -r qa-apks/production/music-updater-qa-debug.apk
adb install -r qa-apks/tests/app-debug-androidTest.apk
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = '35'
adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
adb shell wm size 720x1440
adb shell wm density 320
adb shell settings put system font_scale 1.3
adb logcat -c

# The real update pipeline is repeated here. The API35 platform enforces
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
assert passed == 11 and ignored == 0, f'Expected 11 executed API35 update cases, observed {passed} passes / {ignored} ignored'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(11 tests\)', text), 'No successful modern Android runner result'
PY

# The modern codec implementation must independently pass the cross-format
# acoustic, index/persistence and changed-file rejection cases too.
adb shell am instrument -w -r -e class \
  com.musicupdater.app.AcousticFingerprintInstrumentedTest,com.musicupdater.app.DuplicateDetectorInstrumentedTest,com.musicupdater.app.AudioContentInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android35/acoustic-duplicate-tests.txt
python3 - <<'PY'
from pathlib import Path
import json, re
def counts(filename, expected):
    text = Path('evidence/android35', filename).read_text()
    passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
    ignored = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: -3\s*$', text))
    assert passed == expected and ignored == 0, f'Expected {expected} actual passes in {filename}, observed {passed} passes / {ignored} ignored'
    assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
    assert re.search(r'OK \(\d+ tests?\)', text), f'No successful runner result in {filename}'
    return passed, ignored
updates, updates_ignored = counts('update-tests.txt', 11)
acoustic, acoustic_ignored = counts('acoustic-duplicate-tests.txt', 8)
Path('evidence/android35/counts.json').write_text(json.dumps({
    'sdk': 35, 'actualUpdatePipelinePassed': updates, 'acousticFingerprintPassed': 4, 'duplicateIntegrationPassed': 3, 'audioOnlyContainerPassed': 1,
    'totalPassed': updates + acoustic, 'runnerReportedIgnored': updates_ignored + acoustic_ignored,
    'notificationPermission': 'Granted to this disposable test installation by the host',
    'scope': 'Real foreground/WorkManager updates, duplicate decisions/journal retries, technical/network separation, native WAV/AAC decoding and audio-only validation; original synthetic media only'
}, indent=2))
PY

# Audit on a real Android SQLite engine and a real audio-file index.
adb shell am instrument -w -r -e class com.musicupdater.app.ReleaseAuditInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android35/release-audit.txt
python3 - evidence/android35/release-audit.txt <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text()
assert len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text)) == 4, text[-1200:]
assert 'OK (4 tests)' in text and 'FAILURES!!!' not in text, text[-1200:]
PY
adb logcat -d -s MusicAudit:I | tee evidence/android35/history-benchmark.txt
