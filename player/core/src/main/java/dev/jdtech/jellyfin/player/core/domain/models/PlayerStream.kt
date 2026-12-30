package dev.jdtech.jellyfin.player.core.domain.models

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class PlayerStream(
    val index: Int?,
    val type: PlayerStreamType,
    val title: String,
    val displayTitle: String?,
    val language: String,
    val codec: String,
    val isExternal: Boolean,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
) : Parcelable

enum class PlayerStreamType {
    AUDIO,
    SUBTITLE,
}
