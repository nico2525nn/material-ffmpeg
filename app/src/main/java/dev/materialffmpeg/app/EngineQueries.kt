package dev.materialffmpeg.app

import android.content.Context
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.LogStream
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.FfmpegHelp
import dev.materialffmpeg.preset.MediaInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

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
        val run = run(Tool.FFPROBE, MediaInfo.PROBE_ARGS + uri.toString())
        check(run.finished.returnCode == 0) { run.failureMessage() }
        return MediaInfo.parse(run.stdout)
    }

    /** `ffmpeg -encoders` (cached until the app is updated) */
    suspend fun encoders(): List<EncoderEntry> =
        FfmpegHelp.parseEncoders(cachedText("encoders.txt", listOf("-hide_banner", "-encoders"))).also {
            // An empty list means the output format changed, not that the build has no encoders
            check(it.isNotEmpty()) { "could not parse the output of ffmpeg -encoders" }
        }

    /** `ffmpeg -h encoder=name` */
    suspend fun encoderHelp(name: String): EncoderHelp =
        FfmpegHelp.parseEncoderHelp(name, cachedText("encoder-$name.txt", listOf("-hide_banner", "-h", "encoder=$name")))

    private val helpDir by lazy {
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        File(context.filesDir, "ffhelp/$stamp").also { dir ->
            if (!dir.exists()) { dir.parentFile?.deleteRecursively(); dir.mkdirs() }
        }
    }
    private val helpMutex = Mutex()

    private suspend fun cachedText(file: String, args: List<String>): String = helpMutex.withLock {
        val f = File(helpDir, file)
        if (f.exists()) return f.readText()
        val run = run(Tool.FFMPEG, args)
        check(run.finished.returnCode == 0) {
            context.getString(R.string.error_command_failed, "ffmpeg " + args.joinToString(" ")) + "\n" + run.failureMessage()
        }
        run.stdout.also { f.writeText(it) }
    }

    private class Run(val stdout: String, val finished: EngineEvent.Finished) {
        fun failureMessage() = finished.errors.joinToString("\n").ifEmpty { "exit code ${finished.returnCode}" }
    }

    private suspend fun run(tool: Tool, args: List<String>): Run = selfTest.pausedWhile {
        val out = StringBuilder()
        var finished: EngineEvent.Finished? = null
        var crashed = false
        engine.execute(tool, args, withProgress = false, stallTimeoutMs = 0).collect { e ->
            when (e) {
                is EngineEvent.Log -> if (e.stream == LogStream.STDOUT) out.appendLine(e.line)
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                else -> Unit
            }
        }
        val f = finished ?: error(context.getString(R.string.error_engine_crashed) + if (crashed) "" else " (no result)")
        Run(out.toString(), f)
    }
}
