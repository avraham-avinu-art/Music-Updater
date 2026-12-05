#!/usr/bin/env bash
set -euo pipefail
mkdir -p metrics
adb root
adb wait-for-device
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install deliver/previous.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS; fi
adb shell am start -W -n com.musicupdater.app/.MainActivity
sleep 6
python3 scripts/test-upgrade-data.py seed | tee metrics/seed-data.txt
python3 scripts/seed-catalog-upgrade.py seed deliver/previous.apk | tee metrics/seed-archive.txt
python3 scripts/native-upgrade/seed-history.py seed
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
adb install -r deliver/current.apk
adb shell am start -W -n com.musicupdater.app/.MainActivity
sleep 6
python3 scripts/native-upgrade/measure.py
adb shell dumpsys jobscheduler > metrics/jobscheduler.txt
grep -F 'com.musicupdater.app' metrics/jobscheduler.txt
adb shell dumpsys activity services com.musicupdater.app > metrics/services.txt
python3 scripts/test-upgrade-data.py verify | tee metrics/verify-data.txt
python3 scripts/seed-catalog-upgrade.py verify deliver/current.apk | tee metrics/verify-archive.txt
python3 scripts/native-upgrade/seed-history.py verify | tee metrics/verify-history.txt
