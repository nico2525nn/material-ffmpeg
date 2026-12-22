# shellcheck shell=bash
# Build recipes for the external libraries. Sourced by build.sh.
# Everything is installed into $CACHE/deps/<abi> as static libraries (PIC).
#
# Expected variables: CACHE, TC, NDK, ANDROID_API, JOBS, FLAVOR

# --- Toolchain ---------------------------------------------------------------

# -O2 makes the libraries smaller, and most run as fast as with -O3. These were 2-4% slower on a phone, so they keep -O3
DEPS_O3=(x264 vvenc libwebp)

# $1 = abi, $2 = name of the library (optional)
deps_env() {
  DEP_ABI="$1"
  DEP_OPT=2
  [[ " ${DEPS_O3[*]} " == *" ${2:-} "* ]] && DEP_OPT=3
  case "$DEP_ABI" in
    arm64-v8a) DEP_TRIPLE=aarch64-linux-android; DEP_CPU=aarch64 ;;
    x86_64)    DEP_TRIPLE=x86_64-linux-android;  DEP_CPU=x86_64 ;;
  esac
  PREFIX="$CACHE/deps/$DEP_ABI"
  DEP_BUILD_ROOT="$CACHE/depbuild/$DEP_ABI"
  mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include" "$DEP_BUILD_ROOT"

  export CC="$TC/bin/${DEP_TRIPLE}${ANDROID_API}-clang"
  export CXX="$TC/bin/${DEP_TRIPLE}${ANDROID_API}-clang++"
  export AR="$TC/bin/llvm-ar" RANLIB="$TC/bin/llvm-ranlib" NM="$TC/bin/llvm-nm"
  export STRIP="$TC/bin/llvm-strip" LD="$TC/bin/ld.lld"
  DEP_CFLAGS="-O$DEP_OPT -fPIC -ffunction-sections -fdata-sections -ffile-prefix-map=$CACHE=."
  export CFLAGS="$DEP_CFLAGS" CXXFLAGS="$DEP_CFLAGS"
  export LDFLAGS="-L$PREFIX/lib"
  export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
  unset PKG_CONFIG_PATH

  # The NDK zlib (a system library) has no .pc, so provide one (freetype2.pc and others Require: zlib)
  [[ -f "$PREFIX/lib/pkgconfig/zlib.pc" ]] || cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<'PC'
Name: zlib
Description: zlib (Android NDK system library)
Version: 1.3.1
Libs: -lz
Cflags:
PC

  # bionic has pthread / rt inside libc, but some builds ask for -lpthread, so put empty stand-ins in place.
  # FFmpeg's configure asks for -lstdc++ directly for snappy / chromaprint (the real one is linked through c++_static)
  for stub in pthread rt stdc++; do
    [[ -f "$PREFIX/lib/lib$stub.a" ]] || "$AR" rcs "$PREFIX/lib/lib$stub.a"
  done
}

# Prints "url sha256" of a library. $1 = name
dep_source() {
  local entry
  for entry in "${DEPS_SOURCES[@]}"; do
    local name url sha
    read -r name url sha <<< "$entry"
    [[ "$name" == "$1" ]] && { echo "$url $sha"; return; }
  done
  echo "unknown dep: $1" >&2
  return 1
}

# Extracts the source and sets DEP_SRC to its directory (always extracts fresh)
# $1 = name
dep_unpack() {
  local name="$1" source url sha tarball
  source="$(dep_source "$name")"
  read -r url sha <<< "$source"
  tarball="$CACHE/src/$name-$(basename "$url")"
  [[ -s "$tarball" ]] || curl -sSfL --retry 3 -o "$tarball" "$url"
  echo "$sha  $tarball" | sha256sum -c --quiet
  local dest="$DEP_BUILD_ROOT/$name"
  rm -rf "$dest" && mkdir -p "$dest"
  tar -C "$dest" -xf "$tarball"
  DEP_SRC="$(find "$dest" -mindepth 1 -maxdepth 1 -type d | head -1)"
}

