# material-ffmpeg アーキテクチャ計画 (v0 / 2026-12)

> 目標: **Material 3 Expressive** の簡素で使いやすい GUI から、**FFmpeg の CLI と完全互換**の処理を **Android 上で最高効率**で実行する。

---

## 0. リサーチ結果の要点

| 項目 | 現状 (2026-12) | 設計への影響 |
|---|---|---|
| FFmpegKit (arthenica) | 2025-04 に引退、バイナリは配布終了。後継の `ffmpeg-kit-next` はソースのみのリリース | **そのまま依存しない** |
| コミュニティフォーク | `dev.ffmpegkit-maintained:ffmpeg` 8.1.7 (FFmpeg n8.1.2)。無料版は LGPL で **H.264/H.265 エンコードなし**。GPL/HW 版は有料 | 「完全互換」の要件を満たさない → **自前ビルド** |
| FFmpeg 本体 | 最新安定版は **9.1 (2026-11-20)**。9.0 は 2026-08 | 9.1 系を固定してポイントリリースに追従 |
| MediaCodec | `h264/hevc/vp8/vp9/mpeg4/av1_mediacodec` のエンコーダ・デコーダあり。**NDK 経路は JVM の外 (exec したバイナリ) だと Android 15 以降で動かないことがある**と公式ドキュメントに記載 | **JNI でアプリ内実行**して JVM を持たせる |
| `content://` 入出力 | FFmpeg 7.0 以降、libavformat に Android content resolver プロトコルが入っている (`av_jni_set_android_app_ctx`)。これも JVM が必要 | SAF の URI を**コピーせず直接** FFmpeg に渡せる |
| バイナリ exec 方式 | Android 10 以降は W^X 制約があるため、`lib*.so` を nativeLibraryDir に置く必要がある。fd の引き継ぎ・JVM 不在・プロセス管理対象外など問題が多い | 採用しない |
| 16 KB ページサイズ | Play では 16 KB 非対応のネイティブコードを含む更新が **2027-02-01 以降リリース不可**。NDK r28 以降は既定で 16 KB アライン | NDK r28+ で全ライブラリをビルド、CI で検証 |
| FGS | `mediaProcessing` タイプ (Android 15 以降)。**24 時間あたり合計 6 時間**の上限があり、`onTimeout()` で停止しないとクラッシュする | タイムアウト処理を必須にする |
| M3 Expressive | **Compose Material3 1.5.0 で stable** (2026-12-02)。FloatingToolbar / SplitButton / ButtonGroup / 波形プログレス / MotionScheme などが stable | Experimental API なしで作れる |

---

## 1. 全体構成

```
┌──────────────────────────── :app プロセス (UI) ────────────────────────────┐
│ Compose + MaterialExpressiveTheme                                          │
│  Home / Presets / Command Editor / Jobs / Media Info / Settings            │
│        │ ViewModel (StateFlow)                                             │
│  ┌─────▼──────────┐   ┌──────────────┐   ┌───────────────┐                 │
│  │ PresetEngine   │──▶│ JobRepository│──▶│ Room / DataStore│               │
│  │ (純Kotlin,     │   └──────┬───────┘   └───────────────┘                 │
│  │  argv 生成)    │          │ AIDL (Binder)                               │
└──┴────────────────┴──────────┼─────────────────────────────────────────────┘
                               │  + ParcelFileDescriptor (progress pipe)
┌──────────────────────────────▼── :engine プロセス (android:process) ───────┐
│ EngineService  (FGS type=mediaProcessing, PARTIAL_WAKE_LOCK)               │
│   ├ JobRunner: 1プロセス=1ジョブ実行 / キャンセル / onTimeout             │
│   └ JNI bridge (libmffbridge.so)                                           │
│        ├ JNI_OnLoad: av_jni_set_java_vm + av_jni_set_android_app_ctx      │
│        ├ ffmpeg_main(argc, argv)  ← fftools/ffmpeg を関数化              │
│        ├ ffprobe_main(argc, argv) ← -of json でメディア情報               │
│        └ av_log callback → ring buffer → Binder コールバック              │
│   libavcodec / libavformat / libavfilter / ... (FFmpeg 9.1, 共有ライブラリ) │
│   + x264, x265, SVT-AV1, dav1d, libvpx, opus, lame, libass ...             │
└────────────────────────────────────────────────────────────────────────────┘
```

