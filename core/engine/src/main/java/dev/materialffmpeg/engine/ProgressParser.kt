package dev.materialffmpeg.engine

/**
 * `ffmpeg -progress` の key=value 出力をブロック単位で [Progress] に変換する。
 * ブロックは `progress=continue` または `progress=end` で終わる。
 */
internal class ProgressParser(private val onBlock: (Progress) -> Unit) {
    private val values = HashMap<String, String>()

    fun feed(line: String) {
        val eq = line.indexOf('=')
        if (eq <= 0) return
        val key = line.substring(0, eq).trim()
        val value = line.substring(eq + 1).trim()
        if (key != "progress") {
            values[key] = value
            return
        }
        onBlock(
            Progress(
                frame = values["frame"]?.toLongOrNull() ?: 0L,
                fps = values["fps"]?.toDoubleOrNull() ?: 0.0,
                // out_time_ms も実際はマイクロ秒 (FFmpeg の歴史的経緯)
                outTimeUs = (values["out_time_us"] ?: values["out_time_ms"])?.toLongOrNull() ?: 0L,
                totalSize = values["total_size"]?.toLongOrNull() ?: 0L,
                speed = values["speed"]?.removeSuffix("x")?.trim()?.toDoubleOrNull() ?: Double.NaN,
                end = value == "end",
            ),
        )
        values.clear()
    }
}
