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
import com.example.engine.NetworkMonitor
import com.example.engine.OnlineEnhancementEngine
import com.example.engine.VideoMetadataReader
import com.example.logging.AppLogger
import com.example.logging.LogEntry
import com.example.model.AiModelSlotType
import com.example.model.DeviceCapabilities
import com.example.model.EnhancementConfig
import com.example.model.HdrModePreference
import com.example.model.OnlineServerConfig
import com.example.model.OutputDimensions
import com.example.model.ProcessingJobState
import com.example.model.ProcessingMode
import com.example.model.QualityPreset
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
    val estimatedBitrateBps: Long = 0L,
    val statusBanner: String? = null,
    val cacheSizeBytes: Long = 0L,
    val showDiagnosticsSheet: Boolean = false,
    val showLogsSheet: Boolean = false,
    val showOnlineConfigSheet: Boolean = false,
    val showLicensesDialog: Boolean = false,
    val onlineTestMessage: String? = null,
    val onlineTestInProgress: Boolean = false
)

class UpscaleViewModel(application: Application) : AndroidViewModel(application) {

    private val prefsRepo = PreferencesRepository(application.applicationContext)
    private val previewEngine = FastModeEngine()
    private val onlineTester = OnlineEnhancementEngine()
    private val networkMonitor = NetworkMonitor(application.applicationContext)
    private var previewJob: Job? = null

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    val isDeviceOnline: StateFlow<Boolean> = networkMonitor.isOnline

