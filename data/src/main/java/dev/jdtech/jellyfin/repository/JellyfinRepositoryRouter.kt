package dev.jdtech.jellyfin.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import dev.jdtech.jellyfin.connectivity.ConnectivityMonitor
import dev.jdtech.jellyfin.connectivity.ConnectivityState
import dev.jdtech.jellyfin.connectivity.isNetworkUnreachable
import dev.jdtech.jellyfin.models.FindroidCollection
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidPerson
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidSegment
import dev.jdtech.jellyfin.models.FindroidShow
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.SortBy
import dev.jdtech.jellyfin.models.SortOrder
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.UserConfiguration

class JellyfinRepositoryRouter(
    private val onlineRepository: JellyfinRepository,
    private val offlineRepository: JellyfinRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    private val isManuallyOffline: () -> Boolean,
) : JellyfinRepository {
    private fun repository(): JellyfinRepository =
        if (connectivityMonitor.state.value != ConnectivityState.Online || isManuallyOffline()) {
            offlineRepository
        } else {
            onlineRepository
        }

    private suspend inline fun <T> withOfflineFallback(
        acceptFallback: (T) -> Boolean = { true },
        crossinline call: suspend JellyfinRepository.() -> T,
    ): T {
        val repo = repository()
        if (repo === offlineRepository) {
            return offlineRepository.call()
        }
        return try {
            onlineRepository.call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!e.isNetworkUnreachable()) throw e
            val fallback =
                try {
                    offlineRepository.call()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    throw e
                }
            if (acceptFallback(fallback)) fallback else throw e
        }
    }

    override suspend fun getPublicSystemInfo(): PublicSystemInfo =
        repository().getPublicSystemInfo()

    override suspend fun getUserViews(): List<BaseItemDto> =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository }) {
            getUserViews()
        }

    override suspend fun getEpisode(itemId: UUID): FindroidEpisode = withOfflineFallback {
        getEpisode(itemId)
    }

    override suspend fun getMovie(itemId: UUID): FindroidMovie = withOfflineFallback {
        getMovie(itemId)
    }

    override suspend fun getShow(itemId: UUID): FindroidShow = withOfflineFallback {
        getShow(itemId)
    }

    override suspend fun getSeason(itemId: UUID): FindroidSeason = withOfflineFallback {
        getSeason(itemId)
    }

    override suspend fun getLibraries(): List<FindroidCollection> =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository }) {
            getLibraries()
        }

    override suspend fun getItem(itemId: UUID): FindroidItem? = repository().getItem(itemId)

    override suspend fun getItems(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
        startIndex: Int?,
        limit: Int?,
    ): List<FindroidItem> =
        repository()
            .getItems(parentId, includeTypes, recursive, sortBy, sortOrder, startIndex, limit)

    override suspend fun getItemsPaging(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
    ): Flow<PagingData<FindroidItem>> {
        if (repository() === offlineRepository) {
            return offlineRepository.getItemsPaging(
                parentId,
                includeTypes,
                recursive,
                sortBy,
                sortOrder,
            )
        }
        return Pager(
                config = PagingConfig(pageSize = 10, enablePlaceholders = false),
                pagingSourceFactory = {
                    ItemsPagingSource(this, parentId, includeTypes, recursive, sortBy, sortOrder)
                },
            )
            .flow
    }

    override suspend fun getPerson(personId: UUID): FindroidPerson =
        repository().getPerson(personId)

    override suspend fun getPersonItems(
        personIds: List<UUID>,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
    ): List<FindroidItem> = repository().getPersonItems(personIds, includeTypes, recursive)

    override suspend fun getFavoriteItems(): List<FindroidItem> =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository }) {
            getFavoriteItems()
        }

    override suspend fun getSearchItems(query: String): List<FindroidItem> =
        withOfflineFallback(
            acceptFallback = { repository() === offlineRepository || it.isNotEmpty() },
        ) {
            getSearchItems(query)
        }

    override suspend fun getSuggestions(): List<FindroidItem> =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository }) {
            getSuggestions()
        }

    override suspend fun getResumeItems(): List<FindroidItem> =
        withOfflineFallback(
            acceptFallback = { repository() === offlineRepository || it.isNotEmpty() },
        ) {
            getResumeItems()
        }

    override suspend fun getLatestMedia(parentId: UUID): List<FindroidItem> =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository }) {
            getLatestMedia(parentId)
        }

    override suspend fun getSeasons(seriesId: UUID, offline: Boolean): List<FindroidSeason> =
        withOfflineFallback(acceptFallback = { it.isNotEmpty() }) { getSeasons(seriesId, offline) }

    override suspend fun getNextUp(seriesId: UUID?): List<FindroidEpisode> =
        withOfflineFallback(
            acceptFallback = { repository() === offlineRepository || it.isNotEmpty() },
        ) {
            getNextUp(seriesId)
        }

    override suspend fun getEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields>?,
        startItemId: UUID?,
        limit: Int?,
        offline: Boolean,
    ): List<FindroidEpisode> =
        withOfflineFallback(acceptFallback = { it.isNotEmpty() }) {
            getEpisodes(seriesId, seasonId, fields, startItemId, limit, offline)
        }

    override suspend fun getMediaSources(
        itemId: UUID,
        includePath: Boolean,
        allowTranscoding: Boolean,
        forceTranscoding: Boolean,
    ): List<FindroidSource> =
        if (forceTranscoding) {
            if (repository() === offlineRepository) {
                emptyList()
            } else {
                onlineRepository.getMediaSources(
                    itemId,
                    includePath,
                    allowTranscoding,
                    forceTranscoding = true,
                )
            }
        } else {
            withOfflineFallback(acceptFallback = { it.isNotEmpty() }) {
                getMediaSources(itemId, includePath, allowTranscoding, forceTranscoding = false)
            }
        }

    override suspend fun getStreamUrl(itemId: UUID, mediaSourceId: String): String =
        repository().getStreamUrl(itemId, mediaSourceId)

    override suspend fun getSegments(itemId: UUID): List<FindroidSegment> =
        withOfflineFallback(
            acceptFallback = { repository() === offlineRepository || it.isNotEmpty() },
        ) {
            getSegments(itemId)
        }

    override suspend fun getTrickplayData(itemId: UUID, width: Int, index: Int): ByteArray? =
        withOfflineFallback(acceptFallback = { repository() === offlineRepository || it != null }) {
            getTrickplayData(itemId, width, index)
        }

    override suspend fun postCapabilities() = repository().postCapabilities()

    override suspend fun postPlaybackStart(
        itemId: UUID,
        mediaSourceId: String?,
        playSessionId: String?,
        playMethod: PlayMethod,
    ) = repository().postPlaybackStart(itemId, mediaSourceId, playSessionId, playMethod)

    override suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
        mediaSourceId: String?,
        playSessionId: String?,
    ) =
        repository()
            .postPlaybackStop(itemId, positionTicks, playedPercentage, mediaSourceId, playSessionId)

    override suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
        mediaSourceId: String?,
        playSessionId: String?,
        playMethod: PlayMethod,
    ) =
        repository()
            .postPlaybackProgress(
                itemId,
                positionTicks,
                isPaused,
                mediaSourceId,
                playSessionId,
                playMethod,
            )

    override suspend fun markAsFavorite(itemId: UUID) = repository().markAsFavorite(itemId)

    override suspend fun unmarkAsFavorite(itemId: UUID) = repository().unmarkAsFavorite(itemId)

    override suspend fun markAsPlayed(itemId: UUID) = repository().markAsPlayed(itemId)

    override suspend fun markAsUnplayed(itemId: UUID) = repository().markAsUnplayed(itemId)

    override fun getBaseUrl(): String = repository().getBaseUrl()

    override suspend fun updateDeviceName(name: String) = repository().updateDeviceName(name)

    override suspend fun getUserConfiguration(): UserConfiguration? =
        repository().getUserConfiguration()

    override suspend fun getDownloads(): List<FindroidItem> = repository().getDownloads()

    override fun getUserId(): UUID = repository().getUserId()
}
