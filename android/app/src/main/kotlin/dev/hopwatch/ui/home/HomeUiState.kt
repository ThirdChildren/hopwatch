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

/**
 * The engine counters the Home shows, and nothing else (docs/plans/M1.md, P1).
 * The engine is polled once per second, but a new value reaches the UI only
 * when one of these fields changes: `uptimeMs` and the cumulative counters
 * that are not shown would otherwise recompose the screen on every tick.
 * Byte counts are formatted at the displayed precision, so traffic below that
 * precision does not change the state either.
 */
data class HomeStats(
    val tcpActive: Long,
    val udpActive: Long,
    val bytesUp: String,
    val bytesDown: String,
    val protectErrors: Long,
) {
    companion object {
        fun from(
            stats: EngineStats,
            formatUp: (Long) -> String,
            formatDown: (Long) -> String = formatUp,
        ) = HomeStats(
            tcpActive = stats.tcpActive,
            udpActive = stats.udpActive,
            bytesUp = formatUp(stats.bytesUp),
            bytesDown = formatDown(stats.bytesDown),
            protectErrors = stats.protectErrors,
        )
    }
}

data class HomeUiState(
    val engine: EngineStatus = EngineStatus.Loading,
    val vpn: VpnState = VpnState.Off,
    /** Shown counters; polled only while the screen is visible and the VPN is on. */
    val stats: HomeStats? = null,
    /** GrapheneOS "Network" permission revoked for HopWatch (`NetworkAccess`, ADR-037). */
    val networkPermissionDenied: Boolean = false,
    /**
     * Android 17+: "Nearby devices" (ACCESS_LOCAL_NETWORK) not granted. The VPN
     * still starts, but LAN destinations are unreachable for every app.
     */
    val localNetworkDenied: Boolean = false,
    /** The user dismissed the system VPN consent dialog. */
    val consentDenied: Boolean = false,
    /**
     * `android:debuggable` build: the data can be read with `adb run-as`, so
     * a fixed banner says not to use it for the reference recording (ADR-052).
     */
    val debugBuild: Boolean = false,
    /**
     * The app's explanation shown before the system asks for
     * ACCESS_LOCAL_NETWORK ("Nearby devices"), whose text talks about the
     * relative position of nearby devices.
     */
    val localNetworkRationale: Boolean = false,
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

    /** A Stop was ignored because always-on is set (ADR-038). */
    val stopIgnored: Boolean get() = (vpn as? VpnState.On)?.stopIgnored == true
}

/** One-shot requests that need an Activity (consent dialog, service intents, settings). */
sealed interface HomeEffect {
    data object StartVpn : HomeEffect

    data object StopVpn : HomeEffect

    /** Ask the running service to re-read always-on and lockdown. */
    data object RefreshVpn : HomeEffect

    data object OpenAppSettings : HomeEffect

    /** `Settings.ACTION_VPN_SETTINGS`, where always-on is turned off. */
    data object OpenVpnSettings : HomeEffect

    /**
     * Consent is there: ask for the missing runtime permissions (notifications,
     * and ACCESS_LOCAL_NETWORK only with [includeLocalNetwork]), then start
     * the VPN whatever the answer.
     */
    data class RequestPermissions(
        val includeLocalNetwork: Boolean,
    ) : HomeEffect
}
