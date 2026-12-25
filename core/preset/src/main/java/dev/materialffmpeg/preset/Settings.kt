package dev.materialffmpeg.preset

import kotlinx.serialization.Serializable

/** Output settings. The GUI edits these and [CommandBuilder] turns them into ffmpeg arguments */
@Serializable
data class OutputSettings(
    val container: Container,
    val video: VideoSettings,
    val audio: AudioSettings,
    /** Input range (null = start / end of the input) */
    val startUs: Long? = null,
    val endUs: Long? = null,
    /** Arbitrary arguments added right before the output */
    val extraArgs: String = "",
)

enum class Container(val ext: String, val muxer: String, val mime: String, val audioOnly: Boolean, val label: String) {
    MP4("mp4", "mp4", "video/mp4", false, "MP4"),
    MKV("mkv", "matroska", "video/x-matroska", false, "MKV"),
    WEBM("webm", "webm", "video/webm", false, "WebM"),
    MOV("mov", "mov", "video/quicktime", false, "MOV"),
    M4A("m4a", "ipod", "audio/mp4", true, "M4A"),
    MP3("mp3", "mp3", "audio/mpeg", true, "MP3"),
    OPUS("opus", "opus", "audio/ogg", true, "Opus"),
    FLAC("flac", "flac", "audio/flac", true, "FLAC"),
    WAV("wav", "wav", "audio/wav", true, "WAV");

    val kind get() = if (audioOnly) MediaKind.AUDIO else MediaKind.VIDEO
}

enum class MediaKind { VIDEO, AUDIO }

enum class VideoCodec(val mime: String, val label: String, val ffName: String) {
    H264("video/avc", "H.264", "h264"),
    HEVC("video/hevc", "HEVC", "hevc"),
    AV1("video/av01", "AV1", "av1"),
    VP9("video/x-vnd.on2.vp9", "VP9", "vp9"),
}

enum class RateMode(val label: String) { CRF("CRF"), VBR("VBR"), CBR("CBR"), CQ("CQ") }

enum class VideoEncoder(
    val ffName: String,
    val codec: VideoCodec,
    val hardware: Boolean,
    /** -preset choices (SW only) */
    val presets: List<String> = emptyList(),
    val defaultPreset: String? = null,
    val qualityRange: IntRange = 0..51,
    val defaultQuality: Int = 23,
) {
    H264_MEDIACODEC("h264_mediacodec", VideoCodec.H264, true, qualityRange = 0..100, defaultQuality = 75),
    HEVC_MEDIACODEC("hevc_mediacodec", VideoCodec.HEVC, true, qualityRange = 0..100, defaultQuality = 75),
    AV1_MEDIACODEC("av1_mediacodec", VideoCodec.AV1, true, qualityRange = 0..100, defaultQuality = 75),
    VP9_MEDIACODEC("vp9_mediacodec", VideoCodec.VP9, true, qualityRange = 0..100, defaultQuality = 75),
    LIBX264("libx264", VideoCodec.H264, false, X26X_PRESETS, "veryfast", 0..51, 23),
    LIBX265("libx265", VideoCodec.HEVC, false, X26X_PRESETS, "fast", 0..51, 26),
    LIBSVTAV1("libsvtav1", VideoCodec.AV1, false, (4..12).map { it.toString() }, "10", 0..63, 35),
    LIBVPX_VP9("libvpx-vp9", VideoCodec.VP9, false, (0..8).map { it.toString() }, "6", 0..63, 32);

    val rateModes: List<RateMode>
        get() = when {
            hardware -> listOf(RateMode.VBR, RateMode.CBR, RateMode.CQ)
            this == LIBSVTAV1 -> listOf(RateMode.CRF, RateMode.VBR) // CBR needs a low-delay structure and has no cap
            else -> listOf(RateMode.CRF, RateMode.VBR, RateMode.CBR)
        }

    /** From any source */
    val supports10Bit get() = !hardware && codec != VideoCodec.H264

    /** Only with frames straight from a HW decoder, see [CommandBuilder.Decoding.DIRECT], and if the device can do it */
    val supports10BitDirect get() = this == HEVC_MEDIACODEC

    companion object {
        fun forCodec(codec: VideoCodec) = entries.filter { it.codec == codec }
    }
}

private val X26X_PRESETS = listOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow", "slower")

