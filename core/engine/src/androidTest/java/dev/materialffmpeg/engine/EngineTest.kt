package dev.materialffmpeg.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** エンジンの基本動作 (どの端末・エミュレータでも通るもの) */
@RunWith(AndroidJUnit4::class)
class EngineTest {

    @Test
    fun version() = runBlocking {
        val r = run("ffmpeg -hide_banner -version")
        assertEquals(0, r.returnCode)
        assertTrue(r.log, r.log.contains("ffmpeg version 9."))
    }

    /** 1 ジョブごとにプロセスが作り直され、連続実行できること */
    @Test
    fun consecutiveRuns() = runBlocking {
        repeat(3) {
            assertEquals(0, run("ffmpeg -hide_banner -f lavfi -i testsrc2=s=320x240 -t 0.2 -f null -").returnCode)
        }
    }

    @Test
    fun encodeWithProgress() = runBlocking {
        val out = File(context.cacheDir, "progress.mp4").apply { delete() }
        val r = run("ffmpeg -y -f lavfi -i testsrc2=s=640x360:r=30 -t 2 -c:v mpeg4 ${out.absolutePath}")
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(out.length() > 0)
        val p = r.lastProgress!!
        assertTrue(p.end)
        assertEquals(60L, p.frame)
    }

    @Test
    fun ffprobeJsonOnStdout() = runBlocking {
        val src = File(context.cacheDir, "probe.mkv")
        assertEquals(0, run("ffmpeg -y -f lavfi -i sine=d=1 -c:a flac ${src.absolutePath}").returnCode)
        val r = run("ffprobe -v error -of json -show_streams ${src.absolutePath}")
        assertEquals(0, r.returnCode)
        assertTrue(r.stdout, r.stdout.contains("\"codec_name\": \"flac\""))
    }

    @Test
    fun invalidArgumentsFailWithoutCrash() = runBlocking {
        val r = run("ffmpeg -i /nonexistent/file.mp4 -f null -")
        assertFalse(r.crashed)
        assertTrue(r.returnCode != 0)
    }

    /** SIGINT による正常キャンセルで、途中までの出力が正しく閉じられること */
    @Test
    fun gracefulCancelFinalizesOutput() = runBlocking {
        val out = File(context.cacheDir, "cancel.mkv").apply { delete() }
        val job = launch { delay(1500); EngineClient.get(context).cancel(graceful = true) }
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=30 -t 60 -c:v mpeg4 ${out.absolutePath}")
        job.join()
        assertEquals(255, r.returnCode)
        val probe = run("ffprobe -v error -show_entries format=duration -of csv=p=0 ${out.absolutePath}")
        assertEquals(0, probe.returnCode)
        assertTrue(probe.stdout, probe.stdout.trim().toDouble() > 0.5)
    }

    /** 終了コードが 0 でも、何もエンコードされなかったことを検知できること */
    @Test
    fun emptyOutputIsDetected() = runBlocking {
        val out = File(context.cacheDir, "empty.mkv")
        // 入力は 1 秒、出力は 5 秒目から → 何もエンコードされない
        val r = run("ffmpeg -y -t 1 -f lavfi -i testsrc2=s=320x240 -ss 5 -c:v mpeg4 ${out.absolutePath}")
        assertEquals(r.log, 0, r.returnCode)
        assertTrue(r.log, r.emptyOutput)
    }

    /** 進捗が止まったら Stalled が届き、キャンセルできること */
    @Test
    fun stallIsDetected() = runBlocking {
        val out = File(context.cacheDir, "stall.mkv")
        // -re で 10 秒に 1 フレームしか来ない入力 → 出力の時刻がしばらく進まない
        val job = launch {
            delay(8_000)
            EngineClient.get(context).cancel(graceful = true)
        }
        val r = run("ffmpeg -y -re -f lavfi -i testsrc2=s=320x240:r=0.1 -t 30 -c:v mpeg4 ${out.absolutePath}", stallTimeoutMs = 2_000)
        job.join()
        assertTrue(r.log, r.stalls.isNotEmpty())
        assertFalse(r.crashed)
    }

    /** 外部ライブラリが組み込まれていること (gpl フレーバー) */
    @Test
    fun externalEncodersAvailable() = runBlocking {
        val r = run("ffmpeg -hide_banner -encoders")
        assertEquals(0, r.returnCode)
        for (enc in listOf("libx264", "libx265", "libsvtav1", "libvpx-vp9", "libopus", "libmp3lame", "libwebp", "libvorbis")) {
            assertTrue("$enc がない", r.stdout.contains(" $enc "))
        }
    }
}