### 主要な判断と理由

1. **FFmpeg は自前ビルド (Docker + NDK r28 以降)**
   - バージョン・コーデック構成・最適化フラグ・16 KB アラインを自分で管理できる。
   - 外部ライブラリのビルドレシピは、旧 ffmpeg-kit のスクリプト (オープンソース) を参考にする。

2. **アプリ内 JNI 実行 + 専用プロセス分離** (exec 方式は使わない)
   - JVM があるので MediaCodec が Java 経路で安定して動き、`content://` も直接読み書きできる。
   - fftools はグローバル状態を持つので、**1 プロセスにつき 1 ジョブ**にする。プロセスが分かれているので、ネイティブのクラッシュや `exit()` があっても UI 側は落ちない。Binder の死亡通知 (`linkToDeath`) で失敗を検知する。
   - 強制キャンセルはプロセスを kill するだけでよいので、確実に止められる。

3. **コマンドは常に argv (`List<String>`) として扱う**。シェル文字列は通さない。
   - GUI のプリセットも手入力コマンドも、最終的に同じ `FfmpegInvocation(argv, inputs, outputs)` になる。これが「完全互換」の基盤。

---

## 2. 「最高効率」のための施策

| レイヤ | 施策 |
|---|---|
| I/O | SAF / MediaStore の URI を **一時コピーせず** `content://` プロトコルで直接読む。出力は `"rw"` で開き、mp4 の `+faststart` などのシークに対応。シークできない provider (クラウド等) だけキャッシュ経由に自動で切り替える |
| 処理経路の自動選択 | プリセットはまず **stream copy (`-c copy`) で済むか**を判定する (トリム・remux・音声抽出など)。再エンコードは必要な場合だけ |
| HW エンコード | 「ハードウェア優先」設定で `*_mediacodec` を使う。エンコーダを開けない、または解像度アラインで失敗したら **ソフトウェアエンコーダへ自動フォールバック**し、端末ごとの成否を記録して次回から使う |
| SW コーデック | AV1 デコードは dav1d、AV1 エンコードは SVT-AV1 (どちらも aarch64 NEON 最適化あり)、H.264/H.265 は x264/x265 (asm 有効)。遅い libaom は入れない |
| ビルド | ABI は `arm64-v8a` (配布用) と `x86_64` (エミュレータ用) のみ。clang `-O2` + FFmpeg 標準の aarch64 asm、外部ライブラリは LTO を検討。AAB の ABI 分割で配布サイズを抑える |
| スレッド | FFmpeg 7.0 以降の CLI はマルチスレッドなので、ジョブは**既定で直列キュー**にする (並列実行はサーマルスロットリングで逆効果になりやすい)。上級設定で 2 並列まで (`:engine0` / `:engine1`) |
| 電力・温度 | 実行中は PARTIAL_WAKE_LOCK を保持。`PowerManager.getThermalHeadroom()` を監視して、高温時に警告や一時停止の提案を出す |
| 進捗 | `-progress pipe:N -nostats` で key=value の構造化出力を受ける (ログのパースに頼らない)。duration は事前に ffprobe で取得し、% と ETA を出す |

### 2.1 高速化ロードマップ (全部やる)

