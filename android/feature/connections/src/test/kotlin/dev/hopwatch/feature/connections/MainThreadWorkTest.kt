// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.paging.testing.asPagingSourceFactory
import androidx.paging.testing.asSnapshot
import app.cash.turbine.test
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.model.App
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DnsQuery
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.Flow
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.Session
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * ADR-062 for the connection screens: rows and detail are built on the
 * compute dispatcher, a refresh that changes nothing visible never wakes the
 * main thread, and nothing keeps running once the screen stops collecting.
 * Main and compute are two dispatchers on one scheduler, so the test can tell
 * them apart.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainThreadWorkTest {
    private val scheduler = TestCoroutineScheduler()
    private val compute: TestDispatcher = StandardTestDispatcher(scheduler, name = "compute")
    private val main = CountingDispatcher(StandardTestDispatcher(scheduler, name = "main"))
    private val iconContexts = mutableListOf<ContinuationInterceptor?>()
    private val icons: suspend (String) -> ImageBitmap? = {
        iconContexts += currentCoroutineContext()[ContinuationInterceptor]
        null
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Counts the tasks sent to the main dispatcher. */
    @OptIn(InternalCoroutinesApi::class)
    private class CountingDispatcher(
        private val delegate: TestDispatcher,
    ) : CoroutineDispatcher(),
        Delay by delegate {
        var dispatched = 0

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            dispatched++
            delegate.dispatch(context, block)
        }
    }

    @Test
    fun liveRowsAreBuiltOffMainAndAnUnchangedFlushNeverReachesMain() =
        runTest(compute) {
            val open = MutableSharedFlow<List<FlowListRow>>(replay = 1)
            open.emit(listOf(listRow(1)))
            val vm =
                ConnectionsViewModel(
                    openFlows = { open },
                    historySource = { error("History is not shown") },
                    appChoices = { _, _ -> emptyList() },
                    countryChoices = { _, _ -> emptyList() },
                    icons = icons,
                    texts = FakeTexts(),
                    savedState = SavedStateHandle(),
                    now = { 120_000 + scheduler.currentTime },
                    clock = { scheduler.currentTime },
                    computeDispatcher = compute,
                )

            vm.live.test {
                assertEquals(LiveState.Loading, awaitItem())
                assertTrue(awaitItem() is LiveState.Ready)
                assertEquals(listOf<ContinuationInterceptor>(compute), iconContexts.distinct())

                val before = main.dispatched
                open.emit(listOf(listRow(1))) // a flush that did not change this flow
                advanceTimeBy(5_000) // same minute: nothing visible changes
                runCurrent()
                expectNoEvents()
                assertEquals("an unchanged list must not wake the main thread", before, main.dispatched)
            }
            runCurrent()
            assertEquals("Live not collected: Room no longer observed", 0, open.subscriptionCount.value)
            val idle = scheduler.currentTime
            advanceUntilIdle()
            assertEquals("Live not collected: no timer left", idle, scheduler.currentTime)
        }

    @Test
    fun historyPagesAreMappedOffMain() =
        runTest(compute) {
            val vm =
                ConnectionsViewModel(
                    openFlows = { emptyFlow() },
                    historySource = { listOf(listRow(1), listRow(2)).asPagingSourceFactory()() },
                    appChoices = { _, _ -> emptyList() },
                    countryChoices = { _, _ -> emptyList() },
                    icons = icons,
                    texts = FakeTexts(),
                    savedState = SavedStateHandle(),
                    now = { 0 },
                    computeDispatcher = compute,
                )
            vm.onHistoryVisible(true)

            assertEquals(listOf(1L, 2L), vm.history.asSnapshot().map { it.id })
            assertEquals(listOf<ContinuationInterceptor>(compute), iconContexts.distinct())
        }

    @Test
    fun detailIsBuiltOffMainAndAnEqualFlowNeverReachesMain() =
        runTest(compute) {
            val flows = MutableSharedFlow<Flow?>(replay = 1)
            val vm =
                FlowDetailViewModel(
                    source = DetailSource(flows),
                    icons = icons,
                    texts = FakeTexts(),
                    now = { 200_000 },
                    computeDispatcher = compute,
                )
            vm.show(FLOW_ID)
            flows.emit(FLOW)

            vm.uiState.test {
                assertEquals(FlowDetailUiState.Loading, awaitItem())
                assertTrue(awaitItem() is FlowDetailUiState.Ready)
                assertEquals(listOf<ContinuationInterceptor>(compute), iconContexts.distinct())

                val before = main.dispatched
                flows.emit(FLOW.copy()) // a flush that did not change this flow
                runCurrent()
                expectNoEvents()
                assertEquals("an unchanged detail must not wake the main thread", before, main.dispatched)
            }
            runCurrent()
            assertEquals("detail not collected: the flow is no longer observed", 0, flows.subscriptionCount.value)
        }

    private class DetailSource(
        private val flows: kotlinx.coroutines.flow.Flow<Flow?>,
    ) : FlowDetailSource {
        override fun observeFlow(id: Long) = flows

        override suspend fun app(uid: Int): App =
            App(uid, "org.example.app", "org.example.app", "Example", 0, isSystem = false, firstSeen = 0)

        override suspend fun session(id: Long): Session? = null

        override suspend fun versionName(
            packageName: String,
            versionCode: Long,
        ): String? = null

        override suspend fun dnsQueriesBefore(
            flow: Flow,
            limit: Int,
        ): List<DnsQuery> = emptyList()
    }

    private companion object {
        val FLOW_ID = FlowId.of(3, 7)
        val FLOW =
            Flow(
                id = FLOW_ID,
                sessionId = 3,
                uid = 10_123,
                appVersionCode = null,
                proto = Flow.PROTO_TCP,
                srcPort = 48_211,
                dstIp = "203.0.113.53",
                dstPort = 443,
                domain = "a.example",
                domainSource = DomainSource.SNI,
                dnsName = null,
                alpn = null,
                ech = false,
                sniOuter = null,
                echFront = null,
                countryCode = null,
                asn = null,
                asOrg = null,
                startTs = 100_000,
                endTs = 160_000,
                bytesUp = 1,
                bytesDown = 2,
                screenOn = true,
                appForeground = null,
                upstream = Flow.UPSTREAM_DIRECT,
                closeReason = CloseReason.FIN,
                dialError = null,
            )
    }
}
