package dev.jdtech.jellyfin.player.local.domain

import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.models.FindroidChapter
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.FindroidSources
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerStream
import dev.jdtech.jellyfin.player.core.domain.models.PlayerStreamType
import dev.jdtech.jellyfin.player.core.domain.models.TrickplayInfo
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.VideoRangeType
import timber.log.Timber

class PlaylistManager @Inject internal constructor(private val repository: JellyfinRepository) {
    private var startItem: FindroidItem? = null
    private var items: List<FindroidItem> = emptyList()
    private val cachedPlayerItems: MutableMap<UUID, PlayerItem> = mutableMapOf()
    private val loadedItemIds: MutableSet<UUID> = mutableSetOf()
    private val forcedTranscodeItemIds: MutableSet<UUID> = mutableSetOf()
    var currentItemIndex: Int = 0

    suspend fun getInitialItem(
        itemId: UUID,
        itemKind: BaseItemKind,
        mediaSourceIndex: Int? = null,
        startFromBeginning: Boolean = false,
    ): PlayerItem? {
        Timber.d("Retrieving initial player item")

        val initialItem =
            when (itemKind) {
                BaseItemKind.MOVIE -> {
                    val movie = repository.getMovie(itemId)

                    items = listOf(movie)
                    movie
                }
                BaseItemKind.SERIES -> {
                    val nextUpEpisode = repository.getNextUp(itemId).firstOrNull()

                    val season =
                        if (nextUpEpisode != null) {
                            repository.getSeason(nextUpEpisode.seasonId)
                        } else {
                            val seasons = repository.getSeasons(itemId)
                            if (seasons.isEmpty()) {
                                return null
                            }
                            seasons.first()
                        }

                    val episodes =
                        repository
                            .getEpisodes(
                                seriesId = itemId,
                                seasonId = season.id,
                                fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                            )
                            .filter { !it.missing }

                    if (episodes.isEmpty()) {
                        return null
                    }

                    val episode = nextUpEpisode ?: episodes.first()

                    items = episodes
                    episode
                }
                BaseItemKind.SEASON -> {
                    val season = repository.getSeason(itemId)
                    val episodes =
                        repository
                            .getEpisodes(
                                seriesId = season.seriesId,
                                seasonId = season.id,
                                fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                            )
                            .filter { !it.missing }

                    if (episodes.isEmpty()) {
                        return null
                    }

                    val episode = episodes.first()

                    items = episodes
                    episode
                }
                BaseItemKind.EPISODE -> {
                    val episode = repository.getEpisode(itemId)

                    val episodes =
                        repository
                            .getEpisodes(
                                seriesId = episode.seriesId,
                                seasonId = episode.seasonId,
                                fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                            )
                            .filter { !it.missing }

                    items = episodes
                    episode
                }
                else -> null
            }

        if (initialItem == null) {
            return null
        }

        startItem = initialItem

        currentItemIndex = items.indexOfFirst { it.id == initialItem.id }

        val playbackPosition =
            if (!startFromBeginning) initialItem.playbackPositionTicks.div(10000) else 0
        val playerItem = initialItem.toPlayerItem(mediaSourceIndex, playbackPosition)
        cachedPlayerItems.clear()
        loadedItemIds.clear()
        forcedTranscodeItemIds.clear()
        cachedPlayerItems[playerItem.itemId] = playerItem
        loadedItemIds.add(playerItem.itemId)

        return playerItem
    }

    fun resetLoadedItems(currentItem: PlayerItem, isForcedTranscode: Boolean = false) {
        loadedItemIds.clear()
        loadedItemIds.add(currentItem.itemId)
        cachedPlayerItems[currentItem.itemId] = currentItem
        if (isForcedTranscode) {
            forcedTranscodeItemIds.add(currentItem.itemId)
        }
    }

