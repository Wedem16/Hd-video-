package com.example.engine

import com.example.model.DeviceCapabilities
import com.example.model.OutputDimensions
import com.example.model.ProcessingChunk
import com.example.model.ResolutionTier
import com.example.model.StorageCheckResult
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import kotlin.math.roundToInt

/**
 * Pure, testable math helpers for aspect-ratio-safe upscaling, chunking,
 * codec fallback selection, bitrate estimation, storage safety, and ETA calculation.
 */
object ChunkPlanner {

    const val PREVIEW_DURATION_MS = 3_000L
    const val DEFAULT_CHUNK_DURATION_MS = 20_000L
    const val LOW_RAM_CHUNK_DURATION_MS = 10_000L
    const val STORAGE_SAFETY_MULTIPLIER = 1.5
    const val STORAGE_MIN_HEADROOM_BYTES = 200L * 1024L * 1024L // 200 MB

    /**
     * Calculates output dimensions matching [tier] while preserving exact aspect ratio.
     * Results are rounded to even integers (multiple of 2) for hardware H.265/H.264 encoders.
     * Never upscales beyond the tier's bounding box; preserves orientation (portrait/landscape).
     */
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

    /**
     * Splits [durationMs] into sequential chunks so memory and temp encoder buffers stay bounded.
     * Short videos (<= chunkDurationMs) are processed as a single chunk.
     */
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
            // Merge a tiny trailing remainder (< 2.5s) into the previous chunk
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
     * Estimates a visually crisp hardware video bitrate (in bps) based on output pixels, fps, and codec.
     */
    fun estimateVideoBitrateBps(
        dimensions: OutputDimensions,
        fps: Int,
        codec: VideoCodecPreference
    ): Int {
        val baseBpsPerPixelPerFrame = when (codec) {
            VideoCodecPreference.HEVC -> 0.068
            VideoCodecPreference.AVC -> 0.105
        }
        val clampedFps = fps.coerceIn(15, 60)
        val raw = dimensions.pixelCount * clampedFps * baseBpsPerPixelPerFrame
        val minBps = when (codec) {
            VideoCodecPreference.HEVC -> 4_000_000
            VideoCodecPreference.AVC -> 6_000_000
        }
        val maxBps = when (codec) {
            VideoCodecPreference.HEVC -> 45_000_000
            VideoCodecPreference.AVC -> 65_000_000
        }
        return raw.roundToInt().coerceIn(minBps, maxBps)
    }

    fun resolveEffectiveFps(sourceFps: Float, target: TargetFrameRate): Int {
        return target.fps ?: sourceFps.roundToInt().coerceIn(15, 60)
    }

    /**
     * Evaluates whether the device has enough free storage for temp chunks + final MP4 output.
     */
    fun checkStorage(
        metadata: VideoMetadata,
        tier: ResolutionTier,
        targetFrameRate: TargetFrameRate,
        codec: VideoCodecPreference,
        availableFreeBytes: Long
    ): StorageCheckResult {
        val dims = computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, tier)
        val fps = resolveEffectiveFps(metadata.frameRate, targetFrameRate)
        val videoBps = estimateVideoBitrateBps(dims, fps, codec).toLong()
        val audioBps = if (metadata.hasAudio) 192_000L else 0L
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
     * Picks the best supported codec for [tier]: respects [requested] if supported,
     * otherwise falls back to the alternate hardware codec (H.265 <-> H.264).
     */
    fun resolveCodecForTier(
        capabilities: DeviceCapabilities,
        tier: ResolutionTier,
        requested: VideoCodecPreference
    ): VideoCodecPreference {
        if (capabilities.supports(tier, requested)) return requested
        val fallback = if (requested == VideoCodecPreference.HEVC) {
            VideoCodecPreference.AVC
        } else {
            VideoCodecPreference.HEVC
        }
        return if (capabilities.supports(tier, fallback)) fallback else requested
    }

    /**
     * Returns the highest resolution tier the device can actually encode.
     */
    fun resolveHighestSupportedTier(
        capabilities: DeviceCapabilities,
        preferred: ResolutionTier
    ): ResolutionTier {
        if (capabilities.supportsAnyCodec(preferred)) return preferred
        return listOf(ResolutionTier.P2160, ResolutionTier.P1440, ResolutionTier.P1080)
            .firstOrNull { it.ordinal <= preferred.ordinal && capabilities.supportsAnyCodec(it) }
            ?: ResolutionTier.P1080
    }

    /**
     * Estimates remaining time in milliseconds from progress percentage and elapsed time.
     * Returns null before progress reaches 3% so the UI avoids noisy early spikes.
     */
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