| # | 施策 | 入れる Phase |
|---|---|---|
| 1 | stream copy の自動判定 (remux・音声抽出・キーフレーム位置でのカット) | 3 |
| 2 | スマートカット (カット位置の前後の GOP だけ再エンコードし、残りはコピー) | 3 |
| 3 | HW デコード → HW エンコードのゼロコピー経路、`operating_rate`、NDK 非同期モード (検証済み) | 3 |
| 4 | GPU フィルタの高速経路 (Surface → GLES/Vulkan → エンコーダの Surface)。Media3 Transformer の併用か自前実装かは、実測して決める | 4 |
| 5 | 分割並列エンコード (キーフレームで分割 → 複数のエンジンプロセス → `-c copy` で結合) | 4 |
| 6 | SW エンコーダのモバイル向け既定プリセット (x264 veryfast、SVT-AV1 preset 8〜10 など) | 3 |
| 7 | ADPF (Performance Hint API) と、重いスレッドを big コアに寄せる | 4 |
| 8 | ビルドの最適化 (LTO、外部ライブラリの NEON/dotprod アセンブリ) | 0〜1 (一部済み) |
| 9 | 無駄な処理を削る (`-map`、`-ss` を入力の前に置く、キーフレームだけデコードするサムネイル) | 3 |
| 10 | エンジンのプリウォーム (起動の約 1 秒を隠す) | 2 |
| 11 | 温度の余裕 (thermal headroom) を見て負荷を調整する | 4 |

---

## 3. 「完全互換」の担保

- **コマンドモード**: 任意の ffmpeg / ffprobe の引数をそのまま実行できる。入力は `{in1}` `{in2}`、出力は `{out}` のプレースホルダで書き、ファイルピッカーで選んだ URI に置き換える。引用符を正しく扱うトークナイザを自作して単体テストする。
- **プリセット → コマンドの可視化**: どのプリセットも、生成したコマンドを常にプレビューして編集できる。「コマンドとして開く」で上級者モードに移れる。
- **実行時の能力検出**: `-encoders / -decoders / -filters / -muxers / -hwaccels / -buildconf` の結果をキャッシュし、補完候補や UI の選択肢をビルド構成から動的に作る (ハードコードしない)。
- **ライブラリ構成 (GPL フル版)**:
  外部ライブラリ 44 本。x264, x265, SVT-AV1, libaom, VVenC, Kvazaar, Xvid, dav1d, libvpx, libtheora, OpenJPEG, libwebp, libopus, libvorbis, lame, Speex, opencore-amr, vo-amrwbenc, liblc3, zimg, soxr, libass + freetype + harfbuzz + fribidi + fontconfig (字幕焼き込み・drawtext)、libaribcaption (ARIB 字幕)、libxml2 (DASH)、OpenSSL 3 (`--enable-version3`)、libsrt、libbluray、libgme、vid.stab、rubberband、libvmaf、lcms2、libmysofa、chromaprint、qrencode / quirc、snappy。一覧と版は `ffmpeg-build/versions.sh` と `THIRD_PARTY_NOTICES.txt`。
  **libfdk-aac は nonfree で再配布できないので入れない** (FFmpeg 内蔵の aac エンコーダを使う。9.1 で改善されている)。
- **フォント**: fontconfig から `/system/fonts` とアプリ内の `files/fonts` (ユーザーが追加したフォント) が見えるように、起動時に fonts.conf を生成する。日本語は Noto Sans CJK へ自動でフォールバックする (実機確認済み)。
- **content:// の注意点** (実機確認済み):
  - URI に拡張子が無いので、出力形式は必ず `-f` で明示する (プリセット側で付与する)。
  - FFmpeg は書き込みを `"w"` モードで開くが、Android の一部のプロバイダは `"w"` で既存ファイルを切り詰めない。上書きはせず、常に新しいドキュメントを作って書き込む。
  - MediaStore に書き込む場合は `IS_PENDING=1` で作成し、完了後に 0 にする。
- **互換テスト**: 代表的なコマンド (remux、トリム、各コーデックへのエンコード、filter_complex、字幕焼き込み、HLS 出力など) をゴールデンテストとして、x86_64 エミュレータと実機の CI で実行する。

---

## 4. UI 設計 (Material 3 Expressive)

