// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P8 finding 3: when the system starts the service (always-on VPN) and it
 * gives up before the engine, the user must be told, or with lockdown the
 * phone is left without network in silence.
 */
class VpnNotificationsTest {
    @Test
    fun systemStartWithoutNetworkPermissionIsNotified() {
        assertEquals(
            R.string.vpn_error_network_permission,
            VpnNotifications.startFailureText(VpnError.NETWORK_PERMISSION_DENIED, fromApp = false),
        )
    }

    @Test
    fun systemStartWithoutConsentIsNotified() {
        assertEquals(
            R.string.vpn_error_consent,
            VpnNotifications.startFailureText(VpnError.CONSENT_MISSING, fromApp = false),
        )
    }

    @Test
    fun startFromTheAppIsExplainedByTheHomeOnly() {
        assertNull(VpnNotifications.startFailureText(VpnError.NETWORK_PERMISSION_DENIED, fromApp = true))
    }
}
