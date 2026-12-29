package com.xiaomi15t.dualcam.media

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import com.xiaomi15t.dualcam.model.PhotoOutputFormat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Scoped-Storage-compliant media persistence layer writing all photos & videos
 * directly to **`DCIM/DualCam/`** via Android `MediaStore` API (API 28–36 safe).
 */
object MediaStoreSaver {
    private const val TAG = "MediaStoreSaver"
    const val ALBUM_FOLDER = "DualCam"
    val RELATIVE_DIR: String = "${Environment.DIRECTORY_DCIM}/$ALBUM_FOLDER"

    data class PendingMedia(
        val uri: Uri,
        val fileName: String,
        val mimeType: String,
        val isVideo: Boolean
    )

    fun createPhotoFileName(prefix: String = "DUALCAM_IMG", format: PhotoOutputFormat): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "${prefix}_$ts.${format.extension}"
    }

    fun createVideoFileName(prefix: String = "DUALCAM_VID"): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "${prefix}_$ts.mp4"
    }

    fun createPendingImage(
        context: Context,
        fileName: String,
        mimeType: String
    ): PendingMedia? {
        val resolver = context.contentResolver
        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.DATE_ADDED, nowMs / 1000L)
            put(MediaStore.Images.Media.DATE_MODIFIED, nowMs / 1000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                val dir = ensureLegacyDir()
                val file = File(dir, fileName)
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val uri = runCatching { resolver.insert(collection, values) }
            .onFailure { Log.e(TAG, "Failed inserting pending image $fileName", it) }
            .getOrNull() ?: return null

        return PendingMedia(uri = uri, fileName = fileName, mimeType = mimeType, isVideo = false)
    }

    fun createPendingVideo(
        context: Context,
        fileName: String
    ): PendingMedia? {
        val resolver = context.contentResolver
        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Video.Media.DATE_ADDED, nowMs / 1000L)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowMs / 1000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_DIR)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                val dir = ensureLegacyDir()
                val file = File(dir, fileName)
                put(MediaStore.Video.Media.DATA, file.absolutePath)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val uri = runCatching { resolver.insert(collection, values) }
            .onFailure { Log.e(TAG, "Failed inserting pending video $fileName", it) }
            .getOrNull() ?: return null

        return PendingMedia(uri = uri, fileName = fileName, mimeType = "video/mp4", isVideo = true)
    }

    fun openWriteDescriptor(context: Context, uri: Uri): ParcelFileDescriptor? {
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "rw")
        }.onFailure {
            Log.e(TAG, "Failed opening ParcelFileDescriptor for $uri", it)
        }.getOrNull()
    }

    fun commitPending(context: Context, media: PendingMedia) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                if (media.isVideo) {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                } else {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
            }
            runCatching { context.contentResolver.update(media.uri, values, null, null) }
                .onFailure { Log.e(TAG, "Failed clearing IS_PENDING for ${media.uri}", it) }
        }
    }

    fun deletePending(context: Context, media: PendingMedia?) {
        if (media == null) return
        runCatching { context.contentResolver.delete(media.uri, null, null) }
            .onFailure { Log.w(TAG, "Failed cleaning up abandoned media ${media.uri}", it) }
    }

    fun queryLatestMediaUri(resolver: ContentResolver): Pair<Uri, Boolean>? {
        val imageUri = queryLatestFromCollection(
            resolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media._ID
        )
        val videoUri = queryLatestFromCollection(
            resolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media._ID
        )
        return when {
            imageUri == null && videoUri == null -> null
            imageUri != null && videoUri == null -> imageUri.first to false
            imageUri == null && videoUri != null -> videoUri.first to true
            else -> if (videoUri!!.second >= imageUri!!.second) videoUri.first to true else imageUri.first to false
        }
    }

    private fun queryLatestFromCollection(
        resolver: ContentResolver,
        collection: Uri,
        dateCol: String,
        idCol: String
    ): Pair<Uri, Long>? {
        return runCatching {
            val projection = arrayOf(idCol, dateCol)
            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.MediaColumns.DATA} LIKE ?"
            }
            val args = arrayOf("%$ALBUM_FOLDER%")
            resolver.query(collection, projection, selection, args, "$dateCol DESC")?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    val date = cursor.getLong(1)
                    Uri.withAppendedPath(collection, id.toString()) to date
                } else null
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun ensureLegacyDir(): File {
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val dir = File(dcim, ALBUM_FOLDER)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
}