**方針: 画面は 1 つの縦スクロールで「入力 → 出力の設定 → 生成されたコマンド → 実行」。** 設定画面・履歴・ナビゲーションバーは置かない。
初心者向けの「処理を選ぶだけ」の UI ではなく、**ffmpeg のコマンドを GUI で組み立てる上級者向けのコマンドビルダー**とする。GUI で作れないことは、生成したコマンドをそのまま編集して実行すればよい (CLI と完全互換)。

### 4.1 画面

| 画面 / 状態 | 内容 | 使う M3E 部品 |
|---|---|---|
| 入力なし | 「入力を選ぶ」ボタンだけ。他のアプリからの共有 (`ACTION_SEND`) と「開く」(`ACTION_VIEW`) でも入れる | Medium サイズの `Button` (押すと形が変わる `ButtonDefaults.shapes()`) |
| 入力 | ffprobe で読んだファイル名・サイズ・長さ・各ストリーム (解像度・fps・コーデック・ビット深度・音声のチャンネル) | `LoadingIndicator` (読み込み中) |
| 出力 | コンテナ (MP4 / MKV / WebM / MOV / M4A / MP3 / Opus / FLAC / WAV)、追加オプション (任意の引数を出力の直前に足す) | ドロップダウンの行 |
| 映像 | コピー / コーデック (H.264 / HEVC / AV1 / VP9) / その他のエンコーダ / なし。コーデックを選ぶと HW・SW のエンコーダ、preset、レート制御 (CRF / CQ / VBR / CBR)、品質かビットレート、解像度、fps、10bit、エンコーダ固有のオプション | 〃、`Switch` |
| 音声 | コピー / AAC・Opus・MP3・FLAC など / その他のエンコーダ / なし。ビットレート、チャンネル、サンプルレート、エンコーダ固有のオプション | 〃 |
| 範囲 | 開始 (`-ss`) と終了 (`-to`) | テキスト入力 |
| コマンド | 設定から生成した `ffmpeg …` (`{in}` / `{out.拡張子}` 付き) をそのまま表示。「コピー」「編集して実行」 | — |
| 実行バー (下端) | 実行できない理由 (あれば) と「実行」。実行中は進捗率・速度・残り時間・使っているエンコーダ (HW / SW)・キャンセル | `LinearWavyProgressIndicator` |
| 完了 / 失敗 | 完了: サイズの変化と所要時間、「共有」「開く」。失敗: ログの末尾。HW エンコーダで失敗した時は「SW で再実行」を出す | カード |
| コマンド画面 | 右上のアイコンから開く。任意の `ffmpeg` / `ffprobe` コマンドを実行してログを全部見られる。`{in}` = 選んだ入力、`{out.拡張子}` = 出力 (成功したら `Download/MaterialFFmpeg` に保存) | — |
| ライセンス | 右上のメニュー (︙) から開く。同梱ソフトウェアとライセンス本文 (`THIRD_PARTY_NOTICES.txt`) を表示 | — |

- `MaterialExpressiveTheme` + ダイナミックカラー (Android 12+) + `MotionScheme.expressive()`
- 保存先は MediaStore (`Movies/MaterialFFmpeg`、`Music/MaterialFFmpeg`)。作成時は `IS_PENDING=1` で、成功したら公開、失敗・キャンセルしたら削除する
- ジョブは `Application` が持つ `JobRunner` が 1 つずつ実行し、画面の再生成をまたいで続く。画面が見えている間はエンジンのプロセスを事前に起動しておく (`EngineClient.prewarm`、起動の約 1 秒を隠す)
- minSdk は 29 (Android 10)。MediaStore の `RELATIVE_PATH` と `MediaCodecInfo.isHardwareAccelerated` を前提にできる

### 4.2 全エンコーダの選択と AVOption フォーム

GUI の選択肢はハードコードせず、**ビルドに入っている ffmpeg 自身に聞いて作る** (`core/preset` の `FfmpegHelp`)。

