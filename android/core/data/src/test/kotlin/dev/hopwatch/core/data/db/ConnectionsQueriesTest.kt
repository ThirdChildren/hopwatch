// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.testing.TestPager
import app.cash.turbine.test
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.data.repo.toModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Queries of the connection lists and of the flow detail (P9a). */
class ConnectionsQueriesTest {
    private val db = TestDatabases.inMemory()
    private val flows = db.flowDao()
    private val repository = FlowRepository(db)

    @After
    fun close() = db.close()

    private fun flow(
        id: Long,
        startTs: Long = 1_000,
        uid: Int = APP_UID,
        endTs: Long? = null,
        closeReason: String? = null,
        dstIp: String = "192.0.2.1",
    ) = FlowEntity(
        id = id,
        sessionId = 1,
        uid = uid,
        proto = 6,
        srcPort = 40_000,
        dstIp = dstIp,
        dstPort = 443,
        domainSrc = "none",
        startTs = startTs,
        endTs = endTs,
        screenOn = true,
        upstream = "direct",
        closeReason = closeReason,
    )

    private fun app(uid: Int = APP_UID) =
        AppEntity(
            uid = uid,
            packageName = "org.example.app",
            name = "org.example.app",
            label = "Example",
            userId = 0,
            isSystem = false,
            firstSeen = 0,
        )

    private fun query(
        ts: Long,
        answers: List<String>,
        qname: String = "example.org",
    ) = DnsQueryEntity(
        sessionId = 1,
        ts = ts,
        qname = qname,
        qtype = "A",
        rcode = 0,
        answers = AnswersJson.encode(answers),
        ttl = 60,
        uidSrc = "none",
        via = "fake",
        origin = "resolver",
    )

    @Test
    fun liveListsOnlyOpenFlowsNewestFirstWithTheirApp() =
        runTest {
            db.appDao().insertIgnore(listOf(app()))
            flows.insertAll(
                listOf(
                    flow(1, startTs = 1_000),
                    flow(2, startTs = 3_000, uid = -1),
                    flow(3, startTs = 2_000, endTs = 2_500, closeReason = "fin"),
                    flow(4, startTs = 4_000, uid = 10_999),
                ),
            )

            val rows = repository.openFlows().first()

            assertEquals(listOf(4L, 2L, 1L), rows.map { it.id })
            assertEquals(listOf(null, null, "Example"), rows.map { it.appLabel })
            assertEquals("org.example.app", rows.last().appPackage)
            assertEquals(listOf(4L), repository.openFlows(limit = 1).first().map { it.id })
        }

