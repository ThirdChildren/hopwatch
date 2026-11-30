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
    fun stopIgnoredOnlyWithAlwaysOn() {
        val alwaysOn = VpnState.On(alwaysOn = true, lockdown = true)

        assertEquals(alwaysOn.copy(stopIgnored = true), alwaysOn.withStopIgnored())
        assertNull("already shown", alwaysOn.copy(stopIgnored = true).withStopIgnored())
        assertNull("a plain VPN stops", plain.withStopIgnored())
        listOf(VpnState.Off, VpnState.Starting, VpnState.Stopping, VpnState.Error(VpnError.TUN_FAILED)).forEach {
            assertNull(it.withStopIgnored())
        }
    }

    @Test
    fun turningAlwaysOnOffClearsTheIgnoredStop() {
        val ignored = VpnState.On(alwaysOn = true, lockdown = false, stopIgnored = true)

        assertEquals(plain, ignored.refreshedFlags(alwaysOn = false, lockdown = false))
        assertEquals(
            "lockdown changed, always-on still set: the explanation stays",
            VpnState.On(alwaysOn = true, lockdown = true, stopIgnored = true),
            ignored.refreshedFlags(alwaysOn = true, lockdown = true),
        )
    }

    @Test
    fun onlyARunningVpnHasFlags() {
        listOf(VpnState.Off, VpnState.Starting, VpnState.Stopping, VpnState.Error(VpnError.TUN_FAILED)).forEach {
            assertNull(it.refreshedFlags(alwaysOn = true, lockdown = true))
        }
    }
}
