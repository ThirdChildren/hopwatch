// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineConfigTest {
    private val quad9Json =
        """"dotServer":{"name":"dns.quad9.net","addrs":["9.9.9.9","149.112.112.112","2620:fe::fe","2620:fe::9"]}"""

    @Test
    fun releaseBuildLogsAtWarn() {
        // ADR-047 point 3: no IP, port or domain in the logs of a release build.
        assertEquals("warn", EngineConfig.forBuild(debuggable = false, dns = DnsUpstreamConfig.DEFAULT).logLevel)
    }

    @Test
    fun debugBuildLogsAtInfo() {
        // ADR-056: the cause of a TUN closure is logged at info.
        assertEquals("info", EngineConfig.forBuild(debuggable = true, dns = DnsUpstreamConfig.DEFAULT).logLevel)
    }

    @Test
    fun defaultIsDotToQuad9WithoutFallback() {
        // ADR-051: DoT to Quad9 by default, never a fallback in clear unless the user turns it on.
        assertEquals(DnsUpstreamConfig.Dot(DotPresets.QUAD9, fallbackToNetwork = false), DnsUpstreamConfig.DEFAULT)
        assertEquals(
            """{"mtu":1400,"logLevel":"warn","batchIntervalMs":500,"fakeDns":"","dnsServers":[],""" +
                """"dnsUpstream":"dot",$quad9Json,"dnsFallback":"none","echFronts":[]}""",
            EngineConfig.forBuild(debuggable = false, dns = DnsUpstreamConfig.DEFAULT, mtu = 1400).toJson(),
        )
        assertEquals(EngineConfig().toJson(), EngineConfig.forBuild(false, DnsUpstreamConfig.DEFAULT).toJson())
    }

    @Test
    fun dnsUpstreamIsAlwaysExplicit() {
        // Finding 47: the engine's default is `network`; every config says how the queries leave.
        for (dns in listOf(DnsUpstreamConfig.DEFAULT, DnsUpstreamConfig.Network)) {
            val json = EngineConfig.forBuild(debuggable = false, dns = dns).toJson()
            assertTrue(json, json.contains(""""dnsUpstream":"${dns.wireUpstream}""""))
            assertTrue(json, json.contains(""""dnsFallback":"""))
            assertTrue(json, json.contains(""""dotServer":"""))
        }
        assertTrue(EngineConfig().toJson().contains(""""dnsUpstream":"dot""""))
    }

    @Test
    fun presetsAndFallback() {
        val cases =
            mapOf(
                DotPresets.QUAD9_UNFILTERED to
                    """{"name":"dns10.quad9.net","addrs":["9.9.9.10","149.112.112.10","2620:fe::10","2620:fe::fe:10"]}""",
                DotPresets.CLOUDFLARE to
                    """{"name":"one.one.one.one","addrs":["1.1.1.1","1.0.0.1","2606:4700:4700::1111",""" +
                    """"2606:4700:4700::1001"]}""",
            )
        for ((server, json) in cases) {
            val config = EngineConfig.forBuild(debuggable = false, dns = DnsUpstreamConfig.Dot(server, true)).toJson()
            assertTrue(config, config.contains(""""dnsUpstream":"dot","dotServer":$json,"dnsFallback":"network""""))
        }
    }

    @Test
    fun customResolverIsWrittenAsTyped() {
        val server = DotServer("dns.example.org", listOf("192.0.2.53", "2001:db8::53"))

        assertTrue(
            EngineConfig
                .forBuild(debuggable = false, dns = DnsUpstreamConfig.Dot(server))
                .toJson()
                .contains(
                    """"dnsUpstream":"dot","dotServer":{"name":"dns.example.org","addrs":["192.0.2.53",""" +
                        """"2001:db8::53"]},"dnsFallback":"none"""",
                ),
        )
    }

    @Test
    fun networkDnsIsInClearWithoutResolver() {
        assertTrue(
            EngineConfig
                .forBuild(debuggable = false, dns = DnsUpstreamConfig.Network)
                .toJson()
                .contains(""""dnsUpstream":"network","dotServer":null,"dnsFallback":"none""""),
        )
    }

    @Test
    fun echFrontsAreWrittenInOrder() {
        // ADR-075: the most recent public names first, read from Room at every start.
        val config =
            EngineConfig.forBuild(
                debuggable = true,
                dns = DnsUpstreamConfig.DEFAULT,
                echFronts = listOf("b.example", "a.example"),
            )
        assertEquals(listOf("b.example", "a.example"), config.echFronts)
        assertTrue(config.toJson().endsWith(""""echFronts":["b.example","a.example"]}"""))
    }

    @Test
    fun fakeDnsAndTheUnderlyingServersAreWritten() {
        // ADR-039: fakeDns only together with addDnsServer; the servers of the network for `network` and the fallback.
        val config =
            EngineConfig.forBuild(
                debuggable = false,
                dns = DnsUpstreamConfig.Network,
                fakeDns = "10.111.222.2",
                dnsServers = listOf("192.0.2.1", "fe80::1%wlan0"),
            )

        assertEquals(
            """{"mtu":1500,"logLevel":"warn","batchIntervalMs":500,"fakeDns":"10.111.222.2",""" +
                """"dnsServers":["192.0.2.1","fe80::1%wlan0"],"dnsUpstream":"network","dotServer":null,""" +
                """"dnsFallback":"none","echFronts":[]}""",
            config.toJson(),
        )
    }

    @Test
    fun atMostEightDnsServers() {
        val servers = (1..10).map { "192.0.2.$it" }

        assertEquals(
            servers.take(8),
            EngineConfig.forBuild(debuggable = false, dns = DnsUpstreamConfig.DEFAULT, dnsServers = servers).dnsServers,
        )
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

    @Test
    fun updateOfAnUpstreamWritesTheDnsKeysOnly() {
        // ADR-051: a new resolver without restarting the VPN; the DNS servers of the network are not touched.
        assertEquals(
            """{"dnsUpstream":"dot",$quad9Json,"dnsFallback":"none"}""",
            EngineConfigUpdate.of(DnsUpstreamConfig.DEFAULT).toJson(),
        )
        assertEquals(
            """{"dnsUpstream":"network","dnsFallback":"none"}""",
            EngineConfigUpdate.of(DnsUpstreamConfig.Network).toJson(),
        )
        assertTrue(
            EngineConfigUpdate
                .of(DnsUpstreamConfig.Dot(DotPresets.CLOUDFLARE, fallbackToNetwork = true))
                .toJson()
                .endsWith(""""dnsFallback":"network"}"""),
        )
    }
}
