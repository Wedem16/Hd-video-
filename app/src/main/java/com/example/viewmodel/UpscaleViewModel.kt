package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.PreferencesRepository
import com.example.engine.ChunkPlanner
import com.example.engine.DeviceCapabilityInspector
import com.example.engine.FastModeEngine
import com.example.engine.VideoMetadataReader
import com.example.model.AiModelSlotType
import com.example.model.DeviceCapabilities
import com.example.model.EnhancementConfig
import com.example.model.OutputDimensions
import com.example.model.ProcessingJobState
import com.example.model.ProcessingMode
import com.example.model.ResolutionTier
import com.example.model.SavedModelSlot
import com.example.model.StorageCheckResult
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import com.example.service.ProcessingJobBus
import com.example.service.VideoProcessingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class StudioUiState(
    val capabilities: DeviceCapabilities? = null,
    val selectedVideo: VideoMetadata? = null,
    val thumbnailBitmap: Bitmap? = null,
    val isLoadingVideo: Boolean = false,
    val loadError: String? = null,
    val config: EnhancementConfig = EnhancementConfig(),
    val targetDimensions: OutputDimensions? = null,
    val storageCheck: StorageCheckResult? = null,
    val activeChunkCount: Int = 1,
    val statusBanner: String? = null,
    val cacheSizeBytes: Long = 0L,
    val showDiagnosticsSheet: Boolean = false,
    val showLicensesDialog: Boolean = false
)

class UpscaleViewModel(application: Application) : AndroidViewModel(application) {

    private val prefsRepo = PreferencesRepository(application.applicationContext)
    private val previewEngine = FastModeEngine()
    private var previewJob: Job? = null

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    val jobState: StateFlow<ProcessingJobState> = ProcessingJobBus.jobState
        .stateIn(viewModelScope, SharingStarted.Eagerly, ProcessingJobState.Idle)

