package dev.materialffmpeg.preset

import kotlin.math.roundToLong

/**
 * Converts [OutputSettings] into ffmpeg arguments.
 * Everything added automatically (codec_name / operating_rate for HW encoders, color tag fixes, ...) shows up
 * in the arguments, so the generated command tells exactly what will happen.
 */
class CommandBuilder(private val hw: HardwareEncoders) {

    data class Result(
        val args: List<String>,
        val output: OutputSpec,
        /** Reasons the command cannot run (empty = runnable) */
        val problems: List<Problem>,
    )

    fun build(s: OutputSettings, info: MediaInfo, input: String, output: String, extraArgs: List<String> = emptyList()): Result {
        val problems = mutableListOf<Problem>()
        val c = s.container
        val v = info.video
        val video = if (c.audioOnly || v == null) VideoSettings.Disabled else s.video
        val audio = if (!info.hasAudio) AudioSettings.Disabled else s.audio
        if (video == VideoSettings.Disabled && audio == AudioSettings.Disabled) problems += Problem.NoStreams

        val args = mutableListOf("-y")
        s.startUs?.let { args += listOf("-ss", time(it)) }
        s.endUs?.let { args += listOf("-to", time(it)) }
        args += listOf("-i", input)

        // Mapping: when copying everything into MKV, include subtitles and attachments too
        if (c == Container.MKV && video == VideoSettings.Copy && audio == AudioSettings.Copy) {
            args += listOf("-map", "0")
        } else {
            if (video != VideoSettings.Disabled) args += listOf("-map", "0:v:0")
            if (audio != AudioSettings.Disabled) args += listOf("-map", "0:a?")
        }

        when (video) {
            VideoSettings.Disabled -> args += "-vn"
            VideoSettings.Copy -> {
                if (v != null && v.codec !in videoCodecsFor(c)) problems += Problem.CannotCopy(c, listOf(v.codec))
                args += listOf("-c:v", "copy")
                if (v?.codec == "hevc" && c.isQuickTime) args += listOf("-tag:v", "hvc1")
            }
            is VideoSettings.Encode -> args += encodeVideo(video, v!!, c, problems)
            is VideoSettings.Custom -> args += customVideo(video, v!!)
        }

        when (audio) {
            AudioSettings.Disabled -> args += "-an"
            AudioSettings.Copy -> {
                val bad = info.audio.map { it.codec }.filter { it !in audioCodecsFor(c) }
                if (bad.isNotEmpty()) problems += Problem.CannotCopy(c, bad.distinct())
                args += listOf("-c:a", "copy")
            }
            is AudioSettings.Encode -> {
                if (audio.encoder.ffName !in audioEncodersFor(c)) problems += Problem.NotAllowed(c, audio.encoder.label)
                args += listOf("-c:a", audio.encoder.ffName)
                if (!audio.encoder.lossless) args += listOf("-b:a", "${audio.bitrateKbps}k")
                audio.channels?.let { args += listOf("-ac", it.toString()) }
                args += options(audio.options)
            }
            is AudioSettings.Custom -> {
                args += listOf("-c:a", audio.encoder)
                audio.bitrateKbps?.let { args += listOf("-b:a", "${it}k") }
                audio.channels?.let { args += listOf("-ac", it.toString()) }
                audio.sampleRate?.let { args += listOf("-ar", it.toString()) }
                args += options(audio.options)
            }
        }

        if ((s.startUs != null || s.endUs != null) && (video == VideoSettings.Copy || audio == AudioSettings.Copy)) {
            args += listOf("-avoid_negative_ts", "make_zero")
        }
        if (s.startUs != null && s.endUs != null && s.endUs <= s.startUs) problems += Problem.EndBeforeStart
        if (c.isQuickTime || c == Container.M4A) args += listOf("-movflags", "+faststart")
        args += extraArgs
        args += listOf("-f", c.muxer, output)
        return Result(args, OutputSpec(c.ext, c.mime, c.muxer, c.kind), problems)
    }

