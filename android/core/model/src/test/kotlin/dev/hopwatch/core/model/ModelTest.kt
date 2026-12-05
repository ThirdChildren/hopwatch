// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTest {
    @Test
    fun flowIdCombinesSessionAndEngineId() {
        val id = FlowId.of(sessionId = 3, engineId = 0xFFFF_FFFFL)

        assertEquals(3L * (1L shl 32) + 0xFFFF_FFFFL, id)
        assertEquals(3L, FlowId.sessionId(id))
        assertEquals(0xFFFF_FFFFL, FlowId.engineId(id))
        assertTrue(FlowId.of(Int.MAX_VALUE.toLong(), 0xFFFF_FFFFL) > 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun flowIdRejectsAnEngineIdBeyondUint32() {
        FlowId.of(sessionId = 1, engineId = 1L shl 32)
    }

    @Test(expected = IllegalArgumentException::class)
    fun flowIdRejectsSessionZero() {
        FlowId.of(sessionId = 0, engineId = 1)
    }

    @Test
    fun wireValuesRoundTrip() {
        DomainSource.entries.filter { it != DomainSource.OTHER }.forEach {
            assertEquals(it, DomainSource.fromWire(it.wire))
        }
        assertEquals(DomainSource.SNI_OUTER, DomainSource.fromWire("sni_outer"))
        assertEquals(DomainSource.OTHER, DomainSource.fromWire("quic"))
        assertEquals(DomainSource.NONE, DomainSource.fromWire(null))
        assertEquals(CloseReason.LOST, CloseReason.fromWire("lost"))
        assertEquals(CloseReason.OTHER, CloseReason.fromWire("something"))
        assertNull(CloseReason.fromWire(null))
        assertEquals(SessionEndReason.REVOKE, SessionEndReason.fromWire("revoke"))
        assertNull(SessionEndReason.fromWire(null))
        assertEquals(DnsUidSource.CORRELATED, DnsUidSource.fromWire("correlated"))
        assertEquals(DnsUidSource.NONE, DnsUidSource.fromWire("?"))
    }

    @Test
    fun appUidsInEveryProfile() {
        assertTrue(Uids.isApp(10_000))
        assertTrue(Uids.isApp(1_010_077))
        assertFalse(Uids.isApp(1_000))
        assertFalse(Uids.isApp(1_001_000))
        assertFalse(Uids.isApp(Uids.UNKNOWN))
    }

    @Test
    fun systemUidsAndProfiles() {
        assertTrue(Uids.isSystem(0))
        assertTrue(Uids.isSystem(1_000))
        assertTrue(Uids.isSystem(1_001_000))
        assertFalse(Uids.isSystem(10_000))
        assertFalse(Uids.isSystem(Uids.UNKNOWN))
        assertEquals(0, Uids.userId(10_123))
        assertEquals(10, Uids.userId(1_010_123))
        assertEquals(-1, Uids.userId(Uids.UNKNOWN))
    }
}
