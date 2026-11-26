// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import app.cash.turbine.test
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineController
import dev.hopwatch.core.engine.EngineEventSink
import dev.hopwatch.core.engine.EngineException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(version: () -> String) =
        HomeViewModel(engine = FakeEngineBinding(version), ioDispatcher = dispatcher)

    @Test
    fun showsCompatibleEngineVersion() =
        runTest(dispatcher) {
            viewModel { "engine/0.1.0+api.1" }.uiState.test {
                assertEquals(HomeUiState.Loading, awaitItem())
                assertEquals(HomeUiState.Ready(engineVersion = "engine/0.1.0+api.1"), awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun otherApiLevelIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "engine/0.2.0+api.2" }.uiState.test {
                assertEquals(HomeUiState.Loading, awaitItem())
                assertEquals(
                    HomeUiState.Incompatible(engineVersion = "engine/0.2.0+api.2", requiredApiLevel = 1),
                    awaitItem(),
                )
            }
        }

    @Test
    fun unparsableVersionIsIncompatible() =
        runTest(dispatcher) {
            viewModel { "garbage" }.uiState.test {
                assertEquals(HomeUiState.Loading, awaitItem())
                assertEquals(HomeUiState.Incompatible(engineVersion = "garbage", requiredApiLevel = 1), awaitItem())
            }
        }

    @Test
    fun missingNativeLibraryIsUnavailable() =
        runTest(dispatcher) {
            viewModel { throw UnsatisfiedLinkError("no gojni") }.uiState.test {
                assertEquals(HomeUiState.Loading, awaitItem())
                assertEquals(HomeUiState.Unavailable, awaitItem())
            }
        }

    @Test
    fun engineErrorIsUnavailable() =
        runTest(dispatcher) {
            viewModel { throw EngineException("boom") }.uiState.test {
                assertEquals(HomeUiState.Loading, awaitItem())
                assertEquals(HomeUiState.Unavailable, awaitItem())
            }
        }

    @Test
    fun versionIsNotReadDuringConstruction() =
        runTest(dispatcher) {
            var calls = 0
            val vm =
                viewModel {
                    calls++
                    "engine/0.1.0+api.1"
                }

            assertEquals(0, calls)
            dispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, calls)
            assertEquals(HomeUiState.Ready(engineVersion = "engine/0.1.0+api.1"), vm.uiState.value)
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
