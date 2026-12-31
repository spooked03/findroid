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
 * Builds Jellyfin [DeviceProfile] instances for playback info requests: either the legacy static
 * direct-play-all profile or a dynamic profile derived from [HardwareCodecCapabilities] and user
 * transcoding preferences.
 */
object DeviceProfileBuilder {
    private const val TAG = "DeviceProfileBuilder"

    const val DEFAULT_MAX_BITRATE = 1_000_000_000
    const val CODEC_AUTO = "auto"
    const val CODEC_H264 = "h264"
    const val CODEC_HEVC = "hevc"
    const val RESOLUTION_AUTO = "auto"
    const val RESOLUTION_1080P = "1080"
    const val RESOLUTION_720P = "720"

    private const val DIRECT_PLAY_CONTAINERS = "mkv,mp4,m4v,mov,webm,ts,mpegts,avi,flv,ogg,ogv"
    private const val DIRECT_PLAY_AUDIO_CODECS =
        "aac,mp3,mp2,ac3,eac3,flac,opus,vorbis,dts,truehd,pcm_s16le,pcm_s24le,pcm_s32le,alac"
    private const val TRANSCODE_AUDIO_CODECS = "aac,opus,ac3,eac3,mp3,flac"

    data class TranscodingConfig(
        val transcodeCodec: String = CODEC_AUTO,
        val maxBitrate: Int = DEFAULT_MAX_BITRATE,
        val maxResolution: String = RESOLUTION_AUTO,
    )

    fun buildDirectPlayAllProfile(): DeviceProfile {
        return DeviceProfile(
            name = "Direct play all",
            maxStaticBitrate = DEFAULT_MAX_BITRATE,
            maxStreamingBitrate = DEFAULT_MAX_BITRATE,
            codecProfiles = emptyList(),
            containerProfiles = emptyList(),
            directPlayProfiles = emptyList(),
            transcodingProfiles = emptyList(),
            subtitleProfiles =
                listOf(
                    SubtitleProfile("srt", SubtitleDeliveryMethod.EXTERNAL),
                    SubtitleProfile("ass", SubtitleDeliveryMethod.EXTERNAL),
                ),
        )
    }

    fun buildDynamicProfile(config: TranscodingConfig = TranscodingConfig()): DeviceProfile {
        val capabilities = HardwareCodecCapabilities.getCapabilities()

        if (capabilities.isEmpty()) {
            Timber.tag(TAG)
                .w(
                    "No hardware video decoders detected; falling back to static Direct play all profile",
                )
            return buildDirectPlayAllProfile()
        }

        val effectiveBitrate = config.maxBitrate.takeIf { it > 0 } ?: DEFAULT_MAX_BITRATE
        val resolutionCap: Pair<Int, Int>? =
            when (config.maxResolution) {
                RESOLUTION_1080P -> 1920 to 1080
                RESOLUTION_720P -> 1280 to 720
                else -> null
            }

        val hwVideoCodecs = listOf("h264", "hevc", "vp9", "av1").filter { it in capabilities }
        val directPlayVideoCodecs =
            (hwVideoCodecs + listOf("vp8", "mpeg4", "mpeg2video")).distinct().joinToString(",")

        val hasHwHevc = "hevc" in capabilities
        val transcodeVideoCodecs =
            when (config.transcodeCodec) {
                CODEC_H264 -> "h264"
                CODEC_HEVC -> if (hasHwHevc) "hevc" else "h264"
                else -> if (hasHwHevc) "hevc,h264" else "h264"
            }

        val codecProfiles =
            capabilities.values.map { cap ->
                val maxWidth = resolutionCap?.let { minOf(cap.maxWidth, it.first) } ?: cap.maxWidth
                val maxHeight =
                    resolutionCap?.let { minOf(cap.maxHeight, it.second) } ?: cap.maxHeight

                val conditions = buildList {
                    add(
                        ProfileCondition(
                            condition = ProfileConditionType.LESS_THAN_EQUAL,
                            property = ProfileConditionValue.WIDTH,
                            value = maxWidth.toString(),
                            isRequired = false,
                        ),
                    )
                    add(
                        ProfileCondition(
                            condition = ProfileConditionType.LESS_THAN_EQUAL,
                            property = ProfileConditionValue.HEIGHT,
                            value = maxHeight.toString(),
                            isRequired = false,
                        ),
                    )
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
                        "Dynamic CodecProfile: codec=%s maxWidth<=%d maxHeight<=%d (hwMax=%dx%d, resCap=%s) bitDepthCap=%s (decoders=%s)",
                        cap.jellyfinCodec,
                        maxWidth,
                        maxHeight,
                        cap.maxWidth,
                        cap.maxHeight,
                        config.maxResolution,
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
                TranscodingProfile(
                    container = "mp4",
                    type = DlnaProfileType.VIDEO,
                    videoCodec = transcodeVideoCodecs,
                    audioCodec = TRANSCODE_AUDIO_CODECS,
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
                ),
            )

        val subtitleProfiles =
            listOf(
                SubtitleProfile("srt", SubtitleDeliveryMethod.EXTERNAL),
                SubtitleProfile("ass", SubtitleDeliveryMethod.EXTERNAL),
                SubtitleProfile("vtt", SubtitleDeliveryMethod.EXTERNAL),
                SubtitleProfile("subrip", SubtitleDeliveryMethod.EXTERNAL),
                SubtitleProfile("pgssub", SubtitleDeliveryMethod.ENCODE),
                SubtitleProfile("dvdsub", SubtitleDeliveryMethod.ENCODE),
            )

        Timber.tag(TAG)
            .i(
                "Built dynamic DeviceProfile: directPlayVideoCodecs=[%s] codecProfiles=%d " +
                    "transcoding=hls/mp4/%s maxBitrate=%d maxResolution=%s",
                directPlayVideoCodecs,
                codecProfiles.size,
                transcodeVideoCodecs,
                effectiveBitrate,
                config.maxResolution,
            )

        return DeviceProfile(
            name = "Findroid Android (Dynamic)",
            maxStaticBitrate = effectiveBitrate,
            maxStreamingBitrate = effectiveBitrate,
            codecProfiles = codecProfiles,
            containerProfiles = emptyList(),
            directPlayProfiles = directPlayProfiles,
            transcodingProfiles = transcodingProfiles,
            subtitleProfiles = subtitleProfiles,
        )
    }
}
