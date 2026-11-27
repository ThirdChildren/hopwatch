// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EngineClientTest {
    private val dispatcher = StandardTestDispatcher()
    private val binding = FakeEngineBinding()

    private fun TestScope.client() = EngineClient(binding, backgroundScope, dispatcher)

    private val controller =
        object : EngineController {
            override fun protect(fd: Int) = true

            override fun ownerUid(
                proto: Int,
                srcIp: String,
                srcPort: Int,
                dstIp: String,
                dstPort: Int,
            ) = -1
        }

    private val fatalTunRead =
        """[{"t":"engine_error","ts":1,"code":"tun_read","fatal":true,"msg":"tun read failed"}]"""

    @Test
    fun startPassesDetachedFdAndFullConfig() =
        runTest(dispatcher) {
            val client = client()

            val result = client.start(EngineConfig(), controller) { 42 }

            assertEquals(StartResult.Started(runId = 1), result)
            assertEquals(42, binding.startedFd)
            assertEquals("""{"mtu":1500,"logLevel":"warn","batchIntervalMs":500}""", binding.startedConfig)
            assertEquals(EngineState.Running(runId = 1), client.state.value)
        }

    @Test
    fun incompatibleEngineNeverOpensTheTun() =
        runTest(dispatcher) {
            binding.version = { "engine/0.2.0+api.2" }
            var opened = false

            val result =
                client().start(EngineConfig(), controller) {
                    opened = true
                    7
                }

            assertEquals(StartResult.Incompatible("engine/0.2.0+api.2"), result)
            assertFalse("the fd would leak: nobody would close it", opened)
            assertNull(binding.startedFd)
        }

    @Test
    fun unparsableVersionIsIncompatible() =
        runTest(dispatcher) {
            binding.version = { "garbage" }

            assertEquals(StartResult.Incompatible("garbage"), client().start(EngineConfig(), controller) { 7 })
        }

    @Test
    fun missingNativeLibraryIsUnavailable() =
        runTest(dispatcher) {
            binding.version = { throw UnsatisfiedLinkError("no gojni") }
            var opened = false

            val result =
                client().start(EngineConfig(), controller) {
                    opened = true
                    7
                }

            assertEquals(StartResult.Unavailable, result)
            assertFalse(opened)
        }

    @Test
    fun tunNotEstablishedDoesNotStartTheEngine() =
        runTest(dispatcher) {
            val client = client()

            assertEquals(StartResult.TunUnavailable, client.start(EngineConfig(), controller) { null })
            assertNull(binding.startedFd)
            assertEquals(EngineState.Stopped, client.state.value)
        }

    @Test
    fun engineStartErrorIsReported() =
        runTest(dispatcher) {
            binding.startError = EngineException("start: bad config")
            val client = client()

            assertEquals(StartResult.Failed, client.start(EngineConfig(), controller) { 9 })
            assertEquals(9, binding.startedFd) // handed over: the engine closed it
            assertEquals(EngineState.Stopped, client.state.value)
        }

    @Test
    fun fatalErrorStopsTheEngineOffTheCallbackThread() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }

            client.state.test {
                assertEquals(EngineState.Running(1), awaitItem())

                binding.sink!!.onEvents(fatalTunRead.encodeToByteArray())
                // onEvents only enqueued: stop() has not run on the Go thread.
                assertEquals(0, binding.stopCalls)

                assertEquals(EngineState.Failed(runId = 1, code = EngineErrorCode.TUN_READ), awaitItem())
                assertEquals(1, binding.stopCalls)
            }
        }

    @Test
    fun nonFatalErrorKeepsRunning() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }

            binding.sink!!.onEvents(
                """[{"t":"engine_error","ts":1,"code":"protect","fatal":false}]""".encodeToByteArray(),
            )
            binding.sink!!.onEvents("""[{"t":"flow_open","id":1}]""".encodeToByteArray())
            binding.sink!!.onEvents("not json".encodeToByteArray())
            runCurrent() // the event consumer runs in backgroundScope

            assertEquals(EngineState.Running(1), client.state.value)
            assertEquals(0, binding.stopCalls)
        }

    @Test
    fun fatalErrorOfAPreviousRunIsIgnored() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            val oldSink = binding.sink!!
            client.stop()
            client.start(EngineConfig(), controller) { 4 }

            oldSink.onEvents(fatalTunRead.encodeToByteArray())
            runCurrent() // the event consumer runs in backgroundScope

            assertEquals(EngineState.Running(runId = 3), client.state.value)
            assertEquals(1, binding.stopCalls)
        }

    @Test
    fun stopIsIdempotent() =
        runTest(dispatcher) {
            val client = client()
            client.stop()
            client.start(EngineConfig(), controller) { 3 }

            client.stop()
            client.stop()

            assertEquals(EngineState.Stopped, client.state.value)
            assertEquals(3, binding.stopCalls)
        }

    @Test
    fun stopAfterFatalErrorKeepsTheFailure() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            binding.sink!!.onEvents(fatalTunRead.encodeToByteArray())
            runCurrent() // the event consumer runs in backgroundScope

            client.stop()

            assertEquals(EngineState.Failed(runId = 1, code = EngineErrorCode.TUN_READ), client.state.value)
        }

    @Test
    fun stopErrorIsSwallowed() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            binding.stopError = EngineException("stop: timeout")

            client.stop()

            assertEquals(EngineState.Stopped, client.state.value)
        }

    @Test
    fun restartAfterFatalErrorIsAllowed() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            binding.sink!!.onEvents(fatalTunRead.encodeToByteArray())
            runCurrent() // the event consumer runs in backgroundScope

            assertEquals(StartResult.Started(runId = 2), client.start(EngineConfig(), controller) { 5 })
            assertEquals(EngineState.Running(2), client.state.value)
        }

    @Test
    fun networkChangeIsForwardedOnlyWhileRunning() =
        runTest(dispatcher) {
            val client = client()
            client.onNetworkChanged()
            assertEquals(0, binding.networkChanges)

            client.start(EngineConfig(), controller) { 3 }
            client.onNetworkChanged()

            assertEquals(1, binding.networkChanges)
        }

    @Test
    fun statsOnlyWhileRunning() =
        runTest(dispatcher) {
            val client = client()
            assertNull(client.stats())

            client.start(EngineConfig(), controller) { 3 }
            binding.statsJson = """{"tcpActive":2,"bytesDown":10}"""

            assertEquals(EngineStats(tcpActive = 2, bytesDown = 10), client.stats())
            assertTrue(client.isRunning())
        }

    private class FakeEngineBinding : EngineBinding {
        var version: () -> String = { "engine/0.1.0+api.1" }
        var startError: EngineException? = null
        var stopError: EngineException? = null
        var statsJson = "{}"
        var startedFd: Int? = null
        var startedConfig: String? = null
        var sink: EngineEventSink? = null
        var stopCalls = 0
        var networkChanges = 0
        private var running = false

        override fun version(): String = version.invoke()

        override fun isRunning(): Boolean = running

        override fun start(
            tunFd: Int,
            configJson: String,
            controller: EngineController,
            sink: EngineEventSink,
        ) {
            startedFd = tunFd
            startedConfig = configJson
            startError?.let { throw it }
            this.sink = sink
            running = true
        }

        override fun stop() {
            stopCalls++
            running = false
            stopError?.let { throw it }
        }

        override fun onNetworkChanged() {
            networkChanges++
        }

        override fun stats(): String = statsJson
    }
}
