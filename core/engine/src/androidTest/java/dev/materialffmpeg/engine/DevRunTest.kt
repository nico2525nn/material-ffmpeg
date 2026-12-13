package dev.materialffmpeg.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * For development: runs any command headlessly (used by scripts/devrun.sh).
 *   adb shell am instrument -w -e class dev.materialffmpeg.engine.DevRunTest -e cmd "ffmpeg -version" \
 *     dev.materialffmpeg.engine.test/androidx.test.runner.AndroidJUnitRunner
 * Skipped without a cmd argument (does nothing in a normal test run).
 */
@RunWith(AndroidJUnit4::class)
class DevRunTest {
    @Test
    fun run() = runBlocking {
        val cmd = InstrumentationRegistry.getArguments().getString("cmd")
        assumeTrue("no cmd argument, skipping", !cmd.isNullOrBlank())
        run(cmd!!)
        Unit
    }
}
