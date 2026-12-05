// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.FakeScreen
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.context.ScreenState
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.data.retention.Retention
import dev.hopwatch.core.data.retention.RetentionPolicy.DAY_MS
import dev.hopwatch.core.data.retention.RoomRetentionStore
import dev.hopwatch.core.engine.EngineEvents
import dev.hopwatch.core.model.FlowId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ingestor on real threads (the other tests use virtual time): flush
 * timers of 1 ms fire while the consumer keeps writing to a slow store, `runStarted` races
 * the first payload as in HopVpnService, and the session ends right after
 * the last payload, as EngineClient delivers it (ADR-068). Nothing may be
 * lost, duplicated or left open.
 */
class EventIngestorConcurrencyTest {
    @Test
    fun timersRacingTheConsumerLoseNothing() =
        runBlocking {
            val db = TestDatabases.inMemory()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ingestor =
                EventIngestor(
                    store = SlowStore(RoomIngestStore(db)),
                    scope = scope,
                    engineVersion = { "e" },
                    appVersionName = { "a" },
                    screen = FakeScreen(true),
                    policy = FlushPolicy(screenOnDelayMs = 1, screenOffDelayMs = 1, maxPendingEvents = 7),
                )
            try {
                for (runId in 1L..RUNS) {
                    scope.launch { ingestor.runStarted(runId) }
                    for (batch in 0 until BATCHES) {
                        ingestor.consume(runId, batch(batch))
                        if (batch % 4 == 0) delay(1)
                    }
                    ingestor.runEnded(runId)
                }

                assertEverythingWritten(db, ingestor, db.sessionDao().all())
            } finally {
                scope.cancel()
                db.close()
            }
        }

    /**
     * P8b: the screen turns on and off (each SCREEN_ON brings a waiting flush
     * forward, finding 40) and retention runs keep deleting old rows block by
     * block under the same lock, while the consumer writes.
     */
    @Test
    fun screenTogglesAndRetentionRacingTheConsumerLoseNothing() =
        runBlocking {
            val db = TestDatabases.inMemory()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val old =
                db.sessionDao().insert(
                    SessionEntity(
                        startTs = 1,
                        endTs = 2,
                        engineVersion = "e",
                        appVersionName = "a",
                        endReason = "stop",
                    ),
                )
            db.flowDao().insertAll((1L..OLD_FLOWS).map { oldFlow(old, it) })
            val screen = ScreenState()
            val retention = Retention(RoomRetentionStore(db), days = { 7 }, blockRows = 3)
            val ingestor =
                EventIngestor(
                    store = SlowStore(RoomIngestStore(db)),
                    scope = scope,
                    engineVersion = { "e" },
                    appVersionName = { "a" },
                    screen = screen,
                    // Fixed: the retention keeps the flows of the runs (7 days back) and deletes the old ones.
                    clock = { TS + DAY_MS },
                    policy = FlushPolicy(screenOnDelayMs = 1, screenOffDelayMs = 20, maxPendingEvents = 7),
                    retention = retention,
                )
            screen.addListener { on -> if (on) ingestor.onScreenOn() }
            val toggler =
                scope.launch {
                    var on = false
                    while (isActive) {
                        screen.record(on, System.currentTimeMillis())
                        on = !on
                        delay(2)
                    }
                }
            val retentions =
                scope.launch {
                    while (isActive) {
                        ingestor.requestRetention()
                        delay(3)
                    }
                }
            try {
                for (runId in 1L..RUNS) {
                    scope.launch { ingestor.runStarted(runId) }
                    for (batch in 0 until BATCHES) {
                        ingestor.consume(runId, batch(batch))
                        if (batch % 4 == 0) delay(1)
                    }
                    ingestor.runEnded(runId)
                }
                toggler.cancelAndJoin()
                retentions.cancelAndJoin()
                // One more complete run (it may overlap the last one requested: deletions are idempotent).
                retention.run(TS + DAY_MS) { it() }

                assertTrue(screen.changeCount > 0)
                assertTrue(retention.runs > 1)
                assertEquals(0L, retention.errors)
                assertTrue("old flows left", db.flowDao().bySession(old).isEmpty())
                assertEverythingWritten(db, ingestor, db.sessionDao().all().filter { it.id != old })
            } finally {
                scope.cancel()
                db.close()
            }
        }

    private suspend fun assertEverythingWritten(
        db: HopDatabase,
        ingestor: EventIngestor,
        sessions: List<SessionEntity>,
    ) {
        val stats = ingestor.stats()
        assertEquals(0L, stats.writeErrors)
        assertEquals(0L, stats.orphanChanges)
        assertEquals(0L, stats.duplicateFlows)
        assertEquals(0L, stats.staleEvents)
        assertEquals(RUNS.toInt(), sessions.size)
        for (session in sessions) {
            assertEquals("stop", session.endReason)
            val flows = db.flowDao().bySession(session.id)
            assertEquals(BATCHES, flows.size)
            for (flow in flows) {
                val i = FlowId.engineId(flow.id)
                val expectedUp =
                    when {
                        i < BATCHES - 2 -> i * 10 + 1
                        i < BATCHES - 1 -> i * 10
                        else -> 0L
                    }
                assertEquals(if (i < BATCHES - 2) "fin" else "lost", flow.closeReason)
                assertEquals(expectedUp, flow.bytesUp)
            }
        }
        assertEquals(0, db.flowDao().countOpen())
    }

    /** A slow disk: every transaction suspends a little, so flushes overlap the next payloads. */
    private class SlowStore(
        private val delegate: IngestStore,
    ) : IngestStore by delegate {
        override suspend fun write(batch: IngestBatch): IngestWriteResult {
            delay(1)
            return delegate.write(batch)
        }
    }

    private companion object {
        const val RUNS = 15L
        const val BATCHES = 60
        const val OLD_FLOWS = 50L

        fun oldFlow(
            sessionId: Long,
            engineId: Long,
        ) = FlowEntity(
            id = FlowId.of(sessionId, engineId),
            sessionId = sessionId,
            uid = 10_001,
            proto = 6,
            srcPort = engineId.toInt(),
            dstIp = "192.0.2.1",
            dstPort = 443,
            domainSrc = "none",
            startTs = TS - 40 * DAY_MS,
            endTs = TS - 40 * DAY_MS + 1,
            screenOn = true,
            upstream = "direct",
        )

        /** Batch b opens flow b, updates flow b-1 and closes flow b-2. */
        fun batch(b: Int) =
            buildList {
                add(
                    """{"t":"flow_open","id":$b,"ts":${TS + b},"proto":6,"src":"10.111.222.1:${40_000 + b}",""" +
                        """"dst":"192.0.2.1:443","uid":10001,"domainSrc":"none"}""",
                )
                val u = b - 1
                if (u >= 0) add("""{"t":"flow_update","id":$u,"ts":${TS + b},"up":${u * 10},"down":1}""")
                val c = b - 2
                if (c >= 0) {
                    add("""{"t":"flow_close","id":$c,"ts":${TS + b},"up":${c * 10 + 1},"down":2,"reason":"fin"}""")
                }
            }.let { EngineEvents.decode(it.joinToString(",", "[", "]").encodeToByteArray()) }

        const val TS = 1_764_150_000_000L
    }
}
