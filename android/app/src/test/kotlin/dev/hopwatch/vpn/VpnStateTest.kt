// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** docs/plans/M0-P7.md, "Da correggere" #5a/5b. */
class VpnStateTest {
    private val plain = VpnState.On(alwaysOn = false, lockdown = false)

    @Test
    fun alwaysOnTurnedOnWhileRunning() {
        assertEquals(
            VpnState.On(alwaysOn = true, lockdown = false),
            plain.refreshedFlags(alwaysOn = true, lockdown = false),
        )
    }

    @Test
    fun lockdownTurnedOnWhileRunning() {
        val alwaysOn = VpnState.On(alwaysOn = true, lockdown = false)
        assertEquals(
            VpnState.On(alwaysOn = true, lockdown = true),
            alwaysOn.refreshedFlags(alwaysOn = true, lockdown = true),
        )
    }

    @Test
    fun bothTurnedOffWhileRunning() {
        assertEquals(
            plain,
            VpnState.On(alwaysOn = true, lockdown = true).refreshedFlags(alwaysOn = false, lockdown = false),
        )
    }

    @Test
    fun unchangedFlagsNeedNoUpdate() {
        assertNull(plain.refreshedFlags(alwaysOn = false, lockdown = false))
    }

    @Test
    fun onlyARunningVpnHasFlags() {
        listOf(VpnState.Off, VpnState.Starting, VpnState.Stopping, VpnState.Error(VpnError.TUN_FAILED)).forEach {
            assertNull(it.refreshedFlags(alwaysOn = true, lockdown = true))
        }
    }
}
