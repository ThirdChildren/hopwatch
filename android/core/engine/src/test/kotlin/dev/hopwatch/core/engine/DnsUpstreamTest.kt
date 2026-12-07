// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsUpstreamTest {
    @Test
    fun presetsAreTheResolversOfAdr051() {
        // Values of ADR-051 and its update of 2026-11-29 (docs/DECISIONS.md), verified on
        // docs.quad9.net/services/ and developers.cloudflare.com/1.1.1.1/encryption/dns-over-tls/.
        assertEquals(
            DotServer("dns.quad9.net", listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9")),
            DotPresets.QUAD9,
        )
        assertEquals(
            DotServer("dns10.quad9.net", listOf("9.9.9.10", "149.112.112.10", "2620:fe::10", "2620:fe::fe:10")),
            DotPresets.QUAD9_UNFILTERED,
        )
        assertEquals(
            DotServer("one.one.one.one", listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")),
            DotPresets.CLOUDFLARE,
        )
        assertEquals(DotPresets.QUAD9, DotPresets.DEFAULT)
        // The presets pass the same validation as a custom resolver.
        for (preset in listOf(DotPresets.QUAD9, DotPresets.QUAD9_UNFILTERED, DotPresets.CLOUDFLARE)) {
            assertTrue(preset.name, DotServer.isValid(preset))
        }
    }

    @Test
    fun validCustomResolver() {
        assertEquals(
            DotServerParse.Valid(DotServer("dns.example.org", listOf("192.0.2.53", "2001:db8::53"))),
            DotServer.parse("  DNS.Example.ORG ", "192.0.2.53, 2001:DB8::53"),
        )
        // Spaces, new lines and semicolons separate too; duplicates go.
        assertEquals(
            DotServerParse.Valid(DotServer("a.b", listOf("192.168.1.2", "fd12::1"))),
            DotServer.parse("a.b", "192.168.1.2\nfd12::1; 192.168.1.2"),
        )
        // Duplicates by address, not by spelling: the first spelling stays.
        assertEquals(
            DotServerParse.Valid(DotServer("a.b", listOf("2001:db8::1", "192.0.2.1"))),
            DotServer.parse("a.b", "2001:db8::1, 2001:0DB8:0:0::1, 192.0.2.1, 2001:db8:0:0:0:0:0:1"),
        )
        assertFalse(DotServer.isValid(DotServer("a.b", listOf("2001:db8::1", "2001:0db8::1"))))
        // A resolver on the LAN and IPv6 with an IPv4 tail are accepted.
        assertTrue(DotServer.parse("dns.lan.example", "10.0.0.1") is DotServerParse.Valid)
        assertTrue(DotServer.parse("x-1.example", "64:ff9b::1.2.3.4") is DotServerParse.Valid)
        assertTrue(DotServer.parse("x", "1:2:3:4:5:6:7::") is DotServerParse.Valid)
        assertTrue(DotServer.parse("x", "1:2:3:4:5:6:7:8") is DotServerParse.Valid)
    }

    @Test
    fun invalidNames() {
        val long = "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(62)
        assertEquals(254, long.length)
        assertTrue(DotServer.parse(long.dropLast(1), "9.9.9.9") is DotServerParse.Valid)
        // The cases of the engine's TestParseConfigDoTInvalid, plus a few more.
        for (bad in listOf(
            "",
            long,
            "dns.quad9.net.",
            "dns_quad9.net",
            "-dns.quad9.net",
            "dns-.quad9.net",
            "dns..net",
            "9.9.9.9",
            "[2620:fe::fe]",
            "2620:fe::fe",
            "dnś.example",
            "dns quad9.net",
            "a".repeat(64) + ".net",
        )) {
            assertEquals(bad, DotServerParse.Invalid(DotServerError.NAME), DotServer.parse(bad, "9.9.9.9"))
        }
    }

    @Test
    fun invalidAddresses() {
        assertEquals(DotServerParse.Invalid(DotServerError.NO_ADDRESS), DotServer.parse("a.b", " , "))
        assertEquals(
            DotServerParse.Invalid(DotServerError.TOO_MANY_ADDRESSES),
            DotServer.parse("a.b", "1.1.1.1 1.1.1.2 1.1.1.3 1.1.1.4 1.1.1.5"),
        )
        for (bad in listOf(
            "dns.quad9.net",
            "9.9.9.9:853",
            "[2620:fe::fe]",
            "fe80::1%wlan0",
            "01.2.3.4",
            "256.1.1.1",
            "1.2.3",
            "1.2.3.4.5",
            "1::2::3",
            ":::",
            "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7:8::",
            "12345::1",
            "g::1",
            ":1::",
            "1::2:",
            "1.2.3.4::",
        )) {
            assertEquals(bad, DotServerParse.Invalid(DotServerError.ADDRESS), DotServer.parse("a.b", bad))
        }
    }

    @Test
    fun addressesThatCannotBeAResolver() {
        for (bad in listOf(
            "0.0.0.0",
            "0.1.2.3",
            "127.0.0.1",
            "127.0.0.53",
            "169.254.1.1",
            "224.0.0.1",
            "239.255.255.250",
            "240.0.0.1",
            "255.255.255.255",
            // The TUN: the fake DNS would forward to itself (ADR-071 point 7).
            "10.111.222.0",
            "10.111.222.2",
            "10.111.222.3",
            "::",
            "::1",
            "::ffff:9.9.9.9",
            "::ffff:127.0.0.1",
            "::9.9.9.9",
            "fe80::1",
            "febf::1",
            "ff02::1",
            "fd00:6877::1",
            "fd00:6877::3",
        )) {
            assertEquals(bad, DotServerParse.Invalid(DotServerError.ADDRESS_NOT_ALLOWED), DotServer.parse("a.b", bad))
        }
        for (ok in listOf("10.111.222.4", "10.0.2.2", "192.168.1.1", "fec0::1", "fd00:6877::4", "2620:fe::fe")) {
            assertTrue(ok, DotServer.parse("a.b", ok) is DotServerParse.Valid)
        }
    }

    @Test
    fun savedValuesAreRevalidated() {
        assertTrue(DotServer.isValid(DotServer("a.b", listOf("192.0.2.1"))))
        // Upper case or a value the parser would change is not a saved value.
        assertFalse(DotServer.isValid(DotServer("A.b", listOf("192.0.2.1"))))
        assertFalse(DotServer.isValid(DotServer("a.b", emptyList())))
        assertFalse(DotServer.isValid(DotServer("a.b", listOf("127.0.0.1"))))
        assertFalse(DotServer.isValid(DotServer("a.b", listOf("192.0.2.1", "192.0.2.1"))))
    }

    @Test
    fun dotStateFromTheWire() {
        assertEquals(DotState.OFF, DotState.fromWire("off"))
        assertEquals(DotState.IDLE, DotState.fromWire("idle"))
        assertEquals(DotState.OK, DotState.fromWire("ok"))
        assertEquals(DotState.FAILING, DotState.fromWire("failing"))
        assertEquals(DotState.UNKNOWN, DotState.fromWire("degraded"))
        assertEquals(DotState.UNKNOWN, DotState.fromWire(""))
        assertEquals(DotState.UNKNOWN, DotState.fromWire(null))
    }

    @Test
    fun wireValues() {
        assertEquals("network", DnsUpstreamConfig.Network.wireUpstream)
        assertEquals("none", DnsUpstreamConfig.Network.wireFallback)
        assertEquals("dot", DnsUpstreamConfig.DEFAULT.wireUpstream)
        assertEquals("none", DnsUpstreamConfig.DEFAULT.wireFallback)
        assertEquals("network", DnsUpstreamConfig.Dot(DotPresets.QUAD9, fallbackToNetwork = true).wireFallback)
        assertNull((DnsUpstreamConfig.Network as? DnsUpstreamConfig.Dot)?.server)
    }
}
