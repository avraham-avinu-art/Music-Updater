#!/usr/bin/env bash
# Validate the actual platform and emulator image before launching QA.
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
platform="$ANDROID_HOME/platforms/android-$api"
target="$ANDROID_HOME/system-images/android-$api/$target_type/x86_64"
image="system-images;android-$api;$target_type;x86_64"
valid() {
  test -s "$platform/android.jar" && test -s "$platform/package.xml" &&
    test -s "$target/system.img" && test -s "$target/package.xml" &&
    unzip -tq "$platform/android.jar" >/dev/null
}
for attempt in 1 2 3; do
  if valid; then
    echo "Verified Android SDK platform and emulator image for API $api ($target_type)"
    exit 0
  fi
  log="$RUNNER_TEMP/sdk-$api-$target_type-$attempt.log"
  "$sdkmanager_bin" --install "platforms;android-$api" "$image" --channel=0 >"$log" 2>&1 || true
  cat "$log"
  if valid; then exit 0; fi
  if grep -Eiq 'HTTP (403|429)|rate limit|retry-after|license.*not accepted' "$log"; then
    echo "::error::SDK provider or license restriction"
    exit 1
  fi
  if [[ "$attempt" -lt 3 ]]; then
    # Only discard packages found to be incomplete or damaged. Never alter
    # working SDK packages or attempt to evade access restrictions.
    if ! test -s "$platform/android.jar" || ! unzip -tq "$platform/android.jar" >/dev/null; then rm -rf "$platform"; fi
    if ! test -s "$target/system.img" || ! test -s "$target/package.xml"; then rm -rf "$target"; fi
    sleep $((attempt*15))
  fi
done
echo "::error::SDK installation failed validation after bounded retries"
exit 1
