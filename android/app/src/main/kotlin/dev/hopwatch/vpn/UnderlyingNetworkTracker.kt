// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** A non-VPN network with internet, as reported by a `NetworkCallback`. */
sealed interface NetworkEvent {
    /** Seen for the first time, or its capabilities changed. [rank]: see [UnderlyingNetworkTracker.rankOf]. */
    data class Capabilities(
        val id: Long,
        val rank: Int,
    ) : NetworkEvent

    /** Its `LinkProperties` changed: DNS servers ([UnderlyingDnsServers]) and Private DNS. */
    data class Link(
        val id: Long,
        val dnsServers: List<String>,
        val privateDns: PrivateDnsMode,
    ) : NetworkEvent

    data class Lost(
        val id: Long,
    ) : NetworkEvent
}

/** The underlying network used by the engine's protected sockets, with what the engine needs of it. */
data class Underlying(
    val id: Long,
    val dnsServers: List<String>,
    val privateDns: PrivateDnsMode,
)

/**
 * Follows the underlying network that the engine's protected sockets use.
 * A capability change of the same network, losing the network altogether,
 * or a lower-ranked network appearing alongside the current one (mobile data
 * kept up while on Wi-Fi) do not change it.
 *
 * With [bestMatching] (API 31+, `registerBestMatchingNetworkCallback`) the
 * system reports only the best network, so the latest one wins. Otherwise
 * (API 29–30, `registerNetworkCallback`) every matching network is reported
 * and the tracker picks the highest rank, then the most recent.
 */
class UnderlyingNetworkTracker(
    private val bestMatching: Boolean,
) {
    // Insertion order = recency, used to break rank ties.
    private val networks = LinkedHashMap<Long, Int>()

    // The last LinkProperties of each network, kept apart from [networks]: a
    // Link event may come before the Capabilities of a network. Bounded.
    private val links = LinkedHashMap<Long, NetworkEvent.Link>()

    /**
     * True after [onEvent] when a network is in use but its `LinkProperties`
     * have not arrived yet: its DNS servers are unknown. They follow within
     * milliseconds, so [underlyingNetworks] waits for them instead of
     * reporting "no network" (which would empty the engine's servers at every
     * start and handover).
     */
    var pending: Boolean = false
        private set

    /**
     * Applies [event]; returns the network in use now, or null when there is
     * none or it is [pending].
     */
    fun onEvent(event: NetworkEvent): Underlying? {
        pending = false
        when (event) {
            is NetworkEvent.Capabilities -> {
                if (bestMatching) networks.keys.retainAll(setOf(event.id))
                if (networks[event.id] != event.rank) {
                    networks.remove(event.id)
                    networks[event.id] = event.rank
                }
            }

            is NetworkEvent.Link -> {
                links.remove(event.id)
                links[event.id] = event
                while (links.size > MAX_LINKS) links.remove(links.keys.first())
            }

            is NetworkEvent.Lost -> {
                networks.remove(event.id)
                links.remove(event.id)
            }
        }
        val bestRank = networks.values.maxOrNull() ?: return null
        val current = networks.entries.last { it.value == bestRank }.key
        val link = links[current]
        if (link == null) {
            pending = true
            return null
        }
        return Underlying(current, link.dnsServers, link.privateDns)
    }

    companion object {
        const val RANK_OTHER = 0
        const val RANK_CELLULAR = 1
        const val RANK_WIFI = 2
        const val RANK_ETHERNET = 3

        /** Networks whose LinkProperties are remembered (a handful exist at a time). */
        private const val MAX_LINKS = 16

        fun rankOf(
            ethernet: Boolean,
            wifi: Boolean,
            cellular: Boolean,
        ): Int =
            when {
                ethernet -> RANK_ETHERNET
                wifi -> RANK_WIFI
                cellular -> RANK_CELLULAR
                else -> RANK_OTHER
            }
    }
}

/** What the engine must be told about the underlying network. */
sealed interface UnderlyingAction {
    val dnsServers: List<String>

    /**
     * New DNS servers, empty once the network is lost (the engine then answers
     * `no_servers`): `UpdateConfig` only, sent **at once**, without debounce,
     * so that no query goes to the servers of a network no longer in use.
     */
    data class DnsServersChanged(
        override val dnsServers: List<String>,
    ) : UnderlyingAction

