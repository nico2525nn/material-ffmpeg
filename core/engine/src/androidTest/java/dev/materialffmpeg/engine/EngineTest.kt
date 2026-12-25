package dev.materialffmpeg.engine

import android.media.MediaCodecList
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Basic engine behavior (passes on any device or emulator) */
@RunWith(AndroidJUnit4::class)
class EngineTest {

    @Test
    fun version() = runBlocking {
        val r = run("ffmpeg -hide_banner -version")
        assertEquals(0, r.returnCode)
        assertTrue(r.log, r.log.contains("ffmpeg version 9."))
    }

    /** FFmpeg leaves the progress output open when it exits this early. Waiting for its end took 2 s */
    @Test
    fun earlyExitIsReportedAtOnce() = runBlocking {
        run("ffmpeg -version") // the first start after an install is slow
        val started = System.nanoTime()
        run("ffmpeg -version")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("$ms ms", ms < 1_900)
    }

    /** The process is recreated for every job, and jobs can run back to back */
    @Test
    fun consecutiveRuns() = runBlocking {
        repeat(3) {
            assertEquals(0, run("ffmpeg -hide_banner -f lavfi -i testsrc2=s=320x240 -t 0.2 -f null -").returnCode)
        }
    }

    @Test
    fun encodeWithProgress() = runBlocking {
        val out = File(context.cacheDir, "progress.mp4").apply { delete() }
        val r = run("ffmpeg -y -f lavfi -i testsrc2=s=640x360:r=30 -t 2 -c:v mpeg4 ${out.absolutePath}")
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(out.length() > 0)
        val p = r.lastProgress!!
        assertTrue(p.end)
        assertEquals(60L, p.frame)
    }

    @Test
    fun ffprobeJsonOnStdout() = runBlocking {
        val src = File(context.cacheDir, "probe.mkv")
        assertEquals(0, run("ffmpeg -y -f lavfi -i sine=d=1 -c:a flac ${src.absolutePath}").returnCode)
        val r = run("ffprobe -v error -of json -show_streams ${src.absolutePath}")
        assertEquals(0, r.returnCode)
        assertTrue(r.stdout, r.stdout.contains("\"codec_name\": \"flac\""))
    }

    @Test
    fun invalidArgumentsFailWithoutCrash() = runBlocking {
        val r = run("ffmpeg -i /nonexistent/file.mp4 -f null -")
        assertFalse(r.crashed)
        assertTrue(r.returnCode != 0)
    }

