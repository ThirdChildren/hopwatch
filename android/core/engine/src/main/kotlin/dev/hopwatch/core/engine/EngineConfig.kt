// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `configJSON` passed to the engine at start (docs/ENGINE_API.md, "Config").
 * The engine validates the ranges and fails `start` on bad values. The DoT
 * keys of api.2 (`dotServer`, `dnsFallback`) arrive with P7c
 * (docs/plans/M1.md).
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
     * with [EngineConfigUpdate] before every `OnNetworkChanged`.
     */
    public val dnsServers: List<String> = emptyList(),
    /**
     * Where the fake DNS forwards the queries: [DNS_UPSTREAM_NETWORK] (in
     * clear to [dnsServers], ADR-039) in P7b; DoT (ADR-051) arrives with P7c.
     * Always written, never left to the engine's default.
     */
    public val dnsUpstream: String = DNS_UPSTREAM_NETWORK,
    /**
     * ECH `public_name`s learnt in previous runs (`ech_public_names`,
     * ADR-075): at most [MAX_ECH_FRONTS] names and [MAX_ECH_FRONTS_JSON_BYTES]
     * of JSON, the most recent first. The engine ignores invalid names
     * (and, before P5b, the whole key).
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
         * [dnsServers] beyond [MAX_DNS_SERVERS] are dropped.
         */
        public fun forBuild(
            debuggable: Boolean,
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
                dnsUpstream = DNS_UPSTREAM_NETWORK,
                echFronts = echFronts,
            )
    }
}

/**
 * Keys accepted by `UpdateConfig` (docs/ENGINE_API.md). A null field is left
 * out of the JSON, so the engine keeps its current value. The DoT keys
 * (`dnsUpstream`, `dotServer`, `dnsFallback`) are added with P7c.
 */
@Serializable
public data class EngineConfigUpdate(
    /** Up to 8 IP literals of the underlying network's DNS servers (port 53 implied). */
    public val dnsServers: List<String>? = null,
    public val flowUpdateIntervalMs: Int? = null,
) {
    /** Only the non-null keys. */
    public fun toJson(): String = EngineJson.encodeToString(serializer(), this)
}
