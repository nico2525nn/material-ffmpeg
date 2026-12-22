package dev.materialffmpeg.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CommandTemplateTest {

    private fun fill(command: String, input: String?, base: String): List<String> {
        var n = 0
        return CommandTemplate(command).arguments(input) { "/tmp/${base}_${++n}.$it" }
    }

    @Test
    fun namesStayInOnePiece() {
        assertEquals(
            listOf("-i", "content://x/It's here", "-c", "copy", "/tmp/My \$1 'Video'_1.mp4", "/tmp/My \$1 'Video'_2.srt"),
            fill("ffmpeg -i {in} -c copy {out.mp4} {out.srt}", "content://x/It's here", "My \$1 'Video'"),
        )
    }

    @Test
    fun placeholdersWorkInsideArguments() {
        assertEquals(listOf("-f", "tee", "[f=mp4]/tmp/a_1.mp4|[f=mpegts]/tmp/a_2.ts"), fill("-f tee '[f=mp4]{out.mp4}|[f=mpegts]{out.ts}'", null, "a"))
    }

    @Test
    fun programAndInput() {
        assertEquals("ffprobe", CommandTemplate("ffprobe {in}").program)
        assertNull(CommandTemplate("-version").program)
        assertFalse(CommandTemplate("ffmpeg -version").needsInput)
    }

    @Test
    fun baseNameIsAFileName() {
        assertEquals("My Video", CommandTemplate.baseName("My Video.mp4"))
        assertEquals("primary_Movies_100_ done", CommandTemplate.baseName("primary/Movies/100% done.mkv"))
        assertEquals("Q_ 1_2", CommandTemplate.baseName("Q? 1:2.mp4"))
        assertEquals("output", CommandTemplate.baseName(".mp4"))
    }
}