dep_cmake() {  # $1 = source dir, $2 = build dir, rest = cmake args
  local src="$1" build="$2"; shift 2
  cmake -S "$src" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$DEP_ABI" -DANDROID_PLATFORM="$ANDROID_API" -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS_RELEASE="-O$DEP_OPT -DNDEBUG" -DCMAKE_CXX_FLAGS_RELEASE="-O$DEP_OPT -DNDEBUG" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_PREFIX_PATH="$PREFIX" -DCMAKE_FIND_ROOT_PATH="$PREFIX" \
    -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_C_FLAGS="$DEP_CFLAGS" -DCMAKE_CXX_FLAGS="$DEP_CFLAGS" \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    "$@"
}

dep_cmake_install() {  # $1 = source, rest = cmake args
  local src="$1"; shift
  dep_cmake "$src" "$src/_build" "$@"
  cmake --build "$src/_build" -j "$JOBS"
  cmake --install "$src/_build"
}

dep_meson_install() {  # $1 = source, rest = meson args
  local src="$1"; shift
  cat > "$src/cross.ini" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkg-config = 'pkg-config'
nasm = 'nasm'

[host_machine]
system = 'android'
cpu_family = '$DEP_CPU'
cpu = '$DEP_CPU'
endian = 'little'

[built-in options]
c_args = [$(printf "'%s', " $DEP_CFLAGS)]
cpp_args = [$(printf "'%s', " $DEP_CFLAGS)]
EOF
  meson setup "$src/_build" "$src" --cross-file "$src/cross.ini" \
    --prefix "$PREFIX" --libdir lib --buildtype release -Doptimization="$DEP_OPT" \
    --default-library static -Db_staticpic=true "$@"
  ninja -C "$src/_build" -j "$JOBS" install
}

dep_autotools_install() {  # $1 = source, rest = configure args
  local src="$1"; shift
  # Old config.sub may not know *-linux-android, so replace it
  find "$src" -name config.sub -exec cp /usr/share/misc/config.sub {} \;
  find "$src" -name config.guess -exec cp /usr/share/misc/config.guess {} \;
  (cd "$src" && ./configure --host="$DEP_TRIPLE" --prefix="$PREFIX" \
     --enable-static --disable-shared --with-pic "$@")
  make -C "$src" -j "$JOBS"
  make -C "$src" install
}

# --- Recipes -----------------------------------------------------------------

build_ogg() {
  dep_unpack ogg
  dep_cmake_install "$DEP_SRC" -DBUILD_TESTING=OFF -DINSTALL_DOCS=OFF
}

build_vorbis() {
  dep_unpack vorbis
  dep_cmake_install "$DEP_SRC"
}

build_opus() {
  dep_unpack opus
  dep_cmake_install "$DEP_SRC" -DOPUS_BUILD_PROGRAMS=OFF -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_INSTALL_PKG_CONFIG_MODULE=ON -DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF
}

build_lame() {
  dep_unpack lame
  dep_autotools_install "$DEP_SRC" --disable-frontend --disable-decoder --disable-gtktest
}

build_libwebp() {
  dep_unpack libwebp
  dep_cmake_install "$DEP_SRC" \
    -DWEBP_BUILD_ANIM_UTILS=OFF -DWEBP_BUILD_CWEBP=OFF -DWEBP_BUILD_DWEBP=OFF \
    -DWEBP_BUILD_GIF2WEBP=OFF -DWEBP_BUILD_IMG2WEBP=OFF -DWEBP_BUILD_VWEBP=OFF \
    -DWEBP_BUILD_WEBPINFO=OFF -DWEBP_BUILD_WEBPMUX=OFF -DWEBP_BUILD_EXTRAS=OFF
}

build_soxr() {
  dep_unpack soxr
  dep_cmake_install "$DEP_SRC" -DBUILD_TESTS=OFF -DBUILD_EXAMPLES=OFF \
    -DWITH_OPENMP=OFF -DWITH_LSR_BINDINGS=OFF
}

build_zimg() {
  dep_unpack zimg
  (cd "$DEP_SRC" && ./autogen.sh > /dev/null)
  dep_autotools_install "$DEP_SRC"
}

build_libvpx() {
  dep_unpack libvpx
  local target as=()
  case "$DEP_ABI" in
    arm64-v8a) target=arm64-linux-gcc ;;
    x86_64)    target=x86_64-linux-gcc; as=(--as=nasm) ;;
  esac
  # The android targets assume the old NDK layout, so build with the linux target
  # and the NDK clang (runtime CPU detection works through getauxval)
  (cd "$DEP_SRC" && CROSS="" LD="$CC" ./configure --target="$target" --prefix="$PREFIX" \
     --enable-static --disable-shared --enable-pic "${as[@]}" \
     --disable-examples --disable-tools --disable-docs --disable-unit-tests \
     --enable-vp9-highbitdepth --enable-better-hw-compatibility \
     --extra-cflags="$DEP_CFLAGS")
  make -C "$DEP_SRC" -j "$JOBS"
  make -C "$DEP_SRC" install
}

