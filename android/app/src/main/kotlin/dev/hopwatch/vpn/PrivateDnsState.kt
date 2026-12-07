// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

/**
 * Private DNS as seen in the `LinkProperties` of one network (API 28):
 * [active] is `isPrivateDnsActive()`, [serverName] is
 * `getPrivateDnsServerName()`, non-null only in strict ("hostname") mode;
 * active without a name is opportunistic ("Automatic").
 */
data class PrivateDnsMode(
    val active: Boolean,
    val serverName: String?,
) {
    val strict: Boolean get() = serverName != null

    companion object {
        val OFF: PrivateDnsMode = PrivateDnsMode(active = false, serverName = null)
    }
}

/**
 * What Private DNS means for what HopWatch sees (ADR-039 point 7,
 * docs/plans/M1.md §P7b), from the modes of the VPN network (the app's
 * default network while the VPN runs, ADR-036) and of the underlying one.
 */
sealed interface PrivateDnsState {
    /**
     * "Off" or "Automatic": the queries reach the fake DNS in clear (the
     * opportunistic DoT of `netd` towards the fake DNS gets a RST and falls
     * back to UDP/53), so HopWatch sees them; in P7b it forwards them in
     * clear to the DNS servers of the network.
     */
    data object OffOrOpportunistic : PrivateDnsState

    /** "Hostname" applied to the VPN: the queries are encrypted before HopWatch, which sees only the resolver. */
    data class Strict(
        val serverName: String,
    ) : PrivateDnsState

    /**
     * "Hostname" on the underlying network but not on the VPN: the queries
     * go through HopWatch, in clear, instead of to [serverName] in DoT.
     */
    data class StrictNotApplied(
        val serverName: String,
    ) : PrivateDnsState

    /**
     * The VPN network has not been seen yet: the Home says the queries go
     * through HopWatch in clear unless Private DNS is in "hostname" mode.
     */
    data object Unknown : PrivateDnsState

    companion object {
        /**
         * The VPN network decides: strict there means strict. Otherwise a
         * strict underlying network means that Android's choice is not
         * applied. Without the VPN's mode nothing can be said; once it is
         * [vpnOverdue] (no callback for a few seconds, privacy review of P7b,
         * M2) the state falls back to [OffOrOpportunistic], unless the
         * underlying network is strict: then it stays [Unknown], whose text
         * covers the "hostname" mode.
         */
        fun of(
            vpn: PrivateDnsMode?,
            underlying: PrivateDnsMode?,
            vpnOverdue: Boolean = false,
        ): PrivateDnsState {
            if (vpn == null) {
                return if (vpnOverdue && underlying?.strict != true) OffOrOpportunistic else Unknown
            }
            vpn.serverName?.let { return Strict(it) }
            underlying?.serverName?.let { return StrictNotApplied(it) }
            return OffOrOpportunistic
        }
    }
}

/**
 * The DNS side of a running VPN, shown by the Home: whether the queries go
 * through the fake DNS ("Intercept DNS", ADR-039 point 9) and the Private
 * DNS state. `AppGraph.dnsStatus` is null while the VPN is off.
 * [settingsUnreadable]: "Intercept DNS" could not be read, so this session
 * runs without interception, as in M0 (privacy review of P7b, L7).
 * [customDotInvalid]: the saved custom DoT resolver no longer validates, so
 * this session runs without interception too (privacy review of P7c).
 */
data class DnsStatus(
    val intercept: Boolean,
    val privateDns: PrivateDnsState,
    val settingsUnreadable: Boolean = false,
    val customDotInvalid: Boolean = false,
)
