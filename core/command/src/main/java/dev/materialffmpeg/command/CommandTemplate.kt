package dev.materialffmpeg.command

/**
 * A command with the placeholders {in} and {out.ext}.
 *
 * It is split into arguments before the placeholders are filled in, so names with spaces or quotes stay in one piece.
 */
class CommandTemplate(command: String) {

    private val tokens = CommandLine.splitProgram(CommandLine.tokenize(command))

    /** ffmpeg, ffprobe or null (left out) */
    val program: String? = tokens.first

    val needsInput: Boolean = tokens.second.any { IN in it }

    /** The arguments. [output] gets the extension of each {out.ext} and returns the path to write to */
    fun arguments(input: String?, output: (ext: String) -> String): List<String> = tokens.second.map { token ->
        val filled = OUT.replace(token) { output(it.groupValues[1]) }
        if (input == null) filled else filled.replace(IN, input)
    }

    companion object {
        private const val IN = "{in}"
        private val OUT = Regex("""\{out\.([A-Za-z0-9]+)\}""")

        /**
         * [name] without its extension, usable as a file name. MediaStore replaces the characters FAT does not allow, which
         * would break references between saved files, and % starts a pattern in image and segment outputs
         */
        fun baseName(name: String): String =
            name.substringBeforeLast('.').replace(Regex("""[/\\:*?"<>|%\p{Cntrl}]"""), "_").trim().take(80).ifEmpty { "output" }
    }
}
