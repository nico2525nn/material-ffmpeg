package dev.materialffmpeg.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.webkit.MimeTypeMap
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.command.CommandTemplate
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.EngineRun
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.VideoEncoder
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The screen a job was started from */
enum class JobKind { BUILDER, COMMAND }

data class InputFile(val uri: Uri, val name: String, val size: Long)

sealed interface JobState {
    data object Idle : JobState

    data class Running(
        val kind: JobKind,
        /** The encoder or program in use; null while preparing or saving */
        val label: String?,
        val hardware: Boolean,
        /** 0..1, or null when unknown (indeterminate) */
        val fraction: Float?,
        val speed: Double,
        val etaSec: Long?,
        val stalled: Boolean,
        /** The encode is done and the output is being copied to Downloads */
        val saving: Boolean = false,
    ) : JobState

    data class Done(
        val kind: JobKind,
        val outputs: List<Uri>,
        val mime: String,
        val inputSize: Long,
        val outputSize: Long,
        val elapsedMs: Long,
        val label: String,
        /** The outputs belong together in a folder (HLS, DASH) and are useless one by one */
        val isSet: Boolean = false,
    ) : JobState

    /** softwareRetry: the HW encoder may be to blame, so the same job can be offered with a SW encoder */
    data class Failed(val kind: JobKind, val message: String, val softwareRetry: SettingsJob? = null) : JobState
}

/** A job of the main screen */
data class SettingsJob(val input: InputFile, val info: MediaInfo, val settings: OutputSettings, val extraArgs: List<String>)