    val onlineConfig: StateFlow<OnlineServerConfig> = prefsRepo.onlineConfigFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, OnlineServerConfig())

    val logs: StateFlow<List<LogEntry>> = AppLogger.entries

    val jobState: StateFlow<ProcessingJobState> = ProcessingJobBus.jobState
        .stateIn(viewModelScope, SharingStarted.Eagerly, ProcessingJobState.Idle)

    val modelSlots: StateFlow<List<SavedModelSlot>> = prefsRepo.modelSlotsFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            AiModelSlotType.entries.map { SavedModelSlot(it, null, null) }
        )

    init {
        AppLogger.info("App", "Luma4K started (Offline GPU + Online Cloud ready)")
        refreshCapabilities()
        restorePreferences()
        refreshCacheSize()
    }

    private fun restorePreferences() {
        viewModelScope.launch {
            val savedSharpen = prefsRepo.sharpenFlow.first()
            val savedDenoise = prefsRepo.denoiseFlow.first()
            val savedCodec = prefsRepo.codecFlow.first()
            val savedQuality = prefsRepo.qualityFlow.first()
            val savedHdr = prefsRepo.hdrFlow.first()
            _uiState.update { state ->
                val resolvedCodec = savedCodec ?: state.capabilities?.preferredCodec ?: VideoCodecPreference.HEVC
                state.copy(
                    config = state.config.copy(
                        sharpenStrength = savedSharpen,
                        denoiseStrength = savedDenoise,
                        codecPreference = resolvedCodec,
                        qualityPreset = savedQuality,
                        hdrMode = savedHdr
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
                it.copy(isLoadingVideo = true, loadError = null, statusBanner = null, thumbnailBitmap = null)
            }
            ProcessingJobBus.resetToIdle()
            VideoMetadataReader.read(getApplication(), uri)
                .onSuccess { metadata ->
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
                                hdrMode = if (metadata.isDolbyVision) HdrModePreference.DOLBY_VISION
                                else if (metadata.isHdr) HdrModePreference.AUTO
                                else state.config.hdrMode,
                                previewStartMs = 0L
                            )
                        )
                    }
                    recomputeDerived()
                    loadThumbnailAsync(uri)
                }
                .onFailure { err ->
                    AppLogger.error("Metadata", "Failed to read selected video", err)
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
            if (bitmap != null) _uiState.update { it.copy(thumbnailBitmap = bitmap) }
        }
    }

    fun selectMode(mode: ProcessingMode) {
        if (mode == ProcessingMode.ONLINE) {
            val note = when {
                !isDeviceOnline.value -> "No internet detected — configure Online Mode for when you reconnect, or enhance Offline now."
                !onlineConfig.value.isConfigured -> "Online Cloud gives much higher Real-ESRGAN + RIFE quality. Tap 'Setup Cloud' to connect your server URL, or fall back to Offline."
                else -> "Online Cloud connected — videos will use remote AI super-resolution with automatic Offline fallback."
            }
            AppLogger.info("Mode", "Switched to Online Mode (net=${isDeviceOnline.value}, configured=${onlineConfig.value.isConfigured})")
            _uiState.update {
                it.copy(config = it.config.copy(mode = ProcessingMode.ONLINE), statusBanner = note)
            }
        } else {
            AppLogger.info("Mode", "Switched to Offline Mode (on-device GPU shaders)")
            _uiState.update {
                it.copy(config = it.config.copy(mode = ProcessingMode.OFFLINE), statusBanner = null)
            }
        }
    }

    fun selectResolution(tier: ResolutionTier) {
        val caps = _uiState.value.capabilities
        if (caps != null && !caps.supportsAnyCodec(tier)) {
            _uiState.update {
                it.copy(statusBanner = "Hardware encoder tops out at ${caps.maxSupportedTier.label}.")
            }
            return
        }
        val resolvedCodec = if (caps != null) {
            ChunkPlanner.resolveCodecForTier(caps, tier, _uiState.value.config.codecPreference)
        } else _uiState.value.config.codecPreference
        _uiState.update {
            it.copy(
                config = it.config.copy(resolutionTier = tier, codecPreference = resolvedCodec),
                statusBanner = if (resolvedCodec != it.config.codecPreference) {
                    "Switched codec to ${resolvedCodec.shortLabel} for ${tier.label}."
                } else null
            )
        }
        recomputeDerived()
    }

    fun selectQualityPreset(preset: QualityPreset) {
        _uiState.update { it.copy(config = it.config.copy(qualityPreset = preset)) }
        viewModelScope.launch { prefsRepo.saveQuality(preset) }
        AppLogger.info("Config", "Quality preset set to ${preset.label} (${preset.bitrateMultiplier}x bitrate)")
        recomputeDerived()
    }

    fun selectFrameRate(target: TargetFrameRate) {
        _uiState.update { it.copy(config = it.config.copy(targetFrameRate = target), statusBanner = null) }
        AppLogger.info("Config", "Target FPS set to ${target.label}")
        recomputeDerived()
    }

    fun selectCodec(codec: VideoCodecPreference) {
        val caps = _uiState.value.capabilities
        val tier = _uiState.value.config.resolutionTier
        if (caps != null && !caps.supports(tier, codec)) {
            val hint = if (codec == VideoCodecPreference.DOLBY_VISION) {
                "No hardware Dolby Vision encoder detected on this device — HDR10/HEVC will be used as fallback."
            } else {
                "${codec.label} hardware encoder is unavailable for ${tier.label} on this phone."
            }
            AppLogger.warn("Config", hint)
            _uiState.update { it.copy(statusBanner = hint) }
            return
        }
        _uiState.update { it.copy(config = it.config.copy(codecPreference = codec), statusBanner = null) }
        viewModelScope.launch { prefsRepo.saveCodec(codec) }
        AppLogger.info("Config", "Codec set to ${codec.label}")
        recomputeDerived()
    }

    fun selectHdrMode(hdr: HdrModePreference) {
        val caps = _uiState.value.capabilities
        val note = when {
            hdr == HdrModePreference.DOLBY_VISION && caps?.dolbyVisionEncodeSupported == false ->
                "Phone lacks a Dolby Vision hardware encoder — will keep HDR10 via HEVC when supported."
            hdr != HdrModePreference.SDR && hdr != HdrModePreference.AUTO && caps?.hdrEditingSupported == false ->
                "10-bit HDR editing isn't supported on this hardware — output will safely tone-map to SDR."
            else -> null
        }
        _uiState.update { it.copy(config = it.config.copy(hdrMode = hdr), statusBanner = note) }
        viewModelScope.launch { prefsRepo.saveHdr(hdr) }
        AppLogger.info("Config", "HDR mode set to ${hdr.label}")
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
        _uiState.update {
            it.copy(config = it.config.copy(previewStartMs = ChunkPlanner.clampPreviewStartMs(startMs, video.durationMs)))
        }
    }

    fun dismissBanner() = _uiState.update { it.copy(statusBanner = null) }
    fun openDiagnostics(show: Boolean) {
        if (show) refreshCacheSize()
        _uiState.update { it.copy(showDiagnosticsSheet = show) }
    }
    fun openLogs(show: Boolean) = _uiState.update { it.copy(showLogsSheet = show) }
    fun openOnlineConfig(show: Boolean) = _uiState.update {
        it.copy(showOnlineConfigSheet = show, onlineTestMessage = null)
    }
    fun openLicenses(show: Boolean) = _uiState.update { it.copy(showLicensesDialog = show) }

    fun saveOnlineConfig(url: String, apiKey: String) {
        val cfg = OnlineServerConfig(url.trim(), apiKey.trim())
        viewModelScope.launch {
            prefsRepo.saveOnlineConfig(cfg)
            AppLogger.info("OnlineCloud", if (cfg.isConfigured) "Saved cloud endpoint: ${cfg.serverUrl}" else "Cleared cloud endpoint")
            _uiState.update {
                it.copy(
                    onlineTestMessage = if (cfg.isConfigured) "Endpoint saved." else "Endpoint cleared.",
                    statusBanner = null
                )
            }
        }
    }

    fun testOnlineConnection(url: String, apiKey: String) {
        val cfg = OnlineServerConfig(url.trim(), apiKey.trim())
        viewModelScope.launch {
            _uiState.update { it.copy(onlineTestInProgress = true, onlineTestMessage = "Pinging server…") }
            val result = onlineTester.testConnection(cfg)
            _uiState.update {
                it.copy(
                    onlineTestInProgress = false,
                    onlineTestMessage = result.fold(
                        onSuccess = { msg -> "OK: $msg" },
                        onFailure = { err -> "Failed: ${err.message}" }
                    )
                )
            }
        }
    }

    fun clearLogs() = AppLogger.clear()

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
                        outputBitrateBps = result.outputBitrateBps,
                        codecUsed = result.codecUsed,
                        hdrLabel = result.hdrLabel
                    )
                )
                refreshCacheSize()
            } catch (_: CancellationException) {
                ProcessingJobBus.resetToIdle()
            } catch (e: Exception) {
                AppLogger.error("Preview", "3-second preview failed", e)
                ProcessingJobBus.publish(
                    ProcessingJobState.Error(
                        title = "Preview failed",
                        message = e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Could not render the 3-second preview. Check Logs for details.",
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

        val (freeBytes, _) = DeviceCapabilityInspector.readStorageBytes(getApplication())
        val check = ChunkPlanner.checkStorage(
            metadata = video,
            tier = state.config.resolutionTier,
            targetFrameRate = state.config.targetFrameRate,
            codec = state.config.codecPreference,
            availableFreeBytes = freeBytes,
            qualityPreset = state.config.qualityPreset
        )
        _uiState.update { it.copy(storageCheck = check) }

        if (!check.hasEnoughSpace) {
            AppLogger.warn("Storage", "Blocked export: need ${check.requiredFreeBytes / (1024 * 1024)} MB, have ${check.availableFreeBytes / (1024 * 1024)} MB")
            _uiState.update {
                it.copy(statusBanner = "Not enough free storage. Lower resolution/quality or free up space.")
            }
            return
        }

        val safeTier = ChunkPlanner.resolveHighestSupportedTier(caps, state.config.resolutionTier)
        val safeCodec = ChunkPlanner.resolveCodecForTier(caps, safeTier, state.config.codecPreference)
        val effectiveConfig = state.config.copy(resolutionTier = safeTier, codecPreference = safeCodec)

        VideoProcessingService.start(
            context = getApplication(),
            metadata = video,
            config = effectiveConfig,
            onlineConfig = onlineConfig.value
        )
    }

    fun cancelActiveJob() {
        when (jobState.value) {
            is ProcessingJobState.GeneratingPreview -> {
                previewJob?.cancel()
                previewEngine.cancelActive()
                ProcessingJobBus.resetToIdle()
            }
            else -> VideoProcessingService.cancel(getApplication())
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
                estimatedBitrateBps = 0L,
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
                if (file.name == "previews" || file.name.startsWith("luma_work_") || file.name.startsWith("cloud_upload_")) {
                    runCatching { file.deleteRecursively() }
                }
            }
            refreshCacheSize()
            AppLogger.info("Cache", "Cleared temp preview and chunk cache")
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
                activeChunkCount = 1,
                estimatedBitrateBps = 0L
            )
            val dims = ChunkPlanner.computeOutputDimensions(
                sourceWidth = video.displayWidth,
                sourceHeight = video.displayHeight,
                tier = state.config.resolutionTier
            )
            val fps = ChunkPlanner.resolveEffectiveFps(video.frameRate, state.config.targetFrameRate)
            val bitrate = ChunkPlanner.estimateVideoBitrateBps(
                dimensions = dims,
                fps = fps,
                codec = state.config.codecPreference,
                qualityPreset = state.config.qualityPreset
            ).toLong()
            val freeBytes = state.capabilities?.availableStorageBytes
                ?: DeviceCapabilityInspector.readStorageBytes(getApplication()).first
            val storage = ChunkPlanner.checkStorage(
                metadata = video,
                tier = state.config.resolutionTier,
                targetFrameRate = state.config.targetFrameRate,
                codec = state.config.codecPreference,
                availableFreeBytes = freeBytes,
                qualityPreset = state.config.qualityPreset
            )
            val chunks = ChunkPlanner.buildChunks(
                durationMs = video.durationMs,
                isLowRamDevice = state.capabilities?.isLowRamDevice ?: false
            ).size
            state.copy(
                targetDimensions = dims,
                storageCheck = storage,
                activeChunkCount = chunks,
                estimatedBitrateBps = bitrate
            )
        }
    }

    override fun onCleared() {
        previewJob?.cancel()
        previewEngine.cancelActive()
        onlineTester.cancel()
        networkMonitor.unregister()
        super.onCleared()
    }
}
