package dev.jdtech.jellyfin.media

import org.jellyfin.sdk.model.api.CodecProfile
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.DirectPlayProfile
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.EncodingContext
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.ProfileCondition
import org.jellyfin.sdk.model.api.ProfileConditionType
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.SubtitleProfile
import org.jellyfin.sdk.model.api.TranscodeSeekInfo
import org.jellyfin.sdk.model.api.TranscodingProfile
import timber.log.Timber

/**
 * Builds Jellyfin [DeviceProfile] instances for playback info requests: either a direct-play-all
 * profile (used for downloads and fallback) or a dynamic profile derived from
 * [HardwareCodecCapabilities] so unsupported videos are automatically transcoded by the server.
 */
object DeviceProfileBuilder {
    private const val TAG = "DeviceProfileBuilder"
    const val DEFAULT_MAX_BITRATE = 1_000_000_000

    private const val DIRECT_PLAY_CONTAINERS = "mkv,mp4,m4v,mov,webm,ts,mpegts,avi,flv,ogg,ogv"
    private const val DIRECT_PLAY_AUDIO_CODECS =
        "aac,mp3,mp2,ac3,eac3,flac,opus,vorbis,dts,dca,truehd,mlp,pcm_u8,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_f32le,alac"
    private const val TRANSCODE_AUDIO_CODECS = "aac,opus,ac3,eac3,mp3,flac"
    private const val FALLBACK_TRANSCODE_AUDIO_CODECS = "aac"
    private const val FALLBACK_MAX_WIDTH = 1920
    private const val FALLBACK_MAX_HEIGHT = 1080
    private const val FALLBACK_MAX_H264_LEVEL = 42
    private const val FALLBACK_H264_PROFILES = "high|main|baseline|constrained baseline"

    private val EMBEDDED_SUBTITLE_FORMATS =
        listOf(
            "srt",
            "subrip",
            "ass",
            "ssa",
            "vtt",
            "webvtt",
            "pgssub",
            "dvdsub",
            "dvbsub",
            "mov_text",
            "tx3g",
            "ttml",
            "sub",
        )
    private val EXTERNAL_SUBTITLE_FORMATS = listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt")
    private val ENCODE_SUBTITLE_FORMATS = listOf("pgssub", "dvdsub", "dvbsub")

    private val cachedDirectPlayAllProfile: DeviceProfile by lazy {
        DeviceProfile(
            name = "Direct play all",
            maxStaticBitrate = DEFAULT_MAX_BITRATE,
            maxStreamingBitrate = DEFAULT_MAX_BITRATE,
            codecProfiles = emptyList(),
            containerProfiles = emptyList(),
            directPlayProfiles = emptyList(),
            transcodingProfiles = emptyList(),
            subtitleProfiles =
                EXTERNAL_SUBTITLE_FORMATS.map {
                    SubtitleProfile(it, SubtitleDeliveryMethod.EXTERNAL)
                },
        )
    }

    private val cachedDynamicProfile: DeviceProfile by lazy { createDynamicProfile() }

    private val cachedForcedTranscodeProfile: DeviceProfile by lazy {
        createForcedTranscodeProfile()
    }

    fun buildDirectPlayAllProfile(): DeviceProfile = cachedDirectPlayAllProfile

    fun buildDynamicProfile(): DeviceProfile = cachedDynamicProfile

    fun buildForcedTranscodeProfile(): DeviceProfile = cachedForcedTranscodeProfile

    private fun buildHlsTranscodingProfile(
        videoCodec: String,
        audioCodec: String,
    ): TranscodingProfile {
        return TranscodingProfile(
            container = "mp4",
            type = DlnaProfileType.VIDEO,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            protocol = MediaStreamProtocol.HLS,
            context = EncodingContext.STREAMING,
            enableMpegtsM2TsMode = false,
            transcodeSeekInfo = TranscodeSeekInfo.AUTO,
            copyTimestamps = false,
            enableSubtitlesInManifest = false,
            minSegments = 1,
            segmentLength = 6,
            breakOnNonKeyFrames = true,
            conditions = emptyList(),
        )
    }

