package com.example.model

import android.net.Uri

enum class ProcessingMode(val label: String, val subtitle: String) {
    OFFLINE("Offline", "On-device GPU shaders · Private"),
    ONLINE("Online", "Cloud AI Super-Res · Much better")
}

enum class ResolutionTier(val label: String, val shortSide: Int, val longSide: Int) {
    P1080("1080p", 1080, 1920),
    P1440("2K", 1440, 2560),
    P2160("4K", 2160, 3840)
}

enum class QualityPreset(
    val label: String,
    val description: String,
    val bitrateMultiplier: Double
) {
    STANDARD("Standard", "Balanced size & detail", 1.0),
    HIGH("High", "Crisp high-bitrate", 1.6),
    MASTER("Master", "Maximum detail · Studio", 2.4)
}

enum class TargetFrameRate(val label: String, val fps: Int?) {
    ORIGINAL("Original", null),
    FPS_30("30 fps", 30),
    FPS_60("60 fps", 60),
    FPS_120("120 fps", 120)
}

enum class VideoCodecPreference(
    val label: String,
    val mimeType: String,
    val shortLabel: String,
    val containerExtension: String = "mp4"
) {
    HEVC("H.265 (HEVC)", "video/hevc", "H.265"),
    AVC("H.264 (AVC)", "video/avc", "H.264"),
    DOLBY_VISION("Dolby Vision", "video/dolby-vision", "DV"),
    AV1("AV1", "video/av01", "AV1"),
    VP9("VP9", "video/x-vnd.on2.vp9", "VP9")
}

enum class HdrModePreference(val label: String, val description: String) {
    AUTO("Auto / Keep", "Keep original HDR or SDR"),
    SDR("SDR (BT.709)", "Universal compatibility"),
    HDR10("HDR10 (PQ)", "10-bit BT.2020 high dynamic range"),
    HLG("HLG", "Hybrid Log-Gamma broadcast HDR"),
    DOLBY_VISION("Dolby Vision", "Best cinema HDR (fallback HDR10)")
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
    val audioMimeType: String?,
    val videoMimeType: String? = null,
    val containerFormat: String = "MP4",
    val hdrFormatLabel: String = "SDR",
    val isHdr: Boolean = false,
    val isDolbyVision: Boolean = false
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

    val videoCodecLabel: String
        get() = when {
            isDolbyVision -> "Dolby Vision"
            videoMimeType.equals("video/hevc", true) -> "HEVC"
            videoMimeType.equals("video/avc", true) -> "H.264"
            videoMimeType.equals("video/av01", true) -> "AV1"
            videoMimeType.equals("video/x-vnd.on2.vp9", true) -> "VP9"
            !videoMimeType.isNullOrBlank() -> videoMimeType.substringAfter("/").uppercase()
            else -> "Video"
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
    val supports10BitHdr: Boolean,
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
    val encoders: Map<VideoCodecPreference, EncoderCapability>,
    val preferredCodec: VideoCodecPreference,
    val maxSupportedTier: ResolutionTier,
    val hdrEditingSupported: Boolean,
    val dolbyVisionEncodeSupported: Boolean,
    val vulkanSupported: Boolean,
    val vulkanVersionLabel: String,
    val availableStorageBytes: Long,
    val totalStorageBytes: Long,
    val memoryClassMb: Int,
    val isLowRamDevice: Boolean
) {
    val hevcEncoder: EncoderCapability? get() = encoders[VideoCodecPreference.HEVC]
    val avcEncoder: EncoderCapability? get() = encoders[VideoCodecPreference.AVC]
    val dolbyVisionEncoder: EncoderCapability? get() = encoders[VideoCodecPreference.DOLBY_VISION]
    val av1Encoder: EncoderCapability? get() = encoders[VideoCodecPreference.AV1]
    val vp9Encoder: EncoderCapability? get() = encoders[VideoCodecPreference.VP9]

    fun encoderFor(codec: VideoCodecPreference): EncoderCapability? = encoders[codec]

    fun supports(tier: ResolutionTier, codec: VideoCodecPreference): Boolean {
        return encoderFor(codec)?.supportsTier(tier) ?: false
    }

    fun supportsAnyCodec(tier: ResolutionTier): Boolean {
        return encoders.values.any { it.supportsTier(tier) }
    }
}

data class StorageCheckResult(
    val estimatedOutputBytes: Long,
    val requiredFreeBytes: Long,
    val availableFreeBytes: Long,
    val hasEnoughSpace: Boolean
)

data class OnlineServerConfig(
    val serverUrl: String = "",
    val apiKey: String = ""
) {
    val isConfigured: Boolean get() = serverUrl.trim().startsWith("http://") || serverUrl.trim().startsWith("https://")
}

data class EnhancementConfig(
    val mode: ProcessingMode = ProcessingMode.OFFLINE,
    val resolutionTier: ResolutionTier = ResolutionTier.P1080,
    val qualityPreset: QualityPreset = QualityPreset.HIGH,
    val targetFrameRate: TargetFrameRate = TargetFrameRate.ORIGINAL,
    val sharpenStrength: Float = 0.55f,
    val denoiseStrength: Float = 0.35f,
    val codecPreference: VideoCodecPreference = VideoCodecPreference.HEVC,
    val hdrMode: HdrModePreference = HdrModePreference.AUTO,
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
    PREPARING("Preparing pipeline"),
    UPLOADING("Uploading to cloud AI"),
    ENHANCING("Enhancing & interpolating"),
    DOWNLOADING("Downloading enhanced video"),
    MERGING("Merging chunks & audio"),
    SAVING("Saving to gallery")
}

data class CompletedStats(
    val outputUriString: String,
    val outputDisplayName: String,
    val relativeGalleryPath: String,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputFps: Float,
    val outputBitrateBps: Long,
    val codecUsed: VideoCodecPreference,
    val hdrLabel: String,
    val modeUsed: ProcessingMode,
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
        val outputFps: Float,
        val outputBitrateBps: Long,
        val codecUsed: VideoCodecPreference,
        val hdrLabel: String
    ) : ProcessingJobState

    data class Processing(
        val progressPercent: Int,
        val currentChunk: Int,
        val totalChunks: Int,
        val stage: ProcessingStage,
        val elapsedMs: Long,
        val estimatedRemainingMs: Long?,
        val activeCodec: VideoCodecPreference,
        val activeMode: ProcessingMode = ProcessingMode.OFFLINE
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
