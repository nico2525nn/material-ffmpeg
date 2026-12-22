package dev.materialffmpeg.app

import android.content.Context
import android.media.MediaCodecInfo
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
 * The device's HW encoders. Combines what MediaCodecInfo claims (rate control, sizes, max bitrate)
 * with the result of actually encoding one second through FFmpeg (self-test), and returns only combinations that work.
 *
 * The claims alone are not enough: drivers fail with settings they list.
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

    /** One self-test item (implementation x rate control) */
    data class Test(val name: String, val codec: VideoCodec, val mode: RateMode) {
        val key get() = "$name|$mode"
    }

    fun allTests(): List<Test> = entries.flatMap { e -> e.modes.map { Test(e.info.name, e.codec, it) } }

    fun pendingTests() = allTests().filter { it.key !in _results.value }

    override fun find(codec: VideoCodec, width: Int, height: Int, mode: RateMode?): HwEncoder? {
        val results = _results.value
        return entries.asSequence()
            .filter { it.codec == codec && it.supportsSize(width, height) }
            .mapNotNull { e -> e.evaluate(results, mode) }
            .sortedByDescending { it.verified == true } // a tested implementation beats an untested one
            .firstOrNull()
    }

    /**
     * What this implementation offers once the self-test results are applied, or null if it cannot serve the
     * request. A rate control counts as usable until the self-test says otherwise (not tested yet = usable).
     */
    private fun Entry.evaluate(results: Map<String, Boolean>, mode: RateMode?): HwEncoder? {
        fun result(m: RateMode): Boolean? = results[Test(info.name, codec, m).key]

        val usable = modes.filterTo(mutableSetOf()) { result(it) != false }
        if (usable.isEmpty() || (mode != null && mode !in usable)) return null
        val verified = if (mode != null) result(mode) else true.takeIf { usable.any { result(it) == true } }
        return HwEncoder(info.name, codec, usable, maxKbps, verified)
    }

    private fun Entry.supportsSize(width: Int, height: Int) =
        video!!.isSizeSupported(width, height) || video.isSizeSupported(height, width)

    private companion object {
        const val FINGERPRINT = "_fingerprint"
    }
}