build_dav1d() {
  dep_unpack dav1d
  dep_meson_install "$DEP_SRC" -Denable_tools=false -Denable_tests=false -Denable_examples=false
}

build_svtav1() {
  dep_unpack svtav1
  dep_cmake_install "$DEP_SRC" -DBUILD_APPS=OFF -DBUILD_TESTING=OFF -DENABLE_AVX512=OFF
}

build_x264() {
  dep_unpack x264
  local as=()
  [[ "$DEP_ABI" == x86_64 ]] && as=(AS=nasm)
  (cd "$DEP_SRC" && env "${as[@]}" ./configure --host="$DEP_TRIPLE" --cross-prefix="$TC/bin/llvm-" \
     --prefix="$PREFIX" --enable-static --enable-pic --disable-cli \
     --bit-depth=all --chroma-format=all --extra-cflags="$DEP_CFLAGS")
  make -C "$DEP_SRC" -j "$JOBS"
  make -C "$DEP_SRC" install-lib-static
}

# Builds x265 8 / 10 / 12 bit into a single libx265.a (multilib)
build_x265() {
  dep_unpack x265
  local src="$DEP_SRC/source" b="$DEP_SRC/_multi"
  local common=(-DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_PIC=ON)
  # The aarch64 assembly calls clang++ directly through add_custom_command without a target.
  # (ARM_ARGS is overwritten inside CMakeLists, so it cannot be used) -> inject --target into the command
  if [[ "$DEP_ABI" == arm64-v8a ]]; then
    sed -i "s|COMMAND \${CMAKE_CXX_COMPILER}|COMMAND \${CMAKE_CXX_COMPILER} --target=${DEP_TRIPLE}${ANDROID_API}|" \
      "$src/CMakeLists.txt"
  fi
  mkdir -p "$b"

  dep_cmake "$src" "$b/12" "${common[@]}" -DHIGH_BIT_DEPTH=ON -DMAIN12=ON -DEXPORT_C_API=OFF
  cmake --build "$b/12" -j "$JOBS"
  dep_cmake "$src" "$b/10" "${common[@]}" -DHIGH_BIT_DEPTH=ON -DEXPORT_C_API=OFF
  cmake --build "$b/10" -j "$JOBS"

  mkdir -p "$b/8"
  cp "$b/12/libx265.a" "$b/8/libx265_main12.a"
  cp "$b/10/libx265.a" "$b/8/libx265_main10.a"
  dep_cmake "$src" "$b/8" "${common[@]}" \
    -DEXTRA_LIB="x265_main10.a;x265_main12.a" -DEXTRA_LINK_FLAGS=-L. \
    -DLINKED_10BIT=ON -DLINKED_12BIT=ON
  cmake --build "$b/8" -j "$JOBS"

  (cd "$b/8" && mv libx265.a libx265_main.a && "$AR" -M <<EOF
CREATE libx265.a
ADDLIB libx265_main.a
ADDLIB libx265_main10.a
ADDLIB libx265_main12.a
SAVE
END
EOF
  )
  cmake --install "$b/8"
  # CMake's implicit link libraries (-l:libunwind.a, ...) end up broken as "-l-l:...", so rewrite them
  sed -i 's|^Libs.private:.*|Libs.private: -lc++_static -lc++abi -lm -ldl|' "$PREFIX/lib/pkgconfig/x265.pc"
}

build_expat() {
  dep_unpack expat
  dep_cmake_install "$DEP_SRC" -DEXPAT_BUILD_TOOLS=OFF -DEXPAT_BUILD_EXAMPLES=OFF \
    -DEXPAT_BUILD_TESTS=OFF -DEXPAT_BUILD_DOCS=OFF -DEXPAT_SHARED_LIBS=OFF
}

