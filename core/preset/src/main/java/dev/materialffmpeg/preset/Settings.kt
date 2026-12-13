package dev.materialffmpeg.preset

/** 出力の設定。GUI はこれを編集し、[CommandBuilder] が ffmpeg の引数に変換する */
data class OutputSettings(
    val container: Container,
    val video: VideoSettings,
    val audio: AudioSettings,
    /** 入力の範囲 (null = 先頭 / 末尾) */
    val startUs: Long? = null,
    val endUs: Long? = null,
    /** 出力の直前に追加する任意の引数 */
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
    /** -preset の候補 (SW のみ) */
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
        get() = if (hardware) listOf(RateMode.VBR, RateMode.CBR, RateMode.CQ) else listOf(RateMode.CRF, RateMode.VBR, RateMode.CBR)

    /** 10bit 出力に対応しうるか (HW は端末次第なので HardwareEncoders で確認する) */
    val supports10Bit get() = codec != VideoCodec.H264

    companion object {
        fun forCodec(codec: VideoCodec) = entries.filter { it.codec == codec }
    }
}

private val X26X_PRESETS = listOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow", "slower")

sealed interface VideoSettings {
    data object Copy : VideoSettings
    data object Disabled : VideoSettings
    data class Encode(
        val encoder: VideoEncoder,
        val mode: RateMode,
        /** CRF / CQ の値 */
        val quality: Int,
        val bitrateKbps: Int,
        val preset: String?,
        /** null = 元のまま */
        val height: Int? = null,
        val fps: Double? = null,
        val tenBit: Boolean = false,
        /** エンコーダ固有の AVOption (-名前 値) */
        val options: Map<String, String> = emptyMap(),
    ) : VideoSettings

    /** 任意のエンコーダ (ffmpeg -encoders の全部)。設定は汎用のものと AVOption だけ */
    data class Custom(
        val encoder: String,
        val bitrateKbps: Int? = null,
        /** -q:v */
        val quality: Int? = null,
        val pixFmt: String? = null,
        val height: Int? = null,
        val fps: Double? = null,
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

sealed interface AudioSettings {
    data object Copy : AudioSettings
    data object Disabled : AudioSettings
    data class Encode(
        val encoder: AudioEncoder,
        val bitrateKbps: Int,
        val channels: Int? = null,
        val options: Map<String, String> = emptyMap(),
    ) : AudioSettings

    /** 任意の音声エンコーダ */
    data class Custom(
        val encoder: String,
        val bitrateKbps: Int? = null,
        val channels: Int? = null,
        val sampleRate: Int? = null,
        val options: Map<String, String> = emptyMap(),
    ) : AudioSettings
}

/** 出力ファイルの情報 (保存先とファイル名に使う) */
data class OutputSpec(val ext: String, val mime: String, val muxer: String, val kind: MediaKind)

/** 端末の HW エンコーダ (MediaCodecInfo と自己診断の結果) */
data class HwEncoder(
    /** MediaCodec の実装名 (例: c2.qti.hevc.encoder)。-codec_name に渡す */
    val name: String,
    val codec: VideoCodec,
    val modes: Set<RateMode>,
    val tenBit: Boolean,
    val maxBitrateKbps: Int?,
    /** 自己診断: null = 未実施、true = 成功 (失敗したものは find で返さない) */
    val verified: Boolean?,
)

/** 条件に合う HW エンコーダを返す。無ければ null (アプリ側で MediaCodecList から実装) */
fun interface HardwareEncoders {
    fun find(codec: VideoCodec, width: Int, height: Int, fps: Double, mode: RateMode?, tenBit: Boolean): HwEncoder?
}
