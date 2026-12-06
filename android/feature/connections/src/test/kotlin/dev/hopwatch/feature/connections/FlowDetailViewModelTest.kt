// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import app.cash.turbine.test
import dev.hopwatch.core.model.App
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DnsQuery
import dev.hopwatch.core.model.DnsUidSource
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.Flow
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.Session
import dev.hopwatch.core.model.SessionEndReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FlowDetailViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val texts = FakeTexts()
    private val source = FakeSource()
    private var nowMs = 200_000L
    private var nowCalls = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() =
        FlowDetailViewModel(
            source = source,
            icons = { null },
            texts = texts,
            now = {
                nowCalls++
                nowMs
            },
            computeDispatcher = dispatcher,
        )

    private fun flow(
        uid: Int = APP_UID,
        domain: String? = null,
        domainSource: DomainSource = DomainSource.NONE,
        dnsName: String? = null,
        sniOuter: String? = null,
        echFront: String? = null,
        endTs: Long? = 160_000,
        closeReason: CloseReason? = CloseReason.FIN,
    ) = Flow(
        id = FLOW_ID,
        sessionId = 3,
        uid = uid,
        appVersionCode = 42,
        proto = Flow.PROTO_TCP,
        srcPort = 48_211,
        dstIp = "203.0.113.53",
        dstPort = 443,
        domain = domain,
        domainSource = domainSource,
        dnsName = dnsName,
        alpn = "h2",
        ech = sniOuter != null,
        sniOuter = sniOuter,
        echFront = echFront,
        countryCode = "US",
        asn = 64_500,
        asOrg = "Example Org",
        startTs = 100_000,
        endTs = endTs,
        bytesUp = 517,
        bytesDown = 40_960,
        screenOn = false,
        appForeground = null,
        upstream = Flow.UPSTREAM_DIRECT,
        closeReason = closeReason,
        dialError = null,
    )

    private suspend fun detailOf(flow: Flow): FlowDetailModel {
        source.flow.value = flow
        val vm = viewModel()
        vm.show(FLOW_ID)
        var detail: FlowDetailModel? = null
        vm.uiState.test {
            while (detail == null) {
                (awaitItem() as? FlowDetailUiState.Ready)?.let { detail = it.detail }
            }
            cancelAndIgnoreRemainingEvents()
        }
        return detail!!
    }

    private fun FlowDetailModel.row(label: Int): String =
        sections.flatMap { it.rows }.single { it.label == label }.value

    @Test
    fun sniOuterIsUncertainAndTheDnsNameIsShownNextToIt() =
        runTest(dispatcher) {
            val d =
                detailOf(
                    flow(
                        domain = "real.example",
                        domainSource = DomainSource.SNI_OUTER,
                        dnsName = "cdn.example",
                        sniOuter = "real.example",
                    ),
                )

            assertEquals("real.example", d.title)
            assertEquals(NameKind.UNCERTAIN, d.nameKind)
            assertEquals(
                listOf(
                    NameCandidateModel(
                        "real.example",
                        R.string.flow_detail_source_ech_outer,
                        texts.string(R.string.flow_detail_explain_uncertain),
                    ),
                    NameCandidateModel(
                        "cdn.example",
                        R.string.flow_detail_source_dns,
                        texts.string(R.string.flow_detail_explain_dns),
                    ),
                ),
                d.names,
            )
            assertTrue(d.namesDisagree)
            assertTrue("GREASE note", d.ech)
        }

    @Test
    fun anEchFrontAloneIsAnEncryptedNameAndStillListed() =
        runTest(dispatcher) {
            val d = detailOf(flow(sniOuter = "cloudflare-ech.com", echFront = "cloudflare-ech.com"))

            assertEquals(texts.string(R.string.connections_name_encrypted), d.title)
            assertTrue(d.encryptedName)
            assertEquals(
                listOf(
                    NameCandidateModel(
                        "cloudflare-ech.com",
                        R.string.flow_detail_source_ech_front,
                        texts.string(R.string.flow_detail_explain_front, "cloudflare-ech.com"),
                    ),
                ),
                d.names,
            )
            assertFalse(d.namesDisagree)
        }

    @Test
    fun anEchFrontNeverReplacesTheDomain() =
        runTest(dispatcher) {
            val d =
                detailOf(
                    flow(
                        domain = "site.example",
                        domainSource = DomainSource.DNS,
                        dnsName = "site.example",
                        sniOuter = "front.example",
                        echFront = "front.example",
                    ),
                )

            assertEquals("site.example", d.title)
            assertEquals(NameKind.DOMAIN, d.nameKind)
            assertFalse(d.encryptedName)
            assertEquals(
                listOf(NameSource.DNS to "site.example", NameSource.ECH_FRONT to "front.example"),
                FlowNaming.candidates(source.flow.value!!).map { it.source to it.name },
            )
            assertEquals(
                listOf(R.string.flow_detail_source_dns, R.string.flow_detail_source_ech_front),
                d.names.map { it.source },
            )
            assertTrue(d.namesDisagree)
        }

    @Test
    fun matchingNamesAreListedOnce() =
        runTest(dispatcher) {
            val d = detailOf(flow(domain = "a.example", domainSource = DomainSource.SNI, dnsName = "a.example"))

            assertEquals(listOf(NameCandidateModel("a.example", R.string.flow_detail_source_tls, null)), d.names)
            assertFalse(d.namesDisagree)
            assertFalse(d.ech)
        }

    @Test
    fun anOuterNameThatIsNeitherDomainNorFrontIsListed() {
        val names =
            FlowNaming.candidates(
                flow(domain = "inner.example", domainSource = DomainSource.SNI, sniOuter = "outer.example"),
            )

        assertEquals(
            listOf(NameSource.TLS to "inner.example", NameSource.ECH_OUTER to "outer.example"),
            names.map { it.source to it.name },
        )
    }

    @Test
    fun noNameAtAll() =
        runTest(dispatcher) {
            val d = detailOf(flow())

            assertEquals("203.0.113.53", d.title)
            assertEquals(NameKind.ADDRESS, d.nameKind)
            assertEquals(emptyList<NameCandidateModel>(), d.names)
        }

    @Test
    fun unknownUidIsAnUnknownAppWithoutLookups() =
        runTest(dispatcher) {
            val d = detailOf(flow(uid = -1))

            assertEquals(texts.string(R.string.connections_unknown_app), d.app)
            assertTrue(d.unknownApp)
            assertEquals("?", d.appInitial)
            assertEquals(emptyList<Int>(), source.appLookups)
            assertEquals(texts.string(R.string.flow_detail_value_none), d.row(R.string.flow_detail_profile))
            assertEquals("-1", d.row(R.string.flow_detail_uid))
        }

    @Test
    fun aUidWithoutAnAppRowShowsTheUid() =
        runTest(dispatcher) {
            val d = detailOf(flow(uid = 10_999))

            assertEquals(texts.string(R.string.connections_uid_app, 10_999), d.app)
            assertFalse(d.unknownApp)
        }

    @Test
    fun everyColumnIsShown() =
        runTest(dispatcher) {
            source.apps[APP_UID] =
                App(APP_UID, "org.example.app", "org.example.app", "Example", 0, isSystem = false, firstSeen = 0)
            source.versions["org.example.app" to 42L] = "4.2"
            source.session =
                Session(
                    3,
                    startTs = 50_000,
                    endTs = null,
                    engineVersion = "engine/0.2.0",
                    appVersionName = "0.1.0",
                    endReason = null,
                )

            val d = detailOf(flow(domain = "a.example", domainSource = DomainSource.SNI))

            assertEquals("Example", d.app)
            assertEquals("org.example.app", d.row(R.string.flow_detail_package))
            assertEquals(
                texts.string(R.string.flow_detail_value_version, "4.2", 42L),
                d.row(R.string.flow_detail_version),
            )
            assertEquals("48211", d.row(R.string.flow_detail_src_port))
            assertEquals("203.0.113.53", d.row(R.string.flow_detail_dst_ip))
            assertEquals("443", d.row(R.string.flow_detail_dst_port))
            assertEquals("h2", d.row(R.string.flow_detail_alpn))
            assertEquals(texts.string(R.string.flow_detail_value_asn, 64_500L), d.row(R.string.flow_detail_asn))
            assertEquals("Example Org", d.row(R.string.flow_detail_as_org))
            assertEquals("US", d.row(R.string.flow_detail_country))
            assertEquals(texts.string(R.string.flow_detail_close_fin), d.row(R.string.flow_detail_close_reason))
            assertEquals(texts.string(R.string.flow_detail_value_none), d.row(R.string.flow_detail_dial_error))
            assertEquals(
                texts.string(R.string.flow_detail_value_bytes, "40960B", "n40960"),
                d.row(R.string.flow_detail_bytes_down),
            )
            assertEquals(
                texts.string(R.string.connections_duration_minutes_seconds, 1L, 0L),
                d.row(R.string.flow_detail_duration),
            )
            assertEquals(texts.string(R.string.flow_detail_value_screen_off), d.row(R.string.flow_detail_screen))
            assertEquals(
                texts.string(R.string.flow_detail_value_foreground_unknown),
                d.row(R.string.flow_detail_foreground),
            )
            assertEquals("3", d.row(R.string.flow_detail_session_id))
            assertEquals("7", d.row(R.string.flow_detail_flow_id))
            assertEquals(texts.string(R.string.flow_detail_value_session_open), d.row(R.string.flow_detail_session_end))
            assertEquals("engine/0.2.0", d.row(R.string.flow_detail_engine_version))
        }

    @Test
    fun anOpenFlowAndAnEndedSession() =
        runTest(dispatcher) {
            source.session =
                Session(
                    3,
                    50_000,
                    endTs = 300_000,
                    engineVersion = "",
                    appVersionName = "",
                    endReason = SessionEndReason.REVOKE,
                )

            val d = detailOf(flow(endTs = null, closeReason = null))

            assertEquals(texts.string(R.string.flow_detail_value_open), d.row(R.string.flow_detail_close_reason))
            assertEquals(texts.string(R.string.flow_detail_value_open), d.row(R.string.flow_detail_end))
            assertEquals(
                "an open flow lasts until now",
                texts.string(R.string.connections_duration_minutes_seconds, 1L, 40L),
                d.row(R.string.flow_detail_duration),
            )
            assertEquals(
                texts.string(R.string.flow_detail_session_revoke),
                d.row(R.string.flow_detail_session_end_reason),
            )
            assertEquals(texts.string(R.string.flow_detail_value_none), d.row(R.string.flow_detail_engine_version))
        }

    @Test
    fun relatedDnsQueries() =
        runTest(dispatcher) {
            source.queries =
                listOf(
                    query(ts = 98_000, via = "fake", upstream = "dot", latencyMs = 12),
                    query(ts = 100_500, via = "passive", upstream = null, latencyMs = null, rcode = 3),
                )

            val d = detailOf(flow())

            assertEquals(2, d.dnsQueries.size)
            with(d.dnsQueries[0]) {
                assertEquals(texts.string(R.string.flow_detail_dns_title, "example.org", "A"), title)
                val sep = texts.string(R.string.connections_separator)
                assertEquals(
                    listOf(
                        "t98000",
                        texts.string(
                            R.string.flow_detail_dns_before,
                            texts.string(R.string.connections_duration_seconds, 2L),
                        ),
                        texts.string(R.string.flow_detail_dns_rcode_ok),
                        texts.string(R.string.flow_detail_dns_via_fake),
                        texts.string(R.string.flow_detail_dns_upstream_dot),
                        texts.string(R.string.flow_detail_dns_latency, 12L),
                    ).joinToString(sep),
                    details,
                )
                assertEquals(texts.string(R.string.flow_detail_dns_answers, "203.0.113.53"), answers)
            }
            assertTrue(d.dnsQueries[1].details.contains(texts.string(R.string.flow_detail_dns_via_passive)))
            assertTrue(d.dnsQueries[1].details.contains(texts.string(R.string.flow_detail_dns_rcode_nxdomain)))
            assertTrue(
                "a query answered just after the flow was stamped",
                d.dnsQueries[1].details.contains(
                    texts.string(
                        R.string.flow_detail_dns_after,
                        texts.string(R.string.connections_duration_seconds, 0L),
                    ),
                ),
            )
        }

    private fun query(
        ts: Long,
        via: String,
        upstream: String?,
        latencyMs: Long?,
        rcode: Int = 0,
    ) = DnsQuery(
        id = ts,
        sessionId = 3,
        ts = ts,
        qname = "example.org",
        qtype = "A",
        rcode = rcode,
        answers = listOf("203.0.113.53"),
        ttl = 60,
        uid = null,
        uidSource = DnsUidSource.NONE,
        via = via,
        upstream = upstream,
        origin = "resolver",
        latencyMs = latencyMs,
    )

    @Test
    fun onlyTheNewestDnsQueriesAreShownAndTheDetailSaysSo() =
        runTest(dispatcher) {
            val limit = FlowDetailViewModel.DNS_LIMIT
            source.queries =
                (0 until limit).map { query(ts = 99_000L - it, via = "fake", upstream = null, latencyMs = null) }
            val all = detailOf(flow())
            assertEquals(limit, all.dnsQueries.size)
            assertFalse(all.dnsTruncated)

            source.queries += query(ts = 1_000, via = "fake", upstream = null, latencyMs = null)
            val more = detailOf(flow())
            assertEquals(limit, more.dnsQueries.size)
            assertTrue(more.dnsTruncated)
        }

    @Test
    fun theDurationOfAnOpenFlowTicksWithoutReadingTheDatabaseAgain() =
        runTest(dispatcher) {
            source.flow.value = flow(endTs = null, closeReason = null)
            val vm = viewModel()
            vm.show(FLOW_ID)
            vm.uiState.test {
                assertEquals(FlowDetailUiState.Loading, awaitItem())
                val first = awaitItem() as FlowDetailUiState.Ready
                val lookups = source.appLookups.size
                assertEquals(
                    texts.string(R.string.connections_duration_minutes_seconds, 1L, 40L),
                    first.detail.row(R.string.flow_detail_duration),
                )

                nowMs += 1_000
                val next = awaitItem() as FlowDetailUiState.Ready
                assertEquals(
                    texts.string(R.string.connections_duration_minutes_seconds, 1L, 41L),
                    next.detail.row(R.string.flow_detail_duration),
                )
                assertEquals("only the duration changes", first.detail.title, next.detail.title)
                assertEquals("nothing read again", lookups, source.appLookups.size)

                source.flow.value = flow(endTs = 160_000)
                val closed = awaitItem() as FlowDetailUiState.Ready
                val calls = nowCalls
                nowMs += 120_000
                advanceTimeBy(120_000)
                expectNoEvents()
                assertEquals("a closed flow has no timer: the clock is not even read", calls, nowCalls)
                assertEquals("d160000", closed.detail.row(R.string.flow_detail_end))
            }
        }

    @Test
    fun loadingThenNotFound() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                assertEquals(FlowDetailUiState.Loading, awaitItem())
                vm.show(FLOW_ID)
                assertEquals(FlowDetailUiState.NotFound, awaitItem())
            }
        }

    @Test
    fun theDetailFollowsTheFlow() =
        runTest(dispatcher) {
            source.flow.value = flow(endTs = null, closeReason = null)
            val vm = viewModel()
            vm.show(FLOW_ID)
            vm.uiState.test {
                assertEquals(FlowDetailUiState.Loading, awaitItem())
                val first = awaitItem() as FlowDetailUiState.Ready
                assertEquals(texts.string(R.string.flow_detail_value_open), first.detail.row(R.string.flow_detail_end))
                source.flow.value = flow(endTs = 160_000)
                val next = awaitItem() as FlowDetailUiState.Ready
                assertEquals("d160000", next.detail.row(R.string.flow_detail_end))
                source.flow.value = null
                assertEquals("deleted by the retention", FlowDetailUiState.NotFound, awaitItem())
            }
        }

    private class FakeSource : FlowDetailSource {
        val flow = MutableStateFlow<Flow?>(null)
        val apps = mutableMapOf<Int, App>()
        val appLookups = mutableListOf<Int>()
        val versions = mutableMapOf<Pair<String, Long>, String>()
        var session: Session? = null
        var queries: List<DnsQuery> = emptyList()

        override fun observeFlow(id: Long) = flow

        override suspend fun app(uid: Int): App? {
            appLookups += uid
            return apps[uid]
        }

        override suspend fun session(id: Long): Session? = session

        override suspend fun versionName(
            packageName: String,
            versionCode: Long,
        ): String? = versions[packageName to versionCode]

        override suspend fun dnsQueriesBefore(
            flow: Flow,
            limit: Int,
        ): List<DnsQuery> = queries.take(limit)
    }

    private companion object {
        const val APP_UID = 10_123
        val FLOW_ID = FlowId.of(3, 7)
    }
}