    private fun createForcedTranscodeProfile(): DeviceProfile {
        val h264Cap = HardwareCodecCapabilities.getCapabilities()["h264"]
        val maxWidth = minOf(h264Cap?.maxWidth ?: FALLBACK_MAX_WIDTH, FALLBACK_MAX_WIDTH)
        val maxHeight = minOf(h264Cap?.maxHeight ?: FALLBACK_MAX_HEIGHT, FALLBACK_MAX_HEIGHT)
        val maxLevel = minOf(h264Cap?.maxLevel ?: FALLBACK_MAX_H264_LEVEL, FALLBACK_MAX_H264_LEVEL)

        Timber.tag(TAG)
            .i(
                "Built forced transcode DeviceProfile: h264 maxWidth<=%d maxHeight<=%d maxLevel<=%d bitDepth<=8 audio=%s",
                maxWidth,
                maxHeight,
                maxLevel,
                FALLBACK_TRANSCODE_AUDIO_CODECS,
            )

        return DeviceProfile(
            name = "Findroid Android (Fallback Transcode)",
            maxStaticBitrate = DEFAULT_MAX_BITRATE,
            maxStreamingBitrate = DEFAULT_MAX_BITRATE,
            codecProfiles =
                listOf(
                    CodecProfile(
                        type = CodecType.VIDEO,
                        codec = "h264",
                        conditions =
                            listOf(
                                ProfileCondition(
                                    condition = ProfileConditionType.LESS_THAN_EQUAL,
                                    property = ProfileConditionValue.WIDTH,
                                    value = maxWidth.toString(),
                                    isRequired = false,
                                ),
                                ProfileCondition(
                                    condition = ProfileConditionType.LESS_THAN_EQUAL,
                                    property = ProfileConditionValue.HEIGHT,
                                    value = maxHeight.toString(),
                                    isRequired = false,
                                ),
                                ProfileCondition(
                                    condition = ProfileConditionType.LESS_THAN_EQUAL,
                                    property = ProfileConditionValue.VIDEO_LEVEL,
                                    value = maxLevel.toString(),
                                    isRequired = false,
                                ),
                                ProfileCondition(
                                    condition = ProfileConditionType.LESS_THAN_EQUAL,
                                    property = ProfileConditionValue.VIDEO_BIT_DEPTH,
                                    value = "8",
                                    isRequired = false,
                                ),
                                ProfileCondition(
                                    condition = ProfileConditionType.EQUALS_ANY,
                                    property = ProfileConditionValue.VIDEO_PROFILE,
                                    value = FALLBACK_H264_PROFILES,
                                    isRequired = false,
                                ),
                            ),
                        applyConditions = emptyList(),
                    ),
                ),
            containerProfiles = emptyList(),
            directPlayProfiles = emptyList(),
            transcodingProfiles =
                listOf(
                    buildHlsTranscodingProfile(
                        videoCodec = "h264",
                        audioCodec = FALLBACK_TRANSCODE_AUDIO_CODECS,
                    ),
                ),
            subtitleProfiles =
                buildList {
                    EXTERNAL_SUBTITLE_FORMATS.forEach {
                        add(SubtitleProfile(it, SubtitleDeliveryMethod.EXTERNAL))
                    }
                    ENCODE_SUBTITLE_FORMATS.forEach {
                        add(SubtitleProfile(it, SubtitleDeliveryMethod.ENCODE))
                    }
                },
        )
    }

