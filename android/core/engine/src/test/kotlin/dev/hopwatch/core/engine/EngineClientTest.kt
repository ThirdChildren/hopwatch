// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class EngineClientTest {
    private val dispatcher = StandardTestDispatcher()
    private val binding = FakeEngineBinding()
    private val consumer = RecordingConsumer()

    private fun TestScope.client() = EngineClient(binding, backgroundScope, consumer, dispatcher)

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

    private fun update(id: Int) = """[{"t":"flow_update","id":$id,"ts":1,"up":$id,"down":0}]""".encodeToByteArray()

    private val closeStop = """[{"t":"flow_close","id":99,"ts":2,"up":1,"down":2,"reason":"stop"}]"""

    @Test
    fun startPassesDetachedFdAndFullConfig() =
        runTest(dispatcher) {
            val client = client()

            val result = client.start(EngineConfig(), controller) { 42 }

            assertEquals(StartResult.Started(runId = 1), result)
            assertEquals(42, binding.startedFd)
            assertEquals(
                """{"mtu":1500,"logLevel":"warn","batchIntervalMs":500,"fakeDns":"","dnsServers":[],""" +
                    """"dnsUpstream":"dot","dotServer":{"name":"dns.quad9.net",""" +
                    """"addrs":["9.9.9.9","149.112.112.112","2620:fe::fe","2620:fe::9"]},""" +
                    """"dnsFallback":"none","echFronts":[]}""",
                binding.startedConfig,
            )
            assertEquals(EngineState.Running(runId = 1), client.state.value)
        }

    @Test
    fun incompatibleEngineNeverOpensTheTun() =
        runTest(dispatcher) {
            binding.version = { "engine/0.1.0+api.1" }
            var opened = false

            val result =
                client().start(EngineConfig(), controller) {
                    opened = true
                    7
                }

            assertEquals(StartResult.Incompatible("engine/0.1.0+api.1"), result)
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

            client.stop()
            runCurrent()
            assertEquals("a run that never started never ends", emptyList<Long>(), consumer.ended)
        }

    @Test
    fun secondStartWhileRunningNeverOpensASecondTun() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            var opened = false

            val result =
                client.start(EngineConfig(), controller) {
                    opened = true
                    4
                }

            assertEquals(StartResult.Failed, result)
            assertFalse(opened)
            assertEquals(EngineState.Running(runId = 1), client.state.value)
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
            runCurrent()
            assertEquals("the fatal error is an event too", 1, consumer.consumed.size)
            assertEquals(listOf(1L), consumer.ended)
        }

    @Test
    fun nonFatalErrorKeepsRunning() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }

            binding.sink!!.onEvents(
                """[{"t":"engine_error","ts":1,"code":"protect","fatal":false}]""".encodeToByteArray(),
            )
            binding.sink!!.onEvents(update(1))
            binding.sink!!.onEvents("not json".encodeToByteArray())
            runCurrent() // the event consumer runs in backgroundScope

            assertEquals(EngineState.Running(1), client.state.value)
            assertEquals(0, binding.stopCalls)
            assertEquals(2, consumer.consumed.size)
        }

    @Test
    fun eventsReachTheConsumerInOrderWithTheirRun() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }

            binding.sink!!.onEvents(update(1))
            binding.sink!!.onEvents(
                """[{"t":"flow_update","id":2,"ts":1,"up":0,"down":0},{"t":"stun"},{"t":"flow_update","id":3}]"""
                    .encodeToByteArray(),
            )
            binding.sink!!.onEvents("""[{"t":"stun","ts":1}]""".encodeToByteArray())
            runCurrent()

            assertEquals(
                listOf(1L to listOf(1L), 1L to listOf(2L)),
                consumer.consumed.map { (run, events) -> run to events.map { (it as FlowUpdate).id } },
            )
            assertEquals(
                "only unknown or malformed events: nothing to consume",
                EventPipelineStats(payloads = 3, events = 2, blockedSends = 0, stalePayloads = 0, consumerErrors = 0),
                client.pipelineStats(),
            )
        }

    @Test
    fun eventsDeliveredDuringStopComeBeforeTheEndOfTheRun() =
        runTest(dispatcher) {
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            // The engine delivers flow_close(stop) before Stop returns (ADR-040).
            binding.onStop = { sink -> sink.onEvents(closeStop.encodeToByteArray()) }

            client.stop()
            runCurrent()

            val (run, events) = consumer.consumed.single()
            assertEquals(1L, run)
            assertEquals(FlowCloseReason.STOP, (events.single() as FlowClose).reason)
            assertEquals(listOf(1L), consumer.ended)
            assertEquals(listOf("consume:1", "end:1"), consumer.order)
        }

    @Test
    fun lateEventsAfterAStopTimeoutAreDropped() =
        runTest(dispatcher) {
            // docs/plans/M1.md §13, finding 14: after ErrStopTimeout the old
            // batcher may still call OnEvents, even after a new Start.
            val client = client()
            client.start(EngineConfig(), controller) { 3 }
            val oldSink = binding.sink!!
            binding.stopError = EngineException("stop: engine did not stop in time")
            client.stop()
            binding.stopError = null
            client.start(EngineConfig(), controller) { 4 }
            val newSink = binding.sink!!

            oldSink.onEvents(update(1))
            newSink.onEvents(update(2))
            oldSink.onEvents(fatalTunRead.encodeToByteArray())
            runCurrent()

            assertEquals(listOf(2L), consumer.consumed.map { it.first })
            assertEquals(listOf(1L), consumer.ended)
            assertEquals(2L, client.pipelineStats().stalePayloads)
            assertEquals(EngineState.Running(runId = 2), client.state.value)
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

            assertEquals(EngineState.Running(runId = 2), client.state.value)
            assertEquals(1, binding.stopCalls)
            assertEquals(emptyList<Long>(), consumer.consumed.map { it.first })
        }

    @Test
    fun consumerFailureDoesNotStopThePipeline() =
        runTest(dispatcher) {
            consumer.failOnce = true
            val client = client()
            client.start(EngineConfig(), controller) { 3 }

            binding.sink!!.onEvents(update(1))
            binding.sink!!.onEvents(update(2))
            runCurrent()

            assertEquals(listOf(2L), consumer.consumed.map { (it.second.single() as FlowUpdate).id })
            assertEquals(1L, client.pipelineStats().consumerErrors)
        }

    @Test
    fun stopIsIdempotent() =
        runTest(dispatcher) {
            val client = client()
            client.stop()
            client.start(EngineConfig(), controller) { 3 }

            client.stop()
            client.stop()
            runCurrent()

            assertEquals(EngineState.Stopped, client.state.value)
            assertEquals(3, binding.stopCalls)
            assertEquals(listOf(1L), consumer.ended)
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
    fun updateConfigSendsOnlyTheGivenKeys() =
        runTest(dispatcher) {
            val client = client()

            assertTrue(client.updateConfig(EngineConfigUpdate(dnsServers = listOf("192.0.2.1", "fe80::1%wlan0"))))
            assertEquals("""{"dnsServers":["192.0.2.1","fe80::1%wlan0"]}""", binding.updatedConfig)

            binding.updateError = EngineException("updateConfig: bad value")
            assertFalse(client.updateConfig(EngineConfigUpdate(flowUpdateIntervalMs = 10)))
        }

    @Test
    fun geoCallsReachTheBinding() =
        runTest(dispatcher) {
            val client = client()

            assertEquals("""{"kind":"country"}""", client.loadGeoDb("country", "/data/geo/country-1.mmdb"))
            assertEquals("country" to "/data/geo/country-1.mmdb", binding.loadedGeo)
            assertEquals("""[{"ip":"192.0.2.1"}]""", client.lookupGeo("""["192.0.2.1"]"""))

            binding.geoError = EngineException("loadGeoDB: not implemented")
            assertNull(client.loadGeoDb("asn", "/x"))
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

    // Backpressure (ADR-040) with real threads: the sink blocks a thread, as
    // the Go batcher would, so these tests cannot run on a test dispatcher.

    @Test(timeout = 10_000)
    fun fullChannelBlocksTheGoThreadUntilTheConsumerDrains() =
        withRealThreads { client, gated ->
            client.start(EngineConfig(), controller) { 3 }
            val sink = binding.sink!!
            sink.onEvents(update(0))
            gated.entered.await() // the consumer holds payload 0
            repeat(EngineClient.CHANNEL_CAPACITY) { sink.onEvents(update(it + 1)) }
            assertEquals("the channel holds 16 payloads", 0L, client.pipelineStats().blockedSends)

            val goThread = thread { sink.onEvents(update(17)) }
            delay(200)
            assertTrue("the 18th payload must block the Go thread", goThread.isAlive)
            assertEquals(1L, client.pipelineStats().blockedSends)

            gated.open()
            goThread.join(5_000)
            assertFalse(goThread.isAlive)
            gated.awaitSize(18)
            assertEquals((0..17).map { "1:$it" }, gated.log.toList())
        }

    @Test(timeout = 10_000)
    fun stopWithAFullChannelDoesNotDeadlock() =
        withRealThreads { client, gated ->
            client.start(EngineConfig(), controller) { 3 }
            val sink = binding.sink!!
            val stopEntered = CompletableDeferred<Unit>()
            // Like the engine: Stop waits for the batcher, which delivers the
            // last flow_close(stop) payload from its own thread.
            binding.onStop = { s ->
                stopEntered.complete(Unit)
                thread { s.onEvents(closeStop.encodeToByteArray()) }.join()
            }
            sink.onEvents(update(0))
            gated.entered.await()
            repeat(EngineClient.CHANNEL_CAPACITY) { sink.onEvents(update(it + 1)) }

            val stopping = launch { client.stop() }
            stopEntered.await() // stop() holds the mutex and waits for Go
            gated.open()
            stopping.join()

            gated.awaitSize(EngineClient.CHANNEL_CAPACITY + 3)
            assertEquals(listOf("1:close", "end:1"), gated.log.takeLast(2))
            assertEquals(EngineState.Stopped, client.state.value)
        }

    @Test(timeout = 10_000)
    fun fatalErrorWithAFullChannelStillArrives() =
        withRealThreads { client, gated ->
            client.start(EngineConfig(), controller) { 3 }
            val sink = binding.sink!!
            // After a fatal error the engine closes every flow with "stop" and
            // delivers them before Stop returns: more payloads than the channel
            // holds, so the consumer must keep draining while stop() waits.
            val closes = EngineClient.CHANNEL_CAPACITY + 2
            binding.onStop = { s ->
                thread { repeat(closes) { s.onEvents(closeStop.encodeToByteArray()) } }.join()
            }
            sink.onEvents(update(0))
            gated.entered.await()
            repeat(EngineClient.CHANNEL_CAPACITY) { sink.onEvents(update(it + 1)) }

            val goThread = thread { sink.onEvents(fatalTunRead.encodeToByteArray()) }
            delay(100)
            assertTrue(goThread.isAlive)
            gated.open()

            assertEquals(
                EngineState.Failed(runId = 1, code = EngineErrorCode.TUN_READ),
                client.state.first { it is EngineState.Failed },
            )
            goThread.join(5_000)
            assertEquals(1, binding.stopCalls)
            gated.awaitSize(EngineClient.CHANNEL_CAPACITY + 3 + closes)
            assertEquals(List(closes) { "1:close" } + "end:1", gated.log.takeLast(closes + 1))
        }

    private fun withRealThreads(block: suspend CoroutineScope.(EngineClient, GatedConsumer) -> Unit) {
        val executor = Executors.newFixedThreadPool(4)
        val io = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + io)
        val gated = GatedConsumer()
        try {
            runBlocking { withTimeout(5_000) { block(EngineClient(binding, scope, gated, io), gated) } }
        } finally {
            gated.open()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    /** Holds the first payload until [open]; records "run:id", "run:close" and "end:run". */
    private class GatedConsumer : EngineEventConsumer {
        private val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun open() {
            gate.complete(Unit)
        }

        suspend fun awaitSize(size: Int) {
            while (log.size < size) delay(10)
        }

        override suspend fun consume(
            runId: Long,
            events: List<EngineEvent>,
        ) {
            entered.complete(Unit)
            gate.await()
            events.forEach { event ->
                log +=
                    when (event) {
                        is FlowUpdate -> "$runId:${event.id}"
                        is FlowClose -> "$runId:close"
                        else -> "$runId:${event::class.simpleName}"
                    }
            }
        }

        override suspend fun runEnded(runId: Long) {
            log += "end:$runId"
        }
    }

    private class RecordingConsumer : EngineEventConsumer {
        val consumed = mutableListOf<Pair<Long, List<EngineEvent>>>()
        val ended = mutableListOf<Long>()
        val order = mutableListOf<String>()
        var failOnce = false

        override suspend fun consume(
            runId: Long,
            events: List<EngineEvent>,
        ) {
            if (failOnce) {
                failOnce = false
                throw IllegalStateException("disk full")
            }
            consumed += runId to events
            order += "consume:$runId"
        }

        override suspend fun runEnded(runId: Long) {
            ended += runId
            order += "end:$runId"
        }
    }

    private class FakeEngineBinding : EngineBinding {
        var version: () -> String = { "engine/0.2.0+api.2" }
        var startError: EngineException? = null

        @Volatile var stopError: EngineException? = null
        var updateError: EngineException? = null
        var geoError: EngineException? = null
        var statsJson = "{}"
        var startedFd: Int? = null
        var startedConfig: String? = null
        var updatedConfig: String? = null
        var loadedGeo: Pair<String, String>? = null

        @Volatile var sink: EngineEventSink? = null

        /** Runs inside stop(), with the sink of the current run (the engine delivering its last events). */
        @Volatile var onStop: (EngineEventSink) -> Unit = {}

        @Volatile var stopCalls = 0
        var networkChanges = 0

        @Volatile private var running = false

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
            if (running) sink?.let(onStop)
            running = false
            stopError?.let { throw it }
        }

        override fun onNetworkChanged() {
            networkChanges++
        }

        override fun updateConfig(configJson: String) {
            updateError?.let { throw it }
            updatedConfig = configJson
        }

        override fun loadGeoDb(
            kind: String,
            path: String,
        ): String {
            geoError?.let { throw it }
            loadedGeo = kind to path
            return """{"kind":"$kind"}"""
        }

        override fun lookupGeo(ipsJson: String): String = """[{"ip":"192.0.2.1"}]"""

        override fun stats(): String = statsJson
    }
}
