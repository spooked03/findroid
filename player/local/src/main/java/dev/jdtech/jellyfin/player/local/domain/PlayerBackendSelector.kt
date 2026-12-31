package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem

object PlayerBackendSelector {
    const val BACKEND_AUTO = "auto"
    const val BACKEND_EXOPLAYER = "exoplayer"
    const val BACKEND_MPV = "mpv"

    private const val MAX_MPV_WIDTH = 1920
    private const val MAX_MPV_HEIGHT = 1080

    fun selectBackend(configuredBackend: String, item: PlayerItem): String {
        return when (configuredBackend) {
            BACKEND_AUTO -> {
                if (item.isTranscoding) {
                    return BACKEND_EXOPLAYER
                }
                val isHighRes =
                    (item.videoWidth ?: 0) > MAX_MPV_WIDTH ||
                        (item.videoHeight ?: 0) > MAX_MPV_HEIGHT
                if (item.isHdr || isHighRes) {
                    BACKEND_EXOPLAYER
                } else {
                    BACKEND_MPV
                }
            }
            BACKEND_EXOPLAYER,
            BACKEND_MPV -> configuredBackend
            else -> throw RuntimeException("$configuredBackend is not a valid player backend")
        }
    }
}
