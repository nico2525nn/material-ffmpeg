package dev.materialffmpeg.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class FormatTest {

    @Test
    fun timesAreRead() {
        val expected = mapOf(
            "1:30" to 90_000_000L, "1:05" to 65_000_000L, "1:02:03" to 3_723_000_000L, "100.5" to 100_500_000L, "2.01" to 2_010_000L,
            "1:04.1" to 64_100_000L, "1,5" to 1_500_000L, "١:٣٠" to 90_000_000L,
        )
        for ((text, us) in expected) assertEquals(text, us, parseTime(text))
        for (text in listOf("", ":", "1:", "1:2:3:4", "-1", "1e3", "NaN", "abc")) assertNull(text, parseTime(text))
    }

    /** The field shows the parsed value once it loses the focus, so nothing may change on the way */
    @Test
    fun timesDoNotDrift() {
        for (centis in 0..400_000) {
            val text = String.format(Locale.ROOT, "%d.%02d", centis / 100, centis % 100)
            val us = parseTime(text)!!
            assertEquals(text, centis * 10_000L, us)
            assertEquals(text, us, parseTime(formatTime(us)))
        }
    }
}
