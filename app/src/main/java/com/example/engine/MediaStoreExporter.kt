package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GallerySaveResult(
    val uri: Uri,
    val displayName: String,
    val relativePath: String,
    val fileSizeBytes: Long
)

/**
 * Saves finished MP4 files directly into the device Gallery (Movies/Luma4K)
 * using zero-permission MediaStore atomic IS_PENDING commits on Android 10+.
 */
object MediaStoreExporter {

    private const val GALLERY_FOLDER = "Movies/Luma4K"

    suspend fun saveVideoToGallery(
        context: Context,
        sourceFile: File,
        originalName: String,
        resolutionLabel: String,
        fps: Int
    ): Result<GallerySaveResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.exists() || sourceFile.length() == 0L) {
                throw IllegalStateException("Enhanced video output file is missing or empty.")
            }

            val baseName = originalName
                .substringBeforeLast(".")
                .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                .take(32)
                .ifBlank { "video" }
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outputName = "${baseName}_${resolutionLabel}_${fps}fps_${timestamp}.mp4"

            val resolver = context.contentResolver
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outputName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, GALLERY_FOLDER)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                } else {
                    @Suppress("DEPRECATION")
                    val moviesDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                        "Luma4K"
                    )
                    if (!moviesDir.exists()) moviesDir.mkdirs()
                    @Suppress("DEPRECATION")
                    put(MediaStore.Video.Media.DATA, File(moviesDir, outputName).absolutePath)
                }
            }

            val itemUri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create MediaStore entry in Gallery.")

            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                    out.flush()
                } ?: throw IllegalStateException("Could not open Gallery output stream.")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val finalizeValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, finalizeValues, null, null)
                }

                GallerySaveResult(
                    uri = itemUri,
                    displayName = outputName,
                    relativePath = GALLERY_FOLDER,
                    fileSizeBytes = sourceFile.length()
                )
            } catch (e: Exception) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw e
            }
        }
    }
}
