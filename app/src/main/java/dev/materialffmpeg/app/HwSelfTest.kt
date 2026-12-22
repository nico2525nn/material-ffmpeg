package dev.materialffmpeg.app

import android.content.Context
import android.util.Log
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.Tool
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
            val tests = catalog.pendingTests()
            if (tests.isEmpty()) { wanted = false; return }
            job = scope.launch { runAll(tests) }
        }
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
                // A failure hides the combination until the next update, so one hiccup of the codec is not enough:
                // it has to fail twice in a row
                var ok = runOne(t, out)
                if (ok == false) ok = runOne(t, out)
                ok?.let { catalog.record(t, it) }
            }
            synchronized(lock) { wanted = false }
        } catch (e: CancellationException) {
            throw e // paused: the remaining tests run on resume
        } catch (e: Exception) {
            // The engine itself is unusable (bind failure, background start refused, ...). Nothing is recorded,
            // so the remaining combinations are tried again later instead of being marked as failed
            Log.e(TAG, "HW self-test aborted", e)
            synchronized(lock) { wanted = false }
        } finally {
            dir.deleteRecursively()
            _running.value = false
        }
    }

    /** true / false = the combination works / fails; null = interrupted (not recorded, tried again later) */
    private suspend fun runOne(t: HwEncoderCatalog.Test, out: File): Boolean? {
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
        var finished: EngineEvent.Finished? = null
        var stalled = false
        var crashed = false
        var cancelledBeforeStart = false
        engine.execute(Tool.FFMPEG, args, withProgress = false, stallTimeoutMs = STALL_MS).collect { e ->
            when (e) {
                is EngineEvent.Stalled -> { stalled = true; engine.cancel(graceful = false) }
                is EngineEvent.Finished -> finished = e
                EngineEvent.Crashed -> crashed = true
                EngineEvent.CancelledBeforeStart -> cancelledBeforeStart = true
                else -> Unit
            }
        }
        // Paused while the tool was finishing, or someone sent SIGINT (exit code 255): says nothing about the encoder
        currentCoroutineContext().ensureActive()
        val f = finished
        if (f?.returnCode == SIGINT_EXIT || cancelledBeforeStart) return null
        val ok = f != null && f.succeeded && !stalled && out.length() > 0
        // A failed combination is hidden from the UI, so keep the reason findable in logcat
        if (!ok) Log.i(TAG, "HW self-test ${t.key} failed: rc=${f?.returnCode} empty=${f?.emptyOutput} " +
            "stalled=$stalled crashed=$crashed size=${out.length()} errors=${f?.errors}")
        return ok
    }

    private companion object {
        const val TAG = "MffHwTest"
        const val STALL_MS = 10_000L
        const val SIGINT_EXIT = 255
    }
}
