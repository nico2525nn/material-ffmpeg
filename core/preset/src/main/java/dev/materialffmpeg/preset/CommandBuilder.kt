package dev.materialffmpeg.preset

import java.util.Locale
import kotlin.math.roundToLong

/**
 * Converts [OutputSettings] into ffmpeg arguments.
 * Everything added automatically (codec_name / operating_rate for HW encoders, color tag fixes, ...) shows up
 * in the arguments, so the generated command tells exactly what will happen.
 */
class CommandBuilder(private val hw: HardwareEncoders, private val decoders: HardwareDecoders = HardwareDecoders { null }) {

    data class Result(
        val args: List<String>,
        val output: OutputSpec,
        /** Reasons the command cannot run (empty = runnable) */
        val problems: List<Problem>,
        /** What is lost although the command runs */
        val notes: List<Note>,
        val decoding: Decoding = Decoding.SOFTWARE,
    )

    /** How the video gets from the file to the encoder */
    enum class Decoding(val inputArgs: List<String>) {
        SOFTWARE(emptyList()),

        /** HW decoder, frames in memory. The rate gets it to run at full speed */
        HARDWARE(listOf("-hwaccel", "mediacodec", "-operating_rate:v", "240")),

        /**
         * HW decoder drawing into the input surface of the HW encoder. The fastest way, but no filter can touch the pixels.
         * That includes turning them, so the rotation stays a tag of the file. The encoder needs `-ndk_codec 1` as well.
         */
        DIRECT(listOf("-init_hw_device", "mediacodec=mc,create_window=1") + HARDWARE.inputArgs + SURFACE),

        /** The same with the GPU in between (patch 0008), which scales, tone maps and converts colors */
        GPU(listOf("-init_hw_device", "mediacodec=mc,gl=1") + HARDWARE.inputArgs + SURFACE);

        /** The frames never get into memory */
        val onSurface get() = this == DIRECT || this == GPU
    }

    /** Whether the device has hardware for the usual video of this codec, or with [tenBit], for Main 10 */
    fun hasDecoder(codec: VideoCodec, tenBit: Boolean = false): Boolean {
        val profile = when (codec) { VideoCodec.H264 -> "High"; VideoCodec.VP9 -> "Profile 0"; else -> "Main" }
        return decoders.find(VideoStream(codec.ffName, if (tenBit) "Main 10" else profile, 1920, 1080, 30.0, if (tenBit) "yuv420p10le" else "yuv420p",
            0, null, null, null, null, 0)) != null
    }

    fun hardwareEncoder(codec: VideoCodec): HwEncoder? = hw.find(codec, 1920, 1080, null) ?: hw.find(codec, 1280, 720, null)

    /** The settings of a new user */
    fun initial(): OutputSettings {
        val encoder = if (hardwareEncoder(VideoCodec.H264) != null) VideoEncoder.H264_MEDIACODEC else VideoEncoder.LIBX264
        return OutputSettings(Container.MP4, defaultEncode(encoder, ANY_VIDEO), AudioSettings.Copy)
    }

    /** [s], made before a file is known, with a SW encoder in place of a HW encoder this device does not have */
    fun usable(s: OutputSettings): OutputSettings {
        val e = s.video as? VideoSettings.Encode ?: return s
        return if (e.encoder.hardware && hardwareEncoder(e.encoder.codec) == null) s.copy(video = switchEncoder(e, software(e.encoder.codec), ANY_VIDEO)) else s
    }

    /**
     * [s], made before the file was known, changed where the file or the device needs something else
     * @param forSong the container was chosen for a file without video
     */
    fun adapt(s: OutputSettings, info: MediaInfo, forSong: Boolean = false): OutputSettings {
        val v = info.video
        val tracks = info.audio.filter { Compatibility.canDecodeAudio(it.codec) }
        // A video container says nothing about what to do with a song
        if (v == null && !s.container.audioOnly && !forSong) return songSettings(tracks).copy(startUs = s.startUs, endUs = s.endUs, extraArgs = s.extraArgs)
        val c = s.container
        // Neither does leaving out the audio of videos
        val wanted = if (v == null && s.audio == AudioSettings.Disabled) AudioSettings.Copy else s.audio
        val audio = if (wanted == AudioSettings.Copy && !tracks.all { Compatibility.canCopyAudio(it, c) }) {
            val encoder = audioEncoderFor(c)
            AudioSettings.Encode(encoder, encoder.defaultKbps)
        } else wanted
        if (v == null) return s.copy(video = VideoSettings.Disabled, audio = audio)
        val video = when (val video = s.video) {
            VideoSettings.Copy -> if (c.audioOnly || Compatibility.canCopyVideo(v.codec, c)) video
                else defaultEncode(encoderFor(if (c == Container.WEBM) VideoCodec.VP9 else VideoCodec.H264, v, null), v)
            is VideoSettings.Encode -> {
                val fitted = fit(s, info).video as VideoSettings.Encode
                adapt(if (hasDefaultBitrate(video, ANY_VIDEO)) fitted.copy(bitrateKbps = defaultEncode(video.encoder, v, fitted.height).bitrateKbps) else fitted, v)
            }
            else -> fit(s, info).video
        }
        return s.copy(video = video, audio = audio)
    }

