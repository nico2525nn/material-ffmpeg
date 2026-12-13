package dev.materialffmpeg.preset

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The parts of the ffprobe result used to build commands */
data class MediaInfo(
    val formatName: String,
    val durationUs: Long,
    val sizeBytes: Long,
    val bitRate: Long,
    val video: VideoStream?,
    val audio: List<AudioStream>,
    val subtitleCount: Int,
) {
    val hasVideo get() = video != null
    val hasAudio get() = audio.isNotEmpty()

    companion object {
        /** ffprobe arguments used to get it (append the input) */
        val PROBE_ARGS = listOf("-v", "error", "-of", "json", "-show_format", "-show_streams")

        private val json = Json { ignoreUnknownKeys = true }

        fun parse(ffprobeJson: String): MediaInfo {
            val root = json.parseToJsonElement(ffprobeJson).jsonObject
            val format = root["format"]?.jsonObject ?: JsonObject(emptyMap())
            val streams = (root["streams"] as? JsonArray)?.map { it.jsonObject }.orEmpty()

            val video = streams.firstOrNull { it.str("codec_type") == "video" && !it.isAttachedPicture() }
                ?.let { s ->
                    VideoStream(
                        codec = s.str("codec_name") ?: "",
                        profile = s.str("profile"),
                        width = s.int("width") ?: 0,
                        height = s.int("height") ?: 0,
                        fps = parseRate(s.str("avg_frame_rate")) ?: parseRate(s.str("r_frame_rate")) ?: 30.0,
                        pixFmt = s.str("pix_fmt") ?: "",
                        bitRate = s.long("bit_rate") ?: 0L,
                        colorSpace = s.str("color_space"),
                        colorPrimaries = s.str("color_primaries"),
                        colorTransfer = s.str("color_transfer"),
                        colorRange = s.str("color_range"),
                        rotation = s.rotation(),
                    )
                }
            val audio = streams.filter { it.str("codec_type") == "audio" }.map { s ->
                AudioStream(
                    codec = s.str("codec_name") ?: "",
                    profile = s.str("profile"),
                    language = s["tags"]?.jsonObject?.str("language"),
                    channels = s.int("channels") ?: 2,
                    sampleRate = s.int("sample_rate") ?: 48000,
                    bitRate = s.long("bit_rate") ?: 0L,
                )
            }
            return MediaInfo(
                formatName = format.str("format_name") ?: "",
                durationUs = ((format.str("duration")?.toDoubleOrNull() ?: 0.0) * 1_000_000).toLong(),
                sizeBytes = format.long("size") ?: 0L,
                bitRate = format.long("bit_rate") ?: 0L,
                video = video,
                audio = audio,
                subtitleCount = streams.count { it.str("codec_type") == "subtitle" },
            )
        }

        private fun parseRate(s: String?): Double? {
            if (s == null) return null
            val (n, d) = s.split('/').let { (it.getOrNull(0)?.toDoubleOrNull() ?: return null) to (it.getOrNull(1)?.toDoubleOrNull() ?: 1.0) }
            return if (n > 0 && d > 0) n / d else null
        }

        private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
        private fun JsonObject.int(key: String) = str(key)?.toIntOrNull()
        private fun JsonObject.long(key: String) = str(key)?.toLongOrNull()
        private fun JsonObject.isAttachedPicture() =
            this["disposition"]?.jsonObject?.int("attached_pic") == 1

        private fun JsonObject.rotation(): Int {
            val sideData = (this["side_data_list"] as? JsonArray) ?: return 0
            return sideData.firstNotNullOfOrNull { it.jsonObject.int("rotation") } ?: 0
        }
    }
}

data class VideoStream(
    val codec: String,
    val profile: String? = null,
    val width: Int,
    val height: Int,
    val fps: Double,
    val pixFmt: String,
    val bitRate: Long,
    val colorSpace: String?,
    val colorPrimaries: String?,
    val colorTransfer: String?,
    val colorRange: String?,
    val rotation: Int,
) {
    /** Displayed size, taking rotation into account */
    val displayWidth get() = if (rotation % 180 != 0) height else width
    val displayHeight get() = if (rotation % 180 != 0) width else height
    val isHdr get() = colorTransfer == "smpte2084" || colorTransfer == "arib-std-b67"

    /**
     * Whether the color tags are known valid values. Qualcomm HW encoders write invalid ones such as
     * ycgco/log316, and passing them to swscale makes the conversion fail with ENOSYS
     */
    val hasValidColorTags
        get() = colorSpace in VALID_SPACES && colorPrimaries in VALID_PRIMARIES && colorTransfer in VALID_TRC

    /** Set but invalid (unset / unknown is not invalid) */
    val hasInvalidColorTags
        get() = listOf(colorSpace to VALID_SPACES, colorPrimaries to VALID_PRIMARIES, colorTransfer to VALID_TRC)
            .any { (value, valid) -> value != null && value != "unknown" && value !in valid }

    private companion object {
        val VALID_SPACES = setOf("bt709", "bt470bg", "smpte170m", "bt2020nc")
        val VALID_PRIMARIES = setOf("bt709", "bt470bg", "smpte170m", "bt2020")
        val VALID_TRC = setOf("bt709", "smpte170m", "bt470bg", "iec61966-2-1", "smpte2084", "arib-std-b67")
    }
    val is10Bit get() = pixFmt.contains("10") || pixFmt.contains("p016")
}

data class AudioStream(
    val codec: String,
    val profile: String? = null,
    val language: String? = null,
    val channels: Int,
    val sampleRate: Int,
    val bitRate: Long,
)
