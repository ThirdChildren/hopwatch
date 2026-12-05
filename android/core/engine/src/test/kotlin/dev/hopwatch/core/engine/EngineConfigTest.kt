// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineConfigTest {
    @Test
    fun releaseBuildLogsAtWarn() {
        // ADR-047 point 3: no IP, port or domain in the logs of a release build.
        assertEquals("warn", EngineConfig.forBuild(debuggable = false).logLevel)
    }

    @Test
    fun debugBuildLogsAtInfo() {
        // ADR-056: the cause of a TUN closure is logged at info.
        assertEquals("info", EngineConfig.forBuild(debuggable = true).logLevel)
    }

    @Test
    fun forBuildKeepsTheOtherDefaults() {
        assertEquals(
            """{"mtu":1400,"logLevel":"warn","batchIntervalMs":500,"echFronts":[]}""",
            EngineConfig.forBuild(debuggable = false, mtu = 1400).toJson(),
        )
    }

    @Test
    fun echFrontsAreWrittenInOrder() {
        // ADR-075: the most recent public names first, read from Room at every start.
        assertEquals(
            """{"mtu":1500,"logLevel":"info","batchIntervalMs":500,"echFronts":["b.example","a.example"]}""",
            EngineConfig.forBuild(debuggable = true, echFronts = listOf("b.example", "a.example")).toJson(),
        )
    }

    @Test
    fun defaultConfigIsWarn() {
        assertEquals("warn", EngineConfig().logLevel)
    }

    @Test
    fun updateWritesOnlyTheGivenKeys() {
        assertEquals("{}", EngineConfigUpdate().toJson())
        assertEquals("""{"flowUpdateIntervalMs":2000}""", EngineConfigUpdate(flowUpdateIntervalMs = 2000).toJson())
        assertEquals(
            """{"dnsServers":[],"flowUpdateIntervalMs":5000}""",
            EngineConfigUpdate(dnsServers = emptyList(), flowUpdateIntervalMs = 5000).toJson(),
        )
    }
}
