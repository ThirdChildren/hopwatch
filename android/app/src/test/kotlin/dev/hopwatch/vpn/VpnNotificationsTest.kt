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

    @Test
    fun statusTextFollowsTheDnsUpstream() {
        // docs/plans/M1.md §P7c: the status notification changes text only with the state.
        assertEquals(R.string.notification_status_text, VpnNotifications.statusText(StatusDns.NORMAL))
        assertEquals(R.string.notification_status_dot_failing, VpnNotifications.statusText(StatusDns.DOT_FAILING))
        assertEquals(R.string.notification_status_dot_fallback, VpnNotifications.statusText(StatusDns.FALLBACK_IN_USE))
        assertEquals(R.string.notification_status_dot_refusing, VpnNotifications.statusText(StatusDns.DOT_REFUSING))
    }
}
