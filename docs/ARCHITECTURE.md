# Architecture

How the app works today, and what was measured. Ideas and plans are not listed here.

## 1. Overview

```
┌───────────────────────────── UI process ───────────────────────────────────┐
│ Compose + MaterialExpressiveTheme: builder / command / licenses screens    │
│        │ MainViewModel (StateFlow, SavedStateHandle)                       │
│  ┌─────▼───────────────────────────────────────────────────────────────┐   │
│  │ MaterialFfmpegApp (composition root, outlives Activity recreation)  │   │
│  │  ├ JobQueue          user jobs, one at a time                       │   │
│  │  │  ├ JobRun         one job; MediaStore output                     │   │
│  │  │  └ JobForegroundService  keeps this process alive during jobs    │   │
│  │  ├ EngineQueries     ffprobe, -encoders, -h encoder= (UI waits)     │   │
│  │  ├ HwSelfTest        background HW checks; pauses for jobs          │   │
│  │  └ HwEncoderCatalog  MediaCodec claims + self-test results          │   │
│  │ core/preset: CommandBuilder, Compatibility, FfmpegHelp, MediaInfo   │   │
│  │ core/command: CommandLine, CommandTemplate                          │   │
│  └──────────────────────────┬──────────────────────────────────────────┘   │
│   EngineClient, two of them: jobs and queries (each one tool at a time)    │
└─────────────────────────────┼──────────────────────────────────────────────┘
                              │ AIDL (Binder)
┌─────────────────────────────▼────── :engine and :query processes ──────────┐
│ EngineService / QueryService (bound; one job, then the process exits)      │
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
3. **It runs in its own process, one job per process.** fftools keeps global state and calls `exit()`. A crash does not take the UI down, and killing the process always ends a job. ffprobe and the encoder lists have a second process like it (`:query`), so the next file can be opened while a job runs.
4. **Commands are argument lists**, never passed through a shell. What the GUI builds and what is typed end up in the same place.

### Modules

```
app/                    UI, view model, jobs, HW catalog and self-test, MediaStore output
core/preset/            settings → arguments, what goes together, ffprobe JSON, -encoders / -h (pure Kotlin)
core/command/           splitting and joining command lines, placeholders (pure Kotlin)
core/engine/            EngineClient, EngineService (:engine, :query), AIDL, progress and stall detection
native/bridge/          JNI bridge; links everything into libmffengine.so
native/prebuilt/<abi>/  static libraries made by ffmpeg-build (not committed)
ffmpeg-build/           Docker image and build scripts for FFmpeg and its libraries
scripts/                THIRD_PARTY_NOTICES generator, devrun.sh
```

Objects are wired by hand in `MaterialFfmpegApp`. `minSdk` is 29, so `RELATIVE_PATH` and `isHardwareAccelerated` can be relied on.

## 2. Jobs

- `JobQueue` holds the waiting jobs, the running one and the results, in memory only. It works through the queue inside one `JobForegroundService` (`mediaProcessing` on Android 15+, `dataSync` below) with a wake lock. The service is in the **UI process**, because that process creates, publishes and deletes the outputs. The engine is bound by it and shares its priority. The service lasts for the whole queue because Android does not let an app start one from the background. It is taken when a job is added or the app is opened, not when the job begins.
- The settings exist without a file. `MainViewModel` keeps them for the next one, made for an assumed 1080p video, and `CommandBuilder.adapt` turns them into those of the file: a copy the container cannot hold, a HW encoder without this size and an estimated bitrate are replaced. Changes made with a video open are taken over one by one (`CommandBuilder.keep`), so what `adapt` replaced comes back with the next file. The range and the extra options are not. Of several files, each is adapted on its own.
- Several files chosen together get one set of settings, made for the first of them. The others are probed when their turn comes; a height or fps that is not below their own is dropped, the bitrate is capped at that of the source, and a job that cannot run says why.
- The permission to read a chosen or shared file ends with the activity that received it. A job may start after that, so `ReadGrants` grants the permission to the app itself and revokes it when the job is removed from the list, or at the next start if the app died.
- When the UI process dies anyway (crash, force stop), the engine exits as well. At the next start, `JobQueue` deletes what was left behind and says so. Waiting jobs are lost.
- Android 15+ allows 6 hours a day in the background. When that is used up, FFmpeg is stopped with SIGINT and gets 10 minutes to finish the file, which is then saved. Android may freeze the app before that. Waiting jobs go on when the app is opened again.
- **Builder screen**: the output is a MediaStore entry (`Movies/MaterialFFmpeg`, `Music/MaterialFFmpeg`) with `IS_PENDING=1`, which FFmpeg writes through `content://`. It is published on success and deleted otherwise.
- **Command screen**: `{in}` is the URI of the chosen file, `{out.ext}` a file in the cache. The command is split into arguments before they are filled in. On success everything written there goes to `Download/MaterialFFmpeg`; sets of files (HLS, DASH) get a folder of their own and keep their names. When the command contains a local address, `ACCESS_LOCAL_NETWORK` is asked for before it runs (Android 17+).
- **HW encoder hangs**: a job is ended when nothing advances for 15 s in the middle of an encode, 60 s before its first frame, or 120 s near its end. The second pass of `+faststart`, which rewrites the whole file without any progress, does not count. A retry with the SW encoder is offered, never done silently. Only a HW decoder is replaced automatically. With a SW encoder, which can take minutes for its first frames, the decoder is blamed only when the engine kept less than half a CPU core busy for 60 s (120 s near the end). An input that gives no data for that long, such as a file still being downloaded, looks the same and restarts the job with the SW decoder, which is not timed out.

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
    void onStalled(long idleMs, float load);
    void onFinished(int returnCode, boolean emptyOutput, String errors);
}
```

- **One `EngineRun` per run** holds all of its state under one lock and is the handle to cancel it, so a cancel cannot get lost or hit another run. A run that was not handed over yet is not started at all (`CancelledBeforeStart`). Cancelling the collection of the events kills the process, because nobody would receive the result.
- **Cancel** sends SIGINT, so FFmpeg finalizes the output, and kills the process after a grace period (5 s). The next run waits until the previous process is gone.
- **The callbacks are not oneway.** Oneway calls are dropped when the receiver falls behind, which could lose log lines or even the result. Blocking slows the tool down instead.
- **Why a run failed** comes from FFmpeg's log levels: the bridge installs an `av_log` callback that keeps the first 4 and the last 4 lines at `AV_LOG_ERROR` or worse, whatever `-loglevel` says. The cause comes first, followed by its consequences. Failures of the engine itself are added, and use the exit code `ENGINE_FAILURE`.
- **Progress** comes from `-progress pipe:N -nostats`. N is a socket: FFmpeg leaves its copy open when it exits early, and only a socket can be shut down for all copies. `Stalled` is reported when frame, time and size stop changing, with the CPU load, which tells slow work from a hang. `emptyOutput` marks runs that end with exit code 0 although nothing was encoded.
- While the app is visible the engine process is started ahead of time, which hides about 1 s.
- `NativeEnvironment` writes a `fonts.conf` for `/system/fonts` (Japanese falls back to Noto Sans CJK) and a PEM with the system's CA certificates for OpenSSL.

## 4. Building commands

- `Compatibility` is the only place that knows what each container holds and what each encoder accepts (copying, encoding, track counts, channels, bitrates, sample rates, subtitles). `CommandBuilder`, the defaults and the UI ask it.
- `CompatibilityTest` puts every combination offered for a set of awkward inputs (odd sizes, 5.1(side), 8 kHz mono, picture subtitles, timecode tracks, untagged HDR, ...) through the ffmpeg of the build machine. `JobQueueTest` runs all SW and HW encoders on a device.
- What cannot run is reported as a typed `Problem`, and tracks and covers that get lost as a `Note`. The app turns both into text.
- Subtitles are kept where the container can hold them; text formats are converted.
- The choices for "Other encoders…" and the option forms come from `ffmpeg -encoders` and `ffmpeg -h encoder=name`, cached until the app is updated.
- **Color**: FFmpeg 9 takes the color tags from the frame and ignores `-color_primaries` / `-color_trc`, so they are set with `setparams`. HW encoders get all of them, because Qualcomm's write `ycgco` / `log316` when one is missing, and swscale fails with ENOSYS on files like that.
- **HDR** is tone-mapped for 8-bit output and kept for 10-bit. `tonemap_lut` (patch 0006) does it with a 3D table, after scaling when the output is smaller. It computes the same as `zscale` + `tonemap=hable`, with the exact HLG system gamma of BT.2100 instead of the per-channel approximation zscale uses by default. Against that approximation, saturated HLG colors move by up to 12 (Y), 14 (Cb) and 20 (Cr) of 255. Against the exact chain, the PSNR over all luma values and most hues is at least 49 dB for HLG and 45 dB for PQ in each plane (`FeatureTest`). Sources in other color spaces still take the general filters.
- **10-bit from HW encoders needs `DIRECT`** (section 5). From memory, FFmpeg feeds MediaCodec encoders `yuv420p` or `nv12`. It accepts `p010le` and `-profile:v main10`, but converts the frames first; the result is 8-bit video labeled Main 10.

## 5. HW encoders

1. `HwEncoderCatalog` lists the H.264 / HEVC / AV1 / VP9 encoders that `MediaCodecList` reports as hardware, with their rate controls, sizes and maximum bitrate. Software implementations (`c2.android.*`, `OMX.google.*`) give empty output or hang with FFmpeg and are left out.
2. `HwSelfTest` encodes one second with each implementation and rate control while the app is visible, then checks which ones take frames straight from a decoder. A failure counts only when it happens twice in a row. Probing, loading help or starting a job kills the test in flight, which is repeated later.
3. Results are kept until the OS or the app is updated. The reason of a failure is in logcat (`MffHwTest`).
4. The UI offers what works at the output size and has not failed. For H.264 and HEVC the size is rounded up to 16 first, as FFmpeg does: MediaTek's encoders list only multiples of 16, and 1080 is none.

Always set: `-codec_name`, to pin the implementation. `-operating_rate 240` is only for Qualcomm, whose encoders otherwise run at power-saving clocks. On MediaTek it works as a limit and more than halves the speed. Other vendors are untested and go without.

### From the file to the encoder

`CommandBuilder.Decoding` picks one of four ways:

| | When | How |
|---|---|---|
| `DIRECT` | HW encoder; size and pixels stay as they are, and the fps are not raised; limited range, MP4 / MOV, no options of the user; 8-bit, or 10-bit HEVC to 10-bit HEVC | The HW decoder draws into the input surface of the encoder. Needs patches 0003 to 0005 and 0007 |
| `GPU` | HW encoder; smaller size, HDR or 10-bit to 8-bit SDR, full range, or a size `DIRECT` cannot take; MP4 / MOV, no options of the user | The HW decoder draws into an image reader, and OpenGL ES from there into the input surface of the encoder. Needs patch 0008 as well |
| `HARDWARE` | Other jobs with a HW encoder; SW encoders from 2560x1440 | HW decoder, frames copied through memory |
| `SOFTWARE` | Everything else: no HW decoder for the profile and size, 10-bit, interlaced, 4:2:2, "Other encoders…" | FFmpeg's decoders |

- **10-bit through `DIRECT`** keeps all 10 bits: on the Snapdragon the PSNR against the source is 47 to 48 dB, and the lowest two bits are in use. Color tags, mastering display metadata and MaxCLL of HDR10 arrive as well; MaxFALL comes out wrong (400 became 2304). The self-test compares the picture, because a codec may count every frame and still convert the colors: the Snapdragon draws VP9 Profile 2 as BT.709 (30 dB), so only HEVC is used.
- **Other 10-bit video is decoded in software.** Into memory, the decoder of the Snapdragon gives 8-bit frames, even for Main 10. Asked for P010, which it does not list, it returns data in another layout. The Helio has no 10-bit decoder.
- In memory, the frames get the color tags of the file back. Decoders report their own idea of them.
- `HwDecoderCatalog` chooses like FFmpeg does, because FFmpeg cannot be told which decoder to use.
- `DIRECT` is only used after the self-test has passed 30 of 30 frames through it, and only between Codec2 components. OMX renders frames later, so the end of the stream could overtake the last one.
- MKV and WebM need the codec headers before the first frame, and the encoder has none before it has drawn one. They go through memory.
- `DIRECT` needs a size the encoder lists, or 1080p, which the self-test covers.
- With `DIRECT` the rotation stays a tag of the file instead of being applied to the pixels.
- When a job with a HW decoder fails or hangs, it runs again with the SW one.
- Lowering the fps works on a surface, as the `fps` filter only drops frames. Where it repeats one to fill a gap, the encoder leaves the copy out, because a buffer can be drawn only once.

### The GPU

`scale_mediacodec` (patch 0008) works out the size, the color matrices and the peak brightness. The drawing happens in the encoder, which alone knows the frames left after filtering and their timestamps.

- The shader reads Y'CbCr as it is (`GL_EXT_YUV_target`) and converts it itself, because the conversions of the drivers vary. Tone mapping uses the formulas of `tonemap_lut`.
- **The encoder turns the RGB of the GPU into Y'CbCr, and Qualcomm's always does it with the matrix of BT.601.** Neither the color standard of the format, the dataspace of the surface nor `vendor.qti-ext-enc-colorspace-conversion` changes that. Tagged as BT.709, pure red would have a Y of 80 instead of 62. So for such encoders the output is real BT.601 (`out=smpte170m`), and tagged so. The encoder of the Helio follows the format.
- The self-test finds out which kind an encoder is: it compares the picture with the one of FFmpeg's CPU filters. Right colors give 50 dB or more, the wrong matrix 32.
- Scaling averages every source pixel covered (bilinear taps, as many as the ratio). Against swscale's `area`, real video at 20 Mbps gets 44 to 46 dB on both devices.

## 6. Measurements

### v0.2.2 to v0.4.0 (2026-12-25 and 26)

fps, 8 Mbps HEVC from the HW encoder unless noted. Both devices run Android 13. The screen of the Xperia was off: it then parks its four fast cores, and apps cannot change that.

| Job | Xperia 5 III (Snapdragon 888) | ZTAB020 (Helio G99) |
|---|---|---|
| 1080p H.264 → HEVC, MP4 | 45 → **204** | 32 → **78** |
| Same, MKV | 45 → 83 | 32 → 72 |
| 4K HEVC → HEVC, MP4 | 8.6 → **77** | no 4K encoder |
| 1080p HLG → 10-bit HEVC, MP4, 20 Mbps (v0.4.0) | **123** | no 10-bit encoder |
| 4K HEVC → 1080p | 8.0 → 17.5 | 21.5 → 43 |
| Same on the GPU (v0.4.0) | **109** (22 through memory) | 48 (35 through memory) |
| 1080p H.264 → 720p on the GPU (v0.4.0) | **191** (62 through memory) | 123 (125 through memory) |
| 1080p HLG → SDR | 6.9 → 15 | 12 → **40** |
| Same on the GPU (v0.4.0) | **113** | no 10-bit decoder |
| 1080p HLG → SDR, x264 veryfast | 4.0 → 5.3 | 9.5 → 17 |
| 4K HEVC → 1080p, x264 veryfast | 3.8 → 5.8 | 11.5 → 17 |
| 1080p H.264 → x264 veryfast | 7.0, unchanged | 22, unchanged |
| `ffmpeg -version`, start to end | 2.5 s → 0.6 s | 2.4 s → 0.35 s |

- The numbers of v0.2.2 on the tablet come from running its commands directly. The app itself did not offer HW encoding at 1080p there (see above).
- SW encoders already keep every core busy. They only gain where decoding or tone mapping was in the way.
- The encoders of the tablet are at their limit with 78 fps. Passing frames directly still halves the CPU load.
- Through memory, the Xperia encodes at most about 110 fps. With its fast cores running, SW decoding has reached 127 (below), so these jobs can be slower than before while the screen is on. They do not slow down when it goes off.
- `-hwaccel_output_format mediacodec` alone does not avoid the copy: without `create_window=1` there is no surface, and FFmpeg silently uses memory. An earlier version of this page called that "zero copy".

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
| Xperia 5 III (Android 13) | Qualcomm HW codecs, performance |
| ZTAB020 tablet (Helio G99, Android 13) | MediaTek HW codecs, performance |
| x86_64 emulator (Android 17) | UI, foreground service limits, both languages |

`scripts/devrun.sh "<command>"` runs a command on the connected device, without the UI.
