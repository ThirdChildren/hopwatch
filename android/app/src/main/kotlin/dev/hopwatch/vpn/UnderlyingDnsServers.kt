// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.EngineConfig
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * `dnsServers` of the engine config from `LinkProperties.getDnsServers()` of
 * the underlying network (ADR-039 point 2). The engine rejects the whole
 * list for one bad entry, so the entries it would refuse are dropped here:
 * loopback, unspecified, multicast and broadcast addresses, and the
 * addresses of the TUN, 10.111.222.0/30 and fd00:6877::/126 (the fake DNS
 * must never be its own upstream; a real DNS server there would also clash
 * with the TUN address). A link-local IPv6
 * server gets the zone of the network's interface (`fe80::1%wlan0`), without
 * which it cannot be reached; without a zone it is dropped. At most
 * [EngineConfig.MAX_DNS_SERVERS], in the order of the network, no duplicates.
 * The text is an IP literal only: nothing is ever resolved.
 */
object UnderlyingDnsServers {
    private const val MAX_ZONE_LENGTH = 64

    fun of(
        servers: List<InetAddress>,
        interfaceName: String?,
    ): List<String> =
        servers
            .asSequence()
            .mapNotNull { literal(it, interfaceName) }
            .distinct()
            .take(EngineConfig.MAX_DNS_SERVERS)
            .toList()

    private fun literal(
        address: InetAddress,
        interfaceName: String?,
    ): String? {
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isMulticastAddress) return null
        // getHostAddress never resolves; the zone, if any, is rebuilt below.
        val text = address.hostAddress?.substringBefore('%') ?: return null
        return when (address) {
            is Inet4Address -> {
                text.takeUnless { isBroadcast(address) || inTunSubnet(address) }
            }

            is Inet6Address -> {
                when {
                    inTunSubnet6(address) -> null
                    address.isLinkLocalAddress -> withZone(text, address, interfaceName)
                    else -> text
                }
            }

            else -> {
                null
            }
        }
    }

    private fun withZone(
        text: String,
        address: Inet6Address,
        interfaceName: String?,
    ): String? {
        val zone =
            interfaceName?.takeIf { it.isNotEmpty() }
                ?: address.scopeId.takeIf { it != 0 }?.toString()
                ?: return null
        return if (zone.length > MAX_ZONE_LENGTH || zone.any { it == '%' || it.isWhitespace() }) null else "$text%$zone"
    }

    private fun isBroadcast(address: Inet4Address): Boolean = address.address.all { it == ALL_ONES }

    /** 10.111.222.0/30: the app address and the fake DNS ([TunConfig.FAKE_DNS]). */
    private fun inTunSubnet(address: Inet4Address): Boolean {
        val b = address.address
        return b[0] == TUN_A && b[1] == TUN_B && b[2] == TUN_C && (b[3].toInt() and TUN_MASK) == 0
    }

    /** fd00:6877::/126: the IPv6 ULA of the TUN (privacy review of P7b, L9). */
    private fun inTunSubnet6(address: Inet6Address): Boolean {
        val b = address.address
        return TUN6_PREFIX.indices.all { b[it] == TUN6_PREFIX[it] } && (b[15].toInt() and TUN_MASK) == 0
    }

    // fd00:6877:0000:0000:0000:0000:0000:00xx, the first 15 bytes.
    private val TUN6_PREFIX = byteArrayOf(0xfd.toByte(), 0, 0x68, 0x77, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    private const val ALL_ONES: Byte = -1
    private const val TUN_A: Byte = 10
    private const val TUN_B: Byte = 111
    private const val TUN_C: Byte = 222.toByte()
    private const val TUN_MASK = 0xFC
}
