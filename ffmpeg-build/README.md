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

レシピ作成時に踏んだ問題:
- x265 の aarch64 アセンブリは `add_custom_command` で clang++ を `--target` なしで呼ぶ → CMakeLists に `--target` を差し込む
- x265.pc の `Libs.private` に `-l-l:libunwind.a` という壊れた指定が入る → 書き直す
- bionic には libpthread / librt が無いのに `-lpthread` を要求するビルドがある → 空のスタブを置く
- C++ の静的ライブラリ (x265, zimg, harfbuzz, srt, rubberband) を含むので、`libmffengine.so` は C++ のドライバでリンクする
- NDK の zlib には .pc が無い (freetype2.pc が `Requires: zlib`) → zlib.pc を用意する
- fontconfig 2.18 は meson 1.11 以上が必要 → Docker イメージに pip で最新の meson を入れる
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
- 必要に応じて追加: libaom (AV1 の参照実装)、libjxl、openjpeg、libtheora、libbluray など
