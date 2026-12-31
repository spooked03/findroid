package dev.jdtech.jellyfin.media

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import java.util.Locale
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

    private val TRACKED_CODECS_BY_MIME: Map<String, Pair<String, String>> =
        TRACKED_CODECS.associateBy { (_, mimeType) ->
            mimeType.lowercase(Locale.ROOT)
        }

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

    private const val MIN_CINEMA_FPS = 24

    private val STANDARD_RESOLUTION_TIERS: List<Pair<Int, Int>> =
        listOf(
            7680 to 4320,
            4096 to 2160,
            3840 to 2160,
            2560 to 1440,
            1920 to 1080,
            1280 to 720,
            854 to 480,
            640 to 360,
        )

    private val HEVC_LEVEL_MAP: List<Pair<Int, Int>> =
        listOf(
            (CodecProfileLevel.HEVCMainTierLevel62 or CodecProfileLevel.HEVCHighTierLevel62) to 186,
            (CodecProfileLevel.HEVCMainTierLevel61 or CodecProfileLevel.HEVCHighTierLevel61) to 183,
            (CodecProfileLevel.HEVCMainTierLevel6 or CodecProfileLevel.HEVCHighTierLevel6) to 180,
            (CodecProfileLevel.HEVCMainTierLevel52 or CodecProfileLevel.HEVCHighTierLevel52) to 156,
            (CodecProfileLevel.HEVCMainTierLevel51 or CodecProfileLevel.HEVCHighTierLevel51) to 153,
            (CodecProfileLevel.HEVCMainTierLevel5 or CodecProfileLevel.HEVCHighTierLevel5) to 150,
            (CodecProfileLevel.HEVCMainTierLevel41 or CodecProfileLevel.HEVCHighTierLevel41) to 123,
            (CodecProfileLevel.HEVCMainTierLevel4 or CodecProfileLevel.HEVCHighTierLevel4) to 120,
            (CodecProfileLevel.HEVCMainTierLevel31 or CodecProfileLevel.HEVCHighTierLevel31) to 93,
            (CodecProfileLevel.HEVCMainTierLevel3 or CodecProfileLevel.HEVCHighTierLevel3) to 90,
            (CodecProfileLevel.HEVCMainTierLevel21 or CodecProfileLevel.HEVCHighTierLevel21) to 63,
            (CodecProfileLevel.HEVCMainTierLevel2 or CodecProfileLevel.HEVCHighTierLevel2) to 60,
            (CodecProfileLevel.HEVCMainTierLevel1 or CodecProfileLevel.HEVCHighTierLevel1) to 30,
        )

    private val AVC_LEVEL_MAP: List<Pair<Int, Int>> =
        listOf(
            CodecProfileLevel.AVCLevel62 to 62,
            CodecProfileLevel.AVCLevel61 to 61,
            CodecProfileLevel.AVCLevel6 to 60,
            CodecProfileLevel.AVCLevel52 to 52,
            CodecProfileLevel.AVCLevel51 to 51,
            CodecProfileLevel.AVCLevel5 to 50,
            CodecProfileLevel.AVCLevel42 to 42,
            CodecProfileLevel.AVCLevel41 to 41,
            CodecProfileLevel.AVCLevel4 to 40,
            CodecProfileLevel.AVCLevel32 to 32,
            CodecProfileLevel.AVCLevel31 to 31,
            CodecProfileLevel.AVCLevel3 to 30,
            CodecProfileLevel.AVCLevel22 to 22,
            CodecProfileLevel.AVCLevel21 to 21,
            CodecProfileLevel.AVCLevel2 to 20,
            CodecProfileLevel.AVCLevel13 to 13,
            CodecProfileLevel.AVCLevel12 to 12,
            CodecProfileLevel.AVCLevel11 to 11,
            CodecProfileLevel.AVCLevel1 to 10,
            CodecProfileLevel.AVCLevel1b to 9,
        )

    data class HardwareDecoderInfo(
        val name: String,
        val mimeType: String,
        val maxWidth: Int,
        val maxHeight: Int,
        val rawMaxHeight: Int,
        val maxLevel: Int?,
        val supports10Bit: Boolean,
        val supportsHdr10: Boolean,
    )

    data class VideoCodecCapability(
        val jellyfinCodec: String,
        val mimeType: String,
        val decoders: List<HardwareDecoderInfo>,
        val maxWidth: Int,
        val maxHeight: Int,
        val maxLevel: Int?,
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

            val supportedTypes = info.supportedTypes
            for (supportedType in supportedTypes) {
                val (jellyfinCodec, canonicalMimeType) =
                    TRACKED_CODECS_BY_MIME[supportedType.lowercase(Locale.ROOT)] ?: continue

                val capabilities =
                    try {
                        info.getCapabilitiesForType(supportedType)
                    } catch (e: Exception) {
                        Timber.tag(TAG)
                            .w(
                                e,
                                "Failed reading capabilities for %s (%s)",
                                info.name,
                                supportedType,
                            )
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
                val rawMaxWidth = videoCaps.supportedWidths.upper
                val rawMaxHeight = videoCaps.supportedHeights.upper
                val widthAlignment = videoCaps.widthAlignment.coerceAtLeast(1)
                val alignedMaxWidth = (rawMaxWidth / widthAlignment) * widthAlignment
                val maxHeightAtMaxWidth =
                    if (alignedMaxWidth > 0) {
                        runCatching { videoCaps.getSupportedHeightsFor(alignedMaxWidth).upper }
                            .getOrDefault(rawMaxHeight)
                    } else {
                        rawMaxHeight
                    }
                val rawEffectiveMaxHeight = minOf(rawMaxHeight, maxHeightAtMaxWidth)
                if (rawMaxWidth <= 0 || rawEffectiveMaxHeight <= 0) {
                    Timber.tag(TAG)
                        .w(
                            "Skipping HW decoder %s (%s) with invalid resolution %dx%d",
                            info.name,
                            canonicalMimeType,
                            rawMaxWidth,
                            rawEffectiveMaxHeight,
                        )
                    continue
                }
                val performancePoints = runCatching {
                    videoCaps.supportedPerformancePoints
                }
                    .getOrNull()
                    .orEmpty()
                val (maxWidth, effectiveMaxHeight) =
                    resolvePlayableResolution(
                        videoCaps = videoCaps,
                        performancePoints = performancePoints,
                        rawMaxWidth = rawMaxWidth,
                        rawMaxHeight = rawMaxHeight,
                        rawEffectiveMaxHeight = rawEffectiveMaxHeight,
                    )
                val maxLevel = detectMaxLevel(canonicalMimeType, capabilities.profileLevels)
                val (supports10Bit, supportsHdr10) =
                    detectProfileSupport(canonicalMimeType, capabilities.profileLevels)

                val decoderInfo =
                    HardwareDecoderInfo(
                        name = info.name,
                        mimeType = canonicalMimeType,
                        maxWidth = maxWidth,
                        maxHeight = effectiveMaxHeight,
                        rawMaxHeight = rawMaxHeight,
                        maxLevel = maxLevel,
                        supports10Bit = supports10Bit,
                        supportsHdr10 = supportsHdr10,
                    )

                decodersByCodec.getOrPut(jellyfinCodec) { mutableListOf() }.add(decoderInfo)
                Timber.tag(TAG)
                    .i(
                        "Detected HW decoder: name=%s codec=%s mime=%s playable=%dx%d (raw=%dx%d, rawMaxH=%d) maxLevel=%s 10bit=%s hdr10=%s perfPoints=%s",
                        decoderInfo.name,
                        jellyfinCodec,
                        canonicalMimeType,
                        decoderInfo.maxWidth,
                        decoderInfo.maxHeight,
                        rawMaxWidth,
                        rawEffectiveMaxHeight,
                        decoderInfo.rawMaxHeight,
                        decoderInfo.maxLevel,
                        decoderInfo.supports10Bit,
                        decoderInfo.supportsHdr10,
                        performancePoints,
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
            val bestByResolution =
                decoders.maxWith(
                    compareBy<HardwareDecoderInfo> { it.maxWidth.toLong() * it.maxHeight.toLong() }
                        .thenBy { it.maxWidth }
                        .thenBy { it.maxHeight },
                )
            val maxLevel = decoders.mapNotNull { it.maxLevel }.maxOrNull()
            val capability =
                VideoCodecCapability(
                    jellyfinCodec = jellyfinCodec,
                    mimeType = mimeType,
                    decoders = decoders,
                    maxWidth = bestByResolution.maxWidth,
                    maxHeight = bestByResolution.maxHeight,
                    maxLevel = maxLevel,
                    supports10Bit = decoders.any { it.supports10Bit },
                    supportsHdr10 = decoders.any { it.supportsHdr10 },
                )
            result[jellyfinCodec] = capability
            Timber.tag(TAG)
                .i(
                    "HW capability summary: codec=%s decoders=%s max=%dx%d maxLevel=%s 10bit=%s hdr10=%s",
                    jellyfinCodec,
                    decoders.map { it.name },
                    capability.maxWidth,
                    capability.maxHeight,
                    capability.maxLevel,
                    capability.supports10Bit,
                    capability.supportsHdr10,
                )
        }
        return result
    }

    private fun resolvePlayableResolution(
        videoCaps: MediaCodecInfo.VideoCapabilities,
        performancePoints: List<MediaCodecInfo.VideoCapabilities.PerformancePoint>,
        rawMaxWidth: Int,
        rawMaxHeight: Int,
        rawEffectiveMaxHeight: Int,
    ): Pair<Int, Int> {
        val widthAlignment = videoCaps.widthAlignment.coerceAtLeast(1)
        val heightAlignment = videoCaps.heightAlignment.coerceAtLeast(1)

        fun isPlayableAtCinemaRate(
            width: Int,
            height: Int,
            checkPerformancePoints: Boolean,
        ): Boolean {
            if (width <= 0 || height <= 0) return false
            val checkWidth = alignDimensionForCheck(width, widthAlignment, rawMaxWidth)
            val checkHeight = alignDimensionForCheck(height, heightAlignment, rawMaxHeight)
            val sizeAndRateOk = runCatching {
                videoCaps.areSizeAndRateSupported(
                    checkWidth,
                    checkHeight,
                    MIN_CINEMA_FPS.toDouble(),
                )
            }
                .getOrDefault(false)
            if (!sizeAndRateOk) return false
            if (checkPerformancePoints && performancePoints.isNotEmpty()) {
                val target =
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, MIN_CINEMA_FPS)
                if (performancePoints.none { it.covers(target) }) return false
            }
            return true
        }

        fun findBestPlayable(checkPerformancePoints: Boolean): Pair<Int, Int>? {
            val bestTier = STANDARD_RESOLUTION_TIERS.firstOrNull { (tierWidth, tierHeight) ->
                tierWidth <= rawMaxWidth &&
                    tierHeight <= rawMaxHeight &&
                    isPlayableAtCinemaRate(tierWidth, tierHeight, checkPerformancePoints)
            }

            val rawPlayable =
                isPlayableAtCinemaRate(rawMaxWidth, rawEffectiveMaxHeight, checkPerformancePoints)
            if (
                rawPlayable &&
                    (bestTier == null ||
                        (rawMaxWidth >= bestTier.first && rawEffectiveMaxHeight >= bestTier.second))
            ) {
                return rawMaxWidth to rawEffectiveMaxHeight
            }
            return bestTier
        }

        findBestPlayable(checkPerformancePoints = true)?.let {
            return it
        }

        if (performancePoints.isNotEmpty()) {
            findBestPlayable(checkPerformancePoints = false)?.let { fallback ->
                Timber.tag(TAG)
                    .w(
                        "PerformancePoints %s did not cover any standard tier for raw=%dx%d; falling back to size/rate resolution %dx%d",
                        performancePoints,
                        rawMaxWidth,
                        rawMaxHeight,
                        fallback.first,
                        fallback.second,
                    )
                return fallback
            }
        }

        Timber.tag(TAG)
            .w(
                "No resolution passed %dfps capability check for raw=%dx%d (effective=%dx%d); keeping raw effective limit",
                MIN_CINEMA_FPS,
                rawMaxWidth,
                rawMaxHeight,
                rawMaxWidth,
                rawEffectiveMaxHeight,
            )
        return rawMaxWidth to rawEffectiveMaxHeight
    }

    private fun alignDimensionForCheck(dimension: Int, alignment: Int, maxDimension: Int): Int {
        if (alignment <= 1 || dimension % alignment == 0) return dimension
        val alignedUp = ((dimension + alignment - 1) / alignment) * alignment
        if (alignedUp <= maxDimension) return alignedUp
        val alignedDown = (dimension / alignment) * alignment
        return if (alignedDown > 0) alignedDown else dimension
    }

    private fun detectMaxLevel(
        mimeType: String,
        profileLevels: Array<CodecProfileLevel>?,
    ): Int? {
        if (profileLevels.isNullOrEmpty()) return null
        val levelMap =
            when (mimeType) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> HEVC_LEVEL_MAP
                MediaFormat.MIMETYPE_VIDEO_AVC -> AVC_LEVEL_MAP
                else -> return null
            }
        val highestPossibleLevel = levelMap.first().second
        var maxLevel: Int? = null
        for (profileLevel in profileLevels) {
            for ((mask, jellyfinLevel) in levelMap) {
                if ((profileLevel.level and mask) != 0) {
                    if (maxLevel == null || jellyfinLevel > maxLevel) {
                        maxLevel = jellyfinLevel
                    }
                    break
                }
            }
            if (maxLevel == highestPossibleLevel) break
        }
        return maxLevel
    }

    private fun isHardwareDecoder(info: MediaCodecInfo): Boolean {
        return !info.isAlias && info.isHardwareAccelerated && !info.isSoftwareOnly
    }

    private fun detectProfileSupport(
        mimeType: String,
        profileLevels: Array<CodecProfileLevel>?,
    ): Pair<Boolean, Boolean> {
        if (profileLevels.isNullOrEmpty()) return false to false
        return when (mimeType) {
            MediaFormat.MIMETYPE_VIDEO_HEVC ->
                profileLevels.any { it.profile in HEVC_10BIT_PROFILES } to
                    profileLevels.any { it.profile in HEVC_HDR10_PROFILES }
            MediaFormat.MIMETYPE_VIDEO_AVC ->
                profileLevels.any { it.profile == CodecProfileLevel.AVCProfileHigh10 } to false
            MediaFormat.MIMETYPE_VIDEO_VP9 ->
                profileLevels.any { it.profile in VP9_10BIT_PROFILES } to
                    profileLevels.any { it.profile in VP9_HDR10_PROFILES }
            MediaFormat.MIMETYPE_VIDEO_AV1 ->
                profileLevels.any { it.profile in AV1_10BIT_PROFILES } to
                    profileLevels.any { it.profile in AV1_HDR10_PROFILES }
            else -> false to false
        }
    }
}
