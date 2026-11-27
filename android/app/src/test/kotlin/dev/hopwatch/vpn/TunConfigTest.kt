// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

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
