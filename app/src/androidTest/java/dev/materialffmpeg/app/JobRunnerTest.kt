package dev.materialffmpeg.app

import android.app.NotificationManager
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.Tool
import dev.materialffmpeg.preset.AudioEncoder
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.Compatibility
import dev.materialffmpeg.preset.Container
import dev.materialffmpeg.preset.HwDecoder
import dev.materialffmpeg.preset.MediaKind
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.VideoEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/** Jobs from start to the saved output, without the UI */
@RunWith(AndroidJUnit4::class)
class JobRunnerTest {

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MaterialFfmpegApp
    private val workDir get() = File(app.cacheDir, "job")

    /** A runner of its own, as after a restart of the app */
    private fun newRunner(): JobRunner {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return JobRunner(app, EngineClient.get(app), CommandBuilder(app.hwEncoders, HwDecoderCatalog()), app.selfTest, scope)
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

    /** The segments are written next to the playlist, and it finds them by name */
    @Test
    fun playlistIsSavedWithItsSegments() = runBlocking {
        val runner = newRunner()
        runner.runCommand("ffmpeg -f lavfi -i testsrc2=s=320x240:d=4 -c:v mpeg4 -g 25 -hls_time 1 {out.m3u8}", InputFile(Uri.EMPTY, "My 'clip'.mp4", 0), null)
        val done = runner.result() as JobState.Done
        try {
            fun name(uri: Uri) = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
            assertEquals("My 'clip'_1.m3u8", name(done.outputs[0]))
            val listed = app.contentResolver.openInputStream(done.outputs[0])!!.use { it.reader().readLines() }.filter { it.endsWith(".ts") }
            assertTrue(listed.toString(), listed.size >= 3)
            assertEquals(listed.toSet(), done.outputs.drop(1).map(::name).toSet())
        } finally {
            done.outputs.forEach { app.contentResolver.delete(it, null, null) }
        }
    }

    @Test
    fun missingInputIsExplained() = runBlocking {
        val runner = newRunner()
        runner.runCommand("ffmpeg -i {in} {out.mp4}", null, null)
        assertEquals(app.getString(R.string.error_no_input), (runner.result() as JobState.Failed).message)
    }

    /** The whole way of the main screen, with an input whose name needs quoting in a shell and an odd size */
    @Test
    fun settingsJobsRunOnTheDevice() = runBlocking {
        val inputs = listOf(
            "-f lavfi -i testsrc2=s=321x241:r=25:d=0.5 -c:v ffv1 -pix_fmt yuv444p",
            "-f lavfi -i testsrc2=s=640x360:r=25:d=0.5,format=yuv420p10le,setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=arib-std-b67:range=tv -c:v ffv1",
            "-f lavfi -i testsrc2=s=640x360:r=25:d=0.5,format=yuvj420p -c:v mjpeg",
        )
        for ((i, make) in inputs.withIndex()) {
            val file = File(app.cacheDir, "It's input $i.mkv")
            val made = EngineClient.get(app).execute(Tool.FFMPEG, listOf("-y") + make.split(" ") + file.path).toList()
            assertTrue(made.filterIsInstance<EngineEvent.Log>().joinToString("\n") { it.line }, (made.last { it is EngineEvent.Finished } as EngineEvent.Finished).succeeded)
            val info = app.queries.probe(Uri.parse(file.path))
            val v = info.video!!
            for (encoder in VideoEncoder.entries) for (tenBit in listOf(false, true)) {
                if (tenBit && !encoder.supports10Bit) continue
                if (encoder.hardware && app.hwEncoders.find(encoder.codec, 640, 360, null) == null) continue
                val e = CommandBuilder.defaultEncode(encoder, v).copy(tenBit = tenBit)
                val runner = newRunner()
                runner.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, OutputSettings(Container.MP4, e, AudioSettings.Copy), emptyList()))
                val state = runner.result()
                val what = "input $i, ${encoder.ffName}${if (tenBit) " 10-bit" else ""}"
                assertTrue("$what: $state", state is JobState.Done)
                val uri = (state as JobState.Done).outputs[0]
                val out = app.queries.probe(uri).video!!
                app.contentResolver.delete(uri, null, null)
                val hlg = i == 1 && tenBit
                Log.i("MffJobs", "$what: ${out.width}x${out.height} ${out.pixFmt} ${out.colorSpace}/${out.colorPrimaries}/${out.colorTransfer}/${out.colorRange}")
                assertEquals(what, 0, out.width % 2 + out.height % 2)
                assertEquals("$what: really 10-bit?", tenBit, "10" in out.pixFmt)
                if (i == 1) assertEquals(what, if (hlg) "arib-std-b67" else "bt709", out.colorTransfer)
                if (i == 1) assertEquals(what, if (hlg) "bt2020" else "bt709", out.colorPrimaries)
            }
            file.delete()
        }
    }

    /** Or the tests below would pass without testing anything. Only the emulator has no HW encoder */
    private fun assertHardwareAt1080p() = assertEquals(app.hwEncoders.allTests().isNotEmpty(),
        VideoEncoder.entries.any { it.hardware && app.hwEncoders.find(it.codec, 1920, 1080, null) != null })

    /** What cameras record, in the size that needs cropping, through the HW codecs where there are any */
    @Test
    fun cameraVideoKeepsItsFramesTimesAndRotation() = runBlocking {
        app.selfTest.start()
        withTimeout(180_000) { while (app.hwEncoders.pendingTests().isNotEmpty()) delay(200) }
        assertHardwareAt1080p()
        val plain = File(app.cacheDir, "plain.mp4")
        val file = File(app.cacheDir, "camera.mp4")
        for (args in listOf(
            "-f lavfi -i testsrc2=s=1920x1080:r=30:d=3 -f lavfi -i sine=d=3 -vf format=yuv420p,setparams=range=tv:colorspace=bt709:color_primaries=bt709:color_trc=bt709 -c:v libx264 -preset ultrafast -profile:v high -bf 2 -c:a aac ${plain.path}",
            "-display_rotation 90 -i ${plain.path} -c copy ${file.path}",
        )) assertTrue((EngineClient.get(app).execute(Tool.FFMPEG, listOf("-y") + args.split(" ")).toList().last { it is EngineEvent.Finished } as EngineEvent.Finished).succeeded)
        val info = app.queries.probe(Uri.parse(file.path))
        for (encoder in VideoEncoder.entries.filter { it.hardware && app.hwEncoders.find(it.codec, 1920, 1080, null) != null }) {
            for (container in listOf(Container.MP4, Container.MKV)) for (height in listOf(null, 1280)) {
                if (!Compatibility.canEncodeVideo(encoder.codec, container)) continue
                val e = CommandBuilder.defaultEncode(encoder, info.video!!).copy(height = height)
                val settings = OutputSettings(container, e, AudioSettings.Encode(AudioEncoder.AAC, 128), startUs = 500_000, endUs = 2_500_000)
                val runner = newRunner()
                val decoding = runner.builder.build(settings, info, "", "").decoding
                val what = "${encoder.ffName} $container $height $decoding"
                val direct = app.hwEncoders.find(encoder.codec, 1920, 1080, e.mode)!!.direct
                if (direct && height == null && container == Container.MP4) assertEquals(what, CommandBuilder.Decoding.DIRECT, decoding)
                runner.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, settings, emptyList()))
                val state = runner.result()
                assertTrue("$what: $state", state is JobState.Done)
                assertFalse("$what ran again in software", app.getString(R.string.log_software_decoding) in runner.log.value)
                val uri = (state as JobState.Done).outputs[0]
                val out = app.queries.probe(uri)
                val frames = runner.log.value.last { "frame=" in it }
                app.contentResolver.delete(uri, null, null)
                Log.i("MffJobs", "$what: ${out.video} $frames")
                assertEquals(what, height ?: 1920, out.video!!.displayHeight)
                assertTrue("$what: $frames", Regex("frame= *60 ").containsMatchIn(frames))
                assertEquals(what, 2_000_000.0, out.durationUs.toDouble(), 100_000.0)
            }
        }
        plain.delete()
        file.delete()
        Unit
    }

    /**
     * HW decoding must give the frames FFmpeg's decoder gives, also where the file says little or misleads: frames
     * hidden by an edit list (from cutting without encoding) at the start and the end, and AVI, which has no timestamps.
     */
    @Test
    fun hardwareDecodingKeepsTheRightFrames() = runBlocking {
        app.selfTest.start()
        withTimeout(180_000) { while (app.hwEncoders.pendingTests().isNotEmpty()) delay(200) }
        assertHardwareAt1080p()
        val (plain, cut, short, avi) = listOf("plain.mp4", "cut.mp4", "short.mp4", "plain.avi").map { File(app.cacheDir, it) }
        for (args in listOf(
            "-f lavfi -i testsrc2=s=1920x1080:r=30:d=3 -vf format=yuv420p,setparams=range=tv:colorspace=bt709:color_primaries=bt709:color_trc=bt709 -c:v libx264 -preset ultrafast -profile:v high -bf 2 ${plain.path}",
            "-ss 1 -i ${plain.path} -c copy ${cut.path}",
            "-i ${plain.path} -c copy ${avi.path}",
        )) assertTrue((EngineClient.get(app).execute(Tool.FFMPEG, listOf("-y") + args.split(" ")).toList().last { it is EngineEvent.Finished } as EngineEvent.Finished).succeeded)
        // The edit list ends 0.5 s early: type, version and flags, number of entries, duration of the first
        val bytes = cut.readBytes()
        val file = ByteBuffer.wrap(bytes)
        val elst = String(bytes, Charsets.ISO_8859_1).indexOf("elst")
        assertEquals(1, file.getInt(elst + 8))
        file.putInt(elst + 12, file.getInt(elst + 12) / 4 * 3)
        short.writeBytes(bytes)

        val encoder = VideoEncoder.entries.firstOrNull { it.hardware && app.hwEncoders.find(it.codec, 1920, 1080, null) != null }
        for ((input, expected) in listOf(cut to 60, short to 45, avi to 90)) for (container in listOf(Container.MP4, Container.MKV)) {
            if (encoder == null) break
            val info = app.queries.probe(Uri.parse(input.path))
            val settings = OutputSettings(container, CommandBuilder.defaultEncode(encoder, info.video!!), AudioSettings.Disabled)
            val runner = newRunner()
            val decoding = runner.builder.build(settings, info, "", "").decoding
            val what = "${input.name} ${encoder.ffName} $decoding"
            assertNotEquals(what, CommandBuilder.Decoding.SOFTWARE, decoding)
            runner.runSettings(SettingsJob(InputFile(Uri.parse(input.path), input.name, input.length()), info, settings, emptyList()))
            val state = runner.result()
            assertTrue("$what: $state", state is JobState.Done)
            assertFalse("$what ran again in software", app.getString(R.string.log_software_decoding) in runner.log.value)
            val uri = (state as JobState.Done).outputs[0]
            val seconds = app.queries.probe(uri).durationUs / 1e6
            app.contentResolver.delete(uri, null, null)
            val frames = runner.log.value.last { "frame=" in it }
            Log.i("MffJobs", "$what: $seconds s $frames")
            assertTrue("$what: $frames", Regex("frame= *$expected ").containsMatchIn(frames))
            assertEquals(what, expected / 30.0, seconds, 0.1)
        }
        listOf(plain, cut, short, avi).forEach { it.delete() }
    }

    /** A decoder that does not work costs a second attempt, not the job */
    @Test
    fun failingHardwareDecoderIsReplaced() = runBlocking {
        val file = File(app.cacheDir, "ffv1.mkv")
        EngineClient.get(app).execute(Tool.FFMPEG, "-y -f lavfi -i testsrc2=s=2560x1440:d=0.2 -c:v ffv1 -pix_fmt yuv420p ${file.path}".split(" ")).toList()
        val info = app.queries.probe(Uri.parse(file.path))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = JobRunner(app, EngineClient.get(app), CommandBuilder(app.hwEncoders) { HwDecoder("there is none for FFV1", direct = false) }, app.selfTest, scope)
        val settings = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!), AudioSettings.Disabled)
        // Only 8-bit video gets a HW decoder
        assertEquals(CommandBuilder.Decoding.HARDWARE, runner.builder.build(settings, info, "", "").decoding)
        runner.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, settings, emptyList()))
        val state = runner.result()
        assertTrue("$state", state is JobState.Done)
        assertTrue(app.getString(R.string.log_software_decoding) in runner.log.value)
        (state as JobState.Done).outputs.forEach { app.contentResolver.delete(it, null, null) }
        file.delete()
        Unit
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
