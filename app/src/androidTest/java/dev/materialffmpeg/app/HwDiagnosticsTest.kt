package dev.materialffmpeg.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import kotlinx.coroutines.flow.first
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
        val jobs = JobRunner(app) // a fresh instance so the saved results are reloaded
        val tests = jobs.hwEncoders.allTests()
        Log.i(TAG, "tests: ${tests.joinToString { it.key }}")
        jobs.selfTestHardware()
        withTimeout(180_000) { jobs.hwTesting.first { !it } }
        jobs.hwEncoders.results.value.forEach { (k, ok) -> Log.i(TAG, "result $k = $ok") }
        for (codec in VideoCodec.entries) {
            Log.i(TAG, "find $codec 1080p: ${jobs.hwEncoders.find(codec, 1920, 1080, 30.0, null, false)}")
            Log.i(TAG, "find $codec 1080p CQ: ${jobs.hwEncoders.find(codec, 1920, 1080, 30.0, RateMode.CQ, false)}")
            Log.i(TAG, "find $codec 1080p 10bit: ${jobs.hwEncoders.find(codec, 1920, 1080, 30.0, RateMode.VBR, true)}")
        }
        assertTrue(jobs.hwEncoders.pendingTests().isEmpty())
    }

    @Test
    fun encoderListAndHelp() = runBlocking {
        val jobs = app.jobs
        val list = jobs.encoders()
        Log.i(TAG, "encoders: video=${list.count { it.isVideo }} audio=${list.count { it.isAudio }} subtitle=${list.count { it.type == 'S' }}")
        assertTrue(list.any { it.name == "libx264" })
        for (name in listOf("libx264", "libx265", "libsvtav1", "libaom-av1", "hevc_mediacodec", "libopus", "aac")) {
            val h = jobs.encoderHelp(name)
            Log.i(TAG, "help $name: options=${h.options.size} pixFmts=${h.pixFmts.size} rates=${h.sampleRates.size} " +
                h.options.take(4).joinToString { "${it.name}<${it.type}>[${it.constants.size}]" })
            assertTrue(name, h.options.isNotEmpty())
        }
    }

    private companion object { const val TAG = "MffHw" }
}
