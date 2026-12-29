package com.tgpowersuite.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Snapshot of device network connectivity state exposed by [ConnectivityMonitor].
 */
data class ConnectivityState(
    val isOnline: Boolean = true,
    val networkType: String = "Online",
    val lastChangedAt: Long = System.currentTimeMillis(),
    val downtimeSeconds: Long = 0L,
)

/**
 * Lightweight network connectivity monitor backed by [ConnectivityManager.NetworkCallback].
 * Uses `registerDefaultNetworkCallback` on API 24+ and cleanly unregisters on [stop].
 */
class ConnectivityMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _state = MutableStateFlow(readCurrentState(previous = null, lostNetwork = null))
    val state: StateFlow<ConnectivityState> = _state.asStateFlow()

    val isOnline: Boolean
        get() = _state.value.isOnline

    val networkType: String
        get() = _state.value.networkType

    val lastChangedAt: Long
        get() = _state.value.lastChangedAt

    val downtimeSeconds: Long
        get() = _state.value.downtimeSeconds

    @Volatile
    private var offlineSinceElapsedMs: Long? = if (_state.value.isOnline) null else SystemClock.elapsedRealtime()

    @Volatile
    private var isRegistered: Boolean = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshNow()
        }

        override fun onLost(network: Network) {
            refreshNow(lostNetwork = network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val online = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val type = resolveNetworkType(networkCapabilities, online)
            publishState(isOnline = online, networkType = type)
        }

        override fun onUnavailable() {
            publishState(isOnline = false, networkType = NETWORK_TYPE_OFFLINE)
        }
    }

    /**
     * Starts observing default network changes and immediately captures current state.
     * Safe to call multiple times.
     */
    fun start() {
        refreshNow()
        if (isRegistered) return
        val cm = connectivityManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                cm.registerDefaultNetworkCallback(networkCallback)
                isRegistered = true
            }
        }
    }

    /**
     * Unregisters the network callback if currently registered.
     * Safe to call multiple times.
     */
    fun stop() {
        if (!isRegistered) return
        val cm = connectivityManager
        isRegistered = false
        if (cm != null) {
            runCatching { cm.unregisterNetworkCallback(networkCallback) }
        }
    }

    /**
     * Actively queries current connectivity state and publishes any change.
     */
    fun refreshNow(lostNetwork: Network? = null): ConnectivityState {
        val next = readCurrentState(previous = _state.value, lostNetwork = lostNetwork)
        publishState(isOnline = next.isOnline, networkType = next.networkType)
        return _state.value
    }

    /**
     * Updates [ConnectivityState.downtimeSeconds] while offline.
     */
    fun tickDowntime() {
        val since = offlineSinceElapsedMs ?: return
        val cur = _state.value
        if (cur.isOnline) return
        val elapsedSec = ((SystemClock.elapsedRealtime() - since) / 1000L).coerceAtLeast(0L)
        if (elapsedSec != cur.downtimeSeconds) {
            _state.value = cur.copy(downtimeSeconds = elapsedSec)
        }
    }

    private fun readCurrentState(previous: ConnectivityState?, lostNetwork: Network?): ConnectivityState {
        val cm = connectivityManager
            ?: return ConnectivityState(
                isOnline = false,
                networkType = NETWORK_TYPE_OFFLINE,
                lastChangedAt = previous?.lastChangedAt ?: System.currentTimeMillis(),
                downtimeSeconds = computeDowntimeSeconds(),
            )

        val activeNetwork = cm.activeNetwork
        if (activeNetwork == null || (lostNetwork != null && activeNetwork == lostNetwork)) {
            return ConnectivityState(
                isOnline = false,
                networkType = NETWORK_TYPE_OFFLINE,
                lastChangedAt = previous?.lastChangedAt ?: System.currentTimeMillis(),
                downtimeSeconds = computeDowntimeSeconds(),
            )
        }

        val caps = runCatching { cm.getNetworkCapabilities(activeNetwork) }.getOrNull()
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val type = resolveNetworkType(caps, online)
        return ConnectivityState(
            isOnline = online,
            networkType = type,
            lastChangedAt = previous?.lastChangedAt ?: System.currentTimeMillis(),
            downtimeSeconds = if (online) 0L else computeDowntimeSeconds(),
        )
    }

    private fun publishState(isOnline: Boolean, networkType: String) {
        val prev = _state.value
        val changed = prev.isOnline != isOnline || prev.networkType != networkType
        val nowMs = System.currentTimeMillis()

        val downtimeSec = if (isOnline) {
            offlineSinceElapsedMs = null
            0L
        } else {
            val since = offlineSinceElapsedMs ?: SystemClock.elapsedRealtime().also {
                offlineSinceElapsedMs = it
            }
            ((SystemClock.elapsedRealtime() - since) / 1000L).coerceAtLeast(0L)
        }

        if (changed || prev.downtimeSeconds != downtimeSec) {
            _state.value = ConnectivityState(
                isOnline = isOnline,
                networkType = networkType,
                lastChangedAt = if (changed) nowMs else prev.lastChangedAt,
                downtimeSeconds = downtimeSec,
            )
        }
    }

    private fun computeDowntimeSeconds(): Long {
        val since = offlineSinceElapsedMs ?: return 0L
        return ((SystemClock.elapsedRealtime() - since) / 1000L).coerceAtLeast(0L)
    }

    companion object {
        const val NETWORK_TYPE_WIFI = "Wi-Fi"
        const val NETWORK_TYPE_CELLULAR = "Cellular"
        const val NETWORK_TYPE_ETHERNET = "Ethernet"
        const val NETWORK_TYPE_VPN = "VPN"
        const val NETWORK_TYPE_ONLINE = "Online"
        const val NETWORK_TYPE_OFFLINE = "Offline"

        internal fun resolveNetworkType(caps: NetworkCapabilities?, isOnline: Boolean): String {
            if (!isOnline || caps == null) return NETWORK_TYPE_OFFLINE
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NETWORK_TYPE_WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NETWORK_TYPE_ETHERNET
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NETWORK_TYPE_CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NETWORK_TYPE_VPN
                else -> NETWORK_TYPE_ONLINE
            }
        }

        fun formatDowntime(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            return when {
                s < 60L -> "${s}s"
                s < 3600L -> "${s / 60L}m ${s % 60L}s"
                else -> "${s / 3600L}h ${(s % 3600L) / 60L}m"
            }
        }
    }
}

/**
 * Remembers a [ConnectivityMonitor] bound to the composition lifecycle,
 * registering its callback on enter and unregistering on dispose.
 */
@Composable
fun rememberConnectivityMonitor(): ConnectivityMonitor {
    val context = LocalContext.current.applicationContext
    val monitor = remember(context) { ConnectivityMonitor(context) }

    DisposableEffect(monitor) {
        monitor.start()
        onDispose { monitor.stop() }
    }

    val state by monitor.state.collectAsState()
    LaunchedEffect(monitor, state.isOnline) {
        while (!state.isOnline) {
            monitor.tickDowntime()
            delay(1_000L)
        }
    }

    return monitor
}
