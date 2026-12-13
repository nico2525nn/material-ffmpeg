package dev.materialffmpeg.command

/**
 * Splits an ffmpeg / ffprobe command string into argv (a subset of POSIX shell quoting rules).
 *
 * - Whitespace separates arguments
 * - Everything inside '...' is literal
 * - Inside "...", only \" \\ \$ \` are escapes
 * - Outside quotes, \ escapes the next character
 * - No variable expansion, globbing or redirection (no shell is involved)
 */
object CommandLine {

    /** The command has an unterminated [quote] (' or "). The message is English; apps can localize from [quote] */
    class ParseException(val quote: Char) : IllegalArgumentException("Unterminated $quote")

    fun tokenize(input: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inToken = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            when {
                c.isWhitespace() -> {
                    if (inToken) {
                        out += cur.toString()
                        cur.setLength(0)
                        inToken = false
                    }
                }
                c == '\'' -> {
                    val end = input.indexOf('\'', i + 1)
                    if (end < 0) throw ParseException('\'')
                    cur.append(input, i + 1, end)
                    inToken = true
                    i = end
                }
                c == '"' -> {
                    inToken = true
                    i++
                    while (true) {
                        if (i >= input.length) throw ParseException('"')
                        val d = input[i]
                        if (d == '"') break
                        if (d == '\\' && i + 1 < input.length && input[i + 1] in "\"\\$`") {
                            cur.append(input[i + 1])
                            i += 2
                            continue
                        }
                        cur.append(d)
                        i++
                    }
                }
                c == '\\' -> {
                    if (i + 1 < input.length) {
                        // A trailing \ is a line continuation (adds nothing)
                        if (input[i + 1] != '\n') {
                            cur.append(input[i + 1])
                            inToken = true
                        }
                        i++
                    }
                }
                else -> {
                    cur.append(c)
                    inToken = true
                }
            }
            i++
        }
        if (inToken) out += cur.toString()
        return out
    }

    /** Joins argv into one line that can be pasted into a shell (the inverse of [tokenize]) */
    fun join(args: List<String>): String = args.joinToString(" ") { quote(it) }

    fun quote(arg: String): String = when {
        arg.isEmpty() -> "''"
        arg.all { it.isLetterOrDigit() || it in SAFE } -> arg
        else -> "'" + arg.replace("'", "'\\''") + "'"
    }

    private const val SAFE = "-_./:=,+@%{}"

    /** Removes a leading program name (ffmpeg / ffprobe) and returns which one it was */
    fun splitProgram(tokens: List<String>): Pair<String?, List<String>> {
        val first = tokens.firstOrNull()?.substringAfterLast('/') ?: return null to tokens
        return if (first == "ffmpeg" || first == "ffprobe") first to tokens.drop(1) else null to tokens
    }
}
