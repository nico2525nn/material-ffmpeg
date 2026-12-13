# Material FFmpeg

FFmpeg を Android で、CLI と完全互換のまま最高効率で動かすための、Material 3 Expressive の GUI アプリ。
ffmpeg のコマンドを GUI で組み立てる、上級者向けのコマンドビルダー。

- ソースコード: https://github.com/nico2525nn/material-ffmpeg
- 変更履歴: [CHANGELOG.md](CHANGELOG.md)

## 機能

- **FFmpeg 9.1 + 外部ライブラリ 44 本**を自前ビルド (x264 / x265 / SVT-AV1 / libaom / VVenC / dav1d / libvpx / Opus / LAME / libass / OpenSSL / SRT / libvmaf など。一覧は [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt))
- FFmpeg はアプリ内の専用プロセス (`:engine`) で JNI 実行する。MediaCodec (HW コーデック) と `content://` の直接入出力に対応。クラッシュしても UI は落ちない
- **コマンドビルダー**: 入力 (ffprobe の情報) → 出力 (コンテナ・映像・音声・範囲・追加オプション) → 生成されたコマンド → 実行、を 1 画面で
  - 映像は H.264 / HEVC / AV1 / VP9 を HW / SW のエンコーダから選び、preset・レート制御 (CRF / CQ / VBR / CBR)・解像度・fps・10bit を設定
  - 「その他のエンコーダ…」で、ビルドに入っている**全エンコーダ** (`ffmpeg -encoders`) から選べる
  - 各エンコーダの **AVOption** (`ffmpeg -h encoder=名前`) をフォームで設定できる
  - 生成したコマンドはコピーでき、そのまま編集して実行できる
- **コマンド画面**: 任意の `ffmpeg` / `ffprobe` コマンドを実行し、ログを全部見られる (`{in}` = 選んだ入力、`{out.拡張子}` = 出力)
- 進捗・速度・残り時間・キャンセル。実行中はフォアグラウンドサービスで動く
- 出力は MediaStore (`Movies/MaterialFFmpeg`、`Music/MaterialFFmpeg`、コマンド画面は `Download/MaterialFFmpeg`) に保存。完了後に共有・再生できる
- 他のアプリからの「共有」「開く」で入力を渡せる
- 16 KB ページサイズ対応 (NDK r30)
- メニューの「ライセンス」で、同梱しているソフトウェアとライセンスの全文を読める

## HW エンコードの自己診断

MediaCodec の HW エンコーダは、端末が申告する能力と、FFmpeg から実際に使える組み合わせが食い違うことがある (例: Xperia 5 III の HEVC は CQ を申告するが FFmpeg からは失敗する)。そこで:

1. `MediaCodecList` から HW 実装のエンコーダ (H.264 / HEVC / AV1 / VP9) と、申告されたレート制御・10bit・サイズを読む (ソフトウェア実装は除外)
2. アプリを開いた時、まだ試していない組み合わせ (実装 × レート制御、HEVC は 10bit も) を **1 秒ずつ実際にエンコードして確かめる**。診断中は映像の欄に「HW エンコーダを診断中…」と出る
3. 結果は保存し、OS が更新されたら (ドライバが変わりうるので) やり直す
4. 画面には、入力の解像度で使えて診断で失敗していない組み合わせだけを出す
5. それでも実行中に HW エンコーダが失敗・応答しなくなった時は、SW エンコーダでの再実行を提案する

## 対応端末

- Android 10 (API 29) 以降
- ABI: `arm64-v8a` (ほぼすべての実機) と `x86_64` (エミュレータ・一部の Chromebook)。32 bit (`armeabi-v7a` / `x86`) には対応しない
- 確認済み: Xperia 5 III (Android 13)、Android 17 エミュレータ (x86_64)

## ダウンロード

リリースには ABI 別の APK を置く。通常は `app-arm64-v8a-release.apk` を入れる (`app-universal-release.apk` は両 ABI 入りで大きい)。

## ビルド

必要なもの: JDK 17 以上、Android SDK (compileSdk 37)、NDK r30 (`30.0.16248370`)、CMake 4.1、Docker (FFmpeg のビルド用)

```sh
ffmpeg-build/docker-build.sh       # FFmpeg と外部ライブラリ → native/prebuilt/ (初回のみ、時間がかかる)
./gradlew :app:assembleDebug       # デバッグ版 (applicationId dev.materialffmpeg.dev)
./gradlew :app:assembleRelease     # リリース版 → app/build/outputs/apk/release/app-<abi>-release.apk
```

- ABI を絞るには `-Pmff.abis=arm64-v8a` を付ける
- リリース版の署名は、リポジトリ直下の `keystore.properties` (git には入れない) か環境変数から読む。どちらも無ければ未署名の APK になる

  ```properties
  # 環境変数なら MFF_KEYSTORE_FILE
  storeFile=~/.android/keystores/release.jks
  # パスワードを書いたファイル (MFF_KEYSTORE_PASSWORD_FILE)。直接書くなら storePassword= (MFF_KEYSTORE_PASSWORD)
  storePasswordFile=~/.android/keystores/release.password
  # 省略時は material-ffmpeg (MFF_KEY_ALIAS)。keyPassword は省略するとストアのパスワードと同じ
  keyAlias=material-ffmpeg
  ```

- リリース版は R8 で縮小する。クラッシュの解析には `app/build/outputs/mapping/release/mapping.txt` を使う

### テスト

```sh
./gradlew :core:preset:test :core:command:test             # 単体テスト (JVM)
./gradlew :core:engine:connectedDebugAndroidTest           # エンジン (実機 / エミュレータ、画面を使わない)
./gradlew :app:connectedDebugAndroidTest                   # HW 自己診断とエンコーダ一覧 (同上)
```

## ドキュメント

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): 設計と、実機で計測・検証した結果
- [ffmpeg-build/README.md](ffmpeg-build/README.md): FFmpeg と外部ライブラリのビルド

## ライセンス

GNU General Public License v3 ([LICENSE](LICENSE))。

FFmpeg は `--enable-gpl --enable-version3` で構成していて、x264 / x265 / Xvid などの GPL ライブラリと、OpenSSL などの Apache-2.0 ライブラリを含むため、アプリ全体を GPLv3 で配布する。`--enable-nonfree` は使っておらず、libfdk-aac は含まない。
同梱しているソフトウェアの名前・版・ライセンスと本文は [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt) (`scripts/gen-third-party-notices.py` で生成)。
