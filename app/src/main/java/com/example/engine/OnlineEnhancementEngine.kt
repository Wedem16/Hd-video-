package com.example.engine

import android.content.Context
import com.example.logging.AppLogger
import com.example.model.EnhancementConfig
import com.example.model.OnlineServerConfig
import com.example.model.ProcessingStage
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Real HTTPS client for Online Cloud Video Enhancement (Real-ESRGAN / RIFE / HDR GPU servers).
 *
 * Expected compatible server contract (simple REST API):
 * - GET  {baseUrl}/health -> HTTP 200 (optional ping test)
 * - POST {baseUrl}/enhance (multipart: "video", "resolution", "fps", "codec", "hdr", "quality", "sharpen", "denoise")
 *   -> Either returns video/mp4 bytes directly (200)
 *   -> Or returns JSON {"job_id": "...", "status_url": "...", "download_url": "..."} which is polled until ready.
 */
class OnlineEnhancementEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
        client.dispatcher.cancelAll()
    }

    suspend fun testConnection(config: OnlineServerConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = config.serverUrl.trim().trimEnd('/')
            require(base.startsWith("http://") || base.startsWith("https://")) {
                "Server URL must start with http:// or https://"
            }
            val reqBuilder = Request.Builder().url("$base/health").get()
            if (config.apiKey.isNotBlank()) {
                reqBuilder.addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
            }
            AppLogger.info(TAG, "Testing connection to $base/health")
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Server responded HTTP ${resp.code}: ${resp.message}")
                }
                val body = resp.body?.string().orEmpty().take(120)
                AppLogger.success(TAG, "Cloud server online (HTTP ${resp.code})")
                if (body.isNotBlank()) "Connected (HTTP ${resp.code}): $body" else "Connected (HTTP ${resp.code})"
            }
        }
    }

    suspend fun enhanceViaCloud(
        context: Context,
        metadata: VideoMetadata,
        config: EnhancementConfig,
        serverConfig: OnlineServerConfig,
        outputFile: File,
        onProgress: (EngineProgress) -> Unit
    ): EnhancementResult = withContext(Dispatchers.IO) {
        cancelled = false
        val base = serverConfig.serverUrl.trim().trimEnd('/')
        require(serverConfig.isConfigured) { "Online cloud server URL is not configured." }

        val tempInput = File(context.cacheDir, "cloud_upload_${System.currentTimeMillis()}.mp4")
        try {
            onProgress(EngineProgress(5, 1, 1, ProcessingStage.UPLOADING, config.codecPreference))
            AppLogger.info(TAG, "Copying source video to temp buffer for cloud upload…")
            context.contentResolver.openInputStream(metadata.uri)?.use { input ->
                FileOutputStream(tempInput).use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("Cannot read selected video file.")

            val targetDims = ChunkPlanner.computeOutputDimensions(metadata.displayWidth, metadata.displayHeight, config.resolutionTier)
            val targetFps = ChunkPlanner.resolveEffectiveFps(metadata.frameRate, config.targetFrameRate)

            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "video",
                    metadata.displayName,
                    tempInput.asRequestBody("video/mp4".toMediaType())
                )
                .addFormDataPart("width", targetDims.width.toString())
                .addFormDataPart("height", targetDims.height.toString())
                .addFormDataPart("resolution", config.resolutionTier.label)
                .addFormDataPart("fps", targetFps.toString())
                .addFormDataPart("codec", config.codecPreference.mimeType)
                .addFormDataPart("hdr", config.hdrMode.name)
                .addFormDataPart("quality", config.qualityPreset.name)
                .addFormDataPart("sharpen", config.sharpenStrength.toString())
                .addFormDataPart("denoise", config.denoiseStrength.toString())
                .build()

            val reqBuilder = Request.Builder()
                .url("$base/enhance")
                .post(multipart)
            if (serverConfig.apiKey.isNotBlank()) {
                reqBuilder.addHeader("Authorization", "Bearer ${serverConfig.apiKey.trim()}")
            }

            AppLogger.info(TAG, "Uploading ${tempInput.length() / 1024} KB to $base/enhance")
            onProgress(EngineProgress(25, 1, 1, ProcessingStage.UPLOADING, config.codecPreference))

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errText = resp.body?.string()?.take(200).orEmpty()
                    throw IllegalStateException("Cloud server error HTTP ${resp.code}: $errText")
                }

                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("video/") || contentType.contains("octet-stream")) {
                    onProgress(EngineProgress(80, 1, 1, ProcessingStage.DOWNLOADING, config.codecPreference))
                    resp.body?.byteStream()?.use { input ->
                        FileOutputStream(outputFile).use { out -> input.copyTo(out) }
                    } ?: throw IllegalStateException("Empty response body from cloud server.")
                } else {
                    val jsonText = resp.body?.string().orEmpty()
                    val json = JSONObject(jsonText)
                    val downloadUrl = pollUntilReady(base, serverConfig.apiKey, json, onProgress, config)
                    downloadFile(downloadUrl, serverConfig.apiKey, outputFile, onProgress, config)
                }
            }

            val actual = VideoMetadataReader.readActualOutputStats(
                file = outputFile,
                fallbackWidth = targetDims.width,
                fallbackHeight = targetDims.height,
                fallbackFps = targetFps.toFloat()
            )
            AppLogger.success(
                TAG,
                "Cloud enhancement complete: ${actual.width}×${actual.height}, " +
                    "${String.format(java.util.Locale.US, "%.1f", actual.fps)} fps, ${actual.bitrateBps / 1000} kbps"
            )

            EnhancementResult(
                outputFile = outputFile,
                outputWidth = actual.width,
                outputHeight = actual.height,
                outputFps = actual.fps,
                outputBitrateBps = actual.bitrateBps,
                codecUsed = config.codecPreference,
                hdrLabel = actual.hdrLabel,
                audioPreserved = metadata.hasAudio,
                chunksProcessed = 1
            )
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    private fun pollUntilReady(
        base: String,
        apiKey: String,
        initialJson: JSONObject,
        onProgress: (EngineProgress) -> Unit,
        config: EnhancementConfig
    ): String {
        val directDownload = initialJson.optString("download_url")
        if (directDownload.isNotBlank() && initialJson.optString("status") == "completed") {
            return directDownload
        }
        val statusUrl = initialJson.optString("status_url").ifBlank {
            val jobId = initialJson.optString("job_id")
            if (jobId.isNotBlank()) "$base/jobs/$jobId" else ""
        }
        require(statusUrl.isNotBlank()) { "Cloud response did not include video bytes or status_url/job_id." }

        repeat(180) {
            if (cancelled) throw kotlinx.coroutines.CancellationException("Cancelled")
            Thread.sleep(2000L)
            val req = Request.Builder().url(statusUrl).get().apply {
                if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer ${apiKey.trim()}")
            }.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Status poll failed HTTP ${resp.code}")
                val obj = JSONObject(resp.body?.string().orEmpty())
                val status = obj.optString("status").lowercase()
                val pct = obj.optInt("progress", 50).coerceIn(30, 88)
                onProgress(EngineProgress(pct, 1, 1, ProcessingStage.ENHANCING, config.codecPreference))
                when (status) {
                    "completed", "succeeded", "done" -> {
                        val url = obj.optString("download_url")
                        require(url.isNotBlank()) { "Cloud job completed without download_url." }
                        return url
                    }
                    "failed", "error" -> {
                        throw IllegalStateException(obj.optString("error", "Cloud AI processing failed."))
                    }
                }
            }
        }
        throw IllegalStateException("Cloud processing timed out.")
    }

    private fun downloadFile(
        url: String,
        apiKey: String,
        dest: File,
        onProgress: (EngineProgress) -> Unit,
        config: EnhancementConfig
    ) {
        onProgress(EngineProgress(90, 1, 1, ProcessingStage.DOWNLOADING, config.codecPreference))
        AppLogger.info(TAG, "Downloading enhanced output from cloud…")
        val req = Request.Builder().url(url).get().apply {
            if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed HTTP ${resp.code}")
            resp.body?.byteStream()?.use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("Empty download stream.")
        }
    }

    companion object {
        private const val TAG = "OnlineCloud"
    }
}
