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
    val subtitles: List<SubtitleStream> = emptyList(),
    /** Indexes of the attached files (fonts) that carry the name and type Matroska needs */
    val attachments: List<Int> = emptyList(),
    /** Video tracks, cover pictures not counted */
    val videoCount: Int = if (video == null) 0 else 1,
    /** FFmpeg presents covers as video tracks. Written as such they would become a second video, so they are left out */
    val hasCover: Boolean = false,
) {
    val hasVideo get() = video != null
    val hasAudio get() = audio.isNotEmpty()

    companion object {
        /** ffprobe arguments used to get it (append the input) */
        val PROBE_ARGS = listOf("-v", "error", "-of", "json", "-show_format", "-show_streams")

        private val json = Json { ignoreUnknownKeys = true }
        private val INTERLACED = setOf("tt", "bb", "tb", "bt")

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
                        interlaced = s.str("field_order") in INTERLACED,
                    )
                }
            val audio = streams.filter { it.str("codec_type") == "audio" }.map { s ->
                AudioStream(
                    index = s.int("index") ?: 0,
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
                subtitles = streams.filter { it.str("codec_type") == "subtitle" }
                    .map { SubtitleStream(it.int("index") ?: 0, it.str("codec_name") ?: "") },
                attachments = streams.filter { s ->
                    val tags = s["tags"]?.jsonObject
                    s.str("codec_type") == "attachment" && tags?.str("filename") != null && tags.str("mimetype") != null
                }.mapNotNull { it.int("index") },
                videoCount = streams.count { it.str("codec_type") == "video" && !it.isAttachedPicture() },
                hasCover = streams.any { it.isAttachedPicture() },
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
    val interlaced: Boolean = false,
) {
    /** Displayed size, taking rotation into account */
    val displayWidth get() = if (rotation % 180 != 0) height else width
    val displayHeight get() = if (rotation % 180 != 0) width else height
    val isRgb get() = colorSpace == "gbr" || pixFmt.startsWith("rgb") || pixFmt.startsWith("bgr") || pixFmt.startsWith("gbr") ||
        pixFmt.startsWith("argb") || pixFmt.startsWith("abgr") || pixFmt == "pal8"
    val isTenBit get() = pixFmt == "yuv420p10le"
    val isHdr get() = colorTransfer == "smpte2084" || colorTransfer == "arib-std-b67"

    /**
     * Tags no real video has. Qualcomm HW encoders write ycgco / log316 when they are given none, and swscale fails
     * with ENOSYS on them. Anything else is left alone, also when it is unusual (bt2020-10, smpte432, ...)
     */
    val hasBogusColorTags
        get() = colorSpace in BOGUS_SPACES || colorPrimaries == "reserved" || colorTransfer in BOGUS_TRC

    private companion object {
        val BOGUS_SPACES = setOf("ycgco", "reserved")
        val BOGUS_TRC = setOf("log100", "log316", "reserved")
    }
}

data class SubtitleStream(val index: Int, val codec: String)

data class AudioStream(
    val index: Int = 0,
    val codec: String,
    val profile: String? = null,
    val language: String? = null,
    val channels: Int,
    val sampleRate: Int,
    val bitRate: Long,
)
