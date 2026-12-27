package com.example.ui

import android.net.Uri
import android.view.LayoutInflater
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.model.ProcessingJobState
import com.example.model.VideoMetadata
import kotlinx.coroutines.delay
import java.io.File

/**
 * Full-screen OLED side-by-side synchronized dual video preview comparing the
 * original 3-second clip (left) with the enhanced sample (right).
 */
@OptIn(UnstableApi::class)
@Composable
fun SideBySidePreviewScreen(
    preview: ProcessingJobState.ReadyForPreview,
    originalMetadata: VideoMetadata,
    onDismiss: () -> Unit,
    onProceedToFullExport: () -> Unit
) {
    val context = LocalContext.current
    BackHandler(onBack = onDismiss)

    var isPlaying by remember { mutableStateOf(true) }
    var isLooping by remember { mutableStateOf(true) }
    var positionMs by remember { mutableLongStateOf(0L) }
    val durationMs = preview.previewDurationMs.coerceAtLeast(1000L)

    val originalPlayer = remember(preview.originalUriString, preview.previewStartMs) {
        ExoPlayer.Builder(context).build().apply {
            val clippedItem = MediaItem.Builder()
                .setUri(Uri.parse(preview.originalUriString))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(preview.previewStartMs)
                        .setEndPositionMs(preview.previewStartMs + preview.previewDurationMs)
                        .build()
                )
                .build()
            setMediaItem(clippedItem)
            volume = 0f // Keep original muted so audio never echoes
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
            prepare()
        }
    }

    val enhancedPlayer = remember(preview.enhancedPreviewPath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(preview.enhancedPreviewPath))))
            volume = 1f
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            originalPlayer.release()
            enhancedPlayer.release()
        }
    }

    LaunchedEffect(isLooping) {
        val mode = if (isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        originalPlayer.repeatMode = mode
        enhancedPlayer.repeatMode = mode
    }

    LaunchedEffect(isPlaying) {
        originalPlayer.playWhenReady = isPlaying
        enhancedPlayer.playWhenReady = isPlaying
    }

    LaunchedEffect(Unit) {
        while (true) {
            positionMs = enhancedPlayer.currentPosition.coerceIn(0L, durationMs)
            // Keep both players tightly aligned within ~80ms
            if (isPlaying && kotlin.math.abs(originalPlayer.currentPosition - enhancedPlayer.currentPosition) > 80L) {
                originalPlayer.seekTo(enhancedPlayer.currentPosition)
            }
            delay(80L)
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "3-Second Comparison",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Original vs Enhanced · Side-by-side",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_preview_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.cd_close_dialog),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            // Dual synchronized video panes
            val paneAspect = if (originalMetadata.isPortrait) 9f / 16f else 16f / 9f
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PreviewVideoPane(
                    player = originalPlayer,
                    badgeTitle = "ORIGINAL",
                    badgeSpecs = "${originalMetadata.displayWidth}×${originalMetadata.displayHeight} · ${
                        FormatUtils.formatFps(originalMetadata.frameRate)
                    }",
                    isEnhanced = false,
                    aspectRatio = paneAspect,
                    contentDesc = stringResource(R.string.cd_original_preview),
                    modifier = Modifier.weight(1f)
                )
                PreviewVideoPane(
                    player = enhancedPlayer,
                    badgeTitle = "ENHANCED",
                    badgeSpecs = "${preview.outputWidth}×${preview.outputHeight} · ${FormatUtils.formatFps(preview.outputFps)} · ${preview.hdrLabel} · ${preview.codecUsed.shortLabel}",
                    isEnhanced = true,
                    aspectRatio = paneAspect,
                    contentDesc = stringResource(R.string.cd_enhanced_preview),
                    modifier = Modifier.weight(1f)
                )
            }

            // Shared timeline + playback controls
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Slider(
                        value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                        onValueChange = { target ->
                            val targetLong = target.toLong()
                            positionMs = targetLong
                            originalPlayer.seekTo(targetLong)
                            enhancedPlayer.seekTo(targetLong)
                        },
                        valueRange = 0f..durationMs.toFloat(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("preview_seek_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${FormatUtils.formatDurationShort(positionMs)} / ${FormatUtils.formatDurationShort(durationMs)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(
                                onClick = {
                                    originalPlayer.seekTo(0L)
                                    enhancedPlayer.seekTo(0L)
                                    isPlaying = true
                                },
                                modifier = Modifier.testTag("preview_restart_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Replay,
                                    contentDescription = "Restart preview",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            IconButton(
                                onClick = { isPlaying = !isPlaying },
                                modifier = Modifier.testTag("preview_play_pause_button")
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (isPlaying) "Pause preview" else "Play preview",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            IconButton(
                                onClick = { isLooping = !isLooping },
                                modifier = Modifier.testTag("preview_loop_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Repeat,
                                    contentDescription = "Toggle loop playback",
                                    tint = if (isLooping) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Export full video CTA
            Button(
                onClick = {
                    onDismiss()
                    onProceedToFullExport()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("preview_export_full_button"),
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
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Looks great — Enhance full video",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PreviewVideoPane(
    player: ExoPlayer,
    badgeTitle: String,
    badgeSpecs: String,
    isEnhanced: Boolean,
    aspectRatio: Float,
    contentDesc: String,
    modifier: Modifier = Modifier
) {
    val borderColor = if (isEnhanced) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
    } else {
        MaterialTheme.colorScheme.outline
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio.coerceIn(0.45f, 2.2f)),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(if (isEnhanced) 1.5.dp else 1.dp, borderColor)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            contentDescription = contentDesc
                            this.player = player
                        }
                    },
                    update = { it.player = player },
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(16.dp))
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (isEnhanced) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                            } else {
                                MaterialTheme.colorScheme.background.copy(alpha = 0.78f)
                            }
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = badgeTitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (isEnhanced) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }
        }
        Text(
            text = badgeSpecs,
            style = MaterialTheme.typography.labelSmall,
            color = if (isEnhanced) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2
        )
    }
}
