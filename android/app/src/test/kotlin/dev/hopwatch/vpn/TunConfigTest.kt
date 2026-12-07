// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.EngineConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunConfigTest {
    private val config = TunConfig.m0(session = "HopWatch")

    @Test
    fun addressesAreTheM0Prefixes() {
        assertEquals(listOf("10.111.222.1/30", "fd00:6877::1/126"), config.addresses.map(IpPrefix::toString))
    }

    @Test
    fun defaultRoutesForBothFamilies() {
        // ::/0 also on IPv4-only networks: IPv6 must never leak around the VPN.
        assertEquals(listOf("0.0.0.0/0", "::/0"), config.routes.map(IpPrefix::toString))
    }

    @Test
    fun mtuIs1500() {
        assertEquals(1500, config.mtu)
    }

    @Test
    fun noDnsServerInM0() {
        // ADR-013: without addDnsServer the DNS servers of the default network are used.
        assertTrue(config.dnsServers.isEmpty())
    }

    @Test
    fun builderReceivesExactlyTheseCalls() {
        val recorder = RecordingBuilder()

        config.applyTo(recorder)

        assertEquals(
            listOf(
                "session HopWatch",
                "mtu 1500",
                "address 10.111.222.1/30",
                "address fd00:6877::1/126",
                "route 0.0.0.0/0",
                "route ::/0",
                // false = inherit the metered state of the underlying network.
                "metered false",
            ),
            recorder.calls,
        )
    }

    @Test
    fun m1WithInterceptionAddsTheFakeDns() {
        val m1 = TunConfig.m1(session = "HopWatch", interceptDns = true)
        val recorder = RecordingBuilder()

        m1.applyTo(recorder)

        assertEquals(listOf("10.111.222.2"), m1.dnsServers)
        assertTrue("dns 10.111.222.2" in recorder.calls)
        // Everything else is the TUN of M0.
        assertEquals(config.copy(dnsServers = listOf("10.111.222.2")), m1)
    }

    @Test
    fun m1WithoutInterceptionIsTheM0Tun() {
        val m1 = TunConfig.m1(session = "HopWatch", interceptDns = false)

        assertEquals(config, m1)
        assertEquals("", m1.fakeDns)
    }

    @Test
    fun fakeDnsOfTheEngineIsTheAddressGivenToTheBuilder() {
        // ADR-039: fakeDns only together with addDnsServer of the same address, IPv4 in the TUN /30.
        for (intercept in listOf(true, false)) {
            val tun = TunConfig.m1(session = "HopWatch", interceptDns = intercept)
            val recorder = RecordingBuilder()
            tun.applyTo(recorder)
            val engine =
                EngineConfig.forBuild(
                    debuggable = false,
                    dns = DnsUpstreamConfig.DEFAULT,
                    fakeDns = tun.fakeDns,
                )

            val announced = recorder.calls.filter { it.startsWith("dns ") }.map { it.removePrefix("dns ") }
            assertEquals(announced, listOfNotNull(engine.fakeDns.takeIf { it.isNotEmpty() }))
        }
        assertEquals("10.111.222.2", TunConfig.m1(session = "HopWatch", interceptDns = true).fakeDns)
        assertEquals(IpPrefix("10.111.222.1", 30), config.addresses.first())
    }

    private class RecordingBuilder : TunBuilder {
        val calls = mutableListOf<String>()

        override fun setSession(session: String) {
            calls += "session $session"
        }

        override fun setMtu(mtu: Int) {
            calls += "mtu $mtu"
        }

        override fun addAddress(prefix: IpPrefix) {
            calls += "address $prefix"
        }

        override fun addRoute(prefix: IpPrefix) {
            calls += "route $prefix"
        }

        override fun addDnsServer(address: String) {
            calls += "dns $address"
        }

        override fun setMetered(metered: Boolean) {
            calls += "metered $metered"
        }
    }
}
