// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsCorrelatorTest {
    @Test
    fun firstFlowWithAUidResolvesTheQueryOnce() {
        val correlator = DnsCorrelator()
        val query = DnsCorrelator.Query(ts = 1_000)
        correlator.register(query, listOf("192.0.2.1", "192.0.2.2"))

        assertNull(correlator.onFlow("192.0.2.1", 2_000, uid = -1))
        assertSame(query, correlator.onFlow("192.0.2.2", 3_000, uid = 10_001))
        assertNull("already resolved", correlator.onFlow("192.0.2.1", 4_000, uid = 10_002))
        assertEquals(10_001, query.uid)
    }

    @Test
    fun windowIsThirtySeconds() {
        val correlator = DnsCorrelator()
        val query = DnsCorrelator.Query(ts = 1_000)
        correlator.register(query, listOf("192.0.2.1"))

        assertNull(correlator.onFlow("192.0.2.1", 31_001, uid = 10_001))
        assertFalse(query.isResolved)
        assertEquals("expired entries are dropped", 0, correlator.size)
    }

    @Test
    fun flowAtTheEdgeOfTheWindowIsCorrelated() {
        val correlator = DnsCorrelator()
        val query = DnsCorrelator.Query(ts = 1_000)
        correlator.register(query, listOf("192.0.2.1"))

        assertSame(query, correlator.onFlow("192.0.2.1", 31_000, uid = 10_001))
    }

    @Test
    fun flowStampedUpToOneSecondBeforeTheAnswerIsCorrelated() {
        val correlator = DnsCorrelator()
        val query = DnsCorrelator.Query(ts = 10_000)
        correlator.register(query, listOf("192.0.2.1", "192.0.2.2"))

        assertNull("opened before the answer: not caused by it", correlator.onFlow("192.0.2.1", 8_999, uid = 10_001))
        assertFalse(query.isResolved)
        assertSame(query, correlator.onFlow("192.0.2.2", 9_000, uid = 10_001))
    }

    @Test
    fun laterQueryForTheSameIpWins() {
        val correlator = DnsCorrelator()
        val older = DnsCorrelator.Query(ts = 1_000)
        val newer = DnsCorrelator.Query(ts = 2_000)
        correlator.register(older, listOf("192.0.2.1"))
        correlator.register(newer, listOf("192.0.2.1"))

        assertSame(newer, correlator.onFlow("192.0.2.1", 3_000, uid = 10_001))
        assertFalse(older.isResolved)
    }

    @Test
    fun atMost4096Ips() {
        val correlator = DnsCorrelator()
        val first = DnsCorrelator.Query(ts = 1_000)
        correlator.register(first, listOf("10.0.0.0"))
        for (i in 1..DnsCorrelator.MAX_ENTRIES) {
            correlator.register(DnsCorrelator.Query(ts = 1_000), listOf("10.0.${i / 256}.${i % 256}"))
        }

        assertEquals(DnsCorrelator.MAX_ENTRIES, correlator.size)
        assertNull("the oldest IP was evicted", correlator.onFlow("10.0.0.0", 1_500, uid = 10_001))
    }

    @Test
    fun namesInTheAnswerAreSkipped() {
        val correlator = DnsCorrelator()
        correlator.register(
            DnsCorrelator.Query(ts = 1),
            listOf("alias.example.org", "", "1.2.3", "fe80::1", "::ffff:192.0.2.1", "192.0.2.300x"),
        )

        assertEquals(2, correlator.size)
    }

    @Test
    fun ipLiteralCheck() {
        assertTrue(DnsCorrelator.looksLikeIpLiteral("2001:db8::1"))
        assertTrue(DnsCorrelator.looksLikeIpLiteral("203.0.113.5"))
        assertFalse(DnsCorrelator.looksLikeIpLiteral("cafe.example"))
        assertFalse(DnsCorrelator.looksLikeIpLiteral("a".repeat(50)))
    }

    @Test
    fun clearForgetsEverything() {
        val correlator = DnsCorrelator()
        correlator.register(DnsCorrelator.Query(ts = 1), listOf("192.0.2.1"))
        correlator.clear()

        assertNull(correlator.onFlow("192.0.2.1", 2, uid = 10_001))
    }
}
