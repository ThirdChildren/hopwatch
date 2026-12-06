// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class UnderlyingDnsServersTest {
    // Built from bytes: nothing is ever resolved.
    private fun v4(vararg b: Int): InetAddress = InetAddress.getByAddress(ByteArray(4) { b[it].toByte() })

    private fun v6(
        text: String,
        scopeId: Int = 0,
    ): InetAddress {
        val bytes = InetAddress.getByAddress(parseV6(text)).address
        return Inet6Address.getByAddress(null, bytes, scopeId)
    }

    /** `fe80::1` style literal → 16 bytes, without any lookup. */
    private fun parseV6(text: String): ByteArray {
        val (head, tail) = if ("::" in text) text.split("::").let { it[0] to it[1] } else text to ""
        val h = head.split(':').filter { it.isNotEmpty() }
        val t = tail.split(':').filter { it.isNotEmpty() }
        val groups = h + List(8 - h.size - t.size) { "0" } + t
        return ByteArray(16) { i ->
            val g = groups[i / 2].toInt(16)
            (if (i % 2 == 0) g shr 8 else g and 0xFF).toByte()
        }
    }

    /** The platform's text of the address, without zone (compressed on Android, full on the JVM). */
    private fun text(address: InetAddress): String = address.hostAddress!!.substringBefore('%')

    @Test
    fun plainServersAreKeptInOrder() {
        assertEquals(
            listOf("192.0.2.1", "198.51.100.53"),
            UnderlyingDnsServers.of(listOf(v4(192, 0, 2, 1), v4(198, 51, 100, 53)), "wlan0"),
        )
    }

    @Test
    fun globalIpv6HasNoZone() {
        val address = v6("2001:db8::53")

        assertEquals(listOf(text(address)), UnderlyingDnsServers.of(listOf(address), "wlan0"))
    }

    @Test
    fun linkLocalIpv6GetsTheInterfaceAsZone() {
        val address = v6("fe80::1", scopeId = 3)

        assertEquals(listOf("${text(address)}%wlan0"), UnderlyingDnsServers.of(listOf(address), "wlan0"))
    }

    @Test
    fun linkLocalIpv6WithoutInterfaceUsesTheScopeIdOrIsDropped() {
        assertEquals(
            listOf("3"),
            UnderlyingDnsServers.of(listOf(v6("fe80::1", scopeId = 3)), null).map {
                it.substringAfter('%')
            },
        )
        assertEquals(emptyList<String>(), UnderlyingDnsServers.of(listOf(v6("fe80::1")), null))
    }

    @Test
    fun addressesTheEngineRefusesAreDropped() {
        val servers =
            listOf(
                v4(127, 0, 0, 53),
                v4(0, 0, 0, 0),
                v4(255, 255, 255, 255),
                v4(224, 0, 0, 251),
                // The TUN /30: the fake DNS can never be its own upstream.
                v4(10, 111, 222, 0),
                v4(10, 111, 222, 1),
                v4(10, 111, 222, 2),
                v4(10, 111, 222, 3),
                v6("::1"),
                v6("::"),
                v6("ff02::fb"),
                // The IPv6 ULA of the TUN, fd00:6877::/126 (privacy review of P7b, L9).
                v6("fd00:6877::"),
                v6("fd00:6877::1"),
                v6("fd00:6877::2"),
                v6("fd00:6877::3"),
                v4(10, 111, 222, 4),
            )
        val outside = v6("fd00:6877::4")

        assertEquals(listOf("10.111.222.4"), UnderlyingDnsServers.of(servers, "wlan0"))
        assertEquals(listOf(text(outside)), UnderlyingDnsServers.of(listOf(outside, v6("fd00:6877::1")), "wlan0"))
    }

    @Test
    fun atMostEightWithoutDuplicates() {
        val servers = (1..12).map { v4(192, 0, 2, it) } + v4(192, 0, 2, 1)

        assertEquals((1..8).map { "192.0.2.$it" }, UnderlyingDnsServers.of(servers, null))
        assertEquals(listOf("192.0.2.1"), UnderlyingDnsServers.of(listOf(v4(192, 0, 2, 1), v4(192, 0, 2, 1)), null))
    }

    @Test
    fun tooLongZoneIsDropped() {
        assertEquals(emptyList<String>(), UnderlyingDnsServers.of(listOf(v6("fe80::1")), "x".repeat(65)))
        assertEquals(1, UnderlyingDnsServers.of(listOf(v6("fe80::1")), "x".repeat(64)).size)
    }
}
