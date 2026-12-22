# Material FFmpeg

A Material 3 Expressive GUI app that runs FFmpeg on Android as efficiently as possible while staying fully compatible with the CLI.
It is a command builder for advanced users: assemble ffmpeg commands with a GUI, or write them yourself.

- Source code: https://github.com/nico2525nn/material-ffmpeg
- Changelog: [CHANGELOG.md](CHANGELOG.md)
- Languages: English (default) and Japanese

## Features

- **FFmpeg 9.1 + 44 external libraries**, built from source (x264 / x265 / SVT-AV1 / libaom / VVenC / dav1d / libvpx / Opus / LAME / libass / OpenSSL / SRT / libvmaf and more; see [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt) for the full list)
- FFmpeg runs inside the app through JNI, in a dedicated process (`:engine`). MediaCodec (HW codecs) and direct `content://` input/output are supported. A crash in FFmpeg does not take down the UI
- **Command builder**: input (ffprobe info) → output (container, video, audio, range, extra options) → generated command → run, all on one screen
  - For video, pick H.264 / HEVC / AV1 / VP9 with a HW or SW encoder and set the preset, rate control (CRF / CQ / VBR / CBR), resolution, fps and 10-bit
  - "Other encoders…" lets you pick **any encoder** in the build (`ffmpeg -encoders`)
  - Set each encoder's **AVOptions** (`ffmpeg -h encoder=name`) through a form
  - Copy the generated command, or edit it and run it
- **Command screen**: run any `ffmpeg` / `ffprobe` command and see the full log (`{in}` = the chosen input, `{out.ext}` = an output)
- Progress, speed, time left and cancel. Jobs run as a foreground service
- Outputs are saved to MediaStore (`Movies/MaterialFFmpeg`, `Music/MaterialFFmpeg`; `Download/MaterialFFmpeg` for the command screen) and can be shared or played when done
- Accepts input through "Share" and "Open" from other apps
- 16 KB page size support (NDK r30)
- "Licenses" in the menu shows the bundled software and the full license texts

## HW encoder self-test

What a device claims about its MediaCodec HW encoders and what actually works from FFmpeg can differ (for example, HEVC on the Xperia 5 III claims CQ but fails from FFmpeg). So the app:

1. Reads the HW encoders (H.264 / HEVC / AV1 / VP9) from `MediaCodecList` with their claimed rate controls, 10-bit support and sizes (software implementations are excluded)
2. When opened, **checks each untested combination (implementation × rate control, plus 10-bit for HEVC) by actually encoding one second**. While this runs, the video section shows "Testing HW encoders…"
3. Saves the results and tests again after an OS update (drivers may change) or an app update (FFmpeg may change)
4. Offers only combinations that work at the input resolution and have not failed the test
5. If a HW encoder still fails or stops responding during a job, offers to run it again with the SW encoder

## Supported devices

- Android 10 (API 29) or later
- ABIs: `arm64-v8a` (nearly every real device) and `x86_64` (emulators, some Chromebooks). 32-bit (`armeabi-v7a` / `x86`) is not supported
- Tested on: Xperia 5 III (Android 13), Android 17 emulator (x86_64)

## Download

Each [release](https://github.com/nico2525nn/material-ffmpeg/releases) has per-ABI APKs. Most devices need `material-ffmpeg-<version>-arm64-v8a.apk` (the `universal` APK contains both ABIs and is larger). `SHA256SUMS.txt` lists the checksums.

## Building

Requirements: JDK 17 or later, Android SDK (compileSdk 37), NDK r30 (`30.0.16248370`), CMake 4.1, Docker (for building FFmpeg)

```sh
ffmpeg-build/docker-build.sh       # FFmpeg and external libraries → native/prebuilt/ (first time only, takes a while)
./gradlew :app:assembleDebug       # debug build (applicationId dev.materialffmpeg.dev)
./gradlew :app:assembleRelease     # release build → app/build/outputs/apk/release/app-<abi>-release.apk
```

- Add `-Pmff.abis=arm64-v8a` to build fewer ABIs
- Release signing is read from `keystore.properties` in the repository root (never committed) or from environment variables. Without either, the APKs are left unsigned

  ```properties
  # MFF_KEYSTORE_FILE as an environment variable
  storeFile=~/.android/keystores/release.jks
  # A file containing the password (MFF_KEYSTORE_PASSWORD_FILE), or storePassword= directly (MFF_KEYSTORE_PASSWORD)
  storePasswordFile=~/.android/keystores/release.password
  # Defaults to material-ffmpeg (MFF_KEY_ALIAS). keyPassword defaults to the store password
  keyAlias=material-ffmpeg
  ```

- Release builds are shrunk with R8. Use `app/build/outputs/mapping/release/mapping.txt` to deobfuscate crashes

### Tests

```sh
./gradlew :core:preset:test :core:command:test             # unit tests (JVM)
./gradlew :core:engine:connectedDebugAndroidTest           # engine (device / emulator, headless)
./gradlew :app:connectedDebugAndroidTest                   # HW self-test and encoder list (same)
```

## Translations

UI strings live in `app/src/main/res/values/strings.xml` (English, the default) and `values-ja/strings.xml` (Japanese); the engine's notification strings are in `core/engine/src/main/res`. To add a language, add a `values-<lang>` directory with the same keys.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): design, and results measured and verified on real devices
- [ffmpeg-build/README.md](ffmpeg-build/README.md): building FFmpeg and the external libraries

## License

GNU General Public License v3 ([LICENSE](LICENSE)).

FFmpeg is configured with `--enable-gpl --enable-version3` and includes GPL libraries such as x264 / x265 / Xvid as well as Apache-2.0 libraries such as OpenSSL, so the whole app is distributed under GPLv3. `--enable-nonfree` is not used and libfdk-aac is not included.
The names, versions and licenses of the bundled software, with the license texts, are in [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt) (generated by `scripts/gen-third-party-notices.py`).
