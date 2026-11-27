// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import app.cash.turbine.test
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_CELLULAR
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_ETHERNET
import dev.hopwatch.vpn.UnderlyingNetworkTracker.Companion.RANK_WIFI
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnderlyingNetworkTrackerTest {
    private fun caps(
        id: Long,
        rank: Int,
    ) = NetworkEvent.Capabilities(id, rank)

    private fun lost(id: Long) = NetworkEvent.Lost(id)

    @Test
    fun firstNetworkIsNotAChange() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)

        assertFalse(tracker.onEvent(caps(1, RANK_WIFI)))
    }

    @Test
    fun capabilityUpdatesOfTheSameNetworkAreNotChanges() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.onEvent(caps(1, RANK_WIFI))

        assertFalse(tracker.onEvent(caps(1, RANK_WIFI)))
        assertFalse(tracker.onEvent(caps(1, RANK_WIFI)))
    }

    @Test
    fun bestMatchingSwitchIsAChange() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.onEvent(caps(1, RANK_WIFI))

        // Wi-Fi A -> Wi-Fi B: the system reports the new best network directly.
        assertTrue(tracker.onEvent(caps(2, RANK_WIFI)))
        // Wi-Fi B -> mobile.
        assertTrue(tracker.onEvent(caps(3, RANK_CELLULAR)))
    }

    @Test
    fun losingTheOnlyNetworkThenAnotherOneIsOneChange() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.onEvent(caps(1, RANK_WIFI))

        assertFalse(tracker.onEvent(lost(1)))
        assertTrue(tracker.onEvent(caps(2, RANK_WIFI)))
    }

    @Test
    fun theSameNetworkComingBackIsNotAChange() {
        val tracker = UnderlyingNetworkTracker(bestMatching = true)
        tracker.onEvent(caps(1, RANK_WIFI))
        tracker.onEvent(lost(1))

        assertFalse(tracker.onEvent(caps(1, RANK_WIFI)))
    }

    @Test
    fun legacyIgnoresALowerRankedNetworkAlongsideTheCurrentOne() {
        // API 29-30: "mobile data always active" keeps cellular up while on Wi-Fi.
        val tracker = UnderlyingNetworkTracker(bestMatching = false)
        tracker.onEvent(caps(1, RANK_WIFI))

        assertFalse(tracker.onEvent(caps(2, RANK_CELLULAR)))
        // Wi-Fi goes away: the protected sockets now use mobile data.
        assertTrue(tracker.onEvent(lost(1)))
    }

    @Test
    fun legacyPrefersHigherRankThenTheMostRecent() {
        val tracker = UnderlyingNetworkTracker(bestMatching = false)
        tracker.onEvent(caps(1, RANK_CELLULAR))

        assertTrue(tracker.onEvent(caps(2, RANK_WIFI)))
        assertTrue(tracker.onEvent(caps(3, RANK_WIFI)))
        assertTrue(tracker.onEvent(caps(4, RANK_ETHERNET)))
        assertFalse(tracker.onEvent(caps(3, RANK_WIFI)))
        assertTrue(tracker.onEvent(lost(4)))
    }

    @Test
    fun losingAnUnusedNetworkIsNotAChange() {
        val tracker = UnderlyingNetworkTracker(bestMatching = false)
        tracker.onEvent(caps(1, RANK_WIFI))
        tracker.onEvent(caps(2, RANK_CELLULAR))

        assertFalse(tracker.onEvent(lost(2)))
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

    @Test
    fun aBurstOfChangesIsDebouncedIntoOneSignal() =
        runTest {
            val events = MutableSharedFlow<NetworkEvent>()

            events.underlyingNetworkChanges(bestMatching = true, debounceMs = 1_000).test {
                events.emit(caps(1, RANK_WIFI))
                events.emit(caps(2, RANK_WIFI))
                advanceTimeBy(500)
                events.emit(caps(3, RANK_CELLULAR))
                advanceTimeBy(999)
                expectNoEvents()

                advanceTimeBy(2)
                assertEquals(Unit, awaitItem())

                events.emit(caps(3, RANK_CELLULAR))
                advanceTimeBy(5_000)
                expectNoEvents()
            }
        }
}