    /** A graceful cancel (SIGINT) properly finalizes the partial output */
    @Test
    fun gracefulCancelFinalizesOutput() = runBlocking {
        val out = File(context.cacheDir, "cancel.mkv").apply { delete() }
        // Cancel once a second of output exists (a fixed delay raced with the engine start)
        val handle = EngineRun()
        var cancelled = false
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=30 -t 60 -c:v mpeg4 ${out.absolutePath}", run = handle) { e ->
            if (!cancelled && e is EngineEvent.ProgressUpdate && e.progress.outTimeUs > 1_000_000) {
                cancelled = true
                handle.cancel()
            }
        }
        assertEquals(r.log, 255, r.returnCode)
        val probe = run("ffprobe -v error -show_entries format=duration -of csv=p=0 ${out.absolutePath}")
        assertEquals(0, probe.returnCode)
        assertTrue(probe.stdout, probe.stdout.trim().toDouble() > 0.5)
    }

    /** A cancel that arrives while the job still waits for the engine is not lost, and costs the next run no time */
    @Test
    fun cancelBeforeStartIsNotLost() = runBlocking {
        val out = File(context.cacheDir, "early.mkv").apply { delete() }
        val handle = EngineRun()
        // runBlocking is single-threaded: the job runs until it waits for the bind before cancel() below runs
        val result = async { run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=30 -t 60 -c:v mpeg4 ${out.absolutePath}", run = handle) }
        yield()
        handle.cancel()
        val r = result.await()
        assertTrue(r.log, r.events.last() is EngineEvent.CancelledBeforeStart)
        assertFalse(out.exists())
        // That process never ran a tool and stays alive, so waiting for its death would run into the timeout
        val started = System.nanoTime()
        assertEquals(0, run("ffmpeg -version").returnCode)
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("the next run took $seconds s", seconds < 3)
    }

    /** Abandoning a run that ignores SIGINT (asleep until its next frame) does not break or delay the next one */
    @Test
    fun abandonedRunDoesNotBlockTheNext() = runBlocking {
        val args = "-re -f lavfi -i testsrc2=s=320x240:r=0.05 -t 60 -f null -".split(" ")
        val job = launch {
            EngineClient.get(context).execute(Tool.FFMPEG, args).collect { e ->
                if (e is EngineEvent.Log && "Press [q]" in e.line || e is EngineEvent.ProgressUpdate) this@launch.cancel()
            }
        }
        job.join()
        val started = System.nanoTime()
        val r = run("ffmpeg -version")
        val seconds = (System.nanoTime() - started) / 1e9
        assertEquals(r.log, 0, r.returnCode)
        assertTrue("the next run took $seconds s", seconds < 4)
    }

    /** Cancelling a run that already ended does not touch the next one */
    @Test
    fun lateCancelDoesNotHitTheNextRun() = runBlocking {
        val handle = EngineRun()
        assertEquals(0, run("ffmpeg -version", run = handle).returnCode)
        handle.cancel(graceMs = 0)
        val r = run("ffmpeg -version") { handle.cancel(graceMs = 0) }
        assertEquals(r.log, 0, r.returnCode)
    }

    /** Far more output than the binder buffer holds: no line may be lost, and the result has to arrive */
    @Test
    fun floodOfOutputIsComplete() = runBlocking {
        val r = run("ffprobe -v error -f lavfi -i testsrc2=s=64x64:r=1000:d=30 -show_entries frame=pts -of csv=p=0")
        assertEquals(0, r.returnCode)
        val pts = r.stdout.lines().filter { it.isNotBlank() }
        assertEquals(30_000, pts.size)
        assertEquals((0 until 30_000).map { it.toString() }, pts.map { it.trim(',') })
    }

    /** The cause is among the reported errors although FFmpeg logs many consequences after it */
    @Test
    fun errorsKeepTheCause() = runBlocking {
        val r = run("ffmpeg -f lavfi -i testsrc2=d=1 -c:v libx264 -profile:v nonsense -f null -")
        assertTrue(r.returnCode != 0)
        assertTrue(r.errors.toString(), r.errors.take(4).any { "nonsense" in it })
        assertTrue(r.errors.toString(), r.errors.size <= 8)
    }

    /** An error line longer than the buffer is cut, also inside a multi-byte character, and later lines still arrive */
    @Test
    fun longErrorLineIsCut() = runBlocking {
        val r = run("ffmpeg -f lavfi -i testsrc2=d=1 -vf nosuchfilter=x${"あ".repeat(600)} -f null -")
        assertTrue(r.returnCode != 0)
        assertTrue(r.errors.toString(), r.errors.any { it.length < 512 && "ああ" in it })
        assertTrue(r.errors.toString(), r.errors.size > 1 && "ああ" !in r.errors.last())
    }

    /** Detects that nothing was encoded even when the exit code is 0 */
    @Test
    fun emptyOutputIsDetected() = runBlocking {
        val out = File(context.cacheDir, "empty.mkv")
        // The input is 1 s long and the output starts at 5 s, so nothing gets encoded
        val r = run("ffmpeg -y -t 1 -f lavfi -i testsrc2=s=320x240 -ss 5 -c:v mpeg4 ${out.absolutePath}")
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(r.log, r.emptyOutput)
    }

    /** Stalled arrives when progress stops, and the job can be cancelled */
    @Test
    fun stallIsDetected() = runBlocking {
        val out = File(context.cacheDir, "stall.mkv")
        // With -re the input yields one frame every 10 s, so the output time does not advance for a while.
        // Cancel on the first Stalled (a fixed delay raced with a slow engine start). A hung tool cannot react to
        // SIGINT while it sleeps until the next frame, so this is the forced cancel the app uses for hangs
        val handle = EngineRun()
        var cancelled = false
        val started = System.nanoTime()
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=0.1 -t 30 -c:v mpeg4 ${out.absolutePath}", stallTimeoutMs = 2_000, run = handle) { e ->
            if (!cancelled && e is EngineEvent.Stalled) {
                cancelled = true
                handle.cancel(graceMs = 0)
            }
        }
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(r.log, r.stalls.isNotEmpty())
        assertTrue("forced cancel ends the job at once (took $seconds s)", r.crashed && seconds < 15)
        assertTrue("waiting takes no CPU time: ${r.stalls}", r.stalls.all { it.load < 0.05f })
    }

    /** A frame that takes long to compute must not look like a hang */
    @Test
    fun slowWorkIsToldFromAHang() = runBlocking {
        val sum = List(50) { "sin(X*Y+$it)" }.joinToString("+")
        val r = run("ffmpeg -y -filter_threads 1 -f lavfi -i color=s=1280x720:r=1 -vf format=gray,geq=lum='$sum' -frames:v 1 -f null -", stallTimeoutMs = 1_000)
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(r.log, r.stalls.isNotEmpty())
        assertTrue("${r.stalls}", r.stalls.all { it.load > 0.5f })
    }

    /** `reverse` keeps every frame, so the decoder runs out of buffers and never gives another one */
    @Test
    fun hungDecoderIsToldFromSlowWork() = runBlocking {
        val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isHardwareAccelerated && !it.isEncoder && it.name.startsWith("c2.") && "goldfish" !in it.name && "video/avc" in it.supportedTypes }
        assumeTrue("no HW decoder (the one of the emulator cannot draw to a surface)", decoder)
        val source = File(context.cacheDir, "hang.mp4")
        assertEquals(0, run("ffmpeg -y -f lavfi -i testsrc2=s=1280x720:r=30:d=10 -c:v libx264 -preset ultrafast -pix_fmt yuv420p ${source.path}").returnCode)
        val handle = EngineRun()
        val stalls = mutableListOf<EngineEvent.Stalled>()
        val r = run("ffmpeg -init_hw_device mediacodec=mc,create_window=1 -hwaccel mediacodec -hwaccel_device mc -hwaccel_output_format mediacodec " +
            "-ndk_codec:v 1 -i ${source.path} -vf reverse -f null -", stallTimeoutMs = 3_000, run = handle) { e ->
            if (e is EngineEvent.Stalled) {
                stalls += e
                if (stalls.size == 2) handle.cancel(graceMs = 0)
            }
        }
        assertTrue(r.log, r.crashed)
        Log.i(TAG, "$stalls")
        assertTrue("$stalls", stalls.last().load < 0.3f)
        source.delete()
        Unit
    }

    /** External libraries are built in (gpl flavor) */
    @Test
    fun externalEncodersAvailable() = runBlocking {
        val r = run("ffmpeg -hide_banner -encoders")
        assertEquals(0, r.returnCode)
        for (enc in listOf("libx264", "libx265", "libsvtav1", "libvpx-vp9", "libopus", "libmp3lame", "libwebp", "libvorbis")) {
            assertTrue("$enc missing", r.stdout.contains(" $enc "))
        }
    }
}
