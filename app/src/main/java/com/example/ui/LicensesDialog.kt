package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class LibraryLicense(
    val name: String,
    val license: String,
    val phase: String,
    val note: String
)

private val LICENSE_ITEMS = listOf(
    LibraryLicense(
        name = "AndroidX Media3 (Transformer, Effect, ExoPlayer, Common)",
        license = "Apache License 2.0",
        phase = "Phase 1 · Active",
        note = "Maintained official replacement for retired FFmpegKit. Commercial-safe."
    ),
    LibraryLicense(
        name = "Jetpack Compose, Material 3, Lifecycle, DataStore & Coroutines",
        license = "Apache License 2.0",
        phase = "Phase 1 · Active",
        note = "Core Android UI, state management, and preferences libraries."
    ),
    LibraryLicense(
        name = "Coil Compose",
        license = "Apache License 2.0",
        phase = "Phase 1 · Active",
        note = "Async image decoding for studio artwork."
    ),
    LibraryLicense(
        name = "Tencent ncnn",
        license = "BSD 3-Clause",
        phase = "Phase 2 · Planned",
        note = "High-performance neural network inference with Vulkan GPU acceleration."
    ),
    LibraryLicense(
        name = "Real-ESRGAN ncnn vulkan",
        license = "BSD 3-Clause",
        phase = "Phase 2 · Planned",
        note = "Tiled AI video super-resolution using user-imported model files."
    ),
    LibraryLicense(
        name = "RIFE ncnn vulkan",
        license = "MIT License",
        phase = "Phase 2 · Planned",
        note = "Real-time intermediate flow estimation for smooth frame interpolation."
    )
)

@Composable
fun LicensesDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        title = {
            Text(
                text = "Open-Source Licenses",
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LICENSE_ITEMS.forEachIndexed { index, item ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${item.license} · ${item.phase}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = item.note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (index != LICENSE_ITEMS.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("close_licenses_button")
            ) {
                Text("Close")
            }
        }
    )
}
