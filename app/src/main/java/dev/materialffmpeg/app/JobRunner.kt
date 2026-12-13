package dev.materialffmpeg.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.webkit.MimeTypeMap
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.FfmpegHelp
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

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
 * Runs jobs one at a time. There is a single instance in the Application, so jobs survive screen recreation.
 * HW failures, hangs and empty outputs are reported with an offer to retry on the SW encoder.
 */
class JobRunner(private val context: Context) {

    private val engine = EngineClient.get(context)
    private val store = MediaStoreOutput(context)
    val hwEncoders = HwEncoderCatalog(context)
    val builder = CommandBuilder(hwEncoders)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow<JobState>(JobState.Idle)
    val state: StateFlow<JobState> = _state.asStateFlow()

    /** Log of the latest job (for the command screen and failures) */
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    @Volatile private var cancelRequested = false
    private var job: Job? = null

    val busy get() = _state.value is JobState.Running

    fun describe(uri: Uri): InputFile = store.describe(uri).let { (name, size) -> InputFile(uri, name, size) }

    /** Gets media info with ffprobe (runs in the engine process) */
    suspend fun probe(uri: Uri): MediaInfo {
        val out = StringBuilder()
        var rc: Int? = null
        val err = StringBuilder()
        engine.execute(Tool.FFPROBE, MediaInfo.PROBE_ARGS + uri.toString(), withProgress = false, stallTimeoutMs = 0)
            .collect { e ->
                when (e) {
                    is EngineEvent.Log -> if (e.stream == dev.materialffmpeg.engine.LogStream.STDOUT) out.appendLine(e.line) else err.appendLine(e.line)
                    is EngineEvent.Finished -> rc = e.returnCode
                    else -> Unit
                }
            }
        check(rc == 0) { err.toString().lines().lastOrNull { it.isNotBlank() }.orEmpty() }
        return MediaInfo.parse(out.toString())
    }

    /**
     * Runs once with the given settings (no automatic HW -> SW fallback).
     * On a HW encoder failure, Failed.retryWithSoftware offers a retry.
     */
    fun runSettings(input: InputFile, info: MediaInfo, settings: OutputSettings, extraArgs: List<String>) = launchJob("ffmpeg") {
        val spec = builder.build(settings, info, "", "", extraArgs).output
        val encode = settings.video as? VideoSettings.Encode
        val custom = settings.video as? VideoSettings.Custom
        val tag = encode?.encoder?.codec?.ffName ?: custom?.encoder
            ?: if (spec.kind == dev.materialffmpeg.preset.MediaKind.AUDIO) "audio" else "remux"
        val name = "${input.name.substringBeforeLast('.')}_$tag.${spec.ext}"
        val started = SystemClock.elapsedRealtime()
        val outUri = store.create(name, spec.mime, spec.kind)
        val args = builder.build(settings, info, input.uri.toString(), outUri.toString(), extraArgs).args
        val hardware = encode?.encoder?.hardware == true
        val expected = (settings.endUs ?: info.durationUs) - (settings.startUs ?: 0)
        val label = encode?.encoder?.ffName ?: custom?.encoder ?: "copy"
        val result = execute("ffmpeg", label, hardware, Tool.FFMPEG, args, expectedUs = expected)
        when {
            cancelRequested -> { store.delete(outUri); JobState.Idle }
            result.succeeded -> {
                store.publish(outUri)
                JobState.Done("ffmpeg", listOf(outUri), spec.mime, input.size, store.describe(outUri).second,
                    SystemClock.elapsedRealtime() - started, label)
            }
            else -> {
                store.delete(outUri)
                JobState.Failed("ffmpeg", result.message, retryWithSoftware = hardware)
            }
        }
    }

