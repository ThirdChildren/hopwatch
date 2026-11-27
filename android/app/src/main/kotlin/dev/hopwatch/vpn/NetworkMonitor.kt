// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * Watches the non-VPN networks with internet (docs/plans/M0.md, P6c) and calls
 * [onChanged] when the underlying network used by the protected sockets
 * becomes a different one, debounced by 1 s. The engine then resets every
 * upstream connection so that apps reconnect at once on the new network.
 */
class NetworkMonitor(
    private val connectivity: ConnectivityManager,
    private val onChanged: suspend () -> Unit,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job != null) return
        val bestMatching = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        job =
            scope.launch {
                networkEvents(bestMatching).underlyingNetworkChanges(bestMatching).collect { onChanged() }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun networkEvents(bestMatching: Boolean): Flow<NetworkEvent> =
        callbackFlow {
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) {
                        val rank =
                            UnderlyingNetworkTracker.rankOf(
                                ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                            )
                        trySend(NetworkEvent.Capabilities(network.networkHandle, rank))
                    }

                    override fun onLost(network: Network) {
                        trySend(NetworkEvent.Lost(network.networkHandle))
                    }
                }
            val request =
                NetworkRequest
                    .Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
            val handler = Handler(Looper.getMainLooper())
            if (bestMatching && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
            } else {
                connectivity.registerNetworkCallback(request, callback, handler)
            }
            awaitClose { connectivity.unregisterNetworkCallback(callback) }
        }
}
