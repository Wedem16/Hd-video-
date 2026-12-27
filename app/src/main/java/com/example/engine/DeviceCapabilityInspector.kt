package com.example.engine

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.example.model.DeviceCapabilities
import com.example.model.EncoderCapability
import com.example.model.ResolutionTier
import com.example.model.VideoCodecPreference

/**
 * Probes device hardware encoding capabilities (H.265 / H.264 up to 4K),
 * Vulkan compute availability, available storage, and RAM class.
 */
object DeviceCapabilityInspector {

    fun inspect(context: Context): DeviceCapabilities {
        val hevc = findBestEncoder(VideoCodecPreference.HEVC)
        val avc = findBestEncoder(VideoCodecPreference.AVC)

        val preferredCodec = when {
            hevc != null && hevc.isHardwareAccelerated && hevc.supports1080p -> VideoCodecPreference.HEVC
            avc != null -> VideoCodecPreference.AVC
            else -> VideoCodecPreference.HEVC
        }

        val maxSupportedTier = when {
            hevc?.supports4k == true || avc?.supports4k == true -> ResolutionTier.P2160
            hevc?.supports2k == true || avc?.supports2k == true -> ResolutionTier.P1440
            else -> ResolutionTier.P1080
        }

        val (vulkanSupported, vulkanLabel) = detectVulkan(context)
        val (availableBytes, totalBytes) = readStorageBytes(context)
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryClassMb = activityManager?.memoryClass ?: 192
        val isLowRam = activityManager?.isLowRamDevice ?: false

        return DeviceCapabilities(
            hevcEncoder = hevc,
            avcEncoder = avc,
            preferredCodec = preferredCodec,
            maxSupportedTier = maxSupportedTier,
            vulkanSupported = vulkanSupported,
            vulkanVersionLabel = vulkanLabel,
            availableStorageBytes = availableBytes,
            totalStorageBytes = totalBytes,
            memoryClassMb = memoryClassMb,
            isLowRamDevice = isLowRam
        )
    }

    fun readStorageBytes(context: Context): Pair<Long, Long> {
        return try {
            val targetDir = context.externalCacheDir
                ?: context.cacheDir
                ?: Environment.getDataDirectory()
            val stat = StatFs(targetDir.absolutePath)
            Pair(stat.availableBytes, stat.totalBytes)
        } catch (_: Exception) {
            Pair(0L, 0L)
        }
    }

    private fun detectVulkan(context: Context): Pair<Boolean, String> {
        val pm = context.packageManager
        val hasLevel = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        if (!hasLevel) return Pair(false, "Not supported")

        val versionFeature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            pm.systemAvailableFeatures.firstOrNull {
                it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
            }
        } else {
            null
        }
        val versionInt = versionFeature?.version ?: 0
        val label = if (versionInt > 0) {
            val major = (versionInt ushr 22) and 0x3FF
            val minor = (versionInt ushr 12) and 0x3FF
            "Vulkan $major.$minor"
        } else {
            "Supported"
        }
        return Pair(true, label)
    }

    private fun findBestEncoder(codec: VideoCodecPreference): EncoderCapability? {
        return try {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val candidates = codecList.codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) }
            }
            if (candidates.isEmpty()) return null

            // Prefer hardware-accelerated encoders with highest supported resolution
            val evaluated = candidates.mapNotNull { info ->
                val caps = try {
                    info.getCapabilitiesForType(codec.mimeType).videoCapabilities
                } catch (_: Exception) {
                    null
                } ?: return@mapNotNull null

                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.contains("sw")
                }

                val supports1080 = supportsBox(caps, 1920, 1080)
                val supports2k = supportsBox(caps, 2560, 1440)
                val supports4k = supportsBox(caps, 3840, 2160)
                val maxW = caps.supportedWidths.upper
                val maxH = caps.supportedHeights.upper
                val supports60AtMax = when {
                    supports4k -> safeAreSizeAndRateSupported(caps, 3840, 2160, 60.0)
                    supports2k -> safeAreSizeAndRateSupported(caps, 2560, 1440, 60.0)
                    supports1080 -> safeAreSizeAndRateSupported(caps, 1920, 1080, 60.0)
                    else -> false
                }

                EncoderCapability(
                    codec = codec,
                    encoderName = info.name,
                    isHardwareAccelerated = isHw,
                    supports1080p = supports1080,
                    supports2k = supports2k,
                    supports4k = supports4k,
                    supports60fpsAtMax = supports60AtMax,
                    maxWidth = maxW,
                    maxHeight = maxH
                )
            }

            evaluated.maxWithOrNull(
                compareBy<EncoderCapability>(
                    { it.isHardwareAccelerated },
                    { it.supports4k },
                    { it.supports2k },
                    { it.supports1080p },
                    { it.maxWidth.toLong() * it.maxHeight.toLong() }
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun supportsBox(
        caps: MediaCodecInfo.VideoCapabilities,
        w: Int,
        h: Int
    ): Boolean {
        return try {
            caps.isSizeSupported(w, h) || caps.isSizeSupported(h, w)
        } catch (_: Exception) {
            false
        }
    }

    private fun safeAreSizeAndRateSupported(
        caps: MediaCodecInfo.VideoCapabilities,
        w: Int,
        h: Int,
        fps: Double
    ): Boolean {
        return try {
            caps.areSizeAndRateSupported(w, h, fps) || caps.areSizeAndRateSupported(h, w, fps)
        } catch (_: Exception) {
            false
        }
    }
}
