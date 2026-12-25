# Changelog

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/).

## [0.4.0] - 2026-12-26

### Added

- **Job queue.** Open and set up the next file while a job runs, and add it to the queue. Waiting jobs can be removed, results stay until dismissed
- Several files at once, from the file picker or "Share": all get the same settings, adapted to each, and become one job each. A height, fps or bitrate above that of a file is lowered to its own. In the command screen, a command with `{in}` runs once per file
- **10-bit HW encoding** of 10-bit HEVC (including HLG and HDR10) to 10-bit HEVC, on devices whose encoder passes a test. MP4 and MOV only, without scaling or extra options. A Snapdragon 888 does 1080p at 123 fps with the screen off. HDR10 metadata is kept, except that MaxFALL comes out wrong there
- **Settings before the file.** The settings are on the start screen, stay from one file to the next, and are adapted to each: a copy the container cannot hold becomes an encode, a HW encoder that cannot do the size a SW encoder, and an estimated bitrate follows the size. The range and the extra options are for one file only
- **Hardware support** at the top right: what this device decodes and encodes in hardware. A lightning bolt marks the codecs it can encode. The settings show the planned way of the video, and each job the one FFmpeg really uses, such as `h264 HW → GPU → hevc HW`
- The notification shows the file, its progress and the number of waiting jobs

### Changed

- A new file is encoded to H.264 unless set otherwise. It used to be copied
- The screen is redone after the Material 3 Expressive guidelines: codecs, encoders and rate controls are chosen with one tap, quality with a slider, and Run stays in reach. On wide screens the settings are beside the file and the jobs
- **Scaling and HDR to SDR on the GPU** with HW encoders into MP4 and MOV. From 4K to 1080p HEVC: 22 → 109 fps on a Snapdragon 888 with the screen off, 35 → 48 fps on a Helio G99. From 1080p to 720p: 62 → 191 fps on the Snapdragon; the Helio was at its limit of about 120 already. 1080p HLG to SDR: 15 → 113 fps on the Snapdragon
- Lowering the fps no longer makes HW encoding copy the frames through memory
- ffprobe and the encoder lists have an engine process of their own and no longer wait for a job

## [0.3.0] - 2026-12-25

### Changed

- **Faster HW encoding.** Decoding uses the hardware as well, and for MP4 and MOV without scaling, frames go straight to the encoder. From 1080p H.264 to HEVC: 45 → 204 fps on a Snapdragon 888 with the screen off, 32 → 78 fps on a Helio G99 (32 with the command of 0.2.2; the app did not offer it there, see below). From 4K to 4K HEVC: 8.6 → 77 fps on the Snapdragon
- HDR to SDR with a HW encoder is 2 to 3 times as fast (1080p to HEVC: 6.9 → 15 fps on the Snapdragon, 12 → 40 fps on the Helio). HLG looks different from before: it now follows BT.2100 exactly, which shows most in saturated colors
- SW encoders get HW decoding from 2560x1440 up. If a HW decoder fails, the job runs again with the software one
- MKV, WebM, scaling and fps changes also decode in hardware now, but copy the frames through memory. With the screen on, a Snapdragon 888 may do these slower than 0.2.2; with the screen off they are about twice as fast
- Rotated video keeps its rotation tag when frames go straight to the encoder, instead of being turned

### Fixed

- On MediaTek, HW encoding was not offered for sizes that are not multiples of 16, which includes 1080p
- HW encoding on MediaTek ran at less than half the possible speed
- Command screen: H.264 in AVI and raw streams decoded with `-hwaccel mediacodec` lost nearly every frame, and MP4 files cut without encoding showed hidden frames or lost visible ones
- Commands that end at once (`-version`, a wrong option) took 2 seconds longer than needed

## [0.2.2] - 2026-12-23

### Fixed

- **Typing a time such as 1:30 set a different one** (63 seconds), without any sign of it
- Jobs could be lost in the background: Android was free to close the app while FFmpeg went on, and nobody saved the output. The whole job is protected now, and what an interrupted one leaves behind is cleaned up
- After the app was swiped away and opened again, a running job was not shown and could not be cancelled
- HW jobs were ended just before they were done when finishing a large MP4 took longer than 15 seconds
- "10-bit" with HW encoders gave 8-bit video labeled as 10-bit. FFmpeg cannot pass 10-bit frames to them, so the switch is gone; the SW encoders (x265, SVT-AV1, VP9) do 10-bit
- Choices that always failed:
  - copying to MKV with picture subtitles or a timecode track
  - videos with an odd width or height
  - several audio tracks to MP3, FLAC or WAV
  - SVT-AV1 with CBR
  - some audio bitrates, channels and sample rates, and 5.1 audio to Opus
  - encoders marked experimental
  - copying to MKV what it cannot hold (BMP, WebP, RealVideo and others)
- Copying most PCM formats to MOV and WAV was refused although it works
- Subtitles were dropped without a word. They are kept where the container can hold them. The app says when subtitles, tracks or covers are left out
- iPhone videos with a spatial audio track failed with the default settings
- Command screen: input names with spaces or quotes broke `{out.ext}`, and only the playlist of HLS and DASH outputs was saved
- Android 17: commands could not reach the local network (cameras, NAS, streams at home). The app asks for the permission when a command uses such an address
- HDR and wide-gamut colors: wrong tags with HW encoders, and failures when the source was only partly tagged
- Times were written with the digits of the device language, which FFmpeg does not understand
- "Retry with SW encoder" lost the settings and showed up for full storage as well
- The app waited forever when the engine could not start or a file did not answer
- An input that was closed while being read came back
- The keyboard covered the fields at the bottom

### Changed

- The download is less than half as large (30 MB instead of 65 MB for arm64). Installed, the app takes about 25 MB more
- When Android's limit of 6 hours a day in the background ends a job, the app tries to save the part finished until then
- The app restores the input, the settings and the command after Android closed it
- The permission for the progress notification is asked for when a job starts
- Screen readers read the names of fields and switches
- Only files can be opened from other apps, not links
- The licenses include the code of other projects inside the libraries

## [0.2.1] - 2026-12-22

### Fixed

- HW encodes failed now and then with "Invalid argument", or lost the last frame without any error. FFmpeg dropped the data when MediaCodec returned the last frame and the end-of-stream flag in one buffer
- Cancel did nothing while a job was still preparing; the encode ran to the end
- A failed job shows FFmpeg's error messages, starting with the cause. Before, it showed whichever log line looked like an error
- Failures that were ignored are now reported: an unfinished output that cannot be deleted, an encoder list that cannot be loaded (it can be retried), and no app to open the output
- An unfinished output stayed in the media library when the engine failed to start or saving to Downloads failed
- A single failed attempt hid a HW encoder mode until the next update. The self-test now needs two failures in a row

### Changed

- Opening a file or starting a job pauses the HW encoder self-test instead of waiting for it
- The self-test also runs again after an app update, not only after an OS update
- FFmpeg and its libraries are built for API 29, the app's minimum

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

[0.4.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.4.0
[0.3.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.3.0
[0.2.2]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.2.2
[0.2.1]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.2.1
[0.2.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.2.0
[0.1.0]: https://github.com/nico2525nn/material-ffmpeg/releases/tag/v0.1.0
