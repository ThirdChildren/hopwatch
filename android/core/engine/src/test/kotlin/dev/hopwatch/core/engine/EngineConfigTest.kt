// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineConfigTest {
    @Test
    fun releaseBuildLogsAtWarn() {
        // ADR-047 point 3: no IP, port or domain in the logs of a release build.
        assertEquals("warn", EngineConfig.forBuild(debuggable = false).logLevel)
    }

    @Test
    fun debugBuildLogsAtInfo() {
        // ADR-056: the cause of a TUN closure is logged at info.
        assertEquals("info", EngineConfig.forBuild(debuggable = true).logLevel)
    }

    @Test
    fun forBuildKeepsTheOtherDefaults() {
        assertEquals(
            """{"mtu":1400,"logLevel":"warn","batchIntervalMs":500,"fakeDns":"","dnsServers":[],""" +
                """"dnsUpstream":"network","echFronts":[]}""",
            EngineConfig.forBuild(debuggable = false, mtu = 1400).toJson(),
        )
    }

    @Test
    fun echFrontsAreWrittenInOrder() {
        // ADR-075: the most recent public names first, read from Room at every start.
        assertEquals(
            listOf("b.example", "a.example"),
            EngineConfig.forBuild(debuggable = true, echFronts = listOf("b.example", "a.example")).echFronts,
        )
        assertTrue(
            EngineConfig
                .forBuild(debuggable = true, echFronts = listOf("b.example", "a.example"))
                .toJson()
                .endsWith(""""echFronts":["b.example","a.example"]}"""),
        )
    }

    @Test
    fun fakeDnsAndTheUnderlyingServersAreWritten() {
        // ADR-039: fakeDns only together with addDnsServer; in P7b the queries go in clear to the network.
        val config =
            EngineConfig.forBuild(
                debuggable = false,
                fakeDns = "10.111.222.2",
                dnsServers = listOf("192.0.2.1", "fe80::1%wlan0"),
            )

        assertEquals(
            """{"mtu":1500,"logLevel":"warn","batchIntervalMs":500,"fakeDns":"10.111.222.2",""" +
                """"dnsServers":["192.0.2.1","fe80::1%wlan0"],"dnsUpstream":"network","echFronts":[]}""",
            config.toJson(),
        )
    }

    @Test
    fun dnsUpstreamIsAlwaysExplicit() {
        // The engine's default could change: the key is written even with interception off.
        assertTrue(EngineConfig().toJson().contains(""""dnsUpstream":"network""""))
    }

    @Test
    fun atMostEightDnsServers() {
        val servers = (1..10).map { "192.0.2.$it" }

        assertEquals(servers.take(8), EngineConfig.forBuild(debuggable = false, dnsServers = servers).dnsServers)
    }

    @Test
    fun defaultConfigIsWarn() {
        assertEquals("warn", EngineConfig().logLevel)
    }

    @Test
    fun updateWritesOnlyTheGivenKeys() {
        assertEquals("{}", EngineConfigUpdate().toJson())
        assertEquals("""{"flowUpdateIntervalMs":2000}""", EngineConfigUpdate(flowUpdateIntervalMs = 2000).toJson())
        assertEquals(
            """{"dnsServers":[],"flowUpdateIntervalMs":5000}""",
            EngineConfigUpdate(dnsServers = emptyList(), flowUpdateIntervalMs = 5000).toJson(),
        )
    }
}
