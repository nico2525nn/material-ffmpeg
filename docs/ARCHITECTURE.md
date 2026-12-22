# Architecture

How the app works today, and what was measured. Ideas and plans are not listed here.

## 1. Overview

```
┌───────────────────────────── UI process ───────────────────────────────────┐
│ Compose + MaterialExpressiveTheme: builder / command / licenses screens    │
│        │ MainViewModel (StateFlow, SavedStateHandle)                       │
│  ┌─────▼───────────────────────────────────────────────────────────────┐   │
│  │ MaterialFfmpegApp (composition root, outlives Activity recreation)  │   │
│  │  ├ JobRunner         user jobs, one at a time; MediaStore output    │   │
│  │  │  └ JobForegroundService  keeps this process alive during a job   │   │
│  │  ├ EngineQueries     ffprobe, -encoders, -h encoder= (UI waits)     │   │
│  │  ├ HwSelfTest        background HW checks; pauses for the two above │   │
│  │  └ HwEncoderCatalog  MediaCodec claims + self-test results          │   │
│  │ core/preset: CommandBuilder, Compatibility, FfmpegHelp, MediaInfo   │   │
│  │ core/command: CommandLine, CommandTemplate                          │   │
│  └──────────────────────────┬──────────────────────────────────────────┘   │
│                  EngineClient (one tool at a time, one EngineRun each)     │
└─────────────────────────────┼──────────────────────────────────────────────┘
                              │ AIDL (Binder)
┌─────────────────────────────▼────── :engine process ───────────────────────┐
│ EngineService (bound; one job, then the process exits)                     │
│   └ JNI bridge in libmffengine.so                                          │
│        ├ JNI_OnLoad: av_jni_set_java_vm + av_jni_set_android_app_ctx       │
│        ├ ffmpeg_main / ffprobe_main  ← fftools as functions                │
│        ├ stdout / stderr / -progress → pipes → onLog / onProgress          │
│        └ av_log callback → error-level lines → onFinished(errors)          │
│   FFmpeg 9.1 + 44 external libraries, all static in libmffengine.so        │
└────────────────────────────────────────────────────────────────────────────┘
```

### Decisions

1. **FFmpeg is built from source** (Docker + NDK r30): versions, codecs, patches and 16 KB page alignment are under our control. See `ffmpeg-build/README.md`.
2. **FFmpeg runs through JNI, not as an executable.** MediaCodec and the `content://` protocol of libavformat need a JVM.
3. **It runs in its own process, one job per process.** fftools keeps global state and calls `exit()`. A crash does not take the UI down, and killing the process always ends a job.
4. **Commands are argument lists**, never passed through a shell. What the GUI builds and what is typed end up in the same place.

### Modules

```
app/                    UI, view model, jobs, HW catalog and self-test, MediaStore output
core/preset/            settings → arguments, what goes together, ffprobe JSON, -encoders / -h (pure Kotlin)
core/command/           splitting and joining command lines, placeholders (pure Kotlin)
core/engine/            EngineClient, EngineService (:engine), AIDL, progress and stall detection
native/bridge/          JNI bridge; links everything into libmffengine.so
native/prebuilt/<abi>/  static libraries made by ffmpeg-build (not committed)
ffmpeg-build/           Docker image and build scripts for FFmpeg and its libraries
scripts/                THIRD_PARTY_NOTICES generator, devrun.sh
```

Objects are wired by hand in `MaterialFfmpegApp`. `minSdk` is 29, so `RELATIVE_PATH` and `isHardwareAccelerated` can be relied on.

## 2. Jobs

- A job runs from preparing to saving the output inside `JobForegroundService` (`mediaProcessing` on Android 15+, `dataSync` below) with a wake lock. The service is in the **UI process**, because that process creates, publishes and deletes the outputs. The engine is bound by it and shares its priority.
- When the UI process dies anyway (crash, force stop), the engine exits as well. At the next start, `JobRunner` deletes what was left behind and says that the job was interrupted.
- Android 15+ allows 6 hours a day in the background. When that is used up, FFmpeg is stopped with SIGINT and gets 10 minutes to finish the file, which is then saved. Android may freeze the app before that.
- **Builder screen**: the output is a MediaStore entry (`Movies/MaterialFFmpeg`, `Music/MaterialFFmpeg`) with `IS_PENDING=1`, which FFmpeg writes through `content://`. It is published on success and deleted otherwise.
- **Command screen**: `{in}` is the URI of the chosen file, `{out.ext}` a file in the cache. The command is split into arguments before they are filled in. On success everything written there goes to `Download/MaterialFFmpeg`; sets of files (HLS, DASH) get a folder of their own and keep their names. When the command contains a local address, `ACCESS_LOCAL_NETWORK` is asked for before it runs (Android 17+).
- **HW encoder hangs**: a job is ended when nothing advances for 15 s in the middle of an encode, 60 s before its first frame, or 120 s near its end. The second pass of `+faststart`, which rewrites the whole file without any progress, does not count. A retry with the SW encoder is offered, never done silently.

### `content://`

- URIs have no extension, so the output format is always given with `-f`.
- FFmpeg opens outputs with mode `w`, and some providers do not truncate existing files then. Outputs are always new entries.

## 3. Engine

```kotlin
interface IEngine {
    void execute(int tool, in String[] args, boolean withProgress, long stallTimeoutMs, IJobCallback callback);
    void cancel(long graceMs);
}
interface IJobCallback {
    void onLog(int stream, in String[] lines);
    void onProgress(long frame, double fps, long outTimeUs, long totalSize, double speed, boolean end);
    void onStalled(long idleMs);
    void onFinished(int returnCode, boolean emptyOutput, String errors);
}
```

