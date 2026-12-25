package dev.materialffmpeg.app

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ContextWrapper
import android.net.Uri
import android.os.Environment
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
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/** Jobs from start to the saved output, without the UI */
@RunWith(AndroidJUnit4::class)
class JobQueueTest {

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MaterialFfmpegApp
    private val workDir get() = File(app.cacheDir, "job")

    /** A queue of its own, as after a restart of the app */
    private fun newQueue(builder: CommandBuilder = CommandBuilder(app.hwEncoders, HwDecoderCatalog())) =
        JobQueue(app, EngineClient.get(app), builder, app.queries::probe, app.selfTest, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private fun JobQueue.runCommand(command: String, input: InputFile? = null) = add(listOf(CommandJob(command, input, null)))
    private fun JobQueue.runSettings(job: SettingsJob) = add(listOf(job))

    /** When nothing is left to do */
    private suspend fun JobQueue.results() = withTimeout(90_000) { jobs.first { it.isNotEmpty() && it.none(JobEntry::isPending) } }.map { it.state }
    private suspend fun JobQueue.result() = results().last()

    private fun input(file: File) = InputFile(Uri.parse(file.path), file.name, file.length())

    private suspend fun make(args: String) {
        val events = EngineClient.get(app).execute(Tool.FFMPEG, listOf("-y") + args.split(" ")).toList()
        assertTrue(events.filterIsInstance<EngineEvent.Log>().joinToString("\n") { it.line }, events.filterIsInstance<EngineEvent.Finished>().single().succeeded)
    }

    private fun exists(uri: Uri) = app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
        ?.use { it.moveToFirst() } == true

    @Test
    fun commandOutputIsSaved() = runBlocking {
        val queue = newQueue()
        queue.runCommand("ffmpeg -f lavfi -i testsrc2=s=320x240:d=1 -c:v mpeg4 {out.mp4}")
        val done = queue.result() as JobState.Done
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
        val queue = newQueue()
        queue.runCommand("ffmpeg -f lavfi -i testsrc2=s=320x240:d=4 -c:v mpeg4 -g 25 -hls_time 1 {out.m3u8}", InputFile(Uri.EMPTY, "My 'clip'.mp4", 0))
        val done = queue.result() as JobState.Done
        try {
            fun name(uri: Uri) = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
            assertEquals("My 'clip'_1.m3u8", name(done.outputs[0]))
            val listed = app.contentResolver.openInputStream(done.outputs[0])!!.use { it.reader().readLines() }.filter { it.endsWith(".ts") }
            assertTrue(listed.toString(), listed.size >= 3)
            assertEquals(listed.toSet(), done.outputs.drop(1).map(::name).toSet())
        } finally {
            done.outputs.forEach { app.contentResolver.delete(it, null, null) }
            // MediaStore leaves the folder. It is empty now, or this does nothing
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).resolve("MaterialFFmpeg").listFiles { f -> f.name.startsWith("My 'clip'_") }?.forEach { it.delete() }
        }
    }

