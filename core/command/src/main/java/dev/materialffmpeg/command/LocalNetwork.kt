package dev.materialffmpeg.command

/** Finds out whether a command talks to devices on the local network, which takes a permission since Android 17 */
object LocalNetwork {

    // FFmpeg takes http:host as well as http://host, and the colon is escaped inside filters and tee
    private val URL = Regex(
        """(?<![a-z0-9])(?:https?|httpproxy|icecast|ftp|gophers?|mms[ht]|rtmp(?:t?[es])?|rtmpt|rtsps?|rtp|srtp|sctp|srt|tcp|tls|dtls|udp|udplite|satip|sap)""" +
            """\\*:(//)?([^/?#|,;'"\s]*)""",
        RegexOption.IGNORE_CASE,
    )
    private val LOCAL_NAMES = listOf(".local", ".lan", ".home", ".internal", ".localdomain", ".home.arpa", ".fritz.box")

    fun isUsed(args: List<String>): Boolean = args.any { arg ->
        URL.findAll(arg).any { m ->
            val (slashes, authority) = m.destructured
            // "udp://:1234" waits for connections, "title=http: ..." is just text
            (slashes.isNotEmpty() || authority.isNotEmpty()) && isLocal(host(authority))
        }
    }

    private fun host(authority: String): String = authority.replace("\\", "").substringAfterLast('@').let {
        if (it.startsWith("[")) it.substring(1).substringBefore(']').substringBefore('%') else it.substringBefore(':')
    }.lowercase().trimEnd('.')

    /** Names are not looked up: one that only the DNS of the router knows is taken for a public one */
    private fun isLocal(host: String): Boolean {
        if (host.isEmpty() || host == "::") return true
        if (host == "localhost" || host == "::1") return false
        if (host.startsWith("::ffff:") && '.' in host) return isLocal(host.removePrefix("::ffff:"))
        if (':' in host) {
            val first = host.substringBefore(':').toIntOrNull(16) ?: return false
            return first and 0xfe00 == 0xfc00 || first and 0xffc0 == 0xfe80 || first and 0xff00 == 0xff00
        }
        val ip = host.split('.').map { it.toIntOrNull() ?: -1 }
        if (ip.size == 4 && ip.all { it in 0..255 }) {
            val (a, b) = ip
            return a == 0 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) ||
                (a == 100 && b in 64..127) || a in 224..239 || ip.all { it == 255 }
        }
        return '.' !in host || LOCAL_NAMES.any { ".$host".endsWith(it) }
    }
}
