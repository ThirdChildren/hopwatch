// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** `dns_queries.err`, every case of ADR-086. */
class DnsOutcomeTest {
    private fun resolver(
        rcode: Int,
        upstream: String? = "network",
    ) = DnsOutcome.of(origin = "resolver", rcode = rcode, upstream = upstream, err = null)

    private fun engine(
        err: String?,
        upstream: String?,
    ) = DnsOutcome.of(origin = "engine", rcode = 2, upstream = upstream, err = err)

    @Test
    fun nxdomainOfTheResolver() {
        // Also a block of Quad9's filter: it is an answer of the resolver.
        assertEquals("nxdomain", resolver(rcode = 3))
        assertEquals("nxdomain", resolver(rcode = 3, upstream = "dot"))
        // A passive answer has no upstream.
        assertEquals("nxdomain", resolver(rcode = 3, upstream = null))
    }

    @Test
    fun otherResolverAnswersHaveNoOutcome() {
        // The value stays in rcode: NOERROR, SERVFAIL, NOTIMP, REFUSED of the resolver.
        for (rcode in listOf(0, 1, 2, 4, 5, 9)) assertNull("rcode $rcode", resolver(rcode))
    }

    @Test
    fun resolverErrFieldIsIgnored() {
        assertNull(DnsOutcome.of(origin = "resolver", rcode = 0, upstream = "dot", err = "timeout"))
    }

    @Test
    fun noServersAndOverloadAreKeptWithoutPath() {
        assertEquals("no_servers", engine("no_servers", upstream = "network"))
        assertEquals("no_servers", engine("no_servers", upstream = "dot"))
        assertEquals("overload", engine("overload", upstream = null))
    }

    @Test
    fun dotErrorsArePrefixed() {
        for (cls in KNOWN_CLASSES) assertEquals("dot_$cls", engine(cls, upstream = "dot"))
    }

    @Test
    fun networkErrorsArePrefixed() {
        for (cls in KNOWN_CLASSES) assertEquals("network_$cls", engine(cls, upstream = "network"))
    }

    @Test
    fun aFailedFallbackCountsAsDot() {
        // The query failed in DoT first (ADR-086 point 2).
        assertEquals("dot_timeout", engine("timeout", upstream = "fallback"))
    }

    @Test
    fun unknownClassOfANewerEngineIsKept() {
        assertEquals("dot_quota_exceeded", engine("quota_exceeded", upstream = "dot"))
        assertEquals("network_x9", engine("x9", upstream = "network"))
        assertEquals("a".repeat(32), engine("a".repeat(32), upstream = null))
    }

    @Test
    fun malformedClassBecomesOther() {
        assertEquals("dot_other", engine("Timeout", upstream = "dot"))
        assertEquals("network_other", engine("tls-verify", upstream = "network"))
        assertEquals("dot_other", engine("a".repeat(33), upstream = "dot"))
        assertEquals("other", engine("", upstream = null))
        assertEquals("dot_other", engine("x y", upstream = "dot"))
        assertEquals("network_other", engine("é", upstream = "network"))
    }

    @Test
    fun missingClassIsOther() {
        assertEquals("dot_other", engine(null, upstream = "dot"))
        assertEquals("other", engine(null, upstream = null))
    }

    @Test
    fun unknownPathKeepsTheClassAlone() {
        assertEquals("timeout", engine("timeout", upstream = null))
        assertEquals("timeout", engine("timeout", upstream = "carrier_pigeon"))
    }

    @Test
    fun blockIsReservedForTheBlocksOfHopWatch() {
        assertEquals("block", DnsOutcome.of(origin = "block", rcode = 3, upstream = null, err = null))
    }

    @Test
    fun unknownOriginKeepsOnlyAPlainClass() {
        assertNull(DnsOutcome.of(origin = "cache", rcode = 0, upstream = null, err = null))
        assertEquals("stale", DnsOutcome.of(origin = "cache", rcode = 0, upstream = null, err = "stale"))
        assertEquals("other", DnsOutcome.of(origin = "cache", rcode = 0, upstream = null, err = "Stale!"))
    }

    private companion object {
        /** The classes of `dns_upstream` (docs/ENGINE_API.md). */
        val KNOWN_CLASSES =
            listOf("timeout", "tls_verify", "tls_handshake", "refused", "unreachable", "permission", "protect", "other")
    }
}