@Serializable
sealed interface VideoSettings {
    val isEncoded get() = this is Encode || this is Custom
    /** null = keep the source */
    val height: Int? get() = null
    val fps: Double? get() = null

    @Serializable data object Copy : VideoSettings
    @Serializable data object Disabled : VideoSettings
    @Serializable
    data class Encode(
        val encoder: VideoEncoder,
        val mode: RateMode,
        /** CRF / CQ value */
        val quality: Int,
        val bitrateKbps: Int,
        val preset: String?,
        override val height: Int? = null,
        override val fps: Double? = null,
        val tenBit: Boolean = false,
        /** Encoder-specific AVOptions (-name value) */
        val options: Map<String, String> = emptyMap(),
    ) : VideoSettings

    /** Any encoder (everything in ffmpeg -encoders). Only generic settings and AVOptions */
    @Serializable
    data class Custom(
        val encoder: String,
        /** Marked X in -encoders: refuses to open without -strict experimental */
        val experimental: Boolean = false,
        val bitrateKbps: Int? = null,
        /** -q:v */
        val quality: Int? = null,
        val pixFmt: String? = null,
        override val height: Int? = null,
        override val fps: Double? = null,
        val options: Map<String, String> = emptyMap(),
    ) : VideoSettings
}

enum class AudioEncoder(val ffName: String, val label: String, val lossless: Boolean, val defaultKbps: Int) {
    AAC("aac", "AAC", false, 160),
    OPUS("libopus", "Opus", false, 128),
    MP3("libmp3lame", "MP3", false, 192),
    VORBIS("libvorbis", "Vorbis", false, 160),
    FLAC("flac", "FLAC", true, 0),
    PCM("pcm_s16le", "PCM", true, 0),
}

@Serializable
sealed interface AudioSettings {
    @Serializable data object Copy : AudioSettings
    @Serializable data object Disabled : AudioSettings
    @Serializable
    data class Encode(
        val encoder: AudioEncoder,
        val bitrateKbps: Int,
        val channels: Int? = null,
        val options: Map<String, String> = emptyMap(),
    ) : AudioSettings

    /** Any audio encoder */
    @Serializable
    data class Custom(
        val encoder: String,
        val experimental: Boolean = false,
        val bitrateKbps: Int? = null,
        val channels: Int? = null,
        val sampleRate: Int? = null,
        val options: Map<String, String> = emptyMap(),
    ) : AudioSettings
}

/** Output file info (used for the destination and file name) */
data class OutputSpec(val ext: String, val mime: String, val muxer: String, val kind: MediaKind)

/** A HW encoder on the device (from MediaCodecInfo and the self-test results) */
data class HwEncoder(
    /** MediaCodec implementation name (e.g. c2.qti.hevc.encoder), passed to -codec_name */
    val name: String,
    val codec: VideoCodec,
    val modes: Set<RateMode>,
    val maxBitrateKbps: Int?,
    /** Self-test: null = not tested yet, true = passed (failed ones are never returned by find) */
    val verified: Boolean?,
    /** Value for -operating_rate; null = better left out */
    val operatingRate: Int? = null,
    /** The self-test has passed frames straight from a decoder to this encoder */
    val direct: Boolean = false,
    /** The same with 10-bit frames */
    val directTenBit: Boolean = false,
    /** The self-test has scaled frames on the GPU on their way from a decoder to this encoder, with these colors as the result */
    val gpu: SurfaceColors? = null,
    /** The same with 10-bit HDR frames, tone mapped */
    val gpuHdr: Boolean = false,
)

/** What an encoder turns the RGB of the GPU into. Some always do it the way of BT.601, whatever they are told */
enum class SurfaceColors(val ffName: String) { BT709("bt709"), BT601("smpte170m") }

/** Returns a matching HW encoder, or null (implemented in the app from MediaCodecList) */
fun interface HardwareEncoders {
    fun find(codec: VideoCodec, width: Int, height: Int, mode: RateMode?): HwEncoder?
}

/** [direct]: its frames can go to an encoder without passing through memory */
data class HwDecoder(val name: String, val direct: Boolean)

/** Returns the HW decoder FFmpeg would use for a stream, or null (implemented in the app from MediaCodecList) */
fun interface HardwareDecoders {
    fun find(v: VideoStream): HwDecoder?
}
