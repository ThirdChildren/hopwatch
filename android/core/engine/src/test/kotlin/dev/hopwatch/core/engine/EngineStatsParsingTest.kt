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
    fun parsesApi2Fields() {
        // docs/ENGINE_API.md, `Stats()` in api.2.
        val json =
            """
            { "uptimeMs": 120000, "dialErrors": 4, "dialErrorsV4": 0, "dialErrorsV6": 4,
              "dialErrorsBy": {"refused": 0, "timeout": 1, "unreachable": 2, "permission": 1, "other": 0},
              "networkChanges": 1, "goroutines": 57, "goHeapBytes": 7340032,
              "flowsOpened": 534, "uidUnknown": 2, "eventsDropped": 3,
              "dnsQueries": 310, "dnsFailures": 1, "dnsCacheEntries": 288,
              "dotState": "ok", "dotQueries": 305, "dotFailures": 0, "dotHandshakes": 4, "dnsFallbacks": 0,
              "geo": {"country": true, "asn": false} }
            """.trimIndent()

        assertEquals(
            EngineStats(
                uptimeMs = 120_000,
                dialErrors = 4,
                dialErrorsV6 = 4,
                dialErrorsBy = DialErrorsBy(timeout = 1, unreachable = 2, permission = 1),
                networkChanges = 1,
                goroutines = 57,
                goHeapBytes = 7_340_032,
                flowsOpened = 534,
                uidUnknown = 2,
                eventsDropped = 3,
                dnsQueries = 310,
                dnsFailures = 1,
                dnsCacheEntries = 288,
                dotState = "ok",
                dotQueries = 305,
                dotHandshakes = 4,
                geo = GeoDbStatus(country = true, asn = false),
            ),
            EngineStats.parseOrNull(json),
        )
    }

    @Test
    fun fieldsOfLaterStepsDefaultWhenAbsent() {
        // P3 engine: no dns*, dot* or geo yet.
        val stats = EngineStats.parseOrNull("""{"flowsOpened":5,"uidUnknown":1,"eventsDropped":0}""")!!

        assertEquals(5L, stats.flowsOpened)
        assertNull(stats.dotState)
        assertNull(stats.geo)
        assertEquals(DialErrorsBy(), stats.dialErrorsBy)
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

    @Test
    fun parsesGeoDbMetadata() {
        assertEquals(
            GeoDbMetadata(kind = "country", type = "DBIP-Country-Lite", buildEpoch = 1_764_547_200, ipVersion = 6),
            GeoDbMetadata.parseOrNull(
                """{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}""",
            ),
        )
        // An unloaded database: only the kind.
        assertEquals(GeoDbMetadata(kind = "asn"), GeoDbMetadata.parseOrNull("""{"kind":"asn"}"""))
        assertNull(GeoDbMetadata.parseOrNull("""{"buildEpoch":"soon"}"""))
        assertNull(GeoDbMetadata.parseOrNull("not json"))
    }
}
