package dev.materialffmpeg.engine

enum class Tool(internal val id: Int) {
    FFMPEG(0),
    FFPROBE(1),
}

enum class LogStream(internal val id: Int) {
    STDOUT(1),
    STDERR(2);

    internal companion object {
        fun of(id: Int) = if (id == STDOUT.id) STDOUT else STDERR
    }
}

/** One `-progress` block */
data class Progress(
    val frame: Long,
    val fps: Double,
    val outTimeUs: Long,
    val totalSize: Long,
    /** Speed relative to playback (e.g. 2.5 = 2.5x real time). NaN if unknown */
    val speed: Double,
    val end: Boolean,
)

sealed interface EngineEvent {
    data class Log(val stream: LogStream, val line: String) : EngineEvent
    data class ProgressUpdate(val progress: Progress) : EngineEvent

    /** No progress for idleMs milliseconds (possibly hung). Repeats while stuck */
    data class Stalled(val idleMs: Long) : EngineEvent

    /**
     * The tool exited. returnCode 0 = success, 255 = cancelled (SIGINT).
     * emptyOutput = true means some output got nothing encoded even if the exit code is 0 (treat as failure).
     */
    data class Finished(val returnCode: Int, val emptyOutput: Boolean = false) : EngineEvent {
        val succeeded get() = returnCode == 0 && !emptyOutput
    }

    /** The engine process died (native crash / forced cancel) */
    data object Crashed : EngineEvent
}
