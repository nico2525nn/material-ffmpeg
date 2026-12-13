package dev.materialffmpeg.engine

/**
 * Converts the key=value output of `ffmpeg -progress` into [Progress], one block at a time.
 * A block ends with `progress=continue` or `progress=end`.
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
                // out_time_ms is actually microseconds too (a historical quirk of FFmpeg)
                outTimeUs = (values["out_time_us"] ?: values["out_time_ms"])?.toLongOrNull() ?: 0L,
                totalSize = values["total_size"]?.toLongOrNull() ?: 0L,
                speed = values["speed"]?.removeSuffix("x")?.trim()?.toDoubleOrNull() ?: Double.NaN,
                end = value == "end",
            ),
        )
        values.clear()
    }
}
