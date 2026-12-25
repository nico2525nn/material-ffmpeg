package dev.materialffmpeg.preset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandBuilderTest {

    private fun probe(
        vcodec: String? = "h264", acodec: String? = "aac", format: String = "mov,mp4,m4a,3gp,3g2,mj2",
        space: String = "bt709", trc: String = "bt709", vbr: Long = 10_000_000,
    ): MediaInfo {
        val streams = buildList {
            if (vcodec != null) add("""{"codec_type":"video","codec_name":"$vcodec","width":1920,"height":1080,
                "avg_frame_rate":"30/1","pix_fmt":"yuv420p","bit_rate":"$vbr","color_space":"$space",
                "color_primaries":"${if (space == "bt2020nc") "bt2020" else "bt709"}","color_transfer":"$trc","color_range":"tv"}""")
            if (acodec != null) add("""{"codec_type":"audio","codec_name":"$acodec","channels":2,"sample_rate":"48000","bit_rate":"128000"}""")
        }
        return MediaInfo.parse("""{"streams":[${streams.joinToString(",")}],
            "format":{"format_name":"$format","duration":"60.5","size":"80000000","bit_rate":"10500000"}}""")
    }

    private val qti = CommandBuilder(hw = { codec, _, _, mode ->
        when {
            codec != VideoCodec.HEVC || mode == RateMode.CQ -> null
            else -> HwEncoder("c2.qti.hevc.encoder", codec, setOf(RateMode.VBR, RateMode.CBR), 100_000, true, operatingRate = 240)
        }
    })
    private fun build(s: OutputSettings, info: MediaInfo = probe()) = qti.build(s, info, "IN", "OUT")

    @Test fun defaultsAreRemux() {
        val s = CommandBuilder.defaults(probe())
        assertEquals(OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy), s)
        val r = build(s)
        assertTrue(r.problems.isEmpty())
        assertEquals(listOf("-y", "-i", "IN", "-map", "0:V:0", "-map", "0:a", "-c:v", "copy", "-c:a", "copy",
            "-movflags", "+faststart", "-f", "mp4", "OUT"), r.args)
    }

    @Test fun audioOnlyDefaults() {
        assertEquals(Container.MP3, CommandBuilder.defaults(probe(vcodec = null, acodec = "mp3")).container)
    }

    @Test fun hardwareHevcIncludesCodecNameAndOperatingRate() {
        val v = probe().video!!
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, v)
        val r = build(OutputSettings(Container.MP4, e, AudioSettings.Copy))
        assertTrue(r.problems.isEmpty())
        assertTrue(r.args.containsAll(listOf("hevc_mediacodec", "-codec_name", "c2.qti.hevc.encoder", "-operating_rate", "240",
            "-bitrate_mode", "vbr", "-tag:v", "hvc1")))
        assertTrue(r.args[r.args.indexOf("-vf") + 1].endsWith("setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709"))
        assertEquals(e.bitrateKbps, 4354) // 1920*1080*30*0.07
    }

    @Test fun missingHardwareEncoderIsAProblem() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.H264_MEDIACODEC, probe().video!!)
        val r = build(OutputSettings(Container.MP4, e, AudioSettings.Copy))
        assertTrue(r.problems.single() is Problem.NoHardwareEncoder)
    }

    @Test fun x264CrfWithPresetScaleAndFps() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, probe().video!!).copy(height = 720, fps = 24.0, quality = 20)
        val args = build(OutputSettings(Container.MKV, e, AudioSettings.Encode(AudioEncoder.OPUS, 96))).args
        assertEquals("scale=-2:720:flags=bicubic,fps=24,format=yuv420p", args[args.indexOf("-vf") + 1])
        assertTrue(args.containsAll(listOf("libx264", "-preset", "veryfast", "-crf", "20", "-c:a", "libopus", "-b:a", "96k")))
    }

    @Test fun x265TenBitKeepsHdrTags() {
        val info = probe(space = "bt2020nc", trc = "smpte2084")
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX265, info.video!!).copy(tenBit = true)
        val args = build(OutputSettings(Container.MKV, e, AudioSettings.Copy), info).args
        assertEquals("format=yuv420p10le", args[args.indexOf("-vf") + 1])
        // SW encoders inherit color info automatically, so it is not set explicitly
        assertFalse(args.contains("-color_trc"))
    }

    @Test fun hdrToEightBitIsToneMapped() {
        val info = probe(space = "bt2020nc", trc = "smpte2084")
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!)
        val args = build(OutputSettings(Container.MP4, e, AudioSettings.Copy), info).args
        assertEquals("setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=smpte2084,tonemap_lut,format=yuv420p", args[args.indexOf("-vf") + 1])
        // Fewer pixels to tone-map
        val small = build(OutputSettings(Container.MP4, e.copy(height = 720), AudioSettings.Copy), info).args
        assertTrue(small[small.indexOf("-vf") + 1].startsWith("scale=-2:720:flags=bicubic,setparams="))
        // HDR in the color space of HD: only the general filters know what to do
        val odd = info.copy(video = info.video.copy(colorSpace = "bt709"))
        assertTrue(build(OutputSettings(Container.MP4, e, AudioSettings.Copy), odd).args.any { "tonemap=hable" in it })
    }

    private val direct = CommandBuilder(
        { codec, _, _, _ -> HwEncoder("c2.x.encoder", codec, setOf(RateMode.VBR), null, true, direct = true) },
        { HwDecoder("c2.x.decoder", direct = true) },
    )

    @Test fun framesGoStraightToTheHardwareEncoder() {
        val info = probe()
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, info.video!!)
        val s = OutputSettings(Container.MP4, e, AudioSettings.Copy)
        val r = direct.build(s, info, "IN", "OUT")
        assertEquals(CommandBuilder.Decoding.DIRECT, r.decoding)
        assertTrue(r.args.indexOf("-hwaccel_output_format") < r.args.indexOf("-i"))
        assertEquals("setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709", r.args[r.args.indexOf("-vf") + 1])
        assertEquals("1", r.args[r.args.lastIndexOf("-ndk_codec") + 1])
        assertFalse("-operating_rate" in r.args)

        fun decoding(s: OutputSettings, info: MediaInfo = probe(), extra: List<String> = emptyList()) = direct.build(s, info, "IN", "OUT", extra).decoding
        fun video(change: VideoStream.() -> VideoStream) = info.copy(video = info.video.change())
        // Whatever needs the pixels in memory
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s.copy(video = e.copy(height = 720))))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s.copy(video = e.copy(fps = 15.0))))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s.copy(container = Container.MKV)))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s, extra = listOf("-vf", "hflip")))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s, video { copy(colorRange = "pc", pixFmt = "yuvj420p") }))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s, video { copy(width = 1278, height = 718) }))
        // Turned video keeps its tag, and the same height is no scaling
        assertEquals(CommandBuilder.Decoding.DIRECT, decoding(s.copy(video = e.copy(height = 1920)), video { copy(rotation = 90) }))
        // What HW decoders get wrong. 10-bit video would lose 2 bits
        assertEquals(CommandBuilder.Decoding.SOFTWARE, decoding(s, video { copy(pixFmt = "yuv420p10le") }))
        assertEquals(CommandBuilder.Decoding.SOFTWARE, decoding(s, video { copy(interlaced = true) }))
        assertEquals(CommandBuilder.Decoding.SOFTWARE, decoding(s, video { copy(pixFmt = "yuv422p") }))
        assertEquals(CommandBuilder.Decoding.SOFTWARE, direct.build(s, info, "IN", "OUT", hardwareDecoding = false).decoding)
    }

    @Test fun softwareEncodersGetHardwareDecodingForLargeVideo() {
        val info = probe()
        val s = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!), AudioSettings.Copy)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, direct.build(s, info, "", "").decoding)
        val large = info.video.copy(width = 3840, height = 2160)
        val r = direct.build(s, info.copy(video = large), "", "")
        assertEquals(CommandBuilder.Decoding.HARDWARE, r.decoding)
        assertFalse("-hwaccel_output_format" in r.args)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, direct.build(s, info.copy(video = large.copy(pixFmt = "yuv420p10le")), "", "").decoding)
    }

    /** The codec may report other color tags than the file */
    @Test fun hardwareDecodedFramesGetTheTagsOfTheFile() {
        val info = probe()
        fun filters(e: VideoEncoder, change: VideoStream.() -> VideoStream): String {
            val i = info.copy(video = info.video!!.copy(width = 3840, height = 2160).change())
            val s = OutputSettings(Container.MKV, CommandBuilder.defaultEncode(e, i.video!!), AudioSettings.Copy)
            return direct.build(s, i, "", "").args.let { it[it.indexOf("-vf") + 1] }
        }
        val untagged: VideoStream.() -> VideoStream = { copy(colorSpace = null, colorPrimaries = null, colorTransfer = null, colorRange = null) }
        assertEquals("setparams=colorspace=unknown:color_primaries=unknown:color_trc=unknown:range=tv,format=yuv420p", filters(VideoEncoder.LIBX264, untagged))
        val full = filters(VideoEncoder.HEVC_MEDIACODEC) { copy(colorSpace = "smpte170m", pixFmt = "yuvj420p", colorRange = "pc") }
        assertTrue(full, full.startsWith("setparams=colorspace=smpte170m:color_primaries=bt709:color_trc=bt709:range=pc,"))
        assertTrue(filters(VideoEncoder.LIBX264) { copy(colorSpace = "ycgco") }.startsWith("setparams=colorspace=bt709:"))
    }

    @Test fun invalidColorTagsAreFixed() {
        val info = probe(space = "ycgco", trc = "log316")
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!)
        val args = build(OutputSettings(Container.MP4, e, AudioSettings.Copy), info).args
        assertTrue(args[args.indexOf("-vf") + 1].startsWith("setparams=colorspace=bt709"))
    }

    @Test fun missingColorTagsAreLeftAlone() {
        val info = MediaInfo.parse("""{"streams":[{"codec_type":"video","codec_name":"h264","width":1280,"height":720,
            "avg_frame_rate":"30/1","pix_fmt":"yuv420p"}],"format":{"duration":"1"}}""")
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!)
        val args = build(OutputSettings(Container.MP4, e, AudioSettings.Disabled), info).args
        assertEquals("format=yuv420p", args[args.indexOf("-vf") + 1])
        assertFalse(args.contains("-colorspace"))
    }

    @Test fun vp9CrfUsesZeroBitrate() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBVPX_VP9, probe().video!!)
        val args = build(OutputSettings(Container.WEBM, e, AudioSettings.Encode(AudioEncoder.OPUS, 128))).args
        assertTrue(args.containsAll(listOf("-deadline", "realtime", "-cpu-used", "6", "-crf", "32", "-b:v", "0")))
    }

    @Test fun incompatibleCopyIsAProblem() {
        val r = build(OutputSettings(Container.WEBM, VideoSettings.Copy, AudioSettings.Copy))
        assertEquals(2, r.problems.size)
    }

    @Test fun trimWithCopy() {
        val r = build(OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy, startUs = 10_000_000, endUs = 25_500_000))
        assertEquals(listOf("-y", "-ss", "10", "-to", "25.5", "-i", "IN"), r.args.take(7))
        assertTrue(r.args.containsAll(listOf("-avoid_negative_ts", "make_zero")))
    }

    @Test fun mkvFullCopyMapsEverything() {
        val r = build(OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Copy))
        assertEquals(listOf("-map", "0:V", "-map", "0:a"), r.args.drop(3).take(4))
    }

    @Test fun audioOnlyContainerDropsVideo() {
        val r = build(OutputSettings(Container.M4A, VideoSettings.Copy, AudioSettings.Copy))
        assertTrue(r.args.contains("-vn"))
        assertTrue(r.problems.isEmpty())
    }

    @Test fun extraArgsGoBeforeOutput() {
        val r = qti.build(OutputSettings(Container.MKV, VideoSettings.Copy, AudioSettings.Copy), probe(), "IN", "OUT",
            extraArgs = listOf("-metadata", "title=x"))
        assertEquals(listOf("-metadata", "title=x", "-f", "matroska", "OUT"), r.args.takeLast(5))
    }

    /** FFmpeg would label it Main 10 but encode 8-bit frames */
    @Test
    fun hwTenBitIsAProblem() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, probe().video!!).copy(tenBit = true)
        assertEquals(listOf(Problem.NoTenBit("hevc_mediacodec")), build(OutputSettings(Container.MP4, e, AudioSettings.Copy)).problems)
    }

    @Test
    fun hwUnsupportedModeIsProblem() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, probe().video!!).copy(mode = RateMode.CQ)
        val r = qti.build(OutputSettings(Container.MP4, e, AudioSettings.Copy), probe(), "in", "out")
        assertTrue(r.problems.isNotEmpty())
    }

    @Test
    fun hwBitrateClampedToMax() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, probe().video!!).copy(bitrateKbps = 500_000)
        val a = qti.build(OutputSettings(Container.MP4, e, AudioSettings.Copy), probe(), "in", "out").args.joinToString(" ")
        assertTrue(a, "-b:v 100000k" in a)
    }

    @Test
    fun customEncoderWithOptions() {
        val v = VideoSettings.Custom("libaom-av1", bitrateKbps = 2000, pixFmt = "yuv420p", options = mapOf("cpu-used" to "8"))
        val au = AudioSettings.Custom("libopus", bitrateKbps = 96, options = mapOf("vbr" to "on"))
        val a = qti.build(OutputSettings(Container.MKV, v, au), probe(), "in", "out").args.joinToString(" ")
        assertTrue(a, "-vf format=yuv420p -c:v libaom-av1 -b:v 2000k -cpu-used 8" in a)
        assertTrue(a, "-c:a libopus -b:a 96k -vbr on" in a)
    }

    @Test
    fun parseEncodersList() {
        val text = """
            Encoders:
             V..... = Video
             ------
             V....D libx264              libx264 H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10 (codec h264)
             V..X.. hevc_mediacodec      MediaCodec HEVC encoder (codec hevc)
             A....D libopus              libopus Opus (codec opus)
             S..... ass                  ASS (Advanced SubStation Alpha) subtitle (codec ass)
        """.trimIndent()
        val list = FfmpegHelp.parseEncoders(text)
        assertEquals(listOf("libx264", "hevc_mediacodec", "libopus", "ass"), list.map { it.name })
        assertTrue(list[1].experimental && list[1].isHardware)
        assertTrue(list[2].isAudio)
    }

    @Test
    fun parseEncoderHelp() {
        val text = """
Encoder libx264 [libx264 H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10]:
    General capabilities: dr1 delay threads 
    Threading capabilities: other
    Supported pixel formats: yuv420p yuvj420p yuv422p yuv420p10le
libx264 AVOptions:
  -preset            <string>     E..V....... Set the encoding preset (cf. x264 --fullhelp) (default "medium")
  -crf               <float>      E..V....... Select the quality for constant quality mode (from -1 to FLT_MAX) (default -1)
  -aq-mode           <int>        E..V....... AQ method (from -1 to INT_MAX) (default -1)
     none            0            E..V.......
     variance        1            E..V....... Variance AQ (complexity mask)
  -tune              <string>     E..V....... Tune the encoding params (cf. x264 --fullhelp)
"""
        val h = FfmpegHelp.parseEncoderHelp("libx264", text)
        assertEquals(listOf("yuv420p", "yuvj420p", "yuv422p", "yuv420p10le"), h.pixFmts)
        assertEquals(listOf("preset", "crf", "aq-mode", "tune"), h.options.map { it.name })
        assertEquals("medium", h.options[0].default)
        assertEquals("-1" to "FLT_MAX", h.options[1].min to h.options[1].max)
        assertEquals(listOf("none", "variance"), h.options[2].constants.map { it.first })
        assertEquals("Select the quality for constant quality mode", h.options[1].help)
    }

    /** FFmpeg takes the color tags from the frame, so the filter has to set all of them */
    @Test
    fun hwTagsComeFromTheFilter() {
        fun tags(info: MediaInfo) = build(OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, info.video!!), AudioSettings.Copy), info)
            .args.let { it[it.indexOf("-vf") + 1] }.substringAfterLast("setparams=")
        assertEquals("colorspace=bt709:color_primaries=bt709:color_trc=bt709", tags(probe(space = "bt2020nc", trc = "smpte2084"))) // tone-mapped
        assertEquals("colorspace=smpte170m:color_primaries=bt709:color_trc=smpte170m", tags(probe(space = "smpte170m", trc = "smpte170m")))
    }

    @Test
    fun unusualButValidColorTagsAreKept() {
        val info = probe(space = "bt2020nc", trc = "bt2020-10")
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!)
        val args = build(OutputSettings(Container.MP4, e, AudioSettings.Copy), info).args
        assertEquals("format=yuv420p", args[args.indexOf("-vf") + 1])
    }

    /** iPhone videos have a second audio track FFmpeg cannot decode */
    @Test
    fun undecodableAudioIsLeftOut() {
        val base = probe()
        val info = base.copy(audio = listOf(base.audio[0].copy(index = 1), base.audio[0].copy(index = 2, codec = "apple_apac")))
        val d = CommandBuilder.defaults(info)
        assertEquals(AudioSettings.Copy, d.audio)
        val r = build(d, info)
        assertTrue(r.problems.isEmpty())
        assertEquals("0:1", r.args[r.args.lastIndexOf("-map") + 1])
        assertEquals(listOf(Note.AudioDropped(listOf("apple_apac"), undecodable = true)), r.notes)
    }

    @Test
    fun losingAllAudioIsReported() {
        val base = probe()
        val info = base.copy(audio = listOf(base.audio[0].copy(index = 1, codec = "ac4")))
        val r = build(CommandBuilder.defaults(info), info)
        assertTrue(r.problems.isEmpty())
        assertEquals(listOf(Note.AudioDropped(listOf("ac4"), undecodable = true)), r.notes)
    }

    @Test
    fun endAtZeroIsAProblem() {
        assertEquals(listOf(Problem.EndBeforeStart), build(OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy, endUs = 0)).problems)
    }

    @Test
    fun timeDoesNotDependOnTheLocale() {
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("10.5", CommandBuilder.time(10_500_000))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun switchingToSoftwareKeepsTheSettings() {
        val v = probe().video!!
        val hw = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, v).copy(mode = RateMode.CBR, bitrateKbps = 7000, height = 720, fps = 24.0, tenBit = true)
        val sw = CommandBuilder.switchEncoder(hw, VideoEncoder.LIBX265, v)
        assertEquals(listOf(RateMode.CBR, 7000, 720, 24.0, true), listOf(sw.mode, sw.bitrateKbps, sw.height, sw.fps, sw.tenBit))
        assertEquals("fast", sw.preset)
    }

    @Test
    fun settingsSurviveSerialization() {
        val s = OutputSettings(Container.MKV, VideoSettings.Custom("ffv1", options = mapOf("level" to "3")),
            AudioSettings.Encode(AudioEncoder.OPUS, 96, 2), startUs = 1, extraArgs = "-metadata title=x")
        val json = kotlinx.serialization.json.Json
        assertEquals(s, json.decodeFromString(OutputSettings.serializer(), json.encodeToString(OutputSettings.serializer(), s)))
    }
}