- 「その他のエンコーダ…」: `ffmpeg -encoders` の一覧 (映像 115 / 音声 82 / 字幕 11、検索つき) から任意のエンコーダを選べる。選ぶと `-c:v 名前` になり、解像度・fps・ビットレートなど共通の項目だけ GUI で設定する
- エンコーダ固有のオプション: `ffmpeg -h encoder=名前` の AVOption (型・既定値・範囲・名前付き定数) を読んで、選んだオプションだけをフォームで設定する。定数があれば選択肢、bool はスイッチ、数値は範囲つきの入力。設定したものだけが `-名前 値` としてコマンドに入る
- どちらの結果も、アプリの更新 (`lastUpdateTime`) まで `files/ffhelp/` に保存する (2 回目以降はエンジンを起動しない)

### 4.3 HW エンコーダの能力カタログと自己診断

MediaCodec の HW エンコーダは端末ごとに「申告と実際」が食い違うので、**申告と実測の両方**で判断する (`app` の `HwEncoderCatalog`)。

1. **能力カタログ**: `MediaCodecList` から、HW 実装 (`isHardwareAccelerated` かつ `!isSoftwareOnly`、エイリアスと `c2.android.*` / `OMX.google.*` は除く) の H.264 / HEVC / AV1 / VP9 エンコーダを集め、レート制御 (VBR / CBR / CQ)・HEVC の Main10・対応サイズ・ビットレート上限を読む。ソフトウェア実装は FFmpeg から使うと空出力やハングになるので最初から除外する
2. **自己診断**: アプリが前面に来た時、まだ試していない組み合わせ (実装 × レート制御、HEVC は 10bit も) を、`testsrc2` の 720p を 1 秒ずつ実際にエンコードして確かめる (`-codec_name` で実装を固定、10 秒応答がなければ失敗扱い)。診断中は映像の欄に「HW エンコーダを診断中…」と出る
3. 結果は `SharedPreferences` に保存し、`Build.FINGERPRINT` が変わったら (OS 更新でドライバが変わりうるので) 捨てて診断し直す
4. UI には**入力の解像度で使えて、診断で失敗していない**組み合わせだけを出す。例: Xperia 5 III の HEVC は CQ を申告するが FFmpeg からは失敗するので、レート制御の選択肢から CQ が消える。診断前は申告だけで出し、診断で成功したものを優先する
5. それでも実行時に HW エンコーダが失敗・ハングした場合 (15 秒進捗がない) は打ち切り、「SW で再実行」を提案する (自動では切り替えない。何で実行したかを利用者が把握できるように)

instrumentation テスト `HwDiagnosticsTest` (画面を使わない) で、実機の自己診断とエンコーダ一覧の取得を確かめられる。

## 5. モジュール構成

```
material-ffmpeg/
├─ app/                    # Compose UI, MainViewModel, JobRunner, HwEncoderCatalog, MediaStore 出力
├─ core/
│  ├─ preset/              # 出力設定 → argv (CommandBuilder)、ffprobe JSON、-encoders / -h の解析 (純 Kotlin, JVM テスト)
│  ├─ command/             # コマンド文字列のトークナイザと逆変換 (純 Kotlin, JVM テスト)
│  └─ engine/              # EngineService (:engine)、AIDL、JNI の Kotlin 側、進捗と停止検知
├─ native/
│  ├─ bridge/              # CMake: fftools (ffmpeg / ffprobe) を関数化 + JNI → libmffengine.so
│  └─ prebuilt/<abi>/      # ビルド済み FFmpeg と外部ライブラリの静的ライブラリ (コミットしない)
├─ ffmpeg-build/           # Dockerfile + スクリプト (NDK r30, lgpl / gpl フレーバー)
├─ scripts/                # 開発用スクリプト、THIRD_PARTY_NOTICES の生成
└─ docs/
```

- 技術スタック: Kotlin 2.5、Compose BOM (Material3 1.5)、kotlinx.serialization (JSON ツリー API)、Coroutines/Flow。DI は小規模なので**手動 DI** (簡素さを優先)。Navigation / Room / DataStore は今のところ使っていない (画面の切り替えは 3 つだけ、保存するのは自己診断の結果とヘルプのキャッシュだけ)。
- SDK: `minSdk 29`、`targetSdk` / `compileSdk` は 37.1 (最新に追従)。

