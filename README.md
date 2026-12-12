# Material FFmpeg

FFmpeg を Android で、最高効率かつ CLI と完全互換で動かすための、Material 3 Expressive の GUI アプリ。

- FFmpeg 9.1 + 外部ライブラリ 24 本 (x264 / x265 / SVT-AV1 / dav1d / libass / OpenSSL など) を自前ビルド
- FFmpeg はアプリ内 (専用プロセス `:engine`) で JNI 実行。MediaCodec (HW コーデック) と `content://` に対応
- 16 KB ページサイズ対応 (NDK r30)

## ビルド

```sh
ffmpeg-build/docker-build.sh   # FFmpeg と外部ライブラリ (初回のみ、十数分)
./gradlew :app:assembleDebug
```

## ドキュメント

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): 設計と、実機で計測・検証した結果
- [ffmpeg-build/README.md](ffmpeg-build/README.md): FFmpeg のビルド

## ライセンス

GPL v3 (x264 / x265 などの GPL ライブラリを含むため)。[LICENSE](LICENSE) を参照。