    private fun encodeVideo(e: VideoSettings.Encode, v: VideoStream, c: Container, problems: MutableList<Problem>): List<String> {
        if (e.encoder.codec !in videoCodecsForEncode(c)) problems += Problem.NotAllowed(c, e.encoder.codec.label)
        val (w, h) = outputSize(v, e.height)
        val fps = e.fps ?: v.fps
        val hwEnc = if (e.encoder.hardware) hw.find(e.encoder.codec, w, h, fps, e.mode, e.tenBit) else null
        val tenBit = e.tenBit && e.encoder.supports10Bit && (!e.encoder.hardware || hwEnc?.tenBit == true)
        if (e.tenBit && !tenBit) problems += Problem.NoTenBit(e.encoder.ffName)
        val out = mutableListOf<String>()

        // Filters: HDR -> SDR (for 8-bit output), invalid color tag fix, scale, fps, pixel format
        val chain = buildList {
            when {
                v.isHdr && !tenBit -> addAll(listOf(
                    "zscale=t=linear:npl=100", "format=gbrpf32le", "zscale=p=bt709",
                    "tonemap=hable:desat=0", "zscale=t=bt709:m=bt709:r=tv",
                ))
                v.hasInvalidColorTags -> add("setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709")
            }
            if (e.height != null && e.height != v.displayHeight) add("scale=-2:${e.height}:flags=bicubic")
            if (e.fps != null) add("fps=${trimNumber(e.fps)}")
            // MediaCodec takes 10-bit input as P010 (MSB-aligned 10 bits)
            add(when { !tenBit -> "format=yuv420p"; e.encoder.hardware -> "format=p010le"; else -> "format=yuv420p10le" })
        }
        out += listOf("-vf", chain.joinToString(","))
        out += listOf("-c:v", e.encoder.ffName)

        if (e.encoder.hardware) {
            if (hwEnc == null) {
                problems += Problem.NoHardwareEncoder(e.encoder.codec, w, h, e.mode)
            } else {
                // Pin the implementation to avoid the software one (c2.android.*)
                out += listOf("-codec_name", hwEnc.name)
            }
            val kbps = hwEnc?.maxBitrateKbps?.let { e.bitrateKbps.coerceAtMost(it) } ?: e.bitrateKbps
            when (e.mode) {
                RateMode.CQ -> out += listOf("-bitrate_mode", "cq", "-global_quality", e.quality.toString())
                RateMode.CBR -> out += listOf("-bitrate_mode", "cbr", "-b:v", "${kbps}k")
                else -> out += listOf("-bitrate_mode", "vbr", "-b:v", "${kbps}k")
            }
            if (tenBit && e.encoder.codec == VideoCodec.HEVC) out += listOf("-profile:v", "main10")
            // Without this the encoder runs at power-saving clocks, about real time (240 is enough; too large gives EINVAL)
            out += listOf("-operating_rate", "240", "-g", (fps * 2).roundToLong().coerceAtLeast(1).toString())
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

        // Set color tags explicitly for HW encoders (Qualcomm writes invalid ycgco/log316 otherwise).
        // SW encoders get the frame color info from FFmpeg automatically, so leave them alone
        if (e.encoder.hardware) {
            val keep = v.hasValidColorTags && !v.isHdr
            out += listOf(
                "-colorspace", if (keep) v.colorSpace!! else "bt709",
                "-color_primaries", if (keep) v.colorPrimaries!! else "bt709",
                "-color_trc", if (keep) v.colorTransfer!! else "bt709",
                "-color_range", "tv",
            )
        }
        if (e.encoder.codec == VideoCodec.HEVC && c.isQuickTime) out += listOf("-tag:v", "hvc1")
        out += options(e.options)
        return out
    }

    private fun customVideo(e: VideoSettings.Custom, v: VideoStream): List<String> {
        val out = mutableListOf<String>()
        val chain = buildList {
            if (e.height != null && e.height != v.displayHeight) add("scale=-2:${e.height}:flags=bicubic")
            if (e.fps != null) add("fps=${trimNumber(e.fps)}")
            e.pixFmt?.let { add("format=$it") }
        }
        if (chain.isNotEmpty()) out += listOf("-vf", chain.joinToString(","))
        out += listOf("-c:v", e.encoder)
        e.bitrateKbps?.let { out += listOf("-b:v", "${it}k") }
        e.quality?.let { out += listOf("-q:v", it.toString()) }
        out += options(e.options)
        return out
    }

    private fun options(o: Map<String, String>) = o.flatMap { (k, v) -> listOf("-$k", v) }

    companion object {
        /** Settings right after opening a file: a container close to the input, video and audio copied */
        fun defaults(info: MediaInfo): OutputSettings {
            val v = info.video
            if (v == null) {
                val a = info.audio.firstOrNull()?.codec
                val (container, audio) = when (a) {
                    "aac", "alac" -> Container.M4A to AudioSettings.Copy
                    "mp3" -> Container.MP3 to AudioSettings.Copy
                    "opus" -> Container.OPUS to AudioSettings.Copy
                    "flac" -> Container.FLAC to AudioSettings.Copy
                    else -> Container.M4A to AudioSettings.Encode(AudioEncoder.AAC, AudioEncoder.AAC.defaultKbps)
                }
                return OutputSettings(container, VideoSettings.Disabled, audio)
            }
            val container = when {
                info.formatName.startsWith("mov") -> Container.MP4
                info.formatName.contains("webm") && v.codec in setOf("vp8", "vp9", "av1") &&
                    info.audio.all { it.codec in setOf("opus", "vorbis") } -> Container.WEBM
                info.formatName.startsWith("matroska") -> Container.MKV
                else -> Container.MP4
            }
            val audio = if (info.audio.all { it.codec in audioCodecsFor(container) }) AudioSettings.Copy
            else AudioSettings.Encode(AudioEncoder.AAC, AudioEncoder.AAC.defaultKbps)
            val video = if (v.codec in videoCodecsFor(container)) VideoSettings.Copy else defaultEncode(VideoEncoder.LIBX264, v)
            return OutputSettings(container, video, audio)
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
                bitrateKbps = (bps / 1000).toInt().coerceAtLeast(300),
                preset = encoder.defaultPreset,
                height = height,
            )
        }

        fun outputSize(v: VideoStream, height: Int?): Pair<Int, Int> {
            val h = height ?: v.displayHeight
            val w = (v.displayWidth.toLong() * h / v.displayHeight.coerceAtLeast(1)).toInt().let { it - it % 2 }
            return w to h
        }

        fun videoCodecsFor(c: Container) = when (c) {
            Container.MP4 -> setOf("h264", "hevc", "av1", "mpeg4", "vp9")
            Container.MOV -> setOf("h264", "hevc", "mpeg4", "prores", "mjpeg")
            Container.WEBM -> setOf("vp8", "vp9", "av1")
            Container.MKV -> setOf("*")
            else -> emptySet()
        }.let { set -> if ("*" in set) AnyCodec else set }

        fun audioCodecsFor(c: Container): Set<String> = when (c) {
            Container.MP4 -> setOf("aac", "mp3", "alac", "ac3", "eac3", "opus", "flac")
            Container.MOV -> setOf("aac", "mp3", "alac", "ac3", "pcm_s16le", "pcm_s24le")
            Container.WEBM -> setOf("opus", "vorbis")
            Container.MKV -> AnyCodec
            Container.M4A -> setOf("aac", "alac")
            Container.MP3 -> setOf("mp3")
            Container.OPUS -> setOf("opus")
            Container.FLAC -> setOf("flac")
            Container.WAV -> setOf("pcm_s16le", "pcm_s24le", "pcm_f32le", "pcm_u8")
        }

        fun audioEncodersFor(c: Container): Set<String> = when (c) {
            Container.MP4 -> setOf("aac", "libmp3lame", "libopus", "flac")
            Container.MOV -> setOf("aac", "libmp3lame", "pcm_s16le")
            Container.WEBM -> setOf("libopus", "libvorbis")
            Container.MKV -> AnyCodec
            Container.M4A -> setOf("aac")
            Container.MP3 -> setOf("libmp3lame")
            Container.OPUS -> setOf("libopus")
            Container.FLAC -> setOf("flac")
            Container.WAV -> setOf("pcm_s16le")
        }

        private fun videoCodecsForEncode(c: Container) = when (c) {
            Container.MP4, Container.MKV -> VideoCodec.entries.toSet()
            Container.MOV -> setOf(VideoCodec.H264, VideoCodec.HEVC)
            Container.WEBM -> setOf(VideoCodec.VP9, VideoCodec.AV1)
            else -> emptySet()
        }

        private val Container.isQuickTime get() = this == Container.MP4 || this == Container.MOV

        fun time(us: Long) = "%d.%06d".format(us / 1_000_000, us % 1_000_000).trimEnd('0').trimEnd('.')

        private fun trimNumber(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
    }
}

/** A set that contains everything (for MKV) */
private object AnyCodec : Set<String> {
    override val size = Int.MAX_VALUE
    override fun contains(element: String) = true
    override fun containsAll(elements: Collection<String>) = true
    override fun isEmpty() = false
    override fun iterator(): Iterator<String> = emptyList<String>().iterator()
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

    /** [encoder] cannot produce 10-bit output on this device */
    data class NoTenBit(val encoder: String) : Problem

    /** No usable HW encoder for [codec] at this size and rate control on this device */
    data class NoHardwareEncoder(val codec: VideoCodec, val width: Int, val height: Int, val mode: RateMode) : Problem
}
