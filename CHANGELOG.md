# Changelog

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Fixed

- **Failures are no longer swallowed.** A read error on the log pipes was treated as end of file, a failed stdout/stderr redirection was ignored (the tool then ran with no log at all), and an exception from the native call only reached logcat. All of them now reach the app with their cause
- **Why a run failed is taken from FFmpeg's log levels** (lines at error level or worse, captured by an `av_log` callback) instead of searching the log for words like "Error"
- **A cancel pressed while a job is still preparing is no longer lost.** It used to be ignored until the encode had run to the end
- The incomplete output of a failed or cancelled job is reported when it cannot be deleted, instead of being left behind silently
- "Open" says when no app can open the output instead of doing nothing
- Loading the encoder list or an encoder's options shows the error and can be retried, instead of a spinner that never stops (also fixed: the spinner shown once every option had been added)
- Invalid extra options can no longer be dropped silently when running
- The CA bundle for HTTPS is built by parsing each system certificate as X.509; unreadable files are logged by name, an empty bundle is reported, and the bundle is replaced atomically
- **HW encodes no longer fail at random with "Invalid argument"** (rare; seen with H.264 CBR on a Snapdragon 888). FFmpeg dropped the data of a MediaCodec buffer that also carried the end-of-stream flag; the same bug could lose the last frame of an encode. Fixed with a patch to `mediacodecenc.c`
- One failed attempt no longer hides a HW encoder mode until the next update: the self-test records a failure only when it happens twice in a row
- `-Pmff.abis=<abi>` builds work again for the app (ABI splits and `ndk.abiFilters` conflicted)

### Changed

- The HW self-test never makes the user wait: probing a file, loading encoder help or starting a job pauses it, and it resumes afterwards. Interrupted checks are not recorded as failures, and each failure's reason is logged
- HW self-test results are also discarded when the app (and with it the bundled FFmpeg) is updated, not only after an OS update
- FFmpeg and all external libraries are built for API 29, matching the app's minSdk
- `JobRunner` was split: `EngineQueries` (ffprobe and encoder help) and `HwSelfTest` are separate, and `MaterialFfmpegApp` wires them together

## [0.2.0] - 2026-12-13

### Changed

- **The app UI is now in English by default.** Japanese is still available and is used when the device (or the app's language setting) is Japanese
- The language can be chosen per app on Android 13+ (Settings → Apps → Material FFmpeg → Language)
- Every user-visible string moved to string resources, including dialogs, the run bar, results, error messages and the progress notification
- Reasons a command cannot run (for example, a codec that cannot be copied into the chosen container) are produced as typed problems by the command builder and shown in the current language
- Everything published is now in English: README, changelog, architecture notes, build docs, code comments and `THIRD_PARTY_NOTICES.txt`

### Fixed

- The command screen hint now shows the `{out.ext}` placeholder even after an input is chosen
- The notification channel name follows the current language
- The command screen no longer shows the result of a job started from the main screen

## [0.1.0] - 2026-12-13

First release.

### Added

- **An engine that runs FFmpeg 9.1 inside the app**
  - Runs through JNI in a dedicated process (`:engine`), one job per process. A native crash does not take down the UI
  - MediaCodec (HW codecs) and direct `content://` input/output
  - Progress, speed and time left, graceful cancel, stall (hang) and empty output detection
  - Foreground service (`mediaProcessing` on Android 15+); the engine is started ahead of time while the UI is visible to hide the startup delay
- **44 external libraries** linked statically (GPL configuration, `--enable-version3`)
  - Video: x264, x265 (8/10/12-bit), SVT-AV1, libaom, VVenC, Kvazaar, Xvid, dav1d, libvpx, libtheora, OpenJPEG, libwebp
  - Audio: Opus, Vorbis, LAME, Speex, opencore-amr, vo-amrwbenc, liblc3, soxr, Rubber Band, libmysofa, chromaprint
  - Subtitles and text: libass, FreeType, HarfBuzz, FriBidi, Fontconfig, libaribcaption (ARIB subtitles)
  - Other: OpenSSL 3.5 (https), SRT, libxml2 (DASH), libbluray, libgme, vid.stab, zimg, libvmaf, lcms2, libqrencode, quirc, snappy
- **Command builder screen**
  - Input info (ffprobe) → output (container, video, audio, range, extra options) → generated command → run
  - For video, pick H.264 / HEVC / AV1 / VP9 with a HW or SW encoder and set the preset, rate control (CRF / CQ / VBR / CBR), resolution, fps and 10-bit
  - "Other encoders…" lets you pick any encoder in the build (`ffmpeg -encoders`)
  - A form for each encoder's AVOptions (`ffmpeg -h encoder=name`)
  - Copy the generated command, or edit it and run
- **HW encoder capability catalog and self-test**: on top of what MediaCodec claims, every combination is checked by actually encoding one second, and only working ones are offered. Redone after OS updates. When a HW encoder fails at run time, a retry with the SW encoder is offered
- **Command screen**: run any `ffmpeg` / `ffprobe` command and see the full log
- Saving outputs to MediaStore, sharing and playing them when done, and "Share" / "Open" from other apps
- "Licenses" in the menu shows the bundled software and license texts (`THIRD_PARTY_NOTICES.txt`)
- Adaptive icon (with themed icon support), dynamic color

### Distribution

- Android 10 (API 29) or later, `arm64-v8a` / `x86_64`
- Per-ABI APKs and a universal APK, shrunk with R8
- 16 KB page size support (NDK r30)
- Licensed under GPLv3. No nonfree libraries such as libfdk-aac

### Known limitations

- No job queue, history or saved templates yet
- Long encodes may be stopped by the Android 15+ foreground service limit (6 hours per 24 hours)
- 32-bit devices (`armeabi-v7a` / `x86`) are not supported

[0.2.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.2.0
[0.1.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.1.0