    private fun adapt(e: VideoSettings.Encode, v: VideoStream): VideoSettings.Encode {
        if (!e.encoder.hardware) return e
        val (w, h) = outputSize(v, e.height)
        val found = hw.find(e.encoder.codec, w, h, null) ?: return switchEncoder(e, software(e.encoder.codec), v)
        return e.copy(
            mode = if (hw.find(e.encoder.codec, w, h, e.mode) != null) e.mode else e.encoder.rateModes.firstOrNull { it in found.modes } ?: e.mode,
            tenBit = e.tenBit && v.isTenBit && found.directTenBit,
        )
    }

    /** The HW encoder where there is one for this size */
    fun encoderFor(codec: VideoCodec, v: VideoStream, height: Int?): VideoEncoder {
        val (w, h) = outputSize(v, height)
        return VideoEncoder.forCodec(codec).firstOrNull { it.hardware && hw.find(codec, w, h, null) != null } ?: software(codec)
    }

    /** @param hardwareDecoding false to decode in software whatever the device offers */
    fun build(
        s: OutputSettings, info: MediaInfo, input: String, output: String, extraArgs: List<String> = emptyList(), hardwareDecoding: Boolean = true,
    ): Result {
        val problems = mutableListOf<Problem>()
        val notes = mutableListOf<Note>()
        val c = s.container
        val v = info.video
        val tracks = tracks(info, c)
        val video = if (c.audioOnly || v == null) VideoSettings.Disabled else s.video
        val audio = if (tracks.isEmpty()) AudioSettings.Disabled else s.audio
        if (video == VideoSettings.Disabled && audio == AudioSettings.Disabled) problems += Problem.NoStreams

        val decoding = if (hardwareDecoding && video is VideoSettings.Encode) decoding(video, v!!, c, extraArgs) else Decoding.SOFTWARE
        val args = mutableListOf("-y")
        args += decoding.inputArgs
        s.startUs?.let { args += listOf("-ss", time(it)) }
        s.endUs?.let { args += listOf("-to", time(it)) }
        args += listOf("-i", input)

        // Mapping. V is video without cover pictures; a plain copy into MKV keeps every video track
        val copyAll = c == Container.MKV && video == VideoSettings.Copy && audio !is AudioSettings.Encode && audio !is AudioSettings.Custom
        if (video != VideoSettings.Disabled) args += listOf("-map", if (copyAll) "0:V" else "0:V:0")
        if (audio != AudioSettings.Disabled) {
            args += if (tracks.size == info.audio.size) listOf("-map", "0:a") else tracks.flatMap { listOf("-map", "0:${it.index}") }
        }
        if (s.audio != AudioSettings.Disabled) {
            val dropped = info.audio - tracks.toSet()
            if (dropped.isNotEmpty()) notes += Note.AudioDropped(dropped.map { it.codec.ifEmpty { "?" } }.distinct(), undecodable = dropped.any { !Compatibility.canDecodeAudio(it.codec) })
        }
        if (video != VideoSettings.Disabled) {
            args += subtitles(info, c, notes)
            if (info.videoCount > 1 && !copyAll) notes += Note.OtherVideoDropped
            if (c == Container.MKV) args += info.attachments.flatMap { listOf("-map", "0:$it") }
        }

        if (info.hasCover) notes += Note.CoverDropped

        when (video) {
            VideoSettings.Disabled -> args += "-vn"
            VideoSettings.Copy -> {
                if (!Compatibility.canCopyVideo(v!!.codec, c)) problems += Problem.CannotCopy(c, listOf(v.codec))
                args += listOf("-c:v", "copy")
                if (v.codec == "hevc" && c.isQuickTime) args += listOf("-tag:v", "hvc1")
            }
            is VideoSettings.Encode -> args += encodeVideo(video, v!!, c, decoding, problems)
            is VideoSettings.Custom -> args += customVideo(video, v!!, c)
        }

        when (audio) {
            AudioSettings.Disabled -> args += "-an"
            AudioSettings.Copy -> {
                val bad = tracks.filterNot { Compatibility.canCopyAudio(it, c) }
                if (bad.isNotEmpty()) problems += Problem.CannotCopy(c, bad.map { it.codec }.distinct())
                args += listOf("-c:a", "copy")
            }
            is AudioSettings.Encode -> {
                if (!Compatibility.canEncodeAudio(audio.encoder, c)) problems += Problem.NotAllowed(c, audio.encoder.label)
                args += encodeAudio(audio, tracks, c)
            }
            is AudioSettings.Custom -> {
                args += listOf("-c:a", audio.encoder)
                audio.bitrateKbps?.let { args += listOf("-b:a", "${it}k") }
                audio.channels?.let { args += listOf("-ac", it.toString()) }
                audio.sampleRate?.let { args += listOf("-ar", it.toString()) }
                if (audio.experimental) args += listOf("-strict:a", "experimental")
                args += options(audio.options)
            }
        }

        if ((s.startUs != null || s.endUs != null) && (video == VideoSettings.Copy || audio == AudioSettings.Copy)) {
            args += listOf("-avoid_negative_ts", "make_zero")
        }
        if (info.durationUs > 0 && (s.startUs ?: 0) >= info.durationUs) notes += Note.StartAfterFile
        if (s.endUs != null && s.endUs <= (s.startUs ?: 0)) problems += Problem.EndBeforeStart
        if (c.isQuickTime || c == Container.M4A) args += listOf("-movflags", "+faststart")
        args += extraArgs
        args += listOf("-f", c.muxer, output)
        return Result(args, OutputSpec(c.ext, c.mime, c.muxer, c.kind), problems, notes, decoding)
    }

