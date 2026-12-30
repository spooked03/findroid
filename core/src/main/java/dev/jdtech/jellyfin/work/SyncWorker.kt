package dev.jdtech.jellyfin.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.connectivity.isNetworkUnreachable
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.FindroidUserDataDto
import dev.jdtech.jellyfin.models.User
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.CancellationException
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
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        if (appPreferences.getValue(appPreferences.offlineMode)) {
            return Result.success()
        }

        val pendingUserData = database.getAllUserDataToBeSynced()
        if (pendingUserData.isEmpty()) {
            return Result.success()
        }

        val pendingByUser = pendingUserData.groupBy { it.userId }
        val jellyfinApi =
            JellyfinApi(
                androidContext = context.applicationContext,
                requestTimeout = appPreferences.getValue(appPreferences.requestTimeout),
                connectTimeout = appPreferences.getValue(appPreferences.connectTimeout),
                socketTimeout = appPreferences.getValue(appPreferences.socketTimeout),
            )

        val servers = database.getServers()
        var allSynced = true

        for (server in servers) {
            val serverWithAddressesAndUsers =
                database.getServerWithAddressesAndUsers(server.id) ?: continue
            val serverAddress =
                serverWithAddressesAndUsers.addresses.firstOrNull {
                    it.id == server.currentServerAddressId
                } ?: continue
            for (user in serverWithAddressesAndUsers.users) {
                val userPending = pendingByUser[user.id] ?: continue
                if (user.accessToken == null) continue
                jellyfinApi.apply {
                    api.update(baseUrl = serverAddress.address, accessToken = user.accessToken)
                    userId = user.id
                }

                when (syncUserData(jellyfinApi, user, userPending)) {
                    SyncOutcome.Success -> Unit
                    SyncOutcome.PartialFailure -> allSynced = false
                    SyncOutcome.ServerUnreachable -> {
                        allSynced = false
                        break
                    }
                }
            }
        }

        return when {
            allSynced -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    private suspend fun syncUserData(
        jellyfinApi: JellyfinApi,
        user: User,
        items: List<FindroidUserDataDto>,
    ): SyncOutcome {
        var allSynced = true
        for (userData in items) {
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

                database.clearUserDataToBeSyncedIfUnchanged(
                    userId = user.id,
                    itemId = userData.itemId,
                    played = userData.played,
                    favorite = userData.favorite,
                    playbackPositionTicks = userData.playbackPositionTicks,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to sync user data for item %s", userData.itemId)
                if (e.isNetworkUnreachable()) {
                    return SyncOutcome.ServerUnreachable
                }
                allSynced = false
            }
        }
        return if (allSynced) SyncOutcome.Success else SyncOutcome.PartialFailure
    }

    private enum class SyncOutcome {
        Success,
        PartialFailure,
        ServerUnreachable,
    }

    companion object {
        private const val MAX_RETRIES = 5
    }
}
