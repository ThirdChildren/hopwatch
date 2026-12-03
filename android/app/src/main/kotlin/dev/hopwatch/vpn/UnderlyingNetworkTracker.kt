// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flow

/** A non-VPN network with internet, as reported by a `NetworkCallback`. */
sealed interface NetworkEvent {
    /** Seen for the first time, or its capabilities changed. [rank]: see [UnderlyingNetworkTracker.rankOf]. */
    data class Capabilities(
        val id: Long,
        val rank: Int,
    ) : NetworkEvent

    data class Lost(
        val id: Long,
    ) : NetworkEvent
}

/**
 * Follows the identity of the underlying network that the engine's protected
 * sockets use, and reports when it changes to a **different** network (Wi-Fi A
 * → Wi-Fi B, Wi-Fi → mobile). A capability change of the same network, losing
 * the network altogether, or a lower-ranked network appearing alongside the
 * current one (mobile data kept up while on Wi-Fi) are not changes.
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
    private var lastUsed: Long? = null

    /** Applies [event]; returns true if the used network became a different one. */
    fun onEvent(event: NetworkEvent): Boolean {
        when (event) {
            is NetworkEvent.Capabilities -> {
                if (bestMatching) networks.keys.retainAll(setOf(event.id))
                if (networks[event.id] != event.rank) {
                    networks.remove(event.id)
                    networks[event.id] = event.rank
                }
            }

            is NetworkEvent.Lost -> {
                networks.remove(event.id)
            }
        }
        val bestRank = networks.values.maxOrNull() ?: return false
        val current = networks.entries.last { it.value == bestRank }.key
        val previous = lastUsed
        lastUsed = current
        return previous != null && previous != current
    }

    companion object {
        const val RANK_OTHER = 0
        const val RANK_CELLULAR = 1
        const val RANK_WIFI = 2
        const val RANK_ETHERNET = 3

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

/**
 * Turns network events into "the underlying network changed" signals,
 * debounced by [debounceMs] (docs/plans/M0.md, P6c: 1 s), so that a burst of
 * callbacks during a handover resets the upstream connections only once.
 */
@OptIn(FlowPreview::class)
fun Flow<NetworkEvent>.underlyingNetworkChanges(
    bestMatching: Boolean,
    debounceMs: Long = 1_000,
): Flow<Unit> =
    flow {
        // One tracker per collection.
        val tracker = UnderlyingNetworkTracker(bestMatching)
        this@underlyingNetworkChanges.collect { if (tracker.onEvent(it)) emit(Unit) }
    }.debounce(debounceMs)
