#!/usr/bin/env bash
set -euo pipefail

# Bump this gate when adding an album/provider case to the storage class list below.
export MUSIC_UPDATER_STORAGE_EXPECTED=41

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

# Install and launch the two permanent-signed releases on a fresh CI emulator.
# After this update check, the separately signed instrumentation build gets
# its own clean install for the storage and download suites below.
python3 - <<'PY'
import hashlib, json, re, statistics, subprocess, time
from pathlib import Path

release = json.loads(Path('releases/manifest.json').read_text())
package = release['packageName']
component = package + '/.MainActivity'
evidence = Path('evidence/android')
def adb(*args):
    return subprocess.check_output(['adb', *args], text=True).strip().replace('\r', '')

def idle_memory(version, stage):
    time.sleep(4)
    samples, reports = [], []
    services = adb('shell', 'dumpsys', 'activity', 'services')
    renderers = set()
    for service in re.split(r'(?m)(?=^\s*\* ServiceRecord\{)', services):
        renderer = re.search(r'app=ProcessRecord\{[^}\n]* (\d+):[^\s/}]+:sandboxed_process', service)
        if renderer and re.search(r'\b' + re.escape(package) + r'(?=[/:}\s])', service):
            renderers.add(renderer[1])
    for _ in range(3):
        report = adb('shell', 'dumpsys', 'meminfo', package)
        reports.append(report)
        pss = re.search(r'TOTAL PSS:\s+(\d+)', report)
        swap = re.search(r'TOTAL SWAP(?: PSS| \(KB\)):\s+(\d+)', report)
        if pss:
            sample = {'pssKiB': int(pss[1]), 'swapPssKiB': int(swap[1]) if swap else None}
            if renderers:
                parts = [adb('shell', 'dumpsys', 'meminfo', pid) for pid in sorted(renderers)]
                reports.extend(parts)
                sizes = [re.search(r'TOTAL PSS:\s+(\d+)', part) for part in parts]
                if all(sizes):
                    sample['pssWithRendererKiB'] = sample['pssKiB'] + sum(int(size[1]) for size in sizes)
            samples.append(sample)
        time.sleep(1)
    (evidence / f'idle-memory-{version}-{stage}.txt').write_text('\n\n'.join(reports) + '\n')
    return {'samples': samples, **{key: statistics.median(s[key] for s in samples)
            for key in ('pssKiB', 'swapPssKiB', 'pssWithRendererKiB') if samples and all(s.get(key) is not None for s in samples)}}

memory = {'sdk': 30, 'scope': 'App process from dumpsys meminfo; combined PSS reported when the WebView renderer is identified', 'versions': {}}
assert adb('shell', 'pm', 'list', 'packages', package) == '', 'Expected a clean test emulator'
for build, upgrade in [(release['previousRelease'], False), (release, True)]:
    apk = Path(build['apkPath'])
    assert hashlib.sha256(apk.read_bytes()).hexdigest() == build['apkSha256']
    install = adb('install', *(['-r'] if upgrade else []), str(apk))
    assert re.search(r'^Success$', install, re.M), install
    info = adb('shell', 'dumpsys', 'package', package)
    assert re.search(r'\bversionCode=' + str(build['versionCode']) + r'\b', info)
    assert re.search(r'(?m)^\s*versionName=' + re.escape(build['versionName']) + r'\s*$', info)
    launch = adb('shell', 'am', 'start', '-W', '-n', component)
    assert re.search(r'^Status: ok$', launch, re.M) and adb('shell', 'pidof', package), launch
    (evidence / ('signed-' + build['versionName'] + '-launch.txt')).write_text(install + '\n' + launch + '\n')
    foreground = idle_memory(build['versionName'], 'foreground')
    adb('shell', 'input', 'keyevent', 'KEYCODE_HOME')
    background = idle_memory(build['versionName'], 'background')
    memory['versions'][build['versionName']] = {'foreground': foreground, 'background': background}
    adb('shell', 'am', 'force-stop', package)
    subprocess.run(['python3','scripts/test-upgrade-data.py','verify' if upgrade else 'seed'],check=True)
assert adb('uninstall', package) == 'Success'
(evidence / 'idle-memory.json').write_text(json.dumps(memory, indent=2) + '\n')
PY

adb install -r qa-apks/production/music-updater-qa-debug.apk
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
  com.musicupdater.app.FolderPickerInstrumentedTest,com.musicupdater.app.ManagedStorageInstrumentedTest,com.musicupdater.app.StorageIntegrationTest,com.musicupdater.app.CalendarInstrumentedTest,com.musicupdater.app.CalendarStorageInstrumentedTest,com.musicupdater.app.SharedStorageInstrumentedTest,com.musicupdater.app.AlbumStorageInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/storage-tests.txt