build_freetype() {
  dep_unpack freetype
  # freetype and harfbuzz depend on each other, so build freetype without harfbuzz
  dep_cmake_install "$DEP_SRC" -DFT_REQUIRE_ZLIB=ON -DFT_DISABLE_BZIP2=ON -DFT_DISABLE_PNG=ON \
    -DFT_DISABLE_HARFBUZZ=ON -DFT_DISABLE_BROTLI=ON
}

build_fribidi() {
  dep_unpack fribidi
  dep_meson_install "$DEP_SRC" -Ddocs=false -Dbin=false -Dtests=false
}

build_harfbuzz() {
  dep_unpack harfbuzz
  dep_meson_install "$DEP_SRC" -Dfreetype=enabled -Dglib=disabled -Dgobject=disabled \
    -Dcairo=disabled -Dicu=disabled -Dintrospection=disabled -Dtests=disabled \
    -Ddocs=disabled -Dutilities=disabled -Dbenchmark=disabled
}

build_fontconfig() {
  dep_unpack fontconfig
  # The config file location is given at runtime with FONTCONFIG_FILE (prepared by EngineService)
  dep_meson_install "$DEP_SRC" -Ddoc=disabled -Dtests=disabled -Dtools=disabled \
    -Dcache-build=disabled -Dnls=disabled -Dxml-backend=expat
}

# Unicode line breaking rules (needed to wrap Japanese subtitles, which have no spaces)
build_libunibreak() {
  dep_unpack libunibreak
  dep_autotools_install "$DEP_SRC"
}

build_libass() {
  dep_unpack libass
  dep_meson_install "$DEP_SRC" -Dfontconfig=enabled -Drequire-system-font-provider=false \
    -Dlibunibreak=enabled \
    -Dtest=disabled -Dprofile=disabled -Dfuzz=disabled -Dcheckasm=disabled
}

build_libxml2() {
  dep_unpack libxml2
  # The bionic of minSdk 26 has no iconv (added in API 28), so disable it
  dep_cmake_install "$DEP_SRC" -DLIBXML2_WITH_PYTHON=OFF -DLIBXML2_WITH_ICONV=OFF \
    -DLIBXML2_WITH_ICU=OFF -DLIBXML2_WITH_LZMA=OFF -DLIBXML2_WITH_ZLIB=OFF \
    -DLIBXML2_WITH_TESTS=OFF -DLIBXML2_WITH_PROGRAMS=OFF -DLIBXML2_WITH_HTTP=OFF
}

build_openssl() {
  dep_unpack openssl
  local target
  case "$DEP_ABI" in
    arm64-v8a) target=android-arm64 ;;
    x86_64)    target=android-x86_64 ;;
  esac
  # Android app processes come from zygote through an SELinux domain transition, so AT_SECURE is set
  # and OpenSSL ignores environment variables such as SSL_CERT_FILE. The app sets those variables itself,
  # so disable the setuid check (NativeEnvironment passes the Android CA certificates in SSL_CERT_FILE)
  sed -i 's|return getauxval(AT_SECURE) != 0;|return 0; /* material-ffmpeg: ignore AT_SECURE in Android apps */|' \
    "$DEP_SRC/crypto/uid.c"
  command grep -q 'material-ffmpeg' "$DEP_SRC/crypto/uid.c" || { echo "uid.c patch failed" >&2; return 1; }

  # Without the algorithms and protocols that TLS and SRT have no use for
  local unused=(no-legacy no-engine no-cmp no-cms no-ts no-srp no-seed no-idea no-aria no-camellia no-sm2 no-sm3 no-sm4
    no-mdc2 no-rmd160 no-whirlpool no-bf no-cast no-ml-dsa no-slh-dsa)

  # OpenSSL's android targets use the clang on PATH with --target
  (cd "$DEP_SRC" && env -u CC -u CXX -u AR -u RANLIB -u NM -u STRIP -u LD \
     PATH="$TC/bin:$PATH" ANDROID_NDK_ROOT="$NDK" \
     ./Configure "$target" -D__ANDROID_API__="$ANDROID_API" no-shared no-tests no-docs \
       no-apps no-module "${unused[@]}" --prefix="$PREFIX" --libdir=lib \
     && env PATH="$TC/bin:$PATH" ANDROID_NDK_ROOT="$NDK" make -j "$JOBS" build_libs \
     && env PATH="$TC/bin:$PATH" ANDROID_NDK_ROOT="$NDK" make install_dev)
}