    /** Keeps the subtitles the container can hold, converting text formats; the others are reported */
    private fun subtitles(info: MediaInfo, c: Container, notes: MutableList<Note>): List<String> {
        val kept = info.subtitles.mapNotNull { sub -> Compatibility.subtitleEncoder(sub.codec, c)?.let { sub to it } }
        val dropped = info.subtitles - kept.map { it.first }.toSet()
        if (dropped.isNotEmpty()) notes += Note.SubtitlesDropped(c, dropped.map { it.codec.ifEmpty { "?" } }.distinct())
        if (kept.isEmpty()) return emptyList()
        val map = if (dropped.isEmpty()) listOf("-map", "0:s") else kept.flatMap { listOf("-map", "0:${it.first.index}") }
        val encoders = kept.map { it.second }
        return map + if (encoders.distinct().size == 1) listOf("-c:s", encoders[0])
        else encoders.flatMapIndexed { i, e -> listOf("-c:s:$i", e) }
    }

    private fun encodeAudio(a: AudioSettings.Encode, tracks: List<AudioStream>, c: Container): List<String> {
        val out = mutableListOf("-c:a", a.encoder.ffName)
        if (!a.encoder.lossless) out += listOf("-b:a", "${a.bitrateKbps.coerceIn(audioBitrates(a, tracks, c))}k")
        when {
            a.channels != null -> out += listOf("-ac", minOf(a.channels, Compatibility.maxChannels(a.encoder)).toString())
            // libopus knows 5.1 but not 5.1(side), which is what AC-3 and DTS decode to
            a.encoder == AudioEncoder.OPUS && tracks.any { it.channels > 2 } ->
                out += listOf("-af", "aformat=channel_layouts=7.1|6.1|5.1|5.0|quad|3.0|stereo|mono")
        }
        resampleTo(a, tracks, c)?.let { out += listOf("-ar", it.toString()) }
        return out + options(a.options)
    }

    private fun decoding(e: VideoSettings.Encode, v: VideoStream, c: Container, extraArgs: List<String>): Decoding {
        // MediaCodec does not say which frames are interlaced
        if (v.interlaced) return Decoding.SOFTWARE
        val tenBit = v.isTenBit
        if (!tenBit && v.pixFmt != "yuv420p" && v.pixFmt != "yuvj420p") return Decoding.SOFTWARE
        val decoder = decoders.find(v) ?: return Decoding.SOFTWARE
        if (!e.encoder.hardware) {
            // Asked for frames in memory, it gives 10-bit video as 8-bit
            if (tenBit) return Decoding.SOFTWARE
            // Below this size decoding is a small part of the work, and FFmpeg's decoders cope better with damaged files
            return if (v.width.toLong() * v.height >= 2560 * 1440) Decoding.HARDWARE else Decoding.SOFTWARE
        }
        val (w, h) = outputSize(v, e.height)
        val encoder = hw.find(e.encoder.codec, w, h, e.mode)
        val onSurface = decoder.direct && encoder != null && !v.isRgb &&
            // Frames can be left out on the way, but not repeated
            (e.fps == null || e.fps < v.fps) &&
            // The other muxers want the codec headers before the first frame, which only encoding from memory provides
            c.isQuickTime &&
            // Anything the user adds may need frames in memory
            extraArgs.isEmpty() && e.options.isEmpty()
        val untouched = w == v.displayWidth && h == v.displayHeight && v.colorRange != "pc" &&
            // Encoders need whole blocks. 8 lines are fine: every camera records 1920x1080 this way
            v.width % 16 == 0 && v.height % 8 == 0
        return when {
            onSurface && untouched &&
                (if (e.tenBit) tenBit && encoder.directTenBit else encoder.direct && v.pixFmt == "yuv420p" && !v.isHdr) -> Decoding.DIRECT
            onSurface && !e.tenBit && encoder.gpu != null && w <= v.displayWidth && h <= v.displayHeight &&
                (if (v.isHdr) encoder.gpuHdr && canToneMapFast(v) else (!tenBit || encoder.gpuHdr) && hasKnownColors(v)) -> Decoding.GPU
            tenBit -> Decoding.SOFTWARE
            else -> Decoding.HARDWARE
        }
    }

