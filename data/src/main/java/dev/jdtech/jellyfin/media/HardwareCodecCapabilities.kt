package dev.jdtech.jellyfin.media

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import timber.log.Timber

/**
 * Inspects Android [MediaCodecList] to determine the device's real hardware video decoder ceilings
 * (max resolution and 10-bit / HDR10 profile support).
 *
 * Results are queried once and cached for the process lifetime because hardware codecs do not
 * change at runtime.
 */
object HardwareCodecCapabilities {
    private const val TAG = "HardwareCodecCapabilities"

    private val TRACKED_CODECS: List<Pair<String, String>> =
        listOf(
            "hevc" to MediaFormat.MIMETYPE_VIDEO_HEVC,
            "h264" to MediaFormat.MIMETYPE_VIDEO_AVC,
            "vp9" to MediaFormat.MIMETYPE_VIDEO_VP9,
            "av1" to MediaFormat.MIMETYPE_VIDEO_AV1,
        )

    private val HEVC_10BIT_PROFILES =
        setOf(
            CodecProfileLevel.HEVCProfileMain10,
            CodecProfileLevel.HEVCProfileMain10HDR10,
            CodecProfileLevel.HEVCProfileMain10HDR10Plus,
        )

    private val HEVC_HDR10_PROFILES =
        setOf(
            CodecProfileLevel.HEVCProfileMain10HDR10,
            CodecProfileLevel.HEVCProfileMain10HDR10Plus,
        )

    private val VP9_10BIT_PROFILES =
        setOf(
            CodecProfileLevel.VP9Profile2,
            CodecProfileLevel.VP9Profile2HDR,
            CodecProfileLevel.VP9Profile2HDR10Plus,
            CodecProfileLevel.VP9Profile3,
            CodecProfileLevel.VP9Profile3HDR,
            CodecProfileLevel.VP9Profile3HDR10Plus,
        )

    private val VP9_HDR10_PROFILES =
        setOf(
            CodecProfileLevel.VP9Profile2HDR,
            CodecProfileLevel.VP9Profile2HDR10Plus,
            CodecProfileLevel.VP9Profile3HDR,
            CodecProfileLevel.VP9Profile3HDR10Plus,
        )

    private val AV1_10BIT_PROFILES =
        setOf(
            CodecProfileLevel.AV1ProfileMain10,
            CodecProfileLevel.AV1ProfileMain10HDR10,
            CodecProfileLevel.AV1ProfileMain10HDR10Plus,
        )

    private val AV1_HDR10_PROFILES =
        setOf(
            CodecProfileLevel.AV1ProfileMain10HDR10,
            CodecProfileLevel.AV1ProfileMain10HDR10Plus,
        )

    data class HardwareDecoderInfo(
        val name: String,
        val mimeType: String,
        val maxWidth: Int,
        val maxHeight: Int,
        val rawMaxHeight: Int,
        val supports10Bit: Boolean,
        val supportsHdr10: Boolean,
    )

    data class VideoCodecCapability(
        val jellyfinCodec: String,
        val mimeType: String,
        val decoders: List<HardwareDecoderInfo>,
        val maxWidth: Int,
        val maxHeight: Int,
        val supports10Bit: Boolean,
        val supportsHdr10: Boolean,
    )

    private val cachedCapabilities: Map<String, VideoCodecCapability> by lazy {
        queryHardwareCapabilities()
    }

    /**
     * Returns detected hardware decoder capabilities keyed by Jellyfin codec name (e.g. "hevc").
     */
    fun getCapabilities(): Map<String, VideoCodecCapability> = cachedCapabilities

    private fun queryHardwareCapabilities(): Map<String, VideoCodecCapability> {
        val codecInfos =
            try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to query MediaCodecList")
                return emptyMap()
            }

        val decodersByCodec = mutableMapOf<String, MutableList<HardwareDecoderInfo>>()