---

## 6. Engine の詳細

```kotlin
// engine-api (AIDL のイメージ)
interface IEngine {
    void start(in JobSpec spec, IJobCallback cb);   // spec = argv + URI権限付与済みURI
    void cancel(boolean graceful);                  // graceful: SIGINT相当で正常終了 → 一定時間後に kill
}
interface IJobCallback {
    void onProgress(in Progress p);                 // out_time_us, speed, fps, size
    void onLog(int level, String line);             // 間引き & 上限あり
    void onFinished(int returnCode);
}
```

- **URI 権限**: UI プロセスで取得した URI 権限を、`grantUriPermission` で同じアプリ内の `:engine` プロセスでも使える。同一 UID なので基本的に問題ない。
- **キャンセル**: ① fftools の `received_sigterm` を JNI から立てて、正常にファイナライズする (出力ファイルが壊れない) → ② 5 秒で終わらなければ `Process.killProcess`。
- **FGS タイムアウト**: `onTimeout()` で ①を実行してジョブを「中断」状態にし、ユーザーに通知する。
- **fftools のパッチは最小限**: `main` を `ffmpeg_main` にリネーム、シグナル・stdin 処理を無効化、ログを callback に流す。残っている `exit()` / `abort()` はプロセス分離で吸収する。

---

## 7. ライセンス・配布

- x264 / x265 などを含む **GPL フル版が「完全互換」の前提**になる → アプリは **GPLv3 のオープンソース**として公開する (OpenSSL 3 / opencore-amr などの Apache-2.0 と組み合わせるため `--enable-version3`)。
- `--enable-nonfree` は使わない (libfdk-aac は入れない)。
- 同梱ソフトウェアの一覧 (名前・版・ライセンス・入手元)、著作権表示とライセンス本文はリポジトリ直下の `THIRD_PARTY_NOTICES.txt`。`scripts/gen-third-party-notices.py` がビルドで展開したソースから生成し、`ffmpeg-build/versions.sh` と版が食い違うと失敗する。アプリにはビルド時に assets としてコピーし、メニューの「ライセンス」で読める。
- リリース APK は ABI 別 (`arm64-v8a` / `x86_64`) と universal。R8 で縮小し、署名は `keystore.properties` か環境変数から読む (無ければ未署名)。
- ビルド環境のパスがバイナリに残らないことを確認済み (FFmpeg はコンテナ内の `/work`、`-ffile-prefix-map` で置換)。
- H.264 / HEVC の特許は地域によってリスクがある (個人配布や OSS ではほぼ問題にならないが、念のため記載しておく)。

---

## 8. ロードマップ

| Phase | 内容 | 完了条件 |
|---|---|---|
| 0 | `ffmpeg-build/`: Docker + NDK で FFmpeg 9.1 (LGPL 最小構成) を arm64 / x86_64 向けにビルド。16 KB アラインの検証スクリプト | `.so` が生成され、llvm-objdump で 16 KB アラインを確認できる |
| 1 | `native/bridge` + `core/engine`: `:engine` プロセスで `ffmpeg -version` と `content://` の remux を実行。progress pipe とキャンセル | エミュレータで mp4→mkv の remux が動き、キャンセルできる |
| 2 | UI の骨組み: テーマ、Home、コマンドエディタ、ジョブ画面 | 任意のコマンドを GUI から実行できる |
| 3 | `core/preset`: 主要プリセット、ffprobe 情報、stream copy 判定、MediaCodec と自動フォールバック | プリセット 6 種以上が実機で動く |
| 4 | GPL フル構成、フォントと字幕、共有インテント、キュー、履歴とテンプレート | ゴールデンテストが通る |
| 5 | アダプティブ UI、ベンチマーク (SW と HW の比較、温度)、ライセンス画面、リリース | Play / F-Droid に出せる品質 |

