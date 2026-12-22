package dev.materialffmpeg.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        var cancelled = false
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=30 -t 60 -c:v mpeg4 ${out.absolutePath}") { e ->
            if (!cancelled && e is EngineEvent.ProgressUpdate && e.progress.outTimeUs > 1_000_000) {
                cancelled = true
                EngineClient.get(context).cancel(graceful = true)
            }
        }
        assertEquals(r.log, 255, r.returnCode)
        val probe = run("ffprobe -v error -show_entries format=duration -of csv=p=0 ${out.absolutePath}")
        assertEquals(0, probe.returnCode)
        assertTrue(probe.stdout, probe.stdout.trim().toDouble() > 0.5)
    }

    /**
     * A cancel that arrives while the job is still waiting for the engine (previous process exit, bind) is not
     * lost. Without the fix the 60 s encode below ran to the end with exit code 0.
     */
    @Test
    fun cancelBeforeStartIsNotLost() = runBlocking {
        val out = File(context.cacheDir, "early.mkv").apply { delete() }
        val started = System.nanoTime()
        // runBlocking is single-threaded: the job runs until it waits for the bind before cancel() below runs
        val result = async { run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=30 -t 60 -c:v mpeg4 ${out.absolutePath}") }
        yield()
        EngineClient.get(context).cancel(graceful = true)
        val r = result.await()
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("took $seconds s: ${r.events.takeLast(3)}", seconds < 20)
        assertTrue(r.log, r.events.any { it is EngineEvent.CancelledBeforeStart } || r.returnCode == 255)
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
        var cancelled = false
        val started = System.nanoTime()
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=0.1 -t 30 -c:v mpeg4 ${out.absolutePath}", stallTimeoutMs = 2_000) { e ->
            if (!cancelled && e is EngineEvent.Stalled) {
                cancelled = true
                EngineClient.get(context).cancel(graceful = false)
            }
        }
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(r.log, r.stalls.isNotEmpty())
        assertTrue("forced cancel ends the job at once (took $seconds s)", r.crashed && seconds < 15)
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
