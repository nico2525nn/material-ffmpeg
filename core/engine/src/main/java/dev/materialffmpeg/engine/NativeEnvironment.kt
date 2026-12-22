package dev.materialffmpeg.engine

import android.content.Context
import android.system.Os
import android.util.Log
import dev.materialffmpeg.engine.EngineService.Companion.TAG
import java.io.File
import java.io.IOException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.util.Base64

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
        // With full storage neither file can be written. Only text drawing and HTTPS need them, so go on without
        attempt("fontconfig") { Os.setenv("FONTCONFIG_FILE", writeFontsConf(context).absolutePath, true) }
        attempt("CA certificates") { setupCertificates(context) }
        Os.setenv("TMPDIR", context.cacheDir.absolutePath, true)
    }

    private inline fun attempt(what: String, block: () -> Unit) {
        try { block() } catch (e: IOException) { Log.e(TAG, "$what could not be set up", e) }
    }

    private fun setupCertificates(context: Context) {
        val caDir = CA_DIRS.firstOrNull { File(it).isDirectory }
        if (caDir == null) {
            Log.e(TAG, "no CA certificate directory found (${CA_DIRS.joinToString()}); HTTPS verification will fail")
        } else {
            writeCaBundle(context, File(caDir))?.let { Os.setenv("SSL_CERT_FILE", it.absolutePath, true) }
        }
    }

    /**
     * Bundles the certificate directory into one PEM; rebuilt when an OS update changes it.
     * Each file is parsed as X.509 (the files also carry a text dump after the PEM block), so only certificates
     * that actually decode go into the bundle, re-encoded from their DER form. Files that fail are logged by name.
     * Returns null (and logs an error) if no certificate could be read; HTTPS then fails verification visibly.
     */
    private fun writeCaBundle(context: Context, dir: File): File? {
        val bundle = File(context.cacheDir, "cacerts.pem")
        val certs = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val fingerprint = certs.joinToString(",") { "${it.name}:${it.length()}:${it.lastModified()}" }.hashCode().toString()
        val marker = File(context.cacheDir, "cacerts.pem.id")
        if (bundle.exists() && marker.exists() && marker.readText() == fingerprint) return bundle

        val factory = CertificateFactory.getInstance("X.509")
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray())
        val pem = StringBuilder()
        var failed = 0
        for (f in certs) {
            try {
                val cert = f.inputStream().buffered().use { factory.generateCertificate(it) }
                pem.append("-----BEGIN CERTIFICATE-----\n")
                    .append(encoder.encodeToString(cert.encoded))
                    .append("\n-----END CERTIFICATE-----\n")
            } catch (e: CertificateException) {
                failed++
                Log.w(TAG, "skipping CA certificate ${f.path}: $e")
            } catch (e: IOException) {
                failed++
                Log.w(TAG, "cannot read CA certificate ${f.path}: $e")
            }
        }
        if (pem.isEmpty()) {
            Log.e(TAG, "no CA certificate could be read from $dir (${certs.size} files); HTTPS verification will fail")
            return null
        }
        if (failed > 0) Log.w(TAG, "CA bundle: ${certs.size - failed} certificates, $failed skipped")
        // Write to a temporary file and rename, so a crash mid-write never leaves a truncated bundle in place
        val tmp = File(context.cacheDir, "cacerts.pem.tmp")
        tmp.writeText(pem.toString())
        if (!tmp.renameTo(bundle)) throw IOException("cannot replace $bundle")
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
