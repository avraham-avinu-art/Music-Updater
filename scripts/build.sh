#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug
printf '%s\n' "APK: app/build/outputs/apk/debug/app-debug.apk"