    /** What the GPU can convert to SDR. The rest is rare (log, linear light, constant luminance) */
    private fun hasKnownColors(v: VideoStream): Boolean {
        val tags = colorTags(v)
        return tags.space in setOf("bt709", "smpte170m", "bt470bg", "bt2020nc") &&
            tags.primaries in setOf("bt709", "smpte170m", "bt470bg", "bt2020", "smpte432") &&
            tags.transfer in setOf("bt709", "smpte170m", "bt470bg", "bt2020-10", "iec61966-2-1")
    }

    private fun encodeVideo(e: VideoSettings.Encode, v: VideoStream, c: Container, decoding: Decoding, problems: MutableList<Problem>): List<String> {
        if (!Compatibility.canEncodeVideo(e.encoder.codec, c)) problems += Problem.NotAllowed(c, e.encoder.codec.label)
        val (w, h) = outputSize(v, e.height)
        val fps = e.fps ?: v.fps
        val hwEnc = if (e.encoder.hardware) hw.find(e.encoder.codec, w, h, e.mode) else null
        val tenBit = e.tenBit && (e.encoder.supports10Bit || e.encoder.supports10BitDirect)
        if (e.tenBit && !tenBit) problems += Problem.NoTenBit(e.encoder.ffName)
        // Given 10-bit frames in memory, FFmpeg converts them to 8-bit, whatever -profile:v says
        if (tenBit && e.encoder.hardware && decoding != Decoding.DIRECT) problems += Problem.TenBitNeedsDirect(e.encoder.ffName)
        val out = mutableListOf<String>()

        val toneMap = v.isHdr && !tenBit
        val tags = if (toneMap) ColorTags.BT709 else colorTags(v)
        val chain = buildList {
            if (decoding == Decoding.GPU) {
                add(colorTags(v).setparams + range(v))
                if (e.fps != null) add("fps=${trimNumber(e.fps)}")
                // The rotation stays a tag of the file, so this is the size before turning. The filter sets the new color tags
                val size = if (v.rotation % 180 != 0) "$h:$w" else "$w:$h"
                add("scale_mediacodec=$size" + if (hwEnc?.gpu == SurfaceColors.BT601) ":out=smpte170m" else "")
                return@buildList
            }
            if (decoding == Decoding.HARDWARE) add(sourceTags(v)) else if (v.hasBogusColorTags) add(tags.setparams)
            // Scaling to a smaller size first leaves fewer pixels to tone-map
            val shrink = v.displayHeight > h
            if (toneMap && !shrink) addAll(toneMap(v))
            addAll(resize(v, e.height))
            if (toneMap && shrink) addAll(toneMap(v))
            if (e.fps != null) add("fps=${trimNumber(e.fps)}")
            if (e.encoder.hardware && v.isRgb) add("scale=out_color_matrix=bt709")
            if (decoding != Decoding.DIRECT) add(if (tenBit) "format=yuv420p10le" else "format=yuv420p")
            // HW encoders need every tag (Qualcomm writes ycgco / log316 for missing ones), and since FFmpeg 9 the
            // encoder takes them from the frame, not from -color_primaries / -color_trc. SW encoders cope with none
            if (e.encoder.hardware) add(tags.setparams)
        }
        out += listOf("-vf", chain.joinToString(","))
        out += listOf("-c:v", e.encoder.ffName)

        if (e.encoder.hardware) {
            if (hwEnc == null) {
                problems += Problem.NoHardwareEncoder(e.encoder.codec, w, h, e.mode)
            } else {
                // Pin the implementation to avoid the software one (c2.android.*)
                out += listOf("-codec_name", hwEnc.name)
                if (decoding.onSurface) out += listOf("-ndk_codec", "1")
                if (tenBit) out += listOf("-profile:v", "main10")
            }
            val kbps = hwEnc?.maxBitrateKbps?.let { e.bitrateKbps.coerceAtMost(it) } ?: e.bitrateKbps
            when (e.mode) {
                RateMode.CQ -> out += listOf("-bitrate_mode", "cq", "-global_quality", e.quality.toString())
                RateMode.CBR -> out += listOf("-bitrate_mode", "cbr", "-b:v", "${kbps}k")
                else -> out += listOf("-bitrate_mode", "vbr", "-b:v", "${kbps}k")
            }
            hwEnc?.operatingRate?.let { out += listOf("-operating_rate", it.toString()) }
            out += listOf("-g", (fps * 2).roundToLong().coerceAtLeast(1).toString())
            // Converts full-range input (screen recordings, images) instead of only relabeling it
            out += listOf("-color_range", "tv")
        } else {
            e.preset?.let {
                out += when (e.encoder) {
                    VideoEncoder.LIBVPX_VP9 -> listOf("-deadline", if (it.toInt() >= 5) "realtime" else "good", "-cpu-used", it, "-row-mt", "1")
                    else -> listOf("-preset", it)
                }
            }
            when (e.mode) {
                RateMode.CRF, RateMode.CQ -> {
                    out += listOf("-crf", e.quality.toString())
                    if (e.encoder == VideoEncoder.LIBVPX_VP9) out += listOf("-b:v", "0")
                }
                RateMode.VBR -> out += listOf("-b:v", "${e.bitrateKbps}k")
                RateMode.CBR -> out += listOf(
                    "-b:v", "${e.bitrateKbps}k", "-maxrate", "${e.bitrateKbps}k", "-bufsize", "${e.bitrateKbps * 2}k",
                )
            }
        }
        if (e.encoder.codec == VideoCodec.HEVC && c.isQuickTime) out += listOf("-tag:v", "hvc1")
        out += options(e.options)
        return out
    }

