#!/usr/bin/env bash
# Validate the actual emulator image before launching QA. The APK is already compiled; do not install unrelated platform/preview SDK packages.
set -euo pipefail
api="$1"
target_type="$2"
[[ "$api" =~ ^[0-9]+$ ]]
[[ "$target_type" == default || "$target_type" == google_apis ]]
sdkmanager_bin="$(command -v sdkmanager || true)"
if [[ ! -x "$sdkmanager_bin" ]]; then
  sdkmanager_bin="$(find "$ANDROID_HOME/cmdline-tools" -type f -path '*/bin/sdkmanager' -print | sort -V | tail -n 1)"
fi
test -x "$sdkmanager_bin"
if [[ "${3:-}" == "--with-emulator" ]]; then
  # Diagnose corrupted emulator packages before starting the runtime tests.
  installed=false
  "$sdkmanager_bin" --licenses < <(yes) >"$RUNNER_TEMP/sdk-emulator-license.log" 2>&1 || true
  for attempt in 1 2 3; do
    log="$RUNNER_TEMP/sdk-emulator-$attempt.log"
    if "$sdkmanager_bin" --install emulator --channel=0 >"$log" 2>&1 &&
       ! grep -Eiq 'Error on ZipFile|error occurred while preparing SDK package|failed to install' "$log" &&
       "$ANDROID_HOME/emulator/emulator" -version >/dev/null 2>&1; then
      installed=true
      break
    fi
    cat "$log"
    if grep -Eiq 'HTTP (403|429)|rate limit|retry-after|license.*not accepted' "$log"; then
      echo "::error::SDK provider or license restriction"
      exit 1
    fi
    if [[ "$attempt" -lt 3 ]]; then sleep $((attempt*15)); fi
  done
  if [[ "$installed" != true ]]; then
    echo "::error::Emulator installation failed validation after bounded retries"
    exit 1
  fi
fi
target="$ANDROID_HOME/system-images/android-$api/$target_type/x86_64"
image="system-images;android-$api;$target_type;x86_64"
valid() {
  test -s "$target/system.img" && test -s "$target/package.xml"
}
for attempt in 1 2 3; do
  if valid; then
    echo "Verified Android emulator image for API $api ($target_type)"
    exit 0
  fi
  log="$RUNNER_TEMP/sdk-$api-$target_type-$attempt.log"
  # Match the standard Android emulator runner's SDK license setup before
  # installation; use process substitution so an early exit of yes cannot
  # incorrectly fail a successful sdkmanager operation under pipefail.
  if [[ "$attempt" -eq 1 ]]; then
    "$sdkmanager_bin" --licenses < <(yes) >"$RUNNER_TEMP/sdk-license-$api.log" 2>&1 || true
  fi
  "$sdkmanager_bin" --install "$image" --channel=0 >"$log" 2>&1 || true
  cat "$log"
  if valid; then exit 0; fi
  if grep -Eiq 'HTTP (403|429)|rate limit|retry-after|license.*not accepted' "$log"; then
    echo "::error::SDK provider or license restriction"
    exit 1
  fi
  if [[ "$attempt" -lt 3 ]]; then
    # Only discard packages found to be incomplete or damaged. Never alter
    # working SDK packages or attempt to evade access restrictions.
    if ! test -s "$target/system.img" || ! test -s "$target/package.xml"; then rm -rf "$target"; fi
    sleep $((attempt*15))
  fi
done
echo "::error::SDK installation failed validation after bounded retries"
exit 1
