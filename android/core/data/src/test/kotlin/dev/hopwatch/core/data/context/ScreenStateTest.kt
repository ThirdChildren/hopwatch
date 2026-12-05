// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStateTest {
    @Test
    fun onBeforeAnyRecord() {
        val state = ScreenState()

        assertTrue(state.isOn)
        assertTrue(state.isOnAt(0))
        assertEquals(0L, state.changeCount)
    }

    @Test
    fun stateAtAPastInstantComesFromTheHistory() {
        val state = ScreenState()
        state.record(false, 1_000)
        state.record(true, 5_000)
        state.record(false, 9_000)

        assertFalse(state.isOn)
        assertTrue("before the first change", state.isOnAt(999))
        assertFalse(state.isOnAt(1_000))
        assertFalse(state.isOnAt(4_999))
        assertTrue(state.isOnAt(5_000))
        assertTrue("an event up to 10 s late still sees the screen on", state.isOnAt(8_999))
        assertFalse(state.isOnAt(20_000))
        assertEquals(3L, state.changeCount)
    }

    @Test
    fun sameStateTwiceIsNotAChange() {
        val state = ScreenState()
        val seen = mutableListOf<Boolean>()
        state.addListener { seen += it }

        state.record(true, 1_000)
        state.record(false, 2_000)
        state.record(false, 3_000)
        state.record(true, 4_000)

        assertEquals(listOf(false, true), seen)
        assertFalse("the second off did not move the change", state.isOnAt(3_500))
        assertFalse(state.isOnAt(2_000))
    }

    @Test
    fun trimmedHistoryKeepsTheStateBeforeTheOldestChange() {
        val state = ScreenState(maxChanges = 2)
        state.record(false, 1_000)
        state.record(true, 2_000)
        state.record(false, 3_000)

        // The change at 1 000 is gone: before 2 000 the screen was off.
        assertFalse(state.isOnAt(1_500))
        assertFalse(state.isOnAt(500))
        assertTrue(state.isOnAt(2_500))
    }

    @Test
    fun clockGoingBackUsesTheLatestApplicableChange() {
        val state = ScreenState()
        state.record(false, 10_000)
        // Wall clock set back by the network time.
        state.record(true, 8_000)

        assertTrue(state.isOn)
        assertTrue(state.isOnAt(9_000))
        assertTrue(state.isOnAt(11_000))
    }

    @Test
    fun theDefaultHistoryKeepsSixtyFourChanges() {
        val state = ScreenState()
        // Off, on, off, ... : the 64th change (even) turns it on.
        for (i in 1..64) state.record(on = i % 2 == 0, ts = i * 1_000L)

        assertTrue("before the oldest change kept", state.isOnAt(500))
        assertFalse(state.isOnAt(1_000))
        assertTrue(state.isOnAt(64_000))

        state.record(false, 65_000)
        // The change at 1 000 is gone: before 2 000 the screen counts as off.
        assertFalse(state.isOnAt(500))
        assertTrue(state.isOnAt(2_000))
        assertFalse(state.isOnAt(65_000))
    }
}