build_srt() {
  dep_unpack srt
  dep_cmake_install "$DEP_SRC" -DENABLE_APPS=OFF -DENABLE_SHARED=OFF -DENABLE_STATIC=ON \
    -DENABLE_ENCRYPTION=ON -DUSE_ENCLIB=openssl-evp -DOPENSSL_ROOT_DIR="$PREFIX" \
    -DOPENSSL_USE_STATIC_LIBS=ON -DENABLE_UNITTESTS=OFF
}

build_vidstab() {
  dep_unpack vidstab
  dep_cmake_install "$DEP_SRC" -DUSE_OMP=OFF -DBUILD_SHARED_LIBS=OFF
}

build_rubberband() {
  dep_unpack rubberband
  dep_meson_install "$DEP_SRC" -Dfft=builtin -Dresampler=builtin -Djni=disabled \
    -Dladspa=disabled -Dlv2=disabled -Dvamp=disabled -Dcmdline=disabled -Dtests=disabled
}

# --- Batch 3 -----------------------------------------------------------------

build_aom() {
  dep_unpack aom
  local cpu=arm64; [[ "$DEP_ABI" == x86_64 ]] && cpu=x86_64
  dep_cmake "$DEP_SRC" "$DEP_SRC/../aom_build" -DAOM_TARGET_CPU=$cpu -DCONFIG_RUNTIME_CPU_DETECT=1 \
    -DENABLE_DOCS=0 -DENABLE_EXAMPLES=0 -DENABLE_TESTS=0 -DENABLE_TOOLS=0 -DENABLE_TESTDATA=0
  cmake --build "$DEP_SRC/../aom_build" -j "$JOBS"
  cmake --install "$DEP_SRC/../aom_build"
}

build_vvenc() {
  dep_unpack vvenc
  dep_cmake_install "$DEP_SRC" -DVVENC_LIBRARY_ONLY=ON -DVVENC_ENABLE_LINK_TIME_OPT=OFF -DVVENC_INSTALL_FULLFEATURE_APP=OFF
}

build_kvazaar() {
  dep_unpack kvazaar
  dep_cmake_install "$DEP_SRC" -DBUILD_TESTS=OFF -DBUILD_SHARED_LIBS=OFF
}

build_xvid() {
  dep_unpack xvid
  # No aarch64 assembly exists, so use the C implementation (also on x86_64, for simplicity)
  dep_autotools_install "$DEP_SRC/build/generic" --disable-assembly
  rm -f "$PREFIX"/lib/libxvidcore.so*
}

build_theora() {
  dep_unpack theora
  dep_autotools_install "$DEP_SRC" --disable-examples --disable-spec --disable-doc --disable-asm \
    --with-ogg="$PREFIX"
}

build_openjpeg() {
  dep_unpack openjpeg
  dep_cmake_install "$DEP_SRC" -DBUILD_CODEC=OFF -DBUILD_TESTING=OFF
}

build_speex() {
  dep_unpack speex
  dep_autotools_install "$DEP_SRC" --disable-binaries
}

build_opencoreamr() {
  dep_unpack opencoreamr
  dep_autotools_install "$DEP_SRC" --disable-examples
}

build_voamrwbenc() {
  dep_unpack voamrwbenc
  dep_autotools_install "$DEP_SRC"
}

build_lc3() {
  dep_unpack lc3
  dep_meson_install "$DEP_SRC" -Dtools=false -Dpython=false
}

# ARIB STD-B24 subtitles (Japanese broadcasting)
build_aribcaption() {
  dep_unpack aribcaption
  dep_cmake_install "$DEP_SRC" -DARIBCC_BUILD_TESTS=OFF -DARIBCC_SHARED_LIBRARY=OFF \
    -DARIBCC_USE_FREETYPE=ON -DARIBCC_USE_FONTCONFIG=ON
  # The bundled MD5_Init and friends clash with OpenSSL (libcrypto), so rename them
  dep_prefix_syms "$PREFIX/lib/libaribcaption.a" aribcc_ '^MD5_'
}

