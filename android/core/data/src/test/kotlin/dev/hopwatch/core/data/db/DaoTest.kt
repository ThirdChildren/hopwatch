// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.testing.TestPager
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaoTest {
    private val db = TestDatabases.inMemory()
    private val flows = db.flowDao()
    private val sessions = db.sessionDao()
    private val dns = db.dnsQueryDao()

    @After
    fun close() = db.close()

    private fun flow(
        id: Long,
        startTs: Long = 1_000,
        sessionId: Long = 1,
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

    @Test
    fun changesKeepUnsetColumnsAndNeverLowerCounters() =
        runTest {
            flows.insertAll(listOf(flow(1).copy(domain = "example.org", domainSrc = "dns", cc = "US")))

            val rows =
                flows.applyChanges(
                    id = 1,
                    bytesUp = 10,
                    bytesDown = 20,
                    domain = null,
                    domainSrc = null,
                    dnsName = "cdn.example",
                    alpn = "h2",
                    ech = true,
                    sniOuter = "outer.example",
                    echFront = "front.example",
                    cc = null,
                    asn = 64_500,
                    asOrg = "Example",
                    endTs = null,
                    closeReason = null,
                    dialError = null,
                )
            flows.applyChanges(
                id = 1,
                bytesUp = 5,
                bytesDown = 30,
                domain = null,
                domainSrc = null,
                dnsName = null,
                alpn = null,
                ech = null,
                sniOuter = null,
                echFront = null,
                cc = null,
                asn = null,
                asOrg = null,
                endTs = 9_000,
                closeReason = "fin",
                dialError = null,
            )
            // A second close never moves the end.
            flows.applyChanges(
                id = 1,
                bytesUp = 0,
                bytesDown = 0,
                domain = null,
                domainSrc = null,
                dnsName = null,
                alpn = null,
                ech = null,
                sniOuter = null,
                echFront = null,
                cc = null,
                asn = null,
                asOrg = null,
                endTs = 10_000,
                closeReason = "rst",
                dialError = null,
            )

            assertEquals(1, rows)
            val stored = flows.get(1)!!
            assertEquals(10L, stored.bytesUp)
            assertEquals(30L, stored.bytesDown)
            assertEquals("example.org", stored.domain)
            assertEquals("dns", stored.domainSrc)
            assertEquals("h2", stored.alpn)
            assertEquals(true, stored.ech)
            assertEquals("front.example", stored.echFront)
            assertEquals("outer.example", stored.sniOuter)
            assertEquals("cdn.example", stored.dnsName)
            assertEquals("US", stored.cc)
            assertEquals(64_500L, stored.asn)
            assertEquals(9_000L, stored.endTs)
            assertEquals("fin", stored.closeReason)
        }

    @Test
    fun changesOfAnUnknownFlowTouchNothing() =
        runTest {
            val rows =
                flows.applyChanges(
                    id = 42,
                    bytesUp = 1,
                    bytesDown = 1,
                    domain = null,
                    domainSrc = null,
                    dnsName = null,
                    alpn = null,
                    ech = null,
                    sniOuter = null,
                    echFront = null,
                    cc = null,
                    asn = null,
                    asOrg = null,
                    endTs = 1,
                    closeReason = "fin",
                    dialError = null,
                )

            assertEquals(0, rows)
        }

    @Test
    fun duplicateInsertIsIgnored() =
        runTest {
            flows.insertAll(listOf(flow(1)))

            val ids = flows.insertAll(listOf(flow(1).copy(uid = 5), flow(2)))

            assertEquals(-1L, ids[0])
            assertEquals(10_001, flows.get(1)!!.uid)
            assertEquals(2, flows.bySession(1).size)
        }

    @Test
    fun closingOpenFlowsTouchesOnlyThatSession() =
        runTest {
            flows.insertAll(
                listOf(
                    flow(1, startTs = 100),
                    flow(2, startTs = 5_000).copy(endTs = 6_000, closeReason = "fin"),
                    // Started after the end instant: never before its start.
                    flow(3, startTs = 9_000),
                    flow(4, sessionId = 2),
                ),
            )

            val closed = flows.closeOpenFlows(sessionId = 1, endTs = 8_000, closeReason = "lost")

            assertEquals(2, closed)
            assertEquals(8_000L, flows.get(1)!!.endTs)
            assertEquals("lost", flows.get(1)!!.closeReason)
            assertEquals("fin", flows.get(2)!!.closeReason)
            assertEquals(9_000L, flows.get(3)!!.endTs)
            assertNull(flows.get(4)!!.endTs)
            assertEquals(0, flows.countOpen(1))
        }

    @Test
    fun sessionClosesOnceAndKnowsItsLastInstant() =
        runTest {
            val id = sessions.insert(SessionEntity(startTs = 1_000, engineVersion = "e", appVersionName = "a"))
            assertEquals(1_000L, sessions.lastKnownTs(id))
            flows.insertAll(listOf(flow(1, startTs = 2_000, sessionId = id).copy(endTs = 7_000)))
            dns.insertAll(listOf(query(sessionId = id, ts = 5_000)))
            assertEquals(7_000L, sessions.lastKnownTs(id))
            assertEquals(listOf(id), sessions.openSessionIds())

            assertEquals(1, sessions.close(id, 8_000, "stop"))
            assertEquals(0, sessions.close(id, 9_000, "lost"))

            assertEquals("stop", sessions.get(id)!!.endReason)
            assertEquals(8_000L, sessions.get(id)!!.endTs)
            assertEquals(emptyList<Long>(), sessions.openSessionIds())
            assertNull(sessions.lastKnownTs(999))
        }

    @Test
    fun correlationOnlyFillsQueriesWithoutAUid() =
        runTest {
            val (none, owner) =
                dns.insertAll(listOf(query(), query().copy(uid = 10_002, uidSrc = "owner")))

            assertEquals(1, dns.setCorrelatedUid(none, 10_005))
            assertEquals(0, dns.setCorrelatedUid(owner, 10_005))
            assertEquals(0, dns.setCorrelatedUid(none, 10_006))

            assertEquals(10_005, dns.get(none)!!.uid)
            assertEquals("correlated", dns.get(none)!!.uidSrc)
            assertEquals(10_002, dns.get(owner)!!.uid)
        }

    @Test
    fun pagingIsNewestFirstWithinTheRange() =
        runTest {
            flows.insertAll((1L..30L).map { flow(it, startTs = it * 1_000) })
            val pager =
                TestPager(
                    PagingConfig(pageSize = 10, initialLoadSize = 10, enablePlaceholders = false),
                    flows.pageByStart(5_000, 25_000),
                )

            val page = pager.refresh() as PagingSource.LoadResult.Page

            assertEquals((24L downTo 15L).toList(), page.data.map { it.id })
            val next = pager.append() as PagingSource.LoadResult.Page
            assertEquals((14L downTo 5L).toList(), next.data.map { it.id })
        }

    @Test
    fun statsCountWithoutAddresses() =
        runTest {
            flows.insertAll(
                listOf(
                    flow(1).copy(domain = "a.example", domainSrc = "sni", cc = "US", asn = 1, endTs = 2_000),
                    flow(2).copy(uid = -1, dstPort = 80),
                    flow(3).copy(closeReason = "dial_failed", endTs = 1_000),
                    flow(4, startTs = 10).copy(closeReason = "lost", endTs = 20),
                ),
            )

            val all = flows.stats(Long.MIN_VALUE)
            val recent = flows.stats(500)

            assertEquals(4L, all.flows)
            assertEquals(1L, all.open)
            assertEquals(3L, all.uidKnown)
            assertEquals(1L, all.withDomain)
            assertEquals("dial failures are not TLS flows", 2L, all.tcp443)
            assertEquals(1L, all.tcp443WithDomain)
            assertEquals(1L, all.dialFailed)
            assertEquals(1L, all.lost)
            assertEquals(3L, recent.flows)
            assertEquals(0L, flows.stats(Long.MAX_VALUE).flows)
        }

    private fun query(
        sessionId: Long = 1,
        ts: Long = 1_000,
    ) = DnsQueryEntity(
        sessionId = sessionId,
        ts = ts,
        qname = "example.org",
        qtype = "A",
        rcode = 0,
        answers = "[\"192.0.2.1\"]",
        ttl = 60,
        uidSrc = "none",
        via = "fake",
        origin = "resolver",
    )
}
