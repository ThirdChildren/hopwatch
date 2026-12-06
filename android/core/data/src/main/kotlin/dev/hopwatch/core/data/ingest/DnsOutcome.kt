// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.engine.DnsEvent

/**
 * `dns_queries.err` (ADR-086, finding 56 of docs/plans/M1.md §13): the
 * outcome of a query, so that a NXDOMAIN of the resolver, a DoT failure, a
 * missing resolver and (in M5) a block of HopWatch are told apart by one
 * column. A pure function of the `dns` event.
 */
object DnsOutcome {
    const val NXDOMAIN: String = "nxdomain"
    const val NO_SERVERS: String = "no_servers"
    const val OVERLOAD: String = "overload"

    /** Reserved for the blocks of HopWatch (M5, `origin: block`); the engine of M1 never produces it. */
    const val BLOCK: String = "block"
    const val OTHER: String = "other"

    private const val ORIGIN_RESOLVER = "resolver"
    private const val ORIGIN_ENGINE = "engine"
    private const val ORIGIN_BLOCK = "block"
    private const val RCODE_NXDOMAIN = 3

    /** A class of a newer engine is kept as it is only if it is short and plain. */
    private val PLAIN_CLASS = Regex("^[a-z0-9_]{1,32}$")

    /**
     * - resolver answer: `nxdomain` with rcode 3 (also a block of Quad9's
     *   filter), null otherwise (the value stays in `rcode`);
     * - engine answer: `overload` and `no_servers` as they are; any other
     *   class prefixed by the path it comes from, `dot_<class>` or
     *   `network_<class>` (`fallback` counts as `dot`: the query failed in
     *   DoT first); without a known path the class alone. A class that is
     *   not `[a-z0-9_]{1,32}` (or a missing one) becomes `other`;
     * - `origin: block` (M5): `block`.
     */
    fun of(
        origin: String,
        rcode: Int,
        upstream: String?,
        err: String?,
    ): String? =
        when (origin) {
            ORIGIN_RESOLVER -> {
                if (rcode == RCODE_NXDOMAIN) NXDOMAIN else null
            }

            ORIGIN_ENGINE -> {
                engineOutcome(upstream, err)
            }

            ORIGIN_BLOCK -> {
                BLOCK
            }

            // An origin added by a later engine: keep its class, if any.
            else -> {
                err?.let(::plainClass)
            }
        }

    fun of(event: DnsEvent): String? = of(event.origin, event.rcode, event.upstream, event.err)

    private fun engineOutcome(
        upstream: String?,
        err: String?,
    ): String {
        val errClass = err?.let(::plainClass) ?: OTHER
        if (errClass == OVERLOAD || errClass == NO_SERVERS) return errClass
        return when (upstream) {
            UPSTREAM_DOT, UPSTREAM_FALLBACK -> "dot_$errClass"
            UPSTREAM_NETWORK -> "network_$errClass"
            else -> errClass
        }
    }

    private fun plainClass(value: String): String = if (PLAIN_CLASS.matches(value)) value else OTHER

    private const val UPSTREAM_DOT = "dot"
    private const val UPSTREAM_NETWORK = "network"
    private const val UPSTREAM_FALLBACK = "fallback"
}
