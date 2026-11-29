// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineVersionTest {
    @Test
    fun parsesCurrentEngineVersion() {
        val version = EngineVersion.parse("engine/0.2.0+api.2")

        assertEquals(EngineVersion(major = 0, minor = 2, patch = 0, apiLevel = 2), version)
        assertTrue(version!!.isCompatible)
        assertEquals("engine/0.2.0+api.2", version.toString())
    }

    @Test
    fun otherApiLevelIsIncompatible() {
        listOf("engine/0.1.0+api.1" to 1, "engine/1.4.2+api.3" to 3).forEach { (raw, level) ->
            val version = EngineVersion.parse(raw)!!

            assertEquals(level, version.apiLevel)
            assertFalse("$raw must be incompatible", version.isCompatible)
        }
    }

    @Test
    fun rejectsMalformedVersions() {
        listOf(
            "",
            "engine/0.1.0",
            "engine/0.1+api.1",
            "engine/0.1.0+api.",
            "engine/0.1.0+api.1 ",
            " engine/0.1.0+api.1",
            "engine/0.1.0+api.1\n",
            "engine/a.b.c+api.1",
            "engine/-1.0.0+api.1",
            "Engine/0.1.0+api.1",
            "engine/0.1.0+api.99999999999",
        ).forEach { raw ->
            assertNull("\"$raw\" must not parse", EngineVersion.parse(raw))
        }
    }

    @Test
    fun supportedApiLevelIsTwo() {
        assertEquals(2, EngineVersion.SUPPORTED_API_LEVEL)
    }
}
