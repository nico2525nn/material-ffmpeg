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
        DIRECT(
            listOf("-init_hw_device", "mediacodec=mc,create_window=1") + HARDWARE.inputArgs +
                listOf("-hwaccel_device", "mc", "-hwaccel_output_format", "mediacodec", "-ndk_codec:v", "1", "-noautorotate"),
        ),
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
        // MediaCodec does not say which frames are interlaced. Asked for frames in memory, it gives 10-bit video as 8-bit
        if (v.interlaced || (v.pixFmt != "yuv420p" && v.pixFmt != "yuvj420p")) return Decoding.SOFTWARE
        val decoder = decoders.find(v) ?: return Decoding.SOFTWARE
        if (!e.encoder.hardware) {
            // Below this size decoding is a small part of the work, and FFmpeg's decoders cope better with damaged files
            return if (v.width.toLong() * v.height >= 2560 * 1440) Decoding.HARDWARE else Decoding.SOFTWARE
        }
        val (w, h) = outputSize(v, e.height)
        val untouched = e.height.let { it == null || it == v.displayHeight } && e.fps == null && w == v.displayWidth && h == v.displayHeight
        val direct = decoder.direct && hw.find(e.encoder.codec, w, h, e.mode)?.direct == true && untouched &&
            v.pixFmt == "yuv420p" && v.colorRange != "pc" && !v.isRgb && !v.isHdr &&
            // Encoders need whole blocks. 8 lines are fine: every camera records 1920x1080 this way
            v.width % 16 == 0 && v.height % 8 == 0 &&
            // The other muxers want the codec headers before the first frame, which only encoding from memory provides
            c.isQuickTime &&
            // Anything the user adds may need frames in memory
            extraArgs.isEmpty() && e.options.isEmpty()
        return if (direct) Decoding.DIRECT else Decoding.HARDWARE
    }

    private fun encodeVideo(e: VideoSettings.Encode, v: VideoStream, c: Container, decoding: Decoding, problems: MutableList<Problem>): List<String> {
        if (!Compatibility.canEncodeVideo(e.encoder.codec, c)) problems += Problem.NotAllowed(c, e.encoder.codec.label)
        val (w, h) = outputSize(v, e.height)
        val fps = e.fps ?: v.fps
        val hwEnc = if (e.encoder.hardware) hw.find(e.encoder.codec, w, h, e.mode) else null
        val tenBit = e.tenBit && e.encoder.supports10Bit
        if (e.tenBit && !tenBit) problems += Problem.NoTenBit(e.encoder.ffName)
        val out = mutableListOf<String>()

        val toneMap = v.isHdr && !tenBit
        val tags = if (toneMap) ColorTags.BT709 else colorTags(v)
        val chain = buildList {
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
                if (decoding == Decoding.DIRECT) out += listOf("-ndk_codec", "1")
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
        if (tags.space == "bt2020nc" && tags.primaries == "bt2020") return listOf(tags.setparams, "tonemap_lut")
        return listOf(
            tags.setparams, "zscale=t=linear:npl=100", "format=gbrpf32le", "zscale=p=bt709",
            "tonemap=hable:desat=0", "zscale=t=bt709:m=bt709:r=tv",
        )
    }

    /** What the file says. The frames of a HW decoder carry what the codec makes of it, which can differ */
    private fun sourceTags(v: VideoStream): String {
        val tags = if (v.hasBogusColorTags) ColorTags.BT709
        else ColorTags(v.colorSpace ?: "unknown", v.colorPrimaries ?: "unknown", v.colorTransfer ?: "unknown")
        return tags.setparams + ":range=" + if (v.colorRange == "pc" || v.pixFmt == "yuvj420p") "pc" else "tv"
    }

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
        /** Settings right after opening a file: a container close to the input, video and audio copied */
        fun defaults(info: MediaInfo): OutputSettings {
            val v = info.video
            if (v == null) {
                val a = info.audio.firstOrNull { Compatibility.canDecodeAudio(it.codec) }?.codec
                val (container, audio) = when (a) {
                    "aac", "alac" -> Container.M4A to AudioSettings.Copy
                    "mp3" -> Container.MP3 to AudioSettings.Copy
                    "opus" -> Container.OPUS to AudioSettings.Copy
                    "flac" -> Container.FLAC to AudioSettings.Copy
                    else -> Container.M4A to AudioSettings.Encode(AudioEncoder.AAC, AudioEncoder.AAC.defaultKbps)
                }
                return OutputSettings(container, VideoSettings.Disabled, audio)
            }
            val tracks = info.audio.filter { Compatibility.canDecodeAudio(it.codec) }
            // ffprobe names Matroska and WebM alike, so the content decides
            val container = when {
                info.formatName.startsWith("mov") -> Container.MP4
                info.formatName.startsWith("matroska") -> if (
                    Compatibility.canCopyVideo(v.codec, Container.WEBM) && info.attachments.isEmpty() &&
                    tracks.all { Compatibility.canCopyAudio(it, Container.WEBM) } &&
                    info.subtitles.all { Compatibility.subtitleEncoder(it.codec, Container.WEBM) == "copy" }
                ) Container.WEBM else Container.MKV
                else -> Container.MP4
            }
            val audio = if (tracks.all { Compatibility.canCopyAudio(it, container) }) AudioSettings.Copy
            else AudioSettings.Encode(AudioEncoder.AAC, AudioEncoder.AAC.defaultKbps)
            val video = if (Compatibility.canCopyVideo(v.codec, container)) VideoSettings.Copy else defaultEncode(VideoEncoder.LIBX264, v)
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

        /** Another encoder with as much of [from] as it supports; the codec-specific values start from its defaults */
        fun switchEncoder(from: VideoSettings, encoder: VideoEncoder, v: VideoStream): VideoSettings.Encode = when (from) {
            is VideoSettings.Encode -> {
                val fresh = defaultEncode(encoder, v, from.height).copy(fps = from.fps, tenBit = from.tenBit && encoder.supports10Bit)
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
}
