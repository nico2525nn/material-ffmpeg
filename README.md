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
  - "Other…" lets you pick **any encoder** in the build (`ffmpeg -encoders`)
  - Set each encoder's **AVOptions** (`ffmpeg -h encoder=name`) through a form
  - Copy the generated command, or edit it and run it
- **Command screen**: run any `ffmpeg` / `ffprobe` command and see the full log (`{in}` = the chosen input, `{out.ext}` = an output)
- **Queue**: add jobs while one is running, or choose several files to run them with the same settings, adapted to each (a height, fps or bitrate above its own is lowered, for example). Jobs go on in the background
- Progress, speed, time left and cancel
- **Shows what the hardware does**: the chip at the top right lists what the device decodes and encodes in hardware, a lightning bolt marks the codecs it encodes, and each job names what FFmpeg really uses, such as `h264 HW → GPU → hevc HW`
- Outputs are saved to MediaStore (`Movies/MaterialFFmpeg`, `Music/MaterialFFmpeg`; `Download/MaterialFFmpeg` for the command screen) and can be shared or played when done
- Accepts input through "Share" and "Open" from other apps
- 16 KB page size support (NDK r30)
- "Licenses" at the bottom shows the bundled software and the full license texts

## HW encoder self-test

What a device claims about its MediaCodec HW encoders and what actually works from FFmpeg can differ. So the app:

1. Reads the HW encoders (H.264 / HEVC / AV1 / VP9) from `MediaCodecList` with their claimed rate controls and sizes (software implementations are excluded)
2. When opened, **checks each untested combination (implementation × rate control) by actually encoding one second**. While this runs, the video section shows "Testing HW encoders…"
3. Saves the results and tests again after an OS update (drivers may change) or an app update (FFmpeg may change)
4. Offers only combinations that work at the output resolution and have not failed the test
5. Checks which encoders take frames straight from a HW decoder, and which take them from the GPU, and only uses these fast ways there. For 10-bit and the GPU it also compares the picture with the expected one (HDR to SDR with HLG only, not PQ)
6. If a HW encoder still fails or stops responding during a job, offers to run it again with the SW encoder

## Supported devices

- Android 10 (API 29) or later
- ABIs: `arm64-v8a` (nearly every real device) and `x86_64` (emulators, some Chromebooks). 32-bit (`armeabi-v7a` / `x86`) is not supported
- Tested on: Xperia 5 III (Snapdragon 888, Android 13), ZTAB020 tablet (Helio G99, Android 13), Android 17 emulator (x86_64)

## Limitations

- 10-bit with a HW encoder only works from 10-bit HEVC to 10-bit HEVC, into MP4 or MOV, without scaling or extra options, and only if the chip can do it (Snapdragon 888: yes, Helio G99: no). Of the HDR10 metadata, MaxFALL comes out wrong on the Snapdragon. Everything else in 10-bit needs a SW encoder
- SW encoders such as x264 use the CPU alone, so their speed is that of the CPU
- What HW encoders can do (codecs, sizes, rate controls) depends on the device. Only Snapdragon 888 and Helio G99 are tested
- The fast ways from HW decoder to HW encoder, directly or through the GPU (scaling, HDR to SDR), work for MP4 and MOV without extra options. MKV and WebM copy the frames through memory
- On Snapdragon, video that went through the GPU is BT.601 instead of BT.709, because the encoder allows nothing else. It is converted and tagged accordingly, so players that follow the tags show the same picture
- Audio is encoded by the CPU: neither tested device has hardware for it, and FFmpeg could not use it
- Jobs run one at a time. The queue is lost when Android or the user stops the app
- Android 15 and later allow 6 hours of work a day in the background. Waiting jobs then go on when the app is opened again
- The command screen writes to the cache first, so it needs free space for the output twice
- No Vulkan filters, and no libfdk-aac, whose license does not allow distribution with GPL code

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
./gradlew :core:preset:test :core:command:test :app:testDebugUnitTest  # unit tests (JVM); uses ffmpeg from the PATH if there is one
./gradlew :core:engine:connectedDebugAndroidTest           # engine (device / emulator, headless)
./gradlew :app:connectedDebugAndroidTest                   # jobs, all encoders, HW self-test (same)
```

## Translations

UI strings live in `app/src/main/res/values/strings.xml` (English, the default) and `values-ja/strings.xml` (Japanese). To add a language, add a `values-<lang>` directory with the same keys.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): design, and results measured and verified on real devices
- [ffmpeg-build/README.md](ffmpeg-build/README.md): building FFmpeg and the external libraries

## License

GNU General Public License v3 ([LICENSE](LICENSE)).

FFmpeg is configured with `--enable-gpl --enable-version3` and includes GPL libraries such as x264 / x265 / Xvid as well as Apache-2.0 libraries such as OpenSSL, so the whole app is distributed under GPLv3. `--enable-nonfree` is not used and libfdk-aac is not included.
The names, versions and licenses of the bundled software, with the license texts, are in [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt) (generated by `scripts/gen-third-party-notices.py`).
