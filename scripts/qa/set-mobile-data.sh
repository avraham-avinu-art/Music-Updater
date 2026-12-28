#!/usr/bin/env bash
# Emulator telephony can restart during airplane mode changes. Retry only
# the missing phone service, never an instrumentation test or its assertions.
set -euo pipefail
case ${1:-} in enable|disable) ;; *) exit 2 ;; esac
for attempt in {1..11}; do
  if output=$(adb shell svc data "$1" 2>&1); then
    rc=0
  else
    rc=$?
  fi
  if [[ -n $output ]]; then printf '%s\n' "$output" >&2; fi
  if [[ $output != *"Can't find service: phone"* ]]; then exit "$rc"; fi
  if (( attempt == 11 )); then exit 20; fi
  sleep 2
done
