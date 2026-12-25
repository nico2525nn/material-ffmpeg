package dev.materialffmpeg.preset

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Whatever [CommandBuilder] reports as runnable has to run: this puts the combinations of awkward inputs, containers and
 * encoders through the ffmpeg of the build machine. Skipped when there is none (HW encoders are tested on devices).
 */
class CompatibilityTest {

    private val builder = CommandBuilder(hw = { _, _, _, _ -> null })

    @Test
    fun defaultsRunInEveryContainer() = check(
        inputs.flatMap { (name, info) ->
            val d = builder.adapt(builder.initial(), info)
            assertTrue("$name: the defaults must be runnable", builder.build(d, info, "", "").problems.isEmpty())
            Container.entries.map { Case(name, d.copy(container = it)) }
        },
    )

    @Test
    fun copyRunsWhereOffered() = check(
        inputs.keys.flatMap { i -> Container.entries.map { Case(i, OutputSettings(it, VideoSettings.Copy, AudioSettings.Copy)) } },
    )

    /** The other direction: what fits must not be refused. Tried with every audio codec this ffmpeg can encode */
    @Test
    fun audioCopyIsOfferedWhereItFits() {
        val names = exec(listOf("ffmpeg", "-hide_banner", "-encoders")).second.lines()
            .mapNotNull { Regex("""^ A\S{5} (\w+) """).find(it)?.groupValues?.get(1) } - "eac3" // NUT calls it ac3
        val wrong = names.parallelStream().map { encoder ->
            // Some only take the format of phone calls
            val source = listOf("48000" to "2", "44100" to "1", "16000" to "1", "8000" to "1").firstNotNullOfOrNull { (rate, channels) ->
                File(dir, "copy-$encoder-$rate.nut").takeIf { f ->
                    exec(listOf("ffmpeg", "-v", "error", "-nostdin", "-y", "-f", "lavfi", "-i", "sine=d=0.2", "-ar", rate, "-ac", channels,
                        "-c:a", encoder, "-strict", "-2", f.path)).first == 0 &&
                        exec(listOf("ffprobe", "-v", "error", f.path)).first == 0 // NUT does not hold all of them
                }
            }
            val track = source?.let(::probe)?.audio?.singleOrNull() ?: return@map emptyList()
            // MP4, MOV and WAV take more than what is worth offering, except for PCM
            val containers = if (track.codec.startsWith("pcm_")) listOf(Container.MKV, Container.MOV, Container.WAV) else listOf(Container.MKV)
            containers.mapNotNull { c ->
                val out = File("${source.path}.${c.ext}")
                // MOV writes some codecs it has no tag for, and then they are read as something else
                val fits = exec(listOf("ffmpeg", "-v", "error", "-nostdin", "-y", "-i", source.path, "-c", "copy", out.path)).first == 0 &&
                    probe(out).audio.singleOrNull()?.codec == track.codec
                "${track.codec} in $c: fits=$fits".takeIf { fits != Compatibility.canCopyAudio(track, c) }
            }
        }.toList()
        println("${wrong.size} audio encoders tried")
        assertTrue("no audio encoders", wrong.size > 20)
        assertEquals(emptyList<String>(), wrong.flatten())
    }

