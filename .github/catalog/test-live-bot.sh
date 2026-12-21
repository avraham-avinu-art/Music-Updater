#!/usr/bin/env bash
set -euo pipefail
adb shell am instrument -w -r -e class com.musicupdater.app.BotMediaInstrumentedTest com.musicupdater.app.test/androidx.test.runner.AndroidJUnitRunner | tee online/shirbot.txt
grep -E '^OK \(1 test\)' online/shirbot.txt
adb logcat -d -s MusicUpdaterQA:I | grep SHIRBOT_MEDIA
