package dev.materialffmpeg.command

/** Finds out whether a command talks to devices on the local network, which takes a permission since Android 17 */
object LocalNetwork {

    private val URL = Regex("""([A-Za-z][A-Za-z0-9+.-]*)://([^/?#|\s]*)""")
    private val FILES = setOf("content", "file")
    private val LOCAL_NAMES = listOf(".local", ".lan", ".home", ".internal", ".localdomain", ".home.arpa")

    fun isUsed(args: List<String>): Boolean = args.any { arg ->
        URL.findAll(arg).any { it.groupValues[1].lowercase() !in FILES && isLocal(host(it.groupValues[2])) }
    }

    private fun host(authority: String): String = authority.substringAfterLast('@').let {
        if (it.startsWith("[")) it.substring(1).substringBefore(']').substringBefore('%') else it.substringBefore(':')
    }.lowercase().trimEnd('.')

    /** Names are not looked up: one that only the DNS of the router knows is taken for a public one */
    private fun isLocal(host: String): Boolean {
        if (host.isEmpty() || host == "::") return true // waits for connections (srt://:9000, udp://@:1234)
        if (host == "localhost" || host == "::1") return false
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
        return '.' !in host || LOCAL_NAMES.any(host::endsWith)
    }
}
