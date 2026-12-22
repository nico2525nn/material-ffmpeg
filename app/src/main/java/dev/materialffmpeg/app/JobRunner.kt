package dev.materialffmpeg.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.webkit.MimeTypeMap
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.EngineRun
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** Title of jobs started from the command screen */
const val COMMAND_JOB = "command"

data class InputFile(val uri: Uri, val name: String, val size: Long)

sealed interface JobState {
    data object Idle : JobState

    data class Running(
        val title: String,
        /** The encoder or program in use; null while preparing */
        val label: String?,
        val hardware: Boolean,
        /** 0..1, or null when unknown (indeterminate) */
        val fraction: Float?,
        val speed: Double,
        val etaSec: Long?,
        val stalled: Boolean,
    ) : JobState

    data class Done(
        val title: String,
        val outputs: List<Uri>,
        val mime: String,
        val inputSize: Long,
        val outputSize: Long,
        val elapsedMs: Long,
        val label: String,
    ) : JobState

    /** retryWithSoftware: failed on a HW encoder, so a retry with the SW encoder can be offered */
    data class Failed(val title: String, val message: String, val retryWithSoftware: Boolean = false) : JobState
}

/**
 * Runs the user's jobs one at a time and publishes their state. There is a single instance in the Application,
 * so jobs survive screen recreation. HW failures, hangs and empty outputs are reported with an offer to retry
 * on the SW encoder. Jobs pause the HW self-test while they run.
 */