    /**
     * Another network once the callbacks settle: `UpdateConfig` again with
     * its servers, **then** `OnNetworkChanged` (finding 34).
     */
    data class NetworkChanged(
        override val dnsServers: List<String>,
    ) : UnderlyingAction
}

/** The engine side of [UnderlyingAction]: `EngineClient` in the service, a recorder in the tests. */
interface UnderlyingTarget {
    /** `UpdateConfig` with `dnsServers`; false if the engine refused it. */
    suspend fun setDnsServers(servers: List<String>): Boolean

    /** `OnNetworkChanged`: resets every upstream connection. */
    suspend fun onNetworkChanged()
}

/**
 * Finding 34 of docs/plans/M1.md §13 (binding): the DNS servers of the new
 * network reach the engine **before** the reset, otherwise a query
 * interrupted by `OnNetworkChanged` is forwarded again, in clear, to the
 * servers of the previous network. Servers the engine refuses are replaced
 * by an empty list, never left to the previous network (privacy review of
 * P7b, L8). The reset happens even then: the old connections are dead anyway.
 */
suspend fun UnderlyingAction.applyTo(target: UnderlyingTarget) {
    if (!target.setDnsServers(dnsServers) && dnsServers.isNotEmpty()) target.setDnsServers(emptyList())
    if (this is UnderlyingAction.NetworkChanged) target.onNetworkChanged()
}

/**
 * The servers to give the engine after each change of the underlying
 * network, at once (privacy review of P7b, M1): those of the new network, or
 * none when it is lost. [initial]: the network of the start config.
 */
class DnsServerChanges(
    initial: Underlying?,
) {
    private var sent: List<String> = initial?.dnsServers.orEmpty()

    fun next(current: Underlying?): UnderlyingAction.DnsServersChanged? {
        val servers = current?.dnsServers.orEmpty()
        if (servers == sent) return null
        sent = servers
        return UnderlyingAction.DnsServersChanged(servers)
    }
}

/**
 * Whether a settled network is another one than the last the upstream
 * connections were made on ([initial] at start): then they are reset.
 * Losing every network is not a change (nothing to reset towards); the same
 * network coming back is nothing to do; the first network after a start
 * without one resets nothing (no connection could be made).
 */
class NetworkResets(
    initial: Underlying?,
) {
    private var lastId: Long? = initial?.id

    fun next(current: Underlying?): UnderlyingAction.NetworkChanged? {
        current ?: return null
        val previous = lastId
        lastId = current.id
        return if (previous != null &&
            previous != current.id
        ) {
            UnderlyingAction.NetworkChanged(current.dnsServers)
        } else {
            null
        }
    }
}

/** The underlying network after each event, only when it changes (identity, DNS servers or Private DNS). */
fun Flow<NetworkEvent>.underlyingNetworks(bestMatching: Boolean): Flow<Underlying?> =
    flow {
        // One tracker per collection.
        val tracker = UnderlyingNetworkTracker(bestMatching)
        this@underlyingNetworks.collect { event ->
            val current = tracker.onEvent(event)
            if (!tracker.pending) emit(current)
        }
    }.distinctUntilChanged()

/**
 * The actions for the engine. DNS servers follow every change at once
 * ([DnsServerChanges]); the reset of the connections waits until the
 * network has been stable for [debounceMs] (docs/plans/M0.md, P6c: 1 s), so
 * a burst of callbacks during a handover gives one reset, for the network in
 * use once things settle. Actions come out one at a time, in order: the
 * servers of a network always precede its reset.
 */
fun Flow<Underlying?>.underlyingActions(
    initial: Underlying?,
    debounceMs: Long = 1_000,
): Flow<UnderlyingAction> =
    channelFlow {
        // One comparison state per collection.
        val servers = DnsServerChanges(initial)
        val resets = NetworkResets(initial)
        var pendingReset: Job? = null
        this@underlyingActions.collect { current ->
            pendingReset?.cancel()
            servers.next(current)?.let { send(it) }
            pendingReset =
                launch {
                    delay(debounceMs)
                    resets.next(current)?.let { send(it) }
                }
        }
    }.buffer(Channel.UNLIMITED)
