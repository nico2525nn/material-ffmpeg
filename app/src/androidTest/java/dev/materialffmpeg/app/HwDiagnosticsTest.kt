package dev.materialffmpeg.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.Tool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks the HW self-test and the encoder list on a real device, headlessly.
 * Results go to logcat with the MffHw tag.
 */
@RunWith(AndroidJUnit4::class)
class HwDiagnosticsTest {

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MaterialFfmpegApp

    @Test
    fun selfTestHardware() = runBlocking {
        app.getSharedPreferences("hw_selftest", 0).edit().clear().commit()
        // Fresh instances so the cleared results are reloaded
        val engine = EngineClient.get(app)
        val catalog = HwEncoderCatalog(app)
        val selfTest = HwSelfTest(app, engine, catalog, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        Log.i(TAG, "tests: ${catalog.allTests().joinToString { it.key }}")
        selfTest.start()
        withTimeout(180_000) {
            // running turns true asynchronously; wait until every combination has a result
            while (catalog.pendingTests().isNotEmpty() || selfTest.running.value) delay(200)
        }
        catalog.results.value.forEach { (k, ok) -> Log.i(TAG, "result $k = $ok") }
        for (codec in VideoCodec.entries) {
            Log.i(TAG, "find $codec 1080p: ${catalog.find(codec, 1920, 1080, 30.0, null, false)}")
            Log.i(TAG, "find $codec 1080p CQ: ${catalog.find(codec, 1920, 1080, 30.0, RateMode.CQ, false)}")
            Log.i(TAG, "find $codec 1080p 10bit: ${catalog.find(codec, 1920, 1080, 30.0, RateMode.VBR, true)}")
        }
        assertTrue(catalog.pendingTests().isEmpty())
    }

    /** A query issued while the self-test runs must not wait for all of it (the test in flight is cancelled) */
    @Test
    fun queryPausesSelfTest() = runBlocking {
        app.getSharedPreferences("hw_selftest", 0).edit().clear().commit()
        val engine = EngineClient.get(app)
        val catalog = HwEncoderCatalog(app)
        val selfTest = HwSelfTest(app, engine, catalog, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val queries = EngineQueries(app, engine, selfTest)
        selfTest.start()
        val list = queries.encoders()
        assertTrue(list.isNotEmpty())
        withTimeout(180_000) { while (catalog.pendingTests().isNotEmpty() || selfTest.running.value) delay(200) }
        assertTrue("self-test resumed and finished after the query", catalog.pendingTests().isEmpty())
    }

    @Test
    fun encoderListAndHelp() = runBlocking {
        val queries = app.queries
        val list = queries.encoders()
        Log.i(TAG, "encoders: video=${list.count { it.isVideo }} audio=${list.count { it.isAudio }} subtitle=${list.count { it.type == 'S' }}")
        assertTrue(list.any { it.name == "libx264" })
        for (name in listOf("libx264", "libx265", "libsvtav1", "libaom-av1", "hevc_mediacodec", "libopus", "aac")) {
            val h = queries.encoderHelp(name)
            Log.i(TAG, "help $name: options=${h.options.size} pixFmts=${h.pixFmts.size} rates=${h.sampleRates.size} " +
                h.options.take(4).joinToString { "${it.name}<${it.type}>[${it.constants.size}]" })
            assertTrue(name, h.options.isNotEmpty())
        }
    }

    /** A failing run reports FFmpeg's own error lines (from the log levels) */
    @Test
    fun failureCarriesFfmpegErrors() = runBlocking {
        var finished: EngineEvent.Finished? = null
        EngineClient.get(app).execute(Tool.FFMPEG, listOf("-f", "lavfi", "-i", "testsrc2=d=1", "-c:v", "no_such_encoder", "-f", "null", "-"))
            .collect { if (it is EngineEvent.Finished) finished = it }
        val f = finished!!
        Log.i(TAG, "rc=${f.returnCode} errors=${f.errors}")
        assertTrue(f.returnCode != 0)
        assertTrue(f.errors.toString(), f.errors.any { "no_such_encoder" in it })
    }

    private companion object { const val TAG = "MffHw" }
}