    private fun customVideo(e: VideoSettings.Custom, v: VideoStream, c: Container): List<String> {
        val out = mutableListOf<String>()
        val chain = buildList {
            if (v.hasBogusColorTags) add(colorTags(v).setparams)
            if (e.height != null || Compatibility.needsEvenSize(e.encoder)) addAll(resize(v, e.height))
            if (e.fps != null) add("fps=${trimNumber(e.fps)}")
            e.pixFmt?.let { add("format=$it") }
        }
        if (chain.isNotEmpty()) out += listOf("-vf", chain.joinToString(","))
        out += listOf("-c:v", e.encoder)
        e.bitrateKbps?.let { out += listOf("-b:v", "${it}k") }
        e.quality?.let { out += listOf("-q:v", it.toString()) }
        if (e.experimental) out += listOf("-strict:v", "experimental")
        if (Compatibility.isHevcEncoder(e.encoder) && c.isQuickTime) out += listOf("-tag:v", "hvc1")
        out += options(e.options)
        return out
    }

    private fun options(o: Map<String, String>) = o.flatMap { (k, v) -> listOf("-$k", v) }

    /** Scales to [height], or cuts an odd row / column: 4:2:0 video has none */
    private fun resize(v: VideoStream, height: Int?): List<String> {
        val (w, h) = outputSize(v, height)
        return when {
            height != null && height != v.displayHeight -> listOf("scale=-2:$h:flags=bicubic")
            w != v.displayWidth || h != v.displayHeight -> listOf("crop=$w:$h:0:0")
            else -> emptyList()
        }
    }

    /** All tags are set first because zscale finds no conversion path when one is missing */
    private fun toneMap(v: VideoStream): List<String> {
        val tags = colorTags(v).let { if (v.isRgb) it.copy(space = "gbr") else it }
        // Our own filter (patch 0006) does the same in one step, several times as fast
        if (canToneMapFast(v)) return listOf(tags.setparams, "tonemap_lut")
        return listOf(
            tags.setparams, "zscale=t=linear:npl=100", "format=gbrpf32le", "zscale=p=bt709",
            "tonemap=hable:desat=0", "zscale=t=bt709:m=bt709:r=tv",
        )
    }

    private fun canToneMapFast(v: VideoStream) = !v.isRgb && colorTags(v).let { it.space == "bt2020nc" && it.primaries == "bt2020" }

    /** What the file says. The frames of a HW decoder carry what the codec makes of it, which can differ */
    private fun sourceTags(v: VideoStream): String {
        val tags = if (v.hasBogusColorTags) ColorTags.BT709
        else ColorTags(v.colorSpace ?: "unknown", v.colorPrimaries ?: "unknown", v.colorTransfer ?: "unknown")
        return tags.setparams + range(v)
    }

    private fun range(v: VideoStream) = ":range=" + if (v.colorRange == "pc" || v.pixFmt == "yuvj420p") "pc" else "tv"

    private data class ColorTags(val space: String, val primaries: String, val transfer: String) {
        val setparams get() = "setparams=colorspace=$space:color_primaries=$primaries:color_trc=$transfer"

