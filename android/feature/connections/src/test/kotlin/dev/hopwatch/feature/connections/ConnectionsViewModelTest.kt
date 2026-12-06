// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.lifecycle.SavedStateHandle
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.testing.asPagingSourceFactory
import androidx.paging.testing.asSnapshot
import app.cash.turbine.test
import dev.hopwatch.core.data.db.dao.AppOptionRow
import dev.hopwatch.core.data.db.dao.CountryOptionRow
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.repo.FlowListFilter
import dev.hopwatch.core.model.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val texts = FakeTexts()
    private val open = MutableSharedFlow<List<FlowListRow>>(replay = 1)
    private val liveFilters = mutableListOf<FlowListFilter>()

    /** Wall clock: [base] plus the virtual time of the test. */
    private var base = 0L
    private val now: () -> Long = { base + dispatcher.scheduler.currentTime }
    private val iconRequests = mutableListOf<String>()
    private var iconsVersion = 0L
    private var historyRows: List<FlowListRow> = emptyList()
    private val queries = mutableListOf<HistoryQuery>()
    private val sources = mutableListOf<RecordingSource>()
    private val choiceRanges = mutableListOf<Pair<Long, Long>>()
    private val zone = ZoneId.of("Europe/Rome")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Records the load parameters (initial key of the pager, finding 52). */
    private class RecordingSource(
        private val delegate: PagingSource<Int, FlowListRow>,
    ) : PagingSource<Int, FlowListRow>() {
        val loads = mutableListOf<LoadParams<Int>>()

        init {
            registerInvalidatedCallback { delegate.invalidate() }
        }

        override val jumpingSupported: Boolean get() = delegate.jumpingSupported

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, FlowListRow> {
            loads += params
            return delegate.load(params)
        }

        override fun getRefreshKey(state: PagingState<Int, FlowListRow>): Int? = delegate.getRefreshKey(state)
    }

    private fun viewModel(savedState: SavedStateHandle = SavedStateHandle()) =
        ConnectionsViewModel(
            openFlows = { filter ->
                liveFilters += filter
                open
            },
            historySource = { query ->
                queries += query
                RecordingSource(historyRows.asPagingSourceFactory()()).also { sources += it }
            },
            appChoices = { from, to ->
                choiceRanges += from to to
                listOf(AppOptionRow(10_200, "Zeta", 3), AppOptionRow(-1, null, 1), AppOptionRow(10_100, "alpha", 12))
            },
            countryChoices = { _, _ -> listOf(CountryOptionRow("US", 5), CountryOptionRow("IT", 2)) },
            icons = { pkg ->
                iconRequests += pkg
                null
            },
            iconsVersion = { iconsVersion },
            texts = texts,
            savedState = savedState,
            now = now,
            clock = { dispatcher.scheduler.currentTime },
            zone = { zone },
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
            base = 125_000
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
    fun aFlushThatChangesNothingVisibleEmitsNothingAndFormatsNothing() =
        runTest(dispatcher) {
            base = 120_000
            open.emit(listOf(listRow(1), listRow(2)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                val first = ready(awaitItem())
                val formatted = iconRequests.size

                // Room emits again after every flush: equal rows, new instances.
                open.emit(listOf(listRow(1), listRow(2)))
                advanceTimeBy(1_001)
                runCurrent()
                expectNoEvents()
                assertEquals("unchanged rows are not formatted again", formatted, iconRequests.size)

                // One row changes: only that row is formatted, the other keeps its instance.
                open.emit(listOf(listRow(1, bytesDown = 3_000), listRow(2)))
                val next = ready(awaitItem())
                assertEquals(formatted + 1, iconRequests.size)
                assertNotSame(first[0], next[0])
                assertSame("an unchanged row keeps its instance (no recomposition)", first[1], next[1])
            }
        }

    @Test
    fun liveChangesAtMostOncePerSecond() =
        runTest(dispatcher) {
            base = 600_000
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                awaitItem()
                open.emit(listOf(listRow(1, bytesDown = 3_000)))
                open.emit(listOf(listRow(1, bytesDown = 4_000)))
                advanceTimeBy(999)
                runCurrent()
                expectNoEvents()
                advanceTimeBy(2)
                runCurrent()
                val rows = ready(awaitItem())
                assertEquals(
                    "the latest value wins",
                    texts.string(R.string.connections_traffic, "100B", "4000B"),
                    rows[0].traffic,
                )
                expectNoEvents()
            }
        }

    @Test
    fun liveWakesUpOnlyWhenADurationChanges() =
        runTest(dispatcher) {
            base = 120_000 // the flow (startTs 0) is 2 min old: the row changes at 3 min
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                val first = ready(awaitItem()).single().time
                advanceTimeBy(59_999)
                runCurrent()
                expectNoEvents()
                advanceTimeBy(2)
                runCurrent()
                val next = ready(awaitItem()).single().time
                assertEquals(
                    texts.string(
                        R.string.connections_row_time,
                        "t0",
                        texts.string(R.string.connections_duration_minutes, 3L),
                    ),
                    next,
                )
                assertTrue(first != next)
            }
        }

    @Test
    fun aYoungFlowChangesEverySecond() =
        runTest(dispatcher) {
            base = 10_500 // 10.5 s old: next text at 11 s
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                awaitItem()
                advanceTimeBy(499)
                runCurrent()
                expectNoEvents()
                advanceTimeBy(2)
                runCurrent()
                assertTrue(
                    ready(awaitItem()).single().time.contains(texts.string(R.string.connections_duration_seconds, 11L)),
                )
            }
        }

    @Test
    fun newFormatsFormatEveryRowAgain() =
        runTest(dispatcher) {
            base = 120_000
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                awaitItem()
                val before = iconRequests.size
                texts.formats = 1
                open.emit(listOf(listRow(1)))
                advanceTimeBy(1_001)
                runCurrent()
                assertEquals("a new language formats the row again", before + 1, iconRequests.size)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun historyIsTheLast24HoursWithoutFailedAttempts() =
        runTest(dispatcher) {
            base = 100_000_000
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
    fun hiddenHistoryDoesNotReloadAndAVisibleOneFollowsAtMostEvery5Seconds() =
        runTest(dispatcher) {
            historyRows = listOf(listRow(1))
            val vm = viewModel()
            backgroundScope.launch { vm.history.collect {} }
            advanceUntilIdle()
            assertEquals("nothing loads before the tab is shown", 0, queries.size)

            vm.onHistoryVisible(true)
            runCurrent()
            assertEquals(1, queries.size)

            base = 5_000
            sources.last().invalidate() // Room: a flush changed the table
            advanceTimeBy(ConnectionsViewModel.HISTORY_REFRESH_MS - 1)
            runCurrent()
            assertEquals("a flush does not reload at once (finding 53)", 1, queries.size)
            advanceTimeBy(2)
            runCurrent()
            assertEquals("…but within 5 s", 2, queries.size)
            assertEquals(
                "the 24 h window moves at every reload",
                5_000 + dispatcher.scheduler.currentTime - 1 - 86_400_000L,
                queries.last().fromTs,
            )

            vm.onHistoryVisible(false)
            runCurrent()
            sources.last().invalidate()
            advanceTimeBy(ConnectionsViewModel.HISTORY_REFRESH_MS * 2)
            runCurrent()
            assertEquals("hidden: no reload", 2, queries.size)
        }

    /** Key of the first load of the latest pager (its initial key). */
    private fun firstKey(): Int? =
        sources
            .last()
            .loads
            .first()
            .key

    /** Collects the History like the screen does (LazyPagingItems), so the pagers load. */
    private fun TestScope.present(vm: ConnectionsViewModel) {
        val presenter =
            object : PagingDataPresenter<FlowRowModel>(dispatcher) {
                override suspend fun presentPagingDataEvent(event: PagingDataEvent<FlowRowModel>) = Unit
            }
        backgroundScope.launch { vm.history.collectLatest { presenter.collectFrom(it) } }
    }

    @Test
    fun theHistoryRestartsWhereTheListWas() =
        runTest(dispatcher) {
            historyRows = (1L..400L).map { listRow(it) }
            val vm = viewModel()
            present(vm)
            vm.onHistoryVisible(true)
            runCurrent()
            assertNull("first pager: from the top", firstKey())

            // The detail opens on top of the list at item 230 (finding 52), then closes.
            vm.onHistoryVisible(false, firstVisibleIndex = 230)
            runCurrent()
            vm.onHistoryVisible(true)
            runCurrent()
            assertEquals(2, sources.size)
            assertEquals(230 - ConnectionsViewModel.PAGE_SIZE, firstKey())

            // Other filters: from the top again.
            vm.onProtoSelected(ProtoFilter.UDP)
            runCurrent()
            assertEquals(3, sources.size)
            assertNull(firstKey())
        }

    @Test
    fun theHistoryPositionSurvivesTheProcess() =
        runTest(dispatcher) {
            historyRows = (1L..400L).map { listRow(it) }
            val saved = SavedStateHandle()
            viewModel(saved).onHistoryVisible(false, firstVisibleIndex = 120)

            val vm = viewModel(saved)
            vm.onHistoryVisible(true)
            vm.history.asSnapshot()
            assertEquals(120 - ConnectionsViewModel.PAGE_SIZE, firstKey())
        }

    @Test
    fun hidingWithoutAnIndexKeepsThePosition() =
        runTest(dispatcher) {
            historyRows = (1L..400L).map { listRow(it) }
            val vm = viewModel()
            present(vm)
            vm.onHistoryVisible(false, firstVisibleIndex = 230)
            // History -> Live -> History: hidden again before the list reported where it was.
            vm.onHistoryVisible(true)
            runCurrent()
            vm.onHistoryVisible(false)
            runCurrent()
            vm.onHistoryVisible(true)
            runCurrent()

            assertEquals(230 - ConnectionsViewModel.PAGE_SIZE, firstKey())
        }

    @Test
    fun otherFiltersAfterARestoreStartFromTheTop() =
        runTest(dispatcher) {
            historyRows = (1L..400L).map { listRow(it) }
            val saved = SavedStateHandle()
            viewModel(saved).onHistoryVisible(false, firstVisibleIndex = 120)

            // Restored, the filters change on the Live tab before the History ran a pager.
            val vm = viewModel(saved)
            vm.onProtoSelected(ProtoFilter.TCP)
            present(vm)
            vm.onHistoryVisible(true)
            runCurrent()
            assertNull(firstKey())

            vm.onHistoryVisible(false, firstVisibleIndex = 300)
            vm.onDomainChanged("example")
            advanceTimeBy(ConnectionsViewModel.DOMAIN_DEBOUNCE_MS + 1)
            vm.onHistoryVisible(true)
            runCurrent()
            assertNull("a new name is another query too", firstKey())

            vm.onHistoryVisible(false, firstVisibleIndex = 300)
            vm.onDomainChanged("example")
            vm.onChoice(ChoiceKind.APP, null)
            advanceTimeBy(ConnectionsViewModel.DOMAIN_DEBOUNCE_MS + 1)
            vm.onHistoryVisible(true)
            runCurrent()
            assertEquals("the same query keeps the position", 300 - ConnectionsViewModel.PAGE_SIZE, firstKey())
        }

    @Test
    fun aNewNameAfterARestoreStartsFromTheTop() =
        runTest(dispatcher) {
            historyRows = (1L..400L).map { listRow(it) }
            val saved = SavedStateHandle()
            viewModel(saved).onHistoryVisible(false, firstVisibleIndex = 120)

            val vm = viewModel(saved)
            vm.onDomainChanged("example")
            advanceTimeBy(ConnectionsViewModel.DOMAIN_DEBOUNCE_MS + 1)
            present(vm)
            vm.onHistoryVisible(true)
            runCurrent()

            assertNull(firstKey())
        }

    @Test
    fun theNameIsCappedAtTheLongestDomain() {
        val vm = viewModel()
        vm.onDomainChanged("a".repeat(300))
        assertEquals(253, vm.domainText.length)
    }

    @Test
    fun aChangedIconMapsTheRowsAgain() =
        runTest(dispatcher) {
            base = 120_000
            open.emit(listOf(listRow(1)))
            val vm = viewModel()
            vm.live.test {
                skipItems(1)
                awaitItem()
                val before = iconRequests.size
                open.emit(listOf(listRow(1)))
                advanceTimeBy(1_001)
                runCurrent()
                assertEquals("same icons: nothing asked again", before, iconRequests.size)

                iconsVersion = 1 // a package was updated, or a failed icon is due again
                open.emit(listOf(listRow(1)))
                advanceTimeBy(1_001)
                runCurrent()
                assertEquals("the icon is asked again", before + 1, iconRequests.size)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun thePickerOffersNoFutureDays() =
        runTest(dispatcher) {
            base =
                LocalDate
                    .of(2026, 12, 6)
                    .atTime(23, 30)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            val vm = viewModel()
            runCurrent()
            assertEquals(
                "today in Rome, not in UTC",
                utcMidnight(LocalDate.of(2026, 12, 6)),
                vm.filters.value.customPickerLatest,
            )
        }

    @Test
    fun theNameFilterWaits300MillisecondsAfterTheLastKey() =
        runTest(dispatcher) {
            val vm = viewModel()
            backgroundScope.launch { vm.live.collect {} }
            open.emit(emptyList())
            runCurrent()
            assertEquals(listOf(FlowListFilter.NONE), liveFilters)

            vm.onDomainChanged("ex")
            advanceTimeBy(200)
            vm.onDomainChanged("exa")
            advanceTimeBy(299)
            runCurrent()
            assertEquals("still typing", 1, liveFilters.size)
            assertEquals("the field shows the text at once", "exa", vm.domainText)
            advanceTimeBy(2)
            runCurrent()
            assertEquals(FlowListFilter(nameContains = "exa"), liveFilters.last())

            vm.onDomainCleared()
            runCurrent()
            assertEquals("clearing applies at once", FlowListFilter.NONE, liveFilters.last())
        }

    @Test
    fun filtersReachBothQueries() =
        runTest(dispatcher) {
            base = 10 * 86_400_000L
            val vm = viewModel()
            backgroundScope.launch { vm.live.collect {} }
            backgroundScope.launch { vm.history.collect {} }
            vm.onHistoryVisible(true)
            open.emit(emptyList())
            runCurrent()

            vm.onOpenChoices(ChoiceKind.APP)
            runCurrent()
            val alpha = (vm.choices.value as ChoicesState.Ready).choices.first { it.key == "10100" }
            vm.onChoice(ChoiceKind.APP, alpha)
            vm.onOpenChoices(ChoiceKind.COUNTRY)
            runCurrent()
            vm.onChoice(ChoiceKind.COUNTRY, (vm.choices.value as ChoicesState.Ready).choices.first { it.key == "IT" })
            vm.onProtoSelected(ProtoFilter.TCP)
            vm.onIncludeFailedChanged(true)
            vm.onRangeSelected(TimeRange.WEEK)
            runCurrent()

            val expected = FlowListFilter(uid = 10_100, countryCode = "IT", proto = Flow.PROTO_TCP)
            assertEquals(expected, liveFilters.last())
            assertEquals(
                HistoryQuery(
                    fromTs = now() - 7 * 86_400_000L,
                    toTs = Long.MAX_VALUE,
                    includeFailed = true,
                    filter = expected,
                ),
                queries.last(),
            )
            with(vm.filters.value) {
                assertEquals("alpha", app)
                assertEquals(texts.string(R.string.connections_filter_country_choice, "country:IT", "IT"), country)
                assertEquals(ProtoFilter.TCP, proto)
                assertEquals(texts.string(R.string.connections_range_week), rangeLabel)
                assertTrue(narrowed)
            }

            vm.onRangeSelected(TimeRange.HOUR)
            runCurrent()
            assertEquals(now() - 3_600_000L, queries.last().fromTs)

            vm.onClearFilters()
            runCurrent()
            assertEquals(FlowListFilter.NONE, liveFilters.last())
            assertEquals(HistoryQuery(now() - 86_400_000L, Long.MAX_VALUE), queries.last())
            assertFalse(vm.filters.value.narrowed)
        }

    @Test
    fun aCustomRangeCoversWholeLocalDays() =
        runTest(dispatcher) {
            val vm = viewModel()
            backgroundScope.launch { vm.history.collect {} }
            vm.onHistoryVisible(true)
            val first = LocalDate.of(2026, 10, 24)
            val last = LocalDate.of(2026, 10, 25) // the clocks go back in Rome that night: a 25-hour day
            vm.onCustomRange(utcMidnight(last), utcMidnight(first)) // in any order
            runCurrent()

            val from = first.atStartOfDay(zone).toInstant().toEpochMilli()
            val to =
                last
                    .plusDays(1)
                    .atStartOfDay(zone)
                    .toInstant()
                    .toEpochMilli()
            assertEquals(from, queries.last().fromTs)
            assertEquals(to, queries.last().toTs)
            assertEquals(49L * 3_600_000, to - from)
            with(vm.filters.value) {
                assertEquals(TimeRange.CUSTOM, range)
                assertEquals(
                    texts.string(R.string.connections_range_custom, "day2026-10-24", "day2026-10-25"),
                    rangeLabel,
                )
                assertEquals(utcMidnight(first), customPickerStart)
                assertEquals(utcMidnight(last), customPickerEnd)
            }

            vm.onCustomRange(utcMidnight(first), utcMidnight(first))
            runCurrent()
            assertEquals("one day: one date", "day2026-10-24", vm.filters.value.rangeLabel)
        }

    @Test
    fun filtersSurviveTheProcess() =
        runTest(dispatcher) {
            val saved = SavedStateHandle()
            val before = viewModel(saved)
            before.onOpenChoices(ChoiceKind.APP)
            runCurrent()
            before.onChoice(
                ChoiceKind.APP,
                (before.choices.value as ChoicesState.Ready).choices.first { it.key == "10200" },
            )
            before.onDomainChanged("example")
            before.onProtoSelected(ProtoFilter.UDP)
            before.onCustomRange(utcMidnight(LocalDate.of(2026, 12, 1)), utcMidnight(LocalDate.of(2026, 12, 3)))
            before.onIncludeFailedChanged(true)
            before.onTabSelected(ConnectionsTab.HISTORY)
            runCurrent()

            val after = viewModel(saved)
            backgroundScope.launch { after.live.collect {} }
            open.emit(emptyList())
            runCurrent()
            assertEquals(before.filters.value.copy(listKey = 0), after.filters.value.copy(listKey = 0))
            assertEquals("the chip keeps the label of the menu", "Zeta", after.filters.value.app)
            assertEquals("example", after.domainText)
            assertEquals(ConnectionsTab.HISTORY, after.tab.value)
            assertEquals(
                "the restored name filter applies at once",
                FlowListFilter(uid = 10_200, proto = Flow.PROTO_UDP, nameContains = "example"),
                liveFilters.last(),
            )
        }

    @Test
    fun aCorruptSavedStateFallsBackToTheDefaults() {
        val saved =
            SavedStateHandle(
                mapOf(
                    "filter.range" to "CUSTOM", // without its days
                    "filter.proto" to "SCTP",
                    "connections.tab" to "MAP",
                ),
            )
        val vm = viewModel(saved)
        dispatcher.scheduler.runCurrent()
        assertEquals(TimeRange.DAY, vm.filters.value.range)
        assertEquals(ProtoFilter.ALL, vm.filters.value.proto)
        assertEquals(ConnectionsTab.LIVE, vm.tab.value)

        val reversed =
            SavedStateHandle(
                mapOf("filter.range" to "CUSTOM", "filter.customFrom" to 2_000L, "filter.customTo" to 2_000L),
            )
        val empty = viewModel(reversed)
        dispatcher.scheduler.runCurrent()
        assertEquals("an empty or reversed custom range is the default", TimeRange.DAY, empty.filters.value.range)
        assertNull(empty.filters.value.customPickerStart)
    }

    @Test
    fun choicesAreReadForTheRangeAndSortedByName() =
        runTest(dispatcher) {
            base = 50_000_000
            val vm = viewModel()
            vm.onRangeSelected(TimeRange.HOUR)
            vm.onOpenChoices(ChoiceKind.APP)
            assertEquals(ChoicesState.Loading(ChoiceKind.APP), vm.choices.value)
            runCurrent()

            val apps = (vm.choices.value as ChoicesState.Ready).choices
            assertEquals(
                "sorted by name, case aside",
                listOf("alpha", "Zeta"),
                apps.map { it.label }.filter { it == "alpha" || it == "Zeta" },
            )
            assertTrue(apps.any { it.key == "-1" && it.label == texts.string(R.string.connections_unknown_app) })
            assertEquals(
                texts.quantity(R.plurals.connections_filter_flows, 12, "n12"),
                apps.first { it.key == "10100" }.detail,
            )
            assertEquals((now() - 3_600_000L) to Long.MAX_VALUE, choiceRanges.single())

            vm.onDismissChoices()
            assertEquals(ChoicesState.Closed, vm.choices.value)
            vm.onOpenChoices(ChoiceKind.COUNTRY)
            runCurrent()
            assertEquals(
                listOf("IT", "US"),
                (vm.choices.value as ChoicesState.Ready).choices.map { it.key },
            )
        }

    @Test
    fun theListKeyChangesOnlyWithTheQuery() =
        runTest(dispatcher) {
            val vm = viewModel()
            runCurrent()
            val first = vm.filters.value.listKey
            vm.onDomainChanged("a")
            runCurrent()
            assertEquals("typing does not move the list", first, vm.filters.value.listKey)
            advanceTimeBy(301)
            runCurrent()
            val second = vm.filters.value.listKey
            assertTrue(second != first)
            vm.onOpenChoices(ChoiceKind.APP)
            runCurrent()
            vm.onDismissChoices()
            runCurrent()
            assertEquals("a menu is not a query", second, vm.filters.value.listKey)
        }

    @Test
    fun hintsFollowTheFilters() =
        runTest(dispatcher) {
            val vm = viewModel()
            runCurrent()
            val day = texts.string(R.string.connections_range_day)
            assertEquals(texts.string(R.string.connections_history_hint, day), vm.listTexts.value.historyHint)
            assertEquals(texts.string(R.string.connections_live_hint), vm.listTexts.value.liveHint)
            vm.onIncludeFailedChanged(true)
            runCurrent()
            assertEquals(texts.string(R.string.connections_history_hint_failed, day), vm.listTexts.value.historyHint)
            vm.onProtoSelected(ProtoFilter.UDP)
            runCurrent()
            assertEquals(
                texts.string(R.string.connections_history_hint_filtered_failed, day),
                vm.listTexts.value.historyHint,
            )
            assertEquals(texts.string(R.string.connections_live_empty_filtered), vm.listTexts.value.liveEmpty)
            assertEquals(
                texts.string(R.string.connections_history_empty_filtered, day),
                vm.listTexts.value.historyEmpty,
            )
        }

    @Test
    fun tabSelection() {
        val vm = viewModel()
        assertEquals(ConnectionsTab.LIVE, vm.tab.value)
        vm.onTabSelected(ConnectionsTab.HISTORY)
        assertEquals(ConnectionsTab.HISTORY, vm.tab.value)
    }

    private fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
