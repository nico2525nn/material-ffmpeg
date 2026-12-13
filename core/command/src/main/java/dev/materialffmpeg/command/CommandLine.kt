package dev.materialffmpeg.command

/**
 * ffmpeg / ffprobe のコマンド文字列を argv に分解する (POSIX シェルの引用規則のサブセット)。
 *
 * - 空白で区切る
 * - '...' の中は文字どおり
 * - "..." の中では \" \\ \$ \` のみエスケープ
 * - 引用の外では \ が次の 1 文字をエスケープ
 * - 変数展開・グロブ・リダイレクトは行わない (シェルは通さない)
 */
object CommandLine {

    class ParseException(message: String) : IllegalArgumentException(message)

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
                    if (end < 0) throw ParseException("閉じていない ' があります (位置 $i)")
                    cur.append(input, i + 1, end)
                    inToken = true
                    i = end
                }
                c == '"' -> {
                    inToken = true
                    i++
                    while (true) {
                        if (i >= input.length) throw ParseException("閉じていない \" があります")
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
                        // 行末の \ は行継続 (何も追加しない)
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

    /** argv をシェルに貼れる 1 行にする ([tokenize] の逆) */
    fun join(args: List<String>): String = args.joinToString(" ") { quote(it) }

    fun quote(arg: String): String = when {
        arg.isEmpty() -> "''"
        arg.all { it.isLetterOrDigit() || it in SAFE } -> arg
        else -> "'" + arg.replace("'", "'\\''") + "'"
    }

    private const val SAFE = "-_./:=,+@%{}"

    /** 先頭がプログラム名 (ffmpeg / ffprobe) なら取り除き、どちらだったかを返す */
    fun splitProgram(tokens: List<String>): Pair<String?, List<String>> {
        val first = tokens.firstOrNull()?.substringAfterLast('/') ?: return null to tokens
        return if (first == "ffmpeg" || first == "ffprobe") first to tokens.drop(1) else null to tokens
    }
}
