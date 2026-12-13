package dev.materialffmpeg.engine

import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 外部ライブラリ・Android 固有の入出力が実際に動くこと */
@RunWith(AndroidJUnit4::class)
class FeatureTest {

    @Test
    fun externalFiltersAndProtocolsAvailable() = runBlocking {
        val filters = run("ffmpeg -hide_banner -filters").stdout
        for (f in listOf("subtitles", "ass", "drawtext", "zscale", "vidstabdetect", "vidstabtransform", "rubberband")) {
            assertTrue("filter $f がない", Regex("\\s$f\\s").containsMatchIn(filters))
        }
        val protocols = run("ffmpeg -hide_banner -protocols").stdout
        for (p in listOf("https", "tls", "srt", "content")) {
            assertTrue("protocol $p がない", Regex("\\s$p\\b").containsMatchIn(protocols))
        }
        val demuxers = run("ffmpeg -hide_banner -demuxers").stdout
        assertTrue("dash demuxer (libxml2) がない", Regex("\\sdash\\s").containsMatchIn(demuxers))
    }

    /** fontconfig 経由でシステムフォントを使った文字描画 (日本語を含む) */
    @Test
    fun drawtextWithSystemFonts() = runBlocking {
        val out = File(context.cacheDir, "drawtext.png")
        val r = run(
            "ffmpeg -y -f lavfi -i color=c=black:s=640x200 -frames:v 1 " +
                "-vf \"drawtext=text='Material FFmpeg 日本語テスト':fontcolor=white:fontsize=40:x=20:y=80\" " +
                out.absolutePath,
        )
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(out.length() > 1000)
    }

    /** libass による字幕の焼き込み */
    @Test
    fun burnInSubtitles() = runBlocking {
        val srt = File(context.cacheDir, "sub.srt").apply {
            writeText("1\n00:00:00,000 --> 00:00:02,000\nこんにちは、字幕です\n")
        }
        val out = File(context.cacheDir, "sub.mp4")
        val r = run(
            "ffmpeg -y -f lavfi -i color=c=blue:s=640x360:r=30 -t 1 " +
                "-vf subtitles=${srt.absolutePath} -c:v libx264 -preset ultrafast ${out.absolutePath}",
        )
        assertEquals(r.log, 0, r.returnCode)
        // 日本語のグリフは CJK フォントへのフォールバックで描画される
        assertTrue(r.log, !r.log.contains("fontselect: failed"))
        assertTrue(r.log, r.log.contains("NotoSansCJK") || r.log.contains("NotoSerifCJK"))
        assertTrue("Unicode 改行 (libunibreak) が無効", !r.log.contains("ASS_FEATURE_WRAP_UNICODE"))
    }

    /** Android の CA 証明書ストアで TLS 証明書を検証できること (ネットワークがある時だけ) */
    @Test
    fun httpsWithCertificateVerification() = runBlocking {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        assumeTrue("ネットワークなし", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        val r = run("ffprobe -v error -tls_verify 1 -show_entries stream=codec_name -of csv=p=0 https://ffmpeg.org/favicon.ico")
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(r.log, !r.log.contains("certificate verify failed"))
    }

    /**
     * content:// への書き込みと読み込み (MediaStore 経由)。
     * URI には拡張子が無いので、出力形式は -f で明示する必要がある。
     */
    @Test
    fun contentUriRoundTrip() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val resolver = context.contentResolver
        val uri = resolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "mff-test-${System.nanoTime()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MaterialFFmpegTest")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            },
        )!!
        try {
            val w = run("ffmpeg -y -f lavfi -i testsrc2=s=640x360:r=30 -t 2 -c:v libx264 -preset ultrafast -movflags +faststart -f mp4 $uri")
            assertEquals(w.log, 0, w.returnCode)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)

            val p = run("ffprobe -v error -count_frames -show_entries stream=codec_name,nb_read_frames -of csv=p=0 $uri")
            assertEquals(p.log, 0, p.returnCode)
            assertEquals("h264,60", p.stdout.trim())
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
