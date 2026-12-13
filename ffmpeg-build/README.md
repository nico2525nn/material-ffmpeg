# ffmpeg-build

FFmpeg を Android 向けにビルドし、アプリ (`native/bridge`) がリンクできる形で `native/prebuilt/<abi>/` に出力する。

通常は Docker 経由で実行する (autotools・nasm・meson などはイメージに入っている。NDK はホストのものをマウント):

```sh
./docker-build.sh                        # arm64-v8a と x86_64、GPL 構成、外部ライブラリ込み
./docker-build.sh --abi arm64-v8a        # 1 ABI だけ
./docker-build.sh --clean                # FFmpeg だけ作り直す (外部ライブラリはビルド済みなら再利用)
./docker-build.sh --clean-deps           # 外部ライブラリも作り直す
./docker-build.sh --flavor lgpl --clean  # LGPL 構成 (x264 / x265 なし)
```

コンテナ内のパスは `/work/...` なので、ホストのユーザー名などがバイナリに残らない。

## 外部ライブラリ

バージョンと SHA256 は `versions.sh`、ビルドレシピは `deps.sh`。

| ライブラリ | 用途 | ライセンス |
|---|---|---|
| x264 (stable) | H.264 エンコード | GPL |
| x265 4.2 (8/10/12 bit multilib) | HEVC エンコード | GPL |
| SVT-AV1 4.3.0 | AV1 エンコード | BSD |
| dav1d 1.5.5 | AV1 デコード | BSD |
| libvpx 1.17.0 | VP8 / VP9 | BSD |
| opus 1.5.2 / vorbis 1.3.7 + ogg 1.3.6 / lame 3.100 | 音声 | BSD / BSD / LGPL |
| libwebp 1.6.0 | WebP | BSD |
| soxr 0.1.3 | 高品質リサンプル | LGPL |
| zimg 3.0.6 | zscale (色空間・HDR 変換) | WTFPL |
| libass 0.17.5 + freetype 2.15.0 / harfbuzz 15.2.0 / fribidi 1.0.18 / fontconfig 2.18.4 / expat 2.11.0 / libunibreak 8.0.1 | 字幕の焼き込み (subtitles / ass)、drawtext | ISC / FTL / MIT / LGPL / MIT / MIT / zlib |
| libxml2 2.15.4 | DASH の入力 | MIT |
| OpenSSL 3.5.9 (LTS) | https / tls | Apache 2.0 (GPLv3 と互換。そのため `--enable-version3`) |
| srt 1.5.7 | SRT プロトコル | MPL 2.0 |
| vid.stab 1.1.2 | 手ぶれ補正 (vidstabdetect / vidstabtransform) | GPL |
| rubberband 4.0.0 | 音程を保った速度変更 (rubberband) | GPL |
| libaom 3.15.3 / VVenC 1.14.0 / Kvazaar 2.3.2 / Xvid 1.3.7 | AV1 (参照実装) / H.266 / HEVC / MPEG-4 Part 2 のエンコード | BSD / BSD (Clear) / BSD / GPL |
| libtheora 1.2.0 / OpenJPEG 2.5.4 | Theora / JPEG 2000 | BSD / BSD |
| Speex 1.2.1 / opencore-amr 0.1.6 / vo-amrwbenc 0.1.3 / liblc3 1.1.3 | 音声 (Speex / AMR-NB・WB / AMR-WB エンコード / LC3) | BSD / Apache 2.0 / Apache 2.0 / Apache 2.0 |
| libaribcaption 1.1.2 | ARIB STD-B24 字幕 (日本の放送) | MIT |
| libbluray 1.5.0 / libgme 0.6.6 | Blu-ray の入力 / ゲーム音楽 | LGPL / LGPL |
| libvmaf 3.2.1 / lcms2 2.20 / libmysofa 1.3.5 | VMAF 画質評価 / ICC プロファイル / HRTF (sofalizer) | BSD+Patent / MIT / BSD |
| chromaprint 1.6.2 / libqrencode 4.1.1 / quirc 1.2 / snappy 1.3.1 | 音声指紋 / QR コードの生成・読み取り / HAP | MIT / LGPL / ISC / BSD |

正確なライセンスと本文はリポジトリ直下の `THIRD_PARTY_NOTICES.txt` (`scripts/gen-third-party-notices.py` で生成)。依存を追加・更新したら、このスクリプトの `DEPS` も直して再生成する (版が `versions.sh` と食い違うと失敗する)。
libfdk-aac など nonfree のライブラリは入れない (`--enable-nonfree` を使わない)。
1 つの依存のビルドが失敗しても全体は止めず、それ抜きで FFmpeg をビルドして最後に一覧を出す (`BUILDINFO` の `deps=` で確認できる)。

