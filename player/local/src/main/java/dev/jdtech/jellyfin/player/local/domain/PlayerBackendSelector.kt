package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.media.HardwareCodecCapabilities
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import timber.log.Timber

data class BackendSelection(
    val backend: String,
    val useMpvSoftwareFallback: Boolean = false,
    val reason: String,
)

object PlayerBackendSelector {
    private const val TAG = "PlayerBackendSelector"

    const val BACKEND_AUTO = "auto"
    const val BACKEND_EXOPLAYER = "exoplayer"
    const val BACKEND_MPV = "mpv"

    private const val MAX_MPV_WIDTH = 1920
    private const val MAX_MPV_HEIGHT = 1080

    fun selectBackend(configuredBackend: String, item: PlayerItem): BackendSelection {
        val selection =
            when (configuredBackend) {
                BACKEND_AUTO -> selectAutoBackend(item)
                BACKEND_EXOPLAYER,
                BACKEND_MPV ->
                    BackendSelection(
                        backend = configuredBackend,
                        useMpvSoftwareFallback = false,
                        reason = "configured backend=$configuredBackend",
                    )
                else -> throw RuntimeException("$configuredBackend is not a valid player backend")
            }

        Timber.tag(TAG)
            .i(
                "Selected backend=%s (mpvSwFallback=%s) for '%s' " +
                    "[codec=%s, %sx%s@%sfps, bitDepth=%s, hdr=%s, transcoding=%s]: %s",
                selection.backend,
                selection.useMpvSoftwareFallback,
                item.name,
                item.videoCodec,
                item.videoWidth,
                item.videoHeight,
                item.videoFrameRate,
                item.videoBitDepth,
                item.isHdr,
                item.isTranscoding,
                selection.reason,
            )

        return selection
    }

    private fun selectAutoBackend(item: PlayerItem): BackendSelection {
        if (item.isTranscoding) {
            return BackendSelection(
                backend = BACKEND_EXOPLAYER,
                useMpvSoftwareFallback = false,
                reason = "stream is transcoded by server; using ExoPlayer for HLS playback",
            )
        }

        val hwSupport =
            HardwareCodecCapabilities.checkVideoSupport(
                codec = item.videoCodec,
                width = item.videoWidth,
                height = item.videoHeight,
                frameRate = item.videoFrameRate,
                bitDepth = item.videoBitDepth,
            )

        if (!hwSupport.supported) {
            return BackendSelection(
                backend = BACKEND_MPV,
                useMpvSoftwareFallback = true,
                reason =
                    "direct play unsupported by hardware (${hwSupport.reason}); " +
                        "falling back to mpv software decoding (hwdec=no, tone-mapping=bt.2390)",
            )
        }

        val isHighRes =
            (item.videoWidth ?: 0) > MAX_MPV_WIDTH || (item.videoHeight ?: 0) > MAX_MPV_HEIGHT

        return if (item.isHdr || isHighRes) {
            BackendSelection(
                backend = BACKEND_EXOPLAYER,
                useMpvSoftwareFallback = false,
                reason = "HDR/high-res direct play supported by hardware (${hwSupport.reason})",
            )
        } else {
            BackendSelection(
                backend = BACKEND_MPV,
                useMpvSoftwareFallback = false,
                reason = "SDR <=1080p direct play (${hwSupport.reason})",
            )
        }
    }
}
