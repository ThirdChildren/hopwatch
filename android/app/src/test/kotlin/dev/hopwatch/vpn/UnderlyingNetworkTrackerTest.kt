// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import app.cash.turbine.test
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_CELLULAR
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_ETHERNET
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_WIFI
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnderlyingNetworkTrackerTest {
    private fun caps(
        id: Long,
        rank: Int,
    ) = NetworkEvent.Capabilities(id, rank)

    private fun link(
        id: Long,
        vararg dns: String,
        privateDns: PrivateDnsMode = PrivateDnsMode.OFF,
    ) = NetworkEvent.Link(id, dns.toList(), privateDns)

    private fun lost(id: Long) = NetworkEvent.Lost(id)

    /** Capabilities then LinkProperties, as the system reports a new network. */
    private fun UnderlyingNetworkTracker.add(
        id: Long,
        rank: Int,
        vararg dns: String,
    ): Underlying? {
        onEvent(caps(id, rank))
        return onEvent(link(id, *dns))
    }

    private fun Underlying?.id(): Long? = this?.id

    @Test
    fun noNetworkUntilItsLinkPropertiesArrive() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)

        // Without LinkProperties the DNS servers are unknown: nothing to tell the engine yet.
        assertNull(tracker.onEvent(caps(1, RANK_WIFI)))
        assertEquals(Underlying(1, listOf("192.0.2.1"), PrivateDnsMode.OFF), tracker.onEvent(link(1, "192.0.2.1")))
    }

    @Test
    fun aNetworkWithoutLinkPropertiesIsPendingNotLost() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.add(1, RANK_WIFI, "192.0.2.1")

        assertNull(tracker.onEvent(caps(2, RANK_CELLULAR)))
        assertTrue(tracker.pending)
        assertEquals(2L, tracker.onEvent(link(2, "203.0.113.1")).id())
        assertFalse(tracker.pending)
        assertNull(tracker.onEvent(lost(2)))
        assertFalse("no network at all", tracker.pending)
    }

    @Test
    fun linkPropertiesBeforeCapabilitiesAreKept() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)

        assertNull(tracker.onEvent(link(1, "192.0.2.1")))
        assertEquals(listOf("192.0.2.1"), tracker.onEvent(caps(1, RANK_WIFI))?.dnsServers)
    }

    @Test
    fun bestMatchingFollowsTheLatestNetwork() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.add(1, RANK_WIFI, "192.0.2.1")

        assertEquals(2L, tracker.add(2, RANK_WIFI, "198.51.100.1").id())
        assertEquals(3L, tracker.add(3, RANK_CELLULAR, "203.0.113.1").id())
    }

    @Test
    fun losingTheOnlyNetworkLeavesNone() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.add(1, RANK_WIFI, "192.0.2.1")

        assertNull(tracker.onEvent(lost(1)))
    }

    @Test
    fun legacyIgnoresALowerRankedNetworkAlongsideTheCurrentOne() {
        // API 29-30: "mobile data always active" keeps cellular up while on Wi-Fi.
        val tracker = UnderlyingNetworkTracker(bestMatching = false)
        tracker.add(1, RANK_WIFI, "192.0.2.1")

        assertEquals(1L, tracker.add(2, RANK_CELLULAR, "203.0.113.1").id())
        // Wi-Fi goes away: the protected sockets now use mobile data, with its DNS servers.
        assertEquals(Underlying(2, listOf("203.0.113.1"), PrivateDnsMode.OFF), tracker.onEvent(lost(1)))
    }

    @Test
    fun legacyPrefersHigherRankThenTheMostRecent() {
        val tracker = UnderlyingNetworkTracker(bestMatching = false)
        tracker.add(1, RANK_CELLULAR, "203.0.113.1")

        assertEquals(2L, tracker.add(2, RANK_WIFI, "192.0.2.2").id())
        assertEquals(3L, tracker.add(3, RANK_WIFI, "192.0.2.3").id())
        assertEquals(4L, tracker.add(4, RANK_ETHERNET, "192.0.2.4").id())
        assertEquals(4L, tracker.onEvent(caps(3, RANK_WIFI)).id())
        assertEquals(3L, tracker.onEvent(lost(4)).id())
    }

    @Test
    fun newDnsServersOfTheSameNetworkAreReported() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.add(1, RANK_WIFI, "192.0.2.1")

        assertEquals(
            listOf("192.0.2.9", "fe80::1%wlan0"),
            tracker.onEvent(link(1, "192.0.2.9", "fe80::1%wlan0"))?.dnsServers,
        )
    }

    @Test
    fun rankOrder() {
        assertEquals(RANK_ETHERNET, UnderlyingNetworkTracker.rankOf(ethernet = true, wifi = true, cellular = false))
        assertEquals(RANK_WIFI, UnderlyingNetworkTracker.rankOf(ethernet = false, wifi = true, cellular = true))
        assertEquals(RANK_CELLULAR, UnderlyingNetworkTracker.rankOf(ethernet = false, wifi = false, cellular = true))
        assertEquals(
            UnderlyingNetworkTracker.RANK_OTHER,
            UnderlyingNetworkTracker.rankOf(ethernet = false, wifi = false, cellular = false),
        )
    }

    // --- What the engine is told -------------------------------------------------------------

    private fun net(
        id: Long,
        vararg dns: String,
    ) = Underlying(id, dns.toList(), PrivateDnsMode.OFF)

    @Test
    fun theStartNetworkIsNotAChange() {
        val start = net(1, "192.0.2.1")

        assertNull(DnsServerChanges(start).next(net(1, "192.0.2.1")))
        assertNull(NetworkResets(start).next(net(1, "192.0.2.1")))
    }

    @Test
    fun newServersOfTheSameNetworkAreSentWithoutReset() {
        val servers = DnsServerChanges(net(1, "192.0.2.1"))
        val resets = NetworkResets(net(1, "192.0.2.1"))

        assertEquals(UnderlyingAction.DnsServersChanged(listOf("192.0.2.9")), servers.next(net(1, "192.0.2.9")))
        assertNull(resets.next(net(1, "192.0.2.9")))
        assertNull(servers.next(net(1, "192.0.2.9")))
    }

    @Test
    fun anotherNetworkResetsEvenWithTheSameServers() {
        // Two Wi-Fi networks with the same router address: still a reset, no new servers.
        val servers = DnsServerChanges(net(1, "192.0.2.1"))
        val resets = NetworkResets(net(1, "192.0.2.1"))

        assertNull(servers.next(net(2, "192.0.2.1")))
        assertEquals(UnderlyingAction.NetworkChanged(listOf("192.0.2.1")), resets.next(net(2, "192.0.2.1")))
        assertEquals(UnderlyingAction.NetworkChanged(listOf("203.0.113.1")), resets.next(net(3, "203.0.113.1")))
    }

    @Test
    fun losingTheNetworkEmptiesTheServersAtOnceWithoutReset() {
        // Privacy review of P7b, M1: no query may go to the servers of a network no longer in use.
        val servers = DnsServerChanges(net(1, "192.0.2.1"))
        val resets = NetworkResets(net(1, "192.0.2.1"))

        assertEquals(UnderlyingAction.DnsServersChanged(emptyList()), servers.next(null))
        assertNull(resets.next(null))
        assertNull(servers.next(null))
        // The same network back: its servers again, no reset.
        assertEquals(UnderlyingAction.DnsServersChanged(listOf("192.0.2.1")), servers.next(net(1, "192.0.2.1")))
        assertNull(resets.next(net(1, "192.0.2.1")))
        assertEquals(UnderlyingAction.NetworkChanged(listOf("192.0.2.2")), resets.next(net(2, "192.0.2.2")))
    }

    @Test
    fun withoutAStartNetworkTheFirstOneOnlyGivesItsServers() {
        // No network when the VPN started: the start config had no servers, nothing to reset.
        assertEquals(
            UnderlyingAction.DnsServersChanged(listOf("192.0.2.1")),
            DnsServerChanges(null).next(net(1, "192.0.2.1")),
        )
        assertNull(NetworkResets(null).next(net(1, "192.0.2.1")))
        assertNull(DnsServerChanges(null).next(null))
    }

    /** Finding 34 (binding): `UpdateConfig` with the new servers always comes before `OnNetworkChanged`. */
    private class RecordingTarget : UnderlyingTarget {
        val calls = mutableListOf<String>()
        var refuse: (List<String>) -> Boolean = { false }

        override suspend fun setDnsServers(servers: List<String>): Boolean {
            calls += "updateConfig $servers"
            return !refuse(servers)
        }

        override suspend fun onNetworkChanged() {
            calls += "onNetworkChanged"
        }
    }

    @Test
    fun networkChangeSendsTheServersBeforeTheReset() =
        runTest {
            val target = RecordingTarget()

            UnderlyingAction.NetworkChanged(listOf("203.0.113.1")).applyTo(target)

            assertEquals(listOf("updateConfig [203.0.113.1]", "onNetworkChanged"), target.calls)
        }

    @Test
    fun dnsChangeNeverResets() =
        runTest {
            val target = RecordingTarget()

            UnderlyingAction.DnsServersChanged(listOf("192.0.2.9")).applyTo(target)

            assertEquals(listOf("updateConfig [192.0.2.9]"), target.calls)
        }

    @Test
    fun refusedServersAreReplacedByNoneAndStillReset() =
        runTest {
            // Privacy review of P7b, L8: never keep the servers of the previous network.
            val target = RecordingTarget().apply { refuse = { it.isNotEmpty() } }

            UnderlyingAction.NetworkChanged(listOf("192.0.2.1")).applyTo(target)
            UnderlyingAction.DnsServersChanged(listOf("192.0.2.9")).applyTo(target)

            assertEquals(
                listOf(
                    "updateConfig [192.0.2.1]",
                    "updateConfig []",
                    "onNetworkChanged",
                    "updateConfig [192.0.2.9]",
                    "updateConfig []",
                ),
                target.calls,
            )
        }

    @Test
    fun anEmptyListIsNotRetried() =
        runTest {
            val target = RecordingTarget().apply { refuse = { true } }

            UnderlyingAction.DnsServersChanged(emptyList()).applyTo(target)

            assertEquals(listOf("updateConfig []"), target.calls)
        }

    @Test
    fun handoverFromCallbacksToTheEngineKeepsTheOrder() =
        runTest {
            // The whole path of NetworkMonitor: callbacks → tracker → actions → engine calls.
            val events = MutableSharedFlow<NetworkEvent>()
            val target = RecordingTarget()
            val job =
                launch {
                    events
                        .underlyingNetworks(bestMatching = true)
                        .underlyingActions(initial = net(1, "192.0.2.1"), debounceMs = 1_000)
                        .collect { it.applyTo(target) }
                }
            runCurrent()

            // The start network is reported again: nothing.
            events.emit(caps(1, RANK_WIFI))
            events.emit(link(1, "192.0.2.1"))
            advanceTimeBy(2_000)
            assertEquals(emptyList<String>(), target.calls)

            // Wi-Fi → mobile, in a burst of callbacks: the servers follow as soon as the
            // LinkProperties of the new network arrive, the reset once settled.
            events.emit(caps(2, RANK_CELLULAR))
            runCurrent()
            assertEquals(emptyList<String>(), target.calls)
            events.emit(link(2, "203.0.113.1"))
            runCurrent()
            assertEquals(listOf("updateConfig [203.0.113.1]"), target.calls)
            events.emit(link(2, "203.0.113.1", "2001:db8::53"))
            advanceTimeBy(2_000)
            // New servers on the same mobile network.
            events.emit(link(2, "203.0.113.2"))
            advanceTimeBy(2_000)
            // Private DNS changes alone are nothing for the engine.
            events.emit(link(2, "203.0.113.2", privateDns = PrivateDnsMode(true, null)))
            advanceTimeBy(2_000)
            // Mobile data lost: no servers at once, no reset.
            events.emit(lost(2))
            runCurrent()

            assertEquals(
                listOf(
                    "updateConfig [203.0.113.1]",
                    "updateConfig [203.0.113.1, 2001:db8::53]",
                    "updateConfig [203.0.113.1, 2001:db8::53]",
                    "onNetworkChanged",
                    "updateConfig [203.0.113.2]",
                    "updateConfig []",
                ),
                target.calls,
            )
            advanceTimeBy(5_000)
            assertEquals(6, target.calls.size)
            job.cancel()
        }

    @Test
    fun aBurstOfChangesGivesItsServersAtOnceAndOneReset() =
        runTest {
            val events = MutableSharedFlow<Underlying?>()

            events.underlyingActions(initial = net(1, "192.0.2.1"), debounceMs = 1_000).test {
                events.emit(net(2, "192.0.2.2"))
                assertEquals(UnderlyingAction.DnsServersChanged(listOf("192.0.2.2")), awaitItem())
                advanceTimeBy(500)
                events.emit(net(3, "203.0.113.1"))
                assertEquals(UnderlyingAction.DnsServersChanged(listOf("203.0.113.1")), awaitItem())
                advanceTimeBy(999)
                expectNoEvents()

                advanceTimeBy(2)
                assertEquals(UnderlyingAction.NetworkChanged(listOf("203.0.113.1")), awaitItem())

                events.emit(net(3, "203.0.113.1"))
                advanceTimeBy(5_000)
                expectNoEvents()
            }
        }

    @Test
    fun aNetworkBackWithinTheDebounceIsNoReset() =
        runTest {
            val events = MutableSharedFlow<Underlying?>()

            events.underlyingActions(initial = net(1, "192.0.2.1"), debounceMs = 1_000).test {
                events.emit(null)
                assertEquals(UnderlyingAction.DnsServersChanged(emptyList()), awaitItem())
                advanceTimeBy(300)
                events.emit(net(1, "192.0.2.1"))
                assertEquals(UnderlyingAction.DnsServersChanged(listOf("192.0.2.1")), awaitItem())
                advanceTimeBy(5_000)
                expectNoEvents()
            }
        }
}
