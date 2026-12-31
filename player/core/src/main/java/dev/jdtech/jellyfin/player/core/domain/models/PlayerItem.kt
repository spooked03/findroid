package dev.jdtech.jellyfin.player.core.domain.models

import android.os.Parcelable
import java.util.UUID
import kotlinx.parcelize.Parcelize

@Parcelize
data class PlayerItem(
    val name: String,
    val itemId: UUID,
    val seriesId: UUID? = null,
    val mediaSourceId: String,
    val playbackPosition: Long,
    val mediaSourceUri: String = "",
    val parentIndexNumber: Int? = null,
    val indexNumber: Int? = null,
    val indexNumberEnd: Int? = null,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val chapters: List<PlayerChapter> = emptyList(),
    val trickplayInfo: TrickplayInfo? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val videoCodec: String? = null,
    val videoFrameRate: Float? = null,
    val videoBitDepth: Int? = null,
    val isHdr: Boolean = false,
    val isTranscoding: Boolean = false,
    val defaultAudioStreamIndex: Int? = null,
    val defaultSubtitleStreamIndex: Int? = null,
    val hasServerDefaults: Boolean = false,
    val audioStreams: List<PlayerStream> = emptyList(),
    val subtitleStreams: List<PlayerStream> = emptyList(),
) : Parcelable