python3 - <<'PY'
from pathlib import Path
import json, os, re
text = Path('evidence/android/storage-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
ignored = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: -3\s*$', text))
expected = int(os.environ['MUSIC_UPDATER_STORAGE_EXPECTED'])
assert passed == expected, f'Expected {expected} applicable API30 storage/calendar checks, observed {passed}; see storage-tests.txt'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(\d+ tests?\)', text), 'No successful Android runner result'
PY

# The real SQLite suite covers reservations/refunds, filtering and durable
# identities; it uses its own temporary databases and does not clear app data.
adb shell am instrument -w -r -e class com.musicupdater.app.StoreInstrumentedTest,com.musicupdater.app.StoreSelectionInstrumentedTest,com.musicupdater.app.StoreJournalInstrumentedTest,com.musicupdater.app.DownloadHistoryInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/database-tests.txt
python3 - <<'PY'
from pathlib import Path
import re
text = Path('evidence/android/database-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
assert passed == 29, f'Expected 29 SQLite checks including billing history and categorized traffic, observed {passed}; see database-tests.txt'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(29 tests\)', text), 'No successful SQLite runner result'
PY

# Policy and migration assertions run against their own real SQLite databases.
adb shell am instrument -w -r -e class \
  com.musicupdater.app.CatalogPolicyInstrumentedTest,com.musicupdater.app.StoreMigrationInstrumentedTest,com.musicupdater.app.BotSnapshotInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/policy-migration-tests.txt
python3 - <<'PY'
from pathlib import Path
import re
text = Path('evidence/android/policy-migration-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
assert passed == 16, f'Expected 16 real catalogue-policy/migration/monthly-snapshot checks, observed {passed}'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(16 tests\)', text), 'No successful policy/migration runner result'
PY

# Android encodes original synthetic WAV as AAC64/AAC192; real decoders,
# content descriptors, index and reopened SQLite supply duplicate evidence.
adb shell am instrument -w -r -e class \
  com.musicupdater.app.AcousticFingerprintInstrumentedTest,com.musicupdater.app.DuplicateDetectorInstrumentedTest,com.musicupdater.app.AudioContentInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/acoustic-duplicate-tests.txt
python3 - <<'PY'
from pathlib import Path
import re
text = Path('evidence/android/acoustic-duplicate-tests.txt').read_text()
passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
assert passed == 8, f'Expected 4 acoustic, 3 duplicate-integration and 1 audio-only container checks, observed {passed}'
assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
assert re.search(r'OK \(8 tests\)', text), 'No successful acoustic/duplicate runner result'
PY

# Real MainActivity dispatch and foreground service, followed by a real
# one-time WorkManager automatic run. A localhost-only TLS server supplies
# generated WAV bytes; no external song/source is contacted and no production
# endpoint, trust policy or transport hook is changed.
adb shell am instrument -w -r -e class com.musicupdater.app.ManualUpdateInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/update-tests.txt
python3 - <<'PY'
from pathlib import Path
import json, os, re
def counts(filename, expected):
    text = Path('evidence/android', filename).read_text()
    passed = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text))
    ignored = len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: -3\s*$', text))
    assert passed == expected, f'Expected {expected} actual passes in {filename}, observed {passed}'
    assert ignored == 0, f'No applicable case may be skipped in {filename}'
    assert 'FAILURES!!!' not in text and 'INSTRUMENTATION_FAILED' not in text
    assert re.search(r'OK \(\d+ tests?\)', text), f'No successful runner result in {filename}'
    return passed, ignored
storage, storage_ignored = counts('storage-tests.txt', int(os.environ['MUSIC_UPDATER_STORAGE_EXPECTED']))
database, database_ignored = counts('database-tests.txt', 29)
policy, policy_ignored = counts('policy-migration-tests.txt', 16)
acoustic, acoustic_ignored = counts('acoustic-duplicate-tests.txt', 8)
updates, updates_ignored = counts('update-tests.txt', 11)
Path('evidence/android/counts.json').write_text(json.dumps({
    'sdk': 30, 'uiFlowPassed': 1, 'freshProcessRevocationPassed': 1,
    'storageAndCalendarPassed': storage, 'sqlitePassed': database,
    'catalogPolicyAndMigrationPassed': policy, 'acousticFingerprintPassed': 4, 'duplicateIntegrationPassed': 3, 'audioOnlyContainerPassed': 1,
    'actualUpdatePipelinePassed': updates, 'totalPassed': storage + database + policy + acoustic + updates + 2,
    'runnerReportedIgnored': storage_ignored + database_ignored + policy_ignored + acoustic_ignored + updates_ignored,
    'platformExcludedApi29OrEarlier': 1,
    'note': 'The legacy permission-denial case has maxSdkVersion29; all applicable cases must pass.'
}, indent=2))
PY

# Audit on a real Android SQLite engine and a real audio-file index.
adb shell am instrument -w -r -e class com.musicupdater.app.ReleaseAuditInstrumentedTest \
  com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/android/release-audit.txt
python3 - evidence/android/release-audit.txt <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text()
assert len(re.findall(r'(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$', text)) == 4, text[-1200:]
assert 'OK (4 tests)' in text and 'FAILURES!!!' not in text, text[-1200:]
PY
adb logcat -d -s MusicAudit:I | tee evidence/android/history-benchmark.txt
