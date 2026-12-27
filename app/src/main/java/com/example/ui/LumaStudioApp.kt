package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.example.R
import com.example.model.HdrModePreference
import com.example.model.OnlineServerConfig
import com.example.model.ProcessingJobState
import com.example.model.ProcessingMode
import com.example.model.ProcessingStage
import com.example.model.QualityPreset
import com.example.model.ResolutionTier
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusWarning
import com.example.viewmodel.StudioUiState
import com.example.viewmodel.UpscaleViewModel

@Composable
fun LumaStudioApp(
    viewModel: UpscaleViewModel = viewModel()
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val jobState by viewModel.jobState.collectAsStateWithLifecycle()
    val modelSlots by viewModel.modelSlots.collectAsStateWithLifecycle()
    val isOnline by viewModel.isDeviceOnline.collectAsStateWithLifecycle()
    val onlineConfig by viewModel.onlineConfig.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.onVideoSelected(uri)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        viewModel.startFullUpscale()
    }

    val launchPickVideo = {
        videoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    val launchFullExport = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) viewModel.startFullUpscale()
            else notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.startFullUpscale()
        }
    }

    val previewState = jobState as? ProcessingJobState.ReadyForPreview
    val selectedVideo = uiState.selectedVideo
    if (previewState != null && selectedVideo != null) {
        SideBySidePreviewScreen(
            preview = previewState,
            originalMetadata = selectedVideo,
            onDismiss = viewModel::closePreview,
            onProceedToFullExport = launchFullExport
        )
        return
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            StudioTopBar(
                onOpenLogs = { viewModel.openLogs(true) },
                onOpenDiagnostics = { viewModel.openDiagnostics(true) }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                DeviceReadinessStrip(
                    capabilities = uiState.capabilities,
                    isOnline = isOnline
                )

                AnimatedVisibility(visible = uiState.statusBanner != null) {
                    uiState.statusBanner?.let { message ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.55f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Filled.Info, contentDescription = null, tint = StatusWarning, modifier = Modifier.size(18.dp))
                                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                IconButton(onClick = viewModel::dismissBanner, modifier = Modifier.testTag("dismiss_banner_button")) {
                                    Icon(Icons.Filled.Close, contentDescription = "Dismiss message", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

                AnimatedContent(
                    targetState = jobState,
                    transitionSpec = { fadeIn(spring()) togetherWith fadeOut(spring()) },
                    label = "job_state_transition"
                ) { activeJob ->
                    when (activeJob) {
                        is ProcessingJobState.GeneratingPreview -> {
                            ActiveProcessingCard(
                                title = "Rendering 3-Second Preview",
                                progressPercent = activeJob.progressPercent,
                                currentChunk = 1,
                                totalChunks = 1,
                                stage = ProcessingStage.ENHANCING,
                                elapsedMs = 0L,
                                estimatedRemainingMs = null,
                                activeCodec = uiState.config.codecPreference,
                                showBackgroundHint = false,
                                onCancel = viewModel::cancelActiveJob
                            )
                        }

                        is ProcessingJobState.Processing -> {
                            ActiveProcessingCard(
                                title = "${activeJob.activeMode.label} → ${uiState.config.resolutionTier.label}",
                                progressPercent = activeJob.progressPercent,
                                currentChunk = activeJob.currentChunk,
                                totalChunks = activeJob.totalChunks,
                                stage = activeJob.stage,
                                elapsedMs = activeJob.elapsedMs,
                                estimatedRemainingMs = activeJob.estimatedRemainingMs,
                                activeCodec = activeJob.activeCodec,
                                showBackgroundHint = true,
                                onCancel = viewModel::cancelActiveJob
                            )
                        }

                        is ProcessingJobState.SavingToGallery -> {
                            ActiveProcessingCard(
                                title = "Saving to Gallery…",
                                progressPercent = 99,
                                currentChunk = uiState.activeChunkCount,
                                totalChunks = uiState.activeChunkCount,
                                stage = ProcessingStage.SAVING,
                                elapsedMs = activeJob.elapsedMs,
                                estimatedRemainingMs = 0L,
                                activeCodec = activeJob.activeCodec,
                                showBackgroundHint = true,
                                onCancel = viewModel::cancelActiveJob
                            )
                        }

                        is ProcessingJobState.Completed -> {
                            CompletedResultCard(
                                stats = activeJob.stats,
                                originalMetadata = uiState.selectedVideo,
                                onDone = viewModel::acknowledgeTerminalState,
                                onPickAnother = {
                                    viewModel.clearVideoSelection()
                                    launchPickVideo()
                                }
                            )
                        }

                        is ProcessingJobState.Error -> {
                            ErrorStateCard(
                                title = activeJob.title,
                                message = activeJob.message,
                                onOpenLogs = { viewModel.openLogs(true) },
                                onDismiss = viewModel::acknowledgeTerminalState
                            )
                        }

                        is ProcessingJobState.Cancelled -> {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Processing cancelled. Temp files cleared.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        TextButton(onClick = viewModel::acknowledgeTerminalState) { Text("OK") }
                                    }
                                }
                                StudioWorkspaceContent(
                                    uiState = uiState,
                                    onlineConfig = onlineConfig,
                                    isDeviceOnline = isOnline,
                                    onPickVideo = launchPickVideo,
                                    onClearVideo = viewModel::clearVideoSelection,
                                    onSelectMode = viewModel::selectMode,
                                    onOpenOnlineConfig = { viewModel.openOnlineConfig(true) },
                                    onSelectResolution = viewModel::selectResolution,
                                    onSelectQualityPreset = viewModel::selectQualityPreset,
                                    onSelectFrameRate = viewModel::selectFrameRate,
                                    onSelectCodec = viewModel::selectCodec,
                                    onSelectHdrMode = viewModel::selectHdrMode,
                                    onSharpenChange = viewModel::updateSharpen,
                                    onDenoiseChange = viewModel::updateDenoise,
                                    onPreviewStartChange = viewModel::updatePreviewStartMs,
                                    onPreviewClick = viewModel::generateThreeSecondPreview,
                                    onStartUpscale = launchFullExport
                                )
                            }
                        }

                        else -> {
                            StudioWorkspaceContent(
                                uiState = uiState,
                                onlineConfig = onlineConfig,
                                isDeviceOnline = isOnline,
                                onPickVideo = launchPickVideo,
                                onClearVideo = viewModel::clearVideoSelection,
                                onSelectMode = viewModel::selectMode,
                                onOpenOnlineConfig = { viewModel.openOnlineConfig(true) },
                                onSelectResolution = viewModel::selectResolution,
                                onSelectQualityPreset = viewModel::selectQualityPreset,
                                onSelectFrameRate = viewModel::selectFrameRate,
                                onSelectCodec = viewModel::selectCodec,
                                onSelectHdrMode = viewModel::selectHdrMode,
                                onSharpenChange = viewModel::updateSharpen,
                                onDenoiseChange = viewModel::updateDenoise,
                                onPreviewStartChange = viewModel::updatePreviewStartMs,
                                onPreviewClick = viewModel::generateThreeSecondPreview,
                                onStartUpscale = launchFullExport
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (uiState.showDiagnosticsSheet) {
        DiagnosticsBottomSheet(
            capabilities = uiState.capabilities,
            cacheSizeBytes = uiState.cacheSizeBytes,
            modelSlots = modelSlots,
            onClearCache = viewModel::clearCache,
            onImportModel = viewModel::saveAiModelSlot,
            onClearModel = viewModel::clearAiModelSlot,
            onOpenLicenses = {
                viewModel.openDiagnostics(false)
                viewModel.openLicenses(true)
            },
            onDismiss = { viewModel.openDiagnostics(false) }
        )
    }

    if (uiState.showLogsSheet) {
        LogsBottomSheet(
            logs = logs,
            onClear = viewModel::clearLogs,
            onDismiss = { viewModel.openLogs(false) }
        )
    }

    if (uiState.showOnlineConfigSheet) {
        OnlineConfigBottomSheet(
            currentConfig = onlineConfig,
            isDeviceOnline = isOnline,
            testMessage = uiState.onlineTestMessage,
            testInProgress = uiState.onlineTestInProgress,
            onSave = viewModel::saveOnlineConfig,
            onTestConnection = viewModel::testOnlineConnection,
            onDismiss = { viewModel.openOnlineConfig(false) }
        )
    }

    if (uiState.showLicensesDialog) {
        LicensesDialog(onDismiss = { viewModel.openLicenses(false) })
    }
}

@Composable
private fun StudioWorkspaceContent(
    uiState: StudioUiState,
    onlineConfig: OnlineServerConfig,
    isDeviceOnline: Boolean,
    onPickVideo: () -> Unit,
    onClearVideo: () -> Unit,
    onSelectMode: (ProcessingMode) -> Unit,
    onOpenOnlineConfig: () -> Unit,
    onSelectResolution: (ResolutionTier) -> Unit,
    onSelectQualityPreset: (QualityPreset) -> Unit,
    onSelectFrameRate: (TargetFrameRate) -> Unit,
    onSelectCodec: (VideoCodecPreference) -> Unit,
    onSelectHdrMode: (HdrModePreference) -> Unit,
    onSharpenChange: (Float) -> Unit,
    onDenoiseChange: (Float) -> Unit,
    onPreviewStartChange: (Long) -> Unit,
    onPreviewClick: () -> Unit,
    onStartUpscale: () -> Unit
) {
    val video = uiState.selectedVideo
    if (video == null) {
        EmptyVideoPickerHero(
            isLoading = uiState.isLoadingVideo,
            errorMessage = uiState.loadError,
            onPickVideo = onPickVideo
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SelectedVideoHeaderCard(
                metadata = video,
                thumbnail = uiState.thumbnailBitmap,
                onChangeVideo = onPickVideo,
                onClearVideo = onClearVideo
            )
            EnhancementConfigSection(
                metadata = video,
                capabilities = uiState.capabilities,
                config = uiState.config,
                onlineConfig = onlineConfig,
                isDeviceOnline = isDeviceOnline,
                targetDimensions = uiState.targetDimensions,
                estimatedBitrateBps = uiState.estimatedBitrateBps,
                storageCheck = uiState.storageCheck,
                chunkCount = uiState.activeChunkCount,
                onSelectMode = onSelectMode,
                onOpenOnlineConfig = onOpenOnlineConfig,
                onSelectResolution = onSelectResolution,
                onSelectQualityPreset = onSelectQualityPreset,
                onSelectFrameRate = onSelectFrameRate,
                onSelectCodec = onSelectCodec,
                onSelectHdrMode = onSelectHdrMode,
                onSharpenChange = onSharpenChange,
                onDenoiseChange = onDenoiseChange,
                onPreviewStartChange = onPreviewStartChange,
                onPreviewClick = onPreviewClick,
                onStartUpscale = onStartUpscale
            )
        }
    }
}

@Composable
private fun StudioTopBar(
    onOpenLogs: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentAlignment = Alignment.Center
            ) {
                val previewLogo = if (LocalInspectionMode.current) {
                    painterResource(R.drawable.luma_app_icon_1798366689125)
                } else null
                AsyncImage(
                    model = R.drawable.luma_app_icon_1798366689125,
                    contentDescription = stringResource(R.string.cd_app_logo),
                    placeholder = previewLogo,
                    error = previewLogo,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(34.dp)
                )
            }
            Column {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Offline + Online Video Studio",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onOpenLogs,
                modifier = Modifier.testTag("open_logs_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.ReceiptLong,
                    contentDescription = "Open processing logs",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            IconButton(
                onClick = onOpenDiagnostics,
                modifier = Modifier.testTag("open_diagnostics_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Tune,
                    contentDescription = stringResource(R.string.cd_diagnostics_button),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun ErrorStateCard(
    title: String,
    message: String,
    onOpenLogs: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        border = BorderStroke(1.dp, StatusError.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.ErrorOutline, contentDescription = null, tint = StatusError)
                Text(title, style = MaterialTheme.typography.titleMedium, color = StatusError)
            }
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    onClick = onOpenLogs,
                    modifier = Modifier.testTag("error_view_logs_button")
                ) {
                    Text("View Logs", color = MaterialTheme.colorScheme.primary)
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("dismiss_error_button"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )
                ) {
                    Text("Back to Studio")
                }
            }
        }
    }
}
