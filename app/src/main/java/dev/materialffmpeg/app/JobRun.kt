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
import dev.materialffmpeg.preset.Problem
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One job, from preparing to the saved output. When a HW encoder fails, hangs or gives an empty output, that is reported
 * with an offer to retry on the SW encoder.
 */
class JobRun(
    private val context: Context,
    private val engine: EngineClient,
    private val builder: CommandBuilder,
    private val probe: suspend (Uri) -> MediaInfo,
    private val request: JobRequest,
    private val update: ((JobState.Running) -> JobState.Running) -> Unit,
    private val log: (String) -> Unit,
) {
    private val store = MediaStoreOutput(context)

    @Volatile var cancelRequested = false
        private set
    @Volatile private var timedOut = false
    @Volatile private var run: EngineRun? = null
    @Volatile private var probing: Job? = null
    private var pipeline: Pipeline? = null

    /** Outputs of the command mode until they are copied. Deleted after each job, so leftovers mean an interrupted one */
    private val workDir = workDir(context)

    /** The result, Waiting when the time limit came before it began, or null when it was cancelled and nothing is left of it */
    suspend fun execute(): JobState? = try {
        when (request) {
            is SettingsJob -> runSettings(request)
            is CommandJob -> runCommand(request)
        }
    } finally {
        workDir.deleteRecursively()
    }

    fun cancel() {
        cancelRequested = true // first: execute() reads it after publishing its run, so one of the two sees the other
        probing?.cancel()
        run?.cancel()
    }

    /** Lets FFmpeg finish the file with what it has */
    fun stopForTimeLimit() {
        timedOut = true
        probing?.cancel()
        run?.cancel(TIME_LIMIT_GRACE_MS)
    }

    /** Null when stopped meanwhile */
    private suspend fun infoOf(input: InputFile): MediaInfo? = coroutineScope {
        val info = async { probe(input.uri) }
        probing = info
        if (cancelRequested || timedOut) info.cancel()
        try {
            info.await()
        } catch (e: CancellationException) {
            ensureActive() // unless this job itself is cancelled
            null
        } finally {
            probing = null
        }
    }

    /** Nothing was done yet, so after a time limit the job just waits again */
    private fun stopped() = if (cancelRequested) null else JobState.Waiting

    /**
     * Runs with the given settings. When the HW decoder may be the reason of a failure, the job runs again with the
     * SW one, which gives the same picture. The encoder is never replaced silently: Failed.softwareRetry offers the SW one.
     */
    private suspend fun runSettings(request: SettingsJob): JobState? {
        val started = SystemClock.elapsedRealtime()
        val info = request.info ?: infoOf(request.input) ?: return stopped()
        val settings = if (request.info != null) request.settings else builder.adapt(request.settings, info, request.forSong)
        val job = request.copy(info = info, settings = settings)
        val plan = builder.build(settings, info, "", "", request.extraArgs)
        if (plan.problems.isNotEmpty()) {
            val hardware = plan.problems.any { it is Problem.NoHardwareEncoder || it is Problem.TenBitNeedsDirect }
            return JobState.Failed(plan.problems.joinToString("\n", transform = context::textOf), if (hardware) job.withSoftwareEncoder(info) else null)
        }
        if (cancelRequested || timedOut) return stopped()
        // The screen showed them only for the file the settings were made for
        if (request.info == null) plan.notes.forEach { log(context.textOf(it)) }
        return when (val first = attempt(job, info, started, hardwareDecoding = true)) {
            Attempt.RetryInSoftware -> {
                log(context.getString(R.string.log_software_decoding))
                (attempt(job, info, started, hardwareDecoding = false) as Attempt.Ended).state
            }
            is Attempt.Ended -> first.state
        }
    }

    private sealed interface Attempt {
        class Ended(val state: JobState?) : Attempt
        /** It failed and is worth trying again without the HW decoder */
        data object RetryInSoftware : Attempt
    }

    private suspend fun attempt(request: SettingsJob, info: MediaInfo, started: Long, hardwareDecoding: Boolean): Attempt {
        val (input, _, settings, extraArgs) = request
        val container = settings.container
        val encode = settings.video as? VideoSettings.Encode
        val custom = settings.video as? VideoSettings.Custom
        val name = outputFileName(input.name, settings, container.ext, container.kind)
        val outUri = store.create(name, container.mime, container.kind)
        val built = builder.build(settings, info, input.uri.toString(), outUri.toString(), extraArgs, hardwareDecoding)
        val hardware = encode?.encoder?.hardware == true
        val decodes = built.decoding != CommandBuilder.Decoding.SOFTWARE
        val end = settings.endUs?.let { if (info.durationUs > 0) minOf(it, info.durationUs) else it } ?: info.durationUs
        val expected = (end - (settings.startUs ?: 0)).coerceAtLeast(0)
        val label = encode?.encoder?.ffName ?: custom?.encoder ?: "copy"
        val result = discardOnError(outUri, name) {
            execute(label, hardware, Tool.FFMPEG, built.args, expectedUs = expected, hardwareDecoder = decodes)
        }
        return Attempt.Ended(when {
            cancelRequested -> {
                if (store.delete(outUri)) null
                else JobState.Failed(context.getString(R.string.error_partial_left, name))
            }
            result.partial -> {
                discardOnError(outUri, name) { store.publish(outUri) }
                JobState.Failed(result.message, partial = true)
            }
            result.succeeded -> {
                discardOnError(outUri, name) { store.publish(outUri) }
                JobState.Done(listOf(outUri), container.mime, input.size, store.describe(outUri).second, SystemClock.elapsedRealtime() - started, pipeline = pipeline)
            }
            else -> {
                val deleted = store.delete(outUri)
                if (deleted && result.notStarted) return Attempt.Ended(JobState.Waiting)
                val softwareDecoding = decodes && builder.build(settings, info, "", "", extraArgs, hardwareDecoding = false).problems.isEmpty()
                if (deleted && softwareDecoding && result.blameHardware) return Attempt.RetryInSoftware
                val message = if (deleted) result.message
                else result.message + "\n" + context.getString(R.string.error_partial_left, name)
                JobState.Failed(message, if (hardware && result.blameHardware) request.withSoftwareEncoder(info) else null)
            }
        })
    }

    /**
     * Command mode. {in} becomes the chosen file and {out.ext} a temporary file in the cache. On success everything
     * the command wrote there is copied to Downloads (Download/MaterialFFmpeg).
     */
    private suspend fun runCommand(request: CommandJob): JobState? {
        val input = request.input
        val template = try {
            CommandTemplate(request.command)
        } catch (e: CommandLine.ParseException) {
            return JobState.Failed(context.getString(R.string.unterminated_quote, e.quote.toString()))
        }
        if (template.needsInput && input == null) return JobState.Failed(context.getString(R.string.error_no_input))
        workDir.mkdirs()
        val base = CommandTemplate.baseName(input?.name ?: "")
        val outputs = mutableListOf<File>()
        val args = template.arguments(input?.uri?.toString()) { ext -> File(workDir, "${base}_${outputs.size + 1}.$ext").also { outputs += it }.absolutePath }

        val program = template.program ?: "ffmpeg"
        val tool = if (program == "ffprobe") Tool.FFPROBE else Tool.FFMPEG
        val started = SystemClock.elapsedRealtime()
        val blocked = LocalNetworkPermission.isMissingFor(context, args)
        // Said in advance as well: waiting for a connection that is blocked does not fail
        if (blocked) log(context.getString(R.string.error_local_network))
        // ffprobe reports no progress
        val duration = if (tool == Tool.FFMPEG && template.needsInput) durationUs(request) else 0
        if (cancelRequested || timedOut) return stopped()
        val result = execute(program, false, tool, args, expectedUs = duration)
        if (cancelRequested) return null
        if (result.notStarted) return JobState.Waiting
        if (!result.succeeded && !result.partial) {
            return JobState.Failed(
                if (blocked) context.getString(R.string.error_local_network) + "\n" + result.message else result.message)
        }

        update { JobState.Running(saving = true) }
        val size = workDir.walk().filter { it.isFile }.sumOf { it.length() }
        val saved = saveToDownloads(outputs, base) ?: return null
        if (result.partial) return JobState.Failed(result.message, partial = true)
        return JobState.Done(saved.uris, outputs.map(::mimeType).distinct().singleOrNull() ?: "*/*", input?.size ?: 0, size,
            SystemClock.elapsedRealtime() - started, isSet = saved.isSet, pipeline = pipeline)
    }

    /** Only for the progress, so the command also runs with an input ffprobe cannot read */
    private suspend fun durationUs(request: CommandJob): Long {
        val input = request.input ?: return 0
        return try {
            (request.info ?: infoOf(input))?.durationUs ?: 0
        } catch (e: IOException) {
            Log.w(TAG, "no duration of ${input.uri}", e)
            0
        } catch (e: IllegalStateException) { // refused by ffprobe
            Log.w(TAG, "no duration of ${input.uri}", e)
            0
        }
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

    private fun SettingsJob.withSoftwareEncoder(info: MediaInfo): SettingsJob? {
        val from = settings.video as? VideoSettings.Encode ?: return null
        val software = VideoEncoder.forCodec(from.encoder.codec).firstOrNull { !it.hardware } ?: return null
        return copy(settings = settings.copy(video = CommandBuilder.switchEncoder(from, software, info.video ?: return null)))
    }

    private class Result(
        val succeeded: Boolean,
        val message: String,
        /** Stopped by the time limit, but what was encoded until then is a complete file */
        val partial: Boolean = false,
        /** The time limit came before the engine began */
        val notStarted: Boolean = false,
        /** The failure can come from the HW codecs (and not from the files) */
        val blameHardware: Boolean = false,
    )

    private suspend fun execute(
        label: String, hardware: Boolean, tool: Tool, args: List<String>, expectedUs: Long,
        /** A HW decoder takes part. Like the encoder it can hang or fail */
        hardwareDecoder: Boolean = false,
    ): Result {
        val usesCodecs = hardware || hardwareDecoder
        var finished: EngineEvent.Finished? = null
        var crashed = false
        var notStarted = false
        var hwStalled = false
        var framesSeen = false
        var outTimeUs = 0L
        var finalizing = false
        pipeline = null
        update { JobState.Running(label, fraction = if (expectedUs > 0) 0f else null) }
        val run = EngineRun().also { this.run = it }
        if (cancelRequested || timedOut) run.cancel() // pressed while the job was still preparing
        engine.execute(tool, args, stallTimeoutMs = if (hardware) HW_STALL_MS else SW_STALL_MS, run = run).collect { e ->
            when (e) {
                is EngineEvent.Log -> {
                    log(e.line)
                    // Of several videos in a command, the one that uses hardware is worth showing
                    if (pipeline?.usesHardware != true) Pipeline.actual(e.line, args, ::hasHardware)?.let { p ->
                        pipeline = p
                        update { it.copy(pipeline = p) }
                    }
                    // +faststart rewrites the whole file at the end, without any progress
                    if ("Starting second pass: moving the moov atom" in e.line) finalizing = true
                }
                is EngineEvent.ProgressUpdate -> {
                    val p = e.progress
                    framesSeen = framesSeen || p.frame > 0
                    outTimeUs = p.outTimeUs
                    val fraction = if (expectedUs > 0) (p.outTimeUs.toFloat() / expectedUs).coerceIn(0f, 1f) else null
                    val eta = if (expectedUs > 0 && p.speed > 0) ((expectedUs - p.outTimeUs) / 1e6 / p.speed).toLong().coerceAtLeast(0) else null
                    update { it.copy(fraction = fraction, speed = p.speed.takeIf { s -> !s.isNaN() } ?: 0.0, etaSec = eta, stalled = false) }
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
                        else -> update { it.copy(stalled = true) }
                    }
                }
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                EngineEvent.CancelledBeforeStart -> notStarted = true // only after cancel(); the callers check cancelRequested first
            }
        }
        val f = finished
        return when {
            f?.succeeded == true -> Result(true, "") // also when a limit was reached at the last moment
            timedOut && notStarted -> Result(false, context.getString(R.string.error_time_limit), notStarted = true)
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

    private fun hasHardware(codec: VideoCodec, encoder: Boolean) = if (encoder) builder.hardwareEncoder(codec) != null else builder.hasDecoder(codec)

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

    companion object {
        fun workDir(context: Context) = File(context.cacheDir, "job")

        private const val HW_STALL_MS = 15_000L
        private const val HW_START_STALL_MS = 60_000L
        private const val HW_END_STALL_MS = 120_000L
        private const val SW_STALL_MS = 60_000L
        /** CPU cores in use. Asking a hung decoder for frames over and over takes 0.1 to 0.2; an encoder at work about 1 or more */
        private const val HUNG_LOAD = 0.5f
        /** +faststart rewrites the whole file */
        private const val TIME_LIMIT_GRACE_MS = 10 * 60_000L
        private const val EXIT_SIGINT = 255
        /** AVERROR(EPERM, ENOENT, EIO, EACCES, ENOSPC, EROFS) */
        private val FILE_ERRORS = setOf(-1, -2, -5, -13, -28, -30)
        private const val FIRST_ERRORS = 4
        private const val LAST_ERRORS = 2
        private const val TAG = "MffJobs"
    }
}
