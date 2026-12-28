set -euo pipefail
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode disable
adb shell svc wifi enable
bash scripts/qa/set-mobile-data.sh enable
adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
adb shell wm size 1080x2800
adb shell wm density 320
result=0
for mode in online offline; do
  if [[ $mode == offline ]]; then
    adb shell cmd connectivity airplane-mode enable
    adb shell svc wifi disable
    bash scripts/qa/set-mobile-data.sh disable
  fi
  sleep 6
  python3 scripts/qa/check-launcher-dialog.py "$mode-launcher"
  adb logcat -c
  # Preserve evidence while the activity is still running. Instrumentation
  # tears down its window before the shell can inspect a failed assertion.
  (
    for n in 1 2 3; do
      sleep 5
      adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|ANR in ' >"online/$mode-focus-$n.txt" || true
    done
  ) &
  observer=$!
  adb shell am instrument -w -r -e timing "$mode" -e class com.musicupdater.app.SearchTimingTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee "online/$mode.txt"
  wait "$observer"
  adb logcat -d -s NativeQA:I CatalogQA:I MusicUpdater:W
  if ! grep -E '^OK \(1 test\)' "online/$mode.txt"; then
    result=1
    cat online/"$mode"-focus-*.txt
    adb logcat -d -s ActivityManager:E AndroidRuntime:E >"online/$mode-errors.txt" || true
    adb exec-out screencap -p >"online/$mode-after-failure.png" || true
  fi
done
exit "$result"
