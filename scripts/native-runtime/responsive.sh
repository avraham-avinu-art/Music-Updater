#!/usr/bin/env bash
set -euo pipefail
mkdir -p responsive
pkg=com.musicupdater.app
adb wait-for-device
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 0
adb shell wm size "$PIXELS"
adb shell wm density "$DENSITY"
adb shell settings put system font_scale "$SYSTEM_FONT"
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS; fi
adb shell cmd connectivity airplane-mode enable || true
adb shell svc wifi disable
adb shell svc data disable
adb shell am get-config > responsive/config.txt
adb shell wm size >> responsive/config.txt
adb shell wm density >> responsive/config.txt
adb shell am instrument -w -r -e class "$pkg.ResponsiveNativeInstrumentedTest" \
  -e widthDp "$WIDTH_DP" -e landscape "$LANDSCAPE" -e theme "$THEME" \
  -e textScale "$TEXT_SCALE" -e displayScale "$DISPLAY_SCALE" \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee responsive/result.txt
adb exec-out run-as "$pkg" tar -C files/responsive-evidence -cf - . > responsive/screens.tar || true
grep -E '^OK \(1 test[s]?\)' responsive/result.txt
