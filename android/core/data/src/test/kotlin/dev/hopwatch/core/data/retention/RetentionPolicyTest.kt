// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.retention

import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.retention.RetentionPolicy.DAY_MS
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionPolicyTest {
    private val db = TestDatabases.inMemory()

    @After
    fun close() = db.close()

    @Test
    fun daysAreClampedToTheAllowedRange() {
        assertEquals(7, RetentionPolicy.coerceDays(0))
        assertEquals(7, RetentionPolicy.coerceDays(6))
        assertEquals(7, RetentionPolicy.coerceDays(7))
        assertEquals(30, RetentionPolicy.coerceDays(30))
        assertEquals(365, RetentionPolicy.coerceDays(365))
        assertEquals(365, RetentionPolicy.coerceDays(366))
        assertEquals(365, RetentionPolicy.coerceDays(Int.MAX_VALUE))
    }

    @Test
    fun cutoffIsTheAge() {
        val now = 100 * DAY_MS

        assertEquals(70 * DAY_MS, RetentionPolicy.captureCutoff(now, 30))
        assertEquals("clamped", 93 * DAY_MS, RetentionPolicy.captureCutoff(now, 1))
    }

    @Test
    fun aRecordingNeverCreatedKeepsOnlyItsPeriod() =
        runTest {
            // Recording from day 20 to day 27, never created; today is day 100.
            recording(fromTs = 20 * DAY_MS)
            db.flowDao().insertAll(
                listOf(
                    flow(1, startTs = 19 * DAY_MS),
                    flow(2, startTs = 20 * DAY_MS),
                    flow(3, startTs = 27 * DAY_MS - 1),
                ) +
                    listOf(
                        flow(4, startTs = 27 * DAY_MS),
                        flow(5, startTs = 69 * DAY_MS),
                        flow(6, startTs = 80 * DAY_MS),
                    ),
            )
            db.dnsQueryDao().insertAll(listOf(dns(19 * DAY_MS), dns(21 * DAY_MS), dns(30 * DAY_MS), dns(80 * DAY_MS)))

            val result = Retention(RoomRetentionStore(db), days = { 30 }).run(100 * DAY_MS) { it() }!!

            assertEquals(3L, result.flows)
            assertEquals(
                listOf(2L, 3L, 6L),
                db
                    .flowDao()
                    .bySession(1)
                    .map { it.id }
                    .sorted(),
            )
            assertEquals(
                listOf(21 * DAY_MS, 80 * DAY_MS),
                db
                    .dnsQueryDao()
                    .all()
                    .map { it.ts }
                    .sorted(),
            )
        }

    @Test
    fun echNamesKeepAtMostThirtyDays() {
        val now = 400 * DAY_MS

        assertEquals(370 * DAY_MS, RetentionPolicy.echCutoff(now, 365))
        assertEquals(393 * DAY_MS, RetentionPolicy.echCutoff(now, 7))
    }

    @Test
    fun dueOncePerDayOrWhenTheClockGoesBack() {
        assertTrue(RetentionPolicy.isDue(1_000, lastRunTs = null))
        assertFalse(RetentionPolicy.isDue(DAY_MS - 1, lastRunTs = 0))
        assertTrue(RetentionPolicy.isDue(DAY_MS, lastRunTs = 0))
        assertTrue(RetentionPolicy.isDue(5, lastRunTs = 10))
    }

    @Test
    fun deletesOldClosedFlowsQueriesAndNames() =
        runTest {
            val now = 100 * DAY_MS
            db.flowDao().insertAll(
                listOf(
                    flow(1, startTs = 10 * DAY_MS),
                    flow(2, startTs = 69 * DAY_MS),
                    flow(3, startTs = 71 * DAY_MS),
                    // Still open: its next update must find the row.
                    flow(4, startTs = 10 * DAY_MS, endTs = null),
                ),
            )
            db.dnsQueryDao().insertAll(listOf(dns(10 * DAY_MS), dns(71 * DAY_MS)))
            db.echPublicNameDao().insertIgnore(
                listOf(ech("old.example", lastSeen = 60 * DAY_MS), ech("new.example", lastSeen = 80 * DAY_MS)),
            )
            val retention = Retention(RoomRetentionStore(db), days = { 30 })

            val result = retention.run(now) { it() }!!

            assertEquals(RetentionResult(flows = 2, dnsQueries = 1, echNames = 1), result)
            assertEquals(listOf(3L, 4L), db.flowDao().bySession(1).map { it.id })
            assertEquals(listOf(71 * DAY_MS), db.dnsQueryDao().all().map { it.ts })
            assertEquals(listOf("new.example"), db.echPublicNameDao().all().map { it.name })
            assertEquals(now, retention.lastRunTs)
            assertEquals(1L, retention.runs)
            assertFalse(retention.isDue(now + 1))
        }

    @Test
    fun activeRecordingBlocksTheDeletionOfItsPeriod() =
        runTest {
            val now = 100 * DAY_MS
            db.flowDao().insertAll(listOf(flow(1, startTs = 50 * DAY_MS), flow(2, startTs = 65 * DAY_MS)))
            db.dnsQueryDao().insertAll(listOf(dns(50 * DAY_MS), dns(65 * DAY_MS)))
            // ADR-075: the ECH names go even during a recording.
            db.echPublicNameDao().insertIgnore(listOf(ech("old.example", lastSeen = 60 * DAY_MS)))
            recording(fromTs = 60 * DAY_MS)

            val result = Retention(RoomRetentionStore(db), days = { 30 }).run(now) { it() }!!

            assertEquals(RetentionResult(flows = 1, dnsQueries = 1, echNames = 1), result)
            assertEquals(listOf(2L), db.flowDao().bySession(1).map { it.id })
            assertEquals(listOf(65 * DAY_MS), db.dnsQueryDao().all().map { it.ts })
            assertTrue(db.echPublicNameDao().all().isEmpty())
        }

    @Test
    fun aCompleteSnapshotDoesNotBlock() =
        runTest {
            db.flowDao().insertAll(listOf(flow(1, startTs = 50 * DAY_MS)))
            recording(fromTs = 10 * DAY_MS, status = "complete")

            val result = Retention(RoomRetentionStore(db), days = { 30 }).run(100 * DAY_MS) { it() }!!

            assertEquals(1L, result.flows)
        }

    @Test
    fun deletesInBlocksEachInItsOwnStep() =
        runTest {
            db.flowDao().insertAll((1L..5L).map { flow(it, startTs = DAY_MS) })
            var steps = 0
            val retention = Retention(RoomRetentionStore(db), days = { 7 }, blockRows = 2)

            val result =
                retention.run(100 * DAY_MS) {
                    steps++
                    it()
                }!!

            assertEquals(5L, result.flows)
            // Recording start, flows 2 + 2 + 1, queries 0, names.
            assertEquals(6, steps)
            assertTrue(db.flowDao().bySession(1).isEmpty())
        }

    @Test
    fun aFailingDatabaseIsCountedAndRetriedNextTime() =
        runTest {
            val failing =
                object : RetentionStore by RoomRetentionStore(db) {
                    override suspend fun activeRecording(): RecordingWindow? = throw IllegalStateException("disk I/O")
                }
            val retention = Retention(failing, days = { 30 })

            assertNull(retention.run(DAY_MS) { it() })
            assertEquals(1L, retention.errors)
            assertEquals(0L, retention.runs)
            assertNull("a failed run is not a run", retention.lastRunTs)
            assertFalse("not at every flush", retention.isDue(DAY_MS + 1))
            assertTrue("again after the retry delay", retention.isDue(DAY_MS + RetentionPolicy.RETRY_MS))
        }

    @Test
    fun aSuccessAfterAFailureIsDueAgainOnlyAfterADay() =
        runTest {
            var broken = true
            val flaky =
                object : RetentionStore by RoomRetentionStore(db) {
                    override suspend fun activeRecording(): RecordingWindow? =
                        if (broken) throw IllegalStateException("disk I/O") else null
                }
            val retention = Retention(flaky, days = { 30 })
            retention.run(DAY_MS) { it() }

            broken = false
            val later = DAY_MS + RetentionPolicy.RETRY_MS
            assertTrue(retention.run(later) { it() } != null)

            assertEquals(later, retention.lastRunTs)
            assertFalse(retention.isDue(later + RetentionPolicy.RETRY_MS))
            assertTrue(retention.isDue(later + DAY_MS))
        }

    private suspend fun recording(
        fromTs: Long,
        status: String = "recording",
    ) {
        // P10a owns the snapshot DAO: plain SQL here.
        db.useWriterConnection {
            it.executeSQL(
                "INSERT INTO reference_snapshots (name, status, fromTs, toTs, userId) " +
                    "VALUES ('ref', '$status', $fromTs, ${fromTs + 7 * DAY_MS}, 0)",
            )
        }
    }

    private companion object {
        fun flow(
            id: Long,
            startTs: Long,
            endTs: Long? = startTs + 1_000,
        ) = FlowEntity(
            id = id,
            sessionId = 1,
            uid = 10_001,
            proto = 6,
            srcPort = 40_000,
            dstIp = "192.0.2.1",
            dstPort = 443,
            domainSrc = "none",
            startTs = startTs,
            endTs = endTs,
            screenOn = true,
            upstream = "direct",
        )

        fun dns(ts: Long) =
            DnsQueryEntity(
                sessionId = 1,
                ts = ts,
                qname = "example.org",
                qtype = "A",
                rcode = 0,
                answers = "[]",
                ttl = 60,
                uidSrc = "none",
                via = "fake",
                origin = "resolver",
            )

        fun ech(
            name: String,
            lastSeen: Long,
        ) = EchPublicNameEntity(name = name, firstSeen = lastSeen, lastSeen = lastSeen)
    }

    @Test
    fun rowsExactlyAtTheCutoffAreKept() =
        runTest {
            val now = 100 * DAY_MS
            val cutoff = 70 * DAY_MS
            db.flowDao().insertAll(listOf(flow(1, startTs = cutoff - 1), flow(2, startTs = cutoff)))
            db.dnsQueryDao().insertAll(listOf(dns(cutoff - 1), dns(cutoff)))
            db.echPublicNameDao().insertIgnore(
                listOf(ech("before.example", lastSeen = cutoff - 1), ech("at.example", lastSeen = cutoff)),
            )

            val result = Retention(RoomRetentionStore(db), days = { 30 }).run(now) { it() }!!

            assertEquals(RetentionResult(flows = 1, dnsQueries = 1, echNames = 1), result)
            assertEquals(listOf(2L), db.flowDao().bySession(1).map { it.id })
            assertEquals(listOf(cutoff), db.dnsQueryDao().all().map { it.ts })
            assertEquals(listOf("at.example"), db.echPublicNameDao().all().map { it.name })
        }

    @Test
    fun recordingStartingExactlyAtAFlowKeepsIt() =
        runTest {
            db.flowDao().insertAll(listOf(flow(1, startTs = 50 * DAY_MS - 1), flow(2, startTs = 50 * DAY_MS)))
            recording(fromTs = 50 * DAY_MS)

            Retention(RoomRetentionStore(db), days = { 7 }).run(100 * DAY_MS) { it() }!!

            assertEquals(listOf(2L), db.flowDao().bySession(1).map { it.id })
        }

    @Test
    fun blocksOfFiveThousandRows() =
        runTest {
            assertEquals(5_000, RetentionPolicy.BLOCK_ROWS)
            db.flowDao().insertAll((1L..5_001L).map { flow(it, startTs = DAY_MS) })
            var steps = 0

            val result =
                Retention(RoomRetentionStore(db), days = { 7 }).run(100 * DAY_MS) {
                    steps++
                    it()
                }!!

            assertEquals(5_001L, result.flows)
            // Recording start, flows 5 000 + 1, queries 0, names.
            assertEquals(5, steps)
        }
}
