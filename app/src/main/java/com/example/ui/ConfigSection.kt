package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.ChunkPlanner
import com.example.model.DeviceCapabilities
import com.example.model.EnhancementConfig
import com.example.model.HdrModePreference
import com.example.model.OnlineServerConfig
import com.example.model.OutputDimensions
import com.example.model.ProcessingMode
import com.example.model.QualityPreset
import com.example.model.ResolutionTier
import com.example.model.StorageCheckResult
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import com.example.ui.theme.StatusReady
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.StatusWarningContainer
import kotlin.math.roundToInt

@Composable
fun EnhancementConfigSection(
    metadata: VideoMetadata,
    capabilities: DeviceCapabilities?,
    config: EnhancementConfig,
    onlineConfig: OnlineServerConfig,
    isDeviceOnline: Boolean,
    targetDimensions: OutputDimensions?,
    estimatedBitrateBps: Long,
    storageCheck: StorageCheckResult?,
    chunkCount: Int,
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
    onStartUpscale: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Offline vs Online Mode Switcher
        ConfigCard(title = "Processing Engine (Offline / Online)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ModeOptionTile(
                    title = "Offline",
                    subtitle = "On-device GPU · Fast",
                    icon = Icons.Filled.OfflineBolt,
                    selected = config.mode == ProcessingMode.OFFLINE,
                    badge = "LOCAL",
                    badgeColor = StatusReady,
                    onClick = { onSelectMode(ProcessingMode.OFFLINE) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_offline_button")
                )
                ModeOptionTile(
                    title = "Online Cloud",
                    subtitle = "AI Super-Res · Best",
                    icon = Icons.Filled.Cloud,
                    selected = config.mode == ProcessingMode.ONLINE,
                    badge = when {
                        !isDeviceOnline -> "NO NET"
                        onlineConfig.isConfigured -> "READY"
                        else -> "SETUP"
                    },
                    badgeColor = if (isDeviceOnline && onlineConfig.isConfigured) StatusReady else StatusWarning,
                    onClick = { onSelectMode(ProcessingMode.ONLINE) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_online_button")
                )
            }
            if (config.mode == ProcessingMode.ONLINE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (onlineConfig.isConfigured) {
                            "Endpoint ready (auto fallback to Offline if offline)."
                        } else {
                            "Connect your GPU server for much sharper AI output."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onOpenOnlineConfig,
                        modifier = Modifier.testTag("open_online_config_button")
                    ) {
                        Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (onlineConfig.isConfigured) "Edit" else "Setup Cloud")
                    }
                }
            }
        }

        // 2. Output Resolution (1080p / 2K / 4K) keeping aspect ratio
        ConfigCard(
            title = "Target Resolution",
            trailing = targetDimensions?.let { "${it.width}×${it.height}" }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ResolutionTier.entries.forEach { tier ->
                    val supported = capabilities?.supportsAnyCodec(tier) ?: true
                    SelectableChipTile(
                        label = tier.label,
                        sublabel = if (supported) {
                            val d = ChunkPlanner.computeOutputDimensions(
                                metadata.displayWidth,
                                metadata.displayHeight,
                                tier
                            )
                            "${d.width}×${d.height}"
                        } else "Unsupported",
                        selected = config.resolutionTier == tier,
                        enabled = supported,
                        onClick = { onSelectResolution(tier) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("resolution_${tier.name.lowercase()}_button")
                    )
                }
            }
        }

        // 3. Quality Preset (actually controls encoder bitrate!)
        ConfigCard(
            title = "Output Quality (Bitrate)",
            trailing = if (estimatedBitrateBps > 0) "${estimatedBitrateBps / 1_000_000} Mbps" else null
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                QualityPreset.entries.forEach { preset ->
                    SelectableChipTile(
                        label = preset.label,
                        sublabel = "${preset.bitrateMultiplier}×",
                        selected = config.qualityPreset == preset,
                        enabled = true,
                        onClick = { onSelectQualityPreset(preset) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quality_${preset.name.lowercase()}_button")
                    )
                }
            }
        }

        // 4. Frame Rate (REAL temporal frame interpolation!)
        ConfigCard(title = "Frame Rate (Real Synthesis)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TargetFrameRate.entries.forEach { fpsOption ->
                    SelectableChipTile(
                        label = fpsOption.label,
                        sublabel = when (fpsOption) {
                            TargetFrameRate.ORIGINAL -> FormatUtils.formatFps(metadata.frameRate)
                            TargetFrameRate.FPS_30 -> "Paced"
                            TargetFrameRate.FPS_60 -> "Smooth"
                            TargetFrameRate.FPS_120 -> "Ultra"
                        },
                        selected = config.targetFrameRate == fpsOption,
                        enabled = true,
                        onClick = { onSelectFrameRate(fpsOption) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fps_${fpsOption.name.lowercase()}_button")
                    )
                }
            }
            Text(
                text = "Offline uses GPU motion-adaptive frame interpolation to generate real intermediate frames. Online Cloud uses AI RIFE for even smoother motion.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 5. Sharpening & Noise Reduction (resolution-adaptive multi-scale shader!)
        ConfigCard(title = "Sharpening & Denoise (Adaptive GPU)") {
            SliderControlRow(
                label = "Multi-Scale Sharpening (CAS)",
                value = config.sharpenStrength,
                onValueChange = onSharpenChange,
                testTag = "sharpen_slider"
            )
            Spacer(modifier = Modifier.height(6.dp))
            SliderControlRow(
                label = "Dual-Ring Bilateral Denoise",
                value = config.denoiseStrength,
                onValueChange = onDenoiseChange,
                testTag = "denoise_slider"
            )
            Text(
                text = "Kernel radius scales automatically for 720p, 1080p, 2K, and 4K with HDR-safe luminance weights.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 6. Video Format / Codec (H.265, H.264, Dolby Vision, AV1, VP9)
        ConfigCard(
            title = "Video Format / Codec",
            trailing = if (chunkCount > 1) "$chunkCount chunks" else "Single pass"
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoCodecPreference.entries.forEach { codec ->
                    val supported = capabilities?.supports(config.resolutionTier, codec) ?: true
                    SelectableChipTile(
                        label = codec.shortLabel,
                        sublabel = when {
                            !supported -> "Fallback"
                            codec == VideoCodecPreference.DOLBY_VISION -> "Cinema"
                            codec == VideoCodecPreference.AV1 -> "Next-Gen"
                            codec == VideoCodecPreference.HEVC -> "Preferred"
                            codec == VideoCodecPreference.VP9 -> "Web"
                            else -> "Compat"
                        },
                        selected = config.codecPreference == codec,
                        enabled = true,
                        onClick = { onSelectCodec(codec) },
                        modifier = Modifier
                            .width(96.dp)
                            .testTag("codec_${codec.name.lowercase()}_button")
                    )
                }
            }
        }

        // 7. Dynamic Range / HDR (Auto, SDR, HDR10, HLG, Dolby Vision)
        ConfigCard(title = "Dynamic Range / Dolby Vision") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HdrModePreference.entries.forEach { hdr ->
                    SelectableChipTile(
                        label = hdr.label,
                        sublabel = when (hdr) {
                            HdrModePreference.DOLBY_VISION ->
                                if (capabilities?.dolbyVisionEncodeSupported == true) "HW Ready" else "→ HDR10"
                            HdrModePreference.HDR10, HdrModePreference.HLG ->
                                if (capabilities?.hdrEditingSupported == true) "10-bit" else "→ SDR"
                            HdrModePreference.AUTO -> if (metadata.isHdr) "Keep HDR" else "SDR"
                            HdrModePreference.SDR -> "8-bit"
                        },
                        selected = config.hdrMode == hdr,
                        enabled = true,
                        onClick = { onSelectHdrMode(hdr) },
                        modifier = Modifier
                            .width(108.dp)
                            .testTag("hdr_${hdr.name.lowercase()}_button")
                    )
                }
            }
        }

        // 8. 3-second Sample Window Selector
        if (metadata.durationMs > 3_500L) {
            val maxStart = (metadata.durationMs - ChunkPlanner.PREVIEW_DURATION_MS).coerceAtLeast(1L)
            ConfigCard(
                title = "3-Second Preview Window",
                trailing = "${FormatUtils.formatDuration(config.previewStartMs)} – ${
                    FormatUtils.formatDuration(config.previewStartMs + ChunkPlanner.PREVIEW_DURATION_MS)
                }"
            ) {
                Slider(
                    value = config.previewStartMs.toFloat().coerceIn(0f, maxStart.toFloat()),
                    onValueChange = { onPreviewStartChange(it.toLong()) },
                    valueRange = 0f..maxStart.toFloat(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("preview_window_slider"),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                )
            }
        }

        // 9. Storage check
        if (storageCheck != null) {
            StorageCheckCard(storageCheck = storageCheck)
        }

        // 10. Action buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onPreviewClick,
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .testTag("preview_sample_button"),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary)
            ) {
                Icon(Icons.Filled.Compare, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Preview 3s", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }

            Button(
                onClick = onStartUpscale,
                enabled = storageCheck?.hasEnoughSpace != false,
                modifier = Modifier
                    .weight(1.35f)
                    .height(54.dp)
                    .testTag("start_upscale_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(Icons.Filled.RocketLaunch, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (config.mode == ProcessingMode.ONLINE) "Cloud ${config.resolutionTier.label}" else "Enhance ${config.resolutionTier.label}",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ConfigCard(title: String, trailing: String? = null, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                if (trailing != null) {
                    Text(trailing, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            content()
        }
    }
}

@Composable
private fun ModeOptionTile(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    badge: String,
    badgeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeColor.copy(alpha = 0.16f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(badge, style = MaterialTheme.typography.labelSmall, color = badgeColor)
                }
            }
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SelectableChipTile(
    label: String,
    sublabel: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val border = when {
        !enabled -> MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }
    val alpha = if (enabled) 1f else 0.42f

    Surface(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(1.dp, border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = (if (selected && enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface).copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sublabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SliderControlRow(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    testTag: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text("${(value * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = 0f..1f,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
        )
    }
}

@Composable
private fun StorageCheckCard(storageCheck: StorageCheckResult) {
    val accent = if (storageCheck.hasEnoughSpace) StatusReady else StatusWarning
    val container = if (storageCheck.hasEnoughSpace) MaterialTheme.colorScheme.surfaceContainerLow else StatusWarningContainer

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = container,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (storageCheck.hasEnoughSpace) Icons.Filled.SdStorage else Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (storageCheck.hasEnoughSpace) {
                        "Storage ready · Est. output ${FormatUtils.formatBytes(storageCheck.estimatedOutputBytes)}"
                    } else {
                        "Low storage — need ${FormatUtils.formatBytes(storageCheck.requiredFreeBytes)}"
                    },
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Available: ${FormatUtils.formatBytes(storageCheck.availableFreeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
