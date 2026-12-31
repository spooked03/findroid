package dev.jdtech.jellyfin.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.connectivity.ConnectivityMonitor
import dev.jdtech.jellyfin.connectivity.isNetworkUnreachable
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.FindroidUserDataDto
import dev.jdtech.jellyfin.models.User
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.api.UpdateUserItemDataDto
import timber.log.Timber

@HiltWorker
class SyncWorker
@AssistedInject
constructor(
    @Assisted private val context: Context,
    @Assisted private val workerParams: WorkerParameters,
    val database: ServerDatabaseDao,
    val appPreferences: AppPreferences,
    private val connectivityMonitor: ConnectivityMonitor,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = syncMutex.withLock {
        if (appPreferences.getValue(appPreferences.offlineMode)) {
            return@withLock Result.success()
        }

        var allSynced = true
        var lastPassAttempted = false
        for (pass in 0 until MAX_PASSES) {
            val pendingUserData = database.getAllUserDataToBeSynced()
            if (pendingUserData.isEmpty()) {
                return@withLock Result.success()
            }

            val pendingByUser = pendingUserData.groupBy { it.userId }
            val jellyfinApi = getOrCreateSyncApi()
            val servers = database.getServers()
            val currentServerId = appPreferences.getValue(appPreferences.currentServer)
            allSynced = true
            var anySyncedForCurrentServer = false
            var anyAttempted = false

            for (server in servers) {
                if (appPreferences.getValue(appPreferences.offlineMode)) {
                    return@withLock Result.success()
                }
                val serverWithAddressesAndUsers =
                    database.getServerWithAddressesAndUsers(server.id) ?: continue
                val serverAddress =
                    serverWithAddressesAndUsers.addresses.firstOrNull {
                        it.id == server.currentServerAddressId
                    } ?: continue
                for (user in serverWithAddressesAndUsers.users) {
                    if (appPreferences.getValue(appPreferences.offlineMode)) {
                        return@withLock Result.success()
                    }
                    val userPending = pendingByUser[user.id] ?: continue
                    if (user.accessToken == null) continue
                    anyAttempted = true
                    jellyfinApi.apply {
                        api.update(
                            baseUrl = serverAddress.address,
                            accessToken = user.accessToken,
                        )
                        userId = user.id
                    }

                    val result = syncUserData(jellyfinApi, user, userPending)
                    if (
                        result.anySynced &&
                            (currentServerId == null || server.id == currentServerId)
                    ) {
                        anySyncedForCurrentServer = true
                    }
                    when (result.outcome) {
                        SyncOutcome.Success -> Unit
                        SyncOutcome.PartialFailure -> allSynced = false
                        SyncOutcome.ServerUnreachable -> {
                            allSynced = false
                            break
                        }
                        SyncOutcome.PausedOffline -> return@withLock Result.success()
                    }
                }
            }

            lastPassAttempted = anyAttempted

            if (anySyncedForCurrentServer) {
                connectivityMonitor.markOnline()
            }

            if (!allSynced || !anyAttempted) {
                break
            }
        }

        if (allSynced && (!lastPassAttempted || database.getAllUserDataToBeSynced().isEmpty())) {
            Result.success()
        } else if (runAttemptCount < MAX_RETRIES) {
            Result.retry()
        } else {
            Result.failure()
        }
    }

    private fun getOrCreateSyncApi(): JellyfinApi {
        val requestTimeout = appPreferences.getValue(appPreferences.requestTimeout)
        val connectTimeout = appPreferences.getValue(appPreferences.connectTimeout)
        val socketTimeout = appPreferences.getValue(appPreferences.socketTimeout)
        val timeouts = TimeoutConfig(requestTimeout, connectTimeout, socketTimeout)
        val existing = sharedSyncApi
        if (existing != null && sharedTimeouts == timeouts) {
            return existing
        }
        return JellyfinApi(
                androidContext = context.applicationContext,
                requestTimeout = requestTimeout,
                connectTimeout = connectTimeout,
                socketTimeout = socketTimeout,
            )
            .also {
                sharedSyncApi = it
                sharedTimeouts = timeouts
            }
    }

    private suspend fun syncUserData(
        jellyfinApi: JellyfinApi,
        user: User,
        items: List<FindroidUserDataDto>,
    ): SyncResult {
        var allSynced = true
        var anySynced = false
        for (userData in items) {
            if (appPreferences.getValue(appPreferences.offlineMode)) {
                return SyncResult(SyncOutcome.PausedOffline, anySynced)
            }
            try {
                jellyfinApi.userDataApi.updateItemUserData(
                    itemId = userData.itemId,
                    userId = user.id,
                    data =
                        UpdateUserItemDataDto(
                            playbackPositionTicks = userData.playbackPositionTicks,
                            isFavorite = userData.favorite,
                            played = userData.played,
                        ),
                )
                anySynced = true

                database.clearUserDataToBeSyncedIfUnchanged(
                    userId = user.id,
                    itemId = userData.itemId,
                    played = userData.played,
                    favorite = userData.favorite,
                    playbackPositionTicks = userData.playbackPositionTicks,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidStatusException) {
                Timber.w(
                    e,
                    "Failed to sync user data for item %s (HTTP %d)",
                    userData.itemId,
                    e.status,
                )
                if (e.status == HTTP_NOT_FOUND) {
                    // Item was deleted on the server; clear sync flag so we don't retry forever.
                    database.clearUserDataToBeSyncedIfUnchanged(
                        userId = user.id,
                        itemId = userData.itemId,
                        played = userData.played,
                        favorite = userData.favorite,
                        playbackPositionTicks = userData.playbackPositionTicks,
                    )
                } else if (e.isNetworkUnreachable()) {
                    return SyncResult(SyncOutcome.ServerUnreachable, anySynced)
                } else {
                    allSynced = false
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to sync user data for item %s", userData.itemId)
                if (e.isNetworkUnreachable()) {
                    return SyncResult(SyncOutcome.ServerUnreachable, anySynced)
                }
                allSynced = false
            }
        }
        val outcome = if (allSynced) SyncOutcome.Success else SyncOutcome.PartialFailure
        return SyncResult(outcome, anySynced)
    }

    private data class TimeoutConfig(
        val requestTimeout: Long,
        val connectTimeout: Long,
        val socketTimeout: Long,
    )

    private data class SyncResult(val outcome: SyncOutcome, val anySynced: Boolean)

    private enum class SyncOutcome {
        Success,
        PartialFailure,
        ServerUnreachable,
        PausedOffline,
    }

    companion object {
        private const val MAX_RETRIES = 5
        private const val MAX_PASSES = 2
        private const val HTTP_NOT_FOUND = 404
        private val syncMutex = Mutex()
        private var sharedSyncApi: JellyfinApi? = null
        private var sharedTimeouts: TimeoutConfig? = null
    }
}
