// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import app.cash.turbine.test
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.data.settings.SettingsValues
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DotPresets
import dev.hopwatch.core.engine.DotServer
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineController
import dev.hopwatch.core.engine.EngineErrorCode
import dev.hopwatch.core.engine.EngineEventSink
import dev.hopwatch.core.engine.EngineException
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.geo.GeoDbState
import dev.hopwatch.geo.GeoStatus
import dev.hopwatch.ui.about.OwnDns
import dev.hopwatch.vpn.DnsStatus
import dev.hopwatch.vpn.DnsUpstreamAlert
import dev.hopwatch.vpn.DnsUpstreamStatus
import dev.hopwatch.vpn.DotHealth
import dev.hopwatch.vpn.PrivateDnsState
import dev.hopwatch.vpn.VpnError
import dev.hopwatch.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val vpnState = MutableStateFlow<VpnState>(VpnState.Off)
    private var statsCalls = 0

    /** Engine counters returned by the n-th poll (1-based). */
    private var statsSource: (Int) -> EngineStats = { EngineStats(tcpActive = it.toLong()) }
    private val formattedBytes = mutableListOf<Long>()
    private var networkPermission = true
    private var localNetworkPermission = true
    private val ready = EngineStatus.Ready(engineVersion = "engine/0.2.0+api.2")
    private val dnsStatus = MutableStateFlow<DnsStatus?>(null)
    private val geoStatus = MutableStateFlow(GeoStatus())
    private val dnsUpstream = MutableStateFlow<DnsUpstreamStatus?>(null)
    private val settingsValues = MutableStateFlow(SettingsValues())
    private var useNetworkDnsCalls = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        debugBuild: Boolean = false,
        version: () -> String = { "engine/0.2.0+api.2" },
    ) = HomeViewModel(
        engine = FakeEngineBinding(version),
        vpnState = vpnState,
        stats = {
            statsCalls++
            statsSource(statsCalls)
        },
        hasNetworkPermission = { networkPermission },
        hasLocalNetworkPermission = { localNetworkPermission },
        // Shown precision: whole kilobytes.
        formatBytes = {
            formattedBytes += it
            "${it / 1_000} kB"
        },
        debugBuild = debugBuild,
        dnsStatus = dnsStatus,
        geoStatus = geoStatus,
        dnsUpstream = dnsUpstream,
        settingsValues = settingsValues,
        useNetworkDns = { useNetworkDnsCalls++ },
        ioDispatcher = dispatcher,
        computeDispatcher = dispatcher,
    )

    private fun shown(
        tcpActive: Long = 0,
        udpActive: Long = 0,
        bytesUp: String = "0 kB",
        bytesDown: String = "0 kB",
        protectErrors: Long = 0,
    ) = HomeStats(tcpActive, udpActive, bytesUp, bytesDown, protectErrors)

    @Test
    fun showsCompatibleEngineVersion() =
        runTest(dispatcher) {
            viewModel().uiState.test {
                assertEquals(HomeUiState(), awaitItem())
                assertEquals(HomeUiState(engine = ready), awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun dnsStateIsShownOnlyWhileTheVpnIsOn() =
        runTest(dispatcher) {
            val strict = DnsStatus(intercept = true, privateDns = PrivateDnsState.Strict("dns.example"))
            viewModel().uiState.test {
                skipItems(2)
                // A stale value from a stopping service is not shown with the VPN off.
                dnsStatus.value = strict
                expectNoEvents()

                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                assertEquals(strict, awaitItem().dns)

                // The counters of the running VPN arrive too: wait for the DNS change.
                val notApplied = strict.copy(privateDns = PrivateDnsState.StrictNotApplied("dns.example"))
                dnsStatus.value = notApplied
                var state = awaitItem()
                while (state.dns != notApplied) state = awaitItem()

                vpnState.value = VpnState.Stopping
                state = awaitItem()
                while (state.vpn != VpnState.Stopping) state = awaitItem()
                assertNull(state.dns)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun geoStateFollowsTheDatabases() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                assertEquals(GeoSummary.Loading, awaitItem().geo)
                skipItems(1)

                geoStatus.value =
                    GeoStatus(
                        GeoDbState.Loaded("DBIP-Country-Lite", "2026-12"),
                        GeoDbState.Loaded("DBIP-ASN-Lite", null),
                    )
                assertEquals(GeoSummary.Ready(countryMonth = "2026-12", asnMonth = null), awaitItem().geo)

                geoStatus.value = GeoStatus(GeoDbState.Failed, GeoDbState.Loaded("DBIP-ASN-Lite", "2026-12"))
                assertEquals(GeoSummary.Unavailable, awaitItem().geo)
            }
        }

    @Test
    fun informazioniGetsTheGeoStateWithoutPolling() =
        runTest(dispatcher) {
            geoStatus.value = GeoStatus(GeoDbState.Absent, GeoDbState.Absent)
            vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
            val vm = viewModel()

            vm.geo.test {
                assertEquals(GeoSummary.Absent, awaitItem())
                geoStatus.value = GeoStatus(GeoDbState.Failed, GeoDbState.Absent)
                assertEquals(GeoSummary.Unavailable, awaitItem())
            }
            assertEquals(0, statsCalls)
        }

    @Test
    fun dnsNoteOfEveryState() {
        val strict = PrivateDnsState.Strict("dns.example")
        assertEquals(
            DnsNote.SETTINGS_UNREADABLE,
            DnsNote.of(DnsStatus(intercept = false, privateDns = strict, settingsUnreadable = true)),
        )
        assertEquals(DnsNote.INTERCEPT_OFF, DnsNote.of(DnsStatus(intercept = false, privateDns = strict)))
        assertEquals(DnsNote.READING, DnsNote.of(DnsStatus(intercept = true, privateDns = PrivateDnsState.Unknown)))
        assertEquals(
            DnsNote.VISIBLE,
            DnsNote.of(DnsStatus(intercept = true, privateDns = PrivateDnsState.OffOrOpportunistic)),
        )
        assertEquals(DnsNote.STRICT, DnsNote.of(DnsStatus(intercept = true, privateDns = strict)))
        assertEquals(
            DnsNote.STRICT_NOT_APPLIED,
            DnsNote.of(DnsStatus(intercept = true, privateDns = PrivateDnsState.StrictNotApplied("dns.example"))),
        )
    }

    @Test
    fun theOnTextSaysWhetherDnsIsIncluded() {
        // Privacy review of P7b, L3.
        assertEquals(VpnOnDns.UNKNOWN, HomeUiState().vpnOnDns)
        assertEquals(
            VpnOnDns.INCLUDED,
            HomeUiState(dns = DnsStatus(intercept = true, privateDns = PrivateDnsState.Unknown)).vpnOnDns,
        )
        assertEquals(
            VpnOnDns.EXCLUDED,
            HomeUiState(dns = DnsStatus(intercept = false, privateDns = PrivateDnsState.Unknown)).vpnOnDns,
        )
        assertEquals(
            VpnOnDns.EXCLUDED,
            HomeUiState(dns = DnsStatus(false, PrivateDnsState.Unknown, settingsUnreadable = true)).vpnOnDns,
        )
    }

    @Test
    fun geoSummaryOfEveryState() {
        val loaded = GeoDbState.Loaded("DBIP-Country-Lite", "2026-12")
        assertEquals(GeoSummary.Loading, GeoSummary.of(GeoStatus()))
        assertEquals(GeoSummary.Loading, GeoSummary.of(GeoStatus(loaded, GeoDbState.Pending)))
        assertEquals(GeoSummary.Absent, GeoSummary.of(GeoStatus(GeoDbState.Absent, GeoDbState.Absent)))
        assertEquals(GeoSummary.Unavailable, GeoSummary.of(GeoStatus(GeoDbState.Absent, GeoDbState.Failed)))
        assertEquals(
            GeoSummary.Ready(countryMonth = null, asnMonth = "2026-12", countryShipped = false),
            GeoSummary.of(GeoStatus(GeoDbState.Absent, loaded)),
        )
        assertEquals(GeoSummary.Ready("2026-12", "2026-12"), GeoSummary.of(GeoStatus(loaded, loaded)))
    }

    @Test
    fun otherApiLevelIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "engine/0.1.0+api.1" }.uiState.test {
                skipItems(1)
                val state = awaitItem()
                assertEquals(EngineStatus.Incompatible("engine/0.1.0+api.1", requiredApiLevel = 2), state.engine)
                assertFalse(state.canStart)
            }
        }

    @Test
    fun unparsableVersionIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "garbage" }.uiState.test {
                skipItems(1)
                assertEquals(EngineStatus.Incompatible("garbage", requiredApiLevel = 2), awaitItem().engine)
            }
        }

    @Test
    fun missingNativeLibraryIsUnavailable() =
        runTest(dispatcher) {
            viewModel { throw UnsatisfiedLinkError("no gojni") }.uiState.test {
                skipItems(1)
                assertEquals(EngineStatus.Unavailable, awaitItem().engine)
            }
        }

    @Test
    fun engineErrorIsUnavailable() =
        runTest(dispatcher) {
            viewModel { throw EngineException("boom") }.uiState.test {
                skipItems(1)
                assertEquals(EngineStatus.Unavailable, awaitItem().engine)
            }
        }

    @Test
    fun versionIsNotReadDuringConstruction() =
        runTest(dispatcher) {
            var calls = 0
            viewModel {
                calls++
                "engine/0.2.0+api.2"
            }

            assertEquals(0, calls)
            advanceUntilIdle()
            assertEquals(1, calls)
        }

    @Test
    fun followsTheVpnLifecycle() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                skipItems(2)

                vpnState.value = VpnState.Starting
                awaitItem().let {
                    assertEquals(VpnState.Starting, it.vpn)
                    assertTrue(it.showStop)
                    assertFalse(it.canStop)
                    assertFalse(it.canStart)
                }

                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                awaitItem().let {
                    assertTrue(it.vpn is VpnState.On)
                    assertTrue(it.canStop)
                }
                assertEquals(shown(tcpActive = 1), awaitItem().stats)

                vpnState.value = VpnState.Stopping
                assertEquals(VpnState.Stopping, awaitItem().vpn)
                assertNull(awaitItem().stats)

                vpnState.value = VpnState.Error(VpnError.ENGINE_FAILED, EngineErrorCode.TUN_READ)
                awaitItem().let {
                    assertEquals(VpnState.Error(VpnError.ENGINE_FAILED, EngineErrorCode.TUN_READ), it.vpn)
                    assertTrue("an error can be retried", it.canStart)
                }
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun statsArePolledOncePerSecondOnlyWhileCollectedAndOn() =
        runTest(dispatcher) {
            vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
            val vm = viewModel()
            advanceTimeBy(10_000)
            assertEquals("no collector: no polling", 0, statsCalls)

            vm.uiState.test {
                runCurrent()
                assertEquals(1, statsCalls)
                advanceTimeBy(3_000)
                runCurrent()
                assertEquals(4, statsCalls)
                cancelAndIgnoreRemainingEvents()
            }

            advanceTimeBy(10_000)
            assertEquals("screen hidden: polling stopped", 4, statsCalls)
        }

    @Test
    fun countersThatAreNotShownDoNotEmit() =
        runTest(dispatcher) {
            // docs/plans/M0-P7.md #8: uptimeMs changes on every poll.
            statsSource = {
                EngineStats(
                    uptimeMs = it * 1_000L,
                    tcpActive = 2,
                    udpActive = 1,
                    tcpOpened = it.toLong(),
                    udpOpened = it.toLong(),
                    dialErrors = it.toLong(),
                    udpDropped = it.toLong(),
                    nonUnicastDropped = it.toLong(),
                )
            }
            vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
            val vm = viewModel()
            vm.uiState.test {
                runCurrent()
                assertEquals(shown(tcpActive = 2, udpActive = 1), expectMostRecentItem().stats)

                advanceTimeBy(10_000)
                runCurrent()
                assertTrue("still polling", statsCalls >= 10)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals("unchanged bytes are formatted once per counter", listOf(0L, 0L), formattedBytes)
        }

    @Test
    fun bytesBelowTheShownPrecisionDoNotEmit() =
        runTest(dispatcher) {
            // 1 000 + 10 B per poll: the shown value (whole kB) changes only at the 100th poll.
            statsSource = { EngineStats(bytesUp = 1_000L + it * 10L, bytesDown = 5_000L + it) }
            vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
            val vm = viewModel()
            vm.uiState.test {
                runCurrent()
                assertEquals(shown(bytesUp = "1 kB", bytesDown = "5 kB"), expectMostRecentItem().stats)

                advanceTimeBy(98_000)
                runCurrent()
                expectNoEvents()

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(shown(bytesUp = "2 kB", bytesDown = "5 kB"), awaitItem().stats)
                cancelAndIgnoreRemainingEvents()
            }
            assertTrue("formatted in the ViewModel", formattedBytes.isNotEmpty())
        }

    @Test
    fun everyShownValueEmitsWhenItChanges() =
        runTest(dispatcher) {
            val base = EngineStats(uptimeMs = 0, tcpActive = 1, udpActive = 1, bytesUp = 1_000, bytesDown = 1_000)
            val steps =
                listOf(
                    base,
                    base.copy(uptimeMs = 1_000, tcpActive = 2),
                    base.copy(uptimeMs = 2_000, tcpActive = 2, udpActive = 3),
                    base.copy(uptimeMs = 3_000, tcpActive = 2, udpActive = 3, bytesDown = 7_000),
                    base.copy(uptimeMs = 4_000, tcpActive = 2, udpActive = 3, bytesDown = 7_000, protectErrors = 1),
                )
            statsSource = { steps[minOf(it, steps.size) - 1].copy(uptimeMs = it * 1_000L) }
            vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
            val vm = viewModel()
            vm.uiState.test {
                runCurrent()
                val first = shown(tcpActive = 1, udpActive = 1, bytesUp = "1 kB", bytesDown = "1 kB")
                assertEquals(first, expectMostRecentItem().stats)
                listOf(
                    shown(tcpActive = 2, udpActive = 1, bytesUp = "1 kB", bytesDown = "1 kB"),
                    shown(tcpActive = 2, udpActive = 3, bytesUp = "1 kB", bytesDown = "1 kB"),
                    shown(tcpActive = 2, udpActive = 3, bytesUp = "1 kB", bytesDown = "7 kB"),
                    shown(tcpActive = 2, udpActive = 3, bytesUp = "1 kB", bytesDown = "7 kB", protectErrors = 1),
                ).forEach { expected ->
                    advanceTimeBy(1_000)
                    runCurrent()
                    assertEquals(expected, awaitItem().stats)
                }

                advanceTimeBy(5_000)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun noPollingWhileOff() =
        runTest(dispatcher) {
            viewModel().uiState.test {
                advanceTimeBy(5_000)
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals(0, statsCalls)
        }

    @Test
    fun alwaysOnDisablesStopAndLockdownWarns() =
        runTest(dispatcher) {
            vpnState.value = VpnState.On(alwaysOn = true, lockdown = true)
            val vm = viewModel()
            vm.effects.test {
                advanceUntilIdle()
                vm.onStopClicked()
                runCurrent()
                expectNoEvents()
            }
            vm.uiState.test {
                runCurrent()
                val state = expectMostRecentItem()
                assertFalse(state.canStop)
                assertTrue(state.alwaysOn)
                assertTrue(state.lockdown)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun resumeWhileOnAsksTheServiceToRereadAlwaysOnAndLockdown() =
        runTest(dispatcher) {
            // docs/plans/M0-P7.md #5a/5b: the flags may change in Settings while the VPN runs.
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onResumed()
                runCurrent()
                expectNoEvents()

                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                vm.onResumed()
                assertEquals(HomeEffect.RefreshVpn, awaitItem())
            }
        }

    @Test
    fun resumeRereadsThePermissions() =
        runTest(dispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            networkPermission = false
            vm.onResumed()
            vm.uiState.test {
                runCurrent()
                assertTrue(expectMostRecentItem().networkPermissionDenied)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun startAndStopEmitEffects() =
        runTest(dispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onStartClicked()
                assertEquals(HomeEffect.StartVpn, awaitItem())

                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                vm.onStopClicked()
                assertEquals(HomeEffect.StopVpn, awaitItem())

                vm.onOpenAppSettingsClicked()
                assertEquals(HomeEffect.OpenAppSettings, awaitItem())
            }
        }

    @Test
    fun startIsIgnoredBeforeTheEngineIsReadyOrWhileOn() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.effects.test {
                vm.onStartClicked() // engine still loading
                runCurrent()
                expectNoEvents()
                advanceUntilIdle()

                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                vm.onStartClicked()
                runCurrent()
                expectNoEvents()
            }
        }

    @Test
    fun revokedNetworkPermissionBlocksStart() =
        runTest(dispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            networkPermission = false

            vm.effects.test {
                vm.onStartClicked()
                runCurrent()
                expectNoEvents()
            }
            vm.uiState.test {
                runCurrent()
                val state = expectMostRecentItem()
                assertTrue(state.networkPermissionDenied)
                assertFalse(state.canStart)
                cancelAndIgnoreRemainingEvents()
            }

            networkPermission = true
            vm.refreshPermissions()
            vm.effects.test {
                vm.onStartClicked()
                assertEquals(HomeEffect.StartVpn, awaitItem())
            }
        }

    @Test
    fun deniedLocalNetworkWarnsButDoesNotBlockStart() =
        runTest(dispatcher) {
            localNetworkPermission = false
            val vm = viewModel()
            advanceUntilIdle()

            vm.effects.test {
                vm.onStartClicked()
                assertEquals(HomeEffect.StartVpn, awaitItem())
            }
            vm.uiState.test {
                runCurrent()
                val state = expectMostRecentItem()
                assertTrue(state.localNetworkDenied)
                assertTrue(state.canStart)
                cancelAndIgnoreRemainingEvents()
            }

            localNetworkPermission = true
            vm.refreshPermissions()
            vm.uiState.test {
                runCurrent()
                assertFalse(expectMostRecentItem().localNetworkDenied)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun deniedConsentIsShownUntilTheNextAttempt() =
        runTest(dispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.uiState.test {
                skipItems(1)
                vm.onConsentResult(granted = false)
                assertTrue(awaitItem().consentDenied)

                vm.onStartClicked()
                assertFalse(awaitItem().consentDenied)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun debugBuildShowsTheBannerInEveryState() =
        runTest(dispatcher) {
            // ADR-052: the banner is fixed, whatever the VPN does.
            val vm = viewModel(debugBuild = true)
            vm.uiState.test {
                assertTrue(awaitItem().debugBuild)
                assertTrue(awaitItem().debugBuild) // engine ready
                vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
                assertTrue(awaitItem().debugBuild)
                vpnState.value = VpnState.Error(VpnError.TUN_FAILED)
                runCurrent()
                assertTrue(expectMostRecentItem().debugBuild)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun releaseBuildHasNoBanner() =
        runTest(dispatcher) {
            viewModel(debugBuild = false).uiState.test {
                runCurrent()
                assertFalse(expectMostRecentItem().debugBuild)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun ignoredStopIsExplainedWithALinkToTheVpnSettings() =
        runTest(dispatcher) {
            // ADR-038: with always-on the service ignores ACTION_STOP.
            vpnState.value = VpnState.On(alwaysOn = true, lockdown = false)
            val vm = viewModel()
            vm.uiState.test {
                runCurrent()
                assertFalse(expectMostRecentItem().stopIgnored)

                vpnState.value = VpnState.On(alwaysOn = true, lockdown = false, stopIgnored = true)
                awaitItem().let {
                    assertTrue(it.stopIgnored)
                    assertTrue(it.alwaysOn)
                    assertFalse("still on: no stop button", it.canStop)
                }
                cancelAndIgnoreRemainingEvents()
            }
            vm.effects.test {
                vm.onOpenVpnSettingsClicked()
                assertEquals(HomeEffect.OpenVpnSettings, awaitItem())
            }
        }

    @Test
    fun onlyARunningVpnCanHaveAnIgnoredStop() {
        listOf(VpnState.Off, VpnState.Starting, VpnState.Stopping, VpnState.Error(VpnError.TUN_FAILED)).forEach {
            assertFalse(HomeUiState(vpn = it).stopIgnored)
        }
    }

    @Test
    fun consentWithLocalNetworkGrantedRequestsOnlyTheOtherPermissions() =
        runTest(dispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onConsentResult(granted = true)
                assertEquals(HomeEffect.RequestPermissions(includeLocalNetwork = false), awaitItem())
            }
            assertFalse(currentState(vm).localNetworkRationale)
        }

    @Test
    fun missingLocalNetworkIsExplainedBeforeTheSystemDialog() =
        runTest(dispatcher) {
            localNetworkPermission = false
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onConsentResult(granted = true)
                runCurrent()
                expectNoEvents()
                assertTrue(currentState(vm).localNetworkRationale)

                vm.onLocalNetworkRationaleAnswered(proceed = true)
                assertEquals(HomeEffect.RequestPermissions(includeLocalNetwork = true), awaitItem())
                assertFalse(currentState(vm).localNetworkRationale)

                // A second answer (double tap) does nothing.
                vm.onLocalNetworkRationaleAnswered(proceed = false)
                runCurrent()
                expectNoEvents()

                // Next start: the explanation is not shown again, the choice is reused.
                vm.onConsentResult(granted = true)
                assertEquals(HomeEffect.RequestPermissions(includeLocalNetwork = true), awaitItem())
            }
        }

    @Test
    fun notNowStartsWithoutAskingForLocalNetwork() =
        runTest(dispatcher) {
            localNetworkPermission = false
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onConsentResult(granted = true)
                vm.onLocalNetworkRationaleAnswered(proceed = false)
                assertEquals(HomeEffect.RequestPermissions(includeLocalNetwork = false), awaitItem())

                vm.onConsentResult(granted = true)
                assertEquals(HomeEffect.RequestPermissions(includeLocalNetwork = false), awaitItem())
            }
            assertTrue("the Home still says what is missing", currentState(vm).localNetworkDenied)
        }

    @Test
    fun deniedConsentAsksForNoPermission() =
        runTest(dispatcher) {
            localNetworkPermission = false
            val vm = viewModel()
            advanceUntilIdle()
            vm.effects.test {
                vm.onConsentResult(granted = false)
                runCurrent()
                expectNoEvents()
            }
            assertFalse(currentState(vm).localNetworkRationale)
        }

    private val quad9 = DnsUpstreamConfig.Dot(DotPresets.QUAD9)
    private val visible = DnsStatus(intercept = true, privateDns = PrivateDnsState.OffOrOpportunistic)

    private fun TestScope.onWithDns(
        upstream: DnsUpstreamStatus?,
        dns: DnsStatus = visible,
    ): HomeViewModel {
        vpnState.value = VpnState.On(alwaysOn = false, lockdown = false)
        dnsStatus.value = dns
        dnsUpstream.value = upstream
        val vm = viewModel()
        advanceUntilIdle()
        return vm
    }

    @Test
    fun workingDotShowsNoAlert() =
        runTest(dispatcher) {
            // Finding 47: idle and ok both mean working.
            val state = currentState(onWithDns(DnsUpstreamStatus(quad9, true, DotHealth.WORKING)))

            assertNull(state.dnsAlert)
            assertEquals("dns.quad9.net", state.dnsResolverName)
            assertEquals(DnsCardText.VISIBLE_DOT, state.dnsCardText)
            assertFalse(state.dnsFallbackOn)
        }

    @Test
    fun failingDotWithoutFallbackIsAnErrorCardWithItsCause() =
        runTest(dispatcher) {
            val vm = onWithDns(DnsUpstreamStatus(quad9, true, DotHealth.FAILING, "tls_verify"))
            val state = currentState(vm)

            assertEquals(DnsUpstreamAlert.FAILING, state.dnsAlert)
            assertEquals(DotErrorCause.TLS_VERIFY, state.dnsErrorCause)

            // "Use the network DNS": an explicit choice, written to the settings.
            vm.onUseNetworkDnsClicked()
            advanceUntilIdle()
            assertEquals(1, useNetworkDnsCalls)
        }

    @Test
    fun theErrorCardFollowsTheEngine() =
        runTest(dispatcher) {
            val vm = onWithDns(DnsUpstreamStatus(quad9, true, DotHealth.WORKING))
            vm.uiState.test {
                assertNull(expectMostRecentItem().dnsAlert)
                dnsUpstream.value = DnsUpstreamStatus(quad9, true, DotHealth.FAILING, "timeout")
                runCurrent()
                assertEquals(DnsUpstreamAlert.FAILING, expectMostRecentItem().dnsAlert)
                dnsUpstream.value = DnsUpstreamStatus(quad9, true, DotHealth.WORKING)
                runCurrent()
                assertNull(expectMostRecentItem().dnsAlert)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun fallbackInUseIsANote() =
        runTest(dispatcher) {
            val fallback = quad9.copy(fallbackToNetwork = true)
            val state = currentState(onWithDns(DnsUpstreamStatus(fallback, true, DotHealth.FAILING, "refused")))

            assertEquals(DnsUpstreamAlert.FALLBACK_IN_USE, state.dnsAlert)
            assertTrue(state.dnsFallbackOn)
            assertEquals(DotErrorCause.REFUSED, state.dnsErrorCause)
        }

    @Test
    fun aRefusingResolverIsAnErrorCardWithTheSameActions() =
        runTest(dispatcher) {
            // The resolver answers REFUSED to everything: the engine says ok, the Home says it does not work.
            val vm = onWithDns(DnsUpstreamStatus(quad9, true, DotHealth.WORKING, refusing = true))

            assertEquals(DnsUpstreamAlert.REFUSING, currentState(vm).dnsAlert)
            vm.onUseNetworkDnsClicked()
            advanceUntilIdle()
            assertEquals(1, useNetworkDnsCalls)
        }

    @Test
    fun useNetworkDnsIsIgnoredWithoutAnError() =
        runTest(dispatcher) {
            val vm = onWithDns(DnsUpstreamStatus(quad9, true, DotHealth.WORKING))

            vm.onUseNetworkDnsClicked()
            advanceUntilIdle()

            assertEquals(0, useNetworkDnsCalls)
        }

    @Test
    fun cardTextsSayWhereTheNamesGo() =
        runTest(dispatcher) {
            // Finding 68: with DoT no text says "in clear"; in clear (or unknown) none promises encryption.
            val dot = DnsUpstreamStatus(quad9, true, DotHealth.WORKING)
            val network = DnsUpstreamStatus(DnsUpstreamConfig.Network, true, DotHealth.OFF)
            val strict = visible.copy(privateDns = PrivateDnsState.Strict("dns.example"))
            val notApplied = visible.copy(privateDns = PrivateDnsState.StrictNotApplied("dns.example"))
            val reading = visible.copy(privateDns = PrivateDnsState.Unknown)
            val cases =
                listOf(
                    Triple(visible, dot, DnsCardText.VISIBLE_DOT),
                    Triple(visible, network, DnsCardText.VISIBLE_NETWORK),
                    Triple(visible, null, DnsCardText.VISIBLE_NETWORK),
                    Triple(strict, dot, DnsCardText.STRICT_DOT),
                    Triple(strict, network, DnsCardText.STRICT_NETWORK),
                    Triple(notApplied, dot, DnsCardText.STRICT_NOT_APPLIED_DOT),
                    Triple(notApplied, network, DnsCardText.STRICT_NOT_APPLIED_NETWORK),
                    Triple(reading, dot, DnsCardText.READING_DOT),
                    Triple(reading, network, DnsCardText.READING_NETWORK),
                    Triple(visible.copy(intercept = false), dot.copy(intercept = false), DnsCardText.INTERCEPT_OFF),
                    Triple(visible.copy(settingsUnreadable = true), null, DnsCardText.SETTINGS_UNREADABLE),
                    // Privacy review of P7c: never "in clear by your choice" when the saved custom is damaged.
                    Triple(
                        visible.copy(intercept = false, customDotInvalid = true),
                        DnsUpstreamStatus(DnsUpstreamConfig.Network, false, DotHealth.OFF),
                        DnsCardText.CUSTOM_INVALID,
                    ),
                )
            for ((dns, upstream, text) in cases) {
                assertEquals("$dns $upstream", text, currentState(onWithDns(upstream, dns)).dnsCardText)
            }
        }

    @Test
    fun dnsUpstreamIsShownOnlyWhileTheVpnIsOn() =
        runTest(dispatcher) {
            dnsUpstream.value = DnsUpstreamStatus(quad9, true, DotHealth.FAILING, "timeout")
            val state = currentState(viewModel())

            assertNull(state.dnsUpstream)
            assertNull(state.dnsAlert)
        }

    @Test
    fun ownDnsConnectionsFollowTheSettings() =
        runTest(dispatcher) {
            // Finding 48: Informazioni lists the DoT connections with the resolver's name.
            val vm = viewModel()
            vm.ownDns.test {
                assertEquals(OwnDns.Loading, awaitItem())
                assertEquals(OwnDns.Dot("dns.quad9.net", DnsResolver.QUAD9, fallback = false), awaitItem())
                settingsValues.value = SettingsValues(dnsResolver = DnsResolver.CLOUDFLARE, dnsFallback = true)
                assertEquals(OwnDns.Dot("one.one.one.one", DnsResolver.CLOUDFLARE, fallback = true), awaitItem())
                val custom = DotServer("dns.example.org", listOf("192.0.2.53"))
                settingsValues.value = SettingsValues(dnsResolver = DnsResolver.CUSTOM, customDot = custom)
                assertEquals(OwnDns.Dot("dns.example.org", null, fallback = false), awaitItem())
                settingsValues.value = SettingsValues(dnsResolver = DnsResolver.NETWORK)
                assertEquals(OwnDns.Network, awaitItem())
                settingsValues.value = SettingsValues(interceptDns = false)
                assertEquals(OwnDns.NotIntercepted, awaitItem())
                // A damaged custom resolver: the VPN starts without interception, and says why.
                settingsValues.value = SettingsValues(dnsResolver = DnsResolver.CUSTOM)
                assertEquals(OwnDns.CustomInvalid, awaitItem())
                settingsValues.value = SettingsValues(dnsResolver = DnsResolver.CUSTOM, interceptDns = false)
                assertEquals(OwnDns.NotIntercepted, awaitItem())
            }
        }

    @Test
    fun dotErrorCauses() {
        assertEquals(DotErrorCause.TLS_HANDSHAKE, DotErrorCause.of("tls_handshake"))
        assertEquals(DotErrorCause.TIMEOUT, DotErrorCause.of("timeout"))
        assertEquals(DotErrorCause.UNREACHABLE, DotErrorCause.of("unreachable"))
        assertEquals(DotErrorCause.PERMISSION, DotErrorCause.of("permission"))
        assertEquals(DotErrorCause.PROTECT, DotErrorCause.of("protect"))
        assertEquals(DotErrorCause.OTHER, DotErrorCause.of("other"))
        assertEquals(DotErrorCause.OTHER, DotErrorCause.of("quantum"))
        assertEquals(DotErrorCause.OTHER, DotErrorCause.of(null))
    }

    private fun TestScope.currentState(vm: HomeViewModel): HomeUiState {
        var state: HomeUiState? = null
        val job = backgroundScope.launch { vm.uiState.collect { state = it } }
        runCurrent()
        job.cancel()
        return checkNotNull(state)
    }

    private class FakeEngineBinding(
        private val version: () -> String,
    ) : EngineBinding {
        override fun version(): String = version.invoke()

        override fun isRunning(): Boolean = false

        override fun start(
            tunFd: Int,
            configJson: String,
            controller: EngineController,
            sink: EngineEventSink,
        ): Unit = throw UnsupportedOperationException()

        override fun stop() = Unit

        override fun onNetworkChanged() = Unit

        override fun updateConfig(configJson: String) = Unit

        override fun loadGeoDb(
            kind: String,
            path: String,
        ): String = "{}"

        override fun lookupGeo(ipsJson: String): String = "[]"

        override fun stats(): String = "{}"
    }
}
