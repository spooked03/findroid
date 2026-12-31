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
 * direct-play-all profile or a dynamic profile derived from [HardwareCodecCapabilities].
 */
object DeviceProfileBuilder {
    private const val TAG = "DeviceProfileBuilder"
    private const val MAX_BITRATE = 1_000_000_000

    private const val DIRECT_PLAY_CONTAINERS = "mkv,mp4,m4v,mov,webm,ts,mpegts,avi,flv,ogg,ogv"
    private const val DIRECT_PLAY_AUDIO_CODECS =
        "aac,mp3,mp2,ac3,eac3,flac,opus,vorbis,dts,truehd,pcm_s16le,pcm_s24le,pcm_s32le,alac"
    private const val TRANSCODE_AUDIO_CODECS = "aac,mp3,ac3,eac3,opus,flac"

    fun buildDirectPlayAllProfile(): DeviceProfile {
        return DeviceProfile(
            name = "Direct play all",
            maxStaticBitrate = MAX_BITRATE,
            maxStreamingBitrate = MAX_BITRATE,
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

    fun buildDynamicProfile(): DeviceProfile {
        val capabilities = HardwareCodecCapabilities.getCapabilities()

        if (capabilities.isEmpty()) {
            Timber.tag(TAG)
                .w(
                    "No hardware video decoders detected; falling back to static Direct play all profile",
                )
            return buildDirectPlayAllProfile()
        }

        val hwVideoCodecs = listOf("h264", "hevc", "vp9", "av1").filter { it in capabilities }
        val directPlayVideoCodecs =
            (hwVideoCodecs + listOf("vp8", "mpeg4", "mpeg2video")).distinct().joinToString(",")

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
                        "Dynamic CodecProfile: codec=%s maxWidth<=%d maxHeight<=%d bitDepthCap=%s (decoders=%s)",
                        cap.jellyfinCodec,
                        cap.maxWidth,
                        cap.maxHeight,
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
                    container = "ts",
                    type = DlnaProfileType.VIDEO,
                    videoCodec = "h264",
                    audioCodec = TRANSCODE_AUDIO_CODECS,
                    protocol = MediaStreamProtocol.HLS,
                    context = EncodingContext.STREAMING,
                    enableMpegtsM2TsMode = false,
                    transcodeSeekInfo = TranscodeSeekInfo.AUTO,
                    copyTimestamps = false,
                    enableSubtitlesInManifest = false,
                    minSegments = 2,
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
                "Built dynamic DeviceProfile: directPlayVideoCodecs=[%s] codecProfiles=%d transcoding=hls/ts/h264",
                directPlayVideoCodecs,
                codecProfiles.size,
            )

        return DeviceProfile(
            name = "Findroid Android (Dynamic)",
            maxStaticBitrate = MAX_BITRATE,
            maxStreamingBitrate = MAX_BITRATE,
            codecProfiles = codecProfiles,
            containerProfiles = emptyList(),
            directPlayProfiles = directPlayProfiles,
            transcodingProfiles = transcodingProfiles,
            subtitleProfiles = subtitleProfiles,
        )
    }
}