        for (info in codecInfos) {
            if (info.isEncoder) continue
            if (!isHardwareDecoder(info)) continue
            if (info.name.endsWith(".secure", ignoreCase = true)) continue

            for ((jellyfinCodec, mimeType) in TRACKED_CODECS) {
                if (info.supportedTypes.none { it.equals(mimeType, ignoreCase = true) }) continue

                val capabilities =
                    try {
                        info.getCapabilitiesForType(mimeType)
                    } catch (e: Exception) {
                        Timber.tag(TAG)
                            .w(e, "Failed reading capabilities for %s (%s)", info.name, mimeType)
                        continue
                    }

                if (
                    capabilities.isFeatureRequired(
                        MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback,
                    )
                ) {
                    continue
                }

                val videoCaps = capabilities.videoCapabilities ?: continue
                val maxWidth = videoCaps.supportedWidths.upper
                val rawMaxHeight = videoCaps.supportedHeights.upper
                val maxHeightAtMaxWidth = runCatching {
                    videoCaps.getSupportedHeightsFor(maxWidth).upper
                }
                    .getOrDefault(rawMaxHeight)
                val effectiveMaxHeight = minOf(rawMaxHeight, maxHeightAtMaxWidth)
                val (supports10Bit, supportsHdr10) =
                    detectProfileSupport(mimeType, capabilities.profileLevels)

                val decoderInfo =
                    HardwareDecoderInfo(
                        name = info.name,
                        mimeType = mimeType,
                        maxWidth = maxWidth,
                        maxHeight = effectiveMaxHeight,
                        rawMaxHeight = rawMaxHeight,
                        supports10Bit = supports10Bit,
                        supportsHdr10 = supportsHdr10,
                    )

                decodersByCodec.getOrPut(jellyfinCodec) { mutableListOf() }.add(decoderInfo)
                Timber.tag(TAG)
                    .i(
                        "Detected HW decoder: name=%s codec=%s mime=%s max=%dx%d (rawMaxH=%d) 10bit=%s hdr10=%s",
                        decoderInfo.name,
                        jellyfinCodec,
                        mimeType,
                        decoderInfo.maxWidth,
                        decoderInfo.maxHeight,
                        decoderInfo.rawMaxHeight,
                        decoderInfo.supports10Bit,
                        decoderInfo.supportsHdr10,
                    )
            }
        }

        val result = linkedMapOf<String, VideoCodecCapability>()
        for ((jellyfinCodec, mimeType) in TRACKED_CODECS) {
            val decoders = decodersByCodec[jellyfinCodec]
            if (decoders.isNullOrEmpty()) {
                Timber.tag(TAG)
                    .i("No HW decoder detected for codec=%s (%s)", jellyfinCodec, mimeType)
                continue
            }
            val capability =
                VideoCodecCapability(
                    jellyfinCodec = jellyfinCodec,
                    mimeType = mimeType,
                    decoders = decoders,
                    maxWidth = decoders.maxOf { it.maxWidth },
                    maxHeight = decoders.maxOf { it.maxHeight },
                    supports10Bit = decoders.any { it.supports10Bit },
                    supportsHdr10 = decoders.any { it.supportsHdr10 },
                )
            result[jellyfinCodec] = capability
            Timber.tag(TAG)
                .i(
                    "HW capability summary: codec=%s decoders=%s max=%dx%d 10bit=%s hdr10=%s",
                    jellyfinCodec,
                    decoders.map { it.name },
                    capability.maxWidth,
                    capability.maxHeight,
                    capability.supports10Bit,
                    capability.supportsHdr10,
                )
        }
        return result
    }

    private fun isHardwareDecoder(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            !info.isAlias && info.isHardwareAccelerated
        } else {
            val name = info.name.lowercase()
            !name.startsWith("omx.google.") &&
                !name.startsWith("c2.android.") &&
                !name.startsWith("omx.ffmpeg.") &&
                !name.contains(".sw.")
        }
    }

    private fun detectProfileSupport(
        mimeType: String,
        profileLevels: Array<CodecProfileLevel>?,
    ): Pair<Boolean, Boolean> {
        if (profileLevels.isNullOrEmpty()) return Pair(false, false)
        val profiles = profileLevels.map { it.profile }.toSet()
        return when (mimeType) {
            MediaFormat.MIMETYPE_VIDEO_HEVC ->
                Pair(
                    profiles.any { it in HEVC_10BIT_PROFILES },
                    profiles.any { it in HEVC_HDR10_PROFILES },
                )
            MediaFormat.MIMETYPE_VIDEO_AVC ->
                Pair(
                    CodecProfileLevel.AVCProfileHigh10 in profiles,
                    false,
                )
            MediaFormat.MIMETYPE_VIDEO_VP9 ->
                Pair(
                    profiles.any { it in VP9_10BIT_PROFILES },
                    profiles.any { it in VP9_HDR10_PROFILES },
                )
            MediaFormat.MIMETYPE_VIDEO_AV1 ->
                Pair(
                    profiles.any { it in AV1_10BIT_PROFILES },
                    profiles.any { it in AV1_HDR10_PROFILES },
                )
            else -> Pair(false, false)
        }
    }
}
