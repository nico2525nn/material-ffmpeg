#!/usr/bin/env bash
# Builds FFmpeg and its external libraries for Android as static libraries, turns fftools
# (ffmpeg / ffprobe) into relocatable objects that can be called as functions, and writes them
# to native/prebuilt/<abi>/.
#
# Usage (normally run through docker-build.sh):
#   ./build.sh [--abi arm64-v8a|x86_64|all] [--flavor lgpl|gpl] [--clean] [--clean-deps] [--no-deps]
#              [--allow-missing]
#
# What changed (versions, recipes, patches, options, NDK, API level) is rebuilt automatically.
#   --clean          rebuild FFmpeg anyway
#   --clean-deps     rebuild the external libraries too
#   --allow-missing  go on without the external libraries that fail to build (only for trying out recipes)
#   --no-deps        build FFmpeg only, without external libraries
#
# Requires: Android NDK, make, pkg-config, curl, cmake, ninja, meson, nasm, autotools (see the Dockerfile)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
# shellcheck source=versions.sh
source "$HERE/versions.sh"
# shellcheck source=deps.sh
source "$HERE/deps.sh"

ABIS="arm64-v8a x86_64"
FLAVOR="gpl"
CLEAN=0
CLEAN_DEPS=0
WITH_DEPS=1
ALLOW_MISSING=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --abi) shift; [[ "$1" == all ]] || ABIS="$1" ;;
    --flavor) shift; FLAVOR="$1" ;;
    --clean) CLEAN=1 ;;
    --clean-deps) CLEAN=1; CLEAN_DEPS=1 ;;
    --no-deps) WITH_DEPS=0 ;;
    --allow-missing) ALLOW_MISSING=1 ;;
    -h|--help) sed -n 2,16p "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done
[[ "$FLAVOR" == gpl || "$FLAVOR" == lgpl ]] || { echo "flavor must be lgpl|gpl" >&2; exit 2; }

NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/$NDK_VERSION}"
[[ -d "$NDK" ]] || { echo "NDK not found: $NDK" >&2; exit 1; }
# The version ends up in BUILDINFO and in the notices, so it has to be the real one
NDK_FOUND="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties")"
[[ "$NDK_FOUND" == "$NDK_VERSION" ]] || { echo "NDK $NDK_VERSION is required, but $NDK is $NDK_FOUND" >&2; exit 1; }
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
JOBS="${JOBS:-$(nproc)}"

CACHE="$HERE/.cache"
SRC_DIR="$CACHE/src/ffmpeg-$FFMPEG_VERSION"
OUT_ROOT="$ROOT/native/prebuilt"

log() { printf '\033[1;36m==> %s\033[0m\n' "$*"; }

