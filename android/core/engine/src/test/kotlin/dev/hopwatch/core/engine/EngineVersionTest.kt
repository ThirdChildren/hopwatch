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
        val version = EngineVersion.parse("engine/0.1.0+api.1")

        assertEquals(EngineVersion(major = 0, minor = 1, patch = 0, apiLevel = 1), version)
        assertTrue(version!!.isCompatible)
        assertEquals("engine/0.1.0+api.1", version.toString())
    }

    @Test
    fun otherApiLevelIsIncompatible() {
        val version = EngineVersion.parse("engine/1.4.2+api.2")!!

        assertEquals(2, version.apiLevel)
        assertFalse(version.isCompatible)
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
    fun supportedApiLevelIsOne() {
        assertEquals(1, EngineVersion.SUPPORTED_API_LEVEL)
    }
}
