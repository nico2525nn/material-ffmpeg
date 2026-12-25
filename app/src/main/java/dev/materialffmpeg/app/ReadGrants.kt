package dev.materialffmpeg.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Keeps the inputs of jobs readable. The permission to read a chosen or shared file ends with the activity that received
 * it, but the turn of a job can come after the user has swiped the app away. Granting it to ourselves keeps it until it
 * is revoked. Such grants outlive the process, so they are also listed in [file]. Not thread-safe.
 */
class ReadGrants(private val context: Context, private val file: File = File(context.noBackupFilesDir, "granted")) {

    private val held = mutableSetOf<Uri>()
    /** Left by a process that died */
    private val stale = try {
        if (file.exists()) file.readLines().filter { it.isNotEmpty() }.mapTo(mutableSetOf(), Uri::parse) else mutableSetOf()
    } catch (e: IOException) {
        Log.w(TAG, "cannot read $file", e)
        mutableSetOf()
    }

    /** Grants what is new in [uris], and revokes what is no longer there */
    fun keepOnly(uris: Set<Uri>) {
        val wanted = uris.filterTo(mutableSetOf()) { it.scheme == ContentResolver.SCHEME_CONTENT }
        val old = held + stale - wanted
        val new = wanted - held
        if (old.isEmpty() && new.isEmpty()) return
        save(held + stale + wanted) // before granting, so that nothing is forgotten if the process dies
        for (uri in new) try {
            context.grantUriPermission(context.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w(TAG, "$uri is only readable as long as the app stays open", e)
        }
        old.forEach { context.revokeUriPermission(context.packageName, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        held.clear()
        held += wanted
        stale.clear()
        if (old.isNotEmpty()) save(held)
    }

    private fun save(uris: Set<Uri>) = try {
        file.writeText(uris.joinToString("\n"))
    } catch (e: IOException) {
        Log.w(TAG, "cannot write $file", e) // at worst a grant to ourselves stays until the next reboot
    }

    private companion object { const val TAG = "MffGrants" }
}
