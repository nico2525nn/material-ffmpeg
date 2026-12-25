package dev.materialffmpeg.app

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.os.Build
import dev.materialffmpeg.preset.HardwareDecoders
import dev.materialffmpeg.preset.HardwareEncoders
import dev.materialffmpeg.preset.HwDecoder
import dev.materialffmpeg.preset.HwEncoder
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.SurfaceColors
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The device's HW encoders. Combines what MediaCodecInfo claims (rate control, sizes, max bitrate)
 * with the result of actually encoding one second through FFmpeg (self-test), and returns only combinations that work.
 *
 * The claims alone are not enough: drivers fail with settings they list.
 * Software implementations (c2.android.* / OMX.google.*) give empty output or hang from FFmpeg, so they are excluded up front.
 */
class HwEncoderCatalog(context: Context, private val decoders: HardwareDecoders) : HardwareEncoders {

    private class Entry(val info: MediaCodecInfo, val codec: VideoCodec, val type: String) {
        val caps: MediaCodecInfo.CodecCapabilities = info.getCapabilitiesForType(type)
        val video = caps.videoCapabilities
        val modes: Set<RateMode> = buildSet {
            val enc = caps.encoderCapabilities ?: return@buildSet
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR)) add(RateMode.VBR)
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR)) add(RateMode.CBR)
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ)) add(RateMode.CQ)
        }
        /** The profile is the only claim there is. Color formats list 10-bit for frames in memory, not for surfaces */
        val tenBit = codec == VideoCodec.HEVC && caps.profileLevels.any { it.profile == CodecProfileLevel.HEVCProfileMain10 }
        val maxKbps = video?.bitrateRange?.upper?.div(1000)
    }

    private val entries: List<Entry> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && it.isHardwareAccelerated && !it.isSoftwareOnly && !it.isAlias &&
                !it.name.startsWith("c2.android.") && !it.name.startsWith("OMX.google.") &&
                !it.name.endsWith(".cq") // Qualcomm's variant for the tiles of HEIC images; it cannot encode video
        }.flatMap { info ->
            VideoCodec.entries.mapNotNull { codec ->
                info.supportedTypes.firstOrNull { it.equals(codec.mime, ignoreCase = true) }?.let { Entry(info, codec, it) }
            }
        }.filter { it.video != null && it.modes.isNotEmpty() }
    }

    /**
     * Results are valid for one OS build (drivers) and one install of the app (the bundled FFmpeg and its
     * MediaCodec wrapper). Either changing means the combinations are tested again.
     */
    private val identity = Build.FINGERPRINT + "|" +
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    /** Self-test results, kept for one [identity] */
    private val prefs = context.getSharedPreferences("hw_selftest", Context.MODE_PRIVATE)
    private val _results = MutableStateFlow(load())
    val results: StateFlow<Map<String, Boolean>> = _results.asStateFlow()

    private fun load(): Map<String, Boolean> {
        if (prefs.getString(FINGERPRINT, null) != identity) {
            prefs.edit().clear().putString(FINGERPRINT, identity).apply()
            return emptyMap()
        }
        return prefs.all.filterKeys { it != FINGERPRINT }.mapValues { it.value == true }
    }

    fun record(test: Test, ok: Boolean) {
        prefs.edit().putBoolean(test.key, ok).apply()
        _results.value = _results.value + (test.key to ok)
    }

    /** Ways from a decoder to an encoder without passing through memory. [colors]: what the encoder is thought to make of RGB */
    enum class Route(val tenBit: Boolean = false, val gpu: Boolean = false, val colors: SurfaceColors? = null) {
        DIRECT, DIRECT10(tenBit = true),
        GPU_BT709(gpu = true, colors = SurfaceColors.BT709), GPU_BT601(gpu = true, colors = SurfaceColors.BT601),
        /** With the colors found before */
        GPU_HDR(tenBit = true, gpu = true),
    }

    /** One self-test item: a rate control of an implementation, or a route to it */
    data class Test(val name: String, val codec: VideoCodec, val mode: RateMode?, val route: Route? = null) {
        val key get() = "$name|${route ?: mode}"
    }

    /** The routes come last, as they matter least and need a rate control that works */
    fun allTests(): List<Test> {
        val hdrDecoder = decoders.find(HDR_1080P)?.direct == true
        val routes = entries.filter { isCodec2(it.info.name) }.flatMap { e ->
            Route.entries.filter { (!it.tenBit || hdrDecoder) && (it != Route.DIRECT10 || e.tenBit) }.map { Test(e.info.name, e.codec, null, it) }
        }
        return entries.flatMap { e -> e.modes.map { Test(e.info.name, e.codec, it) } } + routes
    }

    /** A rate control for testing a route, null when the implementation failed with all of them */
    fun workingMode(test: Test): RateMode? = entries.first { it.info.name == test.name && it.codec == test.codec }.modes
        .firstOrNull { passed(test.name, test.codec, it) }

    /** Null when the implementation takes nothing from the GPU, or was not tested with it yet */
    fun gpuColors(name: String, codec: VideoCodec): SurfaceColors? =
        listOf(Route.GPU_BT709, Route.GPU_BT601).firstOrNull { passed(name, codec, route = it) }?.colors

    private fun passed(name: String, codec: VideoCodec, mode: RateMode? = null, route: Route? = null) =
        _results.value[Test(name, codec, mode, route).key] == true

    fun pendingTests() = allTests().filter { it.key !in _results.value }

    override fun find(codec: VideoCodec, width: Int, height: Int, mode: RateMode?): HwEncoder? {
        val results = _results.value
        return entries.asSequence()
            .filter { it.codec == codec && it.supportsSize(width, height) }
            .mapNotNull { e -> e.evaluate(results, width, height, mode) }
            .sortedByDescending { it.verified == true } // a tested implementation beats an untested one
            .firstOrNull()
    }

    /**
     * What this implementation offers once the self-test results are applied, or null if it cannot serve the
     * request. A rate control counts as usable until the self-test says otherwise (not tested yet = usable).
     */
    private fun Entry.evaluate(results: Map<String, Boolean>, width: Int, height: Int, mode: RateMode?): HwEncoder? {
        fun result(m: RateMode): Boolean? = results[Test(info.name, codec, m).key]

        val usable = modes.filterTo(mutableSetOf()) { result(it) != false }
        if (usable.isEmpty() || (mode != null && mode !in usable)) return null
        val verified = if (mode != null) result(mode) else true.takeIf { usable.any { result(it) == true } }
        // FFmpeg does not round the size up for frames from a decoder, so it has to be listed or the one the self-test used
        val directSize = video!!.supports(width, height, wholeBlocks = false) || setOf(width, height) == setOf(1920, 1080)
        return HwEncoder(
            info.name, codec, usable, maxKbps, verified,
            operatingRate = operatingRate(info.name),
            direct = directSize && passed(info.name, codec, route = Route.DIRECT),
            directTenBit = directSize && passed(info.name, codec, route = Route.DIRECT10),
            gpu = if (directSize) gpuColors(info.name, codec) else null,
            gpuHdr = directSize && passed(info.name, codec, route = Route.GPU_HDR),
        )
    }

    private fun Entry.supportsSize(width: Int, height: Int) =
        video!!.supports(width, height, wholeBlocks = codec == VideoCodec.H264 || codec == VideoCodec.HEVC)

    private companion object {
        const val FINGERPRINT = "_fingerprint"
        val HDR_1080P = VideoStream("hevc", "Main 10", 1920, 1080, 30.0, "yuv420p10le", 0, null, null, null, null, 0)
    }
}

