// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * Watches the networks for the engine (docs/plans/M0.md, P6c;
 * docs/plans/M1.md, P7b):
 * - the non-VPN networks with internet: the one the protected sockets use
 *   ([UnderlyingNetworkTracker]) and its DNS servers. Every change gives
 *   the engine the servers at once (none when the network is lost); a new
 *   network, once stable for 1 s, also resets the upstream connections,
 *   always after its servers (finding 34, [applyTo]).
 * - the app's default network, which for the VPN app is the VPN itself
 *   (ADR-036): its Private DNS mode, together with the one of the
 *   underlying network, gives [PrivateDnsState] (ADR-039 point 7).
 *
 * Callbacks arrive on the main looper; [target] is called from the
 * collecting coroutine, one action at a time, in order.
 */
class NetworkMonitor(
    private val connectivity: ConnectivityManager,
    private val target: UnderlyingTarget,
    private val onPrivateDns: (PrivateDnsState) -> Unit,
) {
    private var jobs: List<Job> = emptyList()

    // Main thread only (callbacks on the main looper, collection on Main).
    private var vpnMode: PrivateDnsMode? = null
    private var underlyingMode: PrivateDnsMode? = null
    private var vpnModeOverdue = false

    /**
     * The default network before the VPN is established, i.e. the
     * underlying one, with its DNS servers for the start config. Binder
     * calls: call it off the main thread. Null if there is none (or it is
     * already a VPN); the callbacks then bring it.
     */
    fun current(): Underlying? =
        try {
            val network = connectivity.activeNetwork
            val caps = network?.let(connectivity::getNetworkCapabilities)
            val link = network?.let(connectivity::getLinkProperties)
            if (network == null || caps == null || link == null ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                null
            } else {
                Underlying(network.networkHandle, dnsServersOf(link), privateDnsOf(link))
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "network unreadable: ${e.javaClass.simpleName}")
            null
        }

    /** [initial]: the network whose DNS servers went into the start config ([current]). */
    fun start(
        scope: CoroutineScope,
        initial: Underlying?,
    ) {
        if (jobs.isNotEmpty()) return
        underlyingMode = initial?.privateDns
        val bestMatching = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        jobs =
            listOf(
                scope.launch {
                    underlyingEvents(bestMatching)
                        .underlyingNetworks(bestMatching)
                        .onEach { current ->
                            current?.let {
                                underlyingMode = it.privateDns
                                publishPrivateDns()
                            }
                        }.underlyingActions(initial)
                        .collect { it.applyTo(target) }
                },
                scope.launch {
                    vpnPrivateDns().collect {
                        vpnMode = it
                        publishPrivateDns()
                    }
                },
                scope.launch {
                    // Privacy review of P7b, M2: no callback for the VPN network after a few seconds.
                    delay(PRIVATE_DNS_WAIT_MS)
                    vpnModeOverdue = true
                    publishPrivateDns()
                },
            )
    }

    fun stop() {
        jobs.forEach(Job::cancel)
        jobs = emptyList()
        vpnMode = null
        underlyingMode = null
        vpnModeOverdue = false
    }

    private fun publishPrivateDns() = onPrivateDns(PrivateDnsState.of(vpnMode, underlyingMode, vpnModeOverdue))

    private fun underlyingEvents(bestMatching: Boolean): Flow<NetworkEvent> =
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

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        link: LinkProperties,
                    ) {
                        trySend(NetworkEvent.Link(network.networkHandle, dnsServersOf(link), privateDnsOf(link)))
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

    /** The Private DNS mode of the VPN network (the default network of this app while it runs). */
    private fun vpnPrivateDns(): Flow<PrivateDnsMode?> =
        callbackFlow {
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    private var vpn: Network? = null

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) {
                        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        if (isVpn) {
                            vpn = network
                        } else if (vpn == network || vpn == null) {
                            vpn = null
                            trySend(null)
                        }
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        link: LinkProperties,
                    ) {
                        if (network == vpn) trySend(privateDnsOf(link))
                    }

                    override fun onLost(network: Network) {
                        if (network == vpn) {
                            vpn = null
                            trySend(null)
                        }
                    }
                }
            connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            awaitClose { connectivity.unregisterNetworkCallback(callback) }
        }

    private companion object {
        const val TAG = "NetworkMonitor"

        /** After this long without the VPN network's mode, [PrivateDnsState.of] falls back. */
        const val PRIVATE_DNS_WAIT_MS = 3_000L

        fun dnsServersOf(link: LinkProperties): List<String> =
            UnderlyingDnsServers.of(link.dnsServers, link.interfaceName)

        fun privateDnsOf(link: LinkProperties): PrivateDnsMode =
            PrivateDnsMode(active = link.isPrivateDnsActive, serverName = link.privateDnsServerName)
    }
}