/**
 * Runs the user's jobs one at a time and publishes their state. There is a single instance in the Application,
 * so jobs survive screen recreation. When a HW encoder fails, hangs or gives an empty output, that is reported with
 * an offer to retry on the SW encoder. Jobs pause the HW self-test while they run.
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
            if (interrupted) _state.compareAndSet(JobState.Idle, JobState.Failed(JobKind.BUILDER, context.getString(R.string.error_interrupted)))
        } catch (e: Exception) {
            Log.e(TAG, "could not clean up after the last run", e) // must not keep new jobs from starting
        }
    }
    private var job: Job? = null

    val busy get() = _state.value is JobState.Running

    fun describe(uri: Uri): InputFile = store.describe(uri).let { (name, size) -> InputFile(uri, name, size) }

    /**
     * Runs with the given settings. When the HW decoder may be the reason of a failure, the job runs again with the
     * SW one, which gives the same picture. The encoder is never replaced silently: Failed.softwareRetry offers the SW one.
     */
    fun runSettings(request: SettingsJob) = launchJob(JobKind.BUILDER) {
        val started = SystemClock.elapsedRealtime()
        runSettings(request, started, hardwareDecoding = true) ?: run {
            _log.update { it + context.getString(R.string.log_software_decoding) }
            runSettings(request, started, hardwareDecoding = false)!!
        }
    }

    /** Null when it failed and is worth trying again without the HW decoder */
    private suspend fun runSettings(request: SettingsJob, started: Long, hardwareDecoding: Boolean): JobState? {
        val (input, info, settings, extraArgs) = request
        val spec = builder.build(settings, info, "", "", extraArgs).output
        val encode = settings.video as? VideoSettings.Encode
        val custom = settings.video as? VideoSettings.Custom
        val name = outputFileName(input.name, settings, spec.ext, spec.kind)
        val outUri = store.create(name, spec.mime, spec.kind)
        val built = builder.build(settings, info, input.uri.toString(), outUri.toString(), extraArgs, hardwareDecoding)
        val hardware = encode?.encoder?.hardware == true
        val decodes = built.decoding != CommandBuilder.Decoding.SOFTWARE
        val expected = (settings.endUs ?: info.durationUs) - (settings.startUs ?: 0)
        val label = encode?.encoder?.ffName ?: custom?.encoder ?: "copy"
        val result = discardOnError(outUri, name) {
            execute(JobKind.BUILDER, label, hardware, Tool.FFMPEG, built.args, expectedUs = expected, hardwareDecoder = decodes)
        }
        return when {
            cancelRequested -> {
                if (store.delete(outUri)) JobState.Idle
                else JobState.Failed(JobKind.BUILDER, context.getString(R.string.error_partial_left, name))
            }
            result.partial -> {
                discardOnError(outUri, name) { store.publish(outUri) }
                JobState.Failed(JobKind.BUILDER, result.message)
            }
            result.succeeded -> {
                discardOnError(outUri, name) { store.publish(outUri) }
                JobState.Done(JobKind.BUILDER, listOf(outUri), spec.mime, input.size, store.describe(outUri).second,
                    SystemClock.elapsedRealtime() - started, label)
            }
            else -> {
                val deleted = store.delete(outUri)
                if (deleted && decodes && result.blameHardware) return null
                val message = if (deleted) result.message
                else result.message + "\n" + context.getString(R.string.error_partial_left, name)
                JobState.Failed(JobKind.BUILDER, message, if (hardware && result.blameHardware) request.withSoftwareEncoder() else null)
            }
        }
    }

    /**
     * Command mode. {in} becomes the chosen file and {out.ext} a temporary file in the cache. On success everything
     * the command wrote there is copied to Downloads (Download/MaterialFFmpeg).
     */
    fun runCommand(command: String, input: InputFile?, info: MediaInfo?) = launchJob(JobKind.COMMAND) {
        val template = try {
            CommandTemplate(command)
        } catch (e: CommandLine.ParseException) {
            return@launchJob JobState.Failed(JobKind.COMMAND, context.getString(R.string.unterminated_quote, e.quote.toString()))
        }
        if (template.needsInput && input == null) return@launchJob JobState.Failed(JobKind.COMMAND, context.getString(R.string.error_no_input))
        workDir.mkdirs()
        val base = CommandTemplate.baseName(input?.name ?: "")
        val outputs = mutableListOf<File>()
        val args = template.arguments(input?.uri?.toString()) { ext -> File(workDir, "${base}_${outputs.size + 1}.$ext").also { outputs += it }.absolutePath }

        val program = template.program ?: "ffmpeg"
        val tool = if (program == "ffprobe") Tool.FFPROBE else Tool.FFMPEG
        val started = SystemClock.elapsedRealtime()
        val blocked = LocalNetworkPermission.isMissingFor(context, args)
        // Said in advance as well: waiting for a connection that is blocked does not fail
        if (blocked) _log.update { it + context.getString(R.string.error_local_network) }
        // ffprobe reports no progress
        val result = execute(JobKind.COMMAND, program, false, tool, args, expectedUs = if (tool == Tool.FFMPEG) info?.durationUs ?: 0 else 0)
        if (cancelRequested) return@launchJob JobState.Idle
        if (!result.succeeded && !result.partial) {
            return@launchJob JobState.Failed(JobKind.COMMAND,
                if (blocked) context.getString(R.string.error_local_network) + "\n" + result.message else result.message)
        }

        _state.value = JobState.Running(JobKind.COMMAND, null, false, null, 0.0, null, false, saving = true)
        val size = workDir.walk().filter { it.isFile }.sumOf { it.length() }
        val saved = saveToDownloads(outputs, base) ?: return@launchJob JobState.Idle
        if (result.partial) return@launchJob JobState.Failed(JobKind.COMMAND, result.message)
        JobState.Done(JobKind.COMMAND, saved.uris, outputs.map(::mimeType).distinct().singleOrNull() ?: "*/*", input?.size ?: 0, size,
            SystemClock.elapsedRealtime() - started, program, isSet = saved.isSet)
    }

    private class Saved(val uris: List<Uri>, val isSet: Boolean)

    /**
     * Copies what is in the work directory to Downloads; the placeholders of the command come first in the result.
     * Files written next to them (the segments of HLS and DASH, thumbnails) refer to each other by name, so such a set
     * gets a folder of its own. Null when cancelled; nothing is left then.
     */
    private fun saveToDownloads(outputs: List<File>, base: String): Saved? {
        val files = workDir.walk().filter { it.isFile && it.length() > 0 }.sortedBy { outputs.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }.toList()
        val folder = if (files.all { it in outputs }) null
        else base + "_" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val saved = mutableListOf<Uri>()
        for (f in files) {
            val dir = listOfNotNull(folder, f.parentFile!!.relativeTo(workDir).path.ifEmpty { null }).joinToString("/")
            // Android appends an extension that fits the type, which would break the references inside a set
            val uri = store.createDownload(f.name, if (folder == null) mimeType(f) else "application/octet-stream", dir)
            discardOnError(uri, f.name) {
                if (store.copyFrom(f, uri) { cancelRequested }) store.publish(uri)
            }
            saved += uri
            if (cancelRequested) {
                saved.forEach(store::delete)
                return null
            }
        }
        return Saved(saved, isSet = folder != null)
    }

    private fun mimeType(f: File) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"

    private fun SettingsJob.withSoftwareEncoder(): SettingsJob? {
        val from = settings.video as? VideoSettings.Encode ?: return null
        val software = VideoEncoder.forCodec(from.encoder.codec).firstOrNull { !it.hardware } ?: return null
        return copy(settings = settings.copy(video = CommandBuilder.switchEncoder(from, software, info.video ?: return null)))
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

    private fun launchJob(kind: JobKind, block: suspend () -> JobState) {
        if (busy) return
        cancelRequested = false
        timedOut = false
        _log.value = emptyList()
        _state.value = JobState.Running(kind, null, false, null, 0.0, null, false)
        job = scope.launch {
            _state.value = try {
                recovery.join()
                JobForegroundService.hold(context, onTimeout = { timedOut = true; run?.cancel(TIME_LIMIT_GRACE_MS) }) {
                    try {
                        selfTest.pausedWhile { block() }
                    } finally {
                        workDir.deleteRecursively()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "$kind job failed", e)
                JobState.Failed(kind, context.messageOf(e))
            }
        }
    }

    private class Result(
        val succeeded: Boolean,
        val message: String,
        /** Stopped by the time limit, but what was encoded until then is a complete file */
        val partial: Boolean = false,
        /** The failure can come from the HW codecs (and not from the files) */
        val blameHardware: Boolean = false,
    )

    private suspend fun execute(
        kind: JobKind, label: String, hardware: Boolean, tool: Tool, args: List<String>, expectedUs: Long,
        /** A HW decoder takes part. Like the encoder it can hang or fail */
        hardwareDecoder: Boolean = false,
    ): Result {
        val usesCodecs = hardware || hardwareDecoder
        var finished: EngineEvent.Finished? = null
        var crashed = false
        var hwStalled = false
        var framesSeen = false
        var outTimeUs = 0L
        var finalizing = false
        _state.value = JobState.Running(kind, label, hardware, if (expectedUs > 0) 0f else null, 0.0, null, false)
        val run = EngineRun().also { this.run = it }
        if (cancelRequested || timedOut) run.cancel() // pressed while the job was still preparing
        engine.execute(tool, args, stallTimeoutMs = if (hardware) HW_STALL_MS else SW_STALL_MS, run = run).collect { e ->
            when (e) {
                is EngineEvent.Log -> {
                    _log.update { (it + e.line).takeLast(MAX_LOG) }
                    // +faststart rewrites the whole file at the end, without any progress
                    if ("Starting second pass: moving the moov atom" in e.line) finalizing = true
                }
                is EngineEvent.ProgressUpdate -> {
                    val p = e.progress
                    framesSeen = framesSeen || p.frame > 0
                    outTimeUs = p.outTimeUs
                    val fraction = if (expectedUs > 0) (p.outTimeUs.toFloat() / expectedUs).coerceIn(0f, 1f) else null
                    val eta = if (expectedUs > 0 && p.speed > 0) ((expectedUs - p.outTimeUs) / 1e6 / p.speed).toLong().coerceAtLeast(0) else null
                    _state.update { s -> (s as? JobState.Running)?.copy(fraction = fraction, speed = p.speed.takeIf { !it.isNaN() } ?: 0.0, etaSec = eta, stalled = false) ?: s }
                }
                is EngineEvent.Stalled -> {
                    // A hung HW codec is ended here. Opening a slow input and finishing the file take their time as well,
                    // so those get longer than the middle of the encode
                    val nearEnd = expectedUs > 0 && outTimeUs >= expectedUs - maxOf(2_000_000, expectedUs / 50)
                    val hung = when {
                        hardware -> e.idleMs >= (if (!framesSeen) HW_START_STALL_MS else if (nearEnd) HW_END_STALL_MS else HW_STALL_MS)
                        // A slow SW encoder can take minutes for its first frames. It is only the decoder when nothing computes
                        hardwareDecoder -> e.idleMs >= (if (nearEnd) HW_END_STALL_MS else SW_STALL_MS) && e.load < HUNG_LOAD
                        else -> false
                    }
                    when {
                        finalizing || timedOut -> Unit // after the time limit, the grace period is what ends it
                        hung -> {
                            hwStalled = true
                            run.cancel(graceMs = 0)
                        }
                        else -> _state.update { s -> (s as? JobState.Running)?.copy(stalled = true) ?: s }
                    }
                }
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                EngineEvent.CancelledBeforeStart -> Unit // only after cancel(); the callers check cancelRequested first
            }
        }
        val f = finished
        return when {
            f?.succeeded == true -> Result(true, "") // also when a limit was reached at the last moment
            timedOut -> if (f?.returnCode == EXIT_SIGINT && !f.emptyOutput) Result(false, context.getString(R.string.error_time_limit_saved), partial = true)
            else Result(false, context.getString(R.string.error_time_limit))
            hwStalled -> Result(false, context.getString(R.string.error_hw_not_responding), blameHardware = true)
            crashed || f == null -> Result(false, context.getString(R.string.error_engine_crashed), blameHardware = usesCodecs)
            f.emptyOutput -> Result(false, context.getString(R.string.error_empty_output), blameHardware = usesCodecs)
            // The reason comes from FFmpeg's log levels (error or worse) and the engine, not from guessing at text
            else -> Result(false, summarize(f.errors).ifEmpty {
                context.getString(if (f.engineFailure) R.string.error_engine_crashed else R.string.error_exit_code, f.returnCode)
            }, blameHardware = usesCodecs && f.returnCode !in FILE_ERRORS)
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
        const val HW_START_STALL_MS = 60_000L
        const val HW_END_STALL_MS = 120_000L
        const val SW_STALL_MS = 60_000L
        /** CPU cores in use. Asking a hung decoder for frames over and over takes 0.1 to 0.2; an encoder at work about 1 or more */
        const val HUNG_LOAD = 0.5f
        /** +faststart rewrites the whole file */
        const val TIME_LIMIT_GRACE_MS = 10 * 60_000L
        const val MAX_LOG = 2000
        const val EXIT_SIGINT = 255
        /** AVERROR(EPERM, ENOENT, EIO, EACCES, ENOSPC, EROFS) */
        val FILE_ERRORS = setOf(-1, -2, -5, -13, -28, -30)
        const val FIRST_ERRORS = 4
        const val LAST_ERRORS = 2
        const val TAG = "MffJobs"
    }
}
