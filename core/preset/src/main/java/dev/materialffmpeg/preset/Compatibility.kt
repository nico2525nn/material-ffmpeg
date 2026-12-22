package dev.materialffmpeg.preset

/**
 * What goes into which container, and what the encoders accept. The UI, the defaults and [CommandBuilder] all ask here,
 * so a choice that is offered also works. CompatibilityTest runs the combinations through a real ffmpeg.
 */
object Compatibility {

    // --- Copying ---------------------------------------------------------------------------

    fun canCopyVideo(codec: String, c: Container): Boolean = when (c) {
        Container.MP4 -> codec in setOf("h264", "hevc", "av1", "mpeg4", "vp9")
        Container.MOV -> codec in setOf("h264", "hevc", "mpeg4", "prores", "mjpeg")
        Container.WEBM -> codec in setOf("vp8", "vp9", "av1")
        Container.MKV -> codec.isNotEmpty()
        else -> false
    }

    fun canCopyAudio(track: AudioStream, c: Container): Boolean =
        canCopyAudio(track.codec, c) && track.sampleRate >= minSampleRate(track.codec, c)

    /** MP4 has no MP3 below 16 kHz (phone calls are 8 kHz) */
    fun minSampleRate(codec: String, c: Container) = if (codec == "mp3" && c == Container.MP4) 16_000 else 0

    private fun canCopyAudio(codec: String, c: Container): Boolean = when (c) {
        Container.MP4 -> codec in setOf("aac", "mp3", "alac", "ac3", "eac3", "opus", "flac")
        Container.MOV -> codec in setOf("aac", "mp3", "alac", "ac3", "adpcm_ima_qt") || codec in MOV_PCM
        Container.WEBM -> codec in setOf("opus", "vorbis")
        Container.MKV -> codec in MKV_AUDIO || codec in WAV_PCM
        Container.M4A -> codec in setOf("aac", "alac")
        Container.MP3 -> codec == "mp3"
        Container.OPUS -> codec == "opus"
        Container.FLAC -> codec == "flac"
        Container.WAV -> codec in WAV_PCM
    }

    // PCM also fits into MP4, but hardly any player reads it there, so it is not offered
    private val WAV_PCM = setOf(
        "pcm_u8", "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_s64le", "pcm_f32le", "pcm_f64le", "pcm_alaw", "pcm_mulaw",
    )
    private val MOV_PCM = setOf(
        "pcm_u8", "pcm_s8", "pcm_s16le", "pcm_s16be", "pcm_s24le", "pcm_s24be", "pcm_s32le", "pcm_s32be",
        "pcm_f32le", "pcm_f32be", "pcm_f64le", "pcm_f64be", "pcm_alaw", "pcm_mulaw",
    )

    /**
     * What FFmpeg's Matroska muxer has a tag for: its own (matroska.c), or else the one of WAV (riff.c).
     * Without adpcm_swf, which it refuses, and dfpwm, which it writes as a broken file.
     */
    private val MKV_AUDIO = setOf(
        "aac", "ac3", "alac", "atrac1", "atrac3", "cook", "dts", "eac3", "flac", "mlp", "mp1", "mp2", "mp3", "opus",
        "pcm_s16be", "pcm_s24be", "pcm_s32be", "qdm2", "qdmc", "ra_144", "ra_288", "sipr", "truehd", "tta", "vorbis", "wavpack",
        "aac_latm", "acelp.kelvin", "adpcm_ct", "adpcm_g722", "adpcm_g726", "adpcm_ima_dk3", "adpcm_ima_dk4", "adpcm_ima_oki",
        "adpcm_ima_wav", "adpcm_ima_xbox", "adpcm_ms", "adpcm_sanyo", "adpcm_yamaha", "amr_nb", "amr_wb",
        "dvaudio", "g723_1", "g728", "g729", "gsm_ms", "iac", "imc", "metasound", "msnsiren", "on2avc", "speex", "truespeech",
        "wmalossless", "wmapro", "wmav1", "wmav2", "wmavoice", "xan_dpcm", "xma1", "xma2",
    )

    /**
     * Audio FFmpeg only recognizes (iPhones add a spatial audio track in apple_apac next to the AAC one).
     * No container here takes it either, so such tracks are left out.
     */
    fun canDecodeAudio(codec: String) = codec.isNotEmpty() && codec != "none" && codec !in
        setOf("4gv", "ac4", "apple_apac", "celt", "codec2", "mpegh_3d_audio", "smv", "sonic", "sonicls")

