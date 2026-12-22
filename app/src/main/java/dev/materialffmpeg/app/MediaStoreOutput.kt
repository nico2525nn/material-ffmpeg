package dev.materialffmpeg.app

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import dev.materialffmpeg.preset.MediaKind
import java.io.File
import java.io.IOException

/**
 * Output destination (MediaStore). Entries are created with IS_PENDING=1, hidden from other apps,
 * and published on success. FFmpeg opens content:// with "w", but some providers do not truncate
 * existing files with "w", so a file that needs rewriting is deleted and created anew.
 */
class MediaStoreOutput(private val context: Context) {

    private val resolver get() = context.contentResolver

    fun create(displayName: String, mime: String, kind: MediaKind): Uri {
        val (collection, dir) = when (kind) {
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Movies"
            MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Music"
        }
        return insert(collection, displayName, mime, "$dir/$FOLDER")
    }

    /** Output of the command mode (any format, so it goes to Downloads) */
    fun createDownload(displayName: String, mime: String, subfolder: String = ""): Uri = insert(
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), displayName, mime,
        "Download/$FOLDER" + if (subfolder.isEmpty()) "" else "/$subfolder",
    )

    fun publish(uri: Uri) {
        val rows = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        if (rows <= 0) throw IOException("cannot publish $uri")
    }

    /**
     * Deletes an unfinished output. Returns false (and logs why) if it could not be removed, so the caller can
     * tell the user that a partial file was left behind. Unexpected exceptions propagate.
     */
    fun delete(uri: Uri): Boolean = try {
        (resolver.delete(uri, null, null) > 0).also { if (!it) Log.w(TAG, "delete $uri: no row removed") }
    } catch (e: SecurityException) {
        Log.w(TAG, "delete $uri failed", e)
        false
    }

    /** Deletes the outputs of this app that were never published. Returns how many there were */
    fun deletePending(): Int = listOf(
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
    ).sumOf { collection -> pendingIn(collection).count(::delete) }

    private fun pendingIn(collection: Uri): List<Uri> {
        val columns = arrayOf(MediaStore.MediaColumns._ID)
        val where = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" // also in subfolders
        val values = arrayOf(context.packageName, "%/$FOLDER/%")
        val cursor = if (Build.VERSION.SDK_INT >= 30) {
            resolver.query(collection, columns, Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, values)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }, null)
        } else {
            @Suppress("DEPRECATION") // replaced by the query argument above in API 30
            resolver.query(MediaStore.setIncludePending(collection), columns, where, values, null)
        }
        return cursor?.use { c -> buildList { while (c.moveToNext()) add(ContentUris.withAppendedId(collection, c.getLong(0))) } }.orEmpty()
    }

    /** False when [cancelled] turned true meanwhile */
    fun copyFrom(file: File, uri: Uri, cancelled: () -> Boolean): Boolean {
        val out = resolver.openOutputStream(uri, "wt") ?: throw IOException("cannot open $uri for writing")
        out.use {
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (!cancelled()) {
                    val n = input.read(buffer)
                    if (n < 0) return true
                    out.write(buffer, 0, n)
                }
            }
        }
        return false
    }

    /** Display name and size (for both SAF and MediaStore URIs) */
    fun describe(uri: Uri): Pair<String, Long> {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0) ?: uri.lastPathSegment ?: "input"
                val size = if (c.isNull(1)) 0L else c.getLong(1)
                return name to size
            }
        }
        return (uri.lastPathSegment ?: "input") to 0L
    }

    private fun insert(collection: Uri, displayName: String, mime: String, relativePath: String): Uri =
        requireNotNull(
            resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }),
        ) { context.getString(R.string.error_create_output) }

    private companion object {
        const val FOLDER = "MaterialFFmpeg"
        private const val TAG = "MffStore"
    }
}
