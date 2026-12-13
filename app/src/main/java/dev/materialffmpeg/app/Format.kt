package dev.materialffmpeg.app

import dev.materialffmpeg.preset.MediaInfo
import java.util.Locale

/** 1:05 / 1:02:03 */
fun formatDuration(us: Long): String {
    val s = (us / 1_000_000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> String.format(Locale.ROOT, "%.0f KB", bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

private val CODEC_NAMES = mapOf(
    "h264" to "H.264", "hevc" to "HEVC", "av1" to "AV1", "vp9" to "VP9", "vp8" to "VP8", "mpeg4" to "MPEG-4",
    "prores" to "ProRes", "aac" to "AAC", "mp3" to "MP3", "opus" to "Opus", "vorbis" to "Vorbis", "flac" to "FLAC",
    "alac" to "ALAC", "ac3" to "AC-3", "eac3" to "E-AC-3",
)

fun codecName(codec: String) = CODEC_NAMES[codec] ?: codec.uppercase(Locale.ROOT)

fun formatBitrate(bps: Long): String = when {
    bps >= 1_000_000 -> String.format(Locale.ROOT, "%.1f Mbps", bps / 1e6)
    bps > 0 -> "${bps / 1000} kbps"
    else -> ""
}

fun formatFps(fps: Double): String = if (fps % 1.0 == 0.0) "${fps.toLong()} fps" else String.format(Locale.ROOT, "%.3f fps", fps).trimEnd('0')

/** Video stream details: H.264 High · 1920×1080 · 30 fps · yuv420p · 10.0 Mbps · bt709 */
fun dev.materialffmpeg.preset.VideoStream.detail(): String = listOfNotNull(
    codecName(codec) + (profile?.let { " $it" } ?: ""),
    "${displayWidth}×$displayHeight" + if (rotation != 0) " (${rotation}°)" else "",
    formatFps(fps),
    pixFmt.ifEmpty { null },
    formatBitrate(bitRate).ifEmpty { null },
    listOfNotNull(colorSpace, colorTransfer).distinct().joinToString("/").ifEmpty { null },
).joinToString(" · ")

/** Audio stream details: AAC LC · 2ch · 48 kHz · 128 kbps · jpn */
fun dev.materialffmpeg.preset.AudioStream.detail(): String = listOfNotNull(
    codecName(codec) + (profile?.let { " $it" } ?: ""),
    "${channels}ch",
    "${sampleRate / 1000.0} kHz".replace(".0 ", " "),
    formatBitrate(bitRate).ifEmpty { null },
    language,
).joinToString(" · ")

/** e.g. 1920×1080 · H.264 · 1:00 · 80 MB */
fun MediaInfo.summary(sizeBytes: Long): String = buildList {
    video?.let {
        add("${it.displayWidth}×${it.displayHeight}")
        add(codecName(it.codec) + if (it.isHdr) " HDR" else "")
    } ?: audio.firstOrNull()?.let { add(codecName(it.codec)) }
    if (durationUs > 0) add(formatDuration(durationUs))
    if (sizeBytes > 0) add(formatSize(sizeBytes))
}.joinToString(" · ")

/** For -ss / -to: 1:02:03.5 / 2:03.25 / 3.5 */
fun formatTime(us: Long): String {
    val totalMs = us / 1000
    val h = totalMs / 3_600_000
    val m = totalMs / 60_000 % 60
    val sec = totalMs / 1000 % 60
    val ms = totalMs % 1000
    val frac = if (ms > 0) ".%03d".format(ms).trimEnd('0') else ""
    return when {
        h > 0 -> "%d:%02d:%02d%s".format(h, m, sec, frac)
        m > 0 -> "%d:%02d%s".format(m, sec, frac)
        else -> "$sec$frac"
    }
}

/** Parses ffmpeg time syntax ([[hh:]mm:]ss[.frac]) into microseconds; null if invalid */
fun parseTime(text: String): Long? {
    val parts = text.trim().split(':')
    if (parts.size > 3 || parts.any { it.isEmpty() }) return null
    var seconds = 0.0
    for (p in parts) {
        val n = p.toDoubleOrNull() ?: return null
        if (n < 0) return null
        seconds = seconds * 60 + n
    }
    return (seconds * 1_000_000).toLong()
}
