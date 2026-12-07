// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.settings

import app.cash.turbine.test
import dev.hopwatch.core.data.erase.EraseResult
import dev.hopwatch.core.data.erase.EraseSummary
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.data.settings.PreferenceStore
import dev.hopwatch.core.data.settings.Settings
import dev.hopwatch.core.engine.DotServer
import dev.hopwatch.core.engine.DotServerError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
class SettingsViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val store = MemoryStore()
    private var granted = false
    private var bytes = 12_000_000L
    private var retentionRuns = 0
    private var rechecks = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() =
        SettingsViewModel(
            settings = Settings({ store }, io = dispatcher),
            usageAccessGranted = { granted },
            databaseBytes = { bytes },
            formatBytes = { "${it / 1_000_000} MB" },
            onRetentionChanged = { retentionRuns++ },
            onUsageAccessRechecked = { rechecks++ },
            ioDispatcher = dispatcher,
        )

    @Test
    fun defaultsAndMeasuresOnResume() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                assertTrue(awaitItem().loading)
                vm.onResumed()
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertFalse(state.loading)
                assertEquals(30, state.retentionDays)
                assertFalse(state.foregroundAppsEnabled)
                assertTrue(state.interceptDns)
                assertEquals("12 MB", state.databaseSize)
                assertEquals(SettingsUiState.UsageStatus.OFF, state.usageStatus)
            }
        }

    @Test
    fun retentionChoiceIsSavedAndRunsTheRetention() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onRetentionSelected(7)
                advanceUntilIdle()

                assertEquals(7, expectMostRecentItem().retentionDays)
                assertEquals(7, store.ints["retention_days"])
                assertEquals(1, retentionRuns)
            }
        }

    @Test
    fun retentionOptionsIncludeAValueThatIsNotAPreset() {
        val state = SettingsUiState(retentionDays = 45)

        assertEquals(listOf(7, 14, 30, 45, 60, 90, 180, 365), state.retentionOptions)
    }

    @Test
    fun enablingWithoutTheGrantOpensTheSystemPage() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.effects.test {
                vm.onResumed()
                advanceUntilIdle()
                vm.onForegroundAppsToggled(true)
                advanceUntilIdle()

                assertEquals(SettingsEffect.OpenUsageAccessSettings, awaitItem())
            }
            assertEquals(SettingsUiState.UsageStatus.MISSING, settled(vm).usageStatus)
        }

    @Test
    fun enablingWithTheGrantOpensNothing() =
        runTest(dispatcher) {
            granted = true
            val vm = viewModel()
            vm.effects.test {
                vm.onResumed()
                advanceUntilIdle()
                vm.onForegroundAppsToggled(true)
                advanceUntilIdle()

                expectNoEvents()
            }
            assertEquals(SettingsUiState.UsageStatus.ACTIVE, settled(vm).usageStatus)
        }

    @Test
    fun grantChangedInTheSystemIsSeenOnResume() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                vm.onResumed()
                advanceUntilIdle()
                assertFalse(expectMostRecentItem().usageAccessGranted)

                granted = true
                vm.onResumed()
                advanceUntilIdle()

                assertEquals(SettingsUiState.UsageStatus.UNUSED, expectMostRecentItem().usageStatus)
            }
        }

    @Test
    fun resumeAsksTheIngestorToReadTheGrantAgain() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.onResumed()
            vm.onResumed()

            assertEquals(2, rechecks)
        }

    @Test
    fun interceptDnsIsSaved() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.onInterceptDnsToggled(false)
            advanceUntilIdle()

            assertEquals(false, store.booleans["intercept_dns"])
        }

    @Test
    fun dnsDefaultsAreDotToQuad9WithoutFallback() =
        runTest(dispatcher) {
            val state = settled(viewModel())

            assertEquals(DnsResolver.QUAD9, state.dnsResolver)
            assertEquals("dns.quad9.net", state.dotResolverName)
            assertFalse(state.dnsFallback)
            assertTrue(state.showFallback)
            assertFalse(state.customEditing)
        }

    @Test
    fun aPresetIsSavedAtOnce() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onDnsResolverSelected(DnsResolver.CLOUDFLARE)
                advanceUntilIdle()
                assertEquals("one.one.one.one", expectMostRecentItem().dotResolverName)
                assertEquals("cloudflare", store.strings["dns_resolver"])

                vm.onDnsResolverSelected(DnsResolver.NETWORK)
                advanceUntilIdle()
                val network = expectMostRecentItem()
                // In clear: no resolver name, no fallback switch.
                assertNull(network.dotResolverName)
                assertFalse(network.showFallback)
            }
        }

    @Test
    fun customWithoutASavedResolverOnlyOpensTheForm() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onDnsResolverSelected(DnsResolver.CUSTOM)
                advanceUntilIdle()
                val editing = expectMostRecentItem()
                assertTrue(editing.customEditing)
                assertEquals(DnsResolver.QUAD9, editing.dnsResolver)
                assertNull(store.strings["dns_resolver"])

                // Invalid input is never saved, and says why.
                vm.onCustomNameChanged("dns.example.org")
                vm.onCustomAddressesChanged("127.0.0.1")
                vm.onCustomSaved()
                advanceUntilIdle()
                assertEquals(DotServerError.ADDRESS_NOT_ALLOWED, expectMostRecentItem().customError)
                assertNull(store.strings["dns_custom"])
                // Typing again clears the error.
                vm.onCustomAddressesChanged("192.0.2.53, 2001:db8::53")
                advanceUntilIdle()
                assertNull(expectMostRecentItem().customError)

                vm.onCustomSaved()
                advanceUntilIdle()
                val saved = expectMostRecentItem()
                assertEquals(DnsResolver.CUSTOM, saved.dnsResolver)
                assertEquals(DotServer("dns.example.org", listOf("192.0.2.53", "2001:db8::53")), saved.customDot)
                assertEquals("dns.example.org", saved.dotResolverName)
                assertFalse(saved.customEditing)
                assertTrue(saved.showCustomSummary)
            }
        }

    @Test
    fun aSavedCustomResolverIsChosenAgainAndEditedWithItsValues() =
        runTest(dispatcher) {
            store.strings["dns_custom"] = "dns.example.org|192.0.2.53"
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onDnsResolverSelected(DnsResolver.CUSTOM)
                advanceUntilIdle()
                assertEquals(DnsResolver.CUSTOM, expectMostRecentItem().dnsResolver)

                vm.onCustomEdit()
                advanceUntilIdle()
                assertTrue(expectMostRecentItem().customEditing)
                assertEquals("dns.example.org", vm.customName)
                assertEquals("192.0.2.53", vm.customAddresses)
                vm.onCustomNameChanged("bad name")
                vm.onCustomSaved()
                advanceUntilIdle()
                assertEquals(DotServerError.NAME, expectMostRecentItem().customError)
                vm.onCustomCancelled()
                advanceUntilIdle()
                val closed = expectMostRecentItem()
                assertFalse(closed.customEditing)
                assertNull(closed.customError)
                assertEquals("dns.example.org|192.0.2.53", store.strings["dns_custom"])
            }
        }

    @Test
    fun aDamagedCustomResolverOpensTheFormWithItsError() =
        runTest(dispatcher) {
            // Privacy review of P7c: no "in clear" text, the form open instead.
            store.strings["dns_resolver"] = "custom"
            store.strings["dns_custom"] = "dns.example.org|127.0.0.1"
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertTrue(state.customSavedInvalid)
                assertTrue(state.showCustomForm)
                assertFalse(state.customEditing)
                assertNull(state.dotResolverName)
                assertFalse(state.showFallback)

                vm.onCustomNameChanged("dns.example.org")
                vm.onCustomAddressesChanged("192.0.2.53")
                vm.onCustomSaved()
                advanceUntilIdle()
                val saved = expectMostRecentItem()
                assertFalse(saved.customSavedInvalid)
                assertFalse(saved.showCustomForm)
                assertEquals("dns.example.org", saved.dotResolverName)
            }
        }

    @Test
    fun fallbackIsSaved() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.onDnsFallbackToggled(true)
            advanceUntilIdle()

            assertEquals(true, store.booleans["dns_fallback"])
            assertTrue(settled(vm).dnsFallback)
        }

    @Test
    fun unreadableSizeIsShownAsUnknown() =
        runTest(dispatcher) {
            val vm =
                SettingsViewModel(
                    settings = Settings({ store }, io = dispatcher),
                    usageAccessGranted = { false },
                    databaseBytes = { throw SecurityException("no access") },
                    formatBytes = { it.toString() },
                    onRetentionChanged = {},
                    ioDispatcher = dispatcher,
                )
            vm.uiState.test {
                vm.onResumed()
                advanceUntilIdle()
                assertNull(expectMostRecentItem().databaseSize)
            }
        }

    private suspend fun TestScope.settled(vm: SettingsViewModel): SettingsUiState {
        var state: SettingsUiState? = null
        vm.uiState.test {
            advanceUntilIdle()
            state = expectMostRecentItem()
        }
        return state!!
    }

    private val vpnActive = MutableStateFlow(false)
    private var eraseCalls = 0
    private var eraseResult: EraseResult = EraseResult.Done(compacted = true)
    private var eraseThread: String? = null

    private fun eraseViewModel() =
        SettingsViewModel(
            settings = Settings({ store }, io = dispatcher),
            usageAccessGranted = { granted },
            databaseBytes = { bytes },
            formatBytes = { "${it / 1_000_000} MB" },
            onRetentionChanged = { retentionRuns++ },
            ioDispatcher = dispatcher,
            vpnActive = vpnActive,
            eraseSummary = { EraseSummary(recordingActive = true, snapshots = 2) },
            eraseAll = {
                eraseCalls++
                eraseResult
            },
        )

    @Test
    fun eraseAsksFirstThenDeletesAndKeepsTheSettings() =
        runTest(dispatcher) {
            store.putInt("retention_days", 7)
            val vm = eraseViewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onEraseClicked()
                advanceUntilIdle()
                val asking = expectMostRecentItem()
                assertEquals(EraseSummary(recordingActive = true, snapshots = 2), asking.eraseConfirm)
                assertEquals(0, eraseCalls)

                bytes = 4_000_000
                vm.onEraseConfirmed()
                advanceUntilIdle()
                val done = expectMostRecentItem()
                assertEquals(1, eraseCalls)
                assertNull(done.eraseConfirm)
                assertFalse(done.erasing)
                assertEquals(SettingsUiState.EraseOutcome.DONE, done.eraseOutcome)
                assertEquals("4 MB", done.databaseSize)
                assertEquals(7, done.retentionDays)
            }
        }

    @Test
    fun dismissingDeletesNothing() =
        runTest(dispatcher) {
            val vm = eraseViewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onEraseClicked()
                advanceUntilIdle()
                vm.onEraseDismissed()
                vm.onEraseConfirmed()
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertNull(state.eraseConfirm)
                assertNull(state.eraseOutcome)
                assertEquals(0, eraseCalls)
            }
        }

    @Test
    fun withTheVpnOnTheButtonDoesNothing() =
        runTest(dispatcher) {
            vpnActive.value = true
            val vm = eraseViewModel()
            vm.uiState.test {
                advanceUntilIdle()
                assertTrue(expectMostRecentItem().vpnActive)
                vm.onEraseClicked()
                vm.onEraseConfirmed()
                advanceUntilIdle()
                assertNull(vm.uiState.value.eraseConfirm)
                assertFalse(vm.uiState.value.erasing)
                assertEquals(0, eraseCalls)
            }
        }

    @Test
    fun theVpnStartingDuringTheDialogIsReported() =
        runTest(dispatcher) {
            val vm = eraseViewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onEraseClicked()
                advanceUntilIdle()
                // The VPN came on meanwhile: the eraser refuses under the ingestor's lock.
                eraseResult = EraseResult.VpnActive
                vm.onEraseConfirmed()
                advanceUntilIdle()
                assertEquals(SettingsUiState.EraseOutcome.VPN_ACTIVE, expectMostRecentItem().eraseOutcome)
            }
        }

    @Test
    fun failuresAndPartialCompactionAreReported() =
        runTest(dispatcher) {
            val vm = eraseViewModel()
            vm.uiState.test {
                advanceUntilIdle()
                for ((result, outcome) in listOf(
                    EraseResult.Done(compacted = false) to SettingsUiState.EraseOutcome.DONE_NOT_COMPACTED,
                    EraseResult.Failed to SettingsUiState.EraseOutcome.FAILED,
                )) {
                    eraseResult = result
                    vm.onEraseClicked()
                    advanceUntilIdle()
                    vm.onEraseConfirmed()
                    advanceUntilIdle()
                    assertEquals(outcome, expectMostRecentItem().eraseOutcome)
                }
            }
        }

    private class MemoryStore : PreferenceStore {
        val ints = HashMap<String, Int>()
        val booleans = HashMap<String, Boolean>()
        val strings = HashMap<String, String>()
        private val listeners = mutableListOf<() -> Unit>()

        override fun getInt(
            key: String,
            default: Int,
        ) = ints[key] ?: default

        override fun getBoolean(
            key: String,
            default: Boolean,
        ) = booleans[key] ?: default

        override fun putInt(
            key: String,
            value: Int,
        ) {
            ints[key] = value
            listeners.toList().forEach { it() }
        }

        override fun putBoolean(
            key: String,
            value: Boolean,
        ) {
            booleans[key] = value
            listeners.toList().forEach { it() }
        }

        override fun getString(key: String): String? = strings[key]

        override fun putString(
            key: String,
            value: String,
        ) {
            strings[key] = value
            listeners.toList().forEach { it() }
        }

        override fun observe(onChange: () -> Unit): () -> Unit {
            listeners += onChange
            return { listeners -= onChange }
        }
    }
}
