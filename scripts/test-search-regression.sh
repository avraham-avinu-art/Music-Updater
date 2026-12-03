#!/usr/bin/env bash
set -euo pipefail
mkdir -p evidence
adb install -r search-qa/app-debug.apk
adb install -r search-qa/app-debug-androidTest.apk
if [ "$1" = "35" ]; then adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS; fi
adb shell wm size 720x1440
adb shell wm density 320
adb shell settings put system font_scale 1.3
adb logcat -c
adb shell am instrument -w -r -e class 'com.musicupdater.app.ManualUpdateInstrumentedTest#independentNameAndDateSearchKeepTheirOwnMembershipAndSaveToTheCorrectFolders,com.musicupdater.app.ManualUpdateInstrumentedTest#searchDuplicateNeedsAnExactOneShotDecisionBeforeAnyAudioAndForcePreservesTheOriginal' com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/search-tests.txt
adb logcat -d > evidence/logcat.txt
adb exec-out run-as com.musicupdater.app tar -C files -cf - native-qa > evidence/native-qa.tar || true
python3 -c 'import re,pathlib; s=pathlib.Path("evidence/search-tests.txt").read_text(); assert len(re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$",s))==2 and "OK (2 tests)" in s and "FAILURES!!!" not in s, s[-2000:]'