    val modelSlots: StateFlow<List<SavedModelSlot>> = prefsRepo.modelSlotsFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            AiModelSlotType.entries.map { SavedModelSlot(it, null, null) }
        )

    init {
        refreshCapabilities()
        restorePreferences()
        refreshCacheSize()
    }

    private fun restorePreferences() {
        viewModelScope.launch {
            val savedSharpen = prefsRepo.sharpenFlow.first()
            val savedDenoise = prefsRepo.denoiseFlow.first()
            val savedCodec = prefsRepo.codecFlow.first()
            _uiState.update { state ->
                val resolvedCodec = savedCodec ?: state.capabilities?.preferredCodec ?: VideoCodecPreference.HEVC
                state.copy(
                    config = state.config.copy(
                        sharpenStrength = savedSharpen,
                        denoiseStrength = savedDenoise,
                        codecPreference = resolvedCodec
                    )
                )
            }
            recomputeDerived()
        }
    }

    fun refreshCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            val caps = DeviceCapabilityInspector.inspect(getApplication())
            _uiState.update { state ->
                val resolvedTier = ChunkPlanner.resolveHighestSupportedTier(caps, state.config.resolutionTier)
                val resolvedCodec = ChunkPlanner.resolveCodecForTier(caps, resolvedTier, state.config.codecPreference)
                state.copy(
                    capabilities = caps,
                    config = state.config.copy(
                        resolutionTier = resolvedTier,
                        codecPreference = resolvedCodec
                    )
                )
            }
            recomputeDerived()
        }
    }

    fun onVideoSelected(uri: Uri) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingVideo = true,
                    loadError = null,
                    statusBanner = null,
                    thumbnailBitmap = null
                )
            }
            ProcessingJobBus.resetToIdle()
            val result = VideoMetadataReader.read(getApplication(), uri)
            result.onSuccess { metadata ->
                val caps = _uiState.value.capabilities
                    ?: DeviceCapabilityInspector.inspect(getApplication())
                val bestDefaultTier = when {
                    metadata.displayWidth >= 1920 || metadata.displayHeight >= 1920 ->
                        ChunkPlanner.resolveHighestSupportedTier(caps, ResolutionTier.P2160)
                    else ->
                        ChunkPlanner.resolveHighestSupportedTier(caps, ResolutionTier.P1440)
                }
                val codec = ChunkPlanner.resolveCodecForTier(caps, bestDefaultTier, _uiState.value.config.codecPreference)

                _uiState.update { state ->
                    state.copy(
                        capabilities = caps,
                        selectedVideo = metadata,
                        isLoadingVideo = false,
                        loadError = null,
                        config = state.config.copy(
                            resolutionTier = bestDefaultTier,
                            codecPreference = codec,
                            previewStartMs = 0L
                        )
                    )
                }
                recomputeDerived()
                loadThumbnailAsync(uri)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingVideo = false,
                        loadError = err.localizedMessage ?: "Unable to read this video file."
                    )
                }
            }
        }
    }

    private fun loadThumbnailAsync(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val bitmap = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(getApplication(), uri)
                    retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull()
            if (bitmap != null) {
                _uiState.update { it.copy(thumbnailBitmap = bitmap) }
            }
        }
    }

    fun selectMode(mode: ProcessingMode) {
        val caps = _uiState.value.capabilities
        if (mode == ProcessingMode.AI) {
            val message = if (caps?.vulkanSupported == false) {
                "Vulkan is not supported on this phone — falling back to Fast Mode."
            } else {
                "AI Mode (Real-ESRGAN + RIFE via ncnn/Vulkan) arrives in Phase 2. Using Fast Mode for now; you can pre-import model files in Diagnostics."
            }
            _uiState.update {
                it.copy(
                    config = it.config.copy(mode = ProcessingMode.FAST),
                    statusBanner = message
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    config = it.config.copy(mode = ProcessingMode.FAST),
                    statusBanner = null
                )
            }
        }
    }

    fun selectResolution(tier: ResolutionTier) {
        val caps = _uiState.value.capabilities
        if (caps != null && !caps.supportsAnyCodec(tier)) {
            val max = caps.maxSupportedTier
            _uiState.update {
                it.copy(
                    statusBanner = "This device's hardware encoder tops out at ${max.label}. Offering ${max.label} instead."
                )
            }
            return
        }
        val resolvedCodec = if (caps != null) {
            ChunkPlanner.resolveCodecForTier(caps, tier, _uiState.value.config.codecPreference)
        } else {
            _uiState.value.config.codecPreference
        }
        val fallbackNote = if (resolvedCodec != _uiState.value.config.codecPreference) {
            "${_uiState.value.config.codecPreference.shortLabel} doesn't support ${tier.label} here — switched to ${resolvedCodec.shortLabel}."
        } else {
            null
        }
        _uiState.update {
            it.copy(
                config = it.config.copy(resolutionTier = tier, codecPreference = resolvedCodec),
                statusBanner = fallbackNote
            )
        }
        recomputeDerived()
    }

    fun selectFrameRate(target: TargetFrameRate) {
        _uiState.update {
            it.copy(config = it.config.copy(targetFrameRate = target), statusBanner = null)
        }
        recomputeDerived()
    }

    fun selectCodec(codec: VideoCodecPreference) {
        val caps = _uiState.value.capabilities
        val tier = _uiState.value.config.resolutionTier
        if (caps != null && !caps.supports(tier, codec)) {
            _uiState.update {
                it.copy(
                    statusBanner = "${codec.shortLabel} hardware encoding is unavailable for ${tier.label} on this device."
                )
            }
            return
        }
        _uiState.update {
            it.copy(config = it.config.copy(codecPreference = codec), statusBanner = null)
        }
        viewModelScope.launch { prefsRepo.saveCodec(codec) }
        recomputeDerived()
    }

    fun updateSharpen(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _uiState.update { it.copy(config = it.config.copy(sharpenStrength = clamped)) }
        viewModelScope.launch { prefsRepo.saveSharpen(clamped) }
    }

    fun updateDenoise(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _uiState.update { it.copy(config = it.config.copy(denoiseStrength = clamped)) }
        viewModelScope.launch { prefsRepo.saveDenoise(clamped) }
    }

    fun updatePreviewStartMs(startMs: Long) {
        val video = _uiState.value.selectedVideo ?: return
        val clamped = ChunkPlanner.clampPreviewStartMs(startMs, video.durationMs)
        _uiState.update { it.copy(config = it.config.copy(previewStartMs = clamped)) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    fun openDiagnostics(show: Boolean) {
        if (show) refreshCacheSize()
        _uiState.update { it.copy(showDiagnosticsSheet = show) }
    }

    fun openLicenses(show: Boolean) {
        _uiState.update { it.copy(showLicensesDialog = show) }
    }

    fun saveAiModelSlot(type: AiModelSlotType, uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = withContext(Dispatchers.IO) {
                var name = uri.lastPathSegment ?: type.label
                runCatching {
                    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0 && !cursor.isNull(idx)) name = cursor.getString(idx)
                            }
                        }
                }
                name
            }
            prefsRepo.saveModelSlot(type, displayName, uri.toString())
        }
    }

    fun clearAiModelSlot(type: AiModelSlotType) {
        viewModelScope.launch { prefsRepo.clearModelSlot(type) }
    }

    fun generateThreeSecondPreview() {
        val video = _uiState.value.selectedVideo ?: return
        val caps = _uiState.value.capabilities ?: return
        val config = _uiState.value.config

        previewJob?.cancel()
        ProcessingJobBus.publish(ProcessingJobState.GeneratingPreview(0))

        previewJob = viewModelScope.launch {
            try {
                val previewDir = File(getApplication<Application>().cacheDir, "previews").apply { mkdirs() }
                val previewFile = File(previewDir, "sample_3s_${System.currentTimeMillis()}.mp4")
                // Keep only the latest preview file
                previewDir.listFiles()?.forEach { runCatching { it.delete() } }

                val result = previewEngine.renderPreview(
                    context = getApplication(),
                    metadata = video,
                    config = config,
                    capabilities = caps,
                    outputFile = previewFile
                ) { pct ->
                    ProcessingJobBus.publish(ProcessingJobState.GeneratingPreview(pct))
                }

                val startMs = ChunkPlanner.clampPreviewStartMs(config.previewStartMs, video.durationMs)
                val durationMs = minOf(ChunkPlanner.PREVIEW_DURATION_MS, video.durationMs - startMs)
                ProcessingJobBus.publish(
                    ProcessingJobState.ReadyForPreview(
                        originalUriString = video.uriString,
                        enhancedPreviewPath = result.outputFile.absolutePath,
                        previewStartMs = startMs,
                        previewDurationMs = durationMs,
                        outputWidth = result.outputWidth,
                        outputHeight = result.outputHeight,
                        outputFps = result.outputFps,
                        codecUsed = result.codecUsed
                    )
                )
                refreshCacheSize()
            } catch (_: CancellationException) {
                ProcessingJobBus.resetToIdle()
            } catch (e: Exception) {
                ProcessingJobBus.publish(
                    ProcessingJobState.Error(
                        title = "Preview failed",
                        message = e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Could not render the 3-second preview. Try H.264 or 1080p.",
                        recoverable = true
                    )
                )
            }
        }
    }

    fun closePreview() {
        previewJob?.cancel()
        previewEngine.cancelActive()
        ProcessingJobBus.resetToIdle()
    }

    fun startFullUpscale() {
        val state = _uiState.value
        val video = state.selectedVideo ?: return
        val caps = state.capabilities ?: DeviceCapabilityInspector.inspect(getApplication())

        // Re-check free storage right before launching
        val (freeBytes, _) = DeviceCapabilityInspector.readStorageBytes(getApplication())
        val check = ChunkPlanner.checkStorage(
            metadata = video,
            tier = state.config.resolutionTier,
            targetFrameRate = state.config.targetFrameRate,
            codec = state.config.codecPreference,
            availableFreeBytes = freeBytes
        )
        _uiState.update { it.copy(storageCheck = check) }

        if (!check.hasEnoughSpace) {
            _uiState.update {
                it.copy(
                    statusBanner = "Not enough free storage. Free up space or pick a lower resolution / H.265."
                )
            }
            return
        }

        val safeTier = ChunkPlanner.resolveHighestSupportedTier(caps, state.config.resolutionTier)
        val safeCodec = ChunkPlanner.resolveCodecForTier(caps, safeTier, state.config.codecPreference)
        val effectiveConfig = state.config.copy(resolutionTier = safeTier, codecPreference = safeCodec)

        VideoProcessingService.start(getApplication(), video, effectiveConfig)
    }

    fun cancelActiveJob() {
        when (jobState.value) {
            is ProcessingJobState.GeneratingPreview -> {
                previewJob?.cancel()
                previewEngine.cancelActive()
                ProcessingJobBus.resetToIdle()
            }
            else -> {
                VideoProcessingService.cancel(getApplication())
            }
        }
    }

    fun acknowledgeTerminalState() {
        ProcessingJobBus.resetToIdle()
        refreshCacheSize()
        refreshCapabilities()
    }

    fun clearVideoSelection() {
        _uiState.update {
            it.copy(
                selectedVideo = null,
                thumbnailBitmap = null,
                targetDimensions = null,
                storageCheck = null,
                statusBanner = null,
                loadError = null
            )
        }
        ProcessingJobBus.resetToIdle()
    }

    fun clearCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val cache = getApplication<Application>().cacheDir
            cache.listFiles()?.forEach { file ->
                if (file.name == "previews" || file.name.startsWith("luma_work_")) {
                    runCatching { file.deleteRecursively() }
                }
            }
            refreshCacheSize()
        }
    }

    fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            val cache = getApplication<Application>().cacheDir
            val bytes = cache.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            _uiState.update { it.copy(cacheSizeBytes = bytes) }
        }
    }

    private fun recomputeDerived() {
        _uiState.update { state ->
            val video = state.selectedVideo ?: return@update state.copy(
                targetDimensions = null,
                storageCheck = null,
                activeChunkCount = 1
            )
            val dims = ChunkPlanner.computeOutputDimensions(
                sourceWidth = video.displayWidth,
                sourceHeight = video.displayHeight,
                tier = state.config.resolutionTier
            )
            val freeBytes = state.capabilities?.availableStorageBytes
                ?: DeviceCapabilityInspector.readStorageBytes(getApplication()).first
            val storage = ChunkPlanner.checkStorage(
                metadata = video,
                tier = state.config.resolutionTier,
                targetFrameRate = state.config.targetFrameRate,
                codec = state.config.codecPreference,
                availableFreeBytes = freeBytes
            )
            val chunks = ChunkPlanner.buildChunks(
                durationMs = video.durationMs,
                isLowRamDevice = state.capabilities?.isLowRamDevice ?: false
            ).size
            state.copy(
                targetDimensions = dims,
                storageCheck = storage,
                activeChunkCount = chunks
            )
        }
    }

    override fun onCleared() {
        previewJob?.cancel()
        previewEngine.cancelActive()
        super.onCleared()
    }
}
