// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.EngineConfig

/** An address or route prefix, e.g. `10.111.222.1/30`. */
data class IpPrefix(
    val address: String,
    val prefixLength: Int,
) {
    override fun toString(): String = "$address/$prefixLength"
}

/**
 * The subset of `VpnService.Builder` that HopWatch uses. The service adapts the
 * real builder; tests record the calls. There is deliberately no `setBlocking`
 * (the engine switches the fd to non-blocking itself, docs/ENGINE_API.md) and
 * no `addDisallowedApplication` (ADR-014).
 */
interface TunBuilder {
    fun setSession(session: String)

    fun setMtu(mtu: Int)

    fun addAddress(prefix: IpPrefix)

    fun addRoute(prefix: IpPrefix)

    fun addDnsServer(address: String)

    fun setMetered(metered: Boolean)
}

/** TUN interface parameters, a pure value so that they can be unit tested. */
data class TunConfig(
    val session: String,
    val mtu: Int,
    val addresses: List<IpPrefix>,
    val routes: List<IpPrefix>,
    val dnsServers: List<String>,
    val metered: Boolean,
) {
    /**
     * `fakeDns` of the engine config (ADR-039): the address given to
     * `addDnsServer`, or empty when the TUN has no DNS server. Coherent by
     * construction, so the engine never relays for a DNS the system does not
     * use, nor misses the queries of one it does.
     */
    val fakeDns: String get() = dnsServers.singleOrNull().orEmpty()

    fun applyTo(builder: TunBuilder) {
        builder.setSession(session)
        builder.setMtu(mtu)
        addresses.forEach(builder::addAddress)
        routes.forEach(builder::addRoute)
        dnsServers.forEach(builder::addDnsServer)
        builder.setMetered(metered)
    }

    companion object {
        /** The fake DNS (ADR-039): IPv4 only, in the /30 of the TUN, so it never leaves the TUN. */
        const val FAKE_DNS: String = "10.111.222.2"

        /**
         * M1 (docs/plans/M1.md, P7b): [m0] plus `addDnsServer(FAKE_DNS)` when
         * "Intercept DNS" is on (the default): the queries of `netd` enter the
         * TUN and reach the engine's relay. Off, the TUN is the one of M0 and
         * the system resolves on the underlying network (ADR-034, ADR-039
         * point 9).
         */
        fun m1(
            session: String,
            interceptDns: Boolean,
        ): TunConfig = m0(session).copy(dnsServers = if (interceptDns) listOf(FAKE_DNS) else emptyList())

        /**
         * M0 (docs/plans/M0.md §5, P6a): IPv4 /30 and IPv6 ULA /126, default
         * routes for both families (also on IPv4-only networks, so that IPv6
         * never leaks around the VPN), MTU 1500, no DNS server (ADR-034: the
         * system then resolves on the underlying network, outside the TUN)
         * and `setMetered(false)`, which makes
         * the VPN inherit the metered state of the underlying network.
         */
        fun m0(session: String): TunConfig =
            TunConfig(
                session = session,
                mtu = EngineConfig.DEFAULT_MTU,
                addresses = listOf(IpPrefix("10.111.222.1", 30), IpPrefix("fd00:6877::1", 126)),
                routes = listOf(IpPrefix("0.0.0.0", 0), IpPrefix("::", 0)),
                dnsServers = emptyList(),
                metered = false,
            )
    }
}
