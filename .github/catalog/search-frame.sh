set -euo pipefail
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd connectivity airplane-mode disable
adb shell svc wifi enable
adb shell svc data enable
adb shell pm grant com.musicupdater.app android.permission.POST_NOTIFICATIONS
adb shell wm size 1080x2800
adb shell wm density 320
result=0
for mode in online offline; do
  if [[ $mode == offline ]]; then
    adb shell cmd connectivity airplane-mode enable
    adb shell svc wifi disable
    adb shell svc data disable
  fi
  sleep 6
  adb logcat -c
  if [[ $mode == online ]]; then
    (
      for j in {1..90}; do if adb logcat -d -s NativeQA:I | grep -q "online firstFrameMs"; then break; fi; sleep 1; done
      for i in {1..90}; do
        p=$(adb shell pidof com.musicupdater.app | tr -d '\r') || true
        if [[ $p =~ ^[0-9]+$ ]]; then break; fi
        sleep .5
      done
      adb forward tcp:8712 jdwp:$p
      { for i in {1..95}; do sleep 1; echo suspend; echo 'where all'; echo resume; done; echo exit; } | jdb -attach localhost:8712 > /tmp/thread208 || true
    ) &
    sample=$!
  fi

  adb shell am instrument -w -r -e timing "$mode" -e class com.musicupdater.app.SearchTimingTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee "online/$mode.txt"
  if [[ $mode == online ]]; then
    wait "$sample" || true
    head -4 /tmp/thread208
    grep 'SourceRepository\.' /tmp/thread208 |sort|uniq -c|sort -nr|head -50 || true
    gzip -c /tmp/thread208 >online/threads.gz
  fi
  adb logcat -d -s NativeQA:I CatalogQA:I MusicUpdater:W
  grep -E '^OK \(1 test\)' "online/$mode.txt" || result=1
done
exit "$result"
