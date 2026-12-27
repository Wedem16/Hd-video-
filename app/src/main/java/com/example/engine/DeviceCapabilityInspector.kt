package com.example.engine

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.example.logging.AppLogger
import com.example.model.DeviceCapabilities
import com.example.model.EncoderCapability
import com.example.model.ResolutionTier
import com.example.model.VideoCodecPreference

/**
 * Probes device hardware encoding capabilities for H.265, H.264, Dolby Vision, AV1, and VP9,
 * plus 10-bit HDR editing, Vulkan compute, available storage, and RAM class.
 */
object DeviceCapabilityInspector {

    private const val TAG = "Capabilities"

    fun inspect(context: Context): DeviceCapabilities {
        val encoders = linkedMapOf<VideoCodecPreference, EncoderCapability>()
        for (codec in VideoCodecPreference.entries) {
            findBestEncoder(codec)?.let { encoders[codec] = it }
        }

        val preferredCodec = when {
            encoders[VideoCodecPreference.HEVC]?.let { it.isHardwareAccelerated && it.supports1080p } == true ->
                VideoCodecPreference.HEVC
            encoders.containsKey(VideoCodecPreference.AVC) -> VideoCodecPreference.AVC
            else -> encoders.keys.firstOrNull() ?: VideoCodecPreference.HEVC
        }

        val maxSupportedTier = when {
            encoders.values.any { it.supports4k } -> ResolutionTier.P2160
            encoders.values.any { it.supports2k } -> ResolutionTier.P1440
            else -> ResolutionTier.P1080
        }

        val hdrEditingSupported = encoders.values.any { it.supports10BitHdr } &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val dvSupported = encoders.containsKey(VideoCodecPreference.DOLBY_VISION)

        val (vulkanSupported, vulkanLabel) = detectVulkan(context)
        val (availableBytes, totalBytes) = readStorageBytes(context)
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryClassMb = activityManager?.memoryClass ?: 192
        val isLowRam = activityManager?.isLowRamDevice ?: false

        AppLogger.info(
            TAG,
            "Encoders: ${encoders.entries.joinToString { "${it.key.shortLabel}(${if (it.value.supports4k) "4K" else if (it.value.supports2k) "2K" else "1080p"}${if (it.value.supports10BitHdr) "/10b" else ""})" }} | HDR=$hdrEditingSupported DV=$dvSupported Vulkan=$vulkanLabel"
        )

        return DeviceCapabilities(
            encoders = encoders,
            preferredCodec = preferredCodec,
            maxSupportedTier = maxSupportedTier,
            hdrEditingSupported = hdrEditingSupported,
            dolbyVisionEncodeSupported = dvSupported,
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

        val versionFeature = pm.systemAvailableFeatures.firstOrNull {
            it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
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

            val evaluated = candidates.mapNotNull { info ->
                val codecCaps = try {
                    info.getCapabilitiesForType(codec.mimeType)
                } catch (_: Exception) {
                    null
                } ?: return@mapNotNull null

                val videoCaps = codecCaps.videoCapabilities ?: return@mapNotNull null

                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.contains("sw")
                }

                val supports10BitHdr = detect10BitHdrSupport(codec, codecCaps)
                val supports1080 = supportsBox(videoCaps, 1920, 1080)
                val supports2k = supportsBox(videoCaps, 2560, 1440)
                val supports4k = supportsBox(videoCaps, 3840, 2160)
                val maxW = videoCaps.supportedWidths.upper
                val maxH = videoCaps.supportedHeights.upper
                val supports60AtMax = when {
                    supports4k -> safeAreSizeAndRateSupported(videoCaps, 3840, 2160, 60.0)
                    supports2k -> safeAreSizeAndRateSupported(videoCaps, 2560, 1440, 60.0)
                    supports1080 -> safeAreSizeAndRateSupported(videoCaps, 1920, 1080, 60.0)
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
                    supports10BitHdr = supports10BitHdr,
                    maxWidth = maxW,
                    maxHeight = maxH
                )
            }

            evaluated.maxWithOrNull(
                compareBy<EncoderCapability>(
                    { it.isHardwareAccelerated },
                    { it.supports4k },
                    { it.supports10BitHdr },
                    { it.supports2k },
                    { it.supports1080p },
                    { it.maxWidth.toLong() * it.maxHeight.toLong() }
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun detect10BitHdrSupport(
        codec: VideoCodecPreference,
        caps: MediaCodecInfo.CodecCapabilities
    ): Boolean {
        val profiles = caps.profileLevels?.map { it.profile } ?: return false
        return when (codec) {
            VideoCodecPreference.HEVC -> profiles.any {
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            }
            VideoCodecPreference.DOLBY_VISION -> profiles.isNotEmpty()
            VideoCodecPreference.AV1 -> profiles.any {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (
                    it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 ||
                        it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
                        it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
                    )
            }
            VideoCodecPreference.VP9 -> profiles.any {
                it == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
                    it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
                    it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus
            }
            VideoCodecPreference.AVC -> false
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
