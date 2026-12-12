#!/usr/bin/env bash
# Docker の中で build.sh を実行する (引数はそのまま build.sh に渡す)。
#   ./docker-build.sh --abi arm64-v8a
# コンテナ内のパスは /work/... なので、ホストのユーザー名などがバイナリに残らない。
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
# shellcheck source=versions.sh
source "$HERE/versions.sh"

NDK_HOST="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/$NDK_VERSION}"
[[ -d "$NDK_HOST" ]] || { echo "NDK $NDK_VERSION not found: $NDK_HOST" >&2; exit 1; }

IMAGE=material-ffmpeg-build
docker build -q -t "$IMAGE" "$HERE" > /dev/null
docker run --rm -u "$(id -u):$(id -g)" \
  -e HOME=/tmp -e JOBS="${JOBS:-$(nproc)}" \
  -v "$ROOT:/work" -v "$NDK_HOST:/opt/ndk:ro" \
  "$IMAGE" ./build.sh "$@"
