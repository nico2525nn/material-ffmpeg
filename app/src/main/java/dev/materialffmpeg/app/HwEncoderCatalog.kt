package dev.materialffmpeg.app

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.os.Build
import dev.materialffmpeg.preset.HardwareEncoders
import dev.materialffmpeg.preset.HwEncoder
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The device's HW encoders. Combines what MediaCodecInfo claims (rate control, 10-bit, sizes, max bitrate)
 * with the result of actually encoding one second through FFmpeg (self-test), and returns only combinations that work.
 *
 * Why the claims are not enough (Xperia 5 III): HEVC claims CQ, but it fails from FFmpeg.
 * Software implementations (c2.android.* / OMX.google.*) give empty output or hang from FFmpeg, so they are excluded up front.
 */
class HwEncoderCatalog(context: Context) : HardwareEncoders {

    private class Entry(val info: MediaCodecInfo, val codec: VideoCodec, val type: String) {
        val caps: MediaCodecInfo.CodecCapabilities = info.getCapabilitiesForType(type)
        val video = caps.videoCapabilities
        val modes: Set<RateMode> = buildSet {
            val enc = caps.encoderCapabilities ?: return@buildSet
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR)) add(RateMode.VBR)
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR)) add(RateMode.CBR)
            if (enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ)) add(RateMode.CQ)
        }
        /** FFmpeg can request 10-bit only for HEVC (-profile:v main10) */
        val tenBit = codec == VideoCodec.HEVC && caps.profileLevels.any {
            it.profile == CodecProfileLevel.HEVCProfileMain10 || it.profile == CodecProfileLevel.HEVCProfileMain10HDR10
        }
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

    /** One self-test item (implementation x rate control x bit depth) */
    data class Test(val name: String, val codec: VideoCodec, val mode: RateMode, val tenBit: Boolean) {
        val key get() = "$name|$mode|${if (tenBit) 10 else 8}"
    }

    /** All combinations. 10-bit is tried with VBR only (bit depth and rate control are usually independent) */
    fun allTests(): List<Test> = entries.flatMap { e ->
        e.modes.map { Test(e.info.name, e.codec, it, false) } +
            if (e.tenBit && RateMode.VBR in e.modes) listOf(Test(e.info.name, e.codec, RateMode.VBR, true)) else emptyList()
    }

    fun pendingTests() = allTests().filter { it.key !in _results.value }

    override fun find(codec: VideoCodec, width: Int, height: Int, fps: Double, mode: RateMode?, tenBit: Boolean): HwEncoder? {
        val results = _results.value
        return entries.asSequence()
            .filter { it.codec == codec && it.supportsSize(width, height) }
            .mapNotNull { e -> e.evaluate(results, mode, tenBit) }
            .sortedByDescending { it.verified == true } // a tested implementation beats an untested one
            .firstOrNull()
    }

    /**
     * What this implementation offers once the self-test results are applied, or null if it cannot serve the
     * request. A combination counts as usable until the self-test says otherwise (not tested yet = usable).
     */
    private fun Entry.evaluate(results: Map<String, Boolean>, mode: RateMode?, tenBit: Boolean): HwEncoder? {
        fun result(m: RateMode, tenBitTest: Boolean): Boolean? = results[Test(info.name, codec, m, tenBitTest).key]

        val usableModes = modes.filterTo(mutableSetOf()) { result(it, false) != false }
        val usableTenBit = this.tenBit && result(RateMode.VBR, true) != false
        if (usableModes.isEmpty()) return null
        if (mode != null && mode !in usableModes) return null
        if (tenBit && !usableTenBit) return null

        // Verified = every part of the request passed the self-test; null = some part is not tested yet
        val checks = buildList {
            add(if (mode != null) result(mode, false) else usableModes.map { result(it, false) }.let { if (true in it) true else null })
            if (tenBit) add(result(RateMode.VBR, true))
        }
        val verified = if (null in checks) null else true
        return HwEncoder(info.name, codec, usableModes, usableTenBit, maxKbps, verified)
    }

    private fun Entry.supportsSize(width: Int, height: Int) =
        video!!.isSizeSupported(width, height) || video.isSizeSupported(height, width)

    private companion object {
        const val FINGERPRINT = "_fingerprint"
    }
}
