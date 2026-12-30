package dev.jdtech.jellyfin.connectivity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jellyfin.sdk.api.client.exception.InvalidContentException
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.TimeoutException
import timber.log.Timber

fun Throwable.isNetworkUnreachable(): Boolean {
    if (this is InvalidStatusException || this is InvalidContentException) return false
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 16) {
        if (
            current is TimeoutException ||
                current is IOException ||
                current is UnresolvedAddressException
        ) {
            return true
        }
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return false
}

enum class ConnectivityState {
    Online,
    Offline,
}

class ConnectivityMonitor(context: Context) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val lock = Any()
    private var hasNetwork: Boolean = false
    private var serverUnreachable: Boolean = false
    private var lastNetwork: Network? = null
    private var lastTransports: Int = 0
    @Volatile private var epoch: Long = 0L

    private val _state: MutableStateFlow<ConnectivityState>
    val state: StateFlow<ConnectivityState>

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    val caps = connectivityManager?.getNetworkCapabilities(network)
                    val nowHasInternet =
                        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true
                    val transports = caps?.let(::transportMask) ?: lastTransports
                    val networkChanged =
                        network != lastNetwork || (caps != null && transports != lastTransports)
                    val regainedInternet = !hasNetwork && nowHasInternet

                    lastNetwork = network
                    if (caps != null) {
                        lastTransports = transports
                    }
                    hasNetwork = nowHasInternet
                    if (networkChanged || regainedInternet) {
                        serverUnreachable = false
                        epoch++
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
                    val networkChanged = network != lastNetwork || transports != lastTransports
                    val regainedInternet = !hasNetwork && nowHasInternet
                    val lostInternet = hasNetwork && !nowHasInternet

                    lastNetwork = network
                    lastTransports = transports
                    hasNetwork = nowHasInternet
                    if (networkChanged || regainedInternet) {
                        serverUnreachable = false
                        epoch++
                    } else if (lostInternet) {
                        epoch++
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

    fun currentEpoch(): Long = epoch

    fun markOnline(attemptEpoch: Long = epoch) {
        if (_state.value == ConnectivityState.Online) return
        synchronized(lock) {
            if (attemptEpoch != epoch) return
            if (!hasNetwork) {
                refreshNetworkLocked(lostNetwork = null)
                if (!hasNetwork) return
            }
            if (serverUnreachable) {
                serverUnreachable = false
                epoch++
            }
            emitLocked()
        }
    }

    fun markServerUnreachable(attemptEpoch: Long = epoch) {
        if (_state.value != ConnectivityState.Online) return
        synchronized(lock) {
            if (attemptEpoch != epoch) return
            serverUnreachable = true
            emitLocked()
        }
    }

    /**
     * Re-checks network state and clears [serverUnreachable] if a network is available. Returns
     * true if the effective state transitioned from [ConnectivityState.Offline] to
     * [ConnectivityState.Online].
     */
    fun retryOnline(): Boolean =
        synchronized(lock) {
            val wasOffline = _state.value != ConnectivityState.Online
            refreshNetworkLocked(lostNetwork = null)
            if (hasNetwork && serverUnreachable) {
                serverUnreachable = false
                epoch++
            }
            val nowOnline = emitLocked() == ConnectivityState.Online
            wasOffline && nowOnline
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
            epoch++
        } else if (networkChanged || internetChanged) {
            epoch++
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
        return mask
    }
}
