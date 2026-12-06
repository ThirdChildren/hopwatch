// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Helpers of finding 53 (P9b): when a row changes, delayed invalidation, custom days. */
class ListPacingTest {
    private val texts = FakeTexts()

    @Test
    fun theRowKeyChangesExactlyWhenTheRowTextChanges() {
        val samples =
            (0L..130_000L step 250) + (3_590_000L..3_700_000L step 1_000) +
                (86_340_000L..86_520_000L step 1_000) + (90_000_000L..97_300_000L step 60_000)
        for (ms in samples) {
            val next = ms + 1_000
            assertEquals(
                "at $ms",
                Durations.row(ms, texts) == Durations.row(next, texts),
                Durations.rowKey(ms) == Durations.rowKey(next),
            )
        }
    }

    @Test
    fun theNextChangeIsWhenTheRowTextChanges() {
        for (ms in listOf(
            0L,
            999,
            1_000,
            59_500,
            60_000,
            61_234,
            3_599_999,
            3_600_000,
            86_399_000,
            86_400_000,
            90_061_000,
        )) {
            val wait = Durations.rowNextChangeMs(ms)
            assertTrue("at $ms", wait in 1..3_600_000)
            assertEquals("unchanged before, at $ms", Durations.rowKey(ms), Durations.rowKey(ms + wait - 1))
            assertNotEquals("changed after, at $ms", Durations.rowKey(ms), Durations.rowKey(ms + wait))
        }
    }

    @Test
    fun theDetailShowsSecondsUnderAnHour() {
        assertEquals(1_000L, Durations.detailNextChangeMs(1_800_000))
        assertEquals(60_000L, Durations.detailNextChangeMs(3_600_000))
        assertEquals(3_600_000L, Durations.detailNextChangeMs(86_400_000))
    }

    @Test
    fun onlyOpenRowsWakeTheLiveUp() {
        val now = 1_000_000L
        val closed = listRow(1, startTs = now - 500, endTs = now - 100)
        val young = listRow(2, startTs = now - 1_500)
        val old = listRow(3, startTs = now - 2 * 3_600_000 - 30_000)

        assertEquals(MAX_WAIT_MS, nextRowChangeMs(emptyList(), now))
        assertEquals(MAX_WAIT_MS, nextRowChangeMs(listOf(closed), now))
        assertEquals(500L, nextRowChangeMs(listOf(closed, young, old), now))
        assertEquals(30_000L, nextRowChangeMs(listOf(old), now))
        assertEquals(
            "a flow from the future (clock jump)",
            1_000L,
            nextRowChangeMs(listOf(listRow(4, startTs = now + 5)), now),
        )
    }

    private class FakeSource : PagingSource<Int, String>() {
        var loads = 0

        override val jumpingSupported: Boolean get() = true

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, String> {
            loads++
            return LoadResult.Page(listOf("a"), null, null)
        }

        override fun getRefreshKey(state: PagingState<Int, String>): Int? = 42
    }

    private fun TestScope.delayed(source: FakeSource) = DelayedInvalidationPagingSource(source, backgroundScope, 5_000)

    @Test
    fun aDatabaseChangeReachesTheListAfterTheDelayOnlyOnce() =
        runTest {
            val room = FakeSource()
            val list = delayed(room)
            var invalidations = 0
            list.registerInvalidatedCallback { invalidations++ }

            room.invalidate()
            runCurrent()
            assertFalse(list.invalid)
            advanceTimeBy(4_999)
            assertFalse(list.invalid)
            advanceTimeBy(2)
            assertTrue(list.invalid)
            assertEquals(1, invalidations)
            assertTrue(list.jumpingSupported)
            assertEquals(42, list.getRefreshKey(PagingState(emptyList(), null, PagingConfig(pageSize = 50), 0)))
        }

    @Test
    fun invalidatingTheListInvalidatesRoomAndCancelsTheTimer() =
        runTest {
            val room = FakeSource()
            // Foreground scope: advanceUntilIdle would skip a timer of backgroundScope.
            val list = DelayedInvalidationPagingSource(room, this, 5_000)
            var invalidations = 0
            list.registerInvalidatedCallback { invalidations++ }

            room.invalidate()
            list.invalidate()
            assertTrue(room.invalid)
            val stopped = testScheduler.currentTime
            advanceUntilIdle()
            assertEquals("the pending timer is cancelled, not left to fire", stopped, testScheduler.currentTime)
            assertEquals(1, invalidations)

            val other = FakeSource()
            delayed(other).invalidate()
            assertTrue("a new filter drops Room's observer too", other.invalid)
        }

    @Test
    fun aValueArrivingAsTheTimeoutFiresIsNotLost() =
        runTest {
            // Room's Flow: a second value exactly when the duration of the first one changes.
            val source =
                flow {
                    emit(1)
                    delay(1_000)
                    emit(2)
                }
            val seen = mutableListOf<Int>()
            backgroundScope.launch {
                paced(source, 1_000, { testScheduler.currentTime }) { v -> v to 1_000L }.collect { seen += it }
            }
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            assertEquals("the latest value is rendered", 2, seen.last())
        }

    @Test
    fun customDaysAreWholeLocalDaysAcrossDaylightSaving() {
        val rome = ZoneId.of("Europe/Rome")
        val first = utcMidnight(LocalDate.of(2026, 3, 29))
        val last = utcMidnight(LocalDate.of(2026, 3, 30))

        val (from, to) = CustomDays.fromPicker(last, first, rome)

        assertEquals(
            LocalDate
                .of(2026, 3, 29)
                .atStartOfDay(rome)
                .toInstant()
                .toEpochMilli(),
            from,
        )
        assertEquals(
            LocalDate
                .of(2026, 3, 31)
                .atStartOfDay(rome)
                .toInstant()
                .toEpochMilli(),
            to,
        )
        assertEquals("the 23-hour day of the change counts as a day", (23L + 24) * 3_600_000, to - from)
        assertEquals(first to last, CustomDays.toPicker(from, to, rome))
    }

    private fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
