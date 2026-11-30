#!/usr/bin/env bash
set -euo pipefail

mkdir -p evidence/android
collect_evidence() {
  adb logcat -d > evidence/android/logcat.txt || true
  # Only our debug test evidence is exported; Android/data is shell-restricted.
  if adb exec-out run-as com.musicupdater.app tar -C files -cf - native-qa > evidence/android/native-qa.tar; then
    tar -xf evidence/android/native-qa.tar -C evidence/android || true
  fi
  adb shell dumpsys package com.musicupdater.app > evidence/android/package.txt || true
}
trap collect_evidence EXIT

adb install -r qa-apks/production/Music-Updater-1.0.2.apk
adb install -r qa-apks/tests/app-debug-androidTest.apk
adb shell wm size 720x1440
adb shell wm density 320
adb shell settings put secure show_ime_with_hard_keyboard 0
adb logcat -c

# The first real UI test supplies the persisted SAF grant for the provider suite.
# No appops or shell URI grants are injected; approval occurs in Android Settings
# and DocumentsUI through instrumentation's accessibility/input APIs.
adb shell am instrument -w -r -e class 'com.musicupdater.app.StorageUiInstrumentedTest#realPermissionFolderAndSafFlow' \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/ui-flow.txt
python3 - <<'PY'
from pathlib import Path
import re
text = Path('evidence/android/ui-flow.txt').read_text()
assert re.search(r'OK \(1 test\)', text), 'Native permission/folder UI gate failed; see ui-flow.txt'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
PY

# Revocation kills the target app UID on Android 30. Drive this real Settings
# switch from the host, then start a fresh instrumentation process to verify
# denial. The host never changes appops or injects permission grants.
toggle_all_files() {
  python3 - "$1" <<'PY'
from pathlib import Path
import json, re, subprocess, sys, time
import xml.etree.ElementTree as ET

desired = sys.argv[1] == 'true'
phase = 'regrant' if desired else 'revoke'
evidence = Path('evidence/android')

def adb(*args, timeout=15):
    return subprocess.run(['adb', *args], check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout).stdout

def switch():
    adb('shell', 'uiautomator', 'dump', '/sdcard/music-updater-ci-window.xml')
    raw = adb('exec-out', 'cat', '/sdcard/music-updater-ci-window.xml')
    root = ET.fromstring(raw)
    matches = [node for node in root.iter('node')
               if node.get('package') == 'com.android.settings'
               and node.get('enabled') == 'true' and node.get('checkable') == 'true'
               and (node.get('class') == 'android.widget.Switch'
                    or node.get('resource-id', '').endswith('/switch_widget'))]
    if len(matches) != 1:
        raise ValueError(f'Expected one Settings permission switch, found {len(matches)}')
    return matches[0], raw

def await_switch(expected=None):
    deadline = time.monotonic() + 35
    last_error = None
    while time.monotonic() < deadline:
        try:
            node, raw = switch()
            checked = node.get('checked') == 'true'
            if expected is None or checked == expected:
                return node, raw
            last_error = f'Settings switch checked={checked}, expected={expected}'
        except (subprocess.SubprocessError, ET.ParseError, ValueError) as error:
            last_error = str(error)
        time.sleep(0.25)
    raise AssertionError(f'Real all-files Settings {phase} did not complete: {last_error}')

adb('shell', 'am', 'start', '-W', '-a',
    'android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION', '-d',
    'package:com.musicupdater.app')
node, raw = await_switch()
before = node.get('checked') == 'true'
assert before != desired, f'{phase} must exercise an actual permission transition'
(evidence / f'all-files-{phase}-before.xml').write_bytes(raw)
(evidence / f'all-files-{phase}-before.png').write_bytes(adb('exec-out', 'screencap', '-p'))
bounds = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.get('bounds', ''))
assert bounds, 'Settings switch has no usable bounds'
x1, y1, x2, y2 = map(int, bounds.groups())
assert x2 > x1 and y2 > y1
adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
node, raw = await_switch(desired)
(evidence / f'all-files-{phase}-after.xml').write_bytes(raw)
(evidence / f'all-files-{phase}-after.png').write_bytes(adb('exec-out', 'screencap', '-p'))
(evidence / f'all-files-{phase}.json').write_text(json.dumps({
    'status': 'PASS', 'before': before, 'after': desired,
    'method': 'Real Android Settings switch; host input; no appops injection'
}, indent=2))
adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
PY
}

toggle_all_files false
adb shell am instrument -w -r -e class 'com.musicupdater.app.StorageUiInstrumentedTest#revokedAccessIsEnforcedAfterRestart' \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/revocation.txt
python3 - <<'PY'
from pathlib import Path
import re
text = Path('evidence/android/revocation.txt').read_text()
assert re.search(r'OK \(1 test\)', text), 'Fresh-process revocation gate failed; see revocation.txt'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
PY
toggle_all_files true

# The real SAF destination and grant from the first stage remain in place.
# All-files permission has now been re-enabled through the system UI.
adb shell am instrument -w -r -e class \
  com.musicupdater.app.FolderPickerInstrumentedTest,com.musicupdater.app.ManagedStorageInstrumentedTest,com.musicupdater.app.StorageIntegrationTest,com.musicupdater.app.CalendarInstrumentedTest,com.musicupdater.app.SharedStorageInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/storage-tests.txt
python3 - <<'PY'
from pathlib import Path
import json, re
text = Path('evidence/android/storage-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
ignored = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: -3\s*$', text))
assert passed == 25, f'Expected 25 applicable API30 checks, observed {passed}; see storage-tests.txt'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(\d+ tests?\)', text), 'No successful Android runner result'
Path('evidence/android/counts.json').write_text(json.dumps({
    'sdk': 30, 'uiFlowPassed': 1, 'freshProcessRevocationPassed': 1,
    'storageCasesPassed': passed, 'totalPassed': passed + 2,
    'runnerReportedIgnored': ignored, 'platformExcludedApi29OrEarlier': 1,
    'note': 'The legacy permission-denial case has maxSdkVersion29; all applicable cases must pass.'
}, indent=2))
PY
