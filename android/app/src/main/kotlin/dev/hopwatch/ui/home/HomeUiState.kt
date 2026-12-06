// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.geo.GeoDbState
import dev.hopwatch.geo.GeoStatus
import dev.hopwatch.vpn.DnsStatus
import dev.hopwatch.vpn.PrivateDnsState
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

/** The GeoIP databases as the Home and Informazioni show them (finding 26). */
sealed interface GeoSummary {
    data object Loading : GeoSummary

    /**
     * Release months (`YYYY-MM`) of the loaded databases, null when the
     * metadata has no date; `*Shipped` false for one this build does not ship.
     */
    data class Ready(
        val countryMonth: String?,
        val asnMonth: String?,
        val countryShipped: Boolean = true,
        val asnShipped: Boolean = true,
    ) : GeoSummary

    /** This build has no GeoIP database (local build without `make geodata`). */
    data object Absent : GeoSummary

    /** A database could not be loaded even after a fresh copy: "GeoIP not available". */
    data object Unavailable : GeoSummary

    companion object {
        fun of(status: GeoStatus): GeoSummary {
            val states = listOf(status.country, status.asn)
            return when {
                states.any { it == GeoDbState.Pending } -> {
                    Loading
                }

                states.any { it == GeoDbState.Failed } -> {
                    Unavailable
                }

                states.all { it == GeoDbState.Absent } -> {
                    Absent
                }

                else -> {
                    Ready(
                        countryMonth = (status.country as? GeoDbState.Loaded)?.month,
                        asnMonth = (status.asn as? GeoDbState.Loaded)?.month,
                        countryShipped = status.country != GeoDbState.Absent,
                        asnShipped = status.asn != GeoDbState.Absent,
                    )
                }
            }
        }
    }
}

/** The text of the DNS card (P7b; privacy review of P7b, L7 and M2). */
enum class DnsNote {
    /** "Intercept DNS" could not be read: this session runs without interception. */
    SETTINGS_UNREADABLE,
    INTERCEPT_OFF,

    /** Private DNS mode still unknown: cautious text, valid for every mode. */
    READING,
    VISIBLE,
    STRICT,
    STRICT_NOT_APPLIED,
    ;

    companion object {
        fun of(status: DnsStatus): DnsNote =
            when {
                status.settingsUnreadable -> {
                    SETTINGS_UNREADABLE
                }

                !status.intercept -> {
                    INTERCEPT_OFF
                }

                else -> {
                    when (status.privateDns) {
                        PrivateDnsState.Unknown -> READING
                        PrivateDnsState.OffOrOpportunistic -> VISIBLE
                        is PrivateDnsState.Strict -> STRICT
                        is PrivateDnsState.StrictNotApplied -> STRICT_NOT_APPLIED
                    }
                }
            }
    }
}

/** What the "On" text says about DNS (privacy review of P7b, L3). */
enum class VpnOnDns {
    /** DNS goes through the engine too. */
    INCLUDED,

    /** "Intercept DNS" off (or unreadable): DNS does not go through HopWatch. */
    EXCLUDED,

    /** Not known yet: the text says "DNS included if Intercept DNS is on". */
    UNKNOWN,
    ;

    companion object {
        fun of(dns: DnsStatus?): VpnOnDns =
            when (dns?.intercept) {
                true -> INCLUDED
                false -> EXCLUDED
                null -> UNKNOWN
            }
    }
}

data class HomeUiState(
    val engine: EngineStatus = EngineStatus.Loading,
    val vpn: VpnState = VpnState.Off,
    /** Interception and Private DNS while the VPN is on (P7b); null otherwise. */
    val dns: DnsStatus? = null,
    val geo: GeoSummary = GeoSummary.Loading,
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

    val dnsNote: DnsNote? get() = dns?.let(DnsNote::of)

    val vpnOnDns: VpnOnDns get() = VpnOnDns.of(dns)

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
