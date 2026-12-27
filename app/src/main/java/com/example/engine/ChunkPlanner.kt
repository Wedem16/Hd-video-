package com.example.engine

import com.example.model.DeviceCapabilities
import com.example.model.OutputDimensions
import com.example.model.ProcessingChunk
import com.example.model.QualityPreset
import com.example.model.ResolutionTier
import com.example.model.StorageCheckResult
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import kotlin.math.roundToInt

/**
 * Pure, testable math helpers for aspect-ratio-safe upscaling, chunking,
 * codec fallback selection (HEVC/AVC/Dolby Vision/AV1/VP9), bitrate quality presets,
 * storage safety, frame-rate interval calculation, and ETA estimation.
 */
object ChunkPlanner {

    const val PREVIEW_DURATION_MS = 3_000L
    const val DEFAULT_CHUNK_DURATION_MS = 20_000L
    const val LOW_RAM_CHUNK_DURATION_MS = 10_000L
    const val STORAGE_SAFETY_MULTIPLIER = 1.5
    const val STORAGE_MIN_HEADROOM_BYTES = 200L * 1024L * 1024L // 200 MB

    fun computeOutputDimensions(
        sourceWidth: Int,
        sourceHeight: Int,
        tier: ResolutionTier
    ): OutputDimensions {
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            return OutputDimensions(tier.longSide, tier.shortSide)
        }

        val isPortrait = sourceHeight > sourceWidth
        val boxWidth = if (isPortrait) tier.shortSide else tier.longSide
        val boxHeight = if (isPortrait) tier.longSide else tier.shortSide

        val scale = minOf(
            boxWidth.toDouble() / sourceWidth.toDouble(),
            boxHeight.toDouble() / sourceHeight.toDouble()
        )

        val rawW = (sourceWidth * scale).roundToInt()
        val rawH = (sourceHeight * scale).roundToInt()