- **One `EngineRun` per run** holds all of its state under one lock and is the handle to cancel it, so a cancel cannot get lost or hit another run. A run that was not handed over yet is not started at all (`CancelledBeforeStart`). Cancelling the collection of the events kills the process, because nobody would receive the result.
- **Cancel** sends SIGINT, so FFmpeg finalizes the output, and kills the process after a grace period (5 s). The next run waits until the previous process is gone.
- **The callbacks are not oneway.** Oneway calls are dropped when the receiver falls behind, which could lose log lines or even the result. Blocking slows the tool down instead.
- **Why a run failed** comes from FFmpeg's log levels: the bridge installs an `av_log` callback that keeps the first 4 and the last 4 lines at `AV_LOG_ERROR` or worse, whatever `-loglevel` says. The cause comes first, followed by its consequences. Failures of the engine itself are added, and use the exit code `ENGINE_FAILURE`.
- **Progress** comes from `-progress pipe:N -nostats`. `Stalled` is reported when frame, time and size stop changing. `emptyOutput` marks runs that end with exit code 0 although nothing was encoded.
- While the app is visible the engine process is started ahead of time, which hides about 1 s.
- `NativeEnvironment` writes a `fonts.conf` for `/system/fonts` (Japanese falls back to Noto Sans CJK) and a PEM with the system's CA certificates for OpenSSL.

## 4. Building commands

- `Compatibility` is the only place that knows what each container holds and what each encoder accepts (copying, encoding, track counts, channels, bitrates, sample rates, subtitles). `CommandBuilder`, the defaults and the UI ask it.
- `CompatibilityTest` puts every combination offered for a set of awkward inputs (odd sizes, 5.1(side), 8 kHz mono, picture subtitles, timecode tracks, untagged HDR, ...) through the ffmpeg of the build machine. `JobRunnerTest` runs all SW and HW encoders on a device.
- What cannot run is reported as a typed `Problem`, and tracks and covers that get lost as a `Note`. The app turns both into text.
- Subtitles are kept where the container can hold them; text formats are converted.
- The choices for "Other encoders…" and the option forms come from `ffmpeg -encoders` and `ffmpeg -h encoder=name`, cached until the app is updated.
- **Color**: FFmpeg 9 takes the color tags from the frame and ignores `-color_primaries` / `-color_trc`, so they are set with `setparams`. HW encoders get all of them, because Qualcomm's write `ycgco` / `log316` when one is missing, and swscale fails with ENOSYS on files like that.
- **HDR** is tone-mapped for 8-bit output and kept for 10-bit.
- **10-bit is SW only.** FFmpeg feeds MediaCodec encoders `yuv420p` or `nv12`. It accepts `p010le` and `-profile:v main10`, but converts the frames first; the result is 8-bit video labeled Main 10.

## 5. HW encoders

1. `HwEncoderCatalog` lists the H.264 / HEVC / AV1 / VP9 encoders that `MediaCodecList` reports as hardware, with their rate controls, sizes and maximum bitrate. Software implementations (`c2.android.*`, `OMX.google.*`) give empty output or hang with FFmpeg and are left out.
2. `HwSelfTest` encodes one second with each implementation and rate control while the app is visible. A failure counts only when it happens twice in a row. Probing, loading help or starting a job kills the test in flight, which is repeated later.
3. Results are kept until the OS or the app is updated. The reason of a failure is in logcat (`MffHwTest`).
4. The UI offers what works at the output size and has not failed.

Always set: `-codec_name` (to pin the implementation) and `-operating_rate 240` (see below).

## 6. Measurements

### HW encoding (2026-12-12, Xperia 5 III, Snapdragon 888, Android 13, 1080p30 H.264 source)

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

- **Without `operating_rate` the encoder runs at power-saving clocks**, close to real time. 32767 fails with EINVAL; 240 is enough.
- The app decodes in software and passes `yuv420p`, which reached 127 fps with HEVC (next table).

### Encoders (same device, 1080p30, 10 s, screen off)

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

### Emulator (Android 17, x86_64)

- MediaCodec has software implementations only. From FFmpeg, H.264 ended with exit code 0 and no packets, and HEVC hung.
- FFmpeg's `main` resizes the Binder thread pool, which aborts inside an app on Android 17 (patch 0001).

### MediaCodec end of stream

- `c2.qti.avc.encoder` sometimes returns the last frame and the end-of-stream flag in one buffer. Unpatched FFmpeg drops that frame: out of 802 runs of a 1 s encode, one failed to start and one was a frame short (patch 0002).

## 7. Licensing and distribution

- The app is GPLv3. FFmpeg is configured with `--enable-gpl --enable-version3`, never with `--enable-nonfree`; libfdk-aac is not included.
- `THIRD_PARTY_NOTICES.txt` lists the bundled software and its license texts, including code of other projects inside the libraries. `scripts/gen-third-party-notices.py` generates it from the sources of the build and fails when the versions do not match. It is shown under "Licenses" in the app.
- Releases have an APK per ABI and a universal one, shrunk with R8 and signed. The native library is compressed in the APK: that halves the download, and takes about 25 MB more once installed.
- The build runs under `/work` in a container and rewrites paths with `-ffile-prefix-map`, so no paths of the build machine are in the binaries.

## 8. Test devices

| Device | Used for |
|---|---|
| Xperia 5 III (Android 13) | Qualcomm HW encoding, performance |
| x86_64 emulator (Android 17) | UI, foreground service limits, both languages |

`scripts/devrun.sh "<command>"` runs a command on the connected device, without the UI.
