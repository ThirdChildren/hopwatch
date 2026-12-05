// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `configJSON` passed to the engine at start (docs/ENGINE_API.md, "Config").
 * The engine validates the ranges and fails `start` on bad values. The DNS
 * keys of api.2 (`fakeDns`, `dnsUpstream`, `dotServer`, ...) arrive with the
 * Android side of the fake DNS (docs/plans/M1.md, P7b and P7c).
 */
@Serializable
public data class EngineConfig(
    public val mtu: Int = DEFAULT_MTU,
    public val logLevel: String = LOG_WARN,
    public val batchIntervalMs: Int = 500,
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
        internal const val LOG_WARN = "warn"
        internal const val LOG_INFO = "info"

        private val ConfigJson = Json { encodeDefaults = true }

        /**
         * The configuration for this build (ADR-047 point 3): `warn` in
         * builds that are not `debuggable` (no IP, port or domain in the
         * logs), `info` in debug builds, where the cause of a TUN closure is
         * logged (ADR-056). [debuggable] comes from
         * `ApplicationInfo.FLAG_DEBUGGABLE`, not from `BuildConfig`.
         */
        public fun forBuild(
            debuggable: Boolean,
            mtu: Int = DEFAULT_MTU,
            echFronts: List<String> = emptyList(),
        ): EngineConfig =
            EngineConfig(mtu = mtu, logLevel = if (debuggable) LOG_INFO else LOG_WARN, echFronts = echFronts)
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
