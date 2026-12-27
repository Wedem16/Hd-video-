package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.SdStorage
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
import com.example.model.OutputDimensions
import com.example.model.ProcessingMode
import com.example.model.ResolutionTier
import com.example.model.StorageCheckResult
import com.example.model.TargetFrameRate
import com.example.model.VideoCodecPreference
import com.example.model.VideoMetadata
import com.example.ui.theme.StatusReady
import com.example.ui.theme.StatusWarning
import kotlin.math.roundToInt

@Composable
fun EnhancementConfigSection(
    metadata: VideoMetadata,
    capabilities: DeviceCapabilities?,
    config: EnhancementConfig,
    targetDimensions: OutputDimensions?,
    storageCheck: StorageCheckResult?,
    chunkCount: Int,
    onSelectMode: (ProcessingMode) -> Unit,
    onSelectResolution: (ResolutionTier) -> Unit,
    onSelectFrameRate: (TargetFrameRate) -> Unit,
    onSelectCodec: (VideoCodecPreference) -> Unit,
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
        // 1. Mode Switcher (Fast vs AI)
        ConfigCard(title = "Processing Mode") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ModeOptionTile(
                    title = "Fast Mode",
                    subtitle = "GPU shaders · Active",
                    icon = Icons.Filled.Bolt,
                    selected = config.mode == ProcessingMode.FAST,
                    badge = "READY",
                    badgeColor = StatusReady,
                    onClick = { onSelectMode(ProcessingMode.FAST) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_fast_button")
                )
                ModeOptionTile(
                    title = "AI Mode",
                    subtitle = if (capabilities?.vulkanSupported == false) {
                        "No Vulkan · Fallback"
                    } else {
                        "Real-ESRGAN + RIFE"
                    },
                    icon = Icons.Filled.AutoAwesome,
                    selected = config.mode == ProcessingMode.AI,
                    badge = if (capabilities?.vulkanSupported == false) "UNAVAIL" else "PHASE 2",
                    badgeColor = StatusWarning,
                    onClick = { onSelectMode(ProcessingMode.AI) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_ai_button")
                )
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
                    val selected = config.resolutionTier == tier
                    SelectableChipTile(
                        label = tier.label,
                        sublabel = if (supported) {
                            val d = ChunkPlanner.computeOutputDimensions(
                                metadata.displayWidth,
                                metadata.displayHeight,
                                tier
                            )
                            "${d.width}×${d.height}"
                        } else {
                            "Unsupported"
                        },
                        selected = selected,
                        enabled = supported,
                        onClick = { onSelectResolution(tier) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("resolution_${tier.name.lowercase()}_button")
                    )
                }
            }
            if (capabilities != null && !capabilities.supportsAnyCodec(ResolutionTier.P2160)) {
                Text(
                    text = "This device's hardware encoder does not support 4K encoding. Choose ${capabilities.maxSupportedTier.label} or 1080p.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusWarning
                )
            }
        }

        // 3. Motion Smoothness (FPS)
        ConfigCard(title = "Frame Rate (Smooth Motion)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TargetFrameRate.entries.forEach { fpsOption ->
                    val selected = config.targetFrameRate == fpsOption
                    SelectableChipTile(
                        label = fpsOption.label,
                        sublabel = when (fpsOption) {
                            TargetFrameRate.ORIGINAL -> FormatUtils.formatFps(metadata.frameRate)
                            TargetFrameRate.FPS_30 -> "Standard"
                            TargetFrameRate.FPS_60 -> "Smooth"
                        },
                        selected = selected,
                        enabled = true,
                        onClick = { onSelectFrameRate(fpsOption) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fps_${fpsOption.name.lowercase()}_button")
                    )
                }
            }
            Text(
                text = "Fast Mode sets target encoding timing and frame pacing. AI Mode (Phase 2) adds RIFE optical-flow frame synthesis.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 4. Sharpening & Noise Reduction
        ConfigCard(title = "Clarity & Cleanup Filters") {
            SliderControlRow(
                label = "Sharpening (Unsharp Mask)",
                value = config.sharpenStrength,
                onValueChange = onSharpenChange,
                testTag = "sharpen_slider"
            )
            Spacer(modifier = Modifier.height(6.dp))
            SliderControlRow(
                label = "Noise Reduction (Bilateral)",
                value = config.denoiseStrength,
                onValueChange = onDenoiseChange,
                testTag = "denoise_slider"
            )
        }

        // 5. Hardware Video Codec & Chunking Info
        ConfigCard(
            title = "Hardware Encoder",
            trailing = if (chunkCount > 1) "$chunkCount chunks" else "Single pass"
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoCodecPreference.entries.forEach { codec ->
                    val supported = capabilities?.supports(config.resolutionTier, codec) ?: true
                    val selected = config.codecPreference == codec
                    val subtitle = when {
                        !supported -> "Unavailable"
                        codec == VideoCodecPreference.HEVC -> "Smaller · Preferred"
                        else -> "Max compatibility"
                    }
                    SelectableChipTile(
                        label = codec.label,
                        sublabel = subtitle,
                        selected = selected,
                        enabled = supported,
                        onClick = { onSelectCodec(codec) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("codec_${codec.name.lowercase()}_button")
                    )
                }
            }
        }

        // 6. 3-second Sample Window Selector (only if video > 3.5s)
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

        // 7. Storage Safety Check Banner
        if (storageCheck != null) {
            StorageCheckCard(storageCheck = storageCheck)
        }

        // 8. Action Buttons: Preview 3s Sample + Upscale Video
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
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(
                    imageVector = Icons.Filled.Compare,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Preview 3s",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val canStart = storageCheck?.hasEnoughSpace != false
            Button(
                onClick = onStartUpscale,
                enabled = canStart,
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
                Icon(
                    imageVector = Icons.Filled.RocketLaunch,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Enhance to ${config.resolutionTier.label}",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ConfigCard(
    title: String,
    trailing: String? = null,
    content: @Composable () -> Unit
) {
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
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (trailing != null) {
                    Text(
                        text = trailing,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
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
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    Surface(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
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
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeColor
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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
    val contentAlpha = if (enabled) 1f else 0.42f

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
                .padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = (if (selected && enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    .copy(alpha = contentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sublabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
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
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "${(value * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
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
    val container = if (storageCheck.hasEnoughSpace) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        com.example.ui.theme.StatusWarningContainer
    }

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
                    text = "Available: ${FormatUtils.formatBytes(storageCheck.availableFreeBytes)} (includes chunk temp safety headroom)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
