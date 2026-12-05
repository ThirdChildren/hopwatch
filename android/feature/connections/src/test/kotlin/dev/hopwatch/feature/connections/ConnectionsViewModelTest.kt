// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.paging.PagingSource
import androidx.paging.testing.asPagingSourceFactory
import androidx.paging.testing.asSnapshot
import app.cash.turbine.test
import dev.hopwatch.core.data.db.dao.FlowListRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val texts = FakeTexts()
    private val open = MutableSharedFlow<List<FlowListRow>>(replay = 1)
    private val ticks = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
    private var now = 0L
    private val iconRequests = mutableListOf<String>()
    private var historyRows: List<FlowListRow> = emptyList()
    private val queries = mutableListOf<HistoryQuery>()
    private var lastSource: PagingSource<Int, FlowListRow>? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() =
        ConnectionsViewModel(
            openFlows = { open },
            historySource = { query ->
                queries += query
                historyRows.asPagingSourceFactory()().also { lastSource = it }
            },
            icons = { pkg ->
                iconRequests += pkg
                null
            },
            texts = texts,
            now = { now },
            ticks = ticks,
            computeDispatcher = dispatcher,
        )

    private fun ready(state: LiveState): List<FlowRowModel> = (state as LiveState.Ready).rows

    @Test
    fun liveIsLoadingUntilRoomAnswersThenEmpty() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.live.test {
                assertEquals(LiveState.Loading, awaitItem())
                open.emit(emptyList())
                assertEquals(LiveState.Ready(emptyList()), awaitItem())
            }
        }

    @Test
    fun rowsAreMappedAndFormatted() =
        runTest(dispatcher) {
            now = 125_000
            open.emit(
                listOf(
                    listRow(1, domain = "example.org", domainSrc = "sni", dnsName = "cdn.example"),
                    listRow(2, domain = "outer.example", domainSrc = "sni_outer", sniOuter = "outer.example"),
                    listRow(3, echFront = "cloudflare-ech.com", sniOuter = "cloudflare-ech.com"),
                    listRow(4, screenOn = false),
                    listRow(5, uid = -1, appLabel = null, appPackage = null),
                    listRow(6, uid = 10_999, appLabel = null, appPackage = null),
                    listRow(7, domain = "same.example", domainSrc = "dns", dnsName = "same.example", endTs = 30_000),
                    listRow(
                        8,
                        dnsName = "site.example",
                        echFront = "cloudflare-ech.com",
                        sniOuter = "cloudflare-ech.com",
                    ),
                    listRow(9, endTs = 0, closeReason = "dial_failed"),
                ),
            )
            val vm = viewModel()
            vm.live.test {
                assertEquals(LiveState.Loading, awaitItem())
                val rows = ready(awaitItem()).associateBy { it.id }

                with(rows.getValue(1)) {
                    assertEquals("example.org", name)
                    assertEquals(NameKind.DOMAIN, nameKind)
                    assertTrue("dnsName differs: indicator", otherDnsName)
                    assertEquals("Example", app)
                    assertEquals("E", appInitial)
                    assertEquals("US", country)
                    assertEquals("Example Org", asOrg)
                    assertEquals(texts.string(R.string.connections_traffic, "100B", "2000B"), traffic)
                    assertEquals(
                        texts.string(
                            R.string.connections_row_time,
                            "t0",
                            texts.string(R.string.connections_duration_minutes, 2L),
                        ),
                        time,
                    )
                    assertFalse(screenOff)
                    assertFalse(failed)
                }
                assertEquals(NameKind.UNCERTAIN, rows.getValue(2).nameKind)
                assertEquals("outer.example", rows.getValue(2).name)
                assertFalse("no dnsName: no indicator", rows.getValue(2).otherDnsName)
                with(rows.getValue(3)) {
                    assertEquals("only an ECH front: never the front as the name", NameKind.ENCRYPTED, nameKind)
                    assertEquals(texts.string(R.string.connections_name_encrypted), name)
                }
                with(rows.getValue(4)) {
                    assertEquals(NameKind.ADDRESS, nameKind)
                    assertEquals("192.0.2.4", name)
                    assertTrue(screenOff)
                }
                with(rows.getValue(5)) {
                    assertEquals(texts.string(R.string.connections_unknown_app), app)
                    assertEquals("?", appInitial)
                    assertNull(icon)
                }
                assertEquals(texts.string(R.string.connections_uid_app, 10_999), rows.getValue(6).app)
                with(rows.getValue(7)) {
                    assertFalse("same name from DNS: no indicator", otherDnsName)
                    assertEquals(
                        "a closed flow lasts until its end",
                        texts.string(
                            R.string.connections_row_time,
                            "t0",
                            texts.string(R.string.connections_duration_seconds, 30L),
                        ),
                        time,
                    )
                }
                with(rows.getValue(8)) {
                    assertEquals("a DNS name wins over 'Encrypted name (ECH)'", "site.example", name)
                    assertEquals(NameKind.DOMAIN, nameKind)
                }
                assertTrue("dial_failed", rows.getValue(9).failed)
                assertEquals(setOf("org.example.app"), iconRequests.toSet())
            }
        }

    @Test
    fun aTickThatChangesNothingVisibleEmitsNothing() =
        runTest(dispatcher) {
            now = 120_000
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                val first = ready(awaitItem()).single().time

                now = 179_000
                ticks.emit(Unit)
                runCurrent()
                expectNoEvents()

                now = 180_000
                ticks.emit(Unit)
                val next = ready(awaitItem()).single().time
                assertTrue(first != next)
            }
        }

    @Test
    fun historyIsTheLast24HoursWithoutFailedAttempts() =
        runTest(dispatcher) {
            now = 100_000_000
            historyRows =
                listOf(
                    listRow(3, startTs = 99_500_000),
                    listRow(2, startTs = 99_000_000, endTs = 99_000_500, domain = "b.example", domainSrc = "sni"),
                    listRow(1, startTs = 98_000_000, endTs = 98_000_500, closeReason = "fin"),
                )
            val vm = viewModel()
            vm.onHistoryVisible(true)

            val rows = vm.history.asSnapshot()

            assertEquals(listOf(3L, 2L, 1L), rows.map { it.id })
            assertEquals("b.example", rows[1].name)
            assertEquals(
                "an open flow lasts until now",
                texts.string(
                    R.string.connections_row_time,
                    "t99500000",
                    texts.string(R.string.connections_duration_minutes, 8L),
                ),
                rows.first().time,
            )
            assertEquals(HistoryQuery(fromTs = 100_000_000 - 86_400_000, toTs = Long.MAX_VALUE), queries.first())
            assertFalse(queries.first().includeFailed)
        }

    @Test
    fun emptyHistory() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.onHistoryVisible(true)

            assertEquals(emptyList<FlowRowModel>(), vm.history.asSnapshot())
        }

    @Test
    fun hiddenHistoryDoesNotReload() =
        runTest(dispatcher) {
            historyRows = listOf(listRow(1))
            val vm = viewModel()
            backgroundScope.launch { vm.history.collect {} }
            advanceUntilIdle()
            assertEquals("nothing loads before the tab is shown", 0, queries.size)

            vm.onHistoryVisible(true)
            advanceUntilIdle()
            assertEquals(1, queries.size)

            now = 5_000
            lastSource!!.invalidate()
            advanceUntilIdle()
            assertEquals("a flush invalidates a visible list: it reloads", 2, queries.size)
            assertEquals("the 24 h window moves at every reload", 5_000 - 86_400_000L, queries.last().fromTs)

            vm.onHistoryVisible(false)
            advanceUntilIdle()
            lastSource!!.invalidate()
            advanceUntilIdle()
            assertEquals("hidden: no reload", 2, queries.size)
        }

    @Test
    fun tabSelection() {
        val vm = viewModel()
        assertEquals(ConnectionsTab.LIVE, vm.tab.value)
        vm.onTabSelected(ConnectionsTab.HISTORY)
        assertEquals(ConnectionsTab.HISTORY, vm.tab.value)
    }
}
