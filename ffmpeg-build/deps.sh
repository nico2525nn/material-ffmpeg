# shellcheck shell=bash
# 外部ライブラリのビルドレシピ。build.sh から source される。
# すべて静的ライブラリ (PIC) として $CACHE/deps/<abi> にインストールする。
#
# 前提の変数: CACHE, TC, NDK, ANDROID_API, JOBS, FLAVOR

# --- ツールチェーン -----------------------------------------------------------

# $1 = abi
deps_env() {
  DEP_ABI="$1"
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
  DEP_CFLAGS="-O3 -fPIC -ffunction-sections -fdata-sections -ffile-prefix-map=$CACHE=."
  export CFLAGS="$DEP_CFLAGS" CXXFLAGS="$DEP_CFLAGS"
  export LDFLAGS="-L$PREFIX/lib"
  export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
  unset PKG_CONFIG_PATH

  # NDK の zlib (システムライブラリ) には .pc が無いので用意する (freetype2.pc などが Requires: zlib)
  [[ -f "$PREFIX/lib/pkgconfig/zlib.pc" ]] || cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<'PC'
Name: zlib
Description: zlib (Android NDK system library)
Version: 1.3.1
Libs: -lz
Cflags:
PC

  # bionic は pthread / rt を libc に含むが、-lpthread を要求するビルドがあるので空の代替を置く。
  # FFmpeg の configure は snappy / chromaprint で -lstdc++ を直接要求する (実体は c++_static でリンクされる)
  for stub in pthread rt stdc++; do
    [[ -f "$PREFIX/lib/lib$stub.a" ]] || "$AR" rcs "$PREFIX/lib/lib$stub.a"
  done
}

# ソースを展開して、そのディレクトリを DEP_SRC に設定する (毎回まっさらに展開する)
# $1 = 名前
dep_unpack() {
  local name="$1" entry url sha tarball
  for entry in "${DEPS_SOURCES[@]}"; do
    read -r n url sha <<< "$entry"
    [[ "$n" == "$name" ]] && break
    url=""
  done
  [[ -n "$url" ]] || { echo "unknown dep: $name" >&2; exit 1; }
  tarball="$CACHE/src/$name-$(basename "$url")"
  [[ -s "$tarball" ]] || curl -sSfL --retry 3 -o "$tarball" "$url"
  echo "$sha  $tarball" | sha256sum -c --quiet
  local dest="$DEP_BUILD_ROOT/$name"
  rm -rf "$dest" && mkdir -p "$dest"
  tar -C "$dest" -xf "$tarball"
  DEP_SRC="$(find "$dest" -mindepth 1 -maxdepth 1 -type d | head -1)"
}

dep_cmake() {  # $1 = ソースディレクトリ, $2 = ビルドディレクトリ, 残り = cmake 引数
  local src="$1" build="$2"; shift 2
  cmake -S "$src" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$DEP_ABI" -DANDROID_PLATFORM="$ANDROID_API" -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_PREFIX_PATH="$PREFIX" -DCMAKE_FIND_ROOT_PATH="$PREFIX" \
    -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_C_FLAGS="$DEP_CFLAGS" -DCMAKE_CXX_FLAGS="$DEP_CFLAGS" \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    "$@"
}

dep_cmake_install() {  # $1 = ソース, 残り = cmake 引数
  local src="$1"; shift
  dep_cmake "$src" "$src/_build" "$@"
  cmake --build "$src/_build" -j "$JOBS"
  cmake --install "$src/_build"
}

dep_meson_install() {  # $1 = ソース, 残り = meson 引数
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
    --prefix "$PREFIX" --libdir lib --buildtype release \
    --default-library static -Db_staticpic=true "$@"
  ninja -C "$src/_build" -j "$JOBS" install
}

dep_autotools_install() {  # $1 = ソース, 残り = configure 引数
  local src="$1"; shift
  # 古い config.sub は *-linux-android を知らないことがあるので差し替える
  find "$src" -name config.sub -exec cp /usr/share/misc/config.sub {} \;
  find "$src" -name config.guess -exec cp /usr/share/misc/config.guess {} \;
  (cd "$src" && ./configure --host="$DEP_TRIPLE" --prefix="$PREFIX" \
     --enable-static --disable-shared --with-pic "$@")
  make -C "$src" -j "$JOBS"
  make -C "$src" install
}

# --- レシピ ------------------------------------------------------------------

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
  # android 用ターゲットは NDK の古いレイアウトを前提にしているので、
  # linux ターゲット + NDK の clang でビルドする (実行時 CPU 判定は getauxval で動く)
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

# x265 は 8 / 10 / 12 bit を 1 つの libx265.a にまとめる (multilib)
build_x265() {
  dep_unpack x265
  local src="$DEP_SRC/source" b="$DEP_SRC/_multi"
  local common=(-DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_PIC=ON)
  # aarch64 のアセンブリは add_custom_command で clang++ を直接呼び、ターゲット指定が付かない。
  # (ARM_ARGS は CMakeLists 内で上書きされるので使えない) → コマンドに --target を差し込む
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
  # CMake の暗黙リンクライブラリ (-l:libunwind.a 等) が "-l-l:..." という壊れた形で入るので書き直す
  sed -i 's|^Libs.private:.*|Libs.private: -lc++_static -lc++abi -lm -ldl|' "$PREFIX/lib/pkgconfig/x265.pc"
}

build_expat() {
  dep_unpack expat
  dep_cmake_install "$DEP_SRC" -DEXPAT_BUILD_TOOLS=OFF -DEXPAT_BUILD_EXAMPLES=OFF \
    -DEXPAT_BUILD_TESTS=OFF -DEXPAT_BUILD_DOCS=OFF -DEXPAT_SHARED_LIBS=OFF
}