        companion object {
            val BT709 = ColorTags("bt709", "bt709", "bt709")
            val BT601 = ColorTags("smpte170m", "smpte170m", "smpte170m")
            val BT2020 = ColorTags("bt2020nc", "bt2020", "bt709")
        }
    }

    /** The tags of the source, with the missing ones filled in the way players guess them */
    private fun colorTags(v: VideoStream): ColorTags {
        if (v.hasBogusColorTags) return ColorTags.BT709
        val guess = when {
            v.isHdr -> ColorTags.BT2020
            v.isRgb -> ColorTags.BT709
            v.displayHeight in 1..576 -> ColorTags.BT601
            else -> ColorTags.BT709
        }
        fun String?.or(default: String) = if (this == null || this == "unknown" || this == "unspecified") default else this
        return ColorTags(if (v.isRgb) guess.space else v.colorSpace.or(guess.space), v.colorPrimaries.or(guess.primaries), v.colorTransfer.or(guess.transfer))
    }

    companion object {
        /** For the decoder: draw into the surface of the device, and leave the frames unturned */
        private val SURFACE = listOf("-hwaccel_device", "mc", "-hwaccel_output_format", "mediacodec", "-ndk_codec:v", "1", "-noautorotate")

        /** A song keeps its format where that is a common one */
        private fun songSettings(tracks: List<AudioStream>): OutputSettings {
            val (container, audio) = when (tracks.firstOrNull()?.codec) {
                "aac", "alac" -> Container.M4A to AudioSettings.Copy
                "mp3" -> Container.MP3 to AudioSettings.Copy
                "opus" -> Container.OPUS to AudioSettings.Copy
                "flac" -> Container.FLAC to AudioSettings.Copy
                else -> Container.M4A to AudioSettings.Encode(AudioEncoder.AAC, AudioEncoder.AAC.defaultKbps)
            }
            return OutputSettings(container, VideoSettings.Disabled, audio)
        }

        /** Defaults when an encoder is picked (bitrate estimated from resolution and fps, capped at the source bitrate) */
        fun defaultEncode(encoder: VideoEncoder, v: VideoStream, height: Int? = null): VideoSettings.Encode {
            val (w, h) = outputSize(v, height)
            val bpp = when (encoder.codec) { VideoCodec.H264 -> 0.1; VideoCodec.HEVC -> 0.07; VideoCodec.AV1 -> 0.055; VideoCodec.VP9 -> 0.065 }
            var bps = (w.toLong() * h * v.fps.coerceIn(1.0, 120.0) * bpp).roundToLong()
            if (v.bitRate > 0) bps = minOf(bps, v.bitRate)
            return VideoSettings.Encode(
                encoder = encoder,
                mode = encoder.rateModes.first(),
                quality = encoder.defaultQuality,
                bitrateKbps = (bps / 1000).toInt().coerceAtLeast(MIN_KBPS),
                preset = encoder.defaultPreset,
                height = height,
            )
        }

        /** Stands in for the input until there is one */
        val ANY_VIDEO = VideoStream(codec = "h264", width = 1920, height = 1080, fps = 30.0, pixFmt = "yuv420p", bitRate = 0,
            colorSpace = null, colorPrimaries = null, colorTransfer = null, colorRange = null, rotation = 0)
        val ANY_INPUT = MediaInfo(formatName = "", durationUs = 0, sizeBytes = 0, bitRate = 0, video = ANY_VIDEO,
            audio = listOf(AudioStream(index = 1, codec = "aac", channels = 2, sampleRate = 48_000, bitRate = 0)))

        /** What players expect in [c] */
        fun audioEncoderFor(c: Container) = when (c) {
            Container.WEBM, Container.OPUS -> AudioEncoder.OPUS
            Container.MP3 -> AudioEncoder.MP3
            Container.FLAC -> AudioEncoder.FLAC
            Container.WAV -> AudioEncoder.PCM
            else -> AudioEncoder.AAC
        }

        private fun software(codec: VideoCodec) = VideoEncoder.forCodec(codec).first { !it.hardware }

        /** Whether the bitrate is still the estimate for [v], and not one the user has set */
        fun hasDefaultBitrate(e: VideoSettings.Encode, v: VideoStream) = e.bitrateKbps == defaultEncode(e.encoder, v, e.height).bitrateKbps

        /** Another height. A bitrate that was estimated is estimated again */
        fun withHeight(e: VideoSettings.Encode, height: Int?, v: VideoStream) =
            e.copy(height = height, bitrateKbps = if (hasDefaultBitrate(e, v)) defaultEncode(e.encoder, v, height).bitrateKbps else e.bitrateKbps)

        /**
         * What the user changed with the video [from] open, from [old] to [new], taken over into the [kept] settings for
         * the next file. The rest of [new] can come from [adapt], which made it for this file only. The range and the
         * extra options are for this file as well.
         *
         * @param all for the other files of the same batch: an encoder [adapt] has put in the place of the one that was
         * chosen, or of a copy, counts as chosen once its settings are changed
         */
        fun keep(kept: OutputSettings, old: OutputSettings, new: OutputSettings, from: VideoStream, all: Boolean = false) = kept.copy(
            container = if (new.container != old.container) new.container else kept.container,
            video = if (new.video != old.video) keep(kept.video, old.video, new.video, from, all) else kept.video,
            audio = if (new.audio != old.audio) new.audio else kept.audio,
        )

        private fun keep(kept: VideoSettings, old: VideoSettings, new: VideoSettings, from: VideoStream, all: Boolean): VideoSettings {
            fun <T> pick(kept: T, old: T?, new: T): T = if (new != old) new else kept
            return when (new) {
                is VideoSettings.Encode -> {
                    val before = old as? VideoSettings.Encode
                    val wish = kept as? VideoSettings.Encode
                    val sameEncoder = wish?.encoder == new.encoder
                    // An encoder that stands in for the copy or the encoder that was chosen is no choice itself
                    val tuned = before != null && new != before.copy(height = new.height, fps = new.fps, bitrateKbps = new.bitrateKbps)
                    val switched = before?.encoder != new.encoder || (all && !sameEncoder && (wish == null || tuned))
                    if (wish == null && !switched) return kept
                    val height = if (wish == null) new.height else pick(wish.height, before?.height, new.height)
                    val result = when {
                        wish == null || switched -> new
                        !sameEncoder -> wish
                        else -> wish.copy(
                            mode = pick(wish.mode, before?.mode, new.mode), quality = pick(wish.quality, before?.quality, new.quality),
                            preset = pick(wish.preset, before?.preset, new.preset), options = pick(wish.options, before?.options, new.options),
                        )
                    }
                    // An estimate changes with the size, which is no choice of a bitrate
                    val chosen = before == null || before.encoder.codec != new.encoder.codec ||
                        (before.bitrateKbps != new.bitrateKbps && !(hasDefaultBitrate(before, from) && hasDefaultBitrate(new, from)))
                    val bitrate = if (chosen || wish == null) new.bitrateKbps.takeIf { !hasDefaultBitrate(new, from) }
                        else wish.bitrateKbps.takeIf { !hasDefaultBitrate(wish, ANY_VIDEO) }
                    result.copy(
                        height = height,
                        fps = if (wish == null) new.fps else pick(wish.fps, before?.fps, new.fps),
                        tenBit = if (wish == null) new.tenBit else pick(wish.tenBit, before?.tenBit, new.tenBit) && result.encoder.let { it.supports10Bit || it.supports10BitDirect },
                        bitrateKbps = bitrate ?: defaultEncode(result.encoder, ANY_VIDEO, height).bitrateKbps,
                    )
                }
                is VideoSettings.Custom -> {
                    val height = if (kept.isEncoded) pick(kept.height, old.height, new.height) else new.height
                    val fps = if (kept.isEncoded) pick(kept.fps, old.fps, new.fps) else new.fps
                    val before = old as? VideoSettings.Custom
                    val wish = kept as? VideoSettings.Custom
                    if (wish == null || wish.encoder != new.encoder || before?.encoder != new.encoder) return new.copy(height = height, fps = fps)
                    new.copy(height = height, fps = fps, bitrateKbps = pick(wish.bitrateKbps, before.bitrateKbps, new.bitrateKbps))
                }
                else -> new
            }
        }

        /** [s], made for another file, without what goes beyond this one: a larger height, fps or bitrate */
        fun fit(s: OutputSettings, info: MediaInfo): OutputSettings {
            val v = info.video ?: return s
            fun height(h: Int?) = h?.takeIf { it < v.displayHeight }
            fun fps(f: Double?) = f?.takeIf { it < v.fps - 0.01 }
            // Like defaultEncode, which does not go above the source either
            fun kbps(b: Int) = if (v.bitRate > 0) minOf(b, (v.bitRate / 1000).toInt().coerceAtLeast(MIN_KBPS)) else b
            return when (val video = s.video) {
                is VideoSettings.Encode -> s.copy(video = video.copy(height = height(video.height), fps = fps(video.fps), bitrateKbps = kbps(video.bitrateKbps)))
                is VideoSettings.Custom -> s.copy(video = video.copy(height = height(video.height), fps = fps(video.fps), bitrateKbps = video.bitrateKbps?.let(::kbps)))
                else -> s
            }
        }

        private const val MIN_KBPS = 300

        /** Another encoder with as much of [from] as it supports; the codec-specific values start from its defaults */
        fun switchEncoder(from: VideoSettings, encoder: VideoEncoder, v: VideoStream): VideoSettings.Encode = when (from) {
            is VideoSettings.Encode -> if (from.encoder == encoder) from else {
                val fresh = defaultEncode(encoder, v, from.height).copy(fps = from.fps, tenBit = from.tenBit && (encoder.supports10Bit || encoder.supports10BitDirect))
                when {
                    from.encoder.codec != encoder.codec -> fresh
                    from.mode in encoder.rateModes && from.mode != RateMode.CRF && from.mode != RateMode.CQ ->
                        fresh.copy(mode = from.mode, bitrateKbps = from.bitrateKbps)
                    else -> fresh.copy(bitrateKbps = from.bitrateKbps)
                }
            }
            is VideoSettings.Custom -> defaultEncode(encoder, v, from.height).copy(fps = from.fps)
            else -> defaultEncode(encoder, v)
        }

        /** The tracks of [info] that end up in [c] */
        private fun tracks(info: MediaInfo, c: Container) = info.audio.filter { Compatibility.canDecodeAudio(it.codec) }
            .let { if (Compatibility.singleAudioTrack(c)) it.take(1) else it }

        /** Bitrates that work for every track, as they all get the same options */
        fun audioBitrates(a: AudioSettings.Encode, info: MediaInfo, c: Container): IntRange = audioBitrates(a, tracks(info, c), c)

        private fun audioBitrates(a: AudioSettings.Encode, tracks: List<AudioStream>, c: Container): IntRange {
            val rate = resampleTo(a, tracks, c)
            val ranges = tracks.map { t ->
                val channels = minOf(a.channels ?: t.channels, Compatibility.maxChannels(a.encoder))
                Compatibility.audioBitrates(a.encoder, channels, rate ?: t.sampleRate)
            }.ifEmpty { return 1..Int.MAX_VALUE }
            val max = ranges.minOf { it.last }
            return ranges.maxOf { it.first }.coerceAtMost(max)..max
        }

        private fun resampleTo(a: AudioSettings.Encode, tracks: List<AudioStream>, c: Container): Int? {
            val min = if (a.encoder == AudioEncoder.MP3) Compatibility.minSampleRate("mp3", c) else 0
            return when {
                a.encoder == AudioEncoder.VORBIS && tracks.any { it.sampleRate > Compatibility.VORBIS_MAX_RATE } -> 48_000
                tracks.any { it.sampleRate < min } -> min
                else -> null
            }
        }

        /** Even in both directions, as 4:2:0 video requires */
        fun outputSize(v: VideoStream, height: Int?): Pair<Int, Int> {
            val h = height ?: v.displayHeight
            val w = (v.displayWidth.toLong() * h / v.displayHeight.coerceAtLeast(1)).toInt()
            return (w - w % 2).coerceAtLeast(2) to (h - h % 2).coerceAtLeast(2)
        }

        private val Container.isQuickTime get() = this == Container.MP4 || this == Container.MOV

        fun time(us: Long) = String.format(Locale.ROOT, "%d.%06d", us / 1_000_000, us % 1_000_000).trimEnd('0').trimEnd('.')

        private fun trimNumber(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
    }
}

/** Why a command cannot run. The app turns these into localized messages */
sealed interface Problem {
    /** Neither video nor audio is output */
    data object NoStreams : Problem