    @Test
    fun liveIsEmittedAgainAfterAWrite() =
        runTest {
            repository.openFlows().test {
                assertEquals(emptyList<FlowListRow>(), awaitItem())
                flows.insertAll(listOf(flow(1)))
                assertEquals(listOf(1L), awaitItem().map { it.id })
                flows.applyChanges(
                    1,
                    0,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    9_000,
                    "fin",
                    null,
                )
                assertEquals(emptyList<FlowListRow>(), awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun historyHidesFailedAttemptsUnlessAsked() =
        runTest {
            db.appDao().insertIgnore(listOf(app()))
            flows.insertAll(
                listOf(
                    flow(1, startTs = 1_000, endTs = 2_000, closeReason = "fin"),
                    flow(2, startTs = 2_000, endTs = 2_000, closeReason = "dial_failed"),
                    flow(3, startTs = 3_000),
                    flow(4, startTs = 500),
                    flow(5, startTs = 9_000),
                ),
            )

            assertEquals(listOf(3L, 1L), page(repository.flowList(1_000, 9_000)).map { it.id })
            assertEquals(
                listOf(3L, 2L, 1L),
                page(repository.flowList(1_000, 9_000, includeFailed = true)).map { it.id },
            )
            assertEquals("Example", page(repository.flowList(1_000, 9_000)).first().appLabel)
        }

    private suspend fun page(source: PagingSource<Int, FlowListRow>): List<FlowListRow> {
        val pager = TestPager(PagingConfig(pageSize = 10, enablePlaceholders = false), source)
        return (pager.refresh() as PagingSource.LoadResult.Page).data
    }

    @Test
    fun observedFlowFollowsItsChanges() =
        runTest {
            repository.observeFlow(1).test {
                assertNull(awaitItem())
                flows.insertAll(listOf(flow(1)))
                assertEquals(0L, awaitItem()!!.bytesUp)
                flows.applyChanges(
                    1,
                    10,
                    20,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                )
                assertEquals(10L, awaitItem()!!.bytesUp)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun observedFlowIgnoresWritesToOtherFlows() =
        runTest {
            flows.insertAll(listOf(flow(1)))
            repository.observeFlow(1).test {
                assertEquals(0L, awaitItem()!!.bytesUp)
                // Room re-runs the query at every write to `flows`: the same row must not come out again.
                flows.insertAll(listOf(flow(2)))
                repository.openFlows().first { rows -> rows.size == 2 }
                flows.applyChanges(
                    1,
                    10,
                    20,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                )
                assertEquals("a write to flow 2 is not a change of flow 1", 10L, awaitItem()!!.bytesUp)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun dnsQueriesBeforeAFlowMatchTheExactAddressInTheWindow() =
        runTest {
            val opened = flow(1, startTs = 100_000, dstIp = "10.0.0.1").toModel()
            db.dnsQueryDao().insertAll(
                listOf(
                    query(ts = 70_000, answers = listOf("10.0.0.1"), qname = "edge.example"),
                    query(ts = 69_999, answers = listOf("10.0.0.1"), qname = "too.early"),
                    query(ts = 95_000, answers = listOf("10.0.0.10", "10.0.0.2"), qname = "other.ip"),
                    query(ts = 99_000, answers = listOf("cname.example", "10.0.0.1"), qname = "www.example"),
                    query(ts = 101_000, answers = listOf("10.0.0.1"), qname = "slack.example"),
                    query(ts = 101_001, answers = listOf("10.0.0.1"), qname = "too.late"),
                ),
            )

            val found = repository.dnsQueriesBefore(opened)

            assertEquals(listOf("slack.example", "www.example", "edge.example"), found.map { it.qname })
            assertEquals(listOf("cname.example", "10.0.0.1"), found[1].answers)
        }

    @Test
    fun theLimitCountsOnlyAnswersWithTheExactAddress() =
        runTest {
            val opened = flow(1, startTs = 100_000, dstIp = "10.0.0.1").toModel()
            db.dnsQueryDao().insertAll(
                listOf(
                    query(ts = 99_000, answers = listOf("10.0.0.1"), qname = "right.example"),
                    query(ts = 99_500, answers = listOf("10.0.0.12"), qname = "prefix.example"),
                    query(ts = 99_600, answers = listOf("110.0.0.1"), qname = "suffix.example"),
                ),
            )

            assertEquals(
                "a longer address must not use up the limit",
                listOf("right.example"),
                repository.dnsQueriesBefore(opened, limit = 1).map { it.qname },
            )
        }

    @Test
    fun answersThatDoNotDecodeToTheAddressNeverMatch() =
        runTest {
            val opened = flow(1, startTs = 100_000, dstIp = "10.0.0.1").toModel()
            db.dnsQueryDao().insertAll(
                listOf(
                    query(ts = 99_000, answers = emptyList(), qname = "truncated.example")
                        .copy(answers = "[\"10.0.0.1\""),
                    query(ts = 98_000, answers = emptyList(), qname = "object.example")
                        .copy(answers = "[{\"ip\":\"10.0.0.1\"}]"),
                ),
            )

            assertEquals(emptyList<String>(), repository.dnsQueriesBefore(opened).map { it.qname })
        }

    @Test
    fun ipv6AddressesMatchToo() =
        runTest {
            val opened = flow(1, startTs = 100_000, dstIp = "2001:db8::1").toModel()
            db.dnsQueryDao().insertAll(
                listOf(
                    query(ts = 99_000, answers = listOf("2001:db8::1")),
                    query(ts = 99_000, answers = listOf("2001:db8::10")),
                ),
            )

            assertEquals(1, repository.dnsQueriesBefore(opened).size)
        }

    @Test
    fun sessionAndVersionName() =
        runTest {
            val id = db.sessionDao().insert(SessionEntity(startTs = 5, engineVersion = "e", appVersionName = "a"))
            db.appDao().insertVersionsIgnore(listOf(AppVersionEntity("org.example.app", 7, "1.7", 0)))

            assertEquals(5L, repository.session(id)!!.startTs)
            assertNull(repository.session(id + 1))
            assertEquals("1.7", repository.versionName("org.example.app", 7))
            assertNull(repository.versionName("org.example.app", 8))
        }

    private companion object {
        const val APP_UID = 10_123
    }
}
