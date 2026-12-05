// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.context

import dev.hopwatch.core.data.context.ActivityEvent.Kind.PAUSED
import dev.hopwatch.core.data.context.ActivityEvent.Kind.RESUMED
import dev.hopwatch.core.data.context.ActivityEvent.Kind.STOPPED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppsTest {
    private fun ev(
        ts: Long,
        kind: ActivityEvent.Kind,
        pkg: String,
        cls: String = "Main",
    ) = ActivityEvent(ts, kind, pkg, "$pkg.$cls")

    /** Synthetic `UsageStatsManager`: events by time, the queried ranges recorded. */
    private class FakeUsage : UsageEventSource {
        val events = mutableListOf<ActivityEvent>()
        val queries = mutableListOf<LongRange>()
        var granted = true
        var grantChecks = 0

        override fun isGranted(): Boolean {
            grantChecks++
            return granted
        }

        override fun query(
            fromTs: Long,
            toTs: Long,
        ): List<ActivityEvent> {
            queries += fromTs until toTs
            return events.filter { it.ts in fromTs until toTs }
        }
    }

    @Test
    fun forgetDropsTheHistoryAndTheNextQueryStartsAgain() {
        val usage = FakeUsage()
        usage.events += ev(6_000, RESUMED, "org.a")
        val apps = ForegroundApps(usage, enabled = { true }, lookbackMs = 5_000)
        val timeline = apps.timeline(10_000)!!
        assertEquals(setOf("org.a"), timeline.at(8_000))

        apps.forget()

        assertNull("nothing left in memory", timeline.at(8_000))
        apps.timeline(10_500)
        assertEquals(5_500L, usage.queries.last().first)
    }

    @Test
    fun timelineFollowsResumedActivities() {
        val timeline = ForegroundTimeline()
        timeline.apply(
            listOf(
                ev(1_000, RESUMED, "org.a"),
                ev(2_000, PAUSED, "org.a"),
                ev(2_010, RESUMED, "org.b"),
                ev(5_000, STOPPED, "org.b"),
            ),
        )

        assertNull("unknown before the first resume", timeline.at(999))
        assertEquals(setOf("org.a"), timeline.at(1_500))
        assertEquals(emptySet<String>(), timeline.at(2_005))
        assertEquals(setOf("org.b"), timeline.at(3_000))
        assertEquals(emptySet<String>(), timeline.at(6_000))
    }

    @Test
    fun pausesBeforeTheFirstResumeTellNothing() {
        val timeline = ForegroundTimeline()
        timeline.apply(listOf(ev(1_000, PAUSED, "org.a")))

        assertNull(timeline.at(2_000))
    }

    @Test
    fun splitScreenHasTwoPackages() {
        val timeline = ForegroundTimeline()
        timeline.apply(
            listOf(
                ev(1_000, RESUMED, "org.a"),
                ev(1_100, RESUMED, "org.b"),
                ev(3_000, PAUSED, "org.a"),
            ),
        )

        assertEquals(setOf("org.a", "org.b"), timeline.at(2_000))
        assertEquals(setOf("org.b"), timeline.at(3_500))
    }

    @Test
    fun anotherActivityOfTheSameAppKeepsItInTheForeground() {
        val timeline = ForegroundTimeline()
        timeline.apply(
            listOf(
                ev(1_000, RESUMED, "org.a", "Main"),
                ev(1_500, RESUMED, "org.a", "Detail"),
                ev(1_510, PAUSED, "org.a", "Main"),
            ),
        )

        assertEquals(setOf("org.a"), timeline.at(2_000))
    }

    @Test
    fun disabledOrNotGrantedMeansUnknown() {
        val usage = FakeUsage()
        var enabled = false
        val apps = ForegroundApps(usage, enabled = { enabled })

        assertFalse(apps.isAvailable(1_000))
        assertNull(apps.timeline(1_000))
        assertEquals("not even the grant is read while disabled", 0, usage.grantChecks)

        enabled = true
        usage.granted = false
        assertFalse(apps.isAvailable(2_000))
        assertNull(apps.timeline(2_000))
        assertTrue(usage.queries.isEmpty())
    }

    @Test
    fun queriesStartWhereThePreviousEnded() {
        val usage = FakeUsage()
        val apps = ForegroundApps(usage, enabled = { true }, lookbackMs = 60_000)
        usage.events += ev(100_000, RESUMED, "org.a")
        usage.events += ev(130_000, PAUSED, "org.a")
        usage.events += ev(130_010, RESUMED, "org.b")

        val first = apps.timeline(120_000)!!
        assertEquals(setOf("org.a"), first.at(110_000))
        val second = apps.timeline(140_000)!!

        assertEquals(listOf(60_000 until 120_000L, 120_000 until 140_000L), usage.queries)
        assertEquals(setOf("org.a"), second.at(110_000))
        assertEquals(setOf("org.b"), second.at(135_000))
        assertEquals(2L, apps.queries)
    }

    @Test
    fun aLongGapStartsAgain() {
        val usage = FakeUsage()
        val apps = ForegroundApps(usage, enabled = { true }, lookbackMs = 60_000)
        usage.events += ev(100_000, RESUMED, "org.a")
        apps.timeline(120_000)

        val later = apps.timeline(500_000)!!

        assertEquals(440_000 until 500_000L, usage.queries.last())
        assertNull("the old state is not trusted after a gap", later.at(450_000))
    }

    @Test
    fun grantIsCachedForAWhile() {
        val usage = FakeUsage()
        val apps = ForegroundApps(usage, enabled = { true }, grantCacheMs = 30_000)

        apps.isAvailable(1_000)
        apps.isAvailable(20_000)
        assertEquals(1, usage.grantChecks)
        usage.granted = false
        apps.isAvailable(31_000)
        assertEquals(2, usage.grantChecks)
        assertFalse(apps.isAvailable(31_001))
    }

    @Test
    fun recheckReadsTheGrantAgainAtOnce() {
        val usage = FakeUsage()
        usage.granted = false
        val apps = ForegroundApps(usage, enabled = { true }, grantCacheMs = 30_000)
        assertFalse(apps.isAvailable(1_000))

        // Granted in the system settings, then the settings screen comes back.
        usage.granted = true
        apps.recheckGrant()

        assertTrue(apps.isAvailable(2_000))
        assertEquals(2, usage.grantChecks)
        apps.isAvailable(3_000)
        assertEquals("cached again", 2, usage.grantChecks)
    }

    @Test
    fun failingQueryGivesNoTimeline() {
        val usage =
            object : UsageEventSource {
                override fun isGranted() = true

                override fun query(
                    fromTs: Long,
                    toTs: Long,
                ): List<ActivityEvent> = throw SecurityException("revoked")
            }
        val apps = ForegroundApps(usage, enabled = { true })

        assertTrue(apps.isAvailable(1_000))
        assertNull(apps.timeline(1_000))
    }

    @Test
    fun theFirstQueryLooksBackThirtyMinutes() {
        // ADR-045 window: an app resumed earlier stays unknown until the next switch.
        val usage = FakeUsage()
        val apps = ForegroundApps(usage, enabled = { true })
        val now = 10 * HOUR_MS
        usage.events += ev(now - 31 * MINUTE_MS, RESUMED, "org.old")
        usage.events += ev(now - 29 * MINUTE_MS, RESUMED, "org.a")

        val timeline = apps.timeline(now)!!
        assertEquals(setOf("org.a"), timeline.at(now - MINUTE_MS))
        apps.timeline(now + 30 * MINUTE_MS)
        apps.timeline(now + 60 * MINUTE_MS + 1)

        assertEquals(
            listOf(
                now - 30 * MINUTE_MS until now,
                // 30 minutes after the previous query: it continues from there.
                now until now + 30 * MINUTE_MS,
                // More than 30 minutes: it starts again.
                now + 30 * MINUTE_MS + 1 until now + 60 * MINUTE_MS + 1,
            ),
            usage.queries,
        )
    }

    @Test
    fun disablingDropsWhatWasLearnt() {
        // ADR-045: no history of app usage is kept; turned on again, it starts afresh.
        val usage = FakeUsage()
        var enabled = true
        val apps = ForegroundApps(usage, enabled = { enabled }, lookbackMs = 60_000)
        usage.events += ev(100_000, RESUMED, "org.a")
        assertEquals(setOf("org.a"), apps.timeline(120_000)!!.at(110_000))

        enabled = false
        assertNull(apps.timeline(125_000))
        usage.events.clear()
        enabled = true
        val again = apps.timeline(130_000)!!

        assertEquals(70_000 until 130_000L, usage.queries.last())
        assertNull(again.at(110_000))
    }

    private companion object {
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 60 * MINUTE_MS
    }
}
