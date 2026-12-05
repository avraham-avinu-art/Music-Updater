#!/usr/bin/env bash
set -euo pipefail
package=com.musicupdater.app
out=metrics
mkdir -p "$out"
adb shell getprop ro.build.version.sdk > "$out/api.txt"
adb shell getprop ro.build.version.release > "$out/android.txt"
adb shell cat /proc/meminfo > "$out/device-memory.txt"

capture() {
  local scenario="$1" stage="$2" dir="$out/$1/$2" pid
  mkdir -p "$dir"
  adb shell ps -A -o PID,NAME | tr -d '\r' > "$dir/processes.txt"
  adb shell dumpsys activity processes > "$dir/activity-processes.txt"
  adb shell dumpsys activity services com.android.webview > "$dir/webview-services.txt"
  pid=$(adb shell pidof "$package" | tr -d '\r' | cut -d' ' -f1)
  if [[ -n "$pid" ]]; then
    adb shell dumpsys meminfo "$pid" > "$dir/main.txt"
  else
    echo "Application process absent" > "$dir/main.txt"
  fi
  while read -r pid name; do
    if [[ "$name" == *sandboxed_process* ]] && ! grep -Eq "^ *$pid " "$out/$scenario/pre-processes.txt"; then
      adb shell dumpsys meminfo "$pid" > "$dir/renderer-$pid.txt" || true
    fi
  done < "$dir/processes.txt"
  adb shell top -b -n 3 -d 1 > "$dir/top.txt"
  adb shell dumpsys cpuinfo > "$dir/cpuinfo.txt"
}

run_case() {
  local scenario="$1" activity="$2" mode="$3"
  mkdir -p "$out/$scenario"
  adb shell am force-stop "$package"
  adb shell pm clear "$package"
  adb shell svc wifi enable
  adb shell svc data enable
  sleep 5
  adb shell ps -A -o PID,NAME | tr -d '\r' > "$out/$scenario/pre-processes.txt"
  adb logcat -c
  adb shell am start -W -n "$package/$activity" --es mode "$mode" | tee "$out/$scenario/start.txt"
  sleep 30
  if [[ "$activity" == .IdleProbeActivity ]]; then
    adb logcat -d -s IdleProbe:I > "$out/$scenario/ready.txt"
    grep -q "READY mode=$mode" "$out/$scenario/ready.txt"
    if grep -q "FAILED mode=" "$out/$scenario/ready.txt"; then exit 1; fi
  fi
  capture "$scenario" visible
  adb shell svc wifi disable
  adb shell svc data disable
  sleep 30
  adb shell dumpsys connectivity > "$out/$scenario/offline-connectivity.txt"
  capture "$scenario" offline
  adb shell input keyevent KEYCODE_HOME
  sleep 30
  capture "$scenario" background
}
adb install -r deliver/normal.apk
run_case web .MainActivity bare
run_case native-bare .IdleProbeActivity bare
run_case native-store .IdleProbeActivity store
run_case native-current-page .IdleProbeActivity page
adb shell am force-stop "$package"
adb install -r deliver/no-work.apk
run_case native-no-work .IdleProbeActivity bare
python3 scripts/idle-runtime/summary.py "$out" | tee "$out/summary.txt"
adb shell am force-stop "$package"
