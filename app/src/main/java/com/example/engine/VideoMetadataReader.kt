package com.example.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads video metadata strictly via Android ContentResolver URIs (Photo Picker safe).
 */
object VideoMetadataReader {

    suspend fun read(context: Context, uri: Uri): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            val retriever = MediaMetadataRetriever()
            var width = 0
            var height = 0
            var rotation = 0
            var durationMs = 0L
            var bitrateBps = 0L
            var fps = 30f
            var hasAudio = false
            var audioMime: String? = null

            try {
                retriever.setDataSource(context, uri)
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L

                val hasAudioStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                hasAudio = hasAudioStr.equals("yes", ignoreCase = true)

                val captureFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                    ?.toFloatOrNull()
                if (captureFps != null && captureFps > 1f) {
                    fps = captureFps
                }
            } finally {
                runCatching { retriever.release() }
            }

            // Refine FPS and audio MIME via MediaExtractor
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            val extractedFps = format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                            if (extractedFps > 1f) fps = extractedFps
                        }
                        if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                            width = format.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                            height = format.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                    } else if (mime.startsWith("audio/")) {
                        hasAudio = true
                        audioMime = mime
                    }
                }
            } catch (_: Exception) {
                // Keep retriever metadata as fallback
            } finally {
                runCatching { extractor.release() }
            }

            if (width <= 0 || height <= 0 || durationMs <= 0L) {
                throw IllegalArgumentException("This file does not appear to be a valid playable video.")
            }

            val (displayName, fileSizeBytes) = queryDisplayNameAndSize(context, uri)

            VideoMetadata(
                uriString = uri.toString(),
                displayName = displayName,
                width = width,
                height = height,
                rotationDegrees = rotation,
                durationMs = durationMs,
                frameRate = fps.coerceIn(1f, 240f),
                bitrateBps = bitrateBps,
                fileSizeBytes = fileSizeBytes,
                hasAudio = hasAudio,
                audioMimeType = audioMime
            )
        }
    }

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "video.mp4"
        var size = 0L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
            // Keep defaults
        }
        return Pair(name, size)
    }
}
