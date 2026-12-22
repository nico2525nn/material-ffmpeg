# material-ffmpeg architecture plan (v0 / 2026-12)

> Goal: run **FFmpeg-CLI-compatible** processing **as efficiently as possible on Android**, from a simple, easy-to-use **Material 3 Expressive** GUI.

---

## 0. Research summary

| Topic | Status (2026-12) | Impact on the design |
|---|---|---|
| FFmpegKit (arthenica) | Retired in 2025-04; binaries are no longer distributed. The successor `ffmpeg-kit-next` releases source only | **Do not depend on it** |
| Community forks | `dev.ffmpegkit-maintained:ffmpeg` 8.1.7 (FFmpeg n8.1.2). The free build is LGPL with **no H.264/H.265 encoding**; GPL/HW builds are paid | Does not meet "full compatibility" → **build our own** |
| FFmpeg itself | Latest stable is **9.1 (2026-11-20)**; 9.0 came out in 2026-08 | Pin the 9.1 series and follow point releases |
| MediaCodec | `h264/hevc/vp8/vp9/mpeg4/av1_mediacodec` encoders and decoders exist. The official docs say **the NDK path may not work on Android 15+ outside a JVM (an exec'd binary)** | **Run in-app through JNI** so a JVM is present |
| `content://` I/O | Since FFmpeg 7.0, libavformat has an Android content resolver protocol (`av_jni_set_android_app_ctx`). It also needs a JVM | SAF URIs can be passed to FFmpeg **directly, without copying** |
| Exec'ing a binary | Since Android 10, W^X forces the binary to live in nativeLibraryDir as `lib*.so`. Many problems: fd passing, no JVM, not managed as a process | Not used |
| 16 KB page size | On Play, updates with native code that does not support 16 KB pages **cannot be released after 2027-02-01**. NDK r28+ aligns to 16 KB by default | Build every library with NDK r28+, verify in CI |
| FGS | `mediaProcessing` type (Android 15+). Limited to **6 hours in total per 24 hours**; the app crashes unless it stops in `onTimeout()` | Timeout handling is mandatory |
| M3 Expressive | **Stable in Compose Material3 1.5.0** (2026-12-02). FloatingToolbar / SplitButton / ButtonGroup / wavy progress / MotionScheme and more are stable | Can be built without experimental APIs |

---

## 1. Overall structure

```
┌──────────────────────────── :app process (UI) ─────────────────────────────┐
│ Compose + MaterialExpressiveTheme: builder / command / licenses screens    │
│        │ MainViewModel (StateFlow)                                         │
│  ┌─────▼───────────────────────────────────────────────────────────────┐   │
│  │ MaterialFfmpegApp (composition root, outlives Activity recreation)  │   │
│  │  ├ JobRunner      user jobs, one at a time; MediaStore output       │   │
│  │  ├ EngineQueries  ffprobe, -encoders, -h encoder= (UI waits on them)│   │
│  │  ├ HwSelfTest     background HW checks; pauses for the two above    │   │
│  │  └ HwEncoderCatalog  MediaCodec claims + self-test results          │   │
│  │ core/preset: CommandBuilder (settings → argv), FfmpegHelp, MediaInfo│   │
│  └──────────────────────────┬──────────────────────────────────────────┘   │
│                    EngineClient (one tool at a time)                       │
└─────────────────────────────┼──────────────────────────────────────────────┘
                              │ AIDL (Binder) + pipes (stdout / stderr / -progress)
┌─────────────────────────────▼─── :engine process (android:process) ────────┐
│ EngineService  (FGS mediaProcessing / dataSync, PARTIAL_WAKE_LOCK)         │
│   one job per process, then the process exits (fftools keeps global state)│
│   └ JNI bridge (libmffengine.so)                                          │
│        ├ JNI_OnLoad: av_jni_set_java_vm + av_jni_set_android_app_ctx      │
│        ├ ffmpeg_main / ffprobe_main  ← fftools as functions               │
│        ├ stdout / stderr → pipes → log lines                              │
│        └ av_log callback → error-level lines → onFinished(errors)         │
│   FFmpeg 9.1 + 44 external libraries, all static in libmffengine.so       │
└────────────────────────────────────────────────────────────────────────────┘
```

(This was the initial plan. As built, the libraries are linked statically into a single `libmffengine.so`, and Room / DataStore / presets are not used; see sections 4 and 5.)

### Key decisions and why

1. **Build FFmpeg ourselves (Docker + NDK r28 or later)**
   - We control the version, codec set, optimization flags and 16 KB alignment.
   - The build recipes for external libraries draw on the old ffmpeg-kit scripts (open source).

2. **In-app JNI execution in a dedicated process** (no exec)
   - With a JVM present, MediaCodec runs stably through Java and `content://` can be read and written directly.
   - fftools keeps global state, so there is **one job per process**. Since the process is separate, a native crash or `exit()` does not take down the UI. Failures are detected through Binder death notifications (`linkToDeath`).
   - A forced cancel just kills the process, so it always stops.

3. **Commands are always handled as argv (`List<String>`)**, never passed through a shell.
   - Both GUI-built and hand-written commands end up as the same argv. This is the basis of "full compatibility".

---

## 2. Measures for "maximum efficiency"

| Layer | Measure |
|---|---|
| I/O | Read SAF / MediaStore URIs **directly through the `content://` protocol, without temporary copies**. Open outputs with `"rw"` so seeks (e.g. mp4 `+faststart`) work. Fall back to the cache only for providers that cannot seek (cloud, etc.) |
| Choosing the processing path | First check **whether stream copy (`-c copy`) is enough** (trim, remux, audio extraction, ...). Re-encode only when needed |
| HW encoding | Use `*_mediacodec` when hardware is preferred. If the encoder cannot open or fails on resolution alignment, **fall back to a software encoder**, and remember the per-device result for next time |
| SW codecs | dav1d for AV1 decoding and SVT-AV1 for AV1 encoding (both have aarch64 NEON optimizations), x264/x265 for H.264/H.265 (asm enabled) |
| Build | ABIs are `arm64-v8a` (for distribution) and `x86_64` (for emulators) only. clang `-O2` + FFmpeg's standard aarch64 asm; consider LTO for external libraries. Per-ABI APKs keep the download size down |
| Threads | The FFmpeg 7.0+ CLI is multithreaded, so jobs run **in a serial queue by default** (running in parallel tends to backfire due to thermal throttling). Up to 2 in parallel as an advanced setting (`:engine0` / `:engine1`) |
| Power and heat | Hold PARTIAL_WAKE_LOCK while running. Watch `PowerManager.getThermalHeadroom()` and warn or suggest pausing when hot |
| Progress | Receive structured key=value output with `-progress pipe:N -nostats` (no log parsing). Get the duration from ffprobe first to show % and ETA |

### 2.1 Speed-up roadmap (all of it)

| # | Measure | Phase |
|---|---|---|
| 1 | Automatic stream copy detection (remux, audio extraction, cutting at keyframes) | 3 |
| 2 | Smart cut (re-encode only the GOPs around the cut points and copy the rest) | 3 |
| 3 | Zero-copy HW decode → HW encode path, `operating_rate`, NDK async mode (verified) | 3 |
| 4 | Fast GPU filter path (Surface → GLES/Vulkan → encoder Surface). Whether to use Media3 Transformer or our own is decided by measurement | 4 |
| 5 | Split-and-parallel encoding (split at keyframes → several engine processes → join with `-c copy`) | 4 |
| 6 | Mobile-friendly default presets for SW encoders (x264 veryfast, SVT-AV1 preset 8–10, ...) | 3 |
| 7 | ADPF (Performance Hint API) and placing heavy threads on big cores | 4 |
| 8 | Build optimizations (LTO, NEON/dotprod assembly in external libraries) | 0–1 (partly done) |
| 9 | Cut wasted work (`-map`, `-ss` before the input, keyframe-only decoding for thumbnails) | 3 |
| 10 | Engine prewarming (hides the ~1 s startup) | 2 (done) |
| 11 | Adjusting load from the thermal headroom | 4 |

---

## 3. Ensuring full compatibility

- **Command mode**: any ffmpeg / ffprobe arguments run as they are. The input is written as the `{in}` placeholder and outputs as `{out.ext}`, replaced with the chosen URI and temporary files. A tokenizer that handles quoting correctly is written in-house and unit-tested.
- **Making the command visible**: the command generated from the GUI settings is always shown and can be edited. "Edit and run" moves it to the command screen.
- **Runtime capability detection**: the GUI choices come from the build itself (`-encoders`, `-h encoder=`), cached until the app is updated (nothing is hard-coded).
- **Library set (full GPL build)**:
  44 external libraries. x264, x265, SVT-AV1, libaom, VVenC, Kvazaar, Xvid, dav1d, libvpx, libtheora, OpenJPEG, libwebp, libopus, libvorbis, lame, Speex, opencore-amr, vo-amrwbenc, liblc3, zimg, soxr, libass + freetype + harfbuzz + fribidi + fontconfig (subtitle burn-in, drawtext), libaribcaption (ARIB subtitles), libxml2 (DASH), OpenSSL 3 (`--enable-version3`), libsrt, libbluray, libgme, vid.stab, rubberband, libvmaf, lcms2, libmysofa, chromaprint, qrencode / quirc, snappy. The list and versions are in `ffmpeg-build/versions.sh` and `THIRD_PARTY_NOTICES.txt`.
  **libfdk-aac is nonfree and cannot be redistributed, so it is not included** (FFmpeg's built-in aac encoder is used; it improved in 9.1).
- **Fonts**: a fonts.conf is generated at startup so fontconfig sees `/system/fonts` and the in-app `files/fonts` (fonts added by the user). Japanese falls back to Noto Sans CJK automatically (verified on a device).
- **content:// caveats** (verified on a device):
  - URIs have no extension, so the output format must always be given with `-f` (the command builder adds it).
  - FFmpeg opens outputs in `"w"` mode, but some Android providers do not truncate existing files with `"w"`. Never overwrite; always create a new document and write to it.
  - When writing to MediaStore, create the entry with `IS_PENDING=1` and set it to 0 when done.
- **Compatibility tests**: run representative commands (remux, trim, encoding to each codec, filter_complex, subtitle burn-in, HLS output, ...) as golden tests in CI on the x86_64 emulator and real devices.

---

## 4. UI design (Material 3 Expressive)

**Principle: a single vertically scrolling screen: input → output settings → generated command → run.** No settings screen, history or navigation bar.
Rather than a beginner-style "just pick a task" UI, this is **a command builder for advanced users that assembles ffmpeg commands with a GUI**. Anything the GUI cannot express can be done by editing the generated command and running it (fully CLI-compatible).

### 4.1 Screens

| Screen / state | Contents | M3E components |
|---|---|---|
| No input | Only a "Choose input" button. Input can also arrive through share (`ACTION_SEND`) and open (`ACTION_VIEW`) from other apps | Medium `Button` (shape morphs on press, `ButtonDefaults.shapes()`) |
| Input | File name, size, duration and each stream (resolution, fps, codec, bit depth, audio channels) read with ffprobe | `LoadingIndicator` (while reading) |
| Output | Container (MP4 / MKV / WebM / MOV / M4A / MP3 / Opus / FLAC / WAV), extra options (arbitrary arguments added right before the output) | Dropdown rows |
| Video | Copy / codec (H.264 / HEVC / AV1 / VP9) / other encoders / none. Picking a codec offers HW and SW encoders, preset, rate control (CRF / CQ / VBR / CBR), quality or bitrate, resolution, fps, 10-bit and encoder-specific options | Same, `Switch` |
| Audio | Copy / AAC, Opus, MP3, FLAC, ... / other encoders / none. Bitrate, channels, sample rate, encoder-specific options | Same |
| Range | Start (`-ss`) and end (`-to`) | Text fields |
| Command | The `ffmpeg …` command generated from the settings (with `{in}` / `{out.ext}`), shown as is. "Copy" and "Edit and run" | — |
| Run bar (bottom) | Reasons the command cannot run (if any) and "Run". While running: progress, speed, time left, the encoder in use (HW / SW) and cancel | `LinearWavyProgressIndicator` |
| Done / failed | Done: size change and elapsed time, "Share" and "Open". Failed: the end of the log, and "Retry with SW encoder" after a HW encoder failure | Cards |
| Command screen | Opened from the icon at the top right. Runs any `ffmpeg` / `ffprobe` command and shows the full log. `{in}` = the chosen input, `{out.ext}` = an output (saved to `Download/MaterialFFmpeg` on success) | — |
| Licenses | Opened from the overflow menu (︙) at the top right. Shows the bundled software and license texts (`THIRD_PARTY_NOTICES.txt`) | — |

- `MaterialExpressiveTheme` + dynamic color (Android 12+) + `MotionScheme.expressive()`
- Outputs go to MediaStore (`Movies/MaterialFFmpeg`, `Music/MaterialFFmpeg`), created with `IS_PENDING=1`, published on success and deleted on failure or cancel
- Jobs are run one at a time by the `JobRunner` held by the `Application`, so they survive screen recreation. `EngineQueries` (ffprobe and the encoder help) and `HwSelfTest` share the same `EngineClient`; anything the user waits for pauses the self-test. While the UI is visible, the engine process is started ahead of time (`EngineClient.prewarm`, hides the ~1 s startup)
- minSdk is 29 (Android 10), so MediaStore `RELATIVE_PATH` and `MediaCodecInfo.isHardwareAccelerated` can be relied on
- **Languages**: every user-visible string is a string resource. English is the default (`values/strings.xml`) and Japanese is in `values-ja`; the engine's notification has its own resources in `core/engine`. Pure Kotlin modules do not return UI text: `CommandBuilder` reports problems as a typed `Problem`, and `CommandLine.ParseException` carries the unterminated quote, so the app formats them in the current language

### 4.2 Choosing any encoder and the AVOption form

GUI choices are not hard-coded; **they come from asking the ffmpeg in the build** (`FfmpegHelp` in `core/preset`).

- "Other encoders…": pick any encoder from the `ffmpeg -encoders` list (115 video / 82 audio / 11 subtitle, searchable). It becomes `-c:v name`, and only common settings such as resolution, fps and bitrate are set in the GUI
- Encoder-specific options: the AVOptions from `ffmpeg -h encoder=name` (type, default, range, named constants) are read, and only the options you pick are set through a form. Constants become choices, booleans a switch, numbers an input with the range. Only what you set goes into the command as `-name value`
- Both results are saved in `files/ffhelp/` until the app is updated (`lastUpdateTime`), so later visits do not start the engine

### 4.3 HW encoder capability catalog and self-test

What MediaCodec HW encoders claim and what actually works differ from device to device, so **both the claims and measurements** are used (`HwEncoderCatalog` in `app`).

1. **Capability catalog**: from `MediaCodecList`, collect the H.264 / HEVC / AV1 / VP9 encoders implemented in hardware (`isHardwareAccelerated` and `!isSoftwareOnly`, excluding aliases and `c2.android.*` / `OMX.google.*`), and read their rate controls (VBR / CBR / CQ), HEVC Main10, supported sizes and maximum bitrate. Software implementations give empty output or hang from FFmpeg, so they are excluded up front
2. **Self-test** (`HwSelfTest`): when the app comes to the foreground, each untested combination (implementation × rate control, plus 10-bit for HEVC) is checked by actually encoding one second of 720p `testsrc2` (`-codec_name` pins the implementation; 10 s without a response counts as a failure, and a failure is recorded only after a second attempt also fails). While testing, the video section shows "Testing HW encoders…". Probing a file, loading encoder help or starting a job kills the test in flight (not recorded), and the remaining tests resume afterwards. The reason for each failure is written to logcat (`MffHwTest`)
3. Results are saved in `SharedPreferences` and discarded when `Build.FINGERPRINT` (drivers) or the app install (the bundled FFmpeg and its MediaCodec wrapper) changes, then tested again
4. The UI offers only combinations that **work at the input resolution and have not failed the self-test**. Example: HEVC on the Xperia 5 III claims CQ but fails from FFmpeg, so CQ disappears from the rate control choices. Before testing, claims alone are used, and tested combinations are preferred
5. If a HW encoder still fails or hangs at run time (no progress for 15 s), the job is stopped and "Retry with SW encoder" is offered (no automatic switch, so the user always knows what ran)

The instrumentation test `HwDiagnosticsTest` (headless) checks the self-test and the encoder list on a real device.

## 5. Modules

```
material-ffmpeg/
├─ app/                    # Compose UI, MainViewModel, JobRunner, EngineQueries, HwSelfTest, HwEncoderCatalog, MediaStore output
├─ core/
│  ├─ preset/              # Output settings → argv (CommandBuilder), ffprobe JSON, parsing -encoders / -h (pure Kotlin, JVM tests)
│  ├─ command/             # Command string tokenizer and its inverse (pure Kotlin, JVM tests)
│  └─ engine/              # EngineService (:engine), AIDL, the Kotlin side of JNI, progress and stall detection
├─ native/
│  ├─ bridge/              # CMake: fftools (ffmpeg / ffprobe) as functions + JNI → libmffengine.so
│  └─ prebuilt/<abi>/      # Prebuilt static libraries of FFmpeg and the external libraries (not committed)
├─ ffmpeg-build/           # Dockerfile + scripts (NDK r30, lgpl / gpl flavors)
├─ scripts/                # Development scripts, THIRD_PARTY_NOTICES generator
└─ docs/
```

- Tech stack: Kotlin 2.5, Compose BOM (Material3 1.5), kotlinx.serialization (JSON tree API), Coroutines/Flow. The app is small, so **manual DI** (simplicity first). Navigation / Room / DataStore are not used for now (there are only three screens to switch, and the only things stored are the self-test results and the help cache).
- SDK: `minSdk 29`, `targetSdk` / `compileSdk` 37.1 (following the latest).

---

## 6. Engine details

```kotlin
// AIDL (core/engine/src/main/aidl)
interface IEngine {
    void execute(int tool, in String[] args, boolean withProgress, long stallTimeoutMs, IJobCallback cb);
    void cancel(boolean graceful);                  // graceful: SIGINT, then kill after 5 s
    String ffmpegVersion();
}
oneway interface IJobCallback {
    void onLog(int stream, String line);            // stdout / stderr, line by line
    void onProgress(long frame, double fps, long outTimeUs, long totalSize, double speed, boolean end);
    void onStalled(long idleMs);                    // no progress for stallTimeoutMs
    void onFinished(int returnCode, boolean emptyOutput, String errors);
}
```

- **Why a run failed** comes from FFmpeg's log levels, not from guessing at text: the bridge installs an `av_log` callback that keeps the first 4 and the last 4 lines at `AV_LOG_ERROR` or worse (whatever `-loglevel` says; the cause comes first, followed by its consequences) and returns them in `onFinished(errors)`, together with failures of the engine itself (stdio redirection, an exception from the JNI call, a pipe read error). Engine failures use the exit code `ENGINE_FAILURE`, which ffmpeg never returns
- **One `EngineRun` per run** holds all of its state under one lock and is the handle to cancel it, so a cancel cannot get lost or hit another run. Before the tool was handed over, it is not started at all (`EngineEvent.CancelledBeforeStart`). Cancelling the collection of the events kills the process, because nobody would receive the result
- **The next run waits for the previous process to die**, longer than a graceful cancel can take; a run that never started its tool leaves the process alive and is not waited for

- **URI permissions**: URI permissions obtained in the UI process can be used in the `:engine` process of the same app through `grantUriPermission`. Same UID, so generally no problem.
- **Cancel**: (1) set fftools' `received_sigterm` from JNI so the output is finalized properly (no broken files) → (2) `Process.killProcess` if it has not finished within 5 s.
- **FGS timeout**: `onTimeout()` runs (1), puts the job into an "interrupted" state and notifies the user.
- **Minimal fftools patches**: rename `main` to `ffmpeg_main`, disable signal and stdin handling, send logs to a callback. Remaining `exit()` / `abort()` calls are absorbed by process isolation.

---

## 7. Licensing and distribution

- **A full GPL build is a prerequisite for full compatibility** (x264 / x265, ...) → the app is published as **GPLv3 open source** (`--enable-version3` to combine with Apache-2.0 code such as OpenSSL 3 and opencore-amr).
- `--enable-nonfree` is not used (no libfdk-aac).
- The list of bundled software (name, version, license, homepage) with copyright notices and license texts is `THIRD_PARTY_NOTICES.txt` in the repository root. `scripts/gen-third-party-notices.py` generates it from the sources extracted by the build and fails when versions do not match `ffmpeg-build/versions.sh`. It is copied into the app assets at build time and shown under "Licenses" in the menu.
- Release APKs are per ABI (`arm64-v8a` / `x86_64`) plus universal, shrunk with R8, and signed with settings from `keystore.properties` or environment variables (unsigned without them).
- Verified that no build environment paths remain in the binaries (FFmpeg uses `/work` inside the container, rewritten with `-ffile-prefix-map`).
- H.264 / HEVC patents may be a risk in some regions (hardly an issue for personal distribution or OSS, but noted just in case).

---

## 8. Roadmap

| Phase | Contents | Done when |
|---|---|---|
| 0 | `ffmpeg-build/`: build FFmpeg 9.1 (minimal LGPL) for arm64 / x86_64 with Docker + NDK. A script to verify 16 KB alignment | The `.so` is produced and llvm-objdump shows 16 KB alignment |
| 1 | `native/bridge` + `core/engine`: run `ffmpeg -version` and a `content://` remux in the `:engine` process. Progress pipe and cancel | An mp4→mkv remux works on the emulator and can be cancelled |
| 2 | UI skeleton: theme, home, command editor, job screen | Any command can be run from the GUI |
| 3 | `core/preset`: main presets, ffprobe info, stream copy detection, MediaCodec and automatic fallback | 6+ presets work on a real device |
| 4 | Full GPL build, fonts and subtitles, share intents, queue, history and templates | Golden tests pass |
| 5 | Adaptive UI, benchmarks (SW vs HW, temperature), licenses screen, release | Quality ready for Play / F-Droid |

**As of v0.2.0**: phases 0–3, from phase 4 the full GPL build, fonts and subtitles and share intents, and from phase 5 the licenses screen and release builds. v0.2.0 added English as the default UI language (Japanese kept). The queue, history, templates, adaptive UI and golden tests have not been started.

## 8.5 Measurements: hardware encoding (2026-12-12, Xperia 5 III / SOG05, Snapdragon 888, Android 13)

FFmpeg 9.1 running in-app (`:engine` process, JNI). The source is 1080p30 H.264.

| Path | fps | Speed |
|---|---|---|
| testsrc2 generation only (CPU, for reference) | 162 | 5.4x |
| HW encoding only (h264_mediacodec, default options) | 52 | 1.7x |
| Same with `-pix_fmt nv12 -ndk_codec 1 -ndk_async 1` | 81 | 2.7x |
| Same plus `-operating_rate 1000` | 88–90 | 2.9–3.0x |
| SW decode → hevc_mediacodec (yuv420p) | 88 | 2.9x |
| HW decode (buffers) → hevc_mediacodec | 75 | 2.5x |
| **HW decode → HW encode (zero copy, `-hwaccel mediacodec -hwaccel_output_format mediacodec`), operating_rate 240–1000, 60 s source** | **92–94** | **3.1x** |
| `-c copy` (remux) | — | 196x |

Findings:
- The encoder actually used was `c2.qti.avc.encoder` (Qualcomm's hardware implementation). The software implementation (`c2.android.*`) was never picked.
- When running in-app with a JVM, the NDK path (`-ndk_codec 1`) also works fine on Android 13 and is fast combined with async mode.
- **Without `operating_rate`, the encoder runs at power-saving clocks (close to real time).** Always set it. Values that are too large (32767) fail with EINVAL, so keep it within the device's limits (240 is enough).
- **SW decode + `-pix_fmt nv12` + a mediacodec encoder fails** (ENOSYS when the filter graph is reinitialized). With SW decoding, pass yuv420p as is.
- Starting the engine process and loading the 22 MB .so takes about 1 s → starting the engine process when the UI opens (prewarming) feels much better.
- Confirmed that cancelling with `SIGINT` closes a partial mp4 properly.
- The same zero-copy conversion failed once with EINVAL (-22) right after a reinstall, and did not reproduce in 6 runs afterwards → for the HW path, "retry once on failure, then fall back to SW".
- Running repeatedly, the same conversion sometimes slowed from 4.8 s to about 8 s. The device thermal status was 0 (no throttling, CPU about 50 °C); the cause is unknown. Long-job performance needs separate measurement.

### SW / HW encoder speed (same device, 1080p30 10 s, screen off, run through instrumentation)

| Encoder | fps | Output size |
|---|---|---|
| Decode only (h264 SW) | 173 | — |
| x264 veryfast crf23 | 41–46 | 5.9 MB |
| x264 medium crf23 | 32 | 6.7 MB |
| x265 ultrafast crf26 | 53 | 5.1 MB |
| x265 fast crf26 | 22 | 7.0 MB |
| x265 fast 10bit | 16 | 7.0 MB |
| SVT-AV1 preset 10 crf35 | 57 | 6.4 MB |
| SVT-AV1 preset 8 crf35 | 27 | 6.9 MB |
| VP9 realtime cpu-used 8 | 26 | 3.9 MB (4 Mbps requested) |
| **HW HEVC (SW decode → hevc_mediacodec)** | **127** | 7.3 MB |

- x264 has NEON + DotProd enabled and uses 10 threads. Decoding is not the bottleneck.
- **Qualcomm HW encoders write invalid tags, `color_space=ycgco` / `color_transfer=log316`, unless color info is given.** Using such a file as input makes pixel format conversion (nv12, 10-bit, ...) fail with ENOSYS in swscale. This was also the cause of the "SW decode + nv12 fails" finding above.
  → Always set `-colorspace/-color_primaries/-color_trc/-color_range` for HW encoding (carry over the input values, bt709/tv if unknown). Inputs with invalid tags are detected with ffprobe and fixed with `setparams`.
- In this run with the screen off (instrumentation), HW HEVC reached 127 fps (94 fps in the earlier screen-on zero-copy run). Conditions make a big difference, so whether zero copy or the buffer path becomes the default will be decided by comparing on long sources.

### Findings on the emulator (Android 17, x86_64)

- MediaCodec has only software implementations (`c2.android.*`), and from FFmpeg **H.264 ends with exit code 0 and 0 packets** while **HEVC hangs**.
  → The HW path picks `isHardwareAccelerated` encoders from `MediaCodecList` and never uses `c2.android.*` / `OMX.google.*` (falls back to a SW encoder from the start if none is found).
- Safety nets added to the engine:
  - **Stall detection** (`EngineEvent.Stalled`): reported when frame / out_time / total_size do not change for a while (30 s by default). The caller decides whether to cancel (progress can legitimately stop, e.g. on network input). The app stops HW jobs that stall and offers a retry on SW.
  - **Empty output detection** (`Finished.emptyOutput`): treated as a failure when "Output file is empty" appears, even with exit code 0.
- Initializing the Binder thread pool, which FFmpeg's `main` does, aborted in-app on Android 17 → patched to skip it inside a JVM (`ffmpeg-build/patches/ffmpeg/0001-*`).

**Defaults for HW encoding**: zero copy when the input can be HW-decoded, otherwise SW decode → HW encode (yuv420p). Both use `-operating_rate 240`. On failure, offer a SW encoder (x264/x265/SVT-AV1).

## 8.6 Test plan (local devices)

| Device / environment | Role |
|---|---|
| Xperia 5 III (always connected) | Daily development, Qualcomm HW encoding, performance and heat |
| x86_64 emulator (latest OS) | UI, FGS (mediaProcessing / 6-hour limit), fallback behavior, both UI languages |
| 16 KB page emulator | Whether the native libraries work on 16 KB pages |
| Pixel 8a (at milestones only) | Tensor HW encoding, latest OS on a real device. Development builds coexist through the `.dev` suffix |

`scripts/devrun.sh "<command>"` runs any command on the connected device and shows the result (debug builds only).

## 9. Main risks

- **Device differences in MediaCodec encoders** (resolution alignment, bitrate modes, color spaces): handled by the self-test, per-device result caching and the SW retry.
- **APK size** (about 62 MB for arm64-v8a and 87 MB for x86_64; the `.so` is stored uncompressed for 16 KB alignment): distributed as per-ABI APKs. Unused muxers / filters are not disabled (compatibility first).
- **Keeping up with FFmpeg updates**: keep the fftools patches small and manage them as patch files.
- **The 6 hours / 24 hours FGS limit**: make long encodes interruptible and resumable (encoding in segments and joining them at the end is a future option).
