package dev.materialffmpeg.engine

import android.content.Context
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.materialffmpeg.command.CommandLine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList

internal const val TAG = "MffDev"

internal val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** Expands `{cache}` `{files}` and splits the command */
internal fun parse(command: String): Pair<Tool, List<String>> {
    val expanded = command
        .replace("{cache}", context.cacheDir.absolutePath)
        .replace("{files}", context.filesDir.absolutePath)
    val (program, args) = CommandLine.splitProgram(CommandLine.tokenize(expanded))
    return (if (program == "ffprobe") Tool.FFPROBE else Tool.FFMPEG) to args
}

internal data class RunResult(
    val returnCode: Int?,
    val emptyOutput: Boolean,
    val crashed: Boolean,
    val events: List<EngineEvent>,
) {
    val errors get() = events.filterIsInstance<EngineEvent.Finished>().firstOrNull()?.errors.orEmpty()
    val stalls get() = events.filterIsInstance<EngineEvent.Stalled>()
    val stdout get() = events.filterIsInstance<EngineEvent.Log>().filter { it.stream == LogStream.STDOUT }
        .joinToString("\n") { it.line }
    val log get() = events.filterIsInstance<EngineEvent.Log>().joinToString("\n") { it.line }
    val lastProgress get() = events.filterIsInstance<EngineEvent.ProgressUpdate>().lastOrNull()?.progress
}

/** Runs headlessly (foreground = false) and also writes the log to logcat with the MffDev tag */
internal suspend fun run(command: String, stallTimeoutMs: Long = 0, run: EngineRun = EngineRun(), onEvent: (EngineEvent) -> Unit = {}): RunResult {
    val (tool, args) = parse(command)
    Log.i(TAG, "RUN $tool $args")
    val started = System.nanoTime()
    val events = EngineClient.get(context).execute(tool, args, stallTimeoutMs = stallTimeoutMs, foreground = false, run = run)
        .onEach {
            onEvent(it)
            if (it is EngineEvent.Log) Log.i(TAG, it.line)
            if (it is EngineEvent.Stalled) Log.w(TAG, "STALLED ${it.idleMs}ms")
        }
        .toList()
    val finished = events.filterIsInstance<EngineEvent.Finished>().firstOrNull()
    val crashed = events.any { it is EngineEvent.Crashed }
    val empty = finished?.emptyOutput == true
    Log.i(TAG, "FINISHED rc=${finished?.returnCode} empty=$empty crashed=$crashed %.2fs".format((System.nanoTime() - started) / 1e9))
    return RunResult(finished?.returnCode, empty, crashed, events)
}
