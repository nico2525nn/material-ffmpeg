package dev.materialffmpeg.engine

import java.io.IOException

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

    /**
     * No progress for idleMs milliseconds (possibly hung). Repeats while stuck.
     * load = CPU cores kept busy since then, or since the previous event: near 0 when waiting for something, about 1 or
     * more when it is just slow.
     */
    data class Stalled(val idleMs: Long, val load: Float) : EngineEvent

    /**
     * The tool exited. returnCode 0 = success, 255 = cancelled (SIGINT).
     * emptyOutput = true means some output got nothing encoded even if the exit code is 0 (treat as failure).
     */
    data class Finished(
        val returnCode: Int,
        val emptyOutput: Boolean = false,
        /**
         * Why it failed, oldest first: FFmpeg's own log lines at error level or worse, plus failures of the engine
         * itself. Taken from the log levels, not guessed from the text. Empty if nothing was reported.
         */
        val errors: List<String> = emptyList(),
    ) : EngineEvent {
        val succeeded get() = returnCode == 0 && !emptyOutput

        /** The engine itself failed (not the tool); the reason is in [errors] */
        val engineFailure get() = returnCode == ENGINE_FAILURE
    }

    /** The engine process died (native crash / forced cancel) */
    data object Crashed : EngineEvent

    /** cancel() came before the tool was started, so it never ran (no output was written) */
    data object CancelledBeforeStart : EngineEvent
}

/**
 * Return code for failures of the engine itself (stdio redirection, an exception thrown by the JNI call).
 * Never returned by ffmpeg / ffprobe, which return 0..255 or a negative AVERROR.
 */
const val ENGINE_FAILURE: Int = Int.MIN_VALUE

/** The engine process did not come up */
class EngineStartException : IOException("the engine did not start")

/** The run took longer than its timeout */
class EngineTimeoutException : IOException("the engine did not finish in time")
