package org.hermesmobile.app.background

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.Closeable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/** Wake an authenticated read when Android changes the route used by this app. */
internal class ApprovalNetworkChanges {
    private val revision = MutableStateFlow(0L)
    val current get() = revision.value

    fun changed() {
        revision.update { it + 1L }
    }

    suspend fun <T : Any> observe(onRevision: Long, read: suspend () -> T): T? = supervisorScope {
        if (current != onRevision) return@supervisorScope null
        val routeChange = async { revision.first { it != onRevision } }
        val readResult = async { runCatching { read() } }
        try {
            select {
                routeChange.onAwait { null }
                readResult.onAwait { result -> if (current == onRevision) result.getOrThrow() else null }
            }
        } finally {
            routeChange.cancel()
            readResult.cancel()
        }
    }

    suspend fun awaitChange(onRevision: Long) {
        revision.first { it != onRevision }
    }

    suspend fun waitForNextCheck(onRevision: Long, delayMillis: Long) {
        withTimeoutOrNull(delayMillis) { awaitChange(onRevision) }
    }

    fun listen(connectivity: ConnectivityManager?): Closeable {
        if (connectivity == null) return Closeable {}
        // These callbacks are serialized by Android. A VPN can keep the same Network
        // while its Wi-Fi or cellular underlay changes, so also watch transport changes.
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var active: Network? = null
            private var path: ApprovalNetworkPath? = null

            override fun onAvailable(network: Network) {
                if (network == active) return
                active = network
                path = null
                changed()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network != active) return
                val next = ApprovalNetworkPath(
                    wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                )
                val previous = path
                path = next
                if (previous != null && previous != next) changed()
            }

            override fun onLost(network: Network) {
                if (network != active) return
                active = null
                path = null
                changed()
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback)
        } catch (_: RuntimeException) {
            // The periodic check also works when Android denies this observer.
            return Closeable {}
        }
        return Closeable {
            try {
                connectivity.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // The platform already removed the observer.
            }
        }
    }
}

private data class ApprovalNetworkPath(
    val wifi: Boolean,
    val cellular: Boolean,
    val ethernet: Boolean,
    val vpn: Boolean,
    val validated: Boolean
)