class JobRunner(
    private val context: Context,
    private val engine: EngineClient,
    val builder: CommandBuilder,
    private val selfTest: HwSelfTest,
    private val scope: CoroutineScope,
) {
    private val store = MediaStoreOutput(context)

    private val _state = MutableStateFlow<JobState>(JobState.Idle)
    val state: StateFlow<JobState> = _state.asStateFlow()

    /** Log of the latest job (for the command screen and failures) */
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    @Volatile private var cancelRequested = false
    @Volatile private var run: EngineRun? = null
    @Volatile private var timedOut = false

    /** Outputs of the command mode until they are copied. Deleted after each job, so leftovers mean an interrupted one */
    private val workDir = File(context.cacheDir, "job")

    /**
     * Cleans up after a job that died with the app (crash, force stop). No job of this app can be running yet: the
     * engine does not outlive the process that started it.
     */
    private val recovery = scope.launch(Dispatchers.IO) {
        try {
            File(context.cacheDir, "cmd").deleteRecursively() // used until 0.2.1, which never emptied it
            val interrupted = store.deletePending() > 0 || workDir.exists()
            workDir.deleteRecursively()
            if (interrupted) _state.compareAndSet(JobState.Idle, JobState.Failed("ffmpeg", context.getString(R.string.error_interrupted)))
        } catch (e: Exception) {
            Log.e(TAG, "could not clean up after the last run", e) // must not keep new jobs from starting
        }
    }
    private var job: Job? = null

    val busy get() = _state.value is JobState.Running

    fun describe(uri: Uri): InputFile = store.describe(uri).let { (name, size) -> InputFile(uri, name, size) }

    /**
     * Runs once with the given settings (no automatic HW -> SW fallback).
     * On a HW encoder failure, Failed.retryWithSoftware offers a retry.
     */
    fun runSettings(input: InputFile, info: MediaInfo, settings: OutputSettings, extraArgs: List<String>) = launchJob("ffmpeg") {
        val spec = builder.build(settings, info, "", "", extraArgs).output
        val encode = settings.video as? VideoSettings.Encode
        val custom = settings.video as? VideoSettings.Custom
        val name = outputFileName(input.name, settings, spec.ext, spec.kind)
        val started = SystemClock.elapsedRealtime()
        val outUri = store.create(name, spec.mime, spec.kind)
        val args = builder.build(settings, info, input.uri.toString(), outUri.toString(), extraArgs).args
        val hardware = encode?.encoder?.hardware == true
        val expected = (settings.endUs ?: info.durationUs) - (settings.startUs ?: 0)
        val label = encode?.encoder?.ffName ?: custom?.encoder ?: "copy"
        val result = discardOnError(outUri, name) {
            execute("ffmpeg", label, hardware, Tool.FFMPEG, args, expectedUs = expected)
        }
        when {
            cancelRequested -> {
                if (store.delete(outUri)) JobState.Idle
                else JobState.Failed("ffmpeg", context.getString(R.string.error_partial_left, name))
            }
            result.succeeded -> {
                discardOnError(outUri, name) { store.publish(outUri) }
                JobState.Done("ffmpeg", listOf(outUri), spec.mime, input.size, store.describe(outUri).second,
                    SystemClock.elapsedRealtime() - started, label)
            }
            else -> {
                val message = if (store.delete(outUri)) result.message
                else result.message + "\n" + context.getString(R.string.error_partial_left, name)
                JobState.Failed("ffmpeg", message, retryWithSoftware = hardware)
            }
        }
    }

    /**
     * Command mode. {in} becomes the chosen file and {out.ext} a temporary file in the cache;
     * on success the outputs are copied to Downloads (Download/MaterialFFmpeg).
     */
    fun runCommand(command: String, input: InputFile?, info: MediaInfo?) = launchJob(COMMAND_JOB) {
        workDir.mkdirs()
        val outputs = mutableListOf<File>()
        val expanded = Regex("""\{out\.([A-Za-z0-9]+)\}""").replace(command) { m ->
            File(workDir, "${input?.name?.substringBeforeLast('.') ?: "output"}_${outputs.size + 1}.${m.groupValues[1]}")
                .also { outputs += it }.absolutePath
        }.let { if (input != null) it.replace("{in}", input.uri.toString()) else it }

        val (program, args) = try {
            CommandLine.splitProgram(CommandLine.tokenize(expanded))
        } catch (e: CommandLine.ParseException) {
            return@launchJob JobState.Failed(COMMAND_JOB, context.getString(R.string.unterminated_quote, e.quote.toString()))
        }
        val tool = if (program == "ffprobe") Tool.FFPROBE else Tool.FFMPEG
        val started = SystemClock.elapsedRealtime()
        val result = execute(COMMAND_JOB, program ?: "ffmpeg", false, tool, args, expectedUs = info?.durationUs ?: 0)
        if (cancelRequested) return@launchJob JobState.Idle
        if (!result.succeeded) return@launchJob JobState.Failed(COMMAND_JOB, result.message)

        val saved = outputs.filter { it.exists() && it.length() > 0 }.map { f ->
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension) ?: "application/octet-stream"
            store.createDownload(f.name, mime).also { uri ->
                discardOnError(uri, f.name) {
                    store.copyFrom(f, uri)
                    store.publish(uri)
                }
            }
        }
        val mime = outputs.firstOrNull()?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.extension) } ?: "*/*"
        JobState.Done(COMMAND_JOB, saved, mime, input?.size ?: 0, outputs.sumOf { it.length() },
            SystemClock.elapsedRealtime() - started, program ?: "ffmpeg")
    }

    fun cancel() {
        if (!busy) return
        cancelRequested = true // first: execute() reads it after publishing its run, so one of the two sees the other
        run?.cancel()
    }

    /** Dismisses the result */
    fun dismiss() {
        if (!busy) _state.value = JobState.Idle
    }

    private fun launchJob(title: String, block: suspend () -> JobState) {
        if (busy) return
        cancelRequested = false
        timedOut = false
        _log.value = emptyList()
        _state.value = JobState.Running(title, null, false, null, 0.0, null, false)
        job = scope.launch {
            _state.value = try {
                recovery.join()
                JobForegroundService.hold(context, onTimeout = { timedOut = true; run?.cancel() }) {
                    try {
                        selfTest.pausedWhile { block() }
                    } finally {
                        workDir.deleteRecursively()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "job \"$title\" failed", e)
                JobState.Failed(title, e.message ?: e.toString())
            }
        }
    }

    private class Result(val succeeded: Boolean, val message: String)

    private suspend fun execute(
        title: String, label: String, hardware: Boolean, tool: Tool, args: List<String>, expectedUs: Long,
    ): Result {
        var finished: EngineEvent.Finished? = null
        var crashed = false
        var hwStalled = false
        _state.value = JobState.Running(title, label, hardware, if (expectedUs > 0) 0f else null, 0.0, null, false)
        val run = EngineRun().also { this.run = it }
        if (cancelRequested || timedOut) run.cancel() // pressed while the job was still preparing
        engine.execute(tool, args, stallTimeoutMs = if (hardware) HW_STALL_MS else SW_STALL_MS, run = run).collect { e ->
            when (e) {
                is EngineEvent.Log -> _log.update { (it + e.line).takeLast(MAX_LOG) }
                is EngineEvent.ProgressUpdate -> {
                    val p = e.progress
                    val fraction = if (expectedUs > 0) (p.outTimeUs.toFloat() / expectedUs).coerceIn(0f, 1f) else null
                    val eta = if (expectedUs > 0 && p.speed > 0) ((expectedUs - p.outTimeUs) / 1e6 / p.speed).toLong().coerceAtLeast(0) else null
                    _state.update { s -> (s as? JobState.Running)?.copy(fraction = fraction, speed = p.speed.takeIf { !it.isNaN() } ?: 0.0, etaSec = eta, stalled = false) ?: s }
                }
                is EngineEvent.Stalled -> if (hardware) {
                    // HW encoder hung: stop (the user decides whether to retry on SW)
                    hwStalled = true
                    run.cancel(graceful = false)
                } else {
                    _state.update { s -> (s as? JobState.Running)?.copy(stalled = true) ?: s }
                }
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                EngineEvent.CancelledBeforeStart -> Unit // only after cancel(); the callers check cancelRequested first
            }
        }
        val f = finished
        return when {
            timedOut -> Result(false, context.getString(R.string.error_time_limit))
            hwStalled -> Result(false, context.getString(R.string.error_hw_not_responding))
            crashed || f == null -> Result(false, context.getString(R.string.error_engine_crashed))
            f.emptyOutput -> Result(false, context.getString(R.string.error_empty_output))
            // The reason comes from FFmpeg's log levels (error or worse) and the engine, not from guessing at text
            !f.succeeded -> Result(false, summarize(f.errors).ifEmpty {
                context.getString(if (f.engineFailure) R.string.error_engine_crashed else R.string.error_exit_code, f.returnCode)
            })
            else -> Result(true, "")
        }
    }

    /** The cause comes first and its consequences last, so long lists are cut in the middle */
    private fun summarize(errors: List<String>): String =
        (if (errors.size <= FIRST_ERRORS + LAST_ERRORS) errors
        else errors.take(FIRST_ERRORS) + "…" + errors.takeLast(LAST_ERRORS)).joinToString("\n")

    /** Runs [block] on a pending output. If it throws, the output is deleted, or the message says it was left behind */
    private inline fun <T> discardOnError(uri: Uri, name: String, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        val deleted = try {
            store.delete(uri)
        } catch (d: Exception) {
            e.addSuppressed(d) // the original failure stays the one to report
            false
        }
        if (deleted) throw e
        throw IOException((e.message ?: e.toString()) + "\n" + context.getString(R.string.error_partial_left, name), e)
    }

    private companion object {
        const val HW_STALL_MS = 15_000L
        const val SW_STALL_MS = 60_000L
        const val MAX_LOG = 2000
        const val FIRST_ERRORS = 4
        const val LAST_ERRORS = 2
        const val TAG = "MffJobs"
    }
}