    private fun createDynamicProfile(): DeviceProfile {
        val capabilities = HardwareCodecCapabilities.getCapabilities()

        if (capabilities.isEmpty()) {
            Timber.tag(TAG)
                .w(
                    "No hardware video decoders detected; falling back to static Direct play all profile",
                )
            return cachedDirectPlayAllProfile
        }

        val hwVideoCodecs = listOf("h264", "hevc", "vp9", "av1").filter { it in capabilities }
        val directPlayVideoCodecs =
            (hwVideoCodecs + listOf("vp8", "mpeg4", "mpeg2video")).distinct().joinToString(",")
        val transcodeVideoCodecs = buildList {
            if ("hevc" in capabilities) add("hevc")
            add("h264")
            if ("av1" in capabilities) add("av1")
        }
            .joinToString(",")

        val codecProfiles =
            capabilities.values.map { cap ->
                val conditions = buildList {
                    add(
                        ProfileCondition(
                            condition = ProfileConditionType.LESS_THAN_EQUAL,
                            property = ProfileConditionValue.WIDTH,
                            value = cap.maxWidth.toString(),
                            isRequired = false,
                        ),
                    )
                    add(
                        ProfileCondition(
                            condition = ProfileConditionType.LESS_THAN_EQUAL,
                            property = ProfileConditionValue.HEIGHT,
                            value = cap.maxHeight.toString(),
                            isRequired = false,
                        ),
                    )
                    if (cap.maxLevel != null) {
                        add(
                            ProfileCondition(
                                condition = ProfileConditionType.LESS_THAN_EQUAL,
                                property = ProfileConditionValue.VIDEO_LEVEL,
                                value = cap.maxLevel.toString(),
                                isRequired = false,
                            ),
                        )
                    }
                    if (!cap.supports10Bit) {
                        add(
                            ProfileCondition(
                                condition = ProfileConditionType.LESS_THAN_EQUAL,
                                property = ProfileConditionValue.VIDEO_BIT_DEPTH,
                                value = "8",
                                isRequired = false,
                            ),
                        )
                    }
                }

                Timber.tag(TAG)
                    .i(
                        "Dynamic CodecProfile: codec=%s maxWidth<=%d maxHeight<=%d maxLevel<=%s bitDepthCap=%s (decoders=%s)",
                        cap.jellyfinCodec,
                        cap.maxWidth,
                        cap.maxHeight,
                        cap.maxLevel,
                        if (cap.supports10Bit) "10bit+" else "8bit",
                        cap.decoders.map { it.name },
                    )

                CodecProfile(
                    type = CodecType.VIDEO,
                    codec = cap.jellyfinCodec,
                    conditions = conditions,
                    applyConditions = emptyList(),
                )
            }

        val directPlayProfiles =
            listOf(
                DirectPlayProfile(
                    type = DlnaProfileType.VIDEO,
                    container = DIRECT_PLAY_CONTAINERS,
                    videoCodec = directPlayVideoCodecs,
                    audioCodec = DIRECT_PLAY_AUDIO_CODECS,
                ),
            )

        val transcodingProfiles =
            listOf(
                buildHlsTranscodingProfile(
                    videoCodec = transcodeVideoCodecs,
                    audioCodec = TRANSCODE_AUDIO_CODECS,
                ),
            )

        val subtitleProfiles = buildList {
            EMBEDDED_SUBTITLE_FORMATS.forEach {
                add(SubtitleProfile(it, SubtitleDeliveryMethod.EMBED))
            }
            EXTERNAL_SUBTITLE_FORMATS.forEach {
                add(SubtitleProfile(it, SubtitleDeliveryMethod.EXTERNAL))
            }
            ENCODE_SUBTITLE_FORMATS.forEach {
                add(SubtitleProfile(it, SubtitleDeliveryMethod.ENCODE))
            }
        }

        Timber.tag(TAG)
            .i(
                "Built dynamic DeviceProfile: directPlayVideoCodecs=[%s] codecProfiles=%d transcoding=hls/mp4/%s",
                directPlayVideoCodecs,
                codecProfiles.size,
                transcodeVideoCodecs,
            )

        return DeviceProfile(
            name = "Findroid Android (Dynamic)",
            maxStaticBitrate = DEFAULT_MAX_BITRATE,
            maxStreamingBitrate = DEFAULT_MAX_BITRATE,
            codecProfiles = codecProfiles,
            containerProfiles = emptyList(),
            directPlayProfiles = directPlayProfiles,
            transcodingProfiles = transcodingProfiles,
            subtitleProfiles = subtitleProfiles,
        )
    }
}
