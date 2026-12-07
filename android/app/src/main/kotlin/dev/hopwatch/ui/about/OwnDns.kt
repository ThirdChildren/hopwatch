// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.about

import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.data.settings.SettingsValues
import dev.hopwatch.core.engine.DnsUpstreamConfig

/**
 * The DNS connections HopWatch opens itself, for "Informazioni" (finding
 * 48): they are not flows, so the connection list never shows them. From
 * the settings: what the next queries do.
 */
sealed interface OwnDns {
    data object Loading : OwnDns

    /** "Intercept DNS" off: the queries do not go through HopWatch. */
    data object NotIntercepted : OwnDns

    /** The saved custom resolver is not valid: the VPN starts without interception. */
    data object CustomInvalid : OwnDns

    /** In clear to the DNS servers of the network, port 53. */
    data object Network : OwnDns

    /** DNS over TLS to [name] (port 853); [preset] null for a custom resolver. */
    data class Dot(
        val name: String,
        val preset: DnsResolver?,
        val fallback: Boolean,
    ) : OwnDns

    companion object {
        fun of(values: SettingsValues): OwnDns {
            if (!values.interceptDns) return NotIntercepted
            return when (val dns = values.dnsUpstream()) {
                // A damaged custom resolver: the VPN starts without interception.
                null -> {
                    CustomInvalid
                }

                DnsUpstreamConfig.Network -> {
                    Network
                }

                is DnsUpstreamConfig.Dot -> {
                    Dot(
                        dns.server.name,
                        DnsResolver.presetOf(dns.server),
                        dns.fallbackToNetwork,
                    )
                }
            }
        }
    }
}