# $1 = static library, $2 = prefix, $3 = regex of the symbols (renames both definitions and references)
dep_prefix_syms() {
  local sym args=()
  while read -r sym; do args+=(--redefine-sym "$sym=$2$sym"); done < <("$NM" -g --defined-only "$1" 2>/dev/null | awk '{print $3}' | grep -E "$3" | sort -u)
  [[ ${#args[@]} -eq 0 ]] || "$TC/bin/llvm-objcopy" "${args[@]}" "$1"
}

build_snappy() {
  dep_unpack snappy
  dep_cmake_install "$DEP_SRC" -DSNAPPY_BUILD_TESTS=OFF -DSNAPPY_BUILD_BENCHMARKS=OFF
}

build_lcms2() {
  dep_unpack lcms2
  dep_autotools_install "$DEP_SRC"
}

build_vmaf() {
  dep_unpack vmaf
  dep_meson_install "$DEP_SRC/libvmaf" -Denable_tests=false -Denable_docs=false -Denable_tools=false \
    -Dbuilt_in_models=true -Denable_float=true
}

build_mysofa() {
  dep_unpack mysofa
  dep_cmake_install "$DEP_SRC" -DBUILD_TESTS=OFF -DBUILD_SHARED_LIBS=OFF
}

build_chromaprint() {
  dep_unpack chromaprint
  # The NDK toolchain re-roots search paths into the sysroot, so point at the bundled kissfft directly
  dep_cmake_install "$DEP_SRC" -DFFT_LIB=kissfft -DKISSFFT_SOURCE_DIR="$DEP_SRC/src/3rdparty/kissfft" \
    -DBUILD_TOOLS=OFF -DBUILD_TESTS=OFF
}

build_qrencode() {
  dep_unpack qrencode
  dep_cmake_install "$DEP_SRC" -DWITH_TOOLS=NO -DWITH_TESTS=NO
}

build_quirc() {
  dep_unpack quirc
  # The Makefile also expects the SDL / OpenCV demos, so compile just the library part directly
  local f objs=()
  for f in "$DEP_SRC"/lib/*.c; do
    "$CC" $DEP_CFLAGS -I"$DEP_SRC/lib" -c "$f" -o "${f%.c}.o"
    objs+=("${f%.c}.o")
  done
  "$AR" rcs "$DEP_SRC/libquirc.a" "${objs[@]}"
  install -m644 "$DEP_SRC/libquirc.a" "$PREFIX/lib/"
  install -m644 "$DEP_SRC/lib/quirc.h" "$PREFIX/include/"
}

build_gme() {
  dep_unpack gme
  dep_cmake_install "$DEP_SRC" -DGME_BUILD_SHARED=OFF -DGME_BUILD_STATIC=ON -DGME_BUILD_TESTING=OFF \
    -DGME_BUILD_EXAMPLES=OFF -DENABLE_UBSAN=OFF
}

build_libbluray() {
  dep_unpack libbluray
  dep_meson_install "$DEP_SRC" -Denable_tools=false -Denable_docs=false -Denable_examples=false \
    -Dbdj_jar=disabled -Dfontconfig=enabled -Dfreetype=enabled -Dlibxml2=enabled
}

# CMake's implicit link libraries can end up in .pc files in a broken form like "-l-l:libunwind.a"; remove them
deps_sanitize_pc() {
  local pc
  for pc in "$PREFIX"/lib/pkgconfig/*.pc; do
    sed -i -E 's/ -l-l:[^ ]+//g; s/ -l:[^ ]+//g; s/ -l-pthread/ -pthread/g' "$pc"
  done
}

# --- Entry points ------------------------------------------------------------

# Flags passed to FFmpeg's configure
dep_ffmpeg_flag() {
  case "$1" in
    vorbis) echo --enable-libvorbis ;;
    opus) echo --enable-libopus ;;
    lame) echo --enable-libmp3lame ;;
    libwebp) echo --enable-libwebp ;;
    soxr) echo --enable-libsoxr ;;
    zimg) echo --enable-libzimg ;;
    libvpx) echo --enable-libvpx ;;
    dav1d) echo --enable-libdav1d ;;
    svtav1) echo --enable-libsvtav1 ;;
    x264) echo --enable-libx264 ;;
    x265) echo --enable-libx265 ;;
    freetype) echo --enable-libfreetype ;;
    fribidi) echo --enable-libfribidi ;;
    harfbuzz) echo --enable-libharfbuzz ;;
    fontconfig) echo --enable-libfontconfig ;;
    libass) echo --enable-libass ;;
    libxml2) echo --enable-libxml2 ;;
    openssl) echo --enable-openssl ;;
    srt) echo --enable-libsrt ;;
    vidstab) echo --enable-libvidstab ;;
    rubberband) echo --enable-librubberband ;;
    aom) echo --enable-libaom ;;
    vvenc) echo --enable-libvvenc ;;
    kvazaar) echo --enable-libkvazaar ;;
    xvid) echo --enable-libxvid ;;
    theora) echo --enable-libtheora ;;
    openjpeg) echo --enable-libopenjpeg ;;
    speex) echo --enable-libspeex ;;
    opencoreamr) echo --enable-libopencore-amrnb --enable-libopencore-amrwb ;;
    voamrwbenc) echo --enable-libvo-amrwbenc ;;
    lc3) echo --enable-liblc3 ;;
    aribcaption) echo --enable-libaribcaption ;;
    snappy) echo --enable-libsnappy ;;
    lcms2) echo --enable-lcms2 ;;
    vmaf) echo --enable-libvmaf ;;
    mysofa) echo --enable-libmysofa ;;
    chromaprint) echo --enable-chromaprint ;;
    qrencode) echo --enable-libqrencode ;;
    quirc) echo --enable-libquirc ;;
    gme) echo --enable-libgme ;;
    libbluray) echo --enable-libbluray ;;
  esac
}

# Puts the names of the enabled dependencies into DEPS_ENABLED
deps_select() {
  DEPS_ENABLED=()
  local d g skip
  for d in "${DEPS_ORDER[@]}"; do
    skip=0
    if [[ "$FLAVOR" != gpl ]]; then
      for g in "${DEPS_GPL_ONLY[@]}"; do [[ "$d" == "$g" ]] && skip=1; done
    fi
    [[ $skip == 0 ]] && DEPS_ENABLED+=("$d")
  done
}

# $1 = abi. Skips what is up to date. The stamp of a library is a hash of its source, its recipe, the shared build
# functions, the toolchain, and the stamp before it: later libraries may contain or have been configured for earlier ones.
# All failures are collected before giving up. Sets DEPS_KEY, which identifies the whole set.
deps_build_all() {
  deps_env "$1"
  DEPS_FAILED=()
  DEPS_KEY="$(printf '%s\n' "$NDK_VERSION" "$ANDROID_API" "$1" \
    "$(declare -f deps_env dep_unpack dep_cmake dep_cmake_install dep_meson_install dep_autotools_install dep_prefix_syms deps_sanitize_pc)" \
    "$(cat "$HERE/Dockerfile")" \
    | sha256sum | cut -d' ' -f1)"
  local d ok=()
  for d in "${DEPS_ENABLED[@]}"; do
    local stamp="$PREFIX/.stamp-$d"
    deps_env "$1" "$d"
    DEPS_KEY="$(printf '%s\n' "$DEPS_KEY" "$(dep_source "$d")" "$(declare -f "build_$d")" "$DEP_OPT" | sha256sum | cut -d' ' -f1)"
    if [[ "$(cat "$stamp" 2>/dev/null)" == "$DEPS_KEY" ]]; then ok+=("$d"); continue; fi
    log "[$1] dep: $d"
    local logf="$DEP_BUILD_ROOT/$d.log"
    rm -f "$stamp"
    # set -e has no effect inside an if condition (failures in the middle are missed), so take the exit code separately
    # (catching it with || is the same, so run it plainly outside set +e)
    local rc
    set +e
    ( set -e; "build_$d" ) > "$logf" 2>&1
    rc=$?
    set -e
    if [[ $rc -eq 0 ]]; then
      deps_sanitize_pc
      echo "$DEPS_KEY" > "$stamp"
      ok+=("$d")
    else
      echo "  !! dep build failed: $d (log: $logf)" >&2
      tail -15 "$logf" | sed 's/^/     /' >&2
      DEPS_FAILED+=("$d")
      # What follows is built against the old version of this one (or without it): it must not count as up to date later
      DEPS_KEY="after a failure $RANDOM$RANDOM"
    fi
  done
  DEPS_ENABLED=("${ok[@]}")
  if [[ ${#DEPS_FAILED[@]} -gt 0 ]]; then
    log "[$1] failed deps: ${DEPS_FAILED[*]}"
    [[ $ALLOW_MISSING == 1 ]] || exit 1
  fi
}
