package com.example

import com.example.engine.ChunkPlanner
import com.example.model.DeviceCapabilities
import com.example.model.EncoderCapability
import com.example.model.ResolutionTier
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPlannerUnitTest {

    private fun sampleMetadata(
        width: Int = 1280,
        height: Int = 720,
        durationMs: Long = 60_000L,
        hasAudio: Boolean = true
    ) = VideoMetadata(
        uriString = "content://media/external/video/media/1",
        displayName = "clip.mp4",
        width = width,
        height = height,
        rotationDegrees = 0,
        durationMs = durationMs,
        frameRate = 30f,
        bitrateBps = 8_000_000L,
        fileSizeBytes = 60_000_000L,
        hasAudio = hasAudio,
        audioMimeType = if (hasAudio) "audio/mp4a-latm" else null
    )

    private fun sampleCapabilities(
        hevc4k: Boolean = false,
        hevc2k: Boolean = true,
        avc4k: Boolean = false,
        avc2k: Boolean = true
    ): DeviceCapabilities {
        val hevc = EncoderCapability(
            codec = VideoCodecPreference.HEVC,
            encoderName = "c2.android.hevc.encoder",
            isHardwareAccelerated = true,
            supports1080p = true,
            supports2k = hevc2k,
            supports4k = hevc4k,
            supports60fpsAtMax = false,
            maxWidth = if (hevc4k) 3840 else 2560,
            maxHeight = if (hevc4k) 2160 else 1440
        )
        val avc = EncoderCapability(
            codec = VideoCodecPreference.AVC,
            encoderName = "c2.android.avc.encoder",
            isHardwareAccelerated = true,
            supports1080p = true,
            supports2k = avc2k,
            supports4k = avc4k,
            supports60fpsAtMax = true,
            maxWidth = if (avc4k) 3840 else 2560,
            maxHeight = if (avc4k) 2160 else 1440
        )
        return DeviceCapabilities(
            hevcEncoder = hevc,
            avcEncoder = avc,
            preferredCodec = VideoCodecPreference.HEVC,
            maxSupportedTier = if (hevc4k || avc4k) ResolutionTier.P2160 else ResolutionTier.P1440,
            vulkanSupported = true,
            vulkanVersionLabel = "Vulkan 1.3",
            availableStorageBytes = 5_000_000_000L,
            totalStorageBytes = 64_000_000_000L,
            memoryClassMb = 256,
            isLowRamDevice = false
        )
    }

    @Test
    fun `landscape 16_9 upscales cleanly to exact 4K`() {
        val out = ChunkPlanner.computeOutputDimensions(1280, 720, ResolutionTier.P2160)
        assertEquals(3840, out.width)
        assertEquals(2160, out.height)
    }

    @Test
    fun `portrait 9_16 preserves orientation and even dimensions`() {
        val out = ChunkPlanner.computeOutputDimensions(720, 1280, ResolutionTier.P2160)
        assertEquals(2160, out.width)
        assertEquals(3840, out.height)
        assertEquals(0, out.width % 2)
        assertEquals(0, out.height % 2)
    }

    @Test
    fun `ultrawide aspect ratio rounds to even dimensions without distortion`() {
        val out = ChunkPlanner.computeOutputDimensions(1920, 800, ResolutionTier.P1440)
        assertEquals(2560, out.width)
        assertEquals(0, out.height % 2)
        val inputRatio = 1920.0 / 800.0
        val outputRatio = out.width.toDouble() / out.height.toDouble()
        assertTrue(kotlin.math.abs(inputRatio - outputRatio) < 0.02)
    }

    @Test
    fun `chunks split long video and merge tiny trailing remainder`() {
        val chunks = ChunkPlanner.buildChunks(durationMs = 61_500L, isLowRamDevice = false)
        assertEquals(3, chunks.size)
        assertEquals(0L, chunks.first().startMs)
        assertEquals(61_500L, chunks.last().endMs)
        for (i in 0 until chunks.size - 1) {
            assertEquals(chunks[i].endMs, chunks[i + 1].startMs)
        }
    }

    @Test
    fun `low RAM device uses smaller chunks`() {
        val normal = ChunkPlanner.buildChunks(durationMs = 60_000L, isLowRamDevice = false)
        val lowRam = ChunkPlanner.buildChunks(durationMs = 60_000L, isLowRamDevice = true)
        assertTrue(lowRam.size > normal.size)
    }

    @Test
    fun `codec fallback picks H264 when HEVC does not support 4K`() {
        val caps = sampleCapabilities(hevc4k = false, avc4k = true)
        val resolved = ChunkPlanner.resolveCodecForTier(
            capabilities = caps,
            tier = ResolutionTier.P2160,
            requested = VideoCodecPreference.HEVC
        )
        assertEquals(VideoCodecPreference.AVC, resolved)
    }

    @Test
    fun `resolution falls back to 2K when 4K is unsupported`() {
        val caps = sampleCapabilities(hevc4k = false, avc4k = false, hevc2k = true)
        val resolved = ChunkPlanner.resolveHighestSupportedTier(caps, ResolutionTier.P2160)
        assertEquals(ResolutionTier.P1440, resolved)
    }

    @Test
    fun `storage check rejects export when disk space below safety threshold`() {
        val metadata = sampleMetadata(durationMs = 180_000L)
        val result = ChunkPlanner.checkStorage(
            metadata = metadata,
            tier = ResolutionTier.P2160,
            targetFrameRate = TargetFrameRate.FPS_60,
            codec = VideoCodecPreference.AVC,
            availableFreeBytes = 100L * 1024L * 1024L
        )
        assertFalse(result.hasEnoughSpace)
        assertTrue(result.requiredFreeBytes > result.estimatedOutputBytes)
    }

    @Test
    fun `eta returns null early and sensible estimate mid-run`() {
        assertNull(ChunkPlanner.estimateRemainingMs(progressPercent = 1, elapsedMs = 2_000L))
        val eta = ChunkPlanner.estimateRemainingMs(progressPercent = 50, elapsedMs = 10_000L)
        assertEquals(10_000L, eta)
    }

    @Test
    fun `preview start clamps inside video bounds`() {
        assertEquals(0L, ChunkPlanner.clampPreviewStartMs(5_000L, 2_000L))
        assertEquals(7_000L, ChunkPlanner.clampPreviewStartMs(99_000L, 10_000L))
    }
}