    @Test
    fun missingInputIsExplained() = runBlocking {
        val queue = newQueue()
        queue.runCommand("ffmpeg -i {in} {out.mp4}")
        assertEquals(app.getString(R.string.error_no_input), (queue.result() as JobState.Failed).message)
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
                if (tenBit && (encoder.hardware || !encoder.supports10Bit)) continue // HW: tenBitGoesStraightToTheHardwareEncoder
                if (encoder.hardware && app.hwEncoders.find(encoder.codec, 640, 360, null) == null) continue
                val e = CommandBuilder.defaultEncode(encoder, v).copy(tenBit = tenBit)
                val queue = newQueue()
                queue.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, OutputSettings(Container.MP4, e, AudioSettings.Copy), emptyList()))
                val state = queue.result()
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
                val queue = newQueue()
                val decoding = queue.builder.build(settings, info, "", "").decoding
                val what = "${encoder.ffName} $container $height $decoding"
                val found = app.hwEncoders.find(encoder.codec, 1920, 1080, e.mode)!!
                if (found.direct && height == null && container == Container.MP4) assertEquals(what, CommandBuilder.Decoding.DIRECT, decoding)
                if (found.gpu != null && height != null && container == Container.MP4) assertEquals(what, CommandBuilder.Decoding.GPU, decoding)
                queue.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, settings, emptyList()))
                val state = queue.result()
                assertTrue("$what: $state", state is JobState.Done)
                assertFalse("$what ran again in software", app.getString(R.string.log_software_decoding) in queue.log.value)
                assertEquals("$what: planned and actual", Pipeline.planned(decoding, e, info.video!!), (state as JobState.Done).pipeline)
                val uri = state.outputs[0]
                val out = app.queries.probe(uri)
                val frames = queue.log.value.last { "frame=" in it }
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
            val queue = newQueue()
            val decoding = queue.builder.build(settings, info, "", "").decoding
            val what = "${input.name} ${encoder.ffName} $decoding"
            assertNotEquals(what, CommandBuilder.Decoding.SOFTWARE, decoding)
            queue.runSettings(SettingsJob(InputFile(Uri.parse(input.path), input.name, input.length()), info, settings, emptyList()))
            val state = queue.result()
            assertTrue("$what: $state", state is JobState.Done)
            assertFalse("$what ran again in software", app.getString(R.string.log_software_decoding) in queue.log.value)
            val uri = (state as JobState.Done).outputs[0]
            val seconds = app.queries.probe(uri).durationUs / 1e6
            app.contentResolver.delete(uri, null, null)
            val frames = queue.log.value.last { "frame=" in it }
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
        val queue = newQueue(CommandBuilder(app.hwEncoders) { HwDecoder("there is none for FFV1", direct = false) })
        val settings = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!), AudioSettings.Disabled)
        // Only 8-bit video gets a HW decoder
        assertEquals(CommandBuilder.Decoding.HARDWARE, queue.builder.build(settings, info, "", "").decoding)
        queue.runSettings(SettingsJob(InputFile(Uri.parse(file.path), file.name, file.length()), info, settings, emptyList()))
        val state = queue.result()
        assertTrue("$state", state is JobState.Done)
        assertTrue(app.getString(R.string.log_software_decoding) in queue.log.value)
        (state as JobState.Done).outputs.forEach { app.contentResolver.delete(it, null, null) }
        file.delete()
        Unit
    }

    @Test
    fun cancelWhilePreparingStopsTheJob() = runBlocking {
        val queue = newQueue()
        queue.runCommand("ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 60 -c:v mpeg4 {out.mp4}")
        queue.remove(queue.jobs.value.single().id)
        withTimeout(20_000) { queue.jobs.first { it.isEmpty() } }
        assertServiceStops()
        assertFalse(workDir.exists())
    }

    /** One after the other, with files opened, added, taken out and cancelled in between */
    @Test
    fun jobsWaitForTheirTurn() = runBlocking {
        val file = File(app.cacheDir, "queue.mkv")
        make("-f lavfi -i testsrc2=s=640x360:r=25:d=1 -c:v mpeg4 ${file.path}")
        val endless = "ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 60 -c:v mpeg4 {out.mp4}"
        val small = SettingsJob(input(file), null, OutputSettings(Container.MP4,
            VideoSettings.Encode(VideoEncoder.LIBX264, RateMode.CRF, 30, 500, "ultrafast", height = 240, fps = 50.0), AudioSettings.Copy), emptyList())
        val queue = newQueue()
        queue.add(listOf(CommandJob(endless, null, null), small, CommandJob("ffmpeg -version # not run", null, null)))
        queue.runCommand("ffmpeg -i {in} -c copy {out.nut}", input(file))
        withTimeout(20_000) { queue.jobs.first { (it[0].state as? JobState.Running)?.speed?.let { s -> s > 0 } == true } }
        assertEquals(listOf(JobState.Waiting, JobState.Waiting, JobState.Waiting), queue.jobs.value.drop(1).map { it.state })

        // The running job does not keep the next file from being opened
        withTimeout(10_000) { assertEquals(360, app.queries.probe(Uri.parse(file.path)).video!!.height) }
        assertTrue(queue.jobs.value[0].state is JobState.Running)

        queue.remove(queue.jobs.value[2].id)
        queue.remove(queue.jobs.value[0].id)
        val results = queue.results()
        assertEquals("$results", 2, results.size)
        val outputs = results.flatMap { (it as JobState.Done).outputs }
        try {
            val video = app.queries.probe(outputs[0]).video!!
            assertEquals("smaller, but not faster than the source", listOf(426, 240, 25.0), listOf(video.width, video.height, video.fps))
        } finally {
            outputs.forEach { app.contentResolver.delete(it, null, null) }
        }
        queue.removeFinished()
        assertEquals(emptyList<JobEntry>(), queue.jobs.value)
        assertServiceStops()

        // The next one starts the service again
        queue.runCommand("ffmpeg -version")
        assertTrue("${queue.jobs.value}", queue.result() is JobState.Done)
        file.delete()
        Unit
    }

    /** The part done so far is saved. The others wait until the app is opened, also while that part is still being finished */
    @Test
    fun theQueueGoesOnAfterTheTimeLimit() = runBlocking {
        val named = InputFile(Uri.EMPTY, "mff_limit_test.mp4", 0)
        try {
            val queue = newQueue()
            queue.runCommand("ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 60 -c:v mpeg4 {out.mp4}", named)
            queue.runCommand("ffmpeg -version")
            withTimeout(20_000) { queue.jobs.first { (it[0].state as? JobState.Running)?.speed?.let { s -> s > 0 } == true } }
            delay(1_000)
            withContext(Dispatchers.Main) { JobForegroundService.timeLimitReached() }
            val stopped = withTimeout(20_000) { queue.jobs.first { !it[0].isPending } }
            assertEquals(app.getString(R.string.error_time_limit_saved), (stopped[0].state as JobState.Failed).message)
            assertServiceStops()
            delay(1_000)
            assertEquals(JobState.Waiting, queue.jobs.value[1].state)
            queue.start()
            assertTrue("${queue.jobs.value}", queue.result() is JobState.Done)
            assertServiceStops()

            // Opened again at once: the new session has the service although the old one ends after it
            val quick = newQueue()
            quick.runCommand("ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 60 -c:v mpeg4 {out.mp4}", named)
            quick.runCommand("ffmpeg -re -f lavfi -i testsrc2=s=320x240 -t 3 -c:v mpeg4 -f null -")
            withTimeout(20_000) { quick.jobs.first { (it[0].state as? JobState.Running)?.speed?.let { s -> s > 0 } == true } }
            withContext(Dispatchers.Main) {
                JobForegroundService.timeLimitReached()
                quick.start()
            }
            withTimeout(20_000) { quick.jobs.first { (it[1].state as? JobState.Running)?.speed?.let { s -> s > 0 } == true } }
            assertTrue("the service runs", inForeground())
            assertTrue("${quick.jobs.value}", quick.result() is JobState.Done)
            assertServiceStops()
        } finally {
            deleteSaved()
        }
    }

    /** Partial results have no link to their file */
    private fun deleteSaved() {
        app.contentResolver.delete(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, "_display_name LIKE 'mff_limit_test%'", null)
    }

    /** One grant per file, as long as a job has it, and none left over from a process that died */
    @Test
    fun inputsStayReadableAsLongAsNeeded() {
        val calls = mutableListOf<String>()
        val recorder = object : ContextWrapper(app) {
            override fun grantUriPermission(toPackage: String, uri: Uri, modeFlags: Int) { calls += "+${uri.lastPathSegment}" }
            override fun revokeUriPermission(toPackage: String, uri: Uri, modeFlags: Int) { calls += "-${uri.lastPathSegment}" }
        }
        val file = File(app.cacheDir, "grants-test").apply { delete() }
        fun uris(vararg names: String) = names.mapTo(mutableSetOf()) { Uri.parse("content://test/$it") }
        fun expect(vararg expected: String) { assertEquals(expected.toList(), calls); calls.clear() }
        val grants = ReadGrants(recorder, file)
        grants.keepOnly(uris("a", "b") + Uri.parse("file:///c"))
        expect("+a", "+b")
        grants.keepOnly(uris("a", "b"))
        expect()
        grants.keepOnly(uris("b"))
        expect("-a")
        val next = ReadGrants(recorder, file) // b was held when the process died
        next.keepOnly(uris("d"))
        expect("+d", "-b")
        next.keepOnly(emptySet())
        expect("-d")
        ReadGrants(recorder, file).keepOnly(emptySet())
        expect()
        file.delete()
    }

    /** A cancel that comes too late must not take the result away */
    @Test
    fun lateCancelKeepsTheResult() = runBlocking {
        val queue = newQueue()
        queue.runCommand("ffmpeg -version")
        assertTrue(queue.result() is JobState.Done)
        val id = queue.jobs.value.single().id
        queue.cancel(id)
        assertEquals(1, queue.jobs.value.size)
        queue.remove(id)
        assertEquals(0, queue.jobs.value.size)
    }

    /** A file that cannot be read says why and leaves the rest alone. The settings are adapted to each: MP4 cannot hold FFV1 */
    @Test
    fun oneBadFileDoesNotStopTheOthers() = runBlocking {
        val (good, bad) = listOf("good.mkv", "bad.mkv").map { File(app.cacheDir, it) }
        make("-f lavfi -i testsrc2=s=320x240:r=25:d=0.2 -c:v ffv1 ${good.path}")
        bad.writeText("not a video")
        val copy = OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy)
        val queue = newQueue()
        queue.add(listOf(SettingsJob(input(bad), null, copy, emptyList()), SettingsJob(input(good), null, copy, emptyList()),
            SettingsJob(input(good), null, copy.copy(container = Container.MKV), emptyList())))
        val results = queue.results()
        try {
            val (unreadable, encoded, copied) = results
            assertTrue("$unreadable", unreadable is JobState.Failed)
            assertTrue("$encoded", (encoded as JobState.Done).pipeline != null)
            assertEquals(null, (copied as JobState.Done).pipeline)
        } finally {
            results.filterIsInstance<JobState.Done>().flatMap { it.outputs }.forEach { app.contentResolver.delete(it, null, null) }
            listOf(good, bad).forEach { it.delete() }
        }
    }

    /** 10-bit HEVC, with and without HDR, keeps its bits and tags in the HW encoder of devices that can do it */
    @Test
    fun tenBitGoesStraightToTheHardwareEncoder() = runBlocking {
        app.selfTest.start()
        withTimeout(180_000) { while (app.hwEncoders.pendingTests().isNotEmpty()) delay(200) }
        val offered = app.hwEncoders.find(VideoCodec.HEVC, 1920, 1080, null)?.directTenBit == true
        Log.i("MffJobs", "10-bit HW encoding: $offered")
        assumeTrue("no 10-bit HW encoder", offered)
        val file = File(app.cacheDir, "ten.mp4")
        for ((primaries, space, transfer) in listOf(Triple("bt2020", "bt2020nc", "arib-std-b67"), Triple("bt2020", "bt2020nc", "smpte2084"), Triple("bt709", "bt709", "bt709"))) {
            make("-f lavfi -i testsrc2=s=1920x1080:r=30:d=1 -vf format=yuv420p10le,setparams=range=tv:colorspace=$space:color_primaries=$primaries:color_trc=$transfer " +
                "-c:v libx265 -preset ultrafast -tag:v hvc1 ${file.path}")
            val info = app.queries.probe(Uri.parse(file.path))
            val settings = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, info.video!!).copy(tenBit = true), AudioSettings.Disabled)
            val queue = newQueue()
            assertEquals(CommandBuilder.Decoding.DIRECT, queue.builder.build(settings, info, "", "").decoding)
            queue.runSettings(SettingsJob(input(file), info, settings, emptyList()))
            val state = queue.result()
            assertTrue("$transfer: $state", state is JobState.Done)
            val uri = (state as JobState.Done).outputs[0]
            val out = app.queries.probe(uri).video!!
            val frames = queue.log.value.last { "frame=" in it }
            app.contentResolver.delete(uri, null, null)
            assertEquals(listOf("Main 10", "yuv420p10le", space, primaries, transfer), listOf(out.profile, out.pixFmt, out.colorSpace, out.colorPrimaries, out.colorTransfer))
            assertTrue("$transfer: $frames", Regex("frame= *30 ").containsMatchIn(frames))
        }
        file.delete()
        Unit
    }

    /** The GPU makes SDR of 10-bit HEVC, smaller and with fewer frames, on devices whose decoder has 10 bits */
    @Test
    fun tenBitBecomesSdrOnTheGpu() = runBlocking {
        app.selfTest.start()
        withTimeout(180_000) { while (app.hwEncoders.pendingTests().isNotEmpty()) delay(200) }
        val found = app.hwEncoders.find(VideoCodec.HEVC, 1280, 720, null)
        Log.i("MffJobs", "GPU: ${found?.gpu}, HDR ${found?.gpuHdr}")
        assumeTrue("no 10-bit frames on the GPU", found?.gpuHdr == true)
        val file = File(app.cacheDir, "hdr.mp4")
        for ((primaries, space, transfer) in listOf(Triple("bt2020", "bt2020nc", "arib-std-b67"), Triple("bt2020", "bt2020nc", "smpte2084"), Triple("bt709", "bt709", "bt709"))) {
            make("-f lavfi -i testsrc2=s=1920x1080:r=30:d=1 -vf format=yuv420p10le,setparams=range=tv:colorspace=$space:color_primaries=$primaries:color_trc=$transfer " +
                "-c:v libx265 -preset ultrafast -tag:v hvc1 ${file.path}")
            val info = app.queries.probe(Uri.parse(file.path))
            val settings = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, info.video!!, 720).copy(fps = 15.0), AudioSettings.Disabled)
            val queue = newQueue()
            queue.runSettings(SettingsJob(input(file), info, settings, emptyList()))
            val state = queue.result()
            assertTrue("$transfer: $state", state is JobState.Done)
            assertEquals("hevc HW → GPU → hevc HW", (state as JobState.Done).pipeline.toString())
            val out = app.queries.probe(state.outputs[0]).video!!
            val frames = queue.log.value.last { "frame=" in it }
            app.contentResolver.delete(state.outputs[0], null, null)
            val colors = found!!.gpu!!.ffName
            assertEquals(listOf(720, "yuv420p", colors, colors, "tv"), listOf(out.height, out.pixFmt, out.colorSpace, out.colorPrimaries, out.colorRange))
            assertTrue("$transfer: $frames", Regex("frame= *15 ").containsMatchIn(frames))
        }
        file.delete()
        Unit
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

        withTimeout(10_000) { newQueue().interrupted.first { it } }
        assertTrue(outputs.none(::exists))

        // The next start has nothing to report
        val next = newQueue()
        delay(1_000)
        assertFalse(next.interrupted.value)
    }

    private suspend fun assertServiceStops() {
        val notifications = app.getSystemService(NotificationManager::class.java)
        withTimeout(5_000) { while (inForeground() || notifications.activeNotifications.isNotEmpty()) delay(100) }
    }

    /** Not told from the notification, which Android 12+ shows up to 10 s later */
    @Suppress("DEPRECATION") // still returns the services of the app itself
    private fun inForeground() = app.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == JobForegroundService::class.java.name && it.foreground }
}
