package dev.materialffmpeg.app

import android.app.NotificationManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Jobs from start to the saved output, without the UI */
@RunWith(AndroidJUnit4::class)
class JobRunnerTest {

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MaterialFfmpegApp
    private val workDir get() = File(app.cacheDir, "job")

    /** A runner of its own, as after a restart of the app */
    private fun newRunner(): JobRunner {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return JobRunner(app, EngineClient.get(app), CommandBuilder(app.hwEncoders), app.selfTest, scope)
    }

    private suspend fun JobRunner.result() = withTimeout(60_000) { state.first { it is JobState.Done || it is JobState.Failed } }

    private fun exists(uri: Uri) = app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
        ?.use { it.moveToFirst() } == true

    @Test
    fun commandOutputIsSaved() = runBlocking {
        val runner = newRunner()
        runner.runCommand("ffmpeg -f lavfi -i testsrc2=s=320x240:d=1 -c:v mpeg4 {out.mp4}", null, null)
        val done = runner.result() as JobState.Done
        try {
            assertEquals(1, done.outputs.size)
            val size = app.contentResolver.openInputStream(done.outputs[0])!!.use { it.readBytes().size }
            assertTrue("$size bytes", size > 1_000 && size.toLong() == done.outputSize)
        } finally {
            done.outputs.forEach { app.contentResolver.delete(it, null, null) }
        }
        assertFalse("nothing is left in the cache", workDir.exists())
        assertServiceStops()
    }

    @Test
    fun cancelWhilePreparingStopsTheJob() = runBlocking {
        val runner = newRunner()
        runner.runCommand("ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 60 -c:v mpeg4 {out.mp4}", null, null)
        runner.cancel()
        withTimeout(20_000) { runner.state.first { it is JobState.Idle } }
        assertFalse(workDir.exists())
        assertServiceStops()
    }

    /** What a killed app leaves behind is deleted at the next start, and the user is told */
    @Test
    fun interruptedJobIsCleanedUp() = runBlocking {
        val store = MediaStoreOutput(app)
        val outputs = listOf(
            store.create("mff_test.mp4", "video/mp4", MediaKind.VIDEO),
            store.create("mff_test.mp3", "audio/mpeg", MediaKind.AUDIO),
            store.createDownload("mff_test.bin", "application/octet-stream"),
        )
        outputs.forEach { uri -> app.contentResolver.openOutputStream(uri)!!.use { it.write(1) } }
        assertTrue(outputs.all(::exists))

        val failed = newRunner().result() as JobState.Failed
        assertEquals(app.getString(R.string.error_interrupted), failed.message)
        assertTrue(outputs.none(::exists))

        // The next start has nothing to report
        val next = newRunner()
        delay(1_000)
        assertEquals(JobState.Idle, next.state.value)
    }

    private suspend fun assertServiceStops() {
        val notifications = app.getSystemService(NotificationManager::class.java)
        withTimeout(5_000) { while (notifications.activeNotifications.isNotEmpty()) delay(100) }
    }
}