        return OutputDimensions(
            width = alignToEven(rawW).coerceAtLeast(16),
            height = alignToEven(rawH).coerceAtLeast(16)
        )
    }

    fun alignToEven(value: Int): Int {
        val rounded = (value + 1) / 2 * 2
        return rounded.coerceAtLeast(2)
    }

    fun computeFrameIntervalUs(targetFps: Int): Long {
        val safeFps = targetFps.coerceIn(1, 240)
        return (1_000_000.0 / safeFps.toDouble()).roundToInt().toLong()
    }

    fun buildChunks(
        durationMs: Long,
        isLowRamDevice: Boolean = false,
        overrideChunkDurationMs: Long? = null
    ): List<ProcessingChunk> {
        val safeDuration = durationMs.coerceAtLeast(1_000L)
        val chunkSize = (overrideChunkDurationMs
            ?: if (isLowRamDevice) LOW_RAM_CHUNK_DURATION_MS else DEFAULT_CHUNK_DURATION_MS)
            .coerceAtLeast(3_000L)

        if (safeDuration <= chunkSize + 2_000L) {
            return listOf(ProcessingChunk(index = 0, startMs = 0L, endMs = safeDuration))
        }

        val chunks = mutableListOf<ProcessingChunk>()
        var cursor = 0L
        var index = 0
        while (cursor < safeDuration) {
            val end = (cursor + chunkSize).coerceAtMost(safeDuration)
            if (safeDuration - end in 1L..2_499L && chunks.isNotEmpty()) {
                chunks.add(ProcessingChunk(index = index, startMs = cursor, endMs = safeDuration))
                break
            } else {
                chunks.add(ProcessingChunk(index = index, startMs = cursor, endMs = end))
            }
            cursor = end
            index++
        }
        return chunks
    }

    /**
     * Computes high-visual-quality hardware video bitrate using resolution, fps, codec efficiency,
     * and the user's selected [qualityPreset].
     */
    fun estimateVideoBitrateBps(
        dimensions: OutputDimensions,
        fps: Int,
        codec: VideoCodecPreference,
        qualityPreset: QualityPreset = QualityPreset.HIGH
    ): Int {
        val baseBpsPerPixelPerFrame = when (codec) {
            VideoCodecPreference.AV1 -> 0.056
            VideoCodecPreference.VP9 -> 0.070
            VideoCodecPreference.HEVC -> 0.076
            VideoCodecPreference.DOLBY_VISION -> 0.092
            VideoCodecPreference.AVC -> 0.125
        }
        val clampedFps = fps.coerceIn(15, 120)
        val raw = dimensions.pixelCount * clampedFps * baseBpsPerPixelPerFrame * qualityPreset.bitrateMultiplier
        val minBps = when (codec) {
            VideoCodecPreference.AVC -> (8_000_000 * qualityPreset.bitrateMultiplier).roundToInt()
            else -> (5_500_000 * qualityPreset.bitrateMultiplier).roundToInt()
        }
        val maxBps = when (qualityPreset) {
            QualityPreset.STANDARD -> 45_000_000
            QualityPreset.HIGH -> 75_000_000
            QualityPreset.MASTER -> 110_000_000
        }
        return raw.roundToInt().coerceIn(minBps, maxBps)
    }

    fun resolveEffectiveFps(sourceFps: Float, target: TargetFrameRate): Int {
        return target.fps ?: sourceFps.roundToInt().coerceIn(15, 120)
    }

    fun checkStorage(
        metadata: VideoMetadata,
        tier: ResolutionTier,
        targetFrameRate: TargetFrameRate,
        codec: VideoCodecPreference,
        availableFreeBytes: Long,
        qualityPreset: QualityPreset = QualityPreset.HIGH
    ): StorageCheckResult {
        val dims = computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, tier)
        val fps = resolveEffectiveFps(metadata.frameRate, targetFrameRate)
        val videoBps = estimateVideoBitrateBps(dims, fps, codec, qualityPreset).toLong()
        val audioBps = if (metadata.hasAudio) 256_000L else 0L
        val durationSec = (metadata.durationMs / 1000.0).coerceAtLeast(1.0)
        val estimatedOutputBytes = ((videoBps + audioBps) / 8.0 * durationSec).toLong()
            .coerceAtLeast(1_048_576L)
        val requiredFreeBytes = (estimatedOutputBytes * STORAGE_SAFETY_MULTIPLIER).toLong() +
            STORAGE_MIN_HEADROOM_BYTES

        return StorageCheckResult(
            estimatedOutputBytes = estimatedOutputBytes,
            requiredFreeBytes = requiredFreeBytes,
            availableFreeBytes = availableFreeBytes,
            hasEnoughSpace = availableFreeBytes >= requiredFreeBytes
        )
    }

    /**
     * Picks the best supported codec for [tier] along a quality-preserving fallback chain.
     */
    fun resolveCodecForTier(
        capabilities: DeviceCapabilities,
        tier: ResolutionTier,
        requested: VideoCodecPreference
    ): VideoCodecPreference {
        if (capabilities.supports(tier, requested)) return requested
        val fallbackOrder = listOf(
            VideoCodecPreference.HEVC,
            VideoCodecPreference.AVC,
            VideoCodecPreference.VP9,
            VideoCodecPreference.AV1,
            VideoCodecPreference.DOLBY_VISION
        )
        return fallbackOrder.firstOrNull { capabilities.supports(tier, it) } ?: requested
    }

    fun resolveHighestSupportedTier(
        capabilities: DeviceCapabilities,
        preferred: ResolutionTier
    ): ResolutionTier {
        if (capabilities.supportsAnyCodec(preferred)) return preferred
        return listOf(ResolutionTier.P2160, ResolutionTier.P1440, ResolutionTier.P1080)
            .firstOrNull { it.ordinal <= preferred.ordinal && capabilities.supportsAnyCodec(it) }
            ?: ResolutionTier.P1080
    }

    fun estimateRemainingMs(progressPercent: Int, elapsedMs: Long): Long? {
        if (progressPercent < 3 || elapsedMs < 800L) return null
        if (progressPercent >= 100) return 0L
        val totalEstimated = (elapsedMs.toDouble() * 100.0) / progressPercent.toDouble()
        return (totalEstimated - elapsedMs).toLong().coerceAtLeast(0L)
    }

    fun clampPreviewStartMs(requestedStartMs: Long, durationMs: Long): Long {
        if (durationMs <= PREVIEW_DURATION_MS) return 0L
        return requestedStartMs.coerceIn(0L, durationMs - PREVIEW_DURATION_MS)
    }
}
