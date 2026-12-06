// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every combination of the Private DNS modes of the VPN and of the underlying network (ADR-039 point 7). */
class PrivateDnsStateTest {
    private val off = PrivateDnsMode.OFF
    private val opportunistic = PrivateDnsMode(active = true, serverName = null)

    // In strict mode isPrivateDnsActive is false until the resolver validates.
    private val strictPending = PrivateDnsMode(active = false, serverName = "dns.example")
    private val strict = PrivateDnsMode(active = true, serverName = "dns.example")
    private val otherStrict = PrivateDnsMode(active = true, serverName = "dns.other.example")

    private val underlyingModes = listOf(null, off, opportunistic, strictPending, strict)

    @Test
    fun withoutTheVpnNetworkTheStateIsUnknown() {
        for (underlying in underlyingModes) {
            assertEquals("underlying $underlying", PrivateDnsState.Unknown, PrivateDnsState.of(null, underlying))
        }
    }

    @Test
    fun withoutTheVpnModeAfterAFewSecondsTheStateFallsBack() {
        // Privacy review of P7b, M2: no callback for the VPN network.
        for (underlying in listOf(null, off, opportunistic)) {
            assertEquals(PrivateDnsState.OffOrOpportunistic, PrivateDnsState.of(null, underlying, vpnOverdue = true))
        }
        // "Hostname" below: the cautious Unknown text, which covers it, stays.
        assertEquals(PrivateDnsState.Unknown, PrivateDnsState.of(null, strict, vpnOverdue = true))
        assertEquals(PrivateDnsState.Unknown, PrivateDnsState.of(null, strictPending, vpnOverdue = true))
        // A mode that arrives late still decides.
        assertEquals(PrivateDnsState.Strict("dns.example"), PrivateDnsState.of(strict, null, vpnOverdue = true))
        assertEquals(
            PrivateDnsState.StrictNotApplied("dns.example"),
            PrivateDnsState.of(off, strict, vpnOverdue = true),
        )
    }

    @Test
    fun strictOnTheVpnMeansOnlyTheResolverIsSeen() {
        for (underlying in underlyingModes + otherStrict) {
            assertEquals(PrivateDnsState.Strict("dns.example"), PrivateDnsState.of(strict, underlying))
            assertEquals(PrivateDnsState.Strict("dns.example"), PrivateDnsState.of(strictPending, underlying))
        }
    }

    @Test
    fun strictOnlyOnTheUnderlyingNetworkIsNotApplied() {
        for (vpn in listOf(off, opportunistic)) {
            assertEquals(PrivateDnsState.StrictNotApplied("dns.example"), PrivateDnsState.of(vpn, strict))
            assertEquals(PrivateDnsState.StrictNotApplied("dns.example"), PrivateDnsState.of(vpn, strictPending))
        }
    }

    @Test
    fun offOrAutomaticEverywhereMeansTheQueriesAreSeen() {
        for (vpn in listOf(off, opportunistic)) {
            for (underlying in listOf(null, off, opportunistic)) {
                assertEquals(
                    "vpn $vpn, underlying $underlying",
                    PrivateDnsState.OffOrOpportunistic,
                    PrivateDnsState.of(vpn, underlying),
                )
            }
        }
    }

    @Test
    fun strictIsTheServerName() {
        assertTrue(strictPending.strict)
        assertFalse(opportunistic.strict)
        assertFalse(off.strict)
    }
}
