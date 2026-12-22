package dev.materialffmpeg.app

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.EngineTimeoutException
import dev.materialffmpeg.engine.LogStream
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.FfmpegHelp
import dev.materialffmpeg.preset.MediaInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/**
 * Short runs of ffprobe / ffmpeg whose output the UI waits for: media info, and the encoders in the build
 * with their options. They pause the HW self-test so the user never waits behind it.
 */
class EngineQueries(
    private val context: Context,
    private val engine: EngineClient,
    private val selfTest: HwSelfTest,
) {
    /** Gets media info with ffprobe */
    suspend fun probe(uri: android.net.Uri): MediaInfo {
        val run = run(Tool.FFPROBE, MediaInfo.PROBE_ARGS + uri.toString(), PROBE_TIMEOUT_MS, R.string.error_timeout_file)
        check(run.finished.returnCode == 0) { failureMessage(run) }
        return MediaInfo.parse(run.stdout)
    }

    /** `ffmpeg -encoders` (cached until the app is updated) */
    suspend fun encoders(): List<EncoderEntry> = cached("encoders.txt", listOf("-hide_banner", "-encoders")) { text ->
        // An empty list means the output could not be parsed, not that the build has no encoders
        FfmpegHelp.parseEncoders(text).also { check(it.isNotEmpty()) { context.getString(R.string.error_command_failed, "ffmpeg -encoders") } }
    }

    /** `ffmpeg -h encoder=name` */
    suspend fun encoderHelp(name: String): EncoderHelp =
        cached("encoder-$name.txt", listOf("-hide_banner", "-h", "encoder=$name")) { FfmpegHelp.parseEncoderHelp(name, it) }

    private val helpDir by lazy {
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        File(context.filesDir, "ffhelp/$stamp").also { dir ->
            if (!dir.exists()) { dir.parentFile?.deleteRecursively(); dir.mkdirs() }
        }
    }
    private val helpMutex = Mutex()

    /** The output is saved only once [parse] accepted it, so a bad one is not repeated until the next update */
    private suspend fun <T> cached(file: String, args: List<String>, parse: (String) -> T): T = helpMutex.withLock {
        val f = File(helpDir, file)
        if (f.exists()) return parse(f.readText())
        val run = run(Tool.FFMPEG, args, HELP_TIMEOUT_MS, R.string.error_timeout)
        check(run.finished.returnCode == 0) {
            context.getString(R.string.error_command_failed, "ffmpeg " + args.joinToString(" ")) + "\n" + failureMessage(run)
        }
        val result = parse(run.stdout)
        val tmp = File(helpDir, "$file.tmp")
        tmp.writeText(run.stdout)
        if (!tmp.renameTo(f)) Log.w("MffQueries", "cannot save $f") // only costs another run next time
        result
    }

    private class Run(val stdout: String, val finished: EngineEvent.Finished)

    private fun failureMessage(run: Run) =
        run.finished.errors.joinToString("\n").ifEmpty { context.getString(R.string.error_exit_code, run.finished.returnCode) }

    /** The timeout matters because the engine is blocked for everything else until the tool ends */
    private suspend fun run(tool: Tool, args: List<String>, timeoutMs: Long, @StringRes timeoutMessage: Int): Run = selfTest.pausedWhile {
        val out = StringBuilder()
        var finished: EngineEvent.Finished? = null
        try {
            engine.execute(tool, args, withProgress = false, stallTimeoutMs = 0, timeoutMs = timeoutMs).collect { e ->
                when (e) {
                    is EngineEvent.Log -> if (e.stream == LogStream.STDOUT) out.appendLine(e.line)
                    is EngineEvent.Finished -> finished = e
                    else -> Unit
                }
            }
        } catch (e: EngineTimeoutException) {
            throw IOException(context.getString(timeoutMessage), e)
        }
        Run(out.toString(), finished ?: throw IOException(context.getString(R.string.error_engine_crashed)))
    }

    private companion object {
        /** Inputs from a cloud provider are downloaded first */
        const val PROBE_TIMEOUT_MS = 90_000L
        const val HELP_TIMEOUT_MS = 30_000L
    }
}
