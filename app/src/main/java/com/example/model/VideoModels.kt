package com.example.model

import android.net.Uri
import android.os.Parcelable
import java.io.Serializable

enum class ProcessingMode(val label: String, val subtitle: String) {
    FAST("Fast", "Hardware GPU shaders"),
    AI("AI", "Real-ESRGAN + RIFE (ncnn/Vulkan)")
}

enum class ResolutionTier(val label: String, val shortSide: Int, val longSide: Int) {
    P1080("1080p", 1080, 1920),
    P1440("2K", 1440, 2560),
    P2160("4K", 2160, 3840)
}

enum class TargetFrameRate(val label: String, val fps: Int?) {
    ORIGINAL("Original", null),
    FPS_30("30 fps", 30),
    FPS_60("60 fps", 60)
}

enum class VideoCodecPreference(val label: String, val mimeType: String, val shortLabel: String) {
    HEVC("H.265 (HEVC)", "video/hevc", "H.265"),
    AVC("H.264 (AVC)", "video/avc", "H.264")
}

data class OutputDimensions(
    val width: Int,
    val height: Int
) {
    val label: String get() = "${width}×${height}"
    val pixelCount: Long get() = width.toLong() * height.toLong()
}

data class VideoMetadata(
    val uriString: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val durationMs: Long,
    val frameRate: Float,
    val bitrateBps: Long,
    val fileSizeBytes: Long,
    val hasAudio: Boolean,
    val audioMimeType: String?
) {
    val uri: Uri get() = Uri.parse(uriString)

    val displayWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width

    val displayHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height

    val isPortrait: Boolean get() = displayHeight > displayWidth

    val aspectRatioLabel: String
        get() {
            if (displayWidth <= 0 || displayHeight <= 0) return "—"
            val gcd = computeGcd(displayWidth, displayHeight)
            val w = displayWidth / gcd
            val h = displayHeight / gcd
            return if (w <= 32 && h <= 32) "$w:$h" else {
                val ratio = displayWidth.toFloat() / displayHeight.toFloat()
                String.format(java.util.Locale.US, "%.2f:1", ratio)
            }
        }

    private fun computeGcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = y
            y = x % y
            x = t
        }
        return x.coerceAtLeast(1)
    }
}

data class EncoderCapability(
    val codec: VideoCodecPreference,
    val encoderName: String,
    val isHardwareAccelerated: Boolean,
    val supports1080p: Boolean,
    val supports2k: Boolean,
    val supports4k: Boolean,
    val supports60fpsAtMax: Boolean,
    val maxWidth: Int,
    val maxHeight: Int
) {
    fun supportsTier(tier: ResolutionTier): Boolean = when (tier) {
        ResolutionTier.P1080 -> supports1080p
        ResolutionTier.P1440 -> supports2k
        ResolutionTier.P2160 -> supports4k
    }
}

data class DeviceCapabilities(
    val hevcEncoder: EncoderCapability?,
    val avcEncoder: EncoderCapability?,
    val preferredCodec: VideoCodecPreference,
    val maxSupportedTier: ResolutionTier,
    val vulkanSupported: Boolean,
    val vulkanVersionLabel: String,
    val availableStorageBytes: Long,
    val totalStorageBytes: Long,
    val memoryClassMb: Int,
    val isLowRamDevice: Boolean
) {
    fun encoderFor(codec: VideoCodecPreference): EncoderCapability? = when (codec) {
        VideoCodecPreference.HEVC -> hevcEncoder
        VideoCodecPreference.AVC -> avcEncoder
    }

    fun supports(tier: ResolutionTier, codec: VideoCodecPreference): Boolean {
        return encoderFor(codec)?.supportsTier(tier) ?: false
    }

    fun supportsAnyCodec(tier: ResolutionTier): Boolean {
        return supports(tier, VideoCodecPreference.HEVC) || supports(tier, VideoCodecPreference.AVC)
    }
}

data class StorageCheckResult(
    val estimatedOutputBytes: Long,
    val requiredFreeBytes: Long,
    val availableFreeBytes: Long,
    val hasEnoughSpace: Boolean
)

data class EnhancementConfig(
    val mode: ProcessingMode = ProcessingMode.FAST,
    val resolutionTier: ResolutionTier = ResolutionTier.P1080,
    val targetFrameRate: TargetFrameRate = TargetFrameRate.ORIGINAL,
    val sharpenStrength: Float = 0.35f,
    val denoiseStrength: Float = 0.25f,
    val codecPreference: VideoCodecPreference = VideoCodecPreference.HEVC,
    val previewStartMs: Long = 0L
)

data class ProcessingChunk(
    val index: Int,
    val startMs: Long,
    val endMs: Long
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
}

enum class ProcessingStage(val label: String) {
    PREPARING("Preparing chunks"),
    ENHANCING("Enhancing frames"),
    MERGING("Merging chunks & audio"),
    SAVING("Saving to gallery")
}

data class CompletedStats(
    val outputUriString: String,
    val outputDisplayName: String,
    val relativeGalleryPath: String,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputFps: Int,
    val codecUsed: VideoCodecPreference,
    val outputFileSizeBytes: Long,
    val elapsedMs: Long,
    val audioPreserved: Boolean,
    val chunksProcessed: Int
)

sealed interface ProcessingJobState {
    data object Idle : ProcessingJobState

    data class GeneratingPreview(
        val progressPercent: Int = 0
    ) : ProcessingJobState

    data class ReadyForPreview(
        val originalUriString: String,
        val enhancedPreviewPath: String,
        val previewStartMs: Long,
        val previewDurationMs: Long,
        val outputWidth: Int,
        val outputHeight: Int,
        val outputFps: Int,
        val codecUsed: VideoCodecPreference
    ) : ProcessingJobState

    data class Processing(
        val progressPercent: Int,
        val currentChunk: Int,
        val totalChunks: Int,
        val stage: ProcessingStage,
        val elapsedMs: Long,
        val estimatedRemainingMs: Long?,
        val activeCodec: VideoCodecPreference
    ) : ProcessingJobState

    data class SavingToGallery(
        val elapsedMs: Long,
        val activeCodec: VideoCodecPreference
    ) : ProcessingJobState

    data class Completed(
        val stats: CompletedStats
    ) : ProcessingJobState

    data object Cancelled : ProcessingJobState

    data class Error(
        val title: String,
        val message: String,
        val recoverable: Boolean = true
    ) : ProcessingJobState
}

enum class AiModelSlotType(val label: String, val description: String) {
    REAL_ESRGAN_PARAM("Real-ESRGAN (.param)", "Upscaling network architecture file"),
    REAL_ESRGAN_BIN("Real-ESRGAN (.bin)", "Upscaling network weights file"),
    RIFE_PARAM("RIFE (.param)", "Frame interpolation architecture file"),
    RIFE_BIN("RIFE (.bin)", "Frame interpolation weights file")
}

data class SavedModelSlot(
    val type: AiModelSlotType,
    val fileName: String?,
    val uriString: String?
) {
    val isConfigured: Boolean get() = !uriString.isNullOrBlank()
}
