package dev.materialffmpeg.app

import android.content.Context
import android.util.Log
import dev.materialffmpeg.app.HwEncoderCatalog.Route
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.EngineRun
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.SurfaceColors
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
 * waiting for from that engine (a job) runs inside [pausedWhile]: the test in flight is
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
                val args = if (t.route == null) encodeArgs(t, t.mode!!) else routeArgs(t, t.route, dir) ?: continue
                // A failure hides the combination until the next update, so one hiccup of the codec is not enough:
                // it has to fail twice in a row
                catalog.record(t, runOne(t, args, out, dir) || runOne(t, args, out, dir))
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
     * A decoder draws into the input surface of the encoder, as with [CommandBuilder.Decoding.DIRECT] and [CommandBuilder.Decoding.GPU].
     * The input is made here, in the size that matters most. Null when there is nothing to try: no rate control of the
     * encoder works, its colors are known already or right in no way, or the input cannot be made. All are recorded as a
     * failure, which only costs speed; trying forever would cost more.
     */
    private suspend fun routeArgs(t: HwEncoderCatalog.Test, route: Route, dir: File): List<String>? {
        val mode = catalog.workingMode(t)
        val source = source(dir, route.tenBit)
        val known = catalog.gpuColors(t.name, t.codec)
        val pointless = mode == null || (route == Route.GPU_BT601 && known != null) || (route == Route.GPU_HDR && known == null)
        if (pointless || !(source.exists() || makeSource(source, route.tenBit) || makeSource(source, route.tenBit))) {
            catalog.record(t, false)
            return null
        }
        val tags = if (route.tenBit) HLG else BT709
        val (decoding, filters) = if (route.gpu) CommandBuilder.Decoding.GPU to "$tags:range=tv,scale_mediacodec=$SMALL:out=${colors(t, route)!!.ffName}"
        else CommandBuilder.Decoding.DIRECT to tags
        return decoding.inputArgs + listOf("-i", source.absolutePath, "-vf", filters, "-ndk_codec", "1") +
            (if (route == Route.DIRECT10) listOf("-profile:v", "main10") else emptyList()) + encoderArgs(t, mode)
    }

    private fun colors(t: HwEncoderCatalog.Test, route: Route) = route.colors ?: catalog.gpuColors(t.name, t.codec)

    private fun source(dir: File, tenBit: Boolean) = File(dir, if (tenBit) "source10.mp4" else "source.mp4")

    private suspend fun makeSource(file: File, tenBit: Boolean): Boolean {
        val part = File(file.path + ".part")
        // Soft edges and moderate colors: sharp ones differ between scalers, and RGB cannot hold the strongest
        val picture = "hue=s=0.5,scale=1920:1080:flags=bilinear"
        val made = run(listOf("-f", "lavfi", "-i", "testsrc2=s=160x90:r=30:d=1") +
            (if (tenBit) listOf("-vf", "$picture,format=yuv420p10le,$HLG", "-c:v", "libx265", "-preset", "ultrafast")
            else listOf("-vf", "$picture,format=yuv420p,$BT709", "-c:v", "libx264", "-preset", "veryfast")) + listOf("-f", "mp4"), part)
        val ok = made.problem == null && part.renameTo(file)
        if (!ok) Log.w(TAG, "could not make the test video: ${made.problem ?: "renaming failed"}")
        return ok
    }

    private fun encoderArgs(t: HwEncoderCatalog.Test, mode: RateMode) = buildList {
        addAll(listOf("-c:v", VideoEncoder.forCodec(t.codec).first { it.hardware }.ffName, "-codec_name", t.name))
        // Enough that a poor encoder is not mistaken for one that converts the colors
        val bitrate = if (t.route == null) "4000k" else "20000k"
        when (mode) {
            RateMode.CQ -> addAll(listOf("-bitrate_mode", "cq", "-global_quality", "75"))
            RateMode.CBR -> addAll(listOf("-bitrate_mode", "cbr", "-b:v", bitrate))
            else -> addAll(listOf("-bitrate_mode", "vbr", "-b:v", bitrate))
        }
        operatingRate(t.name)?.let { addAll(listOf("-operating_rate", it.toString())) }
        addAll(listOf("-g", "60", "-f", "mp4"))
    }

    /** Whether the combination works. When paused, this is cancelled and returns nothing */
    private suspend fun runOne(t: HwEncoderCatalog.Test, args: List<String>, out: File, dir: File): Boolean {
        val r = run(args, out)
        val ok = r.problem == null && r.frames == TEST_FRAMES && (t.route == null || looksRight(t, t.route, out, source(dir, t.route.tenBit)))
        // A failed combination is hidden from the UI, so keep the reason findable in logcat
        if (!ok) Log.i(TAG, "HW self-test ${t.key} failed: ${r.problem ?: "${r.frames} of $TEST_FRAMES frames"}")
        return ok
    }

    /**
     * Codecs can count every frame and still pass on 8 bits, or convert the colors on the way. The picture is compared
     * with what FFmpeg's own filters make of the source.
     */
    private suspend fun looksRight(t: HwEncoderCatalog.Test, route: Route, out: File, source: File): Boolean {
        val expected = when {
            !route.gpu -> "null"
            else -> "scale=$SMALL:flags=area," + (if (route.tenBit) "$HLG,tonemap_lut," else "") +
                (if (colors(t, route) == SurfaceColors.BT601) "zscale=m=170m:p=170m:t=709," else "") + "format=yuv420p"
        }
        val log = StringBuilder()
        engine.execute(Tool.FFMPEG, listOf("-i", out.absolutePath, "-i", source.absolutePath, "-lavfi", "[1:v]$expected[e];[0:v][e]psnr", "-f", "null", "-"),
            withProgress = false, timeoutMs = COMPARE_TIMEOUT_MS).collect { if (it is EngineEvent.Log) log.appendLine(it.line) }
        currentCoroutineContext().ensureActive()
        val psnr = Regex("""PSNR.* average:([0-9.]+|inf)""").find(log)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val depthKept = route != Route.DIRECT10 || Regex("""Video: hevc.*yuv420p10le""").findAll(log).count() == 2
        Log.i(TAG, "${t.key}: depthKept=$depthKept psnr=$psnr")
        return depthKept && psnr >= if (route == Route.GPU_HDR) MIN_PSNR_HDR else MIN_PSNR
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
        const val COMPARE_TIMEOUT_MS = 60_000L
        /** dB. A Snapdragon 888 and a Helio G99 get 50 or more; with the wrong colors it is 32 */
        const val MIN_PSNR = 42.0
        /** Tone mapping before or after scaling, and colors BT.709 cannot hold, make more of a difference */
        const val MIN_PSNR_HDR = 36.0
        const val SMALL = "1280:720"
        const val HLG = "setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=arib-std-b67"
        const val BT709 = "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709"
    }
}
