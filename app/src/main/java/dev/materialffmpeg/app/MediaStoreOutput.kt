package dev.materialffmpeg.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.materialffmpeg.preset.MediaKind
import java.io.File

/**
 * 出力先 (MediaStore)。作成時は IS_PENDING=1 で他のアプリから見えず、成功したら公開する。
 * FFmpeg は content:// を "w" で開くが、"w" で既存ファイルを切り詰めないプロバイダがあるので、
 * 作り直しが必要なときは削除して新しく作る。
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

    /** コマンドモードの出力 (形式を問わないのでダウンロードに置く) */
    fun createDownload(displayName: String, mime: String): Uri =
        insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), displayName, mime, "Download/$FOLDER")

    fun publish(uri: Uri) {
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    fun delete(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }

    fun copyFrom(file: File, uri: Uri) {
        resolver.openOutputStream(uri, "wt")!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
    }

    /** 表示名とサイズ (SAF / MediaStore のどちらの URI でも) */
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
        ) { "保存先を作成できませんでした" }

    private companion object {
        const val FOLDER = "MaterialFFmpeg"
    }
}
