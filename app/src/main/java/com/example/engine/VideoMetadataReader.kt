package com.example.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.example.logging.AppLogger
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ActualVideoStats(
    val width: Int,
    val height: Int,
    val fps: Float,
    val bitrateBps: Long,
    val mimeType: String?,
    val hdrLabel: String
)

/**
 * Reads video metadata strictly via ContentResolver URIs (Photo Picker safe),
 * detects Dolby Vision / HDR10 / HLG / codec / container formats, and verifies actual output files.
 */
object VideoMetadataReader {

    private const val TAG = "Metadata"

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
            var videoMime: String? = null
            var hdrLabel = "SDR"
            var isHdr = false
            var isDolbyVision = false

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

                // Check color transfer from retriever (API 30+)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    val transfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
                    if (transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                        hdrLabel = "HDR10"
                        isHdr = true
                    } else if (transfer == MediaFormat.COLOR_TRANSFER_HLG) {
                        hdrLabel = "HLG"
                        isHdr = true
                    }
                }
            } finally {
                runCatching { retriever.release() }
            }

            // Refine codec MIME, true frame rate, and Dolby Vision / HDR format via MediaExtractor
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        videoMime = mime
                        if (mime.equals("video/dolby-vision", ignoreCase = true)) {
                            isDolbyVision = true
                            isHdr = true
                            hdrLabel = "Dolby Vision"
                        }
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            val extractedFps = format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                            if (extractedFps > 1f) fps = extractedFps
                        }
                        if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) && !isDolbyVision) {
                            when (format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                                MediaFormat.COLOR_TRANSFER_ST2084 -> {
                                    hdrLabel = "HDR10"
                                    isHdr = true
                                }
                                MediaFormat.COLOR_TRANSFER_HLG -> {
                                    hdrLabel = "HLG"
                                    isHdr = true
                                }
                            }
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
            val ext = displayName.substringAfterLast(".", "mp4").uppercase()

            val metadata = VideoMetadata(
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
                audioMimeType = audioMime,
                videoMimeType = videoMime,
                containerFormat = ext.take(6),
                hdrFormatLabel = hdrLabel,
                isHdr = isHdr,
                isDolbyVision = isDolbyVision
            )

            AppLogger.info(
                TAG,
                "Loaded '${metadata.displayName}': ${metadata.displayWidth}×${metadata.displayHeight} ${metadata.aspectRatioLabel}, " +
                    "${String.format(java.util.Locale.US, "%.1f", metadata.frameRate)} fps, " +
                    "${metadata.videoCodecLabel} / ${metadata.hdrFormatLabel}, ${metadata.containerFormat}, " +
                    "audio=${metadata.audioMimeType ?: "none"}"
            )
            metadata
        }
    }

    /**
     * Reads ACTUAL encoded stats directly from the produced MP4 file (never trusting requested config blindly).
     */
    fun readActualOutputStats(file: File, fallbackWidth: Int, fallbackHeight: Int, fallbackFps: Float): ActualVideoStats {
        var width = fallbackWidth
        var height = fallbackHeight
        var fps = fallbackFps
        var bitrate = 0L
        var mime: String? = null
        var hdrLabel = "SDR"

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.let {
                if (it > 0) width = it
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.let {
                if (it > 0) height = it
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let {
                if (it > 0L) bitrate = it
            }
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (bitrate <= 0L && durationMs > 0L) {
                bitrate = (file.length() * 8L * 1000L) / durationMs
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                when (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()) {
                    MediaFormat.COLOR_TRANSFER_ST2084 -> hdrLabel = "HDR10"
                    MediaFormat.COLOR_TRANSFER_HLG -> hdrLabel = "HLG"
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }

        // Compute true measured average FPS by counting video sample timestamps from MediaExtractor
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val trackMime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (trackMime.startsWith("video/")) {
                    mime = trackMime
                    if (trackMime.equals("video/dolby-vision", ignoreCase = true)) {
                        hdrLabel = "Dolby Vision"
                    } else if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        when (fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                            MediaFormat.COLOR_TRANSFER_ST2084 -> hdrLabel = "HDR10"
                            MediaFormat.COLOR_TRANSFER_HLG -> hdrLabel = "HLG"
                        }
                    }
                    extractor.selectTrack(i)
                    var count = 0
                    var firstPts = -1L
                    var lastPts = -1L
                    while (count < 400) {
                        val pts = extractor.sampleTime
                        if (pts < 0) break
                        if (firstPts < 0) firstPts = pts
                        lastPts = pts
                        count++
                        if (!extractor.advance()) break
                    }
                    val spanUs = (lastPts - firstPts)
                    if (count >= 4 && spanUs > 100_000L) {
                        fps = ((count - 1).toDouble() / (spanUs.toDouble() / 1_000_000.0)).toFloat()
                    } else if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                    }
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }

        return ActualVideoStats(
            width = width,
            height = height,
            fps = fps.coerceIn(1f, 240f),
            bitrateBps = bitrate,
            mimeType = mime,
            hdrLabel = hdrLabel
        )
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
        }
        return Pair(name, size)
    }
}
