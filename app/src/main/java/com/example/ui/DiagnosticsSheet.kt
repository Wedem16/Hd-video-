package com.example.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.AiModelSlotType
import com.example.model.DeviceCapabilities
import com.example.model.EncoderCapability
import com.example.model.SavedModelSlot
import com.example.ui.theme.StatusReady
import com.example.ui.theme.StatusWarning

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsBottomSheet(
    capabilities: DeviceCapabilities?,
    cacheSizeBytes: Long,
    modelSlots: List<SavedModelSlot>,
    onClearCache: () -> Unit,
    onImportModel: (AiModelSlotType, android.net.Uri) -> Unit,
    onClearModel: (AiModelSlotType) -> Unit,
    onOpenLicenses: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pendingSlot by remember { mutableStateOf<AiModelSlotType?>(null) }

    val modelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val slot = pendingSlot
        pendingSlot = null
        if (uri != null && slot != null) {
            onImportModel(slot, uri)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Device & AI Readiness",
                    style = MaterialTheme.typography.headlineSmall
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_diagnostics_button")
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Close diagnostics")
                }
            }

            if (capabilities != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Hardware Encoders & Formats",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary
                        )
                        com.example.model.VideoCodecPreference.entries.forEachIndexed { idx, codec ->
                            EncoderRow(codec.label, capabilities.encoderFor(codec))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        }
                        DiagLine(
                            label = "10-bit HDR Editing",
                            value = if (capabilities.hdrEditingSupported) "Supported" else "SDR Fallback",
                            positive = capabilities.hdrEditingSupported
                        )
                        DiagLine(
                            label = "Dolby Vision HW",
                            value = if (capabilities.dolbyVisionEncodeSupported) "Supported" else "Fallback HDR10",
                            positive = capabilities.dolbyVisionEncodeSupported
                        )
                        DiagLine(
                            label = "Vulkan Compute",
                            value = capabilities.vulkanVersionLabel,
                            positive = capabilities.vulkanSupported
                        )
                        DiagLine(
                            label = "RAM Class",
                            value = "${capabilities.memoryClassMb} MB" + if (capabilities.isLowRamDevice) " (Low-RAM)" else "",
                            positive = !capabilities.isLowRamDevice
                        )
                        DiagLine(
                            label = "Free Storage",
                            value = "${FormatUtils.formatBytes(capabilities.availableStorageBytes)} / ${
                                FormatUtils.formatBytes(capabilities.totalStorageBytes)
                            }",
                            positive = capabilities.availableStorageBytes > 1024L * 1024L * 1024L
                        )
                    }
                }
            }

            // Cache Cleanup
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Temp Preview & Chunk Cache", style = MaterialTheme.typography.titleSmall)
                        Text(
                            FormatUtils.formatBytes(cacheSizeBytes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = onClearCache,
                        modifier = Modifier.testTag("clear_cache_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Filled.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Clear")
                    }
                }
            }

            // AI Mode Manual Model Slots (Phase 2 Prep)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "AI Model Files (Manual Import · Phase 2)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Pre-register your local ncnn Real-ESRGAN and RIFE .param / .bin files here. Native ncnn+Vulkan execution will be added in Phase 2 after Fast Mode verification.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    modelSlots.forEach { slot ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = slot.type.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = slot.fileName ?: "Not imported",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (slot.isConfigured) StatusReady else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (slot.isConfigured) {
                                    IconButton(
                                        onClick = { onClearModel(slot.type) },
                                        modifier = Modifier.testTag("clear_model_${slot.type.name.lowercase()}")
                                    ) {
                                        Icon(
                                            Icons.Filled.DeleteOutline,
                                            contentDescription = "Remove ${slot.type.label}",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        pendingSlot = slot.type
                                        modelPicker.launch(arrayOf("*/*"))
                                    },
                                    modifier = Modifier.testTag("import_model_${slot.type.name.lowercase()}")
                                ) {
                                    Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(if (slot.isConfigured) "Replace" else "Import")
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onOpenLicenses,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("open_licenses_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.Gavel, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open-Source Licenses")
            }
        }
    }
}

@Composable
private fun EncoderRow(label: String, encoder: EncoderCapability?) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        DiagLine(
            label = label,
            value = when {
                encoder == null -> "Unavailable"
                encoder.supports4k -> "4K ${if (encoder.isHardwareAccelerated) "HW" else "SW"}"
                encoder.supports2k -> "2K ${if (encoder.isHardwareAccelerated) "HW" else "SW"}"
                encoder.supports1080p -> "1080p ${if (encoder.isHardwareAccelerated) "HW" else "SW"}"
                else -> "Limited"
            },
            positive = encoder != null && encoder.supports1080p
        )
        if (encoder != null) {
            Text(
                text = "${encoder.encoderName} · max ${encoder.maxWidth}×${encoder.maxHeight}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DiagLine(label: String, value: String, positive: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = if (positive) StatusReady else StatusWarning
        )
    }
}
