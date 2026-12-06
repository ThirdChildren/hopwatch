// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.FakeScreen
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.repo.toModel
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEvents
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DnsUidSource
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.SessionEndReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventIngestorTest {
    /** Counts the transactions and can make the next one fail. */
    private class CountingStore(
        private val delegate: IngestStore,
    ) : IngestStore by delegate {
        val batches = mutableListOf<IngestBatch>()
        var failNext = false

        /** Virtual time each transaction takes. */
        var writeDelayMs = 0L

        override suspend fun write(batch: IngestBatch): IngestWriteResult {
            batches += batch
            if (writeDelayMs > 0) delay(writeDelayMs)
            if (failNext) {
                failNext = false
                throw IllegalStateException("disk full")
            }
            return delegate.write(batch)
        }
    }

    private class Harness(
        val db: HopDatabase,
        val store: CountingStore,
        val ingestor: EventIngestor,
        var screenOn: Boolean,
    ) {
        val writes: Int get() = store.batches.size

        suspend fun consume(
            runId: Long,
            vararg json: String,
        ) = ingestor.consume(runId, events(*json))

        suspend fun flow(
            runId: Long,
            engineId: Long,
        ): FlowEntity? {
            val session = db.sessionDao().all()[(runId - 1).toInt()]
            return db.flowDao().get(FlowId.of(session.id, engineId))
        }

        fun close() = db.close()
    }

    private fun TestScope.harness(
        screenOn: Boolean = true,
        db: HopDatabase = TestDatabases.inMemory(StandardTestDispatcher(testScheduler)),
    ): Harness {
        val store = CountingStore(RoomIngestStore(db))
        lateinit var harness: Harness
        val ingestor =
            EventIngestor(
                store = store,
                scope = backgroundScope,
                engineVersion = { "engine/0.2.0+api.2" },
                appVersionName = { "0.1.0" },
                screen = FakeScreen { harness.screenOn },
                clock = { BASE_TS + testScheduler.currentTime },
                writer = StandardTestDispatcher(testScheduler),
            )
        harness = Harness(db, store, ingestor, screenOn)
        return harness
    }

    /** Long enough for any flush timer (they run in backgroundScope, which advanceUntilIdle ignores). */
    private fun TestScope.settle() {
        advanceTimeBy(SETTLE_MS)
        runCurrent()
    }

    @Test
    fun firstEventWaitsOneSecondWithTheScreenOn() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))

            advanceTimeBy(999)
            runCurrent()
            assertEquals(0, h.writes)
            assertEquals(1L, h.ingestor.stats().pendingEvents)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, h.writes)
            assertNotNull(h.flow(1, 1))
            assertEquals(0L, h.ingestor.stats().pendingEvents)
            h.close()
        }

    @Test
    fun screenOffWaitsTenSeconds() =
        runTest {
            val h = harness(screenOn = false)
            h.consume(1, open(1, ts = BASE_TS))

            advanceTimeBy(9_999)
            runCurrent()
            assertEquals(0, h.writes)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, h.writes)
            assertEquals(false, h.flow(1, 1)!!.screenOn)
            h.close()
        }

    @Test
    fun eventsArrivingWhileWaitingShareTheFlush() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            advanceTimeBy(600)
            h.consume(1, open(2, ts = BASE_TS + 600))
            advanceTimeBy(400)
            runCurrent()

            assertEquals(1, h.writes)
            assertEquals(
                2,
                h.store.batches
                    .single()
                    .newFlows.size,
            )
            h.close()
        }

    @Test
    fun fiveHundredPendingEventsAreWrittenAtOnce() =
        runTest {
            val h = harness(screenOn = false)
            h.consume(1, *(1..499).map { open(it.toLong(), ts = BASE_TS) }.toTypedArray())
            assertEquals(0, h.writes)

            h.consume(1, open(500, ts = BASE_TS))

            assertEquals("no time passed", 1, h.writes)
            assertEquals(
                500,
                h.store.batches
                    .single()
                    .newFlows.size,
            )
            settle()
            assertEquals("the timer was cancelled with the flush", 1, h.writes)
            h.close()
        }

    @Test
    fun noTimerAtRest() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            settle()
            assertEquals(1, h.writes)

            // Events that buffer nothing arm nothing.
            h.consume(1, """{"t":"events_dropped","ts":$BASE_TS,"n":3}""")
            h.consume(1, """{"t":"engine_error","ts":$BASE_TS,"code":"panic"}""")
            settle()

            assertEquals(1, h.writes)
            assertEquals(3L, h.ingestor.stats().droppedByEngine)
            assertEquals(1L, h.ingestor.stats().engineErrors)
            h.close()
        }

    @Test
    fun eventsOfOneFlowBecomeOneRow() =
        runTest {
            val h = harness()
            h.consume(
                1,
                open(1, ts = BASE_TS, extra = GEO),
                update(1, ts = BASE_TS + 100, up = 517, down = 0, extra = OUTER_SNI),
                update(
                    1,
                    ts = BASE_TS + 200,
                    up = 900,
                    down = 4_000,
                    extra = ""","domain":"www.example.org","domainSrc":"dns"""",
                ),
                update(1, ts = BASE_TS + 300, up = 1_000, down = 5_000),
                close(1, ts = BASE_TS + 400, up = 1_200, down = 6_000, reason = "fin"),
            )
            settle()

            val batch = h.store.batches.single()
            assertEquals(1, batch.newFlows.size)
            assertTrue(batch.flowChanges.isEmpty())
            val flow = h.flow(1, 1)!!.toModel()
            assertEquals(1_200L, flow.bytesUp)
            assertEquals(6_000L, flow.bytesDown)
            assertEquals("www.example.org", flow.domain)
            assertEquals(DomainSource.DNS, flow.domainSource)
            assertEquals("h2", flow.alpn)
            assertEquals(true, flow.ech)
            assertEquals(BASE_TS + 400, flow.endTs)
            assertEquals(CloseReason.FIN, flow.closeReason)
            assertEquals("US", flow.countryCode)
            assertEquals(64_500L, flow.asn)
            assertEquals("Example Org", flow.asOrg)
            h.close()
        }

    @Test
    fun laterEventsUpdateTheWrittenRow() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS), open(2, ts = BASE_TS, dst = "[2001:db8::1]"))
            settle()

            h.consume(
                1,
                update(
                    1,
                    ts = BASE_TS + 1_500,
                    up = 517,
                    down = 0,
                    extra = ""","alpn":"h2","ech":true,"echFront":"front.example"""",
                ),
                update(1, ts = BASE_TS + 2_000, up = 600, down = 9_000),
                close(2, ts = BASE_TS + 2_100, up = 0, down = 0, reason = "dial_failed", err = "unreachable"),
            )
            settle()

            assertEquals(2, h.writes)
            assertEquals(
                2,
                h.store.batches[1]
                    .flowChanges.size,
            )
            val first = h.flow(1, 1)!!.toModel()
            assertEquals(600L, first.bytesUp)
            assertEquals(9_000L, first.bytesDown)
            assertEquals("front.example", first.echFront)
            assertNull("a front never becomes the name", first.domain)
            assertEquals(DomainSource.NONE, first.domainSource)
            assertNull(first.endTs)
            val second = h.flow(1, 2)!!.toModel()
            assertEquals("2001:db8::1", second.dstIp)
            assertEquals(CloseReason.DIAL_FAILED, second.closeReason)
            assertEquals("unreachable", second.dialError)
            h.close()
        }

    @Test
    fun outerSniIsStoredAsUncertainName() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS), update(1, ts = BASE_TS + 1, up = 517, down = 0, extra = OUTER_SNI))
            settle()

            val flow = h.flow(1, 1)!!.toModel()
            assertEquals("example.org", flow.domain)
            assertEquals(DomainSource.SNI_OUTER, flow.domainSource)
            assertEquals("sni_outer", h.flow(1, 1)!!.domainSrc)
            h.close()
        }

    @Test
    fun changesOfAFlowNeverOpenedAreCounted() =
        runTest {
            val h = harness()
            h.consume(
                1,
                update(7, ts = BASE_TS, up = 1, down = 1),
                close(8, ts = BASE_TS, up = 1, down = 1, reason = "rst"),
            )
            settle()

            assertEquals(2L, h.ingestor.stats().orphanChanges)
            assertEquals(0, h.db.flowDao().countOpen())
            h.close()
        }

    @Test
    fun endOfRunClosesTheSessionAndItsOpenFlowsAsLost() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            advanceTimeBy(5_000)
            h.consume(
                1,
                open(1, ts = BASE_TS + 5_000),
                close(1, ts = BASE_TS + 5_100, up = 1, down = 1, reason = "fin"),
                open(2, ts = BASE_TS + 5_200),
            )
            advanceTimeBy(3_000)

            h.ingestor.runEnded(1)

            val session =
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .toModel()
            assertEquals(BASE_TS, session.startTs)
            assertEquals(BASE_TS + 8_000, session.endTs)
            assertEquals(SessionEndReason.STOP, session.endReason)
            assertEquals("engine/0.2.0+api.2", session.engineVersion)
            assertEquals("0.1.0", session.appVersionName)
            assertEquals(CloseReason.FIN, h.flow(1, 1)!!.toModel().closeReason)
            val lost = h.flow(1, 2)!!.toModel()
            assertEquals(CloseReason.LOST, lost.closeReason)
            assertEquals(BASE_TS + 8_000, lost.endTs)
            assertEquals(0, h.db.flowDao().countOpen())
            assertEquals(1L, h.ingestor.stats().lostFlows)
            assertEquals(1L, h.ingestor.stats().runsEnded)
            h.close()
        }

    @Test
    fun bufferedEventsAreWrittenBeforeTheSessionEnds() =
        runTest {
            val h = harness()
            h.consume(
                1,
                open(1, ts = BASE_TS),
                open(2, ts = BASE_TS),
                close(2, ts = BASE_TS + 10, up = 1, down = 1, reason = "fin"),
            )

            // No time passes: the flush timer has not fired yet.
            h.ingestor.runEnded(1)

            assertEquals(1, h.writes)
            assertEquals(CloseReason.LOST, h.flow(1, 1)!!.toModel().closeReason)
            assertEquals(CloseReason.FIN, h.flow(1, 2)!!.toModel().closeReason)
            assertEquals(0, h.db.flowDao().countOpen())
            assertEquals(1L, h.ingestor.stats().lostFlows)
            h.close()
        }

    @Test
    fun endOfRunWaitsForTheFlushInProgress() =
        runTest {
            val h = harness()
            h.store.writeDelayMs = 500
            h.consume(1, open(1, ts = BASE_TS))
            advanceTimeBy(1_100)
            runCurrent()
            // The timer's transaction runs until 1.5 s: the run ends meanwhile.
            assertEquals(1, h.writes)

            h.ingestor.runEnded(1)

            assertEquals(CloseReason.LOST, h.flow(1, 1)?.toModel()?.closeReason)
            assertEquals(0, h.db.flowDao().countOpen())
            h.close()
        }

    @Test
    fun eventsOfAnEndedRunAreStale() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            h.ingestor.runEnded(1)

            h.consume(1, open(2, ts = BASE_TS + 10))
            settle()

            assertEquals(1L, h.ingestor.stats().staleEvents)
            assertEquals(1, h.db.sessionDao().count())
            assertNull(h.flow(1, 2))
            h.close()
        }

    @Test
    fun runWithoutEventsStillHasItsSession() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            advanceTimeBy(60_000)
            h.ingestor.runEnded(1)

            val session =
                h.db
                    .sessionDao()
                    .all()
                    .single()
            assertEquals(BASE_TS, session.startTs)
            assertEquals(BASE_TS + 60_000, session.endTs)
            assertEquals(0, h.writes)
            h.close()
        }

    @Test
    fun fatalErrorEndsTheSessionAsFatal() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            h.consume(1, """{"t":"engine_error","ts":$BASE_TS,"code":"tun_read","fatal":true}""")
            h.ingestor.runEnded(1)

            assertEquals(
                "fatal",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )
            h.close()
        }

    @Test
    fun revokeWinsOverTheFatalErrorItCauses() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            h.ingestor.noteEndReason(1, SessionEndReason.REVOKE)
            h.consume(1, """{"t":"engine_error","ts":$BASE_TS,"code":"tun_read","fatal":true}""")
            h.ingestor.runEnded(1)

            assertEquals(
                "revoke",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )
            h.close()
        }

    @Test
    fun runStartedAfterTheEndDoesNotReopenTheRun() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            h.ingestor.runEnded(1)
            h.ingestor.runStarted(1)

            assertEquals(
                1,
                h.db
                    .sessionDao()
                    .all()
                    .size,
            )
            assertEquals(emptyList<Long>(), h.db.sessionDao().openSessionIds())
            h.close()
        }

    @Test
    fun runsGetSeparateSessionsAndFlowIds() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            h.ingestor.runEnded(1)
            h.consume(2, open(1, ts = BASE_TS + 10))
            h.ingestor.runEnded(2)

            val sessions = h.db.sessionDao().all()
            assertEquals(2, sessions.size)
            assertNotNull(h.db.flowDao().get(FlowId.of(sessions[0].id, 1)))
            assertNotNull(h.db.flowDao().get(FlowId.of(sessions[1].id, 1)))
            h.close()
        }

    @Test
    fun sessionsLeftOpenByAPreviousProcessAreClosedAsLost() =
        runTest {
            val db = TestDatabases.inMemory(StandardTestDispatcher(testScheduler))
            val previous = RoomIngestStore(db)
            val old = previous.createSession(1_000, "engine/0.2.0+api.2", "0.1.0")
            previous.write(
                IngestBatch(
                    newFlows = listOf(flowRow(FlowId.of(old, 1), old, startTs = 5_000)),
                    dnsQueries = listOf(dnsRow(old, ts = 7_000)),
                ),
            )
            val h = harness(db = db)

            // The new process starts the VPN before anything else: the old session must not survive.
            h.ingestor.runStarted(1)

            val sessions = h.db.sessionDao().all()
            assertEquals("lost", sessions[0].endReason)
            assertEquals(7_000L, sessions[0].endTs)
            val flow = h.db.flowDao().get(FlowId.of(old, 1))!!
            assertEquals("lost", flow.closeReason)
            assertEquals(7_000L, flow.endTs)
            assertNull("the new session stays open", sessions[1].endTs)
            assertEquals(1L, h.ingestor.stats().sessionsRecovered)
            h.close()
        }

    @Test
    fun dnsQueryTakesTheUidOfTheFirstFlowTowardsItsAnswer() =
        runTest {
            val h = harness()
            h.consume(
                1,
                dns(ts = BASE_TS, uid = -1, answers = """"203.0.113.5","2001:db8::5","alias.example.org""""),
                open(1, ts = BASE_TS + 5_000, dst = "[2001:db8::5]", uid = 10_050),
                open(2, ts = BASE_TS + 6_000, dst = "203.0.113.5", uid = 10_060),
            )
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
                    .toModel()
            assertEquals(10_050, query.uid)
            assertEquals(DnsUidSource.CORRELATED, query.uidSource)
            assertEquals(listOf("203.0.113.5", "2001:db8::5", "alias.example.org"), query.answers)
            assertEquals(1L, h.ingestor.stats().dnsCorrelated)
            h.close()
        }

    @Test
    fun correlationReachesAQueryAlreadyWritten() =
        runTest {
            val h = harness()
            h.consume(1, dns(ts = BASE_TS, uid = 1_051, answers = """"203.0.113.5""""))
            settle()
            assertEquals(
                DnsUidSource.NONE,
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
                    .toModel()
                    .uidSource,
            )

            h.consume(1, open(1, ts = BASE_TS + 29_000, dst = "203.0.113.5", uid = 1_000))
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
            assertEquals("a system UID is a valid flow owner", 1_000, query.uid)
            assertEquals("correlated", query.uidSrc)
            assertEquals(
                1,
                h.store.batches[1]
                    .dnsCorrelations.size,
            )
            h.close()
        }

    @Test
    fun flowAfterThirtyOneSecondsIsNotCorrelated() =
        runTest {
            val h = harness()
            h.consume(1, dns(ts = BASE_TS, uid = -1, answers = """"203.0.113.5""""))
            h.consume(1, open(1, ts = BASE_TS + 31_000, dst = "203.0.113.5", uid = 10_050))
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
            assertNull(query.uid)
            assertEquals("none", query.uidSrc)
            h.close()
        }

    @Test
    fun flowWithoutUidLeavesTheQueryToTheNextFlow() =
        runTest {
            val h = harness()
            h.consume(
                1,
                dns(ts = BASE_TS, uid = -1, answers = """"203.0.113.5""""),
                open(1, ts = BASE_TS + 1_000, dst = "203.0.113.5", uid = -1),
                open(2, ts = BASE_TS + 2_000, dst = "203.0.113.5", uid = 10_070),
            )
            settle()

            assertEquals(
                10_070,
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
                    .uid,
            )
            h.close()
        }

    @Test
    fun ownerUidOfTheQueryIsKept() =
        runTest {
            val h = harness()
            h.consume(
                1,
                dns(ts = BASE_TS, uid = 1_010_077, answers = """"203.0.113.5""""),
                open(1, ts = BASE_TS + 1_000, dst = "203.0.113.5", uid = 10_050),
            )
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
                    .toModel()
            assertEquals("app UID of profile 10", 1_010_077, query.uid)
            assertEquals(DnsUidSource.OWNER, query.uidSource)
            assertEquals(0L, h.ingestor.stats().dnsCorrelated)
            h.close()
        }

    @Test
    fun dnsEventsAreStoredWithEveryField() =
        runTest {
            val h = harness()
            h.consume(
                1,
                """{"t":"dns","ts":$BASE_TS,"qname":"example.org","qtype":"AAAA","rcode":2,"answers":[],""" +
                    """"uid":-1,"via":"fake","origin":"engine","ms":2001}""",
                """{"t":"dns","ts":$BASE_TS,"qname":"example.net","qtype":"A","rcode":0,"answers":["192.0.2.9"],""" +
                    """"ttl":60,"uid":10123,"via":"passive","flowId":7,"origin":"resolver"}""",
            )
            settle()

            val (failed, passive) =
                h.db
                    .dnsQueryDao()
                    .all()
                    .map { it.toModel() }
            assertEquals("AAAA", failed.qtype)
            assertEquals(2, failed.rcode)
            assertEquals(emptyList<String>(), failed.answers)
            assertEquals(0L, failed.ttl)
            assertEquals("engine", failed.origin)
            assertEquals(2_001L, failed.latencyMs)
            assertNull(failed.upstream)
            assertEquals("passive", passive.via)
            assertEquals(60L, passive.ttl)
            assertEquals(10_123, passive.uid)
            // ADR-086: flowId as flows.id, err from origin, rcode, upstream and the engine's class.
            val (failedRow, passiveRow) = h.db.dnsQueryDao().all()
            val session =
                h.db
                    .sessionDao()
                    .all()
                    .single()
            assertNull(failedRow.flowId)
            assertEquals("other", failedRow.err)
            assertEquals(FlowId.of(session.id, 7), passiveRow.flowId)
            assertNull(passiveRow.err)
            h.close()
        }

    @Test
    fun errAndFlowIdFollowAdr086() =
        runTest {
            val h = harness()
            h.consume(
                1,
                """{"t":"dns","ts":$BASE_TS,"qname":"a.example","qtype":"A","rcode":3,"answers":[],""" +
                    """"uid":-1,"via":"fake","upstream":"dot","origin":"resolver","ms":9}""",
                """{"t":"dns","ts":$BASE_TS,"qname":"b.example","qtype":"A","rcode":2,"answers":[],""" +
                    """"uid":-1,"via":"fake","upstream":"dot","origin":"engine","ms":4001,"err":"tls_verify"}""",
                """{"t":"dns","ts":$BASE_TS,"qname":"c.example","qtype":"A","rcode":2,"answers":[],""" +
                    """"uid":-1,"via":"fake","upstream":"network","origin":"engine","ms":1,"err":"no_servers"}""",
                """{"t":"dns","ts":$BASE_TS,"qname":"d.example","qtype":"A","rcode":2,"answers":[],""" +
                    """"uid":-1,"via":"fake","origin":"engine","ms":0,"err":"overload"}""",
                """{"t":"dns","ts":$BASE_TS,"qname":"e.example","qtype":"A","rcode":2,"answers":[],""" +
                    """"uid":-1,"via":"fake","upstream":"network","origin":"engine","ms":2001,"err":"timeout"}""",
                // A fake answer never stores a flowId, even if an engine sent one.
                """{"t":"dns","ts":$BASE_TS,"qname":"f.example","qtype":"A","rcode":0,"answers":[],""" +
                    """"uid":-1,"via":"fake","upstream":"network","origin":"resolver","flowId":4}""",
            )
            settle()

            val rows = h.db.dnsQueryDao().all()
            assertEquals(
                listOf("nxdomain", "dot_tls_verify", "no_servers", "overload", "network_timeout", null),
                rows.map { it.err },
            )
            assertEquals(listOf("dot", "dot", "network", null, "network", "network"), rows.map { it.upstream })
            assertTrue(rows.all { it.flowId == null })
            h.close()
        }

    @Test
    fun passiveAnswerKeepsTheUidOfItsFlowEvenForASystemUid() =
        runTest {
            val h = harness()
            h.consume(
                1,
                // A system daemon with its own DNS: the UID of the UDP/53 flow is reliable (ADR-086 point 4).
                """{"t":"dns","ts":$BASE_TS,"qname":"example.org","qtype":"A","rcode":0,""" +
                    """"answers":["203.0.113.5"],"ttl":60,"uid":1000,"via":"passive","origin":"resolver",""" +
                    """"ms":18,"flowId":3}""",
                open(1, ts = BASE_TS + 1_000, dst = "203.0.113.5", uid = 10_050),
            )
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
            assertEquals(1_000, query.uid)
            assertEquals("owner", query.uidSrc)
            assertEquals("no correlation for an owned answer", 0L, h.ingestor.stats().dnsCorrelated)
            h.close()
        }

    @Test
    fun passiveAnswerWithoutUidIsCorrelated() =
        runTest {
            val h = harness()
            h.consume(
                1,
                """{"t":"dns","ts":$BASE_TS,"qname":"example.org","qtype":"A","rcode":0,""" +
                    """"answers":["203.0.113.5"],"ttl":60,"uid":-1,"via":"passive","origin":"resolver",""" +
                    """"flowId":3}""",
                open(1, ts = BASE_TS + 1_000, dst = "203.0.113.5", uid = 10_050),
            )
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
            assertEquals(10_050, query.uid)
            assertEquals("correlated", query.uidSrc)
            h.close()
        }

    @Test
    fun fakeAnswerWithASystemUidIsStillCorrelated() =
        runTest {
            // netd (1051) asks for the apps: its UID says nothing (ADR-039 point 6).
            val h = harness()
            h.consume(
                1,
                dns(ts = BASE_TS, uid = 1_051, answers = """"203.0.113.5""""),
                open(1, ts = BASE_TS + 1_000, dst = "203.0.113.5", uid = 10_050),
            )
            settle()

            val query =
                h.db
                    .dnsQueryDao()
                    .all()
                    .single()
            assertEquals(10_050, query.uid)
            assertEquals("correlated", query.uidSrc)
            h.close()
        }

    @Test
    fun failedWriteIsCountedAndThePipelineGoesOn() =
        runTest {
            val h = harness()
            h.store.failNext = true
            h.consume(1, open(1, ts = BASE_TS), open(2, ts = BASE_TS))
            settle()
            h.consume(1, open(3, ts = BASE_TS))
            settle()

            val stats = h.ingestor.stats()
            assertEquals(1L, stats.writeErrors)
            assertEquals(2L, stats.eventsLostOnError)
            assertNull(h.flow(1, 1))
            assertNotNull(h.flow(1, 3))
            h.close()
        }

    private companion object {
        const val BASE_TS = 1_764_150_000_000L
        const val SETTLE_MS = 20_000L
        const val GEO = ""","geo":{"cc":"US","asn":64500,"org":"Example Org","acc":"country"}"""
        const val OUTER_SNI = ""","domain":"example.org","domainSrc":"sni_outer","alpn":"h2","ech":true"""

        fun events(vararg json: String): List<EngineEvent> {
            val decoded = EngineEvents.decode(json.joinToString(",", "[", "]").encodeToByteArray())
            check(decoded.size == json.size) { "test event malformed" }
            return decoded
        }

        fun open(
            id: Long,
            ts: Long,
            dst: String = "192.0.2.1",
            uid: Int = 10_001,
            extra: String = "",
        ) = """{"t":"flow_open","id":$id,"ts":$ts,"proto":6,"src":"10.111.222.1:${40_000 + id}",""" +
            """"dst":"$dst:443","uid":$uid,"domainSrc":"none"$extra}"""

        fun update(
            id: Long,
            ts: Long,
            up: Long,
            down: Long,
            extra: String = "",
        ) = """{"t":"flow_update","id":$id,"ts":$ts,"up":$up,"down":$down$extra}"""

        fun close(
            id: Long,
            ts: Long,
            up: Long,
            down: Long,
            reason: String,
            err: String? = null,
        ) = """{"t":"flow_close","id":$id,"ts":$ts,"up":$up,"down":$down,"reason":"$reason"""" +
            (err?.let { ""","err":"$it"""" } ?: "") + "}"

        fun dns(
            ts: Long,
            uid: Int,
            answers: String,
        ) = """{"t":"dns","ts":$ts,"qname":"example.org","qtype":"A","rcode":0,"answers":[$answers],""" +
            """"ttl":60,"uid":$uid,"via":"fake","upstream":"dot","origin":"resolver","ms":12}"""

        fun flowRow(
            id: Long,
            sessionId: Long,
            startTs: Long,
        ) = FlowEntity(
            id = id,
            sessionId = sessionId,
            uid = 10_001,
            proto = 6,
            srcPort = 40_000,
            dstIp = "192.0.2.1",
            dstPort = 443,
            domainSrc = "none",
            startTs = startTs,
            screenOn = true,
            upstream = "direct",
        )

        fun dnsRow(
            sessionId: Long,
            ts: Long,
        ) = DnsQueryEntity(
            sessionId = sessionId,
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
    }
}
