package dev.materialffmpeg.command

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandLineTest {
    private fun t(s: String) = CommandLine.tokenize(s)

    @Test fun simple() = assertEquals(listOf("-i", "in.mp4", "out.mkv"), t("  -i in.mp4   out.mkv "))

    @Test fun singleQuotes() =
        assertEquals(listOf("-vf", "drawtext=text='a b'"), t("-vf 'drawtext=text='\\''a b'\\'"))

    @Test fun doubleQuotes() =
        assertEquals(listOf("-metadata", "title=He said \"hi\" \$x"), t("-metadata \"title=He said \\\"hi\\\" \\\$x\""))

    @Test fun backslashInDoubleQuotesKept() = assertEquals(listOf("a\\nb"), t("\"a\\nb\""))

    @Test fun escapedSpace() = assertEquals(listOf("my file.mp4"), t("my\\ file.mp4"))

    @Test fun emptyQuoted() = assertEquals(listOf("-metadata", ""), t("-metadata ''"))

    @Test fun adjacentQuotes() = assertEquals(listOf("abc d"), t("a'b'\"c d\""))

    @Test fun lineContinuation() = assertEquals(listOf("-i", "a", "b"), t("-i a \\\n b"))

    @Test fun filterComplex() = assertEquals(
        listOf("-filter_complex", "[0:v]scale=1280:-2[v];[0:a]volume=2[a]"),
        t("-filter_complex \"[0:v]scale=1280:-2[v];[0:a]volume=2[a]\""),
    )

    @Test(expected = CommandLine.ParseException::class) fun unterminatedSingle() { t("-vf 'abc") }

    @Test(expected = CommandLine.ParseException::class) fun unterminatedDouble() { t("-vf \"abc") }

    @Test fun joinRoundTrips() {
        val args = listOf("-i", "{in}", "-vf", "scale=-2:720,format=yuv420p", "-metadata", "title=It's a test", "-x", "")
        assertEquals(args, t(CommandLine.join(args)))
        assertEquals("-i {in} -c:v libx264", CommandLine.join(listOf("-i", "{in}", "-c:v", "libx264")))
    }

    @Test fun splitProgram() {
        assertEquals("ffprobe" to listOf("-i", "x"), CommandLine.splitProgram(t("/usr/bin/ffprobe -i x")))
        assertEquals(null to listOf("-i", "x"), CommandLine.splitProgram(t("-i x")))
    }
}
