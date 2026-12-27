package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.engine.ChunkPlanner
import com.example.engine.DeviceCapabilityInspector
import com.example.engine.FastModeEngine
import com.example.engine.MediaStoreExporter
import com.example.engine.OnlineEnhancementEngine
import com.example.logging.AppLogger
import com.example.model.CompletedStats
import com.example.model.EnhancementConfig
import com.example.model.OnlineServerConfig
import com.example.model.ProcessingJobState
import com.example.model.ProcessingMode
import com.example.model.VideoMetadata
import com.example.ui.FormatUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class VideoProcessingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private val fastEngine = FastModeEngine()
    private val onlineEngine = OnlineEnhancementEngine()
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager
    private var workDir: File? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelProcessing()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val request = ProcessingJobBus.pendingRequest
                if (request == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startProcessing(request.metadata, request.config, request.onlineServerConfig)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelProcessing(
            errorTitle = "Processing paused by system",
            errorMessage = "Android stopped the background job after reaching the media processing time limit."
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeJob?.cancel()
        fastEngine.cancelActive()
        onlineEngine.cancel()
        releaseWakeLock()
        cleanupWorkDir()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startProcessing(
        metadata: VideoMetadata,
        config: EnhancementConfig,
        onlineConfig: OnlineServerConfig
    ) {
        if (activeJob?.isActive == true) return

        val initialNotification = buildNotification(
            title = "Preparing ${config.resolutionTier.label} (${config.mode.label})",
            content = metadata.displayName,
            progress = 0,
            indeterminate = true
        )
        startInForegroundCompat(initialNotification)
        acquireWakeLock()

        val startTime = SystemClock.elapsedRealtime()
        val jobWorkDir = File(cacheDir, "luma_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val finalTempFile = File(jobWorkDir, "enhanced_output.mp4")
        workDir = jobWorkDir

        activeJob = serviceScope.launch {
            try {
                val capabilities = DeviceCapabilityInspector.inspect(applicationContext)
                var lastNotifUpdateMs = 0L
                var effectiveMode = config.mode

                val onProgressUpdate: (com.example.engine.EngineProgress) -> Unit = { progress ->
                    val elapsedMs = SystemClock.elapsedRealtime() - startTime
                    val etaMs = ChunkPlanner.estimateRemainingMs(progress.overallPercent, elapsedMs)
                    ProcessingJobBus.publish(
                        ProcessingJobState.Processing(
                            progressPercent = progress.overallPercent,
                            currentChunk = progress.currentChunk,
                            totalChunks = progress.totalChunks,
                            stage = progress.stage,
                            elapsedMs = elapsedMs,
                            estimatedRemainingMs = etaMs,
                            activeCodec = progress.activeCodec,
                            activeMode = effectiveMode
                        )
                    )

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotifUpdateMs >= 500L || progress.overallPercent >= 100) {
                        lastNotifUpdateMs = now
                        val etaText = etaMs?.let { " · ETA ${FormatUtils.formatDurationShort(it)}" } ?: ""
                        val detail = if (progress.totalChunks > 1) {
                            "Chunk ${progress.currentChunk}/${progress.totalChunks}"
                        } else {
                            progress.stage.label
                        }
                        notificationManager.notify(
                            NOTIFICATION_ID,
                            buildNotification(
                                title = "${effectiveMode.label} ${config.resolutionTier.label} (${progress.overallPercent}%)",
                                content = "$detail · ${progress.activeCodec.shortLabel}$etaText",
                                progress = progress.overallPercent,
                                indeterminate = false
                            )
                        )
                    }
                }

                val result = if (config.mode == ProcessingMode.ONLINE && onlineConfig.isConfigured) {
                    try {
                        AppLogger.info(TAG, "Starting Online Cloud enhancement via ${onlineConfig.serverUrl}")
                        onlineEngine.enhanceViaCloud(
                            context = applicationContext,
                            metadata = metadata,
                            config = config,
                            serverConfig = onlineConfig,
                            outputFile = finalTempFile,
                            onProgress = onProgressUpdate
                        )
                    } catch (cloudErr: Exception) {
                        if (cloudErr is CancellationException) throw cloudErr
                        AppLogger.warn(TAG, "Online mode failed (${cloudErr.message}) — falling back to Offline GPU engine")
                        effectiveMode = ProcessingMode.OFFLINE
                        if (finalTempFile.exists()) finalTempFile.delete()
                        fastEngine.processFullVideo(
                            context = applicationContext,
                            metadata = metadata,
                            config = config.copy(mode = ProcessingMode.OFFLINE),
                            capabilities = capabilities,
                            workDir = jobWorkDir,
                            outputFile = finalTempFile,
                            onProgress = onProgressUpdate
                        )
                    }
                } else {
                    if (config.mode == ProcessingMode.ONLINE) {
                        AppLogger.warn(TAG, "Online server not configured — using Offline GPU engine")
                        effectiveMode = ProcessingMode.OFFLINE
                    }
                    fastEngine.processFullVideo(
                        context = applicationContext,
                        metadata = metadata,
                        config = config,
                        capabilities = capabilities,
                        workDir = jobWorkDir,
                        outputFile = finalTempFile,
                        onProgress = onProgressUpdate
                    )
                }

                val elapsedBeforeSave = SystemClock.elapsedRealtime() - startTime
                ProcessingJobBus.publish(
                    ProcessingJobState.SavingToGallery(
                        elapsedMs = elapsedBeforeSave,
                        activeCodec = result.codecUsed
                    )
                )
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "Saving to Gallery…",
                        content = "Movies/Luma4K",
                        progress = 100,
                        indeterminate = true
                    )
                )

                val roundedFps = kotlin.math.round(result.outputFps).toInt().coerceAtLeast(1)
                val saveResult = MediaStoreExporter.saveVideoToGallery(
                    context = applicationContext,
                    sourceFile = result.outputFile,
                    originalName = metadata.displayName,
                    resolutionLabel = config.resolutionTier.label,
                    fps = roundedFps
                ).getOrThrow()

                val totalElapsedMs = SystemClock.elapsedRealtime() - startTime
                AppLogger.success(TAG, "Saved to Gallery: ${saveResult.relativePath}/${saveResult.displayName}")

                ProcessingJobBus.publish(
                    ProcessingJobState.Completed(
                        CompletedStats(
                            outputUriString = saveResult.uri.toString(),
                            outputDisplayName = saveResult.displayName,
                            relativeGalleryPath = saveResult.relativePath,
                            outputWidth = result.outputWidth,
                            outputHeight = result.outputHeight,
                            outputFps = result.outputFps,
                            outputBitrateBps = result.outputBitrateBps,
                            codecUsed = result.codecUsed,
                            hdrLabel = result.hdrLabel,
                            modeUsed = effectiveMode,
                            outputFileSizeBytes = saveResult.fileSizeBytes,
                            elapsedMs = totalElapsedMs,
                            audioPreserved = result.audioPreserved,
                            chunksProcessed = result.chunksProcessed
                        )
                    )
                )
                postCompletionNotification(
                    title = "Video enhanced & saved",
                    content = "${result.outputWidth}×${result.outputHeight} · ${FormatUtils.formatFps(result.outputFps)} · ${result.hdrLabel}"
                )
            } catch (_: CancellationException) {
                AppLogger.warn(TAG, "Job cancelled by user")
                ProcessingJobBus.publish(ProcessingJobState.Cancelled)
            } catch (e: Exception) {
                AppLogger.error(TAG, "Enhancement job failed", e)
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Hardware encoder failed to process this video. Check Logs for details."
                ProcessingJobBus.publish(
                    ProcessingJobState.Error(
                        title = "Enhancement failed",
                        message = msg,
                        recoverable = true
                    )
                )
                postCompletionNotification("Video enhancement failed", msg)
            } finally {
                ProcessingJobBus.pendingRequest = null
                releaseWakeLock()
                cleanupWorkDir()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun cancelProcessing(errorTitle: String? = null, errorMessage: String? = null) {
        fastEngine.cancelActive()
        onlineEngine.cancel()
        activeJob?.cancel()
        activeJob = null
        ProcessingJobBus.pendingRequest = null
        if (errorTitle != null && errorMessage != null) {
            AppLogger.error(TAG, "$errorTitle: $errorMessage")
            ProcessingJobBus.publish(ProcessingJobState.Error(errorTitle, errorMessage))
        } else {
            ProcessingJobBus.publish(ProcessingJobState.Cancelled)
        }
        releaseWakeLock()
        cleanupWorkDir()
        stopForegroundCompat()
        stopSelf()
    }

    private fun startInForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            } else {
                0
            }
            if (type != 0) startForeground(NOTIFICATION_ID, notification, type)
            else startForeground(NOTIFICATION_ID, notification)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Luma4K::ProcessingWakeLock").apply {
                setReferenceCounted(false)
                acquire(30L * 60L * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun cleanupWorkDir() {
        runCatching { workDir?.deleteRecursively() }
        workDir = null
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        title: String,
        content: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPending = PendingIntent.getService(
            this,
            1,
            Intent(this, VideoProcessingService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .addAction(0, getString(R.string.action_cancel), cancelPending)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private fun postCompletionNotification(title: String, content: String) {
        val openPending = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notificationManager.notify(
            COMPLETION_NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(content)
                .setContentIntent(openPending)
                .setAutoCancel(true)
                .build()
        )
    }

    companion object {
        private const val TAG = "Service"
        private const val CHANNEL_ID = "luma4k_processing"
        private const val NOTIFICATION_ID = 4101
        private const val COMPLETION_NOTIFICATION_ID = 4102
        const val ACTION_START = "com.example.action.START_PROCESSING"
        const val ACTION_CANCEL = "com.example.action.CANCEL_PROCESSING"

        fun start(
            context: Context,
            metadata: VideoMetadata,
            config: EnhancementConfig,
            onlineConfig: OnlineServerConfig
        ) {
            ProcessingJobBus.pendingRequest = PendingProcessingRequest(metadata, config, onlineConfig)
            val intent = Intent(context, VideoProcessingService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, VideoProcessingService::class.java).apply { action = ACTION_CANCEL })
        }
    }
}