**v0.1.0 の時点**: Phase 0〜3 と、Phase 4 の GPL フル構成・フォントと字幕・共有インテント、Phase 5 のライセンス画面とリリースビルドまで。キュー・履歴・テンプレート・アダプティブ UI・ゴールデンテストは未着手。

## 8.5 実測結果: ハードウェアエンコード (2026-12-12, Xperia 5 III / SOG05, Snapdragon 888, Android 13)

FFmpeg 9.1 をアプリ内 (`:engine` プロセス、JNI) で実行。素材は 1080p30 の H.264。

| 経路 | fps | 速度 |
|---|---|---|
| testsrc2 生成のみ (CPU、参考) | 162 | 5.4x |
| HW エンコードのみ (h264_mediacodec、既定オプション) | 52 | 1.7x |
| 〃 `-pix_fmt nv12 -ndk_codec 1 -ndk_async 1` | 81 | 2.7x |
| 〃 さらに `-operating_rate 1000` | 88〜90 | 2.9〜3.0x |
| SW デコード → hevc_mediacodec (yuv420p) | 88 | 2.9x |
| HW デコード (バッファ) → hevc_mediacodec | 75 | 2.5x |
| **HW デコード → HW エンコード (ゼロコピー、`-hwaccel mediacodec -hwaccel_output_format mediacodec`)、operating_rate 240〜1000、60 秒素材** | **92〜94** | **3.1x** |
| `-c copy` (remux) | — | 196x |

分かったこと:
- 実際に使われていたのは `c2.qti.avc.encoder` (Qualcomm のハードウェア実装)。ソフトウェア実装 (`c2.android.*`) が選ばれることはなかった。
- JVM があるアプリ内実行なら、Android 13 では NDK 経路 (`-ndk_codec 1`) も問題なく動き、非同期モードと組み合わせると速い。
- **`operating_rate` を指定しないと、エンコーダが省電力クロック (実時間に近い速度) で動く**。プリセットでは必ず指定する。ただし大きすぎる値 (32767) は EINVAL で失敗するので、端末の性能情報から上限内に収める (240 で十分)。
- **SW デコード + `-pix_fmt nv12` + mediacodec エンコーダの組み合わせは失敗する** (filter 再初期化で ENOSYS)。SW デコードのときは yuv420p のまま渡す。
- エンジンプロセスの起動と 22MB の .so 読み込みに約 1 秒かかる → UI を開いた時点でエンジンプロセスを先に起動しておく (プリウォーム) と体感が良くなる。
- `SIGINT` によるキャンセルで、途中までの mp4 が正しく閉じられることを確認した。
- 同じゼロコピー変換が、再インストール直後に 1 回だけ EINVAL (-22) で失敗した。その後 6 回連続で実行しても再現していない → HW 経路は「失敗したら 1 回リトライし、それでも駄目なら SW へフォールバック」にする。
- 連続実行すると、同じ変換が 4.8 秒から 8 秒程度に遅くなることがあった。端末の温度ステータスは 0 (スロットリングなし、CPU 約 50℃) で、原因は未特定。長時間ジョブの性能は、別途計測が必要。

### SW / HW エンコーダの速度 (同端末、1080p30 10 秒、画面オフ・instrumentation 実行)

| エンコーダ | fps | 出力サイズ |
|---|---|---|
| デコードのみ (h264 SW) | 173 | — |
| x264 veryfast crf23 | 41〜46 | 5.9 MB |
| x264 medium crf23 | 32 | 6.7 MB |
| x265 ultrafast crf26 | 53 | 5.1 MB |
| x265 fast crf26 | 22 | 7.0 MB |
| x265 fast 10bit | 16 | 7.0 MB |
| SVT-AV1 preset 10 crf35 | 57 | 6.4 MB |
| SVT-AV1 preset 8 crf35 | 27 | 6.9 MB |
| VP9 realtime cpu-used 8 | 26 | 3.9 MB (4 Mbps 指定) |
| **HW HEVC (SW デコード → hevc_mediacodec)** | **127** | 7.3 MB |

