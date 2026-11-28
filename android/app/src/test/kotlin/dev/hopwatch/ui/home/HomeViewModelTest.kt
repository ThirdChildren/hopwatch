// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import app.cash.turbine.test
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineController
import dev.hopwatch.core.engine.EngineErrorCode
import dev.hopwatch.core.engine.EngineEventSink
import dev.hopwatch.core.engine.EngineException
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.vpn.VpnError
import dev.hopwatch.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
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
    private var networkPermission = true
    private var localNetworkPermission = true
    private val ready = EngineStatus.Ready(engineVersion = "engine/0.1.0+api.1")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(version: () -> String = { "engine/0.1.0+api.1" }) =
        HomeViewModel(
            engine = FakeEngineBinding(version),
            vpnState = vpnState,
            stats = {
                statsCalls++
                EngineStats(tcpActive = statsCalls.toLong())
            },
            hasNetworkPermission = { networkPermission },
            hasLocalNetworkPermission = { localNetworkPermission },
            ioDispatcher = dispatcher,
        )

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
    fun otherApiLevelIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "engine/0.2.0+api.2" }.uiState.test {
                skipItems(1)
                val state = awaitItem()
                assertEquals(EngineStatus.Incompatible("engine/0.2.0+api.2", requiredApiLevel = 1), state.engine)
                assertFalse(state.canStart)
            }
        }

    @Test
    fun unparsableVersionIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "garbage" }.uiState.test {
                skipItems(1)
                assertEquals(EngineStatus.Incompatible("garbage", requiredApiLevel = 1), awaitItem().engine)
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
                "engine/0.1.0+api.1"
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
                assertEquals(EngineStats(tcpActive = 1), awaitItem().stats)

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

        override fun stats(): String = "{}"
    }
}
