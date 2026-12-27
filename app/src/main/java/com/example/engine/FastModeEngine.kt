package com.example.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.example.logging.AppLogger
import com.example.model.DeviceCapabilities
import com.example.model.EnhancementConfig
import com.example.model.HdrModePreference
import com.example.model.OutputDimensions
import com.example.model.ProcessingChunk
import com.example.model.ProcessingStage
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class EnhancementResult(
    val outputFile: File,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputFps: Float,
    val outputBitrateBps: Long,
    val codecUsed: VideoCodecPreference,
    val hdrLabel: String,
    val audioPreserved: Boolean,
    val chunksProcessed: Int
)

data class EngineProgress(
    val overallPercent: Int,
    val currentChunk: Int,
    val totalChunks: Int,
    val stage: ProcessingStage,
    val activeCodec: VideoCodecPreference
)

interface EnhancementEngine {
    suspend fun renderPreview(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        capabilities: DeviceCapabilities,
        outputFile: File,
        onProgress: (Int) -> Unit
    ): EnhancementResult

    suspend fun processFullVideo(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        capabilities: DeviceCapabilities,
        workDir: File,
        outputFile: File,
        onProgress: (EngineProgress) -> Unit
    ): EnhancementResult

    fun cancelActive()
}

@OptIn(UnstableApi::class)
class FastModeEngine : EnhancementEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var activeTransformer: Transformer? = null
    @Volatile
    private var cancelled = false

    override fun cancelActive() {
        cancelled = true
        AppLogger.warn(TAG, "Cancellation requested")
        mainHandler.post {
            runCatching { activeTransformer?.cancel() }
            activeTransformer = null
        }
    }

    override suspend fun renderPreview(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        capabilities: DeviceCapabilities,
        outputFile: File,
        onProgress: (Int) -> Unit
    ): EnhancementResult {
        cancelled = false
        val startMs = ChunkPlanner.clampPreviewStartMs(config.previewStartMs, metadata.durationMs)
        val endMs = (startMs + ChunkPlanner.PREVIEW_DURATION_MS).coerceAtMost(metadata.durationMs)
        val chunk = ProcessingChunk(index = 0, startMs = startMs, endMs = endMs)

        val targetTier = ChunkPlanner.resolveHighestSupportedTier(capabilities, config.resolutionTier)
        val preferredCodec = resolveRequestedCodec(capabilities, targetTier, config)
        val dims = ChunkPlanner.computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, targetTier)
        val targetFps = ChunkPlanner.resolveEffectiveFps(metadata.frameRate, config.targetFrameRate)

        AppLogger.info(
            TAG,
            "Preview 3s [${startMs}..${endMs}ms] -> ${dims.label} @ ${targetFps}fps, " +
                "codec=${preferredCodec.shortLabel}, quality=${config.qualityPreset.label}, " +
                "hdr=${config.hdrMode.label}, sharpen=${(config.sharpenStrength * 100).toInt()}%, denoise=${(config.denoiseStrength * 100).toInt()}%"
        )

        val (usedCodec, usedHdrMode) = exportChunkWithFallback(
            context = context,
            metadata = metadata,
            config = config,
            capabilities = capabilities,
            chunk = chunk,
            outputWidth = dims.width,
            outputHeight = dims.height,
            targetFps = targetFps,
            preferredCodec = preferredCodec,
            destination = outputFile,
            includeAudio = metadata.hasAudio,
            onChunkProgress = onProgress
        )

        val actual = VideoMetadataReader.readActualOutputStats(
            file = outputFile,
            fallbackWidth = dims.width,
            fallbackHeight = dims.height,
            fallbackFps = targetFps.toFloat()
        )
        AppLogger.success(
            TAG,
            "Preview ready (actual): ${actual.width}×${actual.height}, " +
                "${String.format(java.util.Locale.US, "%.1f", actual.fps)} fps, " +
                "${actual.bitrateBps / 1000} kbps, hdr=${actual.hdrLabel}, codec=${usedCodec.shortLabel}"
        )

        return EnhancementResult(
            outputFile = outputFile,
            outputWidth = actual.width,
            outputHeight = actual.height,
            outputFps = actual.fps,
            outputBitrateBps = actual.bitrateBps,
            codecUsed = usedCodec,
            hdrLabel = actual.hdrLabel.ifBlank { usedHdrMode },
            audioPreserved = metadata.hasAudio,
            chunksProcessed = 1
        )
    }

    override suspend fun processFullVideo(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        capabilities: DeviceCapabilities,
        workDir: File,
        outputFile: File,
        onProgress: (EngineProgress) -> Unit
    ): EnhancementResult {
        cancelled = false
        if (!workDir.exists()) workDir.mkdirs()

        val targetTier = ChunkPlanner.resolveHighestSupportedTier(capabilities, config.resolutionTier)
        val initialCodec = resolveRequestedCodec(capabilities, targetTier, config)
        val dims = ChunkPlanner.computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, targetTier)
        val targetFps = ChunkPlanner.resolveEffectiveFps(metadata.frameRate, config.targetFrameRate)

        val chunks = ChunkPlanner.buildChunks(
            durationMs = metadata.durationMs,
            isLowRamDevice = capabilities.isLowRamDevice
        )
        var usedCodec = initialCodec
        var usedHdrLabel = config.hdrMode.label

        AppLogger.info(
            TAG,
            "Full export (${chunks.size} chunk(s)): ${metadata.displayWidth}×${metadata.displayHeight}@${metadata.frameRate.toInt()} -> " +
                "${dims.label}@${targetFps}fps, codec=${initialCodec.shortLabel}, quality=${config.qualityPreset.label}, " +
                "hdr=${config.hdrMode.label}, sharpen=${(config.sharpenStrength * 100).toInt()}%, denoise=${(config.denoiseStrength * 100).toInt()}%"
        )

        onProgress(EngineProgress(0, 1, chunks.size, ProcessingStage.PREPARING, usedCodec))

        if (chunks.size == 1) {
            val (codec, hdr) = exportChunkWithFallback(
                context = context,
                metadata = metadata,
                config = config,
                capabilities = capabilities,
                chunk = chunks.first(),
                outputWidth = dims.width,
                outputHeight = dims.height,
                targetFps = targetFps,
                preferredCodec = initialCodec,
                destination = outputFile,
                includeAudio = metadata.hasAudio
            ) { pct ->
                onProgress(
                    EngineProgress(
                        overallPercent = pct.coerceIn(0, 99),
                        currentChunk = 1,
                        totalChunks = 1,
                        stage = ProcessingStage.ENHANCING,
                        activeCodec = usedCodec
                    )
                )
            }
            usedCodec = codec
            usedHdrLabel = hdr
        } else {
            val chunkFiles = mutableListOf<File>()
            try {
                val totalMs = metadata.durationMs.coerceAtLeast(1L)
                var accumulatedMs = 0L

                chunks.forEachIndexed { idx, chunk ->
                    if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled by user")
                    val chunkFile = File(workDir, "chunk_${idx}.mp4")
                    if (chunkFile.exists()) chunkFile.delete()

                    AppLogger.info(TAG, "Chunk ${idx + 1}/${chunks.size}: [${chunk.startMs}..${chunk.endMs}ms]")
                    val (codec, hdr) = exportChunkWithFallback(
                        context = context,
                        metadata = metadata,
                        config = config,
                        capabilities = capabilities,
                        chunk = chunk,
                        outputWidth = dims.width,
                        outputHeight = dims.height,
                        targetFps = targetFps,
                        preferredCodec = usedCodec,
                        destination = chunkFile,
                        includeAudio = false
                    ) { chunkPct ->
                        val chunkDoneMs = chunk.durationMs * (chunkPct / 100.0)
                        val overall = (((accumulatedMs + chunkDoneMs) / totalMs.toDouble()) * 90.0)
                            .toInt()
                            .coerceIn(0, 90)
                        onProgress(
                            EngineProgress(
                                overallPercent = overall,
                                currentChunk = idx + 1,
                                totalChunks = chunks.size,
                                stage = ProcessingStage.ENHANCING,
                                activeCodec = usedCodec
                            )
                        )
                    }
                    usedCodec = codec
                    usedHdrLabel = hdr
                    chunkFiles.add(chunkFile)
                    accumulatedMs += chunk.durationMs
                }

                if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled by user")
                onProgress(EngineProgress(92, chunks.size, chunks.size, ProcessingStage.MERGING, usedCodec))
                mergeChunksWithOriginalAudio(context, metadata, chunkFiles, outputFile)
                onProgress(EngineProgress(100, chunks.size, chunks.size, ProcessingStage.MERGING, usedCodec))
            } finally {
                chunkFiles.forEach { runCatching { it.delete() } }
            }
        }

        val actual = VideoMetadataReader.readActualOutputStats(
            file = outputFile,
            fallbackWidth = dims.width,
            fallbackHeight = dims.height,
            fallbackFps = targetFps.toFloat()
        )
        AppLogger.success(
            TAG,
            "Export verified: ${actual.width}×${actual.height}, " +
                "${String.format(java.util.Locale.US, "%.1f", actual.fps)} fps, " +
                "${actual.bitrateBps / 1000} kbps, hdr=${actual.hdrLabel}, size=${outputFile.length() / 1024} KB"
        )

        return EnhancementResult(
            outputFile = outputFile,
            outputWidth = actual.width,
            outputHeight = actual.height,
            outputFps = actual.fps,
            outputBitrateBps = actual.bitrateBps,
            codecUsed = usedCodec,
            hdrLabel = actual.hdrLabel.ifBlank { usedHdrLabel },
            audioPreserved = metadata.hasAudio,
            chunksProcessed = chunks.size
        )
    }

    private fun resolveRequestedCodec(
        capabilities: DeviceCapabilities,
        tier: com.example.model.ResolutionTier,
        config: EnhancementConfig
    ): VideoCodecPreference {
        // Dolby Vision HDR mode prefers DV encoder when available, else HEVC 10-bit HDR10
        if (config.hdrMode == HdrModePreference.DOLBY_VISION || config.codecPreference == VideoCodecPreference.DOLBY_VISION) {
            if (capabilities.supports(tier, VideoCodecPreference.DOLBY_VISION)) {
                return VideoCodecPreference.DOLBY_VISION
            }
            AppLogger.warn(TAG, "No Dolby Vision encoder for ${tier.label} — falling back to H.265 (HEVC)")
            return ChunkPlanner.resolveCodecForTier(capabilities, tier, VideoCodecPreference.HEVC)
        }
        val resolved = ChunkPlanner.resolveCodecForTier(capabilities, tier, config.codecPreference)
        if (resolved != config.codecPreference) {
            AppLogger.warn(TAG, "${config.codecPreference.shortLabel} unavailable at ${tier.label} — switched to ${resolved.shortLabel}")
        }
        return resolved
    }

    private suspend fun exportChunkWithFallback(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        capabilities: DeviceCapabilities,
        chunk: ProcessingChunk,
        outputWidth: Int,
        outputHeight: Int,
        targetFps: Int,
        preferredCodec: VideoCodecPreference,
        destination: File,
        includeAudio: Boolean,
        onChunkProgress: (Int) -> Unit
    ): Pair<VideoCodecPreference, String> {
        val hdrPlan = resolveHdrMode(config.hdrMode, metadata, capabilities)
        val attempts = linkedSetOf(
            Pair(preferredCodec, hdrPlan),
            Pair(preferredCodec, Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL),
            Pair(VideoCodecPreference.HEVC, Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL),
            Pair(VideoCodecPreference.AVC, Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        ).toList()

        var lastError: Exception? = null
        for ((index, attempt) in attempts.withIndex()) {
            if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled")
            val (codec, hdrMode) = attempt
            if (index > 0) {
                AppLogger.warn(
                    TAG,
                    "Retrying with fallback: codec=${codec.shortLabel}, hdrMode=${hdrModeName(hdrMode)}"
                )
            }
            try {
                exportSingleChunk(
                    context = context,
                    metadata = metadata,
                    config = config,
                    chunk = chunk,
                    outputWidth = outputWidth,
                    outputHeight = outputHeight,
                    targetFps = targetFps,
                    codec = codec,
                    hdrMode = hdrMode,
                    destination = destination,
                    includeAudio = includeAudio,
                    onProgress = onChunkProgress
                )
                return Pair(codec, hdrModeName(hdrMode))
            } catch (e: Exception) {
                if (cancelled) throw e
                lastError = e
                AppLogger.error(TAG, "Attempt failed (${codec.shortLabel}/${hdrModeName(hdrMode)})", e)
                if (destination.exists()) destination.delete()
            }
        }
        throw lastError ?: IllegalStateException("All hardware encoding attempts failed.")
    }

    private fun resolveHdrMode(
        preference: HdrModePreference,
        metadata: VideoMetadata,
        capabilities: DeviceCapabilities
    ): Int {
        return when (preference) {
            HdrModePreference.SDR -> Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            HdrModePreference.AUTO -> {
                if (metadata.isHdr && capabilities.hdrEditingSupported) {
                    Composition.HDR_MODE_KEEP_HDR
                } else {
                    Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                }
            }
            HdrModePreference.HDR10, HdrModePreference.HLG, HdrModePreference.DOLBY_VISION -> {
                if (capabilities.hdrEditingSupported) {
                    Composition.HDR_MODE_KEEP_HDR
                } else {
                    AppLogger.warn(TAG, "HDR editing unsupported on this device — tone-mapping to SDR")
                    Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                }
            }
        }
    }

    private fun hdrModeName(hdrMode: Int): String = when (hdrMode) {
        Composition.HDR_MODE_KEEP_HDR -> "HDR"
        else -> "SDR"
    }

    private fun mimeForCodec(codec: VideoCodecPreference): String = when (codec) {
        VideoCodecPreference.HEVC -> MimeTypes.VIDEO_H265
        VideoCodecPreference.AVC -> MimeTypes.VIDEO_H264
        VideoCodecPreference.DOLBY_VISION -> MimeTypes.VIDEO_DOLBY_VISION
        VideoCodecPreference.AV1 -> MimeTypes.VIDEO_AV1
        VideoCodecPreference.VP9 -> MimeTypes.VIDEO_VP9
    }

    private suspend fun exportSingleChunk(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        chunk: ProcessingChunk,
        outputWidth: Int,
        outputHeight: Int,
        targetFps: Int,
        codec: VideoCodecPreference,
        hdrMode: Int,
        destination: File,
        includeAudio: Boolean,
        onProgress: (Int) -> Unit
    ) {
        if (destination.exists()) destination.delete()

        val videoEffects = buildList<Effect> {
            // 1. Scale to exact target aspect-preserved dimensions
            add(Presentation.createForWidthAndHeight(outputWidth, outputHeight, Presentation.LAYOUT_SCALE_TO_FIT))

            // 2. Apply resolution-adaptive denoise & multi-scale CAS sharpening
            if (config.denoiseStrength > 0.005f || config.sharpenStrength > 0.005f) {
                add(FastEnhanceGlEffect(config.sharpenStrength, config.denoiseStrength))
            }

            // 3. Apply REAL frame-rate conversion!
            when {
                config.targetFrameRate == TargetFrameRate.ORIGINAL -> Unit
                targetFps > metadata.frameRate.toInt() + 1 -> {
                    AppLogger.info(TAG, "Applying temporal frame interpolation: ${metadata.frameRate.toInt()} -> $targetFps fps")
                    add(FrameRateInterpolatorEffect(targetFps))
                }
                targetFps < metadata.frameRate.toInt() - 1 -> {
                    AppLogger.info(TAG, "Applying frame rate downsample: ${metadata.frameRate.toInt()} -> $targetFps fps")
                    add(FrameDropEffect.createDefaultFrameDropEffect(targetFps.toFloat()))
                }
            }
        }

        val clippingConfig = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(chunk.startMs)
            .setEndPositionMs(chunk.endMs)
            .build()

        val mediaItem = MediaItem.Builder()
            .setUri(metadata.uri)
            .setClippingConfiguration(clippingConfig)
            .build()

        val editedItem = EditedMediaItem.Builder(mediaItem)
            .setRemoveAudio(!includeAudio)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val sequence = EditedMediaItemSequence.Builder(listOf(editedItem)).build()
        val composition = Composition.Builder(listOf(sequence))
            .setHdrMode(hdrMode)
            .build()

        val bitrateBps = ChunkPlanner.estimateVideoBitrateBps(
            dimensions = OutputDimensions(outputWidth, outputHeight),
            fps = targetFps,
            codec = codec,
            qualityPreset = config.qualityPreset
        )
        val mimeType = mimeForCodec(codec)
        AppLogger.info(TAG, "Encoding with $mimeType @ ${bitrateBps / 1000} kbps, hdrMode=${hdrModeName(hdrMode)}, fallback=false")

        suspendCancellableCoroutine<Unit> { cont ->
            val progressHolder = ProgressHolder()
            val pollRunnable = object : Runnable {
                override fun run() {
                    val t = activeTransformer ?: return
                    if (!cont.isActive) return
                    val state = t.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress.coerceIn(0, 100))
                    }
                    if (state != Transformer.PROGRESS_STATE_NOT_STARTED && cont.isActive) {
                        mainHandler.postDelayed(this, 250L)
                    }
                }
            }

            mainHandler.post {
                if (cancelled || !cont.isActive) {
                    if (cont.isActive) cont.cancel()
                    return@post
                }

                try {
                    val encoderSettings = VideoEncoderSettings.Builder()
                        .setBitrate(bitrateBps)
                        .build()

                    // setEnableFallback(false) ensures Media3 never silently drops resolution or quality!
                    val encoderFactory = DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(encoderSettings)
                        .setEnableFallback(false)
                        .build()

                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            mainHandler.removeCallbacks(pollRunnable)
                            activeTransformer = null
                            onProgress(100)
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            mainHandler.removeCallbacks(pollRunnable)
                            activeTransformer = null
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    }

                    val transformer = Transformer.Builder(context)
                        .setVideoMimeType(mimeType)
                        .setEncoderFactory(encoderFactory)
                        .addListener(listener)
                        .build()

                    activeTransformer = transformer
                    transformer.start(composition, destination.absolutePath)
                    mainHandler.postDelayed(pollRunnable, 200L)
                } catch (e: Exception) {
                    mainHandler.removeCallbacks(pollRunnable)
                    activeTransformer = null
                    resumeIfActiveWithError(cont, e)
                }
            }

            cont.invokeOnCancellation {
                cancelled = true
                mainHandler.post {
                    mainHandler.removeCallbacks(pollRunnable)
                    runCatching { activeTransformer?.cancel() }
                    activeTransformer = null
                }
            }
        }
    }

    private fun resumeIfActiveWithError(cont: CancellableContinuation<Unit>, error: Throwable) {
        if (cont.isActive) cont.resumeWithException(error)
    }

    private suspend fun mergeChunksWithOriginalAudio(
        context: Context,
        originalMetadata: VideoMetadata,
        chunkFiles: List<File>,
        outputFile: File
    ) = withContext(Dispatchers.IO) {
        if (outputFile.exists()) outputFile.delete()
        val muxerSuccess = runCatching {
            muxChunksAndAudio(context, originalMetadata, chunkFiles, outputFile)
        }.getOrDefault(false)

        if (!muxerSuccess) {
            AppLogger.warn(TAG, "Fast mux unavailable for audio codec — using Media3 Composition stitch")
            if (outputFile.exists()) outputFile.delete()
            val videoItems = chunkFiles.map { file ->
                EditedMediaItem.Builder(MediaItem.fromUri(file.toURI().toString()))
                    .setRemoveAudio(true)
                    .build()
            }
            val sequences = mutableListOf(EditedMediaItemSequence.Builder(videoItems).build())
            if (originalMetadata.hasAudio) {
                val audioItem = EditedMediaItem.Builder(MediaItem.fromUri(originalMetadata.uri))
                    .setRemoveVideo(true)
                    .build()
                sequences.add(EditedMediaItemSequence.Builder(listOf(audioItem)).build())
            }
            val composition = Composition.Builder(sequences).build()
            stitchWithTransformer(context, composition, outputFile)
        }
    }

    private fun muxChunksAndAudio(
        context: Context,
        originalMetadata: VideoMetadata,
        chunkFiles: List<File>,
        outputFile: File
    ): Boolean {
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1

        try {
            val firstExtractor = MediaExtractor()
            var videoFormat: MediaFormat? = null
            try {
                firstExtractor.setDataSource(chunkFiles.first().absolutePath)
                for (i in 0 until firstExtractor.trackCount) {
                    val fmt = firstExtractor.getTrackFormat(i)
                    if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        videoFormat = fmt
                        break
                    }
                }
            } finally {
                firstExtractor.release()
            }
            if (videoFormat == null) return false
            videoTrackIndex = muxer.addTrack(videoFormat)

            var audioExtractor: MediaExtractor? = null
            var audioSrcTrack = -1
            if (originalMetadata.hasAudio) {
                audioExtractor = MediaExtractor()
                audioExtractor.setDataSource(context, originalMetadata.uri, null)
                for (i in 0 until audioExtractor.trackCount) {
                    val fmt = audioExtractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true)) {
                            audioTrackIndex = muxer.addTrack(fmt)
                            audioSrcTrack = i
                        } else {
                            audioExtractor.release()
                            return false
                        }
                        break
                    }
                }
            }

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var videoOffsetUs = 0L

            for (chunkFile in chunkFiles) {
                if (cancelled) return false
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(chunkFile.absolutePath)
                    var srcTrack = -1
                    for (i in 0 until extractor.trackCount) {
                        if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                            srcTrack = i
                            break
                        }
                    }
                    if (srcTrack < 0) continue
                    extractor.selectTrack(srcTrack)

                    var lastPtsUs = 0L
                    var minDeltaUs = 16_666L
                    var prevPtsUs = -1L

                    while (!cancelled) {
                        buffer.clear()
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                        if (prevPtsUs >= 0 && rawPts > prevPtsUs) {
                            minDeltaUs = minOf(minDeltaUs, rawPts - prevPtsUs).coerceAtLeast(4_000L)
                        }
                        prevPtsUs = rawPts
                        lastPtsUs = maxOf(lastPtsUs, rawPts)

                        info.offset = 0
                        info.size = sampleSize
                        info.presentationTimeUs = videoOffsetUs + rawPts
                        info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        muxer.writeSampleData(videoTrackIndex, buffer, info)
                        extractor.advance()
                    }
                    videoOffsetUs += lastPtsUs + minDeltaUs
                } finally {
                    extractor.release()
                }
            }

            if (audioExtractor != null && audioSrcTrack >= 0 && audioTrackIndex >= 0) {
                try {
                    audioExtractor.selectTrack(audioSrcTrack)
                    while (!cancelled) {
                        buffer.clear()
                        val sampleSize = audioExtractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        info.offset = 0
                        info.size = sampleSize
                        info.presentationTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                        info.flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        muxer.writeSampleData(audioTrackIndex, buffer, info)
                        audioExtractor.advance()
                    }
                } finally {
                    audioExtractor.release()
                }
            } else {
                audioExtractor?.release()
            }

            return !cancelled
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private suspend fun stitchWithTransformer(
        context: Context,
        composition: Composition,
        outputFile: File
    ) = suspendCancellableCoroutine<Unit> { cont ->
        mainHandler.post {
            try {
                val transformer = Transformer.Builder(context)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            activeTransformer = null
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            activeTransformer = null
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    })
                    .build()
                activeTransformer = transformer
                transformer.start(composition, outputFile.absolutePath)
            } catch (e: Exception) {
                activeTransformer = null
                resumeIfActiveWithError(cont, e)
            }
        }
        cont.invokeOnCancellation {
            mainHandler.post {
                runCatching { activeTransformer?.cancel() }
                activeTransformer = null
            }
        }
    }

    companion object {
        private const val TAG = "FastEngine"
    }
}
