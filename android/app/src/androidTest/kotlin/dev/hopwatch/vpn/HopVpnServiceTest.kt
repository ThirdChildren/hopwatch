// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import dev.hopwatch.HopWatchApplication
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DotPresets
import dev.hopwatch.core.engine.DotServer
import dev.hopwatch.core.engine.EngineState
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.geo.GeoDbState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * End-to-end test of the VPN on an emulator (docs/plans/M0.md, P6; how to
 * run it in docs/TESTING.md). It needs an HTTP server on the host, reachable
 * from the emulator at 10.0.2.2 (instrumentation arguments `hostHttpHost` and
 * `hostHttpPort`, default 10.0.2.2:8765). The test runs in the app process,
 * which is not excluded from its own VPN (ADR-014): its socket goes through
 * the TUN, the engine and a protected upstream socket.
 */
class HopVpnServiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val graph = (context.applicationContext as HopWatchApplication).graph
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val host = InstrumentationRegistry.getArguments().getString("hostHttpHost", "10.0.2.2")
    private val port = InstrumentationRegistry.getArguments().getString("hostHttpPort", "8765").toInt()
    private val dnsName = InstrumentationRegistry.getArguments().getString("dnsTestName", "example.com")
    private val dotResolver =
        DnsResolver.fromKey(InstrumentationRegistry.getArguments().getString("dotResolver", "quad9")).also {
            require(it.preset != null) { "dotResolver must be a DoT preset" }
        }

    @Before
    fun grantConsent() {
        // Same effect as accepting the system consent dialog.
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= 37) {
            // Android 17 local network protection: the host (10.0.2.2) is a LAN address.
            shell("pm grant ${context.packageName} android.permission.ACCESS_LOCAL_NETWORK")
        }
        assertNull("consent still required", VpnService.prepare(context))
    }

    @After
    fun stopVpn() {
        if (graph.vpnState.state.value != VpnState.Off) {
            context.startService(serviceIntent(HopVpnService.ACTION_STOP))
            awaitState { it == VpnState.Off || it is VpnState.Error }
        }
        // The next test counts sessions and run ends: this one's must be closed first.
        awaitCondition("the last session is still open") {
            runBlocking { graph.database.sessionDao().all() }.lastOrNull()?.endReason != null
        }
    }

    @Test
    fun forwardsHttpThroughTheVpnAndStopRestoresTheNetwork() {
        val eventsBefore = graph.ingestor.stats()
        val sessionsBefore = runBlocking { graph.database.sessionDao().count() }
        context.startService(serviceIntent(HopVpnService.ACTION_START))
        val on = awaitState { it is VpnState.On || it is VpnState.Error }
        assertTrue("VPN did not start: $on", on is VpnState.On)
        assertTrue(graph.engineClient.isRunning())
        awaitCondition("the default network is not the VPN") { defaultNetworkIsVpn() }

        val before = stats()
        val response = httpGet()
        assertTrue("unexpected response: ${response.take(40)}", response.startsWith("HTTP/1."))

        val after = stats()
        assertTrue("TCP flow not forwarded by the engine", after.tcpOpened > before.tcpOpened)
        assertTrue("no bytes from upstream", after.bytesDown > before.bytesDown)
        assertEquals("routing loop: unprotected sockets", 0L, after.protectErrors)
        // api.2 events (docs/plans/M1.md, P7a) reach the ingestor and Room (P8a).
        awaitCondition("no flow_open event") { graph.ingestor.stats().flowOpen > eventsBefore.flowOpen }
        awaitCondition("no flow written to Room") { graph.ingestor.stats().flowsInserted > eventsBefore.flowsInserted }

        context.startService(serviceIntent(HopVpnService.ACTION_STOP))
        assertEquals(VpnState.Off, awaitState { it == VpnState.Off || it is VpnState.Error })
        assertFalse(graph.engineClient.isRunning())
        awaitCondition("the run did not end") { graph.ingestor.stats().runsEnded > eventsBefore.runsEnded }
        val events = graph.ingestor.stats()
        assertEquals(
            "every flow_open has its flow_close once the run ended",
            events.flowOpen - eventsBefore.flowOpen,
            events.flowClose - eventsBefore.flowClose,
        )
        assertEquals("engine queue overflow", eventsBefore.droppedByEngine, events.droppedByEngine)
        assertEquals("database writes failed", eventsBefore.writeErrors, events.writeErrors)
        assertEquals("flows closed as lost after a clean stop", eventsBefore.lostFlows, events.lostFlows)
        // B6: after a stop no flow of the session stays open, and the session is closed.
        val sessions = runBlocking { graph.database.sessionDao().all() }
        assertEquals(sessionsBefore + 1, sessions.size)
        assertEquals("stop", sessions.last().endReason)
        assertEquals(0, runBlocking { graph.database.flowDao().countOpen() })
        val flows = runBlocking { graph.database.flowDao().bySession(sessions.last().id) }
        assertTrue(flows.isNotEmpty())
        // P8b: the HTTP flow of this process names its app and version (apps, app_versions).
        val own = flows.filter { it.uid == Process.myUid() }
        assertTrue("no flow attributed to this app", own.isNotEmpty())
        val app = runBlocking { graph.database.appDao().get(Process.myUid()) }
        assertNotNull("no apps row for this app", app)
        assertEquals(context.packageName, app!!.packageName)
        assertFalse(app.isSystem)
        val versions = runBlocking { graph.database.appDao().versions(context.packageName) }
        assertTrue("no app_versions row", versions.isNotEmpty())
        assertTrue("no appVersionCode", own.all { f -> versions.any { it.versionCode == f.appVersionCode } })
        val pipeline = graph.engineClient.pipelineStats()
        assertEquals(0L, pipeline.consumerErrors)
        assertEquals(0L, pipeline.stalePayloads)
        awaitCondition("the VPN is still the default network") { !defaultNetworkIsVpn() }

        // Direct connection again, without the engine.
        assertTrue(httpGet().startsWith("HTTP/1."))
        assertNull(runBlocking { graph.engineClient.stats() })
    }

    /**
     * P7b: with "Intercept DNS" the system resolver asks the fake DNS in the
     * TUN, the engine relays to the DNS servers of the underlying network, and
     * the flow that follows gets its name from the engine's DNS cache and its
     * country from GeoIP. Needs Internet on the emulator ([dnsName],
     * instrumentation argument `dnsTestName`, default example.com).
     */
    @Test
    fun resolvesThroughTheFakeDnsAndNamesTheNextFlow() {
        assumeTrue("Intercept DNS is off", runBlocking { graph.settings.load().interceptDns })
        val eventsBefore = graph.ingestor.stats()
        context.startService(serviceIntent(HopVpnService.ACTION_START))
        val on = awaitState { it is VpnState.On || it is VpnState.Error }
        assertTrue("VPN did not start: $on", on is VpnState.On)
        awaitCondition("the default network is not the VPN") { defaultNetworkIsVpn() }
        val dnsServers = connectivity.getLinkProperties(connectivity.activeNetwork)?.dnsServers.orEmpty()
        assertEquals(listOf(FAKE_DNS), dnsServers.map { it.hostAddress })

        val before = stats()
        // The VPN network is new: the resolver cache of netd is empty for it.
        val address = InetAddress.getByName(dnsName)
        val after = stats()
        assertTrue("query not answered by the engine", after.dnsQueries > before.dnsQueries)
        assertEquals("queries to the fake DNS are not UDP flows", before.udpOpened, after.udpOpened)

        // A connection to the resolved address: the engine names it from its DNS cache.
        Socket().use { it.connect(InetSocketAddress(address, 80), TIMEOUT_MS.toInt()) }
        val geoLoaded = graph.geoDatabases.status.value.country is GeoDbState.Loaded

        context.startService(serviceIntent(HopVpnService.ACTION_STOP))
        assertEquals(VpnState.Off, awaitState { it == VpnState.Off || it is VpnState.Error })
        // The last batch and the end of the session are written after the engine stops.
        awaitCondition("the run did not end") { graph.ingestor.stats().runsEnded > eventsBefore.runsEnded }
        val session = runBlocking { graph.database.sessionDao().all() }.last()
        assertEquals("stop", session.endReason)
        val queries = runBlocking { graph.database.dnsQueryDao().all() }.filter { it.sessionId == session.id }
        val query = queries.firstOrNull { it.qname == dnsName && it.via == "fake" }
        assertNotNull("no dns_queries row for $dnsName", query)
        assertEquals(0, query!!.rcode)
        assertNull("answered: no error class", query.err)
        assertNull("flowId is only for passive answers", query.flowId)
        val flows = runBlocking { graph.database.flowDao().bySession(session.id) }
        assertTrue("a flow to the fake DNS", flows.none { it.dstIp == FAKE_DNS })
        val flow = flows.firstOrNull { it.dstIp == address.hostAddress && it.dstPort == 80 }
        assertNotNull("no flow to $dnsName", flow)
        assertEquals(dnsName, flow!!.domain)
        if (geoLoaded) assertNotNull("GeoIP loaded but the flow has no country", flow.cc)
    }

    @Test
    fun dotResolvesAndNothingGoesToPort53() {
        // ADR-051, finding 47: DoT (Quad9 by default); the queries leave on 853, never on 53.
        assumeTrue("Intercept DNS is off", runBlocking { graph.settings.load().interceptDns })
        val runId = startVpn()
        val upstream = graph.dnsUpstream.status.value
        assertEquals(DnsUpstreamConfig.Dot(dotResolver.preset!!), upstream?.config)
        assertTrue("not working at start: $upstream", upstream?.health != DotHealth.FAILING)

        val before = stats()
        val address = InetAddress.getByName(dnsName)
        val after = stats()
        assertTrue("no DoT query", after.dotQueries > before.dotQueries)
        assertEquals("a DoT failure", before.dotFailures, after.dotFailures)
        assertEquals("fallback without a choice", 0L, after.dnsFallbacks)
        assertEquals(
            DotHealth.WORKING,
            graph.dnsUpstream.status.value
                ?.health,
        )
        assertNull(
            graph.dnsUpstream.status.value
                ?.alert,
        )
        httpHead(address, dnsName)

        val session = stopAndAwaitSession(runId)
        val queries = runBlocking { graph.database.dnsQueryDao().all() }.filter { it.sessionId == session.id }
        val query = queries.firstOrNull { it.qname == dnsName && it.via == "fake" }
        assertNotNull("no dns_queries row for $dnsName", query)
        assertEquals("dot", query!!.upstream)
        val flows = runBlocking { graph.database.flowDao().bySession(session.id) }
        assertTrue("a flow to port 53", flows.none { it.dstPort == 53 })
        assertTrue("DoT connections are not flows", flows.none { it.dstPort == 853 })
    }

    @Test
    fun aNewResolverAppliesWithoutRestartingTheVpn() {
        // ADR-051: Quad9, then Cloudflare from Settings, in the same engine run.
        assumeTrue("Intercept DNS is off", runBlocking { graph.settings.load().interceptDns })
        useResolver(DnsResolver.QUAD9)
        val runId = startVpn()
        val start = stats()
        // Quad9 answers REFUSED to some networks (docs/TESTING.md): the DoT exchange is what counts here.
        runCatching { InetAddress.getByName(dnsName) }.onSuccess { httpHead(it, dnsName) }
        val quad9 = stats()
        assertTrue("no DoT query to Quad9", quad9.dotQueries > start.dotQueries)
        assertEquals("a DoT failure with Quad9", start.dotFailures, quad9.dotFailures)

        useResolver(DnsResolver.CLOUDFLARE)
        awaitCondition("Cloudflare not applied") {
            graph.dnsUpstream.status.value
                ?.config == DnsUpstreamConfig.Dot(DotPresets.CLOUDFLARE)
        }
        val other = InetAddress.getByName(OTHER_NAME)
        val cloudflare = stats()
        assertTrue("no DoT query to Cloudflare", cloudflare.dotQueries > quad9.dotQueries)
        assertTrue("no new handshake", cloudflare.dotHandshakes > quad9.dotHandshakes)
        assertEquals(
            DotHealth.WORKING,
            graph.dnsUpstream.status.value
                ?.health,
        )
        httpHead(other, OTHER_NAME)
        assertEquals("the VPN restarted", EngineState.Running(runId), graph.engineClient.state.value)

        val session = stopAndAwaitSession(runId)
        val queries = runBlocking { graph.database.dnsQueryDao().all() }.filter { it.sessionId == session.id }
        assertTrue(queries.any { it.qname == OTHER_NAME && it.upstream == "dot" })
        assertTrue(runBlocking { graph.database.flowDao().bySession(session.id) }.none { it.dstPort == 53 })
    }

    @Test
    fun anUnreachableCustomResolverFailsAndTheHomeIsTold() {
        // Nothing listens on the host's port 853: the resolution fails, no fallback in clear.
        assumeTrue("Intercept DNS is off", runBlocking { graph.settings.load().interceptDns })
        val custom = DotServer("dot.hopwatch.test", listOf(host))
        assertTrue(runBlocking { graph.settings.setCustomDot(custom) })
        runBlocking { graph.settings.setDnsFallback(false) }
        val runId = startVpn()
        assertEquals(
            DnsUpstreamConfig.Dot(custom),
            graph.dnsUpstream.status.value
                ?.config,
        )

        val resolved = runCatching { InetAddress.getByName(dnsName) }
        assertTrue("resolved without a resolver: $resolved", resolved.isFailure)
        awaitCondition("no dns_upstream failing") {
            graph.dnsUpstream.status.value
                ?.health == DotHealth.FAILING
        }
        val status = graph.dnsUpstream.status.value!!
        assertEquals(DnsUpstreamAlert.FAILING, status.alert)
        assertTrue("error class: ${status.error}", status.error in setOf("refused", "timeout", "unreachable"))
        val after = stats()
        assertTrue(after.dotFailures > 0)
        assertEquals(0L, after.dnsFallbacks)
        assertEquals("failing", after.dotState)

        // "Use the network DNS" of the error card: the queries resolve again, in clear.
        assertTrue(runBlocking { graph.settings.setDnsResolver(DnsResolver.NETWORK) })
        awaitCondition("network DNS not applied") {
            graph.dnsUpstream.status.value
                ?.alert == null
        }
        assertEquals(
            DotHealth.OFF,
            graph.dnsUpstream.status.value
                ?.health,
        )
        InetAddress.getByName(OTHER_NAME)
        stopAndAwaitSession(runId)
    }

    @Test
    fun secondStartWhileRunningIsIgnored() {
        context.startService(serviceIntent(HopVpnService.ACTION_START))
        val on = awaitState { it is VpnState.On || it is VpnState.Error }
        assertTrue("VPN did not start: $on", on is VpnState.On)
        val runId = graph.engineClient.state.value

        context.startService(serviceIntent(HopVpnService.ACTION_START))
        Thread.sleep(SETTLE_MS)

        assertEquals(runId, graph.engineClient.state.value)
        assertTrue(graph.vpnState.state.value is VpnState.On)
    }

    /** The DNS settings back to the defaults of ADR-051 (the custom resolver, if any, stays saved). */
    @After
    fun restoreDnsSettings() {
        runBlocking {
            graph.settings.setDnsResolver(DnsResolver.QUAD9)
            graph.settings.setDnsFallback(false)
        }
    }

    /**
     * The preset of the tests that need names resolved (instrumentation
     * argument `dotResolver`, a [DnsResolver] key; default Quad9, the
     * default of the app). The tests that switch resolver choose their own.
     */
    @Before
    fun chooseResolver() {
        useResolver(dotResolver)
        runBlocking { graph.settings.setDnsFallback(false) }
    }

    private fun useResolver(resolver: DnsResolver) {
        assertTrue(runBlocking { graph.settings.setDnsResolver(resolver) })
    }

    private fun startVpn(): Long {
        context.startService(serviceIntent(HopVpnService.ACTION_START))
        val on = awaitState { it is VpnState.On || it is VpnState.Error }
        assertTrue("VPN did not start: $on", on is VpnState.On)
        awaitCondition("the default network is not the VPN") { defaultNetworkIsVpn() }
        return (graph.engineClient.state.value as EngineState.Running).runId
    }

    private fun stopAndAwaitSession(runId: Long): SessionEntity {
        val ended = graph.ingestor.stats().runsEnded
        context.startService(serviceIntent(HopVpnService.ACTION_STOP))
        assertEquals(VpnState.Off, awaitState { it == VpnState.Off || it is VpnState.Error })
        awaitCondition("run $runId did not end") { graph.ingestor.stats().runsEnded > ended }
        return runBlocking { graph.database.sessionDao().all() }.last()
    }

    /** A HEAD over plain HTTP to a resolved address: the browsing of the plan, without a browser. */
    private fun httpHead(
        address: InetAddress,
        name: String,
    ) {
        val reply =
            Socket().use { socket ->
                socket.soTimeout = TIMEOUT_MS.toInt()
                socket.connect(InetSocketAddress(address, 80), TIMEOUT_MS.toInt())
                socket.getOutputStream().write("HEAD / HTTP/1.0\r\nHost: $name\r\n\r\n".toByteArray())
                socket.getInputStream().readBytes().decodeToString()
            }
        assertTrue("no HTTP reply from $name: $reply", reply.startsWith("HTTP/"))
    }

    private fun serviceIntent(action: String) = Intent(context, HopVpnService::class.java).setAction(action)

    private fun stats(): EngineStats {
        val stats = runBlocking { graph.engineClient.stats() }
        assertNotNull("no stats while running", stats)
        return stats!!
    }

    /** A plain socket: no HTTP client, so the cleartext policy of the app does not apply. */
    private fun httpGet(): String =
        Socket().use { socket ->
            socket.soTimeout = TIMEOUT_MS.toInt()
            socket.connect(InetSocketAddress(host, port), TIMEOUT_MS.toInt())
            socket.getOutputStream().write("GET / HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray())
            socket.getInputStream().readBytes().decodeToString()
        }

    private fun defaultNetworkIsVpn(): Boolean {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun awaitState(predicate: (VpnState) -> Boolean): VpnState =
        runBlocking { withTimeout(TIMEOUT_MS) { graph.vpnState.state.first(predicate) } }

    private fun awaitCondition(
        message: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            Thread.sleep(POLL_MS)
        }
    }

    private fun shell(command: String) {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val POLL_MS = 100L
        const val SETTLE_MS = 1_000L
        const val FAKE_DNS = "10.111.222.2"
        const val OTHER_NAME = "example.org"
    }
}