レシピ作成時に踏んだ問題:
- x265 の aarch64 アセンブリは `add_custom_command` で clang++ を `--target` なしで呼ぶ → CMakeLists に `--target` を差し込む
- x265.pc の `Libs.private` に `-l-l:libunwind.a` という壊れた指定が入る → 書き直す
- bionic には libpthread / librt が無いのに `-lpthread` を要求するビルドがある → 空のスタブを置く
- C++ の静的ライブラリ (x265, zimg, harfbuzz, srt, rubberband, vvenc, snappy, chromaprint など) を含むので、`libmffengine.so` は C++ のドライバでリンクする
- NDK の zlib には .pc が無い (freetype2.pc が `Requires: zlib`) → zlib.pc を用意する
- fontconfig 2.18 は meson 1.11 以上が必要 → Docker イメージに pip で最新の meson を入れる
- FFmpeg の configure は snappy / chromaprint で `-lstdc++` を直接要求する → 空のスタブを置く (実体は c++_static)
- libaribcaption 同梱の `MD5_*` が OpenSSL (libcrypto) と衝突する → `llvm-objcopy --redefine-sym` で改名する
- chromaprint は NDK のツールチェーンが探索先を sysroot に付け替えるので同梱の kissfft が見つからない → 直接指定する
- quirc の Makefile は SDL / OpenCV のデモも前提にする → ライブラリ部分だけを直接コンパイルする
- `link-libs.txt` が変わっても Gradle 側の CMake が設定をやり直さない → `CMAKE_CONFIGURE_DEPENDS` に登録する

## FFmpeg へのパッチ (`patches/ffmpeg/`)

展開直後のソースに順番に当てる。パッチを変えると、次のビルドで自動的に展開し直す。

| パッチ | 理由 |
|---|---|
| `0001-binder-skip-threadpool-init-inside-jvm.patch` | ffmpeg の `main` は MediaCodec 用に Binder のスレッドプールを初期化するが、アプリ (JVM) 内では ART が起動済みで、サイズを変えると Android 17 で abort する (`Binder threadpool cannot be shrunk after starting`)。JVM が登録されていればスキップする |

## 実行時の設定 (`core/engine` の NativeEnvironment)

- `FONTCONFIG_FILE`: `/system/fonts` などとアプリ内の `files/fonts` を検索対象にした fonts.conf を生成して指定する。日本語は Noto Sans CJK へフォールバックする。
- `SSL_CERT_FILE`: Android の CA 証明書ストア (`/apex/com.android.conscrypt/cacerts` または `/system/etc/security/cacerts`) を 1 つの PEM にまとめたもの。
  - ストアのファイル名は OpenSSL 0.9 系の古いハッシュ形式なので、今の OpenSSL の `SSL_CERT_DIR` (CApath) では引けない。
  - アプリのプロセスは zygote から SELinux のドメイン遷移を経て作られるため `AT_SECURE` が立ち、OpenSSL は環境変数を無視してしまう。環境変数はアプリ自身が設定するものなので、`crypto/uid.c` の setuid 判定を無効にするパッチを当てている (`deps.sh` の `build_openssl`)。

## 出力 (`native/prebuilt/<abi>/`)

| パス | 内容 |
|---|---|
| `lib/*.a` | libav* の静的ライブラリ |
| `include/` | ヘッダ |
| `fftools/ffmpeg.o`, `fftools/ffprobe.o` | fftools を 1 ツール 1 オブジェクトにまとめたもの。`main` は `ffmpeg_main` / `ffprobe_main` にリネーム済みで、それ以外のシンボルはローカル化してある (2 つのツールを 1 つの .so に入れても衝突しない) |
| `link-libs.txt` | リンク時に追加で必要なシステムライブラリ (`-lmediandk` など) |
| `buildconf.txt`, `BUILDINFO` | ビルド構成の記録 |

## 方針

- **NDK r28 以降**を使う (16 KB ページアラインが既定)。バージョンは `versions.sh` で固定。
- 静的ライブラリにして、最終的な `libmffengine.so` 1 つにまとめる (`--gc-sections` で未使用コードを削り、libav* のシンボルは公開しない)。
- ビルド環境の絶対パスがバイナリに残らないよう、コンパイラはラッパー経由で呼び、`-ffile-prefix-map` を付ける。
- `--enable-jni --enable-mediacodec`: MediaCodec (HW コーデック) と `content://` プロトコルを有効にする。

## TODO

- LTO
- 必要に応じて追加: libjxl、whisper など
- `versions.sh` の `ANDROID_API` (26) をアプリの minSdk (29) に揃える (次に FFmpeg を作り直す時)
