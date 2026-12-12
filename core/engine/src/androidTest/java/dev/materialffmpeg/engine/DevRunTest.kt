package dev.materialffmpeg.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 開発用: 任意のコマンドを画面を出さずに実行する (scripts/devrun.sh から使う)。
 *   adb shell am instrument -w -e class dev.materialffmpeg.engine.DevRunTest -e cmd "ffmpeg -version" \
 *     dev.materialffmpeg.engine.test/androidx.test.runner.AndroidJUnitRunner
 * cmd が無ければスキップする (通常のテスト実行では何もしない)。
 */
@RunWith(AndroidJUnit4::class)
class DevRunTest {
    @Test
    fun run() = runBlocking {
        val cmd = InstrumentationRegistry.getArguments().getString("cmd")
        assumeTrue("cmd 引数がないのでスキップ", !cmd.isNullOrBlank())
        run(cmd!!)
        Unit
    }
}
