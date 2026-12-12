#!/usr/bin/env bash
# 開発用: 接続中の端末で ffmpeg / ffprobe コマンドを「画面を出さずに」実行し、ログを表示する。
# instrumentation で動かすので、端末で他のアプリを使っていても邪魔しない (画面ロック中でも動く)。
#
#   scripts/devrun.sh "ffmpeg -f lavfi -i testsrc2 -t 5 {cache}/out.mp4"
#   scripts/devrun.sh --install "ffmpeg -version"   # テスト APK をビルドして入れ直してから実行
#
# {cache} / {files} はテスト APK のキャッシュ / ファイルディレクトリに置き換わる。
# 端末は ANDROID_SERIAL で指定する。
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
# am instrument の引数は端末側のシェルで再解釈されるので、シングルクォートで包む
quoted="'${cmd//\'/\'\\\'\'}'"
adb shell am instrument -w -e class dev.materialffmpeg.engine.DevRunTest -e cmd "$quoted" "$RUNNER" > /dev/null || true
adb logcat -d -s MffDev:I MffEngine:* AndroidRuntime:E DEBUG:* | sed -E 's/^[0-9-]+ [0-9:.]+ +[0-9]+ +[0-9]+ //'
