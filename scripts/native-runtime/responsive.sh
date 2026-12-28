#!/usr/bin/env bash
set -euo pipefail
mkdir -p responsive
# Stream stage evidence even if an older emulator kills an adb subprocess.
set -x
trap 'rc=$?; if [ "$rc" -ne 0 ]; then adb logcat -d > responsive/failure-logcat.txt 2>&1 || true; adb shell dumpsys window > responsive/failure-windows.txt 2>&1 || true; adb exec-out screencap -p > responsive/failure-screen.png 2>/dev/null || true; adb shell dumpsys connectivity > responsive/failure-connectivity.txt 2>&1 || true; fi' EXIT
pkg=com.musicupdater.app
adb wait-for-device
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 0
adb shell wm size "$PIXELS"
adb shell wm density "$DENSITY"
adb shell settings put system font_scale "$SYSTEM_FONT"
adb shell svc power stayon true
for attempt in $(seq 1 5); do
  adb shell input keyevent KEYCODE_WAKEUP || true
  adb shell wm dismiss-keyguard || true
  if adb shell dumpsys power | grep -E "mWakefulness=Awake|Display Power: state=ON" >/dev/null; then break; fi
  sleep 2
done
adb shell dumpsys power | grep -E "mWakefulness=Awake|Display Power: state=ON"
adb install -r deliver/native-debug.apk
adb install -r deliver/native-tests.apk
# Exercise a populated browser on the shortest disposable CI emulator.
if [[ "$PIXELS" == 480x640 && "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 30 ]]; then
  adb shell appops set --uid "$pkg" MANAGE_EXTERNAL_STORAGE allow
  adb shell mkdir -p /sdcard/Music/ /sdcard/Download/ /sdcard/Podcasts/
fi
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS; fi
sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
# Do not use protected broadcasts on old Android versions. Disable the
# transports with their supported shell services and allow async transitions.
if [ "$sdk" -ge 29 ]; then
  adb shell cmd connectivity airplane-mode enable
  sleep 2
fi
adb shell svc wifi disable
bash scripts/qa/set-mobile-data.sh disable
for attempt in $(seq 1 30); do
  adb shell dumpsys connectivity > responsive/connectivity.txt
  if ! grep -E "Active default network: [0-9]+" responsive/connectivity.txt; then break; fi
  if [ "$attempt" -eq 10 ]; then
    adb shell svc wifi disable
    bash scripts/qa/set-mobile-data.sh disable
  fi
  sleep 2
done
# Instrumentation verifies the app's actual offline state as well. No false pass
# based solely on the shell command returning successfully.
adb shell am get-config > responsive/config.txt
adb shell wm size >> responsive/config.txt
adb shell wm density >> responsive/config.txt
adb shell am instrument -w -r -e class "$pkg.ResponsiveNativeInstrumentedTest" \
  -e widthDp "$WIDTH_DP" -e landscape "$LANDSCAPE" -e theme "$THEME" \
  -e textScale "$TEXT_SCALE" -e displayScale "$DISPLAY_SCALE" \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee responsive/result.txt
adb exec-out run-as "$pkg" tar -C files/responsive-evidence -cf - . > responsive/screens.tar || true
# Require all four regressions and a successful summary matching the runner's total.
total=$(sed -n 's/^INSTRUMENTATION_STATUS: numtests=\([0-9]*\)[[:space:]]*$/\1/p' responsive/result.txt | sort -u)
[[ "$total" =~ ^[0-9]+$ && "$total" -ge 4 ]]
grep -Eq "^OK [(]${total} tests[)][[:space:]]*$" responsive/result.txt
for method in resultMetadataOmitsUnknownAndApproximateMarkers nearlyCompleteSizeSummaryOmitsOnlyOneMissingFromLargeList compactDialogAndDropdownWidthRules nativeScreensAdaptToRealWindowAndTextScale; do
  grep -Eq "^INSTRUMENTATION_STATUS: test=${method}[[:space:]]*$" responsive/result.txt
done
grep -Eq '^INSTRUMENTATION_CODE: -1[[:space:]]*$' responsive/result.txt
if grep -Eq '^INSTRUMENTATION_STATUS_CODE: -(1|2)[[:space:]]*$|^FAILURES!!!' responsive/result.txt; then
  echo "Instrumentation reported a failed test" >&2
  exit 1
fi