- x264 は NEON + DotProd が有効、10 スレッド。デコードは律速ではない。
- **Qualcomm の HW エンコーダは、色情報を指定しないと `color_space=ycgco` / `color_transfer=log316` という不正なタグを書く。** これを入力にすると、ピクセルフォーマット変換 (nv12・10bit など) が swscale で ENOSYS になって失敗する。以前「SW デコード + nv12 が失敗する」と書いた件の原因もこれだった。
  → HW エンコード時は必ず `-colorspace/-color_primaries/-color_trc/-color_range` を明示する (入力の値を引き継ぎ、不明なら bt709/tv)。入力側に不正なタグがあるファイルは、ffprobe で検出して `setparams` で補正する。
- 画面オフ (instrumentation) で計測した今回は、HW HEVC が 127fps 出た (前回の画面オン・ゼロコピーでは 94fps)。条件による差が大きいので、ゼロコピーとバッファ経路のどちらを既定にするかは、長尺素材で改めて比較して決める。

### エミュレータ (Android 17, x86_64) で分かったこと

- MediaCodec はソフトウェア実装 (`c2.android.*`) しかなく、FFmpeg から使うと **H.264 は 0 パケットのまま終了コード 0**、**HEVC はハング**した。
  → HW 経路では `MediaCodecList` で `isHardwareAccelerated` なエンコーダを選び、`c2.android.*` / `OMX.google.*` は使わない (見つからなければ最初から SW エンコーダ)。
- エンジンに安全装置を入れた:
  - **停止検知** (`EngineEvent.Stalled`): frame / out_time / total_size が一定時間 (既定 30 秒) 変化しなければ通知する。キャンセルするかは呼び出し側が決める (ネットワーク入力などで正当に止まることもある)。HW プリセットでは、通知を受けたらキャンセルして SW にフォールバックする。
  - **空出力の検知** (`Finished.emptyOutput`): 終了コード 0 でも「Output file is empty」が出ていれば失敗として扱う。
- FFmpeg の `main` が呼ぶ Binder スレッドプールの初期化が、アプリ内では Android 17 で abort した → パッチで JVM 内ならスキップ (`ffmpeg-build/patches/ffmpeg/0001-*`)。

**プリセットの HW 経路の既定値**: 入力が HW デコード可能ならゼロコピー経路、そうでなければ SW デコード → HW エンコード (yuv420p)。いずれも `-operating_rate 240`。失敗したら SW エンコーダ (x264/x265/SVT-AV1) へフォールバックする。

## 8.6 テスト方針 (手元の端末)

| 端末・環境 | 役割 |
|---|---|
| Xperia 5 III (常設) | 日常の開発、Qualcomm の HW エンコード、性能と発熱 |
| x86_64 エミュレータ (最新 OS) | UI、FGS (mediaProcessing / 6 時間上限)、フォールバック動作 |
| 16 KB ページのエミュレータ | 16 KB 環境でネイティブライブラリが動くか |
| Pixel 8a (区切りごとだけ) | Tensor の HW エンコード、最新 OS の実機確認。開発版は `.dev` サフィックスで共存させる |

`scripts/devrun.sh "<コマンド>"` で、接続中の端末に任意のコマンドを流して結果を見られる (デバッグビルドのみ)。

## 9. 主なリスク

- **MediaCodec エンコーダの端末差** (解像度アライン、ビットレートモード、色空間): 自動フォールバックと端末ごとの結果キャッシュで対応する。
- **APK サイズ** (v0.1.0 で arm64-v8a 約 62 MB、x86_64 約 87 MB。`.so` は 16 KB アラインのため非圧縮で格納): ABI 別 APK で配る。使わない muxer / filter は無効化しない (互換性を優先)。
- **FFmpeg の更新への追従**: fftools へのパッチを小さく保ち、パッチファイルとして管理する。
- **6 時間 / 24 時間の FGS 上限**: 長時間エンコードは中断して再開できるようにする (セグメント単位でエンコードして最後に結合する方式は将来検討)。