    // --- Encoding --------------------------------------------------------------------------

    fun canEncodeVideo(codec: VideoCodec, c: Container): Boolean = when (c) {
        Container.MP4, Container.MKV -> true
        Container.MOV -> codec == VideoCodec.H264 || codec == VideoCodec.HEVC
        Container.WEBM -> codec == VideoCodec.VP9 || codec == VideoCodec.AV1
        else -> false
    }

    fun canEncodeAudio(encoder: AudioEncoder, c: Container): Boolean = when (c) {
        Container.MP4 -> encoder != AudioEncoder.VORBIS && encoder != AudioEncoder.PCM
        Container.MOV -> encoder == AudioEncoder.AAC || encoder == AudioEncoder.MP3 || encoder == AudioEncoder.PCM
        Container.WEBM -> encoder == AudioEncoder.OPUS || encoder == AudioEncoder.VORBIS
        Container.MKV -> true
        Container.M4A -> encoder == AudioEncoder.AAC
        Container.MP3 -> encoder == AudioEncoder.MP3
        Container.OPUS -> encoder == AudioEncoder.OPUS
        Container.FLAC -> encoder == AudioEncoder.FLAC
        Container.WAV -> encoder == AudioEncoder.PCM
    }

    /** These containers hold a single audio track */
    fun singleAudioTrack(c: Container) = c == Container.MP3 || c == Container.FLAC || c == Container.WAV

    fun maxChannels(encoder: AudioEncoder) = when (encoder) {
        AudioEncoder.MP3 -> 2
        AudioEncoder.PCM -> 32
        else -> 8
    }

    /** Bitrates the encoder accepts for one track, in kbps. Outside of it libopus and libvorbis refuse to open */
    fun audioBitrates(encoder: AudioEncoder, channels: Int, sampleRate: Int): IntRange = when (encoder) {
        AudioEncoder.OPUS -> 6 * channels..256 * channels
        AudioEncoder.VORBIS -> {
            // rate_mapping_* in libvorbis (lib/modes/setup_*.h), per channel; stereo is coupled
            val stereo = channels == 2
            val (min, max) = when {
                sampleRate < 9_000 -> if (stereo) 6 to 32 else 8 to 42
                sampleRate < 15_000 -> if (stereo) 8 to 44 else 12 to 50
                sampleRate < 19_000 -> if (stereo) 12 to 86 else 16 to 100
                sampleRate < 26_000 -> if (stereo) 15 to 86 else 16 to 90
                sampleRate < 40_000 -> if (stereo) 18 to 190 else 30 to 190
                else -> if (stereo) 23 to 250 else 32 to 240
            }
            min * channels..max * channels
        }
        else -> 8..Int.MAX_VALUE
    }

    /** libvorbis has no bitrate mode above this sample rate */
    const val VORBIS_MAX_RATE = 50_000

    // --- Subtitles -------------------------------------------------------------------------

    private val TEXT_SUBTITLES = setOf(
        "ass", "ssa", "subrip", "srt", "webvtt", "text", "mov_text", "eia_608", "jacosub", "microdvd", "mpl2", "pjs",
        "realtext", "sami", "stl", "subviewer", "subviewer1", "vplayer",
    )
    private val MKV_SUBTITLES = setOf(
        "ass", "ssa", "subrip", "srt", "webvtt", "text", "dvd_subtitle", "dvb_subtitle", "hdmv_pgs_subtitle",
        "hdmv_text_subtitle", "arib_caption",
    )

    /** "copy" or the encoder that turns [codec] into something [c] can hold; null when the track has to be dropped */
    fun subtitleEncoder(codec: String, c: Container): String? {
        val (native, encoder) = when (c) {
            Container.MKV -> MKV_SUBTITLES to "srt"
            Container.MP4, Container.MOV -> setOf("mov_text") to "mov_text"
            Container.WEBM -> setOf("webvtt") to "webvtt"
            else -> return null
        }
        return when (codec) {
            in native -> "copy"
            in TEXT_SUBTITLES -> encoder
            else -> null
        }
    }

    // --- Arbitrary encoders ----------------------------------------------------------------

    /** Encoders producing HEVC, which Apple players only open in MP4 / MOV with the hvc1 tag */
    fun isHevcEncoder(name: String) = name == "libx265" || name == "libkvazaar" || name.startsWith("hevc_")

    /** Encoders that refuse odd dimensions */
    fun needsEvenSize(name: String) = name in setOf("libx264", "libx265", "libvvenc", "libkvazaar") || name.endsWith("_mediacodec")
}