/**
 * Value for -operating_rate of an encoder. Qualcomm's run at power-saving clocks without it.
 * MediaTek's take it as a limit and get less than half as fast, so the others go without.
 */
internal fun operatingRate(name: String): Int? = 240.takeIf { ".qti." in name || ".qcom." in name }

/**
 * Whether a codec takes this size, upright or turned. With [wholeBlocks] the size is rounded up to 16, which is what
 * FFmpeg does for H.264 and HEVC encoders before it marks the rest as cropped. MediaTek's list only such sizes, so
 * 1080p would look unsupported.
 */
private fun MediaCodecInfo.VideoCapabilities.supports(width: Int, height: Int, wholeBlocks: Boolean): Boolean {
    fun either(w: Int, h: Int) = isSizeSupported(w, h) || isSizeSupported(h, w)
    fun up(n: Int) = (n + 15) / 16 * 16
    return either(width, height) || (wholeBlocks && either(up(width), up(height)))
}

/**
 * Codec2 renders a frame before the call returns. The older OMX components do it later, so the end of the stream could
 * overtake the last frame on its way to the encoder.
 */
internal fun isCodec2(name: String) = name.startsWith("c2.")

/**
 * The device's HW decoders, chosen the way FFmpeg does it: the first one listed that has the profile of the stream.
 * It cannot be told to use another one.
 */
class HwDecoderCatalog : HardwareDecoders {

    private val decoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && !it.isSoftwareOnly && !it.name.startsWith("OMX.google.") }
    }

    override fun find(v: VideoStream): HwDecoder? {
        val codec = VideoCodec.entries.firstOrNull { it.ffName == v.codec } ?: return null
        val profile = PROFILES[codec to v.profile] ?: return null
        for (info in decoders) {
            val type = info.supportedTypes.firstOrNull { it.equals(codec.mime, ignoreCase = true) } ?: continue
            val caps = info.getCapabilitiesForType(type)
            if (caps.profileLevels.none { it.profile == profile }) continue
            val video = caps.videoCapabilities
            // Streams are coded in whole blocks anyway
            val fits = video != null && video.supports(v.width, v.height, wholeBlocks = true)
            return if (info.isHardwareAccelerated && fits) HwDecoder(info.name, direct = isCodec2(info.name)) else null
        }
        return null
    }

    private companion object {
        /**
         * Names of ffprobe. 10-bit is HEVC only: the Snapdragon draws VP9 Profile 2 with the colors of BT.709, as its streams
         * do not say much about them
         */
        val PROFILES = mapOf(
            (VideoCodec.H264 to "Constrained Baseline") to CodecProfileLevel.AVCProfileConstrainedBaseline,
            (VideoCodec.H264 to "Baseline") to CodecProfileLevel.AVCProfileBaseline,
            (VideoCodec.H264 to "Main") to CodecProfileLevel.AVCProfileMain,
            (VideoCodec.H264 to "High") to CodecProfileLevel.AVCProfileHigh,
            (VideoCodec.HEVC to "Main") to CodecProfileLevel.HEVCProfileMain,
            (VideoCodec.HEVC to "Main 10") to CodecProfileLevel.HEVCProfileMain10,
            (VideoCodec.VP9 to "Profile 0") to CodecProfileLevel.VP9Profile0,
            (VideoCodec.AV1 to "Main") to CodecProfileLevel.AV1ProfileMain8,
        )
    }
}
