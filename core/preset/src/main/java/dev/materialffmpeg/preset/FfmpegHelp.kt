package dev.materialffmpeg.preset

/** One line of `ffmpeg -encoders` */
data class EncoderEntry(val type: Char, val name: String, val description: String, val experimental: Boolean) {
    val isVideo get() = type == 'V'
    val isAudio get() = type == 'A'
    val isHardware get() = name.endsWith("_mediacodec")
}

/** One AVOption from `-h encoder=xxx` */
data class AvOption(
    val name: String,
    val type: String,
    val help: String,
    val default: String?,
    val min: String?,
    val max: String?,
    /** Named constants (choices): value and description */
    val constants: List<Pair<String, String>>,
)

data class EncoderHelp(
    val name: String,
    val pixFmts: List<String>,
    val sampleFmts: List<String>,
    val sampleRates: List<Int>,
    val options: List<AvOption>,
)

/** Parses ffmpeg's own output (-encoders / -h encoder=) so the GUI choices come from the actual build */
object FfmpegHelp {

    private val ENCODER_LINE = Regex("""^\s([VAS])([F.])([S.])([X.])([B.])([D.])\s+(\S+)\s+(.*)$""")

    fun parseEncoders(text: String): List<EncoderEntry> = text.lines().mapNotNull { line ->
        val m = ENCODER_LINE.find(line) ?: return@mapNotNull null
        val (type, _, _, exp, _, _, name, desc) = m.destructured
        if (name == "=") null else EncoderEntry(type[0], name, desc.trim(), exp == "X")
    }

    private val OPTION_LINE = Regex("""^  -(\S+)\s+<(\w+)>\s+([E.][D.][F.][V.][A.][S.][X.][R.][B.][T.][P.]?)\s?(.*)$""")
    private val CONST_LINE = Regex("""^     (\S+)\s+(-?[\w.]+)?\s+([E.][D.][F.][V.][A.][S.][X.][R.][B.][T.][P.]?)\s?(.*)$""")
    private val RANGE = Regex("""\(from (\S+) to (\S+)\)""")
    private val DEFAULT = Regex("""\(default (.*?)\)\s*$""")

    fun parseEncoderHelp(name: String, text: String): EncoderHelp {
        val lines = text.lines()
        fun listAfter(label: String) = lines.firstOrNull { it.trim().startsWith(label) }
            ?.substringAfter(label)?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()

        val options = mutableListOf<AvOption>()
        var current: AvOption? = null
        val consts = mutableListOf<Pair<String, String>>()
        fun flush() { current?.let { options += it.copy(constants = consts.toList()) }; consts.clear(); current = null }

        for (line in lines) {
            val o = OPTION_LINE.find(line)
            if (o != null) {
                flush()
                val (opt, type, _, rest) = o.destructured
                val range = RANGE.find(rest)
                val def = DEFAULT.find(rest)?.groupValues?.get(1)?.trim('"')
                val help = rest.replace(RANGE, "").replace(DEFAULT, "").trim()
                current = AvOption(opt, type, help, def, range?.groupValues?.get(1), range?.groupValues?.get(2), emptyList())
                continue
            }
            val c = CONST_LINE.find(line)
            if (c != null && current != null) consts += c.groupValues[1] to c.groupValues[4].trim()
        }
        flush()
        return EncoderHelp(
            name = name,
            pixFmts = listAfter("Supported pixel formats:"),
            sampleFmts = listAfter("Supported sample formats:"),
            sampleRates = listAfter("Supported sample rates:").mapNotNull { it.toIntOrNull() },
            options = options,
        )
    }
}
