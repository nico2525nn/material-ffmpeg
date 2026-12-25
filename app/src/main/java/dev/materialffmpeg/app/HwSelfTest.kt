package dev.materialffmpeg.app

import android.content.Context
import android.util.Log
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.EngineRun
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Checks the untested HW encoder combinations by actually encoding one second with each, in the background.
 *
 * The engine runs one tool at a time, and the self-test must never make the user wait. Anything the user is
 * waiting for (probing a file, loading encoder help, a job) runs inside [pausedWhile]: the test in flight is
 * cancelled (its result is not recorded, so it is tried again) and the remaining tests resume afterwards.
 */
class HwSelfTest(
    private val context: Context,
    private val engine: EngineClient,
    private val catalog: HwEncoderCatalog,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var job: Job? = null
    /** Number of [pausedWhile] blocks running; the self-test only runs while this is 0 */
    private var holds = 0
    /** start() was asked for and the pending tests have not all finished yet */
    private var wanted = false

    private val _running = MutableStateFlow(false)
    /** A test is running right now (false while paused) */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Runs the pending tests (no-op when there are none, or when already running / paused) */
    fun start() {
        synchronized(lock) {
            wanted = true
            if (holds > 0 || job?.isActive == true) return
            if (catalog.pendingTests().isEmpty()) { wanted = false; return }
            val previous = job
            job = scope.launch {
                previous?.join() // a cancelled one may still be cleaning up
                runAll(catalog.pendingTests())
            }
        }
    }

    /** Stops until the next [start]. In the background Android may freeze the app, which looks like a hung encoder */
    fun stop() {
        synchronized(lock) { wanted = false; job }?.cancel()
    }

    /** Runs [block] with the engine to itself: the self-test pauses before and resumes after */
    suspend fun <T> pausedWhile(block: suspend () -> T): T {
        val inFlight = synchronized(lock) { holds++; job }
        try {
            inFlight?.cancelAndJoin()
            return block()
        } finally {
            val resume = synchronized(lock) { --holds == 0 && wanted }
            if (resume) start()
        }
    }

    private suspend fun runAll(tests: List<HwEncoderCatalog.Test>) {
        _running.value = true
        val dir = File(context.cacheDir, "hwtest").apply { mkdirs() }
        try {
            for (t in tests) {
                val out = File(dir, "t.mp4")
                val args = if (t.mode != null) encodeArgs(t, t.mode) else directArgs(t, dir) ?: continue
                // A failure hides the combination until the next update, so one hiccup of the codec is not enough:
                // it has to fail twice in a row
                catalog.record(t, runOne(t, args, out) || runOne(t, args, out))
            }
            synchronized(lock) { wanted = false }
        } catch (e: CancellationException) {
            throw e // paused: the remaining tests run on resume
        } catch (e: Exception) {
            // The engine itself is unusable (bind failure etc.). Nothing is recorded,
            // so the remaining combinations are tried again later instead of being marked as failed
            Log.e(TAG, "HW self-test aborted", e)
            synchronized(lock) { wanted = false }
        } finally {
            dir.deleteRecursively()
            _running.value = false
        }
    }

    private fun encodeArgs(t: HwEncoderCatalog.Test, mode: RateMode) = listOf(
        "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=30:d=1", "-vf", "format=yuv420p,$BT709",
    ) + encoderArgs(t, mode)

    /**
     * A decoder draws into the input surface of the encoder, as with [CommandBuilder.Decoding.DIRECT].
     * The input is made here, in the size that matters most. Null when no rate control of the encoder works or the
     * input cannot be made. Both are recorded as a failure, which only costs speed; trying forever would cost more.
     */
    private suspend fun directArgs(t: HwEncoderCatalog.Test, dir: File): List<String>? {
        val mode = catalog.workingMode(t)
        val source = File(dir, "source.mp4")
        if (mode == null || !(source.exists() || makeSource(source) || makeSource(source))) {
            catalog.record(t, false)
            return null
        }
        return CommandBuilder.Decoding.DIRECT.inputArgs + listOf("-i", source.absolutePath, "-vf", BT709, "-ndk_codec", "1") + encoderArgs(t, mode)
    }

    private suspend fun makeSource(file: File): Boolean {
        val part = File(file.path + ".part")
        val made = run(listOf("-f", "lavfi", "-i", "testsrc2=s=1920x1080:r=30:d=1", "-vf", "format=yuv420p,$BT709",
            "-c:v", "libx264", "-preset", "veryfast", "-f", "mp4"), part)
        val ok = made.problem == null && part.renameTo(file)
        if (!ok) Log.w(TAG, "could not make the test video: ${made.problem ?: "renaming failed"}")
        return ok
    }

    private fun encoderArgs(t: HwEncoderCatalog.Test, mode: RateMode) = buildList {
        addAll(listOf("-c:v", VideoEncoder.forCodec(t.codec).first { it.hardware }.ffName, "-codec_name", t.name))
        when (mode) {
            RateMode.CQ -> addAll(listOf("-bitrate_mode", "cq", "-global_quality", "75"))
            RateMode.CBR -> addAll(listOf("-bitrate_mode", "cbr", "-b:v", "4000k"))
            else -> addAll(listOf("-bitrate_mode", "vbr", "-b:v", "4000k"))
        }
        operatingRate(t.name)?.let { addAll(listOf("-operating_rate", it.toString())) }
        addAll(listOf("-g", "60", "-f", "mp4"))
    }

    /** Whether the combination works. When paused, this is cancelled and returns nothing */
    private suspend fun runOne(t: HwEncoderCatalog.Test, args: List<String>, out: File): Boolean {
        val r = run(args, out)
        val ok = r.problem == null && r.frames == TEST_FRAMES
        // A failed combination is hidden from the UI, so keep the reason findable in logcat
        if (!ok) Log.i(TAG, "HW self-test ${t.key} failed: ${r.problem ?: "${r.frames} of $TEST_FRAMES frames"}")
        return ok
    }

    private class Outcome(val problem: String?, val frames: Long)

    private suspend fun run(args: List<String>, out: File): Outcome {
        out.delete()
        var frames = 0L
        var finished: EngineEvent.Finished? = null
        var stalled = false
        var crashed = false
        val run = EngineRun()
        // With progress: otherwise the statistics FFmpeg prints twice a second, also when it hangs, count as activity
        engine.execute(Tool.FFMPEG, listOf("-y") + args + out.absolutePath, stallTimeoutMs = STALL_MS, run = run).collect { e ->
            when (e) {
                is EngineEvent.Stalled -> { stalled = true; run.cancel(graceMs = 0) }
                is EngineEvent.ProgressUpdate -> frames = e.progress.frame
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                else -> Unit
            }
        }
        currentCoroutineContext().ensureActive() // paused while the tool was finishing: do not record anything
        val f = finished
        val ok = f != null && f.succeeded && !stalled && out.length() > 0
        return Outcome(if (ok) null else "rc=${f?.returnCode} empty=${f?.emptyOutput} " +
            "stalled=$stalled crashed=$crashed size=${out.length()} errors=${f?.errors}", frames)
    }

    private companion object {
        const val TAG = "MffHwTest"
        const val STALL_MS = 10_000L
        const val TEST_FRAMES = 30L
        const val BT709 = "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709"
    }
}
