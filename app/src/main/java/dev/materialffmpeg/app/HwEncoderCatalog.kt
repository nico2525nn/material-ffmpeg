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
 * 端末の HW エンコーダ。MediaCodecInfo の申告 (レート制御・10bit・サイズ・ビットレート上限) と、
 * 実際に FFmpeg から 1 秒エンコードしてみた結果 (自己診断) を合わせて、本当に動く組み合わせだけを返す。
 *
 * 申告だけでは足りない例 (Xperia 5 III): HEVC は CQ を申告するが FFmpeg からは失敗する。
 * ソフトウェア実装 (c2.android.* / OMX.google.*) は FFmpeg から使うと空出力やハングになるので最初から除外する。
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
        /** FFmpeg 側で 10bit を指定できるのは HEVC (-profile:v main10) だけ */
        val tenBit = codec == VideoCodec.HEVC && caps.profileLevels.any {
            it.profile == CodecProfileLevel.HEVCProfileMain10 || it.profile == CodecProfileLevel.HEVCProfileMain10HDR10
        }
        val maxKbps = video?.bitrateRange?.upper?.div(1000)
    }

    private val entries: List<Entry> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && it.isHardwareAccelerated && !it.isSoftwareOnly && !it.isAlias &&
                !it.name.startsWith("c2.android.") && !it.name.startsWith("OMX.google.")
        }.flatMap { info ->
            VideoCodec.entries.mapNotNull { codec ->
                info.supportedTypes.firstOrNull { it.equals(codec.mime, ignoreCase = true) }?.let { Entry(info, codec, it) }
            }
        }.filter { it.video != null && it.modes.isNotEmpty() }
    }

    /** 自己診断の結果。端末の OS が更新されたら (ドライバが変わりうるので) 捨てる */
    private val prefs = context.getSharedPreferences("hw_selftest", Context.MODE_PRIVATE)
    private val _results = MutableStateFlow(load())
    val results: StateFlow<Map<String, Boolean>> = _results.asStateFlow()

    private fun load(): Map<String, Boolean> {
        if (prefs.getString(FINGERPRINT, null) != Build.FINGERPRINT) {
            prefs.edit().clear().putString(FINGERPRINT, Build.FINGERPRINT).apply()
            return emptyMap()
        }
        return prefs.all.filterKeys { it != FINGERPRINT }.mapValues { it.value == true }
    }

    fun record(test: Test, ok: Boolean) {
        prefs.edit().putBoolean(test.key, ok).apply()
        _results.value = _results.value + (test.key to ok)
    }

    /** 自己診断の 1 項目 (実装 × レート制御 × ビット深度) */
    data class Test(val name: String, val codec: VideoCodec, val mode: RateMode, val tenBit: Boolean) {
        val key get() = "$name|$mode|${if (tenBit) 10 else 8}"
    }

    /** 全組み合わせ。10bit は VBR だけ試す (ビット深度とレート制御は独立して効くことが多い) */
    fun allTests(): List<Test> = entries.flatMap { e ->
        e.modes.map { Test(e.info.name, e.codec, it, false) } +
            if (e.tenBit && RateMode.VBR in e.modes) listOf(Test(e.info.name, e.codec, RateMode.VBR, true)) else emptyList()
    }

    fun pendingTests() = allTests().filter { it.key !in _results.value }

    override fun find(codec: VideoCodec, width: Int, height: Int, fps: Double, mode: RateMode?, tenBit: Boolean): HwEncoder? {
        val results = _results.value
        return entries.asSequence()
            .filter { it.codec == codec }
            .filter { it.video!!.isSizeSupported(width, height) || it.video.isSizeSupported(height, width) }
            .filter { mode == null || mode in it.modes }
            .filter { !tenBit || it.tenBit }
            .map { e ->
                val verified = when {
                    mode == null -> e.modes.mapNotNull { results[Test(e.info.name, codec, it, false).key] }.let { r -> if (r.isEmpty()) null else r.any { it } }
                    else -> results[Test(e.info.name, codec, mode, false).key].let { m ->
                        if (tenBit) results[Test(e.info.name, codec, RateMode.VBR, true).key]?.let { it && m != false } ?: m else m
                    }
                }
                HwEncoder(e.info.name, codec, e.modes.filterTo(mutableSetOf()) { m -> results[Test(e.info.name, codec, m, false).key] != false },
                    e.tenBit && results[Test(e.info.name, codec, RateMode.VBR, true).key] != false, e.maxKbps, verified)
            }
            .filter { it.verified != false }
            .sortedByDescending { it.verified == true }
            .firstOrNull()
    }

    private companion object {
        const val FINGERPRINT = "_fingerprint"
    }
}
