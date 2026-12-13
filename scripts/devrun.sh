#!/usr/bin/env bash
# For development: runs an ffmpeg / ffprobe command on the connected device headlessly and prints the log.
# It runs through instrumentation, so it does not disturb other apps in use (it even works while the screen is locked).
#
#   scripts/devrun.sh "ffmpeg -f lavfi -i testsrc2 -t 5 {cache}/out.mp4"
#   scripts/devrun.sh --install "ffmpeg -version"   # rebuild and reinstall the test APK first
#
# {cache} / {files} are replaced with the cache / files directory of the test APK.
# Choose the device with ANDROID_SERIAL.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PKG=dev.materialffmpeg.engine.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"

if [[ "${1:-}" == --install ]]; then
  shift
  (cd "$ROOT" && ./gradlew -q :core:engine:assembleDebugAndroidTest)
  adb install -r -t "$ROOT/core/engine/build/outputs/apk/androidTest/debug/engine-debug-androidTest.apk" > /dev/null
fi
cmd="$1"

adb logcat -c
# am instrument arguments are re-parsed by the shell on the device, so wrap them in single quotes
quoted="'${cmd//\'/\'\\\'\'}'"
adb shell am instrument -w -e class dev.materialffmpeg.engine.DevRunTest -e cmd "$quoted" "$RUNNER" > /dev/null || true
adb logcat -d -s MffDev:I MffEngine:* AndroidRuntime:E DEBUG:* | sed -E 's/^[0-9-]+ [0-9:.]+ +[0-9]+ +[0-9]+ //'
