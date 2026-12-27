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
import com.example.model.DeviceCapabilities
import com.example.model.EnhancementConfig
import com.example.model.ProcessingChunk
import com.example.model.ProcessingStage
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
    val outputFps: Int,
    val codecUsed: VideoCodecPreference,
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

/**
 * Pluggable video enhancement engine contract.
 * Phase 1 implements [FastModeEngine] (Media3 Transformer + OpenGL ES shaders).
 * Phase 2 will add AiModeEngine (ncnn + Vulkan with Real-ESRGAN & RIFE).
 */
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
        val preferredCodec = ChunkPlanner.resolveCodecForTier(capabilities, targetTier, config.codecPreference)
        val dims = ChunkPlanner.computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, targetTier)
        val targetFps = ChunkPlanner.resolveEffectiveFps(metadata.frameRate, config.targetFrameRate)

        val usedCodec = exportChunkWithFallback(
            context = context,
            metadata = metadata,
            config = config,
            chunk = chunk,
            outputWidth = dims.width,
            outputHeight = dims.height,
            targetFps = targetFps,
            preferredCodec = preferredCodec,
            destination = outputFile,
            includeAudio = metadata.hasAudio,
            onChunkProgress = onProgress
        )

        return EnhancementResult(
            outputFile = outputFile,
            outputWidth = dims.width,
            outputHeight = dims.height,
            outputFps = targetFps,
            codecUsed = usedCodec,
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
        val initialCodec = ChunkPlanner.resolveCodecForTier(capabilities, targetTier, config.codecPreference)
        val dims = ChunkPlanner.computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, targetTier)
        val targetFps = ChunkPlanner.resolveEffectiveFps(metadata.frameRate, config.targetFrameRate)

        val chunks = ChunkPlanner.buildChunks(
            durationMs = metadata.durationMs,
            isLowRamDevice = capabilities.isLowRamDevice
        )
        var usedCodec = initialCodec

        onProgress(EngineProgress(0, 1, chunks.size, ProcessingStage.PREPARING, usedCodec))

        if (chunks.size == 1) {
            usedCodec = exportChunkWithFallback(
                context = context,
                metadata = metadata,
                config = config,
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
            return EnhancementResult(
                outputFile = outputFile,
                outputWidth = dims.width,
                outputHeight = dims.height,
                outputFps = targetFps,
                codecUsed = usedCodec,
                audioPreserved = metadata.hasAudio,
                chunksProcessed = 1
            )
        }

        // Multi-chunk processing: render each bounded chunk sequentially to cap memory pressure
        val chunkFiles = mutableListOf<File>()
        try {
            val totalMs = metadata.durationMs.coerceAtLeast(1L)
            var accumulatedMs = 0L

            chunks.forEachIndexed { idx, chunk ->
                if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled by user")
                val chunkFile = File(workDir, "chunk_${idx}.mp4")
                if (chunkFile.exists()) chunkFile.delete()

                usedCodec = exportChunkWithFallback(
                    context = context,
                    metadata = metadata,
                    config = config,
                    chunk = chunk,
                    outputWidth = dims.width,
                    outputHeight = dims.height,
                    targetFps = targetFps,
                    preferredCodec = usedCodec,
                    destination = chunkFile,
                    includeAudio = false // Audio stitched verbatim from original source to stay drift-free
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

                chunkFiles.add(chunkFile)
                accumulatedMs += chunk.durationMs
            }

            if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled by user")
            onProgress(EngineProgress(92, chunks.size, chunks.size, ProcessingStage.MERGING, usedCodec))

            // Stitch processed video chunks and mux original audio in sync
            mergeChunksWithOriginalAudio(
                context = context,
                originalMetadata = metadata,
                chunkFiles = chunkFiles,
                outputFile = outputFile
            )

            onProgress(EngineProgress(100, chunks.size, chunks.size, ProcessingStage.MERGING, usedCodec))
            return EnhancementResult(
                outputFile = outputFile,
                outputWidth = dims.width,
                outputHeight = dims.height,
                outputFps = targetFps,
                codecUsed = usedCodec,
                audioPreserved = metadata.hasAudio,
                chunksProcessed = chunks.size
            )
        } finally {
            chunkFiles.forEach { runCatching { it.delete() } }
        }
    }

    private suspend fun exportChunkWithFallback(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        chunk: ProcessingChunk,
        outputWidth: Int,
        outputHeight: Int,
        targetFps: Int,
        preferredCodec: VideoCodecPreference,
        destination: File,
        includeAudio: Boolean,
        onChunkProgress: (Int) -> Unit
    ): VideoCodecPreference {
        return try {
            exportSingleChunk(
                context, metadata, config, chunk, outputWidth, outputHeight,
                targetFps, preferredCodec, destination, includeAudio, onChunkProgress
            )
            preferredCodec
        } catch (firstError: Exception) {
            if (cancelled) throw firstError
            val fallbackCodec = if (preferredCodec == VideoCodecPreference.HEVC) {
                VideoCodecPreference.AVC
            } else {
                throw firstError
            }
            if (destination.exists()) destination.delete()
            exportSingleChunk(
                context, metadata, config, chunk, outputWidth, outputHeight,
                targetFps, fallbackCodec, destination, includeAudio, onChunkProgress
            )
            fallbackCodec
        }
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
        destination: File,
        includeAudio: Boolean,
        onProgress: (Int) -> Unit
    ) {
        if (destination.exists()) destination.delete()
        val videoEffects = buildList<Effect> {
            // Preserve aspect ratio and scale to target resolution
            add(Presentation.createForWidthAndHeight(outputWidth, outputHeight, Presentation.LAYOUT_SCALE_TO_FIT))
            // Apply bilateral noise reduction and anti-halo unsharp mask shader
            if (config.denoiseStrength > 0.01f || config.sharpenStrength > 0.01f) {
                add(FastEnhanceGlEffect(config.sharpenStrength, config.denoiseStrength))
            }
            // Frame-rate reduction when targeting lower FPS than input
            if (config.targetFrameRate.fps != null && config.targetFrameRate.fps < metadata.frameRate.toInt()) {
                add(FrameDropEffect.createDefaultFrameDropEffect(targetFps.toFloat()))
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
            .setFrameRate(targetFps)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val bitrateBps = ChunkPlanner.estimateVideoBitrateBps(
            com.example.model.OutputDimensions(outputWidth, outputHeight),
            targetFps,
            codec
        )
        val mimeType = if (codec == VideoCodecPreference.HEVC) {
            MimeTypes.VIDEO_H265
        } else {
            MimeTypes.VIDEO_H264
        }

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

                    val encoderFactory = DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(encoderSettings)
                        .setEnableFallback(true)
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
                    transformer.start(editedItem, destination.absolutePath)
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

    /**
     * Losslessly concatenates chunk MP4 video tracks and muxes the original audio track in sync.
     * Falls back cleanly to Media3 Composition stitching if extractor codecs vary across chunks.
     */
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
            if (outputFile.exists()) outputFile.delete()
            // Reliable Media3 multi-chunk concatenation fallback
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
                        // MP4 supports AAC directly; fallback to Composition stitch for exotic audio codecs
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
                    var minDeltaUs = 33_333L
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
}
