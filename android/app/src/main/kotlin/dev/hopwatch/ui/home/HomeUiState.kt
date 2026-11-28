// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.vpn.VpnState

/** State of the engine library, read once at startup. */
sealed interface EngineStatus {
    data object Loading : EngineStatus

    /** The engine is loaded and speaks the API level of this app. */
    data class Ready(
        val engineVersion: String,
    ) : EngineStatus

    /** The engine answered with another API level, or with a version string that does not parse. */
    data class Incompatible(
        val engineVersion: String,
        val requiredApiLevel: Int,
    ) : EngineStatus

    /** The native library could not be loaded or the engine call failed. */
    data object Unavailable : EngineStatus
}

data class HomeUiState(
    val engine: EngineStatus = EngineStatus.Loading,
    val vpn: VpnState = VpnState.Off,
    /** Engine counters, polled once per second only while the screen is visible and the VPN is on. */
    val stats: EngineStats? = null,
    /** GrapheneOS "Network" permission revoked for HopWatch (`NetworkAccess`, ADR-037). */
    val networkPermissionDenied: Boolean = false,
    /**
     * Android 17+: "Nearby devices" (ACCESS_LOCAL_NETWORK) not granted. The VPN
     * still starts, but LAN destinations are unreachable for every app.
     */
    val localNetworkDenied: Boolean = false,
    /** The user dismissed the system VPN consent dialog. */
    val consentDenied: Boolean = false,
) {
    val canStart: Boolean
        get() =
            engine is EngineStatus.Ready &&
                !networkPermissionDenied &&
                (vpn is VpnState.Off || vpn is VpnState.Error)

    /**
     * With always-on VPN the stop button is disabled: the system would not
     * restart a stopped VPN (ADR-038), so it is turned off in Settings.
     */
    val canStop: Boolean get() = vpn is VpnState.On && !vpn.alwaysOn

    val showStop: Boolean get() = vpn is VpnState.On || vpn is VpnState.Starting || vpn is VpnState.Stopping

    val alwaysOn: Boolean get() = (vpn as? VpnState.On)?.alwaysOn == true

    val lockdown: Boolean get() = (vpn as? VpnState.On)?.lockdown == true
}

/** One-shot requests that need an Activity (consent dialog, service intents, settings). */
sealed interface HomeEffect {
    data object StartVpn : HomeEffect

    data object StopVpn : HomeEffect

    /** Ask the running service to re-read always-on and lockdown. */
    data object RefreshVpn : HomeEffect

    data object OpenAppSettings : HomeEffect
}
