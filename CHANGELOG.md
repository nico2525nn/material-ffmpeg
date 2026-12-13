# 変更履歴

書式は [Keep a Changelog](https://keepachangelog.com/ja/1.1.0/) にならう。版の付け方は [セマンティック バージョニング](https://semver.org/lang/ja/)。

## [0.1.0] - 2026-12-13

最初のリリース。

### 追加

- **FFmpeg 9.1 をアプリ内で実行するエンジン**
  - 専用プロセス (`:engine`) で JNI 実行し、1 プロセス 1 ジョブ。ネイティブのクラッシュでも UI は落ちない
  - MediaCodec (HW コーデック) と `content://` の直接入出力
  - 進捗・速度・残り時間、正常終了させるキャンセル、停止 (ハング) と空出力の検知
  - フォアグラウンドサービス (Android 15 以降は `mediaProcessing`)、画面が見えている間はエンジンを事前に起動して待ち時間を隠す
- **外部ライブラリ 44 本**を静的リンク (GPL 構成、`--enable-version3`)
  - 映像: x264, x265 (8/10/12 bit), SVT-AV1, libaom, VVenC, Kvazaar, Xvid, dav1d, libvpx, libtheora, OpenJPEG, libwebp
  - 音声: Opus, Vorbis, LAME, Speex, opencore-amr, vo-amrwbenc, liblc3, soxr, Rubber Band, libmysofa, chromaprint
  - 字幕・文字: libass, FreeType, HarfBuzz, FriBidi, Fontconfig, libaribcaption (ARIB 字幕)
  - その他: OpenSSL 3.5 (https), SRT, libxml2 (DASH), libbluray, libgme, vid.stab, zimg, libvmaf, lcms2, libqrencode, quirc, snappy
- **コマンドビルダーの画面**
  - 入力の情報 (ffprobe) → 出力 (コンテナ・映像・音声・範囲・追加オプション) → 生成されたコマンド → 実行
  - 映像は H.264 / HEVC / AV1 / VP9 を HW / SW のエンコーダから選び、preset・レート制御 (CRF / CQ / VBR / CBR)・解像度・fps・10bit を設定
  - ビルドに入っている全エンコーダ (`ffmpeg -encoders`) から選べる「その他のエンコーダ…」
  - エンコーダごとの AVOption (`ffmpeg -h encoder=名前`) を設定するフォーム
  - 生成したコマンドのコピーと、編集して実行
- **HW エンコーダの能力カタログと自己診断**: MediaCodec の申告に加えて、各組み合わせを 1 秒ずつ実際にエンコードして確かめ、動くものだけを出す。OS 更新でやり直す。実行時に HW が失敗したら SW での再実行を提案する
- **コマンド画面**: 任意の `ffmpeg` / `ffprobe` コマンドを実行してログを全部見られる
- 出力の MediaStore への保存、完了後の共有・再生、他のアプリからの「共有」「開く」
- メニューの「ライセンス」で、同梱ソフトウェアの一覧とライセンス本文 (`THIRD_PARTY_NOTICES.txt`) を表示
- アダプティブアイコン (テーマアイコン対応)、ダイナミックカラー

### 配布

- Android 10 (API 29) 以降、`arm64-v8a` / `x86_64`
- ABI 別の APK と universal APK。R8 で縮小
- 16 KB ページサイズ対応 (NDK r30)
- ライセンスは GPLv3。libfdk-aac など nonfree のライブラリは含まない

### 既知の制限

- キュー (複数ジョブの予約)、履歴、テンプレートの保存は未対応
- 長時間のエンコードは、Android 15 以降のフォアグラウンドサービスの上限 (24 時間あたり 6 時間) で止まることがある
- 32 bit 端末 (`armeabi-v7a` / `x86`) には対応しない

[0.1.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.1.0