build_freetype() {
  dep_unpack freetype
  # harfbuzz とは循環依存になるので、freetype 側は harfbuzz なしでビルドする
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
  # 設定ファイルの場所は実行時に FONTCONFIG_FILE で指定する (EngineService が用意する)
  dep_meson_install "$DEP_SRC" -Ddoc=disabled -Dtests=disabled -Dtools=disabled \
    -Dcache-build=disabled -Dnls=disabled -Dxml-backend=expat
}

# Unicode の改行規則 (スペースの無い日本語字幕の折り返しに必要)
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
  # minSdk 26 の bionic には iconv が無い (API 28 から) ので無効にする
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
  # Android のアプリプロセスは zygote から SELinux のドメイン遷移を経て作られるので AT_SECURE が立ち、
  # OpenSSL が SSL_CERT_FILE などの環境変数を無視してしまう。環境変数はアプリ自身が設定するものなので、
  # setuid 判定を無効にする (NativeEnvironment が SSL_CERT_FILE に Android の CA 証明書を渡す)
  sed -i 's|return getauxval(AT_SECURE) != 0;|return 0; /* material-ffmpeg: Android アプリでは AT_SECURE を見ない */|' \
    "$DEP_SRC/crypto/uid.c"
  command grep -q 'material-ffmpeg' "$DEP_SRC/crypto/uid.c" || { echo "uid.c patch failed" >&2; return 1; }

  # OpenSSL の android ターゲットは PATH 上の clang に --target を付けて使う
  (cd "$DEP_SRC" && env -u CC -u CXX -u AR -u RANLIB -u NM -u STRIP -u LD \
     PATH="$TC/bin:$PATH" ANDROID_NDK_ROOT="$NDK" \
     ./Configure "$target" -D__ANDROID_API__="$ANDROID_API" no-shared no-tests no-docs \
       no-apps no-module --prefix="$PREFIX" --libdir=lib \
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

# --- 第 3 弾 -------------------------------------------------------------------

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
  # aarch64 用のアセンブリは無いので C 実装 (x86_64 も簡単のため無効化)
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

# ARIB STD-B24 字幕 (日本の放送)
build_aribcaption() {
  dep_unpack aribcaption
  dep_cmake_install "$DEP_SRC" -DARIBCC_BUILD_TESTS=OFF -DARIBCC_SHARED_LIBRARY=OFF \
    -DARIBCC_USE_FREETYPE=ON -DARIBCC_USE_FONTCONFIG=ON
  # 同梱の MD5_Init などが OpenSSL (libcrypto) と衝突するので名前を変える
  dep_prefix_syms "$PREFIX/lib/libaribcaption.a" aribcc_ '^MD5_'
}

# $1 = 静的ライブラリ, $2 = 接頭辞, $3 = 対象シンボルの正規表現 (定義も参照もまとめて変える)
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
  # NDK のツールチェーンは探索先を sysroot に付け替えるので、同梱の kissfft を直接指定する
  dep_cmake_install "$DEP_SRC" -DFFT_LIB=kissfft -DKISSFFT_SOURCE_DIR="$DEP_SRC/src/3rdparty/kissfft" \
    -DBUILD_TOOLS=OFF -DBUILD_TESTS=OFF
}

build_qrencode() {
  dep_unpack qrencode
  dep_cmake_install "$DEP_SRC" -DWITH_TOOLS=NO -DWITH_TESTS=NO
}

build_quirc() {
  dep_unpack quirc
  # Makefile は SDL / OpenCV のデモも前提にするので、ライブラリ部分だけを直接コンパイルする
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

# CMake の暗黙リンクライブラリが "-l-l:libunwind.a" のような壊れた形で .pc に入ることがあるので取り除く
deps_sanitize_pc() {
  local pc
  for pc in "$PREFIX"/lib/pkgconfig/*.pc; do
    sed -i -E 's/ -l-l:[^ ]+//g; s/ -l:[^ ]+//g; s/ -l-pthread/ -pthread/g' "$pc"
  done
}

# --- エントリポイント --------------------------------------------------------

# FFmpeg の configure に渡すフラグ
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

# 有効な依存ライブラリ名を DEPS_ENABLED に入れる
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

# $1 = abi。ビルド済み (stamp あり) のものはスキップする。
# 失敗したものは DEPS_FAILED に入れて飛ばし (FFmpeg はそれ抜きでビルドする)、最後に一覧を出す
deps_build_all() {
  deps_env "$1"
  DEPS_FAILED=()
  local d ok=()
  for d in "${DEPS_ENABLED[@]}"; do
    local stamp="$PREFIX/.stamp-$d"
    if [[ -f "$stamp" ]]; then ok+=("$d"); continue; fi
    log "[$1] dep: $d"
    local logf="$DEP_BUILD_ROOT/$d.log"
    # if の条件の中では set -e が効かない (途中の失敗を見逃す) ので、終了コードを別に取る
    # (|| で受けても同じなので、set +e の外側で素のまま実行する)
    local rc
    set +e
    ( set -e; "build_$d" ) > "$logf" 2>&1
    rc=$?
    set -e
    if [[ $rc -eq 0 ]]; then
      deps_sanitize_pc
      touch "$stamp"
      ok+=("$d")
    else
      echo "  !! dep build failed: $d (log: $logf)" >&2
      tail -15 "$logf" | sed 's/^/     /' >&2
      DEPS_FAILED+=("$d")
    fi
  done
  DEPS_ENABLED=("${ok[@]}")
  if [[ ${#DEPS_FAILED[@]} -gt 0 ]]; then log "[$1] failed deps (skipped): ${DEPS_FAILED[*]}"; fi
}