    /** The same for the video of pictures and of old formats, which are the ones that do not all fit into MKV */
    @Test
    fun videoCopyToMkvIsOfferedWhereItFits() {
        val wrong = listOf(
            "png" to "", "jpg" to "", "bmp" to "", "tiff" to "", "ppm" to "", "webp" to "", "gif" to "", "mov" to "qtrle", "mov" to "rpza",
            "mov" to "prores", "mov" to "dnxhd -s 1920x1080 -b:v 120M -pix_fmt yuv422p", "rm" to "rv20 -s 352x288", "asf" to "wmv2",
            "flv" to "flv", "flv" to "flashsv2", "avi" to "huffyuv", "mpg" to "mpeg1video",
        ).withIndex().toList().parallelStream().map { (i, case) ->
            val (ext, codec) = case
            val source = File(dir, "video-$i.$ext")
            val encode = if (codec.isEmpty()) emptyList() else listOf("-c:v") + codec.split(" ")
            val (rc, log) = exec(listOf("ffmpeg", "-v", "error", "-nostdin", "-y", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=25", "-frames:v", "1") + encode + source.path)
            check(rc == 0) { "$ext $codec: $log" }
            val name = probe(source).video!!.codec
            val out = File("${source.path}.mkv")
            val fits = exec(listOf("ffmpeg", "-v", "error", "-nostdin", "-y", "-i", source.path, "-c", "copy", out.path)).first == 0 &&
                exec(listOf("ffmpeg", "-v", "error", "-xerror", "-nostdin", "-i", out.path, "-f", "null", "-")).first == 0
            "$name: fits=$fits".takeIf { fits != Compatibility.canCopyVideo(name, Container.MKV) }
        }.toList().filterNotNull()
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun videoEncodersRun() = check(
        inputs.filter { it.value.hasVideo }.flatMap { (i, info) ->
            VideoEncoder.entries.filter { !it.hardware }.flatMap { encoder ->
                val base = CommandBuilder.defaultEncode(encoder, info.video!!).copy(preset = encoder.presets.let { if (encoder.codec == VideoCodec.H264 || encoder.codec == VideoCodec.HEVC) it.first() else it.last() })
                encoder.rateModes.map { base.copy(mode = it) } + base.copy(height = 90, fps = 12.5) +
                    listOf(base.copy(tenBit = true)).filter { encoder.supports10Bit }
            }.map { Case(i, OutputSettings(Container.MKV, it, AudioSettings.Disabled)) }
        },
    )

    @Test
    fun videoEncodersRunInEveryContainer() = check(
        VideoEncoder.entries.filter { !it.hardware }.flatMap { encoder ->
            val e = CommandBuilder.defaultEncode(encoder, inputs.getValue("subs.mkv").video!!)
            Container.entries.map { Case("subs.mkv", OutputSettings(it, e, AudioSettings.Encode(AudioEncoder.OPUS, 128))) }
        },
    )

    @Test
    fun audioEncodersRun() = check(
        inputs.filter { it.value.hasAudio }.keys.flatMap { i ->
            Container.entries.flatMap { c ->
                AudioEncoder.entries.filter { Compatibility.canEncodeAudio(it, c) }.flatMap { encoder ->
                    // The bitrate limits do not depend on the container, so all of them are tried in MKV only
                    val bitrates = if (encoder.lossless) listOf(0) else if (c == Container.MKV) listOf(64, 128, 320) else listOf(encoder.defaultKbps)
                    listOf(null, 1, 2, 6).flatMap { ch -> bitrates.map { Case(i, OutputSettings(c, VideoSettings.Disabled, AudioSettings.Encode(encoder, it, ch))) } }
                }
            }
        },
    )

    @Test
    fun experimentalEncodersRun() = check(
        listOf(
            Case("base.mp4", OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Custom("opus", experimental = true))),
            Case("base.mp4", OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Custom("vorbis", experimental = true, channels = 2))),
            Case("odd.mkv", OutputSettings(Container.MKV, VideoSettings.Custom("libx265"), AudioSettings.Disabled)),
        ),
    )

    /** Subtitles that fit are kept: text is converted where needed, pictures only fit into MKV */
    @Test
    fun subtitlesAreKept() {
        fun subtitles(input: String, s: OutputSettings) = run(Case(input, s)).let { (out, log) ->
            assertTrue(log, out != null)
            probe(out!!).subtitles.map { it.codec }
        }
        val x264 = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, inputs.getValue("subs.mkv").video!!).copy(preset = "ultrafast")
        val aac = AudioSettings.Encode(AudioEncoder.AAC, 128)
        assertEquals(listOf("subrip", "ass", "hdmv_pgs_subtitle"), subtitles("subs.mkv", OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Copy)))
        assertEquals(listOf("subrip", "ass", "hdmv_pgs_subtitle"), subtitles("subs.mkv", OutputSettings(Container.MKV, x264, aac)))
        assertEquals(listOf("mov_text", "mov_text"), subtitles("subs.mkv", OutputSettings(Container.MP4, x264, aac)))
        assertEquals(listOf("subrip"), subtitles("timecode.mov", OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Copy)))
        assertEquals(listOf("mov_text"), subtitles("timecode.mov", OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy)))
        val notes = builder.build(OutputSettings(Container.MP4, x264, aac), inputs.getValue("subs.mkv"), "", "").notes
        assertEquals(listOf(Note.SubtitlesDropped(Container.MP4, listOf("hdmv_pgs_subtitle"))), notes)
    }

    /** The font is kept in MKV, the cover does not turn into a video track */
    @Test
    fun attachmentsAreKeptWithoutTheCover() {
        val x264 = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, inputs.getValue("attachments.mkv").video!!).copy(preset = "ultrafast")
        for (video in listOf(VideoSettings.Copy, x264)) {
            val (out, log) = run(Case("attachments.mkv", OutputSettings(Container.MKV, video, AudioSettings.Copy)))
            assertTrue(log, out != null)
            val info = probe(out!!)
            assertEquals(listOf(1, 1, false), listOf(info.videoCount, info.attachments.size, info.hasCover))
        }
        assertEquals(listOf(Note.CoverDropped), builder.build(OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Copy), inputs.getValue("attachments.mkv"), "", "").notes)
    }

    // --- Running ---------------------------------------------------------------------------

    private data class Case(val input: String, val settings: OutputSettings)

    private fun check(cases: List<Case>) {
        val runnable = cases.filter { builder.build(it.settings, inputs.getValue(it.input), "", "").problems.isEmpty() }
        assertTrue("nothing to run", runnable.isNotEmpty())
        val failures = runnable.parallelStream().map { c -> run(c).let { (out, log) -> if (out == null) "$c\n$log" else { out.delete(); null } } }
            .toList().filterNotNull()
        println("${runnable.size} of ${cases.size} combinations are offered, ${failures.size} failed")
        assertTrue("${failures.size} of ${runnable.size} failed:\n\n" + failures.take(12).joinToString("\n\n"), failures.isEmpty())
    }

    /** The output, or null and why */
    private fun run(c: Case): Pair<File?, String> {
        val out = File.createTempFile("out", "." + c.settings.container.ext, dir)
        val args = builder.build(c.settings, inputs.getValue(c.input), File(dir, c.input).path, out.path).args
        val (rc, log) = exec(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-threads", "1") + args)
        return if (rc == 0 && out.length() > 0) out to log else null to "ffmpeg ${args.joinToString(" ")}\n${log.lines().take(4).joinToString("\n")}"
    }

    private companion object {
        lateinit var dir: File
        lateinit var inputs: Map<String, MediaInfo>

        fun exec(cmd: List<String>): Pair<Int, String> {
            // The filter exists only in the FFmpeg of the app (patch 0006). This is what it stands for
            val p = ProcessBuilder(cmd.map { it.replace("tonemap_lut", "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv") })
                .redirectErrorStream(true).start()
            p.outputStream.close()
            val text = p.inputStream.bufferedReader().readText()
            check(p.waitFor(60, TimeUnit.SECONDS)) { "timeout: $cmd" }
            return p.exitValue() to text
        }

        fun probe(f: File) = MediaInfo.parse(exec(listOf("ffprobe") + MediaInfo.PROBE_ARGS + listOf("-v", "quiet", f.path)).second)

        fun available(tool: String) = try { exec(listOf(tool, "-version")).first == 0 } catch (_: java.io.IOException) { false }

        /** A PGS stream with a single empty segment; it is only ever copied */
        fun pgs() = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).run { writeBytes("PG"); writeInt(9000); writeInt(0); writeByte(0x80); writeShort(0) }
        }.toByteArray()

        @JvmStatic @BeforeClass
        fun createInputs() {
            assumeTrue("ffmpeg and ffprobe are needed", available("ffmpeg") && available("ffprobe"))
            dir = File.createTempFile("mff", "").apply { delete(); mkdirs() }
            File(dir, "s.srt").writeText("1\n00:00:00,000 --> 00:00:00,200\nこんにちは\n")
            File(dir, "p.sup").writeBytes(pgs())
            fun video(size: String, filter: String = "null") = listOf("-f", "lavfi", "-i", "testsrc2=s=$size:r=25:d=0.4,$filter")
            fun audio(layout: String, rate: Int) = listOf("-f", "lavfi", "-i", "sine=r=$rate:d=0.4,aformat=channel_layouts=$layout")
            fun make(name: String, vararg args: List<String>) {
                val (rc, log) = exec(listOf("ffmpeg", "-loglevel", "error", "-nostdin", "-y") + args.flatMap { it } + File(dir, name).path)
                check(rc == 0) { "$name: $log" }
            }
            fun s(text: String) = text.split(" ")
            make("base.mp4", video("320x180"), audio("stereo", 48000), s("-c:v libx264 -pix_fmt yuv420p -c:a aac"))
            make("odd.mkv", video("161x91"), audio("5.1(side)", 48000), s("-c:v ffv1 -pix_fmt yuv444p -c:a ac3"))
            make("subs.mkv", video("320x180"), audio("stereo", 44100), audio("mono", 22050),
                listOf("-i", File(dir, "s.srt").path, "-i", File(dir, "s.srt").path, "-i", File(dir, "p.sup").path),
                s("-map 0 -map 1 -map 2 -map 3 -map 4 -map 5 -c:v libx264 -pix_fmt yuv420p -c:a:0 libmp3lame -c:a:1 flac -c:s:0 srt -c:s:1 ass -c:s:2 copy"))
            make("timecode.mov", video("320x180"), audio("stereo", 48000), listOf("-i", File(dir, "s.srt").path),
                s("-c:v libx264 -pix_fmt yuv420p -c:a pcm_s16le -c:s mov_text -timecode 01:00:00:00"))
            // What fan-subtitled files look like: a font and a cover, much smaller than the (odd-sized) video
            File(dir, "font.ttf").writeBytes(ByteArray(64))
            exec(listOf("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=64x64", "-frames:v", "1", File(dir, "cover.jpg").path))
            make("attachments.mkv", video("321x181"), audio("stereo", 48000),
                s("-c:v ffv1 -pix_fmt yuv444p -c:a aac"),
                listOf("-attach", File(dir, "font.ttf").path, "-metadata:s:t:0", "mimetype=application/x-truetype-font", "-metadata:s:t:0", "filename=font.ttf",
                    "-attach", File(dir, "cover.jpg").path, "-metadata:s:t:1", "mimetype=image/jpeg", "-metadata:s:t:1", "filename=cover.jpg"))
            make("two-videos.mp4", video("320x180"), video("160x90"), audio("stereo", 48000), s("-map 0 -map 1 -map 2 -c:v libx264 -pix_fmt yuv420p -c:a aac"))
            make("planar.mov", video("320x180"), audio("stereo", 48000), s("-c:v libx264 -pix_fmt yuv420p -c:a pcm_f32be"))
            make("vp9.mkv", video("320x180"), audio("stereo", 48000), listOf("-i", File(dir, "s.srt").path), s("-c:v libvpx-vp9 -cpu-used 8 -deadline realtime -c:a libopus -c:s srt"))
            make("hdr10.mkv", video("320x180", "format=yuv420p10le,setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=smpte2084:range=tv"), s("-c:v ffv1"))
            make("hlg-untagged.mkv", video("320x180", "format=yuv420p10le,setparams=color_trc=arib-std-b67"), s("-c:v ffv1"))
            make("bogus-tags.mkv", video("320x180", "format=yuv420p,setparams=colorspace=ycgco:color_trc=log316"), s("-c:v ffv1"))
            make("odd.gif", video("161x91"))
            make("still.png", video("161x91"), s("-frames:v 1"))
            make("fullrange.avi", video("320x180"), audio("mono", 8000), s("-c:v mjpeg -pix_fmt yuvj420p -c:a pcm_s16le"))
            make("cover.m4a", audio("stereo", 48000), listOf("-i", File(dir, "still.png").path), s("-map 0 -map 1 -c:a aac -c:v png -disposition:v attached_pic"))
            make("call.wav", audio("mono", 8000))
            make("call.mp3", audio("mono", 8000))
            make("hires.flac", audio("stereo", 96000))
            make("surround.wav", audio("5.1", 44100))
            inputs = dir.listFiles()!!.filter { it.name !in setOf("s.srt", "p.sup", "font.ttf", "cover.jpg") }.associate { it.name to probe(it) }.toSortedMap()
            check(inputs.getValue("subs.mkv").subtitles.size == 3)
            check(inputs.getValue("attachments.mkv").let { it.hasCover && it.attachments.size == 1 })
        }

        @JvmStatic @AfterClass
        fun cleanUp() { if (::dir.isInitialized) dir.deleteRecursively() }
    }
}