    /** These source codecs cannot be stream-copied into [container] */
    data class CannotCopy(val container: Container, val codecs: List<String>) : Problem

    /** [codec] (an encoder or codec label) cannot go into [container] */
    data class NotAllowed(val container: Container, val codec: String) : Problem

    /** The end of the range is not after its start */
    data object EndBeforeStart : Problem

    /** [encoder] cannot produce 10-bit output */
    data class NoTenBit(val encoder: String) : Problem

    /** The HW [encoder] only makes 10-bit video from 10-bit HEVC, unscaled, into MP4 or MOV, and without options of the user */
    data class TenBitNeedsDirect(val encoder: String) : Problem

    /** No usable HW encoder for [codec] at this size and rate control on this device */
    data class NoHardwareEncoder(val codec: VideoCodec, val width: Int, val height: Int, val mode: RateMode) : Problem
}

/** What gets lost without being an error. Localized by the app, like [Problem] */
sealed interface Note {
    /** [container] cannot hold these subtitles, and they cannot be converted either */
    data class SubtitlesDropped(val container: Container, val codecs: List<String>) : Note

    /** Audio tracks left out: FFmpeg has no decoder for them ([undecodable]), or the container holds only one track */
    data class AudioDropped(val codecs: List<String>, val undecodable: Boolean) : Note

    /** Only the first of several video tracks is used */
    data object OtherVideoDropped : Note

    data object CoverDropped : Note

    /** The range seems to start where the file has already ended. Not certain: the duration can be an estimate */
    data object StartAfterFile : Note
}
