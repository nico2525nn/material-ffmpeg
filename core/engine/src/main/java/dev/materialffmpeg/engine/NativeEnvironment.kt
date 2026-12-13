package dev.materialffmpeg.engine

import android.content.Context
import android.system.Os
import java.io.File

/**
 * Prepares the runtime environment for the external libraries FFmpeg uses (fontconfig / OpenSSL).
 * Call once in the :engine process before running a tool.
 */
internal object NativeEnvironment {

    /**
     * Android's CA certificate store. The file names use the old OpenSSL 0.9 hash format, which current
     * OpenSSL cannot look up via CApath (SSL_CERT_DIR), so they are bundled into one PEM for SSL_CERT_FILE
     */
    private val CA_DIRS = listOf(
        "/apex/com.android.conscrypt/cacerts", // Android 14+
        "/system/etc/security/cacerts",
    )

    private val FONT_DIRS = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts")

    fun setup(context: Context) {
        val fontsConf = writeFontsConf(context)
        Os.setenv("FONTCONFIG_FILE", fontsConf.absolutePath, true)
        CA_DIRS.firstOrNull { File(it).isDirectory }?.let { dir ->
            Os.setenv("SSL_CERT_FILE", writeCaBundle(context, File(dir)).absolutePath, true)
        }
        Os.setenv("TMPDIR", context.cacheDir.absolutePath, true)
    }

    /** Bundles the PEMs of the certificate directory; rebuilt when an OS update changes them */
    private fun writeCaBundle(context: Context, dir: File): File {
        val bundle = File(context.cacheDir, "cacerts.pem")
        val certs = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val fingerprint = certs.joinToString(",") { "${it.name}:${it.length()}" }.hashCode().toString()
        val marker = File(context.cacheDir, "cacerts.pem.id")
        if (bundle.exists() && marker.exists() && marker.readText() == fingerprint) return bundle
        val pem = Regex("-----BEGIN CERTIFICATE-----[\\s\\S]+?-----END CERTIFICATE-----")
        bundle.bufferedWriter().use { out ->
            for (f in certs) {
                runCatching { pem.find(f.readText())?.value }.getOrNull()?.let { out.write(it); out.write("\n") }
            }
        }
        marker.writeText(fingerprint)
        return bundle
    }

    /** Directory for fonts added by the user (searched by fontconfig) */
    fun userFontDir(context: Context) = File(context.filesDir, "fonts").apply { mkdirs() }

    private fun writeFontsConf(context: Context): File {
        val cacheDir = File(context.cacheDir, "fontconfig").apply { mkdirs() }
        val dirs = (FONT_DIRS.filter { File(it).isDirectory } + userFontDir(context).absolutePath)
            .joinToString("\n") { "  <dir>${escape(it)}</dir>" }
        val conf = """
            |<?xml version="1.0"?>
            |<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            |<fontconfig>
            |$dirs
            |  <cachedir>${escape(cacheDir.absolutePath)}</cachedir>
            |${alias("sans-serif", "Roboto", "Noto Sans CJK JP", "Noto Sans", "Noto Color Emoji")}
            |${alias("serif", "Noto Serif", "Noto Serif CJK JP", "Noto Sans CJK JP")}
            |${alias("monospace", "Droid Sans Mono", "Cutive Mono", "Noto Sans CJK JP")}
            |  <alias><family>Sans</family><prefer><family>sans-serif</family></prefer></alias>
            |  <alias><family>Arial</family><prefer><family>sans-serif</family></prefer></alias>
            |  <alias><family>Helvetica</family><prefer><family>sans-serif</family></prefer></alias>
            |  <alias><family>Times New Roman</family><prefer><family>serif</family></prefer></alias>
            |  <alias><family>Courier New</family><prefer><family>monospace</family></prefer></alias>
            |</fontconfig>
            |""".trimMargin()
        val file = File(context.filesDir, "fonts.conf")
        if (!file.exists() || file.readText() != conf) file.writeText(conf)
        return file
    }

    private fun alias(family: String, vararg prefer: String) =
        "  <alias><family>$family</family><prefer>" +
            prefer.joinToString("") { "<family>$it</family>" } +
            "</prefer></alias>"

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