    /**
     * Command mode. {in} becomes the chosen file and {out.ext} a temporary file in the cache;
     * on success the outputs are copied to Downloads (Download/MaterialFFmpeg).
     */
    fun runCommand(command: String, input: InputFile?, info: MediaInfo?) = launchJob(COMMAND_JOB) {
        val outDir = File(context.cacheDir, "cmd").apply { deleteRecursively(); mkdirs() }
        val outputs = mutableListOf<File>()
        val expanded = Regex("""\{out\.([A-Za-z0-9]+)\}""").replace(command) { m ->
            File(outDir, "${input?.name?.substringBeforeLast('.') ?: "output"}_${outputs.size + 1}.${m.groupValues[1]}")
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
                store.copyFrom(f, uri)
                store.publish(uri)
            }
        }
        val mime = outputs.firstOrNull()?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.extension) } ?: "*/*"
        JobState.Done(COMMAND_JOB, saved, mime, input?.size ?: 0, outputs.sumOf { it.length() },
            SystemClock.elapsedRealtime() - started, program ?: "ffmpeg")
    }

    fun cancel() {
        cancelRequested = true
        engine.cancel(graceful = true)
    }

    /** Dismisses the result */
    fun dismiss() {
        if (!busy) _state.value = JobState.Idle
    }

    private val _hwTesting = MutableStateFlow(false)
    /** The HW encoder self-test is running */
    val hwTesting: StateFlow<Boolean> = _hwTesting.asStateFlow()

    /**
     * Checks the untested HW encoder combinations by actually encoding one second with each.
     * Results are saved and failed combinations no longer show up in the UI (redone after an OS update).
     */
    fun selfTestHardware() {
        if (_hwTesting.value) return
        val tests = hwEncoders.pendingTests()
        if (tests.isEmpty()) return
        _hwTesting.value = true
        scope.launch {
            try {
                val dir = File(context.cacheDir, "hwtest").apply { mkdirs() }
                for (t in tests) hwEncoders.record(t, runHwTest(t, File(dir, "t.mp4")))
                dir.deleteRecursively()
            } finally {
                _hwTesting.value = false
            }
        }
    }

    private suspend fun runHwTest(t: HwEncoderCatalog.Test, out: File): Boolean {
        out.delete()
        val encoder = VideoEncoder.forCodec(t.codec).first { it.hardware }.ffName
        val args = buildList {
            addAll(listOf("-y", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=30:d=1"))
            addAll(listOf("-vf", if (t.tenBit) "format=p010le" else "format=yuv420p"))
            addAll(listOf("-c:v", encoder, "-codec_name", t.name))
            when (t.mode) {
                RateMode.CQ -> addAll(listOf("-bitrate_mode", "cq", "-global_quality", "75"))
                RateMode.CBR -> addAll(listOf("-bitrate_mode", "cbr", "-b:v", "4000k"))
                else -> addAll(listOf("-bitrate_mode", "vbr", "-b:v", "4000k"))
            }
            if (t.tenBit) addAll(listOf("-profile:v", "main10"))
            addAll(listOf("-operating_rate", "240", "-g", "60"))
            addAll(listOf("-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"))
            addAll(listOf("-f", "mp4", out.absolutePath))
        }
        var ok = false
        var stalled = false
        engine.execute(Tool.FFMPEG, args, withProgress = false, stallTimeoutMs = HW_TEST_STALL_MS).collect { e ->
            when (e) {
                is EngineEvent.Stalled -> { stalled = true; engine.cancel(graceful = false) }
                is EngineEvent.Finished -> ok = e.returnCode == 0 && !e.emptyOutput
                else -> Unit
            }
        }
        return ok && !stalled && out.length() > 0
    }

    // --- Encoders in the build and their options (asked from ffmpeg itself) -------------------

    private val helpDir by lazy {
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        File(context.filesDir, "ffhelp/$stamp").also { dir ->
            if (!dir.exists()) { dir.parentFile?.deleteRecursively(); dir.mkdirs() }
        }
    }
    private val helpMutex = Mutex()

    /** `ffmpeg -encoders` (cached until the app is updated) */
    suspend fun encoders(): List<EncoderEntry> = FfmpegHelp.parseEncoders(cachedText("encoders.txt", listOf("-hide_banner", "-encoders")))

    /** `ffmpeg -h encoder=name` */
    suspend fun encoderHelp(name: String): EncoderHelp =
        FfmpegHelp.parseEncoderHelp(name, cachedText("encoder-$name.txt", listOf("-hide_banner", "-h", "encoder=$name")))

    private suspend fun cachedText(file: String, args: List<String>): String = helpMutex.withLock {
        val f = File(helpDir, file)
        if (f.exists()) return f.readText()
        val out = StringBuilder()
        var rc: Int? = null
        engine.execute(Tool.FFMPEG, args, withProgress = false, stallTimeoutMs = 0).collect { e ->
            when (e) {
                is EngineEvent.Log -> if (e.stream == dev.materialffmpeg.engine.LogStream.STDOUT) out.appendLine(e.line)
                is EngineEvent.Finished -> rc = e.returnCode
                else -> Unit
            }
        }
        check(rc == 0) { context.getString(R.string.error_command_failed, "ffmpeg " + args.joinToString(" ")) }
        out.toString().also { f.writeText(it) }
    }

    fun prewarm() = engine.prewarm()
    fun releasePrewarm() = engine.releasePrewarm()

    private fun launchJob(title: String, block: suspend () -> JobState) {
        if (busy) return
        cancelRequested = false
        _log.value = emptyList()
        _state.value = JobState.Running(title, null, false, null, 0.0, null, false)
        job = scope.launch {
            _state.value = try {
                block()
            } catch (e: Exception) {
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
        engine.execute(tool, args, stallTimeoutMs = if (hardware) HW_STALL_MS else SW_STALL_MS).collect { e ->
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
                    engine.cancel(graceful = false)
                } else {
                    _state.update { s -> (s as? JobState.Running)?.copy(stalled = true) ?: s }
                }
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
            }
        }
        val f = finished
        return when {
            hwStalled -> Result(false, context.getString(R.string.error_hw_not_responding))
            crashed || f == null -> Result(false, context.getString(R.string.error_engine_crashed))
            f.emptyOutput -> Result(false, context.getString(R.string.error_empty_output))
            f.returnCode != 0 -> Result(false, lastErrorLine() ?: context.getString(R.string.error_exit_code, f.returnCode))
            else -> Result(true, "")
        }
    }

    private fun lastErrorLine() = _log.value.lastOrNull {
        it.contains("Error", ignoreCase = true) || it.contains("failed", ignoreCase = true) || it.contains("Invalid")
    }

    private companion object {
        const val HW_STALL_MS = 15_000L
        const val SW_STALL_MS = 60_000L
        const val HW_TEST_STALL_MS = 10_000L
        const val MAX_LOG = 2000
    }
}
