package dev.materialffmpeg.app

import dev.materialffmpeg.preset.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class PipelineTest {
    private fun actual(line: String, vararg args: String, hardware: Boolean = true) =
        Pipeline.actual(line, args.toList()) { codec: VideoCodec, _ -> hardware && codec != VideoCodec.AV1 }?.toString()

    @Test fun readsWhatFfmpegUses() {
        val both = "  Stream #0:0 -> #0:0 (h264 (h264_mediacodec) -> hevc (hevc_mediacodec))"
        assertEquals("h264 HW → CPU → hevc HW", actual(both))
        assertEquals("h264 HW → hevc HW", actual(both, "-hwaccel_output_format", "mediacodec"))
        assertEquals("h264 HW → GPU → hevc HW", actual(both, "-hwaccel_output_format", "mediacodec", "-vf", "fps=15,scale_mediacodec=1280:720"))
        assertEquals("h264 SW → hevc HW", actual("  Stream #0:0 -> #0:0 (h264 (native) -> hevc (hevc_mediacodec))"))
        assertEquals("av1 SW → libx264 SW", actual("  Stream #0:0 -> #0:0 (av1 (libdav1d) -> h264 (libx264))"))
        // MediaCodec has software codecs as well
        assertEquals("h264 SW → hevc_mediacodec SW", actual(both, hardware = false))
        assertEquals(null, actual("  Stream #0:1 -> #0:1 (aac (native) -> opus (libopus))"))
        assertEquals(null, actual("  Stream #0:0 -> #0:0 (copy)"))
    }
}