    suspend fun getPreviousPlayerItem(): PlayerItem? {
        Timber.d("Retrieving previous player item")

        val itemIndex = currentItemIndex - 1
        val playerItem =
            when (startItem) {
                is FindroidMovie -> null
                is FindroidEpisode -> {
                    if (currentItemIndex <= 0) {
                        null
                    } else {
                        val item = items[itemIndex]
                        if (item.id !in loadedItemIds) {
                            val forceTranscoding = item.id in forcedTranscodeItemIds
                            cachedPlayerItems[item.id]
                                ?.takeUnless { it.isTranscoding || forceTranscoding }
                                ?.copy(playbackPosition = 0L)
                                ?: try {
                                    item.toPlayerItem(
                                        mediaSourceIndex = null,
                                        playbackPosition = 0L,
                                        forceTranscoding = forceTranscoding,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.e(e, "Failed to retrieve previous player item")
                                    null
                                }
                        } else {
                            null
                        }
                    }
                }
                else -> null
            }

        if (playerItem != null) {
            cachedPlayerItems[playerItem.itemId] = playerItem
            loadedItemIds.add(playerItem.itemId)
        }

        return playerItem
    }

    suspend fun getNextPlayerItem(): PlayerItem? {
        Timber.d("Retrieving next player item")

        val itemIndex = currentItemIndex + 1
        val playerItem =
            when (startItem) {
                is FindroidMovie -> null
                is FindroidEpisode -> {
                    if (currentItemIndex >= items.lastIndex) {
                        null
                    } else {
                        val item = items[itemIndex]
                        if (item.id !in loadedItemIds) {
                            val forceTranscoding = item.id in forcedTranscodeItemIds
                            cachedPlayerItems[item.id]
                                ?.takeUnless { it.isTranscoding || forceTranscoding }
                                ?.copy(playbackPosition = 0L)
                                ?: try {
                                    item.toPlayerItem(
                                        mediaSourceIndex = null,
                                        playbackPosition = 0L,
                                        forceTranscoding = forceTranscoding,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.e(e, "Failed to retrieve next player item")
                                    null
                                }
                        } else {
                            null
                        }
                    }
                }
                else -> null
            }

        if (playerItem != null) {
            cachedPlayerItems[playerItem.itemId] = playerItem
            loadedItemIds.add(playerItem.itemId)
        }

        return playerItem
    }

    fun setCurrentMediaItemIndex(itemId: UUID) {
        currentItemIndex = items.indexOfFirst { it.id == itemId }
    }

    suspend fun reloadItemForForcedTranscoding(
        currentItem: PlayerItem,
        playbackPosition: Long,
    ): PlayerItem? {
        val sourceItem =
            items.firstOrNull { it.id == currentItem.itemId }
                ?: startItem?.takeIf { it.id == currentItem.itemId }
                ?: return null
        val reloaded =
            try {
                sourceItem.toPlayerItem(
                    mediaSourceIndex = null,
                    playbackPosition = playbackPosition,
                    forceTranscoding = true,
                    preferredMediaSourceId = currentItem.mediaSourceId,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to reload item %s for forced transcoding", currentItem.itemId)
                return null
            }
        if (!reloaded.isTranscoding || reloaded.mediaSourceUri.isBlank()) {
            Timber.w(
                "Forced transcode reload for item %s did not return a transcoding stream",
                currentItem.itemId,
            )
            return null
        }
        return reloaded
    }

    private suspend fun FindroidItem.toPlayerItem(
        mediaSourceIndex: Int?,
        playbackPosition: Long,
        forceTranscoding: Boolean = false,
        preferredMediaSourceId: String? = null,
    ): PlayerItem {
        Timber.d(
            "Converting FindroidItem ${this.id} to PlayerItem (forceTranscoding=$forceTranscoding)",
        )

        val mediaSources =
            repository.getMediaSources(
                id,
                includePath = true,
                allowTranscoding = true,
                forceTranscoding = forceTranscoding,
            )
        if (mediaSources.isEmpty()) {
            throw IllegalStateException("No media sources available for item $id")
        }
        val mediaSource =
            when {
                forceTranscoding -> {
                    val remoteSources = mediaSources.filter { it.type == FindroidSourceType.REMOTE }
                    remoteSources.firstOrNull {
                        it.id == preferredMediaSourceId && it.isTranscoding
                    }
                        ?: remoteSources.firstOrNull { it.isTranscoding }
                        ?: remoteSources.firstOrNull { it.id == preferredMediaSourceId }
                        ?: remoteSources.firstOrNull()
                        ?: mediaSources.first()
                }
                mediaSourceIndex == null -> {
                    mediaSources.firstOrNull { it.type == FindroidSourceType.LOCAL }
                        ?: mediaSources.first()
                }
                else -> mediaSources.getOrElse(mediaSourceIndex) { mediaSources.first() }
            }
        val externalSubtitles =
            mediaSource.mediaStreams
                .filter { mediaStream ->
                    mediaStream.type == MediaStreamType.SUBTITLE &&
                        (mediaStream.isExternal ||
                            (mediaSource.isTranscoding &&
                                mediaStream.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL)) &&
                        !mediaStream.path.isNullOrBlank()
                }
                .map { mediaStream ->
                    val path = mediaStream.path!!
                    ExternalSubtitle(
                        title = mediaStream.title,
                        language = mediaStream.language,
                        uri = path.toUri(),
                        mimeType = resolveExternalSubtitleMimeType(mediaStream.codec, path),
                        streamIndex = mediaStream.index,
                        codec = mediaStream.codec,
                    )
                }
        val audioStreams =
            mediaSource.mediaStreams
                .filter { it.type == MediaStreamType.AUDIO }
                .map { mediaStream ->
                    PlayerStream(
                        index = mediaStream.index,
                        type = PlayerStreamType.AUDIO,
                        title = mediaStream.title,
                        displayTitle = mediaStream.displayTitle,
                        language = mediaStream.language,
                        codec = mediaStream.codec,
                        isExternal = mediaStream.isExternal,
                        isDefault = mediaStream.isDefault,
                        isForced = mediaStream.isForced,
                    )
                }
        val subtitleStreams =
            mediaSource.mediaStreams
                .filter { mediaStream ->
                    val isDeliveredExternally =
                        mediaStream.isExternal ||
                            (mediaSource.isTranscoding &&
                                mediaStream.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL)
                    mediaStream.type == MediaStreamType.SUBTITLE &&
                        (!isDeliveredExternally || !mediaStream.path.isNullOrBlank())
                }
                .map { mediaStream ->
                    val isDeliveredExternally =
                        mediaStream.isExternal ||
                            (mediaSource.isTranscoding &&
                                mediaStream.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL)
                    PlayerStream(
                        index = mediaStream.index,
                        type = PlayerStreamType.SUBTITLE,
                        title = mediaStream.title,
                        displayTitle = mediaStream.displayTitle,
                        language = mediaStream.language,
                        codec = mediaStream.codec,
                        isExternal = isDeliveredExternally,
                        isDefault = mediaStream.isDefault,
                        isForced = mediaStream.isForced,
                    )
                }
        val trickplayInfo =
            when (this) {
                is FindroidSources -> {
                    this.trickplayInfo?.get(mediaSource.id)?.let {
                        TrickplayInfo(
                            width = it.width,
                            height = it.height,
                            tileWidth = it.tileWidth,
                            tileHeight = it.tileHeight,
                            thumbnailCount = it.thumbnailCount,
                            interval = it.interval,
                            bandwidth = it.bandwidth,
                        )
                    }
                }
                else -> null
            }
        val videoStream =
            mediaSource.mediaStreams.firstOrNull { it.type == MediaStreamType.VIDEO }
                ?: mediaSources
                    .firstOrNull { it.type == FindroidSourceType.REMOTE && it.id == mediaSource.id }
                    ?.mediaStreams
                    ?.firstOrNull { it.type == MediaStreamType.VIDEO }
                ?: mediaSources
                    .firstOrNull { it.type == FindroidSourceType.REMOTE }
                    ?.mediaStreams
                    ?.firstOrNull { it.type == MediaStreamType.VIDEO }
        val isHdr =
            (videoStream?.videoRangeType != null &&
                videoStream.videoRangeType != VideoRangeType.UNKNOWN &&
                videoStream.videoRangeType != VideoRangeType.SDR) ||
                !videoStream?.videoDoViTitle.isNullOrBlank()
        return PlayerItem(
            name = name,
            itemId = id,
            seriesId = if (this is FindroidEpisode) seriesId else null,
            mediaSourceId = mediaSource.id,
            mediaSourceUri = mediaSource.path,
            playbackPosition = playbackPosition,
            parentIndexNumber = if (this is FindroidEpisode) parentIndexNumber else null,
            indexNumber = if (this is FindroidEpisode) indexNumber else null,
            indexNumberEnd = if (this is FindroidEpisode) indexNumberEnd else null,
            externalSubtitles = externalSubtitles,
            chapters = chapters.toPlayerChapters(),
            trickplayInfo = trickplayInfo,
            videoWidth = videoStream?.width,
            videoHeight = videoStream?.height,
            isHdr = isHdr,
            isTranscoding = mediaSource.isTranscoding,
            playSessionId = mediaSource.playSessionId,
            defaultAudioStreamIndex = mediaSource.defaultAudioStreamIndex,
            defaultSubtitleStreamIndex = mediaSource.defaultSubtitleStreamIndex,
            hasServerDefaults = mediaSource.type == FindroidSourceType.REMOTE,
            audioStreams = audioStreams,
            subtitleStreams = subtitleStreams,
        )
    }

    private fun resolveExternalSubtitleMimeType(codec: String, path: String): String {
        val pathNoQuery = path.substringBefore('?').lowercase(Locale.ROOT)
        return when {
            pathNoQuery.endsWith(".vtt") || pathNoQuery.endsWith(".webvtt") -> MimeTypes.TEXT_VTT
            pathNoQuery.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            pathNoQuery.endsWith(".ass") || pathNoQuery.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            pathNoQuery.endsWith(".ttml") -> MimeTypes.APPLICATION_TTML
            else ->
                when (codec.lowercase(Locale.ROOT)) {
                    "subrip",
                    "srt" -> MimeTypes.APPLICATION_SUBRIP
                    "webvtt",
                    "vtt" -> MimeTypes.TEXT_VTT
                    "ass",
                    "ssa" -> MimeTypes.TEXT_SSA
                    "ttml" -> MimeTypes.APPLICATION_TTML
                    else -> MimeTypes.TEXT_UNKNOWN
                }
        }
    }

    private fun List<FindroidChapter>.toPlayerChapters(): List<PlayerChapter> {
        return this.map { chapter ->
            PlayerChapter(startPosition = chapter.startPosition, name = chapter.name)
        }
    }
}
