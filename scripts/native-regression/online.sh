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
bash scripts/qa/set-mobile-data.sh enable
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
# Match the complete test manifest, not an obsolete hard-coded count.
source=Path("app/src/androidTest/java/com/musicupdater/app/NativeOnlinePipelineInstrumentedTest.java").read_text()
expected=set(re.findall(r"@Test\s+public\s+void\s+(\w+)\s*\(",source))
passed=[]
current=None
for line in s.splitlines():
    if line.startswith("INSTRUMENTATION_STATUS: test="):
        current=line.split("=",1)[1].strip()
    if line.strip()=="INSTRUMENTATION_STATUS_CODE: 0":
        assert current is not None,"Missing completed test identity"
        passed.append(current)
        current=None
assert expected and len(passed)==len(expected) and set(passed)==expected,(expected,passed)
assert f"OK ({len(expected)} tests)" in s, "Missing successful instrumentation summary"
assert not re.search(r"(?m)^INSTRUMENTATION_STATUS_CODE: -[1234]\s*$",s), "Failed or skipped native online test"
assert "FAILURES!!!" not in s and "INSTRUMENTATION_FAILED" not in s
PY

if grep -q 'benchmarkSerialTransferPolicy' app/src/androidTest/java/com/musicupdater/app/NativeOnlinePipelineInstrumentedTest.java; then
# Preserve actual device metrics in the job log and fail if the comparative
# fixtures did not run. No assertion of a universal wall-clock speedup.
adb logcat -d -s MusicUpdaterQA:I > online/performance.txt
python3 - <<'PY'
import re
from pathlib import Path
s=Path('online/performance.txt').read_text()
rows=re.findall(r'TRANSFER_BENCH limit=([12]) elapsed_ms=(\d+) bytes=(\d+) peak=(\d+) integrity=PASS',s)
assert len(rows)==2,rows
m={int(limit):(int(ms),int(n),int(peak)) for limit,ms,n,peak in rows}
assert set(m)=={1,2} and m[1][1]==m[2][1]>0 and m[1][2]==1 and m[2][2]==2,m
assert m[1][0]>0 and m[2][0]>0,m
resumes=re.findall(r'RESUME changed=(true|false) received=(\d+) baseline_full_retry=(\d+)',s)
assert len(resumes)==2,resumes
r={changed:(int(received),int(full)) for changed,received,full in resumes}
assert set(r)=={'true','false'} and r['false'][1]-r['false'][0]==32768 and r['true'][1]==r['true'][0],r
for line in s.splitlines():
    if re.search(r'TRANSFER_BENCH|RESUME changed=|PARALLEL_TRANSFER',line):print(line)
print('TRANSFER_POLICY_COMPARISON serial_ms=%d paired_ms=%d bytes=%d' %(m[1][0],m[2][0],m[1][1]))
PY
fi
