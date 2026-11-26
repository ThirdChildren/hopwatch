// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineStatsParsingTest {
    @Test
    fun parsesApi1Schema() {
        val json =
            """
            { "uptimeMs": 120000, "tcpActive": 12, "udpActive": 3, "tcpOpened": 456, "udpOpened": 78,
              "bytesUp": 1048576, "bytesDown": 8388608, "dialErrors": 4, "protectErrors": 0,
              "udpDropped": 0, "nonUnicastDropped": 2 }
            """.trimIndent()

        assertEquals(
            EngineStats(
                uptimeMs = 120_000,
                tcpActive = 12,
                udpActive = 3,
                tcpOpened = 456,
                udpOpened = 78,
                bytesUp = 1_048_576,
                bytesDown = 8_388_608,
                dialErrors = 4,
                protectErrors = 0,
                udpDropped = 0,
                nonUnicastDropped = 2,
            ),
            EngineStats.parseOrNull(json),
        )
    }

    @Test
    fun stoppedEngineReportsZeroes() {
        val json =
            """{"uptimeMs":0,"tcpActive":0,"udpActive":0,"tcpOpened":0,"udpOpened":0,"bytesUp":0,""" +
                """"bytesDown":0,"dialErrors":0,"protectErrors":0,"udpDropped":0,"nonUnicastDropped":0}"""

        assertEquals(EngineStats(), EngineStats.parseOrNull(json))
    }

    @Test
    fun ignoresFieldsAddedByLaterMilestones() {
        val stats = EngineStats.parseOrNull("""{"bytesUp":10,"pps":5,"bps":{"up":1}}""")

        assertEquals(EngineStats(bytesUp = 10), stats)
    }

    @Test
    fun countersBeyondIntRangeAreKept() {
        val stats = EngineStats.parseOrNull("""{"bytesDown":9007199254740993}""")

        assertEquals(9_007_199_254_740_993L, stats?.bytesDown)
    }

    @Test
    fun malformedJsonReturnsNull() {
        listOf("", "not json", "[]", """{"bytesUp":"many"}""", """{"bytesUp":1.5}""", "{").forEach { json ->
            assertNull("\"$json\" must not parse", EngineStats.parseOrNull(json))
        }
    }
}
