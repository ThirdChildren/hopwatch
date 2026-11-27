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
    fun applyTo(builder: TunBuilder) {
        builder.setSession(session)
        builder.setMtu(mtu)
        addresses.forEach(builder::addAddress)
        routes.forEach(builder::addRoute)
        dnsServers.forEach(builder::addDnsServer)
        builder.setMetered(metered)
    }

    companion object {
        /**
         * M0 (docs/plans/M0.md §5, P6a): IPv4 /30 and IPv6 ULA /126, default
         * routes for both families (also on IPv4-only networks, so that IPv6
         * never leaks around the VPN), MTU 1500, no DNS server (ADR-013: the
         * DNS servers of the default network are used and the queries are
         * forwarded as ordinary traffic) and `setMetered(false)`, which makes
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
