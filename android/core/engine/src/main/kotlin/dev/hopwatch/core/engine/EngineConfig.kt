// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `configJSON` passed to the engine at start (docs/ENGINE_API.md, "Config").
 * The engine validates the ranges and fails `start` on bad values.
 */
@Serializable
public data class EngineConfig(
    public val mtu: Int = DEFAULT_MTU,
    public val logLevel: String = LOG_WARN,
    public val batchIntervalMs: Int = 500,
    /**
     * IPv4 literal of the fake DNS (ADR-039): set if and only if the TUN was
     * built with `addDnsServer` of the same address, empty otherwise
     * (interception off, the M0 behaviour).
     */
    public val fakeDns: String = "",
    /**
     * DNS servers of the underlying network (`LinkProperties.getDnsServers()`),
     * at most [MAX_DNS_SERVERS] IP literals, port 53 implied; kept up to date
     * with [EngineConfigUpdate] before every `OnNetworkChanged`. Used with
     * [DNS_UPSTREAM_NETWORK] and for the fallback.
     */
    public val dnsServers: List<String> = emptyList(),
    /**
     * Where the fake DNS forwards the queries: [DNS_UPSTREAM_DOT] (ADR-051,
     * the default of the app) or [DNS_UPSTREAM_NETWORK] (in clear to
     * [dnsServers], ADR-039). Always written, never left to the engine's
     * default, which is `network` (finding 47).
     */
    public val dnsUpstream: String = DNS_UPSTREAM_DOT,
    /** The DoT resolver, required with [DNS_UPSTREAM_DOT]; null (written as `null`) otherwise. */
    public val dotServer: DotServer? = DotPresets.DEFAULT,
    /** [DNS_FALLBACK_NONE] (a DoT failure is a SERVFAIL) or [DNS_FALLBACK_NETWORK] (in clear). */
    public val dnsFallback: String = DNS_FALLBACK_NONE,
    /**
     * ECH `public_name`s learnt in previous runs (`ech_public_names`,
     * ADR-075): at most [MAX_ECH_FRONTS] names and [MAX_ECH_FRONTS_JSON_BYTES]
     * of JSON, the most recent first. The engine ignores invalid names.
     */
    public val echFronts: List<String> = emptyList(),
) {
    /** Every key is written, defaults included, so the engine never guesses. */
    public fun toJson(): String = ConfigJson.encodeToString(serializer(), this)

    public companion object {
        public const val DEFAULT_MTU: Int = 1500

        /** The engine refuses more (docs/ENGINE_API.md, `echFronts`). */
        public const val MAX_ECH_FRONTS: Int = 1024

        /** Kotlin's own cap: `configJSON` is limited to 64 KiB (ADR-075). */
        public const val MAX_ECH_FRONTS_JSON_BYTES: Int = 32 * 1024

        /** The engine refuses more `dnsServers` (docs/ENGINE_API.md). */
        public const val MAX_DNS_SERVERS: Int = 8

        /** `dnsUpstream`: in clear to the DNS servers of the underlying network. */
        public const val DNS_UPSTREAM_NETWORK: String = "network"

        /** `dnsUpstream`: DNS over TLS to `dotServer` (ADR-051). */
        public const val DNS_UPSTREAM_DOT: String = "dot"

        /** `dnsFallback`: a query that failed over DoT is answered SERVFAIL, never sent in clear. */
        public const val DNS_FALLBACK_NONE: String = "none"

        /** `dnsFallback`: a query that failed over DoT goes in clear to `dnsServers`. */
        public const val DNS_FALLBACK_NETWORK: String = "network"
        internal const val LOG_WARN = "warn"
        internal const val LOG_INFO = "info"

        private val ConfigJson = Json { encodeDefaults = true }

        /**
         * The configuration for this build (ADR-047 point 3): `warn` in
         * builds that are not `debuggable` (no IP, port or domain in the
         * logs), `info` in debug builds, where the cause of a TUN closure is
         * logged (ADR-056). [debuggable] comes from
         * `ApplicationInfo.FLAG_DEBUGGABLE`, not from `BuildConfig`.
         * [fakeDns] must be the address passed to `addDnsServer` (or empty);
         * [dnsServers] beyond [MAX_DNS_SERVERS] are dropped. [dns] has no
         * default: every start says how the queries leave (finding 47).
         */
        public fun forBuild(
            debuggable: Boolean,
            dns: DnsUpstreamConfig,
            mtu: Int = DEFAULT_MTU,
            echFronts: List<String> = emptyList(),
            fakeDns: String = "",
            dnsServers: List<String> = emptyList(),
        ): EngineConfig =
            EngineConfig(
                mtu = mtu,
                logLevel = if (debuggable) LOG_INFO else LOG_WARN,
                fakeDns = fakeDns,
                dnsServers = dnsServers.take(MAX_DNS_SERVERS),
                dnsUpstream = dns.wireUpstream,
                dotServer = (dns as? DnsUpstreamConfig.Dot)?.server,
                dnsFallback = dns.wireFallback,
                echFronts = echFronts,
            )
    }
}

/**
 * Keys accepted by `UpdateConfig` (docs/ENGINE_API.md). A null field is left
 * out of the JSON, so the engine keeps its current value.
 */
@Serializable
public data class EngineConfigUpdate(
    /** Up to 8 IP literals of the underlying network's DNS servers (port 53 implied). */
    public val dnsServers: List<String>? = null,
    public val dnsUpstream: String? = null,
    public val dotServer: DotServer? = null,
    public val dnsFallback: String? = null,
    public val flowUpdateIntervalMs: Int? = null,
) {
    /** Only the non-null keys. */
    public fun toJson(): String = EngineJson.encodeToString(serializer(), this)

    public companion object {
        /**
         * A new DNS upstream for the running engine, without restarting the
         * VPN (ADR-051): `dnsUpstream` and `dnsFallback` always, `dotServer`
         * with DoT (with `network` the engine keeps the old one, unused).
         * A change of resolver closes the open DoT connections.
         */
        public fun of(dns: DnsUpstreamConfig): EngineConfigUpdate =
            EngineConfigUpdate(
                dnsUpstream = dns.wireUpstream,
                dotServer = (dns as? DnsUpstreamConfig.Dot)?.server,
                dnsFallback = dns.wireFallback,
            )
    }
}
