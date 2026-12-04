// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.engine.EngineEvents
import dev.hopwatch.core.model.FlowId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
                    screenOn = { true },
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

                val stats = ingestor.stats()
                assertEquals(0L, stats.writeErrors)
                assertEquals(0L, stats.orphanChanges)
                assertEquals(0L, stats.duplicateFlows)
                assertEquals(0L, stats.staleEvents)
                val sessions = db.sessionDao().all()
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
            } finally {
                scope.cancel()
                db.close()
            }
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
