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

    private val remux = OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy)

    @Test fun copyIsRemux() {
        val r = build(qti.adapt(remux, probe()))
        assertTrue(r.problems.isEmpty())
        assertEquals(listOf("-y", "-i", "IN", "-map", "0:V:0", "-map", "0:a", "-c:v", "copy", "-c:a", "copy",
            "-movflags", "+faststart", "-f", "mp4", "OUT"), r.args)
    }

    @Test fun audioOnlyDefaults() {
        assertEquals(Container.MP3, qti.adapt(qti.initial(), probe(vcodec = null, acodec = "mp3")).container)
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
        // Frames can be left out, but a buffer cannot be drawn twice
        assertEquals(CommandBuilder.Decoding.DIRECT, decoding(s.copy(video = e.copy(fps = 15.0))))
        assertEquals(CommandBuilder.Decoding.HARDWARE, decoding(s.copy(video = e.copy(fps = 60.0))))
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

    @Test fun theGpuScalesAndConverts() {
        fun gpu(colors: SurfaceColors, hdr: Boolean = true) = CommandBuilder(
            { codec, _, _, _ -> HwEncoder("c2.x.encoder", codec, setOf(RateMode.VBR), null, true, direct = true, gpu = colors, gpuHdr = hdr) },
            { HwDecoder("c2.x.decoder", direct = true) },
        )
        val info = probe()
        val v = info.video!!
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, v)
        fun build(v: VideoStream, e: VideoSettings.Encode, colors: SurfaceColors = SurfaceColors.BT709, hdr: Boolean = true) =
            gpu(colors, hdr).build(OutputSettings(Container.MP4, e, AudioSettings.Copy), info.copy(video = v), "IN", "OUT")
        fun filters(r: CommandBuilder.Result) = r.args[r.args.indexOf("-vf") + 1]
        val bt709 = "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709"

        val small = build(v, e.copy(height = 720, fps = 15.0))
        assertEquals(CommandBuilder.Decoding.GPU, small.decoding)
        assertTrue("mediacodec=mc,gl=1" in small.args)
        assertEquals("1", small.args[small.args.lastIndexOf("-ndk_codec") + 1])
        assertEquals("$bt709:range=tv,fps=15,scale_mediacodec=1280:720", filters(small))
        assertEquals("$bt709:range=tv,scale_mediacodec=1280:720:out=smpte170m", filters(build(v, e.copy(height = 720), SurfaceColors.BT601)))
        // The size before turning
        assertEquals("$bt709:range=tv,scale_mediacodec=1280:720", filters(build(v.copy(rotation = 90), e.copy(height = 1280))))
        // What the encoder cannot take as it is
        assertEquals("$bt709:range=pc,scale_mediacodec=1920:1080", filters(build(v.copy(colorRange = "pc", pixFmt = "yuvj420p"), e)))
        assertEquals("$bt709:range=tv,scale_mediacodec=1278:718", filters(build(v.copy(width = 1278, height = 718), e)))
        // DIRECT is still the first choice
        assertEquals(CommandBuilder.Decoding.DIRECT, build(v, e).decoding)

        val hdr = v.copy(codec = "hevc", pixFmt = "yuv420p10le", colorSpace = "bt2020nc", colorPrimaries = "bt2020", colorTransfer = "smpte2084")
        assertEquals("setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=smpte2084:range=tv,scale_mediacodec=1920:1080", filters(build(hdr, e)))
        assertEquals(CommandBuilder.Decoding.SOFTWARE, build(hdr, e, hdr = false).decoding)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, build(hdr.copy(colorSpace = "bt709"), e).decoding)
        val sdr = v.copy(codec = "hevc", pixFmt = "yuv420p10le")
        assertEquals(CommandBuilder.Decoding.GPU, build(sdr, e).decoding)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, build(sdr, e, hdr = false).decoding)
        // Colors nobody has tested, and enlarging
        assertEquals(CommandBuilder.Decoding.HARDWARE, build(v.copy(colorTransfer = "linear"), e.copy(height = 720)).decoding)
        assertEquals(CommandBuilder.Decoding.HARDWARE, build(v, e.copy(height = 2160)).decoding)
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

    /** Any other way, FFmpeg would label it Main 10 but encode 8-bit frames */
    @Test
    fun hwTenBitOnlyStraightFromTheDecoder() {
        val encoder = HwEncoder("c2.qti.hevc.encoder", VideoCodec.HEVC, setOf(RateMode.VBR), null, true, direct = true, directTenBit = true)
        val builder = CommandBuilder({ codec, _, _, _ -> encoder.takeIf { codec == VideoCodec.HEVC } }, { HwDecoder("c2.qti.hevc.decoder", direct = true) })
        fun hevc(pixFmt: String, trc: String) = probe(vcodec = "hevc", space = "bt2020nc", trc = trc).let { it.copy(video = it.video!!.copy(pixFmt = pixFmt)) }
        val hlg = hevc("yuv420p10le", "arib-std-b67")
        val e = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, hlg.video!!).copy(tenBit = true)
        fun run(info: MediaInfo, e: VideoSettings.Encode, c: Container = Container.MP4, extra: List<String> = emptyList(), hw: Boolean = true) =
            builder.build(OutputSettings(c, e, AudioSettings.Copy), info, "IN", "OUT", extra, hw)

        val r = run(hlg, e)
        assertEquals(emptyList<Problem>(), r.problems)
        assertEquals(CommandBuilder.Decoding.DIRECT, r.decoding)
        assertTrue(r.args.toString(), listOf("-ndk_codec", "1", "-profile:v", "main10") in r.args.windowed(4))
        assertEquals("setparams=colorspace=bt2020nc:color_primaries=bt2020:color_trc=arib-std-b67", r.args[r.args.indexOf("-vf") + 1])

        val refused = listOf(Problem.TenBitNeedsDirect("hevc_mediacodec"))
        assertEquals(refused, run(hlg, e.copy(height = 720)).problems)
        assertEquals(CommandBuilder.Decoding.DIRECT, run(hlg, e.copy(fps = 15.0)).decoding)
        assertEquals(refused, run(hlg, e, Container.MKV).problems)
        assertEquals(refused, run(hlg, e, extra = listOf("-an")).problems)
        assertEquals(refused, run(hlg, e, hw = false).problems)
        assertEquals(refused, run(hevc("yuv420p", "bt709"), e).problems)
        assertEquals(refused, build(OutputSettings(Container.MP4, e, AudioSettings.Copy), hlg).problems)

        // To 8 bits the frames go through memory, where the HW decoder would lose the other two
        assertEquals(CommandBuilder.Decoding.SOFTWARE, run(hlg, e.copy(tenBit = false)).decoding)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, run(hevc("yuv420p10le", "bt709"), e.copy(tenBit = false)).decoding)
        val x265 = CommandBuilder.defaultEncode(VideoEncoder.LIBX265, hlg.video!!).copy(tenBit = true)
        assertEquals(CommandBuilder.Decoding.SOFTWARE, run(hlg.copy(video = hlg.video!!.copy(width = 3840, height = 2160)), x265).decoding)
    }

    /** Settings made before a file is chosen */
    @Test
    fun settingsAreAdaptedToTheFile() {
        val any = CommandBuilder.ANY_VIDEO
        val hd = probe(vbr = 0)
        val uhd = hd.copy(video = hd.video!!.copy(width = 3840, height = 2160))
        val hevc = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, any)
        fun adapt(video: VideoSettings, info: MediaInfo, c: Container = Container.MP4, b: CommandBuilder = qti) = b.adapt(OutputSettings(c, video, AudioSettings.Copy), info)

        // An estimated bitrate follows the size, one that was set stays, up to that of the source
        assertEquals(hevc.bitrateKbps * 4.0, (adapt(hevc, uhd).video as VideoSettings.Encode).bitrateKbps.toDouble(), 4.0)
        assertEquals(5000, (adapt(hevc.copy(bitrateKbps = 5000), uhd).video as VideoSettings.Encode).bitrateKbps)
        assertEquals(2000, (adapt(hevc.copy(bitrateKbps = 5000), probe(vbr = 2_000_000)).video as VideoSettings.Encode).bitrateKbps)
        assertEquals(CommandBuilder.withHeight(hevc, 720, any).bitrateKbps, (adapt(CommandBuilder.withHeight(hevc, 720, any), uhd).video as VideoSettings.Encode).bitrateKbps)
        assertEquals(null, (adapt(CommandBuilder.withHeight(hevc, 1440, any), hd).video as VideoSettings.Encode).height)

        // A HW encoder that cannot do this size or rate control gives way
        val small = CommandBuilder(hw = { codec, w, _, mode ->
            HwEncoder("small", codec, setOf(RateMode.CBR), null, true).takeIf { w <= 1920 && mode in setOf(null, RateMode.CBR) }
        })
        assertEquals(VideoEncoder.LIBX265, (adapt(hevc, uhd, b = small).video as VideoSettings.Encode).encoder)
        assertEquals(RateMode.CBR, (adapt(hevc, hd, b = small).video as VideoSettings.Encode).mode)
        assertEquals(false, (adapt(hevc.copy(tenBit = true), hd).video as VideoSettings.Encode).tenBit)

        // Whatever was chosen runs, unless the choice itself was impossible
        val inputs = listOf(hd, uhd, probe("vp9", "opus", "matroska,webm"), probe("mpeg2video", "mp2", "mpegts"), probe(null, "mp3", "mp3"), probe(null, "flac", "flac"), probe("prores", "pcm_s16le"))
        for (info in inputs) for (c in Container.entries) for (video in listOf(hevc, VideoSettings.Copy)) {
            if (video == hevc && !c.audioOnly && !Compatibility.canEncodeVideo(VideoCodec.HEVC, c)) continue
            assertEquals("${info.video?.codec} ${info.audio[0].codec} $c $video", emptyList<Problem>(), build(adapt(video, info, c), info).problems)
        }
        assertEquals(Container.MP3, adapt(hevc, probe(null, "mp3", "mp3")).container)
        // Leaving out the audio of videos would leave nothing of a song
        for (acodec in listOf("mp3", "aac")) {
            val song = probe(null, acodec, acodec)
            assertEquals(emptyList<Problem>(), build(qti.adapt(OutputSettings(Container.MP3, hevc, AudioSettings.Disabled), song), song).problems)
        }
        val matroska = OutputSettings(Container.MKV, VideoSettings.Disabled, AudioSettings.Copy)
        assertEquals(matroska, qti.adapt(matroska, probe(null, "mp3", "mp3"), forSong = true))
        assertEquals(1L to 2L, qti.adapt(qti.initial().copy(startUs = 1, endUs = 2), probe(null, "mp3", "mp3")).let { it.startUs to it.endUs })
    }

    /** What is changed with a file open also counts for the next one, but not what only comes from that file */
    @Test
    fun changesAreKeptForTheNextFile() {
        val info = probe(vbr = 1_000_000)
        val kept = qti.initial()
        val open = qti.adapt(kept, info)
        assertEquals(kept, CommandBuilder.keep(kept, open, open.copy(startUs = 1_000_000), info.video!!))
        val video = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, info.video!!)
        assertEquals(1000, video.bitrateKbps)
        val changed = CommandBuilder.keep(kept, open, open.copy(video = video), info.video!!)
        assertEquals(CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, CommandBuilder.ANY_VIDEO), changed.video)
        assertEquals(kept.audio, changed.audio)
        // The bitrate of a small file is no wish either, but a lower one is
        assertEquals(700, (CommandBuilder.keep(kept, open, open.copy(video = video.copy(bitrateKbps = 700)), info.video!!).video as VideoSettings.Encode).bitrateKbps)
    }

    /** What [CommandBuilder.adapt] had to change for one file comes back with the next, whatever else is changed meanwhile */
    @Test
    fun adaptingToOneFileIsNoChoice() {
        val small = CommandBuilder(hw = { codec, w, _, _ -> HwEncoder("hw", codec, setOf(RateMode.VBR, RateMode.CQ), null, true).takeIf { w >= 1280 } })
        val any = CommandBuilder.ANY_VIDEO
        fun of(e: VideoSettings) = OutputSettings(Container.MP4, e, AudioSettings.Copy)
        fun change(kept: OutputSettings, info: MediaInfo, transform: (VideoSettings) -> VideoSettings): VideoSettings {
            val open = small.adapt(kept, info)
            return CommandBuilder.keep(kept, open, open.copy(video = transform(open.video)), info.video!!).video
        }
        val sd = probe(vbr = 1_000_000).let { it.copy(video = it.video!!.copy(width = 640, height = 480, fps = 24.0)) }

        // Height, fps and a bitrate of the user, gone for a file that has less
        val x265 = CommandBuilder.withHeight(CommandBuilder.defaultEncode(VideoEncoder.LIBX265, any), 720, any).copy(fps = 30.0, tenBit = true)
        assertEquals(x265.copy(quality = 20), change(of(x265), sd) { (it as VideoSettings.Encode).copy(quality = 20) })
        assertEquals(x265.copy(bitrateKbps = 5000, preset = "slow"), change(of(x265.copy(bitrateKbps = 5000)), sd) { (it as VideoSettings.Encode).copy(preset = "slow") })
        assertEquals(400, (change(of(x265), sd) { (it as VideoSettings.Encode).copy(bitrateKbps = 400) } as VideoSettings.Encode).bitrateKbps)
        // Another encoder is a choice, but not of a size
        assertEquals(720 to VideoEncoder.LIBX264, (change(of(x265), sd) { CommandBuilder.switchEncoder(it, VideoEncoder.LIBX264, sd.video!!) } as VideoSettings.Encode).let { it.height to it.encoder })
        assertEquals(720 to 30.0, change(of(x265), sd) { VideoSettings.Custom("mpeg4", height = it.height, fps = it.fps) }.let { it.height to it.fps })

        // The SW encoder that stands in for the HW encoder, and an encoder that stands in for the copy
        val hw = CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, any)
        assertEquals(VideoEncoder.LIBX265, (small.adapt(of(hw), sd).video as VideoSettings.Encode).encoder)
        assertEquals(hw, change(of(hw), sd) { (it as VideoSettings.Encode).copy(quality = 20) })
        val prores = probe("prores", "pcm_s16le")
        assertEquals(VideoSettings.Copy, change(of(VideoSettings.Copy), prores) { (it as VideoSettings.Encode).copy(quality = 20) })

        // The other files of the batch get what is changed all the same
        fun batch(kept: OutputSettings, info: MediaInfo, transform: (VideoSettings.Encode) -> VideoSettings): VideoSettings {
            val open = small.adapt(kept, info)
            return CommandBuilder.keep(kept, open, open.copy(video = transform(open.video as VideoSettings.Encode)), info.video!!, all = true).video
        }
        assertEquals(VideoSettings.Copy, batch(of(VideoSettings.Copy), prores) { it })
        assertEquals(20 to 720, (batch(of(VideoSettings.Copy), prores) { it.copy(quality = 20, height = 720) } as VideoSettings.Encode).let { it.quality to it.height })
        assertEquals(hw, batch(of(hw), sd) { it })
        assertEquals(VideoEncoder.LIBX265 to 20, (batch(of(hw), sd) { it.copy(quality = 20) } as VideoSettings.Encode).let { it.encoder to it.quality })
        assertEquals(VideoEncoder.LIBX265 to true, (batch(of(hw), sd) { it.copy(tenBit = true) } as VideoSettings.Encode).let { it.encoder to it.tenBit })
        assertEquals(hw.copy(fps = 15.0), batch(of(hw), sd) { it.copy(fps = 15.0) })
        assertEquals(720, (batch(of(x265), sd) { it.copy(quality = 20) } as VideoSettings.Encode).height)

        // A larger size than that of the assumed video, chosen with a larger file
        val uhd = sd.copy(video = sd.video!!.copy(width = 3840, height = 2160, bitRate = 0))
        val large = change(of(hw), uhd) { CommandBuilder.withHeight(it as VideoSettings.Encode, 1440, uhd.video!!) } as VideoSettings.Encode
        assertEquals(1440 to true, large.height to CommandBuilder.hasDefaultBitrate(large, any))
    }

    /** Choosing what is chosen already must not reset the rest */
    @Test
    fun sameEncoderKeepsItsSettings() {
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX265, CommandBuilder.ANY_VIDEO).copy(quality = 18, preset = "slow", options = mapOf("tune" to "grain"))
        assertEquals(e, CommandBuilder.switchEncoder(e, VideoEncoder.LIBX265, CommandBuilder.ANY_VIDEO))
    }

    /** A device without the HW encoder chosen before */
    @Test
    fun missingHardwareIsReplaced() {
        val none = CommandBuilder(hw = { _, _, _, _ -> null })
        assertEquals(VideoEncoder.LIBX264, (none.initial().video as VideoSettings.Encode).encoder)
        val s = OutputSettings(Container.MP4, CommandBuilder.defaultEncode(VideoEncoder.HEVC_MEDIACODEC, CommandBuilder.ANY_VIDEO), AudioSettings.Copy)
        assertEquals(VideoEncoder.LIBX265, (none.usable(s).video as VideoSettings.Encode).encoder)
        assertEquals(s, qti.usable(s))
    }

    /** Settings made for one file, used with others */
    @Test
    fun settingsAreFittedToAnotherFile() {
        val info = probe()
        val e = CommandBuilder.defaultEncode(VideoEncoder.LIBX264, info.video!!, height = 1080).copy(fps = 30.0)
        fun fit(height: Int, fps: Double) = CommandBuilder.fit(OutputSettings(Container.MP4, e, AudioSettings.Copy),
            info.copy(video = info.video!!.copy(height = height, fps = fps))).video as VideoSettings.Encode
        assertEquals(1080 to 30.0, fit(2160, 60.0).let { it.height to it.fps })
        assertEquals(null to null, fit(1080, 30.0).let { it.height to it.fps })
        assertEquals(null to null, fit(480, 24.0).let { it.height to it.fps })
        assertEquals(null, CommandBuilder.fit(OutputSettings(Container.MP4, e.copy(fps = 29.97), AudioSettings.Copy),
            info.copy(video = info.video!!.copy(fps = 29.9705))).video.let { (it as VideoSettings.Encode).fps })
        val small = info.copy(video = info.video!!.copy(bitRate = 1_000_000))
        assertEquals(1000, (CommandBuilder.fit(OutputSettings(Container.MP4, e.copy(bitrateKbps = 8000), AudioSettings.Copy), small).video as VideoSettings.Encode).bitrateKbps)
        val copy = OutputSettings(Container.MP4, VideoSettings.Copy, AudioSettings.Copy)
        // The duration can be an estimate, so the range stays, and the user is only told
        assertEquals(90_000_000L, CommandBuilder.fit(copy.copy(endUs = 90_000_000), info).endUs)
        val late = build(copy.copy(startUs = 60_500_000), info)
        assertEquals(emptyList<Problem>() to listOf(Note.StartAfterFile), late.problems to late.notes)
        assertEquals(copy, CommandBuilder.fit(copy, probe(vcodec = null)))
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
        val d = qti.adapt(remux, info)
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
        val r = build(qti.adapt(remux, info), info)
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