fetch_ffmpeg() {
  mkdir -p "$CACHE/src"
  local tarball="$CACHE/src/ffmpeg-$FFMPEG_VERSION.tar.xz"
  if [[ ! -f "$tarball" ]]; then
    log "download FFmpeg $FFMPEG_VERSION"
    curl -sSfL "$FFMPEG_URL" -o "$tarball"
  fi
  echo "$FFMPEG_SHA256  $tarball" | sha256sum -c --quiet

  # Apply patches/ffmpeg/*.patch. Re-extract when the patches change
  local patches=("$HERE"/patches/ffmpeg/*.patch) stamp
  stamp=$(cat "${patches[@]}" 2>/dev/null | sha256sum | cut -d' ' -f1)
  if [[ ! -d "$SRC_DIR" || "$(cat "$SRC_DIR/.mff-patches" 2>/dev/null)" != "$stamp" ]]; then
    rm -rf "$SRC_DIR"
    tar -C "$CACHE/src" -xf "$tarball"
    local p
    for p in "${patches[@]}"; do
      [[ -f "$p" ]] || continue
      log "patch: $(basename "$p")"
      patch -d "$SRC_DIR" -p1 --quiet < "$p"
    done
    echo "$stamp" > "$SRC_DIR/.mff-patches"
  fi
}

# $1 = abi
build_abi() {
  local abi="$1" arch cpu triple
  case "$abi" in
    arm64-v8a) arch=aarch64; cpu=armv8-a; triple=aarch64-linux-android ;;
    x86_64)    arch=x86_64;  cpu=x86-64;  triple=x86_64-linux-android ;;
    *) echo "unsupported abi: $abi" >&2; exit 2 ;;
  esac
  local extra_conf=()
  [[ "$arch" == x86_64 ]] && ! command -v nasm >/dev/null && {
    extra_conf+=(--disable-x86asm); log "nasm not found: x86_64 asm disabled"; }

  local deps_prefix="$CACHE/deps/$abi"
  if [[ $CLEAN_DEPS == 1 ]]; then rm -rf "$deps_prefix" "$CACHE/depbuild/$abi"; fi
  DEPS_ENABLED=()
  if [[ $WITH_DEPS == 1 ]]; then
    deps_select
    deps_build_all "$abi"
    local d flag
    for d in "${DEPS_ENABLED[@]}"; do
      flag="$(dep_ffmpeg_flag "$d")"
      # shellcheck disable=SC2206
      [[ -n "$flag" ]] && extra_conf+=($flag)
    done
  fi
  # Do not carry the external libraries' environment (CC, ...) into FFmpeg's configure
  unset CC CXX AR RANLIB NM STRIP LD CFLAGS CXXFLAGS LDFLAGS

  local build="$CACHE/build/$FLAVOR/$abi"
  local out="$OUT_ROOT/$abi"
  # make goes by timestamps, and freshly extracted sources are older than the objects of the last build
  local key
  key="$(printf '%s\n' "$FFMPEG_SHA256" "$(cat "$SRC_DIR/.mff-patches")" "$NDK_VERSION" "$ANDROID_API" "$FLAVOR" \
    "${extra_conf[*]}" "${DEPS_KEY:-}" "$(declare -f build_abi)" | sha256sum | cut -d' ' -f1)"
  if [[ $CLEAN == 1 || "$(cat "$build/.mff-key" 2>/dev/null)" != "$key" ]]; then rm -rf "$build"; fi
  mkdir -p "$build" "$out" "$deps_prefix/lib/pkgconfig"

  # Keep absolute paths of the build environment out of the binaries (configuration string, __FILE__):
  # call the compilers through wrappers on PATH and rewrite paths with -ffile-prefix-map
  local wrap="$CACHE/wrap/$abi"
  mkdir -p "$wrap"
  local cc="mff-${triple}-clang"
  for kind in clang clang++; do
    cat > "$wrap/mff-${triple}-${kind}" <<WRAP
#!/bin/sh
exec "$TC/bin/${triple}${ANDROID_API}-${kind}" -ffile-prefix-map="$SRC_DIR"=ffmpeg -ffile-prefix-map="$build"=build -ffile-prefix-map="$CACHE"=. "\$@"
WRAP
    chmod +x "$wrap/mff-${triple}-${kind}"
  done
  export PATH="$wrap:$TC/bin:$PATH"

  local license_conf=(--enable-version3)
  [[ "$FLAVOR" == gpl ]] && license_conf+=(--enable-gpl)

  log "[$abi/$FLAVOR] configure"
  (
    cd "$build"
    export PKG_CONFIG_LIBDIR="$deps_prefix/lib/pkgconfig"
    "$SRC_DIR/configure" \
      --prefix=/usr/local \
      --target-os=android --arch="$arch" --cpu="$cpu" \
      --enable-cross-compile \
      --cc="$cc" --cxx="${cc}++" \
      --ar=llvm-ar --nm=llvm-nm --ranlib=llvm-ranlib --strip=llvm-strip \
      --pkg-config=pkg-config --pkg-config-flags=--static \
      --enable-pic --enable-static --disable-shared \
      --enable-jni --enable-mediacodec \
      --disable-vulkan \
      --disable-ffplay --disable-doc \
      --extra-cflags="-O3 -ffunction-sections -fdata-sections -I$deps_prefix/include" \
      --extra-ldflags="-L$deps_prefix/lib" \
      --extra-libs="-lc++_static -lc++abi -lm" \
      "${license_conf[@]}" "${extra_conf[@]}" \
      > configure.log 2>&1 || { tail -40 configure.log; tail -60 ffbuild/config.log; exit 1; }
  )

  log "[$abi/$FLAVOR] make -j$JOBS"
  make -C "$build" -j"$JOBS" > "$build/make.log" 2>&1 || { tail -40 "$build/make.log"; exit 1; }
  rm -rf "$build/install"
  make -C "$build" install DESTDIR="$build/dest" > /dev/null
  mv "$build/dest/usr/local" "$build/install" && rm -rf "$build/dest"

  echo "$key" > "$build/.mff-key"
  log "[$abi/$FLAVOR] package"
  package "$abi" "$build" "$out" "$deps_prefix"
}

# Merges the fftools objects into one relocatable object per tool.
# - renames main to <tool>_main
# - localizes every symbol except <tool>_main (avoids clashes such as cmdutils between ffmpeg and ffprobe)
package() {
  local abi="$1" build="$2" out="$3" deps_prefix="$4"
  local ld="$TC/bin/ld.lld" objcopy="$TC/bin/llvm-objcopy"

  rm -rf "$out/include" "$out/lib" "$out/fftools"
  mkdir -p "$out/lib" "$out/fftools"
  cp -r "$build/install/include" "$out/include"
  cp "$build/install/lib/"*.a "$out/lib/"
  # Static libraries of the external libraries (except the empty pthread / rt stubs)
  find "$deps_prefix/lib" -maxdepth 1 -name '*.a' ! -name libpthread.a ! -name librt.a ! -name libstdc++.a \
    -exec cp {} "$out/lib/" \;

  for tool in ffmpeg ffprobe; do
    # Take the actual object list from FFmpeg's Makefile
    local objs list=()
    objs=$(make -s -C "$build" -f Makefile -f "$HERE/print-var.mk" "print-OBJS-$tool")
    for o in $objs; do list+=("$build/$o"); done
    "$ld" -r -o "$out/fftools/$tool.o" "${list[@]}"
    "$objcopy" --redefine-sym "main=${tool}_main" "$out/fftools/$tool.o"
    "$objcopy" --keep-global-symbol="${tool}_main" "$out/fftools/$tool.o"
  done

  # Libraries the app needs at link time (like Libs.private of pkg-config),
  # excluding libav* itself, the C++ runtime (provided by c++_static in AGP) and what bionic includes
  PKG_CONFIG_LIBDIR="$build/install/lib/pkgconfig:$deps_prefix/lib/pkgconfig" \
    pkg-config --static --libs-only-l libavdevice libavfilter libavformat libavcodec \
      libswresample libswscale libavutil \
    | tr ' ' '\n' | command grep -E '^-l' \
    | command grep -vE '^-l(avdevice|avfilter|avformat|avcodec|swresample|swscale|avutil|pthread|rt|c\+\+_static|c\+\+abi|c\+\+|stdc\+\+|gcc|gcc_s|c|dl)$' \
    | awk '!seen[$0]++' | tr '\n' ' ' > "$out/link-libs.txt"

  {
    echo "ffmpeg=$FFMPEG_VERSION"
    echo "flavor=$FLAVOR"
    echo "ndk=$NDK_VERSION"
    echo "api=$ANDROID_API"
    echo "deps=${DEPS_ENABLED[*]:-}"
    local d
    for d in "${DEPS_ENABLED[@]:-}"; do [[ -z "$d" ]] || echo "$d=$(dep_source "$d")"; done
  } > "$out/BUILDINFO"
  log "[$abi/$FLAVOR] done -> $out"
  log "  link: $(cat "$out/link-libs.txt")"
}

# The sources are shared, so builds of several ABIs at the same time take turns here
mkdir -p "$CACHE/src"
( flock 9; fetch_ffmpeg ) 9> "$CACHE/src/.lock"
for abi in $ABIS; do
  build_abi "$abi"
done
