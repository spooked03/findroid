package dev.jdtech.jellyfin.connectivity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jellyfin.sdk.api.client.exception.InvalidContentException
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.TimeoutException
import timber.log.Timber

fun Throwable.isNetworkUnreachable(): Boolean {
    var current: Throwable? = this
    var depth = 0
    var sawNetworkError = false
    while (current != null && depth < 16) {
        when (current) {
            is InvalidStatusException -> {
                return current.status in GATEWAY_UNREACHABLE_STATUS_CODES
            }
            is InvalidContentException -> return false
            is SSLException -> return false
            is TimeoutException,
            is IOException,
            is UnresolvedAddressException -> {
                sawNetworkError = true
            }
        }
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return sawNetworkError
}

private val GATEWAY_UNREACHABLE_STATUS_CODES = setOf(502, 503, 504)

enum class ConnectivityState {
    Online,
    Offline,
}

data class ConnectivityAttempt(val networkEpoch: Long, val successGeneration: Long)

class ConnectivityMonitor(context: Context) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val lock = Any()
    private var hasNetwork: Boolean = false
    private var serverUnreachable: Boolean = false
    private var unreachableSinceElapsedMs: Long = Long.MIN_VALUE
    private var lastNetwork: Network? = null
    private var lastTransports: Int = 0
    private var networkEpoch: Long = 0L
    private var successGeneration: Long = 0L

    private val _state: MutableStateFlow<ConnectivityState>
    val state: StateFlow<ConnectivityState>

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    val networkChanged = network != lastNetwork
                    val regainedInternet = !hasNetwork

                    if (networkChanged) {
                        lastNetwork = network
                        lastTransports = 0
                    }
                    hasNetwork = true
                    if (networkChanged || regainedInternet) {
                        serverUnreachable = false
                        unreachableSinceElapsedMs = Long.MIN_VALUE
                        networkEpoch++
                    }
                    emitLocked()
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                synchronized(lock) {
                    val nowHasInternet =
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    val transports = transportMask(capabilities)
                    val isInitialCapsForNetwork = network == lastNetwork && lastTransports == 0
                    val networkChanged =
                        network != lastNetwork ||
                            (!isInitialCapsForNetwork && transports != lastTransports)
                    val regainedInternet = !hasNetwork && nowHasInternet
                    val lostInternet = hasNetwork && !nowHasInternet

                    lastNetwork = network
                    lastTransports = transports
                    hasNetwork = nowHasInternet
                    if (networkChanged || regainedInternet) {
                        serverUnreachable = false
                        unreachableSinceElapsedMs = Long.MIN_VALUE
                        networkEpoch++
                    } else if (lostInternet) {
                        networkEpoch++
                    }
                    emitLocked()
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    refreshNetworkLocked(lostNetwork = network)
                    emitLocked()
                }
            }
        }

    init {
        val initial =
            synchronized(lock) {
                refreshNetworkLocked(lostNetwork = null)
                computeStateLocked()
            }
        _state = MutableStateFlow(initial)
        state = _state.asStateFlow()

        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Timber.w(e, "Failed to register network callback")
        }
    }

    fun beginAttempt(): ConnectivityAttempt =
        synchronized(lock) { ConnectivityAttempt(networkEpoch, successGeneration) }

    fun markOnline(attempt: ConnectivityAttempt? = null) {
        synchronized(lock) {
            if (attempt != null && attempt.networkEpoch != networkEpoch) return
            successGeneration++
            if (_state.value == ConnectivityState.Online) return
            if (!hasNetwork) {
                refreshNetworkLocked(lostNetwork = null)
                if (!hasNetwork) return
            }
            if (serverUnreachable) {
                serverUnreachable = false
                unreachableSinceElapsedMs = Long.MIN_VALUE
            }
            emitLocked()
        }
    }

    fun markServerUnreachable(attempt: ConnectivityAttempt) {
        if (_state.value != ConnectivityState.Online) return
        synchronized(lock) {
            if (_state.value != ConnectivityState.Online) return
            if (attempt.networkEpoch != networkEpoch) return
            if (attempt.successGeneration != successGeneration) return
            serverUnreachable = true
            unreachableSinceElapsedMs = SystemClock.elapsedRealtime()
            emitLocked()
        }
    }

    /**
     * Re-checks network state and clears [serverUnreachable] if a network is available. Returns
     * true if the effective state transitioned from [ConnectivityState.Offline] to
     * [ConnectivityState.Online].
     */
    fun retryOnline(): Boolean = synchronized(lock) { retryOnlineLocked() }

    /**
     * Retries going online when the app fell back to offline because the server was unreachable and
     * at least [cooldownMs] has passed, so returning to the app after a server restart or enabling
     * a split-tunnel VPN recovers automatically.
     */
    fun retryOnlineIfCooldownElapsed(cooldownMs: Long = AUTO_RETRY_COOLDOWN_MS): Boolean =
        synchronized(lock) {
            if (!serverUnreachable) {
                false
            } else {
                val since = unreachableSinceElapsedMs
                if (
                    since == Long.MIN_VALUE || SystemClock.elapsedRealtime() - since >= cooldownMs
                ) {
                    retryOnlineLocked()
                } else {
                    false
                }
            }
        }

    private fun retryOnlineLocked(): Boolean {
        val wasOffline = _state.value != ConnectivityState.Online
        refreshNetworkLocked(lostNetwork = null)
        if (hasNetwork && serverUnreachable) {
            serverUnreachable = false
            unreachableSinceElapsedMs = Long.MIN_VALUE
            networkEpoch++
        }
        val nowOnline = emitLocked() == ConnectivityState.Online
        return wasOffline && nowOnline
    }

    private fun refreshNetworkLocked(lostNetwork: Network?) {
        val manager = connectivityManager
        if (manager == null) {
            hasNetwork = true
            return
        }
        val active = manager.activeNetwork
        val effectiveNetwork = if (active == lostNetwork) null else active
        val caps = effectiveNetwork?.let { manager.getNetworkCapabilities(it) }
        val nowHasInternet =
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val transports = caps?.let(::transportMask) ?: 0
        val networkChanged = effectiveNetwork != lastNetwork || transports != lastTransports
        val internetChanged = nowHasInternet != hasNetwork

        lastNetwork = effectiveNetwork
        lastTransports = transports
        hasNetwork = nowHasInternet
        if (nowHasInternet && (networkChanged || internetChanged)) {
            serverUnreachable = false
            unreachableSinceElapsedMs = Long.MIN_VALUE
            networkEpoch++
        } else if (networkChanged || internetChanged) {
            networkEpoch++
        }
    }

    private fun computeStateLocked(): ConnectivityState =
        if (hasNetwork && !serverUnreachable) {
            ConnectivityState.Online
        } else {
            ConnectivityState.Offline
        }

    private fun emitLocked(): ConnectivityState {
        val next = computeStateLocked()
        _state.value = next
        return next
    }

    private fun transportMask(capabilities: NetworkCapabilities): Int {
        var mask = 0
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or 1
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or 2
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or 4
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or 8
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) mask = mask or 16
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB)
        ) {
            mask = mask or 32
        }
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE)
        ) {
            mask = mask or 64
        }
        return mask
    }

    companion object {
        const val AUTO_RETRY_COOLDOWN_MS = 15_000L
    }
}
